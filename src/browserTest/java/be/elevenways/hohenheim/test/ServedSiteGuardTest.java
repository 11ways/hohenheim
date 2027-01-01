package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.model.KnownAddressModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.types.BasicAuthProviderType;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.security.AnsweredVisitors;
import be.elevenways.hohenheim.server.security.BanLadder;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.hohenheim.server.security.KnownPeople;
import be.elevenways.hohenheim.server.security.ProtectedVisitors;
import be.elevenways.hohenheim.server.upstream.kinds.SiteVisitorLimits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.security.SecurityEvent;
import be.elevenways.zenit.server.security.SecurityEventSink;
import be.elevenways.zenit.server.security.SecurityEvents;
import be.elevenways.zenit.test.support.ServedApp;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static be.elevenways.hohenheim.test.ProxyTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a visitor's requests at served sites earn it: a guesser and a scanner end on the ban list by the answers the
 * sites gave them, a visitor who gets real answers is forgiven, and this installation's own addresses are never judged.
 */
class ServedSiteGuardTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String KEY = "site-guard-front-key";

    /** A WordPress: its pages answer, a wrong password gets the form again, xmlrpc answers every call 200. */
    private static final String WORDPRESS = "wordpress.test";
    /** A site of two pages, running none of the software a scanner hunts for. */
    private static final String PLAIN = "plain.test";
    /** A site that answers every path 200. */
    private static final String GENEROUS = "generous.test";
    /** A site whose app answers every path 500. */
    private static final String BROKEN = "broken.test";
    /** A site whose app does not answer at all. */
    private static final String DEAD = "dead.test";
    /** A WordPress whose /xmlrpc.php and /wp-login.php its address's own access rule closes. */
    private static final String CLOSED = "closed.test";
    /** A site whose visitors sign in before it, which its address asks for. */
    private static final String DOOR = "door.test";
    /** A site whose app says itself how a sign-in ended, and what else somebody makes it say. */
    private static final String TELLING = "telling.test";
    /** A site whose address counts nothing against its visitors for two hours. */
    private static final String QUIZ = "quiz.test";

    private static HttpServer upstream;
    private static ProxyServer proxy;

    @BeforeAll
    static void serve() throws Exception {
        HohenheimEndpoints.init();
        HohenheimSecurity.boot();
        APP.renewDatabase();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of(KEY));
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", ServedSiteGuardTest::answer);
        upstream.start();
        for (String host : List.of(WORDPRESS, PLAIN, GENEROUS, BROKEN, TELLING)) {
            setupSiteWithDomain("hohenheim:address", host, "exact", upstreamAt(upstream.getAddress().getPort()));
        }
        Map<String, Object> uncounted = new LinkedHashMap<>(upstreamAt(upstream.getAddress().getPort()));
        uncounted.put(SiteVisitorLimits.UNCOUNTED_UNTIL, Now.instant().plus(Duration.ofHours(2)));
        setupSiteWithDomain("hohenheim:address", QUIZ, "exact", uncounted);
        setupSiteWithDomain("hohenheim:address", DEAD, "exact", upstreamAt(1));
        Row closed = setupSite("hohenheim:address", "Closed WordPress", "closed-wordpress",
            upstreamAt(upstream.getAddress().getPort()));
        addDomain(closed, CLOSED, "exact", null, false);
        int office = officeOnly();
        close(closed, "/xmlrpc.php", office);
        close(closed, "/wp-login.php", office);
        signInBefore(setupSite("hohenheim:address", "Behind a door", "behind-a-door",
            upstreamAt(upstream.getAddress().getPort())));
        proxy = startProxy();
    }

    @AfterAll
    static void stop() {
        if (proxy != null) proxy.stop();
        if (upstream != null) upstream.stop(0);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
    }

    private static Map<String, Object> upstreamAt(int port) {
        return Map.of("forward_host", "127.0.0.1", "forward_port", port);
    }

    /** Has a site's address ask its visitors to sign in, anna alone holding a password. */
    private static void signInBefore(Row site) {
        Row door = Models.get(SiteAuthProviderModel.class).createEmptyRow();
        door.set(SiteAuthProviderModel.NAME, "The door");
        door.set(SiteAuthProviderModel.PROVIDER_TYPE, "hohenheim:basic");
        door.set(SiteAuthProviderModel.CONFIG, new BasicAuthProviderType()
            .normalizeConfigForSave(Map.of("credentials", Map.of("anna", "correct horse")), null));
        Models.get(SiteAuthProviderModel.class).save(door);
        site.set(SiteModel.AUTH_PROVIDER_ID, door.get(SiteAuthProviderModel.ID));
        Models.get(SiteModel.class).save(site);
        addDomain(site, DOOR, "exact", null, false);
    }

    /** @return a list only a network nobody here comes from passes */
    private static int officeOnly() {
        Row list = Models.get(AccessListModel.class).createEmptyRow();
        list.set(AccessListModel.NAME, "Office only");
        list.set(AccessListModel.SATISFY, "all");
        Models.get(AccessListModel.class).save(list);
        Row rule = Models.get(AccessRuleModel.class).createEmptyRow();
        rule.set(AccessRuleModel.ACCESS_LIST_ID, list.get(AccessListModel.ID));
        rule.set(AccessRuleModel.TYPE, AccessRuleModel.TYPE_IP_ALLOW);
        rule.set(AccessRuleModel.DATA, new LinkedHashMap<>(Map.of("network", "192.0.2.0/24")));
        rule.set(AccessRuleModel.ENABLED, true);
        Models.get(AccessRuleModel.class).save(rule);
        return list.get(AccessListModel.ID);
    }

    private static void close(Row site, String path, int listId) {
        Row closed = Models.get(ProtectedPathModel.class).createEmptyRow();
        closed.set(ProtectedPathModel.SITE_ID, site.get(SiteModel.ID));
        closed.set(ProtectedPathModel.PATH, path);
        closed.set(ProtectedPathModel.ACCESS_LIST_ID, listId);
        Models.get(ProtectedPathModel.class).save(closed);
    }

    /** What the telling site's app says at each path. */
    private static final Map<String, List<String>> WORDS = Map.of(
        "/wrong", List.of("auth.login_failed;account=known"),
        "/nobody", List.of("auth.login_failed;account=unknown"),
        "/locking", List.of("auth.lockout", "auth.login_failed;account=known"),
        "/locked", List.of("auth.lockout"),
        "/stale-form", List.of("http.csrf_failure"),
        "/crash", List.of("auth.login_failed"),
        "/right", List.of("auth.login_succeeded"),
        "/verdict", List.of("proxy.attacker_banned", "vouch.signed_in"));

    /** What the served sites answer, by the name they are asked under. */
    private static void answer(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        boolean post = "POST".equals(exchange.getRequestMethod());
        int status = switch (exchange.getRequestHeaders().getFirst("X-Forwarded-Host")) {
            case BROKEN -> 500;
            case GENEROUS -> 200;
            case WORDPRESS -> switch (path) {
                case "/", "/wp-admin/index.php" -> 200;
                case "/unchanged" -> 304;
                case "/wp-login.php" -> post && exchange.getRequestURI().getQuery() != null ? 302 : 200;
                case "/xmlrpc.php" -> post ? 200 : 405;
                default -> 404;
            };
            default -> path.equals("/") || path.equals("/about") ? 200 : 404;
            // Its page is the same whatever it says, and says whether it was asked, once, by the proxy.
            case TELLING -> {
                if (List.of("1").equals(exchange.getRequestHeaders().get("X-Zenit-Tell-Security-Events"))) {
                    for (String told : WORDS.getOrDefault(path, List.of())) {
                        exchange.getResponseHeaders().add("X-Zenit-Security-Events", told);
                    }
                }
                yield path.equals("/crash") ? 500 : 200;
            }
        };
        if (status == 302) {
            exchange.getResponseHeaders().add("Set-Cookie", "wordpress_test_cookie=1; path=/");
            exchange.getResponseHeaders().add("Set-Cookie", "wordpress_logged_in_5f4d=jelle; path=/; HttpOnly");
            exchange.getResponseHeaders().add("Location", "/wp-admin/");
        }
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    /** A linked server as its join stores it. */
    private static Row linkedAt(String address) {
        Row server = Models.get(LinkedServerModel.class).createEmptyRow();
        server.set(LinkedServerModel.ID, Uuids.v7());
        server.set(LinkedServerModel.NAME, "Kuifje");
        server.set(LinkedServerModel.ROLE, LinkRole.MANAGES.token());
        server.set(LinkedServerModel.BASE_URL, address);
        server.set(LinkedServerModel.LINK_KEY, SecureTokens.randomToken(32));
        server.set(LinkedServerModel.REMOTE_TOKEN, "kuifje-token");
        Models.get(LinkedServerModel.class).insert(server, Change.PLAIN);
        return server;
    }

    /** Waits for the background refresh a change of the linked servers asks for. */
    private static void awaitProtected(String ip, boolean wanted) {
        Poll.until("the linked servers' addresses are read again", Duration.ofSeconds(5), Duration.ofMillis(10),
            () -> ProtectedVisitors.protects(ip) == wanted);
    }

    /** One visitor behind the trusted front, on one kept connection. */
    private static final class Visitor implements AutoCloseable {

        private final String ip;
        private final Socket socket;
        private final InputStream answers;

        Visitor(String ip) throws IOException {
            this.ip = ip;
            this.socket = new Socket("127.0.0.1", httpPort(proxy));
            this.socket.setSoTimeout(10_000);
            this.answers = new BufferedInputStream(this.socket.getInputStream());
        }

        /** Asks once and says the status it was answered, the body read away so the connection can be used again. */
        int ask(String method, String host, String path) throws IOException {
            return this.ask(method, host, path, "");
        }

        /** Asks for a site's front page as anna with a password, and says the status it was answered. */
        int signInAtTheDoor(String password) throws IOException {
            return this.ask("GET", DOOR, "/", "Authorization: Basic " + Base64.getEncoder()
                .encodeToString(("anna:" + password).getBytes(StandardCharsets.UTF_8)) + "\r\n");
        }

        private int ask(String method, String host, String path, String headers) throws IOException {
            this.socket.getOutputStream().write((method + " " + path + " HTTP/1.1\r\nHost: " + host
                + "\r\nX-Hohenheim-Key: " + KEY + "\r\nX-Real-IP: " + this.ip + "\r\n" + headers
                + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            int status = Integer.parseInt(this.line().split(" ")[1]);
            boolean bodiless = "HEAD".equals(method) || status == 304;
            long body = 0;
            for (String header = this.line(); !header.isEmpty(); header = this.line()) {
                String lower = header.toLowerCase(Locale.ROOT);
                assertThat(lower).as("no visitor reads what an app tells the proxy").doesNotContain("security-events");
                assertThat(!bodiless && lower.startsWith("transfer-encoding"))
                    .as("every answer with a body states its length").isFalse();
                if (!bodiless && lower.startsWith("content-length:")) {
                    body = Long.parseLong(lower.substring(15).trim());
                }
            }
            this.answers.skipNBytes(body);
            return status;
        }

        private String line() throws IOException {
            StringBuilder line = new StringBuilder();
            for (int read = this.answers.read(); read != '\n'; read = this.answers.read()) {
                if (read < 0) {
                    throw new EOFException("the connection ended inside an answer");
                }
                if (read != '\r') {
                    line.append((char) read);
                }
            }
            return line.toString();
        }

        void askTimes(int times, String method, String host, String path, int status) throws IOException {
            for (int i = 1; i <= times; i++) {
                assertThat(this.ask(method, host, path)).as("%s %s%s, time %d", method, host, path, i)
                    .isEqualTo(status);
            }
        }

        /**
         * What it stands at once everything it asked is judged: an exchange is judged before its connection reads the
         * next request, so the answer to one more, worth nothing itself, proves it.
         */
        int score() throws IOException {
            this.ask("GET", PLAIN, "/nothing-here");
            return HohenheimSecurity.scorer().scoreOf(this.ip);
        }

        /** Fails to sign in as somebody typing would, ten seconds apart. */
        void typeWrongPasswords(int times) throws IOException {
            for (int i = 0; i < times; i++) {
                Now.setOffset(Now.offset().plusSeconds(10));
                this.askTimes(1, "POST", WORDPRESS, "/wp-login.php", 200);
            }
        }

        /** @return in how many hours, rounded, its ban ends */
        long banEnds() {
            Row ban = BanService.INSTANCE.blockingNow(this.ip).getFirst();
            return Math.round(Duration.between(Now.instant(), ban.get(BanModel.EXPIRES_AT)).toMinutes() / 60.0);
        }

        /** @return why it is banned, null while it is not */
        String banned() throws Exception {
            this.score();
            BanService.INSTANCE.awaitPendingWrites();
            Row ban = Models.get(BanModel.class).find().where(BanModel.IP.eq(this.ip))
                .where(BanModel.ACTIVE.eq(true)).first();
            return ban == null ? null : ban.get(BanModel.REASON);
        }

        @Override
        public void close() throws IOException {
            this.socket.close();
        }
    }

    /** What each kind of answer is worth, on one visitor who already stands at 15 points. */
    @Test
    void onlyAGoodAnswerToAnOrdinaryRequestForgives() throws Exception {
        List<SecurityEvent> reported = new CopyOnWriteArrayList<>();
        SecurityEventSink sink = reported::add;
        SecurityEvents.addSink(sink);
        try (Visitor visitor = new Visitor("203.0.113.20")) {
            HohenheimSecurity.scorer().recordEvent("203.0.113.20", SecurityEventTypes.AUTH_LOGIN_FAILED, 5);
            assertThat(visitor.score()).as("the start: five failed sign-ins").isEqualTo(15);

            // 1. A guess the site answers with its form again costs three points, where it used to forgive two.
            visitor.askTimes(1, "POST", WORDPRESS, "/wp-login.php", 200);
            assertThat(visitor.score()).as("step 1: a refused guess").isEqualTo(18);

            // 2. Loading the form before the next guess earns nothing back.
            visitor.askTimes(3, "GET", WORDPRESS, "/wp-login.php", 200);
            assertThat(visitor.score()).as("step 2: loading the sign-in form").isEqualTo(18);

            // 3. A sign-in that sets WordPress's signed-in cookie is no guess: it is reported as established, and the
            //    visitor's own refused guess at that site no longer counts.
            visitor.askTimes(1, "POST", WORDPRESS, "/wp-login.php?right", 302);
            assertThat(visitor.score()).as("step 3: a sign-in that worked").isEqualTo(15);
            assertThat(reported).as("step 3: reported as a success, naming the site and no password")
                .anySatisfy(event -> {
                    assertThat(event.type()).isEqualTo(SecurityEventTypes.AUTH_LOGIN_SUCCEEDED);
                    assertThat(event.remoteIp()).isEqualTo("203.0.113.20");
                    assertThat(event.detail()).containsEntry("domain", WORDPRESS)
                        .containsEntry("path", "/wp-login.php").containsEntry("status", "302")
                        .containsEntry("signal", "hohenheim:wordpress_sign_in");
                });

            // 4. A missing page, a failing app and one that does not answer forgive nothing.
            visitor.askTimes(1, "GET", PLAIN, "/old-bookmark", 404);
            visitor.askTimes(1, "GET", BROKEN, "/", 500);
            visitor.askTimes(1, "GET", DEAD, "/", 503);
            assertThat(visitor.score()).as("step 4: no good answer").isEqualTo(15);

            // 5. A page, its HEAD, an unchanged page and an administrator's page each forgive two points.
            visitor.askTimes(1, "GET", PLAIN, "/", 200);
            assertThat(visitor.score()).as("step 5: a page").isEqualTo(13);
            visitor.askTimes(1, "HEAD", PLAIN, "/about", 200);
            assertThat(visitor.score()).as("step 5: a HEAD").isEqualTo(11);
            visitor.askTimes(1, "GET", WORDPRESS, "/unchanged", 304);
            assertThat(visitor.score()).as("step 5: an unchanged page").isEqualTo(9);
            visitor.askTimes(1, "GET", WORDPRESS, "/wp-admin/index.php", 200);
            assertThat(visitor.score()).as("step 5: WordPress's own administrator at work").isEqualTo(7);
            assertThat(visitor.banned()).as("step 5: nobody was banned on the way").isNull();
        } finally {
            SecurityEvents.removeSink(sink);
        }
    }

    @Test
    void theThirdProbeBans() throws Exception {
        // 1. Two files no visitor asks for stay under the threshold, the third bans, in words, and refuses the rest.
        try (Visitor scanner = new Visitor("203.0.113.30")) {
            scanner.askTimes(1, "GET", PLAIN, "/.env", 404);
            scanner.askTimes(1, "GET", PLAIN, "/shop/.git/config", 404);
            assertThat(scanner.banned()).as("step 1: two probes").isNull();
            scanner.askTimes(1, "GET", PLAIN, "/backup.sql", 404);
            assertThat(scanner.banned()).as("step 1: three probes")
                .isEqualTo("Asked for 3 files no visitor asks for");
            assertThat(scanner.ask("GET", PLAIN, "/")).as("step 1: refused from here on").isEqualTo(403);
        }

        // 2. Hunting for software the site does not run counts the same.
        try (Visitor hunter = new Visitor("203.0.113.31")) {
            hunter.askTimes(1, "GET", PLAIN, "/wp-login.php", 404);
            hunter.askTimes(1, "GET", PLAIN, "/phpMyAdmin/index.php", 404);
            hunter.askTimes(1, "POST", PLAIN, "/xmlrpc.php", 404);
            assertThat(hunter.banned()).as("step 2: another site's software")
                .isEqualTo("Asked for 3 files no visitor asks for");
        }

        // 3. A scanner that loads two good pages before every probe earns nothing back: its third probe bans it too.
        try (Visitor patient = new Visitor("203.0.113.32")) {
            for (int probe = 1; probe <= 3; probe++) {
                assertThat(patient.banned()).as("step 3: before probe %d", probe).isNull();
                patient.askTimes(1, "GET", PLAIN, "/", 200);
                patient.askTimes(1, "GET", PLAIN, "/about", 200);
                patient.askTimes(1, "GET", PLAIN, "/.env", 404);
            }
            assertThat(patient.banned()).as("step 3: six good answers against three probes")
                .isEqualTo("Asked for 3 files no visitor asks for");
        }

        // 4. A crawler following a page's link to /xmlrpc.php counts for nothing, however often.
        try (Visitor crawler = new Visitor("203.0.113.33")) {
            crawler.askTimes(26, "GET", PLAIN, "/xmlrpc.php", 404);
            assertThat(crawler.score()).as("step 4: a crawler").isZero();
        }
    }

    @Test
    void whatOnlyAnAttackerSendsBansAtOnceUnlessAPageSentIt() throws Exception {
        String attack = "/?id=1%27%20or%201%3D1";
        // 1. A database command in the address, a scanner's own name and a request to be a relay ban at the first.
        try (Visitor sql = new Visitor("203.0.113.120"); Visitor tool = new Visitor("203.0.113.121");
             Visitor odd = new Visitor("203.0.113.122")) {
            sql.ask("GET", PLAIN, attack);
            assertThat(sql.banned()).as("step 1: attack text").isEqualTo("Sent a request only an attack sends");
            tool.ask("GET", PLAIN, "/", "User-Agent: Mozilla/5.0 zgrab/0.x\r\n");
            assertThat(tool.banned()).as("step 1: a scanner's name").isEqualTo("Sent a request only an attack sends");
            odd.ask("HBCY", PLAIN, "/nothing-here");
            assertThat(odd.banned()).as("step 1: no method at all").isEqualTo("Sent a request only an attack sends");
        }

        // 2. The same address asked for by a page somebody reads is worth a probe's nine points, never a ban by itself.
        try (Visitor reader = new Visitor("203.0.113.123")) {
            reader.ask("GET", PLAIN, attack, "Sec-Fetch-Site: cross-site\r\n");
            assertThat(reader.score()).as("step 2: a picture on another site").isEqualTo(9);
            assertThat(reader.banned()).as("step 2").isNull();
        }

        // 3. What people search for, the names of things and a gold ring are no attack.
        try (Visitor shopper = new Visitor("203.0.113.124")) {
            for (String asked : List.of("/?s=union+select+1", "/tags/powershell", "/?name=bague+d%27or+18k",
                    "/?q=%3Cscript%3E", "/tag/bin/sh")) {
                shopper.ask("GET", PLAIN, asked);
            }
            assertThat(shopper.score()).as("step 3: ordinary words").isZero();
        }

        // 4. A webhook set up wrong posts to the front page all day and is worth nine points once.
        AnsweredVisitors.INSTANCE.resetForTests(Now.millis() - Duration.ofHours(2).toMillis());
        try (Visitor webhook = new Visitor("203.0.113.125")) {
            webhook.askTimes(5, "POST", DOOR, "/", 401);
            assertThat(webhook.score()).as("step 4: a wrong webhook").isEqualTo(9);
            assertThat(webhook.banned()).as("step 4").isNull();
        }

        // 5. WordPress's writers by number: the same one again counts once, the third different one bans.
        try (Visitor hunter = new Visitor("203.0.113.126")) {
            hunter.askTimes(4, "GET", PLAIN, "/nothing-here?author=1", 404);
            assertThat(hunter.score()).as("step 5: one writer, four times").isEqualTo(9);
            hunter.askTimes(1, "GET", PLAIN, "/nothing-here?author=2", 404);
            hunter.askTimes(1, "GET", PLAIN, "/nothing-here?author=3", 404);
            assertThat(hunter.banned()).as("step 5: three writers").isEqualTo("Asked for 3 files no visitor asks for");
        }
    }

    @Test
    void onePageForAnUnknownNameIsOneMiss() throws Exception {
        try (Visitor lost = new Visitor("203.0.113.127")) {
            // 1. The page and the six files it asks for itself are one miss, load after load.
            for (int load = 1; load <= 3; load++) {
                lost.ask("GET", "gone.example.org", "/", "Sec-Fetch-Dest: document\r\n");
                for (int file = 0; file < 6; file++) {
                    lost.ask("GET", "gone.example.org", "/own-" + file + ".css", "Sec-Fetch-Dest: style\r\n");
                }
                assertThat(lost.score()).as("step 1: load %d", load).isEqualTo(load);
            }

            // 2. Saying so hides no other name: a scanner claiming to be a page's file still has each name counted.
            for (int name = 0; name < 4; name++) {
                lost.ask("GET", "gone" + name + ".example.org", "/", "Sec-Fetch-Dest: style\r\n");
            }
            assertThat(lost.score()).as("step 2: four more names").isEqualTo(7);
        }
    }

    /**
     * Many attackers at once are all banned, while what a wrong rule could hold against ordinary visitors stays within
     * the hourly budget.
     */
    @Test
    void everyAttackerOfABusyHourIsBannedAndPossibleVisitorsAreNot() throws Exception {
        long hours = Duration.ofHours(2).toMillis();
        AnsweredVisitors.INSTANCE.resetForTests(Now.millis() - hours);
        Integer budget = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR);
        Duration start = Now.offset();
        try (Visitor reader = new Visitor("203.0.113.80"); Visitor late = new Visitor("203.0.113.81")) {
            // 1. Two addresses read a page here, and ten minutes later do what a ban rule holds against them, however
            //    many different things they ask for: the first spends the hour's last ban, the second is left alone.
            reader.askTimes(1, "GET", PLAIN, "/about", 200);
            late.askTimes(1, "GET", PLAIN, "/about", 200);
            Now.setOffset(start.plus(Duration.ofMinutes(10)));
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR,
                BanService.INSTANCE.autoBanBudget().made() + 1);
            attack(reader);
            assertThat(reader.banned()).as("step 1: within the budget").isEqualTo("Asked for 3 files no visitor asks for");
            attack(late);
            assertThat(late.banned()).as("step 1: past it").isNull();
            assertThat(BanService.INSTANCE.autoBanBudget().exhausted()).as("step 1: spent").isTrue();

            // 2. While others are served, two addresses that only attack, one of them loading the front page first:
            //    both banned all the same.
            late.askTimes(1, "GET", PLAIN, "/about", 200);
            for (String ip : List.of("203.0.113.82", "203.0.113.83")) {
                try (Visitor attacker = new Visitor(ip)) {
                    if (ip.endsWith("83")) {
                        attacker.askTimes(1, "GET", PLAIN, "/", 200);
                    }
                    attack(attacker);
                    assertThat(attacker.banned()).as("step 2: %s", ip)
                        .isEqualTo("Asked for 3 files no visitor asks for");
                }
            }

            // 3. Three probes and nothing else say too little: a visitor of a broken site may have asked for them.
            try (Visitor unsure = new Visitor("203.0.113.84")) {
                unsure.askTimes(3, "GET", PLAIN, "/.env", 404);
                assertThat(unsure.banned()).as("step 3: one thing, asked three times").isNull();
            }

            // 4. A server that just started, and one that serves nobody, cannot tell an attacker from a visitor.
            AnsweredVisitors.INSTANCE.resetForTests(Now.millis());
            late.askTimes(1, "GET", PLAIN, "/about", 200);
            try (Visitor early = new Visitor("203.0.113.85"); Visitor alone = new Visitor("203.0.113.86")) {
                attack(early);
                assertThat(early.banned()).as("step 4: just started").isNull();
                AnsweredVisitors.INSTANCE.resetForTests(Now.millis() - hours);
                attack(alone);
                assertThat(alone.banned()).as("step 4: nobody is served").isNull();
            }
        } finally {
            Now.setOffset(start);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, budget);
        }
    }

    /** Asks for eight paths nothing answers and three files no visitor asks for. */
    private static void attack(Visitor visitor) throws IOException {
        for (int path = 1; path <= 8; path++) {
            visitor.askTimes(1, "GET", PLAIN, "/old-" + path, 404);
        }
        visitor.askTimes(3, "GET", PLAIN, "/.env", 404);
    }

    @Test
    void aSiteThatServesMakesNobodyAScannerAndOneThatFailsHidesNone() throws Exception {
        for (Map.Entry<String, Integer> site : Map.of(GENEROUS, 200, BROKEN, 500, DEAD, 503).entrySet()) {
            // 1. A file from a site that really serves it, and software the answer does not say is missing.
            try (Visitor visitor = new Visitor("203.0.113." + (site.getValue() / 100 + 40 + site.getValue() % 10))) {
                if (site.getValue() == 200) {
                    visitor.askTimes(4, "GET", site.getKey(), "/appsettings.json", 200);
                }
                visitor.askTimes(4, "GET", site.getKey(), "/wp-admin/setup.php", site.getValue());
                assertThat(visitor.score()).as("step 1: %s", site.getKey()).isZero();

                // 2. A sign-in that app never judged is no failed one.
                if (site.getValue() != 200) {
                    visitor.askTimes(14, "POST", site.getKey(), "/wp-login.php", site.getValue());
                    visitor.askTimes(14, "POST", site.getKey(), "/xmlrpc.php", site.getValue());
                    assertThat(visitor.score()).as("step 2: sign-ins at %s", site.getKey()).isZero();
                }
                assertThat(visitor.banned()).as("step 2: %s bans nobody", site.getKey()).isNull();

                // 3. A file no visitor asks for is no less asked for because the site fails.
                if (site.getValue() != 200) {
                    visitor.askTimes(3, "GET", site.getKey(), "/appsettings.json", site.getValue());
                    assertThat(visitor.banned()).as("step 3: %s", site.getKey())
                        .isEqualTo("Asked for 3 files no visitor asks for");
                }
            }
        }
    }

    @Test
    void aPasswordGuesserIsBanned() throws Exception {
        // 1. Eight refused sign-ins stay under the threshold, the ninth bans.
        try (Visitor guesser = new Visitor("203.0.113.50")) {
            guesser.askTimes(8, "POST", WORDPRESS, "/wp-login.php", 200);
            assertThat(guesser.banned()).as("step 1: eight refused sign-ins").isNull();
            guesser.askTimes(1, "POST", WORDPRESS, "/wp-login.php", 200);
            assertThat(guesser.banned()).as("step 1: the ninth")
                .isEqualTo("Failed to sign in to a site 9 times, faster than a person types");
            assertThat(guesser.banEnds()).as("step 1: for 30 days").isEqualTo(30 * 24);
        }

        // 2. Twelve calls whose outcome cannot be told stay under it, the thirteenth bans.
        try (Visitor caller = new Visitor("203.0.113.51")) {
            caller.askTimes(12, "POST", WORDPRESS, "/xmlrpc.php", 200);
            assertThat(caller.banned()).as("step 2: twelve calls").isNull();
            caller.askTimes(1, "POST", WORDPRESS, "/xmlrpc.php", 200);
            assertThat(caller.banned()).as("step 2: the thirteenth")
                .isEqualTo("Tried to sign in to a site 13 times in a short time");
        }

        // 3. The address's own access rule refuses both paths before WordPress sees them: the guesser is banned too.
        try (Visitor refused = new Visitor("203.0.113.52")) {
            refused.askTimes(6, "POST", CLOSED, "/xmlrpc.php", 403);
            refused.askTimes(6, "POST", CLOSED, "/wp-login.php", 403);
            assertThat(refused.banned()).as("step 3: twelve refused attempts").isNull();
            refused.askTimes(1, "POST", CLOSED, "/xmlrpc.php", 403);
            assertThat(refused.banned()).as("step 3: the thirteenth")
                .isEqualTo("Tried to sign in to a site 13 times in a short time");
        }
    }

    /** An app that says itself how a sign-in ended: counted as WordPress's form is, and never read by the visitor. */
    @Test
    void whatAnAppTellsOfItsSignInsCounts() throws Exception {
        List<SecurityEvent> reported = new CopyOnWriteArrayList<>();
        SecurityEventSink sink = reported::add;
        SecurityEvents.addSink(sink);
        try (Visitor visitor = new Visitor("203.0.113.90"); Visitor guesser = new Visitor("203.0.113.91")) {
            // 1. A wrong password counts as WordPress's form shown again, an account nobody has double; the one that
            //    locks the account is one try. Each is reported once, by its site.
            Map<String, Integer> worth = new LinkedHashMap<>();
            worth.put("/wrong", 3);
            worth.put("/nobody", 6);
            worth.put("/locking", 3);
            worth.put("/locked", 3);
            worth.put("/stale-form", 2);
            int score = 0;
            for (Map.Entry<String, Integer> told : worth.entrySet()) {
                visitor.askTimes(1, "POST", TELLING, told.getKey(), 200);
                assertThat(visitor.score()).as("step 1: %s", told.getKey()).isEqualTo(score += told.getValue());
            }
            visitor.askTimes(1, "POST", TELLING, "/crash", 500);
            assertThat(visitor.score()).as("step 1: said in an answer that failed").isEqualTo(score += 3);
            assertThat(reported).extracting(SecurityEvent::type).as("step 1: one event a request").containsExactly(
                SecurityEventTypes.SITE_LOGIN_FAILED, SecurityEventTypes.SITE_LOGIN_UNKNOWN_ACCOUNT,
                SecurityEventTypes.SITE_LOGIN_FAILED, SecurityEventTypes.SITE_LOGIN_FAILED,
                SecurityEventTypes.CSRF_FAILURE, SecurityEventTypes.SITE_LOGIN_FAILED);
            assertThat(reported.get(1).detail()).as("step 1: of its site").containsEntry("domain", TELLING)
                .containsEntry("signal", "hohenheim:told_by_app");

            // 2. A ban or a server's word is nothing an app can say: that page is a good answer like any other.
            visitor.askTimes(1, "GET", TELLING, "/verdict", 200);
            assertThat(visitor.score()).as("step 2: forgiven, as for any page").isEqualTo(score - 2);
            assertThat(reported).as("step 2: and nothing reported").hasSize(6);

            // 3. A visitor's own question is no question: the app answers the proxy's alone, once.
            assertThat(visitor.ask("GET", TELLING, "/nobody", "X-Zenit-Tell-Security-Events: 0\r\n"
                + "x-zenit-tell-security-events: please\r\n")).as("step 3").isEqualTo(200);
            visitor.score();
            assertThat(reported).as("step 3: the proxy heard it").hasSize(7);

            // 4. A sign-in that worked forgives the refused ones there and makes the address known at a site only.
            visitor.askTimes(1, "POST", TELLING, "/right", 200);
            assertThat(visitor.score()).as("step 4: nothing stands").isZero();
            KnownPeople.INSTANCE.awaitPendingWrites();
            assertThat(known("203.0.113.90").get(KnownAddressModel.SITE_ON)).as("step 4: the day").isNotNull();
            assertThat(known("203.0.113.90").get(KnownAddressModel.PANEL_ON)).as("step 4: not of the panel").isNull();

            // 5. Four accounts nobody has stay under the threshold, the fifth bans, in words.
            guesser.askTimes(4, "POST", TELLING, "/nobody", 200);
            assertThat(guesser.banned()).as("step 5: four").isNull();
            guesser.askTimes(1, "POST", TELLING, "/nobody", 200);
            assertThat(guesser.banned()).as("step 5: the fifth").isEqualTo("Tried to sign in to a site 5 times, to"
                + " accounts that do not exist, faster than a person types");
        } finally {
            SecurityEvents.removeSink(sink);
        }
    }

    /** Somebody who forgot a password is out for an hour, and once known never again over that; a guesser still is. */
    @Test
    void whoForgotAPasswordIsOutForAnHourAndNeverAgainOnceSignedIn() throws Exception {
        Duration start = Now.offset();
        try (Visitor person = new Visitor("203.0.113.55")) {
            // 1. Nine wrong passwords typed ten seconds apart: an hour.
            person.typeWrongPasswords(9);
            assertThat(person.banned()).as("step 1").isEqualTo("Failed to sign in to a site 9 times");
            assertThat(person.banEnds()).as("step 1: for an hour").isEqualTo(1);
            assertThat(person.ask("GET", WORDPRESS, "/")).as("step 1: refused").isEqualTo(403);
        } finally {
            Now.setOffset(Now.offset().plus(Duration.ofMinutes(61)));
        }
        try (Visitor person = new Visitor("203.0.113.55")) {
            // 2. After the hour, with no sweep, they get in: the address is a known one from then on.
            person.askTimes(1, "POST", WORDPRESS, "/wp-login.php?right", 302);
            person.score();
            KnownPeople.INSTANCE.awaitPendingWrites();
            assertThat(known("203.0.113.55").get(KnownAddressModel.PANEL_ON))
                .as("step 2: at a site, not at the panel").isNull();

            // 3. Another day of forgetting bans nobody, though every failure counts.
            Now.setOffset(Now.offset().plus(Duration.ofDays(1)));
            person.typeWrongPasswords(12);
            assertThat(person.score()).as("step 3: twelve failures").isEqualTo(36);
            BanService.INSTANCE.awaitPendingWrites();
            assertThat(BanService.INSTANCE.blockingNow("203.0.113.55")).as("step 3: no ban").isEmpty();

            // 4. A program guessing from the same address is banned all the same, as the address's second time.
            Now.setOffset(Now.offset().plus(Duration.ofMinutes(10)));
            person.askTimes(9, "POST", WORDPRESS, "/wp-login.php", 200);
            person.score();
            BanService.INSTANCE.awaitPendingWrites();
            assertThat(person.banEnds()).as("step 4: 30 days").isEqualTo(30 * 24);
            assertThat(BanService.INSTANCE.blockingNow("203.0.113.55").getFirst().get(BanModel.REASON)).as("step 4")
                .isEqualTo("Failed to sign in to a site 9 times, faster than a person types; the second ban of this"
                    + " address in a year");

            // 5. A site whose address asks its visitors to sign in: a refused one is nobody known, one let in is.
            try (Visitor anna = new Visitor("203.0.113.57")) {
                assertThat(anna.signInAtTheDoor("wrong")).as("step 5: refused").isEqualTo(401);
                KnownPeople.INSTANCE.awaitPendingWrites();
                assertThat(known("203.0.113.57")).as("step 5: refused, nobody known").isNull();
                assertThat(anna.signInAtTheDoor("correct horse")).as("step 5: let in").isEqualTo(200);
                KnownPeople.INSTANCE.awaitPendingWrites();
                assertThat(known("203.0.113.57").get(KnownAddressModel.SITE_ON)).as("step 5: the day").isNotNull();
            }
        } finally {
            Now.setOffset(start);
        }
    }

    /** Whoever uses this Hohenheim's own panel or tools is never banned by a program's rules, nor told of elsewhere. */
    @Test
    void whoUsesThePanelIsNeverBannedAutomatically() throws Exception {
        String key = ApiKeyService.create(TenantConduits.operator(), TenantConduits.operatorUser().get(UserModel.ID),
            "known-people", List.of("hohenheim.*"), null).plaintext();
        HttpRequest.Builder panel = HttpRequest.newBuilder(URI.create(APP.baseUrl() + "/admin"))
            .header("X-Forwarded-For", "203.0.113.56");

        // 1. A visitor of the sign-in page is nobody known; a request with a key is.
        APP.client().send(panel.build(), HttpResponse.BodyHandlers.discarding());
        KnownPeople.INSTANCE.awaitPendingWrites();
        assertThat(ProtectedVisitors.isReported(probe("203.0.113.56"))).as("step 1: not signed in").isTrue();
        APP.client().send(panel.header("Authorization", "Bearer " + key).build(),
            HttpResponse.BodyHandlers.discarding());
        KnownPeople.INSTANCE.awaitPendingWrites();
        assertThat(known("203.0.113.56").get(KnownAddressModel.PANEL_ON)).as("step 1: the day").isNotNull();

        // 2. They try their own site with a scanner: counted, never banned, and no other server hears of the scan.
        try (Visitor operator = new Visitor("203.0.113.56")) {
            operator.askTimes(4, "GET", WORDPRESS, "/.env", 404);
            assertThat(operator.score()).as("step 2: counted").isEqualTo(36);
            BanService.INSTANCE.awaitPendingWrites();
            assertThat(BanService.INSTANCE.blockingNow("203.0.113.56")).as("step 2: not banned").isEmpty();
        }
        assertThat(ProtectedVisitors.isReported(probe("203.0.113.56"))).as("step 2: the scan stays here").isFalse();
        assertThat(ProtectedVisitors.isReported(new SecurityEvent(SecurityEventTypes.AUTH_LOGIN_SUCCEEDED,
            "203.0.113.56", Now.millis(), null))).as("step 2: a sign-in is told").isTrue();
    }

    /** A search engine asks for what others link to: it earns no ban, and one address's name says nothing. */
    @Test
    void aVerifiedCrawlerIsNeverScoredNorBannedAutomatically() throws Exception {
        String crawler = "203.0.113.70";
        String rented = "203.0.113.71";
        KnownVisitors.verified(crawler, "Googlebot");
        KnownVisitors.hosting(rented);
        try {
            // 1. Probes and names nobody serves count for nothing, here and at the servers sharing the reputation.
            try (Visitor visitor = new Visitor(crawler)) {
                visitor.askTimes(5, "GET", PLAIN, "/.env", 404);
                visitor.askTimes(30, "GET", "nobody-serves-this.test", "/", 404);
                assertThat(visitor.score()).as("step 1: not scored").isZero();
                assertThat(visitor.banned()).as("step 1: not banned").isNull();
            }
            assertThat(ProtectedVisitors.isReported(probe(crawler))).as("step 1: nobody hears of it").isFalse();

            // 2. No automatic ban is made of it whoever asks for one; a person's own still works.
            BanService.INSTANCE.autoBan(crawler, SecurityEventTypes.PROBE, BanLadder.Suspect.PROGRAM, "seen");
            BanService.INSTANCE.awaitPendingWrites();
            assertThat(BanService.INSTANCE.blockingNow(crawler)).as("step 2: spared").isEmpty();
            Row ban = BanService.INSTANCE.createBan(crawler, "by hand", BanModel.SOURCE_MANUAL, null, null);
            assertThat(BanService.INSTANCE.isBanned(crawler)).as("step 2: by hand").isTrue();
            BanService.INSTANCE.lift(ban, "Test Admin");

            // 3. The same agent name from elsewhere spares nobody, and a hosting network is no reason for anything: its
            //    visitor is served until its third probe, like any other.
            try (Visitor visitor = new Visitor(rented)) {
                for (int probe = 1; probe <= 2; probe++) {
                    assertThat(visitor.ask("GET", PLAIN, "/.env", "User-Agent: Googlebot/2.1\r\n"))
                        .as("step 3: probe %d", probe).isEqualTo(404);
                }
                assertThat(visitor.banned()).as("step 3: two probes").isNull();
                visitor.askTimes(1, "GET", PLAIN, "/", 200);
                visitor.askTimes(1, "GET", PLAIN, "/.env", 404);
                assertThat(visitor.banned()).as("step 3: three").isEqualTo("Asked for 3 files no visitor asks for");
            }
        } finally {
            KnownVisitors.forget();
        }
    }

    /** @return what is remembered of the people at an address, null for nobody known */
    private static Row known(String ip) {
        return Models.get(KnownAddressModel.class).find().where(KnownAddressModel.ADDRESS.eq(ip)).first();
    }

    private static SecurityEvent probe(String ip) {
        return new SecurityEvent(SecurityEventTypes.PROBE, ip, Now.millis(), null);
    }

    @Test
    void ourOwnAddressesAreNeverJudged() throws Exception {
        String operator = "203.0.113.60";
        String linked = "203.0.113.61";
        List<SecurityEvent> reported = new CopyOnWriteArrayList<>();
        SecurityEventSink sink = reported::add;
        SecurityEvents.addSink(sink);
        Row server = linkedAt("https://" + linked + ":8443");
        try {
            // 1. The operator's address counts as ours from the moment the setting holds it, a linked server's once
            //    its link is stored; the list a server's sshd exempts names both.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of(operator));
            assertThat(ProtectedVisitors.protects(operator)).as("step 1: the operator, at once").isTrue();
            awaitProtected(linked, true);
            assertThat(ProtectedVisitors.ranges()).as("step 1: one answer for sshd too")
                .contains(operator + "/32", linked + "/32");
            assertThat(ProtectedVisitors.protects("203.0.113.62")).as("step 1: their neighbour is not").isFalse();

            // 2. Both do everything a scanner, a guesser and a hunter of names do, and stand at nothing.
            for (String ours : List.of(operator, linked)) {
                try (Visitor visitor = new Visitor(ours)) {
                    visitor.askTimes(5, "GET", PLAIN, "/.env", 404);
                    visitor.askTimes(10, "POST", WORDPRESS, "/wp-login.php", 200);
                    visitor.askTimes(14, "POST", WORDPRESS, "/xmlrpc.php", 200);
                    visitor.askTimes(30, "GET", "nobody-serves-this.test", "/", 404);
                    assertThat(visitor.score()).as("step 2: %s is not scored", ours).isZero();
                    assertThat(visitor.banned()).as("step 2: %s is not banned", ours).isNull();
                }

                // 3. An event another part of this server reports about it scores nothing either.
                SecurityEvents.report(SecurityEventTypes.AUTH_LOCKOUT, ours, null);
                assertThat(HohenheimSecurity.scorer().scoreOf(ours)).as("step 3: %s", ours).isZero();
            }
            assertThat(reported).as("step 3: nothing they asked was reported to anyone")
                .extracting(SecurityEvent::type).containsOnly(SecurityEventTypes.AUTH_LOCKOUT);

            // 4. No other way bans the linked server either: the guard every ban passes refuses it, in the words of any
            //    address this server works with, since who asks may not be shown that server.
            assertThat(BanService.protectionProblem(linked)).as("step 4: the guard of every ban")
                .isEqualTo("an address this server works with, such as its name server or a linked server");
        } finally {
            SecurityEvents.removeSink(sink);
            Models.get(LinkedServerModel.class).delete(server);
        }

        // 5. Once the link is gone its address is a visitor's like any other.
        awaitProtected(linked, false);
        assertThat(BanService.protectionProblem(linked)).as("step 5: no longer linked").isNull();
    }

    @Test
    void nothingAskedAtAnAddressCountsUntilTheMomentItNames() throws Exception {
        Duration start = Now.offset();
        List<SecurityEvent> reported = new CopyOnWriteArrayList<>();
        SecurityEventSink sink = reported::add;
        SecurityEvents.addSink(sink);
        try (Visitor guest = new Visitor("203.0.113.100"); Visitor late = new Visitor("203.0.113.101")) {
            // 1. Many people behind one connection ask whatever they like there: no points, no report, no ban.
            guest.askTimes(5, "GET", QUIZ, "/.env", 404);
            guest.askTimes(14, "POST", QUIZ, "/wp-login.php", 404);
            assertThat(guest.score()).as("step 1: no points").isZero();
            assertThat(guest.banned()).as("step 1: no ban").isNull();
            assertThat(reported).as("step 1: and nobody is told").isEmpty();

            // 2. What the same visitor asks at another address counts there, and a ban it earns there shuts it out of
            //    this one too.
            guest.askTimes(1, "GET", PLAIN, "/.env", 404);
            guest.askTimes(1, "GET", PLAIN, "/shop/.git/config", 404);
            guest.askTimes(1, "GET", PLAIN, "/backup.sql", 404);
            assertThat(guest.banned()).as("step 2: banned by what it asked elsewhere")
                .isEqualTo("Asked for 3 files no visitor asks for");
            assertThat(guest.ask("GET", QUIZ, "/")).as("step 2: who is banned stays out").isEqualTo(403);

            // 3. Past the moment everything counts again, by itself.
            Now.setOffset(start.plusHours(3));
            late.askTimes(1, "GET", QUIZ, "/.env", 404);
            late.askTimes(1, "GET", QUIZ, "/shop/.git/config", 404);
            late.askTimes(1, "GET", QUIZ, "/backup.sql", 404);
            assertThat(late.banned()).as("step 3: counted again").isEqualTo("Asked for 3 files no visitor asks for");
        } finally {
            Now.setOffset(start);
            SecurityEvents.removeSink(sink);
        }
    }
}
