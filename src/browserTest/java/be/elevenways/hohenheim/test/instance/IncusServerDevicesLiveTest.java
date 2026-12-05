package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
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
 * and a device file and its own USB device given to a system container made by Hohenheim, usable inside, taken back.
 *
 * AIDEV-NOTE: the USB device goes to a CONTAINER only: Incus hands a container the device's node and leaves it with
 * the server, while a virtual machine takes it whole and it "vanishes from the host" (Incus's own words), which on the
 * shared test server would take its console's pointer away. The machine has no spare drive Incus lists (only its
 * system disk and its CD drive), so no whole drive is given here.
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

    /** A serial port the machine has and nothing uses, as the device file. */
    private static final String DEVICE_FILE = "/dev/ttyS17";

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
    void aVirtualMachinesDevicesAreReadAndItsDeviceFileAndUsbDeviceGivenToAContainer() {
        Db.run(datasource, () -> {
            Row host = Models.get(HostModel.class).findByName(HOST);
            int hostId = host.get(HostModel.ID);
            InstanceService service = new InstanceService();
            int id = record(hostId);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            try {
                // 1. The enrolment's heartbeat read the machine through its daemon and its shell: it lists its own
                //    USB device, and says once it cannot keep a card apart.
                Map<String, List<RecordReadLines.Line>> read = HostDevices.readLines(List.of(String.valueOf(hostId)),
                    TenantConduits.operator());
                String lines = read.getOrDefault(String.valueOf(hostId), List.of()).stream()
                    .map(line -> line.name() + ": " + line.value()).collect(Collectors.joining("\n"));
                System.out.println("=== the read of " + HOST + ":\n" + lines);
                assertThat(lines).as("step 1: the machine cannot keep a card apart")
                    .contains("devices: No card of " + HOST + " can be given to a virtual machine");
                assertThat(lines).as("step 1: its own USB device, free")
                    .contains("device usb:0627:0001: USB device, QEMU USB Tablet, at USB 1-2. Held by: Free");
                assertThat(lines).as("step 1: its screen, kept").contains("device pci:0000:00:02.0: Graphics card");

                // 2. A system container made by Hohenheim is given a device file and the machine's USB device: both
                //    are in its definition and usable inside.
                service.deploy(id);
                InstanceDevices devices = new InstanceDevices();
                assertThat(devices.give(id, DeviceType.DEVICE_FILE, "serial", DEVICE_FILE))
                    .as("step 2: a device file reaches a container at once").isEqualTo(DeviceType.Arrival.AT_ONCE);
                devices.give(id, DeviceType.USB, "tablet", "usb:0627:0001");
                String definition = remote.hostCommand("incus", "config", "device", "show", handle);
                System.out.println("=== devices of " + handle + ":\n" + definition);
                assertThat(definition).as("step 2: the device file").contains("type: unix-char")
                    .contains("source: " + DEVICE_FILE);
                assertThat(definition).as("step 2: the USB device by its ids, optional").contains("type: usb")
                    .contains("vendorid: \"0627\"").contains("productid: \"0001\"").contains("required: \"false\"");
                String inside = remote.exec(handle, "ls -l " + DEVICE_FILE + " /dev/bus/usb/001/");
                System.out.println("=== inside " + handle + ":\n" + inside);
                assertThat(inside).as("step 2: the device file is a character device inside").contains("crw");
                assertThat(inside).as("step 2: the USB device's node is there").contains("002");

                // 3. Taken back: gone from the definition and from inside; the machine keeps its tablet.
                devices.detach(id, "serial");
                devices.detach(id, "tablet");
                assertThat(remote.hostCommand("incus", "config", "device", "show", handle))
                    .as("step 3: gone from the definition").doesNotContain("unix-char").doesNotContain("type: usb");
                assertThat(remote.exec(handle, "ls " + DEVICE_FILE + " 2>&1; ls /dev/bus/usb/001/ 2>&1"))
                    .as("step 3: and from inside").contains("No such file");
                assertThat(remote.hostCommand("ls", "/dev/bus/usb/001/")).as("step 3: the machine keeps it")
                    .contains("002");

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
