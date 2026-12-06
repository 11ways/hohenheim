package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.cms.DnsAttention;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.server.vpn.VpnDnsListener;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.Test;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Type;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The name server listeners at the address the operator chose: where another program already holds the port on one of
 * the server's addresses (systemd-resolved on 127.0.0.53 and Incus's dnsmasq on its bridge, measured on daystrom),
 * every address (0.0.0.0, the default) is refused, the listeners stay down and say why in words on the dashboard and
 * above the DNS zones, naming who holds the port over the transport refused, and naming one free address of the
 * server brings them up there. The inside listener and the one on the VPN address say the same of their own refusals.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DnsListenerJourneyTest extends HohenheimTestBase {

    @Test
    void aTakenPortOnOneAddressKeepsTheListenersDownUntilTheOperatorNamesAnother() throws Exception {
        Boolean enabled = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.ENABLED);
        String address = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.BIND_ADDRESS);
        Integer port = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.PORT);
        String insideBind = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_BIND);
        Integer insidePort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_PORT);
        String vpnInterface = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.VPN_INTERFACE);
        DnsServer adopted = ServerMain.getDnsServer();
        DnsServer adoptedInside = ServerMain.getInsideDnsServer();
        DnsServer server = new DnsServer();
        DnsServer inside = null;
        String zones = CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES).toUrl();
        boolean connected = VpnConnections.stored() != null;
        // Another program holds the port on one loopback address, over UDP and TCP, as systemd-resolved holds 53.
        DatagramSocket heldUdp = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        try (ServerSocket heldTcp = new ServerSocket()) {
            int held = heldUdp.getLocalPort();
            heldTcp.bind(new InetSocketAddress("127.0.0.1", held));
            ServerMain.adoptDnsServer(server);
            ServerMain.adoptInsideDnsServer(null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.ENABLED, true);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.BIND_ADDRESS, "0.0.0.0");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, held);

            // 1. At every address the bind is refused: nothing listens, nothing else is tried, and the server's
            //    health says which port on which address is taken, by whom (the UDP bind refused first), and which
            //    setting names another address.
            assertThat(server.startIfEnabled()).as("step 1: the listeners did not start").isFalse();
            assertThat(server.isRunning()).as("step 1: nothing listens").isFalse();
            List<AttentionItem> items = DnsAttention.listener();
            assertThat(items).as("step 1: one item on the dashboard").hasSize(1);
            assertThat(english(items.getFirst().title())).as("step 1: the public listeners")
                .isEqualTo("DNS server failed to start");
            assertThat(detail()).as("step 1: the port, the address and who holds it")
                .startsWith("Port " + held + " on 0.0.0.0 is already held by a program running as ")
                .endsWith(", so nothing listens there. Set hohenheim.dns.bind_address to an address of this server"
                    + " that program does not use, such as its public address, or stop that program;"
                    + " hohenheim.dns.port moves the port.");

            // 2. Held over TCP alone, the UDP bind takes the port and the TCP one is refused: its holder is read from
            //    the TCP tables, so the words still name it.
            heldUdp.close();
            assertThat(server.startIfEnabled()).as("step 2: the listeners did not start").isFalse();
            assertThat(detail()).as("step 2: who holds the TCP port")
                .startsWith("Port " + held + " on 0.0.0.0 is already held by a program running as ");

            // 3. The DNS zones list says the same above its zones.
            assertThat(adminGet(zones).body()).as("step 3: the DNS page's band")
                .contains("Port " + held + " on 0.0.0.0 is already held by").contains("hohenheim.dns.bind_address");

            // 4. A start failing otherwise than by a refused bind (a port out of range) replaces the words, without
            //    the failure's own English: the log has it.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, 70000);
            assertThat(server.startIfEnabled()).as("step 4: the listeners did not start").isFalse();
            assertThat(detail()).as("step 4: in words of its own")
                .isEqualTo("Nothing could listen on 0.0.0.0 port 70000; the server log says why. Check"
                    + " hohenheim.dns.bind_address and hohenheim.dns.port.");

            // 5. An address that is not this server's is said so, in English and in Dutch alike.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, held);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.BIND_ADDRESS, "192.0.2.1");
            assertThat(server.startIfEnabled()).as("step 5: the listeners did not start").isFalse();
            assertThat(detail()).as("step 5: in English").isEqualTo("192.0.2.1 is no address of this server, so"
                + " nothing listens on port " + held + ". Set hohenheim.dns.bind_address to one of its addresses.");
            assertThat(DnsAttention.listener().getFirst().detail().resolve(LocaleChain.ofTags("nl"),
                Zenit.getMessageResolver())).as("step 5: in Dutch").isEqualTo("192.0.2.1 is geen adres van deze"
                + " server, dus op poort " + held + " luistert niets. Zet hohenheim.dns.bind_address op een van zijn"
                + " adressen.");

            // 6. The operator names one free address of the server: the listeners start there and answer, the item
            //    and the band are gone.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.BIND_ADDRESS, "127.0.0.2");
            assertThat(server.startIfEnabled()).as("step 6: the listeners start at the named address").isTrue();
            assertThat(DnsFixtures.tcpQuery("127.0.0.2", held, "nothing.invalid", Type.A).getHeader().getRcode())
                .as("step 6: they answer there (a name outside every zone is refused)").isEqualTo(Rcode.REFUSED);
            assertThat(DnsAttention.listener()).as("step 6: nothing on the dashboard").isEmpty();
            assertThat(adminGet(zones).body()).as("step 6: nor above the zones").doesNotContain("is already held by");

            // 7. The inside listener, at the address its forwarders ask with the port taken there, stays down and says
            //    so under its own title, naming its own settings.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_BIND, "127.0.0.1");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, held);
            inside = DnsServer.startInsideIfConfigured();
            assertThat(inside).as("step 7: configured").isNotNull();
            assertThat(inside.isRunning()).as("step 7: nothing listens").isFalse();
            ServerMain.adoptInsideDnsServer(inside);
            items = DnsAttention.listener();
            assertThat(items).as("step 7: one item").hasSize(1);
            assertThat(english(items.getFirst().title())).as("step 7: the inside listener")
                .isEqualTo("Name server for the networks failed to start");
            assertThat(english(items.getFirst().detail())).as("step 7: its port, address, holder and settings")
                .startsWith("Port " + held + " on 127.0.0.1 is already held by a program running as ")
                .contains("Set hohenheim.networks.inside_dns_bind to").contains("hohenheim.networks.inside_dns_port");
            ServerMain.adoptInsideDnsServer(null);

            // 8. The listener on the server's VPN address, a device on its loopback here, says the same of its port,
            //    which only its port setting moves; a follow that binds nothing keeps saying it.
            if (!connected) {
                Row connection = Models.get(VpnConnectionModel.class).createEmptyRow();
                connection.set(VpnConnectionModel.ADDRESS, "https://vpn.invalid");
                Models.get(VpnConnectionModel.class).save(connection);
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.VPN_INTERFACE, "lo");
            assertThat(VpnDnsListener.follow()).as("step 8: it answers nowhere").isNull();
            items = DnsAttention.listener();
            assertThat(items).as("step 8: one item").hasSize(1);
            assertThat(english(items.getFirst().title())).as("step 8: the VPN address's listener")
                .isEqualTo("Name server on the VPN address failed to start");
            assertThat(english(items.getFirst().detail())).as("step 8: its port and holder, and its port setting")
                .startsWith("Port " + held + " on 127.0.0.1 is already held by a program running as ")
                .endsWith(", so nothing listens there. Stop that program, or set hohenheim.networks.inside_dns_port"
                    + " to a free port.");
        } finally {
            heldUdp.close();
            server.stop();
            if (inside != null) inside.stop();
            VpnDnsListener.stop();
            if (!connected) {
                Row stored = VpnConnections.stored();
                if (stored != null) Models.get(VpnConnectionModel.class).delete(stored);
            }
            ServerMain.adoptDnsServer(adopted);
            ServerMain.adoptInsideDnsServer(adoptedInside);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.ENABLED, enabled);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.BIND_ADDRESS, address);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, port);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_BIND, insideBind);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, insidePort);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.VPN_INTERFACE, vpnInterface);
        }
    }

    /** @return the words of the one listener item, in English */
    private static String detail() {
        return english(Objects.requireNonNull(DnsAttention.listener().getFirst().detail(), "why"));
    }

    private static String english(Microcopy words) {
        return ApiSupport.shippedText(words);
    }
}
