package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimEndpoints;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.server.security.SecurityEvent;
import be.elevenways.zenit.server.security.SecurityEvents;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static be.elevenways.hohenheim.test.ProxyTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bans are enforced at the proxy even with nftables disabled: the dispatcher's early HTTP check refuses the client (403
 * before routing), the same {@code isBanned} union backs the TLS handshake gate (SniKeyManager is wired to
 * {@code dispatcher::isBanned}), and a TCP stream closes a banned client's new connection. The client IP is delivered
 * via the trusted-remote-proxy header pair, or claimed by the stream's own socket, so a loopback test socket can carry
 * a bannable public address.
 */
class BanEnforcementTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String KEY = "ban-enforce-test-key";
    private static boolean initialized = false;
    private ProxyServer proxy;

    @BeforeAll
    static void initRuntime() throws Exception {
        if (initialized) return;
        initialized = true;
        HohenheimEndpoints.init();
    }

    @AfterEach
    void cleanup() {
        if (proxy != null) {
            proxy.stop();
            proxy = null;
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of());
    }

    /** One connection through a stream: the client's end, and the end the app behind it accepted. */
    private record Relayed(Socket client, Socket app) implements AutoCloseable {

        static Relayed open(int port, ServerSocket app) throws IOException {
            Socket client = new Socket("127.0.0.1", port);
            Socket accepted = app.accept();
            accepted.setSoTimeout(5_000);
            return new Relayed(client, accepted);
        }

        /** @return the line the app reads after the client sent one, null when its connection already ended */
        @Nullable String carries(String line) throws IOException {
            this.client.getOutputStream().write((line + "\n").getBytes(StandardCharsets.US_ASCII));
            return new BufferedReader(new InputStreamReader(this.app.getInputStream(), StandardCharsets.US_ASCII))
                .readLine();
        }

        @Override
        public void close() throws IOException {
            this.client.close();
            this.app.close();
        }
    }

    /** Sends one datagram to ::1 from an address this machine does not have, which UDP lets any account do. */
    private static final String FORGED_DATAGRAM = """
        import socket, sys
        IPV6_FREEBIND = 78
        s = socket.socket(socket.AF_INET6, socket.SOCK_DGRAM)
        s.setsockopt(socket.IPPROTO_IPV6, IPV6_FREEBIND, 1)
        s.bind((sys.argv[1], 0))
        s.sendto(b"forged", ("::1", int(sys.argv[2])))
        """;

    /**
     * An address that opens a relayed stream port alone is looked up as a web visitor is, and one answer refuses it on
     * both ways in; an address of our own, a forged datagram's and one nobody could be asked about are refused nowhere.
     *
     * AIDEV-NOTE: the app accepts its connections in order and each carries a line of its own, so a refused client that
     * was dialled through after all would be the next one accepted, and that step's line would not arrive.
     */
    @Test
    void whatTheSpamServiceKnowsRefusesAnAddressThatOnlyOpensAStreamPort() throws Exception {
        String guesser = "203.0.113.210";
        String onTheWebFirst = "203.0.113.211";
        String neverBanned = "203.0.113.212";
        String unknown = "203.0.113.213";
        String afterTheOutage = "203.0.113.214";
        String local = "10.99.88.78";
        String forged = "2001:db8:21:21:0:0:0:9";
        AtomicReference<String> visitor = new AtomicReference<>(guesser);
        CountDownLatch answers = new CountDownLatch(1);
        List<String> neverBan = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of(KEY));
        int port = FreePorts.tcpAndUdp();
        int appPort = FreePorts.tcpAndUdp();
        int site = 0;
        try (ServerSocket app = new ServerSocket(appPort, 50, InetAddress.getLoopbackAddress());
             DatagramSocket appDatagrams = new DatagramSocket(appPort, InetAddress.getLoopbackAddress());
             FakeSpamservice shared = FakeSpamservice.start(Map.of())) {
            app.setSoTimeout(5_000);
            appDatagrams.setSoTimeout(5_000);
            for (String known : List.of(guesser, onTheWebFirst, neverBanned, afterTheOutage, local, forged)) {
                shared.reports(known, SecurityEventTypes.AUTH_LOGIN_FAILED, 45);
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of(neverBanned));
            proxy = startProxy();
            proxy.setStreamSocketsForTesting(() -> clientsFrom(visitor));
            site = StreamSiteRows.save("ban-enforcement-mail", "127.0.0.1",
                Map.of(String.valueOf(port), appPort + "/both"), true);
            proxy.reload();

            // 1. Its first connection is relayed while the spam service still thinks; the answer bans it, in words.
            shared.answersReputationAfter(answers);
            try (Relayed open = Relayed.open(port, app)) {
                untilAsked(shared, guesser);
                assertThat(open.carries("EHLO first")).as("step 1: THE ASSERTION, never held up")
                    .isEqualTo("EHLO first");
                assertThat(BanService.INSTANCE.isBanned(guesser)).as("step 1: no answer is no verdict").isFalse();
                answers.countDown();
                untilBanned(guesser);
                Row ban = BanService.INSTANCE.blockingNow(guesser).getFirst();
                assertThat(ban.get(BanModel.REASON)).as("step 1: why, as the list says it")
                    .isEqualTo("Reported to the spam service: 45 events (failed sign-ins)");

                // 2. Its next connection is closed and never reaches the app; the open one goes on, as one of the web.
                assertThat(isClosedAtOnce(port)).as("step 2: THE ASSERTION, refused at the stream").isTrue();
                assertThat(open.carries("NOOP")).as("step 2: the open connection").isEqualTo("NOOP");
            }
            assertThat(visit(guesser)).as("step 2: and on the web").contains("403");

            // 3. The other way around: looked up over a web request, refused at the stream.
            assertThat(visit(onTheWebFirst)).as("step 3: its first request").doesNotContain("403");
            untilBanned(onTheWebFirst);
            visitor.set(onTheWebFirst);
            assertThat(isClosedAtOnce(port)).as("step 3: THE ASSERTION, one answer for both").isTrue();

            // 4. Our own addresses, whatever is reported of them, and the source a datagram claims: relayed, never
            //    asked about. Lookups run one after the other, so once a later visitor was asked about, they were not.
            for (String ours : List.of(neverBanned, local)) {
                visitor.set(ours);
                try (Relayed relayed = Relayed.open(port, app)) {
                    assertThat(relayed.carries("EHLO " + ours)).as("step 4: %s", ours).isEqualTo("EHLO " + ours);
                }
            }
            Subprocess.of("python3", "-I", "-c", FORGED_DATAGRAM, forged, String.valueOf(port))
                .timeout(Duration.ofSeconds(5)).runChecked();
            DatagramPacket datagram = new DatagramPacket(new byte[16], 16);
            appDatagrams.receive(datagram);
            assertThat(new String(datagram.getData(), 0, datagram.getLength(), StandardCharsets.US_ASCII))
                .as("step 4: the datagram is relayed").isEqualTo("forged");
            visitor.set(unknown);
            try (Relayed relayed = Relayed.open(port, app)) {
                assertThat(relayed.carries("EHLO unknown")).as("step 4: nothing known").isEqualTo("EHLO unknown");
            }
            untilAsked(shared, unknown);
            assertThat(shared.asked()).as("step 4: THE ASSERTION, none of them asked about")
                .doesNotContain(neverBanned, local, forged);
            for (String free : List.of(neverBanned, local, forged, unknown)) {
                assertThat(BanService.INSTANCE.isBanned(free)).as("step 4: %s", free).isFalse();
            }

            // 5. The very address the datagram claimed, on a connection it really holds: its /64 is banned.
            visitor.set(forged);
            Relayed.open(port, app).close();
            untilBanned(forged);
            assertThat(isClosedAtOnce(port)).as("step 5: refused at the stream").isTrue();

            // 6. No spam service answers any more: whoever is not banned yet comes and goes.
            shared.stopAnswering();
            int dials = FakeSpamservice.GUARDS.size();
            visitor.set(afterTheOutage);
            try (Relayed relayed = Relayed.open(port, app)) {
                assertThat(relayed.carries("EHLO down")).as("step 6: its first").isEqualTo("EHLO down");
            }
            Poll.until("the lookup nobody answers", Duration.ofSeconds(5), Duration.ofMillis(10),
                () -> FakeSpamservice.GUARDS.stream().skip(dials).anyMatch(dial -> dial.contains("/v1/reputation")));
            try (Relayed relayed = Relayed.open(port, app)) {
                assertThat(relayed.carries("EHLO still down")).as("step 6: its next").isEqualTo("EHLO still down");
            }
            assertThat(BanService.INSTANCE.isBanned(afterTheOutage)).as("step 6: unknown is not bad").isFalse();
        } finally {
            answers.countDown();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, neverBan);
            if (site != 0) StreamSiteRows.switchTo(site, false);
            for (String banned : List.of(guesser, onTheWebFirst, forged)) {
                BanService.INSTANCE.blockingNow(banned).forEach(Models.get(BanModel.class)::delete);
            }
            BanService.INSTANCE.refreshCache();
        }
    }

    /** A stream's socket whose every client is said to come from the address named when it is accepted. */
    private static ServerSocket clientsFrom(AtomicReference<String> visitor) throws IOException {
        return new ServerSocket() {
            @Override
            public Socket accept() throws IOException {
                AtomicReference<String> from = new AtomicReference<>();
                Socket client = new Socket() {
                    @Override
                    public SocketAddress getRemoteSocketAddress() {
                        return new InetSocketAddress(from.get(), this.getPort());
                    }
                };
                this.implAccept(client);
                from.set(visitor.get());
                return client;
            }
        };
    }

    /** @return whether the stream closes a new connection unanswered; one it relays fails the read instead */
    private static boolean isClosedAtOnce(int port) throws IOException {
        try (Socket client = new Socket("127.0.0.1", port)) {
            client.setSoTimeout(5_000);
            return client.getInputStream().read() == -1;
        }
    }

    private String visit(String ip) throws Exception {
        return rawRequest(httpPort(proxy), "whatever.test", "/", "X-Hohenheim-Key: " + KEY, "X-Real-IP: " + ip);
    }

    private static void untilAsked(FakeSpamservice shared, String ip) {
        Poll.until("the spam service is asked about " + ip, Duration.ofSeconds(5), Duration.ofMillis(10),
            () -> shared.asked().contains(ip));
    }

    private static void untilBanned(String ip) {
        Poll.until(ip + " is banned", Duration.ofSeconds(5), Duration.ofMillis(10),
            () -> BanService.INSTANCE.isBanned(ip));
    }

    @Test
    void dbBanIsRefusedAtHttpAndClearedByLift() throws Exception {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of(KEY));
        proxy = startProxy();

        Row ban = BanService.INSTANCE.createBan("203.0.113.150", "test",
            BanModel.SOURCE_MANUAL, null, null);
        assertThat(proxy.getDispatcher().isBanned("203.0.113.150")).isTrue();

        String refused = rawRequest(httpPort(proxy), "whatever.test", "/",
            "X-Hohenheim-Key: " + KEY, "X-Real-IP: 203.0.113.150");
        assertThat(refused).contains("403");

        // A different client is not collateral.
        String allowed = rawRequest(httpPort(proxy), "whatever.test", "/",
            "X-Hohenheim-Key: " + KEY, "X-Real-IP: 203.0.113.151");
        assertThat(allowed).doesNotContain("403");

        BanService.INSTANCE.lift(ban, "test");
        assertThat(proxy.getDispatcher().isBanned("203.0.113.150")).isFalse();
        String afterLift = rawRequest(httpPort(proxy), "whatever.test", "/",
            "X-Hohenheim-Key: " + KEY, "X-Real-IP: 203.0.113.150");
        assertThat(afterLift).doesNotContain("403");
    }

    @Test
    void thresholdedDomainMissesReportThroughTheSecurityEventsFunnel() throws Exception {
        HohenheimSecurity.boot();   // installs the in-process SecurityEvents sink (idempotent)
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of(KEY));
        proxy = startProxy();

        // Domain misses must still travel the core funnel (that is what the
        // The manager-installed remote sink forwards to the local Spamservice;
        // storage itself remains Spamservice's job.
        java.util.List<SecurityEvent> captured =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        be.elevenways.zenit.server.security.SecurityEventSink sink = captured::add;
        SecurityEvents.addSink(sink);
        try {
            // Default DOMAIN_MISS_THRESHOLD is 5: the first 4 misses stay below
            // the reporting gate, the fifth (and later) report through the funnel.
            for (int i = 0; i < 6; i++) {
                rawRequest(httpPort(proxy), "miss-" + i + ".example", "/probe",
                    "X-Hohenheim-Key: " + KEY, "X-Real-IP: 203.0.113.170");
            }

            var misses = captured.stream()
                .filter(event -> "proxy.domain_miss".equals(event.type())
                    && "203.0.113.170".equals(event.remoteIp()))
                .toList();
            assertThat(misses).hasSize(2);
            assertThat(misses.get(0).detail()).containsEntry("path", "/probe");
        } finally {
            SecurityEvents.removeSink(sink);
        }
    }

    @Test
    void bannedIpStillGetsAcmeChallengesButNothingElse() throws Exception {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of(KEY));
        proxy = startProxy();

        proxy.getAcmeService().offerHttpChallenge("test-token-xyz",
            "test-token-xyz.key-auth", Set.of("renew.example"));
        Row ban = BanService.INSTANCE.createBan("203.0.113.190", "test",
            BanModel.SOURCE_MANUAL, null, null);
        try {
            // Cert renewal survives a mistaken ban: the challenge is served.
            String challenge = rawRequest(httpPort(proxy), "renew.example",
                "/.well-known/acme-challenge/test-token-xyz",
                "X-Hohenheim-Key: " + KEY, "X-Real-IP: 203.0.113.190");
            assertThat(challenge).contains("200");
            assertThat(challenge).contains("test-token-xyz.key-auth");

            // Everything else stays refused.
            String other = rawRequest(httpPort(proxy), "renew.example", "/anything",
                "X-Hohenheim-Key: " + KEY, "X-Real-IP: 203.0.113.190");
            assertThat(other).contains("403");
        } finally {
            BanService.INSTANCE.lift(ban, "test");
        }
    }

    @Test
    void enforcementComesOnlyFromBanRows() throws Exception {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of(KEY));
        proxy = startProxy();

        // A PROTECTED (private) IP asking for thirty names nobody serves is not
        // even scored, gets no ban row and is NOT refused at HTTP.
        for (int i = 0; i < 30; i++) {
            rawRequest(httpPort(proxy), "scan-" + i + ".example", "/",
                "X-Hohenheim-Key: " + KEY, "X-Real-IP: 10.99.88.77");
        }
        assertThat(HohenheimSecurity.scorer().scoreOf("10.99.88.77")).isZero();
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("10.99.88.77")).count()).isZero();
        assertThat(proxy.getDispatcher().isBanned("10.99.88.77")).isFalse();
        String stillServed = rawRequest(httpPort(proxy), "whatever.test", "/",
            "X-Hohenheim-Key: " + KEY, "X-Real-IP: 10.99.88.77");
        assertThat(stillServed).doesNotContain("403");

        // A PUBLIC IP over the threshold gets an auditable auto-ban row, and
        // THAT row is what refuses it.
        for (int i = 0; i < 30; i++) {
            rawRequest(httpPort(proxy), "scan-" + i + ".example", "/",
                "X-Hohenheim-Key: " + KEY, "X-Real-IP: 203.0.113.195");
        }
        // Auto-bans are written by BanService's background writer, off the I/O thread.
        BanService.INSTANCE.awaitPendingWrites();
        Row autoBan = Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("203.0.113.195"))
            .where(BanModel.ACTIVE.eq(true))
            .first();
        assertThat(autoBan).isNotNull();
        assertThat(autoBan.get(BanModel.SOURCE)).isEqualTo(BanModel.SOURCE_AUTO);
        assertThat(proxy.getDispatcher().isBanned("203.0.113.195")).isTrue();
        String refused = rawRequest(httpPort(proxy), "whatever.test", "/",
            "X-Hohenheim-Key: " + KEY, "X-Real-IP: 203.0.113.195");
        assertThat(refused).contains("403");

        BanService.INSTANCE.lift(autoBan, "test");
    }

    @Test
    void disabledEnforcementLetsBannedIpsThrough() throws Exception {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of(KEY));
        proxy = startProxy();
        BanService.INSTANCE.createBan("203.0.113.160", "test", BanModel.SOURCE_MANUAL, null, null);

        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, false);
        try {
            assertThat(proxy.getDispatcher().isBanned("203.0.113.160")).isFalse();
            String response = rawRequest(httpPort(proxy), "whatever.test", "/",
                "X-Hohenheim-Key: " + KEY, "X-Real-IP: 203.0.113.160");
            assertThat(response).doesNotContain("403");
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, true);
        }
    }
}
