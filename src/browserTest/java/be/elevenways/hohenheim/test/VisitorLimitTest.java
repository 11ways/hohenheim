package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.proxy.VisitorLimit;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.hohenheim.server.upstream.kinds.SiteVisitorLimits;
import be.elevenways.hohenheim.site.UnknownHostAnswer;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.RecordCodes;
import io.undertow.client.ClientCallback;
import io.undertow.client.ClientConnection;
import io.undertow.client.ClientExchange;
import io.undertow.client.ClientRequest;
import io.undertow.client.UndertowClient;
import io.undertow.server.DefaultByteBufferPool;
import io.undertow.util.Headers;
import io.undertow.util.HttpString;
import io.undertow.util.Methods;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.xnio.ChannelListeners;
import org.xnio.IoUtils;
import org.xnio.OptionMap;
import org.xnio.Options;
import org.xnio.Xnio;
import org.xnio.XnioWorker;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static be.elevenways.hohenheim.test.ProxyTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * How much one visitor may ask of one address, through the real proxy: what is past the number at once waits its turn
 * and what is past a minute's number is answered 429, before the app hears of either; and a request that ended, however
 * it did, holds nothing any more.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class VisitorLimitTest extends HohenheimTestBase {

    private static final String KEY = "visitor-limit-front-key";

    /** An address that follows the settings. */
    private static final String PLAIN = "plain.limit.test";
    /** An address allowing one visitor two requests at once. */
    private static final String STRICT = "strict.limit.test";
    /** An address that switched both limits off for itself. */
    private static final String OPEN = "open.limit.test";
    /** An address allowing one visitor five requests a minute. */
    private static final String SLOW = "slow.limit.test";
    /** An address allowing one request at once, which shows at once whether a place is held. */
    private static final String SINGLE = "single.limit.test";
    /** As {@link #SINGLE}, cutting an exchange on which nothing moved for two seconds. */
    private static final String IMPATIENT = "impatient.limit.test";
    /** As {@link #SINGLE}, its app not running. */
    private static final String DEAD = "dead.limit.test";
    /** An address stricter for visitors from China, allowing a verified crawler three at once and four a minute. */
    private static final String CHOOSY = "choosy.limit.test";
    private static final String REFUSING = "refusing.limit.test";
    /** As {@link #SINGLE} and refusing China, but counting nothing against its visitors for an hour. */
    private static final String UNCOUNTED = "uncounted.limit.test";

    private static HeldApp app;
    private static ProxyServer proxy;
    private static ExecutorService visitors;
    private static XnioWorker worker;
    private static DefaultByteBufferPool pool;

    @BeforeAll
    static void serve() throws Exception {
        HohenheimSecurity.boot();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of(KEY));
        app = new HeldApp();
        visitors = Executors.newVirtualThreadPerTaskExecutor();
        worker = Xnio.getInstance().createWorker(OptionMap.create(Options.WORKER_IO_THREADS, 2));
        pool = new DefaultByteBufferPool(true, 8192);
        address(PLAIN, app.port(), Map.of());
        address(STRICT, app.port(), Map.of("limit_at_once", 2));
        address(OPEN, app.port(), Map.of("limit_at_once", 0, "limit_per_minute", 0));
        address(SLOW, app.port(), Map.of("limit_per_minute", 5));
        address(SINGLE, app.port(), Map.of("limit_at_once", 1));
        address(IMPATIENT, app.port(), Map.of("limit_at_once", 1, "request_timeout", 0, "idle_timeout", 2));
        address(DEAD, 1, Map.of("limit_at_once", 1));
        address(CHOOSY, app.port(), Map.of("stricter_countries", List.of("cn"), "crawler_limit_at_once", 3,
            "crawler_limit_per_minute", 4));
        address(REFUSING, app.port(), Map.of("refused_countries", List.of("CN")));
        address(UNCOUNTED, app.port(), Map.of("limit_at_once", 1, "refused_countries", List.of("CN"),
            SiteVisitorLimits.UNCOUNTED_UNTIL, Now.instant().plus(Duration.ofHours(1))));
        proxy = startProxy();
    }

    @AfterAll
    static void stop() throws Exception {
        if (proxy != null) proxy.stop();
        if (app != null) app.close();
        if (visitors != null) visitors.shutdownNow();
        if (worker != null) worker.shutdownNow();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
    }

    private static void address(String host, int port, Map<String, Object> own) {
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("forward_host", "127.0.0.1", "forward_port", port,
            "websocket_upgrade", true));
        settings.putAll(own);
        setupSiteWithDomain("hohenheim:address", host, "exact", settings);
    }

    /** The lines of a trusted front saying which visitor asks. */
    private static String[] from(String visitor) {
        return new String[] {"X-Hohenheim-Key: " + KEY, "X-Real-IP: " + visitor};
    }

    private static String page(String visitor, String host) throws Exception {
        return rawRequest(httpPort(proxy), host, "/page", from(visitor));
    }

    /** Asks {@code times} requests together, each on a connection of its own, that the app holds. */
    private static List<CompletableFuture<String>> together(int times, String host, String... headers) {
        List<CompletableFuture<String>> answers = new ArrayList<>();
        for (int i = 0; i < times; i++) {
            answers.add(asking(proxy, host, "/held", headers));
        }
        return answers;
    }

    private static CompletableFuture<String> asking(ProxyServer asked, String host, String path, String... headers) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return rawRequest(httpPort(asked), host, path, headers);
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        }, visitors);
    }

    /** Whether so many requests are at the app and so many wait their turn. */
    private static boolean atTheAppAndWaiting(int held, int waiting) {
        return app.holds() == held && VisitorLimit.requestsWaiting() == waiting;
    }

    private static void until(String what, BooleanSupplier condition) {
        Poll.until(what, Duration.ofSeconds(8), Duration.ofMillis(10), condition);
    }

    private static List<String> answered(List<CompletableFuture<String>> asked) {
        return asked.stream().filter(CompletableFuture::isDone).map(CompletableFuture::join).toList();
    }

    /**
     * Lets the app answer everything it holds and everything that gets its turn by that, and waits until no visitor
     * holds a place anywhere: each request was served, whether it waited or not.
     */
    private static void settle(List<CompletableFuture<String>> asked) {
        until("every request is answered", () -> {
            app.answerAll();
            return answered(asked).size() == asked.size();
        });
        assertThat(answered(asked)).as("every request is served").allMatch(answer -> answer.startsWith("HTTP/1.1 200"));
        untilNobodyHoldsOrWaits();
        asked.clear();
    }

    private static void untilNobodyHoldsOrWaits() {
        until("no visitor holds a place or waits for one",
            () -> VisitorLimit.visitorsInFlight() == 0 && VisitorLimit.requestsWaiting() == 0);
    }

    @Test
    void aVisitorHasSoManyRequestsAtOnceAtOneAddress() throws Exception {
        String visitor = "203.0.113.10";
        String unknownHosts = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.UNKNOWN_HOSTS);
        List<CompletableFuture<String>> asked = new ArrayList<>();
        try {
            // 1. An address without a limit, as every address was: all 60 at once from one visitor reach its app.
            asked.addAll(together(60, OPEN, from(visitor)));
            until("step 1: the app holds all 60", () -> app.holds() == 60);
            settle(asked);

            // 2. An address that follows the settings: 30 of the 60 reach its app, the others wait and none is refused.
            asked.addAll(together(60, PLAIN, from(visitor)));
            until("step 2: the app holds 30 and 30 wait", () -> atTheAppAndWaiting(30, 30));
            assertThat(answered(asked)).as("step 2: nobody is refused").isEmpty();

            // 3. Another visitor is served meanwhile, and so is this one at another address.
            assertThat(page("203.0.113.11", PLAIN)).as("step 3: another visitor").startsWith("HTTP/1.1 200");
            assertThat(page(visitor, OPEN)).as("step 3: another address").startsWith("HTTP/1.1 200");
            assertThat(page(visitor, STRICT)).as("step 3: another address with a limit").startsWith("HTTP/1.1 200");

            // 4. One of the 30 ends: one that waited takes its place at once.
            app.answerOne();
            until("step 4: one is answered, one more waits no longer",
                () -> answered(asked).size() == 1 && atTheAppAndWaiting(30, 29));

            // 5. Everything ends: all 60 were served, and nothing is held.
            settle(asked);

            // 6. An IPv6 /64 is one visitor, whatever address of it asks; the next /64 is another.
            asked.addAll(together(15, PLAIN, from("2001:db8:5:5::1")));
            asked.addAll(together(16, PLAIN, from("2001:db8:5:5:ffff::2")));
            until("step 6: the app holds 30 of one /64", () -> atTheAppAndWaiting(30, 1));
            assertThat(page("2001:db8:5:6::1", PLAIN)).as("step 6: the next /64").startsWith("HTTP/1.1 200");
            settle(asked);

            // 7. An address's own number wins over the setting, and a changed setting counts from the next request.
            asked.addAll(together(3, STRICT, from(visitor)));
            until("step 7: the address allows two", () -> atTheAppAndWaiting(2, 1));
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.VISITOR_LIMIT_AT_ONCE, 3);
            asked.addAll(together(4, PLAIN, from(visitor)));
            until("step 7: the setting allows three now", () -> atTheAppAndWaiting(5, 2));
            settle(asked);

            // 8. This installation's own visitors have no limit: a request from this machine, a never-ban address.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("203.0.113.200"));
            asked.addAll(together(10, PLAIN));
            asked.addAll(together(10, PLAIN, from("203.0.113.200")));
            until("step 8: the app holds all 20 past a limit of three", () -> app.holds() == 20);
            assertThat(VisitorLimit.visitorsInFlight()).as("step 8: and none is counted").isZero();
            settle(asked);

            // 9. Nor has anybody at an address that counts nothing for now, whose own limit is one.
            asked.addAll(together(10, UNCOUNTED, from(visitor)));
            until("step 9: the app holds all ten", () -> app.holds() == 10);
            assertThat(VisitorLimit.visitorsInFlight()).as("step 9: and none is counted").isZero();
            settle(asked);

            // 10. A name nobody serves is not that address's own, though it answers it: its limit of one holds there.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.UNKNOWN_HOSTS_SITE, UNCOUNTED.replace('.', '-'));
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.UNKNOWN_HOSTS, UnknownHostAnswer.SITE.storageKey());
            asked.addAll(together(2, "nobody.limit.test", from(visitor)));
            until("step 10: one at once", () -> atTheAppAndWaiting(1, 1));
            settle(asked);

            // 11. Past its moment the address has its limit again.
            Now.setOffset(Duration.ofHours(2));
            asked.addAll(together(2, UNCOUNTED, from(visitor)));
            until("step 11: one at once again", () -> atTheAppAndWaiting(1, 1));
        } finally {
            Now.setOffset(Duration.ZERO);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.UNKNOWN_HOSTS, unknownHosts);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.UNKNOWN_HOSTS_SITE, "");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.VISITOR_LIMIT_AT_ONCE, 30);
            settle(asked);
        }
    }

    /**
     * What a browser asks in one go is served whole, however many files the page has; what no page asks meets refusals,
     * and so does what waits too long.
     */
    @Test
    void aPageOfManyFilesIsServedWholeAndAScanIsNot() throws Exception {
        List<Asked> files = new ArrayList<>();
        List<Asked> scan = new ArrayList<>();
        try (ClientConnection reader = Asked.connect(proxy); ClientConnection scanner = Asked.connect(proxy)) {
            // 1. A page of 150 files over one HTTP/2 connection: 30 reach the app, the others wait.
            app.forgetMost();
            for (int i = 0; i < 150; i++) {
                files.add(Asked.on(reader, PLAIN, "203.0.113.70", "/held").reading());
            }
            until("step 1: 30 are at the app, 120 wait", () -> atTheAppAndWaiting(30, 120));

            // 2. The app answers in its own time: every file arrives, and it never had more than 30 of them.
            until("step 2: the whole page is answered", () -> {
                app.answerAll();
                return files.stream().allMatch(Asked::isAnswered);
            });
            for (Asked file : files) {
                assertThat(file.status()).as("step 2: a file of the page").isEqualTo(200);
            }
            assertThat(app.most()).as("step 2: at the app at once").isEqualTo(30);
            untilNobodyHoldsOrWaits();

            // 3. 400 at once: 30 reach the app and 150 wait, the others are answered 429 at once.
            for (int i = 0; i < 400; i++) {
                scan.add(Asked.on(scanner, PLAIN, "203.0.113.71", "/held").reading());
            }
            until("step 3: 220 are refused", () -> atTheAppAndWaiting(30, 150)
                && scan.stream().filter(Asked::isAnswered).count() == 220);
            for (Asked refused : scan.stream().filter(Asked::isAnswered).toList()) {
                assertThat(refused.status()).as("step 3: refused").isEqualTo(429);
                assertThat(refused.header(Headers.RETRY_AFTER)).as("step 3: may ask again in a second").isEqualTo("1");
            }
            assertThat(page("203.0.113.72", PLAIN)).as("step 3: another visitor").startsWith("HTTP/1.1 200");

            // 4. The app stays silent: whoever waited ten seconds is refused, and what is at the app goes on.
            Now.setOffset(Duration.ofSeconds(10));
            until("step 4: nobody waits any more", () -> atTheAppAndWaiting(30, 0)
                && scan.stream().filter(Asked::isAnswered).count() == 370);
            app.answerAll();
            until("step 4: the app answered the others", () -> scan.stream().allMatch(Asked::isAnswered));
            assertThat(scan.stream().filter(asked -> asked.status() == 200).count()).as("step 4: served").isEqualTo(30);
            assertThat(HohenheimSecurity.scorer().scoreOf("203.0.113.71"))
                .as("step 4: a refusal weighs nothing for bans").isZero();
            untilNobodyHoldsOrWaits();
        } finally {
            Now.setOffset(Duration.ZERO);
            app.answerAll();
        }
    }

    /** Every way a visitor leaves while his request waits for the one place of {@link #SINGLE}. */
    private enum Leaving {
        HANGING_UP,
        /** The turn comes before anybody asked whether he is still there. */
        HANGING_UP_AS_HIS_TURN_COMES,
        CLOSING_AN_HTTP2_CONNECTION,
        RESETTING_AN_HTTP2_UPLOAD
    }

    @ParameterizedTest
    @EnumSource(Leaving.class)
    void whoLeavesWhileHeWaitsGivesHisTurnUp(Leaving leaving) throws Exception {
        String visitor = "203.0.113." + (80 + leaving.ordinal());
        int before = app.arrived();
        List<CompletableFuture<String>> asked = new ArrayList<>(together(1, SINGLE, from(visitor)));
        try {
            until("step 1: the app has the first", () -> app.arrived() == before + 1);
            Asked left = switch (leaving) {
                case HANGING_UP, HANGING_UP_AS_HIS_TURN_COMES -> new Asked(SINGLE, visitor, "/held", "");
                case CLOSING_AN_HTTP2_CONNECTION -> Asked.overHttp2(SINGLE, visitor, "/held");
                case RESETTING_AN_HTTP2_UPLOAD -> Asked.overHttp2(SINGLE, visitor, "/upload");
            };
            until("step 1: the second waits", () -> VisitorLimit.requestsWaiting() == 1);

            // 2. He leaves: nobody waits any more, while the first is still at the app.
            if (leaving == Leaving.RESETTING_AN_HTTP2_UPLOAD) {
                left.resetRequest();
            } else {
                left.close();
            }
            if (leaving != Leaving.HANGING_UP_AS_HIS_TURN_COMES) {
                until("step 2: his turn is given up", () -> VisitorLimit.requestsWaiting() == 0);
                assertThat(app.holds()).as("step 2: the first is still there").isEqualTo(1);
            }

            // 3. The first ends: nothing is held, and the app never heard of the one who left.
            settle(asked);
            assertThat(app.arrived()).as("step 3: the app was asked once").isEqualTo(before + 1);
            assertThat(page(visitor, SINGLE)).as("step 3: the visitor is served again").startsWith("HTTP/1.1 200");
            left.close();
        } finally {
            app.answerAll();
        }
    }

    /** A proxy that stops takes nobody's place or turn with it, over either protocol. */
    @Test
    void aProxyThatStopsLetsGoOfWhoWaits() throws Exception {
        String over1 = "203.0.113.90";
        String over2 = "203.0.113.91";
        ProxyServer other = startProxy();
        try (ClientConnection connection = Asked.connect(other)) {
            // 1. Each visitor has one request at the app and one that waits.
            List<CompletableFuture<String>> asked = List.of(asking(other, SINGLE, "/held", from(over1)),
                asking(other, SINGLE, "/held", from(over1)));
            Asked.on(connection, SINGLE, over2, "/held");
            Asked.on(connection, SINGLE, over2, "/held");
            until("step 1: two at the app, two wait", () -> atTheAppAndWaiting(2, 2));

            // 2. It stops: every request ends, and nobody holds or waits.
            other.stop();
            until("step 2: every request ended", () -> asked.stream().allMatch(CompletableFuture::isDone));
            untilNobodyHoldsOrWaits();
        } finally {
            app.answerAll();
        }
    }

    /**
     * What the spam service says of an address changes its visitor's limit and nothing else, and who nothing is known
     * of is an ordinary visitor.
     */
    @Test
    void whatIsKnownOfAVisitorDecidesItsLimit() throws Exception {
        String rented = "203.0.113.50";
        String crawler = "203.0.113.51";
        String abroad = "203.0.113.52";
        String pretender = "203.0.113.53";
        String unknown = "203.0.113.54";
        List<CompletableFuture<String>> asked = new ArrayList<>();
        try {
            KnownVisitors.hosting(rented);
            KnownVisitors.verified(crawler, "Googlebot");
            KnownVisitors.living(abroad, "CN");
            KnownVisitors.hostingToldByAnOldService(unknown);

            // 1. From a hosting network 20 of 35 at once reach the app; an address with a limit of its own is stricter
            //    by as much (two at once leave one), and one without a limit stays without.
            requireServed("step 1: from a hosting network", rented, PLAIN, 20, asked);
            requireServed("step 1: where a visitor may ask two", rented, STRICT, 1, asked);
            requireServed("step 1: where nobody has a limit", rented, OPEN, 35, asked);

            // 2. A country is ordinary, but at the address that is stricter for it.
            requireServed("step 2: from China", abroad, PLAIN, 30, asked);
            requireServed("step 2: from China, where that is stricter", abroad, CHOOSY, 20, asked);
            for (String refusing : List.of(REFUSING, UNCOUNTED)) {
                assertThat(page(abroad, refusing)).as("step 2: from China, where that is refused, counted or not")
                    .startsWith("HTTP/1.1 403");
            }
            assertThat(page(rented, REFUSING)).as("step 2: from elsewhere").startsWith("HTTP/1.1 200");

            // 3. A verified crawler has a limit of its own, at once and a minute, hosting network or not; whoever only
            //    calls itself one is an ordinary visitor.
            asked.addAll(together(4, CHOOSY, from(crawler)));
            until("step 3: three of a verified crawler", () -> atTheAppAndWaiting(3, 1));
            assertThat(page(crawler, CHOOSY)).as("step 3: its fifth of the minute").startsWith("HTTP/1.1 429");
            settle(asked);
            asked.addAll(together(35, CHOOSY, from(pretender)[0], from(pretender)[1],
                "User-Agent: Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"));
            until("step 3: a name is never read", () -> atTheAppAndWaiting(30, 5));
            settle(asked);

            // 4. A spam service that verifies no crawlers says nothing of a network either.
            requireServed("step 4: known of by an older spam service", unknown, PLAIN, 30, asked);

            // 5. The settings: a hosting network is never allowed more than anybody, and zero gives it as much.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.VISITOR_LIMIT_AT_ONCE, 10);
            requireServed("step 5: a lower ordinary limit", rented, PLAIN, 10, asked);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.VISITOR_LIMIT_AT_ONCE, 30);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.WATCHED_LIMIT_AT_ONCE, 0);
            requireServed("step 5: no stricter limit", rented, PLAIN, 30, asked);
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.VISITOR_LIMIT_AT_ONCE, 30);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.WATCHED_LIMIT_AT_ONCE, 20);
            KnownVisitors.forget();
            settle(asked);
        }
    }

    /** Asks 35 requests together and requires that so many reach the app, the others waiting their turn. */
    private static void requireServed(String what, String visitor, String host, int served,
                                      List<CompletableFuture<String>> asked) {
        asked.addAll(together(35, host, from(visitor)));
        until(what + ": " + served + " reach the app", () -> atTheAppAndWaiting(served, 35 - served));
        settle(asked);
    }

    /**
     * What an operator with several tabs, live streams and uploads and an assistant's tools hold open: 60 event
     * streams and WebSockets hold no place, 25 uploads hold one each, and a page is served beside them.
     */
    @Test
    void whatIsHeldOpenOnPurposeLeavesRoomForAPanelInFullUse() throws Exception {
        String operator = "203.0.113.30";
        List<Asked> open = new ArrayList<>();
        int before = app.arrived();
        try {
            for (int i = 1; i <= 60; i++) {
                Asked stream = new Asked(PLAIN, operator, i % 2 == 0 ? "/events" : "/socket", "");
                open.add(stream);
                assertThat(stream.status()).as("step 1: stream %d opens", i).isEqualTo(i % 2 == 0 ? 200 : 101);
            }
            until("step 1: no stream holds a place", () -> VisitorLimit.visitorsInFlight() == 0);
            for (int i = 0; i < 25; i++) {
                open.add(new Asked(PLAIN, operator, "/upload", "x"));
            }
            until("step 2: 25 uploads are under way", () -> app.arrived() == before + 60 + 25);
            assertThat(page(operator, PLAIN)).as("step 2: a page is served beside them").startsWith("HTTP/1.1 200");
        } finally {
            open.forEach(Asked::close);
            app.answerAll();
        }
        until("step 3: nothing stays held", () -> VisitorLimit.visitorsInFlight() == 0);
    }

    @Test
    void aVisitorHasSoManyRequestsAMinuteAtOneAddress() throws Exception {
        String visitor = "203.0.113.20";
        try {
            // 1. Five are served, the sixth is refused with the wait until one more is due: a fifth of a minute.
            for (int i = 1; i <= 5; i++) {
                assertThat(page(visitor, SLOW)).as("step 1: request %d", i).startsWith("HTTP/1.1 200");
            }
            String refused = page(visitor, SLOW);
            assertThat(refused).as("step 1: the sixth").startsWith("HTTP/1.1 429").endsWith("Too Many Requests");
            assertThat(Integer.parseInt(Objects.requireNonNull(headerValue(refused, "Retry-After"))))
                .as("step 1: its wait").isBetween(1, 12);
            assertThat(HohenheimSecurity.scorer().scoreOf(visitor)).as("step 1: a refusal weighs nothing for bans")
                .isZero();

            // 2. Another visitor and another address are not held up.
            assertThat(page("203.0.113.21", SLOW)).as("step 2: another visitor").startsWith("HTTP/1.1 200");
            assertThat(page(visitor, PLAIN)).as("step 2: another address").startsWith("HTTP/1.1 200");

            // 3. The wait over, one more is served and the next is refused.
            Now.setOffset(Duration.ofSeconds(13));
            assertThat(page(visitor, SLOW)).as("step 3: after the wait").startsWith("HTTP/1.1 200");
            assertThat(page(visitor, SLOW)).as("step 3: one more only").startsWith("HTTP/1.1 429");

            // 4. The setting counts for an address without a number of its own.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.VISITOR_LIMIT_PER_MINUTE, 2);
            String other = "203.0.113.22";
            assertThat(page(other, PLAIN)).as("step 4: first of two").startsWith("HTTP/1.1 200");
            assertThat(page(other, PLAIN)).as("step 4: second of two").startsWith("HTTP/1.1 200");
            assertThat(page(other, PLAIN)).as("step 4: the third").startsWith("HTTP/1.1 429");

            // 5. A request refused for the minute took no place.
            untilNobodyHoldsOrWaits();
        } finally {
            Now.setOffset(Duration.ZERO);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.VISITOR_LIMIT_PER_MINUTE, 400);
        }
    }

    /** Every way a request ends, each at an address allowing its visitor one request at once. */
    private enum Ending {
        ANSWERED("/held") {
            @Override void end(Asked asked) { app.answerOne(); }
        },
        /** The proxy asks a GET again when the app hangs up on it, so the app hangs up on every ask. */
        NOT_ANSWERED_BY_THE_APP("/gone") {
            @Override void end(Asked asked) {
                until("the proxy gives up asking", () -> {
                    app.answerAll();
                    return VisitorLimit.visitorsInFlight() == 0;
                });
                assertThat(app.arrived()).as("the proxy asked more than once").isGreaterThan(asked.arrivedBefore + 1);
            }
        },
        LEFT_HALFWAY_BY_THE_APP("/half-gone") {
            @Override void end(Asked asked) { app.answerOne(); }
        },
        LEFT_BEFORE_A_LATE_ANSWER("/held") {
            @Override void end(Asked asked) { asked.close(); app.answerOne(); }
        },
        LEFT_HALFWAY_A_LATE_END("/half") {
            @Override void end(Asked asked) { asked.close(); app.answerOne(); }
        },
        LEFT_WHILE_THE_APP_IS_SILENT("/held", IMPATIENT) {
            @Override void end(Asked asked) { asked.close(); }
        },
        NEVER_ANSWERED("/held", IMPATIENT) {
            @Override void end(Asked asked) { }
        },
        SILENT_HALFWAY("/half", IMPATIENT) {
            @Override void end(Asked asked) { }
        },
        AN_UPLOAD_BROKEN_OFF("/upload") {
            @Override void end(Asked asked) { asked.close(); }
        },
        OVER_HTTP2_ANSWERED("/held") {
            @Override void end(Asked asked) { app.answerOne(); }
        },
        OVER_HTTP2_LEFT_HALFWAY_BY_THE_APP("/half-gone") {
            @Override void end(Asked asked) { app.answerOne(); }
        },
        OVER_HTTP2_STREAM_RESET_HALFWAY("/half") {
            @Override void end(Asked asked) throws Exception { asked.resetStream(); }
        },
        OVER_HTTP2_CONNECTION_CLOSED_HALFWAY("/half") {
            @Override void end(Asked asked) { asked.close(); }
        },
        OVER_HTTP2_CONNECTION_CLOSED_BEFORE_THE_ANSWER("/held") {
            @Override void end(Asked asked) { asked.close(); }
        },
        OVER_HTTP2_SILENT_HALFWAY("/half", IMPATIENT) {
            @Override void end(Asked asked) { }
        };

        private final String path;
        private final String host;

        Ending(String path) {
            this(path, SINGLE);
        }

        Ending(String path, String host) {
            this.path = path;
            this.host = host;
        }

        abstract void end(Asked asked) throws Exception;

        Asked ask(String visitor) throws Exception {
            return name().startsWith("OVER_HTTP2") ? Asked.overHttp2(this.host, visitor, this.path)
                : new Asked(this.host, visitor, this.path, this == AN_UPLOAD_BROKEN_OFF ? "x" : "");
        }
    }

    @ParameterizedTest
    @EnumSource(Ending.class)
    void aPlaceComesBackHoweverTheRequestEnds(Ending ending) throws Exception {
        String visitor = "203.0.113." + (100 + ending.ordinal());
        int before = app.arrived();
        try (Asked asked = ending.ask(visitor)) {
            // 1. While the request is under way its visitor has no place left, and his next one waits.
            until("step 1: the app has the request", () -> app.arrived() == before + 1);
            CompletableFuture<String> next = asking(proxy, ending.host, "/page", from(visitor));
            until("step 1: the next one waits", () -> VisitorLimit.requestsWaiting() == 1);

            // 2. It ends: the one that waited takes its place and is served, and nothing stays held.
            ending.end(asked);
            assertThat(next.get(8, TimeUnit.SECONDS)).as("step 2: served in its turn").startsWith("HTTP/1.1 200");
            untilNobodyHoldsOrWaits();
        } finally {
            app.answerAll();
        }
    }

    @Test
    void anAppThatIsNotRunningKeepsNobodysPlace() throws Exception {
        for (int i = 1; i <= 3; i++) {
            assertThat(page("203.0.113.40", DEAD)).as("request %d is answered for the app, never refused", i)
                .startsWith("HTTP/1.1 50");
            until("its place comes back", () -> VisitorLimit.visitorsInFlight() == 0);
        }
    }

    /**
     * An operator sets the numbers: an address's own by its tool, cleared by null, a negative one refused by name; the
     * settings by the Blocking tool; and in the address's form, where an empty field shows the setting in force.
     */
    @Test
    void anOperatorSetsTheNumbersByToolAndInTheAddressForm() throws Exception {
        String tag = McpCalls.letters();
        McpHttpSession admin = McpCalls.presetSession(
            Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
            URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String atOnce = SiteVisitorLimits.AT_ONCE.key();
        String perMinute = SiteVisitorLimits.PER_MINUTE.key();
        String countries = SiteVisitorLimits.STRICTER_COUNTRIES;
        Row site = setupSite("hohenheim:address", "Limited " + tag, "limited-" + tag,
            new LinkedHashMap<>(Map.of("forward_host", "127.0.0.1", "forward_port", app.port())));
        int siteId = site.get(SiteModel.ID);
        String code = Objects.requireNonNull(RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf(siteId)));
        try {
            // 1. By tool: both numbers stored and read, one cleared by null, a negative one refused by its name.
            McpHttpSession.Answer set = admin.call("address_proxy_set", Map.of("code", code, atOnce, 7, perMinute, 90));
            assertThat(set.error()).as("step 1: " + set.text()).isFalse();
            assertThat(storedOf(siteId)).as("step 1: stored").containsEntry(atOnce, 7).containsEntry(perMinute, 90);
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 1: read")
                .contains(atOnce).contains(perMinute);
            Map<String, Object> cleared = new LinkedHashMap<>();
            cleared.put("code", code);
            cleared.put(perMinute, null);
            McpHttpSession.Answer clear = admin.call("address_proxy_set", cleared);
            assertThat(clear.error()).as("step 1: " + clear.text()).isFalse();
            assertThat(storedOf(siteId).get(perMinute)).as("step 1: left to the setting").isNull();
            McpHttpSession.Answer negative = admin.call("address_proxy_set", Map.of("code", code, atOnce, -1));
            assertThat(negative.error()).as("step 1: " + negative.text()).isTrue();
            assertThat(negative.text()).as("step 1: refused by its name").contains(atOnce);
            McpHttpSession.Answer quiet = admin.call("address_proxy_set", Map.of("code", code,
                SiteVisitorLimits.UNCOUNTED_UNTIL, "2031-05-02 23:30"));
            assertThat(quiet.error()).as("step 1: " + quiet.text()).isFalse();
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 1: in office time")
                .contains("2031-05-02 23:30");
            McpHttpSession.Answer known = admin.call("address_proxy_set", Map.of("code", code,
                "crawler_limit_at_once", 5, "crawler_limit_per_minute", 60, countries, List.of("CN", "RU")));
            assertThat(known.error()).as("step 1: " + known.text()).isFalse();
            assertThat(storedOf(siteId)).as("step 1: for crawlers and countries")
                .containsEntry("crawler_limit_at_once", 5).containsEntry("crawler_limit_per_minute", 60)
                .containsEntry(countries, List.of("CN", "RU"));
            McpHttpSession.Answer nowhere = admin.call("address_proxy_set", Map.of("code", code, countries,
                List.of("CN", "Atlantis")));
            assertThat(nowhere.error()).as("step 1: " + nowhere.text()).isTrue();
            assertThat(nowhere.text()).as("step 1: refused in words").contains(countries).contains("Choose one of the offered options");

            // 1b. The countries who may log in over SSH, by the same tool: whom they shut out is said first, and it cannot
            //     be known without their networks. A word that is no country is refused.
            McpHttpSession.Answer unsure = admin.call("settings_blocking_set", Map.of("ssh_countries", List.of("BE")));
            assertThat(unsure.error()).as("step 1b: " + unsure.text()).isTrue();
            assertThat(unsure.text()).as("step 1b").contains("cannot be read now").contains("confirmed");
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.SSH_COUNTRIES)).as("step 1b").isEmpty();
            McpHttpSession.Answer sure = admin.call("settings_blocking_set", Map.of("ssh_countries", List.of("BE"),
                "confirmed", 1));
            assertThat(sure.error()).as("step 1b: " + sure.text()).isFalse();
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.SSH_COUNTRIES)).as("step 1b")
                .containsExactly("BE");
            assertThat(admin.call("settings_blocking_set", Map.of("ssh_countries", List.of("Belgium"),
                "confirmed", 1)).error())
                .as("step 1b: no code").isTrue();
            assertThat(admin.call("settings_blocking_set", Map.of("ssh_countries", List.of())).error())
                .as("step 1b: everywhere again asks nothing").isFalse();

            // 2. The settings, by the Blocking tool.
            McpHttpSession.Answer blocking = admin.call("settings_blocking_set", Map.of("visitor_limit_at_once", 60,
                "visitor_limit_per_minute", 450, "watched_limit_at_once", 20, "watched_limit_per_minute", 200,
                "crawler_limit_at_once", 40, "crawler_limit_per_minute", 150));
            assertThat(blocking.error()).as("step 2: " + blocking.text()).isFalse();
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.VISITOR_LIMIT_AT_ONCE))
                .as("step 2: in force").isEqualTo(60);
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.WATCHED_LIMIT_PER_MINUTE))
                .as("step 2: for hosting networks").isEqualTo(200);
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.CRAWLER_LIMIT_AT_ONCE))
                .as("step 2: for verified crawlers").isEqualTo(40);

            // 3. The address's form: a folded section, its own number filled, the empty one showing the setting.
            navigateToApp("/admin/sites/" + siteId);
            waitForHydration();
            String section = "pl-card.zf-form-section[data-section$='" + HohenheimFormSections.VISITOR_LIMITS + "']";
            assertThat(page.locator(section).getAttribute("data-collapsed")).as("step 3: folded").isEqualTo("true");
            page.click(section + " pl-collapsible-trigger button");
            String own = section + " [data-path='settings." + atOnce + "'] input:not([type='hidden'])";
            String left = section + " [data-path='settings." + perMinute + "'] input:not([type='hidden'])";
            page.waitForSelector(own);
            assertThat(page.locator(section).textContent()).as("step 3: in words").contains("Visitor limits")
                .contains("At once").contains("Per minute").contains("Search engines: at once")
                .contains("Stricter for visitors from").contains("Needs the spam service.");
            assertThat(page.locator(own).inputValue()).as("step 3: its own number").isEqualTo("7");
            assertThat(page.locator(left).inputValue()).as("step 3: none of its own").isEmpty();
            assertThat(page.locator(left).getAttribute("placeholder")).as("step 3: the setting in force")
                .isEqualTo("450");

            // 4. Emptied and saved, the address follows the setting again and shows its number.
            page.locator(own).fill("");
            page.click(".cms-form-actions pl-button[type='submit']");
            page.waitForSelector("text=have been saved");
            assertThat(storedOf(siteId).get(atOnce)).as("step 4: left to the setting").isNull();
            assertThat(SiteVisitorLimits.uncountedUntilOf(storedOf(siteId))).as("step 4: the moment nothing counts"
                + " until stands through every other change").isEqualTo(Instant.parse("2031-05-02T21:30:00Z"));
            navigateToApp("/admin/sites/" + siteId);
            waitForHydration();
            assertThat(page.locator(own).getAttribute("placeholder")).as("step 4: the setting in force")
                .isEqualTo("60");
        } finally {
            Map<String, Object> defaults = new LinkedHashMap<>();
            defaults.put("visitor_limit_at_once", null);
            defaults.put("visitor_limit_per_minute", null);
            defaults.put("watched_limit_at_once", null);
            defaults.put("watched_limit_per_minute", null);
            defaults.put("crawler_limit_at_once", null);
            defaults.put("crawler_limit_per_minute", null);
            admin.call("settings_blocking_set", defaults);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> storedOf(int siteId) {
        return (Map<String, Object>) Models.get(SiteModel.class).findById(siteId).get(SiteModel.SETTINGS);
    }

    /** One request a visitor started and still has open, over HTTP/1.1 or as a stream of an HTTP/2 connection. */
    private static final class Asked implements AutoCloseable {

        private final Socket socket;
        private final ClientConnection connection;
        private final CompletableFuture<ClientExchange> sent = new CompletableFuture<>();
        private final CompletableFuture<ClientExchange> answer = new CompletableFuture<>();
        private final int arrivedBefore = app.arrived();

        /** Asks over HTTP/1.1; {@code sent} is the first part of a body of 1000 bytes, "" for no body. */
        Asked(String host, String visitor, String path, String sent) throws IOException {
            this.connection = null;
            this.socket = new Socket("127.0.0.1", httpPort(proxy));
            this.socket.setSoTimeout(8_000);
            String extra = switch (path) {
                case "/socket" -> "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n";
                case "/upload" -> "Content-Length: 1000\r\n";
                default -> "";
            };
            this.socket.getOutputStream().write(((sent.isEmpty() ? "GET " : "POST ") + path + " HTTP/1.1\r\nHost: "
                + host + "\r\n" + String.join("\r\n", from(visitor)) + "\r\n" + extra + "\r\n" + sent)
                .getBytes(StandardCharsets.ISO_8859_1));
            this.socket.getOutputStream().flush();
        }

        private Asked(ClientConnection connection) {
            this.socket = null;
            this.connection = connection;
        }

        static ClientConnection connect(ProxyServer to) throws IOException {
            return UndertowClient.getInstance().connect(URI.create("h2c-prior://127.0.0.1:" + httpPort(to)),
                worker, pool, OptionMap.EMPTY).get();
        }

        static Asked overHttp2(String host, String visitor, String path) throws Exception {
            return on(connect(proxy), host, visitor, path);
        }

        /** Asks over an HTTP/2 connection already open; an "/upload" sends the first byte of a body of 1000. */
        static Asked on(ClientConnection connection, String host, String visitor, String path) {
            Asked asked = new Asked(connection);
            boolean upload = path.equals("/upload");
            ClientRequest request = new ClientRequest().setMethod(upload ? Methods.POST : Methods.GET).setPath(path);
            request.getRequestHeaders().put(Headers.HOST, host);
            if (upload) request.getRequestHeaders().put(Headers.CONTENT_LENGTH, "1000");
            for (String line : from(visitor)) {
                String[] header = line.split(": ", 2);
                request.getRequestHeaders().put(new HttpString(header[0]), header[1]);
            }
            asked.connection.getIoThread().execute(() -> asked.connection.sendRequest(request, new ClientCallback<>() {
                @Override
                public void completed(ClientExchange sent) {
                    asked.sent.complete(sent);
                    if (upload) sendOneByte(sent);
                    sent.setResponseListener(new ClientCallback<>() {
                        @Override
                        public void completed(ClientExchange answered) {
                            asked.answer.complete(answered);
                        }

                        @Override
                        public void failed(IOException e) {
                            asked.answer.completeExceptionally(e);
                        }
                    });
                }

                @Override
                public void failed(IOException e) {
                    asked.answer.completeExceptionally(e);
                }
            }));
            return asked;
        }

        private static void sendOneByte(ClientExchange sent) {
            try {
                sent.getRequestChannel().write(ByteBuffer.wrap(new byte[] {'x'}));
                sent.getRequestChannel().flush();
            } catch (IOException failed) {
                throw new UncheckedIOException(failed);
            }
        }

        /** Takes the body of its HTTP/2 answer in as it comes, so the connection goes on to the next stream. */
        Asked reading() {
            this.answer.thenAccept(answered -> {
                answered.getResponseChannel().getReadSetter()
                    .set(ChannelListeners.drainListener(Long.MAX_VALUE, null, null));
                answered.getResponseChannel().resumeReads();
            });
            return this;
        }

        /** @return whether its HTTP/2 answer began */
        boolean isAnswered() {
            return this.answer.isDone();
        }

        /** @return a header of its HTTP/2 answer */
        String header(HttpString name) {
            return this.answer.join().getResponse().getResponseHeaders().getFirst(name);
        }

        /** @return the status of its answer as soon as it begins */
        int status() {
            if (this.socket == null) {
                return this.answer.join().getResponse().getResponseCode();
            }
            try {
                return this.statusLine();
            } catch (IOException failed) {
                throw new UncheckedIOException(failed);
            }
        }

        private int statusLine() throws IOException {
            StringBuilder line = new StringBuilder();
            for (int read = this.socket.getInputStream().read(); read >= 0 && read != '\n';
                    read = this.socket.getInputStream().read()) {
                line.append((char) read);
            }
            return Integer.parseInt(line.toString().split(" ")[1]);
        }

        /** Resets the stream before any answer, its body half sent, leaving its connection open. */
        void resetRequest() throws Exception {
            ClientExchange exchange = this.sent.get(5, TimeUnit.SECONDS);
            this.connection.getIoThread().execute(() -> IoUtils.safeClose(exchange.getRequestChannel()));
        }

        /** Resets the stream once its answer began, leaving its connection open. */
        void resetStream() throws Exception {
            ClientExchange began = this.answer.get(5, TimeUnit.SECONDS);
            this.connection.getIoThread().execute(() -> IoUtils.safeClose(began.getResponseChannel()));
        }

        @Override
        public void close() {
            IoUtils.safeClose(this.socket);
            IoUtils.safeClose(this.connection);
        }
    }

    /**
     * An app that holds what it is asked until the test lets it go. /page answers at once; /held answers late, /gone
     * hangs up instead; /half begins an answer and ends it late, /half-gone hangs up halfway; /events and /socket
     * open a stream; /upload answers once the whole body arrived.
     */
    private static final class HeldApp implements AutoCloseable {

        private final ServerSocket listener = new ServerSocket(0, 512, InetAddress.getByName("127.0.0.1"));
        private final Queue<CountDownLatch> held = new ConcurrentLinkedQueue<>();
        private final AtomicInteger arrived = new AtomicInteger();
        private final AtomicInteger most = new AtomicInteger();

        HeldApp() throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!this.listener.isClosed()) {
                    try {
                        Socket asked = this.listener.accept();
                        Thread.ofVirtual().start(() -> serve(asked));
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
        }

        int port() {
            return this.listener.getLocalPort();
        }

        /** @return how many requests wait for the test's word */
        int holds() {
            return this.held.size();
        }

        /** @return how many requests ever arrived that it did not answer at once */
        int arrived() {
            return this.arrived.get();
        }

        /** @return the most requests it held at once since {@link #forgetMost} */
        int most() {
            return this.most.get();
        }

        void forgetMost() {
            this.most.set(0);
        }

        /** Lets one of the requests held go, the oldest first. */
        void answerOne() {
            CountDownLatch oldest = this.held.poll();
            if (oldest != null) oldest.countDown();
        }

        /** Lets every request held go. */
        void answerAll() {
            while (!this.held.isEmpty()) answerOne();
        }

        private void hold() throws InterruptedException {
            CountDownLatch word = new CountDownLatch(1);
            this.held.add(word);
            this.most.accumulateAndGet(this.held.size(), Math::max);
            this.arrived.incrementAndGet();
            word.await();
        }

        private void serve(Socket asked) {
            try (asked) {
                InputStream in = asked.getInputStream();
                OutputStream out = asked.getOutputStream();
                StringBuilder head = new StringBuilder();
                while (head.indexOf("\r\n\r\n") < 0) {
                    int read = in.read();
                    if (read < 0) return;
                    head.append((char) read);
                }
                switch (head.toString().split(" ")[1]) {
                    case "/page" -> say(out, "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 4\r\n\r\npage");
                    case "/held" -> {
                        hold();
                        say(out, "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 4\r\n\r\nheld");
                    }
                    case "/gone" -> hold();
                    case "/half", "/half-gone" -> {
                        say(out, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\npart\r\n");
                        hold();
                        if (!head.toString().contains("/half-gone")) say(out, "4\r\nrest\r\n0\r\n\r\n");
                    }
                    case "/events" -> {
                        say(out, "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                            + "Transfer-Encoding: chunked\r\n\r\n9\r\ndata: 1\n\n\r\n");
                        hold();
                    }
                    case "/socket" -> {
                        say(out, "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n"
                            + "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n");
                        hold();
                    }
                    case "/upload" -> {
                        this.arrived.incrementAndGet();
                        in.readNBytes(1000);
                    }
                    default -> say(out, "HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
                }
            } catch (IOException | InterruptedException gone) {
                // The proxy hung up, or the test is over.
            }
        }

        private static void say(OutputStream out, String text) throws IOException {
            out.write(text.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }

        @Override
        public void close() throws IOException {
            this.listener.close();
            answerAll();
        }
    }
}
