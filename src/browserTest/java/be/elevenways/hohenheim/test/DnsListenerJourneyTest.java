package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.cms.DnsAttention;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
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
 * The public DNS listeners at the address the operator chose: where another program already holds the port on one of
 * the server's addresses (systemd-resolved on 127.0.0.53 and Incus's dnsmasq on its bridge, measured on daystrom),
 * every address (0.0.0.0, the default) is refused, the listeners stay down and say why in words on the dashboard and
 * above the DNS zones, and naming one free address of the server brings them up there.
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
        DnsServer adopted = ServerMain.getDnsServer();
        DnsServer server = new DnsServer();
        String zones = CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.DNS_ZONES).toUrl();
        // Another program holds the port on one loopback address, over UDP and TCP, as systemd-resolved holds 53.
        try (DatagramSocket heldUdp = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
             ServerSocket heldTcp = new ServerSocket()) {
            int held = heldUdp.getLocalPort();
            heldTcp.bind(new InetSocketAddress("127.0.0.1", held));
            ServerMain.adoptDnsServer(server);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.ENABLED, true);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.BIND_ADDRESS, "0.0.0.0");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, held);

            // 1. At every address the bind is refused: nothing listens, nothing else is tried, and the server's
            //    health says which port on which address is taken and which setting names another address.
            assertThat(server.startIfEnabled()).as("step 1: the listeners did not start").isFalse();
            assertThat(server.isRunning()).as("step 1: nothing listens").isFalse();
            List<AttentionItem> items = DnsAttention.listener();
            assertThat(items).as("step 1: one item on the dashboard").hasSize(1);
            String words = ApiSupport.shippedText(Objects.requireNonNull(items.getFirst().detail(), "step 1: why"));
            assertThat(words).as("step 1: the port, the address and who holds it")
                .startsWith("Port " + held + " on 0.0.0.0 is already held by ")
                .endsWith(", so nothing listens there. Set hohenheim.dns.bind_address to an address of this server"
                    + " that program does not use, such as its public address, or stop that program;"
                    + " hohenheim.dns.port moves the port.");

            // 2. The DNS zones list says the same above its zones.
            assertThat(adminGet(zones).body()).as("step 2: the DNS page's band")
                .contains("Port " + held + " on 0.0.0.0 is already held by").contains("hohenheim.dns.bind_address");

            // 3. The operator names one free address of the server: the listeners start there and answer, the item
            //    and the band are gone.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.BIND_ADDRESS, "127.0.0.2");
            assertThat(server.startIfEnabled()).as("step 3: the listeners start at the named address").isTrue();
            assertThat(DnsFixtures.tcpQuery("127.0.0.2", held, "nothing.invalid", Type.A).getHeader().getRcode())
                .as("step 3: they answer there (a name outside every zone is refused)").isEqualTo(Rcode.REFUSED);
            assertThat(DnsAttention.listener()).as("step 3: nothing on the dashboard").isEmpty();
            assertThat(adminGet(zones).body()).as("step 3: nor above the zones").doesNotContain("is already held by");
        } finally {
            server.stop();
            ServerMain.adoptDnsServer(adopted);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.ENABLED, enabled);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.BIND_ADDRESS, address);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, port);
        }
    }
}
