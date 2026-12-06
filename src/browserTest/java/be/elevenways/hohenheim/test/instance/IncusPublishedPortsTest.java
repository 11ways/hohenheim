package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.network.PortReach;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A machine's published ports on an Incus daemon, a virtual machine's and a system container's alike: one NAT proxy per
 * port or run of ports, forwarding every host address to the guest's eth0, which is pinned to a free address of the
 * bridge, kept by a converge, re-pinned on an import's destination, and rewritten in place on a running container.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class IncusPublishedPortsTest extends HohenheimTestBase {

    @ParameterizedTest(name = "{0}")
    @EnumSource(IncusWorkloadType.class)
    void aMachinesPortsAreNatProxiesToItsPinnedAddressAcrossConvergeStartAndImport(IncusWorkloadType type)
            throws Exception {
        FakeIncusTransport daemon = new FakeIncusTransport();
        IncusInstanceRuntime incus = runtime(daemon, type);
        daemon.dynamicLeases.add(Map.of("address", "10.120.5.254", "hostname", "someone-else", "type", "dynamic"));
        InstanceSpec machine = spec("ports-vm", 30001, 30002);

        // 1. Create: eth0 is pinned to the highest free address (the gateway and a lease skipped), and each port is a
        //    NAT proxy listening on every host address and connecting to that address.
        incus.create(machine);
        Map<String, Object> devices = devicesOf(daemon, machine.handle());
        assertThat(((Map<?, ?>) devices.get("eth0")).get("ipv4.address"))
            .as("step 1: eth0 is pinned below the leased .254").isEqualTo("10.120.5.253");
        assertThat(devices.get("hohport-tcp-25565")).as("step 1: the game port's proxy")
            .isEqualTo(Map.of("type", "proxy", "nat", "true", "listen", "tcp:0.0.0.0:30001",
                "connect", "tcp:10.120.5.253:25565"));
        assertThat(devices.get("hohport-udp-25565")).as("step 1: the query port's proxy")
            .isEqualTo(Map.of("type", "proxy", "nat", "true", "listen", "udp:0.0.0.0:30002",
                "connect", "udp:10.120.5.253:25565"));

        // 2. Converge keeps the pinned address although a higher one is free now, and removes a stale proxy of ours.
        daemon.dynamicLeases.clear();
        Map<String, Object> stale = new LinkedHashMap<>(devices);
        stale.put("hohport-tcp-9999", Map.of("type", "proxy", "nat", "true", "listen", "tcp:0.0.0.0:9999",
            "connect", "tcp:10.120.5.253:9999"));
        daemon.instances.get(machine.handle()).put("devices", stale);
        incus.create(machine);
        devices = devicesOf(daemon, machine.handle());
        assertThat(((Map<?, ?>) devices.get("eth0")).get("ipv4.address"))
            .as("step 2: a redeploy never moves the pinned address").isEqualTo("10.120.5.253");
        assertThat(devices).as("step 2: exactly the declared proxies remain")
            .containsKeys("hohport-tcp-25565", "hohport-udp-25565").doesNotContainKey("hohport-tcp-9999");

        // 3. Running, the status reports both ports with their container ports; the daemon's NAT start check passes;
        //    stopped, nothing forwards.
        incus.start(machine.handle());
        daemon.instanceStatus = "Running";
        InstanceStatus running = incus.status(machine.handle());
        assertThat(running.publishedFor(25565, "tcp")).as("step 3: the game port as the daemon holds it")
            .isEqualTo(new InstanceStatus.PublishedPort(25565, "tcp", 30001, "0.0.0.0"));
        assertThat(running.publishedFor(25565, "udp").hostPort()).as("step 3: and the query port").isEqualTo(30002);
        daemon.instanceStatus = "Stopped";
        assertThat(incus.status(machine.handle()).publishedPorts()).as("step 3: a stopped machine forwards nothing")
            .isEmpty();

        Path exported = Files.createTempFile("hohenheim-fake-export", ".json");
        Files.writeString(exported, Json.stringify(daemon.instances.get(machine.handle())));
        try {
            // 4. A restore onto a host whose bridge has another subnet: eth0 is pinned in THAT subnet through the
            //    import override (the export's address would refuse the import), and the proxies forward the newly
            //    claimed ports to it, which the start check accepts.
            FakeIncusTransport destination = new FakeIncusTransport();
            destination.bridgeAddress = "10.77.0.1/24";
            InstanceSpec copy = spec("ports-copy", 30001, 30002).withPreallocatedPorts(List.of(
                new PortPublication(25565, "tcp", true, 30001, 31001),
                new PortPublication(25565, "udp", true, 30002, 31002)));
            runtime(destination, type).importBackup(copy, exported, Map.of(), false,
                NativeSnapshotSupport.Made.UNNOTED);
            Map<String, Object> landed = devicesOf(destination, copy.handle());
            assertThat(((Map<?, ?>) landed.get("eth0")).get("ipv4.address"))
                .as("step 4: the copy is pinned in the destination's subnet").isEqualTo("10.77.0.254");
            assertThat(((Map<?, ?>) landed.get("hohport-tcp-25565")).get("connect"))
                .as("step 4: its proxy connects to that address").isEqualTo("tcp:10.77.0.254:25565");
            assertThat(((Map<?, ?>) landed.get("hohport-udp-25565")).get("listen"))
                .as("step 4: on the port claimed for it").isEqualTo("udp:0.0.0.0:31002");
            runtime(destination, type).start(copy.handle());

            // 5. A migration (no claim yet) keeps the declared ports; a machine publishing nothing is unpinned, so its
            //    source address cannot refuse the import either.
            FakeIncusTransport moved = new FakeIncusTransport();
            moved.bridgeAddress = "10.88.0.1/24";
            runtime(moved, type).importBackup(machine, exported, Map.of(), false,
                NativeSnapshotSupport.Made.UNNOTED);
            assertThat(((Map<?, ?>) devicesOf(moved, machine.handle()).get("hohport-tcp-25565")).get("listen"))
                .as("step 5: a migration keeps the declared port").isEqualTo("tcp:0.0.0.0:30001");
            FakeIncusTransport plain = new FakeIncusTransport();
            plain.bridgeAddress = "10.99.0.1/24";
            InstanceSpec unpublished = spec("ports-none");
            runtime(plain, type).importBackup(unpublished, exported, Map.of(), false,
                NativeSnapshotSupport.Made.UNNOTED);
            Map<String, Object> bare = devicesOf(plain, unpublished.handle());
            assertThat(((Map<?, ?>) bare.get("eth0")).containsKey("ipv4.address")).as("step 5: no pin without ports")
                .isFalse();
            assertThat(bare.keySet()).as("step 5: and no proxies").noneMatch(name -> name.startsWith("hohport-"));
        } finally {
            Files.deleteIfExists(exported);
        }

        // 6. Running, a port added and one removed reach it in one definition write where its runtime takes them in
        //    place (a system container, measured; a virtual machine is made anew by its deploy instead): eth0 is
        //    left exactly as held, its pin kept and no minted MAC written onto it (that would replug it, DOWN), the
        //    new port's proxy is added, the removed one's goes, and the status reads exactly that.
        assertThat(incus.updatesPublicationsInPlace()).as("step 6: in place for a system container only")
            .isEqualTo(type == IncusWorkloadType.CONTAINER);
        if (incus.updatesPublicationsInPlace()) {
            daemon.instanceStatus = "Running";
            configOf(daemon, machine.handle()).put("volatile.eth0.hwaddr", "10:66:6a:00:00:01");
            Object heldNic = devicesOf(daemon, machine.handle()).get("eth0");
            incus.updatePublications(spec(machine.handle(), List.of(
                new PortPublication(25565, "tcp", true, 30001, 30001),
                new PortPublication(7777, "tcp", true, null, 30003))));
            Map<String, Object> changed = devicesOf(daemon, machine.handle());
            assertThat(changed.get("eth0")).as("step 6: eth0 untouched, its pin kept").isEqualTo(heldNic);
            assertThat(changed.keySet().stream().filter(name -> name.startsWith("hohport-")).toList())
                .as("step 6: the game port stays, the new port is added, the query port goes")
                .containsExactlyInAnyOrder("hohport-tcp-25565", "hohport-tcp-7777");
            InstanceStatus changedStatus = incus.status(machine.handle());
            assertThat(changedStatus.publishedFor(7777, "tcp").hostPort()).as("step 6: the new port on its claim")
                .isEqualTo(30003);
            assertThat(changedStatus.publishedFor(25565, "udp")).as("step 6: the removed port is gone").isNull();
            daemon.instanceStatus = "Stopped";
        }

        // 7. Destroy takes the machine and its proxies.
        incus.destroy(machine.handle());
        assertThat(daemon.instances).as("step 7: the machine is gone").doesNotContainKey(machine.handle());
    }

    /**
     * A run of ports is ONE NAT proxy taking the run on both sides, read back as every port of it, so the start check
     * and the status see each port on its own number.
     */
    @Test
    void aRunOfPortsIsOneNatProxyReadBackAsEveryPort() throws Exception {
        FakeIncusTransport daemon = new FakeIncusTransport();
        IncusInstanceRuntime incus = runtime(daemon, IncusWorkloadType.VIRTUAL_MACHINE);
        InstanceSpec machine = InstanceSpec.builder("ports-run-vm", "alpine/3.22/cloud", ResourceLimits.none(),
                new ContainerHardening.Profile("fake", List.of()),
                OwnerLabels.of(InstanceModel.MODEL_ID, Math.abs("ports-run-vm".hashCode())))
            .publications(List.of(new PortPublication(10000, "udp", true, 10000, 10000, 10019)))
            .build();

        // 1. One proxy device for the 20 UDP ports, its listen and connect the same run.
        incus.create(machine);
        Map<String, Object> devices = devicesOf(daemon, machine.handle());
        assertThat(devices.keySet().stream().filter(name -> name.startsWith("hohport-")).toList())
            .as("step 1: one device for the run").containsExactly("hohport-udp-10000-10019");
        assertThat(devices.get("hohport-udp-10000-10019")).as("step 1: the run on both sides")
            .isEqualTo(Map.of("type", "proxy", "nat", "true", "listen", "udp:0.0.0.0:10000-10019",
                "connect", "udp:" + ((Map<?, ?>) devices.get("eth0")).get("ipv4.address") + ":10000-10019"));

        // 2. Running, the status holds every port of the run on its own number.
        incus.start(machine.handle());
        daemon.instanceStatus = "Running";
        InstanceStatus running = incus.status(machine.handle());
        assertThat(running.publishedPorts()).as("step 2: twenty ports").hasSize(20);
        assertThat(running.publishedFor(10013, "udp").hostPort()).as("step 2: one in the middle, on its number")
            .isEqualTo(10013);
        incus.destroy(machine.handle());
    }

    /**
     * A server's routes: a default route out of ens18, its LAN, one single address beside it, Incus's bridge and a LAN
     * bridge a guest card may be plugged into.
     */
    private static final String ROUTES = "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow"
        + "\tIRTT\n"
        + "ens18\t00000000\t01002F0A\t0003\t0\t0\t100\t00000000\t0\t0\t0\n"
        + "ens18\t00002F0A\t00000000\t0001\t0\t0\t0\t0000FFFF\t0\t0\t0\n"
        + "ens18\t63012F0A\t00000000\t0005\t0\t0\t0\tFFFFFFFF\t0\t0\t0\n"
        + "incusbr0\t0000C80A\t00000000\t0001\t0\t0\t0\t00FFFFFF\t0\t0\t0\n"
        + "br0\t0001A8C0\t00000000\t0001\t0\t0\t0\t00FFFFFF\t0\t0\t0\n";

    private static final String KEPT = "ct state established,related accept";
    private static final String ITSELF = "iifname \"lo\" ip daddr 127.0.0.1 accept";
    private static final String ITSELF6 = "iifname \"lo\" ip6 daddr ::1 accept";

    /**
     * Published-port spellings naming who may reach them: the stored spelling and the prerouting rules of the claimed
     * port, or the refusal's key.
     */
    static Stream<Arguments> reaches() {
        String web = "fib daddr type local tcp dport 8080 ";
        String game = "fib daddr type local udp dport 61000-61009 ";
        return Stream.of(
            Arguments.of("8080:80/tcp from local, 10.47.0.2", "8080:80/tcp from local,10.47.0.2",
                List.of(KEPT, ITSELF, ITSELF6, web + "ip saddr 10.47.0.0/16 accept",
                    web + "ip saddr 10.47.0.2 accept", web + "drop")),
            Arguments.of("61000-61009/udp from 2001:db8::1/32", "61000-61009:61000-61009/udp from 2001:db8::/32",
                List.of(KEPT, ITSELF, ITSELF6, game + "ip6 saddr 2001:db8::/32 accept", game + "drop")),
            Arguments.of("8080:80/tcp", "8080:80/tcp", List.of()),
            Arguments.of("127.0.0.1:8080:80/tcp from local", "port_from_loopback", null),
            Arguments.of("8080:80/tcp from 10.0.0.300", "port_from_invalid", null));
    }

    /**
     * Who may reach a published port is a prerouting rule list on the server's own port, written before either
     * runtime's forwarding, the local network read from the server's connected routes (never a single address).
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("reaches")
    void aPortNamingWhoMayReachItIsFilteredOnTheServersOwnPort(String spelled, String stored, List<String> rules) {
        List<String> local = NetworkSubnets.localNetworksOf(ROUTES, null);
        assertThat(local).as("the local network is the default route's connected block")
            .containsExactly("10.47.0.0/16");
        if (rules == null) {
            Violations refused = catchThrowableOfType(Violations.class, () -> PublishedPort.parse("web", spelled));
            assertThat((Object) refused).as("refused").isNotNull();
            assertThat(refused.all().getFirst().message().key()).as("by its key").isEqualTo(stored);
            return;
        }
        PublishedPort port = PublishedPort.parse("web", spelled);
        assertThat(port.spec()).as("its stored spelling").isEqualTo(stored);
        assertThat(PublishedPort.parse("web", port.spec())).as("which reads back as itself").isEqualTo(port);
        assertThat(PortReach.reachRules(List.of(PortPublication.of(port)), local)).as("its prerouting rules")
            .isEqualTo(rules);
    }

    /**
     * A bridged LAN card letting in only what is listed: its replies and DHCP answers, each listed port from its
     * sources (none named is anyone), every other new connection dropped; the local network is its bridge's block.
     */
    @Test
    void aListedCardLetsInOnlyItsListedPorts() {
        List<String> local = NetworkSubnets.localNetworksOf(ROUTES, "br0");
        List<ListedPort> listed = new ArrayList<>();
        for (String spelled : List.of("22/tcp from local", "8000-8010/udp", "443 from 203.0.113.9")) {
            ListedPort port = ListedPort.parse("p" + listed.size(), spelled);
            assertThat(ListedPort.parse(port.name(), port.spec())).as("%s reads back as itself", spelled)
                .isEqualTo(port);
            listed.add(port);
        }
        String card = "ether daddr 10:66:6a:00:00:01 ";
        assertThat(PortReach.listedRules("10:66:6A:00:00:01", listed, local)).containsExactly(
            card + KEPT,
            card + "udp sport 67 udp dport 68 accept",
            card + "ip saddr 192.168.1.0/24 tcp dport 22 accept",
            card + "udp dport 8000-8010 accept",
            card + "ip saddr 203.0.113.9 tcp dport 443 accept",
            card + "ct state new drop");
    }

    private static IncusInstanceRuntime runtime(FakeIncusTransport daemon, IncusWorkloadType type) {
        return new IncusInstanceRuntime(new IncusClient(daemon), Egress.OPEN, type, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> devicesOf(FakeIncusTransport daemon, String handle) {
        return (Map<String, Object>) daemon.instances.get(handle).get("devices");
    }

    private static InstanceSpec spec(String handle, int... hostPorts) {
        return spec(handle, hostPorts.length == 0 ? List.of() : List.of(
            new PortPublication(25565, "tcp", true, hostPorts[0], null),
            new PortPublication(25565, "udp", true, hostPorts[1], null)));
    }

    private static InstanceSpec spec(String handle, List<PortPublication> publications) {
        return InstanceSpec.builder(handle, "alpine/3.22/cloud", ResourceLimits.none(),
                new ContainerHardening.Profile("fake", List.of()),
                OwnerLabels.of(InstanceModel.MODEL_ID, Math.abs(handle.hashCode())))
            .publications(publications)
            .build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> configOf(FakeIncusTransport daemon, String handle) {
        return (Map<String, Object>) daemon.instances.get(handle).get("config");
    }
}
