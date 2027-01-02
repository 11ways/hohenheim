package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cms.LinkedServerParts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.outside.CheckAsker;
import be.elevenways.hohenheim.server.outside.CheckFamily;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.CheckRule;
import be.elevenways.hohenheim.server.outside.CheckTarget;
import be.elevenways.hohenheim.server.outside.CheckUnasked;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.after;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.awaitSyncs;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.closedPort;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.fork;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.link;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.settle;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server that ran alone joins a master, kept to one person and letting that master only look, and leaves it again:
 * Nestor (forked) has apps that reach each other by name, a shared database, a storage of its own with a backup in it
 * and an address that had stopped answering before the join; Robbedoes (this JVM) manages Kuifje (forked) too. What
 * Nestor did for itself goes on, whoever manages it.
 *
 * AIDEV-NOTE: Nestor's clock moves a minute per round ("round"), never waited for. Who finds what of a kept server on
 * its master is KeptServerJourneyTest's, what an ask tells a third server OutsideChecksJourneyTest's, the names of a
 * link AppLinksJourneyTest's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class PrivateServerJoinJourneyTest {

    private static final String MASTER_HOST = "robbedoes.cluster.test";
    private static final String KUIFJE_HOST = "kuifje.cluster.test";
    private static final String NESTOR_HOST = "nestor.cluster.test";
    private static final String FILMS = CheckTarget.addressKey("films.example.be");
    private static final String BACK_UP = "press hohenheim:back_up_instance_now ";
    private static final String DEPLOY = "press hohenheim:deploy_instance ";

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app()
        .withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes")
        .withSetting(ServerSettings.Network.MAIN_URL, "https://" + MASTER_HOST);

    @TempDir
    static Path directory;

    /** Everything opened here, closed newest first: an outbound fixture only closes while it is the newest. */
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

    @Test
    void aServerThatRanAloneGoesOnUnderAMasterThatMayOnlyLookAndAfterIt() throws Exception {
        ForkedHohenheim kuifje = fork(directory, "Kuifje", KUIFJE_HOST, MASTER_HOST, APP.port(), OPENED);
        ForkedHohenheim nestor = fork(directory, "Nestor", NESTOR_HOST, MASTER_HOST, APP.port(), OPENED);
        link("Kuifje", KUIFJE_HOST, kuifje);

        // 1. Nestor alone. Shop reaches Search by name; Ledger has a database and a storage with a backup in it; the
        //    address of Films stopped answering and its people were told, once.
        assertThat(nestor.ask("outside-ready 93.184.216.170")).isEqualTo("ok");
        String proxy = after("proxy ", nestor.ask("proxy " + closedPort()));
        assertThat(nestor.ask("resolve films.example.be 93.184.216.170 " + proxy)).isEqualTo("ok");
        String films = after("outside-site ", nestor.ask("outside-site Films films.example.be"));
        String ledger = after("app ", nestor.ask("fake-app ledger")).split(" ")[0];
        Path backups = Files.createDirectories(directory.resolve("backups"));
        assertThat(nestor.ask("store-in " + ledger + " " + backups)).isEqualTo("ok");
        nestor.ask("attach-database " + ledger + " ledgerdata");
        String variables = nestor.ask("variables " + ledger);
        assertThat(nestor.ask(BACK_UP + ledger)).as("step 1: backed up").startsWith("pressed SUCCEEDED");
        String data = directory.resolve("data").toString();
        String shop = after("app ", nestor.ask("image-app shop " + data)).split(" ")[0];
        String search = after("app ", nestor.ask("image-app search " + data)).split(" ")[0];
        for (String app : new String[] {shop, search}) {
            assertThat(nestor.ask(DEPLOY + app)).as("step 1: deployed").startsWith("pressed SUCCEEDED");
        }
        String alone = name(nestor, search);
        assertThat(nestor.ask("link-apps " + shop + " " + search + " 8080")).as("step 1: linked")
            .isEqualTo("linked " + alone);
        assertThat(nestor.ask("names-of " + shop + " " + search)).as("step 1: its name").isEqualTo("names " + alone);
        rounds(nestor, 1, 2);
        assertThat(nestor.ask("outages " + FILMS)).as("step 1: it answers").isEqualTo("outages 0 answers");
        nestor.ask("outside-point " + films + " " + closedPort());
        rounds(nestor, 3, 5);
        assertThat(nestor.ask("outages " + FILMS)).as("step 1: told, and open").isEqualTo("outages 0 open");
        assertThat(nestor.ask("outside-item " + NotificationEvents.SITE_DOWN.token() + " " + FILMS))
            .as("step 1: its own people").startsWith("item Films cannot be reached at films.example.be|");

        // 2. It lets a master only look, and joins Robbedoes, kept to one person. Every code is another one and the old
        //    one still names its thing.
        assertThat(nestor.ask("only-looks true")).isEqualTo("ok");
        String before = after("code ", nestor.ask("code " + InstanceModel.MODEL_ID + " " + search));
        join(nestor);
        awaitSyncs();
        String joined = name(nestor, search);
        assertThat(joined).as("step 2: another code").isNotEqualTo(alone);
        assertThat(nestor.ask("key-of " + InstanceModel.MODEL_ID + " " + before)).as("step 2: the old one")
            .isEqualTo("key " + search);

        // 3. Robbedoes asks and judges nothing of Nestor, nor does Kuifje, and says who does.
        LinkedServers.sweep();
        Row server = Objects.requireNonNull(Models.get(LinkedServerModel.class).find().noCache()
            .where(LinkedServerModel.NAME.eq("Hohenheim 7")).first());
        assertThat(MasterReach.onlyLooksAt(server)).as("step 3: told it may only look").isTrue();
        assertThat(ServerSight.kept(server)).as("step 3: kept").isTrue();
        CheckRounds.Round round = CheckRounds.lead(new CheckAsker("Robbedoes", EnumSet.of(CheckFamily.IPV4), null),
            null);
        assertThat(round.verdicts()).as("step 3: not judged").doesNotContainKey(FILMS);
        assertThat(round.sightings()).as("step 3: Robbedoes and Kuifje alone").extracting(CheckRule.Sighting::asker)
            .containsExactlyInAnyOrder("Robbedoes", "Kuifje");
        assertThat(round.sightings()).as("step 3: nobody was asked for it")
            .noneMatch(sighting -> sighting.answers().containsKey(FILMS));
        assertThat(CheckRounds.unasked(FILMS)).as("step 3: who checks it").isEqualTo(CheckUnasked.CHECKED_THERE);

        // 4. Nestor goes on: the outage open at the join ends, the next one is told, both by its own rounds.
        nestor.ask("outside-point " + films + " panel");
        rounds(nestor, 6, 7);
        assertThat(nestor.ask("outages " + FILMS)).as("step 4: ended").isEqualTo("outages 1 answers");
        assertThat(nestor.ask("outside-item " + NotificationEvents.SITE_RECOVERED.token() + " " + FILMS))
            .as("step 4: told").startsWith("item Films can be reached again at films.example.be|");
        nestor.ask("outside-point " + films + " " + closedPort());
        rounds(nestor, 8, 10);
        assertThat(nestor.ask("outages " + FILMS)).as("step 4: the next one").isEqualTo("outages 1 open");

        // 5. Shop's settings still say the old name: Search answers to it as it runs, and made anew to both names.
        assertThat(nestor.ask("names-of " + shop + " " + search)).as("step 5: running").isEqualTo("names " + alone);
        newRelease(nestor, search, "v2");
        assertThat(nestor.ask("names-of " + shop + " " + search)).as("step 5: both names")
            .isEqualTo("names " + joined + "," + alone);

        // 6. Its database stays attached under the same variables, and its storage takes the next backup.
        assertThat(nestor.ask("variables " + ledger)).as("step 6: the same variables").isEqualTo(variables);
        assertThat(nestor.ask(BACK_UP + ledger)).as("step 6: backed up").startsWith("pressed SUCCEEDED");
        try (var files = Files.walk(backups)) {
            assertThat(files.filter(Files::isRegularFile)).as("step 6: both backups").hasSizeGreaterThanOrEqualTo(2);
        }

        // 7. It leaves, in the middle of that outage: the codes stay, it leads its rounds as before and both names stand.
        assertThat(nestor.ask("remove-master")).as("step 7: left").isEqualTo("removed left");
        assertThat(Models.get(LinkedServerModel.class).find().noCache().where(LinkedServerModel.NAME.eq("Hohenheim 7"))
            .count()).as("step 7: on both sides").isZero();
        assertThat(name(nestor, search)).as("step 7: the code stays").isEqualTo(joined);
        nestor.ask("outside-point " + films + " panel");
        rounds(nestor, 11, 12);
        assertThat(nestor.ask("outages " + FILMS)).as("step 7: that one ended too").isEqualTo("outages 2 answers");
        newRelease(nestor, search, "v3");
        assertThat(nestor.ask("names-of " + shop + " " + search)).as("step 7: both names")
            .isEqualTo("names " + joined + "," + alone);
        assertThat(nestor.ask(BACK_UP + ledger)).as("step 7: backed up").startsWith("pressed SUCCEEDED");

        // 8. It joins once more, with its master allowed everything: then Robbedoes leads, and asks its address with
        //    Nestor itself alone, never with Kuifje.
        assertThat(nestor.ask("only-looks false")).isEqualTo("ok");
        join(nestor);
        awaitSyncs();
        settle(nestor);
        LinkedServers.sweep();
        assertThat(nestor.ask("round 13")).as("step 8: it leads no more").isEqualTo("round 0");
        CheckRounds.Round led = CheckRounds.lead(new CheckAsker("Robbedoes", EnumSet.of(CheckFamily.IPV4), null), null);
        assertThat(led.verdicts()).as("step 8: judged by its master").containsKey(FILMS);
        assertThat(led.sightings()).as("step 8: Kuifje is told nothing of it").filteredOn(sighting ->
            sighting.answers().containsKey(FILMS)).extracting(CheckRule.Sighting::asker).contains("Robbedoes")
            .doesNotContain("Kuifje");
    }

    /** Joins Nestor to this master under a name of the master's own, kept to the person who adds it. */
    private static void join(ForkedHohenheim nestor) throws Exception {
        String code = after("code ", nestor.ask("offer"));
        OperationPipeline.invoke(OperationRequest.of(LinkedServerParts.ADD, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator()).form(Map.of("name", "Hohenheim 7", "address", "https://" + NESTOR_HOST,
                "join_code", code, "who_sees", "only_you")));
    }

    /** Deploys an app at another tag of its image, so its container is made anew. */
    private static void newRelease(ForkedHohenheim nestor, String app, String tag) throws Exception {
        assertThat(nestor.ask("image-tag " + app + " " + tag)).isEqualTo("ok");
        assertThat(nestor.ask(DEPLOY + app)).as("made anew at %s", tag).startsWith("pressed SUCCEEDED");
    }

    /** One round of Nestor's own at each of these minutes, each judging its address. */
    private static void rounds(ForkedHohenheim nestor, int first, int last) throws Exception {
        for (int minute = first; minute <= last; minute++) {
            assertThat(nestor.ask("round " + minute)).as("minute %d: Nestor leads", minute).isEqualTo("round 1");
        }
    }

    /** @return the name an app of a server is told to be reached by */
    private static String name(ForkedHohenheim server, String app) throws Exception {
        return after("code ", server.ask("code " + InstanceModel.MODEL_ID + " " + app)).toLowerCase(Locale.ROOT)
            + ".internal";
    }
}
