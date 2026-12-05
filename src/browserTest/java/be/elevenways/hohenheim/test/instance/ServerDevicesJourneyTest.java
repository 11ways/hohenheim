package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.runtime.LandingSupport;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.test.support.DatasourceProbe;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A server's devices given to an app, one journey through the real Incus client lane on a fake daemon: the office
 * machine (IOMMU groups, a graphics card with its sound output beside the screen's, a wireless card, the controller
 * behind the system disk, the network card it is reached over and one grouped with it, USB devices, a spare drive)
 * and a virtual machine (no groups) listed with each holder by tool and on the page; each kind given to the kind of
 * app that can hold it and seen in the daemon's definition (a Docker app's device files in its spec); each refusal in
 * its words; a USB device gone and back, a gone drive refusing the start; take back; the move's words; a copy without
 * devices; and the server read's queries flat as apps and devices grow. The screens of board FO157 (the server's
 * devices, the Add a device dialog, the app's Devices tab, the move that meets a held device) are drawn in the
 * journey's own browser at the board's width and kept as screenshots under build/. The real daemon's half is
 * IncusServerDevicesLiveTest.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ServerDevicesJourneyTest extends HohenheimTestBase {

    private static final String DIALOG = ".pl-alertdialog-modal[data-open]";
    private static final String OK = DIALOG + " pl-button[data-cms-confirm-ok]";
    private static final String ADD = "[data-device-add] pl-button[data-action-id*='instance_device_add']";
    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    private static final String PREFIX = "pxa-devices-";

    /** What the office machine's world-readable files say (HostDevices.script). */
    private static final String OFFICE_SHELL = String.join("\n",
        "@@apart", "7",
        "@@pci",
        "0000:00:00.0 0x060000 - 0x8086 0x3e30",
        "0000:00:02.0 0x030000 1 0x8086 0x3e92",
        "0000:01:00.0 0x030000 0 0x1002 0x731f",
        "0000:01:00.1 0x040300 - 0x1002 0xab38",
        "0000:02:00.0 0x010802 - 0x144d 0xa808",
        "0000:03:00.0 0x028000 - 0x14e4 0x43ba",
        "0000:04:00.0 0x020000 - 0x8086 0x15f3",
        "0000:05:00.0 0x010601 - 0x8086 0xa352",
        "0000:06:00.0 0x020000 - 0x8086 0x15f3",
        "@@route", "enp4s0",
        "@@drm", "renderD128 0000:00:02.0", "card0 0000:00:02.0", "renderD129 0000:01:00.0", "card1 0000:01:00.0",
        "@@end", "");

    /** What a virtual machine's files say: no IOMMU group, its virtual screen, a balloon card, its disk controller. */
    private static final String MACHINE_SHELL = String.join("\n",
        "@@apart", "0",
        "@@pci",
        "0000:00:00.0 0x060000 - 0x8086 0x1237",
        "0000:00:02.0 0x030000 1 0x1234 0x1111",
        "0000:00:03.0 0x00ff00 - 0x1af4 0x1002",
        "0000:00:12.0 0x020000 - 0x1af4 0x1000",
        "0000:01:01.0 0x010000 - 0x1af4 0x1004",
        "@@route", "ens18",
        "@@drm", "card0 0000:00:02.0",
        "@@end", "");

    @Test
    void aServersDevicesAreListedGivenTakenBackAndKeptToOneHolder() throws Exception {
        AccessContext operator = TenantConduits.operator();
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        List<Integer> apps = new ArrayList<>();
        List<Integer> servers = new ArrayList<>();
        try (FakeIncusSocket office = FakeIncusSocket.start(); FakeIncusSocket machine = FakeIncusSocket.start()) {
            office.daemon.resources = officeResources(true, true);
            machine.daemon.resources = machineResources();
            int officeId = socketHost(office, "office");
            int machineHostId = socketHost(machine, "machine");
            int dockerHostId = HostFixtures.admittedDockerHost(PREFIX + "docker", 4096);
            servers.addAll(List.of(officeId, machineHostId, dockerHostId));
            drive(officeId, "C02D4270PN5T", "[{\"kind\":\"system\"}]");
            drive(officeId, "S7KXNS0W401182", "[]");
            Map<Integer, String> answers = Map.of(officeId, OFFICE_SHELL, machineHostId, MACHINE_SHELL,
                dockerHostId, OFFICE_SHELL);
            HostShell.SHELLS.install(server -> server != null && answers.containsKey(server.get(HostModel.ID))
                ? (script, timeoutSeconds) -> new HostShell.Result(0, answers.get(server.get(HostModel.ID)))
                : real.of(server));
            String officeName = PREFIX + "office";
            String machineName = PREFIX + "machine";

            // 1. The heartbeat reads the office machine: one line per device, with its holder, by tool; the parts every
            //    machine is built from are left out, and a machine that can keep a card apart says nothing of it.
            observe(officeId);
            observe(machineHostId);
            HostDevices.observe(Objects.requireNonNull(Models.get(HostModel.class).findById(dockerHostId)), null);
            String officeCode = McpCalls.code(HostModel.MODEL_ID, officeId, operator);
            String officeRead = admin.call("read", Map.of("codes", List.of(officeCode))).text();
            assertThat(officeRead).as("step 1: the office machine's read: " + officeRead)
                .contains("device pci:0000:01:00.0: Graphics card, with its sound output, Radeon Pro 5700 XT, at"
                    + " 01:00. Held by: Free")
                .contains("device pci:0000:00:02.0: Graphics card, UHD Graphics 630, at 00:02. Held by: " + officeName
                    + "'s own screen. Not given whole: " + officeName + "'s own screen")
                .contains("device pci:0000:02:00.0: Disk controller, NVMe SSD Controller, at 02:00. Held by: "
                    + officeName + " itself: its own disk is behind it")
                .contains("device pci:0000:03:00.0: Network card, Wireless adapter, at 03:00. Held by: Free")
                .contains("device pci:0000:04:00.0: Network card, Ethernet 10G, at 04:00. Held by: " + officeName
                    + " itself: it is reached over it")
                .contains("device pci:0000:06:00.0: Network card, Ethernet 10G, at 06:00. Held by: " + officeName
                    + " itself: this machine cannot keep it apart from parts it needs")
                .contains("device usb:096e:0006:KEY1: USB device, Software licence key, at USB 1-2. Held by: Free")
                .contains("device usb:05ac:024f: USB device, Keyboard, at USB 1-5. Held by: Free")
                .contains("device S7KXNS0W401182: Whole drive, Portable SSD, at sda. Held by: Free")
                .contains("device C02D4270PN5T: Whole drive, APPLE SSD, at nvme0n1. Held by: " + officeName
                    + " itself: it holds data")
                .contains("device pci:0000:00:00.0: Bridge, Host bridge, at 00:00. Held by: Free")
                .doesNotContain("devices: ");

            // 2. A virtual machine says once that it cannot keep a card apart, by tool and on its page; the office
            //    machine's page lists its devices under its drives, with no such sentence.
            String machineRead = admin.call("read", Map.of("codes", List.of(McpCalls.code(HostModel.MODEL_ID,
                machineHostId, operator)))).text();
            assertThat(machineRead).as("step 2: the machine's read: " + machineRead)
                .contains("devices: No card of " + machineName + " can be given to a virtual machine: " + machineName
                    + " cannot keep one card apart from the rest of itself.")
                .contains("device usb:0627:0001: USB device, QEMU USB Tablet, at USB 1-2. Held by: Free")
                .contains("device pci:0000:00:03.0: Card, Virtio memory balloon, at 00:03. Held by: Free. Not given"
                    + " whole: " + machineName + " cannot keep a card apart from the rest of itself");
            String officePage = adminGet("/admin/hosts/" + officeId + "/page/overview").body();
            assertThat(officePage).as("step 2: the office page lists its devices")
                .contains("hh-devices").contains("Graphics card, with its sound output").contains("Radeon Pro 5700 XT")
                .contains("Software licence key").doesNotContain("devices-cannot-apart");
            assertThat(adminGet("/admin/hosts/" + machineHostId + "/page/overview").body())
                .as("step 2: the machine's page says it cannot").contains("devices-cannot-apart");

            // 3. Each kind goes to the kind of app that can hold it and lands in the daemon's definition: the free
            //    graphics card whole to the virtual machine by tool (with its sound output as a function of its own),
            //    the licence key, the spare drive and the free controller to it too; the screen's card shared with
            //    two containers and a device file to one.
            int vmId = app("win", "hohenheim:vm", officeId, Map.of(ImageOrigin.SETTING, ImageOrigin.INSTALL_MEDIA
                .key()), office, "virtual-machine", apps);
            int filmsId = app("films", "hohenheim:system_container", officeId, Map.of("image", "images:debian/12"),
                office, "container", apps);
            // The machine last started an hour ago: what is given to it now waits for its next start on its tab.
            Row started = Objects.requireNonNull(Models.get(InstanceModel.class).findById(vmId));
            started.set(InstanceModel.STARTED_AT, Now.instant().minusSeconds(3600));
            Models.get(InstanceModel.class).save(started);
            int photosId = app("photos", "hohenheim:system_container", officeId, Map.of("image", "images:debian/12"),
                office, "container", apps);
            String vm = McpCalls.code(InstanceModel.MODEL_ID, vmId, operator);
            McpHttpSession.Answer gpu = admin.call("app_device_set", Map.of("app", vm, "kind", "gpu", "name", "gpu",
                "device", "pci:0000:01:00.0"));
            assertThat(gpu.error()).as("step 3: the card given by tool: " + gpu.text()).isFalse();
            assertThat(gpu.text()).as("step 3: its code and when it reaches the machine").contains("DV")
                .contains("reaches: at its next start");
            InstanceDevices devices = new InstanceDevices();
            assertThat(devices.give(vmId, DeviceType.USB, "key", "usb:096e:0006:KEY1"))
                .as("step 3: a USB device reaches a machine at once").isEqualTo(DeviceType.Arrival.AT_ONCE);
            devices.give(vmId, DeviceType.DRIVE, "spare", "S7KXNS0W401182");
            devices.give(vmId, DeviceType.CARD, "sata", "pci:0000:05:00.0");
            assertThat(definition(office, vmId)).as("step 3: the machine's definition").containsAllEntriesOf(Map.of(
                "gpu", Map.of("type", "gpu", "gputype", "physical", "pci", "0000:01:00.0"),
                "gpu--1", Map.of("type", "pci", "address", "0000:01:00.1"),
                "key", Map.of("type", "usb", "vendorid", "096e", "productid", "0006", "serial", "KEY1",
                    "required", "false"),
                "spare", Map.of("type", "disk", "source", "/dev/disk/by-id/ata-Portable_SSD_S7KXNS0W401182"),
                "sata", Map.of("type", "pci", "address", "0000:05:00.0")));
            devices.give(filmsId, DeviceType.GPU, "screen", "pci:0000:00:02.0");
            devices.give(photosId, DeviceType.GPU, "screen", "pci:0000:00:02.0");
            devices.give(filmsId, DeviceType.DEVICE_FILE, "meter", "/dev/ttyS0");
            assertThat(definition(office, filmsId)).as("step 3: the container's definition").isEqualTo(Map.of(
                "screen", Map.of("type", "gpu", "gputype", "physical", "pci", "0000:00:02.0"),
                "meter", Map.of("type", "unix-char", "source", "/dev/ttyS0", "path", "/dev/ttyS0")));
            assertThat(definition(office, photosId)).as("step 3: the other container shares it")
                .containsKey("screen");

            // 4. A Docker container app takes a graphics card of its server and a device file, at its next restart:
            //    no daemon is asked now, its spec makes the container with their files.
            int dockerAppId = app("player", "hohenheim:docker_container", dockerHostId, Map.of("image", "fake/image"),
                null, null, apps);
            assertThat(devices.give(dockerAppId, DeviceType.GPU, "screen", "pci:0000:00:02.0"))
                .as("step 4: at its next restart").isEqualTo(DeviceType.Arrival.NEXT_RESTART);
            devices.give(dockerAppId, DeviceType.DEVICE_FILE, "radio", "/dev/ttyUSB1");
            assertThat(new InstanceService().resolve(dockerAppId).spec().deviceFiles())
                .as("step 4: the container is made with these files")
                .containsExactlyInAnyOrder("/dev/dri/renderD128", "/dev/dri/card0", "/dev/ttyUSB1");

            // 5. The holders are said where the devices are listed, by tool and on the page.
            String held = admin.call("read", Map.of("codes", List.of(officeCode))).text();
            assertThat(held).as("step 5: the office read names the holders: " + held)
                .contains("device pci:0000:01:00.0: Graphics card, with its sound output, Radeon Pro 5700 XT, at"
                    + " 01:00. Held by: " + PREFIX + "win")
                .contains("device pci:0000:00:02.0: Graphics card, UHD Graphics 630, at 00:02. Held by: " + PREFIX
                    + "films and " + PREFIX + "photos, together with " + officeName);
            String vmRead = admin.call("read", Map.of("codes", List.of(vm))).text();
            assertThat(vmRead).as("step 5: the machine's read lists each device with its state: " + vmRead)
                .contains("Graphics card, with its sound output Radeon Pro 5700 XT, of " + officeName + ": given")
                .contains("USB device Software licence key, of " + officeName + ": given");
            assertThat(adminGet("/admin/instances/" + vmId + "/page/devices").body())
                .as("step 5: its Devices tab lists them").contains("Radeon Pro 5700 XT").contains("Portable SSD");

            // 5a. Board screen 2 and 3: the machine's Devices tab lists its devices in one list, the card waiting for
            //     its next start, each given row with its Take back and the one line saying a device is not data.
            //     Add a device opens the ONE dialog on the server's own devices: the three choices, the devices this
            //     machine can hold with what happens, the server's screen refused in words, the one quiet sentence.
            //     Picking the keyboard gives it at once.
            String devicesTab = "/admin/instances/" + vmId + "/page/devices";
            page.setViewportSize(1440, 900);
            navigateToApp(devicesTab);
            waitForHydration();
            assertThat(page.locator("pl-table-row:has-text('Radeon Pro 5700 XT') [data-device-state]").textContent())
                .as("step 5a: the card waits for the machine's next start").contains("At its next start");
            assertThat(page.locator("pl-table-row:has-text('Radeon Pro 5700 XT')").textContent())
                .as("step 5a: of its server").contains("Radeon Pro 5700 XT, of " + officeName).contains("Take back");
            assertThat(page.locator("[data-devices-not-data]").textContent()).as("step 5a: a device is not data")
                .contains("Snapshots, backups and copies of " + PREFIX + "win hold its own disks, never a device of "
                    + officeName + " or what is stored on one. A copy starts without them.");
            click(ADD);
            page.waitForSelector(DIALOG + " pl-choice-group[name='device']");
            assertContainsText(DIALOG + " pl-alert-dialog-title", "Add a device", "step 5a: the dialog");
            assertContainsText(DIALOG + " pl-alert-dialog-description", PREFIX + "win", "step 5a: names the app");
            String choices = page.locator(DIALOG + " pl-choice-group[name='give']").textContent();
            assertThat(choices).as("step 5a: the three choices").contains("A new disk").contains("A network card")
                .contains("One of " + officeName + "'s own");
            // The cards draw their words in the browser, where they may land after the dialog opens: wait for them.
            page.waitForCondition(() -> page.locator(DIALOG + " pl-choice-group[name='device']").textContent()
                .contains("Keyboard"));
            String offered = page.locator(DIALOG + " pl-choice-group[name='device']").textContent();
            assertThat(offered).as("step 5a: what the machine can hold of its server")
                .contains("Wireless adapter. " + PREFIX + "win gets it at its next start.")
                .contains("Keyboard. " + PREFIX + "win gets it at once.")
                .contains("UHD Graphics 630. Not for this app: " + officeName + "'s own screen.")
                .doesNotContain("Device file").doesNotContain("Host bridge");
            assertThat(page.locator(DIALOG).textContent()).as("step 5a: the one quiet sentence")
                .contains("A virtual machine brings its own drivers, so it takes a device whole.");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/devices-dialog.png")));
            page.locator(DIALOG + " pl-choice-card:has-text('Keyboard')").click();
            waitForNavigationEnded(() -> click(OK));
            waitForHidden(DIALOG);
            page.waitForSelector("pl-table-row:has-text('Keyboard')");
            assertThat(rows(vmId)).as("step 5a: given as its server's read names it, named after its kind")
                .anyMatch(row -> "usb".equals(row.get(InstanceDeviceModel.NAME))
                    && "usb:05ac:024f".equals(row.get(InstanceDeviceModel.HOST_DEVICE)));
            assertThat(definition(office, vmId)).as("step 5a: and at once in its definition").containsKey("usb");

            // 6. Every refusal in its words, nothing written: a device that has a holder, a kind this kind of app
            //    cannot hold, the server's own screen and the card it is reached over, a whole card where the server
            //    cannot keep one apart, a non-operator.
            int otherId = app("other", "hohenheim:vm", officeId, Map.of(ImageOrigin.SETTING, ImageOrigin.INSTALL_MEDIA
                .key()), office, "virtual-machine", apps);
            McpHttpSession.Answer taken = admin.call("app_device_set", Map.of("app", McpCalls.code(
                InstanceModel.MODEL_ID, otherId, operator), "kind", "gpu", "name", "gpu", "device",
                "pci:0000:01:00.0"));
            assertThat(taken.text()).as("step 6: by tool: " + taken.text())
                .contains("Radeon Pro 5700 XT is held by " + PREFIX + "win. A device has one holder: take it back"
                    + " there first");
            assertThat(words(() -> devices.give(otherId, DeviceType.DEVICE_FILE, "tty", "/dev/ttyS1")))
                .as("step 6: a device file is not for a machine")
                .isEqualTo(PREFIX + "other cannot hold a device of this kind: Device file. A virtual machine brings its"
                    + " own drivers, so it takes a device whole. A device file, which leads into the server's own"
                    + " driver, is not for it.");
            assertThat(words(() -> devices.give(filmsId, DeviceType.CARD, "wifi", "pci:0000:03:00.0")))
                .as("step 6: a card is not for a container").startsWith(PREFIX + "films cannot hold a device of this"
                    + " kind: Controller or card. A container uses the server's own drivers.");
            assertThat(words(() -> devices.give(otherId, DeviceType.GPU, "screen", "pci:0000:00:02.0")))
                .as("step 6: the server's own screen is never given whole")
                .isEqualTo("UHD Graphics 630 cannot be given: " + officeName + "'s own screen");
            assertThat(words(() -> devices.give(otherId, DeviceType.CARD, "lan", "pci:0000:04:00.0")))
                .as("step 6: nor the card it is reached over")
                .isEqualTo("Ethernet 10G cannot be given: " + officeName + " itself: it is reached over it");
            assertThat(words(() -> devices.give(filmsId, DeviceType.GPU, "screen2", "pci:0000:00:02.0")))
                .as("step 6: one app holds a device once")
                .isEqualTo("UHD Graphics 630 is held by " + PREFIX + "films. A device has one holder: take it back"
                    + " there first");
            int guestId = app("guest", "hohenheim:vm", machineHostId, Map.of(ImageOrigin.SETTING,
                ImageOrigin.INSTALL_MEDIA.key()), machine, "virtual-machine", apps);
            assertThat(words(() -> devices.give(guestId, DeviceType.CARD, "balloon", "pci:0000:00:03.0")))
                .as("step 6: no whole card where the server cannot keep one apart")
                .isEqualTo("Virtio memory balloon cannot be given whole: " + machineName + " cannot keep a card apart"
                    + " from the rest of itself");
            assertThat(words(() -> devices.give(otherId, DeviceType.USB, "nothing", "usb:1234:5678")))
                .as("step 6: a device the server does not list")
                .isEqualTo(officeName + " lists no USB device usb:1234:5678; its read lists what it has");
            UUID customerId = ApiSupport.user(PREFIX + McpCalls.letters() + "@devices.test", "Devices Customer");
            Throwable[] tenant = new Throwable[1];
            TenantConduits.as(new UserPrincipal(customerId, "Devices Customer"), () -> tenant[0] = catchThrowable(
                () -> devices.give(otherId, DeviceType.USB, "kbd", "usb:05ac:024f")));
            assertThat(tenant[0]).as("step 6: only an operator gives one").isNotNull();
            assertThat(rows(otherId)).as("step 6: none of the refusals left a row").isEmpty();

            // 7. The licence key is pulled out: the machine's read says since when and that it runs on; it still
            //    starts. Plugged back in, it is given again.
            office.daemon.resources = officeResources(false, true);
            observe(officeId);
            assertThat(admin.call("read", Map.of("codes", List.of(vm))).text()).as("step 7: unplugged")
                .contains("USB device Software licence key, of " + officeName + ": not plugged in since")
                .contains("it runs on without it and gets it back when it is plugged in again, in any port");
            InstanceService.requireDeployAdmitted(vmId);

            // 7a. Board screen 1: the server's page lists its devices under its drives, the holders as links to the
            //     apps (the screen's card shared by two containers together with the server), the key still there,
            //     not plugged in with since when; the drive given whole says so in Drives; the parts every machine is
            //     built from behind one quiet link. The machine's tab says since when the key is not plugged in.
            navigateToApp("/admin/hosts/" + officeId + "/page/overview");
            waitForHydration();
            assertThat(page.locator(".hh-devices pl-table-row:has-text('UHD Graphics 630')").first().textContent())
                .as("step 7a: shared, together with its server")
                .contains(PREFIX + "films").contains(PREFIX + "photos").contains(", together with " + officeName);
            assertThat(page.locator(".hh-devices [data-device-holder='" + PREFIX + "films']").count())
                .as("step 7a: each holder a link to its app").isEqualTo(1);
            assertThat(page.locator(".hh-devices [data-device-mark]").textContent()).as("step 7a: the key's state")
                .contains("Not plugged in");
            assertThat(page.locator(".hh-devices [data-device-detail]").textContent()).as("step 7a: since when")
                .contains("Not plugged in since").contains(PREFIX + "win runs on without it and gets it back when it"
                    + " is plugged in again, in any port.");
            assertThat(page.locator("[data-device-parts]").textContent()).as("step 7a: the parts behind one link")
                .contains("The parts every machine is built from are not listed.").contains("Show the other 1");
            assertThat(page.locator(".hh-drives").textContent()).as("step 7a: the given drive in Drives' Holds")
                .contains("Given whole to " + PREFIX + "win");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/devices-server.png"))
                .setFullPage(true));
            office.daemon.resources = officeResources(true, true);
            observe(officeId);
            assertThat(admin.call("read", Map.of("codes", List.of(vm))).text()).as("step 7: plugged back in")
                .contains("USB device Software licence key, of " + officeName + ": given");

            // 8. The spare drive is gone: the machine's start is refused before anything starts, naming it.
            office.daemon.resources = officeResources(true, false);
            observe(officeId);
            assertThat(words(() -> InstanceService.requireDeployAdmitted(vmId))).as("step 8: the start refused")
                .startsWith(PREFIX + "win cannot start: its Whole drive Portable SSD, of " + officeName
                    + ": gone from " + officeName + " since ")
                .endsWith("Put it back, or take it back from " + PREFIX + "win on its Devices tab");

            // 8a. Board screen 3, the gone state: the machine's tab says it cannot start and why, the drive's row says
            //     it is gone and keeps its Take back.
            navigateToApp(devicesTab);
            waitForHydration();
            assertThat(page.locator("[data-devices-gone]").textContent()).as("step 8a: why it cannot start")
                .contains(PREFIX + "win cannot start: its Whole drive is no longer in " + officeName)
                .contains("Put it back, or take it back from " + PREFIX + "win here");
            assertThat(page.locator("pl-table-row:has-text('Portable SSD')").textContent()).as("step 8a: the row")
                .contains("Gone").contains("Take back");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/devices-app.png")).setFullPage(true));
            office.daemon.resources = officeResources(true, true);
            observe(officeId);
            InstanceService.requireDeployAdmitted(vmId);

            // 9. A move to another server is refused while it holds devices of its own, naming them.
            Row win = Objects.requireNonNull(Models.get(InstanceModel.class).findById(vmId));
            assertThat(operator.text(Objects.requireNonNull(InstanceDevices.heldDevicesLoss(win))))
                .as("step 9: the move's words")
                .startsWith(PREFIX + "win cannot move while it holds devices of " + officeName + ". It holds ")
                .contains("Software licence key").endsWith("A device stays with its server. Take them back on its"
                    + " Devices tab; then it can move, and is given devices of the other server there.");

            // 9a. Board screen 5: the move's own page says so where the servers would stand, and leads to the tab.
            navigateToApp("/admin/instances/" + vmId + "/page/" + HohenheimSlugs.Tab.MIGRATE);
            waitForHydration();
            assertThat(page.locator("[data-move-devices]").textContent()).as("step 9a: the refusal on the page")
                .contains(PREFIX + "win cannot move while it holds devices of " + officeName)
                .contains("A device stays with its server.").contains("Open its Devices");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/devices-move.png")).setFullPage(true));
            // A soft navigation inside the record's pages: the address it lands on is the proof.
            click("[data-move-open-devices]");
            page.waitForURL("**" + devicesTab);
            assertThat(page.url()).as("step 9a: Open its Devices opens the tab").endsWith(devicesTab);

            // 10. A copy of the machine holds none of them: its definition carries no device of the server and its
            //     rows none.
            int copyId = app("copy", "hohenheim:vm", officeId, Map.of(ImageOrigin.SETTING, ImageOrigin.INSTALL_MEDIA
                .key()), null, null, apps);
            NativeSnapshotSupport runtime = (NativeSnapshotSupport) new InstanceService().resolve(vmId).runtime();
            List<NativeSnapshotSupport.ImportedDevice> copied = runtime.copyFrom(new InstanceService().resolve(vmId)
                .spec(), new InstanceService().resolve(copyId).spec(), false, LandingSupport.Made.UNNOTED);
            assertThat(copied).as("step 10: no device of the server is read back off the copy")
                .noneMatch(device -> device.type().fromServer());
            assertThat(definition(office, copyId)).as("step 10: nor is one in its definition")
                .doesNotContainKeys("gpu", "gpu--1", "key", "spare", "sata");

            // 11. The server's read and its page's device list cost the same however many apps hold however many of
            //     its devices.
            List<String> keys = List.of(String.valueOf(officeId));
            Row officeRow = Objects.requireNonNull(Models.get(HostModel.class).findById(officeId));
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(HostModel.class)
                .getResolvedDatasource());
            int many = probe.warmedRoundTrips(() -> HostDevices.readLines(keys, operator));
            int listed = probe.warmedRoundTrips(() -> HostDevices.view(officeRow, ENGLISH,
                Zenit.getMessageResolver()));
            for (int id : List.of(filmsId, photosId)) {
                devices.detach(id, "screen");
            }
            devices.detach(filmsId, "meter");
            assertThat(probe.warmedRoundTrips(() -> HostDevices.readLines(keys, operator)))
                .as("step 11: as many queries with fewer holders").isEqualTo(many);
            assertThat(probe.warmedRoundTrips(() -> HostDevices.view(officeRow, ENGLISH, Zenit.getMessageResolver())))
                .as("step 11: the page's list too").isEqualTo(listed);

            // 12. Taken back: the card with its function, the key; the Docker app's rows alone.
            devices.detach(vmId, "gpu");
            devices.detach(vmId, "key");
            assertThat(definition(office, vmId)).as("step 12: gone from the definition")
                .doesNotContainKeys("gpu", "gpu--1", "key").containsKeys("spare", "sata");
            devices.detach(dockerAppId, "screen");
            assertThat(rows(dockerAppId)).as("step 12: the Docker app keeps its device file only")
                .extracting(row -> (String) row.get(InstanceDeviceModel.NAME)).containsExactly("radio");
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            for (int app : apps) {
                rows(app).forEach(row -> HardDeletes.row(Models.get(InstanceDeviceModel.class), row));
                HardDeletes.byId(Models.get(InstanceModel.class), app);
            }
            for (int server : servers) {
                HardDeletes.byId(Models.get(HostModel.class), server);
            }
        }
    }

    // -- fixtures -----------------------------------------------------------------------------------------------------

    /** The office machine as its daemon lists it, with or without its licence key and its spare drive plugged in. */
    private static Map<String, Object> officeResources(boolean key, boolean spare) {
        List<Object> usb = new ArrayList<>();
        if (key) {
            usb.add(Map.of("vendor_id", "096e", "product_id", "0006", "serial", "KEY1", "product",
                "Software licence key", "bus_address", 1, "device_address", 2));
        }
        usb.add(Map.of("vendor_id", "05ac", "product_id", "024f", "serial", "", "product", "Keyboard",
            "bus_address", 1, "device_address", 5));
        List<Object> disks = new ArrayList<>();
        disks.add(Map.of("id", "nvme0n1", "type", "nvme", "serial", "C02D4270PN5T", "model", "APPLE SSD",
            "device_id", "nvme-APPLE_SSD_C02D4270PN5T", "device_path", "pci-0000:02:00.0-nvme-1"));
        if (spare) {
            disks.add(Map.of("id", "sda", "type", "usb", "serial", "S7KXNS0W401182", "model", "Portable SSD",
                "device_id", "ata-Portable_SSD_S7KXNS0W401182", "device_path", "pci-0000:05:00.0-ata-1"));
        }
        return Map.of(
            "gpu", Map.of("cards", List.of(Map.of("pci_address", "0000:00:02.0"),
                Map.of("pci_address", "0000:01:00.0"))),
            "pci", Map.of("devices", List.of(
                pci("0000:00:00.0", "Host bridge", 0), pci("0000:00:02.0", "UHD Graphics 630", 1),
                pci("0000:01:00.0", "Radeon Pro 5700 XT", 2), pci("0000:01:00.1", "Navi 10 HDMI Audio", 2),
                pci("0000:02:00.0", "NVMe SSD Controller", 3), pci("0000:03:00.0", "Wireless adapter", 4),
                pci("0000:04:00.0", "Ethernet 10G", 5), pci("0000:05:00.0", "SATA controller", 6),
                pci("0000:06:00.0", "Ethernet 10G", 5))),
            "usb", Map.of("devices", usb),
            "storage", Map.of("disks", disks),
            "network", Map.of("cards", List.of(
                Map.of("pci_address", "0000:04:00.0", "ports", List.of(Map.of("id", "enp4s0"))),
                Map.of("pci_address", "0000:03:00.0", "ports", List.of(Map.of("id", "wlan0"))))));
    }

    /** A virtual machine as Daystrom's daemon lists it (measured 2026-12-05): every group 0, no group kept apart. */
    private static Map<String, Object> machineResources() {
        return Map.of(
            "gpu", Map.of("cards", List.of(Map.of("pci_address", "0000:00:02.0"))),
            "pci", Map.of("devices", List.of(pci("0000:00:00.0", "440FX", 0), pci("0000:00:02.0", "", 0),
                pci("0000:00:03.0", "Virtio memory balloon", 0), pci("0000:00:12.0", "Virtio network device", 0),
                pci("0000:01:01.0", "Virtio SCSI", 0))),
            "usb", Map.of("devices", List.of(Map.of("vendor_id", "0627", "product_id", "0001", "serial", "",
                "product", "QEMU USB Tablet", "bus_address", 1, "device_address", 2))),
            "storage", Map.of("disks", List.of(Map.of("id", "sda", "type", "scsi", "serial", "drive-scsi0",
                "model", "QEMU HARDDISK", "device_id", "scsi-0QEMU_QEMU_HARDDISK_drive-scsi0",
                "device_path", "pci-0000:01:01.0-scsi-0:0:0:0"))),
            "network", Map.of("cards", List.of(Map.of("pci_address", "0000:00:12.0",
                "ports", List.of(Map.of("id", "ens18"))))));
    }

    private static Map<String, Object> pci(String address, String product, int group) {
        return Map.of("pci_address", address, "product", product, "iommu_group", group, "driver", "");
    }

    /** @return a new admitted Incus host served by this fake socket */
    private static int socketHost(FakeIncusSocket incus, String name) {
        Row host = Models.get(HostModel.class).createEmptyRow();
        host.set(HostModel.NAME, PREFIX + name);
        host.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        host.set(HostModel.MODE, HostModel.MODE_LOCAL);
        host.set(HostModel.INCUS_URL, incus.url());
        host.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        host.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        Models.get(HostModel.class).save(host);
        HostFixtures.acknowledgePosture(host);
        return host.get(HostModel.ID);
    }

    private static void drive(int serverId, String identity, String holds) {
        Row drive = Models.get(HostDriveModel.class).createEmptyRow();
        drive.set(HostDriveModel.SERVER_ID, serverId);
        drive.set(HostDriveModel.IDENTITY, identity);
        drive.set(HostDriveModel.HOLDS, holds);
        Models.get(HostDriveModel.class).save(drive);
    }

    /** The server's heartbeat read of its devices, through the production client lane. */
    private static void observe(int serverId) {
        Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
        HostDevices.observe(server, IncusClients.forHost(server));
    }

    /**
     * @param daemon the daemon its guest stands on (stopped), null for an app with none made
     * @return a new app of {@code kind} on the server
     */
    private static int app(String name, String kind, int serverId, Map<String, Object> settings,
                           FakeIncusSocket daemon, String type, List<Integer> apps) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, serverId);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        apps.add(id);
        if (daemon != null) {
            String handle = new InstanceService().resolve(id).spec().handle();
            Map<String, Object> guest = new LinkedHashMap<>();
            guest.put("name", handle);
            guest.put("type", type);
            guest.put("config", new LinkedHashMap<>());
            guest.put("devices", new LinkedHashMap<>());
            daemon.daemon.instances.put(handle, guest);
        }
        return id;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> definition(FakeIncusSocket daemon, int appId) {
        String handle = new InstanceService().resolve(appId).spec().handle();
        return (Map<String, Object>) daemon.daemon.instances.get(handle).getOrDefault("devices", Map.of());
    }

    private static List<Row> rows(int appId) {
        return Models.get(InstanceDeviceModel.class).findAll(InstanceDeviceModel.INSTANCE_ID, appId);
    }

    /** @return the words of the device refusal {@code work} throws, as the operator reads them */
    private static String words(ThrowingRunnable work) {
        Throwable thrown = catchThrowable(work::run);
        assertThat(thrown).as("refused as a device").isInstanceOf(DomainRefusal.class);
        return TenantConduits.operator().text(((DomainRefusal) thrown).shown());
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
