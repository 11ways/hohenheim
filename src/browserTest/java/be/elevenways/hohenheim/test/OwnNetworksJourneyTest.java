package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.network.OwnNetworkMachine;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import com.microsoft.playwright.Page;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A network of one's own through the real MCP endpoint and the panel, its machine played by a recording applier: an
 * operator makes one on an Incus server in a block nothing on the machine uses, adds apps to it at fixed addresses
 * under names in the inside-only zone, gives it a way out through one of them, reads it by tool, on the server's
 * overview, on its own page and on an app's Network tab, adds an app through the page's dialog, and takes it down
 * again, every refusal said in words before anything changes and every removed app taken off at once. Each screen of
 * board FO154 it walks is saved under build/own-networks/ to compare with the board.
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

    private static final String DIALOG = ".pl-alertdialog-modal[data-open]";
    private static final String OK = DIALOG + " pl-button[data-cms-confirm-ok]";
    private static final Path SHOTS = Path.of("build", "own-networks");

    private static final String PREFIX = "own-net-";

    @Test
    void anOperatorMakesANetworkAddsAppsGivesItAWayOutAndTakesItDown() throws Exception {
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
            // 3. Two apps join under their names, at the first addresses of the block; the inside-only zone holds
            //    their names at once, the machine is given the network when an app starts (its card is taken at the
            //    next start), and an app joins only once.
            McpHttpSession.Answer joined = admin.call("network_app_set", Map.of("network", networkCode, "label", "web",
                "app", webCode));
            assertThat(joined.error()).as("step 3: " + joined.text()).isFalse();
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "gate", "app",
                gateCode)).error()).as("step 3: the second app").isFalse();
            assertRefused(admin.call("network_app_set", Map.of("network", networkCode, "label", "again", "app",
                webCode)), "step 3: an app twice", "is already on network");
            String webAddress = state.gateway().replaceAll("\\.1$", ".10");
            String gateAddress = state.gateway().replaceAll("\\.1$", ".11");
            Row webMember = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(networkId, web));
            assertThat((Object) webMember.get(NetworkMemberModel.ADDRESS)).as("step 3: the first member address")
                .isEqualTo(webAddress);
            Row zone = Objects.requireNonNull(Models.get(DnsZoneModel.class).findByOrigin(OwnNetworks.ending()),
                "step 3: the inside zone");
            assertThat((Object) zone.get(DnsZoneModel.INSIDE_ONLY)).as("step 3: answered inside only").isEqualTo(true);
            assertThat(records(zone, name)).as("step 3: one name per app, at its address")
                .containsEntry("web." + name, webAddress).containsEntry("gate." + name, gateAddress).hasSize(2);
            assertThat(machine.applied).as("step 3: a join alone writes nothing to the machine").isEmpty();
            assertThat(OwnNetworks.cardsFor(web)).as("step 3: web starts with its card").hasSize(1);
            assertThat(machine.applied).as("step 3: the machine got the network with its apps").isNotEmpty();
            assertThat(machine.last().members()).as("step 3: both apps").hasSize(2);
            assertThat(machine.last().forwardRules()).as("step 3: None leaves nowhere")
                .contains("iifname \"" + state.bridge() + "\" drop");

            // 4. The way out through an app: the web app takes the network's way out, so it is no gateway; the gate
            //    keeps its own and becomes one; the machine then routes everything leaving to it, and the gate can
            //    neither take the network's way out nor leave while it is the way out.
            assertThat(admin.call("network_app_set", Map.of("network", networkCode, "label", "web",
                "takes_way_out", true)).error()).as("step 4: the web app takes the way out").isFalse();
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

            // 5. A read of the network says its apps by name and address; a list names them by their network.
            String read = admin.call("read", Map.of("codes", List.of(networkCode))).text();
            assertThat(read).as("step 5: the read").contains("names under")
                .contains("web." + name + "." + OwnNetworks.ending() + " at " + webAddress)
                .contains("gate." + name + "." + OwnNetworks.ending() + " at " + gateAddress
                    + " (keeps its own way out)");
            assertThat(admin.call("list", Map.of("kind", "network_app", "of", networkCode)).text())
                .as("step 5: the list").contains("web").contains("gate").contains(gateAddress);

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

            // 6b. A member is bound to the network's machine: moving it to another server is refused in words
            //     naming the network, as an app link is.
            Microcopy bound = InstanceMigrations.machineBoundRefusal(Objects.requireNonNull(
                Models.get(InstanceModel.class).findById(web)));
            assertThat(bound).as("step 6b: the move is refused").isNotNull();
            assertThat(bound.key()).as("step 6b: by the network's own words").isEqualTo("migrate_network_member");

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
                    + name + "." + OwnNetworks.ending() + " at " + spareAddress + " when it next restarts.");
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
            assertThat(records(zone, name)).as("step 8: its names").isEmpty();
            assertThat(machine.removed).as("step 8: its machine's parts").containsExactly(networkId);
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            OwnNetworks.overrideForTest(null);
            local.restore();
        }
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

    /** @return an app of the fake image, removed at the end with its places on networks */
    private static int app(Deque<Runnable> cleanUp, String name) {
        int id = FakeApps.application(PREFIX + name, "v1");
        cleanUp.push(() -> {
            OwnNetworks.deleteForInstance(id);
            HardDeletes.byId(Models.get(InstanceModel.class), id);
        });
        return id;
    }

    private static void assertRefused(McpHttpSession.Answer answer, String step, String words) {
        assertThat(answer.error()).as(step + ": " + answer.text()).isTrue();
        assertThat(answer.text()).as(step + ": refused in words").contains(words);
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
        public synchronized void changeCard(int instanceId, @NonNull NetworkCard was, @Nullable NetworkCard now) {
            this.changed.add(new Change(instanceId, was, now));
        }

        synchronized OwnNetworkState last() {
            return this.applied.getLast();
        }
    }
}
