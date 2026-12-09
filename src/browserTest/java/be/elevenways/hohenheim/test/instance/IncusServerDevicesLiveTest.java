package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server's devices on the REAL remote Incus daemon, as far as a virtual machine can prove them: its devices read
 * on the heartbeat through the product's own client and shell lanes, the sentence that it cannot keep a card apart,
 * and two device files given to a system container made by Hohenheim, usable inside, taken back; a native snapshot's
 * restore taking off the device file taken back since it was taken and keeping the one its row still names.
 *
 * AIDEV-NOTE: the machine has no USB device of its own any more (2026-12-09: only its two root hubs; the QEMU USB
 * Tablet this class once gave is gone), so a second device file stands in for it. What only a USB device proves is
 * not proven here: that it is written by its ids and optional, and that a container shares its node with the server.
 * The machine has no spare drive Incus lists (only its system disk and its CD drive), so no whole drive is given.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class IncusServerDevicesLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    // Unique across live classes: the product's authorized_keys comment is hohenheim-<name>.
    private static final String HOST = "live-incus-pxa-devices";

    /** Serial ports the machine has and nothing uses, as the device files given and the one put on by hand. */
    private static final String DEVICE_FILE = "/dev/ttyS17";
    private static final String KEPT_FILE = "/dev/ttyS18";
    private static final String STRAY_FILE = "/dev/ttyS19";

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;

    @BeforeAll
    static void setUp() {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        Db.run(datasource, () -> remote.enrollThroughProduct(HOST, "hohenheim-live-pxa-devices"));
    }

    @AfterAll
    static void tearDown() {
        if (remote == null) {
            return;
        }
        System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
        System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        System.out.println("=== cleanup: trust -> " + remote.releaseTrustEntries());
    }

    @Test
    void aVirtualMachinesDevicesAreReadAndTwoDeviceFilesGivenToAContainer() {
        Db.run(datasource, () -> {
            Row host = Models.get(HostModel.class).findByName(HOST);
            int hostId = host.get(HostModel.ID);
            InstanceService service = new InstanceService();
            int id = record(hostId);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            try {
                // 1. The enrolment's heartbeat read the machine through its daemon and its shell: it says once it
                //    cannot keep a card apart, and lists its screen.
                Map<String, List<RecordReadLines.Line>> read = HostDevices.readLines(List.of(String.valueOf(hostId)),
                    TenantConduits.operator());
                String lines = read.getOrDefault(String.valueOf(hostId), List.of()).stream()
                    .map(line -> line.name() + ": " + line.value()).collect(Collectors.joining("\n"));
                System.out.println("=== the read of " + HOST + ":\n" + lines);
                assertThat(lines).as("step 1: the machine cannot keep a card apart")
                    .contains("devices: No card of " + HOST + " can be given to a virtual machine");
                // Its screen by what it is, never by its address: Daystrom's moved from 00:02 to 00:03 (2026-12-09).
                assertThat(lines).as("step 1: its screen, kept")
                    .containsPattern("device pci:\\S+: Graphics card, [^\\n]*Held by: " + HOST + "'s own screen");

                // 2. A system container made by Hohenheim is given two device files: both are in its definition and
                //    usable inside.
                service.deploy(id);
                InstanceDevices devices = new InstanceDevices();
                assertThat(devices.give(id, DeviceType.DEVICE_FILE, "serial", DEVICE_FILE))
                    .as("step 2: a device file reaches a container at once").isEqualTo(DeviceType.Arrival.AT_ONCE);
                devices.give(id, DeviceType.DEVICE_FILE, "console", KEPT_FILE);
                String definition = remote.hostCommand("incus", "config", "device", "show", handle);
                System.out.println("=== devices of " + handle + ":\n" + definition);
                assertThat(definition).as("step 2: the device files").contains("type: unix-char")
                    .contains("source: " + DEVICE_FILE).contains("source: " + KEPT_FILE);
                String inside = remote.exec(handle, "ls -l " + DEVICE_FILE + " " + KEPT_FILE);
                System.out.println("=== inside " + handle + ":\n" + inside);
                assertThat(inside).as("step 2: each is a character device inside").contains("crw")
                    .contains(DEVICE_FILE).contains(KEPT_FILE);

                // 2a. A snapshot taken while it holds both, one taken back since: the restore puts the snapshot's
                //     definition back (Incus keeps its devices), takes that one off inside its window before the
                //     container starts again, says so, and keeps the one its row names.
                InstanceSnapshots snapshots = new InstanceSnapshots();
                int snapshotId = snapshots.create(id, "rd1-devices");
                String nativeName = Models.get(InstanceSnapshotModel.class).findById(snapshotId)
                    .get(InstanceSnapshotModel.NATIVE_NAME);
                devices.detach(id, "serial");
                List<String> said = OperationTold.around(() -> {
                    snapshots.restore(snapshotId);
                    return null;
                }).told().stream().map(TenantConduits.operator()::text).toList();
                System.out.println("=== the restore said:\n" + said);
                String restored = remote.hostCommand("incus", "config", "device", "show", handle);
                System.out.println("=== devices of " + handle + " after the restore:\n" + restored);
                assertThat(said).as("step 2a: the device file taken off, in words").containsExactly("Snapshot "
                    + nativeName + " still held pxa-devices-live's device serial (Device file), which pxa-devices-live"
                    + " no longer has: it was taken off, so pxa-devices-live starts without it.");
                assertThat(restored).as("step 2a: the definition holds what the rows name")
                    .doesNotContain("source: " + DEVICE_FILE).contains("source: " + KEPT_FILE);
                assertThat(remote.exec(handle, "ls " + DEVICE_FILE + " 2>&1; ls -l " + KEPT_FILE))
                    .as("step 2a: started again without it, with the other").contains("No such file").contains("crw");

                // 2c. A deploy changes no device, as on origin: one put on by hand is the operator's own and stays,
                //     and nothing is said.
                remote.hostCommand("incus", "config", "device", "add", handle, "own", "unix-char",
                    "source=" + STRAY_FILE, "path=" + STRAY_FILE);
                List<String> plain = OperationTold.around(() -> service.deploy(id)).told().stream()
                    .map(TenantConduits.operator()::text).toList();
                assertThat(List.of(plain, remote.hostCommand("incus", "config", "device", "show", handle)
                        .contains("source: " + STRAY_FILE)))
                    .as("step 2c: nothing said, the hand-made device kept").containsExactly(List.of(), true);
                remote.hostCommand("incus", "config", "device", "remove", handle, "own");

                // 3. Taken back: gone from the definition and from inside; the machine keeps its serial port.
                devices.detach(id, "console");
                assertThat(remote.hostCommand("incus", "config", "device", "show", handle))
                    .as("step 3: gone from the definition").doesNotContain("unix-char");
                assertThat(remote.exec(handle, "ls " + KEPT_FILE + " 2>&1; true")).as("step 3: and from inside")
                    .contains("No such file");
                assertThat(remote.hostCommand("ls", KEPT_FILE)).as("step 3: the machine keeps it")
                    .contains(KEPT_FILE);
                service.destroy(id);
            } catch (IOException e) {
                throw new RuntimeException(e);
            } finally {
                remote.forceDelete(handle);
            }
        });
    }

    private static int record(int hostId) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "pxa-devices-live");
        row.set(InstanceModel.KIND, "hohenheim:system_container");
        row.set(InstanceModel.SETTINGS, Map.of("image", "debian/12", "memory_limit_mb", 256));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }
}
