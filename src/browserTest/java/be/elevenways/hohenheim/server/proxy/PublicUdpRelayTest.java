package be.elevenways.hohenheim.server.proxy;

import be.elevenways.protoblast.common.time.Now;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class PublicUdpRelayTest {

    @Test
    void portsShareAdmissionWithoutSharingReplies() throws Exception {
        Duration offset = Now.offset();
        Semaphore slots = new Semaphore(2);
        AtomicBoolean failFirst = new AtomicBoolean(true);
        try (DatagramSocket upstream = socket(); DatagramSocket a = socket(); DatagramSocket b = socket();
             DatagramSocket c = socket();
             PublicUdpRelay first = new PublicUdpRelay("127.0.0.1", 0, client ->
                 failFirst.getAndSet(false) ? InetSocketAddress.createUnresolved("bad.invalid", 1)
                     : (InetSocketAddress) upstream.getLocalSocketAddress(), slots, 1, 0);
             PublicUdpRelay second = new PublicUdpRelay("127.0.0.1", 0,
                 client -> (InetSocketAddress) upstream.getLocalSocketAddress(), slots, 2, 0)) {
            first.start();
            second.start();
            // 1. A failed connect returns its permit and the same listener serves the next datagram.
            send(a, first.getLocalAddress(), 0);
            send(a, first.getLocalAddress(), 1);
            SocketAddress routeA = receive(upstream, 1);
            assertThat(slots.availablePermits()).as("1: failed connect charged nothing").isOne();
            // A full listener still forwards its own traffic and leaves space for the next port.
            send(c, first.getLocalAddress(), 9);
            send(a, first.getLocalAddress(), 10);
            assertThat(receive(upstream, 10)).isEqualTo(routeA);
            send(b, second.getLocalAddress(), 2);
            SocketAddress routeB = receive(upstream, 2);
            assertThat(routeB).isNotEqualTo(routeA);

            // 2. At capacity, a third client is dropped, an existing client still flows and replies can cross.
            send(c, second.getLocalAddress(), 3);
            send(b, second.getLocalAddress(), 4);
            assertThat(receive(upstream, 4)).isEqualTo(routeB);
            send(upstream, routeB, 5);
            send(upstream, routeA, 6);
            assertThat(receive(a, 6)).isEqualTo(first.getLocalAddress());
            assertThat(receive(b, 5)).isEqualTo(second.getLocalAddress());

            // 3. Closing one listener frees exactly one slot for the other.
            first.close();
            send(c, second.getLocalAddress(), 7);
            SocketAddress routeC = receive(upstream, 7);
            send(upstream, routeC, 8);
            assertThat(receive(c, 8)).isEqualTo(second.getLocalAddress());
            assertThat(slots.availablePermits()).isZero();

            // 4. The real idle sweep returns both permits; close must not return them again.
            Now.setOffset(offset.plusMinutes(3));
            second.sweep();
            assertThat(slots.tryAcquire(2, 5, TimeUnit.SECONDS)).as("4: both sessions expired").isTrue();
            assertThat(second.sessionCount()).isZero();
        } finally {
            Now.setOffset(offset);
        }
        assertThat(slots.availablePermits()).as("4: no double release").isZero();
    }

    @Test
    void routingAcrossShutdownCannotPublishIntoTheNextListener() throws Exception {
        Semaphore slots = new Semaphore(1);
        Semaphore entered = new Semaphore(0);
        Semaphore resume = new Semaphore(0);
        Semaphore returned = new Semaphore(0);
        AtomicBoolean delay = new AtomicBoolean(true);
        try (DatagramSocket upstream = socket(); DatagramSocket client = socket();
             PublicUdpRelay relay = new PublicUdpRelay("127.0.0.1", 0, address -> {
                 if (delay.getAndSet(false)) {
                     entered.release();
                     resume.acquireUninterruptibly();
                     returned.release();
                 }
                 return (InetSocketAddress) upstream.getLocalSocketAddress();
             }, slots, 1, 0)) {
            // 1. Close while routing has no permit, then bind the very same relay again.
            relay.start();
            send(client, relay.getLocalAddress(), 1);
            assertThat(entered.tryAcquire(3, TimeUnit.SECONDS)).isTrue();
            relay.close();
            assertThat(slots.availablePermits()).isOne();
            relay.start();
            resume.release();
            assertThat(returned.tryAcquire(3, TimeUnit.SECONDS)).isTrue();
            // 2. Only the new listener can forward and retire this client.
            send(client, relay.getLocalAddress(), 2);
            receive(upstream, 2);
            assertThat(slots.availablePermits()).isZero();
        } finally {
            resume.release();
        }
        assertThat(slots.availablePermits()).isOne();
    }

    @Test
    void aFloodedPoolStillLeavesEachPortItsGuaranteedShare() throws Exception {
        Semaphore slots = new Semaphore(1);
        try (DatagramSocket upstream = socket(); DatagramSocket a = socket(); DatagramSocket b = socket();
             DatagramSocket c = socket(); DatagramSocket d = socket();
             PublicUdpRelay flooded = new PublicUdpRelay("127.0.0.1", 0,
                 client -> (InetSocketAddress) upstream.getLocalSocketAddress(), slots, 4, 1);
             PublicUdpRelay quiet = new PublicUdpRelay("127.0.0.1", 0,
                 client -> (InetSocketAddress) upstream.getLocalSocketAddress(), slots, 4, 1)) {
            flooded.start();
            quiet.start();
            // 1. A flood on one port takes its own share, then the whole shared pool, then is refused.
            send(a, flooded.getLocalAddress(), 1);
            receive(upstream, 1);
            send(b, flooded.getLocalAddress(), 2);
            receive(upstream, 2);
            assertThat(slots.availablePermits()).as("step 1: the pool is spent").isZero();
            send(c, flooded.getLocalAddress(), 3);
            send(a, flooded.getLocalAddress(), 4);
            assertThat(receive(upstream, 4)).as("step 1: the third flood client was refused, not forwarded")
                .isNotNull();
            assertThat(flooded.sessionCount()).isEqualTo(2);

            // 2. THE ASSERTION: another port still gets its first session from its own share.
            send(d, quiet.getLocalAddress(), 5);
            SocketAddress routeD = receive(upstream, 5);
            send(upstream, routeD, 6);
            assertThat(receive(d, 6)).as("step 2: the quiet port relays both ways").isEqualTo(quiet.getLocalAddress());
            assertThat(quiet.sessionCount()).isOne();
        }
        assertThat(slots.availablePermits()).as("the shared slot is returned once").isOne();
    }

    private static DatagramSocket socket() throws IOException {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        socket.setSoTimeout(3000);
        return socket;
    }

    private static void send(DatagramSocket socket, SocketAddress destination, int value) throws IOException {
        socket.send(new DatagramPacket(new byte[]{(byte) value}, 1, destination));
    }

    private static SocketAddress receive(DatagramSocket socket, int expected) throws IOException {
        DatagramPacket packet = new DatagramPacket(new byte[8], 8);
        socket.receive(packet);
        assertThat(packet.getLength()).isOne();
        assertThat(packet.getData()[0]).isEqualTo((byte) expected);
        return packet.getSocketAddress();
    }
}
