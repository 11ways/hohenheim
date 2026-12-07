package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSettings;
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
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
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
import java.util.LinkedHashMap;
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
 * into the VPN through its helper, fail and retry only after its wait, move to another server while the first cannot
 * be reached, and be taken back, also while the VPN refuses the token, writing nothing while it is off; then move to
 * the install's own server (row "local", as on every install) while another install holds the range, through a
 * resource name another network holds and the null NetBird answers for a network without resources, to the end.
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
            VpnWayIns.keepAll();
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
            VpnWayIns.keepAll();
            assertThat(writes(vpn, before)).as("step 5: nothing written within the wait").isEmpty();
            assertThat(asked).as("step 5: no server asked within the wait").isEmpty();
            Now.setOffset(Duration.ofMinutes(2));
            VpnWayIns.keepAll();
            assertThat(writes(vpn, before)).as("step 5: the last key deleted, then one made")
                .containsExactly("DELETE /setup-keys/" + firstKey, "POST /setup-keys");
            assertThat((Integer) stored().get(VpnConnectionModel.LAN_FAILURES)).as("step 5: two failures")
                .isEqualTo(2);
            assertThat(vpn.heldIn("/setup-keys")).as("step 5: one key of Hohenheim's out at a time")
                .filteredOn(key -> String.valueOf(key.get("name")).startsWith("Hohenheim")).hasSize(1);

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
            kumulus.downFails = false;
            VpnWayIns.keepAll();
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
            //     what was made in the VPN stays, said so, until a token is accepted again; then it is deleted.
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
                + "route a local network stays until the VPN accepts a token again; then it is deleted.");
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

            // 16. A device an older build enrolled as hohenheim-local, and a resource it made under the bare range:
            //     the first round of this build writes nothing and asks no server; the page names the device as the
            //     VPN does.
            vpn.held("/peers", own.peerId).put("name", "hohenheim-local");
            vpn.held(emptyRead, resource49).put("name", "10.49.0.0/16");
            asked.clear();
            before = vpn.requests().size();
            VpnWayIns.keepAll();
            assertThat(writes(vpn, before)).as("step 16: nothing written").isEmpty();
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
            Map<String, Object> networkHeld = vpn.held("/networks", ownNetwork);
            Object routersHeld = networkHeld.get("routers");
            List<Object> madeBefore = VpnConnectionModel.lanMade().stream().map(field -> (Object) standing.get(field))
                .toList();
            List<WrongList> rows = List.of(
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
            group.put("peers", List.of(object("id", this.peerId, "name", peerName)));
            return new Result(0, "up " + peerName + "\n");
        }
    }
}
