package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.DnsZonePeerModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.dns.DnsZoneSnapshot;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.InternalDnsTxtPublisher;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.hohenheim.server.task.PollVpnNames;
import be.elevenways.hohenheim.server.tls.DnsTxtRecord;
import be.elevenways.hohenheim.server.tls.OrderPreCheck;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.server.vpn.VpnDeviceNames;
import be.elevenways.hohenheim.server.vpn.VpnDnsListener;
import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.Test;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Record;
import org.xbill.DNS.SimpleResolver;
import org.xbill.DNS.Type;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.FakeNetbird.object;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The private names (design DESIGN-own-networks section 5 and 6) through the real MCP endpoint, the panel and the
 * store's three sides, against a NetBird in this process: an operator gives a real zone the label its private names
 * live under; an app on a network of one's own and the VPN's devices are answered inside under it and are no such name
 * to the world; the devices' listener on the server's own VPN address answers their names over real UDP; the VPN is
 * told, once, which servers answer the ending; colliding names are refused or left unnamed in words; a changed label
 * renames everything; a certificate's proof for a private name lands in the public zone and goes again, through a
 * signed zone's unsigned hand-over too; and the last names stay while the VPN is silent. Nothing at all is written to
 * the VPN until its switch is on and a zone carries the label; switched off, Hohenheim's group is deleted once.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class PrivateNamesJourneyTest extends HohenheimHttpTestBase {

    @Test
    void privateNamesAnswerOnlyInsideAndTheVpnIsToldWhoAnswersThem() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(server, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        String tag = McpCalls.letters().toLowerCase();
        String origin = "pn" + tag + ".example";
        String other = "po" + tag + ".example";
        String lab = "lab-" + tag;
        String interfaceWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.VPN_INTERFACE);
        Integer portWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_PORT);
        String nameWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Cluster.NAME);
        try (FakeNetbird vpn = FakeNetbird.start()) {
            // 1. The VPN is connected before any zone carries the label: the switch is off, as on every stored
            //    connection. A poll names the devices inside and only reads the VPN; switched on without a label,
            //    still only reads; switched off with no group of Hohenheim's, nothing is deleted. The read says each.
            McpHttpSession.Answer connected = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "token", FakeNetbird.TOKEN));
            assertThat(connected.error()).as("step 1: " + connected.text()).isFalse();
            assertThat(VpnConnections.sendsPrivateNames()).as("step 1: off by default").isFalse();
            VpnDeviceNames.poll();
            assertThat(PrivateNamesWorld.deviceNames()).as("step 1: the devices' names")
                .containsExactly("kumulus-phone=100.92.0.2", "lambik-laptop=100.92.0.1");
            assertThat(vpn.requests()).as("step 1: off, no label: only reads").isNotEmpty()
                .allMatch(request -> request.method().equals("GET"));
            assertThat(admin.call("vpn_read", Map.of("about", "connection")).text()).as("step 1: the read, off")
                .contains("Private-name questions are not sent to Hohenheim: the devices do not ask Hohenheim, and "
                    + "nothing is written to the VPN.");
            McpHttpSession.Answer onAlone = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "send_private_names", true));
            assertThat(onAlone.error()).as("step 1: " + onAlone.text()).isFalse();
            assertThat(VpnConnections.sendsPrivateNames()).as("step 1: switched on").isTrue();
            VpnDeviceNames.poll();
            assertThat(writes(vpn)).as("step 1: on, no label: only reads").isZero();
            assertThat(admin.call("vpn_read", Map.of("about", "connection")).text()).as("step 1: the read, no label")
                .contains("Private-name questions are to be sent to Hohenheim, but no zone carries the private "
                    + "names' label: nothing is written to the VPN until one does.");
            McpHttpSession.Answer offAlone = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "send_private_names", false));
            assertThat(offAlone.text()).as("step 1: off, no group to delete")
                .contains("Saved: the VPN at vpn.example.test answered").doesNotContain("deleted");
            assertThat(writes(vpn)).as("step 1: off, nothing deleted").isZero();

            //    made at once, inside only, and the zone's page says where the private names live, with the words of
            //    board FO154 screen 5: a Private names card on the real zone, "Private, under" it in the zones list, and
            //    the private zone's own lead. A second zone with a label and the label way-in are refused in words.
            McpHttpSession.Answer made = admin.call("domain_set", Map.of("origin", origin, "private_names", "vpn"));
            assertThat(made.error()).as("step 2: " + made.text()).isFalse();
            String ending = "vpn." + origin;
            assertThat(PrivateNames.ending()).as("step 2: the ending").isEqualTo(ending);
            Row real = Objects.requireNonNull(Models.get(DnsZoneModel.class).findByOrigin(origin));
            Row privateZone = Objects.requireNonNull(Models.get(DnsZoneModel.class).findByOrigin(ending),
                "step 2: the private zone");
            assertThat((Object) privateZone.get(DnsZoneModel.INSIDE_ONLY)).as("step 2: inside only").isEqualTo(true);
            McpHttpSession.Answer second = admin.call("domain_set", Map.of("origin", other, "private_names", "lan"));
            assertThat(second.text()).as("step 2: a second label").contains("The private names already live under "
                + ending);
            assertThat(Models.get(DnsZoneModel.class).findByOrigin(other)).as("step 2: nothing written").isNull();
            McpHttpSession.Answer wayIn = admin.call("domain_set", Map.of("code", origin, "private_names", "way-in"));
            assertThat(wayIn.text()).as("step 2: way-in").contains("never way-in");
            String page = adminGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES,
                real.get(DnsZoneModel.ID), HohenheimSlugs.Tab.RECORDS).toUrl()).body();
            assertThat(page).as("step 2: the real zone's Private names card").contains("data-hh-private-names")
                .contains("They live under " + ending)
                .contains("Every app on a network and every device of the VPN has a name with this ending.");
            assertThat(adminGet(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES).toUrl()).body())
                .as("step 2: the zones list").contains("Private, under " + origin);
            assertThat(adminGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES,
                privateZone.get(DnsZoneModel.ID), HohenheimSlugs.Tab.RECORDS).toUrl()).body())
                .as("step 2: the private zone's own page")
                .contains("Hohenheim makes these names itself.").doesNotContain("data-hh-private-names");
            assertThat(writes(vpn)).as("step 2: the label given, the switch off: nothing written").isZero();

            // 3. An app on a network of one's own is answered inside under the ending, "no such record" for a type it
            //    lacks; the world asking the public side hears no such name, of it and of any private name, even with
            //    a wildcard in the real zone that answers every other name of it.
            String[] member = PrivateNamesWorld.network(lab, "pc-1").split(" ");
            String pc = "pc-1." + lab + "." + ending;
            assertThat(member[0]).as("step 3: its name").isEqualTo(pc);
            assertThat(PrivateNamesWorld.dig(pc, "A", "inside")).as("step 3: inside").isEqualTo("NOERROR A:" + member[1]);
            assertThat(PrivateNamesWorld.dig(pc, "AAAA", "inside")).as("step 3: a type it lacks").isEqualTo("NOERROR -");
            assertThat(PrivateNamesWorld.dig("nothing." + ending, "A", "inside")).as("step 3: an unknown name inside")
                .isEqualTo("NXDOMAIN -");
            PrivateNamesWorld.record(real.get(DnsZoneModel.ID), "*", DnsRecordModel.TYPE_A, "192.0.2.80");
            assertThat(PrivateNamesWorld.dig("films." + origin, "A", "public")).as("step 3: the zone's wildcard")
                .isEqualTo("NOERROR A:192.0.2.80");
            assertThat(PrivateNamesWorld.dig("films." + ending, "A", "public")).as("step 3: no wildcard under the ending")
                .isEqualTo("NXDOMAIN -");
            assertThat(PrivateNamesWorld.dig(pc, "A", "public")).as("step 3: the world").isEqualTo("NXDOMAIN -");
            assertThat(PrivateNamesWorld.dig(ending, "SOA", "public")).as("step 3: the ending to the world")
                .isEqualTo("NXDOMAIN -");
            //    A nameserver outside Hohenheim copying the zone is no server this rule reaches: the zone's page says
            //    in one line that its copy answers under the ending, and says nothing once it copies no more.
            int outside = DnsFixtures.apiPeer("v2-outside-" + tag, null);
            int copying = DnsFixtures.linkZonePeer(real.get(DnsZoneModel.ID), outside);
            String outsideLine = "A nameserver outside Hohenheim keeps a copy of this zone, and a wildcard of it covers "
                + ending + ": that copy answers names under " + ending + " to the world";
            assertThat(adminGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES,
                real.get(DnsZoneModel.ID), HohenheimSlugs.Tab.RECORDS).toUrl()).body()).as("step 3: an outside copy")
                .contains(outsideLine);
            HardDeletes.byId(Models.get(DnsZonePeerModel.class), copying);
            HardDeletes.byId(Models.get(DnsPeerModel.class), outside);
            assertThat(adminGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES,
                real.get(DnsZoneModel.ID), HohenheimSlugs.Tab.RECORDS).toUrl()).body()).as("step 3: no outside copy")
                .doesNotContain(outsideLine);

            // 4. This server is one of the VPN's devices (its loopback stands in for wt0). With the label and the
            //    switch off, a poll still only reads. Switched on, one poll names the devices inside under the
            //    ending, never to the world, and the listener on the VPN address answers them over UDP and nothing
            //    else. A group of Hohenheim's name sending exactly the ending, while no id is stored, is almost surely
            //    Hohenheim's own lost one: the round is refused in words naming it and nothing is written, never
            //    adopted by its name. Once it is gone, an operator's own group of Hohenheim's name sending other
            //    domains is left alone, and NetBird takes a name once: Hohenheim makes its own under its name and
            //    this server's, naming where this server answers, finds it again by the id NetBird gave, and the read
            //    says under which name it stands.
            int port = FreePorts.tcpAndUdp();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.VPN_INTERFACE, "lo");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, port);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, "Kumulus");
            String lost = "cs1nsg00000000000009";
            vpn.hold("/dns/nameservers", object("id", lost, "name", "Hohenheim private names",
                "description", "Kept by Hohenheim", "nameservers", List.of(server("127.0.0.1", port)), "enabled", true,
                "groups", List.of(FakeNetbird.GROUP_ALL), "primary", false, "domains", List.of(ending),
                "search_domains_enabled", false));
            PollVpnNames task = new PollVpnNames();
            task.executor(new DefaultTaskContext(task));
            assertThat(writes(vpn)).as("step 4: the label, the switch off: only reads").isZero();
            McpHttpSession.Answer saved = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "send_private_names", true));
            assertThat(saved.error()).as("step 4: " + saved.text()).isFalse();
            VpnDeviceNames.poll();
            assertThat(writes(vpn)).as("step 4: Hohenheim's lost own group: nothing written").isZero();
            assertThat(VpnConnections.nameserverGroup()).as("step 4: and no id stored, none adopted").isNull();
            String refusedRead = admin.call("vpn_read", Map.of("about", "connection")).text();
            assertThat(refusedRead).as("step 4: " + refusedRead)
                .contains("A name server group in the VPN is already called Hohenheim private names and sends exactly"
                    + " the questions Hohenheim's would: most likely Hohenheim made it and lost track of it. Delete it"
                    + " in the VPN, or rename it if it is your own; Hohenheim then makes its own.")
                .doesNotContain("Hohenheim keeps its rule there as");
            vpn.remove("/dns/nameservers", lost);
            String operators = "cs1nsg00000000000001";
            Map<String, Object> operatorsGroup = object("id", operators, "name", "Hohenheim private names",
                "description", "an operator's own", "nameservers", List.of(server("100.92.0.2", 5354)), "enabled", true,
                "groups", List.of(FakeNetbird.GROUP_ALL), "primary", false, "domains", List.of("old.example"),
                "search_domains_enabled", false);
            vpn.hold("/dns/nameservers", operatorsGroup);
            VpnDeviceNames.poll();
            assertThat(PrivateNamesWorld.deviceNames()).as("step 4: the devices' names")
                .containsExactly("kumulus-phone=100.92.0.2", "lambik-laptop=100.92.0.1");
            String laptop = "lambik-laptop." + ending;
            assertThat(PrivateNamesWorld.dig(laptop, "A", "inside")).as("step 4: inside").isEqualTo("NOERROR A:100.92.0.1");
            assertThat(PrivateNamesWorld.dig(laptop, "A", "public")).as("step 4: the world").isEqualTo("NXDOMAIN -");
            assertThat(VpnDnsListener.boundTo()).as("step 4: the VPN address").isEqualTo("127.0.0.1");
            assertThat(udp(port, laptop)).as("step 4: over UDP on the VPN address").isEqualTo("NOERROR A:100.92.0.1");
            assertThat(udp(port, pc)).as("step 4: no app's name there").isEqualTo("NXDOMAIN -");
            assertThat(udp(port, "www." + origin)).as("step 4: no public zone there").isEqualTo("REFUSED -");
            String group = Objects.requireNonNull(VpnConnections.nameserverGroup(), "step 4: the id NetBird gave");
            assertThat(group).as("step 4: its own group").isNotEqualTo(operators);
            assertThat(vpn.held("/dns/nameservers", operators)).as("step 4: the operator's group, untouched")
                .isEqualTo(operatorsGroup);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", "Hohenheim private names (Kumulus)");
            body.put("description", "Kept by Hohenheim: questions for " + ending + " go to the servers answering them");
            body.put("nameservers", List.of(server("127.0.0.1", port)));
            body.put("enabled", true);
            body.put("groups", List.of(FakeNetbird.GROUP_ALL));
            body.put("primary", false);
            body.put("domains", List.of(ending));
            body.put("search_domains_enabled", false);
            assertThat(Json.stringify(vpn.last("POST", "/dns/nameservers").body()))
                .as("step 4: the nameserver group NetBird receives").isEqualTo(Json.stringify(body));
            long writes = writes(vpn);
            VpnDeviceNames.poll();
            assertThat(writes(vpn)).as("step 4: in step, nothing sent again").isEqualTo(writes);
            McpHttpSession.Answer resaved = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS));
            assertThat(resaved.error()).as("step 4: " + resaved.text()).isFalse();
            assertThat(VpnConnections.sendsPrivateNames()).as("step 4: left out, the switch stays on").isTrue();
            assertThat(writes(vpn)).as("step 4: left out, nothing deleted").isEqualTo(writes);
            assertThat(vpn.requests()).as("step 4: nothing sent to the operator's group")
                .noneMatch(request -> request.path().equals("/dns/nameservers/" + operators));
            String read = admin.call("vpn_read", Map.of("about", "connection")).text();
            assertThat(read).as("step 4: " + read)
                .contains("The devices are named under " + ending + ", answered on 127.0.0.1:" + port + ".")
                .contains("The VPN sends questions for " + ending + " to 127.0.0.1:" + port + ".")
                .contains("A name server group in the VPN is already called Hohenheim private names, and the"
                    + " VPN allows a name only once: Hohenheim keeps its rule there as Hohenheim private names"
                    + " (Kumulus).");
            //    The private zone's page lists each name with what made it: the app's network, or the VPN.
            String names = adminGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES,
                privateZone.get(DnsZoneModel.ID), HohenheimSlugs.Tab.RECORDS).toUrl()).body();
            //    (Each name is a row; its Belongs to cell is the first link after it, its words a microcopy element.)
            assertThat(names).as("step 4: the private zone's names")
                .containsPattern("(?s)data-hh-private-zone-name=\"" + Pattern.quote(pc)
                    + "\".*?href=\"[^\"]*/networks/\\d+/page/summary\"><pb-microcopy[^>]*>" + Pattern.quote(lab) + "<")
                .containsPattern("(?s)data-hh-private-zone-name=\"" + Pattern.quote(laptop)
                    + "\".*?href=\"[^\"]*/vpn\"><pb-microcopy[^>]*>The VPN<");

            // 4b. A positive port change moves both transports and the VPN's group together.
            int moved = FreePorts.tcpAndUdp();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, moved);
            assertThat(VpnDnsListener.answersOn()).isEqualTo("127.0.0.1:" + port);
            task.executor(new DefaultTaskContext(task));
            assertThat(VpnDnsListener.answersOn()).isEqualTo("127.0.0.1:" + moved);
            assertThat(udp(moved, laptop)).isEqualTo("NOERROR A:100.92.0.1");
            assertThat(query(moved, laptop, true)).isEqualTo("NOERROR A:100.92.0.1");
            body.put("nameservers", List.of(server("127.0.0.1", moved)));
            assertThat(Json.stringify(vpn.last("PUT", "/dns/nameservers/" + group).body()))
                .isEqualTo(Json.stringify(body));
            try (ServerSocket tcp = new ServerSocket(port, 1, InetAddress.getLoopbackAddress());
                 DatagramSocket datagram = new DatagramSocket(port, InetAddress.getLoopbackAddress())) {
                assertThat(tcp.getLocalPort()).isEqualTo(datagram.getLocalPort());
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, port);
            task.executor(new DefaultTaskContext(task));

            // 5. Colliding names: a device named like the network or way-in gets no name and the VPN's read says why;
            //    a network named like a device is refused in words.
            vpn.addPeer("cs1peer0000000000003", lab, "100.92.0.3");
            vpn.addPeer("cs1peer0000000000004", "way-in", "100.92.0.4");
            VpnDeviceNames.poll();
            assertThat(PrivateNamesWorld.deviceNames()).as("step 5: still two names")
                .containsExactly("kumulus-phone=100.92.0.2", "lambik-laptop=100.92.0.1");
            String unnamed = admin.call("vpn_read", Map.of("about", "connection")).text();
            assertThat(unnamed).as("step 5: " + unnamed)
                .contains(lab + " gets no name: " + lab + " is the name of a network of one's own.")
                .contains("way-in gets no name: way-in is the name of the way in.");
            Row host = Objects.requireNonNull(Models.get(HostModel.class).findByName("v2-" + lab + "-host"));
            String hostCode = McpCalls.code(HostModel.MODEL_ID, host.get(HostModel.ID), TenantConduits.operator());
            McpHttpSession.Answer named = admin.call("network_set", Map.of("server", hostCode, "name",
                "lambik-laptop"));
            assertThat(named.text()).as("step 5: a network named like a device")
                .contains("lambik-laptop is the name of a device of the VPN");
            vpn.removePeer("cs1peer0000000000003");
            vpn.removePeer("cs1peer0000000000004");

            // 6. A certificate holds a private name: the zone's page counts it. The label changes to lan: every
            //    private name follows at once, the old private zone goes, the VPN's group moves to the new ending in
            //    the same act, and the certificate is no longer renewed. Switched off, the zone keeps its private
            //    names answering, and its page says so.
            int certificate = PrivateNamesWorld.certificate(pc);
            String counted = adminGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES,
                real.get(DnsZoneModel.ID), HohenheimSlugs.Tab.RECORDS).toUrl()).body();
            assertThat(counted).as("step 6: the count")
                .contains("1 certificate holds a private name: a change of the label stops renewing it");
            McpHttpSession.Answer renamed = admin.call("domain_set", Map.of("code", origin, "private_names", "lan"));
            assertThat(renamed.error()).as("step 6: " + renamed.text()).isFalse();
            String lan = "lan." + origin;
            String pcLan = "pc-1." + lab + "." + lan;
            assertThat(Models.get(DnsZoneModel.class).findByOrigin(ending)).as("step 6: the old zone").isNull();
            assertThat(PrivateNamesWorld.dig(pcLan, "A", "inside")).as("step 6: the app").isEqualTo("NOERROR A:"
                + member[1]);
            assertThat(PrivateNamesWorld.dig("lambik-laptop." + lan, "A", "inside")).as("step 6: a device")
                .isEqualTo("NOERROR A:100.92.0.1");
            assertThat(PrivateNamesWorld.dig(pc, "A", "inside")).as("step 6: the old name").isEqualTo("REFUSED -");
            assertThat(Json.stringify(vpn.last("PUT", "/dns/nameservers/" + group).body()))
                .as("step 6: the group's domain, no poll between").contains("\"domains\":[\"" + lan + "\"]");
            assertThat((Object) Models.get(CertificateModel.class).findById(certificate).get(CertificateModel.AUTO_RENEW))
                .as("step 6: the certificate of the old name").isEqualTo(false);
            McpHttpSession.Answer switchedOff = admin.call("domain_set", Map.of("code", origin, "enabled", false));
            assertThat(switchedOff.error()).as("step 6: " + switchedOff.text()).isFalse();
            assertThat(PrivateNames.ending()).as("step 6: switched off, the same ending").isEqualTo(lan);
            assertThat(PrivateNamesWorld.dig(pcLan, "A", "inside")).as("step 6: switched off, still answered")
                .isEqualTo("NOERROR A:" + member[1]);
            assertThat(adminGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES,
                real.get(DnsZoneModel.ID), HohenheimSlugs.Tab.RECORDS).toUrl()).body()).as("step 6: its page")
                .contains("They live under " + lan + " and still answer while this zone is off");
            McpHttpSession.Answer switchedOn = admin.call("domain_set", Map.of("code", origin, "enabled", true));
            assertThat(switchedOn.error()).as("step 6: " + switchedOn.text()).isFalse();

            // 7. A certificate for a private name: an HTTP-01 order is refused before anything is asked; the DNS-01
            //    proof lands in the PUBLIC real zone, answered to the world, never inside, and goes again.
            assertThat(OrderPreCheck.refusal(List.of(pcLan), OrderPreCheck.Placement.ASKED))
                .as("step 7: HTTP-01").extracting(copy -> copy.key()).isEqualTo("private_name_needs_dns");
            String challenge = "_acme-challenge." + pcLan;
            DnsTxtRecord proof = new DnsTxtRecord(challenge, "proof-" + tag);
            InternalDnsTxtPublisher publisher = new InternalDnsTxtPublisher();
            publisher.publish(proof);
            Row proofRow = Models.get(DnsRecordModel.class).find().noCache()
                .where(DnsRecordModel.TYPE.eq(DnsRecordModel.TYPE_TXT))
                .where(DnsRecordModel.NAME.eq("_acme-challenge.pc-1." + lab + ".lan")).first();
            assertThat(proofRow).as("step 7: the proof's row").isNotNull();
            assertThat((Object) proofRow.get(DnsRecordModel.ZONE_ID)).as("step 7: in the real zone")
                .isEqualTo(real.get(DnsZoneModel.ID));
            assertThat(PrivateNamesWorld.dig(challenge, "TXT", "public")).as("step 7: the world reads it")
                .isEqualTo("NOERROR TXT:\"proof-" + tag + "\"");
            assertThat(PrivateNamesWorld.dig(challenge, "TXT", "inside")).as("step 7: never inside")
                .isEqualTo("NXDOMAIN -");
            publisher.cleanup(proof);
            assertThat(PrivateNamesWorld.dig(challenge, "TXT", "public")).as("step 7: gone again")
                .isEqualTo("NXDOMAIN -");

            // 8. The real zone is signed: the ending is handed over unsigned (NS to the zone's own primary, no DS),
            //    the world gets the ending's empty zone and the proof from it, the DS question the parent's answer.
            McpHttpSession.Answer signed = admin.call("domain_set", Map.of("code", origin, "dnssec", true));
            assertThat(signed.error()).as("step 8: " + signed.text()).isFalse();
            publisher.publish(proof);
            DnsZoneStore.INSTANCE.reload();
            DnsZoneSnapshot parent = Objects.requireNonNull(DnsZoneStore.INSTANCE.getZone(origin));
            Name cut = Name.fromString(lan + ".");
            assertThat(parent.getRrset(cut, Type.NS)).as("step 8: the hand-over's NS").singleElement()
                .extracting(Record::rdataToString).isEqualTo("ns1." + origin + ".");
            assertThat(parent.getRrset(cut, Type.DS)).as("step 8: no DS").isNull();
            assertThat(PrivateNamesWorld.dig(challenge, "TXT", "public")).as("step 8: the proof, handed over")
                .isEqualTo("NOERROR TXT:\"proof-" + tag + "\"");
            assertThat(PrivateNamesWorld.dig("nas." + lab + "." + lan, "A", "public"))
                .as("step 8: still no such name to the world").isEqualTo("NXDOMAIN -");
            assertThat(PrivateNamesWorld.dig(pcLan, "A", "public"))
                .as("step 8: above the proof, an empty name, no address").isEqualTo("NOERROR -");
            assertThat(PrivateNamesWorld.dig(lan, "DS", "public"))
                .as("step 8: DS, the parent's").isEqualTo("NOERROR -");
            assertThat(PrivateNamesWorld.dig(pcLan, "A", "inside")).as("step 8: inside unchanged")
                .isEqualTo("NOERROR A:" + member[1]);
            publisher.cleanup(proof);

            // 9. The VPN answers something that is no list, of its devices or of its groups, or goes silent: a poll
            //    changes nothing, the last names stay answered, the group stays as it was. Its list of groups refused
            //    two minutes running is logged once and said on the read with its time; a true list takes it back.
            long before = writes(vpn);
            for (Object instead : new Object[] {object("message", "maintenance"), null}) {
                vpn.answerInstead("/peers", instead);
                assertThatThrownBy(() -> task.executor(new DefaultTaskContext(task))).isInstanceOf(Violations.class);
                assertThat(PrivateNamesWorld.deviceNames()).as("step 9: no list of devices, the names stay")
                    .containsExactly("kumulus-phone=100.92.0.2", "lambik-laptop=100.92.0.1");
            }
            vpn.answerTruly("/peers");
            List<String> said = new CopyOnWriteArrayList<>();
            BlastLog.LogSink sinkBefore = BlastLog.getLogSink();
            BlastLog.setLogSink(args -> {
                said.add(args.length > 0 ? String.valueOf(args[0]) : "");
                if (sinkBefore != null) {
                    sinkBefore.log(args);
                }
            });
            try {
                vpn.answerInstead("/dns/nameservers", object("message", "maintenance"));
                assertThat(partialPoll()).contains("The VPN's rule for the private names could not be kept in step on");
                VpnDeviceNames.poll();
            } finally {
                BlastLog.setLogSink(sinkBefore);
            }
            assertThat(writes(vpn))
                .as("step 9: nothing made, changed or deleted").isEqualTo(before);
            assertThat(vpn.held("/dns/nameservers", group)).as("step 9: the group stays").isNotNull();
            assertThat(said).as("step 9: the refused rounds logged once").filteredOn(line -> line.startsWith("VPN"))
                .containsExactly("VPN: the rule");
            assertThat(admin.call("vpn_read", Map.of("about", "connection")).text()).as("step 9: the read")
                .contains("The VPN's rule for the private names could not be kept in step on");
            vpn.answerTruly("/dns/nameservers");
            task.executor(new DefaultTaskContext(task));
            assertThat(admin.call("vpn_read", Map.of("about", "connection")).text()).as("step 9: in step again")
                .doesNotContain("could not be kept in step");

            // 10. Switched off: Hohenheim's group is deleted once, by its id, and the save says so; the operator's
            //     group stays; polls then write nothing, and the read says nothing is sent.
            McpHttpSession.Answer off = admin.call("vpn_connection_set", Map.of("address", FakeNetbird.ADDRESS,
                "send_private_names", false));
            assertThat(off.text()).as("step 10: " + off.text())
                .contains("Hohenheim's rule for the private names was deleted from the VPN");
            VpnDeviceNames.poll();
            VpnDeviceNames.poll();
            assertThat(vpn.requests().stream().filter(request -> !request.method().equals("GET")).skip(before)
                .map(request -> request.method() + " " + request.path()).toList())
                .as("step 10: one delete, then nothing").containsExactly("DELETE /dns/nameservers/" + group);
            assertThat(vpn.held("/dns/nameservers", group)).as("step 10: the group is gone").isNull();
            assertThat(vpn.held("/dns/nameservers", operators)).as("step 10: the operator's stays")
                .isEqualTo(operatorsGroup);
            assertThat(VpnConnections.nameserverGroup()).as("step 10: no id kept").isNull();
            assertThat(admin.call("vpn_read", Map.of("about", "connection")).text()).as("step 10: the read")
                .contains("Private-name questions are not sent to Hohenheim")
                .doesNotContain("The VPN sends questions for").doesNotContain("keeps its rule there as");

            // 10b. TCP occupied after UDP bound: no half-listener, no advertised address, retry once released.
            VpnConnections.save(FakeNetbird.ADDRESS, null, true, null);
            task.executor(new DefaultTaskContext(task));
            String advertised = Objects.requireNonNull(VpnConnections.nameserverGroup());
            int blocked = FreePorts.tcpAndUdp();
            try (ServerSocket occupied = new ServerSocket(blocked, 1, InetAddress.getLoopbackAddress())) {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, occupied.getLocalPort());
                String bindFailure = partialPoll();
                assertThat(VpnDnsListener.startupFailure()).isNotNull();
                assertThat(bindFailure).contains(MicrocopyText.say(VpnDnsListener.startupFailure()));
                assertThat(VpnDnsListener.answersOn()).isNull();
                assertThat(VpnDnsListener.port()).isZero();
                assertThat(vpn.held("/dns/nameservers", advertised)).isNull();
                assertThat(VpnConnections.nameserverGroup()).isNull();
                try (DatagramSocket free = new DatagramSocket(blocked, InetAddress.getLoopbackAddress())) {
                    assertThat(free.getLocalPort()).isEqualTo(blocked);
                }
            }
            task.executor(new DefaultTaskContext(task));
            assertThat(udp(blocked, "lambik-laptop." + lan)).isEqualTo("NOERROR A:100.92.0.1");
            assertThat(VpnConnections.nameserverGroup()).isNotNull();
            VpnConnections.save(FakeNetbird.ADDRESS, null, false, null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, 0);
            task.executor(new DefaultTaskContext(task));
            assertThat(VpnDnsListener.answersOn()).isNull();
            assertThat(VpnDnsListener.startupFailure()).isNull();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, port);

            // 11. The VPN goes silent: the last names stay answered.
            vpn.close();
            VpnDeviceNames.poll();
            assertThat(PrivateNamesWorld.deviceNames()).as("step 11: silent, the last names stay")
                .containsExactly("kumulus-phone=100.92.0.2", "lambik-laptop=100.92.0.1");
            assertThat(udp(port, "lambik-laptop." + lan)).as("step 11: still answered").isEqualTo("NOERROR A:100.92.0.1");
        } finally {
            VpnDnsListener.stop();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.VPN_INTERFACE, interfaceWas);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, portWas);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, nameWas);
            PrivateNamesWorld.removeNetwork(lab);
            PrivateNamesWorld.forgetDeviceNames();
            HardDeletes.byId(Models.get(VpnConnectionModel.class), VpnConnectionModel.SINGLETON_ID);
            for (Row held : Models.get(CertificateModel.class).find()
                    .where(CertificateModel.NICE_NAME.eq("v2-pc-1." + lab + ".vpn." + origin)).all()) {
                HardDeletes.byId(Models.get(CertificateModel.class), held.get(CertificateModel.ID));
            }
            Row real = Models.get(DnsZoneModel.class).findByOrigin(origin);
            if (real != null) {
                for (Row record : Models.get(DnsRecordModel.class).find()
                        .where(DnsRecordModel.ZONE_ID.eq(real.get(DnsZoneModel.ID))).all()) {
                    HardDeletes.byId(Models.get(DnsRecordModel.class), record.get(DnsRecordModel.ID));
                }
                real.set(DnsZoneModel.PRIVATE_NAMES, null);
                Models.get(DnsZoneModel.class).save(real);
                HardDeletes.byId(Models.get(DnsZoneModel.class), real.get(DnsZoneModel.ID));
            }
            DnsZoneStore.INSTANCE.reload();
        }
    }

    private static String partialPoll() {
        PollVpnNames round = new PollVpnNames();
        round.executor(new DefaultTaskContext(round));
        round.markCompleted(null);
        assertThat(round.getStatus()).isEqualTo(TaskStatus.PARTIAL);
        return MicrocopyText.say(round.partialReason());
    }

    private static Map<String, Object> server(String ip, int port) {
        return object("ip", ip, "ns_type", "udp", "port", port);
    }

    /** @return how many requests it was sent that make, change or delete */
    private static long writes(FakeNetbird vpn) {
        return vpn.requests().stream().filter(request -> !request.method().equals("GET")).count();
    }

    /** @return the answer of the listener on 127.0.0.1:{@code port} over UDP, as PrivateNamesWorld words it */
    private static String udp(int port, String name) throws Exception {
        return query(port, name, false);
    }

    private static String query(int port, String name, boolean tcp) throws Exception {
        SimpleResolver resolver = new SimpleResolver(InetAddress.getLoopbackAddress());
        resolver.setPort(port);
        resolver.setTCP(tcp);
        resolver.setTimeout(Duration.ofSeconds(3));
        Message query = Message.newQuery(Record.newRecord(Name.fromString(name + "."), Type.A, DClass.IN));
        return PrivateNamesWorld.answerOf(resolver.send(query));
    }
}
