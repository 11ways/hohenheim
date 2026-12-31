package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.cms.TrafficTvLinkLevel;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.hohenheim.traffic.map.LinkedTraffic;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.ShareLinks;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.traffic.common.HitFacts;
import be.elevenways.zenit.traffic.common.LiveHit;
import be.elevenways.zenit.traffic.common.LiveHits;
import be.elevenways.zenit.traffic.common.LiveSource;
import be.elevenways.zenit.traffic.common.LiveTally;
import be.elevenways.zenit.traffic.common.StatusClass;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a master's world map hears of a server it manages: its traffic while somebody looks, by country; nothing for a
 * colleague it is kept from, on the page or a TV link of theirs; and only that it is away once it is.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class LinkedTrafficJourneyTest {

    private static final String MASTER_HOST = "robbedoes.traffic.test";
    private static final String KUIFJE_HOST = "kuifje.traffic.test";
    private static final String VISITOR = "203.0.113.77";

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app().withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes")
        .withSetting(ServerSettings.Network.MAIN_URL, "https://" + MASTER_HOST);

    @TempDir
    static Path directory;

    private static final Deque<AutoCloseable> OPENED = new ArrayDeque<>();

    @AfterAll
    static void tearDown() throws Exception {
        while (!OPENED.isEmpty()) {
            OPENED.pop().close();
        }
        for (Row linked : Models.get(LinkedServerModel.class).find().all()) {
            ClusterRecords.forget(linked.get(LinkedServerModel.ID));
        }
        Models.get(LinkedServerModel.class).find().delete();
    }

    /** Somebody looking, and all they were told. */
    private static final class Looker implements AutoCloseable {
        final List<LinkedTraffic> told = new CopyOnWriteArrayList<>();
        final TrafficAsks.Viewer viewer;

        Looker(AccessContext who, boolean visitors) {
            this.viewer = TrafficAsks.listen(() -> who, visitors, this.told::add);
        }

        LinkedTraffic await(String what, Predicate<LinkedTraffic> wanted) throws InterruptedException {
            for (int i = 0; i < 200; i++) {
                for (LinkedTraffic each : this.told) {
                    if (wanted.test(each)) {
                        return each;
                    }
                }
                Thread.sleep(100);
            }
            throw new AssertionError(what + " was never told; told: " + this.told.stream().map(each -> each.server()
                + " " + each.state() + (each.opening() == null ? "" : " opening")).distinct().toList());
        }

        @Override
        public void close() {
            this.viewer.close();
        }
    }

    private static boolean hits(LinkedTraffic told, String path) {
        return told.second() != null && told.second().sources().stream().flatMap(source -> source.hits().stream())
            .anyMatch(hit -> hit.path().equals(path));
    }

    @Test
    void aLinkedServersTrafficIsHeardByWhoIsShownItAndOnlyWhileItAnswers() throws Exception {
        ForkedHohenheim kuifje = ClusterJourneys.fork(directory, "Kuifje", KUIFJE_HOST, MASTER_HOST, APP.port(), OPENED);
        ClusterJourneys.link("Kuifje", KUIFJE_HOST, kuifje);
        ClusterJourneys.awaitSyncs();
        UUID id = Models.get(LinkedServerModel.class).find().first().get(LinkedServerModel.ID);
        String key = TrafficAsks.keyOf(id);
        UUID keeper = TenantConduits.operatorUser().get(UserModel.ID);
        UUID colleague = colleague();
        AccessContext first = AccessContext.detached(new UserPrincipal(keeper, "Test Admin"));
        AccessContext second = AccessContext.detached(new UserPrincipal(colleague, "Colleague"));
        String map = "/" + HohenheimSlugs.ADMIN + "/" + HohenheimSlugs.TRAFFIC_MAP;

        // 1. Nobody looks: the server counts nothing for its master.
        assertThat(kuifje.ask("traffic-heard")).as("step 1: nobody looks").isEqualTo("heard false");

        try (Looker mine = new Looker(first, true); Looker theirs = new Looker(second, true);
                Looker wall = new Looker(second, false)) {
            // 2. Two people and a wall screen look: each plate starts from what the server counted, then hears a second
            //    with 40 requests of Belgium as one count, and an attack one by one with its address, on the wall without.
            assertThat(mine.await("the opening", told -> told.opening() != null && "live".equals(told.state())).opening()
                .server().name()).as("step 2: its name here").isEqualTo("Kuifje");
            for (Looker looker : List.of(theirs, wall)) {
                looker.await("the opening", told -> told.opening() != null && "live".equals(told.state()));
            }
            assertThat(kuifje.ask("traffic-heard")).as("step 2: it is heard").isEqualTo("heard true");
            assertThat(kuifje.ask("traffic 40 BE " + VISITOR + " /.env")).isEqualTo("ok");
            LiveHits heard = mine.await("the attack", told -> told.server().equals(key) && hits(told, "/.env")).second();
            LiveSource web = heard.sources().getFirst();
            assertThat(web.requests()).as("step 2: every request is counted").isEqualTo(41);
            assertThat(web.tallies()).as("step 2: by country").contains(new LiveTally(new HitFacts("BE", null), 40));
            assertThat(web.hits()).as("step 2: only the attack travels by itself").hasSize(1);
            assertThat(web.hits().getFirst().visitor()).as("step 2: from whom").isEqualTo(VISITOR);
            LinkedTraffic bare = wall.await("the attack", told -> hits(told, "/.env"));
            assertThat(bare.second().sources().getFirst().hits().getFirst().visitor()).as("step 2: no address on a wall")
                .isNull();

            // 3. The server is kept to the first: the colleague and the wall of the colleague's link are told to take
            //    it away and hear nothing of what comes next; the first hears on.
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
                .assign(LinkedServerModel.KEPT_SINCE, Now.instant()).updateAll();
            ServerSight.keepNew(id, first);
            for (Looker looker : List.of(theirs, wall)) {
                looker.await("that it goes", told -> told.server().equals(key) && told.state() == null);
            }
            assertThat(kuifje.ask("traffic 5 US " + VISITOR + " /later")).isEqualTo("ok");
            mine.await("what came later", told -> hits(told, "/later"));
            for (Looker looker : List.of(theirs, wall)) {
                assertThat(looker.told.getLast().state()).as("step 3: gone is the last word of it").isNull();
                assertThat(looker.told).as("step 3: nothing of later").noneMatch(told -> hits(told, "/later"));
            }

            // 4. The page: a plate for the first; for the colleague neither its name, its key nor a second server. A TV
            //    link shows what its maker sees at that moment.
            assertThat(ClusterJourneys.as(keeper, APP.port(), map).body()).as("step 4: to its person").contains("Kuifje")
                .contains(key);
            assertThat(ClusterJourneys.as(colleague, APP.port(), map).body()).as("step 4: to a colleague")
                .contains("data-hh-world-map").doesNotContain("Kuifje").doesNotContain(id.toString());
            assertThat(tv(first)).as("step 4: the first's TV link").contains(key);
            assertThat(tv(second)).as("step 4: the colleague's").contains("world-map").doesNotContain("Kuifje")
                .doesNotContain(id.toString());

            // 5. It stops: the first is told that it is away, and nothing of its traffic.
            int before = mine.told.size();
            kuifje.close();
            for (int i = 0; i < 300 && mine.told.subList(before, mine.told.size()).stream()
                    .noneMatch(told -> "away".equals(told.state())); i++) {
                Thread.sleep(100);
            }
            LinkedTraffic last = mine.told.getLast();
            assertThat(last.state()).as("step 5: away").isEqualTo("away");
            assertThat(last.second()).as("step 5: and no guess").isNull();
        }
    }

    @Test
    void aSecondCostsTheSameHoweverManyRequestsItCounts() {
        // Merlina's 150 000 requests an hour, and ten times that, from 25 countries, with the attacks of its busiest hour.
        int today = bytes(42, 1);
        int tenfold = bytes(420, 5);
        System.out.println("LINKED TRAFFIC a second: " + today + " bytes at 42 requests, " + tenfold + " at 420");
        assertThat(today).as("today's second").isLessThan(700);
        assertThat(tenfold).as("ten times the traffic").isLessThan(1_500);
        LiveHits read = TrafficWire.read(TrafficWire.second(second(420, 5)), 7, address -> HitFacts.NONE);
        assertThat(read.sources().getFirst().requests()).as("and it loses none").isEqualTo(425);
        assertThat(TrafficWire.second(new LiveHits(1, List.of()))).as("a quiet second says nothing").isEmpty();
    }

    private static int bytes(int requests, int attacks) {
        return Json.stringify(TrafficWire.second(second(requests, attacks))).getBytes(StandardCharsets.UTF_8).length;
    }

    /** @return a second of this many requests, half of them of one country, the rest spread over the 24 others */
    private static LiveHits second(int requests, int attacks) {
        List<LiveTally> tallies = new ArrayList<>();
        int spread = requests / 2;
        tallies.add(new LiveTally(new HitFacts("US", null), requests - spread));
        for (int i = 0; i < 24 && i < spread; i++) {
            tallies.add(new LiveTally(new HitFacts("B" + (char) ('A' + i), null),
                spread / 24 + (i < spread % 24 ? 1 : 0)));
        }
        HitFacts attack = new HitFacts("PK", "attack");
        List<LiveHit> hits = new ArrayList<>();
        for (int i = 0; i < attacks; i++) {
            hits.add(new LiveHit(1_000 + i, "POST", "/xmlrpc.php", 403, 0, "", 1, VISITOR, attack));
        }
        tallies.add(new LiveTally(attack, attacks));
        return new LiveHits(1, List.of(new LiveSource("12", requests + attacks, 0,
            Collections.nCopies(StatusClass.values().length, 0L), hits, List.of(), 0, tallies)));
    }

    private static UUID colleague() {
        UserModel users = Models.get(UserModel.class);
        Row made = users.createEmptyRow();
        made.set(UserModel.EMAIL, "traffic-" + Uuids.v7() + "@hohenheim.local");
        made.set(UserModel.DISPLAY_NAME, "Colleague");
        made.set(UserModel.ENABLED, true);
        users.save(made);
        TenantConduits.grantOperator(made.get(UserModel.ID));
        return made.get(UserModel.ID);
    }

    /** @return the TV page as a map of a link this person makes now */
    private static String tv(AccessContext maker) {
        ShareLinks.Minted minted = ShareLinks.create(maker, TrafficTvLinkLevel.LEVEL, ControllerIdentity.recordId(), null,
            ActivityAsk.every().spelled());
        return ClusterJourneys.asAdministrator(APP.port(), "/tv/" + minted.token() + "?picture=map").body();
    }
}
