package be.elevenways.hohenheim.test;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DevHandleModel;
import be.elevenways.hohenheim.model.ReleasedRouteClaimModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.upstream.kinds.DevNamespaceUpstreamKind;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.devtunnel.DevLeases;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.test.tls.FakeAcmeServer;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import be.elevenways.zenit.auth.model.ApiKeyModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.protoblast.common.http.HttpMethod;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.routing.EndpointRoute;
import be.elevenways.zenit.common.routing.WebSocketEndpoint;
import be.elevenways.zenit.common.websocket.WebSocketHandler;
import be.elevenways.zenit.common.websocket.WebSocketSession;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.server.devtunnel.DevTunnelClient;
import be.elevenways.zenit.server.devtunnel.TunnelMessage;
import be.elevenways.zenit.server.devtunnel.DevTunnelOpen;
import be.elevenways.zenit.server.setting.EnvSettingsSource;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.TextSink;
import be.elevenways.zenit.server.http.WebSocketRevalidator;
import be.elevenways.zenit.server.http.ZenitHttpServer;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end dev tunnel: a real zenit DevTunnelClient registers over the admin
 * server's WebSocket endpoint and requests entering the real proxy on the
 * wildcard dev domain are served by the client's local target, including
 * WebSocket upgrades and window-limited large bodies.
 */
class DevTunnelTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String TOKEN = "zdev_test_registration_token";
    private static final String BASE = "dev.example.test";

    /** How long a revoked tunnel may stay up: a fraction of the 15 s revalidation interval the tick would need. */
    private static final Duration REVOKED_TUNNEL_CLOSES_WITHIN = Duration.ofSeconds(5);

    private static boolean initialized = false;
    private static ZenitHttpServer adminServer;
    private static ProxyServer proxy;
    private static int adminPort;
    private static int proxyPort;

    private final List<DevTunnelClient> clients = new ArrayList<>();
    private final List<HttpServer> targets = new ArrayList<>();

    // A WS echo endpoint the tunneled TARGET server will serve (registries are global).
    @SuppressWarnings("unused")
    private static final WebSocketEndpoint TUNNEL_ECHO = WebSocketEndpoint.builder()
        .identifier(Identifier.of("hohenheim_test", "tunnel_echo"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("tunnel-echo").build())
        // A test echo target reached THROUGH the dev tunnel: deliberately open, declared so
        // now that the framework refuses an auth-less WebSocket endpoint by omission.
        .publiclyAccessible()
        .handler(session -> new EchoHandler(session))
        .build();

    private static final class EchoHandler implements WebSocketHandler {
        private final WebSocketSession session;
        EchoHandler(WebSocketSession session) { this.session = session; }
        @Override public void onTextMessage(String message) { session.sendText("echo:" + message); }
    }

    @BeforeAll
    static void boot() throws Exception {
        if (!initialized) {
            initialized = true;
            HohenheimEndpoints.init();
            // The discovered HohenheimHostWiring module installs the client script
            // location, every endpoint handler (including this endpoint's real
            // DevTunnelServerHandler factory) and both panels at the MODULES stage.
            // This test used to re-install the DEV_TUNNEL factory by hand because
            // production wired it after binding; nothing compensates any more.
        }

        createDevNamespace();

        adminServer = ServerZenitRuntime.createServer(0);
        adminServer.start();
        adminPort = adminServer.getPort();

        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTP_PORT, 0);
        proxy = new ProxyServer();
        proxy.start();
        proxyPort = ((InetSocketAddress) proxy.getHttpListenerInfo().getAddress()).getPort();
    }

    @AfterAll
    static void shutdown() {
        if (proxy != null) {
            proxy.stop();
            proxy = null;
        }
        if (adminServer != null) {
            adminServer.stop();
            adminServer = null;
        }
    }

    @AfterEach
    void cleanupClients() {
        for (DevTunnelClient client : clients) {
            client.stop();
        }
        clients.clear();
        for (HttpServer target : targets) {
            target.stop(0);
        }
        targets.clear();
    }

    private static void createDevNamespace() {
        var siteModel = Models.get(SiteModel.class);
        Row site = siteModel.createEmptyRow();
        site.set(SiteModel.NAME, "Dev namespace");
        site.set(SiteModel.SLUG, "dev-namespace");
        site.set(SiteModel.UPSTREAM_KIND, DevNamespaceUpstreamKind.ID.toString());
        site.set(SiteModel.SETTINGS, Map.of(DevNamespaceUpstreamKind.REGISTRATION_TOKEN_KEY, TOKEN));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        siteModel.save(site);

        var domainModel = Models.get(SiteDomainModel.class);
        Row domain = domainModel.createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
        domain.set(SiteDomainModel.HOSTNAME, "**." + BASE);
        domain.set(SiteDomainModel.MATCH_TYPE, "wildcard");
        domain.set(SiteDomainModel.FORCE_SSL, false);
        domainModel.save(domain);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private HttpServer startTarget(byte[] body, AtomicReference<Map<String, String>> headerCapture)
            throws Exception {
        HttpServer target = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0), 0);
        target.createContext("/", exchange -> {
            if (headerCapture != null) {
                headerCapture.set(Map.of(
                    "host", String.valueOf(exchange.getRequestHeaders().getFirst("Host")),
                    "proto", String.valueOf(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto")),
                    "for", String.valueOf(exchange.getRequestHeaders().getFirst("X-Forwarded-For"))));
            }
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        target.start();
        targets.add(target);
        return target;
    }

    private DevTunnelClient register(String name, String token, int localPort) throws Exception {
        DevTunnelClient client = new DevTunnelClient(
            "ws://127.0.0.1:" + adminPort + "/ws/dev-tunnel", token, name, localPort);
        clients.add(client);
        client.start();
        return client;
    }

    private static void awaitRegistered(DevTunnelClient client) {
        Poll.until("client registered", Duration.ofSeconds(10), Duration.ofMillis(20),
            client::isRegistered);
    }

    /** Raw HTTP GET through the proxy with an explicit Host header; returns status line + body. */
    private static String[] proxyGet(String host, String path) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", proxyPort)) {
            socket.setSoTimeout(15_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: " + host
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();

            ByteArrayOutputStream all = new ByteArrayOutputStream();
            socket.getInputStream().transferTo(all);
            String response = all.toString(StandardCharsets.UTF_8);
            int headerEnd = response.indexOf("\r\n\r\n");
            String statusLine = response.substring(0, response.indexOf("\r\n"));
            String body = headerEnd >= 0 ? response.substring(headerEnd + 4) : "";
            return new String[] {statusLine, body, response.substring(0, Math.max(headerEnd, 0))};
        }
    }

    // ------------------------------------------------------------------
    // Tests
    // ------------------------------------------------------------------

    @Test
    void registeredClientServesProxiedTraffic() throws Exception {
        AtomicReference<Map<String, String>> headers = new AtomicReference<>();
        HttpServer target = startTarget("served through the tunnel".getBytes(StandardCharsets.UTF_8), headers);

        DevTunnelClient client = register("site1", TOKEN, target.getAddress().getPort());
        awaitRegistered(client);
        assertThat(client.getPublicOrigin()).isEqualTo("https://site1." + BASE);

        String[] response = proxyGet("site1." + BASE, "/hello");
        assertThat(response[0]).contains("200");
        assertThat(response[1]).isEqualTo("served through the tunnel");

        // The dev server must see it is behind an HTTP(S)-terminating proxy.
        assertThat(headers.get()).isNotNull();
        assertThat(headers.get().get("host")).isEqualTo("site1." + BASE);
        assertThat(headers.get().get("proto")).isNotEqualTo("null");
        assertThat(headers.get().get("for")).isNotEqualTo("null");

        // Keep-alive reuse: a second request over the same tunnel must work too.
        String[] second = proxyGet("site1." + BASE, "/again");
        assertThat(second[0]).contains("200");
        assertThat(second[1]).isEqualTo("served through the tunnel");
    }

    /** An unclaimed name answers the localized offline page, whose document title is its plain words. */
    @Test
    void unclaimedNameRendersTheOfflinePage() throws Exception {
        // 1. Nothing serves the name: 503, naming it.
        String[] response = proxyGet("nothing-here." + BASE, "/");
        assertThat(response[0]).as("step 1: offline").contains("503");
        assertThat(response[1]).as("step 1: naming it").contains("nothing-here");

        // 2. The <title> holds text only: the status and the title's words, never the element they render as.
        Matcher title = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(response[1]);
        assertThat(title.find()).as("step 2: a title (%s)", response[1]).isTrue();
        assertThat(title.group(1)).as("step 2: its plain words").isEqualTo("503 - Dev site offline");
    }

    @Test
    void nestedSubdomainsAreNotClaimableNames() throws Exception {
        HttpServer target = startTarget("x".getBytes(StandardCharsets.UTF_8), null);
        DevTunnelClient client = register("nested", TOKEN, target.getAddress().getPort());
        awaitRegistered(client);

        // deeper.nested.<base> matches the wildcard route but is not a single label.
        String[] response = proxyGet("deeper.nested." + BASE, "/");
        assertThat(response[0]).contains("503");
    }

    /**
     * A wrong token is refused by the server, observed as the refusal itself rather than as
     * the absence of a registration after a fixed wait.
     *
     * AIDEV-NOTE: this used to start a DevTunnelClient and sleep 2 s before asserting it was
     * not registered, which passed on a slow scheduler without the register frame ever having
     * been judged. It now speaks the protocol on a raw WebSocket and waits for the server's
     * own answer: an error frame naming the token, then the close.
     */
    @Test
    void invalidTokenNeverRegisters() throws Exception {
        CompletableFuture<String> firstText = new CompletableFuture<>();
        CompletableFuture<Integer> closed = new CompletableFuture<>();
        WebSocket.Listener listener = new WebSocket.Listener() {
            @Override
            public void onOpen(WebSocket ws) {
                ws.sendText(Zenit.DRY.stringify(TunnelMessage.register("badtoken", "wrong-token")), true);
                ws.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                firstText.complete(data.toString());
                ws.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                closed.complete(statusCode);
                return null;
            }

            @Override
            public void onError(WebSocket ws, Throwable error) {
                closed.completeExceptionally(error);
            }
        };
        WebSocket socket = HttpClient.newHttpClient().newWebSocketBuilder()
            .buildAsync(URI.create("ws://127.0.0.1:" + adminPort + "/ws/dev-tunnel"), listener)
            .get(10, TimeUnit.SECONDS);
        try {
            // 1. The server answers the register frame with a refusal naming the token.
            Object answer = Zenit.DRY.parse(firstText.get(10, TimeUnit.SECONDS));
            assertThat(answer).as("step 1: the answer is a tunnel control message")
                .isInstanceOf(TunnelMessage.class);
            TunnelMessage refusal = (TunnelMessage) answer;
            assertThat(refusal.getType()).as("step 1: it is an error, not a registration")
                .isEqualTo(TunnelMessage.ERROR);
            assertThat(refusal.getMessage()).as("step 1: naming the bad token")
                .isEqualTo("invalid token");

            // 2. And closes the connection: the refusal is final, not a pending state.
            assertThat(closed.get(10, TimeUnit.SECONDS))
                .as("step 2: the server closed the refused connection").isNotNull();
        } finally {
            socket.abort();
        }

        // 3. Nothing was claimed, so the name still renders the offline page.
        String[] response = proxyGet("badtoken." + BASE, "/");
        assertThat(response[0]).as("step 3: the unclaimed name is offline").contains("503");
    }

    @Test
    void newerRegistrationReplacesTheOlder() throws Exception {
        HttpServer targetA = startTarget("from A".getBytes(StandardCharsets.UTF_8), null);
        HttpServer targetB = startTarget("from B".getBytes(StandardCharsets.UTF_8), null);

        DevTunnelClient first = register("shared", TOKEN, targetA.getAddress().getPort());
        awaitRegistered(first);

        DevTunnelClient second = register("shared", TOKEN, targetB.getAddress().getPort());
        awaitRegistered(second);

        String[] response = proxyGet("shared." + BASE, "/");
        assertThat(response[0]).contains("200");
        assertThat(response[1]).isEqualTo("from B");
    }

    /**
     * Dev-tunnel names are DELIBERATELY exempt from the released-claim quarantine, and this
     * pins the reason rather than the intention: a claimed name never becomes a route claim
     * at all. It is resolved per request against the in-memory lease registry under ONE
     * admin-authored wildcard row, so there is no claim key to release, nothing to ledger
     * and nothing for the quarantine to read.
     *
     * DECISION (2026-08-06): leaving it that way is correct for the threat the quarantine
     * exists for. Subdomain takeover needs a pointer from a zone we do NOT host; every dev
     * label resolves through the namespace's own wildcard, which one operator authored and
     * which IS quarantined normally when released. And every claimant of a namespace holds
     * the same per-site registration token, so they are one trust unit already -- the
     * handover this test performs is the documented "newest dev server wins", not a
     * cross-tenant seizure. Personal keys (2026-12-01) keep it so: a person's key registers only under his OWN
     * namespace (*.handle.base, one per account), so every claimant of a name there is that one person again.
     */
    @Test
    void devTunnelNamesNeverBecomeRouteClaimsSoTheQuarantineCannotApply() throws Exception {
        var domains = Models.get(SiteDomainModel.class);
        var ledger = Models.get(ReleasedRouteClaimModel.class);
        long domainRowsBefore = domains.find().count();
        long ledgerRowsBefore = ledger.find().count();

        // 1. One developer claims a name and is served on it.
        HttpServer first = startTarget("from the first dev".getBytes(StandardCharsets.UTF_8), null);
        DevTunnelClient owner = register("handover", TOKEN, first.getAddress().getPort());
        awaitRegistered(owner);
        assertThat(proxyGet("handover." + BASE, "/")[1])
            .as("step 1: the claimed name is served").isEqualTo("from the first dev");

        // 2. The claim wrote NO domain row and NO ledger row: there is no claim key here
        //    for a quarantine to be about.
        assertThat(domains.find().count())
            .as("step 2: claiming a dev name writes no site_domains row")
            .isEqualTo(domainRowsBefore);
        assertThat(domains.find().where(SiteDomainModel.HOSTNAME.eq("handover." + BASE)).all())
            .as("step 2: specifically none for the claimed name").isEmpty();

        // 3. The developer goes away and a DIFFERENT one takes the same name. It is served
        //    immediately -- no quarantine, by design, and nothing is ledgered by the
        //    handover either.
        owner.stop();
        HttpServer second = startTarget("from the next dev".getBytes(StandardCharsets.UTF_8), null);
        DevTunnelClient successor = register("handover", TOKEN, second.getAddress().getPort());
        awaitRegistered(successor);
        assertThat(proxyGet("handover." + BASE, "/")[1])
            .as("step 3: the next developer takes the name straight over")
            .isEqualTo("from the next dev");
        assertThat(ledger.find().count())
            .as("step 3: and the handover ledgered nothing").isEqualTo(ledgerRowsBefore);

        // 4. The namespace's own wildcard row, by contrast, IS an ordinary route claim --
        //    that is the row the quarantine covers when a dev namespace is torn down.
        Row wildcard = domains.find()
            .where(SiteDomainModel.HOSTNAME.eq("**." + BASE)).first();
        assertThat(wildcard).as("step 4: the namespace wildcard is a real domain row").isNotNull();
        assertThat((String) wildcard.get(SiteDomainModel.LIVE_ROUTE_KEY))
            .as("step 4: holding a real live route claim").isNotNull();
    }

    @Test
    void largeBodyFlowsThroughTheCreditWindow() throws Exception {
        byte[] body = new byte[3 * 1024 * 1024];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) (i % 249);
        }
        HttpServer target = startTarget(body, null);
        DevTunnelClient client = register("bigbody", TOKEN, target.getAddress().getPort());
        awaitRegistered(client);

        try (Socket socket = new Socket("127.0.0.1", proxyPort)) {
            socket.setSoTimeout(30_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /big HTTP/1.1\r\nHost: bigbody." + BASE
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();

            ByteArrayOutputStream all = new ByteArrayOutputStream();
            socket.getInputStream().transferTo(all);
            byte[] response = all.toByteArray();
            int headerEnd = indexOfDoubleCrlf(response);
            assertThat(headerEnd).isGreaterThan(0);
            byte[] received = java.util.Arrays.copyOfRange(response, headerEnd, response.length);
            assertThat(received).isEqualTo(body);
        }
    }

    /**
     * A person's projects get names of their own under his handle, signed in by his personal key: the namespace is
     * made on his first registration, another person gets another handle, revoking or re-scoping the key closes his
     * tunnels at once, the cap holds, and the namespace token keeps serving the namespace that belongs to nobody.
     */
    @Test
    void aPersonsProjectGetsItsOwnName() throws Exception {
        String base = "people.example.test";
        UUID roel = ApiSupport.user("roel@dev-tunnel.test", "Roel");
        UUID matthias = ApiSupport.user("matthias@dev-tunnel.test", "Matthias");
        for (UUID person : List.of(roel, matthias)) {
            GrantService.createDirectGrant(GrantSubjectType.USER, person, HohenheimAccess.DEV_TUNNEL.value(), true);
        }
        ApiKeyService.CreatedKey roelKey = ApiKeyService.create(roel, "roel-dev",
            List.of(HohenheimAccess.DEV_TUNNEL.value()), null);
        ApiKeyService.CreatedKey matthiasCreated = ApiKeyService.create(matthias, "matthias-dev",
            List.of(HohenheimAccess.DEV_TUNNEL.value()), null);
        String matthiasKey = matthiasCreated.plaintext();
        HttpServer roelFolio = startTarget("roel's folio".getBytes(StandardCharsets.UTF_8), null);
        HttpServer matthiasFolio = startTarget("matthias' folio".getBytes(StandardCharsets.UTF_8), null);
        try {
            // 1. No base domain is set: the key registration is refused saying so, and nothing is made.
            TunnelMessage off = firstAnswer(roelKey.plaintext(), TunnelMessage.register("folio", null));
            assertThat(off.getType()).as("step 1: an error").isEqualTo(TunnelMessage.ERROR);
            assertThat(off.getMessage()).as("step 1: naming the setting")
                .isEqualTo("Personal dev namespaces are off: no dev base hostname is configured"
                    + " (hohenheim.dev.base_domain)");
            assertThat(Models.get(DevHandleModel.class).find().where(DevHandleModel.ACCOUNT_ID.eq(roel)).first())
                .as("step 1: no handle was taken").isNull();

            // 2. With the base set (its zone published by the operator's DNS hook), the first registration makes
            //    Roel's namespace, owned by him, and his project is served at folio.roel.<base>.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dev.BASE_DOMAIN, base);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_HOOK_COMMAND, "/bin/true");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, false);
            DevTunnelClient roelClient = registerWithKey("folio", roelKey.plaintext(),
                roelFolio.getAddress().getPort());
            awaitRegistered(roelClient);
            // The namespace site was made after this test's own proxy started: production's proxy rebuilds its routes
            // after the commit (ProxyReloadHooks reloads the process's proxy), this test's stands apart.
            proxy.reload();
            assertThat(roelClient.getPublicOrigin()).as("step 2: the public origin")
                .isEqualTo("https://folio.roel." + base);
            assertThat(proxyGet("folio.roel." + base, "/")[1]).as("step 2: a request reaches his app")
                .isEqualTo("roel's folio");
            Row handle = Models.get(DevHandleModel.class).find().where(DevHandleModel.ACCOUNT_ID.eq(roel)).first();
            assertThat(handle.get(DevHandleModel.HANDLE)).as("step 2: his handle, from his name").isEqualTo("roel");
            int roelSite = handle.get(DevHandleModel.SITE_ID);
            assertThat(Models.get(SiteDomainModel.class).findBySiteId(roelSite).stream()
                .map(domain -> (String) domain.get(SiteDomainModel.HOSTNAME)).toList())
                .as("step 2: his namespace's one wildcard").containsExactly("*.roel." + base);
            assertThat(HohenheimAccess.manageSubjectsOf(roelSite)).as("step 2: owned by him")
                .containsExactly(new SubjectTag(GrantSubjectType.USER, roel).token());

            // 3. Matthias gets his own handle: the same project name is his under it, and Roel's stays Roel's.
            DevTunnelClient matthiasClient = registerWithKey("folio", matthiasKey,
                matthiasFolio.getAddress().getPort());
            awaitRegistered(matthiasClient);
            proxy.reload();
            assertThat(matthiasClient.getPublicOrigin()).as("step 3: under his own handle")
                .isEqualTo("https://folio.matthias." + base);
            assertThat(proxyGet("folio.matthias." + base, "/")[1]).as("step 3: his app")
                .isEqualTo("matthias' folio");
            assertThat(proxyGet("folio.roel." + base, "/")[1]).as("step 3: Roel's name was not taken over")
                .isEqualTo("roel's folio");

            // 4. Roel's key is revoked: his live tunnel closes at once, not at the next revalidation tick.
            ApiKeyService.revoke(roel, roelKey.row().get(ApiKeyModel.ID));
            awaitOffline("step 4: a revoked key closes the live tunnel at once", "folio.roel." + base);
            assertThat(proxyGet("folio.matthias." + base, "/")[1]).as("step 4: Matthias is still served")
                .isEqualTo("matthias' folio");

            // 5. The cap: with one name allowed, a second name of Matthias is refused while folio is live.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dev.NAMES_PER_ACCOUNT, 1);
            TunnelMessage capped = firstAnswer(matthiasKey, TunnelMessage.register("shop", null));
            assertThat(capped.getMessage()).as("step 5: refused at the cap")
                .isEqualTo("Your dev namespace already serves 1 names, its maximum: release one first");
            assertThat(proxyGet("shop.matthias." + base, "/")[0]).as("step 5: nothing serves it").contains("503");

            // 6. The namespace token still serves the namespace that belongs to nobody.
            HttpServer unowned = startTarget("unowned".getBytes(StandardCharsets.UTF_8), null);
            DevTunnelClient tokenClient = register("site6", TOKEN, unowned.getAddress().getPort());
            awaitRegistered(tokenClient);
            assertThat(tokenClient.getPublicOrigin()).as("step 6: under the unowned wildcard")
                .isEqualTo("https://site6." + BASE);
            assertThat(proxyGet("site6." + BASE, "/")[1]).as("step 6: served").isEqualTo("unowned");

            // 7. Matthias' key is re-scoped away from the dev tunnel: his live tunnel closes at once, and the key,
            //    signing in under its new scopes, opens it no more.
            Row matthiasRow = Models.get(ApiKeyModel.class).find()
                .where(ApiKeyModel.ID.eq(matthiasCreated.row().get(ApiKeyModel.ID))).first();
            matthiasRow.set(ApiKeyModel.SCOPES, List.of(HohenheimAccess.FILES_ALL.value()));
            Models.get(ApiKeyModel.class).save(matthiasRow);
            awaitOffline("step 7: a re-scoped key closes the live tunnel at once", "folio.matthias." + base);
            TunnelMessage narrowed = firstAnswer(matthiasKey, TunnelMessage.register("folio", null));
            assertThat(narrowed.getMessage()).as("step 7: refused naming the permission")
                .contains(HohenheimAccess.DEV_TUNNEL.value());
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dev.BASE_DOMAIN, null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dev.NAMES_PER_ACCOUNT, null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_HOOK_COMMAND, null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, null);
        }
    }

    /**
     * zenit's DevTunnelOpen as its own process, as {@code zenit-dev tunnel open} starts it: a bare JVM with no Zenit
     * runtime booted, the key in its environment only, puts a name in front of a local server that is no Zenit app.
     */
    @Test
    void anyProgramIsServedByTheEntryPointRunningAsItsOwnProcess() throws Exception {
        String base = "plain.example.test";
        String scope = HohenheimAccess.DEV_TUNNEL.value();
        UUID petra = ApiSupport.user("petra@dev-tunnel.test", "Petra");
        GrantService.createDirectGrant(GrantSubjectType.USER, petra, scope, true);
        String key = ApiKeyService.create(petra, "petra-dev", List.of(scope), null).plaintext();
        String narrowKey = ApiKeyService.create(petra, "petra-files", List.of(HohenheimAccess.FILES_ALL.value()), null)
            .plaintext();
        List<String> printed = new CopyOnWriteArrayList<>();
        try {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dev.BASE_DOMAIN, base);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_HOOK_COMMAND, "/bin/true");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, false);

            // 1. A plain JDK HTTP server, no Zenit app, answers a known body on a free port.
            int port = startTarget("a plain program".getBytes(StandardCharsets.UTF_8), null).getAddress().getPort();

            // 2. The entry point runs as its own JVM, the key in its environment and not in its arguments; its first
            //    stdout line is the registered line with the public origin under her handle.
            List<String> out = new CopyOnWriteArrayList<>();
            List<String> err = new CopyOnWriteArrayList<>();
            RunningProcess open = openProcess(key, port, out, err).start();
            try {
                assertThat(open.command()).as("step 2: the key is no argument").noneMatch(arg -> arg.contains(key));
                Poll.until("step 2: a stdout line or the end", Duration.ofSeconds(20), Duration.ofMillis(50),
                    () -> !out.isEmpty() || !open.isAlive());
                assertThat(out).as("step 2: a stdout line (stderr: %s)", err).isNotEmpty();
                Map<?, ?> registered = slog(out.getFirst());
                assertThat(registered.get("type")).as("step 2: the registered line")
                    .isEqualTo(DevTunnelClient.REGISTERED_EVENT);
                assertThat(registered.get("origin")).as("step 2: its public origin")
                    .isEqualTo("https://open.petra." + base);

                // 3. A request to that origin through the proxy is answered by the plain server.
                proxy.reload();
                assertThat(proxyGet("open.petra." + base, "/")[1]).as("step 3: the plain program's body")
                    .isEqualTo("a plain program");
                assertThat(api(key, "/api/v1/dev/names", null).body()).as("step 3: her one live name")
                    .contains("\"name\":\"open\"").contains("\"live\":1");

                // 4. Stopped as Ctrl-C stops it (a SIGTERM, with the entry point's own stop wait as grace): it exits 0
                //    and the owner's names read shows the name gone.
                open.stop();
                ProcessOutcome stopped = open.await(Duration.ofSeconds(15));
                assertThat(stopped.exitCode()).as("step 4: exits 0 (%s; stderr: %s)", stopped.describe(), err)
                    .isEqualTo(0);
                Poll.until("step 4: the owner's names read shows it gone", REVOKED_TUNNEL_CLOSES_WITHIN,
                    Duration.ofMillis(50), () -> namesOf(key).contains("\"live\":0"));
                assertThat(namesOf(key)).as("step 4: no name open").doesNotContain("\"name\":\"open\"");
                awaitOffline("step 4: nothing serves the name", "open.petra." + base);
            } finally {
                open.close();
                printed.addAll(out);
                printed.addAll(err);
            }

            // 5. Started with a key of hers that lacks the scope: it exits 1, its last stdout line is the refusal in
            //    the server's own words, and no line it printed holds either key.
            String words = firstAnswer(narrowKey, TunnelMessage.register("open", null)).getMessage();
            assertThat(words).as("step 5: the server's words name the permission").contains(scope);
            List<String> refusedOut = new CopyOnWriteArrayList<>();
            List<String> refusedErr = new CopyOnWriteArrayList<>();
            ProcessOutcome refused = openProcess(narrowKey, port, refusedOut, refusedErr)
                .timeout(Duration.ofSeconds(20)).run();
            printed.addAll(refusedOut);
            printed.addAll(refusedErr);
            assertThat(refused.exitCode()).as("step 5: exits 1 (%s; stderr: %s)", refused.describe(), refusedErr)
                .isEqualTo(1);
            assertThat(refusedOut).as("step 5: a stdout line").isNotEmpty();
            Map<?, ?> ending = slog(refusedOut.getLast());
            assertThat(ending.get("type")).as("step 5: the refused line").isEqualTo(DevTunnelClient.REFUSED_EVENT);
            assertThat(ending.get("message")).as("step 5: in the server's words").isEqualTo(words);
            assertThat(printed).as("step 5: no printed line holds a key")
                .noneMatch(line -> line.contains(key) || line.contains(narrowKey));
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dev.BASE_DOMAIN, null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_HOOK_COMMAND, null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, null);
        }
    }

    /** DevTunnelOpen as its own JVM for the name {@code open}, the key and url in the environment zenit-dev hands it. */
    private static Subprocess openProcess(String key, int port, List<String> out, List<String> err) {
        return Subprocess.ofJavaMain(DevTunnelOpen.class, "--port", String.valueOf(port), "--name", "open")
            .environment(variableOf(ServerSettings.DevTunnel.URL), "ws://127.0.0.1:" + adminPort + "/ws/dev-tunnel")
            .environment(variableOf(ServerSettings.DevTunnel.KEY), key)
            .environment(variableOf(ServerSettings.DevTunnel.TOKEN), null)
            .stopGrace(Duration.ofSeconds(15))
            .stdoutTo(TextSink.lines(StandardCharsets.UTF_8, 8192, out::add))
            .stderrTo(TextSink.lines(StandardCharsets.UTF_8, 8192, err::add));
    }

    private static String variableOf(SettingDefinition<?> setting) {
        return EnvSettingsSource.variableFor(ServerZenitRuntime.ENV_PREFIX, setting);
    }

    /** @return the fields of one {@code §§slog§§} machine line */
    private static Map<?, ?> slog(String line) {
        String prefix = "§§slog§§";
        assertThat(line).as("a machine line").startsWith(prefix);
        return Zenit.DRY.fromJson(line.substring(prefix.length()), Map.class);
    }

    private static String namesOf(String key) {
        try {
            return api(key, "/api/v1/dev/names", null).body();
        } catch (Exception unreachable) {
            throw new IllegalStateException("the names read did not answer", unreachable);
        }
    }

    /**
     * A person's namespace over its REST API and its DNS: the ensure writes (or adopts) the wildcard's address row in
     * the base's zone this server serves, refuses in words while the server declares no address, repairs a missing
     * row, and places the wildcard's certificate order once; a key without the scope is refused on every route, a
     * taken handle is refused by name, a handle change moves the row, the site's name, the certificate and the live
     * name and retires the old certificate, a token never registers under a person's namespace, a release ends a name,
     * a changed base closes the live tunnels at once, a deleted namespace takes its row, and no order is left running.
     */
    @Test
    void aPersonsNamespaceIsPublishedOrderedAndManagedOverItsApi() throws Exception {
        String base = "crew.example.test";
        String scope = HohenheimAccess.DEV_TUNNEL.value();
        UUID ines = ApiSupport.user("ines@dev-tunnel.test", "Ines");
        UUID jonas = ApiSupport.user("jonas@dev-tunnel.test", "Jonas");
        for (UUID person : List.of(ines, jonas)) {
            GrantService.createDirectGrant(GrantSubjectType.USER, person, scope, true);
        }
        String inesKey = ApiKeyService.create(ines, "ines-dev", List.of(scope), null).plaintext();
        String narrowKey = ApiKeyService.create(ines, "ines-files", List.of(HohenheimAccess.FILES_ALL.value()), null)
            .plaintext();
        String jonasKey = ApiKeyService.create(jonas, "jonas-dev", List.of(scope), null).plaintext();
        int zone = DnsFixtures.createZone(base);
        DnsZoneStore.INSTANCE.reload();
        var servers = Models.get(HostModel.class);
        Row local = servers.findById(HostModel.localHostId());
        String declaredV4 = local.get(HostModel.PUBLIC_IPV4);
        String declaredV6 = local.get(HostModel.PUBLIC_IPV6);
        local.set(HostModel.PUBLIC_IPV4, null);
        local.set(HostModel.PUBLIC_IPV6, null);
        servers.save(local);
        String savedDirectory = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL);
        String savedEmail = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL);
        Integer savedPropagation = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS);
        ProxyServer adoptedBefore = ServerMain.getProxyServer();
        HttpServer target = startTarget("ines' app".getBytes(StandardCharsets.UTF_8), null);
        try (FakeAcmeServer ca = new FakeAcmeServer()) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dev.BASE_DOMAIN, base);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, ca.directoryUrl());
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL, "acme-test@example.com");
            // This test runs no DNS server, so hosted DNS-01 cannot publish: the operator's hook does. The order is
            // placed through the proxy this test runs, as a server places it through its own.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_HOOK_COMMAND, "/bin/true");
            // The hook answers at once here: an order waiting out the default propagation (30 s) would outlive the
            // class's database, which closes at the class's end while the runtime runs on.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS, 0);
            ServerMain.adoptProxyServer(proxy);

            // 1. A key of hers without the dev tunnel's scope is refused on every route of the API; nothing is made.
            for (HttpResponse<String> refused : List.of(api(narrowKey, "/api/v1/dev/namespace", ""),
                    api(narrowKey, "/api/v1/dev/names", null),
                    api(narrowKey, "/api/v1/dev/names/release", ApiSupport.form("name", "app")),
                    api(narrowKey, "/api/v1/dev/handle", ApiSupport.form("handle", "ines")))) {
                assertThat(refused.statusCode()).as("step 1: %s refused (%s)", refused.request().uri().getPath(),
                    refused.body()).isEqualTo(403);
            }
            assertThat(handleRowOf(ines)).as("step 1: no handle was taken").isNull();
            //    Nor is her own key while this server declares no public address and no record answers her wildcard:
            //    the zone is served here, so the words name the zone and the host to declare the address on.
            HttpResponse<String> unaddressed = api(inesKey, "/api/v1/dev/namespace", "");
            assertThat(unaddressed.statusCode()).as("step 1: refused (%s)", unaddressed.body()).isEqualTo(422);
            assertThat(unaddressed.body()).as("step 1: naming the zone and the host").contains("*.ines." + base
                + " cannot be published in the domain " + base + ": this server declares no public address. Set the"
                + " public IPv4 or IPv6 of the server " + local.get(HostModel.NAME) + " first");
            assertThat(handleRowOf(ines)).as("step 1: still no handle taken").isNull();
            local.set(HostModel.PUBLIC_IPV4, "203.0.113.20");
            servers.save(local);

            // 2. With the address declared, her own key makes her namespace, *.ines.<base>. The zone this server serves
            //    already holds an identical hand-written *.ines A row: it is adopted (attributed to her namespace
            //    site, so it moves and goes with it), not doubled, and the answer says so. Her wildcard's certificate
            //    is ordered once, by DNS-01 through the publisher that could publish (the hook: no DNS server runs
            //    here). Asked again after its row went missing (a namespace made before it had one), the standing
            //    namespace writes the row again and orders no more. The order is awaited until it ends, before step 4
            //    moves the handle: it is judged in the background after the ensure commits, an order judged after the
            //    move is rightly refused as a name this server no longer serves, and a pending one is not retired.
            int handWritten = DnsFixtures.record(zone, "*.ines", DnsRecordModel.TYPE_A, "203.0.113.20");
            HttpResponse<String> ensured = api(inesKey, "/api/v1/dev/namespace", "");
            assertThat(ensured.statusCode()).as("step 2: made (%s)", ensured.body()).isEqualTo(200);
            assertThat(ensured.body()).as("step 2: her handle").contains("\"handle\":\"ines\"");
            assertThat(ensured.body()).as("step 2: the adoption told")
                .contains("The hand-written record *.ines A 203.0.113.20 in the domain " + base
                    + " is now your dev namespace");
            assertThat(ensured.body()).as("step 2: what the wildcard answers, told")
                .contains("\"*.ines." + base + " answers 203.0.113.20 from the domain " + base
                    + ", which this server serves\"");
            int site = handleRowOf(ines).get(DevHandleModel.SITE_ID);
            assertThat(addressRows(zone)).as("step 2: one address row, attributed to her site")
                .containsExactly("*.ines|A|203.0.113.20|" + SiteModel.MODEL_ID + "#" + site);
            assertThat(rowsNamed(zone, "*.ines")).as("step 2: the hand-written row itself, adopted, not doubled")
                .containsExactly(handWritten + "|A|203.0.113.20|" + GeneratedDnsRecords.SOURCE_DEV_NAMESPACE);
            Poll.until("step 2: the order was placed", Duration.ofSeconds(10), Duration.ofMillis(50),
                () -> !certificates("*.ines." + base).isEmpty());
            GeneratedDnsRecords.sweeping(() -> Models.get(DnsRecordModel.class).delete(handWritten));
            assertThat(addressRows(zone)).as("step 2: her row is gone").isEmpty();
            assertThat(api(inesKey, "/api/v1/dev/namespace", "").statusCode()).as("step 2: ensured again")
                .isEqualTo(200);
            assertThat(addressRows(zone)).as("step 2: the standing namespace wrote its row again")
                .containsExactly("*.ines|A|203.0.113.20|" + SiteModel.MODEL_ID + "#" + site);
            List<Row> orders = certificates("*.ines." + base);
            assertThat(orders).as("step 2: the one order").hasSize(1);
            assertThat((String) orders.getFirst().get(CertificateModel.CHALLENGE_TYPE)).as("step 2: DNS-01")
                .isEqualTo(CertificateModel.CHALLENGE_DNS);
            assertThat((String) orders.getFirst().get(CertificateModel.DNS_PUBLISHER)).as("step 2: through the hook")
                .isEqualTo(CertificateModel.DNS_PUBLISHER_COMMAND);
            Poll.until("step 2: the order ended", Duration.ofSeconds(10), Duration.ofMillis(50),
                () -> certificates("*.ines." + base).stream().noneMatch(order ->
                    CertificateModel.STATUS_PENDING.equals(order.get(CertificateModel.STATUS))));

            // 3. Jonas asks for her handle: refused naming it, and nothing is taken for him.
            HttpResponse<String> taken = api(jonasKey, "/api/v1/dev/handle", ApiSupport.form("handle", "ines"));
            assertThat(taken.statusCode()).as("step 3: refused (%s)", taken.body()).isEqualTo(422);
            assertThat(taken.body()).as("step 3: naming the handle").contains("The dev handle ines is someone");
            assertThat(handleRowOf(jonas)).as("step 3: nothing taken for him").isNull();

            // 4. Her project goes live, then she changes her handle: the tunnel under the old handle closes and its
            //    client, registering again, is the one live name under the new handle; the address row moves to the
            //    new name and none is left at the old, her site is named after the new handle, the new wildcard's
            //    certificate carries that name, and the old wildcard's certificate, which nothing uses any more, is
            //    retired by the orphan rule.
            DevTunnelClient app = registerWithKey("app", inesKey, target.getAddress().getPort());
            awaitRegistered(app);
            proxy.reload();
            assertThat(proxyGet("app.ines." + base, "/")[1]).as("step 4: served").isEqualTo("ines' app");
            assertThat(api(inesKey, "/api/v1/dev/names", null).body()).as("step 4: her one live name")
                .contains("\"name\":\"app\"").contains("\"live\":1");
            HttpResponse<String> moved = api(inesKey, "/api/v1/dev/handle", ApiSupport.form("handle", "inez"));
            assertThat(moved.statusCode()).as("step 4: moved (%s)", moved.body()).isEqualTo(200);
            Poll.until("step 4: the client follows under the new handle", Duration.ofSeconds(10),
                Duration.ofMillis(50), () -> ("https://app.inez." + base).equals(app.getPublicOrigin())
                    && app.isRegistered());
            proxy.reload();
            assertThat(DevLeases.forSite(site)).as("step 4: one live name, under the new handle")
                .extracting(lease -> lease.getOrigin()).containsExactly("https://app.inez." + base);
            assertThat(proxyGet("app.inez." + base, "/")[1]).as("step 4: served there").isEqualTo("ines' app");
            assertThat(proxyGet("app.ines." + base, "/")[1]).as("step 4: and no more under the old handle")
                .isNotEqualTo("ines' app");
            assertThat(addressRows(zone)).as("step 4: the address row moved with the handle")
                .containsExactly("*.inez|A|203.0.113.20|" + SiteModel.MODEL_ID + "#" + site);
            assertThat(rowsNamed(zone, "*.ines")).as("step 4: nothing answers the old name").isEmpty();
            Row renamed = Models.get(SiteModel.class).find().noCache().where(SiteModel.ID.eq(site)).first();
            assertThat((String) renamed.get(SiteModel.NAME)).as("step 4: the site's name follows")
                .isEqualTo("Dev namespace inez");
            assertThat((String) renamed.get(SiteModel.SLUG)).as("step 4: and its slug")
                .isEqualTo("dev-namespace-inez");
            Poll.until("step 4: the new wildcard's order was placed", Duration.ofSeconds(10), Duration.ofMillis(50),
                () -> !certificates("*.inez." + base).isEmpty());
            assertThat(certificates("*.inez." + base)).as("step 4: named after the new handle")
                .extracting(order -> (String) order.get(CertificateModel.NICE_NAME))
                .containsExactly("Dev namespace inez");
            Poll.until("step 4: the old wildcard's certificate is retired", Duration.ofSeconds(10),
                Duration.ofMillis(50), () -> certificates("*.ines." + base).isEmpty());

            // 5. A token stored on her namespace registers nothing under it: only her key does.
            Row namespace = Models.get(SiteModel.class).findById(site);
            namespace.set(SiteModel.SETTINGS, Map.of(DevNamespaceUpstreamKind.REGISTRATION_TOKEN_KEY,
                "zdev_planted_on_a_person"));
            Models.get(SiteModel.class).save(namespace);
            TunnelMessage planted = firstAnswer(null, TunnelMessage.register("planted", "zdev_planted_on_a_person"));
            assertThat(planted.getMessage()).as("step 5: an unknown token").isEqualTo("invalid token");

            // 6. She releases app over the API: its client is told and stops, and nothing serves the name.
            HttpResponse<String> released = api(inesKey, "/api/v1/dev/names/release", ApiSupport.form("name", "app"));
            assertThat(released.statusCode()).as("step 6: released (%s)", released.body()).isEqualTo(200);
            assertThat(released.body()).as("step 6: saying so").contains("app is released");
            awaitOffline("step 6: the released name is served no more", "app.inez." + base);
            assertThat(api(inesKey, "/api/v1/dev/names", null).body()).as("step 6: no live name")
                .contains("\"live\":0");

            // 7. Another project goes live, then the base domain changes: its tunnel closes at once, not at the tick.
            DevTunnelClient shop = registerWithKey("shop", inesKey, target.getAddress().getPort());
            awaitRegistered(shop);
            assertThat(proxyGet("shop.inez." + base, "/")[1]).as("step 7: served").isEqualTo("ines' app");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dev.BASE_DOMAIN, "elsewhere.example.test");
            awaitOffline("step 7: a changed base closes the live tunnel at once", "shop.inez." + base);
            shop.stop();

            // 8. Back on the first base, her ensure publishes her namespace there again; an administrator then
            //    deletes her namespace's site, and its address row goes with it.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dev.BASE_DOMAIN, base);
            HttpResponse<String> back = api(inesKey, "/api/v1/dev/namespace", "");
            assertThat(back.statusCode()).as("step 8: ensured (%s)", back.body()).isEqualTo(200);
            int namespaceSite = handleRowOf(ines).get(DevHandleModel.SITE_ID);
            assertThat(addressRows(zone)).as("step 8: published under the first base")
                .containsExactly("*.inez|A|203.0.113.20|" + SiteModel.MODEL_ID + "#" + namespaceSite);
            Models.get(SiteModel.class).delete(namespaceSite);
            assertThat(addressRows(zone)).as("step 8: the deleted namespace's row went with it").isEmpty();
            assertThat(rowsNamed(zone, "*.inez")).as("step 8: nothing answers its name").isEmpty();

            // 9. The second ensure of step 2 placed no late order for the first wildcard: none names it.
            assertThat(certificates("*.ines." + base)).as("step 9: no order for the retired wildcard").isEmpty();

            // 10. Every order the journey placed (the first wildcard's, and the one the handle move of step 4 placed
            //     for *.inez) has ended: the background pool they run on is idle, so none writes after the class's
            //     database closes.
            assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(10)))
                .as("step 10: no certificate order is still running").isTrue();
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dev.BASE_DOMAIN, null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, savedDirectory);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL, savedEmail);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_HOOK_COMMAND, null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS, savedPropagation);
            ServerMain.adoptProxyServer(adoptedBefore);
            local = servers.findById(HostModel.localHostId());
            local.set(HostModel.PUBLIC_IPV4, declaredV4);
            local.set(HostModel.PUBLIC_IPV6, declaredV6);
            servers.save(local);
        }
    }

    /** One call of the PaaS API as the key's owner: a GET without a form, else a urlencoded POST. */
    private static HttpResponse<String> api(String key, String path, @Nullable String form) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + adminPort + path))
            .header("Authorization", "Bearer " + key)
            .timeout(Duration.ofSeconds(15));
        if (form == null) {
            request.GET();
        } else {
            request.header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form));
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static @Nullable Row handleRowOf(UUID account) {
        return Models.get(DevHandleModel.class).find().noCache().where(DevHandleModel.ACCOUNT_ID.eq(account)).first();
    }

    /** @return the zone's dev namespace address rows, as name|type|value|declaring record */
    private static List<String> addressRows(int zone) {
        return Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ZONE_ID.eq(zone))
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_DEV_NAMESPACE)).all().stream()
            .map(row -> row.get(DnsRecordModel.NAME) + "|" + row.get(DnsRecordModel.TYPE) + "|"
                + row.get(DnsRecordModel.VALUE) + "|" + row.get(DnsRecordModel.GENERATED_FOR_MODEL) + "#"
                + row.get(DnsRecordModel.GENERATED_FOR_ID))
            .toList();
    }

    /** @return every row of the zone at the name, as id|type|value|generated_by */
    private static List<String> rowsNamed(int zone, String name) {
        return Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ZONE_ID.eq(zone))
            .where(DnsRecordModel.NAME.eq(name)).all().stream()
            .map(row -> row.get(DnsRecordModel.ID) + "|" + row.get(DnsRecordModel.TYPE) + "|"
                + row.get(DnsRecordModel.VALUE) + "|" + row.get(DnsRecordModel.GENERATED_BY))
            .toList();
    }

    private static List<Row> certificates(String hostname) {
        return Models.get(CertificateModel.class).find().noCache()
            .where(CertificateModel.DOMAIN_NAMES_TEXT.eq(hostname)).all();
    }

    private DevTunnelClient registerWithKey(String name, String key, int localPort) {
        DevTunnelClient client = new DevTunnelClient("ws://127.0.0.1:" + adminPort + "/ws/dev-tunnel",
            DevTunnelClient.Credential.key(key), name, localPort);
        clients.add(client);
        client.start();
        return client;
    }

    /** Speaks the protocol on a raw socket (with the key as its bearer header, when given): the server's answer. */
    private TunnelMessage firstAnswer(@Nullable String key, TunnelMessage register) throws Exception {
        CompletableFuture<String> firstText = new CompletableFuture<>();
        WebSocket.Listener listener = new WebSocket.Listener() {
            @Override
            public void onOpen(WebSocket ws) {
                ws.sendText(Zenit.DRY.stringify(register), true);
                ws.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                firstText.complete(data.toString());
                return null;
            }
        };
        WebSocket.Builder builder = HttpClient.newHttpClient().newWebSocketBuilder();
        if (key != null) {
            builder.header("Authorization", "Bearer " + key);
        }
        WebSocket socket = builder.buildAsync(URI.create("ws://127.0.0.1:" + adminPort + "/ws/dev-tunnel"), listener)
            .get(10, TimeUnit.SECONDS);
        try {
            return (TunnelMessage) Zenit.DRY.parse(firstText.get(10, TimeUnit.SECONDS));
        } finally {
            socket.abort();
        }
    }

    /**
     * The in-band credential is re-resolved for the life of the connection: a
     * rotated registration token closes a tunnel that already registered with the
     * old one, at once, because the site write that rotated it asks the tunnel again.
     */
    @Test
    void aRotatedRegistrationTokenClosesTheLiveTunnel() throws Exception {
        // 1. The endpoint DECLARES a cadence, which is the only reason an
        //    anonymous handshake gets a revalidator at all: this connection
        //    authenticates in band, so the framework's identity test (a gated
        //    endpoint or a non-anonymous handshake principal) answers "no".
        assertThat(WebSocketRevalidator.intervalFor(HohenheimEndpoints.DEV_TUNNEL, null))
            .as("step 1: an in-band-authenticated socket must still be revalidated")
            .isEqualTo(HohenheimEndpoints.DEV_TUNNEL_REVALIDATION_INTERVAL_MS);

        // 2. A tunnel registered with the current token serves traffic.
        HttpServer target = startTarget("still authorized".getBytes(StandardCharsets.UTF_8), null);
        DevTunnelClient client = register("rotating", TOKEN, target.getAddress().getPort());
        awaitRegistered(client);
        assertThat(proxyGet("rotating." + BASE, "/")[0])
            .as("step 2: the freshly registered tunnel serves its target")
            .contains("200");

        try {
            // 3. The operator rotates the namespace's registration token. Nothing
            //    touches the open socket: the credential it authenticated with is
            //    simply no longer valid.
            setNamespaceToken("zdev_rotated_registration_token");

            // 4. The committed site write is an access change of the site the tunnel
            //    declared it reads, so the tunnel is asked again at once and closes,
            //    and the proxy falls back to the offline page long before the next
            //    revalidation tick. Without revalidation the lease survives until the
            //    client or the transport ends it.
            awaitOffline("step 4: a rotated token must close the live tunnel at once", "rotating." + BASE);
        } finally {
            setNamespaceToken(TOKEN);
        }
    }

    /** Replace the dev namespace's registration token. */
    private static void setNamespaceToken(String token) {
        var siteModel = Models.get(SiteModel.class);
        Row site = siteModel.find()
            .where(SiteModel.UPSTREAM_KIND.eq(DevNamespaceUpstreamKind.ID.toString()))
            .first();
        site.set(SiteModel.SETTINGS, Map.of(DevNamespaceUpstreamKind.REGISTRATION_TOKEN_KEY, token));
        siteModel.save(site);
    }

    /** Poll the proxy until the name no longer resolves to a live tunnel, well inside one revalidation interval. */
    private static void awaitOffline(String what, String host) {
        Poll.until(what, REVOKED_TUNNEL_CLOSES_WITHIN, Duration.ofMillis(50), () -> {
            try {
                return proxyGet(host, "/")[0].contains("503");
            } catch (Exception unreachable) {
                throw new IllegalStateException("the proxy did not answer " + host, unreachable);
            }
        });
    }

    @Test
    void webSocketUpgradesTravelThroughTheTunnel() throws Exception {
        // The target dev server is a real ZenitHttpServer, so it serves the
        // global WS echo endpoint registered above.
        ZenitHttpServer target = new ZenitHttpServer(0);
        target.start();
        try {
            DevTunnelClient client = register("wsdev", TOKEN, target.getPort());
            awaitRegistered(client);

            try (Socket socket = new Socket("127.0.0.1", proxyPort)) {
                socket.setSoTimeout(15_000);
                OutputStream out = socket.getOutputStream();
                InputStream in = socket.getInputStream();

                String key = Base64.getEncoder().encodeToString("0123456789abcdef".getBytes());
                out.write(("GET /tunnel-echo HTTP/1.1\r\n"
                    + "Host: wsdev." + BASE + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();

                String headers = readHeaders(in);
                assertThat(headers).startsWith("HTTP/1.1 101");
                String expectedAccept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest(
                        (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
                assertThat(headers).contains("Sec-WebSocket-Accept: " + expectedAccept);

                writeMaskedTextFrame(out, "hello");
                String reply = readTextFrame(in);
                assertThat(reply).isEqualTo("echo:hello");
            }
        } finally {
            target.stop();
        }
    }

    // ------------------------------------------------------------------
    // Minimal WS framing for the upgrade test
    // ------------------------------------------------------------------

    private static String readHeaders(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            byte[] soFar = buf.toByteArray();
            if (soFar.length >= 4
                && soFar[soFar.length - 4] == '\r' && soFar[soFar.length - 3] == '\n'
                && soFar[soFar.length - 2] == '\r' && soFar[soFar.length - 1] == '\n') {
                break;
            }
        }
        return buf.toString(StandardCharsets.US_ASCII);
    }

    private static void writeMaskedTextFrame(OutputStream out, String text) throws Exception {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        byte[] mask = {0x1F, 0x2E, 0x3D, 0x4C};
        out.write(0x81);                      // FIN + text
        out.write(0x80 | payload.length);     // masked + length (small payloads only)
        out.write(mask);
        for (int i = 0; i < payload.length; i++) {
            out.write(payload[i] ^ mask[i % 4]);
        }
        out.flush();
    }

    private static String readTextFrame(InputStream in) throws Exception {
        int first = in.read();
        assertThat(first & 0x0F).as("text opcode").isEqualTo(1);
        int second = in.read();
        int len = second & 0x7F;
        assertThat(second & 0x80).as("server frames are unmasked").isEqualTo(0);
        if (len == 126) {
            len = (in.read() << 8) | in.read();
        }
        byte[] payload = in.readNBytes(len);
        return new String(payload, StandardCharsets.UTF_8);
    }

    private static int indexOfDoubleCrlf(byte[] data) {
        for (int i = 3; i < data.length; i++) {
            if (data[i - 3] == '\r' && data[i - 2] == '\n' && data[i - 1] == '\r' && data[i] == '\n') {
                return i + 1;
            }
        }
        return -1;
    }
}
