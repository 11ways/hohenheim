package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.cms.DatabaseParts;
import be.elevenways.hohenheim.server.cms.HostParts;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.server.cms.PutOnline;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.instance.InstanceVariableOperations;
import be.elevenways.hohenheim.instance.LiveFigureState;
import be.elevenways.hohenheim.instance.NamedVolumeSettings;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.server.instance.ContainerVolumeMoves;
import be.elevenways.hohenheim.server.instance.FolderAreaMoves;
import be.elevenways.hohenheim.server.instance.GameReads;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.PublishedPortProbe;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.hohenheim.server.instance.InstanceTemplateHandlers;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.instance.PublishedPortNumbers;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.instance.TemplatePortability;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.game.GameActions;
import be.elevenways.hohenheim.server.game.GameAsks;
import be.elevenways.hohenheim.server.game.GameAddresses;
import be.elevenways.hohenheim.server.game.GameFactTypes;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.game.GameTemplateSeeder;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.test.FreePorts;
import be.elevenways.hohenheim.test.DnsFixtures;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.InstanceRowCleanup;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.test.support.TestAccessContexts;
import be.elevenways.hohenheim.test.docker.FakeContainerFiles;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.browser.BoundedAssertions;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.SummaryLine;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.http.ReturnTarget;
import be.elevenways.zenit.server.orm.seed.Seeds;
import com.microsoft.playwright.Page;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static be.elevenways.hohenheim.test.instance.GameAppRows.packagedApp;
import static be.elevenways.hohenheim.test.instance.GameAppRows.running;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * "Put something online" for a game server: a template that publishes ports of its own is put online through a Ports
 * step instead of an address and HTTPS, its host ports are claimed before its first start, its game address gets an
 * SRV and an A record in the zone that covers it, and its Overview says where players connect. A website template
 * keeps its address and HTTPS steps.
 *
 * AIDEV-NOTE: the workload runs on the hermetic FakeDockerDaemon (installContainerKind), never on the machine's own
 * Docker: the seeded template's image is a real Minecraft server.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public class GameServerPutOnlineJourneyTest extends HohenheimTestBase {

    private static final String PREFIX = "game-put-online-";

    /** The managed zone the game address lives in. */
    private static final String ORIGIN = "game-put-online.test";

    /** The documentation address the host declares, which the A record carries. */
    private static final String HOST_IPV4 = "203.0.113.25";

    private static FakeDockerDaemon daemon;
    private static FakeHostVolumes storage;
    private static int hostId;
    private static int zoneId;
    private static Row minecraft;
    private static int holderId;

    /** The standalone starter's image reference, as its spec names it. */
    private static final String MINECRAFT_IMAGE = "itzg/minecraft-server:latest";

    @BeforeAll
    static void seed() throws Exception {
        Seeds.run(Datasources.getDefault(), new GameTemplateSeeder());
        minecraft = Models.get(InstanceTemplateModel.class).find()
            .where(InstanceTemplateModel.NAME.eq(GameTemplateSeeder.MINECRAFT_SERVER)).first();
        daemon = new FakeDockerDaemon();
        daemon.install();
        daemon.installContainerKind();
        daemon.installDatabaseKind();

        hostId = HostFixtures.admittedDockerHost(PREFIX + "host", 8192);
        Row host = Models.get(HostModel.class).findById(hostId);
        host.set(HostModel.PUBLIC_IPV4, HOST_IPV4);
        Models.get(HostModel.class).save(host);
        // A game server's data volume is a Hohenheim folder: the host's volumes can quota, on a hermetic storage, and
        // the starter's image ships its EULA at its data path, which a new folder's first use lays in.
        storage = FakeHostVolumes.install();
        HostFixtures.giveVolumeQuota(hostId);
        daemon.ships(MINECRAFT_IMAGE, "/data/eula.txt", "eula=false\n", "1000:1000", 0644);

        zoneId = DnsFixtures.createZone(ORIGIN, DnsZoneModel.ROLE_PRIMARY, null);
        DnsZoneStore.INSTANCE.reload();

        // Another owner holding a public host port on the same host, as another game server would.
        Row holder = Models.get(InstanceModel.class).createEmptyRow();
        holder.set(InstanceModel.NAME, PREFIX + "holder");
        holder.set(InstanceModel.KIND, "hohenheim:docker_container");
        holder.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        holder.set(InstanceModel.HOST_ID, hostId);
        holder.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "tag", "latest"));
        Models.get(InstanceModel.class).save(holder);
        holderId = holder.get(InstanceModel.ID);
    }

    @AfterAll
    static void cleanUp() throws Exception {
        try {
            for (Row instance : Models.get(InstanceModel.class).find()
                    .where(InstanceModel.HOST_ID.eq(hostId)).all()) {
                removeInstance(instance);
            }
            // The apps this journey left in the trash are deleted for good: the trash keeps the host until then.
            HardDeletes.where(Models.get(InstanceModel.class), Criteria.and(InstanceModel.HOST_ID.eq(hostId),
                InstanceModel.GENERATED_BY.isNull(), InstanceModel.SOFT_DELETE.isTrashed()));
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.HOST_ID.eq(hostId));
            Models.get(DatabaseEngineModel.class).find().where(DatabaseEngineModel.HOST_ID.eq(hostId)).delete();
            HardDeletes.byId(Models.get(HostModel.class), hostId);
        } finally {
            FakeDockerDaemon.restore();
            FakeHostVolumes.uninstall();
            daemon.close();
        }
    }

    /** Removes an app of the shared host with its port claims and game address. */
    private static void removeInstance(Row instance) throws Exception {
        int id = instance.get(InstanceModel.ID);
        PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, id);
        String source = instance.get(InstanceModel.GENERATED_BY);
        if (source == null) {
            GameAddresses.set(id, null);
            InstanceRowCleanup.delete(id);
        } else {
            // An engine instance its database owns: removed inside that owner's scope, as the guard demands.
            OwnedInstances.inScope(source,
                Objects.requireNonNull(Identifier.tryParse(instance.get(InstanceModel.GENERATED_FOR_MODEL))),
                instance.get(InstanceModel.GENERATED_FOR_ID),
                () -> {
                    InstanceRowCleanup.delete(id);
                    return null;
                });
        }
    }

    /**
     * A game server goes online from the chooser: its wizard asks where it runs and its ports, never an address or
     * HTTPS; one run creates it, claims its game port, points its game address here and starts it; its Overview
     * says where players connect.
     */
    @Test
    void aGameServerGoesOnlineOnItsOwnPortWithItsGameAddress() throws Exception {
        AccessContext operator = TenantConduits.operator();
        assertThat(minecraft).as("the standalone Minecraft template is seeded").isNotNull();
        int templateId = minecraft.get(InstanceTemplateModel.ID);

        // 1. The chooser offers the game server as a family of its own, named as the board names it, and Continue
        //    opens THAT template, never the behind-the-proxy backend.
        String chooser = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE).body();
        assertThat(chooser).as("step 1: the chooser offers the standalone game server with its own card line")
            .contains("A Minecraft server players connect to directly, on its own port.");
        assertThat(adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?choice=template:Minecraft%20server").headers()
                .firstValue("location").orElse(""))
            .as("step 1: its card opens the standalone template's wizard")
            .contains("template=" + templateId);
        assertThat(chooserCard(chooser, "Minecraft server")).as("step 1: the starter's card wears its own icon")
            .contains("name=\"gamepad\"");
        assertThat(chooserCard(chooser, "Velocity proxy")).as("step 1: so does the proxy's")
            .contains("name=\"diagram-project\"");

        // 2. The wizard asks where it runs, its options and its Ports: one entry for the game port and the game
        //    address; no address of the proxy and no HTTPS step.
        String wizard = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?template=" + templateId).body();
        assertThat(wizard).as("step 2: where and ports")
            .contains("data-zf-step=\"where\"").contains("data-zf-step=\"ports\"");
        assertThat(wizard).as("step 2: no HTTPS step and no address")
            .doesNotContain("data-zf-step=\"https\"")
            .doesNotContain("name=\"" + PutOnline.HOSTNAME.getName() + "\"");
        int portsStep = wizard.indexOf("data-zf-step=\"ports\"");
        assertThat(wizard.substring(portsStep, wizard.indexOf("name=\"" + PutOnline.PORTS + ".game\"", portsStep)))
            .as("step 2: the Ports group opening its step draws no legend repeating the step's heading")
            .doesNotContain("pl-fieldset-legend");
        assertThat(wizard).as("step 2: the Ports step asks the game port's host port and the game address")
            .contains("name=\"" + PutOnline.PORTS + ".game\"")
            .contains("name=\"" + PutOnline.GAME_ADDRESS.getName() + "\"");
        assertThat(wizard).as("step 2: the game port's help names its container port in words, never a key")
            .contains("The host port for its 25565/tcp. Empty: Hohenheim picks a free one.")
            .doesNotContain("outcome_port_host_help");
        assertThat(wizard).as("step 2: the lead speaks of ports and a game address, never of a certificate")
            .contains("publishes its ports")
            .doesNotContain("Creates the app, its address and its certificate in one go.");

        // 3. Put online with the game port left empty (Hohenheim picks) and a game address in the managed zone. The
        //    run makes the app, claims the port and writes the records: five steps, install skipped. Its first start
        //    is the last step and is refused here: the template is ready on a console line and the hermetic daemon
        //    has no console lane (console_unsupported). The run still ends, saying so, with everything before the
        //    start in place, which is what an operator finds on a host whose daemon refuses the start.
        String gameAddress = "mc." + ORIGIN;
        Map<String, Object> form = serviceForm(PREFIX + "survival", "", gameAddress);
        OperationRun run = RunWaits.ended(RunWaits.runOf(OperationPipeline.invoke(
                OperationRequest.of(PutOnline.PUT_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(operator).subjects(List.of(minecraft)).form(form))),
            operator, "step 3");
        assertThat(run.status()).as("step 3: the run succeeded (%s)", run.outcome())
            .isEqualTo(OperationRunStatus.SUCCEEDED);
        String runPage = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "/run/" + run.id()).body();
        assertThat(runPage).as("step 3: the run page is headed by what it puts online, the name given in Where")
            .contains("Putting " + PREFIX + "survival online");
        assertThat(run.journey().stream().map(step -> step.key()).toList())
            .as("step 3: the run ends the journey the wizard walked: what, where, the template's questions, ports")
            .containsExactly("step_what", "step_where", "step_options", "step_ports", "step_live");
        // The server writes these attributes in no fixed order (three orders seen across runs), so each is read alone.
        assertThat(openTag(runPage, "data-cms-operation-run-journey"))
            .as("step 3: its page draws those four steps done before its own")
            .contains(" leading-steps=\"4\"").contains(" total-steps=\"1\"").contains(" trailing-steps=\"0\"");
        assertThat(List.of(run.skipped(1), run.skipped(2), run.skipped(3)))
            .as("step 3: the template has no install step; its ports and its game address were done")
            .containsExactly(true, false, false);
        assertThat(Objects.requireNonNull(run.outcome()).key()).as("step 3: its start was refused, and it says so")
            .isEqualTo("outcome_not_started");
        assertThat(List.of(2, 3, 4).stream().map(run::stepDetail)
                .map(line -> line == null ? "none" : line.key()).toList())
            .as("step 3: the ports, the game address and the start each leave their line on the run")
            .containsExactly("done_ports", "done_game_address", "done_live_waiting");
        assertThat(String.valueOf(Objects.requireNonNull(run.stepDetail(3)).args().get("address")))
            .as("step 3: the game address step names the address").isEqualTo(gameAddress);
        assertThat(List.of(run.undone(4), run.leftAnyUndone()))
            .as("step 3: the refused start reads as not done, and the run as a success that still owes its start")
            .containsExactly(true, true);
        assertThat(String.valueOf(Objects.requireNonNull(run.stepDetail(2)).args().get("count")))
            .as("step 3: the ports line counts its ports, so one port reads in the singular").isEqualTo("1");

        // 4. Its settings name the host port the ledger claimed for the game port, a held public claim on its host,
        //    and the RCON port its package asks on, published on the host's loopback alone.
        Row app = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(PREFIX + "survival")).first();
        assertThat(app).as("step 4: the game server exists").isNotNull();
        int appId = app.get(InstanceModel.ID);
        List<PublishedPort> published = PublishedPort.of(InstanceModel.settingsOf(app));
        assertThat(published.stream().map(port -> port.name() + (port.loopback() ? " on loopback" : "")).toList())
            .as("step 4: the game port, and the RCON port its host alone reaches")
            .containsExactly("game", "rcon on loopback");
        Integer hostPort = published.getFirst().hostPort();
        assertThat(hostPort).as("step 4: with a concrete host port").isNotNull();
        assertThat(published.getFirst().spec()).as("step 4: in Docker's spelling, on the template's container port")
            .isEqualTo(hostPort + ":25565/tcp");
        assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, appId))
            .as("step 4: the ledger holds that port publicly on its host for it")
            .anySatisfy(claim -> {
                assertThat((Integer) claim.get(PortAllocationModel.PORT)).isEqualTo(hostPort);
                assertThat((String) claim.get(PortAllocationModel.HOST_IP)).isEmpty();
                assertThat((Integer) claim.get(PortAllocationModel.HOST_ID)).isEqualTo(hostId);
                assertThat(PortLedger.isReleasing(claim)).isFalse();
            });

        // 4b. Its data volume is its template's, a Hohenheim folder its put online made on its host; that first use
        //     laid in what the image ships at /data, owner and mode kept, as Docker filled a new named volume.
        String handle = FakeDockerDaemon.handleOf(appId);
        assertThat(InstanceVolumes.declaredPaths(appId)).as("step 4b: the template's volume is a row of its own")
            .containsExactly(Map.entry("data", "/data"));
        assertThat(Files.isDirectory(storage.directoryOf(PREFIX + "host", InstanceVolumes.hostPathFor(appId, "data"))))
            .as("step 4b: its folder was made on its host").isTrue();
        assertThat(List.of(String.valueOf(daemon.filesOf(handle).text("/data/eula.txt")),
                String.valueOf(daemon.filesOf(handle).ownerOf("/data/eula.txt")),
                Integer.toOctalString(daemon.filesOf(handle).modeOf("/data/eula.txt"))))
            .as("step 4b: the image's file, its owner and its mode")
            .containsExactly("eula=false\n", "1000:1000", "644");
        assertThat(daemon.callCount("first-use:/data:" + handle)).as("step 4b: one first use").isEqualTo(1);

        // 5. The game address is stored and generated an SRV record on the game port and an A record at the host's
        //    declared address, both in the managed zone.
        assertThat((String) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.GAME_ADDRESS))
            .as("step 5: the game address is the instance's").isEqualTo(gameAddress);
        Row srv = zoneRecord("_minecraft._tcp.mc", DnsRecordModel.TYPE_SRV);
        assertThat(srv).as("step 5: an SRV record for the game address exists").isNotNull();
        assertThat(DnsRecordModel.portOf(srv)).as("step 5: on the claimed host port").isEqualTo(hostPort);
        assertThat((String) srv.get(DnsRecordModel.VALUE)).as("step 5: aimed at the game address")
            .isEqualTo(gameAddress);
        Row a = zoneRecord("mc", DnsRecordModel.TYPE_A);
        assertThat(a).as("step 5: an A record for the game address exists").isNotNull();
        assertThat((String) a.get(DnsRecordModel.VALUE)).as("step 5: carrying the host's declared address")
            .isEqualTo(HOST_IPV4);

        // 6. The Overview says where players connect: the game address, then the game port at the host's address.
        String overview = adminGet("/admin/instances/" + appId + "/page/overview").body();
        assertThat(overview).as("step 6: a Connect to card names the game address")
            .contains("Connect to").contains("Players connect to " + gameAddress + ", or to a port below.");
        assertThat(overview).as("step 6: its row is the game port at the host's address")
            .contains("data-endpoint-port=\"" + hostPort + "\"")
            .contains(HOST_IPV4 + ":" + hostPort);
        int row = overview.indexOf("data-endpoint-port=\"" + hostPort + "\"");
        assertThat(overview.substring(row, overview.indexOf("</pl-table-row>", row)))
            .as("step 6: and says it is the game port").contains("data-endpoint-purpose").contains(">Game<");
        assertThat(overview.split("data-endpoint-port=", -1).length - 1)
            .as("step 6: the RCON port, its host's alone, is no place players connect").isEqualTo(1);

        // 6b. From its own page the operator reaches where it is named and what limits it: the Connect to card leads to
        //     its Configuration, and the Details card names the owner's quota the game server counts against.
        assertThat(overview).as("step 6b: the card offers changing the game address on the Configuration")
            .contains("Change game address").contains("href=\"/admin/instances/" + appId + "\"");
        assertThat(overview).as("step 6b: the Details card names the owner's quota it is charged to")
            .contains("Owner's quota").contains("/admin/" + HohenheimSlugs.INSTANCE_QUOTAS);
        assertThat(overview).as("step 6b: counting this game server among the owner's apps")
            .containsPattern("[1-9][0-9]* (of [0-9]+ )?apps");

        // 7. Its Configuration shows the game address it was given, as an operator's entry; a container reached as a
        //    website has no such entry.
        assertThat(adminGet("/admin/instances/" + appId).body())
            .as("step 7: the game server's Configuration carries its game address")
            .contains("name=\"" + InstanceModel.GAME_ADDRESS.getName() + "\"").contains("value=\"" + gameAddress + "\"");
        assertThat(adminGet("/admin/instances/" + holderId).body())
            .as("step 7: a container reached as a website has no game address entry")
            .doesNotContain("name=\"" + InstanceModel.GAME_ADDRESS.getName() + "\"");

        // 8. Changing it there moves its records: the old name's SRV and A records go, the new name's appear.
        String moved = "play." + ORIGIN;
        PanelResourceCalls.patch("admin", HohenheimSlugs.INSTANCES, appId,
            Map.of(InstanceModel.GAME_ADDRESS.getName(), "Play." + ORIGIN + "."), operator);
        assertThat((String) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.GAME_ADDRESS))
            .as("step 8: the new game address is stored as a plain name").isEqualTo(moved);
        assertThat(zoneRecord("_minecraft._tcp.mc", DnsRecordModel.TYPE_SRV)).as("step 8: the old SRV is gone").isNull();
        assertThat(zoneRecord("mc", DnsRecordModel.TYPE_A)).as("step 8: the old A record is gone").isNull();
        Row movedSrv = zoneRecord("_minecraft._tcp.play", DnsRecordModel.TYPE_SRV);
        assertThat(movedSrv).as("step 8: the new name has its SRV").isNotNull();
        assertThat(DnsRecordModel.portOf(movedSrv)).as("step 8: on the same game port").isEqualTo(hostPort);
        assertThat(zoneRecord("play", DnsRecordModel.TYPE_A)).as("step 8: and its A record").isNotNull();

        // 9. A name no managed zone covers is refused on the entry, and the stored address stays.
        Throwable uncovered = catchThrowable(() -> PanelResourceCalls.patch("admin", HohenheimSlugs.INSTANCES,
            appId, Map.of(InstanceModel.GAME_ADDRESS.getName(), "mc.unmanaged.test"), operator));
        assertThat(uncovered).as("step 9: an uncovered name is refused").isNotNull();
        assertThat((String) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.GAME_ADDRESS))
            .as("step 9: and the address stays").isEqualTo(moved);

        // 10. Emptying it removes the address and every record it made.
        PanelResourceCalls.patch("admin", HohenheimSlugs.INSTANCES, appId,
            Map.of(InstanceModel.GAME_ADDRESS.getName(), ""), operator);
        assertThat((String) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.GAME_ADDRESS))
            .as("step 10: no game address").isNull();
        assertThat(List.of(String.valueOf(zoneRecord("_minecraft._tcp.play", DnsRecordModel.TYPE_SRV)),
                String.valueOf(zoneRecord("play", DnsRecordModel.TYPE_A))))
            .as("step 10: its records are gone").containsOnly("null");

        // 11. A folder its owner emptied stays empty at its next deploy: a folder's first use is spent once.
        daemon.filesOf(handle).emptied("/data");
        catchThrowable(() -> new InstanceService().deploy(appId));
        assertThat(daemon.filesOf(handle).exists("/data/eula.txt")).as("step 11: nothing laid in again").isFalse();
        assertThat(daemon.callCount("first-use:/data:" + handle)).as("step 11: no second first use").isEqualTo(1);

        // 12. (R10 N1) A server imported onto the same template, made by the create its tool (app_create_from_template)
        //     runs and never deployed: its folder is on its host at once, so its owner's world goes in before the first
        //     deploy, and that deploy finds the world whole, lays nothing of the image under it and records the folder
        //     as filled. Red on e78d9259: the folder was made first at the deploy, so the upload had nowhere to go.
        int importedId = new InstanceTemplates().createFromTemplate(minecraft, PREFIX + "imported", hostId,
            Map.of(InstanceTemplateOperations.MEMORY_RESERVED.getName(), 256),
            operator);
        assertThat(Files.isDirectory(storage.directoryOf(PREFIX + "host",
                InstanceVolumes.hostPathFor(importedId, "data"))))
            .as("step 12: THE ASSERTION, its folder exists before anything of it ran").isTrue();
        String imported = FakeDockerDaemon.handleOf(importedId);
        daemon.filesOf(imported).file("/data/world/level.dat", "his world\n").file("/data/eula.txt", "eula=true\n");
        // 12b. (R12 B3) An image that runs as its own user (the Velocity proxy's: uid 100) writes the folder the host
        //      made as root: its first deploy gives the folder ROOT to that user, whatever it holds, never what is
        //      in it. Red on eb5e8894: a folder holding files kept root's, and the proxy could not write its logs.
        daemon.runsAs(MINECRAFT_IMAGE, "100:101");
        try {
            catchThrowable(() -> new InstanceService().deploy(importedId));
        } finally {
            daemon.runsAs(MINECRAFT_IMAGE, null);
        }
        assertThat(List.of(String.valueOf(daemon.filesOf(imported).text("/data/world/level.dat")),
                String.valueOf(daemon.filesOf(imported).text("/data/eula.txt"))))
            .as("step 12: his files whole, his own EULA kept").containsExactly("his world\n", "eula=true\n");
        assertThat(daemon.callCount("first-use:/data:" + imported)).as("step 12: nothing of the image poured in")
            .isZero();
        assertThat(InstanceVolumes.unfilled(importedId)).as("step 12: the folder is recorded as filled, by him")
            .isEmpty();
        assertThat(List.of(String.valueOf(daemon.filesOf(imported).ownerOf("/data")),
                String.valueOf(daemon.filesOf(imported).ownerOf("/data/world/level.dat"))))
            .as("step 12b: THE ASSERTION, the folder is the image user's, his file keeps its owner")
            .containsExactly("100:101", "0:0");
    }

    /**
     * A container app an earlier Hohenheim made keeps its volumes as Docker named volumes: its deploy, backup,
     * snapshot and move to another host are refused naming the move (volume_move), which carries every file with its
     * owner and mode onto its Hohenheim folders once, whatever their size, with its claimed host ports, lays nothing of
     * its image under them, leaves no named volume and the app running as it ran. A folder made on it later is filled
     * by its next deploy, once; its snapshot is its folders' own snapshots, and a snapshot or backup restored in place
     * runs it again on its claimed port, or, when it cannot start, leaves it as it was. Another such app deleted with
     * its data takes its named volume along. A database server's engine is refused a change and moved by its own code.
     */
    @Test
    void anAppOnNamedVolumesMovesOntoItsFoldersOnce() throws Exception {
        // 1. An app as an earlier Hohenheim made it, RUNNING on a game port it claimed: its volume in its
        //    settings, its named volume on the daemon holding a world, the EULA its image ships deleted by its owner.
        int appId = namedVolumeApp(PREFIX + "kept-world");
        String handle = FakeDockerDaemon.handleOf(appId);
        String named = handle + "-vol-data";
        int gamePort = FreePorts.tcpAndUdp();
        Row keptApp = Models.get(InstanceModel.class).findById(appId);
        Map<String, Object> keptSettings = new LinkedHashMap<>(InstanceModel.settingsOf(keptApp));
        // A chosen host port on loopback still needs its claim, as R9 found ("(tcp, loopback)"); the fake daemon binds
        // loopback only, so a public bind is not what this step asks of it.
        keptSettings.put(PublishedPort.FIELD,
            Map.of("game", PublishedPort.LOOPBACK + ":" + gamePort + ":25565/" + PublishedPort.TCP));
        keptApp.set(InstanceModel.SETTINGS, keptSettings);
        Models.get(InstanceModel.class).save(keptApp);
        daemon.seedRunning(appId, 25565, gamePort);
        running(appId, InstanceModel.STATUS_RUNNING);
        daemon.filesOf(handle).directory("/data", "1000:1000").directory("/data/world", "1000:1000")
            .file("/data/world/level.dat", "seed=42").owned("/data/world/level.dat", "1000:1000", 0600)
            .file("/data/server.properties", "motd=Kept\n").owned("/data/server.properties", "1001:1000", 0640)
            // Past the archive size setting below: a move carries an app's data whatever its size.
            .file("/data/world/region.mca", new byte[2 * 1024 * 1024])
            .owned("/data/world/region.mca", "1000:1000", 0644);
        Integer archiveMb = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Backup.MAX_ARCHIVE_MB);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.MAX_ARCHIVE_MB, 1);
        int otherHost = HostFixtures.admittedDockerHost(PREFIX + "other-host", 8192);
        HostFixtures.giveVolumeQuota(otherHost);
        Row target = Models.get(BackupTargetModel.class).createEmptyRow();
        target.set(BackupTargetModel.NAME, PREFIX + "backups");
        target.set(BackupTargetModel.KIND, "hohenheim:filesystem");
        target.set(BackupTargetModel.SETTINGS, Map.of("path",
            Files.createTempDirectory("game-put-online-backups").toString()));
        Models.get(BackupTargetModel.class).save(target);
        int targetId = target.get(BackupTargetModel.ID);
        try {
            // 2. Until it moved, each lane that would recreate or read its volumes is refused, naming the move.
            Map<String, Throwable> refused = new LinkedHashMap<>();
            refused.put("deploy", catchThrowable(() -> new InstanceService().deploy(appId)));
            refused.put("backup", catchThrowable(() -> new InstanceBackups().backupNow(appId, targetId,
                BackupStorages.forTarget(targetId))));
            refused.put("snapshot", catchThrowable(() -> new InstanceSnapshots().create(appId, null)));
            refused.put("host move", catchThrowable(() -> new InstanceMigrations(new InstanceService(), step -> { },
                (server, bytes) -> { }).migrateTo(appId, otherHost)));
            refused.forEach((lane, thrown) -> {
                assertThat(thrown).as("step 2: its %s is refused", lane).isInstanceOf(Violations.class);
                assertThat(MicrocopyText.say(((Violations) thrown).all().getFirst().message()))
                    .as("step 2: its %s names the app and the move", lane)
                    .contains(PREFIX + "kept-world").contains("volume_move");
            });
            assertThat(daemon.hasVolume(named)).as("step 2: its named volume stays").isTrue();
            String appCode = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(appId));
            assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, appId, TenantConduits.operator())
                    .get(InstanceOperationHandlers.MUST_MOVE))
                .as("step 2: THE ASSERTION (P1), its read says it moves first, its volume and by which call")
                .contains("data").contains("volume_move code=" + appCode);

            // 2b. (R14 U3, U2) Unmoved, it runs on the container that holds its named volumes, never one made anew: a
            //     restart, a crash's automatic restart and a stop then a start each start that container, its files and
            //     its game port as they were. Red on fee07841a: the restart stopped it, then refused to start it.
            int creates = daemon.callCount("create:" + handle);
            new InstanceService().restart(appId, DeployTrigger.MANUAL);
            assertThat(List.of(daemon.isRunning(handle), statusOf(appId), daemon.callCount("create:" + handle)))
                .as("step 2b: THE ASSERTION (U3), restarted on its own container, never made anew")
                .containsExactly(true, InstanceModel.STATUS_RUNNING, creates);
            daemon.killWorkload(handle);
            new InstanceStatusReconciler().reconcile(appId);
            awaitBroughtBack("the crashed unmoved app is started again", handle, appId);
            assertThat(daemon.callCount("create:" + handle))
                .as("step 2b: THE ASSERTION (U2), its crash brought it back on its own container").isEqualTo(creates);
            new InstanceService().stop(appId);
            assertThat(List.of(daemon.isRunning(handle), daemon.exists(handle), statusOf(appId)))
                .as("step 2b: stopped, its container kept").containsExactly(false, true, InstanceModel.STATUS_STOPPED);
            new InstanceService().start(appId, DeployTrigger.MANUAL);
            assertThat(List.of(daemon.isRunning(handle), statusOf(appId), daemon.callCount("create:" + handle),
                    holdsPort(appId, gamePort), String.valueOf(daemon.filesOf(handle).text("/data/world/level.dat")),
                    daemon.hasVolume(named)))
                .as("step 2b: started again on it, its game port, its files and its named volume as they were")
                .containsExactly(true, InstanceModel.STATUS_RUNNING, creates, true, "seed=42", true);

            // 2d. (R16 B1) Its container made by an older build that left the host port to the daemon ("HostPort":""):
            //     a restart, a crash's automatic restart and a stop then a start each make it again on the port it
            //     holds, from the image it runs and over its named volume, never built or pulled, and it runs there
            //     with its files. Red on 28ff0b66: each start bound another port, was stopped and left in error.
            String ranImage = FakeDockerDaemon.digestOf(String.valueOf(daemon.imageOf(handle)));
            Map<String, ThrowingCallable> starts = new LinkedHashMap<>();
            starts.put("restart", () -> new InstanceService().restart(appId, DeployTrigger.MANUAL));
            starts.put("crash restart", () -> {
                daemon.killWorkload(handle);
                new InstanceStatusReconciler().reconcile(appId);
                awaitBroughtBack("the crashed app is made again on its port", handle, appId);
            });
            starts.put("stop then start", () -> {
                new InstanceService().stop(appId);
                new InstanceService().start(appId, DeployTrigger.MANUAL);
            });
            for (Map.Entry<String, ThrowingCallable> start : starts.entrySet()) {
                daemon.leaveHostPortToDaemon(handle);
                int made = daemon.callCount("create:" + handle);
                assertThat(catchThrowable(start.getValue())).as("step 2d: its %s", start.getKey()).isNull();
                assertThat(List.of(daemon.isRunning(handle), statusOf(appId), daemon.hostPortOf(handle),
                        holdsPort(appId, gamePort), daemon.callCount("create:" + handle) - made,
                        String.valueOf(daemon.imageOf(handle)),
                        String.valueOf(daemon.filesOf(handle).text("/data/world/level.dat")), daemon.hasVolume(named)))
                    .as("step 2d: THE ASSERTION, its %s runs it on its claimed port, made once from the image it ran",
                        start.getKey())
                    .containsExactly(true, InstanceModel.STATUS_RUNNING, gamePort, true, 1, ranImage, "seed=42", true);
            }
            // 2f. (R17 item 5) A start that makes its container again says so to its caller, a restart and a stop then
            //     a start alike: the told line every surface's answer carries.
            String madeAgain = MicrocopyText.say(HohenheimMicrocopy.INSTANCE.of("container_made_again"));
            daemon.leaveHostPortToDaemon(handle);
            List<Microcopy> restartTold = OperationTold.around(() -> {
                new InstanceService().restart(appId, DeployTrigger.MANUAL);
                return null;
            }).told();
            daemon.leaveHostPortToDaemon(handle);
            new InstanceService().stop(appId);
            List<Microcopy> startTold = OperationTold.around(
                () -> new InstanceService().start(appId, DeployTrigger.MANUAL)).told();
            assertThat(List.of(restartTold.stream().map(MicrocopyText::say).toList(),
                    startTold.stream().map(MicrocopyText::say).toList()))
                .as("step 2f: THE ASSERTION, each says its container was made again from the image it ran")
                .containsExactly(List.of(madeAgain), List.of(madeAgain));
            assertThat(madeAgain).as("step 2f: in those words")
                .isEqualTo("Its container was made again from the image it ran, on the host ports it holds.");
            // 2e. (R16 B1) Its image gone, its crash's automatic restart cannot make it again: it is left in error, its
            //     record and the inbox saying why in words, never "does not recognise the reason". Started once the
            //     image can be had again (the daemon refused it once), it runs on its port again. An administrator is
            //     who the inbox reaches.
            UUID admin = ApiSupport.user(PREFIX + "admin-" + UUID.randomUUID() + "@hohenheim.local", "Upgrade Admin");
            GrantService.createDirectGrant(GrantSubjectType.USER, admin, HohenheimSources.ADMIN_ACCESS.value(), true);
            Throwable imageGone = catchThrowable(() -> new DockerClient(daemon).ensureImage(ranImage, null));
            assertThat(imageGone).as("step 2e: the real client's refusal of an image id the daemon lacks")
                .isInstanceOf(DockerClient.ImageUnavailableException.class);
            daemon.leaveHostPortToDaemon(handle);
            daemon.failNextCreate((Exception) imageGone);
            // Its third crash inside a minute here, which is no crash loop: the flap window is narrowed for it until
            // its restart was decided, which the crash's own turn does on a background thread after reconcile returns.
            InstanceConsoles.overrideTimingsForTest(null, 1L);
            Row inboxGone;
            try {
                daemon.killWorkload(handle);
                new InstanceStatusReconciler().reconcile(appId);
                inboxGone = Poll.value("the inbox item of the app that could not be made again",
                    Duration.ofSeconds(15), () -> Models.get(NotificationInboxModel.class).find().noCache()
                        .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.DEPLOY_FAILED.token() + ":"
                            + Alerts.about(InstanceModel.MODEL_ID, appId))).first());
            } finally {
                InstanceConsoles.overrideTimingsForTest(null, null);
            }
            Row inError = Models.get(InstanceModel.class).findById(appId);
            assertThat(List.of(statusOf(appId), daemon.isRunning(handle), daemon.hasVolume(named),
                    String.valueOf((Object) inError.get(InstanceModel.STOPPAGE_DETAIL)),
                    inboxGone.get(NotificationInboxModel.TITLE) + " " + inboxGone.get(NotificationInboxModel.BODY)))
                .as("step 2e: THE ASSERTION, down in error with its named volume, record and inbox saying why")
                .satisfiesExactly(
                    status -> assertThat(status).isEqualTo(InstanceModel.STATUS_ERROR),
                    running -> assertThat(running).isEqualTo(false),
                    volume -> assertThat(volume).isEqualTo(true),
                    detail -> assertThat(String.valueOf(detail)).contains("could not be found or pulled")
                        .doesNotContain("does not recognise"),
                    inbox -> assertThat(String.valueOf(inbox)).contains(PREFIX + "kept-world")
                        .containsAnyOf("deploy_failed_image", "could not be found or pulled")
                        .doesNotContain("deploy_failed_unknown").doesNotContain("does not recognise"));
            new InstanceService().start(appId, DeployTrigger.MANUAL);
            assertThat(List.of(daemon.isRunning(handle), statusOf(appId), daemon.hostPortOf(handle)))
                .as("step 2e: started with its image back, on its port again")
                .containsExactly(true, InstanceModel.STATUS_RUNNING, gamePort);

            // 2g. A shared folder given to it while unmoved arrives at its next restart: its health waits for it, and
            //     the restart makes its container again from the image it ran, the folder bound and its group added,
            //     saying so; then nothing waits. A restart with nothing changed starts it as it is. Taken away while it
            //     runs, its next restart makes it again without the folder and the use goes. Red on a7f44daa8: started
            //     as it was, it never got the folder and its health kept asking.
            Row films = Models.get(SharedFolderModel.class).createEmptyRow();
            films.set(SharedFolderModel.SERVER_ID, hostId);
            films.set(SharedFolderModel.NAME, "kept-world-films");
            Models.get(SharedFolderModel.class).save(films);
            int filmsId = films.get(SharedFolderModel.ID);
            String filmsPath = SharedFolders.hostPathOf(films);
            String filmsGroup = String.valueOf((Object) films.get(SharedFolderModel.GROUP_ID));
            Row filmsUse = Models.get(SharedFolderUseModel.class).createEmptyRow();
            filmsUse.set(SharedFolderUseModel.FOLDER_ID, filmsId);
            filmsUse.set(SharedFolderUseModel.INSTANCE_ID, appId);
            filmsUse.set(SharedFolderUseModel.CONTAINER_PATH, "/films");
            filmsUse.set(SharedFolderUseModel.WRITES, true);
            Models.get(SharedFolderUseModel.class).save(filmsUse);
            try {
                assertThat(SharedFolders.waitingAmong(Map.of(appId, Models.get(InstanceModel.class).findById(appId))))
                    .as("step 2g: its health waits for the restart").containsEntry(appId, List.of("kept-world-films"));
                int beforeFolder = daemon.callCount("create:" + handle);
                List<String> folderTold = OperationTold.around(() -> {
                    new InstanceService().restart(appId, DeployTrigger.MANUAL);
                    return null;
                }).told().stream().map(MicrocopyText::say).toList();
                assertThat(List.of(daemon.callCount("create:" + handle) - beforeFolder, daemon.isRunning(handle),
                        daemon.bindsOf(handle).get(filmsPath), daemon.groupsOf(handle), daemon.hostPortOf(handle),
                        String.valueOf(daemon.filesOf(handle).text("/data/world/level.dat")), daemon.hasVolume(named),
                        folderTold))
                    .as("step 2g: THE ASSERTION, made again once with the folder in its group, on its port and files")
                    .containsExactly(1, true, "/films", Set.of(filmsGroup), gamePort, "seed=42", true,
                        List.of(MicrocopyText.say(HohenheimMicrocopy.INSTANCE.of("container_made_again_folders"))));
                assertThat(SharedFolders.waitingAmong(Map.of(appId, Models.get(InstanceModel.class).findById(appId))))
                    .as("step 2g: nothing waits any more").isEmpty();
                int asItIs = daemon.callCount("create:" + handle);
                new InstanceService().restart(appId, DeployTrigger.MANUAL);
                assertThat(List.of(daemon.callCount("create:" + handle) - asItIs, daemon.isRunning(handle)))
                    .as("step 2g: nothing changed, started as it is").containsExactly(0, true);
                assertThat(SharedFolders.takeAway(Models.get(SharedFolderUseModel.class).findPair(filmsId, appId)))
                    .as("step 2g: taken away while it runs, it keeps it").isTrue();
                new InstanceService().restart(appId, DeployTrigger.MANUAL);
                assertThat(List.of(daemon.callCount("create:" + handle) - asItIs, daemon.bindsOf(handle)
                        .containsKey(filmsPath), daemon.groupsOf(handle),
                        Models.get(SharedFolderUseModel.class).findPair(filmsId, appId) == null))
                    .as("step 2g: THE ASSERTION, made again without it, and its use went")
                    .containsExactly(1, false, Set.of(), true);
            } finally {
                HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.FOLDER_ID.eq(filmsId));
                Models.get(SharedFolderModel.class).delete(Models.get(SharedFolderModel.class).findById(filmsId));
            }

            // 2c. (R14 U2, U1) An unmoved app whose container is gone could only start made anew: a start is refused
            //     in words naming the move before anything is touched, its automatic restart the same, which its
            //     record then says as the cause it is down and the inbox carries. Moved in that error, it keeps the
            //     error and its cause, never left capturing, and its folder is Hohenheim's alone as the template it was
            //     made from declares it. Red on fee07841a: a move of an app in error failed.
            int gone = namedVolumeApp(PREFIX + "kept-gone");
            Row goneTemplate = Models.get(InstanceTemplateModel.class).createEmptyRow();
            goneTemplate.set(InstanceTemplateModel.NAME, PREFIX + "kept-gone-template");
            goneTemplate.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
            goneTemplate.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "itzg/minecraft-server")));
            Models.get(InstanceTemplateModel.class).save(goneTemplate);
            InstanceTemplates.declareVolume(goneTemplate.get(InstanceTemplateModel.ID),
                new InstanceTemplates.VolumeDeclaration("data", "/data", null, false, false, true));
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(gone))
                .assign(InstanceModel.TEMPLATE_ID, goneTemplate.get(InstanceTemplateModel.ID)).updateAll();
            String goneHandle = daemon.seedRunning(gone);
            running(gone, InstanceModel.STATUS_RUNNING);
            daemon.filesOf(goneHandle).directory("/data", "1000:1000").file("/data/kept.txt", "kept\n");
            daemon.removeOutside(goneHandle);
            Throwable notStarted = catchThrowable(() -> new InstanceService().restart(gone, DeployTrigger.MANUAL));
            assertThat(notStarted instanceof Violations words ? MicrocopyText.say(words.all().getFirst().message())
                    : String.valueOf(notStarted))
                .as("step 2c: THE ASSERTION (U2), refused in words naming the move")
                .contains(PREFIX + "kept-gone").contains("container is gone").contains("volume_move");
            assertThat(daemon.callsFor(goneHandle)).as("step 2c: nothing was stopped or made for it")
                .noneMatch(call -> call.startsWith("stop:") || call.startsWith("create:"));
            new InstanceStatusReconciler().reconcile(gone);
            Poll.until("the refused restart of the gone app is recorded", Duration.ofSeconds(15),
                () -> InstanceModel.STATUS_ERROR.equals(statusOf(gone)));
            Row down = Models.get(InstanceModel.class).findById(gone);
            String cause = down.get(InstanceModel.STOPPAGE_CAUSE);
            assertThat(List.of(String.valueOf(cause), String.valueOf((Object) down.get(InstanceModel.STOPPAGE_DETAIL))))
                .as("step 2c: THE ASSERTION (U2), its record says why it is down")
                .satisfiesExactly(
                    stored -> assertThat(stored).isEqualTo(HohenheimActivityAction.WORKLOAD_RESTART_REFUSED.id()
                        .getPath()),
                    detail -> assertThat(detail).contains("its container is gone"));
            Row inboxItem = Poll.value("the inbox item of the refused restart", Duration.ofSeconds(15),
                () -> Models.get(NotificationInboxModel.class).find().noCache()
                    .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.DEPLOY_FAILED.token() + ":"
                        + Alerts.about(InstanceModel.MODEL_ID, gone))).first());
            assertThat(String.valueOf((Object) inboxItem.get(NotificationInboxModel.TITLE))
                    + " " + inboxItem.get(NotificationInboxModel.BODY))
                .as("step 2c: THE ASSERTION (U2), the inbox says it is down and what to do")
                .contains(PREFIX + "kept-gone").contains("volume_move");
            Object goneMoved = OperationPipeline.invoke(OperationRequest.of(InstanceOperations.MOVE_VOLUMES,
                    CmsPlacementSurface.ADMIN_ACTION)
                .caller(TestAccessContexts.allAllowed())
                .subjects(List.of(Models.get(InstanceModel.class).findById(gone)))).value();
            assertThat(((InstanceOperations.VolumesMoved) goneMoved).volumes())
                .as("step 2c: THE ASSERTION (U1), an app in error moves").containsExactly("data");
            Row moved2 = Models.get(InstanceModel.class).findById(gone);
            assertThat(List.of(statusOf(gone), String.valueOf((Object) moved2.get(InstanceModel.STOPPAGE_CAUSE)),
                    daemon.exists(goneHandle), daemon.isRunning(goneHandle), daemon.hasVolume(goneHandle + "-vol-data"),
                    String.valueOf(daemon.filesOf(goneHandle).text("/data/kept.txt")),
                    InstanceVolumes.declaredFor(gone).stream()
                        .map(folder -> Boolean.TRUE.equals(folder.get(InstanceVolumeModel.MANAGED))).toList()))
                .as("step 2c: THE ASSERTION (U1), in error as it was with its cause, its container made and not"
                    + " started, its files on its folder, which is Hohenheim's alone")
                .containsExactly(InstanceModel.STATUS_ERROR, String.valueOf(cause), true, false, false, "kept\n",
                    List.of(true));

            // 3. The move, as its row action and volume_move run it: its one volume carried, every entry checked,
            //    though its world is larger than the archive size setting allows a backup's archive.
            Object result = OperationPipeline.invoke(OperationRequest.of(InstanceOperations.MOVE_VOLUMES,
                    CmsPlacementSurface.ADMIN_ACTION)
                .caller(TestAccessContexts.allAllowed())
                .subjects(List.of(Models.get(InstanceModel.class).findById(appId)))).value();
            InstanceOperations.VolumesMoved moved = (InstanceOperations.VolumesMoved) result;
            assertThat(List.of(String.valueOf(moved.volumes()), moved.entries(), moved.bytes()))
                .as("step 3: THE ASSERTION (N2), the volume, its five entries and the bytes its three files hold")
                .containsExactly("[data]", 5L, 17L + 2 * 1024 * 1024);

            // 3b. THE ASSERTION (N1): the app runs again as it ran, on its folders, publishing its claimed game port.
            assertThat(List.of(daemon.isRunning(handle),
                    String.valueOf((Object) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.STATUS)),
                    PortLedger.claimsOf(InstanceModel.MODEL_ID, appId).stream()
                        .anyMatch(claim -> Objects.equals(claim.get(PortAllocationModel.PORT), gamePort))))
                .as("step 3b: running, its status says so, its game port still its own")
                .containsExactly(true, InstanceModel.STATUS_RUNNING, true);

            // 4. THE ASSERTION: the same files, owners and modes in its folder; nothing of the image laid under them;
            //    no named volume; its volume a row of its own and its settings without the key.
            FakeContainerFiles files = daemon.filesOf(handle);
            assertThat(List.of(String.valueOf(files.text("/data/world/level.dat")),
                    String.valueOf(files.ownerOf("/data/world/level.dat")),
                    Integer.toOctalString(files.modeOf("/data/world/level.dat")),
                    String.valueOf(files.ownerOf("/data/server.properties")),
                    Integer.toOctalString(files.modeOf("/data/server.properties")),
                    String.valueOf(files.ownerOf("/data"))))
                .as("step 4: every file as it was, the folder's own owner too")
                .containsExactly("seed=42", "1000:1000", "600", "1001:1000", "640", "1000:1000");
            assertThat(files.exists("/data/eula.txt")).as("step 4: the file its owner deleted does not come back")
                .isFalse();
            assertThat(daemon.callCount("first-use:/data:" + handle)).as("step 4: a move is no first use")
                .isZero();
            assertThat(daemon.hasVolume(named)).as("step 4: no named volume is left").isFalse();
            assertThat(InstanceVolumes.declaredPaths(appId)).as("step 4: its volume is a row of its own")
                .containsExactly(Map.entry("data", "/data"));
            assertThat(Files.isDirectory(storage.directoryOf(PREFIX + "host",
                    InstanceVolumes.hostPathFor(appId, "data"))))
                .as("step 4: its folder is on its host").isTrue();
            assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(appId)))
                .as("step 4: its settings keep no named volume").doesNotContainKey(NamedVolumeSettings.KEY);
            assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, appId, TenantConduits.operator()))
                .as("step 4: moved, its read no longer says it moves")
                .doesNotContainKey(InstanceOperationHandlers.MUST_MOVE);

            // 5. Moved once: a second move is refused in words, and its deploy is no longer refused for its volumes,
            //    its folder kept as the move left it.
            Throwable again = catchThrowable(() -> new ContainerVolumeMoves().move(appId));
            assertThat(((Violations) again).all().getFirst().message().key())
                .as("step 5: nothing left to move").isEqualTo("container_volumes_nothing_to_move");
            Throwable deployed = catchThrowable(() -> new InstanceService().deploy(appId));
            assertThat(deployed == null ? "deployed" : String.valueOf(deployed.getMessage()))
                .as("step 5: its deploy is not refused for its volumes").doesNotContain("volume_move");
            assertThat(files.exists("/data/eula.txt")).as("step 5: and lays nothing in").isFalse();

            // 5b. (N3) A folder volume_set made on the moved app before any deploy mounts it: that deploy gives it what
            //     the image ships at its path, with the image's own owner, once; emptied on purpose, it stays empty.
            daemon.ships(MINECRAFT_IMAGE, "/config/paper.yml", "paper=1\n", "1000:1000", 0640);
            InstanceVolumes.declareOnHost(appId, "config", "/config", null, false, null);
            assertThat(daemon.callCount("first-use:/config:" + handle)).as("step 5b: made, not filled yet").isZero();
            new InstanceService().deploy(appId);
            assertThat(daemon.callCount("first-use:/config:" + handle))
                .as("step 5b: THE ASSERTION (N3), its first deploy filled it").isEqualTo(1);
            assertThat(List.of(String.valueOf(files.text("/config/paper.yml")),
                    String.valueOf(files.ownerOf("/config/paper.yml"))))
                .as("step 5b: with the image's file and owner").containsExactly("paper=1\n", "1000:1000");
            files.emptied("/config");
            new InstanceService().deploy(appId);
            assertThat(daemon.callCount("first-use:/config:" + handle)).as("step 5b: no second fill").isEqualTo(1);
            assertThat(files.exists("/config/paper.yml")).as("step 5b: emptied on purpose, it stays empty").isFalse();
            // (P4) Its read lists each folder by its code: where it is mounted and that it has no size limit; the
            //      folder's own read says whose it is, and the same.
            Map<String, String> appRead = McpCalls.readLines(InstanceModel.MODEL_ID, appId,
                TenantConduits.operator());
            Row configRow = volumeNamed(appId, "config");
            String configCode = RecordCodes.codeUnjudged(InstanceVolumeModel.MODEL_ID,
                String.valueOf((Object) configRow.get(InstanceVolumeModel.ID)));
            assertThat(List.of(String.valueOf(appRead.get("volume data")),
                    String.valueOf(appRead.get("volume config"))))
                .as("step 5b: THE ASSERTION (P4), each folder in its app's read")
                .allSatisfy(line -> assertThat(line).startsWith("VO").contains("no limit"))
                .anySatisfy(line -> assertThat(line).startsWith(configCode + ",").contains("/config"));
            Map<String, String> folderRead = McpCalls.readLines(InstanceVolumeModel.MODEL_ID,
                configRow.get(InstanceVolumeModel.ID), TenantConduits.operator());
            assertThat(String.valueOf(folderRead.get("app")))
                .as("step 5b: THE ASSERTION (P4), the folder's read: its app")
                .contains(appCode).contains(PREFIX + "kept-world");
            assertThat(String.valueOf(folderRead.get("folder"))).as("step 5b: its mount and that it has no size limit")
                .contains("/config").contains("no limit");

            // 5b2. A first fill that fails halfway and cannot empty its folder again: the fill is recorded as begun
            //      before its first byte, so the folder is never counted as filled; the next deploy empties it and
            //      fills it again, whole.
            daemon.ships(MINECRAFT_IMAGE, "/cache/a.txt", "a\n", "1000:1000", 0640);
            daemon.ships(MINECRAFT_IMAGE, "/cache/b.txt", "b\n", "1000:1000", 0640);
            InstanceVolumes.declareOnHost(appId, "cache", "/cache", null, false, null);
            daemon.failNextFillHalfway();
            assertThat(catchThrowable(() -> new InstanceService().deploy(appId)))
                .as("step 5b2: the deploy whose fill failed fails").isNotNull();
            assertThat(List.of(files.exists("/cache/a.txt"), files.exists("/cache/b.txt")))
                .as("step 5b2: its folder half filled").containsExactly(true, false);
            Row halfFilled = volumeNamed(appId, "cache");
            assertThat(List.of(halfFilled.get(InstanceVolumeModel.FILL_BEGAN_AT) != null,
                    halfFilled.get(InstanceVolumeModel.FILLED_AT) != null))
                .as("step 5b2: THE ASSERTION, its fill recorded as begun, never as filled").containsExactly(true, false);
            new InstanceService().deploy(appId);
            assertThat(daemon.callCount("first-use:/cache:" + handle))
                .as("step 5b2: the next deploy fills it again").isEqualTo(2);
            assertThat(List.of(String.valueOf(files.text("/cache/a.txt")), String.valueOf(files.text("/cache/b.txt"))))
                .as("step 5b2: THE ASSERTION, whole").containsExactly("a\n", "b\n");
            Row refilled = volumeNamed(appId, "cache");
            assertThat(List.of(refilled.get(InstanceVolumeModel.FILL_BEGAN_AT) != null,
                    refilled.get(InstanceVolumeModel.FILLED_AT) != null))
                .as("step 5b2: filled, its fill no longer under way").containsExactly(false, true);
            assertThat(daemon.isRunning(handle)).as("step 5b2: running again").isTrue();
            InstanceVolumes.destroyOne(appId, "cache", PREFIX + "host");

            // 5b3. Files its owner put in a folder before its first deploy are its own: that deploy lays nothing of
            //      the image in and counts the folder as filled, so emptied on purpose later, it stays empty.
            daemon.ships(MINECRAFT_IMAGE, "/mods/image.jar", "image\n", "1000:1000", 0640);
            InstanceVolumes.declareOnHost(appId, "mods", "/mods", null, false, null);
            files.file("/mods/own.jar", "mine\n");
            new InstanceService().deploy(appId);
            assertThat(List.of(String.valueOf(files.text("/mods/own.jar")), files.exists("/mods/image.jar")))
                .as("step 5b3: its owner's file kept, nothing of the image laid in").containsExactly("mine\n", false);
            assertThat((Object) volumeNamed(appId, "mods").get(InstanceVolumeModel.FILLED_AT))
                .as("step 5b3: THE ASSERTION, counted as filled").isNotNull();
            files.emptied("/mods");
            new InstanceService().deploy(appId);
            assertThat(List.of(daemon.callCount("first-use:/mods:" + handle), files.exists("/mods/image.jar") ? 1 : 0))
                .as("step 5b3: THE ASSERTION, emptied on purpose, it stays empty").containsExactly(0, 0);
            InstanceVolumes.destroyOne(appId, "mods", PREFIX + "host");

            // 5c. (P7) A snapshot of its folders is the volume storage's own snapshot of each, no copy of their files.
            String dataPath = InstanceVolumes.hostPathFor(appId, "data");
            Path marker = storage.directoryOf(PREFIX + "host", dataPath).resolve("marker.txt");
            Files.writeString(marker, "before");
            FakeHostVolumes.SEEN.clear();
            int snapshotId = new InstanceSnapshots().create(appId, null);
            assertThat(FakeHostVolumes.SEEN).as("step 5c: THE ASSERTION (P7), snapshotted and never archived")
                .contains("snapshot " + dataPath).noneMatch(seen -> seen.startsWith("archive"));
            Row snapshotRow = Models.get(InstanceSnapshotModel.class).findById(snapshotId);
            String keptSnapshot = String.valueOf(RawValues.map(RawValues.map((Object) snapshotRow
                .get(InstanceSnapshotModel.VOLUMES)).get("data")).get("snapshot"));

            // 5d. (N1) Restored in place while it runs on its claimed game port: its folder as the snapshot holds it,
            //     and it runs again on that port, its status saying so.
            Files.writeString(marker, "after");
            new InstanceSnapshots().restore(snapshotId);
            assertThat(List.of(Files.readString(marker), daemon.isRunning(handle), statusOf(appId),
                    holdsPort(appId, gamePort)))
                .as("step 5d: THE ASSERTION (N1), restored from its snapshot, running on its claimed port")
                .containsExactly("before", true, InstanceModel.STATUS_RUNNING, true);

            // 5e. (N1) A restore whose app cannot start on what it was given: answered in a sentence, its data as before
            //     the restore began, running again.
            Files.writeString(marker, "kept");
            daemon.failNextCreate(new IOException("the daemon refuses this create"));
            Throwable undone = catchThrowable(() -> new InstanceSnapshots().restore(snapshotId));
            assertThat(undone instanceof Violations words ? words.all().getFirst().message().key() : String.valueOf(undone))
                .as("step 5e: the failure is a sentence").isEqualTo("instance_restore_undone");
            assertThat(List.of(Files.readString(marker), daemon.isRunning(handle), statusOf(appId),
                    holdsPort(appId, gamePort)))
                .as("step 5e: THE ASSERTION (N1), its data as it was, running again on its port")
                .containsExactly("kept", true, InstanceModel.STATUS_RUNNING, true);

            // 5f. (N1) A backup restored in place on the same claimed port: its folder as backed up, running again.
            Row withTarget = Models.get(InstanceModel.class).findById(appId);
            withTarget.set(InstanceModel.BACKUP_TARGET_ID, targetId);
            Models.get(InstanceModel.class).save(withTarget);
            int backupId = new InstanceBackups().backupNow(appId, targetId, BackupStorages.forTarget(targetId));
            Files.writeString(marker, "later");
            new InstanceBackups().restoreInPlace(backupId, () -> { });
            assertThat(List.of(Files.readString(marker), daemon.isRunning(handle), statusOf(appId),
                    holdsPort(appId, gamePort)))
                .as("step 5f: THE ASSERTION (N1), restored from its backup, running on its claimed port")
                .containsExactly("kept", true, InstanceModel.STATUS_RUNNING, true);

            // 5f2. On a server whose volume storage is ZFS, the snapshot and the backup put back in place are refused
            //      in words before anything changes (no fresh backup taken), its data, its kept snapshot and its run as
            //      they were: ZFS's rollback would take its later snapshots and the way back with it.
            Files.writeString(marker, "on zfs");
            var backupsBefore = Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.INSTANCE_ID.eq(appId)).count();
            VolumeBackends.store(Models.get(HostModel.class).findById(hostId),
                new VolumeBackends.Detection(HostFixtures.zfs(), "/fixture/volumes", "fixture: zfs"));
            try {
                List<String> zfsRefusals = new ArrayList<>();
                for (ThrowingCallable restore : List.<ThrowingCallable>of(
                        () -> new InstanceSnapshots().restore(snapshotId),
                        () -> new InstanceBackups().restoreInPlace(backupId, () -> { }))) {
                    Throwable refusedOnZfs = catchThrowable(restore);
                    zfsRefusals.add(refusedOnZfs instanceof Violations words
                        ? words.all().getFirst().message().key() : String.valueOf(refusedOnZfs));
                }
                assertThat(zfsRefusals).as("step 5f2: THE ASSERTION, both refused in words on ZFS")
                    .containsExactly("volume_restore_in_place_unsound", "volume_restore_in_place_unsound");
            } finally {
                HostFixtures.giveVolumeQuota(hostId);
            }
            assertThat(List.of(Files.readString(marker), daemon.isRunning(handle),
                    Files.exists(storage.directoryOf(PREFIX + "host", keptSnapshot)),
                    Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(appId))
                        .count()))
                .as("step 5f2: nothing changed: its data, its run, its kept snapshot, no fresh backup")
                .containsExactly("on zfs", true, true, backupsBefore);

            // 5g. (P7) Deleting the snapshot removes its folder's snapshot and leaves no empty folder behind.
            Path payload = Path.of(String.valueOf((Object) snapshotRow.get(InstanceSnapshotModel.DIRECTORY)));
            new InstanceSnapshots().delete(snapshotId);
            assertThat(List.of(Files.exists(storage.directoryOf(PREFIX + "host", keptSnapshot)),
                    Files.exists(payload.getParent())))
                .as("step 5g: its kept snapshot and its folder of the snapshot root are gone")
                .containsExactly(false, false);

            // 5h. (S1, FO142) Its server keeps folders on a second storage area, an XFS mount with project quota named
            //     Fast: the server's read lists both areas by name with their kind, what each offers and their room;
            //     the first one under its planted default name until an operator renames it.
            Row gameHost = Models.get(HostModel.class).findById(hostId);
            int fastArea = HostFixtures.plantArea(hostId, "Fast", FAST_AREA, HostFixtures.xfs());
            try {
                Map<String, String> serverRead = McpCalls.readLines(HostModel.MODEL_ID, hostId,
                    TenantConduits.operator());
                assertThat(List.of(String.valueOf(serverRead.get(StorageAreas.READ_LINE + VolumeBackends.volumeRoot())),
                        String.valueOf(serverRead.get(StorageAreas.READ_LINE + FAST_AREA))))
                    .as("step 5h: THE ASSERTION, both areas in the server's read, by name")
                    .satisfiesExactly(
                        first -> assertThat(first).startsWith("Standard, the first area")
                            .contains("instant snapshots"),
                        fast -> assertThat(fast).startsWith("Fast:").contains("XFS project quota")
                            .contains("fast synchronous writes").contains("free of"));
                // A name another area has (as its reader reads it), and an area that would lie in another, are
                // refused in words before the server is asked anything; the first area takes a name of its own.
                Throwable taken = catchThrowable(() -> areaOperation(HostParts.REGISTER_AREA, gameHost,
                    Map.of("root", FAST_AREA + "/other", "name", "fast")));
                Throwable nested = catchThrowable(() -> areaOperation(HostParts.REGISTER_AREA, gameHost,
                    Map.of("root", FAST_AREA + "/inner", "name", "Inner")));
                String renamed = MicrocopyText.say((Microcopy) areaOperation(HostParts.RENAME_AREA, gameHost,
                    Map.of("area", "standard", "name", "Snapshot")));
                assertThat(List.of(((Violations) taken).all().getFirst().message().key(),
                        ((Violations) nested).all().getFirst().message().key(), renamed,
                        String.valueOf(McpCalls.readLines(HostModel.MODEL_ID, hostId, TenantConduits.operator())
                            .get(StorageAreas.READ_LINE + VolumeBackends.volumeRoot()))))
                    .as("step 5h: a taken name and an area inside an area refused; the first area renamed")
                    .satisfiesExactly(
                        key -> assertThat(key).isEqualTo("storage_area_name_taken"),
                        key -> assertThat(key).isEqualTo("storage_area_overlaps"),
                        said -> assertThat(said).contains("the Snapshot area (" + VolumeBackends.volumeRoot() + ")"),
                        line -> assertThat(line).startsWith("Snapshot, the first area"));

                // 5i. Its world folder is on the first area; a move whose target lacks the room is refused in words
                //     before anything stops, and one onto the area it is on already too.
                Row dataRow = volumeNamed(appId, "data");
                assertThat(StorageAreas.ofVolume(dataRow, gameHost).first()).as("step 5i: on the first area").isTrue();
                FakeHostVolumes.availableBytes = 1;
                Throwable noRoom = catchThrowable(() -> moveFolder(dataRow, FAST_AREA));
                FakeHostVolumes.availableBytes = Long.MAX_VALUE / 4;
                Throwable same = catchThrowable(() -> moveFolder(dataRow, "Snapshot"));
                assertThat(List.of(((Violations) noRoom).all().getFirst().message().key(),
                        MicrocopyText.say(((Violations) noRoom).all().getFirst().message()),
                        ((Violations) same).all().getFirst().message().key(), daemon.isRunning(handle)))
                    .as("step 5i: refused in words naming the area, nothing stopped")
                    .satisfiesExactly(
                        key -> assertThat(key).isEqualTo("volume_area_room"),
                        said -> assertThat(String.valueOf(said)).contains("the Fast area (" + FAST_AREA + ")"),
                        key -> assertThat(key).isEqualTo("volume_area_same"),
                        running -> assertThat(running).isEqualTo(true));

                // 5i-b. A move that fails after it made the folder on the target (the target's copy cannot be read
                //       back) removes that folder again and hands the app back running on the old one, so the retry
                //       below is never refused for a folder already there.
                String fastPath = FAST_AREA + "/" + appId + "/data";
                FakeHostVolumes.DURING_SNAPSHOT.set(() -> FakeHostVolumes.DURING_SNAPSHOT.set(() -> {
                    throw new IllegalStateException("the target's copy could not be read");
                }));
                Throwable failed = catchThrowable(() -> moveFolder(dataRow, "Fast"));
                assertThat(List.of(((Violations) failed).all().getFirst().message().key(),
                        Files.exists(storage.directoryOf(PREFIX + "host", fastPath)),
                        String.valueOf((Object) volumeNamed(appId, "data").get(InstanceVolumeModel.HOST_PATH)),
                        daemon.isRunning(handle),
                        RecordedChanges.withFact(Models.get(InstanceModel.class), appId,
                            HohenheimActivityAction.VOLUME_MOVE_FAILED).size(),
                        heldCopies(storage, dataPath), heldCopies(storage, fastPath)))
                    .as("step 5i-b: THE ASSERTION, refused, the target folder it made gone, the folder where it was,"
                        + " running, its history saying the move did not happen (R18 D2), no copy it held left")
                    .containsExactly("volume_area_move_failed", false, dataPath, true, 1, List.of(), List.of());
                // 5i-b2. (R18B P4) A step refused in its own words inside the window (a copy ended from outside, its
                //        command saying nothing): the answer is still the move's own whole sentence, the folder where
                //        it was, its history saying the move did not happen.
                FakeHostVolumes.DURING_SNAPSHOT.set(() -> FakeHostVolumes.DURING_SNAPSHOT.set(() -> {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_restore_failed")
                        .withArg("path", fastPath).withArg("backend", "Btrfs")
                        .withArg("reason", HohenheimMicrocopy.VIOLATIONS.of("volume_command_ended_silently")));
                }));
                Throwable cut = catchThrowable(() -> moveFolder(dataRow, "Fast"));
                assertThat(List.of(((Violations) cut).all().getFirst().message().key(),
                        String.valueOf((Object) volumeNamed(appId, "data").get(InstanceVolumeModel.HOST_PATH)),
                        RecordedChanges.withFact(Models.get(InstanceModel.class), appId,
                            HohenheimActivityAction.VOLUME_MOVE_FAILED).size()))
                    .as("step 5i-b2: THE ASSERTION, the move's own sentence, the folder where it was, a second"
                        + " \"did not happen\" line")
                    .containsExactly("volume_area_move_failed", dataPath, 2);
                assertThat(MicrocopyText.say(((Violations) cut).all().getFirst().message()))
                    .as("step 5i-b2: whole words, never cut at a colon").doesNotEndWith(":")
                    .contains("It stays where it was");
                Microcopy keptWhy = StoredRefusalWords.read(String.valueOf(RecordedChanges.withFact(
                        Models.get(InstanceModel.class), appId, HohenheimActivityAction.VOLUME_MOVE_FAILED).getLast()
                    .fact(HohenheimActivityAction.VOLUME_MOVE_FAILED).get(HohenheimActivityAction.REASON_KEY)));
                assertThat(keptWhy == null ? null : keptWhy.key())
                    .as("step 5i-b2: its history keeps why as the refusal's words, never one language's text")
                    .isEqualTo("volume_restore_failed");
                // 5i-b3. A copy whose file holds other bytes at the same size, owner and mode (a disk that wrote other
                //        bytes): refused on its content, the target folder it made gone, the folder where it was with
                //        its own bytes, running, its history saying the move did not happen; the refusal names the file
                //        and how its copy differs, in English and in Dutch, never "a cause Hohenheim does not recognise".
                FakeHostVolumes.ALTER_NEXT_RESTORE.set(true);
                Throwable altered = catchThrowable(() -> moveFolder(dataRow, "Fast"));
                assertThat(List.of(((Violations) altered).all().getFirst().message().key(),
                        FakeHostVolumes.ALTER_NEXT_RESTORE.get(),
                        Files.exists(storage.directoryOf(PREFIX + "host", fastPath)),
                        String.valueOf((Object) volumeNamed(appId, "data").get(InstanceVolumeModel.HOST_PATH)),
                        Files.readString(storage.directoryOf(PREFIX + "host", dataPath).resolve("marker.txt")),
                        daemon.isRunning(handle),
                        RecordedChanges.withFact(Models.get(InstanceModel.class), appId,
                            HohenheimActivityAction.VOLUME_MOVE_FAILED).size(),
                        heldCopies(storage, dataPath), heldCopies(storage, fastPath)))
                    .as("step 5i-b3: THE ASSERTION, the altered copy refused, the target gone, the source as it was,"
                        + " running, a third \"did not happen\" line, no copy it held left")
                    .containsExactly("volume_area_move_failed", false, false, dataPath, "on zfs", true, 3, List.of(),
                        List.of());
                Microcopy alteredWords = ((Violations) altered).all().getFirst().message();
                assertThat(List.of(MicrocopyText.say(alteredWords),
                        MicrocopyText.say(alteredWords, LocaleChain.ofTags("nl"))))
                    .as("step 5i-b3: THE ASSERTION, the file and how its copy differs, in words")
                    .satisfiesExactly(
                        en -> assertThat(en).contains("It stays where it was")
                            .endsWith("What went wrong: Its copy does not hold what was copied"
                            + " (marker.txt holds other bytes in the copy at the same size).")
                            .doesNotContain("does not recognise"),
                        nl -> assertThat(nl).contains("Ze blijft waar ze was")
                            .endsWith("Wat er misging: De kopie bevat niet wat gekopieerd werd"
                            + " (marker.txt bevat andere bytes in de kopie, bij dezelfde grootte).")
                            .doesNotContain("niet herkent"));


                // 5i-c. (B) A kept snapshot of the folder lying inside it (as a ZFS folder keeps its own) would go with
                //       the old folder: the move is refused in words before anything stops, unless the caller names
                //       that loss. Lying beside it, as on btrfs, it stays and the answer below counts it.
                int strandedSnapshot = new InstanceSnapshots().create(appId, null);
                Row stranded = Models.get(InstanceSnapshotModel.class).findById(strandedSnapshot);
                Map<String, Object> besideInventory = RawValues.map((Object) stranded.get(InstanceSnapshotModel.VOLUMES));
                Map<String, Object> insideInventory = new LinkedHashMap<>(besideInventory);
                Map<String, Object> insideEntry = new LinkedHashMap<>(RawValues.map(besideInventory.get("data")));
                insideEntry.put("snapshot", dataPath + "/.zfs/snapshot/kept");
                insideInventory.put("data", insideEntry);
                Models.get(InstanceSnapshotModel.class).find()
                    .where(InstanceSnapshotModel.ID.eq(strandedSnapshot))
                    .assign(InstanceSnapshotModel.VOLUMES, insideInventory).bypassBehaviours().updateAll();
                Throwable wouldDelete = catchThrowable(() -> moveFolder(dataRow, "Fast"));
                assertThat(List.of(((Violations) wouldDelete).all().getFirst().message().key(),
                        MicrocopyText.say(((Violations) wouldDelete).all().getFirst().message()),
                        String.valueOf((Object) volumeNamed(appId, "data").get(InstanceVolumeModel.HOST_PATH)),
                        daemon.isRunning(handle)))
                    .as("step 5i-c: THE ASSERTION, a move deleting a kept snapshot refused, naming it, nothing stopped")
                    .satisfiesExactly(
                        key -> assertThat(key).isEqualTo("volume_area_snapshots_deleted"),
                        said -> assertThat(String.valueOf(said)).contains("would delete 1 kept snapshot of it,")
                            .contains("drop_snapshots"),
                        path -> assertThat(path).isEqualTo(dataPath),
                        running -> assertThat(running).isEqualTo(true));
                Models.get(InstanceSnapshotModel.class).find()
                    .where(InstanceSnapshotModel.ID.eq(strandedSnapshot))
                    .assign(InstanceSnapshotModel.VOLUMES, besideInventory).bypassBehaviours().updateAll();

                // 5j. THE ASSERTION: moved onto the Fast area, named by its name, while it ran: stopped, copied,
                //     every entry compared, switched, its old folder gone, started again on the new one with every file.
                String movedWords = MicrocopyText.say((Microcopy) moveFolder(dataRow, "Fast"));
                Row movedRow = volumeNamed(appId, "data");
                assertThat(List.of(String.valueOf((Object) movedRow.get(InstanceVolumeModel.AREA_ID)),
                        String.valueOf((Object) movedRow.get(InstanceVolumeModel.HOST_PATH)),
                        Files.readString(storage.directoryOf(PREFIX + "host", fastPath).resolve("marker.txt")),
                        Files.exists(storage.directoryOf(PREFIX + "host", dataPath)),
                        daemon.isRunning(handle), statusOf(appId)))
                    .as("step 5j: THE ASSERTION, its row on the fast area, its files there, the old folder gone,"
                        + " running again")
                    .containsExactly(String.valueOf(fastArea), fastPath, "on zfs", false, true,
                        InstanceModel.STATUS_RUNNING);
                assertThat(movedWords).as("step 5j: the answer says where it went by name and what was checked; the"
                        + " kept snapshot beside the old folder is still put back by a copy, so it counts none (R18 D4)")
                    .contains("from the Snapshot area (" + VolumeBackends.volumeRoot() + ")")
                    .contains("to the Fast area (" + FAST_AREA + ")").contains("checked")
                    .doesNotContain("kept snapshot");
                new InstanceSnapshots().delete(strandedSnapshot);
                assertThat(String.valueOf(McpCalls.readLines(InstanceModel.MODEL_ID, appId,
                        TenantConduits.operator()).get("volume data")))
                    .as("step 5j: its read names the area, and that it lacks the snapshots its kind asks")
                    .contains("the Fast area (" + FAST_AREA + ")").contains("XFS project quota")
                    .contains("instant snapshots");

                // 5j-b. (A, R18 B1) Hohenheim restarts in the middle of a move back to the Snapshot area, after the
                //       target folder got part of the files and while the dead process's claim of the app has not
                //       run out yet: the boot settle leaves the app to that claim, never reaping it.
                int snapshotArea = StorageAreas.first(gameHost).id();
                Row journal = Models.get(FolderMoveModel.class).createEmptyRow();
                journal.set(FolderMoveModel.INSTANCE_ID, appId);
                journal.set(FolderMoveModel.VOLUME_ID, movedRow.get(InstanceVolumeModel.ID));
                journal.set(FolderMoveModel.FROM_AREA_ID, fastArea);
                journal.set(FolderMoveModel.FROM_PATH, fastPath);
                journal.set(FolderMoveModel.TO_AREA_ID, snapshotArea);
                journal.set(FolderMoveModel.TO_PATH, dataPath);
                journal.set(FolderMoveModel.SETTLED_STATUS, InstanceModel.STATUS_STOPPED);
                journal.set(FolderMoveModel.RESTART, true);
                Models.get(FolderMoveModel.class).save(journal);
                int journalId = journal.get(FolderMoveModel.ID);
                Files.createDirectories(storage.directoryOf(PREFIX + "host", dataPath));
                Files.writeString(storage.directoryOf(PREFIX + "host", dataPath).resolve("partial.txt"), "half");
                // The copy the dead move held of the folder it left, which no folder's size counts (R18 D1).
                Path heldCopy = storage.directoryOf(PREFIX + "host",
                    fastPath + "@" + FolderAreaMoves.holdLabel(journalId, FolderAreaMoves.FROM_SIDE));
                Files.createDirectories(heldCopy);
                Files.writeString(heldCopy.resolve("marker.txt"), "held");
                daemon.killWorkload(handle);
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_RESTORING)
                    .assign(InstanceModel.UPDATED_AT, Instant.parse("2020-01-01T00:00:00Z")).bypassBehaviours()
                    .updateAll();
                Lease deadClaim = Leases.independent(Datasources.getDefault())
                    .acquire(InstanceOperationLock.KEY_PREFIX + appId, 0);
                assertThat(deadClaim).as("step 5j-b: the dead process's claim of the app, not run out").isNotNull();
                InstanceService.recoverInterrupted();
                assertThat(List.of(statusOf(appId), daemon.isRunning(handle),
                        Models.get(FolderMoveModel.class).find().where(FolderMoveModel.INSTANCE_ID.eq(appId)).all()
                            .size()))
                    .as("step 5j-b: the boot settle left the held app as it was: restoring, down, its journal kept")
                    .containsExactly(InstanceModel.STATUS_RESTORING, false, 1);

                // 5j-c. THE ASSERTION (R18 B1): once that claim ran out, the next status sweep settles it as the boot
                //       would have: the target gone, the held copy gone, back running on its old folder with every
                //       file, its journal settled and its history saying the move did not happen.
                deadClaim.release();
                assertThat(new InstanceStatusReconciler().reconcile(appId).verdict())
                    .as("step 5j-c: the sweep settled it").isEqualTo(InstanceStatusReconciler.Verdict.SETTLED);
                assertThat(List.of(Files.exists(storage.directoryOf(PREFIX + "host", dataPath)),
                        String.valueOf((Object) volumeNamed(appId, "data").get(InstanceVolumeModel.HOST_PATH)),
                        Files.readString(storage.directoryOf(PREFIX + "host", fastPath).resolve("marker.txt")),
                        daemon.isRunning(handle), statusOf(appId),
                        Models.get(FolderMoveModel.class).find().where(FolderMoveModel.INSTANCE_ID.eq(appId)).all()
                            .isEmpty(),
                        RecordedChanges.withFact(Models.get(InstanceModel.class), appId,
                            HohenheimActivityAction.VOLUME_MOVE_UNDONE).size(),
                        Files.exists(heldCopy)))
                    .as("step 5j-c: THE ASSERTION, the target gone, back running on its old folder with every file, its"
                        + " journal settled, its history saying the move did not happen, the held copy removed")
                    .containsExactly(false, fastPath, "on zfs", true, InstanceModel.STATUS_RUNNING, true, 1, false);

                // 5k. THE ASSERTION (requirement 6): on an area that takes no instant snapshot, a kept snapshot is refused
                //     in words before anything changes, and a backup holds it still by stopping it for a copy.
                Throwable snapshotRefused = catchThrowable(() -> new InstanceSnapshots().create(appId, null));
                assertThat(List.of(((Violations) snapshotRefused).all().getFirst().message().key(),
                        daemon.isRunning(handle)))
                    .as("step 5k: the snapshot refused, the app running on").containsExactly(
                        "volume_no_snapshot_support", true);
                int stoppedBackup = new InstanceBackups().backupNow(appId, targetId, BackupStorages.forTarget(targetId));
                Map<String, Object> heldSummary = RawValues.map((Object) Models.get(InstanceBackupModel.class)
                    .findById(stoppedBackup).get(InstanceBackupModel.SUMMARY));
                assertThat(List.of(String.valueOf(heldSummary.get(InstanceBackupModel.SUMMARY_SNAPSHOT)),
                        String.valueOf(heldSummary.get(InstanceBackupModel.SUMMARY_COPIED)), daemon.isRunning(handle),
                        statusOf(appId)))
                    .as("step 5k: THE ASSERTION, backed up stopped for its copy (said so, never \"for the snapshot\","
                        + " R18B P6), running again")
                    .containsExactly("stopped", "true", true, InstanceModel.STATUS_RUNNING);
                // 5k2. (R18B P8) A new folder of the app, its other folder on Fast (no snapshots): it lands on the area
                //      its need names (snapshots, the first area), never after its sibling onto Fast.
                Row added = InstanceVolumes.declare(appId, "added", "/added", null, false);
                try {
                    assertThat(String.valueOf((Object) added.get(InstanceVolumeModel.AREA_ID)))
                        .as("step 5k2: THE ASSERTION, on the first area, which takes snapshots")
                        .isEqualTo(String.valueOf(StorageAreas.first(gameHost).id()));
                } finally {
                    Models.get(InstanceVolumeModel.class).find()
                        .where(InstanceVolumeModel.ID.eq(added.get(InstanceVolumeModel.ID))).delete();
                }

                // 5l. A database made now goes whole onto the area with fast synchronous writes; the area is in use
                //     while it holds that folder, and given up once nothing lives there.
                Row fastDatabase = databaseRecord(PREFIX + "fast-db");
                int fastEngine = engineOf(fastDatabase);
                Row fastEngineRow = Models.get(InstanceModel.class).findById(fastEngine);
                assertThat(List.of(String.valueOf((Object) fastEngineRow.get(InstanceModel.HOST_ID)),
                        InstanceVolumes.needOf(fastEngine).name(), String.valueOf((Object) volumeNamed(fastEngine,
                            DatabaseContainerKind.DATA_FOLDER).get(InstanceVolumeModel.AREA_ID))))
                    .as("step 5l: THE ASSERTION, the database's engine on the host, asking fast writes, its folder"
                        + " placed on the fast area")
                    .containsExactly(String.valueOf(hostId), "FAST_WRITES", String.valueOf(fastArea));
                moveFolder(volumeNamed(appId, "data"), VolumeBackends.volumeRoot());
                Throwable inUse = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                        HostParts.UNREGISTER_AREA, CmsPlacementSurface.ADMIN_ACTION).caller(TestAccessContexts.allAllowed())
                    .subjects(List.of(gameHost)).form(Map.of("area", FAST_AREA))));
                assertThat(((Violations) inUse).all().getFirst().message().key())
                    .as("step 5l: an area holding a folder stays").isEqualTo("storage_area_in_use");
                // The database is kept in the trash with an app a move took away: its engine's folder is kept with it,
                // so the area stays, named by the database whose Delete for good frees it.
                Model databases = Models.get(DatabaseModel.class);
                DatabaseModel.SOFT_DELETE.trash(databases.findById(fastDatabase.get(DatabaseModel.ID)));
                Violations keptThere = catchThrowableOfType(() -> OperationPipeline.invoke(OperationRequest.of(
                        HostParts.UNREGISTER_AREA, CmsPlacementSurface.ADMIN_ACTION).caller(TestAccessContexts.allAllowed())
                    .subjects(List.of(gameHost)).form(Map.of("area", FAST_AREA))), Violations.class);
                assertThat(List.of(keptThere.all().getFirst().message().key(),
                        String.valueOf(keptThere.all().getFirst().message().args().get("kept"))))
                    .as("step 5l: an area holding a kept engine's folder stays, naming its database")
                    .containsExactly("storage_area_keeps_trash", PREFIX + "fast-db");
                DatabaseModel.SOFT_DELETE.restore(StoredRows.byId(databases, fastDatabase.get(DatabaseModel.ID)));
                InstanceVolumes.destroyAll(fastEngine, PREFIX + "host");
                removeInstance(Models.get(InstanceModel.class).findById(fastEngine));
                HardDeletes.byId(Models.get(DatabaseModel.class), fastDatabase.get(DatabaseModel.ID));
                OperationPipeline.invoke(OperationRequest.of(HostParts.UNREGISTER_AREA,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TestAccessContexts.allAllowed())
                    .subjects(List.of(gameHost)).form(Map.of("area", FAST_AREA)));
                assertThat(List.of(Models.get(StorageAreaModel.class).findById(fastArea) == null,
                        String.valueOf((Object) volumeNamed(appId, "data").get(InstanceVolumeModel.HOST_PATH)),
                        daemon.isRunning(handle)))
                    .as("step 5l: given up; the world back on the first area, running")
                    .containsExactly(true, dataPath, true);
            } finally {
                Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.AREA_ID.eq(fastArea))
                    .assign(InstanceVolumeModel.AREA_ID, StorageAreas.first(gameHost).id()).bypassBehaviours()
                    .updateAll();
                Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(fastArea)).delete();
            }

            // 5m. A move whose last act, the removal of the named volume, its daemon refuses (a container still mounts
            //     it): the app is on its folders and the refusal names the call that removes what it left; the app's
            //     read names that volume as an old copy; the call refused while it is in use keeps it named; once free
            //     it removes exactly that volume and a second call finds nothing; a volume it did not record, of the
            //     same app, stays; a recorded name the daemon gives another record's owner is refused and stays.
            int stuck = namedVolumeApp(PREFIX + "kept-stuck");
            String stuckCode = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(stuck));
            String stuckHandle = daemon.seedRunning(stuck);
            String stuckNamed = stuckHandle + "-vol-data";
            running(stuck, InstanceModel.STATUS_RUNNING);
            daemon.filesOf(stuckHandle).directory("/data", "1000:1000").file("/data/kept.txt", "kept\n");
            String unrecorded = PREFIX + "stuck-unrecorded";
            daemon.seedVolume(unrecorded, OwnerLabels.of(InstanceModel.MODEL_ID, stuck));
            daemon.refuseVolumeRemovalOf(stuckNamed);
            Throwable unfinished = catchThrowable(() -> new ContainerVolumeMoves().move(stuck));
            assertThat(List.of(((Violations) unfinished).all().getFirst().message().key(),
                    MicrocopyText.say(((Violations) unfinished).all().getFirst().message()).contains(
                        "delete code=" + stuckCode + " old_volumes=true"),
                    daemon.hasVolume(stuckNamed), String.valueOf(daemon.filesOf(stuckHandle).text("/data/kept.txt")),
                    InstanceVolumes.declaredPaths(stuck)))
                .as("step 5m: THE ASSERTION, moved onto its folder, its named volume kept, the refusal naming the call")
                .containsExactly("container_volumes_move_unfinished", true, true, "kept\n", Map.of("data", "/data"));
            String recorded = Models.get(InstanceModel.class).findById(stuck).get(InstanceModel.RESTORE_MADE);
            assertThat(String.valueOf(McpCalls.readLines(InstanceModel.MODEL_ID, stuck, TenantConduits.operator())
                    .get(InstanceSnapshots.MOVED_VOLUME)))
                .as("step 5m: THE ASSERTION, its read names the volume and the call that removes it")
                .contains(stuckNamed).contains("delete code=" + stuckCode + " old_volumes=true")
                .doesNotContain(unrecorded);
            Throwable inUse = catchThrowable(() -> dropOldVolumes(stuck));
            assertThat(List.of(violationKey(inUse), daemon.hasVolume(stuckNamed),
                    String.valueOf(McpCalls.readLines(InstanceModel.MODEL_ID, stuck, TenantConduits.operator())
                        .get(InstanceSnapshots.MOVED_VOLUME)).contains(stuckNamed)))
                .as("step 5m: in use, its removal is refused and it stays, still named")
                .containsExactly("restore_left_remove_failed", true, true);
            daemon.allowVolumeRemovalOf(stuckNamed);
            Object dropped = dropOldVolumes(stuck);
            assertThat(List.of(String.valueOf(dropped), daemon.hasVolume(stuckNamed), daemon.hasVolume(unrecorded),
                    McpCalls.readLines(InstanceModel.MODEL_ID, stuck, TenantConduits.operator())
                        .containsKey(InstanceSnapshots.MOVED_VOLUME)))
                .as("step 5m: THE ASSERTION, free, exactly the recorded volume goes, the read quiet")
                .containsExactly("1", false, true, false);
            Object secondDrop;
            try {
                secondDrop = dropOldVolumes(stuck);
            } catch (RuntimeException nothingApplies) {
                secondDrop = "refused";
            }
            assertThat(List.of(String.valueOf(secondDrop).equals("0") || "refused".equals(secondDrop),
                    daemon.hasVolume(unrecorded)))
                .as("step 5m: a second call finds nothing and removes nothing").containsExactly(true, true);
            String foreign = PREFIX + "stuck-foreign";
            daemon.seedVolume(foreign, OwnerLabels.of(InstanceModel.MODEL_ID, appId));
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(stuck))
                .assign(InstanceModel.RESTORE_MADE, recorded.replace(stuckNamed, foreign)).bypassBehaviours()
                .updateAll();
            Throwable notTheApps = catchThrowable(() -> dropOldVolumes(stuck));
            assertThat(List.of(violationKey(notTheApps), daemon.hasVolume(foreign)))
                .as("step 5m: THE ASSERTION, a recorded name Docker gives another app is refused and stays")
                .containsExactly("restore_left_remove_failed", true);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(stuck))
                .assign(InstanceModel.RESTORE_MADE, (String) null).bypassBehaviours().updateAll();
            // Its memory on the shared host is given back for the steps and journeys after it.
            new InstanceService().destroyWithData(stuck);

            // 6. Another app on named volumes deleted with its data: its named volume goes with it.
            int other = namedVolumeApp(PREFIX + "kept-other");
            String otherNamed = FakeDockerDaemon.handleOf(other) + "-vol-data";
            new InstanceService().destroyWithData(other);
            assertThat(daemon.hasVolume(otherNamed)).as("step 6: THE ASSERTION, its named volume is gone").isFalse();

            // 7. A database engine made new keeps its data in a Hohenheim folder, marked overwritten in place while it
            //    held nothing: before the engine's first file. No named volume is made for it.
            int fresh = engineOf(databaseRecord(PREFIX + "fresh-db"));
            String freshHandle = FakeDockerDaemon.handleOf(fresh);
            String freshData = InstanceVolumes.hostPathFor(fresh, DatabaseContainerKind.DATA_FOLDER);
            assertThat(InstanceVolumes.declaredPaths(fresh)).as("step 7: its data folder is declared")
                .containsExactly(Map.entry(DatabaseContainerKind.DATA_FOLDER, POSTGRES_DATA));
            asEngineOwner(fresh, () -> new InstanceService().deploy(fresh));
            assertThat(FakeHostVolumes.madeInPlaceEmpty(PREFIX + "host", freshData))
                .as("step 7: THE ASSERTION, its folder was marked in place while it held nothing").isTrue();
            assertThat(daemon.callCount("first-use:" + POSTGRES_DATA + ":" + freshHandle))
                .as("step 7: nothing of the image is laid in; the engine makes its own files").isZero();
            assertThat(daemon.hasVolume(DatabaseInstances.dataVolumeOf(PREFIX + "fresh-db")))
                .as("step 7: no named volume").isFalse();

            // 8. An engine an older Hohenheim deployed on a named volume: its deploy is refused naming the move, which
            //    carries every file with its owner and mode onto its folder, marked in place, and leaves no named
            //    volume, as an app's move does.
            Row keptDatabase = databaseRecord(PREFIX + "kept-db");
            int kept = legacyEngine(keptDatabase);
            // (R14 P3) A dedicated database's read says it moves first, by its own code, and its status.
            int keptDatabaseId = keptDatabase.get(DatabaseModel.ID);
            Map<String, String> databaseRead = McpCalls.readLines(DatabaseModel.MODEL_ID, keptDatabaseId,
                TenantConduits.operator());
            assertThat(String.valueOf(databaseRead.get(InstanceOperationHandlers.MUST_MOVE)))
                .as("step 8: THE ASSERTION (P3), its read says it moves first, by its own code")
                .contains("volume_move code=" + RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID,
                    String.valueOf(keptDatabaseId)));
            assertThat(databaseRead).as("step 8: and its status, the one verdict")
                .containsKey(DatabaseParts.STATUS_LINE);
            String keptHandle = FakeDockerDaemon.handleOf(kept);
            daemon.filesOf(keptHandle).directory("/var", "0:0").directory("/var/lib", "0:0")
                .directory("/var/lib/postgresql", "0:0").directory(POSTGRES_DATA, "70:70")
                .file(POSTGRES_DATA + "/PG_VERSION", "17\n").owned(POSTGRES_DATA + "/PG_VERSION", "70:70", 0600);
            Throwable unmoved = catchThrowable(() -> asEngineOwner(kept, () -> new InstanceService().deploy(kept)));
            assertThat(MicrocopyText.say(((Violations) unmoved).all().getFirst().message()))
                .as("step 8: its deploy names the move").contains("volume_move");
            Object engineMoved = OperationPipeline.invoke(OperationRequest.of(InstanceOperations.MOVE_VOLUMES,
                    CmsPlacementSurface.ADMIN_ACTION)
                .caller(TestAccessContexts.allAllowed())
                .subjects(List.of(Models.get(InstanceModel.class).findById(kept)))).value();
            assertThat(((InstanceOperations.VolumesMoved) engineMoved).volumes())
                .as("step 8: its data folder moved").containsExactly(DatabaseContainerKind.DATA_FOLDER);
            FakeContainerFiles engineFiles = daemon.filesOf(keptHandle);
            assertThat(List.of(String.valueOf(engineFiles.text(POSTGRES_DATA + "/PG_VERSION")),
                    String.valueOf(engineFiles.ownerOf(POSTGRES_DATA + "/PG_VERSION")),
                    Integer.toOctalString(engineFiles.modeOf(POSTGRES_DATA + "/PG_VERSION")),
                    String.valueOf(engineFiles.ownerOf(POSTGRES_DATA))))
                .as("step 8: THE ASSERTION, every file, owner and mode as it was")
                .containsExactly("17\n", "70:70", "600", "70:70");
            assertThat(FakeHostVolumes.madeInPlaceEmpty(PREFIX + "host",
                    InstanceVolumes.hostPathFor(kept, DatabaseContainerKind.DATA_FOLDER)))
                .as("step 8: its folder was marked in place before the files came in").isTrue();
            assertThat(daemon.hasVolume(LEGACY_ENGINE_VOLUME)).as("step 8: no named volume is left").isFalse();
            assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(kept)))
                .as("step 8: its settings name no named volume")
                .doesNotContainKey(DatabaseContainerKind.LEGACY_DATA_VOLUME);

            // 9. A database server an older Hohenheim deployed on a named volume: a change that would recreate its
            //    engine is refused BEFORE anything of it is written, naming the server by its own code and the move
            //    (never the engine's app code), and volume_move takes that code: the same move as an app's.
            Row server = legacyServer(PREFIX + "kept-server");
            int serverId = server.get(DatabaseEngineModel.ID);
            String serverCode = RecordCodes.codeUnjudged(DatabaseEngineModel.MODEL_ID, String.valueOf(serverId));
            int serverEngine = OwnedInstances.soleOwnedBy(DatabaseEngineModel.MODEL_ID, serverId)
                .get(InstanceModel.ID);
            daemon.filesOf(FakeDockerDaemon.handleOf(serverEngine)).directory("/var", "0:0")
                .directory("/var/lib", "0:0").directory("/var/lib/postgresql", "0:0").directory(POSTGRES_DATA, "70:70")
                .file(POSTGRES_DATA + "/PG_VERSION", "17\n").owned(POSTGRES_DATA + "/PG_VERSION", "70:70", 0600);
            // 9a. (R14 U2) Its engine stopped while unmoved: brought back on the container that holds its named
            //     volume, never one made anew, and its read says it runs. Once that container is gone, its restart is
            //     refused and its read says it is down, never active.
            String engineHandle = FakeDockerDaemon.handleOf(serverEngine);
            daemon.seedRunning(serverEngine, ManagedDatabase.Engine.POSTGRES.port(), 0);
            running(serverEngine, InstanceModel.STATUS_RUNNING);
            int engineCreates = daemon.callCount("create:" + engineHandle);
            daemon.killWorkload(engineHandle);
            new InstanceStatusReconciler().reconcile(serverEngine);
            awaitBroughtBack("the crashed unmoved engine is started again", engineHandle, serverEngine);
            assertThat(daemon.callCount("create:" + engineHandle))
                .as("step 9a: THE ASSERTION (U2), back on its own container").isEqualTo(engineCreates);
            assertThat(McpCalls.readLines(DatabaseEngineModel.MODEL_ID, serverId, TenantConduits.operator())
                    .get(DatabaseParts.STATUS_LINE))
                .as("step 9a: its read says it runs")
                .startsWith(MicrocopyText.say(HohenheimMicrocopy.DATABASE_STATUS.of("running")));
            // 9a-b. (R16 B1) Its engine's container left the host port to the daemon ("HostPort":""): a crash's
            //     automatic restart makes it again on the port it was recorded on, once, and it runs there.
            int enginePort = daemon.hostPortOf(engineHandle);
            daemon.leaveHostPortToDaemon(engineHandle);
            // Its crashes here are no crash loop: the flap window is narrowed for this one until its background turn
            // made it again.
            InstanceConsoles.overrideTimingsForTest(null, 1L);
            try {
                daemon.killWorkload(engineHandle);
                new InstanceStatusReconciler().reconcile(serverEngine);
                awaitBroughtBack("the crashed engine is made again on its port", engineHandle, serverEngine);
            } finally {
                InstanceConsoles.overrideTimingsForTest(null, null);
            }
            assertThat(List.of(daemon.hostPortOf(engineHandle), daemon.callCount("create:" + engineHandle)))
                .as("step 9a-b: THE ASSERTION, back on its recorded port, its container made again once")
                .containsExactly(enginePort, engineCreates + 1);
            // (R12/R13 P11 with R14 U2) After a controller start its engine's running is an earlier process's word: its
            // read says it is coming back until the sweep checked it, never running.
            Instant before = Instant.parse("2020-01-01T00:00:00Z");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(serverEngine))
                .assign(InstanceModel.STATUS_OBSERVED_AT, before).assign(InstanceModel.UPDATED_AT, before)
                .assign(InstanceModel.STARTED_AT, before).updateAll();
            assertThat(McpCalls.readLines(DatabaseEngineModel.MODEL_ID, serverId, TenantConduits.operator())
                    .get(DatabaseParts.STATUS_LINE))
                .as("step 9a: THE ASSERTION, unchecked since this controller started, its read says it is coming back")
                .startsWith(MicrocopyText.say(HohenheimMicrocopy.DATABASE_STATUS.of("coming_back")))
                .doesNotStartWith(MicrocopyText.say(HohenheimMicrocopy.DATABASE_STATUS.of("running")));
            daemon.removeOutside(engineHandle);
            new InstanceStatusReconciler().reconcile(serverEngine);
            Poll.until("the refused restart of the gone engine is recorded", Duration.ofSeconds(15),
                () -> InstanceModel.STATUS_ERROR.equals(statusOf(serverEngine)));
            assertThat(McpCalls.readLines(DatabaseEngineModel.MODEL_ID, serverId, TenantConduits.operator()))
                .as("step 9a: THE ASSERTION (U2), its read says it is down after an error, and that it moves first")
                .hasEntrySatisfying(DatabaseParts.STATUS_LINE, status -> assertThat(status)
                    .startsWith(MicrocopyText.say(HohenheimMicrocopy.DATABASE_STATUS.of("stopped_after_error"))))
                .containsKey(InstanceOperationHandlers.MUST_MOVE);
            assertThat(McpCalls.readLines(DatabaseEngineModel.MODEL_ID, serverId, TenantConduits.operator())
                    .get(InstanceOperationHandlers.MUST_MOVE))
                .as("step 9: THE ASSERTION (P1), its read says it moves first, by its own code")
                .contains("volume_move code=" + serverCode).doesNotContainPattern("AP\\d");
            Throwable resized = catchThrowable(() -> PanelResourceCalls.patch("admin",
                HohenheimSlugs.DATABASE_ENGINES, serverId, Map.of(DatabaseEngineModel.MEMORY_LIMIT_MB.getName(), 600),
                TestAccessContexts.allAllowed()));
            assertThat(resized instanceof Violations words ? MicrocopyText.say(words.all().getFirst().message())
                    : String.valueOf(resized))
                .as("step 9: THE ASSERTION (N4), the change is refused naming the server's code and the move")
                .contains(serverCode).contains("volume_move").doesNotContainPattern("AP\\d");
            Row unchanged = Models.get(DatabaseEngineModel.class).findById(serverId);
            assertThat(List.of(String.valueOf((Object) unchanged.get(DatabaseEngineModel.MEMORY_LIMIT_MB)),
                    String.valueOf((Object) unchanged.get(DatabaseEngineModel.STATUS))))
                .as("step 9: and nothing of it changed")
                .containsExactly("null", DatabaseModel.STATUS_ACTIVE);

            // 9b. (R10 Q2, Q3) Its server read failed with the reason its refused change left (its data not moved
            //     yet), and a move the daemon refuses: answered in a sentence naming the server by its name and code,
            //     never its engine's app name or the daemon's own text; its named volume stays. Red on eb5e8894:
            //     "Moving the volumes of dbengine-... failed, its Docker named volumes kept: the daemon refuses ...".
            //     Its failed status is the one its own redeploy writes, refused for its data not moved yet.
            Throwable notMoved = catchThrowable(() -> DatabaseEngines.redeploy(serverId));
            assertThat(notMoved).as("step 9b: its redeploy is refused before its data moved").isNotNull();
            Row refusedServer = Models.get(DatabaseEngineModel.class).findById(serverId);
            Microcopy notMovedWords = StoredRefusalWords.read(refusedServer.get(DatabaseEngineModel.FAILURE_REASON));
            assertThat(List.of(String.valueOf((Object) refusedServer.get(DatabaseEngineModel.STATUS)),
                    notMovedWords == null ? "null" : notMovedWords.key(), statusOf(serverEngine)))
                .as("step 9b: before the move, failed for its data not moved, its engine down after an error")
                .containsExactly(DatabaseModel.STATUS_FAILED, "database_server_volumes_not_moved",
                    InstanceModel.STATUS_ERROR);
            daemon.failNextCreate(new IOException("the daemon refuses this create"));
            Throwable failedMove = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                    DatabaseParts.MOVE_ENGINE_VOLUMES, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TestAccessContexts.allAllowed())
                .subjects(List.of(Models.get(DatabaseEngineModel.class).findById(serverId)))).value());
            assertThat(failedMove instanceof Violations words ? MicrocopyText.say(words.all().getFirst().message())
                    : String.valueOf(failedMove))
                .as("step 9b: THE ASSERTION, a sentence naming the server by its name and code")
                .contains(PREFIX + "kept-server (" + serverCode + ")").doesNotContain("dbengine-")
                .doesNotContain("the daemon refuses");
            assertThat(daemon.hasVolume(LEGACY_SERVER_VOLUME)).as("step 9b: its named volume stays").isTrue();
            Object serverMoved = OperationPipeline.invoke(OperationRequest.of(DatabaseParts.MOVE_ENGINE_VOLUMES,
                    CmsPlacementSurface.ADMIN_ACTION)
                .caller(TestAccessContexts.allAllowed())
                .subjects(List.of(Models.get(DatabaseEngineModel.class).findById(serverId)))).value();
            assertThat(((InstanceOperations.VolumesMoved) serverMoved).volumes())
                .as("step 9: moved by the server's code").containsExactly(DatabaseContainerKind.DATA_FOLDER);
            assertThat(List.of(daemon.hasVolume(LEGACY_SERVER_VOLUME),
                    String.valueOf(daemon.filesOf(FakeDockerDaemon.handleOf(serverEngine))
                        .text(POSTGRES_DATA + "/PG_VERSION"))))
                .as("step 9: its named volume gone, its files on its folder").containsExactly(false, "17\n");
            Row settled = Models.get(DatabaseEngineModel.class).findById(serverId);
            assertThat(List.of(String.valueOf((Object) settled.get(DatabaseEngineModel.STATUS)),
                    String.valueOf((Object) settled.get(DatabaseEngineModel.FAILURE_REASON)), statusOf(serverEngine)))
                .as("step 9: THE ASSERTION (R10 Q4), moved, its failed status and its stale reason are gone; red on"
                    + " eb5e8894. ACTIVE is its lifecycle alone: its engine, not started by the move, stays down")
                .containsExactly(DatabaseModel.STATUS_ACTIVE, "null", InstanceModel.STATUS_ERROR);
            assertThat(McpCalls.readLines(DatabaseEngineModel.MODEL_ID, serverId, TenantConduits.operator())
                    .get(DatabaseParts.STATUS_LINE))
                .as("step 9b: after the move, its read says it is down after an error, never running")
                .startsWith(MicrocopyText.say(HohenheimMicrocopy.DATABASE_STATUS.of("stopped_after_error")));
            assertThat(McpCalls.readLines(DatabaseEngineModel.MODEL_ID, serverId, TenantConduits.operator())
                    .get("volume " + DatabaseContainerKind.DATA_FOLDER))
                .as("step 9: THE ASSERTION (P4), moved, its read shows its folder and that it is overwritten in place")
                .contains(POSTGRES_DATA).contains("in place").doesNotContainPattern("VO\\d");

            // 10. (P8) The app deleted with its data: the delete's own answer says its backups stay, by their codes.
            String backupCode = RecordCodes.codeUnjudged(InstanceBackupModel.MODEL_ID, String.valueOf(backupId));
            var deleted = OperationPipeline.invoke(OperationRequest.of(InstanceOperations.DESTROY_WITH_DATA,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                .subjects(List.of(Models.get(InstanceModel.class).findById(appId))));
            assertThat(deleted.told().stream().map(MicrocopyText::say).toList())
                .as("step 10: THE ASSERTION (P8), its backups are said kept, by their codes")
                .anySatisfy(line -> assertThat(line).contains(backupCode).contains("kept"));
            assertThat(Models.get(InstanceBackupModel.class).findById(backupId)).as("step 10: and they are")
                .isNotNull();
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.MAX_ARCHIVE_MB, archiveMb);
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.TARGET_ID.eq(targetId)).delete();
            Models.get(InstanceModel.class).find().where(InstanceModel.BACKUP_TARGET_ID.eq(targetId))
                .assign(InstanceModel.BACKUP_TARGET_ID, null).updateAll();
            HardDeletes.byId(Models.get(BackupTargetModel.class), targetId);
            HardDeletes.byId(Models.get(HostModel.class), otherHost);
            // Step 9's server holds its engine's memory on the shared host, which later journeys put apps on.
            Row keptServer = Models.get(DatabaseEngineModel.class).find()
                .where(DatabaseEngineModel.NAME.eq(PREFIX + "kept-server")).first();
            if (keptServer != null) {
                int keptServerId = keptServer.get(DatabaseEngineModel.ID);
                for (Row instance : Models.get(InstanceModel.class).find()
                        .where(InstanceModel.GENERATED_FOR_MODEL.eq(DatabaseEngineModel.MODEL_ID.toString()))
                        .where(InstanceModel.GENERATED_FOR_ID.eq(keptServerId)).all()) {
                    removeInstance(instance);
                }
                HardDeletes.byId(Models.get(DatabaseEngineModel.class), keptServerId);
            }
        }
    }

    /** The root of the game host's second storage area (5h): a path the hermetic storage keeps per host. */
    private static final String FAST_AREA = "/srv/game-fast";

    /** @return what a storage area operation of the server answered, as its tool and row action run it */
    private static Object areaOperation(Operation<Row, ?, Microcopy> operation, Row server, Map<String, Object> form) {
        return OperationPipeline.invoke(OperationRequest.of(operation, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TestAccessContexts.allAllowed()).subjects(List.of(server)).form(form)).value();
    }

    /** @return what moving a folder onto the area of that root answered, as its tool and row action run it */
    private static Object moveFolder(Row volume, String root) {
        return OperationPipeline.invoke(OperationRequest.of(VolumeOperations.MOVE_AREA,
                CmsPlacementSurface.ADMIN_ACTION).caller(TestAccessContexts.allAllowed())
            .subjects(List.of(Models.get(InstanceVolumeModel.class).findById(volume.get(InstanceVolumeModel.ID))))
            .form(Map.of("area", root))).value();
    }

    /** @return a stopped container app on the host as an earlier Hohenheim made it: data at /data, a named volume */
    private static int namedVolumeApp(String name) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
        row.set(InstanceModel.HOST_ID, hostId);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "itzg/minecraft-server", "tag", "latest",
            NamedVolumeSettings.KEY, Map.of("data", "/data"))));
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        daemon.seedVolume(FakeDockerDaemon.handleOf(id) + "-vol-data", OwnerLabels.of(InstanceModel.MODEL_ID, id));
        return id;
    }

    /** @return what the app's removal of old volumes answers, as {@code delete code=AP.. old_volumes=true} runs it */
    private static Object dropOldVolumes(int appId) {
        return OperationPipeline.invoke(OperationRequest.of(InstanceOperations.DROP_OLD_VOLUMES,
                CmsPlacementSurface.ADMIN_ACTION)
            .caller(TestAccessContexts.allAllowed())
            .subjects(List.of(Models.get(InstanceModel.class).findById(appId)))).value();
    }

    /** @return the key of the first refusal in {@code thrown} or its causes, "none" when it holds none */
    private static String violationKey(Throwable thrown) {
        for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
            if (cause instanceof Violations words) {
                return words.all().getFirst().message().key();
            }
        }
        return "none";
    }

    /** Where the postgres engine of a row naming no image keeps its data inside its container. */
    private static final String POSTGRES_DATA =
        ManagedDatabase.Engine.POSTGRES.dataPath(ManagedDatabase.Engine.POSTGRES.imageOf(null));

    /** The named volume an older Hohenheim deployed {@link #legacyEngine}'s engine on. */
    private static final String LEGACY_ENGINE_VOLUME = PREFIX + "legacy-engine-data";

    /** @return a dedicated postgres database record on the host, as its tier stores one */
    private static Row databaseRecord(String name) {
        Row row = Models.get(DatabaseModel.class).createEmptyRow();
        String identifier = name.replace('-', '_');
        row.set(DatabaseModel.NAME, name);
        row.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
        row.set(DatabaseModel.DB_NAME, identifier);
        row.set(DatabaseModel.DB_USER, identifier);
        row.set(DatabaseModel.DB_PASSWORD, "database-pw-1");
        row.set(DatabaseModel.HOST_ID, hostId);
        row.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED);
        row.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseModel.class).save(row);
        return row;
    }

    /** @return the engine instance its tier reserves for a new database */
    private static int engineOf(Row database) {
        try {
            return DatabaseInstances.reserveEngineRow(EngineHost.dedicated(database));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return an engine instance as an older Hohenheim left it: stopped, its data on a named volume of its own */
    private static int legacyEngine(Row database) {
        return legacyEngine(DatabaseModel.MODEL_ID, database.get(DatabaseModel.ID),
            "db-" + database.get(DatabaseModel.NAME), LEGACY_ENGINE_VOLUME);
    }

    /** The named volume an older Hohenheim deployed {@link #legacyServer}'s engine on. */
    private static final String LEGACY_SERVER_VOLUME = PREFIX + "legacy-server-data";

    /** @return a shared postgres database server on the host, its engine as an older Hohenheim left it */
    private static Row legacyServer(String name) {
        Row row = Models.get(DatabaseEngineModel.class).createEmptyRow();
        row.set(DatabaseEngineModel.NAME, name);
        row.set(DatabaseEngineModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
        row.set(DatabaseEngineModel.HOST_ID, hostId);
        row.set(DatabaseEngineModel.ROOT_USER, "postgres");
        row.set(DatabaseEngineModel.ROOT_PASSWORD, "server-pw-1");
        row.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseEngineModel.class).save(row);
        legacyEngine(DatabaseEngineModel.MODEL_ID, row.get(DatabaseEngineModel.ID), "dbengine-" + name,
            LEGACY_SERVER_VOLUME);
        return row;
    }

    /** @return an engine instance its owner record holds, stopped, its data on the named volume {@code volume} */
    private static int legacyEngine(Identifier ownerModel, int ownerId, String name, String volume) {
        try {
            return OwnedInstances.inScope(DatabaseInstances.SOURCE, ownerModel, ownerId, () -> {
                Row row = Models.get(InstanceModel.class).createEmptyRow();
                row.set(InstanceModel.NAME, name);
                row.set(InstanceModel.KIND, DatabaseContainerKind.ID.toString());
                row.set(InstanceModel.HOST_ID, hostId);
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("engine", "postgres", "ephemeral", false,
                    DatabaseContainerKind.LEGACY_DATA_VOLUME, volume)));
                Models.get(InstanceModel.class).save(row);
                int id = row.get(InstanceModel.ID);
                daemon.seedVolume(volume, OwnerLabels.of(InstanceModel.MODEL_ID, id));
                return id;
            });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return the app's stored status word */
    private static String statusOf(int appId) {
        return String.valueOf((Object) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.STATUS));
    }

    /**
     * Waits until the automatic restart of a crashed app ended: its container runs and its turn let go of the app.
     *
     * AIDEV-NOTE: the app reads "running" from before its crash until after its turn (InstanceStatusReconciler never
     * writes the stop), so its status beside a running container does not say the turn ended: a Stop that followed was
     * refused instance_operation_in_progress (2026-12-23), as a person's would be, in words. The claim is asked last:
     * asked before the turn took it, it would make that turn skip the app.
     */
    private static void awaitBroughtBack(String what, String handle, int appId) {
        Poll.until(what, Duration.ofSeconds(15), () -> daemon.isRunning(handle)
            && InstanceModel.STATUS_RUNNING.equals(statusOf(appId))
            && InstanceOperationLock.production().runIfIdle(appId, () -> { }));
    }

    /** @return the app's volume row of that name */
    private static Row volumeNamed(int appId, String name) {
        return Objects.requireNonNull(Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(appId)).where(InstanceVolumeModel.NAME.eq(name)).first(), name);
    }

    /** @return whether the app holds a claim on the host port */
    private static boolean holdsPort(int appId, int port) {
        return PortLedger.claimsOf(InstanceModel.MODEL_ID, appId).stream()
            .anyMatch(claim -> Objects.equals(claim.get(PortAllocationModel.PORT), port));
    }

    /** Runs work on an engine instance inside its database's scope, the one its writes take. */
    private static void asEngineOwner(int engineInstance, Runnable work) {
        Row engine = Models.get(InstanceModel.class).findById(engineInstance);
        try {
            OwnedInstances.inScope(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID,
                engine.get(InstanceModel.GENERATED_FOR_ID), () -> {
                    work.run();
                    return null;
                });
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A game server's own page: its wizard asks the template's questions, it opens on Play (the address players type,
     * its gauges and its console with the command line in view at every width), its power verbs read Start, Restart and
     * Stop with the one that cannot be asked dead, its state is one word, and its Startup tab answers the questions
     * again, a plain answer shown and a secret never. A container from no template keeps its ordinary page.
     */
    @Test
    void aGameServerOpensOnPlayAndAnswersItsStartupQuestions(TestReporter reporter) throws Exception {
        AccessContext operator = TenantConduits.operator();
        int templateId = minecraft.get(InstanceTemplateModel.ID);

        // 1. The wizard's Options step asks the template's questions, each with its one line of help.
        String wizard = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?template=" + templateId).body();
        assertThat(wizard).as("step 1: the questions are asked")
            .contains("name=\"variables.VERSION\"").contains("name=\"variables.TYPE\"")
            .contains("name=\"variables.MEMORY\"").contains("name=\"variables.EULA\"");
        assertThat(wizard).as("step 1: with their help")
            .contains("The game version players connect with.");
        assertThat(List.of("VERSION", "TYPE", "MEMORY", "EULA"))
            .as("step 1: in the template's order: version, server type, memory, the EULA")
            .isSortedAccordingTo(Comparator.comparingInt(key -> wizard.indexOf("name=\"variables." + key + "\"")));

        // 2. Put online leaving them as they open: the app holds the answers, the defaults, as its variables, and no
        //    environment row repeats them.
        String gameAddress = "heliodor." + ORIGIN;
        RunWaits.ended(RunWaits.runOf(OperationPipeline.invoke(
                OperationRequest.of(PutOnline.PUT_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(operator).subjects(List.of(minecraft))
                    .form(serviceForm(PREFIX + "heliodor", "", gameAddress)))),
            operator, "step 2");
        Row app = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(PREFIX + "heliodor")).first();
        assertThat(app).as("step 2: the game server exists").isNotNull();
        int appId = app.get(InstanceModel.ID);
        assertThat(new InstanceVariables().valuesFor(appId)).as("step 2: its answers are its variables")
            .containsEntry("VERSION", "LATEST").containsEntry("TYPE", "PAPER").containsEntry("MEMORY", "1G")
            .containsEntry("EULA", "true");
        assertThat(InstanceModel.settingsOf(app)).as("step 2: no environment row repeats them")
            .doesNotContainKey(InstanceKindFields.ENVIRONMENT_VARIABLES)
            .containsEntry(InstanceKindFields.PLAY_PAGE, true);

        // 3. Its front door is Play, which leads the strip; its Startup follows it, before the overview. The strip
        //    names the address players type and draws only the gauges with something to say: no "Not measured".
        running(appId, InstanceModel.STATUS_RUNNING);
        assertThat(adminGet(CmsRoutes.open("admin", HohenheimSlugs.INSTANCES, appId).toUrl()).headers()
                .firstValue("location").orElse(""))
            .as("step 3: the app opens on its Play tab").contains("/admin/instances/" + appId + "/page/play");
        String play = adminGet("/admin/instances/" + appId + "/page/play").body();
        assertThat(List.of(play.indexOf("/admin/instances/" + appId + "/page/play\""),
                play.indexOf("/admin/instances/" + appId + "/page/startup\""),
                play.indexOf("/admin/instances/" + appId + "/page/overview\"")))
            .as("step 3: Play leads the strip, Startup after it, then the overview")
            .doesNotContain(-1).isSorted();
        assertThat(play).as("step 3: the strip names the address players type")
            .contains("data-play-strip").contains("Players connect to").contains(gameAddress)
            .contains("data-play-gauges");
        assertThat(play).as("step 3: a gauge without a reading says nothing of why")
            .doesNotContain("Not measured").doesNotContain("No disk limit applies");
        assertThat(play).as("step 3: the live console with its command line").contains("data-console-command");
        assertThat(play).as("step 3: its package's cards stand beside it, empty while the server does not answer")
            .contains("data-play-package").contains("data-game-card").doesNotContain("data-game-players");

        // 4. Running: Start, Restart and Stop are all in sight, Start dead saying why; no web-app Deploy.
        assertThat(powerButton(play, "deploy_instance")).as("step 4: Start reads Start").contains("Start")
            .doesNotContain("Deploy");
        assertThat(actionTag(play, "deploy_instance")).as("step 4: and is dead")
            .contains(" disabled");
        assertThat(play).as("step 4: saying it runs already").contains("It is running already");
        assertThat(List.of(actionTag(play, "restart_instance_now"),
                actionTag(play, "stop_instance_now")))
            .as("step 4: Restart and Stop are in sight and offered").allSatisfy(tag ->
                assertThat(tag).isNotEmpty().doesNotContain(" disabled"));

        // 5. One state word: the verdict beside the title on every tab, there with how long it runs, and no second
        //    word on the overview's Details; under the title the template's description, not its kind and host.
        String overview = adminGet("/admin/instances/" + appId + "/page/overview").body();
        assertThat(List.of(play, overview)).as("step 5: the state stands beside the title, with how long it runs")
            .allSatisfy(page -> assertThat(page).contains("data-cms-record-state").contains("Running for 2h 46m"));
        assertThat(overview).as("step 5: the Details card says no second state word").doesNotContain(">Working<");
        String lead = leadOf(play);
        assertThat(lead).as("step 5: the lead describes it, never its kind and host")
            .isNotBlank().doesNotContain("Docker container");
        PanelResourceCalls.patch("admin", HohenheimSlugs.INSTANCES, appId,
            Map.of(InstanceModel.DESCRIPTION.getName(), "Blackblock Season 8 on Minecraft 1.21.10"), operator);
        assertThat(leadOf(adminGet("/admin/instances/" + appId + "/page/play").body()))
            .as("step 5: its own description, written where its name is")
            .isEqualTo("Blackblock Season 8 on Minecraft 1.21.10");
        PanelResourceCalls.patch("admin", HohenheimSlugs.INSTANCES, appId,
            Map.of(InstanceModel.DESCRIPTION.getName(), ""), operator);
        assertThat(leadOf(adminGet("/admin/instances/" + appId + "/page/play").body()))
            .as("step 5: emptied, the template's again").isEqualTo(lead);

        // 6. The command line is in view without scrolling at 1280x800, and in view at a phone's 390.
        page.setViewportSize(1280, 800);
        navigateToApp("/admin/instances/" + appId + "/page/play");
        waitForHydration();
        assertThat(commandLineBottom()).as("step 6: the command line is in the window at 1280x800")
            .isGreaterThan(0).isLessThanOrEqualTo(800);
        assertThat((Boolean) page.evaluate("() => document.scrollingElement.scrollHeight <= innerHeight + 1"))
            .as("step 6: and the page does not scroll to reach it").isTrue();
        shoot(reporter, "play-running-1440", 1440, 900);
        page.setViewportSize(390, 844);
        navigateToApp("/admin/instances/" + appId + "/page/play");
        waitForHydration();
        double phoneBottom = commandLineBottom();
        shoot(reporter, "play-running-390", 390, 844);
        assertThat(phoneBottom).as("step 6: the command line is in the window at 390 wide")
            .isGreaterThan(0).isLessThanOrEqualTo(844);

        // 6b. Starting: its state with its seconds, the console's log as it comes.
        running(appId, InstanceModel.STATUS_STARTING);
        String starting = adminGet("/admin/instances/" + appId + "/page/play").body();
        assertThat(starting).as("step 6b: starting, with its seconds").containsPattern("Starting, 3[89]s");
        assertThat(starting).as("step 6b: its live console").contains("<pl-terminal");
        page.setViewportSize(1440, 900);
        navigateToApp("/admin/instances/" + appId + "/page/play");
        waitForHydration();
        shoot(reporter, "play-starting-1440", 1440, 900);

        // 7. Stopped: Start offered, Restart and Stop in sight and dead saying nothing runs; the state says since
        //    when; the console shows the last lines it printed, quiet, its command line saying why it takes none; and
        //    memory and CPU, with nothing to say while it is down, are left out.
        running(appId, InstanceModel.STATUS_STOPPED);
        Row episode = Models.get(InstanceLogModel.class).createEmptyRow();
        episode.set(InstanceLogModel.INSTANCE_ID, appId);
        episode.set(InstanceLogModel.HANDLE, "heliodor");
        episode.set(InstanceLogModel.LOG_TEXT, "[19:11:31 INFO]: Stopping server\n[19:11:32 INFO]: Saving worlds\n"
            + "[19:12:04 INFO]: Closing Server\n");
        episode.set(InstanceLogModel.LINE_COUNT, 3);
        Models.get(InstanceLogModel.class).save(episode);
        History.event(Models.get(InstanceModel.class), appId, Change.fact(HohenheimActivityAction.STOPPED,
            Map.of(HohenheimActivityAction.HANDLE_KEY, "heliodor")));
        String stopped = adminGet("/admin/instances/" + appId + "/page/play").body();
        assertThat(actionTag(stopped, "deploy_instance"))
            .as("step 7: Start is offered").isNotEmpty().doesNotContain(" disabled");
        assertThat(List.of(actionTag(stopped, "restart_instance_now"),
                actionTag(stopped, "stop_instance_now")))
            .as("step 7: Restart and Stop stay in sight, dead").allSatisfy(tag ->
                assertThat(tag).contains(" disabled"));
        assertThat(stopped).as("step 7: saying nothing runs").contains("It is not running");
        assertThat(stopped).as("step 7: the state says since when").contains("Stopped since ");
        assertThat(stopped).as("step 7: the console's last lines, quiet").contains("data-console-last")
            .contains("Closing Server").doesNotContain("<pl-terminal");
        assertThat(stopped).as("step 7: its command line says why it takes none")
            .contains("data-console-command-stopped").contains("Start the server to send a command");
        assertThat(stopped).as("step 7: memory and CPU are left out while it is down")
            .doesNotContain("Not measured").doesNotContain("hh-instance-gauges");
        page.setViewportSize(1440, 900);
        navigateToApp("/admin/instances/" + appId + "/page/play");
        waitForHydration();
        shoot(reporter, "play-stopped-1440", 1440, 900);

        // 8. Startup: the plain answers shown, the secret never (the starter's generated RCON password, a secret
        //    question); a save writes the same variables the create wrote.
        new InstanceVariables().setValue(appId, null, "RCON_PASSWORD", VariableKind.SECRET.token(),
            "rcon-secret-heliodor-0042");
        String startup = adminGet("/admin/instances/" + appId + "/page/startup").body();
        assertThat(startup).as("step 8: the questions with their help")
            .contains("name=\"variables.TYPE\"").contains("Paper and Purpur run plugins");
        assertThat(List.of("VERSION", "TYPE", "MEMORY", "EULA", "RCON_PASSWORD"))
            .as("step 8: in the template's order, the RCON password last")
            .isSortedAccordingTo(Comparator.comparingInt(key -> startup.indexOf("name=\"variables." + key + "\"")));
        assertThat(partOf(startup, "data-cms-page-action-form", "</form>"))
            .as("step 8: as the form's own, under no Variables heading (the strip names the tab beside it so)")
            .contains("name=\"variables.TYPE\"").doesNotContain(">Variables<");
        assertThat(startup).as("step 8: the version a choice the template lists, choices by their words")
            .contains("The newest release").contains("2 GB");
        assertThat(startup).as("step 8: Save and Save and restart, two buttons")
            .contains("data-cms-page-action-submit").contains("data-cms-page-action-press=\"restart\"")
            .contains("Save and restart");
        assertThat(startup).as("step 8: a secret never is").doesNotContain("rcon-secret-heliodor-0042");
        navigateToApp("/admin/instances/" + appId + "/page/startup");
        waitForHydration();
        shoot(reporter, "startup-1440", 1440, 1300);
        assertThat(page.locator("[name='variables.RCON_PASSWORD'] input").first().inputValue())
            .as("step 8: the secret's field opens empty").isEmpty();
        OperationPipeline.invoke(OperationRequest.of(InstanceVariableOperations.SAVE_STARTUP,
                CmsPlacementSurface.ADMIN_ACTION).caller(operator).subjects(List.of(app))
            .form(Map.of("variables", Map.of("VERSION", "1.21.10", "TYPE", "FABRIC", "MEMORY", "2G",
                "EULA", "true", "RCON_PASSWORD", ""))));
        assertThat(new InstanceVariables().valuesFor(appId)).as("step 8: the answers saved, the blank secret kept")
            .containsEntry("VERSION", "1.21.10").containsEntry("TYPE", "FABRIC").containsEntry("MEMORY", "2G")
            .containsEntry("RCON_PASSWORD", "rcon-secret-heliodor-0042");

        // 8b. A server running what is already in its files says its own version: beside CUSTOM the version takes
        //     any text, by the Startup save and by variable_set's writer alike, and the Startup opens on it; beside
        //     Paper the same kind of text is refused in words.
        OperationPipeline.invoke(OperationRequest.of(InstanceVariableOperations.SAVE_STARTUP,
                CmsPlacementSurface.ADMIN_ACTION).caller(operator).subjects(List.of(app))
            .form(Map.of("variables", Map.of("VERSION", "25w14craftmine", "TYPE", "CUSTOM", "MEMORY", "2G",
                "EULA", "true", "RCON_PASSWORD", ""))));
        assertThat(new InstanceVariables().valuesFor(appId)).as("step 8b: its own version saved beside CUSTOM")
            .containsEntry("VERSION", "25w14craftmine").containsEntry("TYPE", "CUSTOM");
        assertThat(adminGet("/admin/instances/" + appId + "/page/startup").body())
            .as("step 8b: the Startup opens on it").contains("25w14craftmine");
        new InstanceVariables().setPlainValue(appId, "VERSION", "25w15a");
        assertThat(new InstanceVariables().valuesFor(appId)).as("step 8b: variable_set's writer takes it too")
            .containsEntry("VERSION", "25w15a");
        new InstanceVariables().setPlainValue(appId, "TYPE", "PAPER");
        assertThatThrownBy(() -> new InstanceVariables().setPlainValue(appId, "VERSION", "25w16a"))
            .as("step 8b: beside Paper it is no release the template lists").isInstanceOf(Violations.class);

        // 9. A container from no template keeps its ordinary page: no Play, no Startup, its overview the door.
        assertThat(adminGet(CmsRoutes.open("admin", HohenheimSlugs.INSTANCES, holderId).toUrl()).headers()
                .firstValue("location").orElse(""))
            .as("step 9: it opens on its overview").contains("/admin/instances/" + holderId + "/page/overview");
        assertThat(adminGet("/admin/instances/" + holderId + "/page/overview").body())
            .as("step 9: with neither Play nor Startup in its strip")
            .doesNotContain("/page/play\"").doesNotContain("/page/startup\"");
    }

    /**
     * A second game, nothing like Minecraft: asked by RCON alone, a count and a map, one action without input and the
     * Change map quick command taking one; its Players tab lists its fighters with how long each one is in, read from
     * the one status line that says both (as a Source server's status does), and declares no operator and no switch.
     */
    private static final String ARENA_PACKAGE = """
        {
          "v": 1,
          "name": "Arena",
          "headline": "fighters",
          "asks": {
            "admin": {"protocol": "hohenheim:rcon", "port": "rcon", "password": "ADMIN_PASSWORD"}
          },
          "facts": {
            "fighters": {"type": "hohenheim:count", "label": "fighters in", "ask": "admin", "send": "status",
                         "pattern": "fighters (\\\\d+)/(\\\\d+)"},
            "map": {"type": "hohenheim:text", "label": "Map", "ask": "admin", "send": "map"},
            "fighter_names": {"type": "hohenheim:players", "label": "Fighters", "ask": "admin", "send": "users",
                              "pattern": "\\"([^\\"]+)\\"", "each": true},
            "fighter_times": {"type": "hohenheim:online_times", "label": "In for", "ask": "admin", "send": "users",
                              "pattern": "\\"([^\\"]+)\\" (\\\\d+(?::\\\\d\\\\d){1,2})", "each": true}
          },
          "actions": {
            "save": {"label": "Save the match", "send": "save-match"},
            "change_map": {"label": "Change map", "send": "changelevel {text}", "inputs": {"text": {"label": "Map"}}}
          },
          "cards": [
            {"widget": "hohenheim:game_facts", "title": "Match", "facts": ["fighters", "map"]}
          ],
          "lists": {
            "fighters": {"label": "Fighters", "fact": "fighter_names", "actions": [], "columns": ["fighter_times"]}
          },
          "commands": ["change_map", "save"]
        }
        """;

    /**
     * A game server draws its page from its template's game package: one asking per app however many cards follow
     * it, the players card listing who RCON says is online with each one's menu, the World card the ping's facts; the
     * Players tab marks the operator and stands the whitelist's switch as the server's own files say, a press of it
     * sending the package's line; Kick sends its line through the console's writer; a stopped server's cards say
     * nothing; a second game's package draws its own facts and how long each player is in, and nothing it does not
     * declare; the template's Game page reads the package to an operator; a malformed package is refused when it is
     * saved, naming its line.
     */
    @Test
    void aGamePackageDrawsThePlayPageFromTheRunningServer(TestReporter reporter) throws Exception {
        int templateId = minecraft.get(InstanceTemplateModel.ID);
        List<InstanceFigures.Figure> figures = new CopyOnWriteArrayList<>();
        try (FakeMinecraftServer server = FakeMinecraftServer.start(0, 20).withRcon("rcon-g2-secret")) {
            server.playing("skerit", "Woutie_");
            int appId = packagedApp(PREFIX + "mc-heliodor", templateId, null, server, "RCON_PASSWORD");
            Row app = Models.get(InstanceModel.class).findById(appId);

            // 1. Two viewers of the app (the players card and the overview, say) share ONE asking: one ping, one
            //    RCON sign-in carrying the one line its facts send.
            Map<Integer, InstanceFigures.Subscription> first = InstanceFigures.subscribe(List.of(app), figures::add);
            Map<Integer, InstanceFigures.Subscription> second = InstanceFigures.subscribe(List.of(app), figure -> { });
            try {
                Poll.until("step 1: the server answered", Duration.ofSeconds(10), () -> figures.stream()
                    .anyMatch(figure -> figure.state() == LiveFigureState.ANSWERING));
                InstanceFigures.Figure answered = figures.stream()
                    .filter(figure -> figure.state() == LiveFigureState.ANSWERING).findFirst().orElseThrow();
                assertThat(InstanceFigures.viewers(appId)).as("step 1: two viewers").isEqualTo(2);
                assertThat(List.of(server.answered(), server.signIns())).as("step 1: asked once by each protocol")
                    .containsExactly(1, 1);
                assertThat(server.commands()).as("step 1: RCON was sent the one line its facts send")
                    .containsExactly("list");
                assertThat(answered.facts()).as("step 1: the facts the package declares, read from the answers")
                    .containsEntry("player_names", List.of("skerit", "Woutie_"))
                    .containsEntry("version", "Paper 1.21.4").containsEntry("motd", "fake");
                assertThat(List.of(answered.online(), answered.capacity())).as("step 1: its headline count")
                    .containsExactly(2, 20);

                // 2. Play draws the package's cards: the players with their menus, the World facts. A menu's actions
                //    are drawn when it first opens (plumage's closed menus send none of their rows with the page),
                //    so they are asserted below, in the browser, by opening the menu as an operator does.
                String play = adminGet("/admin/instances/" + appId + "/page/play").body();
                assertThat(play).as("step 2: the players card lists who is online, each with a menu")
                    .contains("data-game-player=\"skerit\"").contains("data-game-player=\"Woutie_\"")
                    .contains("aria-label=\"What to do with skerit\"")
                    .contains("aria-label=\"What to do with Woutie_\"");
                assertThat(play).as("step 2: and the World card its version").contains("World")
                    .contains("data-game-fact=\"version\"").contains("Paper 1.21.4");
                assertThat(play).as("step 2: the players card counts who is online and links the Players tab")
                    .contains("2 of 20 online").contains("data-game-all-players")
                    .contains("/admin/instances/" + appId + "/page/players");
                page.setViewportSize(1440, 900);
                navigateToApp("/admin/instances/" + appId + "/page/play");
                waitForHydration();
                page.waitForSelector("[data-game-player=\"skerit\"]");
                shoot(reporter, "play-package-1440", 1440, 900);
                shoot(reporter, "play-package-1280", 1280, 800);
                shoot(reporter, "play-package-390", 390, 1500);
                page.locator("button[aria-label=\"What to do with skerit\"]").click();
                page.waitForSelector("form[data-game-action=\"kick\"]");
                assertThat((List<?>) page.locator("form.hh-game-action").evaluateAll(
                        "forms => forms.map(form => form.dataset.gameAction + '=' + (form.player || {}).value)"))
                    .as("step 2: THE ASSERTION, skerit's menu opened offers Kick, Make operator and Ban for him")
                    .isEqualTo(List.of("kick=skerit", "op=skerit", "ban=skerit"));
                page.keyboard().press("Escape");

                // 2b. Nobody had the Players tab open, so its lists were never asked. A Players tab's viewer joins
                //     the same ONE asking: the next RCON exchange carries the lists' lines with the players line,
                //     and the tab draws each list's rows with their menus and the whitelist's own field. The whitelist
                //     is past the most a list holds (R6: 990 names), so its card says how many more there are. Who
                //     is an operator and whether the whitelist is on are read in the same round from the server's own
                //     files in its data folder (ops.json, server.properties), which no command of the game tells.
                server.answer("banlist players",
                    "There are 1 ban(s):Griefer_X was banned by Server: Banned by an operator.");
                StringBuilder whitelisted = new StringBuilder("There are 990 whitelisted player(s): skerit, LotteBuilds");
                for (int member = 0; member < 988; member++) {
                    whitelisted.append(", member_").append(member);
                }
                server.answer("whitelist list", whitelisted.toString());
                InstanceVolumes.declare(appId, "data", "/data", null, false);
                InstanceVolumes.mountsFor(appId, HostModel.nameOf(HostModel.localHostId()), null);
                String filesHandle = daemon.seedRunning(appId);
                daemon.filesOf(filesHandle).directory("/data")
                    .file("/data/ops.json", "[{\"uuid\": \"6f3b2c1a\", \"name\": \"skerit\", \"level\": 4}]")
                    .file("/data/server.properties", "motd=fake\nwhite-list=true\nmax-players=20\n");
                int signInsBefore = server.signIns();
                // The two viewers above and the Play page the browser still shows.
                int viewersBefore = InstanceFigures.viewers(appId);
                List<InstanceFigures.Figure> listed = new CopyOnWriteArrayList<>();
                long opened = Now.millis();
                Map<Integer, InstanceFigures.Subscription> players = InstanceFigures.subscribe(List.of(app),
                    listed::add, id -> { }, true);
                try {
                    Poll.until("step 2b: the lists were asked", Duration.ofSeconds(15), () -> listed.stream()
                        .anyMatch(figure -> figure.facts().containsKey("banned")));
                    InstanceFigures.Figure lists = listed.stream()
                        .filter(figure -> figure.facts().containsKey("banned")).findFirst().orElseThrow();
                    assertThat(InstanceFigures.viewers(appId)).as("step 2b: the tab joined the one asking")
                        .isEqualTo(viewersBefore + 1);
                    assertThat(lists.at() - opened).as("step 2b: asked at once, not an interval after the last round")
                        .isLessThan(InstanceFigures.INTERVAL.toMillis() / 2);
                    assertThat(server.signIns() - signInsBefore).as("step 2b: in ONE RCON exchange").isEqualTo(1);
                    assertThat(server.commands().subList(server.commands().size() - 3, server.commands().size()))
                        .as("step 2b: carrying the players line and the two lists' lines")
                        .containsExactly("list", "banlist players", "whitelist list");
                    assertThat(lists.facts()).as("step 2b: each list read from its answer")
                        .containsEntry("banned", List.of("Griefer_X"));
                    assertThat(List.<Object>copyOf((List<?>) lists.facts().get("whitelisted")))
                        .as("step 2b: the whitelist's first names")
                        .hasSize(GameFactTypes.MAX_PLAYERS).startsWith("skerit", "LotteBuilds");
                    assertThat(lists.facts()).as("step 2b: THE ASSERTION, its operators and its whitelist switch read"
                            + " from its own files, never by a command")
                        .containsEntry("operators", List.of("skerit")).containsEntry("whitelisting", true);
                    assertThat(GameReads.linesOf(GamePackages.of(app), lists, TenantConduits.operator()).stream()
                            .filter(line -> List.of("operators", "whitelisting").contains(line.name()))
                            .map(line -> line.name() + "=" + line.value()).toList())
                        .as("step 2b: an app's read says them in tool words, as the tab draws them")
                        .containsExactly("operators=skerit", "whitelisting=on");
                    String tab = adminGet("/admin/instances/" + appId + "/page/players").body();
                    assertThat(tab).as("step 2b: the main card shows who is online, its first view")
                        .contains("data-game-row=\"skerit\"").contains("data-game-row=\"Woutie_\"")
                        .doesNotContain("data-game-row=\"Griefer_X\"")
                        .contains("data-cms-child-views=\"game-players\"").contains("game-players.shown=banned");
                    String banned = adminGet("/admin/instances/" + appId
                        + "/page/players?game-players.shown=banned").body();
                    assertThat(banned).as("step 2b: its Banned view shows who is banned, the whitelist unmoved")
                        .contains("data-game-row=\"Griefer_X\"").doesNotContain("data-game-row=\"Woutie_\"")
                        .contains("data-game-row=\"LotteBuilds\"");
                    assertThat(tab).as("step 2b: the whitelist beside it, by its own words, counted under its title")
                        .contains("Whitelist").contains("data-game-row=\"LotteBuilds\"")
                        .contains("data-cms-child-list-beside").contains(GameFactTypes.MAX_PLAYERS + " players");
                    assertThat(tab).as("step 2b: THE ASSERTION, and how many more it has, in the words a read ends with")
                        .contains("data-game-lists-more").contains("490 more");
                    assertThat(tab).as("step 2b: each online row with its menu, the whitelist with its field")
                        .contains("aria-label=\"What to do with skerit\"").contains("data-game-list-add=\"whitelist\"");
                    assertThat(tab).as("step 2b: THE ASSERTION, a whitelist row's one action is its cross")
                        .containsPattern("<form[^>]*class=\"hh-game-action hh-game-action-alone\"[^>]*"
                            + "data-game-action=\"whitelist_remove\"");
                    Matcher marks = Pattern.compile("<span class=\"hh-game-player-fact\" data-quiet[^>]*>([^<]*)<")
                        .matcher(tab);
                    List<Integer> markedAt = new ArrayList<>();
                    List<String> markWords = new ArrayList<>();
                    while (marks.find()) {
                        markedAt.add(marks.start());
                        markWords.add(marks.group(1).strip());
                    }
                    assertThat(List.of(markWords, markedAt.size() == 1
                            && tab.indexOf("data-game-row=\"skerit\"") < markedAt.getFirst()
                            && markedAt.getFirst() < tab.indexOf("data-game-row=\"Woutie_\"")))
                        .as("step 2b: THE ASSERTION, the one operator online marked on his own row alone")
                        .containsExactly(List.of("Operator"), true);
                    assertThat(tab).as("step 2b: Minecraft tells no join times: no Online for column")
                        .doesNotContain("data-column=\"" + GameFactTypes.columnOf(GameFactTypes.ONLINE_TIMES) + "\"")
                        .doesNotContain("Online for");
                    assertThat(tab).as("step 2b: THE ASSERTION, the whitelist's switch stands on, its press turning"
                            + " it off, in the package's words")
                        .containsPattern("data-game-list-switch=\"whitelist\"[^>]*data-on")
                        .contains("data-game-action=\"whitelist_off\"")
                        .contains("Only players on this list may join")
                        .doesNotContain("data-game-action=\"whitelist_on\"");
                    assertThat(banned).as("step 2b: a banned row offers its pardon")
                        .contains("data-game-action=\"pardon\"");
                    page.setViewportSize(1440, 1010);
                    navigateToApp("/admin/instances/" + appId + "/page/players");
                    waitForHydration();
                    page.waitForSelector("[data-game-row=\"skerit\"]");
                    // The head's own link (the Players tab's) admitted and following: its count, never "Not answering".
                    Poll.until("step 2b: the head follows the figure", Duration.ofSeconds(10), () ->
                        page.locator("[data-game-lists-count]").count() == 1
                            && page.locator("[data-game-lists-quiet]").count() == 0);
                    assertThat(page.locator("[data-game-lists-count]").innerText().strip())
                        .as("step 2b: how many are online").isEqualTo("2 of 20 online");
                    shoot(reporter, "players-1440", 1440, 1010);
                    shoot(reporter, "players-390", 390, 1500);
                    page.locator("button[aria-label=\"What to do with skerit\"]").first().click();
                    page.waitForSelector("form.hh-game-action:not(.hh-game-action-alone)[data-game-action=\"kick\"]");
                    assertThat(List.<Object>copyOf((List<?>) page.locator("form.hh-game-action:has([name=player])")
                            .evaluateAll("forms => forms.map(f => f.dataset.gameAction + '=' + f.player.value)")))
                        .as("step 2b: an online row's menu opened offers Kick for its player")
                        .contains("kick=skerit");
                    // Each row is the submit of its own form and says its name itself: Ban asks first and Cancel sends
                    // nothing, Kick asks nothing and is sent once.
                    String ban = "form[data-game-action=\"ban\"] pl-dropdown-menu-item:visible";
                    BoundedAssertions.assertThat(page.locator(ban + " > button[role=menuitem]"))
                        .hasAccessibleName("Ban");
                    page.locator(ban).click();
                    page.waitForSelector(".pl-alertdialog-modal[data-open]");
                    page.locator("pl-button[data-cms-confirm-cancel]").click();
                    page.waitForCondition(() -> page.locator(".pl-alertdialog-modal[data-open]").count() == 0);
                    page.locator("button[aria-label=\"What to do with skerit\"]").first().click();
                    waitForNavigationRendered(() ->
                        page.locator("form[data-game-action=\"kick\"] pl-dropdown-menu-item:visible").click());
                    Poll.until("step 2b: Kick's line was sent", Duration.ofSeconds(10), () ->
                        server.commands().contains("kick skerit"));
                    assertThat(server.commands()).as("step 2b: THE ASSERTION, Kick sent once and the cancelled Ban never")
                        .containsOnlyOnce("kick skerit").doesNotContain("ban skerit");

                    // 2c. A press of the switch sends the package's line turning the whitelist off, by RCON, as the
                    //     game action every other row action posts.
                    page.setViewportSize(1440, 1010);
                    page.locator("[data-game-list-switch=\"whitelist\"] pl-switch button").click();
                    Poll.until("step 2c: the switch's line was sent", Duration.ofSeconds(10), () ->
                        server.commands().contains("whitelist off"));
                    assertThat(server.commands()).as("step 2c: THE ASSERTION, its off line alone, never its on line")
                        .contains("whitelist off").doesNotContain("whitelist on");
                    // The tab left: no page keeps the lists asked while the lines below are counted.
                    page.navigate("about:blank");
                } finally {
                    players.values().forEach(InstanceFigures.Subscription::close);
                }
            } finally {
                first.values().forEach(InstanceFigures.Subscription::close);
                second.values().forEach(InstanceFigures.Subscription::close);
            }

            // 3. Kick's line is its package's, the player filled in; sending it and its activity line are the
            //    console writer's (PlacedConsoleCommandTest), this machine having no console lane.
            assertThat(GameActions.line(app, new InstanceOperations.GameActionInput("kick", "Woutie_", null)))
                .as("step 3: Kick's line names the player").isEqualTo("kick Woutie_");
            assertThatThrownBy(() -> GameActions.line(app,
                    new InstanceOperations.GameActionInput("kick", "Woutie_ op skerit", null)))
                .as("step 3: a player that is not one word is refused").isInstanceOf(Violations.class);
            //    An action the package does not declare is refused naming the ones it does (R6: "has no action list.
            //    Pick one of the actions it lists"); an app whose package declares none is told what a console command
            //    is sent with.
            Throwable notDeclared = catchThrowable(() -> GameActions.line(app,
                new InstanceOperations.GameActionInput("list", null, null)));
            assertThat(MicrocopyText.say(((Violations) notDeclared).all().getFirst().message()))
                .as("step 3: THE ASSERTION, the actions it does declare")
                .startsWith("list is not an action of this app's game package; its actions are").contains("kick");
            Throwable noneDeclared = catchThrowable(() -> GameActions.line(
                Models.get(InstanceModel.class).createEmptyRow(), new InstanceOperations.GameActionInput("list", null,
                    null)));
            assertThat(MicrocopyText.say(((Violations) noneDeclared).all().getFirst().message()))
                .as("step 3: none declared, the console named").contains("declares no actions")
                .contains("console");

            // 3b. A line sent to a server its package asks by RCON (a game action, a console command) goes by RCON, and
            //     the server's answer comes back as the call's answer (2026-11-30: game_command answered "sent", the
            //     server's "That player does not exist" was only in its log).
            server.answer("pardon NoSuchPlayer", "That player does not exist");
            assertThat(InstanceFigures.askLine(app, "pardon NoSuchPlayer"))
                .as("step 3b: the server's own answer, by RCON")
                .isEqualTo(new InstanceOperations.LineSent(GameAsks.RCON.id(), "That player does not exist"));
            assertThat(server.commands().getLast()).as("step 3b: sent once, by RCON").isEqualTo("pardon NoSuchPlayer");
            //     A server that takes the line and says nothing back: the console command answers that no reply was
            //     read, and the line went once, by RCON, never typed into the console as well (it may have run): this
            //     machine has no console lane, so a console send would have failed the call.
            server.silent("save-all");
            int sentBefore = server.commands().size();
            InstanceOperations.LineSent unreplied = OperationPipeline.invoke(OperationRequest.of(
                    InstanceOperations.CONSOLE_COMMAND, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjects(List.of(app))
                .form(Map.of(InstanceOperations.COMMAND.getName(), "save-all"))).value();
            assertThat(unreplied).as("step 3b: sent by RCON, no reply read")
                .isEqualTo(new InstanceOperations.LineSent(GameAsks.RCON.id(), null));
            assertThat(server.commands().subList(sentBefore, server.commands().size()))
                .as("step 3b: the line went once").containsExactly("save-all");

            // 3c. Its published ports moved after its container started (R5: a boot step gave an app fixed host ports
            //     while its container kept its old ones): its silent server's reason names the owed deploy, never a
            //     server that does not listen; a container that does publish the port it was asked on is told to
            //     look whether its server listens.
            int moved;
            try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                moved = free.getLocalPort();
            }
            InstanceFigures.Target movedTarget = new InstanceFigures.Target(appId, GamePackages.of(app),
                Map.of("game", moved), PublishedPortProbe.local(), InstanceStatus.RUNNING, null);
            String container = daemon.seedRunning(appId, 25565, server.port());
            try {
                InstanceFigures.Figure owedRead = InstanceFigures.read(movedTarget, null);
                InstanceFigures.Untold owed = owedRead.untold().get("players");
                assertThat(owed.why()).as("step 3c: THE ASSERTION, the owed deploy is the reason")
                    .isEqualTo(InstanceFigures.Why.DEPLOY_OWED);
                assertThat(MicrocopyText.say(owed.words())).as("step 3c: in words naming the port and the deploy")
                    .contains("does not publish host port " + moved).contains("deploy it to put them in place");
                //     Said once, on the state, never again on each fact it silences (R7's R5: game_state, players,
                //     version and motd each said it).
                assertThat(owedRead.untold().values()).as("step 3c: several facts silenced by it")
                    .filteredOn(untold -> untold.why() == InstanceFigures.Why.DEPLOY_OWED).hasSizeGreaterThan(1);
                assertThat(GameReads.linesOf(GamePackages.of(app), owedRead, TenantConduits.operator()).stream()
                        .filter(line -> line.value().contains("deploy it to put them in place"))
                        .map(RecordReadLines.Line::name).toList())
                    .as("step 3c: THE ASSERTION, the owed deploy said once, on the state").containsExactly("game_state");
                //     The read's state follows those facts: an answering figure (another of its asks answered, as
                //     RCON did on R6's moved status port) whose fact owes the deploy says the deploy is owed, never
                //     "answering" beside "nothing answered".
                InstanceFigures.Figure answering = new InstanceFigures.Figure(0L, appId, LiveFigureState.ANSWERING,
                    0, 0, null, Map.of(), Map.of(), Set.of("banned"), null, Map.of("players", owed));
                assertThat(stateLine(GameReads.linesOf(GamePackages.of(app), answering, TenantConduits.operator())))
                    .as("step 3c: THE ASSERTION, the read's state says the owed deploy").doesNotContain("answering")
                    .contains("deploy it to put them in place");
                assertThat(stateLine(GameReads.linesOf(GamePackages.of(app), new InstanceFigures.Figure(0L, appId,
                        LiveFigureState.ANSWERING, 0, 0, null, Map.of(), Map.of(), Set.of("banned"), null, Map.of()),
                        TenantConduits.operator())))
                    .as("step 3c: owing nothing, it answers").isEqualTo(LiveFigureState.ANSWERING.token());
                //     A list cut at its bound says how many more there are, in a list of names' own words (R6: 500 of
                //     990 whitelisted names read as the whole list); GameAsksTest step 7 cuts a real answer so.
                List<String> shownNames = IntStream.range(0, 500).mapToObj(index -> "p" + index).toList();
                List<RecordReadLines.Line> cutRead = GameReads.linesOf(GamePackages.of(app), new InstanceFigures.Figure(
                    0L, appId, LiveFigureState.ANSWERING, 0, 0, null, Map.of("player_names", shownNames), Map.of(),
                    Set.of("player_names"), null, Map.of(), Map.of("player_names", 990)), TenantConduits.operator());
                assertThat(cutRead.stream().filter(line -> line.name().equals("player_names")).findFirst()
                        .orElseThrow().value()).as("step 3c: THE ASSERTION, the cut list says the rest is there")
                    .startsWith("p0, p1").contains("p499").endsWith("490 more");
                daemon.seedRunning(appId, 25565, moved);
                assertThat(InstanceFigures.read(movedTarget, null).untold().get("players").why())
                    .as("step 3c: published as asked, the server itself is looked at")
                    .isEqualTo(InstanceFigures.Why.NO_ANSWER);
            } finally {
                daemon.stopOutside(container);
            }

            // 3d. A backup of the running server holds its folder still for the snapshot's instant alone, by its
            //     package's lines through RCON, and keeps it running: the server is told save-off and save-all flush,
            //     then save-on, once each and in that order; the backup's answer says so, and the app's read says how
            //     its backups are taken. A snapshot that fails still sends save-on: a world never stays unsaved.
            String backupHandle = daemon.seedRunning(appId);
            String local = HostModel.nameOf(HostModel.localHostId());
            Row backupTarget = Models.get(BackupTargetModel.class).createEmptyRow();
            backupTarget.set(BackupTargetModel.NAME, PREFIX + "play-backups");
            backupTarget.set(BackupTargetModel.KIND, "hohenheim:filesystem");
            backupTarget.set(BackupTargetModel.SETTINGS, Map.of("path",
                Files.createTempDirectory("game-play-backups").toString()));
            Models.get(BackupTargetModel.class).save(backupTarget);
            int backupTargetId = backupTarget.get(BackupTargetModel.ID);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                .assign(InstanceModel.BACKUP_TARGET_ID, backupTargetId).updateAll();
            // Its folder lies on the local server's first area, a btrfs one here: an instant snapshot is what the
            // package's pause holds still (an area without one stops the app for a copy instead).
            HostFixtures.LocalHostState localBefore = HostFixtures.captureLocal();
            HostFixtures.giveLocalVolumeQuota();
            InstanceVolumes.declare(appId, "data", "/data", null, false);
            InstanceVolumes.mountsFor(appId, local, null);
            try {
                server.answer("save-all flush", "Saved the game");
                int pausedBefore = server.commands().size();
                var backedUp = OperationPipeline.invoke(OperationRequest.of(InstanceOperations.BACKUP,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                    .subjects(List.of(Models.get(InstanceModel.class).findById(appId))));
                assertThat(server.commands().subList(pausedBefore, server.commands().size()))
                    .as("step 3d: THE ASSERTION, its saving paused around the snapshot, each line once, in order")
                    .containsExactly("save-off", "save-all flush", "save-on");
                assertThat(daemon.callCount("stop:" + backupHandle)).as("step 3d: it was never stopped").isZero();
                assertThat(backedUp.told().stream().map(MicrocopyText::say).toList())
                    .as("step 3d: the backup's answer says how it was held still")
                    .contains("Its saving was paused for the snapshot, then resumed; it kept running.");
                assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, appId, TenantConduits.operator())
                        .get("backups taken"))
                    .as("step 3d: its read says how its backups are taken, in its package's lines")
                    .contains("pause its saving").contains("save-off, save-all flush").contains("save-on");

                int failedBefore = server.commands().size();
                FakeHostVolumes.DURING_SNAPSHOT.set(() -> {
                    throw new IllegalStateException("the host refused the snapshot");
                });
                assertThat(catchThrowable(() -> new InstanceBackups().backupNow(appId, backupTargetId,
                        BackupStorages.forTarget(backupTargetId))))
                    .as("step 3d: a snapshot that fails fails the backup").isInstanceOf(Violations.class);
                assertThat(server.commands().subList(failedBefore, server.commands().size()))
                    .as("step 3d: THE ASSERTION, and its saving is still resumed")
                    .containsExactly("save-off", "save-all flush", "save-on");

                // 3e. (R10 Q1) Its folder at its size limit cannot save: its backup, as the fresh backup a restore in
                //     place takes first, is refused in words naming the folder, before its saving is paused or
                //     anything is written, and leaves no failed backup row behind. Red on eb5e8894: it waited for a
                //     save that never came, said that, and left a failed row to delete.
                String dataPath = InstanceVolumes.hostPathFor(appId, "data");
                Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(appId))
                    .where(InstanceVolumeModel.NAME.eq("data"))
                    .assign(InstanceVolumeModel.QUOTA_BYTES, 2L * 1024 * 1024).bypassBehaviours().updateAll();
                Path world = storage.directoryOf(local, dataPath).resolve("world.mca");
                Files.write(world, new byte[1536 * 1024]);
                long rowsBefore = Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.INSTANCE_ID.eq(appId)).count();
                int fullBefore = server.commands().size();
                Throwable full = catchThrowable(() -> new InstanceBackups().backupNow(appId, backupTargetId,
                    BackupStorages.forTarget(backupTargetId)));
                assertThat(full).as("step 3e: refused").isInstanceOf(Violations.class);
                var fullWords = ((Violations) full).all().getFirst().message();
                assertThat(List.of(fullWords.key(), String.valueOf(fullWords.args().get("limit"))))
                    .as("step 3e: THE ASSERTION, the full folder and its limit")
                    .containsExactly("snapshot_folder_full", String.valueOf(2L * 1024 * 1024));
                assertThat(MicrocopyText.say(fullWords)).as("step 3e: by its name and code, never a wait that ran out")
                    .contains("its folder data (VO").doesNotContain("did not say");
                assertThat(List.of((long) (server.commands().size() - fullBefore), Models.get(InstanceBackupModel.class)
                        .find().where(InstanceBackupModel.INSTANCE_ID.eq(appId)).count()))
                    .as("step 3e: THE ASSERTION, its saving never paused and no backup row left")
                    .containsExactly(0L, rowsBefore);
                Files.delete(world);
                Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(appId))
                    .assign(InstanceVolumeModel.QUOTA_BYTES, (Long) null).bypassBehaviours().updateAll();
            } finally {
                localBefore.restore();
                FakeHostVolumes.DURING_SNAPSHOT.set(null);
                daemon.stopOutside(backupHandle);
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                    .assign(InstanceModel.BACKUP_TARGET_ID, (Integer) null).updateAll();
            }

            // 4. Stopped, the cards keep their titles and say nothing.
            running(appId, InstanceModel.STATUS_STOPPED);
            String stopped = adminGet("/admin/instances/" + appId + "/page/play").body();
            assertThat(stopped).as("step 4: the cards stand").contains("data-game-card");
            assertThat(stopped).as("step 4: with nothing in them").doesNotContain("data-game-player=")
                .doesNotContain("data-game-fact=");
            String stoppedTab = adminGet("/admin/instances/" + appId + "/page/players").body();
            assertThat(stoppedTab).as("step 4: the Players tab says quietly that it is stopped, listing nobody")
                .contains("data-game-lists-quiet").contains("Stopped").doesNotContain("data-game-row=");
            // No alert box in the page itself: the shell's own, closed, stand beside it on every page (the sign-in
            // dialog, the palette's failed search).
            assertThat(partOf(stoppedTab, "<main", "</main>")).as("step 4: quietly, in no alert")
                .contains("data-game-lists-quiet").doesNotContainPattern("<pl-alert[\\s>]");

            // 5. A second game's package draws its own facts, read by its own lines.
            server.answer("status", "fighters 7/24 bots 4");
            server.answer("map", "ctf_2fort");
            server.answer("users", "# 1 \"Scout_Ada\" 1:29:07 STEAM_1\n# 2 \"Heavy_Bo\" 04:12 STEAM_2");
            int arenaId = packagedApp(PREFIX + "arena", null, ARENA_PACKAGE, server, "ADMIN_PASSWORD");
            Row arena = Models.get(InstanceModel.class).findById(arenaId);
            List<InstanceFigures.Figure> arenaFigures = new CopyOnWriteArrayList<>();
            // Its Players tab watched too, so the round asks its list's lines with the rest.
            Map<Integer, InstanceFigures.Subscription> watching = InstanceFigures.subscribe(List.of(arena),
                arenaFigures::add, id -> { }, true);
            try {
                Poll.until("step 5: the arena answered", Duration.ofSeconds(10), () -> arenaFigures.stream()
                    .anyMatch(figure -> figure.state() == LiveFigureState.ANSWERING));
                InstanceFigures.Figure match = arenaFigures.stream()
                    .filter(figure -> figure.state() == LiveFigureState.ANSWERING).findFirst().orElseThrow();
                assertThat(match.facts()).as("step 5: its count and its map")
                    .containsEntry("map", "ctf_2fort")
                    .containsEntry("fighters", Map.of("count", 7, "maximum", 24));
                assertThat(adminGet("/admin/instances/" + arenaId + "/page/play").body())
                    .as("step 5: its Match card draws them").contains("Match").contains("data-game-fact=\"map\"")
                    .contains("ctf_2fort").doesNotContain("data-game-players");
                String arenaPlay = adminGet("/admin/instances/" + arenaId + "/page/play").body();
                assertThat(arenaPlay).as("step 5: and its quick commands by the console, Change map asking its map")
                    .contains("data-game-command=\"change_map\"").contains("data-game-command=\"save\"")
                    .contains("Change map").contains("name=\"text\"");

                // 5b. Its Players tab draws how long each fighter is in, in the reader's hours and minutes, under
                //     Hohenheim's own column header; it declares no operator and no switch, so none is drawn, and
                //     the whitelist's line Minecraft's package sends is no action of it: refused in words, nothing
                //     sent.
                assertThat(match.facts()).as("step 5b: each fighter's time, read from the one status line")
                    .containsEntry("fighter_names", List.of("Scout_Ada", "Heavy_Bo"))
                    .containsEntry("fighter_times", Map.of("Scout_Ada", 5347L, "Heavy_Bo", 252L));
                String arenaPlayers = adminGet("/admin/instances/" + arenaId + "/page/players").body();
                assertThat(arenaPlayers).as("step 5b: THE ASSERTION, the Online for column with each one's time")
                    .contains("data-column=\"" + GameFactTypes.columnOf(GameFactTypes.ONLINE_TIMES) + "\"")
                    .contains("Online for").contains(">1h29m<").contains(">4m<");
                assertThat(arenaPlayers).as("step 5b: THE ASSERTION, no operator mark, no switch: it declares none")
                    .doesNotContain("hh-game-player-fact\" data-quiet").doesNotContain("data-game-list-switch")
                    .doesNotContain("data-column=\"" + GameFactTypes.columnOf(GameFactTypes.OPERATORS) + "\"");
                assertThat(GameReads.linesOf(GamePackages.of(arena), match, TenantConduits.operator()).stream()
                        .filter(line -> line.name().equals("fighter_times")).map(RecordReadLines.Line::value).toList())
                    .as("step 5b: an app's read says the times in tool words, as the column does")
                    .containsExactly("Scout_Ada 1h29m, Heavy_Bo 4m");
                Throwable undeclared = catchThrowable(() -> GameActions.line(arena,
                    new InstanceOperations.GameActionInput("whitelist_off", null, null)));
                assertThat(MicrocopyText.say(((Violations) undeclared).all().getFirst().message()))
                    .as("step 5b: THE ASSERTION, refused before any line is made, naming the actions it declares")
                    .startsWith("whitelist_off is not an action of this app's game package").contains("change_map");
            } finally {
                watching.values().forEach(InstanceFigures.Subscription::close);
            }
        }

        // 6. The template's Game page reads its package to an operator, with the template's export.
        String gamePage = adminGet(CmsRoutes.subpage("admin", HohenheimSlugs.INSTANCE_TEMPLATES, templateId,
            HohenheimSlugs.Tab.GAME_PAGE).toUrl()).body();
        assertThat(gamePage).as("step 6: how it asks, its facts, its actions and its cards")
            .contains("Server list ping").contains("RCON").contains("players online").contains("RCON, sending list")
            .contains("kick {player}").contains("data-game-page-cards");
        assertThat(gamePage).as("step 6: its password named by the variable that holds it, never its value")
            .contains("with the password of RCON_PASSWORD").doesNotContain("rcon-g2-secret");
        page.setViewportSize(1440, 900);
        navigateToApp(CmsRoutes.subpage("admin", HohenheimSlugs.INSTANCE_TEMPLATES, templateId,
            HohenheimSlugs.Tab.GAME_PAGE).toUrl());
        waitForHydration();
        Path out = Paths.get("build", "game-page-screens", "template-game-page-1440.png");
        page.screenshot(new Page.ScreenshotOptions().setPath(out).setFullPage(true));
        reporter.publishEntry("template-game-page-1440", out.toAbsolutePath().toString());

        // 7. A malformed package is refused when the template is saved through its form, naming the line at fault;
        //    the stored package stays. (A raw row save is no operator's lane: the form validates the kind's schema.)
        //    Only the package is posted: the kind's other settings are not what this step judges.
        Row edited = Models.get(InstanceTemplateModel.class).findById(templateId);
        Map<String, Object> settings = Map.of(GamePackages.SETTING, GameTemplateSeeder.MINECRAFT_PACKAGE.replace(
            "hohenheim:rcon", "hohenheim:telnet"));
        Throwable refused = catchThrowable(() -> PanelResourceCalls.patch("admin", HohenheimSlugs.INSTANCE_TEMPLATES,
            templateId, Map.of(InstanceTemplateModel.KIND.getName(), edited.get(InstanceTemplateModel.KIND),
                InstanceTemplateModel.SETTINGS.getName(), settings), TenantConduits.operator()));
        assertThat(refused).as("step 7: the save is refused").isInstanceOf(Violations.class);
        assertThat(((Violations) refused).all()).as("step 7: naming the protocol's line")
            .anySatisfy(violation -> {
                assertThat(violation.message().key()).isEqualTo("game_package_unknown");
                assertThat(String.valueOf(violation.message().args())).contains("7").contains("telnet");
            });
        assertThat(GamePackages.ofTemplate(Models.get(InstanceTemplateModel.class).findById(templateId)))
            .as("step 7: the stored package stays").isNotNull();
    }

    /**
     * A package building on another ("the Minecraft package, plus these"): Jelle's own variant adds an HTTP ask, a fact
     * read by it and one quick command to a base package and drops a card; it reads merged, its Game page says what it
     * builds on and marks what it adds; a change of the base reaches it at once; a cycle, an unknown base and a chain
     * too deep are refused naming the line of "extends"; its export carries it as written and says what it builds on,
     * and an import whose base this server lacks is refused in plain words.
     */
    @Test
    void aPackageBuildsOnAnotherAndFollowsItsChanges() throws Exception {
        // 1. A base template carrying the Minecraft package, and a variant building on it by the base's code.
        int baseId = packagedTemplate(PREFIX + "base", GameTemplateSeeder.MINECRAFT_PACKAGE);
        String baseCode = RecordCodes.codeUnjudged(InstanceTemplateModel.MODEL_ID, String.valueOf(baseId));
        String variantText = variantOf(baseCode);
        int variantId = packagedTemplate(PREFIX + "variant", variantText);
        GamePackage variant = GamePackages.ofTemplate(Models.get(InstanceTemplateModel.class).findById(variantId));
        assertThat(variant).as("step 1: the variant reads").isNotNull();
        assertThat(variant.asks().keySet()).as("step 1: the base's asks and its own HTTP ask")
            .containsExactly("ping", "rcon", "files", "api");
        assertThat(variant.facts()).as("step 1: its own fact beside the base's").containsKey("tps")
            .containsKey("player_names");
        assertThat(variant.commands()).as("step 1: its one quick command").containsExactly("restart_soon");
        assertThat(variant.cards()).as("step 1: the World card it removes is gone, the Players card stays")
            .extracting(GamePackage.Card::title).containsExactly("Players");
        assertThat(variant.lists()).as("step 1: the base's lists").containsKeys("online", "banned", "whitelist");
        assertThat(variant.basis()).as("step 1: what it builds on and adds")
            .isEqualTo(new GamePackage.Basis(baseCode, "Minecraft: Java Edition",
                Set.of("asks.api", "facts.tps", "actions.restart_soon", "commands.restart_soon"), Set.of()));

        // 2. Its Game page says what it builds on and marks what it adds; its document is the one written.
        String gamePage = adminGet(CmsRoutes.subpage("admin", HohenheimSlugs.INSTANCE_TEMPLATES, variantId,
            HohenheimSlugs.Tab.GAME_PAGE).toUrl()).body();
        assertThat(gamePage).as("step 2: builds on the base, by its code and name")
            .contains("data-game-page-builds-on").contains("Builds on " + baseCode + " (Minecraft: Java Edition)");
        assertThat(gamePage).as("step 2: its own entries marked (the ask, the fact, the action, the commands)")
            .contains("data-game-page-mark><pb-microcopy key=\"game_page_added\"");
        assertThat(gamePage.split("data-game-page-mark", -1).length - 1).as("step 2: and nothing of the base's")
            .isEqualTo(4);

        // 3. The base's action renamed: the variant reads it at once, with no copy to refresh.
        Row base = Models.get(InstanceTemplateModel.class).findById(baseId);
        base.set(InstanceTemplateModel.SETTINGS, Map.of("image", "itzg/minecraft-server", GamePackages.SETTING,
            GameTemplateSeeder.MINECRAFT_PACKAGE.replace("\"label\": \"Kick\"", "\"label\": \"Kick out\"")));
        Models.get(InstanceTemplateModel.class).save(base);
        assertThat(GamePackages.ofTemplate(Models.get(InstanceTemplateModel.class).findById(variantId))
            .actions().get("kick").label()).as("step 3: THE ASSERTION -- the base's change reaches it").isEqualTo(
            "Kick out");

        // 4. The base building on the variant would close a cycle: its save is refused on the line of "extends", and
        //    its stored package stays.
        String variantCode = RecordCodes.codeUnjudged(InstanceTemplateModel.MODEL_ID, String.valueOf(variantId));
        Row cycling = Models.get(InstanceTemplateModel.class).findById(baseId);
        cycling.set(InstanceTemplateModel.SETTINGS, Map.of("image", "itzg/minecraft-server", GamePackages.SETTING,
            "{\n  \"v\": 1,\n  \"name\": \"Loop\",\n  \"extends\": \"" + variantCode + "\"\n}"));
        Throwable cycle = catchThrowable(() -> Models.get(InstanceTemplateModel.class).save(cycling));
        assertThat(cycle).as("step 4: refused").isInstanceOf(Violations.class);
        assertThat(((Violations) cycle).all()).as("step 4: as a cycle, on line 4").anySatisfy(violation -> {
            assertThat(violation.message().key()).isEqualTo("game_package_cycle");
            assertThat(String.valueOf(violation.message().args())).contains("4").contains(variantCode);
        });
        assertThat(GamePackages.ofTemplate(Models.get(InstanceTemplateModel.class).findById(baseId)).name())
            .as("step 4: the base's package stays").isEqualTo("Minecraft: Java Edition");

        // 4b. A write that runs no save hook (a criteria update, as an import or another node's commit reaches this
        //     process) reaches the variant at once: the parents held are valid only at the templates' stored
        //     generation, which every committed template write advances.
        Models.get(InstanceTemplateModel.class).find().where(InstanceTemplateModel.ID.eq(baseId))
            .assign(InstanceTemplateModel.KIND, "hohenheim:docker_container")
            .assign(InstanceTemplateModel.SETTINGS, Map.of("image", "itzg/minecraft-server", GamePackages.SETTING,
                GameTemplateSeeder.MINECRAFT_PACKAGE.replace("\"label\": \"Kick\"", "\"label\": \"Boot\"")))
            .updateAll();
        assertThat(GamePackages.ofTemplate(Models.get(InstanceTemplateModel.class).findById(variantId))
            .actions().get("kick").label()).as("step 4b: THE ASSERTION -- no stale parent").isEqualTo("Boot");

        // 4c. The base dropping the World card its variant removes would leave the variant unreadable: refused,
        //     naming the variant, the base kept.
        Row dropping = Models.get(InstanceTemplateModel.class).findById(baseId);
        dropping.set(InstanceTemplateModel.SETTINGS, Map.of("image", "itzg/minecraft-server", GamePackages.SETTING,
            GameTemplateSeeder.MINECRAFT_PACKAGE.replaceAll(
                ",\\s*\\{\"widget\": \"hohenheim:game_facts\", \"title\": \"World\"[^}]*}", "")));
        Throwable dropped = catchThrowable(() -> Models.get(InstanceTemplateModel.class).save(dropping));
        assertThat(dropped).as("step 4c: refused").isInstanceOf(Violations.class);
        assertThat(((Violations) dropped).all()).as("step 4c: naming the variant").anySatisfy(violation -> {
            assertThat(violation.message().key()).isEqualTo("game_package_children");
            assertThat(String.valueOf(violation.message().args())).contains(PREFIX + "variant");
        });
        assertThat(GamePackages.ofTemplate(Models.get(InstanceTemplateModel.class).findById(baseId)).cards())
            .as("step 4c: the base keeps its World card").extracting(GamePackage.Card::title).contains("World");

        // 4d. Removing the base would leave the variant without a parent: refused naming it, nothing removed.
        Throwable removed = catchThrowable(() -> Models.get(InstanceTemplateModel.class).delete(baseId));
        assertThat(removed).as("step 4d: refused").isInstanceOf(Violations.class);
        assertThat(((Violations) removed).all()).as("step 4d: naming the variant").anySatisfy(violation -> {
            assertThat(violation.message().key()).isEqualTo("game_package_parent_removed");
            assertThat(String.valueOf(violation.message().args())).contains(PREFIX + "variant");
        });
        assertThat(Models.get(InstanceTemplateModel.class).findById(baseId)).as("step 4d: the base stays").isNotNull();

        // 4e. A template made by a raw row save is judged by the same check: one building on an unknown base is
        //     refused at its save, nothing made.
        long templatesNow = Models.get(InstanceTemplateModel.class).find().count();
        Throwable orphan = catchThrowable(() -> packagedTemplate(PREFIX + "orphan", variantOf("TP999999")));
        assertThat(((Violations) orphan).all()).as("step 4e: the unknown base, on the package's entry")
            .anySatisfy(violation -> {
                assertThat(violation.message().key()).isEqualTo("game_package_parent_missing");
                assertThat(violation.path()).isEqualTo("settings.game_package");
            });
        assertThat(Models.get(InstanceTemplateModel.class).find().count()).as("step 4e: nothing made")
            .isEqualTo(templatesNow);

        // 5. An unknown base is refused in plain words; so is a chain building on more than four in a row.
        Throwable unknown = catchThrowable(() -> GamePackages.parse(variantOf("TP999999")));
        assertThat(((Violations) unknown).all()).as("step 5: an unknown base").anySatisfy(violation ->
            assertThat(violation.message().key()).isEqualTo("game_package_parent_missing"));
        String below = variantCode;
        for (int level = 1; level <= 3; level++) {
            int id = packagedTemplate(PREFIX + "level-" + level,
                "{\"v\": 1, \"name\": \"Level " + level + "\", \"extends\": \"" + below + "\"}");
            below = RecordCodes.codeUnjudged(InstanceTemplateModel.MODEL_ID, String.valueOf(id));
        }
        String deepest = below;
        Throwable deep = catchThrowable(() -> GamePackages.parse(
            "{\"v\": 1, \"name\": \"Level 4\", \"extends\": \"" + deepest + "\"}"));
        assertThat(((Violations) deep).all()).as("step 5: five in a row").anySatisfy(violation ->
            assertThat(violation.message().key()).isEqualTo("game_package_depth"));

        // 6. A starter's package is named by its name as well.
        GamePackage byName = GamePackages.parse(variantOf("Minecraft: Java Edition"));
        assertThat(byName.basis().parentName()).as("step 6: the starter by name").isEqualTo("Minecraft: Java Edition");
        assertThat(byName.asks().keySet()).as("step 6: merged the same")
            .containsExactly("ping", "rcon", "files", "api");

        // 6b. Its cards are named by their titles: a second card of one title is refused on its line.
        Throwable twice = catchThrowable(() -> GamePackages.parse(GameTemplateSeeder.MINECRAFT_PACKAGE.replaceAll(
            "(\\{\"widget\": \"hohenheim:game_facts\", \"title\": \"World\"[^}]*})", "$1, $1")));
        assertThat(((Violations) twice).all()).as("step 6b: two cards of one title").anySatisfy(violation ->
            assertThat(violation.message().key()).isEqualTo("game_package_card_twice"));

        // 7. Its export carries it as written and says what it builds on; an import whose base this server lacks is
        //    refused in plain words, nothing written.
        TemplatePortability portability = new TemplatePortability();
        Map<String, Object> exported = RawValues.map(Zenit.DRY.parse(portability.export(
            Models.get(InstanceTemplateModel.class).findById(variantId))));
        Map<String, Object> body = RawValues.map(exported.get("template"));
        assertThat(RawValues.map(body.get("settings")).get(GamePackages.SETTING)).as("step 7: as written")
            .isEqualTo(variantText);
        assertThat(exported.get("builds_on")).as("step 7: what it builds on")
            .isEqualTo(Map.of("package", baseCode, "name", "Minecraft: Java Edition"));
        Map<String, Object> elsewhere = new LinkedHashMap<>(body);
        elsewhere.put("settings", Map.of("image", "itzg/minecraft-server", GamePackages.SETTING,
            variantOf("TP999999")));
        Map<String, Object> moved = new LinkedHashMap<>(exported);
        moved.put("template", elsewhere);
        moved.put("checksum", Map.of("algorithm", "sha256", "value", TemplatePortability.checksumOf(elsewhere)));
        long templatesBefore = Models.get(InstanceTemplateModel.class).find().count();
        Throwable imported = catchThrowable(() -> portability.importDocument(Zenit.DRY.stringify(moved), null));
        assertThat(((Violations) imported).all()).as("step 7: the import names the missing base").anySatisfy(
            violation -> {
                assertThat(violation.message().key()).isEqualTo("game_package_parent_missing");
                assertThat(String.valueOf(violation.message().args())).contains("TP999999");
            });
        assertThat(Models.get(InstanceTemplateModel.class).find().count()).as("step 7: nothing imported")
            .isEqualTo(templatesBefore);
    }

    /**
     * A manager arranges the Play tab's cards for ONE server: the arranging mode draws the cards in zenit-widget's
     * arranging element under its bar, the console and strip as they are; a card moves by keyboard and Done saves
     * through the one placed operation; a hidden card leaves the page and stands under the hidden ones; a package that
     * later adds a card draws it at its declared place and one that drops a card leaves it out; a package building on
     * another arranges the merged cards; a reset brings back the package's layout; a card the package does not draw is
     * refused.
     */
    @Test
    void aManagerArrangesThePlayCardsForOneServer(TestReporter reporter) throws Exception {
        int templateId = minecraft.get(InstanceTemplateModel.ID);
        try (FakeMinecraftServer server = FakeMinecraftServer.start(0, 20).withRcon("rcon-g2-secret")) {
            server.playing("skerit", "Woutie_");
            int appId = packagedApp(PREFIX + "mc-arranged", templateId, null, server, "RCON_PASSWORD");
            String play = "/admin/instances/" + appId + "/page/play";
            String proof = "&" + CmsConfirmation.FIELD + "=" + CmsConfirmation.PLAIN_PROOF;
            String invoke = CmsRoutes.invoke("admin", HohenheimSlugs.INSTANCES,
                InstanceOperations.ARRANGE_CARDS.id()).with(CmsEndpoints.SUBJECT_PARAM, String.valueOf(appId)).toUrl();

            // 1. At rest: the package's order, Players then World, and the quiet way into arranging them.
            String atRest = adminGet(play).body();
            assertThat(cardOrder(atRest)).as("step 1: the package's order").containsExactly("Players", "World");
            assertThat(atRest).as("step 1: the way into arranging").contains("data-play-arrange")
                .contains(play + "?arrange=1").doesNotContain("data-widget-arrange-bar");

            // 2. Arranging: the bar under the tabs, the cards in the arranging element with a handle and a hide
            //    button each, the strip and the console column untouched, the form holding the order.
            String arranging = adminGet(play + "?arrange=1").body();
            assertThat(arranging).as("step 2: the bar with its reset, Cancel back to Play and Done")
                .contains("data-widget-arrange-bar").contains("data-widget-arrange-reset")
                .contains("Reset to the package").contains("data-widget-arrange-cancel")
                .contains("data-widget-arrange-done").contains("form=\"hh-play-arrange\"");
            assertThat(arranging).as("step 2: each card arranged, by its handle and its hide button")
                .contains("data-widget-arrange=\"Players\"").contains("data-widget-arrange=\"World\"")
                .contains("data-widget-arrange-hide=\"World\"").contains("pl-sortable-handle");
            assertThat(arranging).as("step 2: the strip stays").contains("data-play-strip")
                .doesNotContain("class=\"hh-play-arrange\"");

            // 2b. The post the arranging form makes saves through the placed operation and leads back to Play; a
            //     reset stores nothing again.
            HttpResponse<String> posted = adminPostForm(invoke, "order=World&order=Players&"
                + ReturnTarget.PARAM + "=" + play + proof);
            assertThat(posted.statusCode()).as("step 2b: saved and sent back to Play: " + posted.body())
                .isBetween(300, 399);
            assertThat(cardOrder(adminGet(play).body())).as("step 2b: World first").containsExactly("World",
                "Players");
            adminPostForm(invoke, "reset=true&" + ReturnTarget.PARAM + "=" + play + proof);
            assertThat(cardOrder(adminGet(play).body())).as("step 2b: reset").containsExactly("Players", "World");

            // 3. In the browser, World is moved above Players with the keyboard alone and Done saves it.
            page.setViewportSize(1280, 800);
            navigateToApp(play + "?arrange=1");
            waitForHydration();
            page.waitForSelector("[data-widget-arrange=\"World\"]");
            shoot(reporter, "play-arranging-1280", 1280, 800);
            page.locator("[data-widget-arrange=\"World\"] pl-sortable-handle > button").focus();
            page.keyboard().press("Space");
            page.keyboard().press("ArrowUp");
            page.keyboard().press("Space");
            Poll.until("step 3: the form holds the new order", Duration.ofSeconds(5), () -> "World".equals(
                page.locator("[data-widget-arrange-form] input[name=\"order\"]").first().getAttribute("value")));
            shoot(reporter, "play-arranging-moved-1280", 1280, 800);
            page.locator("[data-widget-arrange-done]").click();
            page.waitForURL(url -> !url.contains("arrange=1"));
            assertThat(cardOrder(adminGet(play).body())).as("step 3: THE ASSERTION -- World first, saved")
                .containsExactly("World", "Players");
            navigateToApp(play);
            waitForHydration();
            shoot(reporter, "play-after-reorder-1280", 1280, 800);

            // 4. Players hidden through the same post the page makes: it leaves Play and stands with the hidden ones.
            HttpResponse<String> hidden = adminPostForm(invoke, "order=World&order=Players&hidden=Players&"
                + ReturnTarget.PARAM + "=" + play + proof);
            assertThat(hidden.statusCode()).as("step 4: saved and sent back to Play").isBetween(300, 399);
            assertThat(cardOrder(adminGet(play).body())).as("step 4: Players left out").containsExactly("World");
            assertThat(adminGet(play + "?arrange=1").body()).as("step 4: under the hidden ones")
                .contains("data-widget-arrange-hidden-card=\"Players\"").contains("Hidden on this server");

            // 5. The app's own package builds on the template's and adds a Status card after World: it stands at its
            //    declared place, Players stays hidden; then it drops World, which leaves the page.
            String code = RecordCodes.codeUnjudged(InstanceTemplateModel.MODEL_ID, String.valueOf(templateId));
            ownPackage(appId, "{\"v\": 1, \"name\": \"Plus\", \"extends\": \"" + code + "\", \"cards\": [{\"widget\":"
                + " \"hohenheim:game_facts\", \"title\": \"Status\", \"facts\": [\"version\"]}]}");
            assertThat(cardOrder(adminGet(play).body())).as("step 5: the merged cards, the new one in its place")
                .containsExactly("World", "Status");
            ownPackage(appId, "{\"v\": 1, \"name\": \"Plus\", \"extends\": \"" + code + "\", \"cards\": [{\"widget\":"
                + " \"hohenheim:game_facts\", \"title\": \"Status\", \"facts\": [\"version\"]}],"
                + " \"remove\": {\"cards\": [\"World\"]}}");
            assertThat(cardOrder(adminGet(play).body())).as("step 5: a dropped card leaves the page")
                .containsExactly("Status");

            // 6. A card the package does not draw is refused, nothing written; a reset brings back the package's own
            //    layout and stores nothing.
            Object before = Models.get(InstanceModel.class).findById(appId).get(InstanceModel.CARD_LAYOUT);
            HttpResponse<String> unknown = adminPostForm(invoke,
                "order=World&" + ReturnTarget.PARAM + "=" + play + proof);
            assertThat(unknown.statusCode()).as("step 6: refused").isGreaterThanOrEqualTo(400);
            assertThat((Object) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.CARD_LAYOUT))
                .as("step 6: nothing written").isEqualTo(before);
            adminPostForm(invoke, "reset=true&" + ReturnTarget.PARAM + "=" + play + proof);
            assertThat((Object) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.CARD_LAYOUT))
                .as("step 6: the package's layout stores nothing").isNull();
            assertThat(cardOrder(adminGet(play).body())).as("step 6: Players back, in the package's order")
                .containsExactly("Players", "Status");
        }
    }

    /** @return the titles of the cards Play draws beside the console, in their order */
    private static List<String> cardOrder(String page) {
        int column = page.indexOf("data-play-package");
        List<String> titles = new ArrayList<>();
        if (column < 0) {
            return titles;
        }
        Matcher card = Pattern.compile("data-game-card=\"([^\"]+)\"").matcher(page.substring(column));
        while (card.find()) {
            titles.add(card.group(1).strip());
        }
        return titles;
    }

    /**
     * A package reaches nothing beyond its own app: an ask is sent the app's own variable, never one set on its
     * environment; a package is bounded in length and entries; a line it sends is one line; a file it reads is one of
     * its app's own folder; and a player's name the server tells is drawn as text, a quote in it included.
     */
    @Test
    void aPackageReachesNothingBeyondItsOwnApp() throws Exception {
        int templateId = minecraft.get(InstanceTemplateModel.ID);
        try (FakeMinecraftServer server = FakeMinecraftServer.start(0, 20).withRcon("rcon-env-secret")) {
            server.playing("Quote\"onmouseover=\"x", "skerit");
            int appId = packagedApp(PREFIX + "mc-own-only", templateId, null, server, "RCON_PASSWORD");
            new InstanceVariables().removeValue(appId, null, "RCON_PASSWORD");
            Row project = Models.get(ProjectModel.class).createEmptyRow();
            project.set(ProjectModel.NAME, PREFIX + "own-only");
            Models.get(ProjectModel.class).save(project);
            Row environment = Models.get(EnvironmentModel.class).createEmptyRow();
            environment.set(EnvironmentModel.PROJECT_ID, project.get(ProjectModel.ID));
            environment.set(EnvironmentModel.NAME, PREFIX + "own-only");
            Models.get(EnvironmentModel.class).save(environment);
            int environmentId = environment.get(EnvironmentModel.ID);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                .assign(InstanceModel.ENVIRONMENT_ID, environmentId).updateAll();
            new InstanceVariables().setValue(null, environmentId, "RCON_PASSWORD", VariableKind.SECRET.token(),
                "rcon-env-secret");

            // 1. The app holds no password of its own; its environment does, set by someone else: the round asks the
            //    port and never sends that value.
            Row app = Models.get(InstanceModel.class).findById(appId);
            List<InstanceFigures.Figure> figures = new CopyOnWriteArrayList<>();
            Map<Integer, InstanceFigures.Subscription> watching = InstanceFigures.subscribe(List.of(app), figures::add);
            try {
                Poll.until("step 1: the server answered", Duration.ofSeconds(10), () -> figures.stream()
                    .anyMatch(figure -> figure.state() == LiveFigureState.ANSWERING));
                assertThat(server.signIns()).as("step 1: THE ASSERTION -- the environment's secret is never sent")
                    .isZero();
            } finally {
                watching.values().forEach(InstanceFigures.Subscription::close);
            }

            // 2. Its own password is sent: a name the server tells holding a quote is drawn as text on Play.
            new InstanceVariables().setValue(appId, null, "RCON_PASSWORD", VariableKind.SECRET.token(),
                "rcon-env-secret");
            InstanceFigures.shutdown();
            List<InstanceFigures.Figure> told = new CopyOnWriteArrayList<>();
            Map<Integer, InstanceFigures.Subscription> again = InstanceFigures.subscribe(
                List.of(Models.get(InstanceModel.class).findById(appId)), told::add);
            try {
                Poll.until("step 2: the players were told", Duration.ofSeconds(15), () -> told.stream()
                    .anyMatch(figure -> figure.facts().containsKey("player_names")));
                String play = adminGet("/admin/instances/" + appId + "/page/play").body();
                assertThat(play).as("step 2: THE ASSERTION -- the quote stays inside the attribute")
                    .contains("data-game-player=\"Quote&quot;onmouseover=&quot;x\"")
                    .doesNotContainPattern("<[^>]*\\sonmouseover=");
            } finally {
                again.values().forEach(InstanceFigures.Subscription::close);
            }
        }

        // 3. A package is bounded: past its length, past four asks, refused on the line at fault.
        Throwable tooLong = catchThrowable(() -> GamePackages.parse(GameTemplateSeeder.MINECRAFT_PACKAGE
            .replace("\"name\": \"", "\"name\": \"" + "x".repeat(GamePackages.MAX_TEXT))));
        assertThat(((Violations) tooLong).all()).as("step 3: too long").anySatisfy(violation ->
            assertThat(violation.message().key()).isEqualTo("game_package_too_large"));
        StringBuilder asks = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            asks.append(i == 0 ? "" : ", ").append("\"a").append(i)
                .append("\": {\"protocol\": \"hohenheim:server_list_ping\", \"port\": \"game\"}");
        }
        Throwable many = catchThrowable(() -> GamePackages.parse(
            "{\"v\": 1, \"name\": \"Many\", \"asks\": {" + asks + "}}"));
        assertThat(((Violations) many).all()).as("step 3: five asks").anySatisfy(violation ->
            assertThat(violation.message().key()).isEqualTo("game_package_too_many"));

        // 4. A fact's line holding a line break would send a second command: refused.
        Throwable twoLines = catchThrowable(() -> GamePackages.parse(GameTemplateSeeder.MINECRAFT_PACKAGE
            .replace("\"send\": \"list\"", "\"send\": \"list\\nop Griefer_X\"")));
        assertThat(((Violations) twoLines).all()).as("step 4: a second line").anySatisfy(violation ->
            assertThat(violation.message().key()).isEqualTo("game_package_shape"));

        // 5. A file a package reads is one of its app's own folder: a path leaving that folder, or an absolute one,
        //    is refused when the package is saved, so a round never reads beyond the app.
        for (String outside : List.of("../../etc/passwd", "/etc/passwd", "world/../../ops.json")) {
            Throwable leaving = catchThrowable(() -> GamePackages.parse(GameTemplateSeeder.MINECRAFT_PACKAGE
                .replace("\"send\": \"ops.json\"", "\"send\": \"" + outside + "\"")));
            assertThat(((Violations) leaving).all()).as("step 5: THE ASSERTION, " + outside + " refused")
                .anySatisfy(violation -> assertThat(violation.message().key()).isEqualTo("game_package_shape"));
        }
    }

    /** Gives the app a package of its own, saved as a row. */
    private static void ownPackage(int appId, String text) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(app));
        settings.put(GamePackages.SETTING, text);
        app.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(app);
    }

    /** @return a variant of the package {@code base} names: an HTTP ask, a fact it reads, one quick command, less World */
    private static String variantOf(String base) {
        return """
            {
              "v": 1,
              "name": "Paper variant",
              "extends": "%s",
              "asks": {"api": {"protocol": "hohenheim:http_json", "port": "api", "path": "/v1/status"}},
              "facts": {"tps": {"type": "hohenheim:text", "label": "TPS", "ask": "api", "read": "tps"}},
              "actions": {"restart_soon": {"label": "Restart soon", "send": "say Restarting in a minute"}},
              "commands": ["restart_soon"],
              "remove": {"cards": ["World"]}
            }
            """.formatted(base);
    }

    /** @return a container template carrying {@code text} as its game package, saved as a row */
    private static int packagedTemplate(String name, String text) {
        Row row = Models.get(InstanceTemplateModel.class).createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        row.set(InstanceTemplateModel.SETTINGS, Map.of("image", "itzg/minecraft-server", GamePackages.SETTING, text));
        Models.get(InstanceTemplateModel.class).save(row);
        return row.get(InstanceTemplateModel.ID);
    }

    /** @return the names of the copies a folder move held of a folder that are still beside it */
    private static List<String> heldCopies(FakeHostVolumes volumes, String hostPath) throws IOException {
        Path folder = volumes.directoryOf(PREFIX + "host", hostPath);
        if (!Files.isDirectory(folder.getParent())) {
            return List.of();
        }
        try (Stream<Path> siblings = Files.list(folder.getParent())) {
            return siblings.map(path -> path.getFileName().toString())
                .filter(name -> name.startsWith(folder.getFileName() + "@move-")).toList();
        }
    }

    /** @return the opening tag of the drawn button of an operation, empty when the page draws none */
    private static String actionTag(String page, String operation) {
        Matcher found = Pattern.compile(" data-action-id=\"[^\"]*" + operation + "\"").matcher(page);
        return found.find() ? page.substring(page.lastIndexOf('<', found.start()), page.indexOf('>', found.start()) + 1)
            : "";
    }

    /** @return the page's text from {@code from} up to the next {@code to}, both of which it must hold */
    private static String partOf(String page, String from, String to) {
        int start = page.indexOf(from);
        assertThat(start).as("the page holds %s", from).isNotNegative();
        int end = page.indexOf(to, start);
        assertThat(end).as("the page holds %s after %s", to, from).isNotNegative();
        return page.substring(start, end);
    }

    /** @return the drawn button of an operation, its tag to its end; empty when the page draws none */
    private static String powerButton(String page, String operation) {
        String tag = actionTag(page, operation);
        int at = tag.isEmpty() ? -1 : page.indexOf(tag);
        return at < 0 ? "" : page.substring(at, page.indexOf("</pl-button>", at));
    }

    /** @return the bottom edge of the console's command line in the window, 0 when it is not drawn */
    private double commandLineBottom() {
        Object bottom = page.evaluate("() => { const line = document.querySelector('[data-console-command]');"
            + " return line ? line.getBoundingClientRect().bottom : 0; }");
        return ((Number) bottom).doubleValue();
    }

    /** Takes a screenshot of the window at this size into the build, named for the board frame it is compared to. */
    private void shoot(TestReporter reporter, String name, int width, int height) {
        page.setViewportSize(width, height);
        Path out = Paths.get("build", "game-page-screens", name + ".png");
        page.screenshot(new Page.ScreenshotOptions().setPath(out).setFullPage(false));
        reporter.publishEntry(name, out.toAbsolutePath().toString());
    }

    /**
     * An install seeded before the starters were renamed and the Velocity proxy published its game port: the rows
     * still carrying what was seeded are upgraded, an operator's edit sticks, and the proxy is put online through the
     * Ports step with a game address.
     */
    @Test
    void installedStartersAreUpgradedAndTheProxyGoesOnlineOnItsPorts() throws Exception {
        List<Row> made = new ArrayList<>();
        try {
            // 1. Starter rows as the earlier seed wrote them, and a proxy whose port an operator changed.
            Row server = starter(made, "Minecraft (Paper)", Map.of("image", "itzg/minecraft-server"));
            Row backend = starter(made, "Minecraft server (Paper)", Map.of("image", "itzg/minecraft-server"));
            Row proxy = starter(made, GameTemplateSeeder.VELOCITY_PROXY, Map.of("image", "dockcenter/velocity",
                "container_port", 25577, "port_exposure", "public"));
            Row edited = starter(made, GameTemplateSeeder.VELOCITY_PROXY, Map.of("image", "dockcenter/velocity",
                "container_port", 25599, "port_exposure", "public"));

            // 2. The upgrade renames the two servers so the chooser cannot confuse them.
            GameTemplateSeeder.upgradeStarters();
            assertThat(List.of(nameOf(server), nameOf(backend)))
                .as("step 2: the standalone server and the backend behind Velocity")
                .containsExactly(GameTemplateSeeder.MINECRAFT_SERVER, GameTemplateSeeder.MINECRAFT_BACKEND);

            // 3. The seeded proxy publishes its entry port as its game port with the SRV service; the edited one
            //    keeps what the operator made of it.
            Map<String, Object> upgraded = settingsOf(proxy);
            assertThat(PublishedPort.of(upgraded)).as("step 3: the proxy's game port")
                .containsExactly(PublishedPort.parse("game", "25577/tcp"));
            assertThat(upgraded).as("step 3: its SRV service, and no single public port any more")
                .containsEntry(PublishedPort.SRV_SERVICE, "minecraft")
                .doesNotContainKeys("container_port", "port_exposure");
            assertThat(settingsOf(edited)).as("step 3: an operator's edit sticks")
                .containsEntry("container_port", 25599).doesNotContainKey(PublishedPort.FIELD);

            // 3b. (R12 B4) A proxy starter still on the image it was seeded with (dockcenter/velocity, Velocity
            //     3.2.0 of 2023, which no 1.21 client joins) runs the maintained itzg/mc-proxy as TYPE=VELOCITY, its
            //     folder and files moved to that image's /server; no version is named. An operator's image sticks.
            //     Red on eb5e8894: the starter kept the 2023 image.
            Row stale = starter(made, GameTemplateSeeder.VELOCITY_PROXY, Map.of("image", "dockcenter/velocity",
                "tag", "latest", InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of("JAVA_MEMORY", "512M")));
            int staleId = stale.get(InstanceTemplateModel.ID);
            InstanceTemplates.declareVolume(staleId, "data", "/data", null, false);
            Row secret = Models.get(InstanceTemplateFileModel.class).createEmptyRow();
            secret.set(InstanceTemplateFileModel.TEMPLATE_ID, staleId);
            secret.set(InstanceTemplateFileModel.CONTAINER_PATH, "/data/forwarding.secret");
            secret.set(InstanceTemplateFileModel.CONTENT, "{{FORWARDING_SECRET}}");
            secret.set(InstanceTemplateFileModel.MODE, "0644");
            Models.get(InstanceTemplateFileModel.class).save(secret);
            GameTemplateSeeder.declareCurrentVelocity();
            Map<String, Object> current = settingsOf(stale);
            assertThat(List.of(String.valueOf(current.get("image")), String.valueOf(current.get("tag"))))
                .as("step 3b: THE ASSERTION, the maintained proxy image, its newest Velocity")
                .containsExactly("itzg/mc-proxy", "latest");
            assertThat(RawValues.map(current.get(InstanceKindFields.ENVIRONMENT_VARIABLES)))
                .as("step 3b: run as Velocity").isEqualTo(Map.of("TYPE", "VELOCITY", "MEMORY", "512m"));
            assertThat(List.of(String.valueOf((Object) Models.get(InstanceTemplateVolumeModel.class).find()
                        .where(InstanceTemplateVolumeModel.TEMPLATE_ID.eq(staleId)).first()
                        .get(InstanceTemplateVolumeModel.CONTAINER_PATH)),
                    String.valueOf((Object) Models.get(InstanceTemplateFileModel.class).findById(
                        secret.get(InstanceTemplateFileModel.ID)).get(InstanceTemplateFileModel.CONTAINER_PATH))))
                .as("step 3b: its folder and its secret file where that image reads them")
                .containsExactly("/server", "/server/forwarding.secret");
            assertThat(settingsOf(edited)).as("step 3b: an operator's proxy keeps its image")
                .containsEntry("image", "dockcenter/velocity");

            // 4. Its wizard is the Ports flow: its game port and a game address, no address of the proxy, no HTTPS.
            String wizard = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?template="
                + proxy.get(InstanceTemplateModel.ID)).body();
            assertThat(wizard).as("step 4: a Ports step with the game port and the game address")
                .contains("data-zf-step=\"ports\"").contains("name=\"" + PutOnline.PORTS + ".game\"")
                .contains("name=\"" + PutOnline.GAME_ADDRESS.getName() + "\"");
            assertThat(wizard).as("step 4: no HTTPS step").doesNotContain("data-zf-step=\"https\"");

            // 5. Apps the backend starter made before its ports followed its questions follow them once: one still on
            //    the old fixed ports inside gets the variable form, answering with the same ports, so nothing it runs
            //    changes; one whose owner moved its status port keeps it. Each gets its host ports numbered once, so
            //    its asks, its address and its Overview read the port it is published on.
            Row seeded = Models.get(InstanceTemplateModel.class).find()
                .where(InstanceTemplateModel.NAME.eq(GameTemplateSeeder.MINECRAFT_BACKEND)).all().stream()
                .filter(row -> (PublishedPort.LOOPBACK + "::{{SERVER_PORT}}/tcp").equals(RawValues.map(RawValues.map(
                    row.get(InstanceTemplateModel.SETTINGS)).get(PublishedPort.FIELD)).get("status")))
                .findFirst().orElseThrow();
            int frozen = oldBackendApp(PREFIX + "frozen-backend", seeded, "127.0.0.1::25565/tcp");
            int moved = oldBackendApp(PREFIX + "moved-backend", seeded, "127.0.0.1::25600/tcp");
            try {
                GameTemplateSeeder.appsFollowOwnPorts();
                Map<String, Object> followed = RawValues.map(RawValues.map(Models.get(InstanceModel.class)
                    .findById(frozen).get(InstanceModel.SETTINGS)).get(PublishedPort.FIELD));
                assertThat(followed).as("step 5: the frozen app's ports follow its questions")
                    .containsEntry("status", "127.0.0.1::{{SERVER_PORT}}/tcp")
                    .containsEntry("rcon", "127.0.0.1::{{RCON_PORT}}/tcp");
                assertThat(new InstanceVariables().ownValuesFor(frozen)).as("step 5: answered as it ran")
                    .containsEntry("SERVER_PORT", "25565").containsEntry("RCON_PORT", "25575");
                assertThat(RawValues.map(RawValues.map(Models.get(InstanceModel.class).findById(moved)
                    .get(InstanceModel.SETTINGS)).get(PublishedPort.FIELD))).as("step 5: an owner's port stays")
                    .containsEntry("status", "127.0.0.1::25600/tcp");
                PublishedPortNumbers.numberUnnumbered();
                assertThat(String.valueOf(RawValues.map(RawValues.map(Models.get(InstanceModel.class)
                    .findById(frozen).get(InstanceModel.SETTINGS)).get(PublishedPort.FIELD)).get("status")))
                    .as("step 5: numbered once, on its variable still")
                    .matches("127\\.0\\.0\\.1:\\d+:\\{\\{SERVER_PORT}}/tcp");
                assertThat(String.valueOf(RawValues.map(RawValues.map(Models.get(InstanceModel.class)
                    .findById(moved).get(InstanceModel.SETTINGS)).get(PublishedPort.FIELD)).get("status")))
                    .as("step 5: the owner's port numbered as he left it").matches("127\\.0\\.0\\.1:\\d+:25600/tcp");
            } finally {
                for (int app : List.of(frozen, moved)) {
                    new InstanceService().destroy(app);
                }
            }
        } finally {
            for (Row row : made) {
                HardDeletes.row(Models.get(InstanceTemplateModel.class), row);
            }
        }
    }

    /**
     * @return the words of a record page's lead, "" when it has none
     *
     * AIDEV-NOTE: pl-page-header-lead draws its content inside a region it can trim (plumage 70a1b366), so the words
     * stand after hydration markers: read the element's text, never the first run of characters after its tag.
     */
    private static String leadOf(String page) {
        Matcher lead = Pattern.compile("data-cms-record-lead[^>]*>(.*?)</pl-page-header-lead>", Pattern.DOTALL)
            .matcher(page);
        return lead.find() ? lead.group(1).replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").strip() : "";
    }

    /** @return an app of the backend starter as it was made before its ports followed its questions */
    private static int oldBackendApp(String name, Row starter, String status) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "itzg/minecraft-server",
            PublishedPort.FIELD, Map.of("status", status, "rcon", "127.0.0.1::25575/tcp"))));
        row.set(InstanceModel.TEMPLATE_ID, starter.get(InstanceTemplateModel.ID));
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** @return a starter template row as a seed writes it */
    private static Row starter(List<Row> made, String name, Map<String, Object> settings) {
        Row row = Models.get(InstanceTemplateModel.class).createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        row.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(settings));
        row.set(InstanceTemplateModel.SOURCE, InstanceTemplateModel.SOURCE_STARTER);
        Models.get(InstanceTemplateModel.class).save(row);
        made.add(row);
        return row;
    }

    private static String nameOf(Row template) {
        return Models.get(InstanceTemplateModel.class).findById(template.get(InstanceTemplateModel.ID))
            .get(InstanceTemplateModel.NAME);
    }

    private static Map<String, Object> settingsOf(Row template) {
        Map<String, Object> settings = new LinkedHashMap<>();
        if (Models.get(InstanceTemplateModel.class).findById(template.get(InstanceTemplateModel.ID))
                .get(InstanceTemplateModel.SETTINGS) instanceof Map<?, ?> stored) {
            stored.forEach((key, value) -> settings.put(String.valueOf(key), value));
        }
        return settings;
    }

    /**
     * A host port another owner holds, and a game address no managed zone covers, are refused on the Ports step
     * before anything is made; a free port the operator chooses is the one published.
     */
    @Test
    void aChosenHostPortIsRefusedWhenTakenAndPublishedWhenFree() throws Exception {
        AccessContext operator = TenantConduits.operator();
        int taken = FreePorts.tcpAndUdp();
        PortLedger.claimPreallocated(hostId, "", taken, PublishedPort.TCP, InstanceModel.MODEL_ID, holderId,
            "game put online test");

        // 1. The taken port is refused in the request, on the game port's own field, and nothing is created.
        DomainRefusal refused = catchThrowableOfType(DomainRefusal.class, () -> OperationPipeline.invoke(
            OperationRequest.of(PutOnline.PUT_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
                .subjects(List.of(minecraft)).form(serviceForm(PREFIX + "clash", String.valueOf(taken), ""))));
        assertThat(refused).as("step 1: a port another owner holds is refused before a run").isNotNull();
        assertThat(refused.field()).as("step 1: on the game port").isEqualTo(PutOnline.PORTS + ".game");
        assertThat(Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(PREFIX + "clash")).first())
            .as("step 1: and no game server was made").isNull();

        // 1b. A game address no managed zone covers is refused the same way, on its own field: the app is never made
        //     only for the run to stop at its records.
        DomainRefusal uncovered = catchThrowableOfType(DomainRefusal.class, () -> OperationPipeline.invoke(
            OperationRequest.of(PutOnline.PUT_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
                .subjects(List.of(minecraft)).form(serviceForm(PREFIX + "elsewhere", "", "mc.unmanaged.test"))));
        assertThat(uncovered).as("step 1b: a game address in no managed zone is refused before a run").isNotNull();
        assertThat(uncovered.field()).as("step 1b: on the game address")
            .isEqualTo(PutOnline.GAME_ADDRESS.getName());
        assertThat(Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(PREFIX + "elsewhere")).first())
            .as("step 1b: and no game server was made").isNull();

        // 2. A free port the operator chooses is claimed and published as chosen; without a game address that step
        //    is skipped.
        int chosen = FreePorts.tcpAndUdp();
        OperationRun run = RunWaits.ended(RunWaits.runOf(OperationPipeline.invoke(
                OperationRequest.of(PutOnline.PUT_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
                    .subjects(List.of(minecraft)).form(serviceForm(PREFIX + "creative", String.valueOf(chosen), "")))),
            operator, "step 2");
        assertThat(run.status()).as("step 2: the run succeeded (%s)", run.outcome())
            .isEqualTo(OperationRunStatus.SUCCEEDED);
        assertThat(run.skipped(3)).as("step 2: no game address was given, so its step is skipped").isTrue();
        Row app = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(PREFIX + "creative")).first();
        assertThat(PublishedPort.of(InstanceModel.settingsOf(app)).getFirst().hostPort())
            .as("step 2: the chosen port is the one published").isEqualTo(chosen);
    }

    /**
     * The Ports step's summary names what the chosen template declares, read off the operation's subject through the
     * pipeline that draws the step: one line per declared port with its container port, and no game address line,
     * since that is asked on the same step, after the summary.
     */
    @Test
    void thePortsStepSummaryListsTheTemplatesDeclaredPorts() {
        AccessContext operator = TenantConduits.operator();
        List<FormStep> steps = PutOnline.PUT_SERVICE_ONLINE.input().form().steps();
        int portsAt = steps.indexOf(steps.stream().filter(step -> step.id().equals(PutOnline.PORTS)).findFirst()
            .orElseThrow());
        List<String> before = steps.subList(0, portsAt).stream().flatMap(step -> step.entryNames().stream()).toList();

        // 1. Validating Where and Options for the standalone Minecraft template answers the Ports step's summary:
        //    its name, where it runs, then its one declared port.
        List<SummaryLine> lines = OperationPipeline.validate(OperationRequest.of(PutOnline.PUT_SERVICE_ONLINE,
                CmsPlacementSurface.ADMIN_ACTION).caller(operator).subjects(List.of(minecraft))
                .form(serviceForm(PREFIX + "summary", "", "")),
            before, steps.get(portsAt));
        assertThat(lines).extracting(line -> line.label().key())
            .as("step 1: name, host, then the game port by its purpose")
            .containsExactly("summary_name", "summary_runs_on", "purpose_game");

        // 2. The port's line names its container port and says how its host port is chosen.
        SummaryLine game = lines.get(2);
        assertThat(game.value().key()).as("step 2: the port line's words").isEqualTo("summary_port");
        assertThat(String.valueOf(game.value().args().get("port"))).as("step 2: its container port and protocol")
            .isEqualTo("25565/tcp");
    }

    /**
     * The container image's Ports step summarizes the rows typed on that same step: what is put online (its card's
     * words), its name and host, then one line per row with how its host port is chosen. The wizard asks it again
     * as the rows change, since the step's summary reads its own answers.
     */
    @Test
    void theContainerPortsStepSummaryListsTheRowsTypedOnIt() {
        AccessContext operator = TenantConduits.operator();
        List<FormStep> steps = PutOnline.PUT_WORKLOAD_SERVICE_ONLINE.input().form().steps();
        FormStep ports = steps.stream().filter(step -> step.id().equals(PutOnline.PORTS)).findFirst().orElseThrow();
        List<String> through = steps.subList(0, steps.indexOf(ports) + 1).stream()
            .flatMap(step -> step.entryNames().stream()).toList();

        // 1. The step's summary reads its own answers, so the wizard asks it again while rows are typed.
        assertThat(ports.summaryReadsItself()).as("step 1: the Ports summary reads the Ports step itself").isTrue();

        // 2. Validating through the Ports step answers What, the name, the host, then each typed row.
        List<SummaryLine> lines = OperationPipeline.validate(OperationRequest.of(PutOnline.PUT_WORKLOAD_SERVICE_ONLINE,
                CmsPlacementSurface.ADMIN_ACTION).caller(operator).form(imageServiceForm(PREFIX + "image-summary",
                Map.of(), List.of(portRow("game", "25565", "tcp"), Map.of(PutOnline.PORT_PURPOSE.getName(), "query",
                    PutOnline.PORT_CONTAINER.getName(), "25566", PutOnline.PORT_PROTOCOL.getName(), "udp",
                    PutOnline.PORT_HOST.getName(), "30123")), "")),
            through, ports);
        assertThat(lines).extracting(line -> line.label().key())
            .as("step 2: THE ASSERTION -- What, name, host, then the two rows by their purpose")
            .containsExactly("summary_serves", "summary_name", "summary_runs_on", "purpose_game", "purpose_query");

        // 3. The What line names the card this flow was opened from: the container image on its own ports.
        assertThat(lines.get(0).value().key()).as("step 3: the What line reads as the ports card")
            .isEqualTo(PutOnlineReach.PORTS.cardLabel().key());

        // 4. A row without a host port gets a free one; a row with one names it.
        assertThat(lines.get(3).value().key()).as("step 4: the game row's host port is picked")
            .isEqualTo("summary_port_row_free");
        assertThat(String.valueOf(lines.get(3).value().args().get("port"))).isEqualTo("25565/tcp");
        assertThat(lines.get(4).value().key()).as("step 4: the query row names its host port")
            .isEqualTo("summary_port_row");
        assertThat(String.valueOf(lines.get(4).value().args().get("host"))).isEqualTo("30123");

        // 5. A row says where its port listens in the kind's own words: the container's, from its isolation fact.
        assertThat(lines.get(3).value().filters().asMap().get("workload"))
            .as("step 5: the row is worded for a container").isEqualTo(WorkloadIsolation.SHARED_KERNEL.token());
    }

    /**
     * The address a website flow asks is helped by the website reach's own words: a static site and a container image
     * put online as websites never hear of a game server, which is reached on its ports and never asked an address.
     */
    @Test
    void aWebsiteAddressHelpSpeaksOfTheWebsiteReachAlone() throws Exception {
        for (String kind : List.of("hohenheim:static_site", "hohenheim:docker_container")) {
            String wizard = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?workload=" + kind).body();
            // 1. The wizard asks the address.
            assertThat(wizard).as("step 1: the %s wizard asks an address", kind)
                .contains("name=\"" + PutOnline.HOSTNAME.getName() + "\"");
            // 2. BUG FIXED: its help no longer names a game server; it says what an empty address means here.
            assertThat(wizard).as("step 2: the %s address help names no game server", kind)
                .doesNotContain("like a game server")
                .contains("Leave it empty to give it an address later.");
        }
    }

    /**
     * A container image goes online as a service on its own ports, without a template: the chooser offers it on its
     * ports beside the website card; that wizard asks Where, Options and Ports, never an address or HTTPS; a port
     * name given twice is refused before a run; one run creates the container with a game and a query port, both
     * claimed publicly on its host and written as published ports, and its game address gets the game port's SRV.
     */
    @Test
    void aContainerImageGoesOnlineOnItsOwnPortsWithoutATemplate() throws Exception {
        AccessContext operator = TenantConduits.operator();
        String kind = "hohenheim:docker_container";

        // 1. The chooser offers the container image a second way, on its own ports; that card opens the ports flow,
        //    and the kind's own card still opens the website flow.
        String chooser = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE).body();
        assertThat(chooser).as("step 1: a card for the container image on its own ports")
            .contains("instance:" + kind + "@ports")
            .contains("on its own ports")
            .contains("clients connect to ports published on its host.");
        assertThat(adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?choice=instance:" + kind + "@ports").headers()
                .firstValue("location").orElse(""))
            .as("step 1: the ports card opens the kind's wizard reached on its ports")
            .contains("workload=hohenheim%3Adocker_container").contains("reach=ports");
        assertThat(adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?choice=instance:" + kind).headers()
                .firstValue("location").orElse(""))
            .as("step 1: the kind's own card opens its website wizard")
            .contains("workload=hohenheim%3Adocker_container").doesNotContain("reach=");

        // 2. The ports wizard asks where it runs, the image's settings and its ports with the game address; no
        //    address, no HTTPS. The website wizard of the same kind keeps its HTTPS step.
        String wizard = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?workload=" + kind + "&reach=ports").body();
        assertThat(wizard).as("step 2: where, options and ports")
            .contains("data-zf-step=\"where\"").contains("data-zf-step=\"settings\"")
            .contains("data-zf-step=\"ports\"").contains("name=\"" + PutOnline.GAME_ADDRESS.getName() + "\"");
        assertThat(wizard).as("step 2: no HTTPS step and no address")
            .doesNotContain("data-zf-step=\"https\"")
            .doesNotContain("name=\"" + PutOnline.HOSTNAME.getName() + "\"");
        assertThat(wizard).as("step 2: the lead speaks of ports, never of a certificate")
            .contains("publishes its ports");
        assertThat(wizard).as("step 2: the name entry is the one every flow shares")
            .contains("name=\"" + InstanceTemplateOperations.NAME.getName() + "\"");
        assertThat(wizard).as("step 2: a port row's name is for Other only, never suggested on every row")
            .doesNotContain("placeholder=\"metrics\"");
        assertThat(wizard).as("step 2: THE ASSERTION -- the Ports step owns the ports; Options asks none of them")
            .doesNotContain("name=\"settings.container_port\"").doesNotContain("settings.published_ports")
            .doesNotContain("name=\"settings.host_port\"").doesNotContain("name=\"settings.port_exposure\"")
            .contains("name=\"settings.image\"");
        assertThat(adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?workload=" + kind).body())
            .as("step 2: the same kind as a website keeps its HTTPS step and asks its port in its settings")
            .contains("data-zf-step=\"https\"").contains("name=\"settings.container_port\"");
        assertThat(wizard).as("step 2: the kind-led Where step draws the Runs on card too")
            .contains("Runs on").contains("Hohenheim picks the host with room for it, unless you pick one.");
        FieldOption<Integer> host = InstanceTemplateHandlers.hostOptions().stream()
            .filter(option -> Integer.valueOf(hostId).equals(option.value())).findFirst().orElseThrow();
        assertThat(host.meters().get(0).text().key())
            .as("step 2: a measured host option carries the Hosts list's booked memory as its first meter")
            .isEqualTo("host_option_memory");
        assertThat(host.description()).as("step 2: and its standing as its line").isNotNull();
        assertThat(host.tone()).as("step 2: in the standing's badge tone").isNotNull();

        // 3. A port name given twice is refused in the request, on the second row, and nothing is made; settings
        //    carrying a published port of their own are no settings this flow takes (the Ports step owns them).
        Map<String, Object> twice = imageServiceForm(PREFIX + "image-twice", Map.of(),
            List.of(portRow("game", "25565", "tcp"), portRow("game", "25566", "tcp")), "");
        DomainRefusal refused = catchThrowableOfType(DomainRefusal.class, () -> OperationPipeline.invoke(
            OperationRequest.of(PutOnline.PUT_WORKLOAD_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(operator).form(twice)));
        assertThat(refused).as("step 3: a port name given twice is refused before a run").isNotNull();
        assertThat(refused.field()).as("step 3: on the second row's purpose").isEqualTo(PutOnline.PORTS + ".1.purpose");
        Map<String, Object> declared = imageServiceForm(PREFIX + "image-declared",
            Map.of(PublishedPort.FIELD, Map.of("0", Map.of("key", "game", "value", "25565/tcp"))),
            List.of(portRow("game", "25565", "tcp")), "");
        Violations again = catchThrowableOfType(Violations.class, () -> OperationPipeline.invoke(
            OperationRequest.of(PutOnline.PUT_WORKLOAD_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(operator).form(declared)));
        assertThat((Object) again).as("step 3: settings publishing a port of their own are refused").isNotNull();
        assertThat(again.all()).extracting(Violation::path).as("step 3: on that setting")
            .contains(InstanceModel.SETTINGS.getName() + "." + PublishedPort.FIELD);
        assertThat(List.of(String.valueOf(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq(PREFIX + "image-twice")).first()),
                String.valueOf(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq(PREFIX + "image-declared")).first())))
            .as("step 3: and nothing was made").containsOnly("null");

        // 4. One run with a game port, a query port and a game address: app, ports and game address done.
        String gameAddress = "svc." + ORIGIN;
        OperationRun run = RunWaits.ended(RunWaits.runOf(OperationPipeline.invoke(
                OperationRequest.of(PutOnline.PUT_WORKLOAD_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(operator).form(imageServiceForm(PREFIX + "image-service", Map.of(),
                        List.of(portRow("game", "25565", "tcp"), portRow("query", "25565", "udp")), gameAddress)))),
            operator, "step 4");
        assertThat(run.status()).as("step 4: the run succeeded (%s)", run.outcome())
            .isEqualTo(OperationRunStatus.SUCCEEDED);
        assertThat(run.journey())
            .as("step 4: the run ends the journey the wizard walked: what, where, options, ports, live").hasSize(5);
        assertThat(List.of(run.skipped(1), run.skipped(2)))
            .as("step 4: its ports and its game address were done").containsExactly(false, false);

        // 5. The container publishes both ports, each on the host port the ledger holds publicly for it.
        Row app = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(PREFIX + "image-service"))
            .first();
        assertThat(app).as("step 5: the container exists").isNotNull();
        assertThat((String) app.get(InstanceModel.KIND)).as("step 5: as a container image").isEqualTo(kind);
        int appId = app.get(InstanceModel.ID);
        List<PublishedPort> published = PublishedPort.of(InstanceModel.settingsOf(app));
        assertThat(published).extracting(PublishedPort::name).as("step 5: the game and the query port")
            .containsExactly("game", "query");
        assertThat(published).as("step 5: each with a concrete host port")
            .allSatisfy(port -> assertThat(port.hostPort()).isNotNull());
        assertThat(published.get(0).spec()).as("step 5: the game port in Docker's spelling")
            .isEqualTo(published.get(0).hostPort() + ":25565/tcp");
        assertThat(published.get(1).spec()).as("step 5: the query port in Docker's spelling")
            .isEqualTo(published.get(1).hostPort() + ":25565/udp");
        for (PublishedPort port : published) {
            assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, appId))
                .as("step 5: the ledger holds %s publicly on its host", port.spec())
                .anySatisfy(claim -> {
                    assertThat((Integer) claim.get(PortAllocationModel.PORT)).isEqualTo(port.hostPort());
                    assertThat((String) claim.get(PortAllocationModel.PROTOCOL)).isEqualTo(port.protocol());
                    assertThat((String) claim.get(PortAllocationModel.HOST_IP)).isEmpty();
                    assertThat((Integer) claim.get(PortAllocationModel.HOST_ID)).isEqualTo(hostId);
                    assertThat(PortLedger.isReleasing(claim)).isFalse();
                });
        }

        // 6. Its game address is stored and its SRV record points at the game port, never the query port.
        assertThat((String) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.GAME_ADDRESS))
            .as("step 6: the game address is the container's").isEqualTo(gameAddress);
        Row srv = zoneRecord("_minecraft._tcp.svc", DnsRecordModel.TYPE_SRV);
        assertThat(srv).as("step 6: an SRV record for the game address exists").isNotNull();
        assertThat(DnsRecordModel.portOf(srv)).as("step 6: on the game port's host port")
            .isEqualTo(published.get(0).hostPort());
    }

    /**
     * A machine of Incus, a virtual machine or a system container, goes online as a service on its own ports, a
     * first-class choice beside its machine card: its wizard asks Where, Options and the shared Ports step; one run
     * creates it, claims its game port, realizes it as a NAT proxy device of the Incus daemon and gives it its game
     * address; its Overview says where players connect. Every word about the guest's port is its kind's own.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "hohenheim:vm, images:alpine/3.22/cloud, vm, virtual machine",
        "hohenheim:system_container, images:alpine/3.22, lxc, system container"})
    void anIncusMachineGoesOnlineOnItsOwnPorts(String kind, String image, String label, String machineWords)
            throws Exception {
        AccessContext operator = TenantConduits.operator();
        InstanceKindHandler handler = InstanceKinds.getHandler(kind);
        String workload = handler.isolation().token();

        // 1. The chooser offers the machine a second way, on its own ports; the machine card keeps its flow.
        String chooser = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE).body();
        assertThat(chooser).as("step 1: a card for the machine on its own ports")
            .contains("instance:" + kind + "@ports");
        assertThat(adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?choice=instance:" + kind + "@ports").headers()
                .firstValue("location").orElse(""))
            .as("step 1: the ports card opens the machine's wizard reached on its ports")
            .contains("workload=" + kind.replace(":", "%3A")).contains("reach=ports");
        assertThat(adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?choice=instance:" + kind).headers()
                .firstValue("location").orElse(""))
            .as("step 1: the machine card still opens the machine wizard").doesNotContain("reach=");

        // 2. The ports wizard is the shared one: Where, the machine's settings without its ports, then Ports with the
        //    game address; no address and no HTTPS.
        String wizard = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?workload=" + kind + "&reach=ports").body();
        assertThat(wizard).as("step 2: where, options and ports")
            .contains("data-zf-step=\"where\"").contains("data-zf-step=\"settings\"")
            .contains("data-zf-step=\"ports\"").contains("name=\"" + PutOnline.GAME_ADDRESS.getName() + "\"");
        assertThat(wizard).as("step 2: no HTTPS step and no address")
            .doesNotContain("data-zf-step=\"https\"")
            .doesNotContain("name=\"" + PutOnline.HOSTNAME.getName() + "\"");
        assertThat(wizard).as("step 2: the Ports step owns the ports; Options asks the machine's own settings")
            .doesNotContain("settings.published_ports").contains("name=\"settings.image\"");
        assertThat(wizard).as("step 2: the Ports step's lead never calls the guest's port a container port")
            .contains("what it is for, the port and its protocol").doesNotContain("its container port");
        assertThat(handler.getSchema().getField(PublishedPort.FIELD).getAttribute(FieldAttributes.HELP).filters()
                .asMap().get("workload"))
            .as("step 2: its Configuration's ports help is worded for its kind").isEqualTo(workload);

        // 2a. A port on loopback alone is refused in its kind's words: an Incus machine's ports are NAT proxies on
        //     every address of its host.
        Throwable loopback = catchThrowable(() -> handler.specFor(0, new LinkedHashMap<>(Map.of("image", image,
            PublishedPort.FIELD, Map.of("game", "127.0.0.1::25565/tcp")))));
        assertThat(loopback).as("step 2a: refused").isInstanceOf(Violations.class);
        assertThat(MicrocopyText.say(((Violations) loopback).all().getFirst().message()))
            .as("step 2a: in its kind's words").isEqualTo("Port game publishes on loopback only, but a "
                + machineWords + " publishes its ports on every address of its host");

        try (FakeIncusSocket incus = FakeIncusSocket.start()) {
            int vmHost = HostFixtures.admittedIncusHost(PREFIX + label + "-host");
            Row host = Models.get(HostModel.class).findById(vmHost);
            host.set(HostModel.MODE, HostModel.MODE_LOCAL);
            host.set(HostModel.INCUS_URL, incus.url());
            host.set(HostModel.PUBLIC_IPV4, HOST_IPV4);
            Models.get(HostModel.class).save(host);
            Integer vmId = null;
            try {
                String gameAddress = label + "." + ORIGIN;
                Map<String, Object> form = new LinkedHashMap<>();
                form.put(InstanceModel.NAME.getName(), PREFIX + label + "-service");
                form.put("hostId", vmHost);
                form.put(InstanceModel.KIND.getName(), kind);
                form.put(InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image",
                    image, PublishedPort.SRV_SERVICE, "minecraft")));
                form.put(PutOnline.PORTS, List.of(portRow("game", "25565", "tcp")));
                form.put(PutOnline.GAME_ADDRESS.getName(), gameAddress);

                // 2b. THE ASSERTION: its Ports step's summary says where the game port listens in the machine's own
                //     words, from its kind's isolation fact.
                List<FormStep> steps = PutOnline.PUT_WORKLOAD_SERVICE_ONLINE.input().form().steps();
                FormStep ports = steps.stream().filter(step -> step.id().equals(PutOnline.PORTS)).findFirst()
                    .orElseThrow();
                List<SummaryLine> summary = OperationPipeline.validate(OperationRequest.of(
                        PutOnline.PUT_WORKLOAD_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
                        .form(form),
                    steps.subList(0, steps.indexOf(ports) + 1).stream().flatMap(step -> step.entryNames().stream())
                        .toList(), ports);
                assertThat(summary.getLast().value().filters().asMap().get("workload"))
                    .as("step 2b: the game row is worded for its kind").isEqualTo(workload);

                // 3. One run with a game port and a game address: app, ports and game address done, and started.
                OperationRun run = RunWaits.ended(RunWaits.runOf(OperationPipeline.invoke(
                        OperationRequest.of(PutOnline.PUT_WORKLOAD_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION)
                            .caller(operator).form(form))),
                    operator, "step 3");
                Row vm = Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq(PREFIX + label + "-service")).first();
                assertThat(vm).as("step 3: the machine exists (%s)", run.outcome()).isNotNull();
                vmId = vm.get(InstanceModel.ID);
                assertThat(run.status()).as("step 3: the run succeeded (%s)", run.outcome())
                    .isEqualTo(OperationRunStatus.SUCCEEDED);
                // Its first start meets the driver's kernel-truth check, which reads the local nft for the guest's
                // live tap; this daemon is hermetic and names none, so the start is left undone here
                // (IncusPublishedPortsLiveTest starts one on a real host).
                assertThat(List.of(run.skipped(1), run.skipped(2)))
                    .as("step 3: its ports and its game address were done (%s)", run.outcome())
                    .containsExactly(false, false);

                // 4. The ledger holds the game port publicly on the Incus host, and the settings name it.
                List<PublishedPort> published = PublishedPort.of(InstanceModel.settingsOf(
                    Models.get(InstanceModel.class).findById(vmId)));
                assertThat(published).extracting(PublishedPort::name).as("step 4: the game port is published")
                    .containsExactly("game");
                int hostPort = Objects.requireNonNull(published.getFirst().hostPort());
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, vmId)).as("step 4: claimed publicly on its host")
                    .anySatisfy(claim -> {
                        assertThat((Integer) claim.get(PortAllocationModel.PORT)).isEqualTo(hostPort);
                        assertThat((String) claim.get(PortAllocationModel.HOST_IP)).isEmpty();
                        assertThat((Integer) claim.get(PortAllocationModel.HOST_ID)).isEqualTo(vmHost);
                    });

                // 5. THE ASSERTION: the Incus daemon holds the machine with a NAT proxy device forwarding that host
                //    port to the guest's game port.
                assertThat(incus.daemon.instances.values()).as("step 5: the machine has its game port's proxy")
                    .anySatisfy(instance -> {
                        Map<?, ?> proxy = (Map<?, ?>) ((Map<?, ?>) instance.get("devices")).get("hohport-tcp-25565");
                        assertThat(proxy).isNotNull();
                        assertThat(proxy.get("type")).isEqualTo("proxy");
                        assertThat(proxy.get("nat")).isEqualTo("true");
                        assertThat(proxy.get("listen")).isEqualTo("tcp:0.0.0.0:" + hostPort);
                    });

                // 6. Its game address has an SRV record on the game port, and its Overview says where to connect.
                Row srv = zoneRecord("_minecraft._tcp." + label, DnsRecordModel.TYPE_SRV);
                assertThat(srv).as("step 6: an SRV record for the game address exists").isNotNull();
                assertThat(DnsRecordModel.portOf(srv)).as("step 6: on the game port").isEqualTo(hostPort);
                String overview = adminGet("/admin/instances/" + vmId + "/page/overview").body();
                assertThat(overview).as("step 6: a Connect to card names the game address")
                    .contains("Connect to").contains("Players connect to " + gameAddress + ", or to a port below.");
                assertThat(overview).as("step 6: its row is the game port at the host's address")
                    .contains("data-endpoint-port=\"" + hostPort + "\"").contains(HOST_IPV4 + ":" + hostPort);
                assertThat(overview).as("step 6b: its Network card admits the published ports reach it from outside")
                    .contains("From outside its host, only its published ports reach it.")
                    .doesNotContain("Nothing outside its host can reach it directly.");
            } finally {
                if (vmId != null) {
                    GameAddresses.set(vmId, null);
                    PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, vmId);
                    InstanceRowCleanup.delete(vmId);
                }
                HardDeletes.byId(Models.get(HostModel.class), vmHost);
            }
        }
    }

    /** A container template that publishes no ports of its own is a website: its wizard asks an address and HTTPS. */
    @Test
    void aContainerTemplateWithoutPublishedPortsKeepsTheWebsiteSteps() throws Exception {
        Row web = Models.get(InstanceTemplateModel.class).createEmptyRow();
        web.set(InstanceTemplateModel.NAME, PREFIX + "web");
        web.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        web.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "nginx", "container_port", 80)));
        web.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
        web.set(InstanceTemplateModel.APPROVED_BY_USER_ID, TenantConduits.operatorUser().get(UserModel.ID));
        Models.get(InstanceTemplateModel.class).save(web);
        try {
            // 1. Its wizard is the website flow: Where, then HTTPS with the address, and no Ports step.
            String wizard = adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?template="
                + web.get(InstanceTemplateModel.ID)).body();
            assertThat(wizard).as("step 1: where and HTTPS")
                .contains("data-zf-step=\"where\"").contains("data-zf-step=\"https\"");
            assertThat(wizard).as("step 1: no Ports step and no game address")
                .doesNotContain("data-zf-step=\"ports\"")
                .doesNotContain("name=\"" + PutOnline.GAME_ADDRESS.getName() + "\"");
        } finally {
            HardDeletes.row(Models.get(InstanceTemplateModel.class), web);
        }
    }

    /** @return the service form for a game server on the test host */
    private static Map<String, Object> serviceForm(String name, String gamePort, String gameAddress) {
        Map<String, Object> form = new LinkedHashMap<>();
        form.put("name", name);
        form.put("hostId", hostId);
        form.put("variables", Map.of());
        form.put(PutOnline.PORTS, Map.of("game", gamePort));
        form.put(PutOnline.GAME_ADDRESS.getName(), gameAddress);
        return form;
    }

    /** @return the kind-led service form for a container image on the test host */
    private static Map<String, Object> imageServiceForm(String name, Map<String, Object> moreSettings,
                                                        List<Map<String, Object>> ports, String gameAddress) {
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest",
            PublishedPort.SRV_SERVICE, "minecraft"));
        settings.putAll(moreSettings);
        Map<String, Object> form = new LinkedHashMap<>();
        form.put(InstanceModel.NAME.getName(), name);
        form.put("hostId", hostId);
        form.put(InstanceModel.KIND.getName(), "hohenheim:docker_container");
        form.put(InstanceModel.SETTINGS.getName(), settings);
        form.put(PutOnline.PORTS, ports);
        form.put(PutOnline.GAME_ADDRESS.getName(), gameAddress);
        return form;
    }

    /** @return one Ports row as the item list posts it */
    private static Map<String, Object> portRow(String purpose, String containerPort, String protocol) {
        return Map.of(PutOnline.PORT_PURPOSE.getName(), purpose, PutOnline.PORT_CONTAINER.getName(), containerPort,
            PutOnline.PORT_PROTOCOL.getName(), protocol);
    }

    /** @return the record of this name and type in the test zone, or null */
    private static Row zoneRecord(String name, String type) {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.ZONE_ID.eq(zoneId))
            .and(DnsRecordModel.NAME.eq(name))
            .and(DnsRecordModel.TYPE.eq(type))
            .first();
    }

    /** @return the opening tag of the first element carrying the marker attribute, empty when none does */
    private static String openTag(String page, String marker) {
        int at = page.indexOf(" " + marker);
        if (at < 0) {
            return "";
        }
        return page.substring(page.lastIndexOf('<', at), page.indexOf('>', at) + 1);
    }

    /** @return the drawn chooser card whose label is exactly this, empty when the chooser draws none */
    private static String chooserCard(String chooser, String label) {
        for (String card : chooser.split("<pl-choice-card")) {
            String drawn = card.contains("</pl-choice-card>") ? card.substring(0, card.indexOf("</pl-choice-card>"))
                : card;
            if (drawn.contains(">" + label + "<")) {
                return drawn;
            }
        }
        return "";
    }

    /** @return the value of a game read's state line */
    private static String stateLine(List<RecordReadLines.Line> lines) {
        return lines.stream().filter(line -> line.name().equals("game_state")).findFirst().orElseThrow().value();
    }
}
