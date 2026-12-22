package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.cms.LocalNetworkParts;
import be.elevenways.hohenheim.server.cms.VpnOperations;
import be.elevenways.hohenheim.server.dns.DnsAudience;
import be.elevenways.hohenheim.server.dns.DnsForwarder;
import be.elevenways.hohenheim.server.dns.DnsResponder;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.docker.GatewayRole;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.network.LocalNetworkListener;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.proxy.ProxyReloadHooks;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.GuestCardRefused;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.task.KeepVpnWayIns;
import be.elevenways.hohenheim.server.task.PollVpnNames;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.server.vpn.NetbirdSubject;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.server.vpn.VpnDeviceNames;
import be.elevenways.hohenheim.server.vpn.VpnDnsListener;
import be.elevenways.hohenheim.server.vpn.VpnLanRoute;
import be.elevenways.hohenheim.server.vpn.VpnReaches;
import be.elevenways.hohenheim.server.vpn.VpnWayInKind;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.network.LocalNetworkWorld;
import be.elevenways.hohenheim.test.network.StillNetworkMachine;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.protoblast.common.util.Cleanups;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.history.ActionModel;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.orm.command.Commands;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.assertj.core.api.ThrowableAssert;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Flags;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.Section;
import org.xbill.DNS.SimpleResolver;
import org.xbill.DNS.Type;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static be.elevenways.hohenheim.test.FakeNetbird.object;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;

/**
 * The one VPN connection and the tools that replace mcp-netbird, against a NetBird in this process answering the
 * shapes NetBird's API documents: a save with a refused token stores nothing, an accepted one keeps the address, the
 * token encrypted and what the VPN answered; the Settings tab draws it; then every subject is read, made, changed by
 * the given values alone over the object as it stands, and deleted through the VPN's own API, each change an
 * operator's activity, a setup key never made and its key never shown, a refusal said in the VPN's words, and a token
 * the VPN stops accepting said on the connection from then on. A second journey has a server route its local network
 * into the VPN through its helper, fail and retry only after its wait, move to another server while the first cannot
 * be reached, and be taken back, also while the VPN refuses the token, writing nothing while it is off; then move to
 * the install's own server (row "local", as on every install) while another install holds the range, through a
 * resource name another network holds and the null NetBird answers for a network without resources, to the end. A third
 * journey switches on sending questions for the sites to Hohenheim (board FO162 screen 4): off it reads, writes and
 * says nothing new over five minutes of tasks; on, one group of Hohenheim's names exactly the sites of a reached local
 * network an operator's own group does not take, passes on the names under them it does not hold without a circle,
 * follows a site added and removed, writes nothing from a list it cannot trust, is made again only after its id
 * answers 404, and is deleted by its id when switched off, on the master alone. A fourth journey chooses what a
 * network's apps reach over the VPN, beside and without its tick, until each part is taken away by id.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class VpnConnectionJourneyTest extends HohenheimHttpTestBase {

    @BeforeEach
    @AfterEach
    void forgetTheConnection() {
        Row stored = Models.get(VpnConnectionModel.class).findById(VpnConnectionModel.SINGLETON_ID);
        if (stored != null) Models.get(VpnConnectionModel.class).delete(stored);
    }

    @Test
    void anOperatorConnectsTheVpnAndRunsItByToolsAlone() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(server, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");

        // 1. The tools are the assistant's; nothing is connected yet, and a subject's read says so.
        assertThat(admin.toolNames()).as("step 1: the tools").contains("vpn_connection_set", "vpn_connection_test",
            "vpn_read", "vpn_set", "vpn_delete");
        McpHttpSession.Answer none = admin.call("vpn_read", Map.of("about", "connection"));
        assertThat(none.text()).as("step 1: " + none.text()).contains("No VPN is connected yet");

        try (FakeNetbird vpn = FakeNetbird.start()) {
            // 2. A token the VPN refuses is refused in its words, a plain http address before anything is sent, and
            //    nothing is stored.
            McpHttpSession.Answer refused = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "token", "nbp_wrong"));
            assertThat(refused.error()).as("step 2: " + refused.text()).isTrue();
            assertThat(refused.text()).as("step 2: why").contains("The VPN refused the token (token invalid).");
            McpHttpSession.Answer clear = admin.call("vpn_connection_set", Map.of("address",
                "http://" + FakeNetbird.HOST + ":33073", "token", FakeNetbird.TOKEN));
            assertThat(clear.error()).as("step 2: " + clear.text()).isTrue();
            assertThat(clear.text()).as("step 2: plain http never carries the token")
                .contains("must start with https://");
            assertThat(vpn.requests()).as("step 2: nothing asked over http").hasSize(1);
            assertThat(Models.get(VpnConnectionModel.class).findById(VpnConnectionModel.SINGLETON_ID))
                .as("step 2: nothing stored").isNull();

            // 3. The token it accepts: the save asked the VPN with it, keeps the address, when it answered and how
            //    many devices it knew; the token is ciphertext at rest and in no answer.
            McpHttpSession.Answer saved = admin.call("vpn_connection_set", Map.of("address",
                FakeNetbird.ADDRESS + "/api/", "token", FakeNetbird.TOKEN));
            assertThat(saved.error()).as("step 3: " + saved.text()).isFalse();
            assertThat(saved.text()).as("step 3: the answer")
                .contains("Saved: the VPN at vpn.example.test answered and knows 2 devices.")
                .doesNotContain(FakeNetbird.TOKEN);
            assertThat(vpn.last("GET", "/peers").authorization()).as("step 3: the API's token scheme")
                .isEqualTo("Token " + FakeNetbird.TOKEN);
            Row row = Models.get(VpnConnectionModel.class).findById(VpnConnectionModel.SINGLETON_ID);
            assertThat((String) row.get(VpnConnectionModel.ADDRESS)).as("step 3: the address, without /api")
                .isEqualTo(FakeNetbird.ADDRESS);
            assertThat((Integer) row.get(VpnConnectionModel.DEVICES)).as("step 3: the devices").isEqualTo(2);
            assertThat(row.get(VpnConnectionModel.ANSWERED_AT)).as("step 3: when it answered").isNotNull();
            assertThat(row.get(VpnConnectionModel.TOKEN_SET_AT)).as("step 3: when the token was set").isNotNull();
            assertThat((String) row.get(VpnConnectionModel.ACCESS_TOKEN)).as("step 3: usable")
                .isEqualTo(FakeNetbird.TOKEN);
            Object atRest = Models.get(VpnConnectionModel.class).getResolvedDatasource().unwrap(SqlDatasource.class)
                .rawQuery("SELECT access_token AS t FROM vpn_connections").get(0).get("t");
            assertThat(String.valueOf(atRest)).as("step 3: ciphertext at rest").doesNotContain(FakeNetbird.TOKEN);

            // 4. Saved again without a token, the stored one stays for the same address.
            McpHttpSession.Answer kept = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS));
            assertThat(kept.error()).as("step 4: " + kept.text()).isFalse();
            assertThat(vpn.last("GET", "/peers").authorization()).as("step 4: the stored token asked")
                .isEqualTo("Token " + FakeNetbird.TOKEN);

            // 5. The Settings tab draws the form, its switches for the private names and for opening networks off,
            //    what the last asking found and the way to the VPN's panel; never the token. The read and the test say
            //    the same.
            String page = adminGet(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.VPN).toUrl()).body();
            assertThat(page).as("step 5: the tab").contains("Address of the VPN").contains("Test the connection")
                .contains(FakeNetbird.ADDRESS).contains("It last answered on").contains("knew 2 devices then")
                .contains("stay in the VPN").contains("Send private-name questions to Hohenheim")
                .contains("Private-name questions are not sent to Hohenheim").contains("Open networks to the VPN")
                .contains("Networks are not opened to the VPN: a network ticked Reachable over the VPN writes nothing"
                    + " to it.").doesNotContain(FakeNetbird.TOKEN);
            McpHttpSession.Answer read = admin.call("vpn_read", Map.of("about", "connection"));
            assertThat(read.text()).as("step 5: " + read.text()).contains("The VPN at " + FakeNetbird.ADDRESS + ".")
                .contains("knew 2 devices then").contains("nothing is written to the VPN")
                .doesNotContain(FakeNetbird.TOKEN);
            McpHttpSession.Answer tested = admin.call("vpn_connection_test", Map.of());
            assertThat(tested.text()).as("step 5: " + tested.text())
                .contains("The VPN at vpn.example.test answered and knows 2 devices.");

            // 6. Lists and reads name NetBird's facts; a reference reads by its name and id.
            McpHttpSession.Answer peers = admin.call("vpn_read", Map.of("about", "peer"));
            assertThat(peers.text()).as("step 6: " + peers.text()).contains("List of device in the VPN, 2 in all:")
                .contains(FakeNetbird.PEER_ONE + ": name=lambik-laptop; ip=100.92.0.1; connected=true")
                .contains(FakeNetbird.PEER_TWO + ": name=kumulus-phone");
            McpHttpSession.Answer one = admin.call("vpn_read", Map.of("about", "peer", "id", FakeNetbird.PEER_ONE));
            assertThat(one.text()).as("step 6: " + one.text()).contains("groups: [All (" + FakeNetbird.GROUP_ALL + ")]")
                .contains("ssh_enabled: false");
            McpHttpSession.Answer key = admin.call("vpn_read", Map.of("about", "setup_key",
                "id", FakeNetbird.SETUP_KEY));
            assertThat(key.text()).as("step 6: a setup key without its key " + key.text()).contains("name: Servers")
                .doesNotContain(FakeNetbird.SETUP_KEY_SECRET).doesNotContain("key: ");

            // 7. A change sends NetBird's whole request: the object as it stands, the given values replaced, a
            //    reference as its id, a member NetBird keeps itself (a device's address) never sent back unasked,
            //    an optional flag (approval) sent as held so it is never switched off by leaving it out.
            McpHttpSession.Answer renamed = admin.call("vpn_set", Map.of("about", "peer", "id", FakeNetbird.PEER_ONE,
                "name", "lambik-desk", "ssh_enabled", true));
            assertThat(renamed.text()).as("step 7: " + renamed.text())
                .contains("Changed the device " + FakeNetbird.PEER_ONE + ": name, ssh_enabled.");
            assertThat(vpn.last("PUT", "/peers/" + FakeNetbird.PEER_ONE).body()).as("step 7: the PeerRequest")
                .isEqualTo(Map.of("name", "lambik-desk", "ssh_enabled", true, "login_expiration_enabled", true,
                    "inactivity_expiration_enabled", false, "approval_required", false));
            McpHttpSession.Answer off = admin.call("vpn_set", Map.of("about", "policy", "id", FakeNetbird.POLICY,
                "enabled", false));
            assertThat(off.error()).as("step 7: " + off.text()).isFalse();
            assertThat(vpn.last("PUT", "/policies/" + FakeNetbird.POLICY).body()).as("step 7: the policy's rules")
                .isEqualTo(Map.of("name", "Default", "description", "This is a default rule", "enabled", false,
                    "source_posture_checks", List.of(), "rules", List.of(object("id", FakeNetbird.POLICY,
                        "name", "Default", "description", "This is a default rule", "enabled", true,
                        "action", "accept", "bidirectional", true, "protocol", "all", "ports", List.of(),
                        "sources", List.of(FakeNetbird.GROUP_ALL), "destinations", List.of(FakeNetbird.GROUP_ALL)))));

            // 8. A make: refused naming what it needs, then made with exactly what was given; a device and a setup
            //    key are never made here.
            McpHttpSession.Answer unnamed = admin.call("vpn_set", Map.of("about", "group",
                "peers", List.of(FakeNetbird.PEER_TWO)));
            assertThat(unnamed.error()).as("step 8: " + unnamed.text()).isTrue();
            assertThat(unnamed.text()).as("step 8: what it needs").contains("To make a group, give name.");
            McpHttpSession.Answer group = admin.call("vpn_set", Map.of("about", "group", "name", "Ops",
                "peers", List.of(FakeNetbird.PEER_TWO)));
            assertThat(group.text()).as("step 8: " + group.text()).contains("Made the group cs1new");
            assertThat(vpn.last("POST", "/groups").body()).as("step 8: the GroupRequest")
                .isEqualTo(Map.of("name", "Ops", "peers", List.of(FakeNetbird.PEER_TWO)));
            String made = group.text().substring(group.text().indexOf("cs1new"), group.text().indexOf("cs1new") + 20);
            McpHttpSession.Answer members = admin.call("vpn_set", Map.of("about", "group", "id", made,
                "peers", List.of(FakeNetbird.PEER_ONE)));
            assertThat(members.error()).as("step 8: " + members.text()).isFalse();
            assertThat(admin.call("vpn_read", Map.of("about", "group", "id", made)).text())
                .contains("peers: [lambik-desk (" + FakeNetbird.PEER_ONE + ")]");
            McpHttpSession.Answer keyMade = admin.call("vpn_set", Map.of("about", "setup_key", "revoked", false,
                "auto_groups", List.of(made)));
            assertThat(keyMade.error()).as("step 8: " + keyMade.text()).isTrue();
            assertThat(keyMade.text()).as("step 8: a setup key").contains("A setup key is made in the VPN's own panel");

            // 9. A network's resources and routers live in it: refused without it, read in it, every router at once.
            McpHttpSession.Answer homeless = admin.call("vpn_read", Map.of("about", "network_resource"));
            assertThat(homeless.error()).as("step 9: " + homeless.text()).isTrue();
            assertThat(homeless.text()).as("step 9: names its argument").contains("in_network");
            McpHttpSession.Answer resources = admin.call("vpn_read", Map.of("about", "network_resource",
                "in_network", FakeNetbird.NETWORK));
            assertThat(resources.text()).as("step 9: " + resources.text())
                .contains(FakeNetbird.RESOURCE + ": name=Office LAN; address=192.168.10.0/24; type=subnet");
            McpHttpSession.Answer routers = admin.call("vpn_read", Map.of("about", "network_router"));
            assertThat(routers.text()).as("step 9: " + routers.text()).contains(FakeNetbird.ROUTER + ": peer="
                + FakeNetbird.PEER_ONE);
            assertThat(vpn.last("GET", "/networks/routers")).as("step 9: every network's routers").isNotNull();
            String resourcesPath = "/networks/" + FakeNetbird.NETWORK + "/resources";
            vpn.remove(resourcesPath, FakeNetbird.RESOURCE);
            McpHttpSession.Answer empty = admin.call("vpn_read", Map.of("about", "network_resource",
                "in_network", FakeNetbird.NETWORK));
            assertThat(empty.text()).as("step 9: nil resources are an empty list").contains("0 in all");
            vpn.answerInstead(resourcesPath, null);
            assertThat(admin.call("vpn_read", Map.of("about", "network_resource", "in_network", FakeNetbird.NETWORK))
                .error()).as("step 9: a blank resource list is not JSON null").isTrue();
            vpn.answerTruly(resourcesPath);

            // 10. The DNS settings, one object without an id, changed by the value given; the argument has its own
            //    name, the request NetBird's.
            McpHttpSession.Answer dns = admin.call("vpn_set", Map.of("about", "dns_settings",
                "dns_unmanaged_groups", List.of(FakeNetbird.GROUP_ALL)));
            assertThat(dns.text()).as("step 10: " + dns.text())
                .contains("Changed the VPN's DNS settings: dns_unmanaged_groups.");
            assertThat(vpn.last("PUT", "/dns/settings").body()).as("step 10: the DNSSettings")
                .isEqualTo(Map.of("disabled_management_groups", List.of(FakeNetbird.GROUP_ALL)));
            assertThat(admin.call("vpn_read", Map.of("about", "dns_settings")).text())
                .contains("disabled_management_groups: [" + FakeNetbird.GROUP_ALL + "]");

            // 11. NetBird's own refusal is said in its words.
            McpHttpSession.Answer badRoute = admin.call("vpn_set", Map.of("about", "route", "description", "lan",
                "route_name", "lan", "enabled", true, "network", "bad", "metric", 9999, "masquerade", true,
                "groups", List.of(FakeNetbird.GROUP_ALL), "keep_route", false, "peer", FakeNetbird.PEER_ONE));
            assertThat(badRoute.error()).as("step 11: " + badRoute.text()).isTrue();
            assertThat(badRoute.text()).as("step 11: its words").contains("The VPN refused it: invalid Prefix");

            // 12. A delete, and every change by tool is the operator's activity.
            McpHttpSession.Answer deleted = admin.call("vpn_delete", Map.of("about", "group", "id", made));
            assertThat(deleted.text()).as("step 12: " + deleted.text()).contains("Deleted the group " + made + ".");
            assertThat(vpn.held("/groups", made)).as("step 12: gone from the VPN").isNull();
            Row action = new ActionModel(Models.get(VpnConnectionModel.class).getResolvedDatasource()).find()
                .noCache().where(ActionModel.COMMAND_TYPE.eq("hohenheim:vpn_group_delete")).first();
            assertThat(action).as("step 12: an activity line of the delete").isNotNull();
            assertThat(String.valueOf((Object) action.get(ActionModel.ACTOR))).as("step 12: the operator's")
                .isEqualTo(String.valueOf((Object) TenantConduits.operatorUser().get(UserModel.ID)));

            // 13. Something that is not NetBird answering 200 is said in words; a change sends nothing over it.
            vpn.answerAsSomethingElse(true);
            McpHttpSession.Answer other = admin.call("vpn_set", Map.of("about", "network",
                "id", FakeNetbird.NETWORK, "name", "Elsewhere"));
            assertThat(other.error()).as("step 13: " + other.text()).isTrue();
            assertThat(other.text()).as("step 13: its words")
                .contains("The address answered with something that is not NetBird");
            assertThat(vpn.requests()).as("step 13: no change sent")
                .noneMatch(request -> request.method().equals("PUT") && request.path().startsWith("/networks"));
            vpn.answerAsSomethingElse(false);

            // 13b. A partial list, an invalid member or a different object gives no answer, even with HTTP 200.
            vpn.replyOnce("GET", "/peers", 206, List.of());
            assertThat(admin.call("vpn_connection_test", Map.of()).error()).isTrue();
            assertThat((Integer) stored().get(VpnConnectionModel.DEVICES)).isEqualTo(2);
            for (Object wrong : List.of(Map.of(), List.of("peer"), List.of(Map.of("name", "lost id")))) {
                vpn.replyOnce("GET", "/peers", 200, wrong);
                assertThat(admin.call("vpn_read", Map.of("about", "peer")).error()).as("step 13b: " + wrong).isTrue();
            }
            // Extra, unknown fields and a count that disagrees with the list are NetBird's business: only a missing
            // field Hohenheim reads refuses an answer.
            vpn.replyOnce("GET", "/groups", 200, List.of(FakeNetbird.object("id", FakeNetbird.GROUP_ALL, "name", "All",
                "peers", List.of(), "peers_count", 9, "a_field_netbird_added_later", true)));
            McpHttpSession.Answer extra = admin.call("vpn_read", Map.of("about", "group"));
            assertThat(extra.error()).as("step 13b: THE ASSERTION, " + extra.text()).isFalse();
            vpn.replyOnce("GET", "/dns/settings", 200, List.of());
            assertThat(admin.call("vpn_read", Map.of("about", "dns_settings")).error()).isTrue();
            String peerPath = "/peers/" + FakeNetbird.PEER_ONE;
            vpn.replyOnce("GET", peerPath, 200, vpn.held("/peers", FakeNetbird.PEER_TWO));
            assertThat(admin.call("vpn_read", Map.of("about", "peer", "id", FakeNetbird.PEER_ONE)).error()).isTrue();

            // 13c. The provider did write. Its lost or unfinished acknowledgement cannot justify another write.
            int before = vpn.requests().size();
            vpn.replyOnce("POST", "/groups", 200, Map.of("name", "Unconfirmed", "peers", List.of()));
            McpHttpSession.Answer lost = admin.call("vpn_set", Map.of("about", "group", "name", "Unconfirmed"));
            assertThat(lost.error()).isTrue();
            assertThat(lost.text()).contains("Check the VPN before trying again").doesNotContain("Made the group");
            assertThat(vpn.heldIn("/groups")).filteredOn(item -> "Unconfirmed".equals(item.get("name"))).hasSize(1);
            vpn.replyOnce("PUT", peerPath, 202, vpn.held("/peers", FakeNetbird.PEER_ONE));
            McpHttpSession.Answer accepted = admin.call("vpn_set", Map.of("about", "peer", "id", FakeNetbird.PEER_ONE,
                "name", "pending"));
            assertThat(accepted.error()).isTrue();
            assertThat(accepted.text()).contains("Check the VPN before trying again");
            assertThat(writes(vpn, before)).containsExactly("POST /groups", "PUT " + peerPath);

            // 13d. A lost response stays unconfirmed on replay of the same invocation, without another POST.
            var invocation = Uuids.v7();
            var create = VpnOperations.sets().get(NetbirdSubject.GROUP);
            vpn.replyOnce("POST", "/groups", 502, null);
            int sent = vpn.requests().size();
            for (int delivery = 0; delivery < 2; delivery++) {
                assertThatThrownBy(() -> OperationPipeline.invoke(OperationRequest.of(create,
                        CmsPlacementSurface.ADMIN_ACTION).invocation(invocation).caller(TenantConduits.operator())
                    .form(Map.of("name", "Lost reply"))))
                    .isInstanceOfSatisfying(DomainRefusal.class, refusal -> {
                        assertThat(refusal.is(ZenitRefusalReason.OUTCOME_UNKNOWN)).isTrue();
                        assertThat(MicrocopyText.say(refusal.shown(), LocaleChain.ofTags("nl")))
                            .contains("Controleer het VPN");
                    });
            }
            assertThat(writes(vpn, sent)).containsExactly("POST /groups");

            // 14. The VPN stops accepting the token: a call says so, the connection says since when, and the Settings
            //     tab leads with board FO154 screen 6's alert: since when, and what stays and what waits.
            vpn.accept("nbp_rotated");
            McpHttpSession.Answer rejected = admin.call("vpn_read", Map.of("about", "group"));
            assertThat(rejected.error()).as("step 14: " + rejected.text()).isTrue();
            assertThat(rejected.text()).as("step 14: why").contains("The VPN refused the token");
            McpHttpSession.Answer since = admin.call("vpn_read", Map.of("about", "connection"));
            assertThat(since.text()).as("step 14: " + since.text()).contains("The VPN has refused the token since")
                .contains("Names are answered as they were. Until a token is accepted, Hohenheim cannot read who"
                    + " reaches a network or name a new device, and no network can be made reachable or closed.");
            String refusedPage = adminGet(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.VPN).toUrl()).body();
            assertThat(refusedPage).as("step 14: the alert").contains("data-hh-vpn-refused")
                .contains("The VPN has refused the token since").contains("no network can be made reachable or closed")
                .contains("Kept encrypted. With it Hohenheim adds its own way in and its own rules for names");
        }
    }

    @Test
    void aDifferentVpnNeedsItsOwnConsentEvenWhenItsIdsOverlap() throws Exception {
        String otherHost = "second-vpn.example.test";
        String other = "https://" + otherHost + ":33073";
        String lab = "swap-" + McpCalls.letters();
        Secret token = Secret.of(FakeNetbird.TOKEN);
        String privateId = "cs1nsg00000000000001";
        String siteId = "cs1nsg00000000000002";
        try (FakeNetbird first = FakeNetbird.start(); FakeNetbird second = FakeNetbird.start(otherHost)) {
            // 1. Both providers use the same ids. Only the first provider granted us these objects.
            Secret secondToken = Secret.of(FakeNetbird.TOKEN + "2");
            second.accept(secondToken.reveal());
            PrivateNamesWorld.network(lab, "desk");
            for (FakeNetbird vpn : List.of(first, second)) {
                vpn.hold("/dns/nameservers", object("id", privateId, "name", "Private"));
                vpn.hold("/dns/nameservers", object("id", siteId, "name", "Sites"));
            }
            // Same-provider outages retain its names, even though no fresh list could be read.
            first.addPeer("cs1peeroldvpn0000001", "old-vpn-only", "100.81.0.17");
            VpnConnections.save(FakeNetbird.ADDRESS, token, false, false);
            VpnDeviceNames.poll();
            assertThat(VpnDeviceNames.isDevice("old-vpn-only")).isTrue();
            first.accept("rotated");
            assertThat(Objects.requireNonNull(VpnDeviceNames.poll()).key()).isEqualTo("vpn_poll_failed");
            assertThat(VpnDeviceNames.isDevice("old-vpn-only")).isTrue();
            first.accept(FakeNetbird.TOKEN);
            VpnConnections.save(FakeNetbird.ADDRESS, token, true, true, null, true);
            settle();
            NetworkModel networks = Models.get(NetworkModel.class);
            int networkId = networks.findFirst(NetworkModel.NAME, lab).get(NetworkModel.ID);
            networks.find().where(NetworkModel.ID.eq(networkId)).assign(NetworkModel.VPN, true)
                .assign(NetworkModel.VPN_NETWORK, FakeNetbird.NETWORK).updateAll();
            VpnConnectionModel connections = Models.get(VpnConnectionModel.class);
            connections.find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID))
                .assign(VpnConnectionModel.NAMESERVER_GROUP, privateId)
                .assign(VpnConnectionModel.SITE_NAMESERVER_GROUP, siteId).updateAll();

            // 2. A route obligation appears after the initial check but before the new VPN answers.
            second.duringNextPeers(ExecutionContext.wrap(() -> {
                connections.find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID))
                    .assign(VpnConnectionModel.LAN_LEFT, "7").updateAll();
            }));
            assertThatThrownBy(() -> VpnConnections.save(other, secondToken, null, null))
                .isInstanceOfSatisfying(Violations.class, failure ->
                    assertThat(failure.all().getFirst().message().key()).isEqualTo("vpn_lan_address_locked"));
            assertThat(VpnConnections.nameserverGroup()).isEqualTo(privateId);
            connections.find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID))
                .assign(VpnConnectionModel.LAN_LEFT, null).updateAll();

            // 3. The old panel submits every switch on. A same-address save still in flight cannot undo the swap.
            String reviewed = VpnConnections.revision(stored());
            String oldForm = adminGet(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.VPN).toUrl()).body();
            assertThat(oldForm).contains("connection_revision", reviewed).doesNotContain(FakeNetbird.TOKEN);
            AtomicReference<Microcopy> replacement = new AtomicReference<>();
            first.duringNextPeers(ExecutionContext.wrap(() -> {
                replacement.set(VpnConnections.save(other, secondToken, true, true,
                    new VpnLanRoute.Choice(true, "old-router", null, null), true));
            }));
            assertThatThrownBy(() -> VpnConnections.save(FakeNetbird.ADDRESS, null, false, false, null, false))
                .isInstanceOfSatisfying(Violations.class, failure ->
                    assertThat(failure.all().getFirst().message().key()).isEqualTo("vpn_connection_changed"));
            Microcopy saved = Objects.requireNonNull(replacement.get());
            assertThat(MicrocopyText.say(saved)).contains("Outgoing changes are off", "previous VPN",
                FakeNetbird.ADDRESS);
            assertThat(MicrocopyText.say(saved, LocaleChain.ofTags("nl"))).contains("vorige VPN");
            assertThat((String) stored().get(VpnConnectionModel.ADDRESS)).isEqualTo(other);
            // A second tab submits the same replacement after the first one finished. Reject before asking it.
            int exchanges = second.requests().size();
            var stale = Uuids.v7();
            assertThatThrownBy(() -> OperationPipeline.invoke(OperationRequest.of(VpnOperations.CONNECTION_SET,
                    CmsPlacementSurface.ADMIN_ACTION).invocation(stale).caller(TenantConduits.operator()).form(Map.of(
                        "connection_revision", reviewed, "address", other, "token", secondToken.reveal(),
                        "send_private_names", true, "open_networks", true, "send_site_names", true))))
                .isInstanceOfSatisfying(Violations.class, failure ->
                    assertThat(failure.all().getFirst().message().key()).isEqualTo("vpn_connection_changed"));
            assertThat(second.requests()).hasSize(exchanges);
            assertThat(Commands.receiptKept(OperationPipeline.commandDatasource(VpnOperations.CONNECTION_SET), stale))
                .as("step 3: stale consent never claimed a write").isFalse();
            second.accept("rotated");
            assertThat(Objects.requireNonNull(VpnDeviceNames.poll()).key()).isEqualTo("vpn_poll_failed");
            assertThat(VpnDeviceNames.isDevice("old-vpn-only")).isFalse();
            second.accept(secondToken.reveal());
            assertThat(VpnConnections.nameserverGroup()).isNull();
            assertThat(VpnConnections.siteNameserverGroup()).isNull();
            assertThat(VpnConnections.sendsPrivateNames()).isFalse();
            assertThat(VpnConnections.sendsSiteNames()).isFalse();
            assertThat(VpnWayIns.opensNetworks()).isFalse();
            Row network = networks.findById(networkId);
            assertThat((Boolean) network.get(NetworkModel.VPN)).isTrue();
            assertThat((String) network.get(NetworkModel.VPN_NETWORK)).isNull();
            VpnWayIns.keepAll();
            PrivateNamesWorld.removeNetwork(lab);
            settle();
            assertThat(writes(first, 0)).isEmpty();
            assertThat(writes(second, 0)).isEmpty();
            assertThat(second.held("/networks", FakeNetbird.NETWORK)).isNotNull();

            // 4. A separate opt-in survives a normalized address and the same credential.
            String fresh = VpnConnections.revision(stored());
            assertThat(adminGet(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.VPN).toUrl()).body())
                .contains(fresh).doesNotContain(reviewed);
            OperationPipeline.invoke(OperationRequest.of(VpnOperations.CONNECTION_SET, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).form(Map.of("connection_revision", fresh, "address", other,
                    "send_private_names", true, "open_networks", true, "send_site_names", true)));
            settle();
            VpnConnections.save(other + "/api/", Secret.of(" " + secondToken.reveal() + " "), null, null);
            settle();
            assertThat(VpnConnections.sendsPrivateNames()).isTrue();
            assertThat(VpnConnections.sendsSiteNames()).isTrue();
            assertThat(VpnWayIns.opensNetworks()).isTrue();

            // 5. A new token at the SAME address is the same provider: nothing is switched off, forgotten or orphaned,
            //    and an expired token is replaced even while a LAN route stands.
            connections.find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID))
                .assign(VpnConnectionModel.NAMESERVER_GROUP, privateId)
                .assign(VpnConnectionModel.SITE_NAMESERVER_GROUP, siteId)
                .assign(VpnConnectionModel.LAN_LEFT, "7").updateAll();
            second.accept(FakeNetbird.TOKEN);
            Microcopy renewed = VpnConnections.save(other, token, null, null);
            assertThat(MicrocopyText.say(renewed)).as("step 5: THE ASSERTION, saved as the same VPN")
                .doesNotContain("Outgoing changes are off", "previous VPN");
            assertThat((String) stored().get(VpnConnectionModel.ACCESS_TOKEN)).as("step 5: the new token is kept")
                .isEqualTo(FakeNetbird.TOKEN);
            assertThat(List.of(String.valueOf(VpnConnections.nameserverGroup()),
                    String.valueOf(VpnConnections.siteNameserverGroup())))
                .as("step 5: the groups Hohenheim made stay known").containsExactly(privateId, siteId);
            assertThat(List.of(VpnConnections.sendsPrivateNames(), VpnConnections.sendsSiteNames(),
                    VpnWayIns.opensNetworks())).as("step 5: every switch stays on").containsExactly(true, true, true);
            connections.find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID))
                .assign(VpnConnectionModel.LAN_LEFT, null).updateAll();
            VpnWayIns.keepAll();
            assertThat(second.held("/dns/nameservers", privateId)).isNotNull();

            // 6. The same token at another address is still a replacement, which leaves the groups it made behind.
            second.duringNextPeers(ExecutionContext.wrap(() ->
                replacement.set(VpnConnections.save(FakeNetbird.ADDRESS, token, null, null))));
            assertThat(MicrocopyText.say(VpnConnections.test())).contains(otherHost, "2 devices");
            assertThat((Integer) stored().get(VpnConnectionModel.DEVICES)).isEqualTo(3);
            assertThat(MicrocopyText.say(replacement.get())).contains("Outgoing changes are off", "previous VPN");
            assertThat(VpnConnections.sendsPrivateNames()).isFalse();
            assertThat(VpnConnections.sendsSiteNames()).isFalse();
            assertThat(VpnWayIns.opensNetworks()).isFalse();

            // 7. A poll finishing after replacement cannot publish names from the departed connection.
            first.duringNextPeers(ExecutionContext.wrap(() -> {
                VpnConnections.save(other, token, null, null);
            }));
            assertThat(VpnDeviceNames.pollRound().published()).isFalse();
            assertThat(VpnDeviceNames.isDevice("old-vpn-only")).isFalse();
            assertThat((Integer) stored().get(VpnConnectionModel.DEVICES)).isEqualTo(2);
        } finally {
            PrivateNamesWorld.removeNetwork(lab);
        }
    }

    @Test
    void aServerRoutesItsLocalNetworkIntoTheVpnFailingSafeUntilItIsTakenBack() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(server, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        String vpnPage = CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.VPN).toUrl();
        int kumulusId = HostFixtures.admittedDockerHost("vr1-kumulus", 4096);
        int merlinId = HostFixtures.admittedDockerHost("vr1-merlin", 4096);
        int olderId = HostFixtures.admittedDockerHost("vr1-older", 4096);
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        int ownId = HostModel.localHostId();
        String nameBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Cluster.NAME);
        List<String> asked = new CopyOnWriteArrayList<>();
        try (FakeNetbird vpn = FakeNetbird.start()) {
            vpn.hold("/groups", object("id", "cs1grpoffice00000001", "name", "Office", "peers", List.of(),
                "resources", List.of()));
            FakeRouter kumulus = new FakeRouter(vpn, "vr1-kumulus", "cs1peerkumulus000001", asked);
            FakeRouter merlin = new FakeRouter(vpn, "vr1-merlin", "cs1peermerlin0000001", asked);
            FakeRouter own = new FakeRouter(vpn, "local", "Kumulus", "hohenheim-kumulus", "cs1peerownkumulus001",
                asked);
            HostShell olderShell = (script, timeoutSeconds) -> {
                asked.add("vr1-older: " + script);
                return script.contains("echo answers") ? new HostShell.Result(0, "older\n")
                    : new HostShell.Result(1, "not answered here: " + script);
            };
            HostShell.SHELLS.install(row -> {
                Object id = row == null ? null : row.get(HostModel.ID);
                return Objects.equals(id, kumulusId) ? kumulus : Objects.equals(id, merlinId) ? merlin
                    : Objects.equals(id, olderId) ? olderShell : Objects.equals(id, ownId) ? own : real.of(row);
            });

            // 1. A stored connection routes no server: the page and the read say nothing is installed or written for
            //    it, a round asks no server and sends the VPN nothing but reads.
            McpHttpSession.Answer saved = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "token", FakeNetbird.TOKEN));
            assertThat(saved.error()).as("step 1: " + saved.text()).isFalse();
            settle();
            KeepVpnWayIns task = new KeepVpnWayIns();
            task.executor(new DefaultTaskContext(task));
            String off = "No server routes its local network into the VPN: nothing is installed or written for it.";
            assertThat(adminGet(vpnPage).body()).as("step 1: the page").contains(off)
                .contains("A server routes its local network into the VPN").contains("Groups that may reach it");
            assertThat(admin.call("vpn_read", Map.of("about", "connection")).text()).as("step 1: the read")
                .contains(off);
            assertThat(asked).as("step 1: no server asked").isEmpty();
            assertThat(vpn.requests()).as("step 1: only reads").allMatch(request -> request.method().equals("GET"));

            // 2. Each refused choice is said in words and stores nothing: a group the VPN lacks, its group of every
            //    device, ranges into loopback or NetBird's own range, a server that is none, the route without one.
            for (Map<String, Object> refusedChoice : List.<Map<String, Object>>of(
                    Map.of("lan_server", "vr1-kumulus", "lan_groups", "Nobody"),
                    Map.of("lan_server", "vr1-kumulus", "lan_groups", "All"),
                    Map.of("lan_server", "vr1-kumulus", "lan_ranges", "127.0.0.0/8"),
                    Map.of("lan_server", "vr1-kumulus", "lan_ranges", "100.64.1.0/24"),
                    Map.of("lan_server", "vr1-elsewhere"),
                    Map.of("lan_route", true))) {
                Map<String, Object> call = new LinkedHashMap<>(refusedChoice);
                call.put("address", FakeNetbird.ADDRESS);
                McpHttpSession.Answer refusal = admin.call("vpn_connection_set", call);
                assertThat(refusal.error()).as("step 2: " + refusedChoice + " refused: " + refusal.text()).isTrue();
            }
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_server",
                "vr1-kumulus", "lan_groups", "All")).text()).as("step 2: All in words")
                .contains("The group All holds every device of the VPN; choose a group.");
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_server",
                "vr1-kumulus", "lan_ranges", "100.64.1.0/24")).text()).as("step 2: NetBird's range in words")
                .contains("100.64.1.0/24 reaches into 100.64.0.0/10, which no route may lead to.");
            assertThat(stored().get(VpnConnectionModel.LAN_SERVER)).as("step 2: nothing stored").isNull();

            // 3. A server whose helper predates vpn-route: the round asks its helper, then makes nothing in the VPN,
            //    installs nothing and does not count the server as touched; the page says why.
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_server",
                "vr1-older")).error()).as("step 3: chosen").isFalse();
            settle();
            assertThat(asked).as("step 3: only its helper was asked").isNotEmpty()
                .allMatch(script -> script.startsWith("vr1-older: ") && script.contains("echo answers"));
            assertThat(vpn.requests()).as("step 3: nothing written").allMatch(request -> request.method().equals("GET"));
            assertThat(stored().get(VpnConnectionModel.LAN_HOST)).as("step 3: not touched").isNull();
            assertThat(adminGet(vpnPage).body()).as("step 3: the page says why")
                .contains("the privileged helper of vr1-older does not do this yet (version 22 is needed)")
                .contains("vr1-older is to route its own local network into the VPN");

            // 4. Kumulus, reachable by Office, whose client does not come up: it is recorded as touched before its
            //    client is installed, the objects and one key are made, the key goes on stdin alone, and the page says
            //    the client did not join, in words, with when it is tried again; no raw text of the helper is shown.
            kumulus.upFails = true;
            asked.clear();
            int before = vpn.requests().size();
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_server",
                "vr1-kumulus", "lan_groups", "Office")).error()).as("step 4: chosen").isFalse();
            settle();
            Row failed = stored();
            assertThat((Integer) failed.get(VpnConnectionModel.LAN_HOST)).as("step 4: kumulus touched")
                .isEqualTo(kumulusId);
            assertThat((String) failed.get(VpnConnectionModel.LAN_TROUBLE)).as("step 4: the trouble").isEqualTo("not_up");
            assertThat((Integer) failed.get(VpnConnectionModel.LAN_FAILURES)).as("step 4: one failure").isEqualTo(1);
            String group = failed.get(VpnConnectionModel.LAN_GROUP);
            String network = failed.get(VpnConnectionModel.LAN_NETWORK);
            String resource = failed.get(VpnConnectionModel.LAN_RESOURCES);
            String firstKey = failed.get(VpnConnectionModel.LAN_SETUP_KEY);
            assertThat(writes(vpn, before)).as("step 4: exactly these made").containsExactly("POST /groups",
                "POST /networks", "POST /networks/" + network + "/resources",
                "POST /networks/" + network + "/routers", "POST /policies", "POST /setup-keys");
            assertThat(vpn.held("/networks/" + network + "/resources", resource)).as("step 4: its own network")
                .containsEntry("address", "10.47.0.0/16");
            assertThat(Json.stringify(vpn.last("POST", "/networks/" + network + "/routers").body()))
                .as("step 4: the router").isEqualTo(Json.stringify(object("peer_groups", List.of(group),
                    "metric", 9999, "masquerade", true, "enabled", true)));
            assertThat(Json.stringify(vpn.last("POST", "/policies").body())).as("step 4: Office's rule")
                .isEqualTo(Json.stringify(object("name", "Hohenheim vr1-kumulus local network",
                    "description", "Kept by Hohenheim", "enabled", true, "rules", List.of(object(
                        "name", "Hohenheim vr1-kumulus local network", "enabled", true, "action", "accept",
                        "bidirectional", false, "protocol", "all", "sources", List.of("cs1grpoffice00000001"),
                        "destinationResource", object("id", resource, "type", "subnet"))))));
            assertThat(Json.stringify(vpn.last("POST", "/setup-keys").body()))
                .as("step 4: a one-off key of its group, never ephemeral").isEqualTo(Json.stringify(object(
                    "name", "Hohenheim vr1-kumulus local network router", "type", "one-off", "expires_in", 86400,
                    "auto_groups", List.of(group), "usage_limit", 1, "ephemeral", false)));
            String secret = String.valueOf(vpn.held("/setup-keys", firstKey).get("key"));
            assertThat(kumulus.keys).as("step 4: the key on stdin alone").containsExactly(secret + "\n");
            assertThat(asked).as("step 4: and in no argument").noneMatch(script -> script.contains(secret));
            assertThat(asked).as("step 4: probe, install, routes, then the enrollment")
                .anyMatch(script -> script.contains("echo answers"))
                .anyMatch(script -> script.contains("programs-install 'netbird'"))
                .anyMatch(script -> script.contains("cat /proc/net/route"))
                .filteredOn(script -> script.contains("vpn-route 'up'")).hasSize(1);
            assertThat(ProgramUses.VPN_LAN_ROUTE.neededOn(Models.get(HostModel.class).findById(kumulusId)))
                .as("step 4: kumulus's page lists the client among what it needs").contains(ServerPrograms.NETBIRD);
            String failedPage = adminGet(vpnPage).body();
            assertThat(failedPage).as("step 4: the page")
                .contains("vr1-kumulus is to route its own local network into the VPN; it has not joined the VPN yet.")
                .contains("the NetBird client on vr1-kumulus did not join the VPN; nothing else was changed there.")
                .contains("It is tried again from").doesNotContain("login failed");

            // 5. No key is made round after round: before its wait is over a round asks nothing and writes nothing;
            //    after it, the last key is deleted before the one new key is made.
            asked.clear();
            before = vpn.requests().size();
            task.executor(new DefaultTaskContext(task));
            assertThat(writes(vpn, before)).as("step 5: nothing written within the wait").isEmpty();
            assertThat(asked).as("step 5: no server asked within the wait").isEmpty();
            Now.setOffset(Duration.ofMinutes(2));
            assertThatThrownBy(() -> task.executor(new DefaultTaskContext(task)))
                .isInstanceOfSatisfying(Violations.class, failure -> assertThat(failure.all().getFirst().message().key())
                    .isEqualTo("vpn_lan_trouble_not_up"));
            assertThat(writes(vpn, before)).as("step 5: the last key deleted, then one made")
                .containsExactly("DELETE /setup-keys/" + firstKey, "POST /setup-keys");
            assertThat((Integer) stored().get(VpnConnectionModel.LAN_FAILURES)).as("step 5: two failures")
                .isEqualTo(2);
            assertThat(vpn.heldIn("/setup-keys")).as("step 5: one key of Hohenheim's out at a time")
                .filteredOn(key -> String.valueOf(key.get("name")).startsWith("Hohenheim")).hasSize(1);

            // 5b. The operator names the network: renamed in the VPN at once and kept. Renamed by hand in the VPN, the
            //     next round takes that name over and writes nothing back to it.
            before = vpn.requests().size();
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_name",
                "Loeckout")).error()).as("step 5b: named").isFalse();
            settle();
            assertThat(writes(vpn, before)).as("step 5b: renamed at once").contains("PUT /networks/" + network);
            assertThat(vpn.held("/networks", network)).as("step 5b: in the VPN").containsEntry("name", "Loeckout");
            assertThat((String) stored().get(VpnConnectionModel.LAN_NAME)).as("step 5b: kept").isEqualTo("Loeckout");
            vpn.held("/networks", network).put("name", "Home");
            before = vpn.requests().size();
            Now.setOffset(Duration.ofMinutes(6));
            assertThat(catchThrowable(() -> task.executor(new DefaultTaskContext(task))))
                .as("step 5b: the round, still not up")
                .isInstanceOfSatisfying(Violations.class, failure -> assertThat(failure.all().getFirst().message().key())
                    .isEqualTo("vpn_lan_trouble_not_up"));
            assertThat((String) stored().get(VpnConnectionModel.LAN_NAME)).as("step 5b: the VPN's name taken over")
                .isEqualTo("Home");
            assertThat(writes(vpn, before)).as("step 5b: never written back")
                .noneMatch(write -> write.startsWith("PUT /networks"));
            assertThat(vpn.held("/networks", network)).as("step 5b: as renamed by hand").containsEntry("name", "Home");

            // 6. Switched off after the failed enrollment: the objects and the key are deleted, the trouble line goes,
            //    and kumulus, touched, is taken down; a down whose removal fails is owed and said, its forwarding
            //    already put back, and the next round finishes it.
            kumulus.downFails = true;
            String secondKey = stored().get(VpnConnectionModel.LAN_SETUP_KEY);
            asked.clear();
            before = vpn.requests().size();
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_route", false))
                .error()).as("step 6: switched off").isFalse();
            settle();
            assertThat(deletes(vpn, before)).as("step 6: exactly what was made deleted")
                .containsExactly("/policies/" + failed.get(VpnConnectionModel.LAN_POLICIES), "/networks/" + network,
                    "/setup-keys/" + secondKey, "/groups/" + group);
            assertThat(asked).as("step 6: kumulus taken down").anyMatch(script -> script.contains("vpn-route 'down'"));
            assertThat(stored().get(VpnConnectionModel.LAN_LEFT)).as("step 6: its down owed")
                .isEqualTo(String.valueOf(kumulusId));
            assertThat(adminGet(vpnPage).body()).as("step 6: the page")
                .contains("vr1-kumulus still has to be taken down (the client and its forwarding off): the NetBird "
                    + "client could not be removed from vr1-kumulus; its forwarding is already as it was found.")
                .doesNotContain("Last trouble");
            assertThatThrownBy(() -> task.executor(new DefaultTaskContext(task)))
                .isInstanceOfSatisfying(Violations.class, failure -> assertThat(failure.all().getFirst().message().key())
                    .isEqualTo("vpn_lan_trouble_not_removed"));
            kumulus.downFails = false;
            task.executor(new DefaultTaskContext(task));
            Row offRow = stored();
            assertThat(offRow.get(VpnConnectionModel.LAN_LEFT)).as("step 6: nothing owed").isNull();
            assertThat(offRow.get(VpnConnectionModel.LAN_HOST)).as("step 6: nothing touched").isNull();
            assertThat(offRow.get(VpnConnectionModel.LAN_TROUBLE)).as("step 6: the trouble cleared").isNull();
            assertThat(adminGet(vpnPage).body()).as("step 6: off").contains(off);

            // 7. On again, its client coming up: the device seen in Hohenheim's group is kept by its id and the used
            //    key deleted; the page names the device; the up carried the range its forwarding is scoped to.
            kumulus.upFails = false;
            Now.setOffset(Duration.ZERO);
            asked.clear();
            before = vpn.requests().size();
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_route", true,
                "lan_server", "vr1-kumulus", "lan_groups", "Office")).error()).as("step 7: on").isFalse();
            settle();
            Row on = stored();
            assertThat((String) on.get(VpnConnectionModel.LAN_PEER)).as("step 7: the device by its id")
                .isEqualTo(kumulus.peerId);
            assertThat(on.get(VpnConnectionModel.LAN_SETUP_KEY)).as("step 7: the used key gone").isNull();
            assertThat((String) on.get(VpnConnectionModel.LAN_SCOPED)).as("step 7: scoped").isEqualTo("10.47.0.0/16");
            List<String> made = writes(vpn, before);
            assertThat(made).as("step 7: made, enrolled, then its used key deleted").hasSizeGreaterThan(2);
            assertThat(made.get(made.size() - 2)).as("step 7: the key made").isEqualTo("POST /setup-keys");
            assertThat(made.getLast()).as("step 7: then deleted").startsWith("DELETE /setup-keys/");
            assertThat(adminGet(vpnPage).body()).as("step 7: the page")
                .contains("vr1-kumulus routes its own local network into the VPN as the device hohenheim-vr1-kumulus.")
                .contains("Devices of the group Office may reach it.").doesNotContain("Last trouble");

            // 8. A steady round reads only and asks no server; another VPN address is refused while the route stands.
            asked.clear();
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            assertThat(writes(vpn, before)).as("step 8: only reads").isEmpty();
            assertThat(asked).as("step 8: no server asked").isEmpty();
            McpHttpSession.Answer moved = admin.call("vpn_connection_set", Map.of("address",
                "https://other.example.test", "token", FakeNetbird.TOKEN));
            assertThat(moved.error()).as("step 8: another VPN refused").isTrue();
            assertThat(moved.text()).as("step 8: why").contains("Switch the route of the local network off first");

            // 9. Moved to merlin while kumulus cannot be reached: kumulus's objects and device are deleted, merlin is
            //    enrolled with its own, and kumulus's down is owed and said, never blocking the move.
            kumulus.reachable = false;
            String kumulusNetwork = stored().get(VpnConnectionModel.LAN_NETWORK);
            before = vpn.requests().size();
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_server",
                "vr1-merlin", "lan_groups", "Office")).error()).as("step 9: moved").isFalse();
            settle();
            Row moving = stored();
            assertThat(deletes(vpn, before)).as("step 9: kumulus's network and device deleted")
                .contains("/networks/" + kumulusNetwork, "/peers/" + kumulus.peerId);
            assertThat((String) moving.get(VpnConnectionModel.LAN_PEER)).as("step 9: merlin enrolled")
                .isEqualTo(merlin.peerId);
            assertThat(moving.get(VpnConnectionModel.LAN_LEFT)).as("step 9: kumulus owes its down")
                .isEqualTo(String.valueOf(kumulusId));
            assertThat(adminGet(vpnPage).body()).as("step 9: the page")
                .contains("vr1-merlin routes its own local network into the VPN as the device hohenheim-vr1-merlin.")
                .contains("vr1-kumulus still has to be taken down (the client and its forwarding off): vr1-kumulus "
                    + "could not be reached or did not answer. It is tried again every round.");

            // 10. Reachable again, kumulus is taken down at the next round and the line goes.
            kumulus.reachable = true;
            asked.clear();
            VpnWayIns.keepAll();
            assertThat(asked).as("step 10: kumulus taken down").anyMatch(script ->
                script.startsWith("vr1-kumulus: ") && script.contains("vpn-route 'down'"));
            assertThat(stored().get(VpnConnectionModel.LAN_LEFT)).as("step 10: nothing owed").isNull();
            assertThat(adminGet(vpnPage).body()).as("step 10: the page").doesNotContain("still has to be taken down");

            // 11. The VPN stops accepting the token: switching off is still saved, merlin is taken down at once, and
            //     what was made in the VPN stays until the stored token is accepted again; then it is deleted.
            vpn.accept("nbp_rotated");
            VpnWayIns.keepAll();
            assertThat(stored().get(VpnConnectionModel.REFUSED_SINCE)).as("step 11: the refusal learned").isNotNull();
            asked.clear();
            before = vpn.requests().size();
            McpHttpSession.Answer offRefused = admin.call("vpn_connection_set", Map.of("address",
                FakeNetbird.ADDRESS, "lan_route", false));
            assertThat(offRefused.error()).as("step 11: off saved: " + offRefused.text()).isFalse();
            assertThat(offRefused.text()).as("step 11: said").contains("the server is taken down at once");
            settle();
            assertThat(asked).as("step 11: merlin taken down without a token").anyMatch(script ->
                script.startsWith("vr1-merlin: ") && script.contains("vpn-route 'down'"));
            assertThat(writes(vpn, before)).as("step 11: nothing written while refused").isEmpty();
            assertThat(adminGet(vpnPage).body()).as("step 11: the page").contains("What Hohenheim made in the VPN to "
                + "route a local network stays until the VPN accepts the stored token again; then it is deleted.");
            // A renewed token at the SAME address is the same VPN: saved while the route's objects are still owed,
            // never refused, and the cleanup goes on with it.
            McpHttpSession.Answer rotated = admin.call("vpn_connection_set", Map.of("address",
                FakeNetbird.ADDRESS, "token", "nbp_rotated"));
            assertThat(rotated.error()).as("step 11: THE ASSERTION, a renewed token is saved: " + rotated.text())
                .isFalse();
            vpn.accept(FakeNetbird.TOKEN);
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "token",
                FakeNetbird.TOKEN)).error()).as("step 11: the token accepted again").isFalse();
            settle();
            VpnWayIns.keepAll();
            Row done = stored();
            assertThat(VpnConnectionModel.lanMade().stream().map(field -> (Object) done.get(field)).toList())
                .as("step 11: no id kept").containsOnlyNulls();
            assertThat(deletes(vpn, before)).as("step 11: merlin's device deleted").contains("/peers/" + merlin.peerId);
            assertThat(vpn.held("/groups", "cs1grpoffice00000001")).as("step 11: Office stays").isNotNull();
            assertThat(vpn.held("/policies", FakeNetbird.POLICY)).as("step 11: the default rule stays").isNotNull();
            assertThat(adminGet(vpnPage).body()).as("step 11: off").contains(off);

            // 12. The route moves to this install's own server, named Kumulus, whose row is "local" as on Lambik, while
            //     Lambik's network holds 10.47.0.0/16 under the old name and another network a resource named
            //     "10.47.0.0/16 via Kumulus": the group and the network are made, the resource is refused and said in
            //     words naming that name; nothing of Lambik's is written.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, "Kumulus");
            String lambikNetwork = "cs1netlambik00000001";
            String lambikResources = "/networks/" + lambikNetwork + "/resources";
            vpn.hold("/networks", object("id", lambikNetwork, "name", "Hohenheim lambik local network",
                "routers", List.of(), "resources", List.of("cs1reslambik00000001")));
            vpn.hold(lambikResources, object("id", "cs1reslambik00000001", "type", "subnet", "name", "10.47.0.0/16",
                "address", "10.47.0.0/16", "enabled", true, "groups", List.of()));
            vpn.hold(lambikResources, object("id", "cs1ressquat000000001", "type", "subnet",
                "name", "10.47.0.0/16 via Kumulus", "address", "10.47.0.0/16", "enabled", true, "groups", List.of()));
            asked.clear();
            before = vpn.requests().size();
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_route", true,
                "lan_server", HostModel.LOCAL_HOST_NAME, "lan_groups", "Office", "lan_ranges", "10.47.0.0/16"))
                .error()).as("step 12: chosen").isFalse();
            settle();
            Row clashed = stored();
            String ownNetwork = clashed.get(VpnConnectionModel.LAN_NETWORK);
            assertThat((String) clashed.get(VpnConnectionModel.LAN_TROUBLE)).as("step 12: the trouble")
                .isEqualTo("name_taken");
            assertThat((String) clashed.get(VpnConnectionModel.LAN_TROUBLE_DETAIL)).as("step 12: the name")
                .isEqualTo("10.47.0.0/16 via Kumulus");
            assertThat(writes(vpn, before)).as("step 12: the group and the network made, the resource refused")
                .containsExactly("POST /groups", "POST /networks", "POST /networks/" + ownNetwork + "/resources");
            assertThat(clashed.get(VpnConnectionModel.LAN_RESOURCES)).as("step 12: no resource kept").isNull();
            assertThat(vpn.held("/networks", ownNetwork)).as("step 12: the network as Kumulus's")
                .containsEntry("name", "Hohenheim Kumulus local network");
            assertThat(adminGet(vpnPage).body()).as("step 12: the page")
                .contains("account already holds a resource named 10.47.0.0/16 via Kumulus, and NetBird allows a "
                    + "resource name once per account");
            assertThat(asked).as("step 12: no enrollment").noneMatch(script -> script.contains("vpn-route 'up'"));

            // 13. That resource deleted in NetBird's panel, the round after the wait finds Kumulus's network empty,
            //     which NetBird answers as null, and finishes: the resource under the new name, the router, Office's
            //     policy and one key, and the client enrolled as hohenheim-kumulus, never hohenheim-local.
            vpn.remove(lambikResources, "cs1ressquat000000001");
            Now.setOffset(Duration.ofMinutes(2));
            asked.clear();
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            String emptyRead = "/networks/" + ownNetwork + "/resources";
            assertThat(vpn.requests().subList(before, vpn.requests().size())).as("step 13: the empty list read")
                .anyMatch(request -> request.method().equals("GET") && request.path().equals(emptyRead));
            List<String> healed = writes(vpn, before);
            assertThat(healed.subList(0, 4)).as("step 13: made, nothing again").containsExactly(
                "POST /networks/" + ownNetwork + "/resources", "POST /networks/" + ownNetwork + "/routers",
                "POST /policies", "POST /setup-keys");
            Row up = stored();
            String resource47 = up.get(VpnConnectionModel.LAN_RESOURCES);
            assertThat(vpn.held(emptyRead, resource47)).as("step 13: the resource under the new name")
                .containsEntry("name", "10.47.0.0/16 via Kumulus").containsEntry("address", "10.47.0.0/16");
            assertThat(up.get(VpnConnectionModel.LAN_TROUBLE)).as("step 13: no trouble").isNull();
            assertThat((String) up.get(VpnConnectionModel.LAN_PEER)).as("step 13: enrolled").isEqualTo(own.peerId);
            assertThat((String) up.get(VpnConnectionModel.LAN_PEER_NAME)).as("step 13: its name")
                .isEqualTo("hohenheim-kumulus");
            assertThat(asked).as("step 13: enrolled as hohenheim-kumulus")
                .anyMatch(script -> script.contains("vpn-route 'up' '" + FakeNetbird.ADDRESS + "' 'hohenheim-kumulus'"))
                .noneMatch(script -> script.contains("hohenheim-local"));
            assertThat(adminGet(vpnPage).body()).as("step 13: the page")
                .contains("Kumulus routes 10.47.0.0/16 into the VPN as the device hohenheim-kumulus.");

            // 14. A half-made round: the ranges become 10.49.0.0/16 and 10.48.0.0/16 while another network holds
            //     "10.48.0.0/16 via Kumulus": 10.47's resource is deleted, 10.49's made and its id kept at once, and
            //     10.48's refused in words.
            vpn.hold(lambikResources, object("id", "cs1ressquat000000002", "type", "subnet",
                "name", "10.48.0.0/16 via Kumulus", "address", "10.48.0.0/16", "enabled", true, "groups", List.of()));
            asked.clear();
            before = vpn.requests().size();
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_ranges",
                "10.49.0.0/16, 10.48.0.0/16")).error()).as("step 14: ranges").isFalse();
            settle();
            Row half = stored();
            String resource49 = half.get(VpnConnectionModel.LAN_RESOURCES);
            assertThat(deletes(vpn, before)).as("step 14: 10.47's resource deleted")
                .containsExactly(emptyRead + "/" + resource47);
            assertThat(vpn.held(emptyRead, resource49)).as("step 14: 10.49's kept at once")
                .containsEntry("address", "10.49.0.0/16");
            assertThat((String) half.get(VpnConnectionModel.LAN_TROUBLE_DETAIL)).as("step 14: 10.48's refused")
                .isEqualTo("10.48.0.0/16 via Kumulus");
            assertThat(asked).as("step 14: nothing rescoped").noneMatch(script -> script.contains("vpn-route 'ranges'"));

            // 15. That one deleted too, the next round makes 10.48's resource alone (10.49's is kept, never made
            //     twice), rescopes the forwarding to both and makes a policy for each.
            vpn.remove(lambikResources, "cs1ressquat000000002");
            Now.setOffset(Duration.ofMinutes(4));
            asked.clear();
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            assertThat(writes(vpn, before)).as("step 15: one resource made")
                .filteredOn(write -> write.equals("POST " + emptyRead)).hasSize(1);
            Row whole = stored();
            List<String> both = List.of(((String) whole.get(VpnConnectionModel.LAN_RESOURCES)).split(","));
            assertThat(both).as("step 15: both kept, 10.49's first").hasSize(2).first().isEqualTo(resource49);
            assertThat(vpn.held(emptyRead, both.get(1))).as("step 15: 10.48's").containsEntry("address",
                "10.48.0.0/16");
            assertThat(((String) whole.get(VpnConnectionModel.LAN_POLICIES)).split(",")).as("step 15: two policies")
                .hasSize(2);
            assertThat((String) whole.get(VpnConnectionModel.LAN_SCOPED)).as("step 15: rescoped")
                .isEqualTo("10.49.0.0/16,10.48.0.0/16");
            assertThat(asked).as("step 15: the forwarding rescoped").anyMatch(script ->
                script.contains("vpn-route 'ranges'") && script.contains("10.49.0.0/16,10.48.0.0/16"));
            assertThat(whole.get(VpnConnectionModel.LAN_TROUBLE)).as("step 15: no trouble").isNull();

            // 15b. NetBird elides repeated sources in a later rule. Reads and unrelated routes still work,
            //      but a rename cannot safely resend those rules.
            String multi = "cs1multirule00000001";
            Map<String, Object> all = object("id", FakeNetbird.GROUP_ALL, "name", "All");
            Map<String, Object> firstRule = object("name", "First", "enabled", true, "action", "accept",
                "bidirectional", true, "protocol", "all", "sources", List.of(all), "destinations", List.of(all));
            Map<String, Object> nextRule = new LinkedHashMap<>(firstRule);
            nextRule.put("name", "Second");
            nextRule.put("sources", null);
            List<?> cachedRules = List.of(firstRule, nextRule);
            vpn.hold("/policies", object("id", multi, "name", "Shared", "enabled", true, "rules", cachedRules));
            assertThat(admin.call("vpn_read", Map.of("about", "policy")).text()).contains(multi + ": name=Shared");
            before = vpn.requests().size();
            McpHttpSession.Answer rename = admin.call("vpn_set", Map.of("about", "policy", "id", multi,
                "name", "Renamed"));
            assertThat(rename.error()).isTrue();
            assertThat(rename.text()).contains("omitted source groups");
            assertThat(writes(vpn, before)).isEmpty();

            // 16. A device an older build enrolled as hohenheim-local, and a resource it made under the bare range:
            //     the first round of this build writes nothing and asks no server; the page names the device as the
            //     VPN does.
            vpn.held("/peers", own.peerId).put("name", "hohenheim-local");
            vpn.held(emptyRead, resource49).put("name", "10.49.0.0/16");
            asked.clear();
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            assertThat(writes(vpn, before)).as("step 16: nothing written").isEmpty();
            assertThat(stored().get(VpnConnectionModel.LAN_TROUBLE)).as("step 16: unrelated rules accepted").isNull();
            assertThat(asked).as("step 16: no server asked").isEmpty();
            assertThat((String) stored().get(VpnConnectionModel.LAN_PEER)).as("step 16: the same device")
                .isEqualTo(own.peerId);
            assertThat(adminGet(vpnPage).body()).as("step 16: the page").contains("Kumulus routes 10.49.0.0/16 and "
                + "10.48.0.0/16 into the VPN as the device hohenheim-local.");

            // 17. A list read wrongly empty while the object stands, one row per kind Hohenheim keeps by id: the round
            //     asks NetBird for that one object by its id, finds it, is refused in words and writes nothing; no id
            //     it stored changes. The list answering truly again, the next round writes nothing and clears it.
            record WrongList(String kind, Runnable wrong, Runnable right, String askedById) {
            }
            Row standing = stored();
            String ownGroup = standing.get(VpnConnectionModel.LAN_GROUP);
            String ownRouter = standing.get(VpnConnectionModel.LAN_ROUTER);
            String firstPolicy = ((String) standing.get(VpnConnectionModel.LAN_POLICIES)).split(",")[0];
            Map<String, Object> policyHeld = vpn.held("/policies", firstPolicy);
            List<?> originalRules = (List<?>) policyHeld.get("rules");
            Map<Object, Object> incomplete = new LinkedHashMap<>((Map<?, ?>) originalRules.getFirst());
            incomplete.remove("destinationResource");
            Map<String, Object> networkHeld = vpn.held("/networks", ownNetwork);
            Object routersHeld = networkHeld.get("routers");
            List<Object> madeBefore = VpnConnectionModel.lanMade().stream().map(field -> (Object) standing.get(field))
                .toList();
            List<WrongList> rows = List.of(
                new WrongList("missing destination", () -> policyHeld.put("rules", List.of(incomplete)),
                    () -> policyHeld.put("rules", originalRules), "/policies"),
                new WrongList("elided sources in owned policy", () -> policyHeld.put("rules", cachedRules),
                    () -> policyHeld.put("rules", originalRules), "/policies"),
                new WrongList("blank peer", () -> vpn.answerInstead("/peers/" + own.peerId, null),
                    () -> vpn.answerTruly("/peers/" + own.peerId), "/peers/" + own.peerId),
                new WrongList("null peer", () -> vpn.replyOnce("GET", "/peers/" + own.peerId, 200, null),
                    () -> {}, "/peers/" + own.peerId),
                new WrongList("wrong peer", () -> vpn.answerInstead("/peers/" + own.peerId, List.of()),
                    () -> vpn.answerTruly("/peers/" + own.peerId), "/peers/" + own.peerId),
                new WrongList("proxy 404", () -> vpn.replyOnce("GET", "/peers/" + own.peerId, 404, Map.of()),
                    () -> {}, "/peers/" + own.peerId),
                new WrongList("missing address", () -> vpn.answerInstead(emptyRead, List.of(Map.of("id", resource49))),
                    () -> vpn.answerTruly(emptyRead), emptyRead),
                new WrongList("groups", () -> vpn.answerInstead("/groups", List.of()),
                    () -> vpn.answerTruly("/groups"), "/groups/" + ownGroup),
                new WrongList("networks", () -> vpn.answerInstead("/networks", List.of()),
                    () -> vpn.answerTruly("/networks"), "/networks/" + ownNetwork),
                new WrongList("resources", () -> vpn.answerInstead(emptyRead, List.of()),
                    () -> vpn.answerTruly(emptyRead), emptyRead + "/" + resource49),
                new WrongList("routers", () -> networkHeld.put("routers", List.of()),
                    () -> networkHeld.put("routers", routersHeld), "/networks/" + ownNetwork + "/routers/" + ownRouter),
                new WrongList("policies", () -> vpn.answerInstead("/policies", List.of()),
                    () -> vpn.answerTruly("/policies"), "/policies/" + firstPolicy));
            int hours = 0;
            for (WrongList row : rows) {
                hours += 2;
                Now.setOffset(Duration.ofHours(hours));
                row.wrong().run();
                asked.clear();
                before = vpn.requests().size();
                VpnWayIns.keepAll();
                row.right().run();
                String kind = "step 17 (" + row.kind() + "): ";
                assertThat(writes(vpn, before)).as(kind + "nothing written").isEmpty();
                assertThat(vpn.requests().subList(before, vpn.requests().size())).as(kind + "asked by its id")
                    .anyMatch(request -> request.method().equals("GET") && request.path().equals(row.askedById()));
                Row refused = stored();
                assertThat((String) refused.get(VpnConnectionModel.LAN_TROUBLE)).as(kind + "refused")
                    .isEqualTo("vpn_refused");
                assertThat(VpnConnectionModel.lanMade().stream().map(field -> (Object) refused.get(field)).toList())
                    .as(kind + "no id changed").isEqualTo(madeBefore);
            }
            Now.setOffset(Duration.ofHours(hours + 2));
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            assertThat(writes(vpn, before)).as("step 17: true lists, nothing written").isEmpty();
            assertThat(stored().get(VpnConnectionModel.LAN_TROUBLE)).as("step 17: cleared").isNull();

            // 18. Lambik's state on this build: its resources deleted by hand while their ids are stored and the
            //     network stands. The list answers null, each stored id is asked by its id and answers 404, and both
            //     are made again under the new name; nothing is deleted.
            List<String> lost = List.of(((String) stored().get(VpnConnectionModel.LAN_RESOURCES)).split(","));
            for (String id : lost) {
                vpn.remove(emptyRead, id);
            }
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            List<FakeNetbird.Request> lambikRound = vpn.requests().subList(before, vpn.requests().size());
            assertThat(lambikRound).as("step 18: each asked by its id")
                .anyMatch(request -> request.path().equals(emptyRead + "/" + lost.get(0)))
                .anyMatch(request -> request.path().equals(emptyRead + "/" + lost.get(1)));
            assertThat(writes(vpn, before)).as("step 18: both made again, none deleted")
                .filteredOn(write -> write.equals("POST " + emptyRead)).hasSize(2);
            assertThat(deletes(vpn, before)).as("step 18: no resource deleted")
                .noneMatch(path -> path.startsWith(emptyRead));
            assertThat(vpn.heldIn(emptyRead)).as("step 18: under the new name")
                .extracting(remade -> remade.get("name"))
                .containsExactly("10.49.0.0/16 via Kumulus", "10.48.0.0/16 via Kumulus");
            assertThat(stored().get(VpnConnectionModel.LAN_TROUBLE)).as("step 18: no trouble").isNull();

            // 19. Switched off: exactly Kumulus's own objects are deleted and its client taken down; Lambik's network
            //     and its resource stay. The clock goes back to before step 17's hours, within the tool session's life.
            Now.setOffset(Duration.ofMinutes(4));
            asked.clear();
            before = vpn.requests().size();
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_route", false))
                .error()).as("step 19: off").isFalse();
            settle();
            assertThat(deletes(vpn, before)).as("step 19: none of Lambik's")
                .noneMatch(path -> path.contains(lambikNetwork)).contains("/networks/" + ownNetwork);
            assertThat(vpn.held(lambikResources, "cs1reslambik00000001")).as("step 19: Lambik's resource stays")
                .isNotNull();
            Row ownOff = stored();
            assertThat(VpnConnectionModel.lanMade().stream().map(field -> (Object) ownOff.get(field)).toList())
                .as("step 19: no id kept").containsOnlyNulls();
            assertThat(asked).as("step 19: taken down").anyMatch(script -> script.startsWith("local: ")
                && script.contains("vpn-route 'down'"));
        } finally {
            Now.setOffset(Duration.ZERO);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, nameBefore);
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            HostFixtures.remove(kumulusId);
            HostFixtures.remove(merlinId);
            HostFixtures.remove(olderId);
        }
    }

    /**
     * What a network's apps reach over the VPN: chosen from what the VPN holds, refused in words, one policy and one
     * app for it whatever the tick says, kept to what the VPN says each round, and taken away by id.
     */
    @Test
    void aNetworksAppsReachExactlyTheRangesChosenOverTheVpn() throws Exception {
        String office = FakeNetbird.RESOURCE;
        String site = "cs1netsite0000000001";
        String siteResources = "/networks/" + site + "/resources";
        String printer = "cs1resprinter0000001";
        String named = "cs1resnamed000000001";
        String everything = "cs1reseverything0001";
        String homely = "cs1reshomely00000001";
        NetworkModel networks = Models.get(NetworkModel.class);
        int server = HostFixtures.admittedIncusHost("vr2-incus-" + Long.toHexString(System.nanoTime()));
        StillNetworkMachine machine = new StillNetworkMachine();
        ReachWayIns wayIns = new ReachWayIns();
        Integer networkId = null;
        OwnNetworks.overrideForTest(machine);
        VpnWayIns.overrideWorkloadsForTest(wayIns);
        try (FakeNetbird vpn = FakeNetbird.start()) {
            vpn.hold("/networks", object("id", site, "name", "Site", "routers", List.of(), "resources",
                List.of(printer, named, everything, homely)));
            vpn.hold(siteResources, object("id", printer, "type", "host", "name", "Printer", "address", "10.60.0.5/32",
                "enabled", true));
            vpn.hold(siteResources, object("id", named, "type", "domain", "name", "Wiki", "address",
                "wiki.example.test", "enabled", true));
            vpn.hold(siteResources, object("id", everything, "type", "subnet", "name", "Everything", "address",
                "0.0.0.0/0", "enabled", true));
            vpn.hold(siteResources, object("id", homely, "type", "subnet", "name", "Home", "address", "10.61.0.0/16",
                "enabled", true));
            VpnConnections.save(FakeNetbird.ADDRESS, Secret.of(FakeNetbird.TOKEN), null, true, null);
            settle();
            Row made = networks.createEmptyRow();
            made.set(NetworkModel.SERVER_ID, server);
            made.set(NetworkModel.NAME, "vr2-lab");
            networks.save(made);
            networkId = made.get(NetworkModel.ID);
            settle();

            // 1. The choices are the VPN's resources with an IPv4 range; one named by a name is not offered.
            assertThat(VpnReaches.choices()).as("step 1: the choices")
                .extracting(VpnReaches.Choice::id, VpnReaches.Choice::network, VpnReaches.Choice::range)
                .containsExactlyInAnyOrder(tuple(office, "Office", "192.168.10.0/24"),
                    tuple(printer, "Site", "10.60.0.5/32"), tuple(everything, "Site", "0.0.0.0/0"),
                    tuple(homely, "Site", "10.61.0.0/16"));

            // 2. Refused in words, nothing stored and nothing written: what the VPN does not hold, one known to it by
            //    a name alone (by its id or its name), a VPN network that holds several, the whole
            //    internet, a range the server is on itself, and the network's own block.
            machine.used = List.of(new NetworkSubnets.Used(IpRanges.Range.of("10.61.4.0", 24),
                Microcopy.literal("the local network")));
            Map<String, Object> home = vpn.held(siteResources, homely);
            int before = vpn.requests().size();
            for (Map.Entry<String, String> refused : Map.of("cs1resnowhere0000001", "vpn_reach_unknown",
                    named, "vpn_reach_unknown", everything, "vpn_lan_range_refused",
                    homely, "vpn_reach_overlaps", "Wiki", "vpn_reach_unknown", "site", "vpn_reach_ambiguous").entrySet()) {
                assertThat(refusalOf(networkId, refused.getKey())).as("step 2: " + refused.getKey())
                    .isEqualTo(refused.getValue());
            }
            home.put("address", networks.findById(networkId).get(NetworkModel.SUBNET));
            assertThat(refusalOf(networkId, homely)).as("step 2: its own block").isEqualTo("vpn_reach_overlaps");
            home.put("address", "10.61.0.0/16");
            machine.used = List.of();
            assertThat(networks.findById(networkId).get(NetworkModel.VPN_REACHES))
                .as("step 2: nothing stored").isNull();
            assertThat(writes(vpn, before)).as("step 2: nothing written").isEmpty();

            // 3. Two chosen, the network not ticked: a group, a key and one policy each, no VPN network; the app is
            //    given the gateway role and carries exactly those two ranges.
            OwnNetworkState apart = OwnNetworks.stateOf(networks.findById(networkId));
            before = vpn.requests().size();
            reach(networkId, office + "," + printer);
            Row reaching = networks.findById(networkId);
            assertThat(writes(vpn, before)).as("step 3: exactly these made").containsExactly("POST /groups",
                "POST /setup-keys", "POST /policies", "POST /policies");
            assertThat(NetworkModel.vpnReachRangesOf(reaching)).as("step 3: the ranges")
                .containsExactly("192.168.10.0/24", "10.60.0.5/32");
            List<String> policies = List.of(((String) reaching.get(NetworkModel.VPN_REACH_POLICIES)).split(","));
            assertThat(Json.stringify(vpn.last("POST", "/policies").body())).as("step 3: from its group, one way")
                .contains("\"sources\":[\"" + reaching.get(NetworkModel.VPN_GROUP) + "\"]")
                .contains("\"bidirectional\":false")
                .contains("\"destinationResource\":{\"id\":\"" + printer + "\",\"type\":\"host\"}");
            int app = Objects.requireNonNull(VpnWayIns.wayInOf(networkId));
            assertThat(wayIns.deployed).as("step 3: deployed once").containsExactly(app);
            InstanceSpec spec = specOf(app);
            assertThat(spec.env()).as("step 3: its own tunnel").containsEntry("NB_WG_KERNEL_DISABLED", "true")
                .containsEntry("HOHENHEIM_BLOCK", reaching.get(NetworkModel.SUBNET))
                .containsEntry("HOHENHEIM_REACHES", "192.168.10.0/24 10.60.0.5/32")
                .doesNotContainKey("NB_USE_NETSTACK_MODE");
            assertThat(spec.entrypoint()).as("step 3: its rules before the client").startsWith("/bin/sh", "-c");
            assertThat(GatewayRole.holds(app)).as("step 3: the role").isTrue();
            assertThat(OwnNetworks.stateOf(reaching).forwardRules()).as("step 3: THE ASSERTION, a member's packet for a"
                + " range passes the server from its own bridge alone, before anything is accepted").startsWith(
                "iifname != \"" + OwnNetworks.stateOf(reaching).bridge() + "\" ip saddr "
                    + reaching.get(NetworkModel.SUBNET) + " ip daddr 192.168.10.0/24 drop",
                "iifname != \"" + OwnNetworks.stateOf(reaching).bridge() + "\" ip saddr "
                    + reaching.get(NetworkModel.SUBNET) + " ip daddr 10.60.0.5 drop",
                "ct state established,related accept");
            assertThat(VpnReaches.reachedBy(networkId)).as("step 3: no trouble").hasSize(2)
                .allMatch(each -> each.trouble() == null);

            // 3b. Its machine writes none of it and still keeps the network apart as before: nothing opened, so the
            //     sweep leaves its apps running and says why. With its rules gone as well it counts as open. Written,
            //     the server's helper takes the ruleset and the kernel lists it as Hohenheim compares it.
            DestinationKernel kernel = new DestinationKernel().listingChains();
            WorkloadNetworkPolicy.overrideForTest(kernel.policy());
            machine.refusal = "the ruleset is refused";
            try {
                kernel.policy().applyOwn(apart.bridge(), apart.forwardRules(), apart.inputRules());
                OwnNetworks.Swept kept = sweptOf(apart);
                assertThat(kept.enforced()).as("step 3b: THE ASSERTION, it stands without its ranges").hasSize(1);
                assertThat(kept.errors()).as("step 3b: said").singleElement().asString()
                    .contains("the ruleset is refused");
                kernel.clear();
                assertThat(sweptOf(apart).enforced()).as("step 3b: open").isEmpty();
                OwnNetworkState whole = OwnNetworks.stateOf(reaching);
                kernel.policy().applyOwn(whole.bridge(), whole.forwardRules(), whole.inputRules());
                assertThat(kernel.policy().isEnforcedOwn(whole.bridge(), whole.forwardRules(), whole.inputRules()))
                    .as("step 3b: written and read back").isTrue();
                NftRunner.Result handed = HostFixtures.helperApplies(kernel.applied().getLast());
                assertThat(handed.stderr()).as("step 3b: THE ASSERTION, the helper hands it to nft")
                    .doesNotContain("hohenheim-helper: refused");
                assertThat(handed.exitCode()).as("step 3b: nor refuses it by its exit").isNotIn(77, 64);
            } finally {
                machine.refusal = null;
                WorkloadNetworkPolicy.overrideForTest(null);
            }

            // 4. A round with everything in place writes nothing and leaves the app. A new network may not lie across
            //    a range that is reached.
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            assertThat(writes(vpn, before)).as("step 4: nothing written").isEmpty();
            assertThat(wayIns.deployed).as("step 4: the app left as it is").hasSize(1);
            Row across = networks.createEmptyRow();
            across.set(NetworkModel.SERVER_ID, server);
            across.set(NetworkModel.NAME, "vr2-across");
            across.set(NetworkModel.SUBNET, "192.168.10.0/24");
            assertThat(keyOf(catchThrowable(() -> networks.save(across)))).as("step 4: across a reached range")
                .isEqualTo("network_subnet_taken");

            // 5. The tick is independent: on, only what lets devices in is made; off, only that is deleted. The app
            //    and the policies stay through both.
            before = vpn.requests().size();
            tickReaching(networkId, true);
            String net = networks.findById(networkId).get(NetworkModel.VPN_NETWORK);
            assertThat(writes(vpn, before)).as("step 5: ticked").containsExactly("POST /networks",
                "POST /networks/" + net + "/resources", "POST /networks/" + net + "/routers", "POST /dns/nameservers");
            String names = networks.findById(networkId).get(NetworkModel.VPN_NAMESERVER_GROUP);
            before = vpn.requests().size();
            tickReaching(networkId, false);
            assertThat(writes(vpn, before)).as("step 5: unticked").containsExactly("DELETE /dns/nameservers/" + names,
                "DELETE /networks/" + net);
            assertThat(wayIns.deployed).as("step 5: the app stays").hasSize(1);
            assertThat(wayIns.destroyed).as("step 5: the app stays").isEmpty();

            // 6. The VPN says another range: the app is made again for it, the policy stays. It grows over what the
            //    server is on: its policy and its range go, said in words, the other keeps both.
            Map<String, Object> printing = vpn.held(siteResources, printer);
            printing.put("address", "10.60.1.0/24");
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            assertThat(writes(vpn, before)).as("step 6: the policy stays").isEmpty();
            assertThat(NetworkModel.vpnReachRangesOf(networks.findById(networkId))).as("step 6: the new range")
                .containsExactly("192.168.10.0/24", "10.60.1.0/24");
            assertThat(wayIns.deployed).as("step 6: made again").containsExactly(app, app);
            machine.used = List.of(new NetworkSubnets.Used(IpRanges.Range.of("10.60.4.0", 24),
                Microcopy.literal("the local network")));
            printing.put("address", "10.60.0.0/16");
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            assertThat(writes(vpn, before)).as("step 6: only its policy goes")
                .containsExactly("DELETE /policies/" + policies.get(1));
            assertThat(NetworkModel.vpnReachRangesOf(networks.findById(networkId))).as("step 6: only its range goes")
                .containsExactly("192.168.10.0/24");
            assertThat(VpnReaches.reachedBy(networkId).get(1).trouble()).as("step 6: said")
                .extracting(Microcopy::key).isEqualTo("vpn_reach_overlaps");

            // 7. A list that leaves out what stands changes nothing; the resource really gone loses its range and its
            //    policy, keeps its place in the choice, and the app carries nothing: no role, the netstack client.
            vpn.answerInstead("/networks", List.of());
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            vpn.answerTruly("/networks");
            assertThat(writes(vpn, before)).as("step 7: nothing written on a wrong list").isEmpty();
            assertThat(NetworkModel.vpnReachRangesOf(networks.findById(networkId))).as("step 7: its range stays")
                .containsExactly("192.168.10.0/24");
            vpn.held("/networks", FakeNetbird.NETWORK).put("resources", List.of());
            vpn.remove("/networks/" + FakeNetbird.NETWORK + "/resources", office);
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            assertThat(deletes(vpn, before)).as("step 7: its policy").containsExactly("/policies/" + policies.get(0));
            Row emptied = networks.findById(networkId);
            assertThat((String) emptied.get(NetworkModel.VPN_REACHES)).as("step 7: the choice stays")
                .isEqualTo(office + "," + printer);
            assertThat(emptied.get(NetworkModel.VPN_REACH_RANGES)).as("step 7: no range").isNull();
            assertThat(GatewayRole.holds(app)).as("step 7: no role").isFalse();
            assertThat(specOf(app).env()).as("step 7: the netstack client")
                .containsEntry("NB_USE_NETSTACK_MODE", "true");

            // 8. Another chosen, by its name, and the first two taken off: the choice is made smaller without asking for
            //    what is gone. The connection's switch off deletes all of it by id and keeps the choice; nothing is
            //    carried.
            before = vpn.requests().size();
            reach(networkId, "home");
            assertThat(writes(vpn, before)).as("step 8: one policy").containsExactly("POST /policies");
            Row last = networks.findById(networkId);
            before = vpn.requests().size();
            VpnConnections.save(FakeNetbird.ADDRESS, null, null, false, null);
            settle();
            assertThat(writes(vpn, before)).as("step 8: the policy first, then its key and its group").containsExactly(
                "DELETE /policies/" + last.get(NetworkModel.VPN_REACH_POLICIES),
                "DELETE /setup-keys/" + last.get(NetworkModel.VPN_SETUP_KEY),
                "DELETE /groups/" + last.get(NetworkModel.VPN_GROUP));
            Row closed = networks.findById(networkId);
            assertThat((String) closed.get(NetworkModel.VPN_REACHES)).as("step 8: the choice stays").isEqualTo(homely);
            assertThat(closed.get(NetworkModel.VPN_REACH_RANGES)).as("step 8: no range").isNull();
            assertThat(wayIns.destroyed).as("step 8: the app went").containsExactly(app);

            // 9. On again it is made again; with the connection gone, a round leaves no range and no app.
            VpnConnections.save(FakeNetbird.ADDRESS, null, null, true, null);
            settle();
            assertThat(NetworkModel.vpnReachRangesOf(networks.findById(networkId))).as("step 9: on again")
                .containsExactly("10.61.0.0/16");
            forgetTheConnection();
            VpnWayIns.keepAll();
            assertThat(networks.findById(networkId).get(NetworkModel.VPN_REACH_RANGES)).as("step 9: no range").isNull();
            assertThat(VpnWayIns.wayInOf(networkId)).as("step 9: no app").isNull();
        } finally {
            forgetTheConnection();
            if (networkId != null) HardDeletes.byId(networks, networkId);
            VpnWayIns.overrideWorkloadsForTest(null);
            OwnNetworks.overrideForTest(null);
        }
    }

    /** @return what one sweep of the networks says of this one, no app really stopped */
    private static OwnNetworks.Swept sweptOf(OwnNetworkState network) {
        return OwnNetworks.sweep(app -> { }).stream()
            .filter(swept -> swept.network().contains("(" + network.bridge() + ")")).findFirst().orElseThrow();
    }

    /**
     * A network's NetBird app is one container and one device of the VPN: started as it is while nothing changed, the
     * same device when it is made again, gone with what it kept once nothing asks for it; and its network says what is
     * not reached yet until the VPN has it connected.
     */
    @Test
    void aNetworksAppStaysOneDeviceOfTheVpnAndSaysWhenItsRangesAreNotReachedYet() throws Exception {
        NetworkModel networks = Models.get(NetworkModel.class);
        int server = HostFixtures.admittedIncusHost("vr3-incus-" + Long.toHexString(System.nanoTime()));
        HostFixtures.admitLocal();
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        daemon.installWayInKind();
        StillNetworkMachine machine = new StillNetworkMachine();
        OwnNetworks.overrideForTest(machine);
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        Integer networkId = null;
        try (FakeNetbird vpn = FakeNetbird.start()) {
            VpnConnections.save(FakeNetbird.ADDRESS, Secret.of(FakeNetbird.TOKEN), null, true, null);
            settle();
            Row made = networks.createEmptyRow();
            made.set(NetworkModel.SERVER_ID, server);
            made.set(NetworkModel.NAME, "vr3-lab");
            networks.save(made);
            networkId = made.get(NetworkModel.ID);
            settle();

            // 1. A range chosen: the app is made once, with a volume for what makes it one device. The VPN has not
            //    seen it, which the network says; once its device is connected, nothing more is said.
            reach(networkId, FakeNetbird.RESOURCE);
            int app = Objects.requireNonNull(VpnWayIns.wayInOf(networkId));
            String handle = FakeDockerDaemon.handleOf(app);
            String state = handle + "-vol-state";
            assertThat(specOf(app).volumes()).as("step 1: its identity's volume")
                .containsExactly(Map.entry(state, "/var/lib/netbird"));
            assertThat(createsOf(daemon, handle)).as("step 1: made once").isEqualTo(1);
            daemon.seedVolume(state, specOf(app).ownerLabels());
            assertThat(said(networkId)).as("step 1: on its way").containsExactly("net_vpn_reach_connecting");
            String device = "cs1peerwayin00000001";
            vpn.addPeer(device, "way-in-" + OwnNetworks.stateOf(networks.findById(networkId)).label(), "100.92.0.9");
            vpn.groupPeers(vpn.held("/groups", networks.findById(networkId).get(NetworkModel.VPN_GROUP)),
                List.of(device));
            VpnWayIns.keepAll();
            assertThat(said(networkId)).as("step 1: THE ASSERTION, quiet once it is connected").isEmpty();

            // 2. Stopped, the network says it is down. A start makes it anew, over the same volume. Stopped with nobody
            //    asking, twice, Hohenheim starts the container it finds: the tunnel device its role gives it is no change.
            InstanceService instances = new InstanceService();
            instances.stop(app);
            assertThat(said(networkId)).as("step 2: down").containsExactly("net_vpn_reach_down");
            instances.start(app, DeployTrigger.SYSTEM);
            long made2 = createsOf(daemon, handle);
            for (int stop = 0; stop < 2; stop++) {
                daemon.stopOutside(handle);
                instances.bringUp(app);
            }
            assertThat(createsOf(daemon, handle)).as("step 2: THE ASSERTION, the container it was").isEqualTo(made2);
            assertThat(daemon.calls()).as("step 2: one identity").doesNotContain("volume-remove:" + state);

            // 2b. The routes of a running app's cards are written inside its join's transaction, by a helper that has
            //     not ended at the first look: the daemon tells its end, never a paced poll, which a transaction
            //     refuses. One that never ends is refused as having given no answer.
            DockerInstanceRuntime driver = daemon.sharedBridgeDriver();
            NetworkCard card = OwnNetworks.cardsFor(app).getFirst();
            List<NetworkCard> routed = List.of(new NetworkCard(card.bridge(), card.dockerNetwork(), card.address(),
                card.gateway(), card.prefixLength(), card.domain(), card.names(), true, false, false,
                List.of(new NetworkCard.Route("192.168.10.0/24", card.address()))));
            String helper = handle + "-routes";
            daemon.awaitNextOneShot(0, "");
            assertThat(refusalInTransaction(() -> driver.settleRoutes(handle, routed)))
                .as("step 2b: THE ASSERTION, written inside the transaction").isNull();
            assertThat(daemon.calls()).as("step 2b: by the daemon's own wait, the helper gone")
                .containsSubsequence("start:" + helper, "wait:" + helper, "destroy:" + helper);
            Duration clock = Now.offset();
            daemon.hangNextOneShot("");
            Throwable silent = refusalInTransaction(() -> driver.settleRoutes(handle, routed));
            Now.setOffset(clock);
            assertThat(inEnglish(GuestCardRefused.reasonOf(Objects.requireNonNull(silent, "step 2b: refused"))))
                .as("step 2b: a helper that never ends").contains("192.168.10.0/24").contains("no answer in 30 s");

            // 3. The range changes: made again, over the same volume, so it is the same device; on its way until the
            //    next round finds it connected.
            vpn.held("/networks/" + FakeNetbird.NETWORK + "/resources", FakeNetbird.RESOURCE)
                .put("address", "192.168.11.0/24");
            VpnWayIns.keepAll();
            assertThat(createsOf(daemon, handle)).as("step 3: made again").isEqualTo(made2 + 1);
            assertThat(specOf(app).volumes()).as("step 3: THE ASSERTION, its identity stays").containsOnlyKeys(state);
            assertThat(daemon.calls()).as("step 3: nothing of it removed").doesNotContain("volume-remove:" + state);
            assertThat(said(networkId)).as("step 3: on its way again").containsExactly("net_vpn_reach_connecting");
            VpnWayIns.keepAll();
            assertThat(said(networkId)).as("step 3: quiet again").isEmpty();

            // 3b. Away for ten minutes, the VPN deleted its device and refuses the client that runs on. A round that
            //     finds it gone waits for it to enrol; still gone after that, it is started again over the same
            //     volume, and once more only five minutes later. A device that is merely not connected is left alone.
            Map<String, Object> group = vpn.held("/groups", networks.findById(networkId).get(NetworkModel.VPN_GROUP));
            Map<String, Object> away = vpn.held("/peers", device);
            away.put("connected", false);
            for (int minutes : List.of(0, 1, 2)) {
                Now.setOffset(Duration.ofMinutes(minutes));
                VpnWayIns.keepAll();
            }
            assertThat(createsOf(daemon, handle)).as("step 3b: not connected, left alone").isEqualTo(made2 + 1);
            vpn.removePeer(device);
            vpn.groupPeers(group, List.of());
            Map<Integer, Long> starts = new LinkedHashMap<>();
            for (int minutes : List.of(3, 4, 5, 8, 9)) {
                Now.setOffset(Duration.ofMinutes(minutes));
                VpnWayIns.keepAll();
                starts.put(minutes, createsOf(daemon, handle) - made2 - 1);
            }
            assertThat(starts).as("step 3b: THE ASSERTION, started again a round after it was found gone, then every"
                + " five minutes").containsExactly(Map.entry(3, 0L), Map.entry(4, 1L), Map.entry(5, 1L),
                Map.entry(8, 1L), Map.entry(9, 2L));
            assertThat(daemon.calls()).as("step 3b: the same volume").doesNotContain("volume-remove:" + state);
            assertThat(said(networkId)).as("step 3b: on its way").containsExactly("net_vpn_reach_connecting");
            vpn.addPeer(device, "way-in-" + OwnNetworks.stateOf(networks.findById(networkId)).label(), "100.92.0.10");
            vpn.groupPeers(group, List.of(device));
            VpnWayIns.keepAll();
            assertThat(said(networkId)).as("step 3b: enrolled, quiet again").isEmpty();
            Now.setOffset(Duration.ZERO);

            // 3c. Its network cannot be written to its machine: a start is refused naming the network and why, and the
            //     network says the same of the round that tries again. Written once more, it is on its way.
            String unwritten = "its network vr3-lab could not be set up on its server: the ruleset is refused";
            machine.refusal = "the ruleset is refused";
            instances.stop(app);
            Violations refused = catchThrowableOfType(() -> instances.start(app, DeployTrigger.SYSTEM),
                Violations.class);
            assertThat(inEnglish(refused.all().getFirst().message())).as("step 3c: THE ASSERTION, which and why")
                .contains(unwritten);
            VpnWayIns.keepAll();
            assertThat(said(networkId)).as("step 3c: the network says why").containsExactly(
                "net_vpn_reach_failed_why");
            assertThat(troubleOf(networkId)).as("step 3c: in the deploy's words").contains(unwritten);
            machine.refusal = null;
            VpnWayIns.keepAll();
            assertThat(said(networkId)).as("step 3c: on its way").containsExactly("net_vpn_reach_connecting");

            // 4. Its group deleted in the VPN: a device joins its groups when it enrols alone, so the app goes with
            //    its identity and another is made, in the new group.
            vpn.remove("/groups", networks.findById(networkId).get(NetworkModel.VPN_GROUP));
            VpnWayIns.keepAll();
            int anew = Objects.requireNonNull(VpnWayIns.wayInOf(networkId));
            assertThat(anew).as("step 4: another app").isNotEqualTo(app);
            assertThat(daemon.calls()).as("step 4: THE ASSERTION, its identity went").contains("volume-remove:" + state);
            assertThat(Models.get(InstanceVariableModel.class).findByInstanceId(app)).as("step 4: nor its key kept")
                .isEmpty();

            // 5. Taken off, nothing of it stays.
            reach(networkId, null);
            assertThat(VpnWayIns.wayInOf(networkId)).as("step 5: no app").isNull();
            assertThat(said(networkId)).as("step 5: nothing to say").isEmpty();

            // 6. Chosen again while its server has no memory left to give: the network says so in that refusal's own
            //    words, never that the server's log knows. With room again, the next round makes it.
            HostFixtures.makeLocalPlaceable(InstanceCapacity.bookedMbOn(HostModel.localHostId()) + 1
                + Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB));
            reach(networkId, FakeNetbird.RESOURCE);
            assertThat(VpnWayIns.wayInOf(networkId)).as("step 6: none made").isNull();
            assertThat(troubleOf(networkId)).as("step 6: THE ASSERTION, why")
                .contains("could not set up the NetBird app").contains("has too little of its memory budget free")
                .doesNotContain("log says why");
            local.restore();
            HostFixtures.admitLocal();
            VpnWayIns.keepAll();
            assertThat(said(networkId)).as("step 6: made").containsExactly("net_vpn_reach_connecting");
            reach(networkId, null);
        } finally {
            Now.setOffset(Duration.ZERO);
            local.restore();
            forgetTheConnection();
            if (networkId != null) HardDeletes.byId(networks, networkId);
            OwnNetworks.overrideForTest(null);
            FakeDockerDaemon.restore();
        }
    }

    private static long createsOf(FakeDockerDaemon daemon, String handle) {
        return daemon.calls().stream().filter(("create:" + handle)::equals).count();
    }

    /** @return the keys of what a network's page and read say of its ranges beside their names */
    private static List<String> said(int networkId) {
        return VpnReaches.troubleWords(Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId)))
            .stream().map(Microcopy::key).toList();
    }

    /** @return what a daemon call threw inside a transaction of its own, null when it went through */
    private static Throwable refusalInTransaction(ThrowableAssert.ThrowingCallable call) {
        AtomicReference<Throwable> refused = new AtomicReference<>();
        Datasources.getDefault().withTransaction(tx -> refused.set(catchThrowable(call)));
        return refused.get();
    }

    /** @return the one thing a network's page and read say of its ranges beside their names, as a reader reads it */
    private static String troubleOf(int networkId) {
        return inEnglish(VpnReaches.troubleWords(Objects.requireNonNull(Models.get(NetworkModel.class)
            .findById(networkId))).getFirst());
    }

    private static String inEnglish(Microcopy words) {
        return words.resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }

    /** Saves what a network's apps reach, as a person's choice, and waits for the round it asks. */
    private static void reach(int networkId, String ids) {
        Row row = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
        row.set(NetworkModel.VPN_REACHES, ids);
        Models.get(NetworkModel.class).save(row);
        settle();
    }

    private static void tickReaching(int networkId, boolean ticked) {
        Row row = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
        row.set(NetworkModel.VPN, ticked);
        Models.get(NetworkModel.class).save(row);
        settle();
    }

    /** @return the key of the words a choice is refused in */
    private static String refusalOf(int networkId, String ids) {
        return keyOf(catchThrowable(() -> reach(networkId, ids)));
    }

    private static String keyOf(Throwable refused) {
        assertThat(refused).isInstanceOf(Violations.class);
        return ((Violations) refused).all().getFirst().message().key();
    }

    /** @return the spec a way in's row makes its container of */
    @SuppressWarnings("unchecked")
    private static InstanceSpec specOf(int app) {
        Row row = Objects.requireNonNull(Models.get(InstanceModel.class).findById(app));
        return new VpnWayInKind().specFor(app, (Map<String, Object>) (Object) row.get(InstanceModel.SETTINGS));
    }

    /** Way ins that run once deployed and leave no row once destroyed. */
    private static final class ReachWayIns implements VpnWayIns.Workloads {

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

    @Test
    void theVpnSendsQuestionsForTheSitesToHohenheimOnlyOnceSwitchedOn() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(server, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        String vpnPage = CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.VPN).toUrl();
        String shop = "shop.v1-sites.test";
        String wiki = "wiki.v1-sites.test";
        Cleanups cleanUp = new Cleanups();
        try (FakeNetbird vpn = FakeNetbird.start()) {
            // The world: v1-kumulus on this machine, its local network 127.0.0.0/30 (LocalNetworkWorld's fake kernel)
            // answering names, one static site its proxy serves, this server a device of the VPN on loopback, and the
            // route of that local network into the VPN standing (its own journey above proves how the route comes to
            // be; its columns are written here, as no route may lead to loopback).
            String interfaceWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.VPN_INTERFACE);
            Integer portWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_PORT);
            Integer proxyPortWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTP_PORT);
            String nameWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Cluster.NAME);
            ProxyServer proxyWas = ServerMain.getProxyServer();
            cleanUp.add(() -> {
                VpnDnsListener.stop();
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.VPN_INTERFACE, interfaceWas);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, portWas);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTP_PORT, proxyPortWas);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, nameWas);
            });
            LocalNetworkWorld world = LocalNetworkWorld.open();
            cleanUp.add(world::close);
            List<String> said = new CopyOnWriteArrayList<>();
            BlastLog.LogSink sinkBefore = BlastLog.getLogSink();
            BlastLog.setLogSink(args -> {
                String first = args.length > 0 ? String.valueOf(args[0]) : "";
                if (first.startsWith("VPN") || first.startsWith("LOCAL NETWORK") || first.startsWith("DNS")) {
                    said.add(first);
                }
                if (sinkBefore != null) {
                    sinkBefore.log(args);
                } else {
                    System.out.println(BlastLog.createArgString(args));
                }
            });
            cleanUp.add(() -> BlastLog.setLogSink(sinkBefore));
            int localId = world.network("v1-kumulus", "192.0.2.53");
            Row local = Objects.requireNonNull(Models.get(LocalNetworkModel.class).findById(localId));
            int serverId = local.get(LocalNetworkModel.SERVER_ID);
            OperationPipeline.invoke(OperationRequest.of(LocalNetworkParts.ANSWER, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjects(List.of(local)).form(Map.of("resolvers", "192.0.2.53")));
            Row site = ProxyTestSupport.setupSite("hohenheim:static", "v1-shop", "v1-shop", Map.of("root_path", "/tmp"));
            cleanUp.add(() -> HardDeletes.row(Models.get(SiteModel.class), site));
            ProxyTestSupport.addDomain(site, shop, SiteDomainModel.MATCH_EXACT, null, false);
            ProxyTestSupport.addDomain(site, "^v1re[0-9]+\\.v1-sites\\.test$", SiteDomainModel.MATCH_REGEX, null, false);
            ProxyServer proxy = ProxyTestSupport.startProxy();
            ServerMain.adoptProxyServer(proxy);
            // As ServerMain's boot does: a site written reaches the routing table through the model hooks.
            ProxyReloadHooks.install();
            cleanUp.add(() -> {
                ServerMain.adoptProxyServer(proxyWas);
                proxy.stop();
            });
            LocalNetworks.keep();
            int port;
            try (DatagramSocket probe = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
                port = probe.getLocalPort();
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.VPN_INTERFACE, "lo");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, port);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, "Kumulus");
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "token",
                FakeNetbird.TOKEN)).error()).as("step 0: connected").isFalse();
            assertThat(VpnConnections.sendsSiteNames()).as("step 0: off, as on every stored connection").isFalse();
            Models.get(VpnConnectionModel.class).find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID))
                .assign(VpnConnectionModel.LAN_SERVER, serverId).assign(VpnConnectionModel.LAN_HOST, serverId)
                .assign(VpnConnectionModel.LAN_PEER, "cs1peerv1kumulus0001")
                .assign(VpnConnectionModel.LAN_SCOPED, "127.0.0.0/30").updateAll();
            String operators = "cs1nsgv1operator0001";
            Map<String, Object> operatorsGroup = object("id", operators, "name", "Hohenheim sites",
                "description", "an operator's own", "nameservers", List.of(object("ip", "100.92.0.2", "ns_type", "udp",
                    "port", 53)), "enabled", true, "groups", List.of(FakeNetbird.GROUP_ALL), "primary", false,
                "domains", List.of("v1-other.test"), "search_domains_enabled", false);
            vpn.hold("/dns/nameservers", operatorsGroup);
            VpnDeviceNames.poll();
            assertThat(VpnDnsListener.answersOn()).as("step 0: the listener on the VPN address")
                .isEqualTo("127.0.0.1:" + port);

            // 1. THE PRINCIPLE: switched off, five minutes of tasks (the VPN's poll and the local networks' keep) do
            //    exactly what they did before the switch existed: the VPN asked for the devices alone, the server's
            //    kernel read once a minute for its local network with names on (that switch's own read) and nothing
            //    more, no write, no log line; the devices' listener refuses the site's name, and the page says off.
            int asked = vpn.requests().size();
            int readsBefore = world.hostReads();
            int saidBefore = said.size();
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(VpnConnectionModel.class)
                .getResolvedDatasource());
            DatasourceProbe.Statements minutes;
            try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                minutes = probe.statementsOf(() -> {
                    for (int minute = 0; minute < 5; minute++) {
                        VpnDeviceNames.poll();
                        LocalNetworks.keep();
                    }
                });
            }
            assertThat(requestsSince(vpn, asked)).as("step 1: the VPN asked for the devices alone")
                .containsExactly("GET /peers", "GET /peers", "GET /peers", "GET /peers", "GET /peers");
            assertThat(world.hostReads() - readsBefore).as("step 1: the local network's own read a minute, no other")
                .isEqualTo(5);
            assertThat(minutes.executed()).as("step 1: no write").noneMatch(sql -> {
                String verb = sql.strip().toUpperCase(Locale.ROOT);
                return verb.startsWith("INSERT") || verb.startsWith("UPDATE") || verb.startsWith("DELETE");
            });
            assertThat(said.subList(saidBefore, said.size())).as("step 1: no log line").isEmpty();
            assertThat(udp(port, shop)).as("step 1: the listener refuses the site, as before").isEqualTo("REFUSED -");
            String offPage = adminGet(vpnPage).body();
            assertThat(offPage).as("step 1: the switch, off").contains("Send questions for your sites to Hohenheim")
                .contains("Questions for your sites are not sent to Hohenheim: nothing is written to the VPN for them.");

            // 2. Switched on by the tool, while no route reaches the network: the save writes nothing, a poll only
            //    reads, and the page says no site is served on a reached local network.
            Models.get(VpnConnectionModel.class).find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID))
                .assign(VpnConnectionModel.LAN_SCOPED, "10.47.0.0/16").updateAll();
            asked = vpn.requests().size();
            McpHttpSession.Answer on = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "send_site_names", true));
            assertThat(on.error()).as("step 2: " + on.text()).isFalse();
            assertThat(VpnConnections.sendsSiteNames()).as("step 2: on").isTrue();
            VpnDeviceNames.poll();
            assertThat(writes(vpn, asked)).as("step 2: nothing written while no route reaches it").isEmpty();
            assertThat(adminGet(vpnPage).body()).as("step 2: the page").contains("no site is served on a local network"
                + " that answers names here and that the VPN reaches");

            // 3. The route reaches it: one poll makes exactly Hohenheim's own group for the site's name alone (the
            //    pattern is no DNS name), at the listener, in the group All; the operator's group of the same name is
            //    left alone and, as NetBird takes a name once, Hohenheim's is made under its name and this server's.
            //    The listener answers the site with the server's address on the local network; a steady poll writes
            //    nothing; the page says what the VPN is told, and under which name.
            Models.get(VpnConnectionModel.class).find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID))
                .assign(VpnConnectionModel.LAN_SCOPED, "127.0.0.0/30").updateAll();
            asked = vpn.requests().size();
            VpnDeviceNames.poll();
            assertThat(writes(vpn, asked)).as("step 3: one group made").containsExactly("POST /dns/nameservers");
            String group = Objects.requireNonNull(VpnConnections.siteNameserverGroup(), "step 3: the id NetBird gave");
            assertThat(group).as("step 3: its own").isNotEqualTo(operators);
            assertThat(Json.stringify(vpn.last("POST", "/dns/nameservers").body())).as("step 3: the group NetBird gets")
                .isEqualTo(Json.stringify(sitesGroup(List.of(shop), port)));
            assertThat(vpn.held("/dns/nameservers", operators)).as("step 3: the operator's group untouched")
                .isEqualTo(operatorsGroup);
            assertThat(udp(port, shop)).as("step 3: the site, with its server's local address")
                .isEqualTo("NOERROR A:127.0.0.1");
            asked = vpn.requests().size();
            VpnDeviceNames.poll();
            assertThat(writes(vpn, asked)).as("step 3: in step, nothing sent again").isEmpty();
            assertThat(adminGet(vpnPage).body()).as("step 3: the page")
                .contains("The VPN sends questions for 1 site to v1-kumulus: " + shop + ".")
                .contains("A name server group in the VPN is already called Hohenheim sites, and the VPN allows"
                    + " a name only once: Hohenheim keeps its rule there as Hohenheim sites (Kumulus).");
            //    NetBird keeps a match domain as it was sent and matches it folded, without its trailing dot (its
            //    nameserver.go): the same group answered that way is still in step, nothing written.
            Map<String, Object> asStored = new LinkedHashMap<>(vpn.held("/dns/nameservers", group));
            asStored.put("domains", List.of("SHOP.V1-Sites.Test."));
            vpn.hold("/dns/nameservers", asStored);
            asked = vpn.requests().size();
            VpnDeviceNames.poll();
            assertThat(writes(vpn, asked)).as("step 3: folded, with a trailing dot, still in step").isEmpty();

            // 3b. A name under the site, or any type of it, is NOT the listener's to refuse: what the local network
            //     holds is answered here, everything else passed on to that network's own name server (a fake one
            //     at 127.0.0.3). That name server being a device of the VPN itself, it sends a name back here: the
            //     question coming back while the first waits is passed on no further (SERVFAIL), asked there once.
            AtomicInteger upstreamAsked = new AtomicInteger();
            AtomicInteger loopAsked = new AtomicInteger();
            int vpnPort = port;
            InetAddress far = InetAddress.getByAddress(new byte[] {(byte) 198, 51, 100, 7});
            DnsServer upstream = DnsServer.answering(List.of(new DnsAudience.Side(
                Objects.requireNonNull(NetworkSubnets.rangeOf("127.0.0.0/8")), query -> {
                    upstreamAsked.incrementAndGet();
                    Message reply = new Message(query.getHeader().getID());
                    reply.getHeader().setFlag(Flags.QR);
                    reply.addRecord(query.getQuestion(), Section.QUESTION);
                    Name name = query.getQuestion().getName();
                    if (name.toString().startsWith("loop.")) {
                        loopAsked.incrementAndGet();
                        try {
                            reply.getHeader().setRcode(Rcode.value(udp(vpnPort, name.toString(true))
                                .split(" ")[0]));
                        } catch (Exception silent) {
                            reply.getHeader().setRcode(Rcode.REFUSED);
                        }
                    } else {
                        reply.addRecord(new ARecord(name, DClass.IN, 300, far), Section.ANSWER);
                    }
                    return new DnsResponder.Answer(reply, null);
                })));
            assertThat(upstream.startAt("the fake upstream", "127.0.0.3", 0, null, HohenheimSettings.Dns.PORT))
                .as("step 3b: the fake upstream listens").isTrue();
            cleanUp.add(upstream::stop);
            cleanUp.add(() -> LocalNetworkListener.setForwarding(DnsForwarder.TIMEOUT_PER_SERVER, 53,
                LocalNetworkListener.FORWARDS_IN_FLIGHT));
            LocalNetworkListener.setForwarding(Duration.ofSeconds(2), upstream.getUdpPort(),
                LocalNetworkListener.FORWARDS_IN_FLIGHT);
            // Past the loop rule, which refuses the loopback address every fake upstream lives on.
            Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.ID.eq(localId))
                .assign(LocalNetworkModel.RESOLVERS, "127.0.0.3").updateAll();
            LocalNetworkListener.follow();
            assertThat(udp(port, "deep." + shop)).as("step 3b: a name under the site, passed on")
                .isEqualTo("NOERROR A:198.51.100.7");
            assertThat(udp(port, shop)).as("step 3b: the site itself, still answered here")
                .isEqualTo("NOERROR A:127.0.0.1");
            assertThat(upstreamAsked.get()).as("step 3b: only the name under it went on").isEqualTo(1);
            assertThat(udp(port, "loop." + shop)).as("step 3b: the name sent back here, passed on no further")
                .isEqualTo("SERVFAIL -");
            assertThat(loopAsked.get()).as("step 3b: the name server asked once, no circle").isEqualTo(1);

            // 4. A site added changes the group's names at the next round, and its removal changes them back.
            Row added = ProxyTestSupport.setupSite("hohenheim:static", "v1-wiki", "v1-wiki", Map.of("root_path", "/tmp"));
            cleanUp.add(() -> HardDeletes.row(Models.get(SiteModel.class), added));
            ProxyTestSupport.addDomain(added, wiki, SiteDomainModel.MATCH_EXACT, null, false);
            LocalNetworks.keep();
            asked = vpn.requests().size();
            VpnDeviceNames.poll();
            assertThat(writes(vpn, asked)).as("step 4: changed by its id").containsExactly("PUT /dns/nameservers/"
                + group);
            assertThat(vpn.held("/dns/nameservers", group).get("domains")).as("step 4: both sites")
                .isEqualTo(List.of(shop, wiki));
            assertThat(adminGet(vpnPage).body()).as("step 4: the page, as drawn")
                .contains("The VPN sends questions for 2 sites to v1-kumulus: " + shop + ", " + wiki + ".");
            HardDeletes.row(Models.get(SiteModel.class), added);
            LocalNetworks.keep();
            asked = vpn.requests().size();
            VpnDeviceNames.poll();
            assertThat(writes(vpn, asked)).as("step 4: removed").containsExactly("PUT /dns/nameservers/" + group);
            assertThat(vpn.held("/dns/nameservers", group).get("domains")).as("step 4: the one site")
                .isEqualTo(List.of(shop));

            // 4b. An operator's own group in the same list takes lab.v1-sites.test (written as NetBird keeps it): a
            //     site of that name, or under it, is left out of Hohenheim's group, and the page names each and why.
            //     That group gone, the next round sends them too; the site gone, it sends them no more.
            String labs = "cs1nsgv1operator0002";
            vpn.hold("/dns/nameservers", object("id", labs, "name", "Lab names", "description", "an operator's own",
                "nameservers", List.of(object("ip", "100.92.0.3", "ns_type", "udp", "port", 53)), "enabled", true,
                "groups", List.of(FakeNetbird.GROUP_ALL), "primary", false, "domains", List.of("Lab.V1-Sites.test."),
                "search_domains_enabled", false));
            String lab = "lab.v1-sites.test";
            String app = "app.lab.v1-sites.test";
            Row labSite = ProxyTestSupport.setupSite("hohenheim:static", "v1-lab", "v1-lab", Map.of("root_path", "/tmp"));
            cleanUp.add(() -> HardDeletes.row(Models.get(SiteModel.class), labSite));
            ProxyTestSupport.addDomain(labSite, lab, SiteDomainModel.MATCH_EXACT, null, false);
            ProxyTestSupport.addDomain(labSite, app, SiteDomainModel.MATCH_EXACT, null, false);
            LocalNetworks.keep();
            asked = vpn.requests().size();
            VpnDeviceNames.poll();
            assertThat(writes(vpn, asked)).as("step 4b: both left out, nothing changed").isEmpty();
            assertThat(adminGet(vpnPage).body()).as("step 4b: the page names each left out and why")
                .contains(app + " is not sent to Hohenheim: your own name server group Lab names in the VPN already"
                    + " takes questions for " + lab + ".")
                .contains(lab + " is not sent to Hohenheim: your own name server group Lab names in the VPN already"
                    + " takes questions for " + lab + ".")
                .contains("The VPN sends questions for 1 site to v1-kumulus: " + shop + ".");
            vpn.remove("/dns/nameservers", labs);
            asked = vpn.requests().size();
            VpnDeviceNames.poll();
            assertThat(writes(vpn, asked)).as("step 4b: that group gone").containsExactly("PUT /dns/nameservers/"
                + group);
            assertThat(vpn.held("/dns/nameservers", group).get("domains")).as("step 4b: now sent")
                .isEqualTo(List.of(app, lab, shop));
            assertThat(adminGet(vpnPage).body()).as("step 4b: nothing left out").doesNotContain("is not sent to");
            HardDeletes.row(Models.get(SiteModel.class), labSite);
            LocalNetworks.keep();
            VpnDeviceNames.poll();
            assertThat(vpn.held("/dns/nameservers", group).get("domains")).as("step 4b: the one site again")
                .isEqualTo(List.of(shop));

            // 5. A list that cannot be trusted, one row per shape: a list lacking the group that still answers by its
            //    id, and an answer that is no list. Two rounds each: nothing is written, the id stays, the log says
            //    each cause once, the page says why and what the VPN holds as last sent, never that names were sent
            //    now; the next true list writes nothing and the line goes.
            int saidBeforeRefusals = said.size();
            for (Object wrong : List.<Object>of(List.of(), object("message", "not a list"))) {
                vpn.answerInstead("/dns/nameservers", wrong);
                asked = vpn.requests().size();
                PollVpnNames task = new PollVpnNames();
                task.executor(new DefaultTaskContext(task));
                task.markCompleted(null);
                assertThat(task.getStatus()).isEqualTo(TaskStatus.PARTIAL);
                VpnDeviceNames.poll();
                vpn.answerTruly("/dns/nameservers");
                String row = "step 5 (" + wrong + "): ";
                assertThat(writes(vpn, asked)).as(row + "nothing written").isEmpty();
                assertThat(VpnConnections.siteNameserverGroup()).as(row + "the id stays").isEqualTo(group);
                assertThat(adminGet(vpnPage).body()).as(row + "the page")
                    .contains("The VPN's rule for your sites could not be kept in step on")
                    .contains("As last sent on ")
                    .contains(", the VPN sends questions for 1 site to v1-kumulus: " + shop + ".")
                    .doesNotContain("The VPN sends questions for");
            }
            assertThat(said.subList(saidBeforeRefusals, said.size())).as("step 5: each cause logged once")
                .containsExactly("VPN: the rule", "VPN: the rule");
            assertThat(requestsSince(vpn, 0)).as("step 5: the group asked by its id")
                .contains("GET /dns/nameservers/" + group);
            asked = vpn.requests().size();
            VpnDeviceNames.poll();
            assertThat(writes(vpn, asked)).as("step 5: a true list, nothing written").isEmpty();
            assertThat(adminGet(vpnPage).body()).as("step 5: the line goes").doesNotContain("could not be kept in step")
                .contains("The VPN sends questions for 1 site to v1-kumulus: " + shop + ".");

            // 6. The group deleted by hand in NetBird's panel: the round asks for it by its id, hears 404, and makes it
            //    again, keeping the new id.
            vpn.remove("/dns/nameservers", group);
            asked = vpn.requests().size();
            VpnDeviceNames.poll();
            assertThat(requestsSince(vpn, asked)).as("step 6: asked by its id, then made again")
                .containsSubsequence("GET /dns/nameservers", "GET /dns/nameservers/" + group, "POST /dns/nameservers");
            String remade = Objects.requireNonNull(VpnConnections.siteNameserverGroup(), "step 6: the new id");
            assertThat(remade).as("step 6: a new group").isNotEqualTo(group);
            assertThat(vpn.held("/dns/nameservers", remade).get("domains")).as("step 6: the site")
                .isEqualTo(List.of(shop));

            // 7a. On a server another manages, switching off stores the choice and deletes nothing: only the master
            //     writes the VPN's groups.
            Row master = Models.get(LinkedServerModel.class).createEmptyRow();
            master.set(LinkedServerModel.ID, Uuids.v7());
            master.set(LinkedServerModel.NAME, "v1-master");
            master.set(LinkedServerModel.ROLE, LinkRole.MANAGED_BY.token());
            master.set(LinkedServerModel.BASE_URL, "https://v1-master.example.test");
            master.set(LinkedServerModel.LINK_KEY, SecureTokens.randomToken(32));
            master.set(LinkedServerModel.REMOTE_TOKEN, "v1-master-token");
            master.set(LinkedServerModel.CONFIRMED_AT, Now.instant());
            Models.get(LinkedServerModel.class).insert(master, Change.PLAIN);
            cleanUp.add(() -> HardDeletes.row(Models.get(LinkedServerModel.class), master));
            asked = vpn.requests().size();
            VpnConnections.save(FakeNetbird.ADDRESS, null, null, null, null, false);
            assertThat(writes(vpn, asked)).as("step 7a: a linked server deletes nothing").isEmpty();
            assertThat(VpnConnections.sendsSiteNames()).as("step 7a: the choice stored").isFalse();
            assertThat(VpnConnections.siteNameserverGroup()).as("step 7a: the id kept").isEqualTo(remade);
            HardDeletes.row(Models.get(LinkedServerModel.class), master);

            // 7. Switched off by the tool on the master: exactly Hohenheim's group is deleted by its id and said; the
            //    listener refuses the site again; five more minutes ask the devices alone; the operator's group stays.
            asked = vpn.requests().size();
            McpHttpSession.Answer off = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "send_site_names", false));
            assertThat(off.text()).as("step 7: said").contains("Hohenheim's rule for your sites was deleted from the "
                + "VPN");
            assertThat(writes(vpn, asked)).as("step 7: its group deleted").containsExactly("DELETE /dns/nameservers/"
                + remade);
            assertThat(VpnConnections.siteNameserverGroup()).as("step 7: no id kept").isNull();
            assertThat(udp(port, shop)).as("step 7: the site refused again").isEqualTo("REFUSED -");
            asked = vpn.requests().size();
            for (int minute = 0; minute < 5; minute++) {
                VpnDeviceNames.poll();
                LocalNetworks.keep();
            }
            assertThat(requestsSince(vpn, asked)).as("step 7: off again, the devices alone")
                .containsOnly("GET /peers").hasSize(5);
            assertThat(vpn.held("/dns/nameservers", operators)).as("step 7: the operator's group stays")
                .isEqualTo(operatorsGroup);
            assertThat(adminGet(vpnPage).body()).as("step 7: the page")
                .contains("Questions for your sites are not sent to Hohenheim")
                .doesNotContain("keeps its rule there as");
        } catch (Throwable failed) {
            try {
                cleanUp.runReversed();
            } catch (RuntimeException alsoFailed) {
                failed.addSuppressed(alsoFailed);
            }
            throw failed;
        }
        cleanUp.runReversed();
    }

    /** @return the group Hohenheim makes for these sites, answered on the listener at 127.0.0.1:{@code port} */
    private static Map<String, Object> sitesGroup(List<String> sites, int port) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "Hohenheim sites (Kumulus)");
        body.put("description", "Kept by Hohenheim: questions for the sites on its local networks go to Hohenheim");
        body.put("nameservers", List.of(object("ip", "127.0.0.1", "ns_type", "udp", "port", port)));
        body.put("enabled", true);
        body.put("groups", List.of(FakeNetbird.GROUP_ALL));
        body.put("primary", false);
        body.put("domains", sites);
        body.put("search_domains_enabled", false);
        return body;
    }

    /** @return every request sent to the VPN since request {@code from}, as "METHOD path" */
    private static List<String> requestsSince(FakeNetbird vpn, int from) {
        return vpn.requests().subList(from, vpn.requests().size()).stream()
            .map(request -> request.method() + " " + request.path()).toList();
    }

    /** @return the answer of the listener on 127.0.0.1:{@code port} over UDP, as PrivateNamesWorld words it */
    private static String udp(int port, String name) throws Exception {
        SimpleResolver resolver = new SimpleResolver(InetAddress.getLoopbackAddress());
        resolver.setPort(port);
        resolver.setTimeout(Duration.ofSeconds(3));
        Message query = Message.newQuery(Record.newRecord(Name.fromString(name + "."), Type.A, DClass.IN));
        return PrivateNamesWorld.answerOf(resolver.send(query));
    }

    /** Waits for the round a save asked. */
    private static void settle() {
        assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(30))).as("the round settled").isTrue();
    }

    /** @return the writes sent to the VPN since request {@code from}, as "METHOD path" */
    private static List<String> writes(FakeNetbird vpn, int from) {
        return vpn.requests().subList(from, vpn.requests().size()).stream()
            .filter(request -> !request.method().equals("GET")).map(request -> request.method() + " "
                + request.path()).toList();
    }

    /** @return the paths deleted in the VPN since request {@code from} */
    private static List<String> deletes(FakeNetbird vpn, int from) {
        return vpn.requests().subList(from, vpn.requests().size()).stream()
            .filter(request -> request.method().equals("DELETE")).map(FakeNetbird.Request::path).toList();
    }

    private static Row stored() {
        return Objects.requireNonNull(Models.get(VpnConnectionModel.class).findById(VpnConnectionModel.SINGLETON_ID));
    }

    /**
     * A server's shell answering as its helper would: the probe, the client's install, its routes (10.47.0.0/16 on
     * eth0, the way its default leaves) and vpn-route; an up that succeeds puts its device in the group its key names,
     * as NetBird does. It can be made unreachable, or its up or down refused as the helper refuses them.
     */
    private static final class FakeRouter implements HostShell {

        private final FakeNetbird vpn;
        private final String name;
        private final String shown;
        private final String peerName;
        private final String peerId;
        private final List<String> asked;
        private final List<String> keys = new CopyOnWriteArrayList<>();
        private volatile boolean reachable = true;
        private volatile boolean upFails;
        private volatile boolean downFails;

        FakeRouter(FakeNetbird vpn, String name, String peerId, List<String> asked) {
            this(vpn, name, name, "hohenheim-" + name, peerId, asked);
        }

        /** A server whose row is {@code name} and that is shown as {@code shown}, enrolling as {@code peerName}. */
        FakeRouter(FakeNetbird vpn, String name, String shown, String peerName, String peerId, List<String> asked) {
            this.vpn = vpn;
            this.name = name;
            this.shown = shown;
            this.peerName = peerName;
            this.peerId = peerId;
            this.asked = asked;
        }

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            this.asked.add(this.name + ": " + script);
            if (!this.reachable) {
                return new Result(255, "ssh: connect to host " + this.name + " port 22: No route to host\n");
            }
            if (script.contains("echo answers")) return new Result(0, "answers\n");
            if (script.contains("programs-install 'netbird'")) return new Result(0, "installed netbird\n");
            if (script.contains("cat /proc/net/route")) {
                return new Result(0, "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\n"
                    + "eth0\t00000000\t01002F0A\t0003\t0\t0\t0\t00000000\n"
                    + "eth0\t00002F0A\t00000000\t0001\t0\t0\t0\t0000FFFF\n");
            }
            if (script.contains("vpn-route 'ranges'")) return new Result(0, "scoped\n");
            if (script.contains("vpn-route 'down'")) {
                return this.downFails ? new Result(77, "hohenheim-helper: refused: the NetBird client could not be "
                    + "removed: E: dpkg was interrupted\n") : new Result(0, "down\n");
            }
            return new Result(1, "not answered here: " + script);
        }

        @Override
        public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
            this.asked.add(this.name + ": " + script);
            if (!this.reachable) {
                return new Result(255, "ssh: connect to host " + this.name + " port 22: No route to host\n");
            }
            String peerName = this.peerName;
            if (!script.contains("vpn-route 'up' '" + FakeNetbird.ADDRESS + "' '" + peerName + "' '")) {
                return new Result(1, "not answered here: " + script);
            }
            this.keys.add(input);
            if (this.upFails) {
                return new Result(77, "hohenheim-helper: refused: the NetBird client did not come up: login failed\n");
            }
            Map<String, Object> group = this.vpn.heldIn("/groups").stream()
                .filter(one -> ("Hohenheim " + this.shown + " local network router").equals(one.get("name")))
                .findFirst().orElseThrow();
            this.vpn.hold("/peers", object("id", this.peerId, "name", peerName, "ip", "100.92.0.9",
                "connected", true, "groups", List.of(object("id", group.get("id"), "name", group.get("name")))));
            this.vpn.groupPeers(group, List.of(this.peerId));
            return new Result(0, "up " + peerName + "\n");
        }
    }
}
