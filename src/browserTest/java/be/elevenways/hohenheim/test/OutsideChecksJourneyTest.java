package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cms.ClusterAttention;
import be.elevenways.hohenheim.server.cms.WatchedThingParts;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.outside.CheckAnswer;
import be.elevenways.hohenheim.server.outside.CheckAsker;
import be.elevenways.hohenheim.server.outside.CheckFailure;
import be.elevenways.hohenheim.server.outside.CheckFamily;
import be.elevenways.hohenheim.server.outside.CheckKinds;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.CheckRule;
import be.elevenways.hohenheim.server.outside.CheckTarget;
import be.elevenways.hohenheim.server.outside.CheckTargets;
import be.elevenways.hohenheim.server.outside.CheckUnasked;
import be.elevenways.hohenheim.server.outside.CheckWire;
import be.elevenways.hohenheim.server.outside.ReportIns;
import be.elevenways.hohenheim.server.proxy.AskProofs;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.server.net.OutboundNetwork;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficTotals;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The checks from outside: each kind of ask against a real listener over both families, the one rule of a round over
 * three servers' sightings into the outage watch with its words, a thing that reports in and falls silent, what a
 * round counts, a single server that asks itself, three servers' real asks taking turns, and an ask that is no visit.
 *
 * AIDEV-NOTE: the network is the test's own OutboundNetwork: every example.be name resolves to one public-looking
 * IPv4 and one IPv6 address, the IPv4 one routed to this test's listener and the IPv6 one to a closed port, so a
 * family fails for real and nothing leaves the machine; a turns.example.be name reaches a counting listener per
 * family, a proxied.example.be name this test's proxy. Time is MOVED (Now.setOffset), never waited for; the webhook
 * counts the events and the administrator's inbox holds their words.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class OutsideChecksJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final InetAddress V4 = literal("93.184.216.201");
    private static final InetAddress V6 = literal("2a00:1450:4001:82a::2004");
    /** Where every turns.example.be name points: each family to a listener of its own that counts what it is asked. */
    private static final InetAddress TURNS_V4 = literal("93.184.216.210");
    private static final InetAddress TURNS_V6 = literal("2a00:1450:4001:82a::2010");
    /** Where every proxied.example.be name points: this test's running proxy. */
    private static final InetAddress PROXIED = literal("93.184.216.220");

    private static SqlDatasource datasource;
    private static HttpServer site;
    private static HttpServer receiver;
    private static int closed;
    private static UUID adminId;
    private static OutboundNetwork previous;
    private static ProxyServer proxy;
    private static final List<String> BODIES = new CopyOnWriteArrayList<>();
    /** What the turns listeners were asked: one entry per ask, "host family", and whether it carried a proof. */
    private static final List<String> TURNS_ASKED = new CopyOnWriteArrayList<>();
    private static final AtomicInteger TURNS_PROVED = new AtomicInteger();
    /** The turns names the listeners answer 503 for, over both families. */
    private static final Set<String> TURNS_FAILING = ConcurrentHashMap.newKeySet();
    private static final List<HttpServer> TURNS = new ArrayList<>();

    private final List<Runnable> cleanup = new ArrayList<>();
    private Duration offset;

    @BeforeAll
    static void setUp() throws Exception {
        HohenheimEndpoints.init();
        datasource = APP.database();
        site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        site.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            int status = path.startsWith("/moved") ? 302 : path.startsWith("/broken") ? 503 : 200;
            if (status == 302) {
                exchange.getResponseHeaders().add("Location", "https://elsewhere.example.be/");
            }
            byte[] body = "<html>hello outside world</html>".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, status == 302 ? -1 : body.length);
            if (status != 302) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        site.start();
        receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/", exchange -> {
            BODIES.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        receiver.start();
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = socket.getLocalPort();
        }
        int sitePort = site.getAddress().getPort();
        int hookPort = receiver.getAddress().getPort();
        int turns4 = turnsListener(CheckFamily.IPV4);
        int turns6 = turnsListener(CheckFamily.IPV6);
        previous = OutboundNetwork.SEAM.require();
        // Every example.be name has both families; the hook's name only IPv4. IPv4 reaches the listener, IPv6 nothing;
        // a turns.example.be name reaches a counting listener per family, a proxied.example.be name the proxy.
        OutboundNetwork.SEAM.install(new OutboundNetwork(host -> {
            if (host.equals("hooks.example.be")) {
                return new InetAddress[] {literal("93.184.216.202")};
            }
            if (host.endsWith(".turns.example.be")) {
                return new InetAddress[] {TURNS_V4, TURNS_V6};
            }
            if (host.endsWith(".proxied.example.be")) {
                return new InetAddress[] {PROXIED};
            }
            if (host.endsWith("example.be") && !host.startsWith("nosuch")) {
                return new InetAddress[] {V4, V6};
            }
            throw new UnknownHostException(host);
        }, (address, port) -> new InetSocketAddress(InetAddress.getLoopbackAddress(),
            address.getHostAddress().equals("93.184.216.202") ? hookPort : address.equals(V4) ? sitePort
                : address.equals(TURNS_V4) ? turns4 : address.equals(TURNS_V6) ? turns6
                : address.equals(PROXIED) ? ProxyTestSupport.httpPort(proxy) : closed),
            previous.tls()));
        Notifications.install(new NotificationDispatcher(Map.of(DeliveryChannel.WEBHOOK,
            List.of(TransportTypes.create("webhook://default", DsnOrigin.OPERATOR))), 1, true));
        Db.run(datasource, () -> {
            NotificationChannelModel channels = Models.get(NotificationChannelModel.class);
            Row channel = channels.createEmptyRow();
            channel.set(NotificationChannelModel.NAME, "outside-checks");
            channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
            channel.set(NotificationChannelModel.FORMAT, NotificationChannelModel.FORMAT_GENERIC);
            channel.set(NotificationChannelModel.URL, "http://hooks.example.be:" + hookPort + "/hook");
            channel.set(NotificationChannelModel.EVENTS, List.of());
            channels.save(channel);
            adminId = ApiSupport.user("outside-admin-" + UUID.randomUUID() + "@hohenheim.local", "Outside Admin");
            GrantService.createDirectGrant(GrantSubjectType.USER, adminId, HohenheimSources.ADMIN_ACCESS.value(),
                true);
        });
        proxy = ProxyTestSupport.startProxy();
    }

    @AfterAll
    static void tearDown() {
        if (proxy != null) {
            proxy.stop();
        }
        Notifications.install(null);
        OutboundNetwork.SEAM.install(previous);
        site.stop(0);
        receiver.stop(0);
        TURNS.forEach(listener -> listener.stop(0));
        Db.run(datasource, () -> HardDeletes.where(Models.get(NotificationChannelModel.class),
            NotificationChannelModel.NAME.eq("outside-checks")));
    }

    @AfterEach
    void restore() {
        Db.run(datasource, () -> {
            for (int i = this.cleanup.size() - 1; i >= 0; i--) {
                this.cleanup.get(i).run();
            }
        });
        this.cleanup.clear();
        if (this.offset != null) {
            Now.setOffset(this.offset);
        }
    }

    /**
     * Every kind against the listener, each row one rule of what counts as an answer, over both families: IPv4
     * reaches the listener, IPv6 a closed port; a name is asked of its own nameserver, on the loopback.
     */
    @Test
    void eachKindAnswersOrSaysWhyOverEachFamily() {
        CheckAsker asker = new CheckAsker("Robbedoes", EnumSet.allOf(CheckFamily.class), null);
        record Case(String what, CheckTarget target, CheckFamily family, String expected) {
        }
        List<Case> rows = List.of(
            new Case("1. a page answers 200", web("http://kinds.example.be/", null, null), CheckFamily.IPV4,
                "answered 200"),
            new Case("2. the same over IPv6: nothing answers", web("http://kinds.example.be/", null, null),
                CheckFamily.IPV6, "no_answer"),
            new Case("3. a shortlinker that must answer 302 does", web("http://short.example.be/moved", 302, null),
                CheckFamily.IPV4, "answered 302"),
            new Case("4. a 302 asked for 200 is another status", web("http://short.example.be/moved", 200, null),
                CheckFamily.IPV4, "wrong_status 302"),
            new Case("5. an error page is no answer", web("http://kinds.example.be/broken", null, null),
                CheckFamily.IPV4, "error_status 503"),
            new Case("6. the word on the page answers", web("http://kinds.example.be/", null, "OUTSIDE"),
                CheckFamily.IPV4, "answered 200"),
            new Case("7. a missing word is no answer", web("http://kinds.example.be/login", null, "dashboard"),
                CheckFamily.IPV4, "word_missing"),
            new Case("8. a name that resolves nowhere", web("http://nosuch.example.be/", null, null),
                CheckFamily.IPV4, "no_name"),
            new Case("9. a name without IPv6 is not asked over IPv6", web("http://hooks.example.be/", null, null),
                CheckFamily.IPV6, "not_asked"),
            new Case("10. a port answers over IPv4", other("port", "mail.example.be", 25, null), CheckFamily.IPV4,
                "answered 200"),
            new Case("11. and not over IPv6", other("port", "mail.example.be", 25, null), CheckFamily.IPV6,
                "no_answer"),
            new Case("12. a loopback address is never asked from outside",
                web("http://127.0.0.1:" + site.getAddress().getPort() + "/", null, null), CheckFamily.IPV4,
                "not_asked"));
        for (Case row : rows) {
            CheckAnswer answer = CheckKinds.get(row.target().kind()).ask(row.target(), row.family(), asker);
            assertThat(said(answer)).as(row.what()).isEqualTo(row.expected());
        }
        // 13. A name is asked of the zone's own nameserver, never a resolver: it answers, it points elsewhere than
        //     expected, or the zone does not hold it.
        List<Case> names = List.of(
            new Case("13a. its nameserver answers the name", other("name", "kinds.example.be", null, null), null,
                "answered 200"),
            new Case("13b. a name that points elsewhere", other("name", "kinds.example.be", null, "203.0.113.9"),
                null, "points_elsewhere " + V4.getHostAddress()),
            new Case("13c. a name its zone does not hold", other("name", "nosuch.example.be", null, null), null,
                "no_name"));
        Db.run(datasource, () -> {
            try (PointedNames zone = new PointedNames("example.be", "198.51.100.77")) {
                zone.point(List.of(), Map.of("kinds.example.be", V4.getHostAddress()));
                for (Case row : names) {
                    CheckAnswer answer = CheckKinds.get(row.target().kind()).ask(row.target(), null, asker);
                    assertThat(said(answer)).as(row.what()).isEqualTo(row.expected());
                }
            } catch (Exception unserved) {
                throw new IllegalStateException("the zone's nameserver could not serve", unserved);
            }
        });
        // 14. Every reason reads back from the status it is counted under, per family, past every web status; a count
        //     of the old 5RF, stored before, reads back as before.
        for (CheckFailure failure : CheckFailure.values()) {
            for (CheckFamily family : CheckFamily.values()) {
                assertThat(CheckFailure.ofStatus(failure.status(family))).as("step 14: %s", failure).isEqualTo(failure);
                assertThat(failure.status(family)).as("step 14: no web status").isGreaterThanOrEqualTo(1000);
            }
        }
        assertThat(CheckFailure.ofStatus(510)).as("step 14: an old count of name not found").isEqualTo(
            CheckFailure.NO_NAME);
        assertThat(CheckFailure.ofStatus(302)).as("step 14: an answer is no failure").isNull();
        // 15. An own address whose zone this server serves points where the zone's own record says, at once: the
        //     record was repointed, while the resolver still answers the old address, this server's own.
        Db.run(datasource, () -> {
            int zone = DnsFixtures.createZone("zoned.example.be");
            DnsFixtures.record(zone, "films", "A", "203.0.113.9");
            DnsZoneStore.INSTANCE.reload();
            try {
                CheckTarget own = new CheckTarget(CheckTarget.addressKey("films.zoned.example.be"), "web", "Films",
                    "http://films.zoned.example.be/", null, null, null, null, null, null, null, null, null, "Gobelijn",
                    List.of(V4.getHostAddress()), 1, null, null);
                assertThat(said(CheckKinds.WEB.ask(own, CheckFamily.IPV4, asker))).as("step 15: the zone says it")
                    .isEqualTo("points_elsewhere 203.0.113.9");
            } finally {
                HardDeletes.where(Models.get(DnsRecordModel.class), DnsRecordModel.ZONE_ID.eq(zone));
                HardDeletes.where(Models.get(DnsZoneModel.class), DnsZoneModel.ID.eq(zone));
                DnsZoneStore.INSTANCE.reload();
            }
        });
    }

    /**
     * THE rule of a round over three servers' sightings, into the outage watch: Robbedoes and Kuifje ask
     * films.example.be, which Gobelijn serves, and status.example.be, which answers them (so each saw out); Gobelijn
     * asks itself. Disagreement and a blind asker count for nothing; three failing rounds tell once, a day in one
     * reminder, two answering rounds close the outage and keep it; one family failing is an outage of its own, and a
     * rise to nothing answering tells once more. The alert's words over the real ask call between servers are
     * OutsideChecksClusterJourneyTest's.
     */
    @Test
    void theRuleOfARoundTellsOnceRemindsOnceRecoversAndTellsAFamily() {
        this.offset = Now.offset();
        Db.run(datasource, () -> {
            Row films = ProxyTestSupport.setupSite("hohenheim:address", "Jellyfin", "outside-films",
                Map.of("forward_host", "127.0.0.1", "forward_port", 9));
            ProxyTestSupport.addDomain(films, "films.example.be", "exact", null, false);
            this.cleanup.add(() -> HardDeletes.row(Models.get(SiteModel.class), films));
            String gobelijn = "Gobelijn";
            CheckTarget target = ownTarget(gobelijn, "address:films.example.be");
            assertThat(target.name()).as("step 0: named by its site").isEqualTo("Jellyfin");
            int downBefore = sent(NotificationEvents.SITE_DOWN);
            int againBefore = sent(NotificationEvents.SITE_RECOVERED);
            CheckAnswer pointed = new CheckAnswer.Failed(CheckFailure.POINTS_ELSEWHERE, "203.0.113.9");
            CheckAnswer answered = new CheckAnswer.Answered(200, 41_000);

            // 1. A first answering round: the address is seen answering, nothing more.
            round(target, both(answered), both(answered), gobelijn);
            assertThat(open(target)).as("step 1: seen answering").isNotNull();

            // 2. The record changes: both askers get "points elsewhere" over both families; Gobelijn itself answers.
            CheckRule.Verdict down = round(target, both(pointed), both(pointed), gobelijn);
            assertThat(down.state()).as("step 2: nothing answers").isEqualTo(CheckRule.State.NOTHING_ANSWERS);
            assertThat(down.askers()).as("step 2: asked by the two others").containsExactly("Robbedoes", "Kuifje");
            Instant since = open(target).get(SiteOutageModel.DOWN_SINCE);
            assertThat(since).as("step 2: the outage starts").isNotNull();

            // 3. A minute on, the askers disagree: that round counts for neither, the run goes on.
            later(Duration.ofMinutes(1));
            assertThat(round(target, both(pointed), both(answered), gobelijn).state()).as("step 3: undecided")
                .isEqualTo(CheckRule.State.UNDECIDED);
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 3: nothing told").isEqualTo(downBefore);

            // 4. Two minutes in, the third failing round: ONE alert.
            later(Duration.ofMinutes(1));
            round(target, both(pointed), both(pointed), gobelijn);
            round(target, both(pointed), both(pointed), gobelijn);
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 4: one alert").isEqualTo(downBefore + 1);

            // 5. A day in: one reminder, folded into the same inbox item; nothing after it.
            later(Duration.ofDays(1));
            round(target, both(pointed), both(pointed), gobelijn);
            later(Duration.ofHours(5));
            round(target, both(pointed), both(pointed), gobelijn);
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 5: one reminder").isEqualTo(downBefore + 2);
            assertThat((String) item(NotificationEvents.SITE_DOWN, target).get(NotificationInboxModel.TITLE))
                .as("step 5: its words").isEqualTo("Jellyfin still cannot be reached at films.example.be");

            // 6. A blind asker (Kuifje reaches nothing outside itself) counts for nothing: Robbedoes alone decides.
            //    An asker whose one target fails is not blind, but its failure is no outage either.
            CheckRule.Sighting robbedoes = sighting("Robbedoes", target, both(answered));
            CheckRule.Sighting kuifje = new CheckRule.Sighting("Kuifje", Set.of(), Map.of(target.key(),
                both(pointed), "address:other.example.be", both(new CheckAnswer.Failed(CheckFailure.NO_ANSWER, null)),
                "address:third.example.be", both(new CheckAnswer.Failed(CheckFailure.NO_ANSWER, null))));
            List<CheckRule.Sighting> blindRound = List.of(robbedoes, kuifje);
            Map<String, Map<String, int[]>> tallies = CheckRule.tallies(blindRound);
            assertThat(CheckRule.blind(tallies)).as("step 6: Kuifje is blind over both families")
                .containsOnlyKeys("Kuifje").containsEntry("Kuifje", Set.of("ipv4", "ipv6"));
            assertThat(CheckRule.judge(target.key(), blindRound, tallies).state())
                .as("step 6: and Robbedoes's answer decides").isEqualTo(CheckRule.State.ANSWERS);
            List<CheckRule.Sighting> lone = List.of(new CheckRule.Sighting("Haddock", Set.of(),
                Map.of(target.key(), both(pointed))));
            Map<String, Map<String, int[]>> loneTallies = CheckRule.tallies(lone);
            assertThat(CheckRule.blind(loneTallies)).as("step 6: one target is no blindness").isEmpty();
            assertThat(CheckRule.judge(target.key(), lone, loneTallies).state())
                .as("step 6: nor an outage: nothing else showed it could see out").isEqualTo(CheckRule.State.UNASKED);

            // 7. It answers again: two answering rounds close the outage, one "again" with how long. It ended when it
            //    was first seen answering, never at the round that confirmed it.
            Instant firstAnswer = Now.instant();
            round(target, both(answered), both(answered), gobelijn);
            Instant firstAnswered = Now.instant();
            assertThat(sent(NotificationEvents.SITE_RECOVERED)).as("step 7: one round is not enough")
                .isEqualTo(againBefore);
            later(Duration.ofMinutes(1));
            round(target, both(answered), both(answered), gobelijn);
            assertThat(sent(NotificationEvents.SITE_RECOVERED)).as("step 7: one again").isEqualTo(againBefore + 1);
            Row closed = Models.get(SiteOutageModel.class).find().noCache()
                .where(SiteOutageModel.ADDRESS.eq("films.example.be"))
                .where(SiteOutageModel.ENDED_AT.isNotNull()).first();
            assertThat(closed).as("step 7: the outage is kept, closed").isNotNull();
            assertThat((Instant) closed.get(SiteOutageModel.ENDED_AT)).as("step 7: ended at the first answer")
                .isBetween(firstAnswer.minusSeconds(1), firstAnswered.plusSeconds(1));
            assertThat((String) closed.get(SiteOutageModel.REASON)).as("step 7: with its reason")
                .isEqualTo("points_elsewhere");
            assertThat((String) closed.get(SiteOutageModel.ASKED_BY)).as("step 7: and who asked")
                .isEqualTo("Robbedoes, Kuifje");
            assertThat(open(target).get(SiteOutageModel.DOWN_SINCE)).as("step 7: a fresh open row answers")
                .isNull();

            // 8. IPv6 alone fails for three rounds: an outage of its own, named by its family.
            CheckAnswer noAnswer = new CheckAnswer.Failed(CheckFailure.NO_ANSWER, null);
            Map<String, CheckAnswer> v6Fails = Map.of("ipv4", answered, "ipv6", noAnswer);
            for (int minute = 0; minute < 3; minute++) {
                assertThat(round(target, v6Fails, v6Fails, gobelijn).state()).as("step 8: one family fails")
                    .isEqualTo(CheckRule.State.FAMILY_FAILS);
                later(Duration.ofMinutes(1));
            }
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 8: one alert").isEqualTo(downBefore + 3);
            Row family = item(NotificationEvents.SITE_DOWN, target);
            assertThat((String) family.get(NotificationInboxModel.TITLE)).as("step 8: named by its family")
                .isEqualTo("Jellyfin cannot be reached over IPv6");
            assertThat((String) family.get(NotificationInboxModel.BODY)).as("step 8: and IPv4 answers")
                .endsWith("Over IPv4 it answers.");

            // 9. Then nothing answers at all: the rise is told once more, and only once.
            round(target, both(noAnswer), both(noAnswer), gobelijn);
            round(target, both(noAnswer), both(noAnswer), gobelijn);
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 9: the rise, once").isEqualTo(downBefore + 4);
        });

            // 10. A port with a name of its own is called by that name alone, its port in the text; without one it
            //     is its address and port.
            CheckTarget mail = other("port", "mail.example.be", 25, null);
            assertThat(words(CheckKinds.PORT.down(mail, null))).as("step 10: an unnamed port")
                .isEqualTo("mail.example.be port 25 stopped answering");
            CheckTarget throwaway = new CheckTarget("thing:" + UUID.randomUUID(), "port", "Throwaway port",
                "mail.example.be", 9, null, null, null, null, null, null, null, null, "Robbedoes", List.of(), null,
                null, null);
            assertThat(words(CheckKinds.PORT.down(throwaway, null))).as("step 10: a named port")
                .isEqualTo("Throwaway port stopped answering");
            assertThat(words(CheckKinds.PORT.again(throwaway))).as("step 10: and again")
                .isEqualTo("Throwaway port answers again");
            assertThat(throwaway.shownAddress()).as("step 10: the port in the text").isEqualTo("mail.example.be:9");
            // 11. A stream site's port is called by its site and its port: the site names no single port.
            CheckTarget stream = new CheckTarget(CheckTarget.portKey("Robbedoes", 25565), "port", "Minecraft", null,
                25565, null, null, null, null, null, null, null, null, "Robbedoes", List.of(V4.getHostAddress()), 7,
                null, null);
            assertThat(words(CheckKinds.PORT.down(stream, null))).as("step 11: a stream site's port")
                .isEqualTo("Minecraft port 25565 stopped answering");
    }

    /**
     * The names of one site, each judged on its own, are told as the one address they are. Those that fail alike are
     * one alert naming every one, the one that joins in the round that tells it included; one that fails for another
     * reason is told apart. What an alert named was told: it has its own way back and its own rise. A recovery spread
     * over two rounds is one alert, and a name that comes and goes holds it back two minutes at most.
     */
    @Test
    void theNamesOfOneAddressAreToldTogetherAndNoneIsForgotten() {
        this.offset = Now.offset();
        Db.run(datasource, () -> {
            String gobelijn = "Gobelijn";
            Row jelly = ProxyTestSupport.setupSite("hohenheim:address", "Jellyfin", "outside-names",
                Map.of("forward_host", "127.0.0.1", "forward_port", 9));
            this.cleanup.add(() -> HardDeletes.row(Models.get(SiteModel.class), jelly));
            Map<String, CheckAnswer> up = both(new CheckAnswer.Answered(200, 41_000));
            CheckAnswer noAnswer = new CheckAnswer.Failed(CheckFailure.NO_ANSWER, null);
            Map<String, CheckAnswer> silent = both(noAnswer);
            Map<String, CheckAnswer> v6Fails = Map.of("ipv4", new CheckAnswer.Answered(200, 41_000), "ipv6", noAnswer);
            Map<CheckTarget, Map<String, CheckAnswer>> seen = new LinkedHashMap<>();
            List<CheckTarget> names = new ArrayList<>();
            for (String name : List.of("films", "series", "music", "photos", "books", "kids", "sports")) {
                ProxyTestSupport.addDomain(jelly, name + ".jelly.example.be", "exact", null, false);
                names.add(ownTarget(gobelijn, "address:" + name + ".jelly.example.be"));
                seen.put(names.getLast(), up);
            }
            CheckTarget films = names.get(0);
            CheckTarget series = names.get(1);
            CheckTarget music = names.get(2);
            CheckTarget books = names.get(4);
            CheckTarget kids = names.get(5);
            CheckTarget sports = names.get(6);
            int down = sent(NotificationEvents.SITE_DOWN);
            int again = sent(NotificationEvents.SITE_RECOVERED);
            Duration minute = Duration.ofMinutes(1);

            // 1. Every name answers. Then five get no answer and sports no longer resolves, for two rounds: untold.
            round(seen, gobelijn);
            names.subList(0, 5).forEach(name -> seen.put(name, silent));
            seen.put(sports, both(new CheckAnswer.Failed(CheckFailure.NO_NAME, null)));
            round(seen, gobelijn);
            later(minute);
            round(seen, gobelijn);
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 1: nobody told yet").isEqualTo(down);

            // 2. The third failing round tells the five, and kids, which failed alike for the first time just now:
            //    ONE alert naming six; sports has its own, with its own reason.
            later(minute);
            seen.put(kids, silent);
            round(seen, gobelijn);
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 2: two alerts for seven names").isEqualTo(down + 2);
            assertThat(said(NotificationEvents.SITE_DOWN, films)).as("step 2: one names the six").isEqualTo(
                "Jellyfin cannot be reached at films.jelly.example.be and 5 other names | Robbedoes and Kuifje have"
                    + " had no answer from films.jelly.example.be, series.jelly.example.be, music.jelly.example.be,"
                    + " photos.jelly.example.be, books.jelly.example.be and kids.jelly.example.be since THEN: nothing"
                    + " answers there. On Gobelijn itself Jellyfin answers.");
            assertThat(said(NotificationEvents.SITE_DOWN, sports)).as("step 2: sports apart, in its own item")
                .isEqualTo("Jellyfin cannot be reached at sports.jelly.example.be | Robbedoes and Kuifje have had no"
                    + " answer from sports.jelly.example.be since THEN: the name does not resolve. On Gobelijn itself"
                    + " Jellyfin answers.");

            // 3. The two minutes of kids itself pass: it was told, and is not told again.
            later(minute);
            round(seen, gobelijn);
            later(minute);
            round(seen, gobelijn);
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 3: named once").isEqualTo(down + 2);

            // 4. Kids alone comes back: what was named as down is named as answering again.
            seen.put(kids, up);
            later(minute);
            round(seen, gobelijn);
            later(minute);
            round(seen, gobelijn);
            assertThat(sent(NotificationEvents.SITE_RECOVERED)).as("step 4: one again").isEqualTo(again + 1);
            assertThat(said(NotificationEvents.SITE_RECOVERED, kids)).as("step 4: of kids alone")
                .startsWith("Jellyfin can be reached again at kids.jelly.example.be | It could not be reached for ");

            // 5. The rest answers, books a round later than the others: they wait for it, one alert names the six.
            seen.replaceAll((name, answers) -> name.equals(books) ? silent : up);
            later(minute);
            round(seen, gobelijn);
            seen.put(books, up);
            later(minute);
            round(seen, gobelijn);
            assertThat(sent(NotificationEvents.SITE_RECOVERED)).as("step 5: books only just answers")
                .isEqualTo(again + 1);
            later(minute);
            round(seen, gobelijn);
            assertThat(sent(NotificationEvents.SITE_RECOVERED)).as("step 5: one alert").isEqualTo(again + 2);
            assertThat(said(NotificationEvents.SITE_RECOVERED, films)).as("step 5: naming what recovered, and for how"
                + " long at most").startsWith("Jellyfin can be reached again at films.jelly.example.be and 5 other"
                + " names | films.jelly.example.be, series.jelly.example.be, music.jelly.example.be,"
                + " photos.jelly.example.be, books.jelly.example.be and sports.jelly.example.be could not be reached"
                + " for up to 8m");

            // 6. IPv6 alone fails for films, and for series from the round that tells it: one alert names both. A
            //    round later nothing answers at series: that is told, as for any name told of one family.
            seen.put(films, v6Fails);
            for (int round = 0; round < 3; round++) {
                later(minute);
                seen.put(series, round < 2 ? up : v6Fails);
                round(seen, gobelijn);
            }
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 6: one alert").isEqualTo(down + 3);
            assertThat(said(NotificationEvents.SITE_DOWN, films)).as("step 6: of both names").isEqualTo(
                "Jellyfin cannot be reached over IPv6 | Robbedoes and Kuifje have had no answer from"
                    + " films.jelly.example.be and series.jelly.example.be over IPv6 since THEN: nothing answers there."
                    + " Over IPv4 it answers.");
            seen.put(series, silent);
            later(minute);
            round(seen, gobelijn);
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 6: the rise is told").isEqualTo(down + 4);
            assertThat(said(NotificationEvents.SITE_DOWN, series)).as("step 6: of series alone")
                .startsWith("Jellyfin cannot be reached at series.jelly.example.be | ");

            // 7. Music goes down too, later than that alert: its own. Then the three come back a round apart each:
            //    films is told after two minutes of answers whoever still comes, the other two together.
            seen.put(music, silent);
            for (int round = 0; round < 3; round++) {
                later(minute);
                round(seen, gobelijn);
            }
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 7: music apart").isEqualTo(down + 5);
            for (CheckTarget back : List.of(films, series, music)) {
                assertThat(sent(NotificationEvents.SITE_RECOVERED)).as("step 7: none told yet").isEqualTo(again + 2);
                seen.put(back, up);
                later(minute);
                round(seen, gobelijn);
            }
            assertThat(sent(NotificationEvents.SITE_RECOVERED)).as("step 7: films waits no longer").isEqualTo(again + 3);
            assertThat(said(NotificationEvents.SITE_RECOVERED, films)).as("step 7: films alone")
                .startsWith("Jellyfin can be reached again at films.jelly.example.be | ");
            later(minute);
            round(seen, gobelijn);
            assertThat(sent(NotificationEvents.SITE_RECOVERED)).as("step 7: the other two").isEqualTo(again + 4);
            assertThat(said(NotificationEvents.SITE_RECOVERED, series)).as("step 7: in one alert")
                .startsWith("Jellyfin can be reached again at series.jelly.example.be and music.jelly.example.be | ");
        });
    }

    /**
     * A single server asks itself: its own address at its own listener, and what an administrator's assistant adds by
     * watch_set, a web address asked from outside and a thing that reports in over HTTP; the round counts one hit per
     * target and one per asker; it costs a fixed number of statements whatever the number of addresses; a thing that
     * falls silent is told in its own words; a thing removed by tool takes its outages with it.
     */
    @Test
    void aSingleServerAsksItselfCountsTheRoundAndHearsASilentThing() throws Exception {
        // Its rounds are counted in stores of this test's own: the shared ones' periods only move forward, so a class
        // of the fork that moved the clock by days while they stood open left them there, for every later run too.
        Deque<Runnable> traffic = new ArrayDeque<>();
        TrafficFixtures.countUnder(traffic, "outside-solo");
        this.cleanup.add(() -> traffic.forEach(Runnable::run));
        this.offset = Now.offset();
        Db.run(datasource, () -> {
            Row shop = ProxyTestSupport.setupSite("hohenheim:address", "Shop", "outside-shop",
                Map.of("forward_host", "127.0.0.1", "forward_port", site.getAddress().getPort()));
            ProxyTestSupport.addDomain(shop, "shop.example.be", "exact", null, false);
            this.cleanup.add(() -> HardDeletes.row(Models.get(SiteModel.class), shop));
            proxy.reload();
            CheckAsker asker = new CheckAsker("Solo", EnumSet.of(CheckFamily.IPV4),
                new CheckAsker.Listener(ProxyTestSupport.httpPort(proxy), null));
            McpHttpSession admin = McpCalls.presetSession(Objects.requireNonNull(
                    McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
                URI.create("http://localhost:" + APP.port() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME), adminId,
                "Outside Admin");

            // 0. The assistant adds the NAS and the nightly backup by watch_set; a rhythm that is none of the
            //    rhythms is refused by its argument; the backup's token waits for the account, never in the answer.
            McpHttpSession.Answer refused = admin.call("watch_set", Map.of("kind", "reports_in",
                "name", "Nightly backup", "rhythm_minutes", 7));
            assertThat(refused.error()).as("step 0: %s", refused.text()).isTrue();
            assertThat(refused.text()).as("step 0: named by its argument").contains("rhythm_minutes");
            McpHttpSession.Answer nasAdded = admin.call("watch_set", Map.of("kind", "web", "name", "NAS",
                "address", "http://nas.example.be/"));
            UUID nas = watched(nasAdded, "step 0: the NAS");
            UUID inside = watched(admin.call("watch_set", Map.of("kind", "port", "name", "Throwaway port",
                "address", "10.0.0.5", "port", 9)), "step 0: a port at a private address");
            McpHttpSession.Answer backupAdded = admin.call("watch_set", Map.of("kind", "reports_in",
                "name", "Nightly backup", "rhythm_minutes", 5));
            UUID backup = watched(backupAdded, "step 0: the backup");
            String waiting = WatchedThingParts.claimWaiting(backup,
                AccessContext.of(TenantConduits.stubFor(new UserPrincipal(adminId, "Outside Admin"))));
            assertThat(waiting).as("step 0: its token waits for the account").isNotNull()
                .startsWith(McpCalls.codeIn(backupAdded.text(), "W") + ": " + ReportIns.TOKEN_MARKER);
            String token = waiting.substring(waiting.indexOf(": ") + 2);
            assertThat(backupAdded.text()).as("step 0: never in the answer").doesNotContain(token);
            // 0b. A thing may name the one server that asks it; a name that is no asking server is refused by its
            //     argument.
            McpHttpSession.Answer nowhere = admin.call("watch_set", Map.of("kind", "web",
                "address", "http://kinds.example.be/", "asked_from", "Nowhere"));
            assertThat(nowhere.error()).as("step 0b: %s", nowhere.text()).isTrue();
            assertThat(nowhere.text()).as("step 0b: named by its argument").contains("asked_from");
            UUID one = watched(admin.call("watch_set", Map.of("kind", "web", "name", "Asked by one",
                "address", "http://kinds.example.be/", "asked_from", LinkedServers.ownName())),
                "step 0b: asked from this server alone");
            // 0c. ask_now asks what its arguments describe once, from here, and adds nothing; a loopback address is
            //     never asked. A declared public address gives this server a family to ask over.
            long things = Models.get(WatchedThingModel.class).find().count();
            try (PointedNames declared = new PointedNames("pointed.example.be", "198.51.100.77")) {
                McpHttpSession.Answer asked = admin.call("watch_set", Map.of("kind", "web",
                    "address", "http://nas.example.be/", "word", "outside", "ask_now", "true"));
                assertThat(asked.error()).as("step 0c: %s", asked.text()).isFalse();
                assertThat(asked.text()).as("step 0c: what it saw")
                    .startsWith("Asked just now: it answers " + LinkedServers.ownName() + " in ")
                    .contains("and the page holds \"outside\"");
                McpHttpSession.Answer loopback = admin.call("watch_set", Map.of("kind", "web",
                    "address", "http://127.0.0.1:" + site.getAddress().getPort() + "/", "ask_now", "true"));
                assertThat(loopback.text()).as("step 0c: a loopback address")
                    .contains("Cannot be asked from here: not a public address");
            } catch (Exception unserved) {
                throw new IllegalStateException("step 0c: the declared address could not be set", unserved);
            }
            assertThat(Models.get(WatchedThingModel.class).find().count()).as("step 0c: nothing added")
                .isEqualTo(things);
            // 1. One round: its own address answers at its own listener, the NAS from outside; nothing reported yet.
            CheckRounds.Round round = CheckRounds.lead(asker, proxy.getDispatcher());
            assertThat(round.verdicts().get("address:shop.example.be").state()).as("step 1: asked itself")
                .isEqualTo(CheckRule.State.ANSWERS);
            assertThat(round.sightings().getFirst().selfAsked()).as("step 1: at its own listener")
                .contains("address:shop.example.be");
            assertThat(round.verdicts().get(CheckTarget.thingKey(nas)).state()).as("step 1: the NAS answers")
                .isEqualTo(CheckRule.State.ANSWERS);
            assertThat(round.verdicts().get(CheckTarget.thingKey(backup)).state())
                .as("step 1: nothing is expected before the first report").isEqualTo(CheckRule.State.UNASKED);
            // 1b. A thing the outbound guard refuses (a private address) is asked by no server, and says why.
            assertThat(round.verdicts().get(CheckTarget.thingKey(inside)).state()).as("step 1b: never asked")
                .isEqualTo(CheckRule.State.UNASKED);
            assertThat(CheckRounds.unasked(CheckTarget.thingKey(inside))).as("step 1b: why")
                .isEqualTo(CheckUnasked.NOT_PUBLIC);
            assertThat(words(CheckUnasked.NOT_PUBLIC.shortWords())).as("step 1b: in its short words")
                .isEqualTo("Cannot be asked from here: not a public address");
            assertThat(CheckRounds.unasked(CheckTarget.thingKey(nas))).as("step 1b: an asked thing has no why")
                .isNull();
            // 1c. A thing asked from another server alone is not asked by this one.
            assertThat(round.verdicts().get(CheckTarget.thingKey(one)).state()).as("step 1c: not this asker's")
                .isEqualTo(CheckRule.State.UNASKED);
            assertThat(round.sightings().getFirst().answers()).as("step 1c: never asked here")
                .doesNotContainKey(CheckTarget.thingKey(one));

            // 2. The round was counted: one hit for the NAS, one under its asker; a report-in thing before its first
            //    report counts nothing.
            assertThat(counted(CheckTarget.thingKey(nas)).requests()).as("step 2: one hit").isEqualTo(1L);
            assertThat(counted(CheckTarget.thingKey(nas) + CheckRounds.PER_ASKER + "Solo").requests())
                .as("step 2: one per asker").isEqualTo(1L);

            // 2b. What an assistant reads of the NAS says what the list says: that it answers and in how long, its
            //     share of 30 days, who asks it and how to page its past outages; a page of two things costs the
            //     statements of a page of one.
            String nasCode = McpCalls.codeIn(nasAdded.text(), "W");
            String nasRead = admin.call("read", Map.of("codes", List.of(nasCode))).text();
            assertThat(nasRead).as("step 2b: %s", nasRead).contains("outside_answers: ")
                .contains("outside_30_days: 100%").contains("outside_asked_by: " + LinkedServers.ownName())
                .contains("outside_past_outages: 0 kept from the last year; list kind=outage of=" + nasCode);
            String oneCode = RecordCodes.codeUnjudged(WatchedThingModel.MODEL_ID, String.valueOf(one));
            // Both read once first, so no first read's own lookups count in the measure.
            admin.call("read", Map.of("codes", List.of(nasCode, oneCode)));
            DatasourceProbe.on(datasource).requireFlat(() -> admin.call("read", Map.of("codes", List.of(nasCode))),
                () -> admin.call("read", Map.of("codes", List.of(nasCode, oneCode))), "step 2b: one thing or two");
            // 2c. What an assistant reads of the shop's own address says the same, from its own asks: it answers,
            //     all of 30 days, who asks it, and its app's past outages to page.
            Row shopAddress = Objects.requireNonNull(Models.get(SiteDomainModel.class).find()
                .where(SiteDomainModel.HOSTNAME.eq("shop.example.be")).first(), "step 2c: the shop's address");
            String shopRead = admin.call("read", Map.of("codes", List.of(RecordCodes.codeUnjudged(
                SiteDomainModel.MODEL_ID, String.valueOf(shopAddress.get(SiteDomainModel.ID)))))).text();
            assertThat(shopRead).as("step 2c: %s", shopRead).contains("outside_answers: ")
                .contains("outside_30_days: 100%").contains("outside_asked_by: " + LinkedServers.ownName())
                .contains("outside_past_outages: 0 kept from the last year; list kind=outage of="
                    + RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf(shop.get(SiteModel.ID))));

            // 3. The backup reports in at its route, its token in HTTP Basic auth; a wrong token and none are refused
            //    alike, and nothing is told by the path.
            assertThat(reportIn(token + "x")).as("step 3: a wrong token").isEqualTo(404);
            assertThat(reportIn(null)).as("step 3: no token").isEqualTo(404);
            assertThat(reportIn(token)).as("step 3: its token").isEqualTo(200);
            assertThat(CheckRounds.lead(asker, proxy.getDispatcher()).verdicts().get(CheckTarget.thingKey(backup))
                .state()).as("step 3: it answers").isEqualTo(CheckRule.State.ANSWERS);

            // 4. Then silence past five minutes and the two minutes of grace: three rounds and it is told once.
            int downBefore = sent(NotificationEvents.SITE_DOWN);
            later(Duration.ofMinutes(8));
            CheckRounds.lead(asker, proxy.getDispatcher());
            later(Duration.ofMinutes(1));
            CheckRounds.lead(asker, proxy.getDispatcher());
            later(Duration.ofMinutes(1));
            CheckRounds.lead(asker, proxy.getDispatcher());
            assertThat(sent(NotificationEvents.SITE_DOWN)).as("step 4: one alert").isEqualTo(downBefore + 1);
            CheckTarget silent = ownTarget("Solo", CheckTarget.thingKey(backup));
            assertThat((String) item(NotificationEvents.SITE_DOWN, silent).get(NotificationInboxModel.TITLE))
                .as("step 4: in its own words").isEqualTo("Nightly backup did not report in");

            // 4b. The NAS is made to fail by its own tool (its page must hold a word it does not) while another thing
            //     answers, so the asker saw out: three rounds a minute apart tell it, and its read says the outage in
            //     the alert's words. Changed back, two answering rounds close it, and the past outages list it in
            //     the Uptime tab's words.
            watched(admin.call("watch_set", Map.of("kind", "web", "name", "Shop page",
                "address", "http://shop.example.be/")), "step 4b: a thing that answers");
            assertThat(admin.call("watch_set", Map.of("code", nasCode, "word", "nowhere-on-the-page")).error())
                .as("step 4b: changed by tool").isFalse();
            for (int toTell = 0; toTell < 3; toTell++) {
                later(Duration.ofMinutes(1));
                CheckRounds.lead(asker, proxy.getDispatcher());
            }
            String failing = admin.call("read", Map.of("codes", List.of(nasCode))).text();
            assertThat(failing).as("step 4b: %s", failing).contains("outside_outage: Solo has had no answer from ")
                .contains("the word that must be on its page is missing");
            assertThat(admin.call("watch_set", Map.of("code", nasCode, "word", "outside")).error())
                .as("step 4b: changed back").isFalse();
            for (int again = 0; again < 2; again++) {
                later(Duration.ofMinutes(1));
                CheckRounds.lead(asker, proxy.getDispatcher());
            }
            String past = admin.call("list", Map.of("kind", "outage", "of", nasCode)).text();
            assertThat(past).as("step 4b: %s", past).contains("No answer from outside: ")
                .contains("the word that must be on its page is missing").contains("lasted: ");
            assertThat(admin.call("read", Map.of("codes", List.of(nasCode))).text()).as("step 4b: answers again")
                .contains("outside_past_outages: 1 kept").doesNotContain("outside_outage:");

            // 5. A round costs the same statements for two addresses as for eight (the number is logged).
            int few = steadyRound(asker);
            for (int i = 0; i < 6; i++) {
                Row more = ProxyTestSupport.setupSite("hohenheim:address", "More " + i, "outside-more-" + i,
                    Map.of("forward_host", "127.0.0.1", "forward_port", site.getAddress().getPort()));
                ProxyTestSupport.addDomain(more, "more" + i + ".example.be", "exact", null, false);
                this.cleanup.add(() -> HardDeletes.row(Models.get(SiteModel.class), more));
            }
            proxy.reload();
            CheckRounds.lead(asker, proxy.getDispatcher());
            int many = steadyRound(asker);
            Blast.log("OUTSIDE CHECKS JOURNEY: a steady round costs", few, "statements for two addresses and", many,
                "for eight");
            assertThat(many).as("step 5: flat as addresses grow (%d for two)", few).isEqualTo(few);

            // 6. The NAS is removed by tool: it and its outages go.
            McpHttpSession.Answer deleted = admin.call("delete", Map.of("code", McpCalls.codeIn(nasAdded.text(), "W")));
            assertThat(deleted.error()).as("step 6: %s", deleted.text()).isFalse();
            assertThat(Models.get(SiteOutageModel.class).find().noCache()
                .where(SiteOutageModel.WATCHED_THING_ID.eq(nas)).count()).as("step 6: its outages went").isZero();
        });
    }

    /** The wire keeps what a sighting and a verdict say, and leaves out what this build cannot read. */
    @Test
    void theAskCallCarriesSightingsAndVerdictsWhole() {
        CheckTarget target = web("https://films.example.be/", 302, "word");
        CheckRule.Sighting sighting = new CheckRule.Sighting("Kuifje", Set.of("address:own.example.be"), Map.of(
            target.key(), Map.of("ipv4", new CheckAnswer.Answered(302, 7, Instant.parse("2027-03-23T00:00:00Z")),
                "ipv6", new CheckAnswer.Failed(CheckFailure.NO_ANSWER, null)),
            "address:own.example.be", Map.of(CheckRule.ANY, CheckAnswer.NOT_ASKED)));
        // 1. A sighting reads back as it was sent.
        assertThat(CheckWire.sightingOf(CheckWire.sighting(sighting))).as("step 1: whole").isEqualTo(sighting);
        // 2. A target travels without a header's value; what it must answer stays.
        CheckTarget sent = CheckWire.targetsOf(CheckWire.targets(List.of(target))).getFirst();
        assertThat(sent.expectedStatus()).as("step 2: its status").isEqualTo(302);
        assertThat(sent.headerValue()).as("step 2: never a secret").isNull();
        // 3. A verdict reads back by its state, family and reason; an unknown reason is left out.
        CheckRule.Verdict verdict = new CheckRule.Verdict(target.key(), CheckRule.State.FAMILY_FAILS,
            CheckFamily.IPV6, CheckFailure.NO_ANSWER, null, List.of("Kuifje"), null, true, Map.of());
        assertThat(CheckWire.verdictsOf(CheckWire.verdicts(List.of(verdict)))).as("step 3: whole")
            .containsExactly(verdict);
        assertThat(CheckWire.verdictsOf(List.of(Map.of("key", "x", "state", "nothing_answers", "reason", "new"))))
            .as("step 3: unknown reason dropped").isEmpty();
        // 4. A page that must answer 503 and does is counted as an answer, never in the class of failures.
        CheckRule.Verdict asked503 = new CheckRule.Verdict(target.key(), CheckRule.State.ANSWERS, null, null, null,
            List.of("Kuifje"), new CheckAnswer.Answered(503, 7), true, Map.of());
        assertThat(asked503.counted()).as("step 4: counted as answered").isEqualTo(CheckFailure.ANSWERED);
        // 5. A managed server keeps what its master told it with the round's verdicts: why its own target could not
        //    be asked, and that it reaches nothing outside itself, which its own panel then says as an item.
        String key = CheckTarget.thingKey(UUID.randomUUID());
        Db.run(datasource, () -> {
            CheckRounds.answer(Map.of("verdicts", List.of(), "unasked", Map.of(key, "not_public"), "blind", true));
            try {
                assertThat(CheckRounds.unasked(key)).as("step 5: why, as told").isEqualTo(CheckUnasked.NOT_PUBLIC);
                List<AttentionItem> items = new ArrayList<>();
                ClusterAttention.blindAskers(items);
                assertThat(items).as("step 5: one item").hasSize(1);
                assertThat(words(items.getFirst().title())).as("step 5: its words")
                    .isEqualTo(LinkedServers.ownName() + " reaches nothing outside itself");
            } finally {
                CheckRounds.answer(Map.of("verdicts", List.of(), "blind", false));
            }
            List<AttentionItem> after = new ArrayList<>();
            ClusterAttention.blindAskers(after);
            assertThat(after).as("step 5: told it sees out again, the item goes").isEmpty();
            assertThat(CheckRounds.unasked(key)).as("step 5: and the reason with it").isNull();
        });
    }

    /**
     * A round over three servers asks each address ONCE while it answers, counted at the listeners: Robbedoes leads,
     * Kuifje and Gobelijn answer its ask call in this process; six addresses, three of each, so each has two askers
     * (its own server never asks itself from outside) over two families. The turn goes round every asker and family;
     * an address that stops answering is asked by everyone over everything in the SAME round and judged by the one
     * rule; an asker that sees nothing makes no outage and is itself the finding, and only while it is.
     */
    @Test
    void eachAddressIsAskedOnceARoundInTurnAndByEveryoneOnlyWhenItFails() {
        this.offset = Now.offset();
        // Its rounds are counted in the past: the asks store's periods only move forward, so rounds counted ahead of
        // the clock would carry every later count of this JVM there.
        later(Duration.ofMinutes(-40));
        CheckAsker robbedoes = new CheckAsker("Robbedoes", EnumSet.allOf(CheckFamily.class), null);
        CheckAsker kuifje = new CheckAsker("Kuifje", EnumSet.allOf(CheckFamily.class), null);
        CheckAsker gobelijn = new CheckAsker("Gobelijn", EnumSet.allOf(CheckFamily.class), null);
        List<CheckTarget> ofKuifje = List.of(turnsTarget("a1", "Kuifje"), turnsTarget("a2", "Kuifje"),
            turnsTarget("a3", "Kuifje"));
        List<CheckTarget> ofGobelijn = List.of(turnsTarget("a4", "Gobelijn"), turnsTarget("a5", "Gobelijn"),
            turnsTarget("a6", "Gobelijn"));
        AtomicBoolean gobelijnBlind = new AtomicBoolean();
        List<CheckRounds.Peer> peers = List.of(
            new CheckRounds.Peer("Kuifje", ofKuifje, true, body -> body.containsKey("ask")
                ? CheckRounds.asks(body, kuifje, List.of()) : Map.of("taken", 0)),
            new CheckRounds.Peer("Gobelijn", ofGobelijn, true, body -> !body.containsKey("ask") ? Map.of("taken", 0)
                : gobelijnBlind.get() ? seesNothing("Gobelijn", body) : CheckRounds.asks(body, gobelijn, List.of())));
        List<CheckTarget> all = new ArrayList<>(ofKuifje);
        all.addAll(ofGobelijn);
        String a1 = "a1.turns.example.be";

        // 1. The first rounds after a start know nothing calm yet: every asker asks every address over both families,
        //    as every round did before: 6 addresses x 2 askers x 2 families.
        for (int minute = 0; minute < CheckRounds.CALM_AFTER; minute++) {
            later(Duration.ofMinutes(1));
            int from = TURNS_ASKED.size();
            CheckRounds.Round round = CheckRounds.lead(robbedoes, List.of(), peers, null);
            assertThat(TURNS_ASKED.size() - from).as("step 1: round %d asks everything", minute).isEqualTo(24);
            assertThat(states(round, all)).as("step 1: all answer").containsOnly(CheckRule.State.ANSWERS);
        }

        // 2. Calm: each round costs exactly one ask per address, and over four rounds in a row each address was asked
        //    by each of its askers over each family once: the turn goes round, nothing stored. Each ask of an own
        //    address carries its proof.
        Map<String, Set<String>> turns = new HashMap<>();
        int provedBefore = TURNS_PROVED.get();
        int askedBefore = TURNS_ASKED.size();
        for (int minute = 0; minute < 4; minute++) {
            later(Duration.ofMinutes(1));
            int from = TURNS_ASKED.size();
            CheckRounds.Round round = CheckRounds.lead(robbedoes, List.of(), peers, null);
            assertThat(TURNS_ASKED.size() - from).as("step 2: round %d, one ask per address", minute).isEqualTo(6);
            assertThat(states(round, all)).as("step 2: all answer").containsOnly(CheckRule.State.ANSWERS);
            for (CheckRule.Sighting sighting : round.sightings()) {
                sighting.answers().forEach((key, seen) -> seen.keySet().forEach(family ->
                    turns.computeIfAbsent(key, any -> new HashSet<>()).add(sighting.asker() + " " + family)));
            }
        }
        for (CheckTarget target : all) {
            String other = target.owner().equals("Kuifje") ? "Gobelijn" : "Kuifje";
            assertThat(turns.get(target.key())).as("step 2: %s took its turns", target.key())
                .containsExactlyInAnyOrder("Robbedoes ipv4", "Robbedoes ipv6", other + " ipv4", other + " ipv6");
        }
        assertThat(TURNS_PROVED.get() - provedBefore).as("step 2: every ask proved itself")
            .isEqualTo(TURNS_ASKED.size() - askedBefore);

        // 3. a1 stops answering over both families: the ask in its turn fails, so in the SAME round its two askers
        //    ask it over both families, and the one rule finds nothing answering, from both; the next round asks it
        //    of everyone again.
        TURNS_FAILING.add(a1);
        for (int minute = 0; minute < 2; minute++) {
            later(Duration.ofMinutes(1));
            int from = TURNS_ASKED.size();
            CheckRule.Verdict failing = CheckRounds.lead(robbedoes, List.of(), peers, null).verdicts()
                .get(CheckTarget.addressKey(a1));
            assertThat(failing.state()).as("step 3: minute %d, nothing answers (%s)", minute, failing)
                .isEqualTo(CheckRule.State.NOTHING_ANSWERS);
            assertThat(failing.askers()).as("step 3: judged on both its askers").containsExactly("Robbedoes",
                "Gobelijn");
            assertThat(askedOf(a1, from)).as("step 3: minute %d, by both over both", minute)
                .containsExactlyInAnyOrder(a1 + " ipv4", a1 + " ipv4", a1 + " ipv6", a1 + " ipv6");
        }

        // 4. It answers again: asked by everyone until it answered so twice in a row, then once a round again.
        TURNS_FAILING.remove(a1);
        List<Integer> asksOfA1 = new ArrayList<>();
        for (int minute = 0; minute < 3; minute++) {
            later(Duration.ofMinutes(1));
            int from = TURNS_ASKED.size();
            assertThat(CheckRounds.lead(robbedoes, List.of(), peers, null).verdicts().get(CheckTarget.addressKey(a1))
                .state()).as("step 4: minute %d, it answers", minute).isEqualTo(CheckRule.State.ANSWERS);
            asksOfA1.add(askedOf(a1, from).size());
        }
        assertThat(asksOfA1).as("step 4: four, four, then one").containsExactly(4, 4, 1);

        // 5. Gobelijn reaches nothing outside itself: an address whose turn is Gobelijn's is asked by Robbedoes too
        //    in that round and answers, so no outage is made of Gobelijn's blindness, which is itself the finding.
        //    Kuifje, which saw out, is never taken for blind, whether its turn came or not.
        gobelijnBlind.set(true);
        for (int minute = 0; minute < 4; minute++) {
            later(Duration.ofMinutes(1));
            CheckRounds.Round round = CheckRounds.lead(robbedoes, List.of(), peers, null);
            assertThat(states(round, all)).as("step 5: minute %d, all still answer", minute)
                .containsOnly(CheckRule.State.ANSWERS);
            assertThat(CheckRounds.blindAskers()).as("step 5: minute %d, Kuifje sees out", minute)
                .doesNotContain("Kuifje");
        }
        assertThat(CheckRounds.blindAskers()).as("step 5: Gobelijn is the finding").containsExactly("Gobelijn");

        // 6. Gobelijn sees out again: the finding goes once Gobelijn asked and was answered.
        gobelijnBlind.set(false);
        for (int minute = 0; minute < 4; minute++) {
            later(Duration.ofMinutes(1));
            CheckRounds.lead(robbedoes, List.of(), peers, null);
        }
        assertThat(CheckRounds.blindAskers()).as("step 6: nobody is blind").isEmpty();

        // 7. Nestor is kept to chosen people: its address is asked by Robbedoes alone, and no word of Nestor, its app or
        //    its address is in any call to the two others, also when it stops answering and everyone is asked again.
        CheckAsker nestor = new CheckAsker("Nestor", EnumSet.allOf(CheckFamily.class), null);
        String b1 = "b1.turns.example.be";
        List<String> told = new CopyOnWriteArrayList<>();
        List<CheckRounds.Peer> withNestor = new ArrayList<>();
        for (CheckRounds.Peer peer : peers) {
            withNestor.add(new CheckRounds.Peer(peer.name(), peer.targets(), true, body -> {
                told.add(String.valueOf(body));
                return peer.call().ask(body);
            }));
        }
        withNestor.add(new CheckRounds.Peer("Nestor", List.of(turnsTarget("b1", "Nestor")), false,
            body -> body.containsKey("ask") ? CheckRounds.asks(body, nestor, List.of()) : Map.of("taken", 0)));
        for (int minute = 0; minute < 5; minute++) {
            if (minute == 3) {
                TURNS_FAILING.add(b1);
            }
            later(Duration.ofMinutes(1));
            CheckRule.Verdict verdict = CheckRounds.lead(robbedoes, List.of(), withNestor, null).verdicts()
                .get(CheckTarget.addressKey(b1));
            assertThat(verdict.state()).as("step 7: minute %d (%s)", minute, verdict)
                .isEqualTo(minute < 3 ? CheckRule.State.ANSWERS : CheckRule.State.NOTHING_ANSWERS);
            assertThat(verdict.askers()).as("step 7: minute %d, asked by its master alone", minute)
                .containsExactly("Robbedoes");
        }
        TURNS_FAILING.remove(b1);
        assertThat(told).as("step 7: the others were asked each round").hasSizeGreaterThanOrEqualTo(10)
            .allSatisfy(body -> assertThat(body).doesNotContain("Nestor").doesNotContain("b1"));
    }

    /**
     * A check's own ask is no visit: the proxy that receives it answers it as any request, through the same route, but
     * keeps it out of the site's traffic and access log when its proof verifies, and never hands the proof to the app.
     * A request with the same user agent and no proof, a forged one, a stale one, one for another host and a replay
     * of a spent one are ordinary requests: counted and logged.
     */
    @Test
    void anAskThatProvesItselfIsNoVisitAndAnythingElseIs() throws Exception {
        // The site's visits are counted in stores of this test's own: another class of the fork counted a site of the
        // same id in the shared ones, or stopped them.
        Deque<Runnable> traffic = new ArrayDeque<>();
        TrafficFixtures.countUnder(traffic, "outside-asks");
        this.cleanup.add(() -> traffic.forEach(Runnable::run));
        String accessPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Logging.ACCESS_PATH);
        Boolean accessOn = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Logging.ACCESS_TO_FILE);
        Path log = Files.createTempDirectory("hh-outside-asks").resolve("access.log");
        List<String> upstreamSaw = new CopyOnWriteArrayList<>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            upstreamSaw.add(exchange.getRequestURI().getPath() + " "
                + exchange.getRequestHeaders().containsKey(AskProofs.HEADER));
            byte[] body = "counted".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
        this.cleanup.add(() -> {
            upstream.stop(0);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_PATH, accessPath);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_TO_FILE, accessOn);
        });
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_PATH, log.toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_TO_FILE, true);
        String host = "counted.proxied.example.be";
        int siteId = Db.supply(datasource, () -> {
            Row counted = ProxyTestSupport.setupSite("hohenheim:address", "Counted", "outside-counted",
                Map.of("forward_host", "127.0.0.1", "forward_port", upstream.getAddress().getPort()));
            ProxyTestSupport.addDomain(counted, host, "exact", null, false);
            this.cleanup.add(() -> HardDeletes.row(Models.get(SiteModel.class), counted));
            return counted.get(SiteModel.ID);
        });
        proxy.reload();
        Instant began = Now.instant();
        long round = AskProofs.roundOf(began);
        int port = ProxyTestSupport.httpPort(proxy);

        // 1. Kuifje asks the site's own address in a round Robbedoes leads: it reaches the site as a visitor does and
        //    the app answers it; so does a second ask proving itself.
        CheckTarget own = new CheckTarget(CheckTarget.addressKey(host + "/asked"), "web", "Counted",
            "http://" + host + "/asked", null, null, null, null, null, null, null, null, null, "Gobelijn", List.of(),
            siteId, null, null);
        CheckAsker asker = new CheckAsker("Kuifje", EnumSet.of(CheckFamily.IPV4), null)
            .proving(AskProofs.leading(round));
        assertThat(said(CheckKinds.WEB.ask(own, CheckFamily.IPV4, asker))).as("step 1: the ask is answered")
            .isEqualTo("answered 200");
        String proof = Objects.requireNonNull(AskProofs.leading(round)).proofFor(host);
        assertThat(ProxyTestSupport.rawRequest(port, host, "/proved", "User-Agent: Zenit", AskProofs.HEADER + ": "
            + proof)).as("step 1: a proved request is answered as any").contains(" 200 ");

        // 2. The same user agent with no proof, a forged proof, a stale one, one minted for another host and the
        //    spent proof again: each is answered, and each is a visit.
        ProxyTestSupport.rawRequest(port, host, "/plain", "User-Agent: Zenit");
        ProxyTestSupport.rawRequest(port, host, "/forged", "User-Agent: Zenit", AskProofs.HEADER + ": " + round
            + ".AAAAAAAAAAAAAAAAAAAAAA.AAAAAAAAAAAAAAAAAAAAAA");
        ProxyTestSupport.rawRequest(port, host, "/stale", "User-Agent: Zenit", AskProofs.HEADER + ": "
            + Objects.requireNonNull(AskProofs.leading(round - 5)).proofFor(host));
        ProxyTestSupport.rawRequest(port, host, "/elsewhere", "User-Agent: Zenit", AskProofs.HEADER + ": "
            + Objects.requireNonNull(AskProofs.leading(round)).proofFor("other.proxied.example.be"));
        ProxyTestSupport.rawRequest(port, host, "/replayed", "User-Agent: Zenit", AskProofs.HEADER + ": " + proof);

        // 3. The site's traffic holds the five visits and neither ask: one more visit makes six, never eight.
        String source = HohenheimTraffic.sourceOf(siteId);
        TrafficFixtures.counted(source, 5, began);
        ProxyTestSupport.rawRequest(port, host, "/last", "User-Agent: Zenit");
        assertThat(TrafficFixtures.counted(source, 6, began).requests()).as("step 3: six visits, no ask")
            .isEqualTo(6);

        // 4. Its access log holds the same six lines, none of an ask.
        List<String> lines = Poll.value("the access log holds six lines", Duration.ofSeconds(15), () -> {
            try {
                List<String> read = Files.exists(log) ? Files.readAllLines(log) : List.of();
                return read.size() >= 6 ? read : null;
            } catch (IOException unreadable) {
                return null;
            }
        });
        assertThat(lines).as("step 4: %s", lines).hasSize(6)
            .noneMatch(line -> line.contains(" /asked ") || line.contains(" /proved "))
            .anyMatch(line -> line.contains(" /plain ") && line.contains("\"Zenit\""))
            .anyMatch(line -> line.contains(" /forged ")).anyMatch(line -> line.contains(" /stale "))
            .anyMatch(line -> line.contains(" /elsewhere ")).anyMatch(line -> line.contains(" /replayed "));

        // 5. The app answered every request, asks included, and never saw the proof.
        assertThat(upstreamSaw).as("step 5: every request reached the app, never with a proof")
            .containsExactlyInAnyOrder("/asked false", "/proved false", "/plain false", "/forged false",
                "/stale false", "/elsewhere false", "/replayed false", "/last false");
    }

    // -- fixtures --------------------------------------------------------------

    /** @return the port of a listener that records each ask over the family and answers 200, or 503 when failing */
    private static int turnsListener(CheckFamily family) throws Exception {
        HttpServer listener = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        listener.createContext("/", exchange -> {
            String host = exchange.getRequestHeaders().getFirst("Host");
            TURNS_ASKED.add(host + " " + family.token());
            if (exchange.getRequestHeaders().containsKey(AskProofs.HEADER)) {
                TURNS_PROVED.incrementAndGet();
            }
            int status = TURNS_FAILING.contains(host) ? 503 : 200;
            byte[] body = "turns".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        listener.start();
        TURNS.add(listener);
        return listener.getAddress().getPort();
    }

    /** @return an own address of {@code owner} at {@code <name>.turns.example.be}, as its master keeps it */
    private static CheckTarget turnsTarget(String name, String owner) {
        String host = name + ".turns.example.be";
        return new CheckTarget(CheckTarget.addressKey(host), "web", name, "http://" + host + "/", null, null, null,
            null, null, null, null, null, null, owner, List.of(), 1, null, null);
    }

    /** @return the states the round judged the targets in */
    private static List<CheckRule.State> states(CheckRounds.Round round, List<CheckTarget> targets) {
        List<CheckRule.State> states = new ArrayList<>();
        for (CheckTarget target : targets) {
            states.add(round.verdicts().get(target.key()).state());
        }
        return states;
    }

    /** @return the asks of {@code host} the turns listeners heard since the {@code from}-th ask */
    private static List<String> askedOf(String host, int from) {
        List<String> asked = new ArrayList<>();
        for (String each : TURNS_ASKED.subList(from, TURNS_ASKED.size())) {
            if (each.startsWith(host + " ")) {
                asked.add(each);
            }
        }
        return asked;
    }

    /**
     * @return the answer of a server that reaches nothing outside itself: every target its master listed fails over
     *         every family it was to be asked over, and nothing is dialled
     */
    private static Map<String, Object> seesNothing(String name, Map<String, Object> body) {
        Map<String, Object> seen = new LinkedHashMap<>();
        for (Object item : (List<?>) body.get("ask")) {
            Map<?, ?> ask = (Map<?, ?>) item;
            List<Object> families = ask.get("turn") != null ? List.of(ask.get("turn"))
                : ask.get("families") instanceof List<?> listed ? List.copyOf(listed) : List.of("ipv4", "ipv6");
            Map<String, Object> failed = new LinkedHashMap<>();
            for (Object family : families) {
                failed.put((String) family, Map.of("reason", CheckFailure.NO_ANSWER.token()));
            }
            seen.put((String) ask.get("key"), failed);
        }
        return Map.of("name", name, "self", List.of(), "seen", seen);
    }

    private static CheckTarget web(String url, Integer status, String word) {
        return new CheckTarget("thing:" + UUID.randomUUID(), "web", url, url, null, status, word, null, null, null,
            null, null, null, "Robbedoes", List.of(), null, null, null);
    }

    private static CheckTarget other(String kind, String host, Integer port, String expected) {
        return new CheckTarget("thing:" + UUID.randomUUID(), kind, host, host, port, null, null, null, null, null,
            expected, null, null, "Robbedoes", List.of(), null, null, null);
    }

    /** @return this server's own target by its key, as the round builds it, named after {@code server} */
    private static CheckTarget ownTarget(String server, String key) {
        return CheckTargets.here(server).stream().filter(t -> t.key().equals(key)).findFirst().orElseThrow();
    }

    /** One round of the journey: two outside askers and the owner asking itself, judged and moved on. */
    private static CheckRule.Verdict round(CheckTarget target, Map<String, CheckAnswer> robbedoes,
                                           Map<String, CheckAnswer> kuifje, String owner) {
        CheckRule.Sighting self = new CheckRule.Sighting(owner, Set.of(target.key()),
            Map.of(target.key(), Map.of(CheckRule.ANY, new CheckAnswer.Answered(200, 3_000))));
        List<CheckRule.Sighting> sightings = List.of(self, sighting("Robbedoes", target, robbedoes),
            sighting("Kuifje", target, kuifje));
        CheckRule.Verdict verdict = CheckRule.judge(target.key(), sightings, CheckRule.tallies(sightings));
        SiteOutages.outside(CheckTargets.here(owner), List.of(verdict), null);
        return verdict;
    }

    /** One round over several names, each seen alike by the two outside askers, the owner asking itself too. */
    private static void round(Map<CheckTarget, Map<String, CheckAnswer>> seen, String owner) {
        Map<String, Map<String, CheckAnswer>> itself = new HashMap<>();
        Map<String, Map<String, CheckAnswer>> outside = new HashMap<>();
        outside.put("thing:status.example.be", both(new CheckAnswer.Answered(200, 9_000)));
        seen.forEach((target, answers) -> {
            itself.put(target.key(), Map.of(CheckRule.ANY, new CheckAnswer.Answered(200, 3_000)));
            outside.put(target.key(), answers);
        });
        List<CheckRule.Sighting> sightings = List.of(new CheckRule.Sighting(owner, itself.keySet(), itself),
            new CheckRule.Sighting("Robbedoes", Set.of(), outside), new CheckRule.Sighting("Kuifje", Set.of(), outside));
        Map<String, Map<String, int[]>> tallies = CheckRule.tallies(sightings);
        List<CheckRule.Verdict> verdicts = new ArrayList<>();
        seen.keySet().forEach(target -> verdicts.add(CheckRule.judge(target.key(), sightings, tallies)));
        SiteOutages.outside(CheckTargets.here(owner), verdicts, null);
    }

    /** @return what an outside asker saw of the target, and of status.example.be, which answered it over both */
    private static CheckRule.Sighting sighting(String asker, CheckTarget target, Map<String, CheckAnswer> seen) {
        return new CheckRule.Sighting(asker, Set.of(), Map.of(target.key(), seen, "thing:status.example.be",
            both(new CheckAnswer.Answered(200, 9_000))));
    }

    private static Map<String, CheckAnswer> both(CheckAnswer answer) {
        return Map.of("ipv4", answer, "ipv6", answer);
    }

    /** @return the thing a watch_set answer named by its code, removed after the test whatever the tool did */
    private UUID watched(McpHttpSession.Answer added, String step) {
        assertThat(added.error()).as("%s: %s", step, added.text()).isFalse();
        UUID id = UUID.fromString(Objects.requireNonNull(RecordCodes.keyOfCode(WatchedThingModel.MODEL_ID,
            McpCalls.codeIn(added.text(), "W")), step + ": its code names it"));
        this.cleanup.add(() -> {
            SiteOutages.forgetThing(id);
            HardDeletes.where(Models.get(WatchedThingModel.class), WatchedThingModel.ID.eq(id));
        });
        return id;
    }

    /** @return the status the report-in route answered a call presenting {@code token} as Basic auth's password */
    private static int reportIn(String token) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + APP.port()
            + ReportIns.ROUTE));
        if (token != null) {
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString((":" + token)
                .getBytes(StandardCharsets.UTF_8)));
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception failed) {
            throw new IllegalStateException("the report-in route could not be called", failed);
        }
    }

    /** The statements of one round in steady state. */
    private static int steadyRound(CheckAsker asker) {
        CheckRounds.lead(asker, proxy.getDispatcher());
        DatasourceProbe probe = DatasourceProbe.on(datasource);
        probe.reset();
        CheckRounds.lead(asker, proxy.getDispatcher());
        return probe.roundTrips();
    }

    /** @return what the asks store counted of a source in the last hour, once its lane counted it */
    private static TrafficTotals counted(String source) {
        Instant now = Now.instant();
        TrafficQuery query = TrafficQuery.of(source, now.minus(Duration.ofMinutes(30)), now.plus(Duration.ofMinutes(5)),
            TrafficGranularity.MINUTE);
        Poll.until("the asks store counted " + source, Duration.ofSeconds(10),
            () -> HohenheimTraffic.store(HohenheimTraffic.Counted.ASKS).reader().totals(query).requests() > 0);
        return HohenheimTraffic.store(HohenheimTraffic.Counted.ASKS).reader().totals(query);
    }

    private static Row open(CheckTarget target) {
        return Models.get(SiteOutageModel.class).find().noCache()
            .where(SiteOutageModel.OPEN_KEY.eq(target.key())).first();
    }

    private static void later(Duration duration) {
        Now.setOffset(Now.offset().plus(duration));
    }

    private static String said(CheckAnswer answer) {
        return switch (answer) {
            case CheckAnswer.Answered answered -> "answered " + answered.status();
            case CheckAnswer.Failed failed -> failed.reason().token()
                + (failed.detail() == null ? "" : " " + failed.detail());
            case CheckAnswer.NotAsked notAsked -> "not_asked";
        };
    }

    private static int sent(NotificationEvents event) {
        String needle = "\"event\":\"" + event.token() + "\"";
        int count = 0;
        for (String body : BODIES) {
            if (body.contains(needle)) {
                count++;
            }
        }
        return count;
    }

    private static Row item(NotificationEvents event, CheckTarget target) {
        return Models.get(NotificationInboxModel.class).find().noCache()
            .where(NotificationInboxModel.REPEAT_KEY.eq(event.token() + ":"
                + Alerts.about(SiteOutageModel.MODEL_ID, target.key())))
            .first();
    }

    /** @return the newest alert of the event about the target as "subject | text", its start said as THEN */
    private static String said(NotificationEvents event, CheckTarget target) {
        Row item = Objects.requireNonNull(item(event, target), event + " of " + target.key());
        return item.get(NotificationInboxModel.TITLE) + " | " + ((String) item.get(NotificationInboxModel.BODY))
            .replaceFirst("since .*?: ", "since THEN: ");
    }

    private static String words(Microcopy words) {
        return words.resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }

    private static InetAddress literal(String address) {
        return InetAddress.ofLiteral(address);
    }
}
