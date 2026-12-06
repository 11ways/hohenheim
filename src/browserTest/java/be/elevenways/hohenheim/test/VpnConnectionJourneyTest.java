package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.history.ActionModel;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import static be.elevenways.hohenheim.test.FakeNetbird.object;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The one VPN connection and the tools that replace mcp-netbird, against a NetBird in this process answering the
 * shapes NetBird's API documents: a save with a refused token stores nothing, an accepted one keeps the address, the
 * token encrypted and what the VPN answered; the Settings tab draws it; then every subject is read, made, changed by
 * the given values alone over the object as it stands, and deleted through the VPN's own API, each change an
 * operator's activity, a setup key never made and its key never shown, a refusal said in the VPN's words, and a token
 * the VPN stops accepting said on the connection from then on. A second journey has a server route its local network
 * into the VPN through its helper and takes it back, writing nothing while it is off or refused.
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

            // 10. The DNS settings, one object without an id, changed by the value given; the argument has its own
            //    name, the request NetBird's.
            McpHttpSession.Answer dns = admin.call("vpn_set", Map.of("about", "dns_settings",
                "dns_unmanaged_groups", List.of(FakeNetbird.GROUP_ALL)));
            assertThat(dns.text()).as("step 10: " + dns.text())
                .contains("Changed the VPN's DNS settings: dns_unmanaged_groups.");
            assertThat(vpn.last("PUT", "/dns/settings").body()).as("step 10: the DNSSettings")
                .isEqualTo(Map.of("disabled_management_groups", List.of(FakeNetbird.GROUP_ALL)));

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
    void aServerRoutesItsLocalNetworkIntoTheVpnUntilItIsTakenBack() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(server, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        String vpnPage = CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.VPN).toUrl();
        int kumulus = HostFixtures.admittedDockerHost("vr1-kumulus", 4096);
        int older = HostFixtures.admittedDockerHost("vr1-older", 4096);
        String peerName = "hohenheim-vr1-kumulus";
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        List<String> asked = new CopyOnWriteArrayList<>();
        List<String> keysGiven = new CopyOnWriteArrayList<>();
        try (FakeNetbird vpn = FakeNetbird.start()) {
            vpn.hold("/groups", object("id", "cs1grpoffice00000001", "name", "Office", "peers", List.of(),
                "resources", List.of()));
            // Kumulus's helper does vpn-route; its routes read 10.47.0.0/16 on eth0, the way its default leaves.
            // Enrolling puts its device in the group its key names, as NetBird does; the older server's helper
            // predates the verb.
            HostShell kumulusShell = new HostShell() {
                @Override
                public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                    asked.add(script);
                    if (script.contains("echo answers")) return new Result(0, "answers\n");
                    if (script.contains("programs-install 'netbird'")) return new Result(0, "installed netbird\n");
                    if (script.contains("cat /proc/net/route")) {
                        return new Result(0, "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\n"
                            + "eth0\t00000000\t01002F0A\t0003\t0\t0\t0\t00000000\n"
                            + "eth0\t00002F0A\t00000000\t0001\t0\t0\t0\t0000FFFF\n");
                    }
                    if (script.contains("vpn-route 'down'")) return new Result(0, "down\n");
                    return new Result(1, "not answered here: " + script);
                }

                @Override
                public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
                    asked.add(script);
                    if (!script.contains("vpn-route 'up' '" + FakeNetbird.ADDRESS + "' '" + peerName + "'")) {
                        return new Result(1, "not answered here: " + script);
                    }
                    keysGiven.add(input);
                    Map<String, Object> group = vpn.heldIn("/groups").stream()
                        .filter(one -> "Hohenheim vr1-kumulus local network router".equals(one.get("name")))
                        .findFirst().orElseThrow();
                    vpn.hold("/peers", object("id", "cs1peerkumulus000001", "name", peerName, "ip", "100.92.0.9",
                        "connected", true, "groups", List.of(object("id", group.get("id"), "name", group.get("name")))));
                    group.put("peers", List.of(object("id", "cs1peerkumulus000001", "name", peerName)));
                    return new Result(0, "up " + peerName + "\n");
                }
            };
            HostShell olderShell = (script, timeoutSeconds) -> {
                asked.add(script);
                return script.contains("echo answers") ? new HostShell.Result(0, "older\n")
                    : new HostShell.Result(1, "not answered here: " + script);
            };
            HostShell.SHELLS.install(row -> row != null && Objects.equals(row.get(HostModel.ID), kumulus) ? kumulusShell
                : row != null && Objects.equals(row.get(HostModel.ID), older) ? olderShell : real.of(row));

            // 1. A stored connection routes no server: the page and the read say nothing is installed or written for
            //    it, a round asks no server and sends the VPN nothing but reads.
            McpHttpSession.Answer saved = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "token", FakeNetbird.TOKEN));
            assertThat(saved.error()).as("step 1: " + saved.text()).isFalse();
            VpnWayIns.keepAll();
            String off = "No server routes its local network into the VPN: nothing is installed or written for it.";
            assertThat(adminGet(vpnPage).body()).as("step 1: the page").contains(off)
                .contains("Server that routes its local network into the VPN").contains("Groups that may reach it");
            assertThat(admin.call("vpn_read", Map.of("about", "connection")).text()).as("step 1: the read")
                .contains(off);
            assertThat(asked).as("step 1: no server asked").isEmpty();
            assertThat(vpn.requests()).as("step 1: only reads").allMatch(request -> request.method().equals("GET"));

            // 2. A group the VPN does not hold is refused in words, and a server that is none; nothing is stored.
            McpHttpSession.Answer unknown = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "lan_server", "vr1-kumulus", "lan_groups", "Nobody"));
            assertThat(unknown.error()).as("step 2: " + unknown.text()).isTrue();
            assertThat(unknown.text()).as("step 2: why").contains("The VPN has no group named Nobody.");
            McpHttpSession.Answer nowhere = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "lan_server", "vr1-elsewhere"));
            assertThat(nowhere.error()).as("step 2: " + nowhere.text()).isTrue();
            assertThat(stored().get(VpnConnectionModel.LAN_SERVER)).as("step 2: nothing stored").isNull();

            // 3. The server whose helper predates vpn-route: its round asks the helper, then makes nothing in the VPN
            //    and installs nothing, and the page says why.
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_server",
                "vr1-older")).error()).as("step 3: chosen").isFalse();
            assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(30))).as("step 3: the round settled").isTrue();
            assertThat(asked).as("step 3: only the helper was asked").isNotEmpty()
                .allMatch(script -> script.contains("echo answers"));
            assertThat(vpn.requests()).as("step 3: nothing written").allMatch(request -> request.method().equals("GET"));
            assertThat(VpnConnectionModel.lanMade().stream().map(field -> (Object) stored().get(field)).toList())
                .as("step 3: nothing kept").containsOnlyNulls();
            assertThat(adminGet(vpnPage).body()).as("step 3: the page says why")
                .contains("the privileged helper of vr1-older does not do this yet (version 22 is needed)")
                .contains("vr1-older is to route its own local network into the VPN");

            // 4. Kumulus, its own local network, reachable by the group Office: its client is installed through the
            //    helper and enrolled with a one-off key of its own group, and the VPN holds a network leading to
            //    10.47.0.0/16 with that group as its masquerading router and Office's rule to it.
            asked.clear();
            int before = vpn.requests().size();
            McpHttpSession.Answer on = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "lan_server", "vr1-kumulus", "lan_groups", "Office"));
            assertThat(on.error()).as("step 4: " + on.text()).isFalse();
            assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(30))).as("step 4: the round settled").isTrue();
            Row routing = stored();
            assertThat((Integer) routing.get(VpnConnectionModel.LAN_ENROLLED_ON)).as("step 4: enrolled on kumulus")
                .isEqualTo(kumulus);
            assertThat((String) routing.get(VpnConnectionModel.LAN_PEER)).as("step 4: its device").isEqualTo(peerName);
            assertThat(routing.get(VpnConnectionModel.LAN_TROUBLE)).as("step 4: no trouble left").isNull();
            String group = routing.get(VpnConnectionModel.LAN_GROUP);
            String network = routing.get(VpnConnectionModel.LAN_NETWORK);
            String resource = routing.get(VpnConnectionModel.LAN_RESOURCES);
            String key = routing.get(VpnConnectionModel.LAN_SETUP_KEY);
            String policy = routing.get(VpnConnectionModel.LAN_POLICIES);
            List<String> writes = vpn.requests().subList(before, vpn.requests().size()).stream()
                .filter(request -> !request.method().equals("GET")).map(request -> request.method() + " "
                    + request.path()).toList();
            assertThat(writes).as("step 4: exactly these made").containsExactly("POST /groups", "POST /networks",
                "POST /networks/" + network + "/resources", "POST /networks/" + network + "/routers", "POST /policies",
                "POST /setup-keys");
            assertThat(vpn.held("/networks/" + network + "/resources", resource)).as("step 4: the range")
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
            assertThat(asked).as("step 4: the helper asked, the client installed through it, the routes read")
                .anyMatch(script -> script.contains("echo answers"))
                .anyMatch(script -> script.contains("programs-install 'netbird'"))
                .anyMatch(script -> script.contains("cat /proc/net/route"))
                .as("step 4: and enrolled once").filteredOn(script -> script.contains("vpn-route 'up'")).hasSize(1);
            assertThat(keysGiven).as("step 4: the key on stdin alone")
                .containsExactly(vpn.held("/setup-keys", key).get("key") + "\n");
            assertThat(asked).as("step 4: and in no argument").noneMatch(script -> script.contains(
                String.valueOf(vpn.held("/setup-keys", key).get("key"))));
            assertThat(ProgramUses.VPN_LAN_ROUTE.neededOn(Models.get(HostModel.class).findById(kumulus)))
                .as("step 4: kumulus's page lists the client among what it needs").contains(ServerPrograms.NETBIRD);
            String page = adminGet(vpnPage).body();
            assertThat(page).as("step 4: the page")
                .contains("vr1-kumulus routes its own local network into the VPN as the device " + peerName + ".")
                .contains("Devices of the group Office may reach it.").doesNotContain("Last trouble");
            assertThat(admin.call("vpn_read", Map.of("about", "connection")).text()).as("step 4: the read")
                .contains("as the device " + peerName);

            // 5. The next round finds everything standing: it writes nothing and asks no server.
            asked.clear();
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            assertThat(vpn.requests().subList(before, vpn.requests().size())).as("step 5: only reads")
                .allMatch(request -> request.method().equals("GET"));
            assertThat(asked).as("step 5: no install, no enrollment").noneMatch(script -> script.contains("helper"));

            // 6. Taken back: exactly what was made is deleted, the rule first and the group last with the device in
            //    it, the client taken off kumulus; Office and everything else of the VPN stays.
            asked.clear();
            before = vpn.requests().size();
            assertThat(admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS, "lan_server", "none"))
                .error()).as("step 6: taken back").isFalse();
            assertThat(VpnWayIns.awaitIdle(Duration.ofSeconds(30))).as("step 6: the round settled").isTrue();
            assertThat(vpn.requests().subList(before, vpn.requests().size()).stream()
                    .filter(request -> request.method().equals("DELETE")).map(FakeNetbird.Request::path).toList())
                .as("step 6: exactly these deleted").containsExactly("/policies/" + policy, "/networks/" + network,
                    "/setup-keys/" + key, "/peers/cs1peerkumulus000001", "/groups/" + group);
            assertThat(vpn.requests().subList(before, vpn.requests().size())).as("step 6: nothing made")
                .noneMatch(request -> request.method().equals("POST") || request.method().equals("PUT"));
            assertThat(asked).as("step 6: the client taken off kumulus").anyMatch(script ->
                script.contains("vpn-route 'down'"));
            Row back = stored();
            assertThat(VpnConnectionModel.lanMade().stream().map(field -> (Object) back.get(field)).toList())
                .as("step 6: no id kept").containsOnlyNulls();
            assertThat(back.get(VpnConnectionModel.LAN_ENROLLED_ON)).as("step 6: enrolled nowhere").isNull();
            assertThat(vpn.held("/groups", "cs1grpoffice00000001")).as("step 6: Office stays").isNotNull();
            assertThat(vpn.held("/policies", FakeNetbird.POLICY)).as("step 6: the default rule stays").isNotNull();
            assertThat(adminGet(vpnPage).body()).as("step 6: the page").contains(off);

            // 7. A VPN that refuses the token: choosing kumulus again is refused in its words, nothing is stored and
            //    nothing is written or installed.
            asked.clear();
            before = vpn.requests().size();
            vpn.accept("nbp_rotated");
            McpHttpSession.Answer refused = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "lan_server", "vr1-kumulus"));
            assertThat(refused.error()).as("step 7: " + refused.text()).isTrue();
            assertThat(refused.text()).as("step 7: why").contains("The VPN refused the token");
            assertThat(stored().get(VpnConnectionModel.LAN_SERVER)).as("step 7: nothing stored").isNull();
            assertThat(vpn.requests().subList(before, vpn.requests().size())).as("step 7: nothing written")
                .allMatch(request -> request.method().equals("GET"));
            assertThat(asked).as("step 7: no server asked").isEmpty();
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            HostFixtures.remove(kumulus);
            HostFixtures.remove(older);
        }
    }

    private static Row stored() {
        return Objects.requireNonNull(Models.get(VpnConnectionModel.class).findById(VpnConnectionModel.SINGLETON_ID));
    }
}
