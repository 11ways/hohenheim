package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.cms.WatchedThingParts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.outside.CheckAsker;
import be.elevenways.hohenheim.server.outside.CheckFailure;
import be.elevenways.hohenheim.server.outside.CheckFamily;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.CheckRule;
import be.elevenways.hohenheim.server.outside.CheckTarget;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.OutboundTlsStub;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.after;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.awaitSyncs;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.closedPort;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.link;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.settle;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The checks from outside between real servers, the design's journey: Robbedoes (this JVM, the master) leads each
 * round and has Kuifje and Gobelijn (forked) ask over the real {@code ask} call; Gobelijn serves films.example.be and
 * alone tells of it, in the board's words, when it fails for visitors while it answers on Gobelijn itself.
 *
 * AIDEV-NOTE: every server resolves names through its own OutboundFixture ("resolve" in a fork, a fixture here):
 * films.example.be first to Gobelijn's declared address, routed to Gobelijn's proxy, then to 203.0.113.9 as a record
 * changed by mistake (never dialled: each asker sees it is not Gobelijn's address); status.example.be, a thing
 * Robbedoes watches, answers every asker, so each of them saw out and its failures count. Gobelijn's clock is moved
 * a minute per round ("offset"), never waited for. The rule's other cases (disagreement, a blind asker, one family,
 * the reminder, the rise) are OutsideChecksJourneyTest's, on one server.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class OutsideChecksClusterJourneyTest {

    private static final String MASTER_HOST = "robbedoes.cluster.test";
    private static final String KUIFJE_HOST = "kuifje.cluster.test";
    private static final String GOBELIJN_HOST = "gobelijn.cluster.test";

    private static final String GOBELIJN_IP = "93.184.216.150";
    private static final String KUIFJE_IP = "93.184.216.151";
    private static final String STATUS_IP = "93.184.216.160";
    private static final String ELSEWHERE_IP = "203.0.113.9";

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app()
        .withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes")
        .withSetting(ServerSettings.Network.MAIN_URL, "https://" + MASTER_HOST);

    @TempDir
    static Path directory;

    /** Everything opened here, closed newest first: an outbound fixture only closes while it is the newest. */
    private static final Deque<AutoCloseable> OPENED = new ArrayDeque<>();

    private static ForkedHohenheim kuifje;
    private static ForkedHohenheim gobelijn;

    @BeforeAll
    static void setUp() throws Exception {
        kuifje = fork("Kuifje", KUIFJE_HOST);
        gobelijn = fork("Gobelijn", GOBELIJN_HOST);
        link("Kuifje", KUIFJE_HOST, kuifje);
        link("Gobelijn", GOBELIJN_HOST, gobelijn);
        awaitSyncs();
    }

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

    @Test
    void anAddressThatFailsOnlyForVisitorsIsToldOnceByItsServerInTheBoardsWords() throws Exception {
        String films = CheckTarget.addressKey("films.example.be");
        String down = NotificationEvents.SITE_DOWN.token();
        String again = NotificationEvents.SITE_RECOVERED.token();

        // 0. Gobelijn and Kuifje declare their public addresses; Gobelijn serves films.example.be through its proxy,
        //    the name pointing to Gobelijn for every asker; Robbedoes watches status.example.be, which answers all.
        assertThat(gobelijn.ask("outside-ready " + GOBELIJN_IP)).as("step 0: Gobelijn").isEqualTo("ok");
        assertThat(kuifje.ask("outside-ready " + KUIFJE_IP)).as("step 0: Kuifje").isEqualTo("ok");
        int proxy = Integer.parseInt(after("proxy ", gobelijn.ask("proxy " + closedPort())));
        after("outside-site ", gobelijn.ask("outside-site Jellyfin films.example.be"));
        resolveEverywhere("films.example.be", GOBELIJN_IP, proxy);
        resolveEverywhere("status.example.be", STATUS_IP, APP.port());
        UUID status = OperationPipeline.invoke(OperationRequest.of(WatchedThingParts.CREATE,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
            .form(Map.of("kind", "web", "name", "Status", "address", "http://status.example.be/health"))).value();
        OPENED.push(() -> {
            SiteOutages.forgetThing(status);
            HardDeletes.where(Models.get(WatchedThingModel.class), WatchedThingModel.ID.eq(status));
        });
        settle(gobelijn);
        CheckAsker robbedoes = new CheckAsker("Robbedoes", EnumSet.of(CheckFamily.IPV4), null);

        // 1. A round everyone is answered in: Robbedoes and Kuifje from outside, Gobelijn asking itself.
        CheckRule.Verdict first = round(robbedoes, 0, films);
        assertThat(first.state()).as("step 1: it answers (%s)", first).isEqualTo(CheckRule.State.ANSWERS);
        assertThat(first.askers()).as("step 1: asked by the two others").containsExactly("Robbedoes", "Kuifje");
        assertThat(first.itself()).as("step 1: and by Gobelijn itself").isTrue();

        // 2. A DNS record is changed by mistake: films.example.be now leads elsewhere for every asker, while on
        //    Gobelijn Jellyfin answers. The first and second failing rounds tell nobody.
        resolveEverywhere("films.example.be", ELSEWHERE_IP, closedPort());
        for (int minute = 1; minute <= 2; minute++) {
            CheckRule.Verdict failing = round(robbedoes, minute, films);
            assertThat(failing.state()).as("step 2: minute %d (%s)", minute, failing)
                .isEqualTo(CheckRule.State.NOTHING_ANSWERS);
            assertThat(failing.reason()).as("step 2: why").isEqualTo(CheckFailure.POINTS_ELSEWHERE);
            assertThat(gobelijn.ask("outside-item " + down + " " + films)).as("step 2: minute %d, not told", minute)
                .isEqualTo("item none");
        }

        // 3. The third failing round, two minutes after the first: Gobelijn sends ONE alert, in the board's words.
        round(robbedoes, 3, films);
        String[] told = after("item ", gobelijn.ask("outside-item " + down + " " + films)).split("\\|", 2);
        assertThat(told[0]).as("step 3: the subject").isEqualTo("Jellyfin cannot be reached at films.example.be");
        assertThat(told[1]).as("step 3: the text")
            .startsWith("Robbedoes and Kuifje have had no answer from films.example.be since ")
            .endsWith(": the name points to 203.0.113.9, not to Gobelijn. On Gobelijn itself Jellyfin answers.");

        // 4. He repairs the record: one answering round is not enough, the second tells it is reached again.
        resolveEverywhere("films.example.be", GOBELIJN_IP, proxy);
        assertThat(round(robbedoes, 4, films).state()).as("step 4: it answers").isEqualTo(CheckRule.State.ANSWERS);
        assertThat(gobelijn.ask("outside-item " + again + " " + films)).as("step 4: one round is not enough")
            .isEqualTo("item none");
        round(robbedoes, 5, films);
        String[] recovered = after("item ", gobelijn.ask("outside-item " + again + " " + films)).split("\\|", 2);
        assertThat(recovered[0]).as("step 4: the subject")
            .isEqualTo("Jellyfin can be reached again at films.example.be");
        assertThat(recovered[1]).as("step 4: how long").startsWith("It could not be reached for ");
    }

    /** Boots a forked server Robbedoes reaches at https://{@code host}, its relay and stub closed after it. */
    private static ForkedHohenheim fork(String name, String host) throws Exception {
        Path home = Files.createDirectories(directory.resolve(name.toLowerCase(Locale.ROOT)));
        TlsRelay relay = TlsRelay.open();
        OPENED.push(relay);
        OutboundTlsStub stub = OutboundFixture.routeTls(host, relay.port());
        OPENED.push(stub);
        relay.start(stub.serverContext(), closedPort());
        ForkedHohenheim fork = ForkedHohenheim.start(home, home.resolve(name.toLowerCase(Locale.ROOT) + ".db"), name,
            MASTER_HOST, APP.port(), true);
        OPENED.push(fork);
        relay.retarget(fork.port());
        return fork;
    }

    /** Makes the name resolve to {@code ip} on all three servers, their dials of it reaching the loopback port. */
    private static void resolveEverywhere(String name, String ip, int port) throws Exception {
        OPENED.push(OutboundFixture.routeResolved(name, InetAddress.ofLiteral(ip), port));
        for (ForkedHohenheim fork : new ForkedHohenheim[] {kuifje, gobelijn}) {
            assertThat(fork.ask("resolve " + name + " " + ip + " " + port)).as("%s resolves on the forks", name)
                .isEqualTo("ok");
        }
    }

    /** One round led by Robbedoes at Gobelijn's minute {@code minute}: its verdict of {@code key}. */
    private static CheckRule.Verdict round(CheckAsker robbedoes, int minute, String key) throws Exception {
        assertThat(gobelijn.ask("offset " + minute)).as("Gobelijn's clock at minute %d", minute).isEqualTo("ok");
        CheckRounds.Round round = CheckRounds.lead(robbedoes, null);
        CheckRule.Verdict verdict = round.verdicts().get(key);
        assertThat(verdict).as("minute %d: %s was judged (%s)", minute, key, round.sightings()).isNotNull();
        return verdict;
    }
}
