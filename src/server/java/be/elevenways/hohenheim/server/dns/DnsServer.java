package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.proxy.ListenerBindFailures;
import be.elevenways.hohenheim.server.util.Watchdog;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Closeables;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.setting.SettingDefinition;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.UnaryOperator;

import org.xbill.DNS.Flags;
import org.xbill.DNS.Message;
import org.xbill.DNS.Opcode;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.Section;
import org.xbill.DNS.Type;

/**
 * Authoritative-only DNS listeners on public UDP and TCP (default port 53).
 * Serves whatever {@link DnsZoneStore} currently holds; zone edits swap the
 * snapshot and need no listener restart.
 */
public final class DnsServer {

    private static final int UDP_RECEIVE_SIZE = 4096;
    private static final int TCP_MAX_QUERY = 16384;
    private static final int TCP_IDLE_TIMEOUT_MS = 30_000;
    private static final int TCP_MAX_CONNECTIONS = 128;

    /**
     * Concurrent TCP connections one client address may hold.
     *
     * AIDEV-NOTE: without it one host could take all {@link #TCP_MAX_CONNECTIONS} slots and
     * starve every other TCP client -- including the resolvers a UDP SLIP verdict just told
     * to retry over TCP, which turned the rate limiter's escape hatch into its own outage.
     */
    public static final int TCP_MAX_CONNECTIONS_PER_CLIENT = 8;

    /**
     * The ABSOLUTE lifetime of one TCP connection, however busy it is.
     *
     * AIDEV-NOTE: the idle timeout alone re-arms on every read (it is a per-read socket
     * timeout, and readFully issues one read per arriving segment), so a client dribbling
     * one byte every 29 seconds held a slot forever. This deadline closes the socket from
     * outside the reading thread. Generous on purpose: a large AXFR to a slow secondary is
     * the longest legitimate exchange.
     */
    private static final long TCP_CONNECTION_DEADLINE_MS = 120_000;

    private final DnsResponder responder;
    /** Null on a listener that serves no zone transfer at all, not even a keyed one. */
    private final @Nullable AxfrResponder axfrResponder;
    private final Semaphore tcpConnections = new Semaphore(TCP_MAX_CONNECTIONS);
    private final ConcurrentHashMap<InetAddress, Integer> tcpPerClient = new ConcurrentHashMap<>();
    private volatile long tcpConnectionDeadlineMs = TCP_CONNECTION_DEADLINE_MS;
    private final DnsRateLimiter rateLimiter = new DnsRateLimiter(() -> {
        Integer limit = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.RATE_LIMIT_PER_SECOND);
        return limit != null ? limit : 0;
    });
    private volatile @Nullable SecondaryZoneService secondaryService;
    /** Who may ask and which view answers each: everyone from this server's responder until sides are given. */
    private volatile DnsAudience audience;

    public DnsServer() {
        this(new DnsResponder(DnsZoneStore.INSTANCE), new AxfrResponder(DnsZoneStore.INSTANCE));
    }

    /**
     * For tests and the inside listeners: serve an arbitrary store with a custom AXFR authorizer.
     *
     * @param axfrResponder null to refuse every transfer
     */
    public DnsServer(@NonNull DnsResponder responder, @Nullable AxfrResponder axfrResponder) {
        this(responder, axfrResponder, DnsAudience.everyone(responder));
    }

    /**
     * @param responder answers what no view can (an unparseable datagram's FORMERR) and sizes every answer
     * @param audience  who may ask, and which view answers each
     */
    private DnsServer(@NonNull DnsResponder responder, @Nullable AxfrResponder axfrResponder,
                      @NonNull DnsAudience audience) {
        this.responder = responder;
        this.axfrResponder = axfrResponder;
        this.audience = audience;
    }

    /**
     * @return a listener answering these sides alone, nobody else and no zone transfer, not started: a network's own
     *         listener where no wildcard listener holds its port
     */
    public static @NonNull DnsServer answering(@NonNull List<DnsAudience.Side> sides) {
        return new DnsServer(new DnsResponder(qname -> null), null, new DnsAudience(sides, null));
    }

    /** Answers these senders from their own views from now on, everyone else as before; an empty list takes none. */
    public void answerSides(@NonNull List<DnsAudience.Side> sides) {
        this.audience = this.audience.withSides(sides);
    }

    /** @return whether it listens on every address of its family, where no other listener can bind its port */
    public boolean holdsEveryAddress() {
        DatagramSocket socket = this.udpSocket;
        return this.running && socket != null && socket.getLocalAddress().isAnyLocalAddress();
    }

    private volatile boolean running;
    private volatile @Nullable Microcopy startupFailure;
    private volatile @Nullable String startupDetail;
    private @Nullable DatagramSocket udpSocket;
    private @Nullable ServerSocket tcpSocket;
    /* One runner per transport and start: its loop, then a virtual thread per query or connection. */
    private @Nullable JobRunner udpThreads;
    private @Nullable JobRunner tcpThreads;

    /**
     * Binds the public listeners where the settings say, and nowhere else: a refused bind leaves them down and says why
     * in the operator's words ({@link #getStartupFailure}).
     *
     * @return true when the server is enabled in settings and both listeners bound
     */
    public boolean startIfEnabled() {
        Boolean enabled = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.ENABLED);
        if (!Boolean.TRUE.equals(enabled)) {
            return false;
        }

        String setAddress = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.BIND_ADDRESS);
        String bindAddress = setAddress == null || setAddress.isBlank() ? "0.0.0.0" : setAddress.trim();
        Integer setPort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.PORT);
        return this.startAt("the public listeners", bindAddress, setPort != null ? setPort : 53,
            HohenheimSettings.Dns.BIND_ADDRESS, HohenheimSettings.Dns.PORT);
    }

    /**
     * Starts the listeners at the address and port, keeping why when they could not: any failure replaces the words of
     * the previous one, a start clears them ({@link #getStartupFailure}); the failure's own text goes to the log only.
     *
     * @param which          the listeners' name in the log
     * @param addressSetting the setting naming the address, null when the address is no setting (the VPN address)
     * @return whether they listen
     */
    public boolean startAt(@NonNull String which, @NonNull String bindAddress, int port,
                           @Nullable SettingDefinition<String> addressSetting,
                           @NonNull SettingDefinition<Integer> portSetting) {
        Microcopy refused = this.bindAt(bindAddress, port, addressSetting, portSetting);
        if (refused != null) {
            Blast.log("DNS:", which, "failed to bind on", bindAddress + ":" + port, "-", this.startupDetail);
        }
        return refused == null;
    }

    /**
     * {@link #startAt} without its log line, for a caller that logs once per change of state itself.
     *
     * @return why it does not listen, null when it does
     */
    public @Nullable Microcopy startQuietlyAt(@NonNull String bindAddress, int port,
                                              @NonNull SettingDefinition<Integer> portSetting) {
        return this.bindAt(bindAddress, port, null, portSetting);
    }

    /** @return the failure's own text of the last refused start, for the log; null after a start */
    public @Nullable String getStartupDetail() {
        return this.startupDetail;
    }

    private @Nullable Microcopy bindAt(@NonNull String bindAddress, int port,
                                       @Nullable SettingDefinition<String> addressSetting,
                                       @NonNull SettingDefinition<Integer> portSetting) {
        try {
            this.start(bindAddress, port);
            this.startupDetail = null;
            return null;
        } catch (IOException | RuntimeException failed) {
            Microcopy refused = ListenerBindFailures.explainAt(failed, bindAddress, port, addressSetting,
                portSetting);
            this.startupFailure = refused;
            this.startupDetail = failed.getMessage();
            return refused;
        }
    }

    /**
     * The inside listener: a server answering the inside-only zones alone (the names on networks of one's own), on the
     * address and port the networks' forwarders ask.
     *
     * @return the listener, not running when it could not bind (its {@link #getStartupFailure} says why), or null when
     *         no port is configured
     */
    public static @Nullable DnsServer startInsideIfConfigured() {
        Integer port = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_PORT);
        String bind = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_BIND);
        if (port == null || port <= 0 || bind == null || bind.isBlank()) {
            return null;
        }
        DnsServer inside = inside();
        inside.startAt("the inside listener", bind.trim(), port, HohenheimSettings.Networks.INSIDE_DNS_BIND,
            HohenheimSettings.Networks.INSIDE_DNS_PORT);
        return inside;
    }

    /**
     * @return a listener over the serving store's inside-only zones, not started; it transfers no zone (a secondary
     *         asks the public listener)
     */
    public static @NonNull DnsServer inside() {
        return new DnsServer(new DnsResponder(DnsZoneStore.INSTANCE::findInsideZoneFor), null);
    }

    /**
     * @return a listener over the devices' names alone (the VPN's devices asking on the server's own VPN address), not
     *         started; it answers no network's name and no public zone, and transfers no zone, not even keyed
     */
    public static @NonNull DnsServer devices() {
        return devices(UnaryOperator.identity());
    }

    /**
     * @param around the view asked instead of the devices' names, given them to fall back on (the sites the VPN is
     *               told to send here)
     * @return {@link #devices()} with its view wrapped
     */
    public static @NonNull DnsServer devices(@NonNull UnaryOperator<DnsView> around) {
        DnsResponder responder = new DnsResponder(DnsZoneStore.INSTANCE::findDeviceZoneFor);
        return new DnsServer(responder, null, DnsAudience.everyone(around.apply(responder)));
    }

    public synchronized void start(@NonNull String bindAddress, int port) throws IOException {
        if (this.running) {
            return;
        }

        InetAddress address = InetAddress.getByName(bindAddress);

        // Both transports must share ONE port. With an ephemeral request
        // (port 0) the UDP bind picks the number, and the TCP bind on that
        // same number can lose the race, so retry with a fresh pick.
        DatagramSocket udp = null;
        ServerSocket tcp = null;
        IOException lastFailure = null;
        for (int attempt = 0; attempt < 5 && tcp == null; attempt++) {
            try {
                udp = new DatagramSocket(new InetSocketAddress(address, port));
            } catch (IOException refused) {
                throw new ListenerBindFailures.TransportBind(true, refused);
            }
            try {
                tcp = new ServerSocket();
                tcp.bind(new InetSocketAddress(address, udp.getLocalPort()));
            }
            catch (IOException e) {
                lastFailure = new ListenerBindFailures.TransportBind(false, e);
                Closeables.closeQuietly(tcp);
                udp.close();
                udp = null;
                tcp = null;
                if (port != 0) {
                    break;
                }
            }
        }
        if (udp == null || tcp == null) {
            throw lastFailure != null ? lastFailure : new IOException("DNS listeners could not bind");
        }
        final DatagramSocket udpBound = udp;
        final ServerSocket tcpBound = tcp;

        this.udpSocket = udpBound;
        this.tcpSocket = tcpBound;
        // AIDEV-NOTE: DETACHED runners, so no query is ever answered as whoever started the listeners (boot runs as
        // system). Each loop runs until ITS runner stops, never on the shared running flag: a stop() and a quick
        // start() used to leave the old loop spinning on its closed socket.
        JobRunner udpRunner = JobRunner.create("hohenheim-dns-udp", JobRunner.CallerContext.DETACHED);
        JobRunner tcpRunner = JobRunner.create("hohenheim-dns-tcp", JobRunner.CallerContext.DETACHED);
        this.udpThreads = udpRunner;
        this.tcpThreads = tcpRunner;
        this.running = true;
        this.startupFailure = null;

        udpRunner.startBlockingThread(() -> this.udpLoop(udpBound, udpRunner));
        tcpRunner.startBlockingThread(() -> this.tcpLoop(tcpBound, tcpRunner));

        Blast.log("DNS: authoritative listeners on", bindAddress + ":" + udpBound.getLocalPort(), "(udp+tcp)");
    }

    public synchronized void stop() {
        if (!this.running) {
            return;
        }
        this.running = false;
        // The runners first: a loop that sees its socket closed then knows it was stopped.
        if (this.udpThreads != null) {
            this.udpThreads.shutdown();
            this.udpThreads = null;
        }
        if (this.tcpThreads != null) {
            this.tcpThreads.shutdown();
            this.tcpThreads = null;
        }
        Closeables.closeQuietly(this.udpSocket);
        Closeables.closeQuietly(this.tcpSocket);
        this.udpSocket = null;
        this.tcpSocket = null;
    }

    public boolean isRunning() {
        return this.running;
    }

    /** For tests: shorten the absolute TCP connection lifetime so it can be observed. */
    public void setTcpConnectionDeadlineMillis(long deadlineMs) {
        this.tcpConnectionDeadlineMs = deadlineMs;
    }

    /** Wires the secondary service so inbound NOTIFY triggers an immediate refresh. */
    public void setSecondaryService(@Nullable SecondaryZoneService secondaryService) {
        this.secondaryService = secondaryService;
    }

    /** @return the replication service wired at boot, or null when this server runs without one */
    public @Nullable SecondaryZoneService getSecondaryService() {
        return this.secondaryService;
    }

    /** @return why the last enabled start bound no listener, in the operator's words; null once one started */
    public @Nullable Microcopy getStartupFailure() {
        return this.startupFailure;
    }

    public int getUdpPort() {
        DatagramSocket socket = this.udpSocket;
        return socket != null ? socket.getLocalPort() : -1;
    }

    private void udpLoop(@NonNull DatagramSocket socket, @NonNull JobRunner runner) {
        while (!runner.isShutdown()) {
            byte[] buffer = new byte[UDP_RECEIVE_SIZE];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
            }
            catch (IOException e) {
                if (!runner.isShutdown()) {
                    Blast.log("DNS: udp receive failed:", e.getMessage());
                }
                continue;
            }

            byte[] wire = new byte[packet.getLength()];
            System.arraycopy(packet.getData(), packet.getOffset(), wire, 0, packet.getLength());
            InetSocketAddress client = (InetSocketAddress) packet.getSocketAddress();
            // Who may ask is decided before anything is read: a sender no view takes gets nothing at all.
            DnsView view = this.audience.viewFor(client.getAddress());
            if (view == null) {
                continue;
            }
            // Started as the question arrived, so the answer's time includes its wait for a thread.
            Now.Stopwatch started = Now.stopwatch();

            Runnable respond = () -> {
                Message parsed = tryParse(wire);
                byte[] reply;
                // The question an answer is counted for, after it is sent: counting never delays the answer.
                Message counted = null;
                if (parsed != null && parsed.getHeader().getOpcode() == Opcode.NOTIFY) {
                    // A NOTIFY is a spoofable UDP packet that costs a zone lookup and a TSIG
                    // verify: over-limit ones from one prefix are dropped (the refresh timer
                    // covers a genuinely lost NOTIFY), keyed per zone like NXDOMAIN.
                    if (this.rateLimiter.check(client.getAddress(), notifyBucket(parsed))
                            != DnsRateLimiter.Verdict.ALLOW) {
                        return;
                    }
                    reply = handleNotify(parsed, wire);
                }
                else if (parsed == null) {
                    // Unparseable garbage earns at most a FORMERR (amplification
                    // <= 1); over-limit garbage is dropped from a shared bucket.
                    if (this.rateLimiter.check(client.getAddress(), "err|formerr") != DnsRateLimiter.Verdict.ALLOW) {
                        return;
                    }
                    reply = this.responder.respondToWire(wire, false);
                }
                else {
                    // RRL applies to UDP queries only: TCP is spoof-resistant, and a
                    // SLIP verdict answers truncated so real clients retry over TCP.
                    // The verdict keys on the COMPUTED response so an NXDOMAIN flood
                    // with random subdomains shares one per-zone bucket.
                    DnsResponder.Answer computed = view.answer(parsed);
                    if (computed == null) {
                        return;
                    }
                    Message answer = computed.response();
                    switch (this.rateLimiter.check(client.getAddress(),
                            DnsRateLimiter.keyFor(parsed, answer, computed.source()))) {
                        case DROP -> {
                            return;
                        }
                        case SLIP -> {
                            sendUdp(socket, truncatedWire(parsed), client);
                            return;
                        }
                        case ALLOW -> { }
                    }
                    reply = this.responder.wireFor(parsed, answer, false);
                    counted = parsed;
                }
                if (reply == null) {
                    return;
                }
                try {
                    socket.send(new DatagramPacket(reply, reply.length, client));
                    DnsTraffic.record(counted, reply, wire.length, client.getAddress(), started);
                }
                catch (IOException e) {
                    if (this.running) {
                        Blast.log("DNS: udp send failed:", e.getMessage());
                    }
                }
            };
            try {
                runner.startThread(respond);
            }
            catch (IllegalStateException stopping) {
                return;
            }
        }
    }

    private void tcpLoop(@NonNull ServerSocket serverSocket, @NonNull JobRunner runner) {
        while (!runner.isShutdown()) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            }
            catch (IOException e) {
                if (!runner.isShutdown()) {
                    Blast.log("DNS: tcp accept failed:", e.getMessage());
                }
                continue;
            }

            InetAddress peer = socket.getInetAddress();
            DnsView view = this.audience.viewFor(peer);
            if (view == null || !this.acquireTcpSlot(peer)) {
                Closeables.closeQuietly(socket);
                continue;
            }

            // The shared watchdog, so a connection still in flight when stop() runs keeps its deadline.
            Watchdog.Deadline deadline = Watchdog.schedule(() -> Closeables.closeQuietly(socket),
                this.tcpConnectionDeadlineMs);
            try {
                runner.startThread(() -> {
                    try {
                        this.handleTcpConnection(socket, view);
                    }
                    finally {
                        deadline.cancel();
                        this.releaseTcpSlot(peer);
                        Closeables.closeQuietly(socket);
                    }
                });
            }
            catch (IllegalStateException stopping) {
                // stop() stopped the runner between the accept and here.
                deadline.cancel();
                this.releaseTcpSlot(peer);
                Closeables.closeQuietly(socket);
                return;
            }
        }
    }

    /**
     * Take one of the server-wide TCP slots AND one of the client's own.
     *
     * AIDEV-NOTE: the per-client count moves only inside {@code compute}, which is atomic per
     * key, so a racing release can never strand a count on a detached holder.
     *
     * @return false when either is exhausted; nothing is held then
     */
    private boolean acquireTcpSlot(@NonNull InetAddress client) {
        boolean[] admitted = {false};
        this.tcpPerClient.compute(client, (key, held) -> {
            int current = held == null ? 0 : held;
            if (current >= TCP_MAX_CONNECTIONS_PER_CLIENT) {
                return held;
            }
            admitted[0] = true;
            return current + 1;
        });
        if (!admitted[0]) {
            return false;
        }
        if (!this.tcpConnections.tryAcquire()) {
            this.releaseClientSlot(client);
            return false;
        }
        return true;
    }

    /** Give back what {@link #acquireTcpSlot} took. */
    private void releaseTcpSlot(@NonNull InetAddress client) {
        this.tcpConnections.release();
        this.releaseClientSlot(client);
    }

    private void releaseClientSlot(@NonNull InetAddress client) {
        this.tcpPerClient.compute(client, (key, held) -> held == null || held <= 1 ? null : held - 1);
    }

    /** The RRL bucket of a NOTIFY: per claimed zone, so a flood of one zone shares one bucket. */
    private static @NonNull String notifyBucket(@NonNull Message query) {
        Record question = query.getQuestion();
        return "notify|" + (question != null
            ? question.getName().toString(true).toLowerCase(Locale.ROOT) : "-");
    }

    private void handleTcpConnection(@NonNull Socket socket, @NonNull DnsView view) {
        try {
            socket.setSoTimeout(TCP_IDLE_TIMEOUT_MS);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());

            while (this.running) {
                int length;
                try {
                    length = in.readUnsignedShort();
                }
                catch (EOFException | SocketTimeoutException e) {
                    return;
                }

                if (length == 0 || length > TCP_MAX_QUERY) {
                    return;
                }

                byte[] wire = new byte[length];
                in.readFully(wire);

                Now.Stopwatch started = Now.stopwatch();
                Message parsed = tryParse(wire);
                if (parsed != null) {
                    Record question = parsed.getQuestion();
                    if (question != null && (question.getType() == Type.AXFR || question.getType() == Type.IXFR)) {
                        writeAxfr(out, parsed, wire);
                        continue;
                    }
                    if (parsed.getHeader().getOpcode() == Opcode.NOTIFY) {
                        byte[] ack = handleNotify(parsed, wire);
                        out.writeShort(ack.length);
                        out.write(ack);
                        out.flush();
                        continue;
                    }
                }

                DnsResponder.Answer answered = parsed == null ? null : view.answer(parsed);
                byte[] reply = parsed == null ? this.responder.respondToWire(wire, true)
                    : answered == null ? null : this.responder.wireFor(parsed, answered.response(), true);
                if (reply == null) {
                    return;
                }

                out.writeShort(reply.length);
                out.write(reply);
                out.flush();
                DnsTraffic.record(parsed, reply, wire.length, socket.getInetAddress(), started);
            }
        }
        catch (IOException e) {
            // Peer went away mid-exchange; nothing to salvage.
        }
    }

    private static @Nullable Message tryParse(byte @NonNull [] wire) {
        try {
            return new Message(wire);
        }
        catch (IOException e) {
            return null;
        }
    }

    /** Streams an AXFR (IXFR falls back to a full AXFR) or a single REFUSED when unauthorized. */
    private void writeAxfr(@NonNull DataOutputStream out, @NonNull Message query, byte @NonNull [] wire)
            throws IOException {
        List<byte[]> stream = this.axfrResponder == null ? null : this.axfrResponder.respond(query, wire);
        if (stream == null) {
            byte[] refused = refusedWire(query);
            out.writeShort(refused.length);
            out.write(refused);
            out.flush();
            return;
        }
        for (byte[] message : stream) {
            out.writeShort(message.length);
            out.write(message);
        }
        out.flush();
    }

    /**
     * Acks a NOTIFY; the secondary service decides whether it is authentic
     * (TSIG when the primary peer has a key) and worth a serial-checked pull.
     */
    private byte @NonNull [] handleNotify(@NonNull Message query, byte @NonNull [] wire) {
        Record question = query.getQuestion();
        SecondaryZoneService service = this.secondaryService;
        if (question != null && service != null) {
            service.onNotify(query, wire);
        }
        Message ack = new Message(query.getHeader().getID());
        ack.getHeader().setOpcode(Opcode.NOTIFY);
        ack.getHeader().setFlag(Flags.QR);
        ack.getHeader().setFlag(Flags.AA);
        if (question != null) {
            ack.addRecord(question, Section.QUESTION);
        }
        return ack.toWire(512);
    }

    /** An answerless TC response: "ask again over TCP". */
    private static byte @NonNull [] truncatedWire(@NonNull Message query) {
        Message response = new Message(query.getHeader().getID());
        response.getHeader().setFlag(Flags.QR);
        response.getHeader().setFlag(Flags.AA);
        response.getHeader().setFlag(Flags.TC);
        Record question = query.getQuestion();
        if (question != null) {
            response.addRecord(question, Section.QUESTION);
        }
        return response.toWire(512);
    }

    private void sendUdp(@NonNull DatagramSocket socket, byte @NonNull [] reply,
                         @NonNull InetSocketAddress client) {
        try {
            socket.send(new DatagramPacket(reply, reply.length, client));
        }
        catch (IOException e) {
            if (this.running) {
                Blast.log("DNS: udp send failed:", e.getMessage());
            }
        }
    }

    private static byte @NonNull [] refusedWire(@NonNull Message query) {
        Message response = new Message(query.getHeader().getID());
        response.getHeader().setFlag(Flags.QR);
        Record question = query.getQuestion();
        if (question != null) {
            response.addRecord(question, Section.QUESTION);
        }
        response.getHeader().setRcode(Rcode.REFUSED);
        return response.toWire(65535);
    }
}
