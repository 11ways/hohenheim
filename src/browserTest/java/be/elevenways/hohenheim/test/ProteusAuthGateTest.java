package be.elevenways.hohenheim.test;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.ProteusSignIn;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.proxy.IdentityHeader;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.zenit.auth.model.ExternalIdentityModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.http.RateLimitMiddleware;
import be.elevenways.zenit.test.support.OutboundFixture;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.Headers;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Proteus gate against a fake realm: the login round trip bound to the browser that started
 * it, no stored state before an identity is verified, session rotation, the remember-me path,
 * permissions re-checked per gate on the stored claim, sessions bound to the realm they were
 * minted under, and the app told who signed in through headers no visitor can forge.
 *
 * @author Jelle De Loecker <jelle@elevenways.be>
 * @since 0.1.0
 */
class ProteusAuthGateTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String GATED = "hohenheim.site.gated";
    private static final String ADMIN = "hohenheim.site.admin";
    private static final Pattern RETURN_URL = Pattern.compile("\"return_url\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern RLID = Pattern.compile("\"rlid\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*\"([^\"]*)\"");

    private static boolean initialized = false;
    private static ProxyServer proxy;
    private static int httpPort;
    private static HttpServer proteus;
    private static JobRunner proteusHandlers;
    /**
     * A provider's realm rides the public-internet guard, so the fake realm on the loopback is reached through a
     * public-looking host the fixture routes to it.
     */
    private static final String REALM_HOST = "realm.proteus.example";
    private static OutboundFixture realmRoute;
    private static HttpServer upstream;

    /** The permissions the fake realm grants the next identity it returns. */
    private static final AtomicReference<List<String>> GRANTED = new AtomicReference<>(List.of(GATED));
    /**
     * Where the fake realm sends the browser that completes its latest login: the gate's return URL plus the
     * rlid and the one-shot completion code, as Proteus appends them.
     */
    private static final AtomicReference<String> LAST_RETURN_URL = new AtomicReference<>();
    /** The completion code each unconsumed rlid still accepts. */
    private static final Map<String, String> CODES = new ConcurrentHashMap<>();
    private static final AtomicInteger LOGIN_RESULT_POLLS = new AtomicInteger();
    private static final AtomicInteger LOGIN_SESSIONS_CREATED = new AtomicInteger();

    /** The realm's sub of the identity the fake realm answers, as the app receives it. */
    private static final String SUB = "0123456789abcdef01234567";
    /** The identity the fake realm answers: a name outside ASCII, an address the realm vouched for. */
    private static final String VOUCHED = "{\"handle\":\"bob\",\"sub\":\"" + SUB + "\",\"given_name\":\"Zo\\u00eb\","
        + "\"family_name\":\"Lovelace\",\"email\":\"zoe@example.com\",\"email_verified\":true}";
    /** The same identity with an address only an operator typed in. */
    private static final String UNVOUCHED = VOUCHED.replace("\"email_verified\":true", "\"email_verified\":false");
    private static final AtomicReference<String> IDENTITY = new AtomicReference<>(VOUCHED);
    /** The request headers the upstream app received last. */
    private static final AtomicReference<Headers> RECEIVED = new AtomicReference<>();

    @BeforeAll
    static void setup() throws Exception {
        if (initialized) {
            return;
        }
        initialized = true;

        HohenheimEndpoints.init();
        RateLimitMiddleware.limiter().clear();
    }

    @AfterAll
    static void cleanup() {
        if (proxy != null) {
            proxy.stop();
            proxy = null;
        }
        if (realmRoute != null) {
            realmRoute.close();
            realmRoute = null;
        }
        if (proteus != null) {
            proteus.stop(0);
        }
        if (proteusHandlers != null) {
            proteusHandlers.shutdownNow();
            proteusHandlers = null;
        }
        if (upstream != null) {
            upstream.stop(0);
        }
    }

    /** A fake Proteus realm answering the four protocol calls for every realm client. */
    private static HttpServer startFakeProteus() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proteusHandlers = JobRunner.create("fake-proteus");
        server.setExecutor(proteusHandlers::fireAndForget);
        server.createContext("/realm/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            StringBuilder nodes = new StringBuilder();
            for (String permission : GRANTED.get()) {
                if (nodes.length() > 0) {
                    nodes.append(',');
                }
                nodes.append("{\"permission\":\"").append(permission).append("\",\"value\":true}");
            }
            String claims = "\"permissions\":{\"nodes\":[" + nodes + "]}";
            String json;
            if (path.endsWith("create_login_session")) {
                int created = LOGIN_SESSIONS_CREATED.incrementAndGet();
                String rlid = "rlid-" + created;
                String code = "code-" + created;
                CODES.put(rlid, code);
                Matcher matcher = RETURN_URL.matcher(body);
                LAST_RETURN_URL.set(matcher.find()
                    ? matcher.group(1).replace("\\/", "/").replace("\\u0026", "&")
                        + "&rlid=" + rlid + "&code=" + code
                    : null);
                json = "{\"id\":\"" + rlid + "\",\"login_url\":\"http://proteus.example/login\"}";
            } else if (path.endsWith("remote_login_result")) {
                LOGIN_RESULT_POLLS.incrementAndGet();
                // A missing, wrong or second presentation of the code answers like an unknown session.
                Matcher rlid = RLID.matcher(body);
                Matcher code = CODE.matcher(body);
                boolean consumed = rlid.find() && code.find() && CODES.remove(rlid.group(1), code.group(1));
                json = consumed
                    ? "{\"success\":true,\"finished\":true,\"identity\":" + IDENTITY.get() + "," + claims + "}"
                    : "{\"success\":false,\"finished\":true}";
            } else if (path.endsWith("persistent_cookie_login_result")) {
                json = "{\"success\":true,\"finished\":true,\"identity\":" + IDENTITY.get() + "," + claims + "}";
            } else if (path.endsWith("register_persistent_cookie")) {
                json = "{\"success\":true,\"proteus_cookie_id\":\"pc-1\"}";
            } else {
                json = "{}";
            }
            byte[] response = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static int provider(String name, String realmClient, String requiredPermission) {
        var providerModel = Models.get(SiteAuthProviderModel.class);
        Row provider = providerModel.createEmptyRow();
        provider.set(SiteAuthProviderModel.NAME, name);
        provider.set(SiteAuthProviderModel.PROVIDER_TYPE, "hohenheim:proteus");
        provider.set(SiteAuthProviderModel.CONFIG, proteusConfig(realmClient));
        provider.set(SiteAuthProviderModel.REQUIRED_PERMISSION, requiredPermission);
        providerModel.save(provider);
        return provider.get(SiteAuthProviderModel.ID);
    }

    private static Map<String, Object> proteusConfig(String realmClient) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("endpoint", "http://" + REALM_HOST + "/");
        config.put("realm_client", realmClient);
        config.put("access_key", "key");
        config.put("authenticator", "password");
        return config;
    }

    private static int gatedSite(String hostname, int providerId) {
        return site(hostname, providerId);
    }

    /** A site forwarding to the upstream on {@code hostname}, behind {@code providerId} when it is not null. */
    private static int site(String hostname, @Nullable Integer providerId) {
        return site(hostname, providerId, upstream.getAddress().getPort());
    }

    /** A site forwarding to {@code 127.0.0.1:port} on {@code hostname}, behind {@code providerId} when it is not null. */
    private static int site(String hostname, @Nullable Integer providerId, int port) {
        var siteModel = Models.get(SiteModel.class);
        Row site = siteModel.createEmptyRow();
        site.set(SiteModel.NAME, "Site " + hostname);
        site.set(SiteModel.SLUG, hostname.replace(".", "-"));
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:address");
        site.set(SiteModel.SETTINGS, Map.of("forward_host", "127.0.0.1", "forward_port", port));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        if (providerId != null) {
            site.set(SiteModel.AUTH_PROVIDER_ID, providerId);
        }
        siteModel.save(site);
        int siteId = site.get(SiteModel.ID);

        var domainModel = Models.get(SiteDomainModel.class);
        Row domain = domainModel.createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, siteId);
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, "exact");
        domain.set(SiteDomainModel.FORCE_SSL, false);
        domainModel.save(domain);
        return siteId;
    }

    /** Guard {@code path} on the site with one auth_provider leaf demanding {@code permission}. */
    private static void guardWithProviderLeaf(int siteId, String path, int providerId, String permission) {
        var lists = Models.get(AccessListModel.class);
        Row list = lists.createEmptyRow();
        list.set(AccessListModel.NAME, "Leaf " + path);
        list.set(AccessListModel.SATISFY, AccessListModel.SATISFY_ANY);
        lists.save(list);
        int listId = list.get(AccessListModel.ID);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put(AccessRuleModel.PROVIDER_ID.getName(), providerId);
        data.put(AccessRuleModel.PROVIDER_REQUIRED_PERMISSION.getName(), permission);
        var rules = Models.get(AccessRuleModel.class);
        Row rule = rules.createEmptyRow();
        rule.set(AccessRuleModel.ACCESS_LIST_ID, listId);
        rule.set(AccessRuleModel.TYPE, AccessRuleModel.TYPE_AUTH_PROVIDER);
        rule.set(AccessRuleModel.DATA, data);
        rule.set(AccessRuleModel.ENABLED, true);
        rules.save(rule);

        var guarded = Models.get(ProtectedPathModel.class);
        Row row = guarded.createEmptyRow();
        row.set(ProtectedPathModel.SITE_ID, siteId);
        row.set(ProtectedPathModel.PATH, path);
        row.set(ProtectedPathModel.ACCESS_LIST_ID, listId);
        guarded.save(row);
    }

    @Test
    void loginIsBoundToItsBrowserRotatesAndHonoursEveryGatesPermission() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", ex -> {
            RECEIVED.set(ex.getRequestHeaders());
            byte[] body = "upstream-ok".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        upstream.start();
        proteus = startFakeProteus();
        realmRoute = OutboundFixture.route(REALM_HOST, proteus.getAddress().getPort());

        int gatedProvider = provider("Proteus gated", "rc", GATED);
        int gatedSite = gatedSite("gated.test", gatedProvider);
        guardWithProviderLeaf(gatedSite, "/admin", gatedProvider, ADMIN);
        gatedSite("denied.test", provider("Proteus denied", "rc", "hohenheim.site.elsewhere"));
        site("open.test", null);
        // This process's own panel published through the proxy, as an install publishes it (docs/deploy-native.md).
        site("panel.test", provider("Proteus panel", "rc", GATED), APP.port());

        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTP_PORT, 0);
        proxy = new ProxyServer();
        proxy.start();
        httpPort = ((InetSocketAddress) proxy.getHttpListenerInfo().getAddress()).getPort();

        // 1. Cold start: a redirect to Proteus and a sealed pending-login cookie, but NO session:
        //    nothing is stored for a visitor who has not proven anything yet.
        Response cold = request("gated.test", "/");
        assertThat(cold.status()).as("step 1: an anonymous visitor is sent to Proteus").isEqualTo(302);
        assertThat(cold.header("Location")).as("step 1: to the realm's login page")
            .isEqualTo("http://proteus.example/login");
        assertThat(cold.cookie("hh_site_session_id"))
            .as("step 1: no session is minted before an identity is verified").isNull();
        String pending = cold.cookie("hh_site_login");
        assertThat(pending).as("step 1: the pending login rides a browser cookie").isNotBlank();
        String returnUrl = LAST_RETURN_URL.get();
        assertThat(returnUrl).as("step 1: the return URL carries the verify marker and a state")
            .contains("proteus=verify").contains("proteus_state=");
        String returnPath = pathAndQuery(returnUrl);

        // 2. The browser that COMPLETED the login without having started it (a phished victim,
        //    or a forged link): the state alone logs nobody in.
        int pollsBefore = LOGIN_RESULT_POLLS.get();
        Response stranger = request("gated.test", returnPath);
        assertThat(stranger.status()).as("step 2: a browser without the pending login starts its own")
            .isEqualTo(302);
        assertThat(stranger.cookie("hh_site_session_id"))
            .as("step 2: and gets no session from somebody else's login").isNull();
        assertThat(LOGIN_RESULT_POLLS.get()).as("step 2: the realm is not even asked").isEqualTo(pollsBefore);

        // 3. The INITIATOR without the state (the phisher polling the login his victim completed),
        //    and the initiator holding the state of ANOTHER login: both refused before polling.
        Response initiator = request("gated.test", "/?proteus=verify", cookie("hh_site_login", pending));
        assertThat(initiator.status()).as("step 3: the pending cookie alone does not verify").isEqualTo(302);
        assertThat(initiator.cookie("hh_site_session_id")).as("step 3: no session for it").isNull();
        String otherState = pathAndQuery(LAST_RETURN_URL.get());
        Response swapped = request("gated.test", otherState, cookie("hh_site_login", pending));
        assertThat(swapped.cookie("hh_site_session_id"))
            .as("step 3: a state minted for another login does not verify this one").isNull();
        assertThat(LOGIN_RESULT_POLLS.get()).as("step 3: the realm is still not asked").isEqualTo(pollsBefore);

        // 4. The initiating browser returning with its own state: verified, a session, the acpl
        //    remember-me cookie, the pending cookie spent, and back to the page without our params.
        Response verified = request("gated.test", returnPath, cookie("hh_site_login", pending));
        assertThat(verified.status()).as("step 4: a verified login redirects back").isEqualTo(302);
        assertThat(verified.header("Location")).as("step 4: to the page, minus the gate's own parameters")
            .isEqualTo("http://gated.test/");
        String session = verified.cookie("hh_site_session_id");
        assertThat(session).as("step 4: a session is minted now").isNotBlank();
        assertThat(verified.cookie("acpl")).as("step 4: and the remember-me cookie").isNotBlank();
        assertThat(verified.clears("hh_site_login")).as("step 4: the pending login is spent").isTrue();
        assertThat(LOGIN_RESULT_POLLS.get()).as("step 4: the realm was asked exactly once")
            .isEqualTo(pollsBefore + 1);
        String acpl = verified.cookie("acpl");

        // 5. The session admits the site, and the app is told who signed in: the realm's sub, the address it
        //    vouched for and the name, percent-encoded, in place of what the visitor claimed himself.
        Response admitted = request("gated.test", "/", cookie("hh_site_session_id", session),
            "X-Hohenheim-User: forged", "x-hohenheim-email: forged@example.com", "X-HOHENHEIM-NAME: Forged",
            "Connection: X-Hohenheim-User, X-Hohenheim-Name");
        assertThat(admitted.status()).as("step 5: the session is forwarded").isEqualTo(200);
        assertThat(admitted.body()).as("step 5: to the upstream").contains("upstream-ok");
        assertThat(identityHeaders()).as("step 5: the app receives who signed in, never the visitor's own claim")
            .containsExactly(List.of(SUB), List.of("zoe%40example.com"), List.of("Zo%C3%AB%20Lovelace"));
        RECEIVED.set(null);
        assertThat(upgradeStatus("gated.test", cookie("hh_site_session_id", session)))
            .as("step 5: a WebSocket upgrade is forwarded too").isEqualTo(200);
        assertThat(identityHeaders()).as("step 5: and carries the same three headers")
            .containsExactly(List.of(SUB), List.of("zoe%40example.com"), List.of("Zo%C3%AB%20Lovelace"));

        // 6. The SAME provider guards /admin with a leaf demanding a permission this identity was
        //    never granted: the site-level session must not satisfy it.
        Response admin = request("gated.test", "/admin", cookie("hh_site_session_id", session));
        assertThat(admin.status()).as("step 6: the leaf re-checks its own permission, so it asks again")
            .isEqualTo(302);
        assertThat(admin.body()).as("step 6: the upstream is never reached").doesNotContain("upstream-ok");

        // 7. The realm grants the permission; logging in through the leaf ROTATES the session: the
        //    old token dies, the new one admits both the site and /admin.
        GRANTED.set(List.of(GATED, ADMIN));
        String adminPending = admin.cookie("hh_site_login");
        String adminReturn = pathAndQuery(LAST_RETURN_URL.get());
        assertThat(adminReturn).as("step 7: the leaf's login returns to /admin").startsWith("/admin?");
        Response adminVerified = request("gated.test", adminReturn,
            cookie("hh_site_session_id", session) + "; hh_site_login=" + adminPending);
        String rotated = adminVerified.cookie("hh_site_session_id");
        assertThat(rotated).as("step 7: a fresh session is minted").isNotBlank().isNotEqualTo(session);
        assertThat(request("gated.test", "/admin", cookie("hh_site_session_id", rotated)).status())
            .as("step 7: the new session satisfies the leaf").isEqualTo(200);
        assertThat(request("gated.test", "/", cookie("hh_site_session_id", session)).status())
            .as("step 7: the session presented at login was revoked").isEqualTo(302);

        // 8. The remember-me cookie alone logs the visitor straight in. This time the realm holds an address it
        //    does not vouch for: the app is told who signed in, but never that address.
        IDENTITY.set(UNVOUCHED);
        Response viaAcpl = request("gated.test", "/", cookie("acpl", acpl));
        assertThat(viaAcpl.status()).as("step 8: acpl establishes a session").isEqualTo(200);
        assertThat(viaAcpl.body()).as("step 8: and forwards").contains("upstream-ok");
        assertThat(identityHeaders()).as("step 8: the user and the name, no unvouched address")
            .containsExactly(List.of(SUB), null, List.of("Zo%C3%AB%20Lovelace"));

        // 9. An identity without the site's permission is refused at verify.
        Response deniedCold = request("denied.test", "/");
        Response denied = request("denied.test", pathAndQuery(LAST_RETURN_URL.get()),
            cookie("hh_site_login", deniedCold.cookie("hh_site_login")));
        assertThat(denied.status()).as("step 9: a verified identity lacking the permission gets 403")
            .isEqualTo(403);

        // 10. Re-pointing the provider at another realm ends every session it minted.
        var providerModel = Models.get(SiteAuthProviderModel.class);
        Row stored = providerModel.findById(gatedProvider);
        stored.set(SiteAuthProviderModel.CONFIG, proteusConfig("rc-elsewhere"));
        providerModel.save(stored);
        proxy.reload();
        assertThat(request("gated.test", "/", cookie("hh_site_session_id", rotated)).status())
            .as("step 10: a session minted under the old realm no longer admits").isEqualTo(302);

        // 11. Proteus's completion code binds the result to the browser Proteus returned: the initiator
        //     holding its pending cookie and its state but not the code is refused by the realm.
        Response retry = request("gated.test", "/");
        String completed = pathAndQuery(LAST_RETURN_URL.get());
        String withoutCode = completed.replaceAll("&code=[^&]*", "");
        int pollsBeforeCode = LOGIN_RESULT_POLLS.get();
        Response noCode = request("gated.test", withoutCode, cookie("hh_site_login", retry.cookie("hh_site_login")));
        assertThat(noCode.status()).as("step 11: a return without the code starts over").isEqualTo(302);
        assertThat(noCode.cookie("hh_site_session_id")).as("step 11: and mints no session").isNull();
        assertThat(LOGIN_RESULT_POLLS.get()).as("step 11: the realm was asked and refused")
            .isEqualTo(pollsBeforeCode + 1);
        assertThat(pathAndQuery(LAST_RETURN_URL.get()))
            .as("step 11: the fresh login's return URL carries no stale rlid or code")
            .containsOnlyOnce("rlid=").containsOnlyOnce("code=");

        // 12. A provider that names NO permission demands hohenheim.site.<slug> of the site it guards, as the Node
        //     original did: a verified identity without it is refused, one holding it is admitted.
        gatedSite("blank.test", provider("Proteus blank", "rc", null));
        proxy.reload();
        GRANTED.set(List.of(GATED, ADMIN));
        Response blankCold = request("blank.test", "/");
        Response blankDenied = request("blank.test", pathAndQuery(LAST_RETURN_URL.get()),
            cookie("hh_site_login", blankCold.cookie("hh_site_login")));
        assertThat(blankDenied.status()).as("step 12: a blank permission does not admit any identity of the realm")
            .isEqualTo(403);
        GRANTED.set(List.of("hohenheim.site.blank-test"));
        Response blankRetry = request("blank.test", "/");
        Response blankVerified = request("blank.test", pathAndQuery(LAST_RETURN_URL.get()),
            cookie("hh_site_login", blankRetry.cookie("hh_site_login")));
        assertThat(blankVerified.status()).as("step 12: the site's own permission is accepted").isEqualTo(302);
        assertThat(request("blank.test", "/", cookie("hh_site_session_id", blankVerified.cookie("hh_site_session_id")))
            .body()).as("step 12: and reaches the upstream").contains("upstream-ok");

        // 13. A site without a sign-in: whatever identity a visitor claims never reaches its app, nor any other member
        //     of Hohenheim's own family (one no code declares, a link key), and Hohenheim's log gets ONE line naming
        //     the site, the visitor and the header names, never a value, however often.
        // The line is written once a minute per site id, and every class's database starts its ids at 1: a class of the
        // fork that logged a site of the same id just before would have taken this one's turn, so the minute is over.
        Deque<Runnable> traffic = new ArrayDeque<>();
        TrafficFixtures.countUnder(traffic, "proteus-gate");
        Duration offset = Now.offset();
        Now.setOffset(offset.plus(Duration.ofMinutes(1)));
        List<String> logged = new CopyOnWriteArrayList<>();
        BlastLog.LogSink previousSink = BlastLog.getLogSink();
        BlastLog.setLogSink(args -> logged.add(String.valueOf(args[0])));
        try {
            String[] forged = {"X-Hohenheim-User: " + SUB, "X-Hohenheim-Email: zoe@example.com",
                "X-Hohenheim-Name: Zoe", "X_Hohenheim_User: " + SUB, "X-Hohenheim-Whatever: " + SUB,
                "X-Hohenheim-Link: some-link-key", "X-Hohenheim-Subjects: 7999"};
            Response open = request("open.test", "/", null, forged);
            assertThat(open.body()).as("step 13: the open site is forwarded").contains("upstream-ok");
            assertThat(RECEIVED.get().get("X_Hohenheim_User"))
                .as("step 13: nor its underscore spelling, which CGI and PHP read as the same header").isNull();
            assertThat(identityHeaders()).as("step 13: with none of the identity headers the visitor sent")
                .containsExactly(null, null, null);
            for (String other : List.of("X-Hohenheim-Whatever", "X-Hohenheim-Link", "X-Hohenheim-Subjects")) {
                assertThat(RECEIVED.get().get(other)).as("step 13: nor " + other).isNull();
            }
            request("open.test", "/", null, forged);
            assertThat(logged).as("step 13: one line in Hohenheim's log, the second request within the minute none")
                .filteredOn(line -> line.contains("'Site open.test'")).singleElement().asString()
                .contains("127.0.0.1").contains("X-Hohenheim-Whatever").contains("X_Hohenheim_User")
                .contains("X-Hohenheim-Link").doesNotContain(SUB).doesNotContain("some-link-key");
        } finally {
            BlastLog.setLogSink(previousSink);
            Now.setOffset(offset);
            traffic.forEach(Runnable::run);
        }

        // 14. The sign-in protection's help, in the panel and the tools, English and Dutch, names every header.
        for (String tag : List.of("en", "nl")) {
            LocaleChain locales = LocaleChain.ofTags(tag);
            for (String help : List.of(
                    HohenheimMicrocopy.HELP.of("auth_provider").resolve(locales, Zenit.getMessageResolver()),
                    HohenheimMicrocopy.HELP.of("site_sign_in_provider").resolve(locales, Zenit.getMessageResolver()),
                    HohenheimMicrocopy.HOHENHEIM.of("mcp_tool_sign_in_provider_set")
                        .resolve(locales, Zenit.getMessageResolver()))) {
                for (IdentityHeader header : IdentityHeader.values()) {
                    assertThat(help).as("step 14: the " + tag + " help names " + header.headerName())
                        .contains(header.headerName());
                }
            }
        }

        // 15. A provider set for addresses signs nobody in on the panel, not even where it guards the panel's own
        //     address and an administrator's account is linked to who signs in: past the gate, the panel asks for a
        //     sign-in of its own.
        ExternalIdentityModel identities = Models.get(ExternalIdentityModel.class);
        Row link = identities.createEmptyRow();
        link.set(ExternalIdentityModel.PROVIDER_SLUG, ProteusSignIn.SLUG);
        link.set(ExternalIdentityModel.SUBJECT, SUB);
        link.set(ExternalIdentityModel.USER_ID, TenantConduits.operatorUser().get(UserModel.ID));
        link.set(ExternalIdentityModel.LINKED_AT, Now.instant());
        link.set(ExternalIdentityModel.UPDATED_AT, Now.instant());
        identities.save(link);
        try {
            GRANTED.set(List.of(GATED));
            IDENTITY.set(VOUCHED);
            Response panelCold = request("panel.test", "/admin");
            Response panelVerified = request("panel.test", pathAndQuery(LAST_RETURN_URL.get()),
                cookie("hh_site_login", panelCold.cookie("hh_site_login")));
            String gateSession = panelVerified.cookie("hh_site_session_id");
            assertThat(gateSession).as("step 15: the gate lets them past").isNotBlank();
            Response panel = request("panel.test", "/admin", cookie("hh_site_session_id", gateSession));
            // The gate sends whom it does not know to the realm (302): this is the panel's own answer.
            assertThat(panel.status()).as("step 15: the panel knows nobody").isEqualTo(401);
        } finally {
            identities.find().where(ExternalIdentityModel.ID.eq(link.get(ExternalIdentityModel.ID))).delete();
        }

        proxy.stop();
        proxy = null;
    }

    /** @return the values of every identity header the upstream received last, null for one it did not receive */
    private static List<List<String>> identityHeaders() {
        Headers received = RECEIVED.get();
        assertThat(received).as("the upstream was reached").isNotNull();
        List<List<String>> values = new ArrayList<>();
        for (IdentityHeader header : IdentityHeader.values()) {
            values.add(received.get(header.headerName()));
        }
        return values;
    }

    /** @return the status the proxy answers a WebSocket upgrade request with */
    private int upgradeStatus(String host, String cookieHeader) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", httpPort)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: " + host + "\r\nCookie: " + cookieHeader
                + "\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                StandardCharsets.UTF_8)).readLine();
            return Integer.parseInt(statusLine.split(" ")[1]);
        }
    }

    private static String cookie(String name, String value) {
        return name + "=" + value;
    }

    private static String pathAndQuery(String url) {
        URI uri = URI.create(url);
        return uri.getRawPath() + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");
    }

    private Response request(String host, String path) throws Exception {
        return request(host, path, null);
    }

    private Response request(String host, String path, String cookieHeader, String... headerLines) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", httpPort)) {
            socket.setSoTimeout(5000);
            StringBuilder req = new StringBuilder("GET ").append(path)
                .append(" HTTP/1.1\r\nHost: ").append(host).append("\r\n");
            if (cookieHeader != null) {
                req.append("Cookie: ").append(cookieHeader).append("\r\n");
            }
            // First, so Undertow (which reads only the first Connection value as a whole) closes after answering
            // even when a line below names further Connection tokens.
            req.append("Connection: close\r\n");
            for (String line : headerLines) {
                req.append(line).append("\r\n");
            }
            req.append("\r\n");
            socket.getOutputStream().write(req.toString().getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();

            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            InputStream in = socket.getInputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) != -1) {
                buf.write(chunk, 0, n);
            }
            return Response.parse(buf.toString(StandardCharsets.UTF_8));
        }
    }

    /** A raw HTTP response: status, header lines and body. */
    private record Response(int status, List<String> headers, String body) {

        static Response parse(String raw) {
            int split = raw.indexOf("\r\n\r\n");
            String head = split < 0 ? raw : raw.substring(0, split);
            String body = split < 0 ? "" : raw.substring(split + 4);
            String[] lines = head.split("\r\n");
            int status = Integer.parseInt(lines[0].split(" ")[1]);
            List<String> headers = new ArrayList<>(List.of(lines).subList(1, lines.length));
            return new Response(status, headers, body);
        }

        String header(String name) {
            for (String line : this.headers) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                    return line.substring(colon + 1).trim();
                }
            }
            return null;
        }

        /** Whether this response expires the named cookie: by its age, or by a date long gone, as Undertow writes it. */
        boolean clears(String name) {
            for (String line : this.headers) {
                if (line.regionMatches(true, 0, "Set-Cookie:", 0, 11)
                        && line.substring(11).trim().startsWith(name + "=")
                        && (line.toLowerCase().contains("max-age=0") || line.contains("01-Jan-1970"))) {
                    return true;
                }
            }
            return false;
        }

        /** The value this response sets for a cookie, or null when it does not set it. */
        String cookie(String name) {
            for (String line : this.headers) {
                if (line.regionMatches(true, 0, "Set-Cookie:", 0, 11)) {
                    String pair = line.substring(11).trim().split(";", 2)[0];
                    if (pair.startsWith(name + "=")) {
                        return pair.substring(name.length() + 1);
                    }
                }
            }
            return null;
        }
    }
}
