package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.server.cms.LocalNetworkParts;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.network.LocalNetworkListener;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A local network on the REAL machine this runs on: its range, address and router read from the kernel through its
 * {@code lan_parent}, names switched on, and a second machine of that network (the live host) asking the listener
 * for an added name and for a name of the world, which the real router answers through it.
 *
 * AIDEV-NOTE: the listener holds an unprivileged port (53 needs privilege this JVM lacks), and the asking machine runs
 * a few lines of its own python3 over the live host's ssh lane, as it has no dig: nothing on it is written or kept.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: the real network of this machine and a second machine on it; runs only when asked for by class
class LocalNetworkNamesLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Asks one question over UDP and prints the rcode and every A answer. */
    private static final String ASK = String.join("\n",
        "import socket, struct, sys",
        "server, port, name = sys.argv[1], int(sys.argv[2]), sys.argv[3]",
        "q = struct.pack('>HHHHHH', 0x4e31, 0x0100, 1, 0, 0, 0)",
        "q += b''.join(bytes([len(p)]) + p.encode() for p in name.split('.')) + b'\\0' + struct.pack('>HH', 1, 1)",
        "s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.settimeout(5)",
        "s.sendto(q, (server, port)); r = s.recv(4096)",
        "def skip(i):",
        "    while r[i] != 0 and r[i] & 0xc0 != 0xc0: i += r[i] + 1",
        "    return i + 1 if r[i] == 0 else i + 2",
        "rcode = r[3] & 15; count = struct.unpack('>H', r[6:8])[0]; i = len(q); out = []",
        "for _ in range(count):",
        "    i = skip(i); t, c, ttl, l = struct.unpack('>HHIH', r[i:i + 10]); i += 10",
        "    out += ['.'.join(str(b) for b in r[i:i + 4])] if t == 1 else []; i += l",
        "print(rcode, ' '.join(out))",
        "");

    @Test
    void aSecondMachineOfTheNetworkAsksItsNamesHere() throws Exception {
        LiveIncusHost daystrom = LiveIncusHost.requireSshLane();
        Integer savedPort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.PORT);
        int[] serverId = {0};
        try {
            int port;
            try (DatagramSocket probe = new DatagramSocket(new InetSocketAddress("0.0.0.0", 0))) {
                port = probe.getLocalPort();
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, port);
            String uplink = HostShell.local().run("ip -4 route show default").text().split("\\s+dev\\s+")[1]
                .split("\\s+")[0];
            Row[] network = new Row[1];
            Db.run(APP.database(), () -> {
                serverId[0] = HostFixtures.admittedIncusHost("live-n1-lan");
                Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId[0]));
                server.set(HostModel.LAN_PARENT, uplink);
                Models.get(HostModel.class).save(server);
                LocalNetworks.keep();
                // Names off, the task reads nothing: the page's read on demand is what reads it.
                network[0] = LocalNetworks.readOnDemand(Objects.requireNonNull(Models.get(LocalNetworkModel.class)
                    .findOfServer(serverId[0])), LocalNetworks.READ_STANDS);
            });

            // 1. Read from the kernel through the lan_parent: the range, this machine's address and the router.
            Row read = Objects.requireNonNull(network[0], "step 1: the record appears");
            String address = read.get(LocalNetworkModel.ADDRESS);
            String gateway = read.get(LocalNetworkModel.GATEWAY);
            System.out.println("=== step 1: " + uplink + " " + read.get(LocalNetworkModel.RANGE) + " at " + address
                + " way out " + gateway);
            assertThat(address).as("step 1: this machine's address on it").isNotNull();
            assertThat(gateway).as("step 1: the router").isNotNull();
            assertThat((Boolean) read.get(LocalNetworkModel.NAMES_ON)).as("step 1: off").isFalse();
            assertThat(LocalNetworkListener.boundPort(read.get(LocalNetworkModel.ID))).as("step 1: silent")
                .isEqualTo(-1);

            // 2. Switched on, asking the router for every other name; a name added by hand.
            Db.run(APP.database(), () -> {
                OperationPipeline.invoke(OperationRequest.of(LocalNetworkParts.ANSWER,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                    .subjects(List.of(Objects.requireNonNull(Models.get(LocalNetworkModel.class)
                        .findById(read.get(LocalNetworkModel.ID))))).form(Map.of("resolvers", gateway)));
                OperationPipeline.invoke(OperationRequest.of(LocalNetworkParts.ADD_NAME,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                    .subjects(List.of(Objects.requireNonNull(Models.get(LocalNetworkModel.class)
                        .findById(read.get(LocalNetworkModel.ID))))).form(Map.of("name", "n1-nas",
                        "address", "192.0.2.77")));
            });
            assertThat(LocalNetworkListener.boundPort(read.get(LocalNetworkModel.ID))).as("step 2: it listens")
                .isEqualTo(port);

            // 3. The second machine asks: the added name answered here, a name of the world through the router.
            String added = "n1-nas.local." + PrivateNames.ending();
            HostShell.Result own = daystrom.hostCommandGiving(ASK, 30, "python3", "-", address,
                String.valueOf(port), added);
            System.out.println("=== step 3: " + added + " -> " + own.text().trim());
            assertThat(own.text().trim()).as("step 3: the added name, asked from the second machine")
                .isEqualTo("0 192.0.2.77");
            HostShell.Result world = daystrom.hostCommandGiving(ASK, 30, "python3", "-", address,
                String.valueOf(port), "example.com");
            System.out.println("=== step 3: example.com -> " + world.text().trim());
            assertThat(world.text().trim()).as("step 3: the world's name, forwarded to the router")
                .matches("0 [0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+.*");

            // 4. Switched off: nothing listens any more.
            Db.run(APP.database(), () -> {
                Row off = Objects.requireNonNull(Models.get(LocalNetworkModel.class)
                    .findById(read.get(LocalNetworkModel.ID)));
                off.set(LocalNetworkModel.NAMES_ON, false);
                Models.get(LocalNetworkModel.class).save(off);
            });
            assertThat(LocalNetworkListener.boundPort(read.get(LocalNetworkModel.ID))).as("step 4: unbound")
                .isEqualTo(-1);
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, savedPort);
            if (serverId[0] > 0) {
                Db.run(APP.database(), () -> HostFixtures.remove(serverId[0]));
            }
            LocalNetworkListener.follow();
        }
    }
}
