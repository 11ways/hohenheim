package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ApplicationUpstreams;
import be.elevenways.hohenheim.server.application.InstanceUpstreamHandler;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.cms.OwnNetworkNameParts;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseServerMoves;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceResize;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.network.OwnNetworkMachine;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.VpnRoutes;
import be.elevenways.zenit.common.task.TaskBatch;
import be.elevenways.hohenheim.server.network.WayOutWatch;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.GuestCardOutcome;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.server.vpn.VpnWayInKind;
import be.elevenways.hohenheim.server.task.KeepVpnWayIns;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.application.ReleaseSettling;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeIncusSocket;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import com.microsoft.playwright.Page;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A network of one's own through the real MCP endpoint and the panel, its machine played by a recording applier: an
 * operator makes one on an Incus server in a block nothing on the machine uses, adds apps to it at fixed addresses
 * under names in the inside-only zone, gives it a way out through one of them, reads it by tool, on the server's
 * overview, on its own page and on an app's Network tab, adds an app through the page's dialog, lets sources reach a
 * hidden app's ports and a local-network guest's listed ports through the Allow dialog, reads the guest's address
 * from its server, holds the private names under a real zone, puts a managed database on it by its own code (its
 * engine joins beside its own connection), serves an app taking its way out from an address at its app port, and
 * takes it down again, and one built from code keeps its place there through every release of it,
 * every refusal said in words before anything changes and every removed app taken off at once. Each screen of board
 * FO154 it walks is saved under build/own-networks/ to compare with the board; that an allowed source reaches the
 * port and another is refused is IncusPublishedPortsLiveTest's and DockerPortRunLiveTest's proof on Daystrom.
 *
 * AIDEV-NOTE: the applier stands in for the bridge, the Docker network, the nft chains and the route: that the apps
 * reach each other by name and address, that None and a stopped gateway fail closed, that an app outside cannot
 * reach in, that a removed app reaches nothing and that a member cannot send as another address is
 * OwnNetworkLiveTest's proof on Daystrom.
 *
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class OwnNetworksJourneyTest extends HohenheimTestBase {

    /** A moment in the product's date form, 2026-12-18 03:15. */
    private static final String DAY_TIME = "\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}";

    private static final String DIALOG = ".pl-alertdialog-modal[data-open]";
    private static final String OK = DIALOG + " pl-button[data-cms-confirm-ok]";
    private static final Path SHOTS = Path.of("build", "own-networks");

    private static final String PREFIX = "own-net-";

    @Test
    void anOperatorMakesANetworkAddsAppsGivesItAWayOutAndTakesItDown() throws Exception {
        StepTimes times = StepTimes.of("OwnNetworksJourneyTest");
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        Recording machine = new Recording();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        OwnNetworks.overrideForTest(machine);
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            int incus = HostFixtures.admittedIncusHost(PREFIX + "incus-" + tag);
            cleanUp.push(() -> HardDeletes.byId(Models.get(HostModel.class), incus));
            String incusCode = McpCalls.code(HostModel.MODEL_ID, incus, operator);
            String dockerCode = McpCalls.code(HostModel.MODEL_ID, HostModel.localHostId(), operator);
            int web = app(cleanUp, "web-" + tag);
            int gate = app(cleanUp, "gate-" + tag);
            int spare = app(cleanUp, "spare-" + tag);
            String webCode = McpCalls.code(InstanceModel.MODEL_ID, web, operator);
            String gateCode = McpCalls.code(InstanceModel.MODEL_ID, gate, operator);
            String spareCode = McpCalls.code(InstanceModel.MODEL_ID, spare, operator);
            String name = "lab-" + tag;

            times.step("1");
            // 1. Refused in words before anything is written: a server without Incus, addresses that are no block of
            //    the sizes a network takes.
            assertRefused(admin.call("network_set", Map.of("server", dockerCode, "name", name)),
                "step 1: no Incus", "A network lives on an Incus server");
            assertRefused(admin.call("network_set", Map.of("server", incusCode, "name", name, "subnet",
                "10.0.0.0/8")), "step 1: too big a block", "an IPv4 block from /16 to /26");
            assertThat(Models.get(NetworkModel.class).find().where(NetworkModel.NAME.eq(name)).all())
                .as("step 1: nothing was written").isEmpty();
            Row incusRow = Objects.requireNonNull(Models.get(HostModel.class).findById(incus));
            String free = OwnNetworks.blockFor(incusRow, null);
            machine.used.add(new NetworkSubnets.Used(Objects.requireNonNull(OwnNetworkState.blockOf(free)),
                HohenheimMicrocopy.VIOLATIONS.of("block_used_by_docker").withArg("name", "probe-" + tag)));

            times.step("2");
            // 2. An operator makes the network: its block the first of the installation's range that nothing on the
            //    machine uses (the Docker network the machine reports holds the first free one), no way out, nothing
            //    applied to the machine while it holds no app. An asked block overlapping what the machine uses or
            //    another network is refused in words naming it.

            McpHttpSession.Answer made = admin.call("network_set", Map.of("server", incusCode, "name", name));
            assertThat(made.error()).as("step 2: " + made.text()).isFalse();
            Row network = Objects.requireNonNull(Models.get(NetworkModel.class).find()
                .where(NetworkModel.NAME.eq(name)).first(), "step 2: the network");
            int networkId = network.get(NetworkModel.ID);
            cleanUp.push(() -> {
                Row left = Models.get(NetworkModel.class).findById(networkId);
                if (left == null) return;
                left.set(NetworkModel.WAY_OUT, NetworkWayOut.NONE.token());
                left.set(NetworkModel.GATEWAY_INSTANCE_ID, null);
                Models.get(NetworkModel.class).save(left);
                HardDeletes.where(Models.get(NetworkMemberModel.class), NetworkMemberModel.NETWORK_ID.eq(networkId));
                HardDeletes.byId(Models.get(NetworkModel.class), networkId);
            });
            String networkCode = McpCalls.code(NetworkModel.MODEL_ID, networkId, operator);
            assertThat(made.text()).as("step 2: answers its code").contains(networkCode);
            OwnNetworkState state = OwnNetworks.stateOf(network);
            assertThat(state.wayOut()).as("step 2: no way out by default").isEqualTo(NetworkWayOut.NONE);
            assertThat(state.block().prefixLength()).as("step 2: a /24 of the range").isEqualTo(24);
            assertThat(state.subnet()).as("step 2: never the block the machine's Docker network holds")
                .isNotEqualTo(free);
            assertThat(state.bridge()).as("step 2: a bridge name the kernel takes").hasSize(15);
            assertThat(machine.applied).as("step 2: nothing applied without apps").isEmpty();
            assertRefused(admin.call("network_set", Map.of("server", incusCode, "name", "other-" + tag, "subnet",
                free)), "step 2: a block the machine uses", "overlaps Docker network probe-" + tag);
            assertRefused(admin.call("network_set", Map.of("server", incusCode, "name", "other-" + tag, "subnet",
                state.subnet())), "step 2: a block another network holds", "overlaps network " + name);
            assertRefused(admin.call("network_set", Map.of("server", incusCode, "name", name.toUpperCase())),
                "step 2: the same name again", "is already called " + name);

            times.step("2b");
            // 2b. Board screen 2: the make form under the server says what a network is before it asks anything, the
            //     name with what names on it end in, the way out as three cards naming the server, the proposed block
            //     read in words with its Change and why it was chosen, the VPN tick, and Make the network.
            page.setViewportSize(1500, 900);
            navigateToApp(CmsRoutes.createUnder(HohenheimSlugs.ADMIN, HohenheimSlugs.NETWORKS, incus).toUrl());
            waitForHydration();
            assertContainsText("[data-cms-record-lead]", "Apps on a network reach each other on every port and find"
                + " each other by name. Nothing else reaches them unless you allow it.", "step 2b: the form's lead");
            String makeForm = page.locator("main").textContent();
            String incusName = String.valueOf((Object) incusRow.get(HostModel.NAME));
            assertThat(makeForm).as("step 2b: the form, in the board's order")
                .contains("Make a network").contains("Names on it end in its name, then ." + OwnNetworks.ending())
                .contains("Nothing on it reaches the internet, " + incusName + " or any other app.")
                .contains("Through " + incusName).contains("Through an app")
                .contains("Chosen because nothing the server knows and nothing the VPN leads to uses them. They cannot"
                    + " change later.")
                .contains("Reachable over the VPN").doesNotContain("Over the VPN");
            String proposed = OwnNetworks.blockFor(incusRow, null);
            IpRanges.Range proposedBlock = Objects.requireNonNull(OwnNetworkState.blockOf(proposed));
            assertThat(makeForm).as("step 2b: the proposed block read in words, its field folded under Change")
                .contains(NetworkSubnets.addressAt(proposedBlock, 1) + " to " + NetworkSubnets.addressAt(proposedBlock,
                    (1 << (32 - proposedBlock.prefixLength())) - 2)).contains("Change");
            assertThat(page.locator("pl-button[data-cms-form-save]").first().textContent())
                .as("step 2b: the button makes it").contains("Make the network");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("2-make-form.png")).setFullPage(true));
            times.step("3");
            // 3. Two apps join under their names, at the first addresses of the block; the inside-only zone holds
            //    their names at once, the join writes the network to the machine and gives each app its card beside
            //    its own way out at once, never waiting for a restart, managed: Hohenheim sets it up inside the
            //    guest. A guest file of its own the set-up changed is said in the join's answer and kept on its row,
            //    and the second join sets the first app's names up again once it commits; an app joins only once.
            machine.guestFile = "/etc/network/interfaces";
            machine.upAtNextStart = List.of("hn" + Integer.toString(networkId, 36));
            McpHttpSession.Answer joined = admin.call("network_app_set", Map.of("network", networkCode, "label", "web",
                "app", webCode));
            machine.guestFile = null;
            machine.upAtNextStart = List.of();
            assertThat(joined.error()).as("step 3: " + joined.text()).isFalse();
            assertThat(joined.text()).as("step 3: THE ASSERTION, the guest's own file said in the answer")
                .contains("Hohenheim added one line to its own /etc/network/interfaces so it reads the card's"
                    + " settings, and changed nothing else in it.");
            assertThat(joined.text()).as("step 3: THE ASSERTION, a card the running guest could not bring up is said")
                .contains("Its card on " + name + " comes up at its next start");
            String webRead = admin.call("read", Map.of("codes", List.of(webCode))).text();
            assertThat(webRead).as("step 3: and its read says so until it starts\n" + webRead)
                .contains("Its card on " + name + " comes up at its next start");
            // The row every start stamps: an application's serving release, else its own.
            int webRuns = Objects.requireNonNull(ApplicationReleases.runtimeRows(List.of(Objects.requireNonNull(
                Models.get(InstanceModel.class).findById(web)))).get(web)).get(InstanceModel.ID);
            Instant startedBefore = Objects.requireNonNull(Models.get(InstanceModel.class).findById(webRuns))
                .get(InstanceModel.STARTED_AT);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(webRuns))
                .assign(InstanceModel.STARTED_AT, Now.instant().plusSeconds(1)).updateAll();
            assertThat(admin.call("read", Map.of("codes", List.of(webCode))).text())
                .as("step 3: a start since, as every start stamps it, and it is said no more")
                .doesNotContain("comes up at its next start");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(webRuns))
                .assign(InstanceModel.STARTED_AT, startedBefore).updateAll();
            // A deploy or start whose running guest still could not bring the card up (the runtime's way) keeps the
            // first moment it waited; after a start since, it waits anew from now and the read says it again.
            Instant since = waitsSince(networkId, web);
            List<NetworkCard> webCards = OwnNetworks.cardsFor(web);
            GuestCardOutcome stillDown = new GuestCardOutcome(null, List.of("hn" + Integer.toString(networkId, 36)));
            OwnNetworks.cardsSetUp(web, webCards, stillDown);
            assertThat(waitsSince(networkId, web)).as("step 3: THE ASSERTION, the first moment it waited is kept")
                .isEqualTo(since);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(webRuns))
                .assign(InstanceModel.STARTED_AT, since).updateAll();
            OwnNetworks.cardsSetUp(web, webCards, stillDown);
            assertThat(waitsSince(networkId, web)).as("step 3: THE ASSERTION, a start since, then waiting anew")
                .isAfter(since);
            assertThat(admin.call("read", Map.of("codes", List.of(webCode))).text()).as("step 3: and its read says it"
                + " again").contains("Its card on " + name + " comes up at its next start");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(webRuns))
                .assign(InstanceModel.STARTED_AT, startedBefore).updateAll();
            assertThat(machine.settled).as("step 3: no other app to set up again").isEmpty();
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "gate", "app",
                gateCode)).error()).as("step 3: the second app").isFalse();
            assertThat(machine.settled).as("step 3: the first app's names set up again, not the joining one's")
                .containsExactly(web);
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "again", "app",
                webCode)), "step 3: an app twice", "is already on network");
            String webAddress = state.gateway().replaceAll("\\.1$", ".10");
            String gateAddress = state.gateway().replaceAll("\\.1$", ".11");
            Row webMember = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(networkId, web));
            assertThat((Object) webMember.get(NetworkMemberModel.ADDRESS)).as("step 3: the first member address")
                .isEqualTo(webAddress);
            assertThat((Object) webMember.get(NetworkMemberModel.MANAGES_CARD)).as("step 3: a join is managed")
                .isEqualTo(true);
            assertThat((Object) webMember.get(NetworkMemberModel.GUEST_FILE_CHANGED)).as("step 3: the file, kept")
                .isEqualTo("/etc/network/interfaces");
            // A join that loses a race for an address or a name to another that committed first is refused by the
            // network's unique index; it is said in the words a judged one gets, as the framework classifies each
            // engine's driver words (PostgreSQL names the index, SQLite only its columns, the first of which used to be
            // read as the whole key), and another duplicate is left as it came.
            for (List<String> race : List.of(
                    List.of("ERROR: duplicate key value violates unique constraint \"network_members_address\"\n"
                        + "  Detail: Key (network_id, address)=(1, " + webAddress + ") already exists.", webAddress),
                    List.of("[SQLITE_CONSTRAINT_UNIQUE] A UNIQUE constraint failed (UNIQUE constraint failed:"
                        + " network_members.network_id, network_members.address)", webAddress),
                    List.of("[SQLITE_CONSTRAINT_UNIQUE] A UNIQUE constraint failed (UNIQUE constraint failed:"
                        + " network_members.network_id, network_members.label)", "web"))) {
                DuplicateKeyException refused = Objects.requireNonNull(DuplicateKeyException.from("network_members",
                    null, new SQLException(race.get(0))), race.get(0));
                Violations lost = OwnNetworks.takenRefusal(refused, webMember);
                assertThat(lost == null ? null : operator.text(lost.all().getFirst().message()))
                    .as("step 3: THE ASSERTION, a lost race said as taken: %s", race.get(0))
                    .contains(race.get(1));
            }
            assertThat((Object) OwnNetworks.takenRefusal(Objects.requireNonNull(DuplicateKeyException.from(
                    "network_members", null, new SQLException("[SQLITE_CONSTRAINT_UNIQUE] A UNIQUE constraint failed"
                        + " (UNIQUE constraint failed: network_members.network_id, network_members.instance_id)"))),
                    webMember))
                .as("step 3: another index's duplicate is no taken refusal").isNull();
            Row zone = Objects.requireNonNull(Models.get(DnsZoneModel.class).findByOrigin(OwnNetworks.ending()),
                "step 3: the inside zone");
            assertThat((Object) zone.get(DnsZoneModel.INSIDE_ONLY)).as("step 3: answered inside only").isEqualTo(true);
            assertThat(records(zone, name)).as("step 3: one name per app, at its address")
                .containsEntry("web." + name, webAddress).containsEntry("gate." + name, gateAddress).hasSize(2);
            assertThat(machine.applied).as("step 3: the join wrote the network to the machine").isNotEmpty();
            assertThat(machine.last().members()).as("step 3: with both apps").hasSize(2);
            assertThat(machine.changed).as("step 3: THE ASSERTION, each card given at once, beside its own way out")
                .anySatisfy(change -> assertThat(change.instanceId() == web && change.was() == null
                    && change.now() != null && !change.now().takesWayOut() && change.now().address().equals(webAddress)
                    && change.now().managed() && change.now().domain().equals(state.domain())
                    && change.now().names().containsKey("web." + state.domain())).isTrue())
                .anySatisfy(change -> assertThat(change.instanceId() == gate && change.was() == null
                    && change.now() != null && change.now().address().equals(gateAddress)).isTrue());
            assertThat(OwnNetworks.cardsFor(web)).as("step 3: web starts with its card").singleElement()
                .extracting(NetworkCard::guestName).isEqualTo("hn" + Integer.toString(networkId, 36));
            assertThat(machine.last().forwardRules()).as("step 3: None leaves nowhere")
                .contains("iifname \"" + state.bridge() + "\" drop");

            times.step("3b");
            // 3b. An older membership (made before Hohenheim set cards up inside guests) is left as it is until its
            //     operator turns management on: that one call names and sets its card up (the card it held, unmanaged,
            //     becomes the managed one), and it is never turned off again. A rename sets the other managed apps'
            //     names up again; the renamed app's own too.
            Models.get(NetworkMemberModel.class).find().where(NetworkMemberModel.NETWORK_ID.eq(networkId))
                .where(NetworkMemberModel.INSTANCE_ID.eq(gate)).assign(NetworkMemberModel.MANAGES_CARD, false)
                .updateAll();
            int managedBefore = machine.changed.size();
            McpHttpSession.Answer managed = admin.call("network_app_set", Map.of("network", networkCode, "label",
                "gate", "manages_card", true));
            assertThat(managed.error()).as("step 3b: " + managed.text()).isFalse();
            assertThat(machine.changed.subList(managedBefore, machine.changed.size()))
                .as("step 3b: THE ASSERTION, its card taken under management at once").singleElement()
                .satisfies(change -> assertThat(change.instanceId() == gate && change.was() != null
                    && !change.was().managed() && change.now() != null && change.now().managed()
                    && change.was().bridge().equals(change.now().bridge())).isTrue());
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "gate",
                "manages_card", false)), "step 3b: never turned off",
                "Hohenheim keeps setting up a card it set up once");
            machine.settled.clear();
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "gate", "new_name",
                "gate2")).error()).as("step 3b: renamed").isFalse();
            assertThat(machine.settled).as("step 3b: every managed app's names set up again")
                .containsExactlyInAnyOrder(web, gate);
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "gate2", "new_name",
                "gate")).error()).as("step 3b: and back").isFalse();
            machine.settled.clear();

            times.step("4");
            // 4. The way out through an app: the web app takes the network's way out, so it is no gateway; running,
            //    it is restarted onto it once the change commits (its card becomes its connection), and nothing is
            //    given at once. The gate keeps its own and becomes one; the machine then routes everything leaving
            //    to it, and the gate can neither take the network's way out nor leave while it is the way out.
            List<String> restarts = new CopyOnWriteArrayList<>();
            InstanceResize.setApplierForTesting((apply, id) -> restarts.add(apply + " " + id));
            cleanUp.push(InstanceResize::resetApplierForTesting);
            String webStatus = Objects.requireNonNull(Models.get(InstanceModel.class).findById(web))
                .get(InstanceModel.STATUS);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(web))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            int givenBefore = machine.changed.size();
            // 4a. An app that publishes a port on its server is refused the way out, naming the port: its next start
            //     would have refused it, and left it down. Nor is one that took the way out given a port after.
            Map<String, Object> webSettings = InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(web));
            publishes(web, webSettings, "7777:8080/udp");
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "web",
                "takes_way_out", true)), "step 4a: THE ASSERTION, refused at the join",
                "publishes port 7777/udp on its server");
            assertThat(OwnNetworks.cardsFor(web)).as("step 4a: it keeps its own way out").singleElement()
                .matches(card -> !card.takesWayOut());
            assertThat(restarts).as("step 4a: and was not restarted for it").isEmpty();
            publishes(web, webSettings, null);
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "web",
                "takes_way_out", true)).error()).as("step 4: the web app takes the way out").isFalse();
            assertThat(restarts).as("step 4: THE ASSERTION, restarted onto its new connection")
                .containsExactly(InstanceResize.Apply.RESTART + " " + web);
            assertThat(machine.changed.subList(givenBefore, machine.changed.size())).as("step 4: no card given at once")
                .isEmpty();
            assertThat(machine.settled).as("step 4: no name changed, no guest set up again").isEmpty();
            assertThatThrownBy(() -> publishes(web, webSettings, "7777:8080/udp"))
                .as("step 4a: nor a port to an app that leaves through the network")
                .isInstanceOfSatisfying(Violations.class, refused -> assertThat(refused.all()).singleElement()
                    .satisfies(violation -> assertThat(violation.message().key())
                        .isEqualTo("network_connection_publishes")));
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(web))
                .assign(InstanceModel.STATUS, webStatus).updateAll();
            assertRefused(admin.call("network_set", Map.of("code", networkCode, "way_out", "app", "gateway_app",
                webCode)), "step 4: a gateway taking the network's", "an app on the network that keeps its own way out");
            McpHttpSession.Answer through = admin.call("network_set", Map.of("code", networkCode, "way_out", "app",
                "gateway_app", gateCode));
            assertThat(through.error()).as("step 4: " + through.text()).isFalse();
            assertThat(machine.last().routeGateway()).as("step 4: everything leaves through the gate")
                .isEqualTo(gateAddress);
            assertThat(machine.changed).as("step 4: the gate's card passes others' packets from now on")
                .anySatisfy(change -> assertThat(change.instanceId() == gate && change.now() != null
                    && change.now().forwards()).isTrue());
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "gate",
                "takes_way_out", true)), "step 4: the gateway keeps its own", "so it keeps its own way out");
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "gate", "remove",
                true)), "step 4: the gateway stays", "is the way out of network");
            assertThat(OwnNetworks.cardsFor(web)).as("step 4: the web app's card is its connection").singleElement()
                .matches(NetworkCard::takesWayOut).extracting(NetworkCard::address).isEqualTo(webAddress);
            assertThat(OwnNetworks.cardsFor(gate)).as("step 4: the gate keeps its own, the card beside it")
                .singleElement().matches(card -> !card.takesWayOut()).extracting(NetworkCard::bridge)
                .isEqualTo(state.bridge());

            times.step("4a");
            // 4a. The network reaches a range over the VPN (the column a round of the VPN writes): the next round gives
            //     the gate, on it beside its own connection, a route through the way in's address without a restart,
            //     and the server's table routes it for the web app, whose connection the network is and whose own card
            //     carries none. Nothing changed, nothing is done again. A guest that refuses is said in words, keeps
            //     what it held on its row and is tried again; taken off, both lose it.
            Row reaching = Models.get(NetworkModel.class).findById(networkId);
            reach(networkId, "own1net/own1res=10.47.0.0/16");
            machine.settled.clear();
            VpnRoutes.keep(new TaskBatch());
            assertThat(machine.applied.getLast().reaches()).as("step 4a: the server's table").containsExactly("10.47.0.0/16");
            assertThat(machine.settled).as("step 4a: the gate alone is set up again, not restarted").containsExactly(gate);
            Map<Integer, List<NetworkCard.Route>> toTheOffice = Map.of(networkId,
                List.of(new NetworkCard.Route("10.47.0.0/16", state.wayInAddress())));
            assertThat(machine.routesHeld(gate)).as("step 4a: THE ASSERTION, handed its card with the route, though it"
                + " joined before the range was chosen").isEqualTo(toTheOffice);
            assertThat(OwnNetworks.cardsFor(gate).getFirst().routes()).as("step 4a: the gate's own route")
                .containsExactly(new NetworkCard.Route("10.47.0.0/16", state.wayInAddress()));
            assertThat(OwnNetworks.cardsFor(web).getFirst().routes()).as("step 4a: the web app's is the table's").isEmpty();
            assertThat((String) Models.get(NetworkMemberModel.class).findPair(networkId, gate)
                .get(NetworkMemberModel.VPN_ROUTES)).as("step 4a: kept on its row").isEqualTo("10.47.0.0/16");
            int applies = machine.applied.size();
            VpnRoutes.keep(new TaskBatch());
            assertThat(machine.settled).as("step 4a: a round with nothing new does nothing").containsExactly(gate);
            assertThat(machine.applied).as("step 4a: nor on the server").hasSize(applies);

            reach(networkId, "own1net/own1res=10.48.0.0/16");
            machine.settleRefusal = "the guest is busy";
            TaskBatch refusedRound = new TaskBatch();
            VpnRoutes.keep(refusedRound);
            assertThat(refusedRound.hasFailures()).as("step 4a: the round says it").isTrue();
            assertThat(VpnRoutes.troublesOf(networkId)).as("step 4a: the gate's words").containsOnlyKeys(gate);
            assertThat((String) Models.get(NetworkMemberModel.class).findPair(networkId, gate)
                .get(NetworkMemberModel.VPN_ROUTES)).as("step 4a: it holds what it held").isEqualTo("10.47.0.0/16");
            machine.settleRefusal = null;
            VpnRoutes.keep(new TaskBatch());
            assertThat(VpnRoutes.troublesOf(networkId)).as("step 4a: tried again").isEmpty();

            reach(networkId, reaching.get(NetworkModel.VPN_REACH_RANGES));
            VpnRoutes.keep(new TaskBatch());
            assertThat(machine.applied.getLast().reaches()).as("step 4a: gone from the server's table").isEmpty();
            assertThat(OwnNetworks.cardsFor(gate).getFirst().routes()).as("step 4a: gone from the gate").isEmpty();
            assertThat(machine.routesHeld(gate)).as("step 4a: THE ASSERTION, handed its card without the route")
                .isEqualTo(Map.of(networkId, List.of()));
            assertThat((String) Models.get(NetworkMemberModel.class).findPair(networkId, gate)
                .get(NetworkMemberModel.VPN_ROUTES)).as("step 4a: and from its row").isNull();
            machine.settled.clear();

            times.step("4a2");
            // 4a2. An app on two networks is handed the cards of both, each with its own routes, by whatever changes
            //      one of them, as its guest keeps only what it is handed: joining the second, a range of either, a
            //      name on either, a range taken off and leaving. Its rows say what it was handed and no more: a name
            //      set up again in a workload that takes no route with it (a Docker app's) leaves them as they were,
            //      so the next round still gives the range.
            String annexName = "annex-" + tag;
            McpHttpSession.Answer annexMade = admin.call("network_set", Map.of("server", incusCode, "name", annexName));
            assertThat(annexMade.error()).as("step 4a2: " + annexMade.text()).isFalse();
            Row annex = Objects.requireNonNull(Models.get(NetworkModel.class).find()
                .where(NetworkModel.NAME.eq(annexName)).first(), "step 4a2: the second network");
            int annexId = annex.get(NetworkModel.ID);
            cleanUp.push(() -> {
                HardDeletes.where(Models.get(NetworkMemberModel.class), NetworkMemberModel.NETWORK_ID.eq(annexId));
                HardDeletes.byId(Models.get(NetworkModel.class), annexId);
            });
            String annexCode = McpCalls.code(NetworkModel.MODEL_ID, annexId, operator);
            NetworkCard.Route overAnnex = new NetworkCard.Route("10.49.0.0/16",
                OwnNetworks.stateOf(annex).wayInAddress());
            reach(networkId, "own1net/own1res=10.47.0.0/16");
            VpnRoutes.keep(new TaskBatch());
            McpHttpSession.Answer both = admin.call("network_app_set", Map.of("network", annexCode, "label", "gate",
                "app", gateCode));
            assertThat(both.error()).as("step 4a2: " + both.text()).isFalse();
            assertThat(machine.routesHeld(gate)).as("step 4a2: THE ASSERTION, the join leaves it the first network's")
                .isEqualTo(Map.of(networkId, toTheOffice.get(networkId), annexId, List.of()));

            machine.settled.clear();
            reach(annexId, "own2net/own2res=10.49.0.0/16");
            VpnRoutes.keep(new TaskBatch());
            assertThat(machine.settled).as("step 4a2: set up once").containsExactly(gate);
            assertThat(machine.routesHeld(gate)).as("step 4a2: THE ASSERTION, both cards with their routes")
                .isEqualTo(Map.of(networkId, toTheOffice.get(networkId), annexId, List.of(overAnnex)));
            assertThat(routesOf(networkId, gate)).as("step 4a2: the first one's row").isEqualTo("10.47.0.0/16");
            assertThat(routesOf(annexId, gate)).as("step 4a2: the second one's row").isEqualTo("10.49.0.0/16");

            reach(networkId, "own1net/own1res=10.48.0.0/16");
            machine.namesElsewhere = true;
            assertThat(admin.call("network_app_set", Map.of("network", annexCode, "label", "gate", "new_name",
                "gate2")).error()).as("step 4a2: renamed").isFalse();
            machine.namesElsewhere = false;
            assertThat(routesOf(networkId, gate)).as("step 4a2: THE ASSERTION, no route written, none kept as given")
                .isEqualTo("10.47.0.0/16");
            NetworkCard.Route moved = new NetworkCard.Route("10.48.0.0/16", state.wayInAddress());
            VpnRoutes.keep(new TaskBatch());
            assertThat(machine.routesHeld(gate)).as("step 4a2: so the round gives it")
                .isEqualTo(Map.of(networkId, List.of(moved), annexId, List.of(overAnnex)));
            assertThat(routesOf(networkId, gate)).as("step 4a2: and then its row says it").isEqualTo("10.48.0.0/16");

            machine.held.clear();
            assertThat(admin.call("network_app_set", Map.of("network", annexCode, "label", "gate2", "new_name",
                "gate")).error()).as("step 4a2: and back").isFalse();
            assertThat(machine.routesHeld(gate)).as("step 4a2: THE ASSERTION, a name changes on one, both are set up")
                .isEqualTo(Map.of(networkId, List.of(moved), annexId, List.of(overAnnex)));

            reach(annexId, null);
            VpnRoutes.keep(new TaskBatch());
            assertThat(machine.routesHeld(gate)).as("step 4a2: THE ASSERTION, the range taken off, the other's stays")
                .isEqualTo(Map.of(networkId, List.of(moved), annexId, List.of()));
            assertThat(routesOf(annexId, gate)).as("step 4a2: gone from its row").isNull();

            assertThat(admin.call("network_app_set", Map.of("network", annexCode, "label", "gate", "remove", true))
                .error()).as("step 4a2: off the second").isFalse();
            assertThat(machine.changed.getLast().now()).as("step 4a2: its card taken off").isNull();
            assertThat(machine.routesHeld(gate)).as("step 4a2: THE ASSERTION, it keeps the first with its route")
                .isEqualTo(Map.of(networkId, List.of(moved)));
            reach(networkId, reaching.get(NetworkModel.VPN_REACH_RANGES));
            VpnRoutes.keep(new TaskBatch());
            assertThat(HardDeletes.byId(Models.get(NetworkModel.class), annexId)).as("step 4a2: taken down").isTrue();
            machine.settled.clear();

            times.step("4b");
            // 4b. Docker creates a member's container on its network only as its member row says: the web app's, with
            //     its row's address and the network's own address as its name server, passes; the gate keeps its own
            //     way out so it is no member there; another name server or another option beside the address is
            //     refused, and nothing of a refused one reaches the daemon.
            NetworkCard webCard = OwnNetworks.cardsFor(web).getFirst();
            FakeDockerDaemon daemon = new FakeDockerDaemon();
            DockerClient docker = new DockerClient(daemon);
            String webContainer = "own-net-web-" + tag;
            docker.createContainer(webContainer, memberSpec(web, webCard, webCard.gateway(), Map.of()),
                DockerContainerKind.HARDENING);
            assertThat(daemon.createBodyOf(webContainer)).as("step 4b: the member's container").isNotNull();
            Map<String, Map<String, Object>> refusedSpecs = Map.of(
                "the gate, no member there", memberSpec(gate, webCard, webCard.gateway(), Map.of()),
                "another name server", memberSpec(web, webCard, "9.9.9.9", Map.of()),
                "another option beside the address", memberSpec(web, webCard, webCard.gateway(),
                    Map.of("Links", List.of("other"))));
            refusedSpecs.forEach((what, spec) -> {
                String container = "own-net-refused-" + tag + "-" + what.length();
                assertThatThrownBy(() -> docker.createContainer(container, spec, DockerContainerKind.HARDENING))
                    .as("step 4b: " + what).isInstanceOf(IllegalArgumentException.class);
                assertThat(daemon.createBodyOf(container)).as("step 4b: " + what + " never reached the daemon")
                    .isNull();
            });

            times.step("4c");
            // 4c. A Docker app as the way out, a VPN client (R4): its author still may not declare NET_ADMIN, in
            //     today's words. Joined beside its own way out and made the way out by network_set alone, running, it
            //     is made again once the change commits; its create through the real driver carries what the policy
            //     stamps from that fact and nothing else: NET_ADMIN beside its kind's baseline, the tunnel device
            //     beside the device file its own row gives it, and the two network settings. A member's create holds
            //     none of it, a device file no row gives is refused (the tunnel device passed by a caller too), and the
            //     network's read says what its way out holds and that it is not running. Set back to none, its
            //     container no longer matches and is made again without any of it. The gate is the way out again
            //     after, which the read says cannot pass packets on, and the app leaves.
            int tunnel = workload(cleanUp, "tunnel-" + tag, "hohenheim:docker_container", HostModel.localHostId(),
                Map.of("image", "alpine", "tag", "3.22"));
            cleanUp.push(() -> {
                OwnNetworks.deleteForInstance(tunnel);
                HardDeletes.where(Models.get(InstanceDeviceModel.class), InstanceDeviceModel.INSTANCE_ID.eq(tunnel));
            });
            String tunnelCode = McpCalls.code(InstanceModel.MODEL_ID, tunnel, operator);
            String tunnelName = OwnNetworks.shownNameOf(Objects.requireNonNull(Models.get(InstanceModel.class)
                .findById(tunnel)));
            assertRefused(admin.call("app_docker_container_set", Map.of("code", tunnelCode, "capabilities",
                List.of("NET_ADMIN"))), "step 4c: an author declaring it", "Only these capabilities can be declared");
            McpHttpSession.Answer rendered = admin.call("app_device_set", Map.of("app", tunnelCode, "kind",
                "device_file", "name", "render", "device", "/dev/dri/renderD128"));
            assertThat(rendered.error()).as("step 4c: its own device row: " + rendered.text()).isFalse();
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "tunnel", "app",
                tunnelCode)).error()).as("step 4c: it joins beside its own way out").isFalse();
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(tunnel))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            restarts.clear();
            McpHttpSession.Answer tunnelled = admin.call("network_set", Map.of("code", networkCode, "way_out", "app",
                "gateway_app", tunnelCode));
            assertThat(tunnelled.error()).as("step 4c: " + tunnelled.text()).isFalse();
            assertThat(restarts).as("step 4c: THE ASSERTION, made again once the change commits; the gate it"
                + " replaces is no Docker app").containsExactly(InstanceResize.Apply.RESTART + " " + tunnel);
            DockerInstanceRuntime driver = daemon.sharedBridgeDriver();
            InstanceSpec tunnelSpec = new DockerContainerKind().specFor(tunnel, InstanceModel.settingsOf(
                Objects.requireNonNull(Models.get(InstanceModel.class).findById(tunnel))));
            driver.create(tunnelSpec);
            Map<?, ?> tunnelOut = (Map<?, ?>) Objects.requireNonNull(daemon.createBodyOf(tunnelSpec.handle()))
                .get("HostConfig");
            List<String> withAdmin = new ArrayList<>(DockerContainerKind.HARDENING.capabilities());
            withAdmin.add("NET_ADMIN");
            assertThat(Arrays.asList(tunnelOut.get("CapAdd"), tunnelOut.get("Devices"), tunnelOut.get("Sysctls")))
                .as("step 4c: THE ASSERTION, exactly the role's grants beside its own")
                .isEqualTo(List.of(withAdmin, List.of(ContainerHardening.deviceEntry("/dev/dri/renderD128"),
                    ContainerHardening.deviceEntry("/dev/net/tun")), Map.of("net.ipv4.ip_forward", "1",
                    "net.ipv4.conf.all.src_valid_mark", "1")));
            assertThat(driver.createdInRole(tunnelSpec)).as("step 4c: made as what it is").isTrue();
            assertThat(driver.createdWithDevices(tunnelSpec)).as("step 4c: THE ASSERTION, the role's own device is no"
                + " change, so its next start leaves it as it is").isTrue();
            Map<?, ?> memberHeld = (Map<?, ?>) Objects.requireNonNull(daemon.createBodyOf(webContainer))
                .get("HostConfig");
            assertThat(List.of(memberHeld.containsKey("Devices"), memberHeld.containsKey("Sysctls"),
                    String.valueOf(memberHeld.get("CapAdd")).contains("NET_ADMIN")))
                .as("step 4c: a member holds none of it").isEqualTo(List.of(false, false, false));
            Map<String, Map<String, Object>> strayDevices = Map.of(
                "a device file no row gives", strayDevice(tunnel, "/dev/sda"),
                "the tunnel device passed by a member", strayDevice(web, "/dev/net/tun"));
            strayDevices.forEach((what, spec) -> assertThatThrownBy(() -> docker.createContainer(
                    "own-net-stray-" + tag + "-" + what.length(), spec, DockerContainerKind.HARDENING))
                .as("step 4c: " + what).isInstanceOf(ContainerHardening.Refused.class)
                .hasMessageContaining("holds by a device row"));
            InstanceSpec publishing = new DockerContainerKind().specFor(tunnel, Map.of("image", "alpine", "tag",
                "3.22", "container_port", 80, "host_port", 48080)).withNetworkCards(List.of(webCard));
            Throwable ported = catchThrowable(() -> driver.create(publishing));
            assertThat(List.of(DeployFailure.of(ported), operator.text(DeployFailure.reasonOf(ported))))
                .as("step 4c: a port published by a member taking the way out is refused in its own words (R4)")
                .isEqualTo(List.of(DeployFailure.OWN_NETWORK_PORTS, "its connection is a network of one's own, which"
                    + " nothing outside it reaches, so it publishes no port of its own: take its published ports away"
                    + " and keep its container port, the app port it is reached on at " + webCard.address()
                    + " on that network"));
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(tunnel))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED).updateAll();
            String tunnelRead = admin.call("read", Map.of("codes", List.of(networkCode))).text();
            assertThat(tunnelRead).as("step 4c: THE ASSERTION, the read says what its way out is given\n" + tunnelRead)
                .contains("way out app: " + tunnelName + " is given what a way out needs, in its own network"
                    + " namespace alone and in every container made of it while it is the way out: the capability"
                    + " NET_ADMIN, the tunnel device /dev/net/tun and the settings net.ipv4.ip_forward=1,"
                    + " net.ipv4.conf.all.src_valid_mark=1.")
                .contains("way out app: " + tunnelName + " is not running, so nothing leaves this network until it"
                    + " runs again");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(tunnel))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            restarts.clear();
            assertThat(admin.call("network_set", Map.of("code", networkCode, "way_out", "none")).error())
                .as("step 4c: the way out set back to none").isFalse();
            assertThat(restarts).as("step 4c: made again once that commits")
                .containsExactly(InstanceResize.Apply.RESTART + " " + tunnel);
            assertThat(driver.createdInRole(tunnelSpec)).as("step 4c: THE ASSERTION, its container holds what it no"
                + " longer is, so its start makes it again").isFalse();
            driver.create(tunnelSpec);
            Map<?, ?> tunnelIn = (Map<?, ?>) Objects.requireNonNull(daemon.createBodyOf(tunnelSpec.handle()))
                .get("HostConfig");
            assertThat(Arrays.asList(tunnelIn.get("CapAdd"), tunnelIn.get("Devices"), tunnelIn.containsKey("Sysctls")))
                .as("step 4c: THE ASSERTION, made again without any of it, its own device kept")
                .isEqualTo(List.of(DockerContainerKind.HARDENING.capabilities(),
                    List.of(ContainerHardening.deviceEntry("/dev/dri/renderD128")), false));
            assertThat(driver.createdInRole(tunnelSpec)).as("step 4c: made as what it is now").isTrue();
            daemon.lacksDevice("/dev/dri/renderD128");
            Throwable lacking = catchThrowable(() -> driver.create(tunnelSpec));
            assertThat(List.of(DeployFailure.of(lacking), operator.text(DeployFailure.reasonOf(lacking))))
                .as("step 4c: a device file its server lacks is said in words, never as unknown")
                .isEqualTo(List.of(DeployFailure.DEVICE_MISSING, "a device file it is given is not on its server, as"
                    + " the server's log names it. Check the app's devices; the way out of a network is given the"
                    + " server's tunnel device too"));
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(tunnel))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_CREATED).updateAll();
            assertThat(admin.call("network_set", Map.of("code", networkCode, "way_out", "app", "gateway_app",
                gateCode)).error()).as("step 4c: the gate is the way out again").isFalse();
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "tunnel", "remove",
                true)).error()).as("step 4c: the app leaves").isFalse();

            times.step("4d");
            // 4d. An app whose connection is the network (Deluge behind a VPN client) is reached by an address on its
            //     address there and its app port, its container port, which nothing publishes. Without one, its
            //     address's read and test say why it reaches nothing; with one set through the app's own tool, the
            //     proxy's upstream is that address and port, its create carries its name there for the network's
            //     Docker apps and no port binding, and the read and test say where it reaches. An app of the
            //     server's ordinary network (Radarr) joins beside its own way out and keeps its published port.
            int deluge = workload(cleanUp, "deluge-" + tag, "hohenheim:docker_container", HostModel.localHostId(),
                Map.of("image", "alpine", "tag", "3.22"));
            cleanUp.push(() -> OwnNetworks.deleteForInstance(deluge));
            String delugeCode = McpCalls.code(InstanceModel.MODEL_ID, deluge, operator);
            String delugeName = OwnNetworks.shownNameOf(Objects.requireNonNull(Models.get(InstanceModel.class)
                .findById(deluge)));
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "deluge", "app",
                delugeCode, "takes_way_out", true)).error()).as("step 4d: it takes the network's way out").isFalse();
            McpHttpSession.Answer delugeSite = admin.call("address_app_set", Map.of("name", PREFIX + "deluge-" + tag,
                "app", delugeCode));
            assertThat(delugeSite.error()).as("step 4d: its address " + delugeSite.text()).isFalse();
            int delugeSiteId = Objects.requireNonNull(Models.get(SiteModel.class).find()
                .where(SiteModel.INSTANCE_ID.eq(deluge)).first(), "step 4d: the address").get(SiteModel.ID);
            cleanUp.push(() -> HardDeletes.byId(Models.get(SiteModel.class), delugeSiteId));
            String delugeSiteCode = McpCalls.code(SiteModel.MODEL_ID, delugeSiteId, operator);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(deluge))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            String noPort = delugeName + " has no app port. Its connection is network " + name + ", where it is"
                + " reached only on the port its web interface answers on: set its container port (container_port)";
            assertThat(ApplicationUpstreams.resolve(deluge).upstream()).as("step 4d: no app port, no upstream")
                .isNull();
            assertThat(admin.call("read", Map.of("codes", List.of(delugeSiteCode))).text())
                .as("step 4d: THE ASSERTION, its address's read says why it reaches nothing")
                .contains("reaches: nothing: " + noPort);
            assertThat(admin.call("test", Map.of("code", delugeSiteCode)).text())
                .as("step 4d: THE ASSERTION, and so does its test").contains("The proxy has nothing to reach. Why: "
                    + noPort + ".");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(deluge))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_CREATED).updateAll();
            McpHttpSession.Answer ported8112 = admin.call("app_docker_container_set", Map.of("code", delugeCode,
                "container_port", 8112));
            assertThat(ported8112.error()).as("step 4d: its app port set " + ported8112.text()).isFalse();
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(deluge))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            NetworkCard delugeCard = Objects.requireNonNull(OwnNetworks.connectionOf(deluge), "step 4d: its"
                + " connection").card();
            URI delugeUpstream = URI.create("http://" + delugeCard.address() + ":8112/");
            assertThat(List.of(ApplicationUpstreams.resolve(deluge).upstream(), Objects.requireNonNull(
                    new InstanceUpstreamHandler(delugeSiteId, deluge).current())))
                .as("step 4d: THE ASSERTION, the proxy's upstream is its address on the network and its app port")
                .isEqualTo(List.of(delugeUpstream, delugeUpstream));
            InstanceSpec delugeSpec = new DockerContainerKind().specFor(deluge, InstanceModel.settingsOf(
                Objects.requireNonNull(Models.get(InstanceModel.class).findById(deluge))))
                .withNetworkCards(OwnNetworks.cardsFor(deluge));
            assertThat(delugeSpec.publications()).as("step 4d: nothing of it is published").isEmpty();
            driver.create(delugeSpec);
            Map<?, ?> delugeBody = Objects.requireNonNull(daemon.createBodyOf(delugeSpec.handle()));
            Map<?, ?> delugeEndpoint = (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) delugeBody.get("NetworkingConfig"))
                .get("EndpointsConfig")).get(delugeCard.dockerNetwork());
            assertThat(Arrays.asList(delugeEndpoint.get("Aliases"), ((Map<?, ?>) delugeBody.get("HostConfig"))
                    .get("PortBindings")))
                .as("step 4d: THE ASSERTION, made under its name on the network and binding no port")
                .isEqualTo(Arrays.asList(List.of("deluge." + delugeCard.domain()), null));
            assertThat(admin.call("read", Map.of("codes", List.of(delugeSiteCode))).text())
                .as("step 4d: THE ASSERTION, its address's read says where it reaches")
                .contains("reaches: " + delugeCard.address() + ":8112, its address on network " + name);
            assertThat(admin.call("test", Map.of("code", delugeSiteCode)).text())
                .as("step 4d: its test dials it from here, where nothing answers on that network")
                .contains("The proxy did not reach " + delugeName + " at " + delugeUpstream + ": nothing accepted a"
                    + " connection there within 2 seconds.");
            int radarr = workload(cleanUp, "radarr-" + tag, "hohenheim:docker_container", HostModel.localHostId(),
                Map.of("image", "alpine", "tag", "3.22", "container_port", 7878));
            cleanUp.push(() -> OwnNetworks.deleteForInstance(radarr));
            String radarrCode = McpCalls.code(InstanceModel.MODEL_ID, radarr, operator);
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "radarr", "app",
                radarrCode)).error()).as("step 4d: Radarr joins beside its own way out").isFalse();
            InstanceSpec radarrSpec = new DockerContainerKind().specFor(radarr, InstanceModel.settingsOf(
                Objects.requireNonNull(Models.get(InstanceModel.class).findById(radarr))))
                .withNetworkCards(OwnNetworks.cardsFor(radarr));
            assertThat(List.of(radarrSpec.publications().stream().map(PortPublication::containerPort).toList(),
                    NetworkCard.mainOf(radarrSpec.networkCards()) == null, radarrSpec.networkCards().size(),
                    ApplicationUpstreams.onItsNetwork(radarr) == null))
                .as("step 4d: THE ASSERTION, it keeps its published port and its own way out, its card beside it")
                .isEqualTo(List.of(List.of(7878), true, 1, true));
            // Its card on the network has the same name at every start, whatever order the daemon numbers the cards
            // in: its connect names it as an Incus guest's managed card is named, and its read and the network's say
            // it, so a variable inside it (a VPN client's FWD_IFACE) is set once.
            String cardInside = NetworkCard.guestNameOf(networkId);
            InstanceSpec radarrAlone = new DockerContainerKind().specFor(radarr, Map.of("image", "alpine", "tag",
                "3.22")).withNetworkCards(OwnNetworks.cardsFor(radarr));
            driver.create(radarrAlone);
            Map<String, Object> radarrEndpoint = Objects.requireNonNull(daemon.connectedEndpointOf(
                state.dockerNetwork(), radarrAlone.handle()), "step 4d: its connect");
            assertThat(radarrEndpoint.get("DriverOpts")).as("step 4d: THE ASSERTION, its card named at its connect")
                .isEqualTo(Map.of(DockerClient.ENDPOINT_IFNAME, cardInside));
            String cardNamed = "Its card on " + name + " is named " + cardInside + " inside it, at every start.";
            assertThat(admin.call("read", Map.of("codes", List.of(radarrCode))).text())
                .as("step 4d: THE ASSERTION, its read names the card").contains("card: " + cardNamed);
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text())
                .as("step 4d: and so does the network's").contains("(keeps its own way out) " + cardNamed);
            for (String leaving : List.of("deluge", "radarr")) {
                assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", leaving, "remove",
                    true)).error()).as("step 4d: " + leaving + " leaves").isFalse();
            }
            HardDeletes.byId(Models.get(SiteModel.class), delugeSiteId);

            times.step("4e");
            // 4e. The network's other names leave by its way out. Through the gate (an app answering no names), the
            //     forwarder asks the default resolvers from the bridge's own address, which the way out's route table
            //     sends through the gate, and Incus's own filter chains stay off (they zero the checksum of what the
            //     server sends onto the bridge); the read says where and that nothing is answered while the gate is
            //     stopped. Resolvers that would ask themselves or are no IPv4 address are refused in words; an address
            //     on the network (an image that brings a resolver) is asked as any other. Through the server the
            //     forwarder asks where the server does, with none nowhere.
            String gw = state.gateway();
            String gateShown = OwnNetworks.shownNameOf(Objects.requireNonNull(Models.get(InstanceModel.class)
                .findById(gate)));
            assertThat(machine.last().dnsmasqLines()).as("step 4e: THE ASSERTION, the default asked through the gate")
                .endsWith("no-resolv", "server=1.1.1.1@" + gw, "server=9.9.9.9@" + gw);
            assertThat(machine.last().incusConfig()).as("step 4e: Incus's own filter chains off")
                .containsEntry("ipv4.firewall", "false");
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text())
                .as("step 4e: THE ASSERTION, the read says where other names are asked")
                .contains("other names: Any other name is asked at 1.1.1.1, 9.9.9.9, through " + gateShown + ", its"
                    + " way out, never by " + incusName + "'s own route: while " + gateShown + " is stopped, no"
                    + " other name is answered.");
            assertRefused(admin.call("network_set", Map.of("code", networkCode, "resolvers", "1.1.1.1, ::1")),
                "step 4e: an IPv6 loopback", "::1 cannot be asked through the way out");
            assertRefused(admin.call("network_set", Map.of("code", networkCode, "resolvers", gw)),
                "step 4e: the network's own address", gw + " cannot be asked through the way out");
            assertRefused(admin.call("network_set", Map.of("code", networkCode, "resolvers", "resolver.example")),
                "step 4e: no address", "resolver.example is no address");
            assertThat(admin.call("network_set", Map.of("code", networkCode, "resolvers", gateAddress + " 9.9.9.9"))
                .error()).as("step 4e: the gate's own and another").isFalse();
            assertThat((Object) Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId))
                .get(NetworkModel.RESOLVERS)).as("step 4e: stored as a list").isEqualTo(gateAddress + ", 9.9.9.9");
            assertThat(machine.last().dnsmasqLines()).as("step 4e: THE ASSERTION, asked in that order")
                .endsWith("no-resolv", "server=" + gateAddress + "@" + gw, "server=9.9.9.9@" + gw);
            assertThat(admin.call("network_set", Map.of("code", networkCode, "way_out", "server")).error())
                .as("step 4e: through the server").isFalse();
            assertThat(machine.last().dnsmasqLines()).as("step 4e: THE ASSERTION, asked where the server asks")
                .noneMatch(line -> line.equals("no-resolv") || line.startsWith("server=" + gateAddress)
                    || line.startsWith("server=9.9.9.9"));
            assertThat(admin.call("network_set", Map.of("code", networkCode, "way_out", "none")).error())
                .as("step 4e: no way out").isFalse();
            assertThat(machine.last().dnsmasqLines()).as("step 4e: THE ASSERTION, asked nowhere")
                .endsWith("no-resolv").noneMatch(line -> line.startsWith("server=" + gateAddress));
            assertThat(admin.call("network_set", Map.of("code", networkCode, "way_out", "app", "gateway_app",
                gateCode, "resolvers", "")).error()).as("step 4e: through the gate again, the default").isFalse();
            assertThat(machine.last().dnsmasqLines()).as("step 4e: the default again")
                .endsWith("no-resolv", "server=1.1.1.1@" + gw, "server=9.9.9.9@" + gw);

            times.step("4f");
            // 4f. Whether anything leaves through the gate is established on the isolation sweep's cadence by asking
            //     the network's resolvers the way its members' names leave, which the machine plays: (1) it answers,
            //     nothing said; (2) it stops answering while the gate runs: one silent probe is not enough, the second
            //     holds that nothing leaves, the network's, the gate's and the web app's reads say since when, and
            //     the gate is restarted once, by the restart a person's Restart runs; an answer clears it; (3) it
            //     stays silent: one restart only within the hour, the owner told once, and told again when it
            //     answers; (4) a probe that cannot be made, or a gate that does not run, is unknown: nothing stored,
            //     restarted or said; (5) its network's switch off, told and never restarted.
            String gateStatus = Objects.requireNonNull(Models.get(InstanceModel.class).findById(gate))
                .get(InstanceModel.STATUS);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(gate))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            List<Integer> wayOutRestarts = new ArrayList<>();
            String passesNothing = "way out app: nothing has left through " + gateShown + " since ";
            machine.probe = WayOutWatch.Probe.ANSWERED;
            assertThat(watchOf(name, wayOutRestarts)).as("step 4f1: THE ASSERTION, it answers")
                .isEqualTo(new WayOutWatch.Watched(name, WayOutWatch.Probe.ANSWERED, false, false, false, false));
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text()).as("step 4f1: nothing said")
                .doesNotContain("nothing has left");
            machine.probe = WayOutWatch.Probe.SILENT;
            Instant firstSilent = Now.instant();
            assertThat(watchOf(name, wayOutRestarts)).as("step 4f2: one silent probe holds nothing yet")
                .isEqualTo(new WayOutWatch.Watched(name, WayOutWatch.Probe.SILENT, false, false, false, false));
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text()).as("step 4f2: nor says it")
                .doesNotContain("nothing has left");
            assertThat(watchOf(name, wayOutRestarts)).as("step 4f2: THE ASSERTION, the second holds it, restarted")
                .isEqualTo(new WayOutWatch.Watched(name, WayOutWatch.Probe.SILENT, true, true, false, false));
            assertThat(Collections.frequency(wayOutRestarts, gate)).as("step 4f2: the gate restarted once").isOne();
            Row shut = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
            Instant shutSince = Objects.requireNonNull(WayOutWatch.passesNothingSince(shut), "step 4f2: since");
            assertThat(shutSince).as("step 4f2: since the first silent probe")
                .isAfterOrEqualTo(firstSilent.minusSeconds(1))
                .isBefore(Objects.requireNonNull(shut.get(NetworkModel.WAY_OUT_RESTARTED_AT)).plusSeconds(1));
            String shutRead = admin.call("read", Map.of("codes", List.of(networkCode))).text();
            assertThat(shutRead).as("step 4f2: THE ASSERTION, the network's read says since when\n" + shutRead)
                .contains("way out app: " + operator.text(WayOutWatch.networkWords(shut, gateShown, shutSince)))
                .containsPattern(Pattern.quote(passesNothing) + DAY_TIME + "; Hohenheim restarted it at " + DAY_TIME);
            assertThat(admin.call("read", Map.of("codes", List.of(gateCode))).text())
                .as("step 4f2: THE ASSERTION, the gate's read says it")
                .contains("way out: nothing has left network " + name + " through this app since ");
            assertThat(admin.call("read", Map.of("codes", List.of(webCode))).text())
                .as("step 4f2: THE ASSERTION, a member's read says its network lets nothing out")
                .contains("way out: network " + name + " has let nothing out since ");
            machine.probe = WayOutWatch.Probe.ANSWERED;
            assertThat(watchOf(name, wayOutRestarts)).as("step 4f2: an answer after the restart")
                .isEqualTo(new WayOutWatch.Watched(name, WayOutWatch.Probe.ANSWERED, false, false, false, false));
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode, gateCode, webCode))).text())
                .as("step 4f2: THE ASSERTION, and every line is gone").doesNotContain("nothing has left")
                .doesNotContain("has let nothing out");

            // An hour and more since that restart: the next outage may restart the gate once again.
            Models.get(NetworkModel.class).find().where(NetworkModel.ID.eq(networkId))
                .assign(NetworkModel.WAY_OUT_RESTARTED_AT, Now.instant().minus(Duration.ofHours(2))).updateAll();
            wayOutRestarts.clear();
            machine.probe = WayOutWatch.Probe.SILENT;
            List<WayOutWatch.Watched> dead = new ArrayList<>();
            for (int sweep = 0; sweep < 4; sweep++) {
                dead.add(watchOf(name, wayOutRestarts));
            }
            assertThat(dead.stream().map(watch -> List.of(watch.passesNothing(), watch.restarted(), watch.told())))
                .as("step 4f3: THE ASSERTION, restarted once, then told once, then neither")
                .containsExactly(List.of(false, false, false), List.of(true, true, false), List.of(true, false, true),
                    List.of(true, false, false));
            assertThat(Collections.frequency(wayOutRestarts, gate)).as("step 4f3: one restart within the hour")
                .isOne();
            String about = Alerts.about(NetworkModel.MODEL_ID, networkId);
            assertThat(Models.get(NotificationInboxModel.class).find().noCache().where(NotificationInboxModel
                .REPEAT_KEY.eq(NotificationEvents.WAY_OUT_SILENT.token() + ":" + about)).first())
                .as("step 4f3: THE ASSERTION, the owner's inbox holds it").isNotNull();
            machine.probe = WayOutWatch.Probe.ANSWERED;
            assertThat(watchOf(name, wayOutRestarts)).as("step 4f3: THE ASSERTION, told it answers again")
                .isEqualTo(new WayOutWatch.Watched(name, WayOutWatch.Probe.ANSWERED, false, false, false, true));

            machine.probe = WayOutWatch.Probe.UNKNOWN;
            for (int sweep = 0; sweep < 3; sweep++) {
                assertThat(watchOf(name, wayOutRestarts)).as("step 4f4: THE ASSERTION, unknown claims nothing")
                    .isEqualTo(new WayOutWatch.Watched(name, WayOutWatch.Probe.UNKNOWN, false, false, false, false));
            }
            machine.probe = WayOutWatch.Probe.SILENT;
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(gate))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED).updateAll();
            int probedBefore = machine.probed.size();
            for (int sweep = 0; sweep < 3; sweep++) {
                assertThat(watchOf(name, wayOutRestarts)).as("step 4f4: a stopped gate is not probed")
                    .isEqualTo(new WayOutWatch.Watched(name, WayOutWatch.Probe.UNKNOWN, false, false, false, false));
            }
            assertThat(machine.probed.size()).as("step 4f4: nothing asked of it").isEqualTo(probedBefore);
            Row unknown = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
            assertThat(Arrays.asList(unknown.get(NetworkModel.WAY_OUT_UNANSWERED),
                    unknown.get(NetworkModel.WAY_OUT_UNANSWERED_SINCE)))
                .as("step 4f4: nothing stored").containsOnlyNulls();
            assertThat(Collections.frequency(wayOutRestarts, gate)).as("step 4f4: nothing restarted").isOne();
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text())
                .as("step 4f4: no line claims an outage").doesNotContain("nothing has left");

            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(gate))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            assertThat(admin.call("network_set", Map.of("code", networkCode, "way_out_restarts", false)).error())
                .as("step 4f5: its switch off by the network's own tool").isFalse();
            wayOutRestarts.clear();
            watchOf(name, wayOutRestarts);
            assertThat(watchOf(name, wayOutRestarts)).as("step 4f5: THE ASSERTION, told, never restarted")
                .isEqualTo(new WayOutWatch.Watched(name, WayOutWatch.Probe.SILENT, true, false, true, false));
            assertThat(wayOutRestarts).as("step 4f5: no restart").doesNotContain(gate);
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text())
                .as("step 4f5: THE ASSERTION, the line, with no restart in it").contains(passesNothing)
                .doesNotContain("Hohenheim restarted it at");
            machine.probe = WayOutWatch.Probe.ANSWERED;
            assertThat(watchOf(name, wayOutRestarts).back()).as("step 4f5: back").isTrue();
            assertThat(admin.call("network_set", Map.of("code", networkCode, "way_out_restarts", true)).error())
                .as("step 4f5: switched on again").isFalse();
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(gate))
                .assign(InstanceModel.STATUS, gateStatus).updateAll();

            times.step("5");
            // 5. A read of the network says its server by code and name and its apps by name and address; a list names
            //    them by their network.
            String read = admin.call("read", Map.of("codes", List.of(networkCode))).text();
            assertThat(read).as("step 5: the read\n" + read).contains("names under")
                .contains("server: " + incusCode + " " + incusName).doesNotContain("server: " + incus + "\n")
                .contains("gateway instance: " + gateCode).doesNotContain("gateway instance: " + gate + "\n")
                .contains("web." + name + "." + OwnNetworks.ending() + " at " + webAddress)
                .contains("gate." + name + "." + OwnNetworks.ending() + " at " + gateAddress
                    + " (keeps its own way out)");
            assertThat(admin.call("list", Map.of("kind", "network_app", "of", networkCode)).text())
                .as("step 5: the list").contains("web").contains("gate").contains(gateAddress);

            times.step("6");
            // 6. The web app's Network tab says the network in both lists, through the one seam, with its drawn Leave,
            //    every app on the network reaching it on every port at its name, and how it leaves; the server's
            //    overview lists the network with its apps, way out through the gate as a link, VPN and addresses, and
            //    no Networks tab; the network's own page, one page under "Network on <server>", lists its apps by
            //    their whole names, each with its drawn Remove.
            HttpResponse<String> tab = httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, web,
                HohenheimSlugs.Tab.NETWORK).toUrl(), sessionToken);
            String gateName = InstanceModel.nameOf(Objects.requireNonNull(Models.get(InstanceModel.class)
                .findById(gate)));
            assertThat(tab.body()).as("step 6: Connected to")
                .contains("data-hh-app-connected-line=\"network:" + networkId + "\"")
                .contains("web." + name + "." + OwnNetworks.ending())
                .contains("data-action-id=\"hohenheim:delete_network_app\"").contains(">Leave<");
            assertThat(tab.body()).as("step 6: Who may reach it")
                .contains("data-hh-app-reaching-line=\"network:" + networkId + "\"")
                .contains("Every app on " + name).contains("Every port")
                .contains("It leaves through network " + name);
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, incus, RecordOverview.SLUG)
                .toUrl());
            waitForHydration();
            String row = "[data-hh-server-network='" + networkId + "']";
            assertThat(page.locator("[data-hh-server-networks] pl-card-title").textContent())
                .as("step 6: the overview's Networks").contains("Networks");
            assertThat(page.locator(row).textContent()).as("step 6: the network's row")
                .contains(name).contains("Through the app " + gateName)
                .contains(state.gateway() + " to " + state.gateway().replaceAll("\\.1$", ".254"));
            assertThat(page.locator(row + " pl-table-cell").nth(1).textContent().trim())
                .as("step 6: its two apps").isEqualTo("2");
            assertThat(page.locator(row + " [data-hh-server-network-way-out] a").getAttribute("href"))
                .as("step 6: the gate is a link to its page").contains("/" + gate);
            assertContainsText("[data-hh-network-make]", "Make a network", "step 6: Make a network beside it");
            assertContainsText("[data-hh-server-networks-after]", "An app that is on none of them is hidden behind "
                + incusName + " or on the local network. Its own page says which.", "step 6: the line under it");
            assertThat(page.locator("pl-nav-tab:has-text('Networks'), [role='tab']:has-text('Networks')").count())
                .as("step 6: no Networks tab").isZero();
            Object vpnHeadLines = page.locator("[data-hh-server-networks-vpn-head]").evaluate("head => {"
                + " const words = document.createRange(); words.selectNodeContents(head);"
                + " return new Set([...words.getClientRects()].map(rect => Math.round(rect.top))).size; }");
            assertThat(((Number) vpnHeadLines).intValue()).as("step 6: Over the VPN heads its column on one line")
                .isEqualTo(1);
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("1-server.png")).setFullPage(true));
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.NETWORKS, networkId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertContainsText("[data-cms-record-lead]", "Network on " + incusName, "step 6: the page's lead");
            assertThat(page.locator("[data-hh-network-page]").textContent()).as("step 6: the network's page")
                .contains("They reach each other on every port.")
                .contains("web." + name + "." + OwnNetworks.ending()).contains(gateAddress).contains("Remove")
                .contains("In and out").contains("Reachable over the VPN");
            assertThat(page.locator("[data-hh-network-add]").count()).as("step 6: its Add an app").isEqualTo(1);
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("3-network-page.png"))
                .setFullPage(true));

            times.step("6b");
            // 6b. A member is bound to the network's machine: moving it to another server is refused in words
            //     naming the network, as an app link is.
            Microcopy bound = InstanceMigrations.machineBoundRefusal(Objects.requireNonNull(
                Models.get(InstanceModel.class).findById(web)));
            assertThat(bound).as("step 6b: the move is refused").isNotNull();
            assertThat(bound.key()).as("step 6b: by the network's own words").isEqualTo("migrate_network_member");

            times.step("7");
            // 7. The page's Add an app is one dialog titled by the network: the app with what it may be, the two ways
            //    out as cards (the network's, its own), and once an app is picked the sentence of what it becomes at
            //    the next free address; it adds the third app keeping its own way out. A removed app takes its place
            //    on the network and its name along.
            click("[data-hh-network-add] pl-button");
            page.waitForSelector(DIALOG + " pl-select[name='app']");
            assertContainsText(DIALOG + " pl-alert-dialog-title", "Add an app", "step 7: the dialog");
            assertContainsText(DIALOG + " pl-alert-dialog-description", name, "step 7: names the network");
            assertThat(page.locator(DIALOG).textContent()).as("step 7: the app and the two ways out")
                .contains("Any app of " + incusName + ", whatever it is made from.")
                .contains(name + "'s").contains("Through the app " + gateName)
                .contains("Its own, as now").contains("Through " + incusName + ": the internet, and nothing else.");
            assertContainsText(OK, "Add the app", "step 7: the button adds it");
            chooseOptionOf(DIALOG + " pl-select[name='app']", String.valueOf(spare));
            String spareApp = InstanceModel.nameOf(Objects.requireNonNull(Models.get(InstanceModel.class)
                .findById(spare)));
            String spareAddress = state.gateway().replaceAll("\\.1$", ".12");
            page.waitForCondition(() -> page.locator(DIALOG + " [data-cms-action-input-summary]").textContent()
                .contains(spareAddress));
            assertThat(page.locator(DIALOG + " [data-cms-action-input-summary]").textContent().trim())
                .as("step 7: what it becomes").isEqualTo(spareApp + " becomes " + OwnNetworks.labelOf(spareApp) + "."
                    + name + "." + OwnNetworks.ending() + " at " + spareAddress + " at once.");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("3b-add-an-app.png")));
            waitForNavigationEnded(() -> click(OK));
            waitForHidden(DIALOG);
            page.waitForSelector("[data-hh-network-app-address]:has-text('" + spareAddress + "')");
            Row spareMember = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(networkId, spare),
                "step 7: the dialog's member");
            assertThat((Object) spareMember.get(NetworkMemberModel.TAKES_WAY_OUT)).as("step 7: keeps its own")
                .isEqualTo(false);
            String spareName = spareMember.get(NetworkMemberModel.LABEL) + "." + name;
            assertThat((Object) spareMember.get(NetworkMemberModel.ADDRESS)).as("step 7: at the address it said")
                .isEqualTo(spareAddress);
            assertThat(records(zone, name)).as("step 7: named after the app").containsKey(spareName);
            new InstanceService().destroy(spare);
            assertThat(Models.get(NetworkMemberModel.class).findOfApps(List.of(spare))).as("step 7: its place")
                .isEmpty();
            assertThat(records(zone, name)).as("step 7: its name").doesNotContainKey(spareName);

            times.step("7a");
            // 7a. A guest imported from Proxmox keeps the static address its first card sets inside it, which no
            //     join rewrites: the network that becomes its connection gives it that address, as the daemon holds
            //     the card to the member's address (measured on Daystrom 2026-12-07: a container setting another
            //     reached nothing). One the network cannot give is refused in words naming why, nothing written; one
            //     beside its own connection is an extra card Hohenheim sets up, at the next free address.
            int imported = app(cleanUp, "proxmox-" + tag);
            String importedCode = McpCalls.code(InstanceModel.MODEL_ID, imported, operator);
            String ownAddress = state.gateway().replaceAll("\\.1$", ".20");
            for (List<String> refused : List.of(
                    List.of("192.168.1.50/24", "192.168.1.1", "it lies outside the network's block"),
                    List.of(state.gateway().replaceAll("\\.1$", ".5") + "/24", state.gateway(),
                        "the members' addresses run from " + webAddress + " to "),
                    List.of(webAddress + "/24", state.gateway(), "another member of the network holds it"),
                    List.of(ownAddress + "/24", state.gateway().replaceAll("\\.1$", ".254"),
                        "it sends through gateway " + state.gateway().replaceAll("\\.1$", ".254")
                            + ", and the network's gateway is " + state.gateway()))) {
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(imported))
                    .assign(InstanceModel.IMPORTED_CONFIG, "arch: amd64\nnet0: name=eth0,bridge=vmbr0,gw="
                        + refused.get(1) + ",hwaddr=BC:24:11:00:00:01,ip=" + refused.get(0) + ",type=veth").updateAll();
                McpHttpSession.Answer answer = admin.call("network_app_set", Map.of("network", networkCode, "label",
                    "proxmox", "app", importedCode, "takes_way_out", true));
                assertRefused(answer, "step 7a (" + refused.get(2) + ")", "sets its own address " + refused.get(0)
                    + " inside its guest");
                assertThat(answer.text()).as("step 7a: naming why").contains(refused.get(2));
            }
            assertThat(Models.get(NetworkMemberModel.class).findPair(networkId, imported)).as("step 7a: nothing")
                .isNull();
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(imported))
                .assign(InstanceModel.IMPORTED_CONFIG, "arch: amd64\nnet0: name=eth0,bridge=vmbr0,gw=" + state.gateway()
                    + ",hwaddr=BC:24:11:00:00:01,ip=" + ownAddress + "/24,type=veth").updateAll();
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "proxmox", "app",
                importedCode)).error()).as("step 7a: beside its own connection").isFalse();
            assertThat((Object) Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(networkId,
                imported)).get(NetworkMemberModel.ADDRESS)).as("step 7a: an extra card at the next free address")
                .isEqualTo(spareAddress);
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "proxmox", "remove",
                true)).error()).as("step 7a: left again").isFalse();
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "proxmox", "app",
                importedCode, "takes_way_out", true)).error()).as("step 7a: its connection").isFalse();
            assertThat((Object) Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(networkId,
                imported)).get(NetworkMemberModel.ADDRESS)).as("step 7a: THE ASSERTION, at the address it keeps")
                .isEqualTo(ownAddress);
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "proxmox", "remove",
                true)).error()).as("step 7a: and gone again").isFalse();

            // 7a2. A guest Hohenheim cannot set a card up in (a virtual machine whose agent does not answer, or a
            //      system other than Linux) gets its card all the same, and the join's answer and the network's read
            //      say what its operator sets up inside it by hand, and how Hohenheim takes it over. Its row is no
            //      managed one: a name changing on the network sets the managed apps up again and never it, and only its
            //      operator's turning management on does, refused in words while the guest is not reached (W2b).
            machine.byHand = true;
            McpHttpSession.Answer unreached = admin.call("network_app_set", Map.of("network", networkCode, "label",
                "proxmox", "app", importedCode));
            machine.byHand = false;
            assertThat(unreached.error()).as("step 7a2: joined: " + unreached.text()).isFalse();
            String handWords = "Hohenheim cannot set this card up inside its guest (a virtual machine whose agent does"
                + " not answer, or a system other than Linux): set it up there by hand, at address " + spareAddress
                + "/24 without a gateway, asking name server " + state.gateway() + " for the names under "
                + state.domain() + ". Hohenheim leaves it to you from now on; once its agent answers, turning on \"Set"
                + " up inside the app by Hohenheim\" for it has Hohenheim set it up instead.";
            assertThat(unreached.text()).as("step 7a2: THE ASSERTION, the answer says what to set").contains(handWords);
            Row byHandRow = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(networkId, imported));
            assertThat((Object) byHandRow.get(NetworkMemberModel.CARD_BY_HAND)).as("step 7a2: kept on its row")
                .isEqualTo(true);
            assertThat((Object) byHandRow.get(NetworkMemberModel.MANAGES_CARD)).as("step 7a2: and no managed card")
                .isEqualTo(false);
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text()).as("step 7a2: and the read")
                .contains(handWords);
            // A settle's outcome reaches the rows through the one record a join's does: the gate's card waiting.
            Models.get(NetworkMemberModel.class).find().where(NetworkMemberModel.NETWORK_ID.eq(networkId))
                .assign(NetworkMemberModel.CARD_WAITS_SINCE, null).updateAll();
            machine.settled.clear();
            machine.settleOutcome = new GuestCardOutcome(null, List.of("hn" + Integer.toString(networkId, 36)));
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "proxmox", "new_name",
                "proxmox2")).error()).as("step 7a2: renamed").isFalse();
            machine.settleOutcome = GuestCardOutcome.NONE;
            assertThat(machine.settled).as("step 7a2: THE ASSERTION, the managed app set up again, never the by-hand"
                + " one").containsExactly(gate);
            assertThat(waitsSince(networkId, gate)).as("step 7a2: THE ASSERTION, the settle's waiting card on its row")
                .isNotNull();
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "proxmox2", "new_name",
                "proxmox")).error()).as("step 7a2: and back").isFalse();
            assertThat(waitsSince(networkId, gate)).as("step 7a2: a settle that brought it up clears it").isNull();
            machine.byHand = true;
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "proxmox",
                "manages_card", true)), "step 7a2: managed while out of reach",
                "Hohenheim could not set up the card of");
            machine.byHand = false;
            assertThat((Object) Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(networkId,
                imported)).get(NetworkMemberModel.CARD_BY_HAND)).as("step 7a2: still by hand").isEqualTo(true);
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "proxmox",
                "manages_card", true)).error()).as("step 7a2: managed once reached").isFalse();
            Row takenOver = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(networkId, imported));
            assertThat(List.of((Object) takenOver.get(NetworkMemberModel.MANAGES_CARD),
                takenOver.get(NetworkMemberModel.CARD_BY_HAND))).as("step 7a2: THE ASSERTION, Hohenheim's now")
                .containsExactly(true, false);
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text()).as("step 7a2: said no more")
                .doesNotContain("set it up there by hand");
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "proxmox", "remove",
                true)).error()).as("step 7a2: gone").isFalse();

            times.step("7b");
            // 7b. The VPN's way in (board FO154 screens 2, 3 and 6), against a NetBird in this process. Connected with
            //     both switches off, as every stored connection is: network_set keeps the tick, nothing is asked of
            //     the VPN, and the page and the read say why.
            int healthyId;
            try (FakeNetbird vpn = FakeNetbird.start()) {
                WayIns wayIns = new WayIns();
                VpnWayIns.overrideWorkloadsForTest(wayIns);
                cleanUp.push(() -> VpnWayIns.overrideWorkloadsForTest(null));
                cleanUp.push(OwnNetworksJourneyTest::forgetConnection);
                forgetConnection();
                assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "token",
                    FakeNetbird.TOKEN)).error()).as("step 7b: connected").isFalse();
                String networkPage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.NETWORKS, networkId,
                    HohenheimSlugs.Tab.SUMMARY).toUrl();
                int asked = vpn.requests().size();
                assertThat(admin.call("network_set", Map.of("code", networkCode, "reachable_over_vpn", true)).error())
                    .as("step 7b: ticked by tool").isFalse();
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7b: the round settled").isTrue();
                KeepVpnWayIns upkeep = new KeepVpnWayIns();
                upkeep.executor(new DefaultTaskContext(upkeep));
                assertThat(vpn.requests().subList(asked, vpn.requests().size())).as("step 7b: nothing asked").isEmpty();
                assertThat((Object) Models.get(NetworkModel.class).findById(networkId).get(NetworkModel.VPN))
                    .as("step 7b: the tick is kept").isEqualTo(true);
                navigateToApp(networkPage);
                waitForHydration();
                assertContainsText("[data-hh-network-vpn-note]", "Ticked, but nothing is written to the VPN: its"
                    + " connection does not open networks.", "step 7b: the page says why");
                assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text()).as("step 7b: and its read")
                    .contains("reachable_over_vpn").contains("over the VPN: Ticked, but nothing is written to the VPN:"
                        + " its connection does not open networks.");

                times.step("7c");
                // 7c. The connection opens networks: one round makes exactly a group, a setup key putting the way in
                //     there, a network leading to the block with the group as its masquerading router, and a
                //     nameserver group sending the network's names to its own address; Hohenheim keeps every id. The
                //     way in is an app the network owns, its key a secret variable never answered, its name in the
                //     inside zone and its card at the block's way-in address; the page draws it under the apps.
                asked = vpn.requests().size();
                McpHttpSession.Answer opened = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                    "open_networks", true));
                assertThat(opened.error()).as("step 7c: " + opened.text()).isFalse();
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7c: the round settled").isTrue();
                Map<String, String> ids = madeFor(networkId);
                assertThat(ids.values()).as("step 7c: every id kept " + ids)
                    .allMatch(id -> id != null && id.startsWith("cs1new"));
                String net = ids.get("vpn_network");
                assertThat(writes(vpn, asked)).as("step 7c: exactly what a tick makes").containsExactly(
                    "POST /groups", "POST /setup-keys", "POST /networks", "POST /networks/" + net + "/resources",
                    "POST /networks/" + net + "/routers", "POST /dns/nameservers");
                String named = "Hohenheim " + state.domain();
                assertThat(Json.stringify(vpn.last("POST", "/setup-keys").body())).as("step 7c: a reusable, ephemeral"
                    + " key in the group").isEqualTo(Json.stringify(FakeNetbird.object("name", named + " way in",
                        "type", "reusable", "expires_in", 0, "auto_groups", List.of(ids.get("vpn_group")),
                        "usage_limit", 0, "ephemeral", true)));
                assertThat(Json.stringify(vpn.last("POST", "/networks/" + net + "/resources").body()))
                    .as("step 7c: the block").isEqualTo(Json.stringify(FakeNetbird.object("name", name, "description",
                        "Kept by Hohenheim", "address", state.subnet(), "enabled", true, "groups", List.of())));
                assertThat(Json.stringify(vpn.last("POST", "/networks/" + net + "/routers").body()))
                    .as("step 7c: the way in's group routes").isEqualTo(Json.stringify(FakeNetbird.object(
                        "peer_groups", List.of(ids.get("vpn_group")), "metric", 9999, "masquerade", true,
                        "enabled", true)));
                assertThat(Json.stringify(vpn.last("POST", "/dns/nameservers").body())).as("step 7c: the names")
                    .contains("\"domains\":[\"" + state.domain() + "\"]")
                    .contains("\"groups\":[\"" + FakeNetbird.GROUP_ALL + "\"]")
                    .contains("\"ip\":\"" + state.gateway() + "\"");
                Integer wayIn = VpnWayIns.wayInOf(networkId);
                assertThat(wayIn).as("step 7c: the way in").isNotNull();
                assertThat(wayIns.deployed).as("step 7c: deployed once").containsExactly(wayIn);
                Row wayInRow = Objects.requireNonNull(Models.get(InstanceModel.class).findById(wayIn));
                assertThat((Object) wayInRow.get(InstanceModel.KIND)).as("step 7c: its kind")
                    .isEqualTo(VpnWayInKind.ID.toString());
                assertThat(Models.get(InstanceVariableModel.class).findByInstanceId(wayIn).stream()
                    .map(variable -> (Object) variable.get(InstanceVariableModel.KEY)).toList())
                    .as("step 7c: the key's lane")
                    .containsExactly(VpnWayInKind.SETUP_KEY_VARIABLE);
                String wayInAddress = state.gateway().replaceAll("\\.1$", ".2");
                assertThat(records(zone, name)).as("step 7c: its name").containsEntry("way-in." + name, wayInAddress);
                assertThat(OwnNetworks.cardsFor(wayIn)).as("step 7c: its card beside its own way out")
                    .singleElement().matches(card -> !card.takesWayOut() && !card.forwards())
                    .extracting(NetworkCard::address).isEqualTo(wayInAddress);
                //     Its nameserver group's id lost (an older copy of the database put back), a round makes no second
                //     group beside the one of its own name sending exactly its domain, and never adopts it by its
                //     name; with the id back, the round is in step and writes nothing.
                Models.get(NetworkModel.class).find().where(NetworkModel.ID.eq(networkId))
                    .assign(NetworkModel.VPN_NAMESERVER_GROUP, (Object) null).updateAll();
                asked = vpn.requests().size();
                assertThatThrownBy(() -> upkeep.executor(new DefaultTaskContext(upkeep)))
                    .isInstanceOfSatisfying(Violations.class, failure ->
                        assertThat(failure.all().getFirst().message().key()).isEqualTo("vpn_way_in_failed"));
                assertThat(writes(vpn, asked)).as("step 7c: the lost own group: nothing written").isEmpty();
                assertThat(madeFor(networkId).get("vpn_nameserver_group")).as("step 7c: and none adopted").isNull();
                Models.get(NetworkModel.class).find().where(NetworkModel.ID.eq(networkId))
                    .assign(NetworkModel.VPN_NAMESERVER_GROUP, ids.get("vpn_nameserver_group")).updateAll();
                asked = vpn.requests().size();
                upkeep.executor(new DefaultTaskContext(upkeep));
                assertThat(writes(vpn, asked)).as("step 7c: the id back, in step").isEmpty();

                times.step("7d");
                // 7d. Who reaches it is the operator's: an access policy from the group Office to the block makes the
                //     page say the group and its devices, the way in's own left out, and a round with everything in
                //     place writes nothing. The way in is a muted row under the apps, with no Remove.
                vpn.hold("/groups", FakeNetbird.object("id", "cs1grpoffice00000001", "name", "Office", "peers_count", 2,
                    "peers", List.of(FakeNetbird.object("id", FakeNetbird.PEER_ONE, "name", "lambik-laptop"),
                        FakeNetbird.object("id", FakeNetbird.PEER_TWO, "name", "kumulus-phone"))));
                vpn.hold("/policies", FakeNetbird.object("id", "cs1polway00000000001", "name", "Office to lab",
                    "enabled", true, "rules", List.of(FakeNetbird.object("id", "cs1polway00000000001", "name",
                        "Office to lab", "enabled", true, "action", "accept", "bidirectional", false, "protocol", "all",
                        "sources", List.of(FakeNetbird.object("id", "cs1grpoffice00000001", "name", "Office")),
                        "destinationResource", FakeNetbird.object("id", ids.get("vpn_resource"), "type", "subnet")))));
                asked = vpn.requests().size();
                VpnWayIns.keepAll();
                assertThat(writes(vpn, asked)).as("step 7d: nothing to make").isEmpty();
                navigateToApp(networkPage);
                waitForHydration();
                assertContainsText("[data-hh-network-vpn]", "the VPN, by its group Office: 2 devices.",
                    "step 7d: by its group and devices");
                assertContainsText("[data-hh-network-vpn-names]", "kumulus-phone.netbird.cloud and"
                    + " lambik-laptop.netbird.cloud", "step 7d: their names");
                assertThat(page.locator("[data-hh-network-vpn] a").getAttribute("href"))
                    .as("step 7d: the VPN is a link to its page").contains("/" + HohenheimSlugs.VPN);
                assertThat(page.locator("[data-hh-network-way-in]").textContent()).as("step 7d: the muted way in")
                    .contains("The VPN's way in").contains("way-in." + name + "." + OwnNetworks.ending())
                    .contains(wayInAddress).doesNotContain("Remove");
                page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("3c-network-page-vpn.png"))
                    .setFullPage(true));

                times.step("7e");
                // 7e. The VPN stops answering: the board's alert says since when, and the line only that it is
                //     reachable over it.
                answeredSince(Instant.parse("2026-12-05T02:12:00Z"));
                navigateToApp(networkPage);
                waitForHydration();
                assertContainsText("[data-hh-network-vpn-unanswered]", "The VPN has not answered since",
                    "step 7e: the alert");
                assertContainsText("[data-hh-network-vpn-unanswered]", name + " stays reachable over it as it was. Who"
                    + " reaches it is not known until the VPN answers. Hohenheim keeps asking.", "step 7e: its words");
                assertThat(page.locator("[data-hh-network-vpn]").textContent()).as("step 7e: only reachable")
                    .contains("Reachable over the VPN.").doesNotContain("Office");
                answeredSince(null);

                times.step("7f");
                // 7f. Unticked, exactly what was made is deleted by its id, the way in destroyed and its name gone; a
                //     round after asks nothing at all.
                asked = vpn.requests().size();
                assertThat(admin.call("network_set", Map.of("code", networkCode, "reachable_over_vpn", false)).error())
                    .as("step 7f: unticked by tool").isFalse();
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7f: the round settled").isTrue();
                assertThat(writes(vpn, asked)).as("step 7f: deleted by id").containsExactly(
                    "DELETE /dns/nameservers/" + ids.get("vpn_nameserver_group"), "DELETE /networks/" + net,
                    "DELETE /setup-keys/" + ids.get("vpn_setup_key"), "DELETE /groups/" + ids.get("vpn_group"));
                assertThat(madeFor(networkId).values()).as("step 7f: no id kept").containsOnlyNulls();
                assertThat(VpnWayIns.wayInOf(networkId)).as("step 7f: no way in").isNull();
                assertThat(wayIns.destroyed).as("step 7f: destroyed").containsExactly(wayIn);
                assertThat(records(zone, name)).as("step 7f: its name gone").doesNotContainKey("way-in." + name);
                asked = vpn.requests().size();
                VpnWayIns.keepAll();
                assertThat(vpn.requests().subList(asked, vpn.requests().size())).as("step 7f: nothing asked").isEmpty();

                times.step("7f.1");
                // 7f.1. What its apps reach over the VPN, the tick off. The form carries none of the choices and asks
                //       the VPN for them when the picker opens; saved, the app on it gets a route through the way in
                //       and a second one gets it with its join, no VPN network is made for it, and the page and the
                //       read name the office with its range. Once its app runs, the form says what a change costs.
                int near = app(cleanUp, "near-" + tag);
                int later = app(cleanUp, "later-" + tag);
                assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "near", "app",
                    McpCalls.code(InstanceModel.MODEL_ID, near, operator))).error()).as("step 7f.1: on it").isFalse();
                String form = CmsRoutes.detail(HohenheimSlugs.ADMIN, HohenheimSlugs.NETWORKS, networkId).toUrl();
                String offered = "div[role='option'][data-value='" + FakeNetbird.RESOURCE + "']";
                asked = vpn.requests().size();
                navigateToApp(form);
                waitForHydration();
                assertThat(page.content()).as("step 7f.1: no choice in the page").doesNotContain(FakeNetbird.RESOURCE)
                    .doesNotContain("makes that app anew");
                assertThat(vpn.requests()).as("step 7f.1: nothing asked to draw it").hasSize(asked);
                page.locator("pl-select[name='vpn_reaches'] .pl-select-field").click();
                page.waitForSelector(offered);
                assertContainsText(offered, "Office LAN (192.168.10.0/24)", "step 7f.1: by name and range");
                page.locator(offered).click();
                page.keyboard().press("Escape");
                asked = vpn.requests().size();
                page.locator("[data-cms-record-save]").first().click();
                page.waitForCondition(() -> FakeNetbird.RESOURCE.equals(Models.get(NetworkModel.class)
                    .findById(networkId).get(NetworkModel.VPN_REACHES)));
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7f.1: the round settled").isTrue();
                assertThat(writes(vpn, asked)).as("step 7f.1: its group, its key and one way out").containsExactly(
                    "POST /groups", "POST /setup-keys", "POST /policies");
                assertThat(routesOf(networkId, near)).as("step 7f.1: the app's route").isEqualTo("192.168.10.0/24");
                assertThat(machine.routesHeld(near)).as("step 7f.1: THE ASSERTION, handed to it with its card")
                    .isEqualTo(Map.of(networkId, List.of(new NetworkCard.Route("192.168.10.0/24", wayInAddress))));
                assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "later", "app",
                    McpCalls.code(InstanceModel.MODEL_ID, later, operator))).error()).as("step 7f.1: joined").isFalse();
                assertThat(machine.changed.getLast().now().routes()).as("step 7f.1: with its join")
                    .containsExactly(new NetworkCard.Route("192.168.10.0/24", wayInAddress));
                assertThat(routesOf(networkId, later)).as("step 7f.1: on its row").isEqualTo("192.168.10.0/24");
                navigateToApp(networkPage);
                waitForHydration();
                assertContainsText("[data-hh-network-reaches]", "Reaches over the VPN: Office LAN (192.168.10.0/24)",
                    "step 7f.1: said on its page");
                assertThat(page.locator("[data-hh-network-app-unrouted]").count())
                    .as("step 7f.1: nothing said where every app has its way").isZero();
                assertContainsText("[data-hh-network-unreached]", "is not connected to the VPN yet",
                    "step 7f.1: the VPN has not seen its app, so it is on its way");
                assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text()).as("step 7f.1: its read")
                    .contains("reaches over the VPN: Office LAN (192.168.10.0/24)");
                // The network's history keeps no values, so what is kept of the VPN by its id is never read there.
                assertThat(admin.call("history", Map.of("code", networkCode)).text()).as("step 7f.1: its history")
                    .contains("You changed " + name).doesNotContain(FakeNetbird.RESOURCE);
                navigateToApp(form);
                waitForHydration();
                assertContainsText("[data-path='vpn_reaches']", "makes that app anew: for a moment devices on the VPN"
                    + " lose their way in", "step 7f.1: said before the save");
                assertContainsText("[data-path='vpn_reaches'] pl-select", "Office LAN (192.168.10.0/24)",
                    "step 7f.1: the chosen one by its name");

                times.step("7f.2");
                // 7f.2. The VPN says another range and the apps refuse it: each one's row and the read say why it has
                //       no way there, until the next round gives it.
                Map<String, Object> officeLan = vpn.held("/networks/" + FakeNetbird.NETWORK + "/resources",
                    FakeNetbird.RESOURCE);
                officeLan.put("address", "192.168.20.0/24");
                machine.settleRefusal = "the guest is busy";
                VpnWayIns.keepAll();
                navigateToApp(networkPage);
                waitForHydration();
                assertThat(page.locator("[data-hh-network-app-unrouted]").allTextContents()).as("step 7f.2: on its row")
                    .contains("It has no way to 192.168.20.0/24 yet. Hohenheim tries again every minute. What went"
                        + " wrong: the guest is busy");
                assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text()).as("step 7f.2: its read")
                    .contains("It has no way to 192.168.20.0/24 yet.").contains("What went wrong: the guest is busy");
                machine.settleRefusal = null;
                officeLan.put("address", "192.168.10.0/24");
                VpnWayIns.keepAll();
                assertThat(VpnRoutes.troublesOf(networkId)).as("step 7f.2: given").isEmpty();

                times.step("7f.3");
                // 7f.3. The connection opens no networks any more: the routes go, the choice stays and the page says
                //       why nothing comes of it; opened again they are back. Taken off while the VPN refuses the
                //       token, both apps lose theirs at once and the access goes once it is accepted. A
                //       range the server is on is refused in words, as is what the VPN does not hold, which names
                //       what it does.
                assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "open_networks",
                    false)).error()).as("step 7f.3: closed").isFalse();
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7f.3: settled").isTrue();
                assertThat(routesOf(networkId, near)).as("step 7f.3: gone with it").isNull();
                navigateToApp(networkPage);
                waitForHydration();
                assertContainsText("[data-hh-network-vpn-note]", "Chosen, but nothing is written to the VPN",
                    "step 7f.3: why");
                assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "open_networks",
                    true)).error()).as("step 7f.3: opened").isFalse();
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7f.3: settled").isTrue();
                assertThat(routesOf(networkId, near)).as("step 7f.3: back").isEqualTo("192.168.10.0/24");
                Map<String, Object> nothing = new HashMap<>(Map.of("code", networkCode));
                nothing.put("vpn_reaches", null);
                vpn.accept("cs1-another-token");
                int written = machine.applied.size();
                assertThat(admin.call("network_set", nothing).error()).as("step 7f.3: taken off").isFalse();
                assertThat(List.copyOf(machine.applied.subList(written, machine.applied.size())))
                    .as("step 7f.3: THE ASSERTION, the save itself writes it without the range").isNotEmpty()
                    .allMatch(each -> each.reaches().isEmpty());
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7f.3: settled").isTrue();
                assertThat(routesOf(networkId, near)).as("step 7f.3: the first app's went").isNull();
                assertThat(routesOf(networkId, later)).as("step 7f.3: the second app's went").isNull();
                vpn.accept(FakeNetbird.TOKEN);
                assertThat(admin.call("vpn_connection_test", Map.of()).error()).as("step 7f.3: accepted").isFalse();
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7f.3: settled").isTrue();
                VpnWayIns.keepAll();
                assertThat(Models.get(NetworkModel.class).findById(networkId).get(NetworkModel.VPN_REACH_POLICIES))
                    .as("step 7f.3: its access went once the VPN took the token again").isNull();
                assertThat(VpnWayIns.wayInOf(networkId)).as("step 7f.3: and the app nothing asks for").isNull();
                NetworkSubnets.Used own = new NetworkSubnets.Used(IpRanges.Range.of("192.168.10.0", 24),
                    Microcopy.literal("the local network"));
                machine.used.add(own);
                assertRefused(admin.call("network_set", Map.of("code", networkCode, "vpn_reaches",
                    List.of("Office LAN"))), "step 7f.3: the server is on it", "192.168.10.0/24 overlaps the local"
                    + " network, which uses 192.168.10.0/24, so it cannot be reached over the VPN from here");
                machine.used.remove(own);
                assertRefused(admin.call("network_set", Map.of("code", networkCode, "vpn_reaches", List.of("Attic"))),
                    "step 7f.3: not held", "It holds Office LAN (192.168.10.0/24).");
                assertThat(admin.call("network_set", Map.of("code", networkCode, "vpn_reaches",
                    List.of("office lan"))).error()).as("step 7f.3: by its name").isFalse();
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7f.3: settled").isTrue();
                assertThat((String) Models.get(NetworkModel.class).findById(networkId).get(NetworkModel.VPN_REACHES))
                    .as("step 7f.3: kept by its id").isEqualTo(FakeNetbird.RESOURCE);
                assertThat(routesOf(networkId, later)).as("step 7f.3: given again").isEqualTo("192.168.10.0/24");
                assertThat(admin.call("network_set", nothing).error()).as("step 7f.3: taken off again").isFalse();
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7f.3: settled").isTrue();
                for (String label : List.of("near", "later")) {
                    assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", label, "remove",
                        true)).error()).as("step 7f.3: " + label + " off it").isFalse();
                }

                times.step("7g");
                // 7g. Ticked again it is made again; the connection's switch turned off deletes it all in its save and
                //     says so, and from then on a ticked network asks nothing.
                tick(networkId, true);
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7g: the round settled").isTrue();
                Map<String, String> again = madeFor(networkId);
                assertThat(again.values()).as("step 7g: made again").doesNotContainNull();
                // A failed way in must not prevent a second network from getting its own on the same tick.
                String healthy = "healthy-" + tag;
                assertThat(admin.call("network_set", Map.of("server", incusCode, "name", healthy)).error()).isFalse();
                NetworkModel networks = Models.get(NetworkModel.class);
                healthyId = networks.findFirst(NetworkModel.NAME, healthy).get(NetworkModel.ID);
                try {
                    networks.find().where(NetworkModel.ID.eq(networkId))
                        .assign(NetworkModel.VPN_NAMESERVER_GROUP, (Object) null).updateAll();
                    networks.find().where(NetworkModel.ID.eq(healthyId)).assign(NetworkModel.VPN, true).updateAll();
                    KeepVpnWayIns mixed = new KeepVpnWayIns();
                    mixed.executor(new DefaultTaskContext(mixed));
                    mixed.markCompleted(null);
                    assertThat(mixed.getStatus()).isEqualTo(TaskStatus.PARTIAL);
                    assertThat(MicrocopyText.say(mixed.partialReason())).contains(name).doesNotContain(healthy);
                    assertThat(wayIns.deployed).contains(VpnWayIns.wayInOf(healthyId));
                    String healthyGroup = madeFor(healthyId).get("vpn_nameserver_group");
                    networks.find().where(NetworkModel.ID.eq(healthyId))
                        .assign(NetworkModel.VPN_NAMESERVER_GROUP, (Object) null).updateAll();
                    try {
                        assertThatThrownBy(() -> upkeep.executor(new DefaultTaskContext(upkeep)))
                            .isInstanceOfSatisfying(Violations.class, failure ->
                                assertThat(MicrocopyText.say(failure.all().getFirst().message())).contains(name, healthy));
                    } finally {
                        networks.find().where(NetworkModel.ID.eq(healthyId))
                            .assign(NetworkModel.VPN_NAMESERVER_GROUP, healthyGroup).updateAll();
                    }
                } finally {
                    networks.find().where(NetworkModel.ID.eq(networkId))
                        .assign(NetworkModel.VPN_NAMESERVER_GROUP, again.get("vpn_nameserver_group")).updateAll();
                    tick(healthyId, false);
                    assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).isTrue();
                    HardDeletes.byId(networks, healthyId);
                }
                asked = vpn.requests().size();
                McpHttpSession.Answer closed = admin.call("vpn_connection_set", Map.of("address",
                    FakeNetbird.ADDRESS, "open_networks", false));
                assertThat(closed.text()).as("step 7g: " + closed.text())
                    .contains("What Hohenheim made in it for 1 network was deleted");
                assertThat(writes(vpn, asked)).as("step 7g: deleted by id").containsExactly(
                    "DELETE /dns/nameservers/" + again.get("vpn_nameserver_group"),
                    "DELETE /networks/" + again.get("vpn_network"), "DELETE /setup-keys/" + again.get("vpn_setup_key"),
                    "DELETE /groups/" + again.get("vpn_group"));
                assertThat(VpnWayIns.wayInOf(networkId)).as("step 7g: no way in").isNull();
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7g: the round settled").isTrue();
                asked = vpn.requests().size();
                VpnWayIns.keepAll();
                assertThat(vpn.requests().subList(asked, vpn.requests().size())).as("step 7g: nothing asked").isEmpty();
                tick(networkId, false);
                assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(20))).as("step 7g: settled").isTrue();
            }

            times.step("7h");
            // 7h. Screen 7: a Docker app hidden behind its server says so, and how it leaves. Allow something to
            //     reach it is one dialog naming the app: the four Who cards and the line that the server passes them
            //     on; a run of UDP ports for anyone says what it becomes and that the run keeps its numbers. Allowed,
            //     the run is a line of its ports at the same ports of the server, under a lead saying they pass
            //     unread.
            int door = workload(cleanUp, "door-" + tag, "hohenheim:docker_container", HostModel.localHostId(),
                Map.of("image", "alpine", "tag", "3.22"));
            String doorName = InstanceModel.nameOf(Objects.requireNonNull(Models.get(InstanceModel.class)
                .findById(door)));
            String localName = HostModel.nameOf(HostModel.localHostId());
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, door,
                HohenheimSlugs.Tab.NETWORK).toUrl());
            waitForHydration();
            assertContainsText("[data-hh-app-way-out]", "No network. It is hidden behind " + localName
                + ", and its way out is its own: through " + localName + " to the internet, and nothing else.",
                "step 7h: how it is reached and leaves");
            click("[data-hh-app-reach-allow] pl-button");
            page.waitForSelector(DIALOG + " pl-choice-group[name='who']");
            assertContainsText(DIALOG + " pl-alert-dialog-title", "Allow something to reach it", "step 7h: the dialog");
            assertContainsText(DIALOG + " pl-alert-dialog-description", doorName, "step 7h: names the app");
            assertThat(page.locator(DIALOG).textContent()).as("step 7h: the four cards and the line under them")
                .contains("Anyone").contains("Whoever reaches " + localName + ".")
                .contains("The local network").contains("Every computer on " + localName + "'s own network.")
                .contains("These addresses").contains("One address or a range.")
                .contains("An app").contains("One other app on " + localName + ".")
                .contains(doorName + " is not on the local network, so they connect to " + localName
                    + ", which passes them on.");
            page.click(DIALOG + " pl-choice-group[name='who'] pl-choice-card[data-value='anyone'] button");
            page.locator(DIALOG + " pl-input[name='port'] input").fill("61100-61109");
            chooseOptionOf(DIALOG + " pl-select[name='protocol']", "udp");
            String runSaid = "Anyone may reach " + doorName + " on ports 61100 to 61109 (UDP), at the same ports of "
                + localName + ".";
            page.waitForCondition(() -> page.locator(DIALOG + " [data-cms-action-input-summary]").textContent()
                .contains(runSaid));
            assertThat(page.locator(DIALOG + " [data-cms-action-input-summary]").textContent())
                .as("step 7h: the run keeps its numbers").contains("A run of ports keeps its numbers: these 10 ports"
                    + " of " + localName + " are set aside for this app.");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("7-allow-a-run.png")));
            waitForNavigationEnded(() -> click(OK));
            waitForHidden(DIALOG);
            String runLine = "[data-hh-app-reaching-line='port:port_61100_61109']";
            page.waitForSelector(runLine);
            assertThat(page.locator(runLine).textContent()).as("step 7h: the run's line").contains("Anyone")
                .contains("61100 to 61109, UDP").contains(localName + ":61100 to 61109").contains("Remove");
            assertContainsText("[data-hh-app-reach-unread]", "Hohenheim passes these on unread: the app answers them"
                + " itself.", "step 7h: the lead");
            assertContainsText("[data-hh-app-reaching-lines]", "Its ports", "step 7h: the column of a run");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("7-its-own-ports.png"))
                .setFullPage(true));

            times.step("7i");
            // 7i. Screen 4: the addresses card asks for them, and the port's line is published for them alone at a
            //     port the server picks; its Remove takes the port off again, the run untouched.
            click("[data-hh-app-reach-allow] pl-button");
            page.waitForSelector(DIALOG + " pl-choice-group[name='who']");
            page.click(DIALOG + " pl-choice-group[name='who'] pl-choice-card[data-value='addresses'] button");
            page.locator(DIALOG + " pl-input[name='addresses'] input").fill("203.0.113.9/24");
            // The dialog reads its sentence when a field is left, as a person moves on from it.
            page.locator(DIALOG + " pl-input[name='port'] input").fill("9000");
            page.locator(DIALOG + " pl-input[name='port'] input").press("Tab");
            String said = "The address 203.0.113.0/24 may reach " + doorName + " on port 9000, at a free port of "
                + localName + " that Hohenheim picks.";
            page.waitForCondition(() -> page.locator(DIALOG + " [data-cms-action-input-summary]").textContent()
                .contains("may reach"));
            assertThat(page.locator(DIALOG + " [data-cms-action-input-summary]").textContent())
                .as("step 7i: what it lets in").contains(said);
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-allow.png")));
            waitForNavigationEnded(() -> click(OK));
            waitForHidden(DIALOG);
            String addressLine = "[data-hh-app-reaching-line='port:port_9000']";
            page.waitForSelector(addressLine);
            Map<String, Object> published = InstanceModel.settingsOf(Objects.requireNonNull(
                Models.get(InstanceModel.class).findById(door)));
            String stored = String.valueOf(((Map<?, ?>) published.get(PublishedPort.FIELD)).get("port_9000"));
            assertThat(stored).as("step 7i: published for those addresses alone")
                .endsWith(":9000/tcp from 203.0.113.0/24");
            String picked = stored.substring(0, stored.indexOf(':'));
            assertThat(page.locator(addressLine).textContent()).as("step 7i: its line")
                .contains("The address 203.0.113.0/24").contains("9000").contains(localName + ":" + picked);
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-network-tab.png"))
                .setFullPage(true));
            click(addressLine + " pl-button");
            page.waitForSelector("pl-toast, .pl-toast");
            waitForHidden(addressLine);
            assertThat(((Map<?, ?>) InstanceModel.settingsOf(Objects.requireNonNull(Models.get(InstanceModel.class)
                    .findById(door))).get(PublishedPort.FIELD)).keySet().stream().map(String::valueOf).toList())
                .as("step 7i: removed, the run kept").containsExactly("port_61100_61109");

            times.step("7j");
            // 7j. Screen 4, a guest on the local network: connected to it, leaving by it, its list switched by one
            //     line; its Allow offers three cards (no app reaches it by a link) and lists the port at its own
            //     address; the switch turns only what is listed on.
            Map<String, Object> lanSettings = new LinkedHashMap<>(Map.of("image", "alpine/3.22"));
            lanSettings.put(GuestNetworkMode.SETTING, GuestNetworkMode.LOCAL_NETWORK.token());
            int guest = workload(cleanUp, "lan-" + tag, "hohenheim:system_container", incus, lanSettings);
            String guestName = InstanceModel.nameOf(Objects.requireNonNull(Models.get(InstanceModel.class)
                .findById(guest)));
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, guest,
                HohenheimSlugs.Tab.NETWORK).toUrl());
            waitForHydration();
            assertContainsText("[data-hh-app-connected-line='local_network']", "The local network",
                "step 7j: connected to it");
            assertContainsText("[data-hh-app-way-out]", "Its way out is the local network's.", "step 7j: leaves by it");
            assertContainsText("[data-hh-app-only-listed]", "Only what is listed here. Switched off, everything on the"
                + " local network reaches it on every port.", "step 7j: the switch's line");
            click("[data-hh-app-reach-allow] pl-button");
            page.waitForSelector(DIALOG + " pl-choice-group[name='who']");
            assertThat(page.locator(DIALOG + " pl-choice-group[name='who'] pl-choice-card").count())
                .as("step 7j: three cards").isEqualTo(3);
            page.locator(DIALOG + " pl-input[name='port'] input").fill("22");
            page.locator(DIALOG + " pl-input[name='port'] input").press("Tab");
            page.waitForCondition(() -> page.locator(DIALOG + " [data-cms-action-input-summary]").textContent()
                .contains("The local network may reach " + guestName + " on port 22, at its own address on the local"
                    + " network."));
            waitForNavigationEnded(() -> click(OK));
            waitForHidden(DIALOG);
            String listedLine = "[data-hh-app-reaching-line='listed:port_22']";
            page.waitForSelector(listedLine);
            assertThat(page.locator(listedLine).textContent()).as("step 7j: its line").contains("The local network")
                .contains("22").contains("Its own address").contains("Remove");
            click("[data-hh-app-only-listed] pl-switch");
            page.waitForSelector("pl-toast, .pl-toast");
            page.waitForSelector("[data-hh-app-only-listed][data-on]");
            assertThat(ListedPort.onlyListed(InstanceModel.settingsOf(Objects.requireNonNull(
                Models.get(InstanceModel.class).findById(guest))))).as("step 7j: only what is listed").isTrue();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-local-network-tab.png"))
                .setFullPage(true));

            times.step("7k");
            // 7k. Screen 4 once its address is read: its server's daemon (a fake Incus on a socket) reports the guest
            //     running at 10.47.1.99 on its local-network card, so the connected line names the address and the
            //     listed port's line reads it in place of "Its own address".
            try (FakeIncusSocket incusDaemon = FakeIncusSocket.start()) {
                Row incusHost = Objects.requireNonNull(Models.get(HostModel.class).findById(incus));
                incusHost.set(HostModel.MODE, HostModel.MODE_LOCAL);
                incusHost.set(HostModel.INCUS_URL, incusDaemon.url());
                Models.get(HostModel.class).save(incusHost);
                String handle = new InstanceService().resolve(guest).spec().handle();
                incusDaemon.daemon.instances.put(handle, new LinkedHashMap<>(Map.of("expanded_devices",
                    Map.of(IncusNetworkPolicy.NIC, Map.of("type", "nic", "nictype", "macvlan", "parent", "ens18")))));
                incusDaemon.daemon.instanceNetworks.put(handle, Map.of(IncusNetworkPolicy.NIC, Map.of("type",
                    "broadcast", "addresses", List.of(Map.of("family", "inet", "address", "10.47.1.99", "scope",
                        "global")))));
                incusDaemon.daemon.instanceStatus = "Running";
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(guest))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
                navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, guest,
                    HohenheimSlugs.Tab.NETWORK).toUrl());
                waitForHydration();
                assertContainsText("[data-hh-app-connected-line='local_network']", "The local network, at 10.47.1.99",
                    "step 7k: the address read");
                assertThat(page.locator(listedLine).textContent()).as("step 7k: the port at that address")
                    .contains("10.47.1.99:22").doesNotContain("Its own address");
                page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-local-network-read.png"))
                    .setFullPage(true));
            } finally {
                Row incusHost = Objects.requireNonNull(Models.get(HostModel.class).findById(incus));
                incusHost.set(HostModel.MODE, null);
                incusHost.set(HostModel.INCUS_URL, null);
                Models.get(HostModel.class).save(incusHost);
            }

            times.step("7l");
            // 7l. Screen 5: a real zone given the label holds the private names. The zones list says the private
            //     zone is private, under that zone; the real zone's Records tab has the Private names card with its
            //     form's Change; the private zone's own page says what it is and names each name's network. The
            //     label taken off, the names are back under the setting's ending.
            String realOrigin = "on" + tag.toLowerCase() + ".example";
            cleanUp.push(() -> dropLabelledZone(realOrigin));
            McpHttpSession.Answer labelled = admin.call("domain_set", Map.of("origin", realOrigin,
                "private_names", "vpn"));
            assertThat(labelled.error()).as("step 7l: " + labelled.text()).isFalse();
            String ending = "vpn." + realOrigin;
            Row real = Objects.requireNonNull(Models.get(DnsZoneModel.class).findByOrigin(realOrigin), "step 7l");
            Row inside = Objects.requireNonNull(Models.get(DnsZoneModel.class).findByOrigin(ending),
                "step 7l: the private zone under it");
            navigateToApp(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES).toUrl());
            waitForHydration();
            assertThat(page.locator("body").textContent()).as("step 7l: the zones list")
                .contains("Private, under " + realOrigin);
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("5-zones.png")).setFullPage(true));
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES, real.get(DnsZoneModel.ID),
                HohenheimSlugs.Tab.RECORDS).toUrl());
            waitForHydration();
            assertContainsText("[data-hh-private-names-line]", "They live under " + ending, "step 7l: the card");
            assertThat(page.locator("[data-hh-private-names-change]").getAttribute("href"))
                .as("step 7l: Change opens the zone's form")
                .isEqualTo(CmsRoutes.detail(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES, real.get(DnsZoneModel.ID))
                    .toUrl());
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("5-real-zone.png")).setFullPage(true));
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES,
                inside.get(DnsZoneModel.ID), HohenheimSlugs.Tab.RECORDS).toUrl());
            waitForHydration();
            assertContainsText("[data-hh-private-zone-lead]", "Hohenheim makes these names itself. They are answered"
                + " on your networks and to devices of the VPN, never to the world.", "step 7l: the private zone");
            String webRow = "[data-hh-private-zone-name='web." + name + "." + ending + "']";
            assertThat(page.locator(webRow).textContent()).as("step 7l: a name and its address").contains(webAddress);
            assertThat(page.locator(webRow + " a").textContent().trim()).as("step 7l: it belongs to the network")
                .isEqualTo(name);
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("5-private-zone.png"))
                .setFullPage(true));
            dropLabelledZone(realOrigin);
            zone = Objects.requireNonNull(Models.get(DnsZoneModel.class).findByOrigin(OwnNetworks.ending()),
                "step 7l: the setting's ending again");
            assertThat(records(zone, name)).as("step 7l: the names back under it")
                .containsEntry("web." + name, webAddress);

            times.step("7m");
            // 7m. A managed database joins by its own code, as the engine serving it: named after the database at the
            //     next free address, beside its own connection, which opens nothing, so taking the network's way out
            //     or being its way out is refused in words. Its read says its name, address and port there, the
            //     network's read and page name it as the database, and its overview's Networks card says the same; a
            //     move of it, with its app or onto a shared server, is refused while it is there. Deleted, it leaves.
            String shop = PREFIX + "shop-" + tag;
            Row shopRow = Models.get(DatabaseModel.class).createEmptyRow();
            shopRow.set(DatabaseModel.NAME, shop);
            shopRow.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
            shopRow.set(DatabaseModel.DB_NAME, "shopdb");
            shopRow.set(DatabaseModel.DB_USER, "shopuser");
            shopRow.set(DatabaseModel.DB_PASSWORD, "fixture-password-" + tag);
            shopRow.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED);
            shopRow.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
            shopRow.set(DatabaseModel.HOST_ID, HostModel.localHostId());
            Models.get(DatabaseModel.class).save(shopRow);
            int shopId = shopRow.get(DatabaseModel.ID);
            EngineHandles.plant(shopId, shop, DatabaseModel.ENGINE_POSTGRES, InstanceModel.STATUS_RUNNING);
            int shopEngine = Objects.requireNonNull(DatabaseInstances.owned(shopId), "step 7m: its engine")
                .get(InstanceModel.ID);
            cleanUp.push(() -> {
                OwnNetworks.deleteForInstance(shopEngine);
                HardDeletes.where(Models.get(InstanceDatabaseModel.class), InstanceDatabaseModel.DATABASE_ID.eq(shopId));
                OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, shopId,
                    () -> HardDeletes.byId(Models.get(InstanceModel.class), shopEngine));
                HardDeletes.byId(Models.get(DatabaseModel.class), shopId);
            });
            String shopCode = McpCalls.code(DatabaseModel.MODEL_ID, shopId, operator);
            Row networkNow = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
            String shopAddress = Objects.requireNonNull(OwnNetworks.nextAddress(networkNow), "step 7m: room");
            assertThat(OwnNetworks.nextLabel(networkNow, Objects.requireNonNull(Models.get(InstanceModel.class)
                .findById(shopEngine)))).as("step 7m: named after the database, never its engine")
                .isEqualTo(OwnNetworks.labelOf(shop));
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "shop", "database",
                shopCode, "takes_way_out", true)), "step 7m: no way out for a database",
                "opens no connection of its own, so it cannot take a network's way out");
            McpHttpSession.Answer shopJoined = admin.call("network_app_set", Map.of("network", networkCode, "label",
                "shop", "database", shopCode));
            assertThat(shopJoined.error()).as("step 7m: " + shopJoined.text()).isFalse();
            Row shopMember = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(networkId,
                shopEngine), "step 7m: the engine is the member");
            assertThat(List.of((Object) shopMember.get(NetworkMemberModel.ADDRESS),
                shopMember.get(NetworkMemberModel.TAKES_WAY_OUT))).as("step 7m: the next address, its own way out")
                .containsExactly(shopAddress, false);
            assertThat(records(zone, name)).as("step 7m: its name").containsEntry("shop." + name, shopAddress);
            assertThat(OwnNetworks.cardsFor(shopEngine)).as("step 7m: its engine starts with a card beside its own")
                .singleElement().matches(card -> !card.takesWayOut() && !card.forwards())
                .extracting(NetworkCard::address).isEqualTo(shopAddress);
            times.step("7m2");
            // 7m2. Its machine's chains close the engine both ways: what it starts goes to the members alone (inside
            //      the bridge or out of it, whatever the way out), and by default only the members start a connection
            //      to it, never the way in the VPN's devices come through; ticked "reached over the VPN" by tool, the
            //      bridge passes everything to it again at once, and an app is never asked.
            OwnNetworkState closed = machine.last();
            String bridge = "\"" + closed.bridge() + "\"";
            String between = "iifname " + bridge + " oifname " + bridge;
            List<String> forward = closed.forwardRules();
            assertThat(forward).as("step 7m2: the members reach it, it reaches the members")
                .contains(between + " ip saddr " + webAddress + " ip daddr " + shopAddress + " accept",
                    between + " ip saddr " + shopAddress + " ip daddr " + webAddress + " accept");
            assertThat(forward.indexOf(between + " ip daddr " + shopAddress + " drop"))
                .as("step 7m2: THE ASSERTION, nothing else starts a connection to it, before the bridge passes it")
                .isNotNegative().isLessThan(forward.indexOf(between + " accept"));
            assertThat(forward).as("step 7m2: the way in is no member, so the VPN does not reach it by default")
                .noneMatch(rule -> rule.contains("ip saddr " + closed.wayInAddress() + " ip daddr " + shopAddress));
            assertThat(forward.indexOf("iifname " + bridge + " ip saddr " + shopAddress + " drop"))
                .as("step 7m2: THE ASSERTION, it starts nothing toward anything but the members")
                .isNotNegative().isLessThan(forward.indexOf(between + " accept"));
            assertThat(closed.inputRules().indexOf("iifname " + bridge + " ip saddr " + shopAddress + " drop"))
                .as("step 7m2: nor toward the server, its name server included")
                .isNotNegative().isLessThan(closed.inputRules().indexOf("iifname " + bridge + " udp dport 53 accept"));
            int settledBefore = machine.settled.size();
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "shop",
                "reached_over_vpn", true)).error()).as("step 7m2: reached over the VPN by tool").isFalse();
            assertThat(machine.last().forwardRules()).as("step 7m2: written at once, the bridge passing it everything")
                .doesNotContain(between + " ip daddr " + shopAddress + " drop")
                .contains("iifname " + bridge + " ip saddr " + shopAddress + " drop");
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text())
                .as("step 7m2: the network's read says so").contains("(reached over the VPN)");
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "shop",
                "reached_over_vpn", false)).error()).as("step 7m2: and back").isFalse();
            assertThat(machine.last().forwardRules()).as("step 7m2: closed again at once")
                .contains(between + " ip daddr " + shopAddress + " drop");
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "web",
                "reached_over_vpn", true)), "step 7m2: an app is always reached",
                "is an app: every app on a network is reached over its VPN way in");
            assertThat(machine.settled.size()).as("step 7m2: an unrelated edit sets no guest up again")
                .isEqualTo(settledBefore);

            times.step("7m3");
            // 7m3. A database on a database server joins only with every database on it, which the refusal names, and
            //      once confirmed; the network's page says which databases it serves.
            Row pool = Models.get(DatabaseEngineModel.class).createEmptyRow();
            pool.set(DatabaseEngineModel.NAME, PREFIX + "pool-" + tag);
            pool.set(DatabaseEngineModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
            pool.set(DatabaseEngineModel.ROOT_USER, "root");
            pool.set(DatabaseEngineModel.ROOT_PASSWORD, "fixture-root-" + tag);
            pool.set(DatabaseEngineModel.HOST_ID, HostModel.localHostId());
            pool.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
            Models.get(DatabaseEngineModel.class).save(pool);
            int poolId = pool.get(DatabaseEngineModel.ID);
            cleanUp.push(() -> HardDeletes.byId(Models.get(DatabaseEngineModel.class), poolId));
            List<Integer> onPool = new ArrayList<>();
            for (String each : List.of("alpha", "beta")) {
                Row shared = Models.get(DatabaseModel.class).createEmptyRow();
                shared.set(DatabaseModel.NAME, PREFIX + each + "-" + tag);
                shared.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
                shared.set(DatabaseModel.DB_NAME, each + "db");
                shared.set(DatabaseModel.DB_USER, each + "user");
                shared.set(DatabaseModel.DB_PASSWORD, "fixture-password-" + each + tag);
                shared.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_SHARED);
                shared.set(DatabaseModel.ENGINE_ID, poolId);
                shared.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
                shared.set(DatabaseModel.HOST_ID, HostModel.localHostId());
                Models.get(DatabaseModel.class).save(shared);
                int sharedId = shared.get(DatabaseModel.ID);
                onPool.add(sharedId);
                cleanUp.push(() -> HardDeletes.byId(Models.get(DatabaseModel.class), sharedId));
            }
            EngineHandles.plantEngine(poolId, PREFIX + "pool-" + tag, DatabaseModel.ENGINE_POSTGRES,
                InstanceModel.STATUS_RUNNING);
            Row poolEngine = Objects.requireNonNull(DatabaseInstances.owned(onPool.getFirst()), "step 7m3: its engine");
            cleanUp.push(() -> {
                OwnNetworks.deleteForInstance(poolEngine.get(InstanceModel.ID));
                EngineHandles.unplantEngine(poolId, poolEngine);
            });
            String alphaCode = McpCalls.code(DatabaseModel.MODEL_ID, onPool.getFirst(), operator);
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "pool", "database",
                alphaCode)), "step 7m3: unconfirmed, naming every database on it",
                PREFIX + "alpha-" + tag + " and " + PREFIX + "beta-" + tag);
            assertThat(Models.get(NetworkMemberModel.class).findPair(networkId, poolEngine.get(InstanceModel.ID)))
                .as("step 7m3: nothing joined").isNull();
            McpHttpSession.Answer pooled = admin.call("network_app_set", Map.of("network", networkCode, "label",
                "pool", "database", alphaCode, "confirm_shared", true));
            assertThat(pooled.error()).as("step 7m3: " + pooled.text()).isFalse();
            assertThat(httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.NETWORKS, networkId,
                HohenheimSlugs.Tab.SUMMARY).toUrl(), sessionToken).body()).as("step 7m3: the page says what it serves")
                .contains("Serves the databases " + PREFIX + "alpha-" + tag + " and " + PREFIX + "beta-" + tag
                    + ". Only the apps on this network reach them, not the VPN.");
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "pool", "remove",
                true)).error()).as("step 7m3: taken off again").isFalse();

            Row asWayOut = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
            asWayOut.set(NetworkModel.GATEWAY_INSTANCE_ID, shopEngine);
            assertThat(catchThrowable(() -> Models.get(NetworkModel.class).save(asWayOut)))
                .as("step 7m: nor is it the network's way out")
                .isInstanceOfSatisfying(Violations.class, violations -> assertThat(violations.all())
                    .anySatisfy(violation -> assertThat(violation.message().key())
                        .isEqualTo("network_gateway_opens_nothing")));
            String shopName = "shop." + name + "." + OwnNetworks.ending();
            String reached = shopName + " at " + shopAddress + ", port 5432";
            assertThat(admin.call("read", Map.of("codes", List.of(shopCode))).text())
                .as("step 7m: the database's read").contains(reached);
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode))).text())
                .as("step 7m: the network's read names it by its code").contains(shopCode)
                .contains(shopName + " at " + shopAddress);
            assertThat(httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.NETWORKS, networkId,
                HohenheimSlugs.Tab.SUMMARY).toUrl(), sessionToken).body()).as("step 7m: the network's page")
                .contains(shop).contains(shopName);
            assertThat(httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DATABASES, shopId,
                RecordOverview.SLUG).toUrl(), sessionToken).body()).as("step 7m: its overview's Networks card")
                .contains("Apps on these networks connect to it at this name and port").contains(name)
                .contains(reached);
            assertThat(DatabaseService.moveRefusal(Objects.requireNonNull(Models.get(DatabaseModel.class)
                .findById(shopId)))).as("step 7m: no move onto a shared server")
                .extracting(Microcopy::key).isEqualTo("database_on_network");
            Row attached = Models.get(InstanceDatabaseModel.class).createEmptyRow();
            attached.set(InstanceDatabaseModel.INSTANCE_ID, web);
            attached.set(InstanceDatabaseModel.DATABASE_ID, shopId);
            attached.set(InstanceDatabaseModel.ENV_PREFIX, "SHOP");
            Models.get(InstanceDatabaseModel.class).save(attached);
            int away = HostFixtures.admittedDockerHost(PREFIX + "away-" + tag, 16L * 1024);
            cleanUp.push(() -> HardDeletes.byId(Models.get(HostModel.class), away));
            assertThat(new DatabaseServerMoves(new DatabaseService()).refusal(Objects.requireNonNull(
                Models.get(InstanceModel.class).findById(web)), away, null, false))
                .as("step 7m: nor with its app").extracting(Microcopy::key).isEqualTo("database_on_network");
            HardDeletes.byId(Models.get(InstanceDatabaseModel.class), attached.get(InstanceDatabaseModel.ID));
            times.step("7n");
            // 7n. Its database to the trash: the engine leaves the network, its card taken off its stopped container
            //     once the trash commits, so its address is free; restored, it is on none, and its page says which it
            //     left and that it must be added again, until it joins again. Deleted, it leaves.
            Models.get(DatabaseModel.class).delete(Objects.requireNonNull(Models.get(DatabaseModel.class)
                .findById(shopId)));
            assertThat(Models.get(NetworkMemberModel.class).findOfApps(List.of(shopEngine)))
                .as("step 7n: trashed, it leaves the network").isEmpty();
            assertThat(records(zone, name)).as("step 7n: and its name").doesNotContainKey("shop." + name);
            assertThat(machine.changed).as("step 7n: THE ASSERTION, its card taken off its kept container")
                .anySatisfy(change -> assertThat(change.instanceId() == shopEngine && change.now() == null
                    && change.was().address().equals(shopAddress)).isTrue());
            Row trashed = Objects.requireNonNull(StoredRows.byId(Models.get(DatabaseModel.class), shopId));
            assertThat((Object) trashed.get(DatabaseModel.LEFT_NETWORKS)).as("step 7n: the networks it left")
                .isEqualTo(name);
            DatabaseModel.SOFT_DELETE.restore(trashed);
            assertThat(Models.get(NetworkMemberModel.class).findOfApps(List.of(shopEngine)))
                .as("step 7n: restored on none").isEmpty();
            assertThat(httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DATABASES, shopId,
                RecordOverview.SLUG).toUrl(), sessionToken).body()).as("step 7n: THE ASSERTION, its page says so")
                .contains("It left network " + name + " when it went to the trash. Add it to that network again"
                    + " on its page");
            McpHttpSession.Answer again = admin.call("network_app_set", Map.of("network", networkCode, "database",
                shopCode));
            assertThat(again.error()).as("step 7n: added again, no label given: " + again.text()).isFalse();
            assertThat((Object) Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(networkId,
                shopEngine)).get(NetworkMemberModel.LABEL)).as("step 7n: THE ASSERTION, named after the database")
                .isEqualTo(OwnNetworks.labelOf(shop));
            assertThat((Object) Models.get(DatabaseModel.class).findById(shopId).get(DatabaseModel.LEFT_NETWORKS))
                .as("step 7n: and its page says it no more").isNull();
            Models.get(DatabaseModel.class).delete(Objects.requireNonNull(Models.get(DatabaseModel.class)
                .findById(shopId)));
            assertThat(Models.get(NetworkMemberModel.class).findOfApps(List.of(shopEngine)))
                .as("step 7n: deleted, it leaves the network").isEmpty();

            times.step("7o");
            // 7o. A read of several networks at once says each one's apps, as a read of one does, in the same
            //     statements for one network with two apps as for two holding three: networks, members and apps grow.
            //     Both batches hold the network with a gateway app, whose field the read names by code in one lookup
            //     a batch without one never makes. A key that is no network's number reads nothing.
            String otherName = "dev-" + tag;
            McpHttpSession.Answer otherMade = admin.call("network_set", Map.of("server", incusCode, "name", otherName));
            assertThat(otherMade.error()).as("step 7o: " + otherMade.text()).isFalse();
            int otherId = Objects.requireNonNull(Models.get(NetworkModel.class).find()
                .where(NetworkModel.NAME.eq(otherName)).first(), "step 7o: the second network").get(NetworkModel.ID);
            cleanUp.push(() -> {
                HardDeletes.where(Models.get(NetworkMemberModel.class), NetworkMemberModel.NETWORK_ID.eq(otherId));
                HardDeletes.byId(Models.get(NetworkModel.class), otherId);
            });
            String otherCode = McpCalls.code(NetworkModel.MODEL_ID, otherId, operator);
            String toolCode = McpCalls.code(InstanceModel.MODEL_ID, app(cleanUp, "tool-" + tag), operator);
            McpHttpSession.Answer toolJoined = admin.call("network_app_set", Map.of("network", otherCode, "label",
                "tool", "app", toolCode));
            assertThat(toolJoined.error()).as("step 7o: " + toolJoined.text()).isFalse();
            assertThat(admin.call("read", Map.of("codes", List.of(networkCode, otherCode))).text())
                .as("step 7o: THE ASSERTION, both networks' apps in one read")
                .contains("web." + name + "." + OwnNetworks.ending() + " at " + webAddress)
                .contains("gate." + name + "." + OwnNetworks.ending() + " at " + gateAddress)
                .contains("tool." + otherName + "." + OwnNetworks.ending() + " at ");
            SqlDatasource networksSource = (SqlDatasource) Models.get(NetworkModel.class).getResolvedDatasource();
            assertThat(List.of(Models.get(NetworkMemberModel.class).getResolvedDatasource(),
                    Models.get(InstanceModel.class).getResolvedDatasource()))
                .as("step 7o: the probe sees the members' and apps' statements too").containsOnly(networksSource);
            DatasourceProbe probe = DatasourceProbe.on(networksSource);
            probe.requireFlat(() -> admin.call("read", Map.of("codes", List.of(networkCode))),
                () -> admin.call("read", Map.of("codes", List.of(networkCode, otherCode))),
                "step 7o: THE ASSERTION, a read of networks costs no statement per network, member or app");
            assertThat(OwnNetworks.readLines(List.of("x", String.valueOf(otherId)), operator).keySet())
                .as("step 7o: THE ASSERTION, a key that is no number reads nothing, the network beside it reads")
                .containsExactly(String.valueOf(otherId));

            times.step("7p");
            // 7p. More names (board FO162 screen 2): a bare label the tool adds becomes <label>.<network>.<ending>, kept
            //     in the inside zone beside the apps' names as a name added to the network, never under the other
            //     network; a name with a dot, an app's name and an IPv6 address are refused in words, and an app
            //     may not join under an added name. The page lists it with its Remove under Add a name and says where
            //     any other name is asked; one removed goes from the zone, the one left goes with the network (8).
            McpHttpSession.Answer named = admin.call("network_name_set", Map.of("network", networkCode, "name",
                "Licence", "address", webAddress));
            assertThat(named.error()).as("step 7p: " + named.text()).isFalse();
            assertThat(records(zone, name)).as("step 7p: THE ASSERTION, beside its apps' names")
                .containsEntry("licence." + name, webAddress).containsKey("web." + name);
            assertThat(records(zone, otherName)).as("step 7p: not under the other network")
                .doesNotContainKey("licence." + otherName);
            assertThat((String) Objects.requireNonNull(Models.get(DnsRecordModel.class).find()
                    .where(DnsRecordModel.NAME.eq("licence." + name)).first()).get(DnsRecordModel.GENERATED_BY))
                .as("step 7p: kept as a name added to the network").isEqualTo(GeneratedDnsRecords.SOURCE_NETWORK_NAME);
            assertRefused(admin.call("network_name_set", Map.of("network", networkCode, "name", "intranet.example.be",
                "address", webAddress)), "step 7p: a whole name", "intranet.example.be has a dot: on a network of"
                + " your own a name is added without dots, and becomes <name>." + name + "." + OwnNetworks.ending());
            assertRefused(admin.call("network_name_set", Map.of("network", networkCode, "name", "web", "address",
                webAddress)), "step 7p: an app's name", "web." + name + "." + OwnNetworks.ending()
                + " is already the name of an app on this network");
            assertRefused(admin.call("network_name_set", Map.of("network", networkCode, "name", "wiki", "address",
                "fd00::1")), "step 7p: IPv6", "fd00::1 is no IPv4 address");
            // An address no machine answers at is refused in words; any other is taken, outside the network too.
            for (String nowhere : List.of("0.0.0.0", "255.255.255.255", "127.0.0.1", "224.0.0.251",
                    "169.254.169.254")) {
                assertRefused(admin.call("network_name_set", Map.of("network", networkCode, "name", "nowhere",
                    "address", nowhere)), "step 7p: " + nowhere, nowhere + " is no address a machine answers at");
            }
            assertThat(admin.call("network_name_set", Map.of("network", networkCode, "name", "outside", "address",
                "192.0.2.80")).error()).as("step 7p: an address outside the network").isFalse();
            assertThat(records(zone, name)).as("step 7p: answered as it points").containsEntry("outside." + name,
                "192.0.2.80");
            assertThat(admin.call("network_name_set", Map.of("network", networkCode, "name", "outside", "remove",
                true)).error()).as("step 7p: and taken away again").isFalse();
            // A name whose insert loses a race to the network's unique index (another write committed it after the
            // check) is refused in the check's words, through the dialog and through the tool's write alike.
            Row ownNetwork = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
            List<Operation<Row, ?, ?>> racing = List.of(OwnNetworkNameParts.ADD, OwnNetworkNameParts.WRITES.set());
            for (int at = 0; at < racing.size(); at++) {
                Operation<Row, ?, ?> path = racing.get(at);
                String raced = "raced" + at;
                try (DatasourceProbe.Armed race = probe.beforeNextPrepare(sql -> sql.startsWith("INSERT")
                        && sql.contains("network_names"), () -> networksSource.rawUpdate("INSERT INTO network_names"
                        + " (network_id, name, address) VALUES (?, ?, ?)", networkId, raced, webAddress))) {
                    Violations lost = assertThrows(Violations.class, () -> OperationPipeline.invoke(OperationRequest
                        .of(path, CmsPlacementSurface.ADMIN_ACTION).caller(operator).subjects(List.of(ownNetwork))
                        .form(Map.of("name", raced, "address", webAddress))), "step 7p: " + path.id());
                    assertThat(race.fired()).as("step 7p: the other write ran before the insert").isTrue();
                    assertThat(operator.text(lost.all().getFirst().message()))
                        .as("step 7p: THE ASSERTION, a lost race said as the check says it: " + path.id())
                        .isEqualTo(raced + "." + name + "." + OwnNetworks.ending()
                            + " is already added to this network");
                }
                networksSource.rawUpdate("DELETE FROM network_names WHERE network_id = ? AND name = ?", networkId,
                    raced);
            }
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "licence", "app",
                toolCode)), "step 7p: an app under the added name", "licence is a name added to this network");
            assertThat(admin.call("network_name_set", Map.of("network", networkCode, "name", "wiki", "address",
                gateAddress)).error()).as("step 7p: a second name").isFalse();
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.NETWORKS, networkId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertContainsText("[data-hh-network-more-names] h2", "More names", "step 7p: the part");
            assertContainsText("[data-hh-network-more-names]", "Answered on " + name + " only, beside the names of its"
                + " apps.", "step 7p: its lead");
            assertContainsText("[data-hh-network-name='licence." + name + "." + OwnNetworks.ending() + "']",
                webAddress, "step 7p: the row with its address");
            assertThat(page.locator("[data-hh-network-name] pl-button").count()).as("step 7p: each with its Remove")
                .isEqualTo(2);
            assertThat(page.locator("[data-hh-network-add-name] pl-button").count()).as("step 7p: Add a name")
                .isEqualTo(1);
            assertContainsText("[data-hh-network-other-names]", "Any other name is asked at ", "step 7p: where other"
                + " names are asked, from its way out");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("7p-more-names.png")));
            assertThat(admin.call("network_name_set", Map.of("network", networkCode, "name", "wiki", "remove", true))
                .error()).as("step 7p: removed").isFalse();
            assertThat(records(zone, name)).as("step 7p: its name gone, the other kept")
                .doesNotContainKey("wiki." + name).containsKey("licence." + name);

            times.step("8");
            // 8. A network holding apps is not deleted; once its way out is its own again and its apps are off, it
            //    goes, its names and its machine's parts with it.
            assertRefused(admin.call("delete", Map.of("code", networkCode)), "step 8: apps on it",
                "still holds 2 apps");
            assertThat(admin.call("network_set", Map.of("code", networkCode, "way_out", "none")).error())
                .as("step 8: no way out").isFalse();
            assertThat(Models.get(NetworkModel.class).findById(networkId).get(NetworkModel.GATEWAY_INSTANCE_ID))
                .as("step 8: the gateway is cleared with it").isNull();
            for (String app : List.of("web", "gate")) {
                assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", app, "remove", true))
                    .error()).as("step 8: " + app + " off").isFalse();
            }
            assertThat(machine.changed).as("step 8: a removed app is taken off at once")
                .anySatisfy(change -> assertThat(change.instanceId() == web && change.now() == null).isTrue());
            McpHttpSession.Answer deleted = admin.call("delete", Map.of("code", networkCode));
            assertThat(deleted.error()).as("step 8: " + deleted.text()).isFalse();
            assertThat(Models.get(NetworkModel.class).findById(networkId)).as("step 8: gone").isNull();
            assertThat(records(zone, name)).as("step 8: its names, the added one too").isEmpty();
            assertThat(Models.get(NetworkNameModel.class).findOfNetworks(List.of(networkId)))
                .as("step 8: its added names go with it").isEmpty();
            assertThat(machine.removed).as("step 8: only the temporary networks and then this one lost their parts")
                .containsExactly(annexId, healthyId, networkId);
        } finally {
            times.print();
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            OwnNetworks.overrideForTest(null);
            local.restore();
        }
    }

    /**
     * An application on a network: its container is its serving release, which every deploy replaces while both run,
     * so its one fixed address moves with the switch. Its cards go through the machine's own applier to the release
     * kind's runtime; the daemon behind that gives an address to one running container at a time, as Docker does.
     */
    @Test
    void anApplicationKeepsItsPlaceThroughEveryRelease() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        OwnNetworks.overrideForTest(new NetworksPlayed());
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            FakeDockerDaemon daemon = apps.daemon();
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            int incus = HostFixtures.admittedIncusHost(PREFIX + "rel-incus-" + tag);
            cleanUp.push(() -> HardDeletes.byId(Models.get(HostModel.class), incus));
            int lab = networkOn(cleanUp, incus, "rel-lab-" + tag);
            int annex = networkOn(cleanUp, incus, "rel-annex-" + tag);
            String labCode = McpCalls.code(NetworkModel.MODEL_ID, lab, operator);
            String labName = "rel-lab-" + tag;
            int shop = FakeApps.application(PREFIX + "shop-" + tag, "v1");
            cleanUp.push(() -> {
                drained(shop);
                ApplicationReleases.destroyFor(shop);
                OwnNetworks.deleteForInstance(shop);
                InstanceRowCleanup.delete(shop);
            });
            String shopCode = McpCalls.code(InstanceModel.MODEL_ID, shop, operator);

            // 1. Never deployed, it joins: its card comes with its first release. It cannot take the network's way
            //    out, which is refused in words before anything is written.
            assertRefused(admin.call("network_app_set", Map.of("network", labCode, "label", "shop", "app", shopCode,
                "takes_way_out", true)), "step 1: its connection", "is deployed from its own code");
            McpHttpSession.Answer joined = admin.call("network_app_set", Map.of("network", labCode, "label", "shop",
                "app", shopCode));
            assertThat(joined.error()).as("step 1: " + joined.text()).isFalse();
            assertThat(cardCalls(daemon, 0)).as("step 1: nothing runs, nothing is changed").isEmpty();
            assertThat(admin.call("network_set", Map.of("code", labCode, "way_out", "app", "gateway_app", shopCode))
                .error()).as("step 1: the network's way out through it").isFalse();
            assertThat(admin.call("read", Map.of("codes", List.of(labCode))).text())
                .as("step 1: THE ASSERTION, a way out of a kind that cannot pass packets on is said")
                .contains("way out app: " + PREFIX + "shop-" + tag + " cannot pass the network's packets on");
            assertThat(admin.call("network_set", Map.of("code", labCode, "way_out", "none")).error())
                .as("step 1: and none again").isFalse();
            String address = Models.get(NetworkMemberModel.class).findPair(lab, shop).get(NetworkMemberModel.ADDRESS);
            String labCard = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(lab)).dockerNetwork();
            String first = deployed(shop, "v1");
            assertThat(daemon.cardsOf(first)).as("step 1: its first release starts on it").containsExactly(
                Map.entry(labCard, address));

            // 2. A deploy: the new release starts without the card while the old one serves with it, and is given it
            //    at the switch, the old one relieved first; the deploy's own log says both.
            int from = daemon.calls().size();
            String second = deployed(shop, "v2");
            assertThat(daemon.calls().subList(from, daemon.calls().size())).as("step 2: THE ASSERTION, in this order")
                .containsSubsequence("start:" + second, "card-off:" + first + ":" + address,
                    "card-on:" + second + ":" + address);
            assertThat(daemon.cardsOf(first)).as("step 2: the old release is off it").isEmpty();
            assertThat(daemon.cardsOf(second)).as("step 2: the new one on it").containsEntry(labCard, address);
            assertThat(stepsOf(shop)).as("step 2: said in the deploy's log")
                .contains("network " + labName + ": the serving release keeps the app's address there until the switch")
                .contains("network " + labName + ": the app's address there is this release's now");

            // 3. A daemon that refuses the card at the switch, and once more in the next round: the deploy stands and
            //    says it, the network's read says it, and the round after that levels it. A further one asks nothing.
            daemon.refuseNextCard("the daemon is busy");
            daemon.refuseNextCard("the daemon is busy");
            String third = deployed(shop, "v3");
            assertThat(daemon.cardsOf(third)).as("step 3: it serves without the card").isEmpty();
            assertThat(stepsOf(shop)).as("step 3: THE ASSERTION, the deploy says it").contains("WARNING: The version"
                + " that serves it now is not on network " + labName + " yet").contains("the daemon is busy");
            assertThat(admin.call("read", Map.of("codes", List.of(labCode))).text()).as("step 3: the network says it")
                .contains("is not on network " + labName + " yet");
            TaskBatch refused = new TaskBatch();
            VpnRoutes.keep(refused);
            assertThat(refused.hasFailures()).as("step 3: a round that is refused too fails in words").isTrue();
            VpnRoutes.keep(new TaskBatch());
            assertThat(daemon.cardsOf(third)).as("step 3: THE ASSERTION, the next round gives it").containsEntry(labCard,
                address);
            assertThat(VpnRoutes.troublesOf(lab)).as("step 3: and nothing is said any more").isEmpty();
            int quiet = daemon.calls().size();
            VpnRoutes.keep(new TaskBatch());
            assertThat(cardCalls(daemon, quiet)).as("step 3: a round with nothing to level").isEmpty();

            // 4. A second network joined while it runs, and what it reaches: the serving release's own container gets
            //    the card and the route at once, nothing restarts.
            int live = daemon.calls().size();
            join(annex, shop);
            reach(annex, "own1net/own1res=10.47.0.0/16");
            VpnRoutes.keep(new TaskBatch());
            String annexAddress = Models.get(NetworkMemberModel.class).findPair(annex, shop)
                .get(NetworkMemberModel.ADDRESS);
            assertThat(cardCalls(daemon, live)).as("step 4: THE ASSERTION, on the container that serves")
                .containsExactly("card-on:" + third + ":" + annexAddress, "routes:" + third + ":[10.47.0.0/16]");
            assertThat(daemon.calls().subList(live, daemon.calls().size())).as("step 4: no restart")
                .doesNotContain("stop:" + third, "start:" + third);

            // 5. Rolled back, restarted, and stopped, taken off one network and started: each time the release that
            //    serves holds the cards the rows give it, and no other does.
            drained(shop);
            ReleaseEngine.rollback(shop, DeployTrigger.MANUAL);
            String back = servingHandle(shop);
            assertThat(back).as("step 5: another release serves").isNotEqualTo(third);
            assertThat(List.of(daemon.cardsOf(back).size(), daemon.cardsOf(third).size()))
                .as("step 5: THE ASSERTION, a rollback takes both cards along").isEqualTo(List.of(2, 0));
            drained(shop);
            new InstanceService().restart(shop, DeployTrigger.MANUAL);
            assertThat(daemon.cardsOf(servingHandle(shop))).as("step 5: a restart keeps both").hasSize(2);
            ApplicationReleases.stopFor(shop);
            Models.get(NetworkMemberModel.class).delete(Objects.requireNonNull(
                Models.get(NetworkMemberModel.class).findPair(annex, shop)));
            ApplicationReleases.startServing(shop);
            assertThat(daemon.cardsOf(servingHandle(shop))).as("step 5: stopped, left one, started on the other")
                .containsExactly(Map.entry(labCard, address));

            // 6. It leaves while it runs: off at once, and its next release costs the daemon no card call at all.
            String serving = servingHandle(shop);
            int leaving = daemon.calls().size();
            assertThat(admin.call("network_app_set", Map.of("network", labCode, "label", "shop", "remove", true))
                .error()).as("step 6: taken off").isFalse();
            assertThat(cardCalls(daemon, leaving)).as("step 6: THE ASSERTION, off the container that serves")
                .containsExactly("card-off:" + serving + ":" + address);
            int after = daemon.calls().size();
            deployed(shop, "v4");
            VpnRoutes.keep(new TaskBatch());
            assertThat(cardCalls(daemon, after)).as("step 6: an app on no network asks nothing").isEmpty();
            assertThat(stepsOf(shop)).as("step 6: nor says anything").doesNotContain("network rel-");
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            OwnNetworks.overrideForTest(null);
            local.restore();
        }
    }

    /** @return a network on that server in the first free block, removed at the end */
    private static int networkOn(Deque<Runnable> cleanUp, int server, String name) {
        Row network = Models.get(NetworkModel.class).createEmptyRow();
        network.set(NetworkModel.SERVER_ID, server);
        network.set(NetworkModel.NAME, name);
        Models.get(NetworkModel.class).save(network);
        int id = network.get(NetworkModel.ID);
        cleanUp.push(() -> Models.get(NetworkModel.class).delete(Models.get(NetworkModel.class).findById(id)));
        return id;
    }

    private static void join(int network, int app) {
        Row member = Models.get(NetworkMemberModel.class).createEmptyRow();
        member.set(NetworkMemberModel.NETWORK_ID, network);
        member.set(NetworkMemberModel.INSTANCE_ID, app);
        Models.get(NetworkMemberModel.class).save(member);
    }

    /** @return the container of the release that serves once this version of the application is deployed */
    private static String deployed(int application, String version) {
        FakeApps.setSettings(application, version);
        ApplicationReleases.converge(application, Map.of());
        return servingHandle(application);
    }

    /** Waits until the application's last release operation let go of it: its drain holds it until then. */
    private static void drained(int application) {
        Poll.until("the last release's drain", Duration.ofSeconds(5), Duration.ofMillis(20),
            () -> ReleaseSettling.settled(application));
    }

    private static String servingHandle(int application) {
        return FakeDockerDaemon.handleOf(Objects.requireNonNull(ApplicationReleases.ownedServing(application))
            .get(InstanceModel.ID));
    }

    /** @return the step log of the application's last release operation */
    private static String stepsOf(int application) {
        return String.valueOf((Object) Objects.requireNonNull(Models.get(ReleaseOperationModel.class).find()
            .where(ReleaseOperationModel.FOR_ID.eq(application)).orderBy(ReleaseOperationModel.ID, SortOrder.DESC)
            .first()).get(ReleaseOperationModel.STEP_LOG));
    }

    /** @return what the daemon was asked of cards on networks since {@code from} */
    private static List<String> cardCalls(FakeDockerDaemon daemon, int from) {
        List<String> calls = daemon.calls();
        return calls.subList(from, calls.size()).stream()
            .filter(call -> call.startsWith("card-") || call.startsWith("routes:")).toList();
    }

    /** @return since when the app's card on that network waits for its next start, as its member row keeps it */
    private static @Nullable Instant waitsSince(int networkId, int appId) {
        return Objects.requireNonNull(Models.get(NetworkMemberModel.class).find()
            .where(NetworkMemberModel.NETWORK_ID.eq(networkId)).where(NetworkMemberModel.INSTANCE_ID.eq(appId)).first())
            .get(NetworkMemberModel.CARD_WAITS_SINCE);
    }

    /** Takes the label off a real zone, so the private names go back under the setting's ending, and removes it. */
    private static void dropLabelledZone(@NonNull String origin) {
        Row real = Models.get(DnsZoneModel.class).findByOrigin(origin);
        if (real == null) {
            return;
        }
        for (Row record : Models.get(DnsRecordModel.class).find()
                .where(DnsRecordModel.ZONE_ID.eq(real.get(DnsZoneModel.ID))).all()) {
            HardDeletes.byId(Models.get(DnsRecordModel.class), record.get(DnsRecordModel.ID));
        }
        real.set(DnsZoneModel.PRIVATE_NAMES, null);
        Models.get(DnsZoneModel.class).save(real);
        HardDeletes.byId(Models.get(DnsZoneModel.class), real.get(DnsZoneModel.ID));
    }

    /** @return the inside zone's names of one network, each to its address */
    private static Map<String, String> records(@NonNull Row zone, @NonNull String network) {
        Map<String, String> names = new TreeMap<>();
        for (Row record : Models.get(DnsRecordModel.class).find().where(DnsRecordModel.ZONE_ID.eq(
                zone.get(DnsZoneModel.ID))).all()) {
            String name = record.get(DnsRecordModel.NAME);
            if (name != null && name.endsWith("." + network)) names.put(name, record.get(DnsRecordModel.VALUE));
        }
        return names;
    }

    /** @return a hardened create body of an app on a network of one's own, as its runtime builds it */
    private static Map<String, Object> memberSpec(int appId, NetworkCard card, String nameServer,
                                                  Map<String, Object> otherOptions) {
        Map<String, Object> endpoint = new LinkedHashMap<>(otherOptions);
        endpoint.put("IPAMConfig", Map.of("IPv4Address", card.address()));
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Image", "alpine:latest");
        spec.put("Labels", OwnerLabels.of(InstanceModel.MODEL_ID, appId));
        spec.put("HostConfig", new LinkedHashMap<>(Map.of("NetworkMode", card.dockerNetwork(),
            "Dns", List.of(nameServer))));
        spec.put("NetworkingConfig", Map.of("EndpointsConfig", Map.of(card.dockerNetwork(), endpoint)));
        return spec;
    }

    /** @return a create body of an app passing one device file of the server itself, as no runtime builds it */
    private static Map<String, Object> strayDevice(int appId, String path) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Image", "alpine:latest");
        spec.put("Labels", OwnerLabels.of(InstanceModel.MODEL_ID, appId));
        spec.put("HostConfig", new LinkedHashMap<>(Map.of("Devices", List.of(ContainerHardening.deviceEntry(path)))));
        return spec;
    }

    /** @return a Docker app of the fake image, its own container, removed at the end with its places on networks */
    private static int app(Deque<Runnable> cleanUp, String name) {
        int id = workload(cleanUp, name, DockerContainerKind.ID.toString(), HostModel.localHostId(),
            FakeApps.settingsFor("v1"));
        cleanUp.push(() -> OwnNetworks.deleteForInstance(id));
        return id;
    }

    /** @return one sweep of the ways out's watch for the network named {@code network}, restarts kept in a list */
    private static WayOutWatch.Watched watchOf(String network, List<Integer> restarts) {
        return WayOutWatch.sweep(restarts::add).stream().filter(watch -> watch.network().equals(network))
            .findFirst().orElseThrow();
    }

    /** Sets what a network reaches over the VPN as a round of the VPN writes it, null for nothing. */
    private static void reach(int networkId, @Nullable String ranges) {
        Models.get(NetworkModel.class).find().where(NetworkModel.ID.eq(networkId))
            .assign(NetworkModel.VPN_REACH_RANGES, ranges).updateAll();
    }

    /** @return the ranges an app on a network was last given a route to, null for none */
    private static @Nullable String routesOf(int networkId, int app) {
        return Models.get(NetworkMemberModel.class).findPair(networkId, app).get(NetworkMemberModel.VPN_ROUTES);
    }

    /** Ticks or unticks "Reachable over the VPN" on a network, as its page's switch does. */
    private static void tick(int networkId, boolean on) {
        Row network = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
        network.set(NetworkModel.VPN, on);
        Models.get(NetworkModel.class).save(network);
    }

    /** @return the ids of what Hohenheim made in the VPN for a network, by column */
    private static Map<String, String> madeFor(int networkId) {
        Row network = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
        Map<String, String> made = new LinkedHashMap<>();
        NetworkModel.vpnMade().forEach(field -> made.put(field.getName(), network.get(field)));
        return made;
    }

    /** @return every request but a read the VPN was sent since {@code from}, as METHOD path */
    private static List<String> writes(FakeNetbird vpn, int from) {
        List<FakeNetbird.Request> requests = vpn.requests();
        return requests.subList(from, requests.size()).stream().filter(request -> !request.method().equals("GET"))
            .map(request -> request.method() + " " + request.path()).toList();
    }

    /** Sets since when the stored VPN has not answered, null for answering. */
    private static void answeredSince(@Nullable Instant since) {
        Models.get(VpnConnectionModel.class).find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID))
            .assign(VpnConnectionModel.UNANSWERED_SINCE, since).updateAll();
    }

    private static void forgetConnection() {
        Row stored = Models.get(VpnConnectionModel.class).findById(VpnConnectionModel.SINGLETON_ID);
        if (stored != null) Models.get(VpnConnectionModel.class).delete(stored);
    }

    /** Way ins kept as rows only: their workloads are VpnWayInLiveTest's proof. */
    private static final class WayIns implements VpnWayIns.Workloads {

        private final List<Integer> deployed = new CopyOnWriteArrayList<>();
        private final List<Integer> destroyed = new CopyOnWriteArrayList<>();

        @Override
        public void deploy(int instanceId) {
            this.deployed.add(instanceId);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
        }

        @Override
        public void destroy(int instanceId) {
            this.destroyed.add(instanceId);
            InstanceRowCleanup.delete(instanceId);
        }
    }

    /** @return a workload of {@code kind} on {@code server}, never deployed, removed at the end with its claims */
    private static int workload(Deque<Runnable> cleanUp, String name, String kind, int server,
                                Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.HOST_ID, server);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        cleanUp.push(() -> {
            PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, id);
            HardDeletes.byId(Models.get(InstanceModel.class), id);
        });
        return id;
    }

    /** Saves the app with these settings and one published port beside them, none for null. */
    private static void publishes(int instanceId, Map<String, Object> settings, @Nullable String port) {
        Map<String, Object> changed = new LinkedHashMap<>(settings);
        if (port != null) {
            changed.put(PublishedPort.FIELD, Map.of("extra", port));
        }
        Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(instanceId));
        app.set(InstanceModel.SETTINGS, changed);
        Models.get(InstanceModel.class).save(app);
    }

    private static void assertRefused(McpHttpSession.Answer answer, String step, String words) {
        assertThat(answer.error()).as(step + ": " + answer.text()).isTrue();
        assertThat(answer.text()).as(step + ": refused in words").contains(words);
    }

    /** A machine whose networks are played, its cards changed by the applier of real machines. */
    private static final class NetworksPlayed implements OwnNetworks.Applier {

        @Override
        public void apply(@NonNull OwnNetworkState state, @NonNull OwnNetworkMachine machine) {
        }

        @Override
        public void remove(int networkId, @NonNull OwnNetworkMachine machine) {
        }

        @Override
        public @NonNull List<NetworkSubnets.Used> used(@NonNull OwnNetworkMachine machine) {
            return List.of();
        }

        @Override
        public @NonNull GuestCardOutcome changeCard(int workloadId, @Nullable NetworkCard was,
                                                    @Nullable NetworkCard now, @NonNull List<NetworkCard> after)
                throws IOException {
            return OwnNetworks.machineForTest().changeCard(workloadId, was, now, after);
        }

        @Override
        public @NonNull GuestCardOutcome settleRoutes(int workloadId, @NonNull List<NetworkCard> cards)
                throws IOException {
            return OwnNetworks.machineForTest().settleRoutes(workloadId, cards);
        }
    }

    /** A machine that keeps what it was given, and says it uses what the test lays in {@code used}. */
    private static final class Recording implements OwnNetworks.Applier {

        /** One card changed on a running app. */
        record Change(int instanceId, NetworkCard was, NetworkCard now) {
        }

        private final List<OwnNetworkState> applied = new ArrayList<>();
        private final List<Integer> removed = new ArrayList<>();
        private final List<NetworkSubnets.Used> used = new ArrayList<>();
        private final List<Change> changed = new ArrayList<>();
        private final List<Integer> settled = new CopyOnWriteArrayList<>();

        /** The cards each app was last handed, by app: all its workload holds, as a guest keeps no other. */
        private final Map<Integer, List<NetworkCard>> held = new ConcurrentHashMap<>();

        /** Whether a name's settle writes nothing in the workload, as a Docker app's names are its daemon's. */
        private volatile boolean namesElsewhere;

        /** The guest's own file the next card given says it changed, null for none. */
        private volatile @Nullable String guestFile;

        /** The cards' names inside the guest the next card given says come up only at its next start. */
        private volatile List<String> upAtNextStart = List.of();

        /** Whether the next card given or taken under management lands in a guest Hohenheim cannot reach inside. */
        private volatile boolean byHand;

        /** What the next settle of an app's cards says it did. */
        private volatile GuestCardOutcome settleOutcome = GuestCardOutcome.NONE;

        /** What the next probe of a way out answers; every network probed is kept in {@code probed}. */
        private volatile WayOutWatch.Probe probe = WayOutWatch.Probe.UNKNOWN;
        private final List<String> probed = new CopyOnWriteArrayList<>();

        @Override
        public synchronized void apply(@NonNull OwnNetworkState state, @NonNull OwnNetworkMachine machine) {
            this.applied.add(state);
        }

        @Override
        public synchronized void remove(int networkId, @NonNull OwnNetworkMachine machine) {
            this.removed.add(networkId);
        }

        @Override
        public synchronized @NonNull List<NetworkSubnets.Used> used(@NonNull OwnNetworkMachine machine) {
            return List.copyOf(this.used);
        }

        @Override
        public synchronized @NonNull GuestCardOutcome changeCard(int instanceId, @Nullable NetworkCard was,
                                                                 @Nullable NetworkCard now,
                                                                 @NonNull List<NetworkCard> after) throws IOException {
            this.changed.add(new Change(instanceId, was, now));
            boolean setsUp = now != null && now.managed() && (was == null || !was.managed());
            if (setsUp && this.byHand) {
                if (was != null) {
                    throw new IOException("the agent inside does not answer");
                }
                this.held.put(instanceId, after);
                return GuestCardOutcome.BY_HAND;
            }
            this.held.put(instanceId, after);
            return was == null && now != null ? new GuestCardOutcome(this.guestFile, this.upAtNextStart)
                : setsUp ? new GuestCardOutcome(null, List.of()) : GuestCardOutcome.NONE;
        }

        /** Why the next settle of an app's cards is refused, null while it is not. */
        private volatile @Nullable String settleRefusal;

        @Override
        public @NonNull GuestCardOutcome settleCards(int instanceId, @NonNull List<NetworkCard> cards)
                throws IOException {
            return this.namesElsewhere ? GuestCardOutcome.untouched(cards) : this.settleRoutes(instanceId, cards);
        }

        @Override
        public @NonNull GuestCardOutcome settleRoutes(int instanceId, @NonNull List<NetworkCard> cards)
                throws IOException {
            if (this.settleRefusal != null) {
                throw new IOException(this.settleRefusal);
            }
            this.settled.add(instanceId);
            this.held.put(instanceId, cards);
            return this.settleOutcome;
        }

        @Override
        public WayOutWatch.@NonNull Probe probeWayOut(@NonNull OwnNetworkState state,
                                                     @NonNull OwnNetworkMachine machine) {
            this.probed.add(state.name());
            return this.probe;
        }

        /** @return the routes of each card an app was last handed, by the card's network */
        Map<Integer, List<NetworkCard.Route>> routesHeld(int app) {
            Map<Integer, List<NetworkCard.Route>> routes = new HashMap<>();
            this.held.getOrDefault(app, List.of()).forEach(card -> routes.put(card.networkId(), card.routes()));
            return routes;
        }

        synchronized OwnNetworkState last() {
            return this.applied.getLast();
        }
    }
}
