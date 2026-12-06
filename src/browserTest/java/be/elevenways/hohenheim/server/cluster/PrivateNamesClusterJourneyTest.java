package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.dns.DnsPeerMirrors;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.server.vpn.VpnDeviceNames;
import be.elevenways.hohenheim.server.vpn.VpnDnsListener;
import be.elevenways.hohenheim.test.FakeNetbird;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.PrivateNamesWorld;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.after;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.awaitSyncs;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.fork;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.link;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two linked servers and their private names (design DESIGN-own-networks section 6, "TWO SERVERS"): Robbedoes here
 * and Kuifje forked each carry the label on their own real zone, each answers its OWN network's names from its own
 * rows and never the other's, both answer the devices of the one VPN after each polled it through the connection it
 * holds, and the master holds one zone row for the ending, its own: nothing is copied or transferred. The VPN is told
 * once for the installation, by the master alone, both servers' listeners in it; and a Hohenheim copy of the real zone
 * carries its label, so no wildcard of it answers under the ending there either.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class PrivateNamesClusterJourneyTest {

    private static final String MASTER_HOST = "robbedoes.cluster.test";
    private static final String KUIFJE_HOST = "kuifje.cluster.test";

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app()
        .withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes")
        .withSetting(ServerSettings.Network.MAIN_URL, "https://" + MASTER_HOST);

    @TempDir
    static Path directory;

    /** Everything opened here, closed newest first: an outbound fixture only closes while it is the newest. */
    private static final Deque<AutoCloseable> OPENED = new ArrayDeque<>();

    @AfterAll
    static void tearDown() throws Exception {
        while (!OPENED.isEmpty()) {
            OPENED.pop().close();
        }
        for (Row linked : Models.get(LinkedServerModel.class).find().all()) {
            ClusterRecords.forget(linked.get(LinkedServerModel.ID));
        }
        Models.get(LinkedServerModel.class).find().delete();
    }

    @Test
    void twoServersEachAnswerTheirOwnNetworksAndTheDevicesOfOneVpn() throws Exception {
        String interfaceWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.VPN_INTERFACE);
        Integer portWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_PORT);
        Row mirroring = null;
        String origin = "pc" + Long.toString(System.nanoTime(), 36) + ".example";
        String ending = "vpn." + origin;
        try {
            FakeNetbird vpn = FakeNetbird.start();
            OPENED.push(vpn);
            ForkedHohenheim kuifje = fork(directory, "Kuifje", KUIFJE_HOST, MASTER_HOST, APP.port(), OPENED);
            link("Kuifje", KUIFJE_HOST, kuifje);
            awaitSyncs();

            // 1. Each server carries the label on its own row of the real zone it answers: one ending on both.
            assertThat(ForkedHohenheim.Child.answerHere("private-names " + origin + " vpn")).as("step 1: Robbedoes")
                .isEqualTo("ending " + ending);
            assertThat(kuifje.ask("private-names " + origin + " vpn")).as("step 1: Kuifje")
                .isEqualTo("ending " + ending);

            // 2. Each makes a network of its own, named under the one ending.
            String[] office = after("named ", ForkedHohenheim.Child.answerHere("own-network office pc-1")).split(" ");
            String[] attic = after("named ", kuifje.ask("own-network attic nas")).split(" ");
            assertThat(office[0]).as("step 2: Robbedoes's app").isEqualTo("pc-1.office." + ending);
            assertThat(attic[0]).as("step 2: Kuifje's app").isEqualTo("nas.attic." + ending);

            // 3. Each answers its own network from its own rows, and never the other's.
            assertThat(ForkedHohenheim.Child.answerHere("dig " + office[0] + " A inside"))
                .as("step 3: Robbedoes, its own").isEqualTo("dig NOERROR A:" + office[1]);
            assertThat(ForkedHohenheim.Child.answerHere("dig " + attic[0] + " A inside"))
                .as("step 3: Robbedoes, Kuifje's").isEqualTo("dig NXDOMAIN -");
            assertThat(kuifje.ask("dig " + attic[0] + " A inside")).as("step 3: Kuifje, its own")
                .isEqualTo("dig NOERROR A:" + attic[1]);
            assertThat(kuifje.ask("dig " + office[0] + " A inside")).as("step 3: Kuifje, Robbedoes's")
                .isEqualTo("dig NXDOMAIN -");

            // 4. One VPN: each server holds its connection and polls it; both answer every device's name. Both
            //    switches are off, as on every stored connection: with the label on both, the polls only read.
            VpnConnections.save(FakeNetbird.ADDRESS, Secret.of(FakeNetbird.TOKEN), null, null);
            assertThat(kuifje.ask("vpn-connect " + vpn.plainPort())).as("step 4: Kuifje connects")
                .startsWith("saved Saved: the VPN at vpn.example.test answered");
            VpnDeviceNames.poll();
            assertThat(PrivateNamesWorld.deviceNames()).as("step 4: Robbedoes's names")
                .containsExactly("kumulus-phone=100.92.0.2", "lambik-laptop=100.92.0.1");
            assertThat(kuifje.ask("vpn-poll")).as("step 4: Kuifje's names")
                .isEqualTo("devices kumulus-phone=100.92.0.2,lambik-laptop=100.92.0.1");
            for (String asked : new String[] {"lambik-laptop", "kumulus-phone"}) {
                String expected = "dig NOERROR A:100.92.0." + (asked.startsWith("lambik") ? 1 : 2);
                assertThat(ForkedHohenheim.Child.answerHere("dig " + asked + "." + ending + " A inside"))
                    .as("step 4: Robbedoes answers %s", asked).isEqualTo(expected);
                assertThat(kuifje.ask("dig " + asked + "." + ending + " A inside"))
                    .as("step 4: Kuifje answers %s", asked).isEqualTo(expected);
            }
            assertThat(vpn.requests()).as("step 4: switched off, only reads")
                .allMatch(request -> request.method().equals("GET"));

            // 5. One group for the installation, kept by the master alone once its switch is on: Kuifje reports
            //    where it answers in its status, the master names itself and Kuifje, and Kuifje's polls write no group.
            int robbedoesPort = freeUdpPort();
            int kuifjePort = freeUdpPort();
            assertThat(kuifje.ask("vpn-listen " + kuifjePort)).as("step 5: Kuifje is a device")
                .isEqualTo("listens 127.0.0.1:" + kuifjePort);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.VPN_INTERFACE, "lo");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, robbedoesPort);
            Row kuifjeRow = Models.get(LinkedServerModel.class).find().noCache()
                .where(LinkedServerModel.NAME.eq("Kuifje")).first();
            assertThat((Object) LinkedServers.check(kuifjeRow).get(LinkedServerModel.VPN_DNS))
                .as("step 5: Kuifje's status").isEqualTo("127.0.0.1:" + kuifjePort);
            VpnConnections.save(FakeNetbird.ADDRESS, null, true, null);
            VpnDeviceNames.poll();
            assertThat(kuifje.ask("vpn-poll")).as("step 5: Kuifje polls again").startsWith("devices ");
            assertThat(vpn.heldIn("/dns/nameservers")).as("step 5: one group").singleElement()
                .satisfies(group -> assertThat(Json.stringify(group.get("nameservers"))).isEqualTo(Json.stringify(
                    List.of(server(robbedoesPort), server(kuifjePort)))));
            assertThat(vpn.requests().stream().filter(request -> request.method().equals("POST")
                && request.path().equals("/dns/nameservers")).count()).as("step 5: made once").isEqualTo(1);

            // 6. Nothing was copied: the master holds one zone row for the ending, its own, with its own names only.
            awaitSyncs();
            assertThat(Models.get(DnsZoneModel.class).find().noCache().where(DnsZoneModel.ORIGIN.eq(ending)).all())
                .as("step 6: one row for the ending").hasSize(1);
            Row own = Models.get(DnsZoneModel.class).findByOrigin(ending);
            assertThat(Models.get(DnsRecordModel.class).find().noCache()
                .where(DnsRecordModel.ZONE_ID.eq(own.get(DnsZoneModel.ID)))
                .where(DnsRecordModel.NAME.eq("nas.attic")).all()).as("step 6: no row of Kuifje's").isEmpty();

            // 7. Kuifje gives up its own row of the real zone and keeps a copy of Robbedoes's, mirrored and
            //    transferred: the copy carries the label, so the real zone's wildcard answers its names there and
            //    never one under the ending.
            Row real = Objects.requireNonNull(Models.get(DnsZoneModel.class).findByOrigin(origin));
            PrivateNamesWorld.record(real.get(DnsZoneModel.ID), "*", DnsRecordModel.TYPE_A, "192.0.2.80");
            DnsServer world = new DnsServer();
            world.start("127.0.0.1", 0);
            OPENED.push(world::stop);
            String keyName = "v2-mirror-" + Long.toString(System.nanoTime(), 36);
            assertThat(kuifje.ask("drop-zone " + origin)).as("step 7: Kuifje's own row").isEqualTo("dropped");
            assertThat(kuifje.ask("dns-peer robbedoes " + keyName + " " + TSIG_SECRET + " " + world.getUdpPort()))
                .as("step 7: Kuifje knows Robbedoes's key").startsWith("peer ");
            mirroring = Models.get(DnsPeerModel.class).createEmptyRow();
            mirroring.set(DnsPeerModel.NAME, "v2-kuifje");
            mirroring.set(DnsPeerModel.PEER_TYPE, DnsPeerModel.TYPE_HOHENHEIM);
            mirroring.set(DnsPeerModel.BASE_URL, "https://" + KUIFJE_HOST);
            mirroring.set(DnsPeerModel.API_KEY, after("api-key ", kuifje.ask("api-key")));
            mirroring.set(DnsPeerModel.TSIG_KEY_NAME, keyName);
            mirroring.set(DnsPeerModel.TSIG_ALGORITHM, "hmac-sha256");
            mirroring.set(DnsPeerModel.TSIG_SECRET, TSIG_SECRET);
            mirroring.set(DnsPeerModel.TRANSFER_HOST, "127.0.0.1");
            mirroring.set(DnsPeerModel.ENABLED, true);
            mirroring.set(DnsPeerModel.MIRRORS_ALL_ZONES, true);
            Models.get(DnsPeerModel.class).save(mirroring);
            assertThat(DnsPeerMirrors.awaitIdle(Duration.ofSeconds(60))).as("step 7: the mirror round ended").isTrue();
            DnsPeerMirrors.mirror(mirroring);
            assertThat(kuifje.ask("replica " + origin)).as("step 7: the copy, with the label").isEqualTo("replica true vpn");
            assertThat(kuifje.ask("dig films." + origin + " A public")).as("step 7: the wildcard on the copy")
                .isEqualTo("dig NOERROR A:192.0.2.80");
            assertThat(kuifje.ask("dig films." + ending + " A public")).as("step 7: never under the ending")
                .isEqualTo("dig NXDOMAIN -");
        } finally {
            VpnDnsListener.stop();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.VPN_INTERFACE, interfaceWas);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, portWas);
            if (mirroring != null && mirroring.get(DnsPeerModel.ID) != null) {
                HardDeletes.byId(Models.get(DnsPeerModel.class), mirroring.get(DnsPeerModel.ID));
            }
            PrivateNamesWorld.removeNetwork("office");
            PrivateNamesWorld.forgetDeviceNames();
            HardDeletes.byId(Models.get(VpnConnectionModel.class), VpnConnectionModel.SINGLETON_ID);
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

    private static final String TSIG_SECRET = "c2VjcmV0LXRzaWcta2V5LWZvci1ob2hlbmhlaW0tdGVzdA==";

    private static Map<String, Object> server(int port) {
        return FakeNetbird.object("ip", "127.0.0.1", "ns_type", "udp", "port", port);
    }

    private static int freeUdpPort() throws Exception {
        try (DatagramSocket socket = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
