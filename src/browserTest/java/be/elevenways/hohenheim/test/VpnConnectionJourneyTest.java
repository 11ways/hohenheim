package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.history.ActionModel;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.test.FakeNetbird.object;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The one VPN connection and the tools that replace mcp-netbird, against a NetBird in this process answering the
 * shapes NetBird's API documents: a save with a refused token stores nothing, an accepted one keeps the address, the
 * token encrypted and what the VPN answered; the Settings tab draws it; then every subject is read, made, changed by
 * the given values alone over the object as it stands, and deleted through the VPN's own API, each change an
 * operator's activity, a setup key never made and its key never shown, a refusal said in the VPN's words, and a token
 * the VPN stops accepting said on the connection from then on.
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
}
