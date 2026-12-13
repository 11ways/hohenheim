package be.elevenways.hohenheim.server.proxy;

import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Closeables;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A UDP stream's public port: each client address gets a session of its own, a socket towards the upstream whose
 * answers go back to that client, closed after it has been idle.
 *
 * AIDEV-NOTE: UDP has no connection to accept or refuse, so the router is asked once per NEW client address (its
 * access list and the upstream's address); a refused client's datagrams are dropped one by one without a session.
 * A session's own socket is what tells two clients' answers apart, the shape every UDP proxy (nginx stream, npmplus)
 * uses. The upstream sees the proxy's address, never the client's. Its runner (the receive loop, one answer thread per
 * session and the idle sweep) starts detached, so no session runs as whoever started the stream, and close() stops it.
 */
final class PublicUdpRelay implements AutoCloseable {

    /** Decides one new client: the upstream to send its datagrams to, or null to drop them. */
    interface Router {
        @Nullable InetSocketAddress upstreamFor(InetSocketAddress client) throws IOException;
    }

    private static final int MAX_DATAGRAM = 65_535;
    private static final int PER_PORT = 4096;
    // Two full listeners across the process: at most 512 MiB of session datagrams beyond the guaranteed shares.
    private static final Semaphore SLOTS = new Semaphore(2 * PER_PORT);
    // AIDEV-NOTE: each port's first sessions take no shared slot, so a flood on two ports can never refuse every other
    // port; the aggregate bound is the shared pool plus this share per listening port.
    private static final int GUARANTEED = 64;
    private static final Duration IDLE = Duration.ofMinutes(2);
    private static final Duration SWEEP = Duration.ofSeconds(10);

    /** @param shared whether the session holds a slot of the process-wide pool, rather than of its port's share */
    private record Session(DatagramChannel upstream, AtomicLong lastSeen, boolean shared) {
    }

    private final String bindAddress;
    private final int port;
    private final Router router;
    private final Semaphore slots;
    private final int perPort;
    private final int guaranteed;
    private final Map<SocketAddress, Session> sessions = new ConcurrentHashMap<>();
    private volatile @Nullable DatagramChannel channel;
    private volatile boolean running;
    private volatile @Nullable JobRunner threads;
    /* Wraps receive(): close() waits until the receive loop left it, since the port is free only then. */
    private final BlockingSocketCall receiveCall = new BlockingSocketCall();

    PublicUdpRelay(String bindAddress, int port, Router router) {
        this(bindAddress, port, router, SLOTS, PER_PORT, GUARANTEED);
    }

    PublicUdpRelay(String bindAddress, int port, Router router, Semaphore slots, int perPort, int guaranteed) {
        this.perPort = perPort;
        this.guaranteed = guaranteed;
        this.slots = slots;
        this.bindAddress = bindAddress;
        this.port = port;
        this.router = router;
    }

    /** Binds the public port and starts relaying. */
    synchronized void start() throws IOException {
        if (this.running) return;
        DatagramChannel created = DatagramChannel.open();
        try {
            created.bind(new InetSocketAddress(InetAddress.getByName(this.bindAddress), this.port));
        } catch (IOException refused) {
            Closeables.closeQuietly(created);
            throw refused;
        }
        this.channel = created;
        this.running = true;
        // DETACHED: no datagram is ever relayed as whoever (re)started the relay.
        JobRunner runner = JobRunner.create("stream-udp-" + this.port, JobRunner.CallerContext.DETACHED);
        this.threads = runner;
        runner.startBlockingThread(() -> receiveLoop(created, runner));
        runner.scheduleRepeating(this::sweep, SWEEP.toMillis());
    }

    private void receiveLoop(DatagramChannel public_, JobRunner runner) {
        ByteBuffer buffer = ByteBuffer.allocate(MAX_DATAGRAM);
        while (public_.isOpen()) {
            buffer.clear();
            SocketAddress from;
            try {
                from = this.receiveCall.during(() -> public_.receive(buffer));
            } catch (ClosedChannelException closed) {
                return;
            } catch (IOException failure) {
                Blast.log("Stream UDP relay: receive failed on port", this.port, "-", failure.getMessage());
                continue;
            }
            if (!(from instanceof InetSocketAddress client)) continue;
            buffer.flip();
            Session session;
            synchronized (this) {
                if (this.channel != public_) return;
                session = this.sessions.get(client);
            }
            try {
                if (session == null) {
                    session = open(public_, client, runner);
                    if (session == null) continue;
                }
                session.lastSeen().set(Now.millis());
                session.upstream().write(buffer);
            } catch (IOException | RuntimeException failure) {
                if (session != null) retire(client, session);
                Blast.log("Stream UDP relay: datagram from", client, "on port", this.port, "not forwarded -",
                    failure.getMessage());
            }
        }
    }

    /** @return the new client's session, or null when it is refused or the relay is full */
    private @Nullable Session open(DatagramChannel public_, InetSocketAddress client, JobRunner runner)
            throws IOException {
        if (this.sessions.size() >= this.perPort
            || (this.sessions.size() >= this.guaranteed && this.slots.availablePermits() == 0)) return null;
        InetSocketAddress upstream = this.router.upstreamFor(client);
        if (upstream == null) return null;
        // Publish under the same lock as close, but never wait for routing while holding it.
        synchronized (this) {
            if (this.channel != public_ || this.sessions.size() >= this.perPort) return null;
            boolean shared = this.sessions.size() >= this.guaranteed;
            if (shared && !this.slots.tryAcquire()) return null;
            DatagramChannel towards = null;
            Session session = null;
            try {
                towards = DatagramChannel.open();
                towards.connect(upstream);
                Session opened = new Session(towards, new AtomicLong(Now.millis()), shared);
                this.sessions.put(client, opened);
                session = opened;
                runner.startThread(() -> answerLoop(public_, client, opened));
                return opened;
            } catch (IOException | RuntimeException | Error failure) {
                if (session == null) {
                    Closeables.closeQuietly(towards);
                    if (shared) this.slots.release();
                } else {
                    retire(client, session);
                }
                throw failure;
            }
        }
    }

    private synchronized void retire(SocketAddress client, Session session) {
        if (this.sessions.remove(client, session)) {
            Closeables.closeQuietly(session.upstream());
            if (session.shared()) this.slots.release();
        }
    }

    /** Sends every answer of the upstream back to the client the session belongs to, until the session closes. */
    private void answerLoop(DatagramChannel public_, InetSocketAddress client, Session session) {
        try {
            ByteBuffer buffer = ByteBuffer.allocate(MAX_DATAGRAM);
            while (this.running && session.upstream().isOpen()) {
                buffer.clear();
                session.upstream().read(buffer);
                buffer.flip();
                session.lastSeen().set(Now.millis());
                public_.send(buffer, client);
            }
        } catch (IOException ended) {
            // Closed by the sweep or the relay, or the upstream refused (ICMP unreachable): the session ends.
        } finally {
            retire(client, session);
        }
    }

    /** Closes every session idle for longer than {@link #IDLE}; runs every {@link #SWEEP}. */
    void sweep() {
        long oldest = Now.millis() - IDLE.toMillis();
        this.sessions.forEach((client, session) -> {
            if (session.lastSeen().get() < oldest) {
                retire(client, session);
            }
        });
    }

    /** @return the bound public address, null before start or after close */
    @Nullable InetSocketAddress getLocalAddress() {
        DatagramChannel current = this.channel;
        try {
            return current == null ? null : (InetSocketAddress) current.getLocalAddress();
        } catch (IOException closed) {
            return null;
        }
    }

    /** @return how many clients have a session right now */
    int sessionCount() {
        return this.sessions.size();
    }

    /** Closes the port, every session and their threads; the port is free once this returns, or it logs why not. */
    @Override
    public synchronized void close() {
        this.running = false;
        Closeables.closeQuietly(this.channel);
        this.channel = null;
        this.sessions.forEach(this::retire);
        JobRunner runner = this.threads;
        this.threads = null;
        if (runner != null) {
            runner.shutdownNow();
        }
        if (!this.receiveCall.awaitLeft()) {
            Blast.log("Stream UDP relay: port", this.port, "is closed but not confirmed free - the receive call did",
                "not leave within", BlockingSocketCall.LEFT_WAIT, "or the wait was interrupted");
        }
    }
}
