package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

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
