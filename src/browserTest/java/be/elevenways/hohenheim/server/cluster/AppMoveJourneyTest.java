package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.cms.LinkedServerParts;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.DnsFixtures;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpScopes;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CredentialPresets;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.CodeHomes;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.CommittedWrites;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.OutboundTlsStub;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.after;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.awaitSyncs;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.closedPort;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.plant;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.settle;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * An app moves between real Hohenheims: this JVM's served app is the master Robbedoes, forked JVMs are the linked
 * Kuifje and Haddock. The master's tool moves an app from a linked server to the master, from the master to a linked
 * server, and from one linked server to the other, with its folder, variable, config file, site, addresses and
 * certificate, keeping its code; a move that fails before the app runs there leaves the app as it was and nothing on
 * the server it was going to;
 * a landing whose answer was lost, or a source that stopped before it, ends with the app on exactly one server; the
 * master orders only the move it was asked, to the server it was asked; the ticket Robbedoes mints for a move opens
 * one transfer, of that app, from that server, within its life.
 *
 * AIDEV-NOTE: Kuifje reaches Robbedoes the way production does, an https call through its one pinned fetcher to the
 * master's host name (an OutboundFixture TLS stub in front of a TlsRelay to this JVM's plain port), and so does the
 * move's transfer: never through the master's link. A move from Kuifje to Haddock goes to the address the master knows
 * Haddock by, which Kuifje reaches the same way. Each fork works in its own directory, so its keyring is its own.
 * The forks are booted once for the class; every journey makes its own app, so no row depends on another.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class AppMoveJourneyTest {

    private static final String MASTER_HOST = "robbedoes.cluster.test";
    private static final String CHILD_HOST = "kuifje.cluster.test";
    private static final String HADDOCK_HOST = "haddock.cluster.test";

    /** The master's own host of the fake runtime, the moved apps land on, and its public address. */
    private static final String MASTER_FAKE_HOST = "robbedoes-fake-host";
    private static final String MASTER_IP = "198.51.100.20";

    /** The public address of Kuifje's host of the fake runtime, and the uid its folders are given. */
    private static final String KUIFJE_IP = "192.0.2.10";
    private static final int KUIFJE_UID = 4343;

    /** Haddock's host of the fake runtime, its public address and the uid its folders are given. */
    private static final String HADDOCK_FAKE_HOST = "haddock-fake-host";
    private static final String HADDOCK_IP = "192.0.2.30";
    private static final int HADDOCK_UID = 4444;

    /** The zone on the master's name servers the moved addresses are records of; another name is hosted elsewhere. */
    private static final String ZONE = "move.cluster.test";
    private static final String ELSEWHERE = "elsewhere.example.test";

    /** The uid the master runs the fake runtime's apps as, which a folder that lands there is given. */
    private static final int MASTER_UID = 4242;

    /**
     * A server of the journeys' cluster: its name, the fake runtime's host its apps run on, that host's public
     * address, and the uid a folder that lands there is given.
     */
    private record Server(String name, String host, String ip, int uid) {
    }

    private static final Server ROBBEDOES = new Server("Robbedoes", MASTER_FAKE_HOST, MASTER_IP, MASTER_UID);
    private static final Server KUIFJE = new Server("Kuifje", ForkedHohenheim.FAKE_HOST, KUIFJE_IP, KUIFJE_UID);
    private static final Server HADDOCK = new Server("Haddock", HADDOCK_FAKE_HOST, HADDOCK_IP, HADDOCK_UID);

    /** A server's answers to the forks' commands ({@link ForkedHohenheim}): the master answers them in this JVM. */
    private interface Place {
        String ask(String command) throws Exception;
    }

    private static final Pattern RUN_CODE = Pattern.compile("\\bRUN\\d+\\b");

    /** The names of the apps the journeys make, whose records and sites the class removes after them. */
    private static final List<String> MADE = new ArrayList<>(List.of("shop-web", "move-target-refuses"));

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app()
        .withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes")
        .withSetting(ServerSettings.Network.MAIN_URL, "https://" + MASTER_HOST);

    @TempDir
    static Path directory;

    private static TlsRelay relay;
    private static OutboundTlsStub child;
    private static TlsRelay haddockRelay;
    private static OutboundTlsStub haddockStub;
    private static ForkedHohenheim kuifje;
    private static ForkedHohenheim haddock;
    private static String peer;
    private static int zone;

    @BeforeAll
    static void setUp() throws Exception {
        relay = TlsRelay.open();
        child = OutboundFixture.routeTls(CHILD_HOST, relay.port());
        relay.start(child.serverContext(), closedPort());
        haddockRelay = TlsRelay.open();
        haddockStub = OutboundFixture.routeTls(HADDOCK_HOST, haddockRelay.port());
        haddockRelay.start(haddockStub.serverContext(), closedPort());
        kuifje = ForkedHohenheim.start(directory, directory.resolve("kuifje.db"), "Kuifje", MASTER_HOST,
            APP.port(), true);
        relay.retarget(kuifje.port());
        Path haddockHome = Files.createDirectories(directory.resolve("haddock"));
        haddock = ForkedHohenheim.start(haddockHome, haddockHome.resolve("haddock.db"), "Haddock", MASTER_HOST,
            APP.port(), true);
        haddockRelay.retarget(haddock.port());
        for (Server server : List.of(ROBBEDOES, KUIFJE, HADDOCK)) {
            assertThat(place(server).ask("hosting " + server.host() + " " + server.ip() + " " + server.uid()))
                .startsWith("hosting ");
        }
        // Kuifje reaches Haddock at the address the master knows it by, as a public address is reached.
        assertThat(kuifje.ask("route " + HADDOCK_HOST + " " + haddock.port())).isEqualTo("ok");
        link("Kuifje", CHILD_HOST, kuifje);
        link("Haddock", HADDOCK_HOST, haddock);
        awaitSyncs();
        peer = ClusterRecords.peerKey(kuifjeLink());
        zone = DnsFixtures.createZone(ZONE);
    }

    @AfterAll
    static void tearDown() throws Exception {
        Now.setOffset(Duration.ZERO);
        AppMoveReceiver.forgetAll();
        AppMoveOrders.forgetAll();
        FakeNativeDaemons.VOLUME_OWNER.set(null);
        if (kuifje != null) {
            kuifje.close();
        }
        if (haddock != null) {
            haddock.close();
        }
        if (haddockStub != null) {
            haddockStub.close();
        }
        if (haddockRelay != null) {
            haddockRelay.close();
        }
        if (child != null) {
            child.close();
        }
        if (relay != null) {
            relay.close();
        }
        for (Row linked : Models.get(LinkedServerModel.class).find().all()) {
            ClusterRecords.forget(linked.get(LinkedServerModel.ID));
        }
        Models.get(LinkedServerModel.class).find().delete();
        HardDeletes.where(Models.get(DnsRecordModel.class), DnsRecordModel.ZONE_ID.eq(zone));
        HardDeletes.where(Models.get(DnsZoneModel.class), DnsZoneModel.ID.eq(zone));
        List<String> siteNames = new ArrayList<>(List.of("planted-check-site"));
        List<String> certificates = new ArrayList<>();
        for (String name : MADE) {
            siteNames.add(name + "-site");
            certificates.add(name + "-cert");
        }
        List<Integer> sites = Models.get(SiteModel.class).find().withTrashed()
            .where(SiteModel.NAME.in(siteNames)).all().stream()
            .map(site -> (Integer) site.get(SiteModel.ID)).toList();
        if (!sites.isEmpty()) {
            HardDeletes.where(Models.get(SiteDomainModel.class), SiteDomainModel.SITE_ID.in(sites));
            HardDeletes.where(Models.get(SiteModel.class), SiteModel.ID.in(sites));
        }
        HardDeletes.where(Models.get(CertificateModel.class), CertificateModel.NICE_NAME.in(certificates));
        for (Row landed : Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.NAME.in(MADE)).all()) {
            new InstanceService().destroyWithData(landed.get(InstanceModel.ID));
        }
        MovingApps.release();
    }

    /** Where a moved app comes from and goes to, each a row of the directions table. */
    enum Direction {
        /** From a linked server to the master. */
        LINKED_TO_MASTER(KUIFJE, ROBBEDOES),
        /** From the master to a linked server: the master orders its own move. */
        MASTER_TO_LINKED(ROBBEDOES, KUIFJE),
        /** Between two linked servers: the master orders it, the archive goes from Kuifje straight to Haddock. */
        LINKED_TO_LINKED(KUIFJE, HADDOCK);

        final Server from;
        final Server to;

        Direction(Server from, Server to) {
            this.from = from;
            this.to = to;
        }
    }

    /**
     * A site moves from one server to another, the master ordering it: the Move tab offers the servers, the master's
     * tool answers the move's run, the run names each step, and the server it went to then holds the app under its
     * code, with its folder's file given to its own workload, its secret under its own keyring, its config file, and
     * its addresses served with the same certificate; the server it left serves them no site and keeps the app in its
     * trash, refusing to take it out again; each server's certificate renews only the names it still serves; the
     * address in the master's zone points at the new server, the one hosted elsewhere is named with where it must
     * point; the master's record says which server holds the code; the run stays readable with its app in the trash.
     */
    @ParameterizedTest
    @EnumSource(Direction.class)
    void aSiteMovesBetweenServersWithItsDataAddressesCertificateAndCode(Direction direction) throws Exception {
        Server from = direction.from;
        Server to = direction.to;
        Place source = place(from);
        Place target = place(to);
        String name = "shop-" + direction.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String hosted = name + "." + ZONE;
        String other = name + "." + ELSEWHERE;
        String kept = "keep-" + name + "." + ZONE;
        // 1. The source runs the app: its folder holds a file, it keeps a secret and a config file, and its site
        //    answers both its addresses with its own certificate, which names a third address the source keeps
        //    serving. The master's zone points the hosted address at the source.
        String[] made = after("app ", source.ask("moving-app " + name + " " + from.ip() + " " + hosted + "," + other
            + " " + kept)).split(" ");
        String appKey = made[0];
        String code = made[1];
        String certificate = made[2];
        assertThat(source.ask("started " + appKey)).as("step 1: it runs on %s", from.name())
            .startsWith("started " + InstanceModel.STATUS_RUNNING + " ");
        assertThat(source.ask("serves " + hosted)).as("step 1: %s serves it with its certificate", from.name())
            .isEqualTo("serves " + name + "-site " + certificate);
        int record = DnsFixtures.record(zone, name, "A", from.ip());
        settleLinked();
        String subject = from == ROBBEDOES ? appKey : peerOf(from) + "-" + appKey;

        // 2. The Move tab on the master's page of the app offers "To another server": the target can take it; the
        //    source is where it runs; a server that does not answer is listed but cannot be chosen, and says why.
        UUID silent = plant("lagaffe", "https://lagaffe.cluster.test");
        String page;
        try {
            HttpResponse<String> answered = ClusterJourneys.asAdministrator(APP.port(), "/admin/"
                + HohenheimSlugs.INSTANCES + "/" + subject + "/page/" + HohenheimSlugs.Tab.MIGRATE);
            assertThat(answered.statusCode()).as("step 2: the Move tab answers").isEqualTo(200);
            page = answered.body();
        } finally {
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(silent)).delete();
        }
        assertThat(page).as("step 2: the tab and its card").contains(">Move<").contains("To another server")
            .contains("The site, its addresses and its certificate move with it.")
            .contains("The app is stopped while its data is copied.");
        assertThat(moveRow(page, to.name())).as("step 2: %s can take it", to.name())
            .contains(InstanceOperations.MOVE_TO_SERVER.id().getPath()).doesNotContain("data-move-refusal");
        assertThat(moveRow(page, from.name())).as("step 2: %s is where it runs", from.name())
            .contains(name + " runs here").doesNotContain(InstanceOperations.MOVE_TO_SERVER.id().getPath());
        assertThat(moveRow(page, "lagaffe")).as("step 2: a silent server says why")
            .contains("lagaffe does not answer now.").doesNotContain(InstanceOperations.MOVE_TO_SERVER.id().getPath());

        // 3. The master's tool moves it: app_move to another Hohenheim answers a run's code, which its assistant
        //    follows to its end.
        McpHttpSession assistant = assistant();
        McpHttpSession.Answer moved = assistant.call("app_move", Map.of("code", code, "to", "hohenheim",
            InstanceOperations.TARGET_SERVER.getName(), to.name()));
        assertThat(moved.error()).as("step 3: " + moved.text()).isFalse();
        Matcher runCode = RUN_CODE.matcher(moved.text());
        assertThat(runCode.find()).as("step 3: the answer names a run: " + moved.text()).isTrue();
        String run = McpCalls.followed(assistant, runCode.group(), "step 3").text();

        // 4. The run names each step: checked, the other server asked, stopped, packed, sent, started there, taken
        //    out of service here, the addresses repointed; the outcome says what remains and where the other name
        //    must point. The app runs on the target's own host, under its code, its arrival ended.
        assertThat(run).as("step 4: the run's lines").contains("status: succeeded")
            .contains("step 1: Check the app (done): The app can move")
            .contains("step 2: Ask the other server (done): " + to.name() + " takes it on " + to.host())
            .contains("step 3: Stop the app (done): " + name + " is stopped")
            .containsPattern("step 4: Pack its data \\(done\\): Packed [0-9.]+ KB, encrypted for this move")
            .containsPattern("step 5: Send it \\(done\\): [0-9.]+ KB sent to " + to.name())
            .contains("step 6: Start it there (done): " + code + " runs on " + to.name())
            .contains("step 7: Take it out of service here (done): Taken out of service on " + from.name())
            .contains("step 8: Point its addresses there (done): 1 of 2 addresses repointed")
            .contains("outcome: " + code + " runs on " + to.name() + " now, on " + to.host() + ", with the same code. "
                + "The certificate " + name + "-cert stays here for its other addresses; the moved ones were taken off"
                + " it. " + code + " is in the trash of " + from.name() + " with its folders; Delete for good there"
                + " removes them. " + other + " is not on a name server of this cluster: point it to " + to.ip()
                + ".");
        String[] holds = after("holds ", target.ask("holds " + name)).split(" ");
        String landedId = holds[0];
        assertThat(String.join(" ", List.of(holds).subList(1, holds.length))).as("step 4: on %s", to.name())
            .isEqualTo(code + " " + InstanceModel.STATUS_RUNNING + " " + to.host() + " none");

        // 5. Its folder's file is given to the target's workload; its secret reads under the target's own keyring;
        //    its config file came with it.
        assertThat(target.ask("volume-file " + landedId + " " + MovingApps.FILE)).as("step 5: the file's bytes")
            .isEqualTo("volume-file shop " + name);
        assertThat(target.ask("owner " + landedId)).as("step 5: the file's owner is the target's workload")
            .isEqualTo("owner " + to.uid());
        assertThat(target.ask("variables " + landedId)).as("step 5: the secret")
            .isEqualTo("variables " + MovingApps.VARIABLE + "=token-of-" + name);
        assertThat(target.ask("config " + landedId)).as("step 5: the config file")
            .isEqualTo("config " + MovingApps.CONFIG + "=name=" + name);

        // 6. The target serves both addresses with the same certificate, whose renewal there orders only them; the
        //    source serves them no site, and the certificate it keeps for the address it kept renews that one alone
        //    (its issued copy still names the moved ones until then); it keeps the app in its trash, which refuses
        //    to restore it in words saying where it runs.
        for (String hostname : List.of(hosted, other)) {
            assertThat(target.ask("serves " + hostname)).as("step 6: %s serves %s", to.name(), hostname)
                .isEqualTo("serves " + name + "-site " + certificate);
            assertThat(source.ask("serves " + hostname)).as("step 6: %s serves %s no site", from.name(), hostname)
                .isEqualTo("serves none " + certificate);
        }
        assertThat(target.ask("cert-names " + name + "-cert")).as("step 6: %s renews the moved names", to.name())
            .isEqualTo("cert-names " + hosted + "," + other);
        assertThat(source.ask("cert-names " + name + "-cert")).as("step 6: %s renews the name it kept", from.name())
            .isEqualTo("cert-names " + kept);
        assertThat(source.ask("trashed " + appKey)).as("step 6: in the source's trash").isEqualTo("trashed true");
        assertThat(source.ask("untrash " + appKey)).as("step 6: its trash refuses to restore it")
            .isEqualTo("untrash " + MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_moved_away")
                .withArg("name", name).withArg("server", to.name())));

        // 7. The record in the master's zone points at the target now.
        assertThat((String) Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ID.eq(record))
            .first().get(DnsRecordModel.VALUE)).as("step 7: repointed").isEqualTo(to.ip());

        // 8. The master's record: the target holds the code, and the master keeps no record of it on the source.
        settleLinked();
        assertThat(CodeHomes.peerOf(code)).as("step 8: the code lives on %s", to.name()).isEqualTo(peerOf(to));
        if (from != ROBBEDOES) {
            assertThat(PeerRecords.read(peerOf(from), InstanceModel.MODEL_ID, appKey))
                .as("step 8: nothing kept of the source's").isNull();
        }

        // 9. The source's run of the move stays readable by its operator, its app in the trash.
        assertThat(source.ask("run " + runCode.group()))
            .as("step 9: the source's run, read through the trash").startsWith("run "
                + OperationRunStatus.SUCCEEDED.name() + " | The app can move");
    }

    /** How a move fails before the app runs on the other server, each a row of the failures table. */
    enum Failure {
        /** The app uses a database: refused before anything stops. */
        DATABASE(ROBBEDOES),
        /** The other server refuses the check: it holds an app of the name already. */
        TARGET_REFUSES(ROBBEDOES),
        /** The transfer breaks after its first part arrived. */
        TRANSFER_BREAKS(ROBBEDOES),
        /** The transfer to the other linked server breaks after its first part arrived there. */
        TRANSFER_TO_LINKED_BREAKS(HADDOCK),
        /** What arrived differs from what was sent. */
        CHECKSUM_MISMATCHES(ROBBEDOES),
        /** The app does not start on the other server. */
        START_FAILS(ROBBEDOES);

        /** The server the move goes to. */
        final Server to;

        Failure(Server to) {
            this.to = to;
        }
    }

    /**
     * A move of Kuifje's app that fails before the app runs on the server it goes to leaves the app running on Kuifje
     * as it was, with its file and its address, nothing on that server (no app, no site, no address and no transfer
     * left in its staging), and the master's record saying Kuifje holds its code.
     */
    @ParameterizedTest
    @EnumSource(Failure.class)
    void aMoveThatFailsBeforeTheStartLeavesTheSourceAsItWas(Failure failure) throws Exception {
        String name = "move-" + failure.name().toLowerCase().replace('_', '-');
        String hostname = name + "." + ZONE;
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname)).split(" ");
        String appKey = made[0];
        String code = made[1];
        String certificate = made[2];
        settle(kuifje);
        Place target = place(failure.to);
        Row planted = null;
        String expected;
        try {
            // 1. The failure is set up: the master's words for it are what the run ends with.
            switch (failure) {
                case DATABASE -> {
                    assertThat(kuifje.ask("attach-database " + appKey + " " + name + "-db")).isEqualTo("ok");
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_database")
                        .withArg("name", name));
                }
                case TARGET_REFUSES -> {
                    planted = Models.get(InstanceModel.class).createEmptyRow();
                    planted.set(InstanceModel.NAME, name);
                    planted.set(InstanceModel.KIND, FakeNativeDaemons.nativeKind().toString());
                    planted.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image")));
                    planted.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
                    Models.get(InstanceModel.class).save(planted);
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_name_taken")
                        .withArg("name", name));
                }
                case TRANSFER_BREAKS, TRANSFER_TO_LINKED_BREAKS -> {
                    assertThat(kuifje.ask("noise " + appKey + " noise.bin " + (AppMoveReceiver.PART_BYTES + 1024)))
                        .isEqualTo("ok");
                    assertThat(target.ask("break-parts on")).isEqualTo("ok");
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_transfer_broke")
                        .withArg("sent", (long) AppMoveReceiver.PART_BYTES));
                }
                case CHECKSUM_MISMATCHES -> {
                    AppMoveReceiver.checkpointReceived = file -> {
                        try {
                            byte[] bytes = Files.readAllBytes(file);
                            bytes[bytes.length / 2] ^= 0x01;
                            Files.write(file, bytes);
                        } catch (Exception unwritable) {
                            throw new IllegalStateException(unwritable);
                        }
                    };
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_checksum"));
                }
                case START_FAILS -> {
                    FakeNativeDaemons.DURING_START.set(() -> {
                        throw new IllegalStateException("the daemon refused the start");
                    });
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_failed")
                        .withArg("reason", "the daemon refused the start"));
                }
                default -> throw new IllegalStateException("an unknown failure " + failure);
            }

            // 2. The move is asked as the Move tab asks it; its run fails in those words. A database is refused
            //    before the app stops.
            UUID invocation = Uuids.v7();
            Long runId = moveAsked(appKey, failure.to.name(), TenantConduits.operator(), invocation);
            assertThat(runId).as("step 2: a run").isNotNull();
            String[] steps = after("run ", kuifje.ask("run " + invocation)).split(" \\| ");
            assertThat(ended(runId).status()).as("step 2: the master's run (%s)", String.join(" | ", steps))
                .isEqualTo(OperationRunStatus.REFUSED);
            assertThat(steps[0]).as("step 2: Kuifje's run was refused").isEqualTo(OperationRunStatus.REFUSED.name());
            assertThat(steps[steps.length - 1]).as("step 2: in its words").isEqualTo(expected);
            if (failure == Failure.DATABASE) {
                assertThat(String.join(" | ", steps)).as("step 2: nothing stopped").doesNotContain("is stopped");
            }
        } finally {
            assertThat(target.ask("break-parts off")).isEqualTo("ok");
            AppMoveReceiver.checkpointReceived = file -> {
            };
            FakeNativeDaemons.DURING_START.set(null);
            if (planted != null) {
                HardDeletes.byId(Models.get(InstanceModel.class), planted.get(InstanceModel.ID));
            }
        }

        // 3. Kuifje's app runs on Kuifje as it did, its file and address with it.
        assertThat(kuifje.ask("started " + appKey)).as("step 3: it runs on Kuifje again")
            .startsWith("started " + InstanceModel.STATUS_RUNNING + " ");
        assertThat(kuifje.ask("volume-file " + appKey + " " + MovingApps.FILE)).as("step 3: its file")
            .isEqualTo("volume-file shop " + name);
        assertThat(kuifje.ask("serves " + hostname)).as("step 3: its address")
            .isEqualTo("serves " + name + "-site " + certificate);
        if (failure == Failure.TRANSFER_BREAKS || failure == Failure.TRANSFER_TO_LINKED_BREAKS) {
            assertThat(kuifje.ask("unfile " + appKey + " noise.bin")).isEqualTo("ok");
        }

        // 4. Nothing of it is on the server it was going to: no app, no site, no address, no transfer in its
        //    staging; the master's record says Kuifje holds its code.
        assertThat(target.ask("left-of " + name + " " + hostname)).as("step 4: nothing on %s", failure.to.name())
            .isEqualTo("nothing");
        settle(kuifje);
        assertThat(CodeHomes.peerOf(code)).as("step 4: the code lives on Kuifje").isEqualTo(peer);
    }

    /** How the answer of a landing goes missing, each a row of the lost answers table. */
    enum Lost {
        /** Kuifje never heard the landing asked: it was never asked, so nothing landed. */
        NOT_LANDED("unsent", false, "move_server_land_not_landed"),
        /** The master landed the app and its answer was lost on the way back. */
        LANDED("dropped", true, null),
        /** Kuifje stopped between sending the archive and its landing's answer, and settles its stored fact. */
        SOURCE_RESTARTS(null, false, null),
        /**
         * The master landed the app, and Kuifje stopped before it heard so: its boot settles the move, and the master
         * repoints the addresses from its own order, no order of Kuifje's needed.
         */
        SOURCE_STOPS_AFTER_LANDING("stopped", true, "move_server_land_unknown");

        final String lose;
        final boolean onMaster;

        /** The words the move's run was refused in, null for a run that succeeded or none. */
        final String refusedIn;

        Lost(String lose, boolean onMaster, String refusedIn) {
            this.lose = lose;
            this.onMaster = onMaster;
            this.refusedIn = refusedIn;
        }
    }

    /**
     * A landing whose answer never reached Kuifje ends with the app on exactly one server: Kuifje asks the master how
     * the move stands there; landed, the app is taken out of service on Kuifje; not landed, the master removes what it
     * received and the app runs on Kuifje again. A Kuifje that stopped in between settles the same way from what its
     * record stored (SOURCE_RESTARTS runs the boot settle on that stored fact directly, in the child). Landed, the
     * address in the master's zone points at the master, whoever asked last; else it still points at Kuifje.
     */
    @ParameterizedTest
    @EnumSource(Lost.class)
    void aLostLandingAnswerEndsWithTheAppOnExactlyOneServer(Lost lost) throws Exception {
        String name = "lost-" + lost.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String hostname = name + "." + ZONE;
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname)).split(" ");
        String appKey = made[0];
        String code = made[1];
        int record = DnsFixtures.record(zone, name, "A", KUIFJE_IP);
        settle(kuifje);

        // 1. The answer goes missing as the row says, and the move or the boot settle ends.
        if (lost == Lost.SOURCE_RESTARTS) {
            assertThat(kuifje.ask("stranded " + appKey + " " + ControllerIdentity.token() + " Robbedoes"))
                .as("step 1: the stored fact is settled: here again").isEqualTo("stranded "
                    + InstanceModel.STATUS_RUNNING + " none");
        } else {
            assertThat(kuifje.ask("lose-land " + lost.lose)).isEqualTo("ok");
            UUID invocation = Uuids.v7();
            Long runId = moveAsked(appKey, "Robbedoes", TenantConduits.operator(), invocation);
            String[] steps = after("run ", kuifje.ask("run " + invocation)).split(" \\| ");
            assertThat(ended(runId).status()).as("step 1: the master's run (%s)", String.join(" | ", steps))
                .isEqualTo(lost.refusedIn == null ? OperationRunStatus.SUCCEEDED : OperationRunStatus.REFUSED);
            if (lost.refusedIn != null) {
                assertThat(steps[steps.length - 1]).as("step 1: in its words").isEqualTo(MovingApps.english(
                    HohenheimMicrocopy.INSTANCE_MIGRATE.of(lost.refusedIn).withArg("name", name)
                        .withArg("server", "Robbedoes")));
            }
            if (lost == Lost.SOURCE_STOPS_AFTER_LANDING) {
                assertThat(kuifje.ask("recover " + appKey))
                    .as(() -> "step 1: its boot settles the move; Kuifje said:\n" + kuifje.tail())
                    .isEqualTo("recovered trashed");
            }
        }

        // 2. The app is on exactly one server.
        Row onMaster = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first();
        if (lost.onMaster) {
            assertThat(onMaster).as("step 2: on the master").isNotNull();
            assertThat((String) onMaster.get(InstanceModel.STATUS)).as("step 2: running there")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            assertThat(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf((Object) onMaster.get(
                InstanceModel.ID)))).as("step 2: under its code").isEqualTo(code);
            assertThat(kuifje.ask("trashed " + appKey)).as("step 2: in Kuifje's trash").isEqualTo("trashed true");
        } else {
            assertThat(kuifje.ask("started " + appKey)).as("step 2: it runs on Kuifje again")
                .startsWith("started " + InstanceModel.STATUS_RUNNING + " ");
            assertThat(place(ROBBEDOES).ask("left-of " + name + " " + hostname)).as("step 2: nothing on the master")
                .isEqualTo("nothing");
        }

        // 3. The address in the master's zone points where the app runs.
        assertThat((String) Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ID.eq(record))
            .first().get(DnsRecordModel.VALUE)).as("step 3: the address").isEqualTo(lost.onMaster ? MASTER_IP
                : KUIFJE_IP);
    }

    /** What the master is asked by someone or toward somewhere it does not order a move for, each a row. */
    enum Unordered {
        /** A server that runs another build. */
        OTHER_BUILD_TARGET,
        /** A person who is no administrator of the master, on the panel and through the assistant's tool. */
        NO_OPERATOR
    }

    /**
     * The master orders no move to a server that runs another build, and none for a person who is no administrator:
     * refused before Kuifje's app stops: it keeps running from the same start.
     */
    @ParameterizedTest
    @EnumSource(Unordered.class)
    void theMasterOrdersNoMoveItCannotStandBehind(Unordered row) throws Exception {
        String name = "unordered-" + row.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + name + "." + ZONE))
            .split(" ");
        String appKey = made[0];
        String code = made[1];
        settle(kuifje);
        String started = kuifje.ask("started " + appKey);
        switch (row) {
            case OTHER_BUILD_TARGET -> {
                // 1. Gaston answers, on another build: the move to it is refused in those words.
                UUID gaston = plant("gaston", "https://gaston.cluster.test");
                try {
                    Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(gaston))
                        .assign(LinkedServerModel.LAST_SEEN_AT, Now.instant())
                        .assign(LinkedServerModel.BUILD, "another-build").updateAll();
                    assertThat(refusedIn(() -> moveAsked(appKey, "gaston", TenantConduits.operator(), Uuids.v7())))
                        .as("step 1: refused in words").isEqualTo(MovingApps.english(HohenheimMicrocopy
                            .INSTANCE_MIGRATE.of("move_server_other_version").withArg("server", "gaston")));
                } finally {
                    Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(gaston)).delete();
                }
            }
            case NO_OPERATOR -> {
                // 1. A person who is no administrator asks it on the master's panel and through its tool: refused.
                UUID stranger = ApiSupport.user(name + "@cluster.test", "Move Stranger");
                AccessContext access = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(stranger,
                    "Move Stranger")));
                assertThat(refusedIn(() -> moveAsked(appKey, "Robbedoes", access, Uuids.v7())))
                    .as("step 1: refused on the panel").isNotEqualTo(OperationRunStatus.SUCCEEDED.name());
                McpHttpSession.Answer refused = McpHttpSession.open(McpHttpSession.endpoint(APP.port(),
                    HohenheimMcpModule.SERVER_NAME), "Authorization", "Bearer " + ApiKeyService.create(stranger,
                    name, List.of(McpScopes.server(HohenheimMcpModule.SERVER_NAME), "*"), null).plaintext())
                    .call("app_move", Map.of("code", code, "to", "hohenheim", InstanceOperations.TARGET_SERVER
                        .getName(), "Robbedoes"));
                assertThat(refused.error()).as("step 1: refused through the tool: " + refused.text()).isTrue();
            }
            default -> throw new IllegalStateException("an unknown row " + row);
        }

        // 2. Nothing moved: Kuifje's app runs from the same start, and the master holds no app of its name.
        assertThat(kuifje.ask("started " + appKey)).as("step 2: it still runs from the same start").isEqualTo(started);
        assertThat(Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first())
            .as("step 2: nothing on the master").isNull();
    }

    /** What a move's order is asked, each a row of the orders table. */
    enum Asked {
        /** A carried call that writes but is no move: no order is made, so nothing can be asked under one. */
        OTHER_WRITE(null),
        /** A ticket for another app than the one the order is for. */
        TICKET_OTHER_APP("move_server_order_other_app"),
        /** A ticket to another server than the one the order is for. */
        TICKET_OTHER_TARGET("move_server_order_other_server"),
        /** A repointing that names an address of another site. */
        REPOINT_OTHER_SITE("move_server_order_other_address");

        final String refusal;

        Asked(String refusal) {
            this.refusal = refusal;
        }
    }

    /**
     * The master makes an order only for a carried move, bound to what it knows of it: the app's code, the server it
     * leaves and the one it goes to, and the app's own addresses; a ticket or repointing asked under it for anything
     * else is refused in words.
     */
    @ParameterizedTest
    @EnumSource(Asked.class)
    void anOrderBuysOnlyTheMoveItWasMadeFor(Asked asked) throws Exception {
        String name = "ordered-" + asked.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String hostname = name + "." + ZONE;
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname)).split(" ");
        String appKey = made[0];
        String code = made[1];
        settle(kuifje);
        Row link = kuifjeLink();

        // 1. A carried call of the app: a restart makes no order; the move to Robbedoes makes one, bound to the app's
        //    code, to Robbedoes and to the app's address as the master keeps them.
        boolean move = asked != Asked.OTHER_WRITE;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("operation", (move ? InstanceOperations.MOVE_TO_SERVER : InstanceOperations.RESTART).id().toString());
        body.put("subject", appKey);
        body.put("invocation", Uuids.v7().toString());
        body.put("input", Map.of("mode", "form", "values", Map.of(InstanceOperations.TARGET_SERVER.getName(),
            "Robbedoes")));
        AppMoveOrders.Ordered ordered = AppMoveOrders.orderFor(link, new PeerCalls.Call(CarriedOperations.SURFACE,
            body, TenantConduits.operator(), true));
        assertThat(ordered.refusal()).as("step 1: not refused").isNull();
        if (!move) {
            assertThat(ordered.id()).as("step 1: no order for a call that moves nothing").isNull();
            return;
        }
        AppMoveOrders.Order order = AppMoveOrders.of(ordered.id(), String.valueOf((Object) link.get(
            LinkedServerModel.ID)));
        assertThat(order).as("step 1: an order to Kuifje").isNotNull();
        assertThat(order.code()).as("step 1: for the app's code").isEqualTo(code);
        assertThat(order.target().name()).as("step 1: to Robbedoes").isEqualTo("Robbedoes");
        assertThat(order.names()).as("step 1: its addresses").containsExactly(hostname);
        assertThat(order.fromV4()).as("step 1: from Kuifje's address").isEqualTo(KUIFJE_IP);

        // 2. Asked for anything else, it is refused in words.
        Map<String, Object> step = new LinkedHashMap<>();
        switch (asked) {
            case TICKET_OTHER_APP -> {
                step.put("op", "ticket");
                step.put("code", code + "X");
                step.put("server", "Robbedoes");
            }
            case TICKET_OTHER_TARGET -> {
                step.put("op", "ticket");
                step.put("code", code);
                step.put("server", "Kuifje");
            }
            case REPOINT_OTHER_SITE -> {
                order.ticketed().set(true);
                step.put("op", "repoint");
                step.put("names", List.of(hostname, "shop." + ZONE));
            }
            default -> throw new IllegalStateException("an unknown row " + asked);
        }
        Microcopy words = StoredRefusalWords.read(String.valueOf(AppMoveOrders.asked(order, step).get("refusal")));
        assertThat(words).as("step 2: refused").isNotNull();
        Microcopy expected = HohenheimMicrocopy.INSTANCE_MIGRATE.of(asked.refusal).withArg("code", code)
            .withArg("server", "Robbedoes").withArg("address", "shop." + ZONE);
        assertThat(MovingApps.english(words)).as("step 2: in words").isEqualTo(MovingApps.english(expected));
    }

    /** How a ticket is presented, each a row of the ticket table. */
    enum Presented {
        /** The ticket opened its transfer already. */
        SECOND_USE(403, "spent"),
        /** For another app than the one it was minted for. */
        OTHER_APP(403, "other_app"),
        /** From another server than the one it was minted for. */
        OTHER_SERVER(403, "other_source"),
        /** With a proof not made of the move's keys. */
        WRONG_PROOF(403, "proof"),
        /** Past its life. */
        EXPIRED(401, "expired"),
        /** Without a ticket. */
        MISSING(401, "unknown");

        final int status;
        final String refusal;

        Presented(int status, String refusal) {
            this.status = status;
            this.refusal = refusal;
        }
    }

    /**
     * The master opens a move's transfer only on the single-use ticket it minted for that move, for its app and source
     * server, with a proof of the move's keys, before it expires; every other presentation is refused by name and
     * opens nothing.
     */
    @ParameterizedTest
    @EnumSource(Presented.class)
    void aTicketOpensOneTransferOfItsAppFromItsServerInItsLife(Presented presented) throws Exception {
        // 1. The master mints a ticket for app MV1 from server "source-server", as the master orders a move to it.
        MoveKeys.Half source = MoveKeys.half();
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("code", "MV1");
        plan.put("name", "move-ticket-" + presented.name().toLowerCase());
        plan.put("kind", FakeNativeDaemons.nativeKind().toString());
        plan.put("source", "source-server");
        plan.put("half", source.wire());
        plan.put("settings", Map.of("image", "fake/image"));
        Map<String, Object> minted = AppMoveReceiver.receive(plan, TenantConduits.operator());
        assertThat(minted).as("step 1: minted").containsKey("ticket").doesNotContainKey("refusal");
        String ticket = String.valueOf(minted.get("ticket"));
        MoveKeys.Derived keys = MoveKeys.derive(source.own(), String.valueOf(minted.get("half")), ticket);
        assertThat(keys).as("step 1: the keys agree").isNotNull();

        // 2. Presented as the row says, the open is refused by name and opens no transfer.
        String code = presented == Presented.OTHER_APP ? "MV2" : "MV1";
        String from = presented == Presented.OTHER_SERVER ? "another-server" : "source-server";
        Map<String, Object> open = new LinkedHashMap<>();
        open.put("code", code);
        open.put("source", from);
        open.put("size", 1024L);
        open.put("proof", presented == Presented.WRONG_PROOF
            ? MoveKeys.derive(MoveKeys.half().own(), String.valueOf(minted.get("half")), ticket)
                .proof(AppMoveReceiver.openProof(ticket, code, from, 1024L))
            : keys.proof(AppMoveReceiver.openProof(ticket, code, from, 1024L)));
        String credential = presented == Presented.MISSING ? null : ticket;
        HttpResponse<String> first = null;
        try {
            if (presented == Presented.SECOND_USE) {
                first = post(ClusterEndpoints.MOVE_OPEN, credential, open);
                assertThat(first.statusCode()).as("step 2: the first use opens (%s)", first.body()).isEqualTo(200);
            }
            if (presented == Presented.EXPIRED) {
                Now.setOffset(AppMoveReceiver.LIFE.plusMinutes(1));
            }
            HttpResponse<String> refused = post(ClusterEndpoints.MOVE_OPEN, credential, open);
            assertThat(refused.statusCode()).as("step 2: refused (%s)", refused.body()).isEqualTo(presented.status);
            assertThat(refused.body()).as("step 2: by name").contains("\"" + presented.refusal + "\"")
                .doesNotContain("transfer");
        } finally {
            Now.setOffset(Duration.ZERO);
            if (first != null) {
                Matcher transfer = Pattern.compile("\"transfer\"\\s*:\\s*\"([^\"]+)\"").matcher(first.body());
                if (transfer.find()) {
                    post(ClusterEndpoints.MOVE_ABORT, transfer.group(1), Map.of());
                }
            }
        }
    }

    /** @return the master's link to Kuifje */
    private static Row kuifjeLink() {
        return linkNamed("Kuifje");
    }

    /** @return the master's link to the linked server of that name */
    private static Row linkNamed(String name) {
        return LinkedServers.all().stream().filter(row -> name.equals(row.get(LinkedServerModel.NAME))).findFirst()
            .orElseThrow();
    }

    /** Links the forked server to the master by a join code it offers, under {@code name} at https://{@code host}. */
    private static void link(String name, String host, ForkedHohenheim fork) throws Exception {
        String code = after("code ", fork.ask("offer"));
        OperationPipeline.invoke(OperationRequest.of(LinkedServerParts.ADD, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator())
            .form(Map.of("name", name, "address", "https://" + host, "join_code", code)));
    }

    /** @return where the server answers the forks' commands: the master in this JVM, a linked server in its fork */
    private static Place place(Server server) {
        if (server == ROBBEDOES) {
            return ForkedHohenheim.Child::answerHere;
        }
        ForkedHohenheim fork = server == KUIFJE ? kuifje : haddock;
        return fork::ask;
    }

    /** @return the master's key of what it keeps of the server, null for the master itself */
    private static String peerOf(Server server) {
        return server == ROBBEDOES ? null : ClusterRecords.peerKey(linkNamed(server.name()));
    }

    /** Waits until both linked servers told the master what they hold now. */
    private static void settleLinked() throws Exception {
        settle(kuifje);
        settle(haddock);
    }

    /** @return the run the master starts for a move of Kuifje's app asked as the Move tab asks it */
    private static Long moveAsked(String appKey, String server, AccessContext caller, UUID invocation) {
        return OperationPipeline.invoke(OperationRequest.of(InstanceOperations.MOVE_TO_SERVER,
                CmsPlacementSurface.ADMIN_ACTION).caller(caller).subjectKeys(List.of(peer + "-" + appKey))
            .form(Map.of(InstanceOperations.TARGET_SERVER.getName(), server)).invocation(invocation)).run();
    }

    /**
     * @return the English words a move asked by {@code asked} was refused in, whether at its asking or by its run; the
     *         run's status when it was not refused
     */
    private static String refusedIn(Callable<Long> asked) throws Exception {
        Long runId;
        try {
            runId = asked.call();
        } catch (DomainRefusal refused) {
            return refused.words() == null ? "refused" : MovingApps.english(refused.words());
        } catch (Violations refused) {
            return "refused";
        }
        OperationRun ended = ended(runId);
        if (ended.status() != OperationRunStatus.REFUSED) {
            return ended.status().name();
        }
        return ended.outcome() == null ? "refused" : MovingApps.english(ended.outcome());
    }

    /**
     * @return the master's answer to a JSON body posted to the endpoint on its plain port, with no link key, naming
     *         {@code credential} as a move's transfer calls do (none when null)
     */
    private static HttpResponse<String> post(Endpoint<?> endpoint, String credential, Map<String, Object> body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + APP.port()
                + endpoint.toUrl())).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(Zenit.DRY.toJson(body)));
        if (credential != null) {
            request.header(AppMoveReceiver.CREDENTIAL_HEADER, credential);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** @return the run once it ended, as its administrator sees it */
    private static OperationRun ended(long runId) throws Exception {
        OperationRun ended = CommittedWrites.awaitValue(OperationRunModel.MODEL_ID, Duration.ofSeconds(90), () -> {
            OperationRun now = OperationRuns.of(runId, TenantConduits.operator());
            return now != null && now.status().isTerminal() ? now : null;
        });
        assertThat(ended).as("the run ended\nKuifje said:\n%s", kuifje.tail()).isNotNull();
        return ended;
    }

    /** @return the master's assistant, connected with a key of its "Hohenheim assistant" preset */
    private static McpHttpSession assistant() {
        McpHostServer server = McpHostServers.routed(HohenheimMcpModule.SERVER_NAME);
        CredentialPresets.Preset preset = server.credentialPreset(TenantConduits.operator());
        assertThat(preset).as("the preset is offered").isNotNull();
        List<String> scopes = ApiKeyService.presetScopes(TenantConduits.operator(), preset);
        return McpHttpSession.open(McpHttpSession.endpoint(APP.port(), HohenheimMcpModule.SERVER_NAME),
            "Authorization", "Bearer " + ApiKeyService.create(TenantConduits.operator(),
                TenantConduits.operatorUser().get(UserModel.ID), "app-move", scopes, null).plaintext());
    }

    /** @return the row of the Move tab's server table for {@code server}, from its opening tag to its end */
    private static String moveRow(String page, String server) {
        int start = page.indexOf("data-move-server=\"" + server + "\"");
        assertThat(start).as("a row for %s", server).isNotNegative();
        int end = page.indexOf("</pl-table-row>", start);
        return page.substring(start, end < 0 ? page.length() : end);
    }
}
