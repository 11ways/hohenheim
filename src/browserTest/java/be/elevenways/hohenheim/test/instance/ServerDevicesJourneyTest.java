package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.host.DeviceView;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cms.AddDevice;
import be.elevenways.hohenheim.server.cms.HostParts;
import be.elevenways.hohenheim.server.cms.ServerScreenActions;
import be.elevenways.hohenheim.server.cms.ServerScreenLinks;
import be.elevenways.hohenheim.server.cms.ServerScreenPages;
import be.elevenways.hohenheim.server.cms.TrafficTvLinkLevel;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ScreenProgramme;
import be.elevenways.hohenheim.server.host.ScreenShows;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.ServerRestart;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.hohenheim.server.host.system.SystemStarts;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.runtime.LandingSupport;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.task.ShowServerScreens;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.testsupport.browser.BoundedAssertions;
import be.elevenways.protoblast.testsupport.thread.ThreadWaits;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ShareLinks;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.ui.ThemeLook;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.orm.command.Commands;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.DatasourceProbe;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.ColorScheme;
import com.microsoft.playwright.options.WaitForSelectorState;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A server's devices given to an app, one journey through the real Incus client lane on a fake daemon: the office
 * machine (IOMMU groups, a graphics card with its sound output beside the screen's, a wireless card, the controller
 * behind the system disk, the network card it is reached over and one grouped with it, USB devices, a spare drive)
 * and a virtual machine (no groups) listed with each holder by tool and on the page; each kind given to the kind of
 * app that can hold it and seen in the daemon's definition (a Docker app's device files in its spec); one card
 * shared by a Docker app and an application computing on it, with what its container sees and each refusal of
 * computing; each refusal in its words; a USB device gone and back, a gone drive refusing the start; take back; the
 * move's words; a copy without devices; a restore that takes off what its snapshot still held and leaves a device
 * under a row's name as brought,
 * says what it could not check and keeps a device another app holds off two machines until it is restored again; a
 * machine that did not start naming its device;
 * and the server read's queries flat as apps and devices grow. The screens of board FO157 (the server's
 * devices, the Add a device dialog, the app's Devices tab, the move that meets a held device) are drawn in the
 * journey's own browser at the board's width and kept as screenshots under build/. The real daemon's half is
 * IncusServerDevicesLiveTest. A server's own screen (board screens 6 and 7) is the third journey: what it shows chosen
 * by tool, its page opened signed out through its screen link and drawn in place, its words on the glass, its tab in
 * the strip, and its card's row and tab while an app holds the card; then the server itself on its screen (board
 * FO163) in the look chosen for it, with its figures, apps and what needs attention, redrawn in place; then one
 * machine with two records of its own (over one ssh lane), whose one screen is the machine's: one choice applied and
 * read once, its name, both records' apps and its address on the glass, why nothing but its console can be drawn when
 * it was started with its graphics driver switched off, a quarantined record that never stops it, and an app of
 * either record holding its card; and an Incus daemon over https alone, which has no screen here.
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

    /**
     * What the office machine's world-readable files say (HostDevices.script), and the names its id database gives
     * (lspci): its built-in graphics card's, none for the Radeon its database does not know.
     */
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
        "@@names",
        "0000:00:02.0 \"VGA compatible controller\" \"Intel Corporation\" \"CoffeeLake-S GT2 [UHD Graphics 630]\""
            + " -r02 \"Dell\" \"Device 0869\"",
        "0000:01:00.0 \"VGA compatible controller\" \"Advanced Micro Devices, Inc. [AMD/ATI]\" \"Device 731f\"",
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

    /**
     * What the Docker server's files say: the office machine's, with an NVIDIA card beside the AMD one, and each
     * graphics device node and AMD's compute door with the server's own group (stat), numbered as Gobelijn's.
     */
    private static final String DOCKER_SHELL = OFFICE_SHELL
        .replace("@@route", "0000:07:00.0 0x030000 0 0x10de 0x2204\n@@route")
        .replace("card1 0000:01:00.0", "card1 0000:01:00.0\nrenderD130 0000:07:00.0\ncard2 0000:07:00.0")
        .replace("@@end", String.join("\n", "@@nodes", "/dev/dri/card0 44 video", "/dev/dri/card1 44 video",
            "/dev/dri/card2 44 video", "/dev/dri/renderD128 105 render", "/dev/dri/renderD129 105 render",
            "/dev/dri/renderD130 105 render", "/dev/kfd 105 render", "@@end"));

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
        List<Integer> snapshots = new ArrayList<>();
        try (FakeIncusSocket office = FakeIncusSocket.start(); FakeIncusSocket machine = FakeIncusSocket.start()) {
            office.daemon.resources = officeResources(true, true);
            machine.daemon.resources = machineResources();
            int officeId = socketHost(office, "office");
            int machineHostId = socketHost(machine, "machine");
            int dockerHostId = HostFixtures.admittedDockerHost(PREFIX + "docker", 4096);
            servers.addAll(List.of(officeId, machineHostId, dockerHostId));
            // The Docker server is a machine of its own, whose apps never hold the office machine's screen's card (a
            // screen's card is its machine's, held by the apps of every record of it: HostDevices#screenTakenBy).
            elsewhere(dockerHostId);
            drive(officeId, "C02D4270PN5T", "[{\"kind\":\"system\"}]");
            drive(officeId, "S7KXNS0W401182", "[]");
            Map<Integer, String> answers = Map.of(officeId, OFFICE_SHELL.replace("@@names",
                    "@@nodes\n/dev/kfd 105 render\n@@names"), machineHostId, MACHINE_SHELL,
                dockerHostId, DOCKER_SHELL);
            HostShell.SHELLS.install(server -> server != null && answers.containsKey(server.get(HostModel.ID))
                ? (script, timeoutSeconds) -> new HostShell.Result(0, answers.get(server.get(HostModel.ID)))
                : real.of(server));
            String officeName = PREFIX + "office";
            String machineName = PREFIX + "machine";
            // A screen is its machine's, named as a person knows it: these hosts' daemons answer on local sockets, so
            // they are this controller's own machine (ServerMachines), whose screen is this server's.
            String ownScreen = LinkedServers.ownName();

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
                .contains("device pci:0000:00:02.0: Graphics card, UHD Graphics 630, at 00:02. Held by: " + ownScreen
                    + "'s own screen").doesNotContain("Not given whole: " + ownScreen + "'s own screen")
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

            // 1a. A server without Incus names its cards from its own id database (lspci): the card its database
            //     knows by that name, one it does not by its numbers with words saying no name is known. Every
            //     function of a card's slot is read there too, so a card with a sound output says so.
            String dockerRead = admin.call("read", Map.of("codes", List.of(McpCalls.code(HostModel.MODEL_ID,
                dockerHostId, operator)))).text();
            assertThat(dockerRead).as("step 1a: the Docker server's read: " + dockerRead)
                .contains("device pci:0000:00:02.0: Graphics card, CoffeeLake-S GT2 [UHD Graphics 630], at 00:02.")
                .contains("device pci:0000:01:00.0: Graphics card, with its sound output, 1002:731f (no name known), at"
                    + " 01:00. Held by: Free");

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
            // 3'. A container shares the AMD card first: its files open for every account inside, as no udev there
            //     gives them a group; switched on by tool, computing puts the door beside it at once, and off or the
            //     card taken back takes it away.
            InstanceDevices devices = new InstanceDevices();
            assertThat(devices.give(photosId, DeviceType.GPU, "amd", "pci:0000:01:00.0"))
                .as("step 3': a container at once").isEqualTo(DeviceType.Arrival.AT_ONCE);
            Map<String, Object> amd = Map.of("type", "gpu", "gputype", "physical", "pci", "0000:01:00.0", "mode",
                "0666");
            Map<String, Object> door = Map.of("type", "unix-char", "source", "/dev/kfd", "path", "/dev/kfd", "mode",
                "0666", "required", "false");
            assertThat(definition(office, photosId)).as("step 3': video only").isEqualTo(Map.of("amd", amd));
            String amdCode = McpCalls.code(InstanceDeviceModel.MODEL_ID, rows(photosId).getFirst()
                .get(InstanceDeviceModel.ID), operator);
            McpHttpSession.Answer on = admin.call("app_device_set", Map.of("code", amdCode, "computes", true));
            assertThat(on.error()).as("step 3': switched on: " + on.text()).isFalse();
            assertThat(definition(office, photosId)).as("step 3': THE ASSERTION, the door beside the card, at once")
                .isEqualTo(Map.of("amd", amd, "amd--kfd", door));
            admin.call("app_device_set", Map.of("code", amdCode, "computes", false));
            assertThat(definition(office, photosId)).as("step 3': off again").isEqualTo(Map.of("amd", amd));
            devices.detach(photosId, "amd");
            devices.give(photosId, DeviceType.GPU, "amd", "pci:0000:01:00.0", true);
            assertThat(definition(office, photosId)).as("step 3': given computing").containsEntry("amd--kfd", door);
            devices.detach(photosId, "amd");
            assertThat(definition(office, photosId)).as("step 3': taken back, the door with it").isEmpty();

            McpHttpSession.Answer gpu = admin.call("app_device_set", Map.of("app", vm, "kind", "gpu", "name", "gpu",
                "device", "pci:0000:01:00.0"));
            assertThat(gpu.error()).as("step 3: the card given by tool: " + gpu.text()).isFalse();
            assertThat(gpu.text()).as("step 3: its code and when it reaches the machine").contains("DV")
                .contains("reaches: at its next start");
            assertThat(devices.give(vmId, DeviceType.USB, "key", "usb:096e:0006:KEY1"))
                .as("step 3: a USB device reaches a machine at once").isEqualTo(DeviceType.Arrival.AT_ONCE);
            devices.give(vmId, DeviceType.DRIVE, "spare", "S7KXNS0W401182");
            devices.give(vmId, DeviceType.CARD, "sata", "pci:0000:05:00.0");
            assertThat(definition(office, vmId)).as("step 3: the machine's definition").containsAllEntriesOf(Map.of(
                "gpu", Map.of("type", "gpu", "gputype", "physical", "pci", "0000:01:00.0"),
                "key", Map.of("type", "usb", "vendorid", "096e", "productid", "0006", "serial", "KEY1",
                    "required", "false"),
                "spare", Map.of("type", "disk", "source", "/dev/disk/by-id/ata-Portable_SSD_S7KXNS0W401182"),
                "sata", Map.of("type", "pci", "address", "0000:05:00.0")));
            assertThat(definition(office, vmId)).as("step 3: the card's sound output shares its slot, which the gpu"
                + " device brings by itself: written again, the machine would not start").doesNotContainKey("gpu--1");
            devices.give(filmsId, DeviceType.GPU, "screen", "pci:0000:00:02.0");
            devices.give(photosId, DeviceType.GPU, "screen", "pci:0000:00:02.0");
            // 3a. Correct the name and path before the invocation is claimed; only the final choice reaches Incus.
            UUID addId = Uuids.v7();
            Row films = Models.get(InstanceModel.class).findById(filmsId);
            for (var invalid : List.of(Map.of("give", "nic", "name", "eth0"),
                    Map.of("give", "server", "device", "file", "path", "/etc/passwd"))) {
                Violations problem = catchThrowableOfType(Violations.class, () -> OperationPipeline.invoke(
                    OperationRequest.of(AddDevice.ADD, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
                        .subjects(List.of(films)).invocation(addId).form(new LinkedHashMap<>(invalid))));
                assertThat(problem.all().getFirst().path()).isEqualTo(invalid.containsKey("name") ? "name" : "path");
                assertThat(Commands.receiptKept(OperationPipeline.commandDatasource(AddDevice.ADD), addId))
                    .as("step 3a: no external claim").isFalse();
            }
            var corrected = OperationRequest.of(AddDevice.ADD, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
                .subjects(List.of(films)).invocation(addId)
                .form(Map.of("give", "server", "device", "file", "path", "/dev/ttyS0"));
            int attached = OperationPipeline.invoke(corrected).value();
            assertThat(attached).isPositive();
            assertThat(OperationPipeline.invoke(corrected).value()).as("step 3a: same device").isEqualTo(attached);
            assertThat(definition(office, filmsId)).as("step 3: the container's definition").isEqualTo(Map.of(
                "screen", Map.of("type", "gpu", "gputype", "physical", "pci", "0000:00:02.0", "mode", "0666"),
                "device-file", Map.of("type", "unix-char", "source", "/dev/ttyS0", "path", "/dev/ttyS0")));
            assertThat(definition(office, photosId)).as("step 3: the other container shares it")
                .containsKey("screen");
            // What a snapshot of the machine taken now holds (step 13), with a data disk and a network card of its own
            // that it no longer has by then, and a cloud-init disk an operator added by hand, which is no row's.
            String winVolume = new InstanceService().resolve(vmId).spec().handle() + "-scratch";
            Map<String, Object> asTaken = new LinkedHashMap<>(definition(office, vmId));
            asTaken.put("scratch", Map.of("type", "disk", "pool", "default-pool", "source", winVolume));
            asTaken.put("lan2", Map.of("type", "nic", "network", "hhx-rd1"));
            asTaken.put("cloud-init", Map.of("type", "disk", "source", "cloud-init:config"));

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

            // 4a. A graphics card several apps use (Gobelijn's AP2 and AP26, GP1): the AMD card shared by a Docker app
            //     and given by tool to an application running as its own user, computing. Each gets it at its own
            //     time; the application's read says what its container sees (the card's files, the compute door, the
            //     server's group numbers); the server's read names both holders and which one computes.
            int jellyId = app("jelly", "hohenheim:docker_container", dockerHostId, Map.of("image", "fake/image"),
                null, null, apps);
            Map<String, Object> ownUser = new LinkedHashMap<>(Map.of("image", "fake/app", "tag", "v1",
                "container_port", 8080));
            ownUser.put("runs_as_own_user", true);
            int ampId = app("amp", "hohenheim:application", dockerHostId, ownUser, null, null, apps);
            String amp = McpCalls.code(InstanceModel.MODEL_ID, ampId, operator);
            //     (LE6) The Docker app runs, started before the card is given, as its record says.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(jellyId))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING)
                .assign(InstanceModel.STARTED_AT, Now.instant().minusMillis(500)).updateAll();
            assertThat(devices.give(jellyId, DeviceType.GPU, "gpu", "pci:0000:01:00.0"))
                .as("step 4a: the Docker app at its next restart").isEqualTo(DeviceType.Arrival.NEXT_RESTART);
            //     (LE6) Its records say the card waits for its restart, as a shared folder's change does.
            assertThat(adminGet("/admin/instances/" + jellyId + "/page/overview").body())
                .as("step 4a: THE ASSERTION, the Docker app's health asks for the restart that gives it the card")
                .contains("A device waits for a restart")
                .contains("Device gpu of its server was given or made to compute after this app started.");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(jellyId))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_CREATED)
                .assign(InstanceModel.STARTED_AT, null).updateAll();
            McpHttpSession.Answer computing = admin.call("app_device_set", Map.of("app", amp, "kind", "gpu",
                "name", "gpu", "device", "pci:0000:01:00.0", "computes", true));
            assertThat(computing.error()).as("step 4a: given beside it, computing: " + computing.text()).isFalse();
            assertThat(computing.text()).as("step 4a: the application at its next deploy")
                .contains("reaches: at its next deploy");
            assertThat(InstanceDevices.deviceFilesOf(ampId)).as("step 4a: its releases are made with these files")
                .containsExactly("/dev/dri/renderD129", "/dev/dri/card1", "/dev/kfd");
            assertThat(InstanceDevices.deviceFilesOf(jellyId)).as("step 4a: the Docker app plays video only")
                .containsExactly("/dev/dri/renderD129", "/dev/dri/card1");
            String dockerCode = McpCalls.code(HostModel.MODEL_ID, dockerHostId, operator);
            String dockerName = PREFIX + "docker";
            //     (LE9) Before the deploy that gives them, the application's container sees none of them: its read
            //     says it gets them at its next deploy. The Docker app, started again after the card was given, sees
            //     the card's files, in the server's group numbers.
            String ampRead = admin.call("read", Map.of("codes", List.of(amp))).text();
            assertThat(ampRead).as("step 4a: THE ASSERTION, nothing is seen before the deploy that gives it")
                .doesNotContain("sees:").contains("gets: Its container gets /dev/dri/renderD129, /dev/dri/card1,"
                    + " /dev/kfd of " + dockerName + " at its next restart or deploy");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(jellyId))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING)
                .assign(InstanceModel.STARTED_AT, Now.instant().plusMillis(500)).updateAll();
            assertThat(admin.call("read", Map.of("codes", List.of(McpCalls.code(InstanceModel.MODEL_ID, jellyId,
                    operator)))).text())
                .as("step 4a: what the Docker app's container sees once started after the give, in the server's"
                    + " numbers")
                .contains("sees: Its container sees /dev/dri/renderD129, /dev/dri/card1 of " + dockerName
                    + " and runs in its groups 105 (render) and 44 (video)").doesNotContain("gets:");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(jellyId))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_CREATED)
                .assign(InstanceModel.STARTED_AT, null).updateAll();
            assertThat(admin.call("read", Map.of("codes", List.of(dockerCode))).text())
                .as("step 4a: every holder of the card, and which one computes")
                .contains("device pci:0000:01:00.0: Graphics card, with its sound output, 1002:731f (no name known), at"
                    + " 01:00. Held by: " + PREFIX + "jelly and " + PREFIX + "amp (computing)");
            assertThat(adminGet("/admin/hosts/" + dockerHostId + "/page/overview").body())
                .as("step 4a: its page links both holders, the one computing said so")
                .contains(PREFIX + "amp").contains("(computing)");
            assertThat(adminGet("/admin/instances/" + ampId + "/page/devices").body())
                .as("step 4a: THE ASSERTION, its Devices tab says the card computes").contains("(computing)");

            // 4b. Each refusal in its words, nothing written: a device file is not for an application (two of its
            //     releases would hold it at once), computing on a card whose maker's door is not proven here (Intel:
            //     nothing more to give; NVIDIA: its own runtime), on anything but a graphics card, and for a virtual
            //     machine, which holds its card whole.
            assertThat(words(() -> devices.give(ampId, DeviceType.DEVICE_FILE, "tty", "/dev/ttyUSB2")))
                .as("step 4b: no device file for an application")
                .isEqualTo(PREFIX + "amp cannot hold a device of this kind: Device file. An application runs each"
                    + " release in a container of its own, the one before still running beside it while it drains: it"
                    + " shares the graphics card and is given it at its next deploy. A device file, a USB device, a"
                    + " card or a whole drive is not for it: two of its containers would hold it at once.");
            assertThat(words(() -> devices.give(jellyId, DeviceType.GPU, "screen", "pci:0000:00:02.0", true)))
                .as("step 4b: an Intel card computes through what it has")
                .isEqualTo("CoffeeLake-S GT2 [UHD Graphics 630] is an Intel card: its compute programs go through the"
                    + " render node it is given for video already, so there is nothing more to give. Give it without"
                    + " computing");
            assertThat(words(() -> devices.give(jellyId, DeviceType.GPU, "nvidia", "pci:0000:07:00.0", true)))
                .as("step 4b: an NVIDIA card needs its own runtime")
                .isEqualTo("10de:2204 (no name known) is an NVIDIA card: computing on it needs NVIDIA's container"
                    + " runtime on " + dockerName + ", which Hohenheim does not set up, so it is not offered");
            assertThat(words(() -> devices.give(jellyId, DeviceType.DEVICE_FILE, "radio", "/dev/ttyUSB3", true)))
                .as("step 4b: only a graphics card computes")
                .isEqualTo("Only a graphics card computes, not this kind: Device file");
            assertThat(words(() -> devices.give(vmId, DeviceType.GPU, "screen2", "pci:0000:00:02.0", true)))
                .as("step 4b: not for a virtual machine").startsWith(PREFIX + "win is given no door to computing");
            assertThat(rows(jellyId)).as("step 4b: none of the refusals left a row").hasSize(1);

            // 4c. Computing is switched off by tool on the device's code, and the next deploy's files drop the door;
            //     taken back, the application holds nothing and the Docker app alone holds the card.
            String ampGpu = McpCalls.code(InstanceDeviceModel.MODEL_ID, rows(ampId).getFirst()
                .get(InstanceDeviceModel.ID), operator);
            McpHttpSession.Answer off = admin.call("app_device_set", Map.of("code", ampGpu, "computes", false));
            assertThat(off.error()).as("step 4c: switched off: " + off.text()).isFalse();
            assertThat(InstanceDevices.deviceFilesOf(ampId)).as("step 4c: video only")
                .containsExactly("/dev/dri/renderD129", "/dev/dri/card1");
            devices.detach(ampId, "gpu");
            assertThat(rows(ampId)).as("step 4c: taken back").isEmpty();
            assertThat(admin.call("read", Map.of("codes", List.of(dockerCode))).text())
                .as("step 4c: the Docker app alone holds it")
                .contains("at 01:00. Held by: " + PREFIX + "jelly").doesNotContain(PREFIX + "amp");

            // 5. The holders are said where the devices are listed, by tool and on the page.
            String held = admin.call("read", Map.of("codes", List.of(officeCode))).text();
            assertThat(held).as("step 5: the office read names the holders: " + held)
                .contains("device pci:0000:01:00.0: Graphics card, with its sound output, Radeon Pro 5700 XT, at"
                    + " 01:00. Held by: " + PREFIX + "win")
                .contains("device pci:0000:00:02.0: Graphics card, UHD Graphics 630, at 00:02. Held by: " + PREFIX
                    + "films and " + PREFIX + "photos, together with " + ownScreen)
                .contains("device /dev/ttyS0: Device file, /dev/ttyS0. Held by: " + PREFIX + "films");
            String vmRead = admin.call("read", Map.of("codes", List.of(vm))).text();
            assertThat(vmRead).as("step 5: the machine's read lists each device with its state: " + vmRead)
                .contains("Graphics card, with its sound output Radeon Pro 5700 XT, of " + officeName + ": given")
                .contains("USB device Software licence key, of " + officeName + ": given");
            assertThat(adminGet("/admin/instances/" + vmId + "/page/devices").body())
                .as("step 5: its Devices tab lists them").contains("Radeon Pro 5700 XT").contains("Portable SSD");

            // 5a. Board screen 2 and 3: the machine's Devices tab lists its devices in one list, the card waiting for
            //     its next start, each given row with its Take back and the one line saying a device is not data.
            //     Add a device opens the ONE dialog, wide, on the server's own devices: the three choices as cards,
            //     the devices this machine can hold as the rows of one list, each with what happens, the server's
            //     screen refused while containers share it, the one quiet sentence, the button giving it to the app.
            //     Picking the keyboard gives it at once.
            String devicesTab = "/admin/instances/" + vmId + "/page/devices";
            page.setViewportSize(1500, 900);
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
            assertThat(page.locator(DIALOG + " pl-choice-group[name='give'][orientation='vertical']").count())
                .as("step 5a: the choices are cards on one line").isZero();
            assertThat(page.locator(DIALOG + " pl-choice-group[name='device'][orientation='vertical'][size='compact']")
                .count()).as("step 5a: the server's devices are the rows of one list").isEqualTo(1);
            assertContainsText(OK, "Give it to " + PREFIX + "win", "step 5a: the button gives it to the app");
            // The cards draw their words in the browser, where they may land after the dialog opens: wait for them.
            page.waitForCondition(() -> page.locator(DIALOG + " pl-choice-group[name='device']").textContent()
                .contains("Keyboard"));
            String offered = page.locator(DIALOG + " pl-choice-group[name='device']").textContent();
            assertThat(offered).as("step 5a: what the machine can hold of its server")
                .contains("Wireless adapter. " + PREFIX + "win gets it at its next start.")
                .contains("Keyboard. " + PREFIX + "win gets it at once.")
                .contains("UHD Graphics 630. Not for this app: held by " + PREFIX + "films and " + PREFIX + "photos.")
                .doesNotContain("Device file").doesNotContain("Host bridge")
                // What the server keeps for itself is not offered: its own page says why.
                .doesNotContain("NVMe SSD Controller").doesNotContain("Ethernet 10G");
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

            // 5b. Board screen 2 on a container: its device file is a row of the same list, and its path is typed
            //     right under it, saying whose path it is.
            navigateToApp("/admin/instances/" + filmsId + "/page/devices");
            waitForHydration();
            click(ADD);
            page.waitForSelector(DIALOG + " pl-choice-group[name='device']");
            page.waitForCondition(() -> page.locator(DIALOG + " pl-choice-group[name='device']").textContent()
                .contains("Device file"));
            page.locator(DIALOG + " pl-choice-card:has-text('Device file')").click();
            page.waitForSelector(DIALOG + " input[name='path']");
            assertThat(page.locator(DIALOG + " input[name='path']").getAttribute("placeholder"))
                .as("step 5b: the path's example").isEqualTo("/dev/ttyUSB0");
            assertThat(page.locator(DIALOG).textContent()).as("step 5b: whose path it is")
                .contains("Its path on " + officeName + ".");
            assertContainsText(OK, "Give it to " + PREFIX + "films", "step 5b: the button gives it to the container");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/devices-dialog-container.png")));
            click(DIALOG + " pl-button[data-cms-confirm-cancel]");
            waitForHidden(DIALOG);

            // 6. Every refusal in its words, nothing written: a device that has a holder, a kind this kind of app
            //    cannot hold, the server's own screen and the card it is reached over, a whole card where the server
            //    cannot keep one apart, a non-operator.
            int otherId = app("other", "hohenheim:vm", officeId, Map.of(ImageOrigin.SETTING, ImageOrigin.INSTALL_MEDIA
                .key()), office, "virtual-machine", apps);
            McpHttpSession.Answer taken = admin.call("app_device_set", Map.of("app", McpCalls.code(
                InstanceModel.MODEL_ID, otherId, operator), "kind", "gpu", "name", "gpu", "device",
                "pci:0000:01:00.0"));
            assertThat(taken.text()).as("step 6: by tool: " + taken.text())
                .contains("Radeon Pro 5700 XT is held whole by " + PREFIX + "win: a device given whole has no other"
                    + " holder. Take it back there first");
            assertThat(words(() -> devices.give(otherId, DeviceType.DEVICE_FILE, "tty", "/dev/ttyS1")))
                .as("step 6: a device file is not for a machine")
                .isEqualTo(PREFIX + "other cannot hold a device of this kind: Device file. A virtual machine brings its"
                    + " own drivers, so it takes a device whole. A device file, which leads into the server's own"
                    + " driver, is not for it.");
            assertThat(words(() -> devices.give(filmsId, DeviceType.CARD, "wifi", "pci:0000:03:00.0")))
                .as("step 6: a card is not for a container").startsWith(PREFIX + "films cannot hold a device of this"
                    + " kind: Controller or card. A container uses the server's own drivers.");
            assertThat(words(() -> devices.give(otherId, DeviceType.GPU, "screen", "pci:0000:00:02.0")))
                .as("step 6: THE ASSERTION, the server's own screen, shared with containers, is not given whole beside"
                    + " them, naming every one of them")
                .isEqualTo("UHD Graphics 630 is shared by " + PREFIX + "films and " + PREFIX + "photos: a virtual"
                    + " machine takes a device whole, never beside them. Take it back from them first");
            assertThat(words(() -> devices.give(otherId, DeviceType.CARD, "lan", "pci:0000:04:00.0")))
                .as("step 6: nor the card it is reached over")
                .isEqualTo("Ethernet 10G cannot be given: " + officeName + " itself: it is reached over it");
            assertThat(words(() -> devices.give(filmsId, DeviceType.GPU, "screen2", "pci:0000:00:02.0")))
                .as("step 6: one app holds a device once")
                .isEqualTo(PREFIX + "films holds UHD Graphics 630 already");
            // A new row's name never holds the separator a card's further functions are written under (gpu--1).
            Row dashed = Models.get(InstanceDeviceModel.class).createEmptyRow();
            dashed.set(InstanceDeviceModel.INSTANCE_ID, otherId);
            dashed.set(InstanceDeviceModel.TYPE, InstanceDeviceModel.TYPE_NIC);
            dashed.set(InstanceDeviceModel.NAME, "lan--2");
            Throwable dashedRefused = catchThrowable(() -> Models.get(InstanceDeviceModel.class).save(dashed));
            assertThat(dashedRefused).as("step 6: a name with two dashes in a row").isInstanceOf(Violations.class);
            assertThat(operator.text(((Violations) dashedRefused).all().getFirst().message()))
                .as("step 6: refused in words").isEqualTo("'lan--2' is not a valid device name (lowercase letters,"
                    + " digits and dashes, never two dashes in a row; root and eth0 are reserved)");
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
                .contains(PREFIX + "films").contains(PREFIX + "photos").contains(", together with " + ownScreen);
            assertThat(page.locator(".hh-devices pl-table-row:has-text('UHD Graphics 630') [data-device-holder='"
                + PREFIX + "films']").count()).as("step 7a: each holder a link to its app").isEqualTo(1);
            assertThat(page.locator(".hh-devices pl-table-row:has-text('/dev/ttyS0')").textContent())
                .as("step 7a: the device file an app holds, by its path").contains("Device file")
                .contains(PREFIX + "films");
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

            // 9a. Board screen 5: the move's own page says so first, before any destination, and leads to the tab.
            navigateToApp("/admin/instances/" + vmId + "/page/" + HohenheimSlugs.Tab.MIGRATE);
            waitForHydration();
            assertThat(page.locator("[data-move-devices]").textContent()).as("step 9a: the refusal on the page")
                .contains(PREFIX + "win cannot move while it holds devices of " + officeName)
                .contains("A device stays with its server.").contains("Open its Devices");
            assertThat(page.locator(".hh-instance-migrate > pl-card").first().getAttribute("data-move-devices"))
                .as("step 9a: the refusal stands first").isEqualTo("1");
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
            //     its devices (a device file is listed only while held, so it is held throughout and let go after).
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
            assertThat(probe.warmedRoundTrips(() -> HostDevices.readLines(keys, operator)))
                .as("step 11: as many queries with fewer holders").isEqualTo(many);
            assertThat(probe.warmedRoundTrips(() -> HostDevices.view(officeRow, ENGLISH, Zenit.getMessageResolver())))
                .as("step 11: the page's list too").isEqualTo(listed);
            devices.detach(filmsId, "device-file");

            // 12. Taken back: the card with its function, the key; the Docker app's rows alone.
            devices.detach(vmId, "gpu");
            devices.detach(vmId, "key");
            assertThat(definition(office, vmId)).as("step 12: gone from the definition")
                .doesNotContainKeys("gpu", "gpu--1", "key").containsKeys("spare", "sata");
            devices.detach(dockerAppId, "screen");
            assertThat(rows(dockerAppId)).as("step 12: the Docker app keeps its device file only")
                .extracting(row -> (String) row.get(InstanceDeviceModel.NAME)).containsExactly("radio");

            // 13. Restored from the snapshot taken at step 3, which still holds the card, the key, a data disk and a
            //     network card the machine no longer has, the card meanwhile given to the other machine: each is taken
            //     off before anything starts it and said, the disk's volume kept; the card stays with its one holder;
            //     the hand-made cloud-init disk is no row's and stays. The keyboard given since is NOT written by the
            //     restore: as on origin, only a deploy writes it (this world's server refuses a deploy before it
            //     reaches the devices, so that half is origin's reconcile, unchanged). A restore brings back the
            //     machine, never a device.
            assertThat(devices.give(otherId, DeviceType.GPU, "gpu", "pci:0000:01:00.0"))
                .as("step 13: the card goes to the other machine, stopped").isEqualTo(DeviceType.Arrival.NEXT_START);
            String winHandle = new InstanceService().resolve(vmId).spec().handle();
            office.daemon.customVolumes.put(winVolume, new LinkedHashMap<>(Map.of("name", winVolume)));
            int takenId = nativeSnapshot(office, vmId, "hib-rd1-taken", asTaken, snapshots);
            List<String> said = OperationTold.around(() -> {
                new InstanceSnapshots().restore(takenId);
                return null;
            }).told().stream().map(operator::text).toList();
            String winName = PREFIX + "win";
            String takenOff = " no longer has: it was taken off, so " + winName + " starts without it.";
            assertThat(said).as("step 13: THE ASSERTION, each device the record does not name, in words")
                .containsExactly(
                    "Snapshot hib-rd1-taken still held " + winName + "'s device gpu (Graphics card), which " + winName
                        + takenOff,
                    "Snapshot hib-rd1-taken still held " + winName + "'s device key (USB device), which " + winName
                        + takenOff,
                    "Snapshot hib-rd1-taken still held " + winName + "'s device scratch (Disk), which " + winName
                        + takenOff,
                    "Snapshot hib-rd1-taken still held " + winName + "'s device lan2 (NIC), which " + winName
                        + takenOff);
            assertThat(office.daemon.restoresTaken).as("step 13: restored").contains(winHandle + "@hib-rd1-taken");
            assertThat(definition(office, vmId)).as("step 13: the machine holds no device its rows do not name, and"
                + " the restore wrote none").doesNotContainKeys("gpu", "key", "scratch", "lan2", "usb")
                .containsKeys("spare", "sata");
            assertThat(definition(office, vmId)).as("step 13: a disk no row writes is no row's: kept")
                .containsEntry("cloud-init", Map.of("type", "disk", "source", "cloud-init:config"));
            assertThat(definition(office, otherId)).as("step 13: the card stays with its one holder")
                .containsEntry("gpu", Map.of("type", "gpu", "gputype", "physical", "pci", "0000:01:00.0"));
            assertThat(office.daemon.customVolumes).as("step 13: the data disk's volume is kept")
                .containsKey(winVolume);
            InstanceService.requireDeployAdmitted(vmId);

            // 13a. A restore whose snapshot holds no device the rows do not name writes nothing beside the restore.
            int sameId = nativeSnapshot(office, vmId, "hib-rd1-same", new LinkedHashMap<>(definition(office, vmId)),
                snapshots);
            office.daemon.refusedInstanceEdits.add("step 13a: a definition write");
            List<String> quiet = OperationTold.around(() -> {
                new InstanceSnapshots().restore(sameId);
                return null;
            }).told().stream().map(operator::text).toList();
            assertThat(List.of(office.daemon.restoresTaken.contains(winHandle + "@hib-rd1-same"), quiet,
                    List.copyOf(office.daemon.refusedInstanceEdits)))
                .as("step 13a: restored, nothing said, no definition written")
                .containsExactly(true, List.of(), List.of("step 13a: a definition write"));
            office.daemon.refusedInstanceEdits.clear();

            // 13b. The check cannot read the restored definition within its time (the clock moved past it by the
            //      failed read): the restore stands and the record is not held; the key it brought back is still on
            //      the definition, nothing is remembered of the check, and the words say restoring again checks again.
            Duration offset = Now.offset();
            Map<String, Object> withKey = new LinkedHashMap<>(definition(office, vmId));
            withKey.put("key", Map.of("type", "usb", "vendorid", "096e", "productid", "0006", "serial", "KEY1",
                "required", "false"));
            int unreadId = nativeSnapshot(office, vmId, "hib-rd1-unread", withKey, snapshots);
            Map<String, Object> configBefore = new LinkedHashMap<>(configOf(office, vmId));
            // Two reads fail: the count of the server's pool a restore asks for first (only logged), then the check's.
            AtomicInteger unread = new AtomicInteger();
            office.daemon.unreadAfterNextRestore = 2;
            office.daemon.onUnreadDefinition = () -> {
                if (unread.incrementAndGet() == 2) {
                    Now.setOffset(Now.offset().plus(InstanceDevices.CONVERGE_WITHIN));
                }
            };
            List<String> unchecked;
            try {
                unchecked = OperationTold.around(() -> {
                    new InstanceSnapshots().restore(unreadId);
                    return null;
                }).told().stream().map(operator::text).toList();
            } finally {
                office.daemon.onUnreadDefinition = null;
                Now.setOffset(offset);
            }
            assertThat(unchecked).as("step 13b: THE ASSERTION, the unfinished check said").containsExactly("Snapshot"
                + " hib-rd1-unread was restored, but Hohenheim could not check " + winName + "'s devices against what "
                + winName + " holds: a device the snapshot still held may still be on it. Restore snapshot"
                + " hib-rd1-unread again to check them again.");
            assertThat(List.of(String.valueOf((Object) Models.get(InstanceModel.class).findById(vmId)
                    .get(InstanceModel.STATUS)), definition(office, vmId).containsKey("key"),
                    configOf(office, vmId).equals(configBefore)))
                .as("step 13b: restored and not held, the key still on it, no key of its own left on the definition")
                .containsExactly(InstanceModel.STATUS_STOPPED, true, true);

            // 13c. A restore whose snapshot also holds the card the other machine holds now, the licence key (a USB
            //      device known by its serial) given to the other machine since, and a card of two functions, while
            //      its server refuses every write within the check's time: the card's and the key's other holder is
            //      known by the rule a give is judged by, so the machine stays stopped, not in error, and that is said
            //      naming each and its holder; the other device it could not take off is said too.
            devices.give(otherId, DeviceType.USB, "key", "usb:096e:0006:KEY1");
            Map<String, Object> withCard = new LinkedHashMap<>(definition(office, vmId));
            withCard.put("gpu", Map.of("type", "gpu", "gputype", "physical", "pci", "0000:01:00.0"));
            withCard.put("fw", Map.of("type", "pci", "address", "0000:07:00.0"));
            withCard.put("fw--1", Map.of("type", "pci", "address", "0000:07:00.1"));
            int heldId = nativeSnapshot(office, vmId, "hib-rd1-held", withCard, snapshots);
            office.daemon.refusedInstanceEdits.add("step 13c: the server refuses the write");
            office.daemon.onRefusedEdit = () -> Now.setOffset(Now.offset().plus(InstanceDevices.CONVERGE_WITHIN));
            int startsBefore = office.daemon.stateChanges.size();
            List<String> heldSaid;
            try {
                heldSaid = OperationTold.around(() -> {
                    new InstanceSnapshots().restore(heldId);
                    return null;
                }).told().stream().map(operator::text).toList();
            } finally {
                office.daemon.onRefusedEdit = null;
                office.daemon.refusedInstanceEdits.clear();
                Now.setOffset(offset);
            }
            String notTakenOff = " no longer has, and Hohenheim could not take it off: it is still on " + winName
                + ". Restore snapshot hib-rd1-held again to take it off.";
            String heldOther = " holds now, and Hohenheim could not take it off: " + winName + " stays stopped, so the"
                + " device never runs on two machines. Restore snapshot hib-rd1-held again once its server answers:"
                + " that restore takes the device off.";
            assertThat(heldSaid).as("step 13c: THE ASSERTION, the card, the key and their other holder named")
                .containsExactly(
                "Snapshot hib-rd1-held still held " + winName + "'s device key (USB device), which " + PREFIX
                    + "other" + heldOther,
                "Snapshot hib-rd1-held still held " + winName + "'s device gpu (Graphics card), which " + PREFIX
                    + "other" + heldOther,
                "Snapshot hib-rd1-held still held " + winName + "'s device fw (Controller or card), which " + winName
                    + notTakenOff);
            assertThat(List.of(String.valueOf((Object) Models.get(InstanceModel.class).findById(vmId)
                    .get(InstanceModel.STATUS)), office.daemon.stateChanges.subList(startsBefore,
                    office.daemon.stateChanges.size()).stream().noneMatch(change -> change.startsWith("start"))))
                .as("step 13c: stopped, not in error, and nothing started").containsExactly(
                    InstanceModel.STATUS_STOPPED, true);

            // 13d. The one way out the words name: the same snapshot restored again while the server answers. The
            //      check runs again, each device taken off and said (the key, the card, the card of two functions
            //      with both); the machine ends clean and stopped, the other machine keeps its card.
            List<String> finished = OperationTold.around(() -> {
                new InstanceSnapshots().restore(heldId);
                return null;
            }).told().stream().map(operator::text).toList();
            assertThat(finished).as("step 13d: THE ASSERTION, each device taken off once the server answers")
                .containsExactly(
                    "Snapshot hib-rd1-held still held " + winName + "'s device key (USB device), which " + winName
                        + takenOff,
                    "Snapshot hib-rd1-held still held " + winName + "'s device gpu (Graphics card), which " + winName
                        + takenOff,
                    "Snapshot hib-rd1-held still held " + winName + "'s device fw (Controller or card), which "
                        + winName + takenOff);
            assertThat(definition(office, vmId)).as("step 13d: the definition holds the rows' devices")
                .doesNotContainKeys("key", "gpu", "fw", "fw--1").containsKeys("spare", "sata");
            assertThat(List.of(String.valueOf((Object) Models.get(InstanceModel.class).findById(vmId)
                    .get(InstanceModel.STATUS)), configOf(office, vmId).equals(configBefore)))
                .as("step 13d: stopped and clean, no key of its own left on the definition")
                .containsExactly(InstanceModel.STATUS_STOPPED, true);
            assertThat(definition(office, otherId)).as("step 13d: the card stays with its one holder")
                .containsKey("gpu");

            // 13e. A data disk given since, which a snapshot holds under the same name in an older shape (no pool, a
            //      volume of another name): the restore leaves it exactly as the snapshot brought it and writes
            //      nothing, never repointing it to a new empty volume; the redeploy's own reconcile judges it as
            //      origin does.
            devices.attachDisk(vmId, "data", 1);
            assertThat(definition(office, vmId).get("data")).as("step 13e: written with its pool and own volume")
                .asInstanceOf(InstanceOfAssertFactories.MAP).containsKey("pool")
                .containsEntry("source", winHandle + "-data");
            Map<String, Object> older = new LinkedHashMap<>(definition(office, vmId));
            older.put("data", Map.of("type", "disk", "source", winHandle + "-data-before"));
            int olderId = nativeSnapshot(office, vmId, "hib-rd1-older", older, snapshots);
            office.daemon.refusedInstanceEdits.add("step 13e: a definition write");
            List<String> olderSaid = OperationTold.around(() -> {
                new InstanceSnapshots().restore(olderId);
                return null;
            }).told().stream().map(operator::text).toList();
            assertThat(List.of(olderSaid, definition(office, vmId).get("data"),
                    List.copyOf(office.daemon.refusedInstanceEdits)))
                .as("step 13e: THE ASSERTION, nothing said, the older disk left as brought, no definition written")
                .containsExactly(List.of(), Map.of("type", "disk", "source", winHandle + "-data-before"),
                    List.of("step 13e: a definition write"));
            office.daemon.refusedInstanceEdits.clear();

            // 14. A machine whose emulator stops at once on a card of its definition is refused naming that device,
            //     the newest of its last lines deciding (an earlier one names the other card); the emulator's own
            //     lines stay the host's (the line measured on lambik 2026-12-09).
            devices.give(otherId, DeviceType.CARD, "wifi", "pci:0000:03:00.0");
            String otherHandle = new InstanceService().resolve(otherId).spec().handle();
            office.daemon.instanceLogs.put(otherHandle + "/qemu.log", "char device redirected to /dev/pts/3 (label"
                + " console)\nvfio 0000:01:00.0: was reset\nvfio 0000:03:00.0: invalid PCI interrupt pin 255\n");
            office.daemon.refuseNextStart = "Failed to run: forkqemu " + otherHandle + ": exit status 1";
            Throwable stopped = catchThrowable(() -> new InstanceService().resolve(otherId).runtime()
                .start(otherHandle));
            assertThat(operator.text(DeployFailure.reasonOf(stopped))).as("step 14: THE ASSERTION, the device named")
                .isEqualTo("the server could not start its virtual machine: the emulator stopped at once on its device"
                    + " wifi");
            assertThat(DeployFailure.hostLinesOf(stopped)).as("step 14: the emulator's line, for the stored detail")
                .contains("vfio 0000:03:00.0: invalid PCI interrupt pin 255");
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            snapshots.forEach(id -> HardDeletes.byId(Models.get(InstanceSnapshotModel.class), id));
            for (int app : apps) {
                rows(app).forEach(row -> HardDeletes.row(Models.get(InstanceDeviceModel.class), row));
                HardDeletes.byId(Models.get(InstanceModel.class), app);
            }
            for (int server : servers) {
                HardDeletes.byId(Models.get(HostModel.class), server);
            }
        }
    }

    @Test
    void aServerIsPreparedForAWholeCardAndRestartsOnlyWhenAsked() throws Exception {
        AccessContext operator = TenantConduits.operator();
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        List<Integer> apps = new ArrayList<>();
        List<Integer> servers = new ArrayList<>();
        try (FakeIncusSocket lambikDaemon = FakeIncusSocket.start();
             FakeIncusSocket nolanDaemon = FakeIncusSocket.start()) {
            lambikDaemon.daemon.resources = lambikResources();
            nolanDaemon.daemon.resources = nolanResources();
            int lambikId = socketHost(lambikDaemon, "lambik");
            int nolanId = socketHost(nolanDaemon, "nolan");
            servers.addAll(List.of(lambikId, nolanId));
            drive(lambikId, "C02D4270PN5T", "[{\"kind\":\"system\"}]");
            Machine lambik = Machine.lambik();
            Machine nolan = Machine.nolan();
            Map<Integer, Machine> machines = Map.of(lambikId, lambik, nolanId, nolan);
            HostShell.SHELLS.install(server -> server != null && machines.containsKey(server.get(HostModel.ID))
                ? machines.get(server.get(HostModel.ID)) : real.of(server));
            String lambikName = PREFIX + "lambik";
            String nolanName = PREFIX + "nolan";
            String lambikCode = McpCalls.code(HostModel.MODEL_ID, lambikId, operator);
            int winId = app("win", "hohenheim:vm", lambikId, Map.of(ImageOrigin.SETTING, ImageOrigin.INSTALL_MEDIA
                .key(), StartOrder.ORDER, 1), lambikDaemon, "virtual-machine", apps);
            int buildId = app("build", "hohenheim:system_container", lambikId, Map.of("image", "images:debian/12",
                StartOrder.ORDER, 2), null, null, apps);
            int statusId = app("status", "hohenheim:system_container", lambikId, Map.of("image", "images:debian/12"),
                null, null, apps);
            for (int id : List.of(winId, buildId, statusId)) {
                Row running = Objects.requireNonNull(Models.get(InstanceModel.class).findById(id));
                running.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
                Models.get(InstanceModel.class).save(running);
            }
            String win = McpCalls.code(InstanceModel.MODEL_ID, winId, operator);
            InstanceDevices devices = new InstanceDevices();

            // 1. Lambik draws its own screen on its only graphics card, and keeps cards apart: the card is no longer
            //    "not given whole", Lambik needs the programs that leave a card alone from its start, and a helper 15
            //    says, in the board's words, that giving a card needs version 16.
            observe(lambikId);
            Row lambikRow = Objects.requireNonNull(Models.get(HostModel.class).findById(lambikId));
            assertThat(admin.call("read", Map.of("codes", List.of(lambikCode))).text())
                .as("step 1: the screen's card can be given")
                .contains("device pci:0000:01:00.0: Graphics card, with its sound output, Radeon Pro 5700 XT, at 01:00."
                    + " Held by: " + LinkedServers.ownName() + "'s own screen")
                .doesNotContain("Not given whole: " + LinkedServers.ownName() + "'s own screen")
                .doesNotContain("restart: ")
                .doesNotContain("devices: ");
            assertThat(ProgramUses.CARDS_APART.neededOn(lambikRow)).as("step 1: what leaves a card alone is needed")
                .containsExactly(ServerPrograms.UPDATE_INITRAMFS, ServerPrograms.LSINITRAMFS, ServerPrograms.MODPROBE);
            assertThat(operator.text(Objects.requireNonNull(PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(15),
                    "level-it", PrivilegedHelper.needed(), List.of(), 0, 0, HostDevices.givesCardsWhole(lambikRow)
                        ? PrivilegedHelper.Verb.DEVICE_ASIDE.since() : 0).found()).words()))
                .as("step 1: a helper 15 is said as too old for giving a card")
                .isEqualTo("Its privileged helper is version 15, which does all else this Hohenheim asks of it, but"
                    + " giving a card to an app needs version 16: that is refused until it is level. Bring it level"
                    + " with: level-it");

            // 2. With that helper 15 the give is refused in its words, before any row: no arm of the helper ran.
            lambik.helper15 = true;
            assertThat(words(() -> devices.give(winId, DeviceType.GPU, "gpu", "pci:0000:01:00.0")))
                .as("step 2: an older helper refuses").isEqualTo(lambikName + " could not leave the card alone: "
                    + PrivilegedHelper.TOO_OLD);
            assertThat(rows(winId)).as("step 2: nothing given").isEmpty();
            lambik.helper15 = false;

            // 3. Without update-initramfs on Lambik the give is refused by the one missing-program refusal, naming
            //    Install what is missing; the helper is not asked.
            lambik.missing.add("update-initramfs");
            lambik.calls.clear();
            assertThat(words(() -> devices.give(winId, DeviceType.GPU, "gpu", "pci:0000:01:00.0")))
                .as("step 3: a missing program refuses").isEqualTo("update-initramfs is not installed on " + lambikName
                    + ", so no card can be left alone from the moment " + lambikName + " starts. Install it with"
                    + " Install what is missing on the page of " + lambikName + ".");
            assertThat(lambik.calls).as("step 3: the helper was not asked").isEmpty();
            lambik.missing.clear();

            // 4. Given by tool: the card and its sound output are set aside for Lambik's next start, each by its ids,
            //    and the answer says the card waits for that restart; the machine's definition does not hold it yet.
            McpHttpSession.Answer given = admin.call("app_device_set", Map.of("app", win, "kind", "gpu", "name",
                "gpu", "device", "pci:0000:01:00.0"));
            assertThat(given.error()).as("step 4: given: " + given.text()).isFalse();
            assertThat(given.text()).as("step 4: it waits for the restart")
                .contains("reaches: once " + lambikName + " has restarted");
            assertThat(lambik.calls).as("step 4: the helper's exact calls").containsExactly(
                "device-aside add 0000:01:00.0 1002:731f", "device-aside add 0000:01:00.1 1002:ab38");
            assertThat(definition(lambikDaemon, winId)).as("step 4: the machine runs as before")
                .doesNotContainKeys("gpu", "gpu--1");

            // 5. What waits is a fact of Lambik, said by tool, on the card's row, on the app and as the band of its
            //    page above Devices, in the board's words.
            assertThat(admin.call("read", Map.of("codes", List.of(lambikCode))).text())
                .as("step 5: Lambik's read").contains("restart: " + lambikName + " must restart before " + PREFIX
                    + "win gets its graphics card")
                .contains("Held by: " + PREFIX + "win, once " + lambikName + " has restarted");
            assertThat(admin.call("read", Map.of("codes", List.of(win))).text()).as("step 5: the app's read")
                .contains("Graphics card, with its sound output Radeon Pro 5700 XT, of " + lambikName + ": after "
                    + lambikName + "'s restart");
            assertThat(adminGet("/admin/hosts/" + lambikId + "/page/overview").body()).as("step 5: the band")
                .contains("must restart before " + PREFIX + "win gets its graphics card")
                .contains("its built-in screen then belongs to " + PREFIX + "win. Nothing restarts by itself.");

            // 5a. Board screen 3 and 4 in the journey's browser: the app's Devices tab leads with the band saying its
            //     card waits for Lambik's restart and that Lambik's page asks for it; that page draws its band, and its
            //     More menu, whose rows are drawn as it opens, offers the restart by Lambik's name.
            page.setViewportSize(1500, 900);
            navigateToApp("/admin/instances/" + winId + "/page/devices");
            waitForHydration();
            assertThat(page.locator("[data-devices-wait]").textContent()).as("step 5a: the tab's band")
                .contains("Its graphics card waits for a restart of " + lambikName)
                .contains("Until then " + PREFIX + "win runs as before.")
                .contains("The page of " + lambikName + " asks for the restart.");
            assertThat(page.locator("[data-devices-wait-server]").count()).as("step 5a: a link to Lambik's page")
                .isEqualTo(1);
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/devices-app-waits.png"))
                .setFullPage(true));
            navigateToApp("/admin/hosts/" + lambikId + "/page/overview");
            waitForHydration();
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/devices-server-restart.png"))
                .setFullPage(true));
            page.locator(".cms-record-toolbar pl-dropdown-menu-trigger pl-button").first().click();
            BoundedAssertions.assertThat(page.locator(".pl-dropdown-menu-content__popup:visible"))
                .containsText("Restart " + lambikName);

            // 6. The restart, asked: what it means names the apps and the order they come back in; a non-operator is
            //    refused by tool; the operator's power with Lambik's code restarts it through the helper and answers
            //    what it started.
            assertThat(operator.text(ServerRestart.question(lambikRow))).as("step 6: the dialog's words")
                .isEqualTo("3 apps run on " + lambikName + ". They are stopped, " + lambikName + " restarts, and they"
                    + " come back in their start order: " + PREFIX + "win and " + PREFIX + "build, then together: "
                    + PREFIX + "status. " + lambikName + " and its apps cannot be reached for a few minutes. Whether "
                    + lambikName + " runs other services that do not start by themselves is not known.");
            UUID customerId = ApiSupport.user(PREFIX + McpCalls.letters() + "@restart.test", "Restart Customer");
            lambik.calls.clear();
            Throwable tenant = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                    HostParts.RESTART_SERVER, CmsPlacementSurface.ADMIN_ACTION)
                .caller(AccessContext.of(TenantConduits.stubFor(new UserPrincipal(customerId, "Restart Customer"))))
                .subjectKeys(List.of(String.valueOf(lambikId))).invocation(Uuids.v7())).run());
            assertThat(tenant).as("step 6: only an operator restarts a server").isInstanceOf(DomainRefusal.class);
            HostPreflight.storeCheck(Objects.requireNonNull(Models.get(HostModel.class).findById(lambikId)),
                PrivilegedHelperCheck.NAME, PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(15), "level-it"));
            DomainRefusal older = catchThrowableOfType(DomainRefusal.class, () -> OperationPipeline.invoke(
                OperationRequest.of(HostParts.RESTART_SERVER, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
                    .subjectKeys(List.of(String.valueOf(lambikId))).invocation(Uuids.v7())).run());
            assertThat(older).as("step 6: a helper 15 is refused before anything runs").isNotNull();
            assertThat(operator.text(older.shown())).as("step 6: in words naming the version")
                .startsWith("This needs version 16 of the privileged helper of " + lambikName + ". Its privileged"
                    + " helper is version 15");
            assertThat(lambik.calls).as("step 6: nothing restarted").isEmpty();
            HostPreflight.storeCheck(Objects.requireNonNull(Models.get(HostModel.class).findById(lambikId)),
                PrivilegedHelperCheck.NAME, PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(16), "level-it"));
            McpHttpSession.Answer restarted = admin.call("power", Map.of("code", lambikCode, "action", "restart"));
            assertThat(restarted.error()).as("step 6: restarted: " + restarted.text()).isFalse();
            assertThat(restarted.text()).as("step 6: it answers what it started")
                .contains(lambikName + " restarts in 10 seconds. Its 3 apps stop and come back in their start order: "
                    + PREFIX + "win and " + PREFIX + "build, then together: " + PREFIX + "status.");
            assertThat(lambik.calls).as("step 6: through the helper, once").containsExactly("server-restart");

            // 7. Lambik started again with the card left alone from its first moment: the fact no longer holds, so
            //    the band, the read line and the waiting words are gone.
            assertThat(admin.call("read", Map.of("codes", List.of(lambikCode))).text())
                .as("step 7: under way until it is seen in another start").contains("updates restart: under way");
            lambik.restart();
            SystemStarts.seen(lambikRow, "00000000-0000-0000-0000-000000000002");
            observe(lambikId);
            assertThat(admin.call("read", Map.of("codes", List.of(lambikCode))).text())
                .as("step 7: nothing waits").doesNotContain("restart: ").doesNotContain("once " + lambikName)
                .contains("Held by: " + PREFIX + "win");
            assertThat(admin.call("read", Map.of("codes", List.of(win))).text()).as("step 7: given")
                .contains("Radeon Pro 5700 XT, of " + lambikName + ": given");
            assertThat(adminGet("/admin/hosts/" + lambikId + "/page/overview").body()).as("step 7: no band")
                .doesNotContain("must restart before");

            // 8. Taken back: the card and its sound output leave the list, and Lambik says when it uses the card
            //    again.
            lambik.calls.clear();
            devices.detach(winId, "gpu");
            assertThat(lambik.calls).as("step 8: off the list").containsExactly(
                "device-aside remove 0000:01:00.0 1002:731f", "device-aside remove 0000:01:00.1 1002:ab38");
            assertThat(admin.call("read", Map.of("codes", List.of(lambikCode))).text()).as("step 8: free again")
                .contains("Radeon Pro 5700 XT, at 01:00. Held by: Free; " + lambikName + " uses it again once it has"
                    + " restarted");

            // 9. A card no driver of Lambik holds is set aside and taken by vfio-pci at once: nothing waits.
            lambik.calls.clear();
            assertThat(devices.give(winId, DeviceType.CARD, "sata", "pci:0000:05:00.0"))
                .as("step 9: at the machine's next start, as any card").isEqualTo(DeviceType.Arrival.NEXT_START);
            assertThat(lambik.calls).as("step 9: set aside").containsExactly("device-aside add 0000:05:00.0 8086:a352");
            assertThat(admin.call("read", Map.of("codes", List.of(lambikCode))).text()).as("step 9: nothing waits")
                .doesNotContain("restart: ");
            devices.detach(winId, "sata");

            // 10. Nolan keeps no card apart yet, though its firmware offers it: started otherwise than through GRUB
            //     a card is refused in words; started through GRUB the kernel setting is written first, and the card
            //     waits for Nolan's restart.
            int guestId = app("guest", "hohenheim:vm", nolanId, Map.of(ImageOrigin.SETTING, ImageOrigin.INSTALL_MEDIA
                .key()), nolanDaemon, "virtual-machine", apps);
            nolan.grub = false;
            observe(nolanId);
            assertThat(words(() -> devices.give(guestId, DeviceType.CARD, "xhci", "pci:0000:00:07.0")))
                .as("step 10: no GRUB").isEqualTo("USB controller cannot be given whole: " + nolanName + " keeps a"
                    + " card apart only with a kernel setting, and it does not start through GRUB, the one boot loader"
                    + " Hohenheim writes that setting for");
            nolan.grub = true;
            observe(nolanId);
            Row nolanRow = Objects.requireNonNull(Models.get(HostModel.class).findById(nolanId));
            assertThat(ProgramUses.KERNEL_SETTING.neededOn(nolanRow)).as("step 10: the setting's program is needed")
                .containsExactly(ServerPrograms.UPDATE_GRUB);
            String nolanCode = McpCalls.code(HostModel.MODEL_ID, nolanId, operator);
            assertThat(admin.call("read", Map.of("codes", List.of(nolanCode))).text())
                .as("step 10: it can, with the setting").doesNotContain("devices: ");
            assertThat(devices.give(guestId, DeviceType.CARD, "xhci", "pci:0000:00:07.0"))
                .as("step 10: after Nolan's restart").isEqualTo(DeviceType.Arrival.AFTER_SERVER_RESTART);
            assertThat(nolan.calls).as("step 10: the setting first, then the card")
                .containsExactly("device-start", "device-aside add 0000:00:07.0 1b36:000d");
            assertThat(admin.call("read", Map.of("codes", List.of(nolanCode))).text()).as("step 10: the fact")
                .contains("restart: " + nolanName + " must restart before " + PREFIX + "guest gets its card");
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

    @Test
    void aServersOwnScreenShowsItsConsoleAPageOrNothingAsChosen() throws Exception {
        AccessContext operator = TenantConduits.operator();
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        List<Integer> apps = new ArrayList<>();
        List<Integer> servers = new ArrayList<>();
        BrowserContext signedOut = null;
        List<Integer> backups = new ArrayList<>();
        List<Integer> lanParents = new ArrayList<>();
        String mainUrlBefore = ServerSettings.VALUES.getValue(ServerSettings.Network.MAIN_URL);
        try (FakeIncusSocket daemon = FakeIncusSocket.start()) {
            daemon.daemon.resources = lambikResources();
            int lambikId = socketHost(daemon, "screen");
            elsewhere(lambikId);
            servers.add(lambikId);
            Machine lambik = Machine.lambik();
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), lambikId)
                ? lambik : real.of(server));
            String name = PREFIX + "screen";
            String code = McpCalls.code(HostModel.MODEL_ID, lambikId, operator);
            int winId = app("screen-win", "hohenheim:vm", lambikId, Map.of(ImageOrigin.SETTING,
                ImageOrigin.INSTALL_MEDIA.key()), daemon, "virtual-machine", apps);
            status(winId, InstanceModel.STATUS_RUNNING);
            String win = McpCalls.code(InstanceModel.MODEL_ID, winId, operator);

            // 1. The heartbeat reads Lambik's devices and its screen through its helper: one read line says its display
            //    and what it shows, its console until someone chooses; its graphics card's row on its page says the
            //    same and links to where it is chosen (board FO157 screen 6, first list).
            observe(lambikId);
            ServerScreens.observe(server(lambikId));
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 1: Lambik's read")
                .contains("screen: Built-in display, 5120 x 2880. Shows: its console")
                .contains("Held by: " + name + "'s own screen");
            assertThat(adminGet("/admin/hosts/" + lambikId + "/page/overview").body()).as("step 1: the card's row")
                .contains(name + "'s own screen, which shows").contains("its console")
                .contains("/admin/hosts/" + lambikId + "/page/screen");

            // 2. Traffic, chosen by tool: a screen link is made for Lambik alone and its address given to the helper on
            //    its stdin, never answered or read; the helper shows a page; the read says Traffic.
            lambik.calls.clear();
            McpHttpSession.Answer traffic = admin.call("server_set", Map.of("code", code, "screen", "traffic"));
            assertThat(traffic.error()).as("step 2: chosen: " + traffic.text()).isFalse();
            assertThat(shown(lambik)).as("step 2: the helper shows a page, once").containsExactly("screen-show page");
            Matcher given = Pattern.compile("^https?://[^\\s]+/screen/(znsl_[A-Za-z0-9_-]+)\\n$")
                .matcher(lambik.given.getFirst());
            assertThat(given.find()).as("step 2: the page's address on stdin: " + lambik.given).isTrue();
            String token = given.group(1);
            String trafficRead = admin.call("read", Map.of("codes", List.of(code))).text();
            assertThat(trafficRead).as("step 2: the read").contains("Shows: Traffic of every site")
                .doesNotContain(token);
            assertThat(traffic.text()).as("step 2: never answered").doesNotContain(token);
            assertThat(screenLinks(lambikId)).as("step 2: one link, Lambik's").isEqualTo(1);

            // 3. A wrong token and the TV page are the ordinary not-found; the screen's page, opened signed out, draws
            //    Traffic as the TV page does, with no panel and no way into it.
            assertThat(httpGet("/screen/znsl_nothing", null).statusCode()).as("step 3: a wrong token").isEqualTo(404);
            assertThat(httpGet("/tv/" + token, null).statusCode()).as("step 3: the link opens no TV page")
                .isEqualTo(404);
            signedOut = page.context().browser().newContext();
            Page glass = signedOut.newPage();
            List<String> sockets = new CopyOnWriteArrayList<>();
            glass.onWebSocket(socket -> sockets.add(socket.url()));
            glass.setViewportSize(1500, 844);
            glass.navigate(baseUrl() + "/screen/" + token);
            glass.waitForSelector("[data-hh-screen='traffic'] hh-traffic-activity[tv]", WAIT);
            assertThat(glass.locator("a[href*='/" + HohenheimSlugs.ADMIN + "']").count())
                .as("step 3: no way into the panel").isZero();
            glass.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/screen-traffic.png")));

            // 4. The screen of an app, chosen by its code: between Hohenheim's own pictures the open page draws it in
            //    place and nothing restarts; its socket admits that link for that app alone, watching.
            lambik.calls.clear();
            assertThat(admin.call("server_set", Map.of("code", code, "screen", win)).error()).as("step 4: chosen")
                .isFalse();
            assertThat(shown(lambik)).as("step 4: nothing restarts").isEmpty();
            glass.waitForSelector("[data-hh-screen='app'] kvm-screen", WAIT);
            String watched = "/ws/screen-framebuffer/" + token + "/" + winId;
            glass.waitForCondition(() -> sockets.stream().anyMatch(url -> url.contains(watched)),
                new Page.WaitForConditionOptions().setTimeout(15_000));
            assertThat(sockets).as("step 4: its socket names the link and the app")
                .anyMatch(url -> url.contains(watched));
            assertThat(ServerScreenPages.watches(token, winId)).as("step 4: the link watches that app").isTrue();
            assertThat(ServerScreenPages.watches(token, winId + 1)).as("step 4: and no other").isFalse();

            // 5. The app stops: the page says so in the board's words, the server's name in the corner.
            status(winId, InstanceModel.STATUS_STOPPED);
            glass.waitForSelector("[data-hh-screen='words']", WAIT);
            assertThat(glass.locator("[data-hh-screen-words]").textContent()).as("step 5: its words")
                .contains(PREFIX + "screen-win is not running").contains("Its screen shows here as soon as it starts.")
                .contains(name);
            glass.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/screen-app-stopped.png")));

            // 6. A web address that does not answer the server: asked from Lambik, the page says it cannot reach it
            //    and that Lambik asks every minute; nothing restarts.
            String board = "https://status.example.org/board";
            AtomicInteger visits = new AtomicInteger();
            glass.route("https://status.example.org/**", route -> {
                if (route.request().isNavigationRequest()) visits.incrementAndGet();
                route.fulfill(new Route.FulfillOptions().setContentType("text/html")
                    .setBody("<html><body>outside</body></html>"));
            });
            lambik.answers = "000 ";
            lambik.calls.clear();
            CountDownLatch reply = new CountDownLatch(1);
            lambik.duringAddressCheck = () -> ThreadWaits.hold(reply);
            var choosing = CompletableFuture.supplyAsync(() -> admin.call("server_set",
                Map.of("code", code, "screen", board)));
            McpHttpSession.Answer boardChoice;
            try {
                glass.waitForSelector("[data-hh-screen-words]:has-text('Waiting for a check of status.example.org')",
                    WAIT);
                assertThat(visits.get()).as("step 6: no outside page before the answer").isZero();
            } finally {
                reply.countDown();
                boardChoice = choosing.join();
                lambik.duringAddressCheck = null;
            }
            assertThat(boardChoice.error()).as("step 6: chosen: " + boardChoice.text()).isFalse();
            assertThat(shown(lambik)).as("step 6: nothing restarts").isEmpty();
            glass.waitForSelector("[data-hh-screen-words]:has-text('Cannot reach status.example.org')", WAIT);
            assertThat(glass.locator("[data-hh-screen-words]").textContent()).as("step 6: its words")
                .contains(name + " tries again every minute. It has not answered yet.");
            glass.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/screen-unreachable.png")));

            // 7. It answers with a video: the page plays it in a loop, silent. Then with a page: the browser opens it
            //    itself. When it stops answering again, the helper starts the browser on the screen's page anew,
            //    given no address.
            lambik.answers = "200 video/mp4";
            assertThat(ServerScreens.askNow(server(lambikId))).as("step 7: asked").isTrue();
            glass.waitForSelector("[data-hh-screen='video'] pl-video[loop][muted]", WAIT);
            assertThat(visits.get()).as("step 7: neither failure nor video opens an outside page").isZero();
            lambik.answers = "200 text/html";
            ServerScreens.askNow(server(lambikId));
            glass.waitForURL(board, new Page.WaitForURLOptions().setTimeout(15_000));
            assertThat(visits.get()).as("step 7: only the confirmed page opens").isEqualTo(1);

            // 7a. A failed check comes back after another choice has already answered. Even choosing the same
            //     address again after Traffic needs a new answer, and the old failure cannot restart the browser.
            UUID chooser = TenantConduits.operatorUser().get(UserModel.ID);
            for (String next : List.of(board, board + "/other")) {
                Row checking = server(lambikId);
                lambik.answers = "000 ";
                lambik.duringAddressCheck = () -> {
                    ServerScreens.store(checking, Objects.requireNonNull(ServerScreens.choiceOf("traffic")), chooser);
                    glass.navigate(baseUrl() + "/screen/" + token);
                    glass.waitForSelector("[data-hh-screen='traffic']", WAIT);
                    int opened = visits.get();
                    Row selected = ServerScreens.store(checking,
                        Objects.requireNonNull(ServerScreens.choiceOf("address:" + next)), chooser);
                    glass.waitForSelector("[data-hh-screen-words]:has-text('Waiting for a check of status.example.org')",
                        WAIT);
                    assertThat(visits.get()).as("step 7a: no previous check opens %s", next).isEqualTo(opened);
                    lambik.answers = "200 text/html";
                    ServerScreens.askNow(selected);
                    glass.waitForURL(next, new Page.WaitForURLOptions().setTimeout(15_000));
                    lambik.calls.clear();
                };
                ServerScreens.askNow(checking);
                ServerScreens.Asked latest = ServerScreens.askedOf(server(lambikId));
                assertThat(latest.address()).as("step 7a: the selected address").isEqualTo(next);
                assertThat(latest.answer()).as("step 7a: its own answer survives").isEqualTo(ServerScreens.Answer.PAGE);
                assertThat(shown(lambik)).as("step 7a: no stale restart").isEmpty();
            }

            // 7b. Two checks of the very same choice overlap. The newer page wins even when the failure comes last.
            lambik.calls.clear();
            lambik.answers = "000 ";
            whileChecking(lambik, () -> ServerScreens.askNow(server(lambikId)), () -> {
                lambik.answers = "200 text/html";
                assertThat(ServerScreens.askNow(server(lambikId))).as("step 7b: newer check").isTrue();
            });
            assertThat(ServerScreens.askedOf(server(lambikId)).answer()).as("step 7b: newest answer")
                .isEqualTo(ServerScreens.Answer.PAGE);
            assertThat(shown(lambik)).as("step 7b: the older failure cannot restart the browser").isEmpty();

            // 7c. The choice itself waits for a check. A second choice of that same address wins, even with
            //     the clock behind the first save. Neither the helper nor the reply may act on the earlier choice.
            ServerScreens.Chosen again = Objects.requireNonNull(ServerScreens.choiceOf("address:" + board));
            Microcopy[] outcome = new Microcopy[1];
            lambik.answers = "000 ";
            whileChecking(lambik, () -> outcome[0] = ServerScreenActions.choose(server(lambikId), again, operator),
                () -> {
                    Instant first = HostPreflight.factMeasuredAt(server(lambikId), CHOICE_STAMP);
                    Duration offset = Now.offset();
                    try {
                        Now.setOffset(offset.minusMinutes(1));
                        ServerScreens.store(server(lambikId), again, chooser);
                    } finally {
                        Now.setOffset(offset);
                    }
                    assertThat(HostPreflight.factMeasuredAt(server(lambikId), CHOICE_STAMP))
                        .as("step 7c: even without a later tick the choice advances").isAfter(first);
                    lambik.answers = "200 text/html";
                    ServerScreens.askNow(server(lambikId));
                });
            assertThat(MicrocopyText.say(outcome[0])).as("step 7c: no obsolete success")
                .isEqualTo("The screen choice changed while this request was running.");
            assertThat(MicrocopyText.say(outcome[0], LocaleChain.ofTags("nl")))
                .isEqualTo("De schermkeuze is tijdens dit verzoek gewijzigd.");
            assertThat(shown(lambik)).as("step 7c: no obsolete helper call").isEmpty();

            lambik.answers = "000 ";
            lambik.calls.clear();
            lambik.given.clear();
            ServerScreens.askNow(server(lambikId));
            assertThat(shown(lambik)).as("step 7: the browser started on the screen's page")
                .containsExactly("screen-show page");
            assertThat(lambik.given).as("step 7: with the address it keeps").containsExactly("");

            // 8. Who chooses: a customer is refused; a helper 16 is refused in words naming version 17; a server
            //    whose display is not connected says so; a missing program keeps the choice, needed and not shown,
            //    until a read after its install shows it.
            UUID customerId = ApiSupport.user(PREFIX + McpCalls.letters() + "@screen.test", "Screen Customer");
            McpHttpSession customer = McpCalls.presetSession(mcp, endpoint, customerId, "Screen Customer");
            assertThat(customer.call("server_set", Map.of("code", code, "screen", "nothing")).error())
                .as("step 8: only an operator chooses").isTrue();
            HostPreflight.storeCheck(server(lambikId), PrivilegedHelperCheck.NAME,
                PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(16), "level-it"));
            lambik.version = 16;
            McpHttpSession.Answer older = admin.call("server_set", Map.of("code", code, "screen", "nothing"));
            assertThat(older.text()).as("step 8: a helper 16").contains("This needs version 17 of the privileged"
                + " helper of " + name + ".");
            HostPreflight.storeCheck(server(lambikId), PrivilegedHelperCheck.NAME,
                PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(17), "level-it"));
            lambik.version = PrivilegedHelper.VERSION;
            lambik.display = false;
            ServerScreens.observe(server(lambikId));
            assertThat(admin.call("server_set", Map.of("code", code, "screen", "nothing")).text())
                .as("step 8: no display").contains("No display is connected to " + name);
            lambik.display = true;
            ServerScreens.observe(server(lambikId));
            lambik.missing.add("wlr-randr");
            lambik.calls.clear();
            assertThat(admin.call("server_set", Map.of("code", code, "screen", "nothing")).error())
                .as("step 8: kept").isFalse();
            assertThat(shown(lambik)).as("step 8: not shown while wlr-randr is missing").isEmpty();
            assertThat(ProgramUses.SERVER_SCREEN.neededOn(server(lambikId))).as("step 8: needed now")
                .containsExactly(ServerPrograms.CAGE, ServerPrograms.CHVT, ServerPrograms.WLR_RANDR);
            assertThat(screenLinks(lambikId)).as("step 8: nothing showing a page keeps no link").isZero();
            assertThat(httpGet("/screen/" + token, null).statusCode()).as("step 8: its page ended").isEqualTo(404);
            lambik.missing.clear();
            ServerScreens.observe(server(lambikId));
            List<Row> obsolete = List.of(server(lambikId));
            ServerScreens.store(server(lambikId), Objects.requireNonNull(ServerScreens.choiceOf("nothing")), chooser);
            assertThat(ServerScreens.applyWhereNotShown(obsolete)).as("step 8: the old sweep lost its choice").isZero();
            List<Row> outstanding = List.of(server(lambikId));
            assertThat(ServerScreens.applyWhereNotShown()).as("step 8: shown once read again").isPositive();
            assertThat(ServerScreens.applyWhereNotShown(outstanding)).as("step 8: a second sweep sees the new read")
                .isZero();
            assertThat(shown(lambik)).as("step 8: switched off").containsExactly("screen-show nothing");
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 8: the read")
                .contains("Shows: nothing: the screen is switched off");

            // 9. Its console again: the unit stops. The Screen tab (board screen 6) and the card's row, at the board's
            //    width.
            lambik.calls.clear();
            assertThat(admin.call("server_set", Map.of("code", code, "screen", "console")).error())
                .as("step 9: chosen").isFalse();
            assertThat(shown(lambik)).as("step 9: the console").containsExactly("screen-show console");
            page.setViewportSize(1500, 900);
            navigateToApp("/admin/hosts/" + lambikId + "/page/screen");
            waitForHydration();
            assertThat(page.locator("[data-hh-screen-display]").textContent()).as("step 9: its display")
                .contains("Built-in display, 5120 x 2880");
            assertThat(page.locator("[data-hh-screen-choose]").count()).as("step 9: the choice").isEqualTo(1);
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/screen-choice.png"))
                .setFullPage(true));
            navigateToApp("/admin/hosts/" + lambikId + "/page/overview");
            waitForHydration();
            assertThat(page.locator("[data-device-screen]").getAttribute("href")).as("step 9: the row's link")
                .endsWith("/admin/hosts/" + lambikId + "/page/screen");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/screen-devices-row.png"))
                .setFullPage(true));

            // 10. The Screen tab stands in Lambik's strip; a server whose screen was never read has none, and its
            //     route is the ordinary not-found.
            assertThat(page.locator("[data-cms-record-tabs] a[href$='/admin/hosts/" + lambikId + "/page/screen']")
                .count()).as("step 10: in Lambik's strip").isEqualTo(1);
            int unreadId = socketHost(daemon, "screen-unread");
            elsewhere(unreadId);
            servers.add(unreadId);
            assertThat(adminGet("/admin/hosts/" + unreadId + "/page/overview").body()).as("step 10: never read")
                .doesNotContain("/admin/hosts/" + unreadId + "/page/screen");
            assertThat(adminGet("/admin/hosts/" + unreadId + "/page/screen").statusCode()).as("step 10: no route")
                .isEqualTo(404);

            // 11. No display connected: the tab still shows, and says so in place of the choice.
            lambik.display = false;
            ServerScreens.observe(server(lambikId));
            navigateToApp("/admin/hosts/" + lambikId + "/page/screen");
            waitForHydration();
            assertThat(page.locator("[data-hh-screen-waits]").textContent()).as("step 11: no display")
                .contains("No display is connected to " + name + ": its own screen has nothing to show on");
            assertThat(page.locator("[data-hh-screen-choose]").count()).as("step 11: no choice").isZero();

            // 12. The card given whole to the machine, Lambik restarted, its read seeing no display (as on the real
            //     Lambik): the card's row says, in the board's honest state, that the screen is dark between the
            //     machine's runs, and still links to the Screen tab; Lambik's read says who holds the card; the tab
            //     leads with the machine holding the card and offers the choice behind a Save.
            InstanceDevices devices = new InstanceDevices();
            devices.give(winId, DeviceType.GPU, "gpu", "pci:0000:01:00.0");
            lambik.restart();
            observe(lambikId);
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 12: Lambik's read")
                .contains("screen: The graphics card is held by " + PREFIX + "screen-win: the screen is its monitor."
                    + " Chosen for when the card is " + name + "'s again: its console")
                .doesNotContain("No display is connected");
            navigateToApp("/admin/hosts/" + lambikId + "/page/overview");
            waitForHydration();
            assertThat(page.locator(".hh-devices pl-table-row:has-text('Radeon Pro 5700 XT')").first().textContent())
                .as("step 12: the row, held").contains(PREFIX + "screen-win. " + name + "'s screen is dark between"
                    + " its runs: " + name + " has not tried this card");
            assertThat(page.locator("[data-device-screen]").getAttribute("href")).as("step 12: still its link")
                .endsWith("/admin/hosts/" + lambikId + "/page/screen");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/screen-devices-row-held.png"))
                .setFullPage(true));
            navigateToApp("/admin/hosts/" + lambikId + "/page/screen");
            waitForHydration();
            assertThat(page.locator("[data-hh-screen-now]").textContent().strip()).as("step 12: the tab's lead")
                .isEqualTo(PREFIX + "screen-win holds the graphics card: this screen is its monitor now, and dark"
                    + " while it does not run. What is chosen here, its console, shows only once the card is " + name
                    + "'s again.");
            assertThat(page.locator("[data-hh-screen-waits]").count()).as("step 12: the app's, no refusal").isZero();
            String save = "[data-hh-screen-choose] [data-cms-page-action-submit]";
            assertThat(page.locator(save).textContent().strip()).as("step 12: the button saves").isEqualTo("Save");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/screen-choice-held.png"))
                .setFullPage(true));

            // 13. Traffic, a page, saved through the tab while held: kept, said so, no link made and nothing of any
            //     kind asked of Lambik's helper; the minute's task while held asks nothing either.
            lambik.calls.clear();
            page.locator("[data-hh-screen-choose]").getByText("Traffic, live",
                new Locator.GetByTextOptions().setExact(true)).click();
            page.locator(save).click();
            String toast = "pl-toast[data-flash-toast][open]";
            page.waitForSelector(toast, new Page.WaitForSelectorOptions().setTimeout(15_000));
            assertThat(page.locator(toast).textContent()).as("step 13: the toast")
                .contains("Kept: " + name + "'s screen shows Traffic of every site once the graphics card is " + name
                    + "'s again. Nothing changes on the screen now.");
            assertThat(ServerScreens.chosen(server(lambikId)).shows().helper()).as("step 13: stored, a page")
                .isEqualTo(ScreenShows.Helper.PAGE);
            assertThat(ServerScreens.chosenBy(server(lambikId))).as("step 13: with who chose it").isNotNull();
            assertThat(screenLinks(lambikId)).as("step 13: no link made at the save").isZero();
            ShowServerScreens minute = new ShowServerScreens();
            minute.executor(new DefaultTaskContext(minute));
            assertThat(lambik.calls).as("step 13: no helper call of any kind while held").isEmpty();
            assertThat(screenLinks(lambikId)).as("step 13: still none").isZero();

            // 14. The card given back, Lambik restarted on its own driver, its display read again. With no address
            //     Hohenheim is set to be reached at, the minute's task makes no link and the read says why; once one
            //     is set, the task makes a live link and gives the helper its address, and the page opens.
            devices.detach(winId, "gpu");
            lambik.drivers.put("0000:01:00.0", "amdgpu");
            lambik.drivers.put("0000:01:00.1", "snd_hda_intel");
            lambik.restart();
            lambik.display = true;
            observe(lambikId);
            ServerScreens.observe(server(lambikId));
            lambik.calls.clear();
            minute.executor(new DefaultTaskContext(minute));
            assertThat(shown(lambik)).as("step 14: no base, the helper not asked").isEmpty();
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 14: the read says why")
                .contains("screen: Built-in display, 5120 x 2880. Chosen: Traffic of every site; it does not show it: "
                    + name + "'s screen cannot open a page: Hohenheim does not know the address it is reached at.");
            ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, baseUrl());
            ServerScreens.observe(server(lambikId));
            lambik.calls.clear();
            lambik.given.clear();
            minute.executor(new DefaultTaskContext(minute));
            assertThat(shown(lambik)).as("step 14: the page, shown once").containsExactly("screen-show page");
            Matcher released = Pattern.compile("^https?://[^\\s]+/screen/(znsl_[A-Za-z0-9_-]+)\\n$")
                .matcher(lambik.given.getFirst());
            assertThat(released.find()).as("step 14: a fresh address on stdin: " + lambik.given).isTrue();
            assertThat(screenLinks(lambikId)).as("step 14: one link, live").isEqualTo(1);
            assertThat(httpGet("/screen/" + released.group(1), null).statusCode()).as("step 14: its page opens")
                .isEqualTo(200);
            String live = released.group(1);

            // 15. The server itself, chosen in the tab as its second row with Mochi in light: both are stored as one
            //     choice, nothing restarts (one page for another), and the read says it in words.
            status(winId, InstanceModel.STATUS_STOPPED);
            lambik.calls.clear();
            navigateToApp("/admin/hosts/" + lambikId + "/page/screen");
            waitForHydration();
            Locator choice = page.locator("[data-hh-screen-choose]");
            String rows = choice.textContent();
            assertThat(rows.indexOf("Its console")).as("step 15: the console first, the server itself second")
                .isNotNegative().isLessThan(rows.indexOf(name + " itself"));
            choice.getByText(name + " itself", new Locator.GetByTextOptions().setExact(true)).click();
            choice.locator("[data-theme-choice='mochi']").click();
            choice.locator("[data-theme-mode='light']").click();
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/screen-choice-itself.png"))
                .setFullPage(true));
            choice.locator("[data-cms-page-action-submit]").click();
            page.waitForCondition(() -> chosenText(lambikId).equals("itself:mochi light"),
                new Page.WaitForConditionOptions().setTimeout(15_000));
            assertThat(shown(lambik)).as("step 15: nothing restarts").isEmpty();
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 15: the read")
                .contains("Shows: " + name + " itself");

            // 16. Opened signed out at the board's width: the page wears the stored look, whatever the viewer's, and
            //     says the server's name; what cannot be read (no reading of its figures, no local network, no start)
            //     says so and nothing throws; no app's address and no person is on the glass.
            Page itself = signedOut.newPage();
            itself.setViewportSize(1500, 844);
            itself.navigate(baseUrl() + "/screen/" + live);
            itself.waitForSelector("[data-hh-screen='itself'] hh-server-glass [data-hh-glass-name]", WAIT);
            ThemeLook mochi = Objects.requireNonNull(ThemeLook.parse("mochi light"));
            assertThat(itself.locator("[data-hh-screen='itself']").getAttribute("data-theme"))
                .as("step 16: the stored theme").isEqualTo(mochi.dataTheme());
            assertThat(itself.locator("[data-hh-screen='itself']").getAttribute("data-mode"))
                .as("step 16: the stored mode").isEqualTo("light");
            assertThat(itself.locator("[data-hh-glass-name]").textContent().strip()).as("step 16: its name")
                .isEqualTo(name);
            assertThat(itself.locator("[data-hh-glass-address]").textContent().strip()).as("step 16: no address read")
                .isEqualTo("Its address on the local network is not known");
            assertThat(itself.locator("[data-hh-glass-meter='processor']").textContent()).as("step 16: no reading")
                .contains("Processor").contains("not known");
            assertThat(itself.locator("[data-hh-glass-meter='memory']").textContent()).as("step 16: no reading")
                .contains("not known");
            assertThat(itself.locator("[data-hh-glass-lately]").textContent()).as("step 16: lately")
                .contains("When " + name + " started is not known.").contains("Nothing needs attention.");
            assertThat(itself.locator("[data-hh-glass-attention]").count()).as("step 16: nothing to say").isZero();
            assertThat(itself.locator("[data-hh-glass-app='" + winId + "']").textContent()).as("step 16: its app")
                .contains(PREFIX + "screen-win").contains("stopped");
            String said = itself.locator("hh-server-glass").textContent();
            assertThat(said).as("step 16: no address, no person").doesNotContain("http").doesNotContain("Test Admin")
                .doesNotContain(live);
            assertThat(itself.locator("[data-hh-glass-manage]").textContent()).as("step 16: the foot")
                .contains("Open " + URI.create(baseUrl()).getHost() + " to manage this server");

            // 17. Just started: its reading arrives with a start two minutes ago, its app not seen running since and
            //     another that is; the open page redraws in place (never drawn anew) and says it just started.
            itself.evaluate("() => { window.hhKept = 1; }");
            Instant now = Now.instant();
            stamp(winId, InstanceModel.STATUS_RUNNING, now.minus(Duration.ofDays(2)), now.minus(Duration.ofHours(1)));
            int webId = app("screen-web", "hohenheim:container", lambikId, Map.of(), null, null, apps);
            stamp(webId, InstanceModel.STATUS_RUNNING, now.minus(Duration.ofMinutes(1)), now);
            usage(lambikId, now.minus(Duration.ofMinutes(2)), 30L);
            itself.waitForSelector("[data-hh-glass-started]", WAIT);
            assertThat(itself.locator("[data-hh-glass-started]").textContent().strip()).as("step 17: just started")
                .isEqualTo(name + " started 2 minutes ago. 1 of 2 apps is running; the others are starting.");
            assertThat(itself.locator("[data-hh-glass-app='" + winId + "']").textContent()).as("step 17: not seen")
                .contains("starting");
            assertThat(itself.locator("[data-hh-glass-meter='processor']").textContent()).as("step 17: its figure")
                .contains("25%");
            assertThat(itself.locator("[data-hh-glass-meter='processor'] pl-usage-bar").count()).as("step 17: a bar")
                .isEqualTo(1);
            assertThat(itself.locator("[data-hh-glass-meter='system'] pl-usage-bar").count()).as("step 17: its disk")
                .isEqualTo(1);
            assertThat(itself.locator("[data-hh-glass-meters]").textContent()).as("step 17: unnamed disks, no paths")
                .contains("Disk").contains("Disk 2");
            assertThat(itself.content()).as("step 17: no mount point anywhere on the page")
                .doesNotContain("/mnt/backup").doesNotContain("/mnt/scratch");
            assertThat(itself.evaluate("() => window.hhKept === 1")).as("step 17: redrawn in place").isEqualTo(true);

            // 18. An hour on, twelve apps, one stopped by itself, one whose newest backup failed, the system disk
            //     nearly full: one sentence says all three first, the stopped app leads the list with a red mark,
            //     eight are listed and the rest counted honestly.
            usage(lambikId, now.minus(Duration.ofHours(1)), 97L);
            int brokenId = app("screen-broken", "hohenheim:container", lambikId, Map.of(), null, null, apps);
            Row broken = Objects.requireNonNull(Models.get(InstanceModel.class).findById(brokenId));
            broken.set(InstanceModel.STATUS, InstanceModel.STATUS_ERROR);
            broken.set(InstanceModel.STOPPAGE_AT, now.minus(Duration.ofMinutes(5)));
            Models.get(InstanceModel.class).save(broken);
            for (int more = 1; more <= 9; more++) {
                int id = app("screen-more-" + more, "hohenheim:container", lambikId, Map.of(), null, null, apps);
                stamp(id, InstanceModel.STATUS_RUNNING, now.minus(Duration.ofMinutes(30)), now);
            }
            Row failed = Models.get(InstanceBackupModel.class).createEmptyRow();
            failed.set(InstanceBackupModel.INSTANCE_ID, webId);
            failed.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_FAILED);
            failed.set(InstanceBackupModel.CREATED_AT, now.minus(Duration.ofMinutes(20)));
            Models.get(InstanceBackupModel.class).save(failed);
            backups.add(failed.get(InstanceBackupModel.ID));
            Row done = Models.get(InstanceBackupModel.class).createEmptyRow();
            done.set(InstanceBackupModel.INSTANCE_ID, winId);
            done.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
            done.set(InstanceBackupModel.CREATED_AT, now.minus(Duration.ofMinutes(40)));
            Models.get(InstanceBackupModel.class).save(done);
            backups.add(done.get(InstanceBackupModel.ID));
            itself.waitForSelector("[data-hh-glass-attention]", WAIT);
            itself.waitForSelector("[data-hh-glass-more]", WAIT);
            String attention = itself.locator("[data-hh-glass-attention]").textContent().strip();
            assertThat(attention).as("step 18: one sentence, first").startsWith(PREFIX + "screen-broken stopped by"
                + " itself at ").contains("The system disk is nearly full.")
                .endsWith("The newest backup of " + PREFIX + "screen-web failed.");
            assertThat(itself.locator("[data-hh-glass-app]").count()).as("step 18: as many as fit").isEqualTo(8);
            Locator first = itself.locator("[data-hh-glass-app]").first();
            assertThat(first.getAttribute("data-hh-glass-app")).as("step 18: trouble first")
                .isEqualTo(String.valueOf(brokenId));
            assertThat(first.locator("pl-status-dot").getAttribute("status")).as("step 18: its red mark")
                .isEqualTo("destructive");
            assertThat(itself.locator("[data-hh-glass-more]").textContent().strip()).as("step 18: the rest")
                .isEqualTo("and 4 more, all running");
            assertThat(itself.locator("[data-hh-glass-started]").count()).as("step 18: no longer just started")
                .isZero();
            assertThat(itself.locator("[data-hh-glass-lately]").textContent()).as("step 18: said once")
                .contains("Backups: 1 app, the last ").doesNotContain("screen-web")
                .doesNotContain("Nothing needs attention.");
            assertThat(itself.evaluate("() => window.hhKept === 1")).as("step 18: still in place").isEqualTo(true);
            itself.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/screen-itself-mochi.png")));

            // 19. Other looks by tool: the open page is drawn anew in each; Follow device is kept as dark, and a
            //     Follow device stored past the choice is drawn dark; a theme this build does not draw is refused and
            //     keeps the choice.
            Map<String, String> looks = new LinkedHashMap<>();
            looks.put("itself:light dark", "dark");
            looks.put("itself:light light", "light");
            looks.put("itself:y2k device", "y2k-dark");
            for (Map.Entry<String, String> look : looks.entrySet()) {
                assertThat(admin.call("server_set", Map.of("code", code, "screen", look.getKey())).error())
                    .as("step 19: " + look.getKey()).isFalse();
                itself.waitForSelector("[data-hh-screen='itself'][data-theme='" + look.getValue() + "'] "
                    + "[data-hh-glass-name]", WAIT);
                itself.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/screen-itself-"
                    + look.getValue() + ".png")));
            }
            assertThat(chosenText(lambikId)).as("step 19: device kept as dark")
                .isEqualTo("itself:y2k dark");
            String priorName = server(lambikId).get(HostModel.NAME);
            McpHttpSession.Answer badLook = admin.call("server_set", Map.of("code", code,
                "name", PREFIX + "unwritten", "screen", "itself:nonsense dark"));
            assertThat(badLook.error()).as("step 19: refused").isTrue();
            assertThat(badLook.text()).contains("This names no look offered here");
            assertThat((String) server(lambikId).get(HostModel.NAME)).isEqualTo(priorName);
            assertThat(chosenText(lambikId)).as("step 19: kept").isEqualTo("itself:y2k dark");
            Row stored = server(lambikId);
            stored.set(HostModel.SCREEN, "itself:light device");
            Models.get(HostModel.class).save(stored);
            itself.waitForSelector("[data-hh-screen='itself'][data-theme='dark'][data-mode='dark'] "
                + "[data-hh-glass-name]", WAIT);

            // 20. Traffic again: the open page draws Traffic exactly as before, in no look of its own.
            assertThat(admin.call("server_set", Map.of("code", code, "screen", "traffic")).error())
                .as("step 20: chosen").isFalse();
            itself.waitForSelector("[data-hh-screen='traffic'] hh-traffic-activity[tv]", WAIT);
            assertThat(itself.locator("[data-hh-screen='traffic']").getAttribute("data-theme"))
                .as("step 20: no look of its own").isNull();

            // 21. One machine, two records of its own (pair-a and pair-b, both over an ssh lane to one host), as every
            //     install with Docker and Incus on one machine has: they read one display through one helper. As an
            //     install from before machines kept the screen left them: pair-b chose the server itself an hour ago
            //     and its read shows that page; pair-a chose nothing and its own read, as old, says the page. Before,
            //     the minute's task gave pair-a its console over the page, and the screen flapped between the two as
            //     each record's read arrived. Now the most recent choice is the machine's, applied by nobody while it
            //     shows, read once through one record, and said by both.
            Machine pair = Machine.lambik();
            pair.shows = "page";
            int pairA = socketHost(daemon, "pair-a");
            int pairB = socketHost(daemon, "pair-b");
            servers.addAll(List.of(pairA, pairB));
            for (int record : List.of(pairA, pairB)) {
                Models.get(HostModel.class).find().where(HostModel.ID.eq(record))
                    .assign(HostModel.SSH_TARGET, "root@" + PREFIX + "pair.test").bypassBehaviours().updateAll();
            }
            Map<Integer, Machine> machines = new ConcurrentHashMap<>(Map.of(lambikId, lambik, pairA, pair, pairB,
                pair));
            List<Integer> opened = new CopyOnWriteArrayList<>();
            HostShell.SHELLS.install(server -> {
                Machine answering = server == null ? null : machines.get((Integer) server.get(HostModel.ID));
                if (answering == null) {
                    return real.of(server);
                }
                opened.add(server.get(HostModel.ID));
                return answering;
            });
            // The machine is named as its first record, the one it was enrolled with (ServerMachines#nameOf).
            String pairName = PREFIX + "pair-a";
            String codeA = McpCalls.code(HostModel.MODEL_ID, pairA, operator);
            String codeB = McpCalls.code(HostModel.MODEL_ID, pairB, operator);
            Instant hourAgo = Now.instant().minus(Duration.ofHours(1));
            chooseAsBefore(pairB, "itself:light dark", hourAgo);
            readAsBefore(pairB, "page", hourAgo);
            readAsBefore(pairA, "page", hourAgo.plusSeconds(60));
            pair.calls.clear();
            ServerScreens.applyWhereNotShown();
            assertThat(shown(pair)).as("step 21: no record's console is applied over the page").isEmpty();
            heartbeat(pairA, pairB);
            assertThat(pair.calls).as("step 21: read once, through one record").containsExactly("screen-read");
            ServerScreens.applyWhereNotShown();
            assertThat(shown(pair)).as("step 21: still nothing applied").isEmpty();
            for (String record : List.of(codeA, codeB)) {
                assertThat(admin.call("read", Map.of("codes", List.of(record))).text()).as("step 21: " + record)
                    .contains("screen: Built-in display, 5120 x 2880. Shows: " + pairName + " itself");
            }

            // 22. Two records with two choices other than the console: the most recently chosen is the machine's,
            //     whichever record is asked (said once in the log); the console chosen through pair-a clears both and
            //     is applied once.
            chooseAsBefore(pairA, "nothing", hourAgo.minus(Duration.ofHours(1)));
            assertThat(List.of(chosenText(pairA), chosenText(pairB))).as("step 22: the most recent, from either")
                .containsExactly("itself:light dark", "itself:light dark");
            pair.calls.clear();
            assertThat(admin.call("server_set", Map.of("code", codeA, "screen", "console")).error())
                .as("step 22: chosen").isFalse();
            assertThat(shown(pair)).as("step 22: the console, once").containsExactly("screen-show console");
            assertThat(Objects.toString(server(pairA).get(HostModel.SCREEN), "-")
                + Objects.toString(server(pairB).get(HostModel.SCREEN), "-")).as("step 22: no record holds one")
                .isEqualTo("--");

            // 23. The server itself, chosen through pair-b: shown once; the glass names the MACHINE, lists the apps of
            //     both records (the machine's only apps, so the glass's cut of eight hides none), and pair-b's read,
            //     its card's holder and its choice's row say the same name.
            int pairWebId = app("pair-web", "hohenheim:container", pairA, Map.of(), null, null, apps);
            status(pairWebId, InstanceModel.STATUS_RUNNING);
            int guestId = app("pair-guest", "hohenheim:system_container", pairB, Map.of("image",
                "images:debian/12"), null, null, apps);
            status(guestId, InstanceModel.STATUS_STOPPED);
            pair.calls.clear();
            pair.given.clear();
            assertThat(admin.call("server_set", Map.of("code", codeB, "screen", "itself:light dark")).error())
                .as("step 23: chosen").isFalse();
            assertThat(shown(pair)).as("step 23: shown once").containsExactly("screen-show page");
            Matcher pairLink = Pattern.compile("^https?://[^\\s]+/screen/(znsl_[A-Za-z0-9_-]+)\\n$")
                .matcher(pair.given.getLast());
            assertThat(pairLink.find()).as("step 23: the page's address on stdin: " + pair.given).isTrue();
            Page machine = signedOut.newPage();
            machine.setViewportSize(1500, 844);
            machine.navigate(baseUrl() + "/screen/" + pairLink.group(1));
            machine.waitForSelector("[data-hh-screen='itself'] hh-server-glass [data-hh-glass-name]", WAIT);
            assertThat(machine.locator("[data-hh-glass-name]").textContent().strip()).as("step 23: the machine's name")
                .isEqualTo(pairName);
            assertThat(machine.locator("[data-hh-glass-app]").count()).as("step 23: both records' apps, no other")
                .isEqualTo(2);
            assertThat(machine.locator("[data-hh-glass-app='" + pairWebId + "']").count())
                .as("step 23: pair-a's app").isEqualTo(1);
            assertThat(machine.locator("[data-hh-glass-app='" + guestId + "']").count()).as("step 23: pair-b's app")
                .isEqualTo(1);
            observe(pairA);
            observe(pairB);
            assertThat(admin.call("read", Map.of("codes", List.of(codeB))).text()).as("step 23: pair-b's read")
                .contains("Shows: " + pairName + " itself").contains("Held by: " + pairName + "'s own screen");
            navigateToApp("/admin/hosts/" + pairB + "/page/screen");
            waitForHydration();
            assertThat(page.locator("[data-hh-screen-choose]").textContent()).as("step 23: the choice's row")
                .contains(pairName + " itself");

            // 24. Its address on the local network: pair-b declares the machine's lan_parent; while the glass is chosen
            //     the minute's keep of the local networks reads it (no read by the page, no poll of its own), and the
            //     glass says it; before, no network of the machine's records was ever read, whatever other servers
            //     keep. The glass, dark and light, at the board's width.
            assertThat(machine.locator("[data-hh-glass-address]").textContent().strip()).as("step 24: never read")
                .isEqualTo("Its address on the local network is not known");
            Row lan = server(pairB);
            lan.set(HostModel.LAN_PARENT, "enp6s0");
            Models.get(HostModel.class).save(lan);
            lanParents.add(pairB);
            pair.kernel = PAIR_KERNEL;
            LocalNetworks.keep();
            machine.reload();
            machine.waitForSelector("[data-hh-screen='itself'] hh-server-glass [data-hh-glass-name]", WAIT);
            assertThat(machine.locator("[data-hh-glass-address]").textContent().strip()).as("step 24: its address")
                .isEqualTo("10.47.1.99 on the local network");
            machine.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/sg1-glass-dark.png")));
            assertThat(admin.call("server_set", Map.of("code", codeB, "screen", "itself:light light")).error())
                .as("step 24: light").isFalse();
            machine.waitForSelector("[data-hh-screen='itself'][data-mode='light'] [data-hh-glass-name]", WAIT);
            machine.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/sg1-glass-light.png")));

            // 25. Started with its graphics driver switched off (nomodeset, as Lambik booted until 2026-12-09), so no
            //     display is listed: a helper older than 31 says nothing more and its read keeps today's sentence; a
            //     helper of 31 says why, and the choice, the tab and the read say that, naming the machine. A graphics
            //     card no driver drives is said in its own words. Each record's heartbeat observes, as on a live
            //     server: whichever record the screen is read through reads it.
            pair.nomodeset = true;
            pair.graphicsSaid = false;
            heartbeat(pairA, pairB);
            assertThat(admin.call("server_set", Map.of("code", codeB, "screen", "nothing")).text())
                .as("step 25: an older helper").contains("No display is connected to " + pairName);
            pair.graphicsSaid = true;
            heartbeat(pairA, pairB);
            assertThat(admin.call("server_set", Map.of("code", codeB, "screen", "nothing")).text())
                .as("step 25: the choice").contains(pairName + " was started with its graphics driver switched off,"
                    + " so nothing but its console can be drawn on its own screen: that is a boot setting of the"
                    + " machine (nomodeset), which Hohenheim does not change");
            navigateToApp("/admin/hosts/" + pairB + "/page/screen");
            waitForHydration();
            assertThat(page.locator("[data-hh-screen-waits]").textContent()).as("step 25: the tab")
                .contains(pairName + " was started with its graphics driver switched off");
            pair.nomodeset = false;
            pair.display = false;
            pair.undriven.add("0000:01:00.0");
            heartbeat(pairA, pairB);
            assertThat(admin.call("read", Map.of("codes", List.of(codeB))).text()).as("step 25: no driver")
                .contains("screen: No driver of " + pairName + " drives its graphics card");
            pair.display = true;
            pair.undriven.clear();
            heartbeat(pairA, pairB);

            // 26. An Incus daemon over https with no ssh lane, on a machine of its own: no shell of Hohenheim runs
            //     there, so it has no screen here. Before, its shell was this controller's, and its Screen tab read
            //     and drove THIS machine's screen in its name. Now: no tab, no read line, no screen link on its card's
            //     row (the card is still the one its console draws on), a read and a choice kept from before neither
            //     shown nor applied (the choice stays stored, ignored), nothing of its shell opened, and a choice
            //     through the tool refused in words, even its console.
            int farId = socketHost(daemon, "far");
            servers.add(farId);
            Models.get(HostModel.class).find().where(HostModel.ID.eq(farId))
                .assign(HostModel.INCUS_URL, "https://" + PREFIX + "far.test:8443").bypassBehaviours().updateAll();
            Machine far = Machine.lambik();
            machines.put(farId, far);
            Row farRow = server(farId);
            farRow.set(HostModel.CAPABILITIES, server(pairA).get(HostModel.CAPABILITIES));
            Models.get(HostModel.class).save(farRow);
            chooseAsBefore(farId, "itself:light dark", Now.instant());
            String farCode = McpCalls.code(HostModel.MODEL_ID, farId, operator);
            opened.clear();
            ServerScreens.observe(server(farId));
            ServerScreens.applyWhereNotShown();
            ServerScreens.askAddresses();
            // Its shell is opened by none of the screen's work (its page and read open it for their own reads).
            assertThat(opened).as("step 26: its shell never opened for its screen").doesNotContain(farId);
            assertThat(adminGet("/admin/hosts/" + farId + "/page/screen").statusCode()).as("step 26: no tab")
                .isEqualTo(404);
            assertThat(admin.call("read", Map.of("codes", List.of(farCode))).text()).as("step 26: its read")
                .doesNotContain("Shows:").doesNotContain("Built-in display")
                .contains("Held by: " + PREFIX + "far's own screen");
            DeviceView farCard = Objects.requireNonNull(HostDevices.view(server(farId), ENGLISH,
                    operator.messageResolver())).devices().stream()
                .filter(device -> device.model().contains("Radeon")).findFirst().orElseThrow();
            assertThat(farCard.screen()).as("step 26: its card's row links no screen").isNull();
            assertThat(farCard.holder()).as("step 26: and says what its console draws on, nothing it shows")
                .isEqualTo(PREFIX + "far's own screen");
            McpHttpSession.Answer farSet = admin.call("server_set", Map.of("code", farCode, "screen", "console"));
            assertThat(farSet.error()).as("step 26: refused").isTrue();
            assertThat(farSet.text()).as("step 26: in words").contains("No shell of Hohenheim reaches " + PREFIX
                + "far itself, only its Incus daemon, so its own screen cannot be chosen");
            assertThat(chosenText(farId) + " / " + server(farId).get(HostModel.SCREEN)).as("step 26: kept, ignored")
                .isEqualTo("console / itself:light dark");
            assertThat(far.calls).as("step 26: its shell asked nothing").isEmpty();

            // 27. Quarantine is a record's: with pair-a quarantined the machine's screen is read and applied through
            //     pair-b, the choice staying on pair-a where it is kept; with both quarantined nothing is read or
            //     applied.
            quarantine(pairA, true);
            pair.calls.clear();
            opened.clear();
            heartbeat(pairA, pairB);
            assertThat(pair.calls).as("step 27: read once").containsExactly("screen-read");
            assertThat(Set.copyOf(opened)).as("step 27: through pair-b").contains(pairB).doesNotContain(pairA);
            pair.shows = "console";
            heartbeat(pairA, pairB);
            pair.calls.clear();
            opened.clear();
            assertThat(ServerScreens.applyWhereNotShown()).as("step 27: applied").isPositive();
            assertThat(shown(pair)).as("step 27: the page again, once").containsExactly("screen-show page");
            assertThat(Set.copyOf(opened)).as("step 27: through pair-b").contains(pairB).doesNotContain(pairA);
            assertThat(Objects.toString(server(pairA).get(HostModel.SCREEN), "-") + " / "
                + Objects.toString(server(pairB).get(HostModel.SCREEN), "-")).as("step 27: kept where it was")
                .isEqualTo("itself:light light / -");
            quarantine(pairB, true);
            pair.shows = "console";
            pair.calls.clear();
            opened.clear();
            heartbeat(pairA, pairB);
            ServerScreens.applyWhereNotShown();
            ServerScreens.askAddresses();
            assertThat(pair.calls).as("step 27: every record quarantined, nothing asked").isEmpty();
            assertThat(opened).as("step 27: no shell opened").doesNotContain(pairA, pairB);
            quarantine(pairA, false);
            quarantine(pairB, false);
            pair.shows = "page";
            heartbeat(pairA, pairB);

            // 28. "An app has the screen's card" is the machine's: an app of pair-a has it whole, and only pair-b's
            //     reading (read after the restart) says so. Pair-b's read and its card's row name pair-a's app; a
            //     choice through pair-a is kept and asks the helper nothing, nor does the minute's task.
            observe(pairA);
            observe(pairB);
            int vmId = app("pair-vm", "hohenheim:vm", pairA, Map.of(ImageOrigin.SETTING,
                ImageOrigin.INSTALL_MEDIA.key()), daemon, "virtual-machine", apps);
            devices.give(vmId, DeviceType.GPU, "gpu", "pci:0000:01:00.0");
            pair.restart();
            observe(pairB);
            assertThat(admin.call("read", Map.of("codes", List.of(codeB))).text()).as("step 28: pair-b's read")
                .contains("screen: The graphics card is held by " + PREFIX + "pair-vm: the screen is its monitor."
                    + " Chosen for when the card is " + pairName + "'s again: " + pairName + " itself");
            assertThat(adminGet("/admin/hosts/" + pairB + "/page/overview").body()).as("step 28: its card's row")
                .contains(PREFIX + "pair-vm").contains(pairName + "'s screen is dark between its runs");
            pair.calls.clear();
            assertThat(admin.call("server_set", Map.of("code", codeA, "screen", "nothing")).error())
                .as("step 28: chosen").isFalse();
            assertThat(chosenText(pairB)).as("step 28: kept for the machine").isEqualTo("nothing");
            assertThat(pair.calls).as("step 28: the helper not asked").isEmpty();
            assertDeferred(pairA, operator, "An app is using the graphics card.",
                "Een app gebruikt de grafische kaart.");
            minute.executor(new DefaultTaskContext(minute));
            assertThat(pair.calls).as("step 28: no helper call of any kind while held").isEmpty();
        } finally {
            if (signedOut != null) {
                signedOut.close();
            }
            for (int backup : backups) {
                HardDeletes.byId(Models.get(InstanceBackupModel.class), backup);
            }
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, mainUrlBefore);
            for (int app : apps) {
                rows(app).forEach(row -> HardDeletes.row(Models.get(InstanceDeviceModel.class), row));
                HardDeletes.byId(Models.get(InstanceModel.class), app);
            }
            for (int server : lanParents) {
                Row lan = server(server);
                lan.set(HostModel.LAN_PARENT, null);
                Models.get(HostModel.class).save(lan);
                Models.get(LocalNetworkModel.class).findAll(LocalNetworkModel.SERVER_ID, server)
                    .forEach(network -> HardDeletes.row(Models.get(LocalNetworkModel.class), network));
            }
            for (int server : servers) {
                ServerScreenLinks.end(server(server), operator);
                HardDeletes.byId(Models.get(HostModel.class), server);
            }
        }
    }

    /**
     * A machine's screen as a programme (board FO166): rows added by tool take turns on the open page without a helper
     * call, a row with hours waits for them, the brightness is written once when set, again only after a restart of
     * the machine, and refused in words where the display cannot be dimmed; the read numbers the rows and hours, a
     * removal by place, and the Screen tab draws the list, the day strips and the dialog at the board's width.
     */
    @Test
    void aScreensProgrammeTakesTurnsAndKeepsItsBrightness() throws Exception {
        AccessContext operator = TenantConduits.operator();
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        List<Integer> servers = new ArrayList<>();
        try (FakeIncusSocket daemon = FakeIncusSocket.start()) {
            daemon.daemon.resources = lambikResources();
            int lambikId = socketHost(daemon, "programme");
            elsewhere(lambikId);
            servers.add(lambikId);
            Machine lambik = Machine.lambik();
            lambik.light = "gmux_backlight";
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), lambikId)
                ? lambik : real.of(server));
            String code = McpCalls.code(HostModel.MODEL_ID, lambikId, operator);
            // The office clock stands on Wednesday 2026-12-09 14:20 for the whole journey: every time below is derived
            // from it, none from the wall's.
            LocalDateTime standsAt = LocalDateTime.of(2026, 12, 9, 14, 20, 5);
            standAt(standsAt.atZone(OfficeZone.office()).toInstant());
            observe(lambikId);
            ServerScreens.observe(server(lambikId));
            ShowServerScreens minute = new ShowServerScreens();

            // 1. A deploy changes nothing, read by a helper of 31 (no backlight, boot or unit-files lines): a screen
            //    nobody gave a list reads as it did, a stored choice of nothing and one of a page keep their bytes, no
            //    programme is written beside them, and the minute's task calls no helper arm and touches no backlight.
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 1: the read")
                .contains("screen: Built-in display, 5120 x 2880. Shows: its console").doesNotContain("Rows:");
            for (String stored : List.of("nothing", "itself:light dark")) {
                Row before = server(lambikId);
                before.set(HostModel.SCREEN, stored);
                Models.get(HostModel.class).save(before);
                lambik.shows = "nothing".equals(stored) ? "nothing" : "page";
                ServerScreens.observe(server(lambikId));
                Object capabilities = server(lambikId).get(HostModel.CAPABILITIES);
                lambik.calls.clear();
                minute.executor(new DefaultTaskContext(minute));
                assertThat(lambik.calls).as("step 1: no helper arm called for " + stored).isEmpty();
                assertThat((String) server(lambikId).get(HostModel.SCREEN)).as("step 1: its bytes").isEqualTo(stored);
                assertThat(server(lambikId).get(HostModel.CAPABILITIES)).as("step 1: nothing written beside it")
                    .isEqualTo(capabilities);
            }
            Row reset = server(lambikId);
            reset.set(HostModel.SCREEN, null);
            Models.get(HostModel.class).save(reset);
            lambik.shows = "console";
            lambik.lightSaid = true;
            ServerScreens.observe(server(lambikId));

            // 2. Lambik itself, then Traffic, added by tool: the first shows a page, the second takes turns with it on
            //    the open page, which the helper is not asked for.
            McpHttpSession.Answer itself = admin.call("server_screen_set", Map.of("code", code, "shows", "itself"));
            assertThat(itself.error()).as("step 2: added: " + itself.text()).isFalse();
            assertThat(shown(lambik)).as("step 2: a page, once").containsExactly("screen-show page");
            ServerScreens.observe(server(lambikId));
            lambik.calls.clear();
            McpHttpSession.Answer traffic = admin.call("server_screen_set", Map.of("code", code, "shows", "traffic",
                "minutes", 5));
            assertThat(traffic.error()).as("step 2: added: " + traffic.text()).isFalse();
            assertThat(shown(lambik)).as("step 2: no helper call, the page takes turns").isEmpty();
            ScreenProgramme two = ServerScreens.programmeOf(server(lambikId));
            assertThat(two.rows()).as("step 2: two rows, always").extracting(ScreenProgramme.Row::shows)
                .hasSize(2).last().isEqualTo("traffic");
            assertThat(two.turns()).as("step 2: they take turns").isTrue();

            // 3. Nothing at hours that do not hold now: stored, read back numbered, the helper not asked.
            LocalTime later = standsAt.toLocalTime().plusHours(2).withSecond(0);
            McpHttpSession.Answer night = admin.call("server_screen_set", Map.of("code", code, "shows", "nothing",
                "when", "hours", "days", List.of("1", "2", "3", "4", "5", "6", "7"), "from", later.toString(),
                "until", later.plusHours(1).toString()));
            assertThat(night.error()).as("step 3: added: " + night.text()).isFalse();
            assertThat(shown(lambik)).as("step 3: no helper call").isEmpty();
            String read = admin.call("read", Map.of("codes", List.of(code))).text();
            assertThat(read).as("step 3: the read numbers the rows").contains("Rows: 1. ")
                .contains("2. Traffic of every site, Always, ").contains("3. nothing: the screen is switched off,"
                    + " Every day, ");

            // 3b. A second operator adjusts the light, not the content or whose account opens its page.
            UUID chooser = TenantConduits.operatorUser().get(UserModel.ID);
            assertThat(ServerScreens.chosenBy(server(lambikId))).isEqualTo(chooser);
            UUID colleague = ApiSupport.user(PREFIX + McpCalls.letters() + "@brightness.test", "Office Admin");
            TenantConduits.grantOperator(colleague);
            AccessContext other = AccessContext.of(TenantConduits.stubFor(
                new UserPrincipal(colleague, "Office Admin")));
            lambik.lightSaid = false;
            ServerScreens.observe(server(lambikId));
            lambik.calls.clear();
            assertDeferred(lambikId, other, "No backlight reading is available.",
                "Er is geen meting van de schermverlichting beschikbaar.");
            assertThat(lambik.calls).isEmpty();
            assertThat(ServerScreens.chosenBy(server(lambikId))).isEqualTo(chooser);
            lambik.lightSaid = true;
            ServerScreens.observe(server(lambikId));
            lambik.light = null;
            lambik.calls.clear();
            assertDeferred(lambikId, other, "The privileged helper refused the brightness change.",
                "De beheerhulp heeft de wijziging van de helderheid geweigerd.");
            assertThat(lambik.calls).containsExactly("screen-bright 62");
            assertThat(ServerScreens.chosenBy(server(lambikId))).isEqualTo(chooser);
            lambik.light = "gmux_backlight";
            McpHttpSession colleagueTools = McpCalls.presetSession(mcp, endpoint, colleague, "Office Admin");
            assertThat(colleagueTools.call("server_brightness_set", Map.of("code", code, "part", "usual",
                "action", "change", "percent", 67)).text()).contains("is at 67% now");
            assertThat(ServerScreens.chosenBy(server(lambikId))).isEqualTo(chooser);

            // 4. The usual brightness: written once, its power on first (the helper's own business), and read back.
            lambik.calls.clear();
            McpHttpSession.Answer usual = admin.call("server_brightness_set", Map.of("code", code, "part", "usual",
                "action", "change", "percent", 70));
            assertThat(usual.text()).as("step 4: set").contains("is at 70% now");
            assertThat(lambik.calls).as("step 4: one write").containsExactly("screen-bright 70");
            ServerScreens.observe(server(lambikId));
            lambik.calls.clear();
            minute.executor(new DefaultTaskContext(minute));
            assertThat(lambik.calls).as("step 4: the minute writes nothing again").doesNotContain("screen-bright 70");

            // 5. Hours with another brightness that do not hold now: stored, nothing written; a restart of the
            //    machine (another boot) has the minute write the usual brightness again, once.
            McpHttpSession.Answer hours = admin.call("server_brightness_set", Map.of("code", code, "part", "hours",
                "action", "add", "percent", 40, "days", List.of("1", "2", "3", "4", "5", "6", "7"), "from",
                later.toString(), "until", later.plusHours(1).toString()));
            assertThat(hours.error()).as("step 5: added: " + hours.text()).isFalse();
            assertThat(lambik.calls).as("step 5: nothing written for hours to come").doesNotContain("screen-bright 40");
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 5: read")
                .contains("Brightness: 70%; at other hours: 1. 40%, Every day, ");
            lambik.boot = "boot-2";
            ServerScreens.observe(server(lambikId));
            lambik.calls.clear();
            minute.executor(new DefaultTaskContext(minute));
            assertThat(lambik.calls).as("step 5: written again after the restart").containsOnlyOnce("screen-bright 70");

            // 5b. "Nothing" at its edge touches no backlight: half a minute before the edge the page's answer names it
            //     (the unit asks again then and switches the outputs off itself), and at the edge the minute's task
            //     writes only the brightness of the hours beginning there, as its first helper call, never the
            //     backlight off; the page then answers dark.
            Instant edge = LocalDateTime.of(standsAt.toLocalDate(), later).atZone(OfficeZone.office()).toInstant();
            Duration standing = Now.offset();
            standAt(edge.minusSeconds(30));
            assertThat(ServerScreens.showingOf(server(lambikId)).turn().until()).as("step 5b: the answer names the edge")
                .isEqualTo(edge);
            standAt(edge.plusSeconds(1));
            lambik.calls.clear();
            minute.executor(new DefaultTaskContext(minute));
            assertThat(lambik.calls).as("step 5b: the hours' brightness first").filteredOn(call -> !call.equals(
                "screen-read")).first().isEqualTo("screen-bright 40");
            assertThat(lambik.calls).as("step 5b: and no other backlight write")
                .filteredOn(call -> call.startsWith("screen-bright")).containsExactly("screen-bright 40");
            assertThat(ServerScreens.showingOf(server(lambikId)).chosen().shows().helper()).as("step 5b: dark")
                .isEqualTo(ScreenShows.Helper.NOTHING);
            Now.setOffset(standing);

            // 6. The Screen tab at the board's width: the list with what is on the screen now, the day strips, the
            //    brightness with its hours, and the dialog of "Add something to show".
            page.setViewportSize(1500, 1100);
            navigateToApp("/admin/hosts/" + lambikId + "/page/screen");
            waitForHydration();
            assertThat(page.locator("[data-hh-screen-list] [data-hh-screen-row]").count()).as("step 6: three rows")
                .isEqualTo(3);
            assertThat(page.locator("[data-hh-screen-on]").count()).as("step 6: one on the screen now").isEqualTo(1);
            assertThat(page.locator("[data-hh-screen-now]").textContent()).as("step 6: now, then").contains("then");
            assertThat(page.locator("[data-hh-screen-today] pl-schedule").count()).as("step 6: the strips").isEqualTo(1);
            assertThat(page.locator("[data-hh-screen-lit] [data-hh-screen-lit-line]").count()).as("step 6: hours")
                .isEqualTo(1);
            assertThat(page.locator("[data-hh-screen-choose]").count()).as("step 6: the list governs").isZero();
            assertThat(page.locator("[data-hh-screen-today] .pl-schedule-period").count()).as("step 6: 24 hours")
                .isEqualTo(24);
            assertThat(todayFits()).as("step 6: all 24 hours inside the card at 1500 wide").isTrue();
            assertThat(page.locator("[data-hh-screen-usual] pl-slider").count()).as("step 6: the slider").isEqualTo(1);
            assertThat(page.locator("[data-hh-screen-usual] [data-cms-page-action-submit]").count())
                .as("step 6: no Set it").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/sp1-screen.png")).setFullPage(true));
            page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.DARK));
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/sp1-screen-dark.png"))
                .setFullPage(true));
            page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.LIGHT));
            page.setViewportSize(1000, 1100);
            assertThat(todayFits()).as("step 6: and at 1000 wide").isTrue();
            page.setViewportSize(1500, 1100);

            // 6b. The slider follows the drag: the first write leaves while it is dragged and is held there; the drag
            //     goes on with no second write on its way; once the first answers, the value let go at is written
            //     last, and that is all.
            Locator range = page.locator("[data-hh-screen-usual] pl-slider input[type='range']");
            BoundingBox track = Objects.requireNonNull(range.boundingBox());
            double y = track.y + track.height / 2;
            lambik.calls.clear();
            lambik.brightGate = new CountDownLatch(1);
            lambik.brightEntered = new CountDownLatch(1);
            lambik.brightWritten = new CountDownLatch(2);
            page.mouse().move(track.x + track.width * 0.70, y);
            page.mouse().down();
            page.mouse().move(track.x + track.width * 0.66, y);
            ThreadWaits.await(lambik.brightEntered, Duration.ofSeconds(10), "step 6b: a write while dragged");
            for (double at = 0.62; at > 0.29; at -= 0.04) {
                page.mouse().move(track.x + track.width * at, y);
            }
            page.mouse().up();
            String let = range.inputValue();
            assertThat(lambik.calls.stream().filter(call -> call.startsWith("screen-bright")).count())
                .as("step 6b: one write on its way while dragged").isEqualTo(1);
            lambik.brightGate.countDown();
            ThreadWaits.await(lambik.brightWritten, Duration.ofSeconds(10), "step 6b: the value let go at written");
            List<String> written = lambik.calls.stream().filter(call -> call.startsWith("screen-bright")).toList();
            assertThat(written).as("step 6b: the first write, then the value let go at").hasSize(2).last()
                .isEqualTo("screen-bright " + let);
            assertThat(lambik.brightMostInFlight.get()).as("step 6b: never two writes at once").isEqualTo(1);
            lambik.brightGate = null;

            // 6c. Losing dimming support refuses the drag in words at the slider, which returns to what is stored (a
            //     refusal reopens the form, zenit-cms since 2026-12-13; only an unknown outcome ends it until a fresh
            //     read): nothing is written and the stored brightness stays. A fresh read offers it where it can dim.
            lambik.calls.clear();
            lambik.light = null;
            ServerScreens.observe(server(lambikId));
            Integer stored = ServerScreens.programmeOf(server(lambikId)).brightness();
            page.mouse().move(track.x + track.width * 0.5, y);
            page.mouse().down();
            page.mouse().move(track.x + track.width * 0.6, y);
            page.mouse().up();
            BoundedAssertions.assertThat(page.locator("[data-hh-screen-usual]"))
                .containsText("cannot be dimmed from Linux");
            BoundedAssertions.assertThat(range).hasValue(String.valueOf(stored));
            assertThat(lambik.calls).noneMatch(call -> call.startsWith("screen-bright"));
            assertThat(ServerScreens.programmeOf(server(lambikId)).brightness()).isEqualTo(stored);
            lambik.light = "gmux_backlight";
            ServerScreens.observe(server(lambikId));
            page.reload();
            waitForHydration();
            BoundedAssertions.assertThat(range).hasValue(String.valueOf(stored));

            // 6d. Only the fixture knows the write never arrived. The page must ask for a fresh read, never retry.
            String lane = "**/invoke/*set_server_screen_brightness*/apply**";
            AtomicInteger dropped = new AtomicInteger();
            page.route(lane, route -> {
                dropped.incrementAndGet();
                route.abort();
            });
            BoundingBox moved = Objects.requireNonNull(range.boundingBox());
            double movedY = moved.y + moved.height / 2;
            page.mouse().move(moved.x + moved.width * 0.5, movedY);
            page.mouse().down();
            page.mouse().move(moved.x + moved.width * 0.4, movedY);
            page.mouse().up();
            BoundedAssertions.assertThat(page.locator("[data-hh-screen-usual] [data-cms-write-unconfirmed]"))
                .containsText("The server did not answer, so we do not know whether this was saved. Reload the page"
                    + " and check before you do it again.");
            BoundedAssertions.assertThat(range).hasCount(0);
            assertThat(dropped.get()).as("step 6d: one write, no retry").isEqualTo(1);
            assertThat(lambik.calls).as("step 6d: opening the page writes nothing, the value refused in 6c included")
                .noneMatch(call -> call.startsWith("screen-bright"));
            page.unroute(lane);
            page.reload();
            waitForHydration();
            BoundedAssertions.assertThat(range).hasValue(String.valueOf(stored));
            page.locator("[data-hh-screen-add] pl-button[data-action-id*='add_server_screen_row']").click();
            page.waitForSelector(DIALOG + " [data-cms-confirm-ok]", new Page.WaitForSelectorOptions()
                .setTimeout(10_000));
            // The minutes' word beside the number is the catalog's, drawn once the browser has it.
            BoundedAssertions.assertThat(page.locator(DIALOG)).containsText("minutes");
            assertThat(page.locator(DIALOG).textContent()).as("step 6: the dialog that exists, plus when and how long")
                .contains("Traffic, live").contains("Always").contains("Stays for").contains("minutes")
                .contains("Only counts while something else is shown").doesNotContain("screen_stays_for");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/sp1-add.png")).setFullPage(true));
            page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.DARK));
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/sp1-add-dark.png")).setFullPage(true));
            page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.LIGHT));

            // 7. A row removed by its place: two rows are left, the helper not asked.
            lambik.calls.clear();
            assertThat(admin.call("server_screen_set", Map.of("code", code, "action", "remove", "row", 3)).error())
                .as("step 7: removed").isFalse();
            assertThat(ServerScreens.programmeOf(server(lambikId)).rows()).as("step 7: two left").hasSize(2);
            assertThat(shown(lambik)).as("step 7: no helper call").isEmpty();

            // 8. A display that cannot be dimmed: the brightness is refused in words, and the tab says so in one line.
            lambik.light = null;
            ServerScreens.observe(server(lambikId));
            McpHttpSession.Answer dark = admin.call("server_brightness_set", Map.of("code", code, "part", "usual",
                "action", "change", "percent", 50));
            assertThat(dark.error()).as("step 8: refused").isTrue();
            assertThat(dark.text()).as("step 8: in words").contains("cannot be dimmed from Linux");

            // 9. The usual brightness is not cleared while hours stand against it, in words; a percent is required to
            //    set it; and a caller still naming a Traffic site by its old entry is refused, never read as every site.
            McpHttpSession.Answer clear = admin.call("server_brightness_set", Map.of("code", code, "part", "usual",
                "action", "clear"));
            assertThat(clear.error()).as("step 9: clearing refused").isTrue();
            assertThat(clear.text()).as("step 9: in words").contains("Remove them first");
            assertThat(admin.call("server_brightness_set", Map.of("code", code, "part", "usual", "action", "change"))
                .error()).as("step 9: no percent, no change").isTrue();
            McpHttpSession.Answer invalid = admin.call("server_brightness_set", Map.of("code", code,
                "part", "usual", "action", "change", "percent", 101));
            assertThat(invalid.error()).isTrue();
            assertThat(invalid.text()).isEqualTo("Refused (invalid): percent: This value is outside the allowed range"
                + " (101; between 1 and 100)");
            assertThat(ServerScreens.programmeOf(server(lambikId)).brightness()).isEqualTo(stored);
            McpHttpSession.Answer site = admin.call("server_screen_set", Map.of("code", code, "shows", "traffic",
                "site", "1"));
            assertThat(site.error()).as("step 9: the old entry is refused: " + site.text()).isTrue();
            assertThat(site.text()).as("step 9: naming it").contains("site");

            // 10. Only removal is offered after support disappears. Remove the hours by tool, then clear by panel.
            String screen = "/admin/hosts/" + lambikId + "/page/screen";
            navigateToApp(screen);
            waitForHydration();
            assertThat(page.locator("[data-hh-screen-lit-line] pl-button").count()).isEqualTo(1);
            assertThat(page.locator("[data-hh-screen-lit-line]").textContent()).contains("Remove");
            assertThat(page.locator("[data-hh-screen-hours-add], [data-hh-screen-usual]").count()).isZero();
            lambik.calls.clear();
            McpHttpSession.Answer add = admin.call("server_brightness_set", Map.of("code", code, "part", "hours",
                "action", "add", "percent", 50, "days", List.of("3"), "from", "08:00", "until", "09:00"));
            assertThat(add.error()).isTrue();
            assertThat(add.text()).contains("cannot be dimmed from Linux");
            McpHttpSession.Answer removed = admin.call("server_brightness_set", Map.of("code", code, "part", "hours",
                "action", "remove", "row", 1));
            assertThat(removed.error()).as(removed.text()).isFalse();
            assertThat(removed.text()).contains("cannot be dimmed from Linux").doesNotContain("% now");
            assertThat(ServerScreens.programmeOf(server(lambikId)).brightnessHours()).isEmpty();
            navigateToApp(screen);
            waitForHydration();
            page.locator("[data-hh-screen-bright-clear] pl-button").click();
            page.locator(DIALOG + " [data-cms-confirm-ok]").click();
            BoundedAssertions.assertThat(page.locator("[data-hh-screen-bright-clear]")).hasCount(0);
            assertThat(ServerScreens.programmeOf(server(lambikId)).brightnessSet()).isFalse();
            assertThat(ServerScreens.programmeOf(server(lambikId)).rows()).hasSize(2);
            assertThat(lambik.calls).noneMatch(call -> call.startsWith("screen-bright"));
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            Now.setOffset(Duration.ZERO);
            for (int server : servers) {
                ServerScreenLinks.end(server(server), operator);
                HardDeletes.byId(Models.get(HostModel.class), server);
            }
        }
    }

    private static void assertDeferred(int serverId, AccessContext caller, String english, String dutch) {
        Microcopy result = (Microcopy) OperationPipeline.invoke(OperationRequest.of(ServerScreenActions.SET_BRIGHTNESS,
                CmsPlacementSurface.ADMIN_ACTION).caller(caller).subjects(List.of(server(serverId)))
            .form(Map.of(ServerScreenActions.PERCENT, 62)).invocation(Uuids.v7())).value();
        assertThat(MicrocopyText.say(result)).contains("not set yet: " + english).doesNotContain("% now");
        assertThat(MicrocopyText.say(result, LocaleChain.ofTags("nl"))).contains("nog niet ingesteld: " + dutch);
        assertThat(ServerScreens.programmeOf(server(serverId)).brightness()).isEqualTo(62);
    }

    /** How long the screen's page may take to draw what it should. */
    private static final Page.WaitForSelectorOptions WAIT = new Page.WaitForSelectorOptions()
        .setState(WaitForSelectorState.ATTACHED).setTimeout(15_000);

    /** @return whether the Screen tab's Today strips draw every hour inside their card, with nothing to scroll */
    private boolean todayFits() {
        return (Boolean) page.locator("[data-hh-screen-today] .pl-schedule-frame")
            .evaluate("frame => frame.scrollWidth <= frame.clientWidth");
    }

    /** @return what the server's screen is chosen to show, as a tool spells it: {@code itself:mochi light} */
    private static String chosenText(int serverId) {
        ServerScreens.Chosen chosen = ServerScreens.chosen(server(serverId));
        return chosen.shows().token() + (chosen.value() == null ? "" : ":" + chosen.value());
    }

    /** Sets an app's status as its runtime and the status sweep would: when it started and was last seen so. */
    private static void stamp(int appId, String status, Instant startedAt, Instant observedAt) {
        Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(appId));
        app.set(InstanceModel.STATUS, status);
        app.set(InstanceModel.STARTED_AT, startedAt);
        app.set(InstanceModel.STATUS_OBSERVED_AT, observedAt);
        Models.get(InstanceModel.class).save(app);
    }

    /**
     * Records the server's minute reading as its heartbeat would: a quarter of 8 cores busy, 12 of 32 GiB in use, its
     * system disk {@code diskPercent} full.
     */
    private static void usage(int serverId, Instant upSince, long diskPercent) {
        long gib = 1L << 30;
        Row row = server(serverId);
        HostReadings.record(row, new HostReadings.Usage(2.0, 8, null, null, null, 32 * gib, 12 * gib, 20 * gib, 0L,
            0L, 0L, null, null, upSince, null, null, null,
            List.of(new HostReadings.Filesystem("/", 100 * gib, diskPercent * gib),
                new HostReadings.Filesystem("/mnt/backup", 900 * gib, 90 * gib),
                new HostReadings.Filesystem("/mnt/scratch", 400 * gib, 40 * gib)), List.of(), Now.instant()));
        Models.get(HostModel.class).save(row);
    }

    /** @return the server's row as stored now */
    private static Row server(int serverId) {
        return Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
    }

    /** Sets an app's status as its runtime would. */
    private static void status(int appId, String status) {
        Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(appId));
        app.set(InstanceModel.STATUS, status);
        Models.get(InstanceModel.class).save(app);
    }

    /** Moves the office clock (Now's offset) to stand at that moment. */
    private static void standAt(Instant at) {
        Now.setOffset(Now.offset().plus(Duration.between(Now.instant(), at)));
    }

    /** @return the helper's screen-show calls, in order */
    private static List<String> shown(Machine machine) {
        return machine.calls.stream().filter(call -> call.startsWith("screen-show")).toList();
    }

    /** Let another request finish while the first check is waiting for its shell reply. */
    private static void whileChecking(Machine machine, Runnable check, Runnable during) {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        machine.duringAddressCheck = () -> {
            entered.countDown();
            ThreadWaits.hold(release);
        };
        CompletableFuture<Void> first = CompletableFuture.runAsync(ExecutionContext.wrap(check));
        try {
            ThreadWaits.await(entered, Duration.ofSeconds(10), "the first screen check reached the shell");
            during.run();
        } finally {
            release.countDown();
            machine.duringAddressCheck = null;
            first.join();
        }
    }

    /** @return how many live links were made for the server's screen */
    private static long screenLinks(int serverId) {
        String scope = TrafficTvLinkLevel.screenScope(serverId);
        return ShareLinks.listAt(TrafficTvLinkLevel.SCREEN_LEVEL, ControllerIdentity.recordId()).stream()
            .filter(link -> scope.equals(link.scope())).count();
    }

    /**
     * A machine as its shell answers: the world-readable files the heartbeat reads (HostDevices.script), its programs,
     * and its privileged helper's arms, each call kept as {@code <arm> <arguments>} and done to its own state.
     */
    private static final class Machine implements HostShell {

        private static final Pattern CALL = Pattern.compile(Pattern.quote(PrivilegedHelper.PATH)
            + "' ([a-z-]+)((?: '[^']*')*)");

        final List<String> pci;
        final String route;
        final List<String> drm;
        final int groups;
        final Map<String, String> drivers = new LinkedHashMap<>();
        final Map<String, String> aside = new LinkedHashMap<>();
        final Set<String> missing = new LinkedHashSet<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        boolean grub = true;
        boolean written;
        boolean running;
        boolean helper15;
        /** The version its helper says it is, as {@code helper-version} answers; 15 while {@link #helper15}. */
        int version = PrivilegedHelper.VERSION;
        /** What its own screen shows, as its screen-show arm left it, and whether a display is connected. */
        String shows = "console";
        boolean display = true;
        /** What a page's address answers when the server asks it: an HTTP status and a content type. */
        String answers = "200 text/html";
        volatile Runnable duringAddressCheck;
        /** Whether its kernel was started with its graphics driver switched off: no display is listed then. */
        boolean nomodeset;
        /** Whether its helper's screen read says why it may draw on no display, as a helper of 31 does. */
        boolean graphicsSaid = true;
        /** The graphics cards no driver drives, by address. */
        final List<String> undriven = new ArrayList<>();
        /** Its route and address tables as the local network's read asks them, null for a shell that fails it. */
        String kernel;
        /** Each input a helper arm was given on its stdin, in order. */
        final List<String> given = new ArrayList<>();
        /** Whether its helper's screen read says its backlight, boot and unit files, as a helper of 32 does. */
        boolean lightSaid;
        /** The backlight of its screen's display, null for one that cannot be dimmed; its level in percent. */
        String light;
        int level;
        /** Its boot id, which a restart of the machine changes; the version of its screen unit's files. */
        String boot = "boot-1";
        int glass;
        /** Holds each backlight write until it opens, null for none held; the writes on their way now and at most. */
        volatile CountDownLatch brightGate;
        final AtomicInteger brightInFlight = new AtomicInteger();
        final AtomicInteger brightMostInFlight = new AtomicInteger();
        /** Counted down as a backlight write starts, and as one ends; null for none counted. */
        volatile CountDownLatch brightEntered;
        volatile CountDownLatch brightWritten;

        private Machine(List<String> pci, String route, List<String> drm, int groups) {
            this.pci = pci;
            this.route = route;
            this.drm = drm;
            this.groups = groups;
            for (String line : pci) {
                String[] fields = line.split(" ");
                if (!"-".equals(fields[5])) {
                    this.drivers.put(fields[0], fields[5]);
                }
            }
        }

        /** The office machine: its one graphics card drives its screen, with its sound output; IOMMU groups. */
        static Machine lambik() {
            return new Machine(List.of("0000:00:00.0 0x060000 - 0x8086 0x3e30 -",
                "0000:01:00.0 0x030000 1 0x1002 0x731f amdgpu", "0000:01:00.1 0x040300 - 0x1002 0xab38 snd_hda_intel",
                "0000:02:00.0 0x010802 - 0x144d 0xa808 nvme", "0000:04:00.0 0x020000 - 0x8086 0x15f3 igb",
                "0000:05:00.0 0x010601 - 0x8086 0xa352 -"), "enp4s0",
                List.of("renderD128 0000:01:00.0", "card0 0000:01:00.0"), 5);
        }

        /** An Intel machine whose firmware offers to keep cards apart and whose kernel does not yet. */
        static Machine nolan() {
            return new Machine(List.of("0000:00:02.0 0x030000 1 0x1234 0x1111 bochs-drm",
                "0000:00:06.0 0x020000 - 0x8086 0x10d3 e1000e", "0000:00:07.0 0x0c0330 - 0x1b36 0x000d xhci_hcd"),
                "ens6", List.of("card0 0000:00:02.0"), 0);
        }

        /** The machine started again: its kernel carries what was written, every card set aside is on vfio-pci. */
        void restart() {
            this.running = this.written;
            this.aside.keySet().forEach(address -> this.drivers.put(address, "vfio-pci"));
        }

        /** A machine with a privileged helper runs as no root: Hohenheim asks the helper which version it is. */
        @Override
        public boolean elevated() {
            return false;
        }

        @Override
        public Result runGiving(String script, String input, long timeoutSeconds) {
            this.given.add(input);
            return this.run(script, timeoutSeconds);
        }

        @Override
        public Result run(String script, long timeoutSeconds) {
            if (script.contains("cat /proc/net/route")) {
                return this.kernel == null ? new Result(1, "") : new Result(0, this.kernel);
            }
            if (script.startsWith("curl -sS -L")) {
                String reply = this.answers;
                Runnable during = this.duringAddressCheck;
                if (during != null) {
                    this.duringAddressCheck = null;
                    during.run();
                }
                return new Result(0, reply);
            }
            if (script.contains("@@apart")) {
                return new Result(0, this.read());
            }
            if (script.contains("for c in")) {
                StringBuilder said = new StringBuilder();
                Matcher named = Pattern.compile("'([^']+)'").matcher(script);
                while (named.find()) {
                    said.append(this.missing.contains(named.group(1)) ? "missing " : "present ").append(named.group(1))
                        .append('\n');
                }
                return new Result(0, said.toString());
            }
            Matcher call = CALL.matcher(script);
            if (!call.find()) {
                return new Result(0, "");
            }
            // The helper's questions are no arms: answered, never kept among its calls.
            if ("helper-version".equals(call.group(1))) {
                return new Result(0, (this.helper15 ? 15 : this.version) + " 1\n");
            }
            if ("helper-roots".equals(call.group(1))) {
                return new Result(0, "");
            }
            if (this.helper15) {
                return new Result(1, PrivilegedHelper.TOO_OLD);
            }
            List<String> args = new ArrayList<>();
            Matcher arg = Pattern.compile("'([^']*)'").matcher(call.group(2));
            while (arg.find()) {
                args.add(arg.group(1));
            }
            this.calls.add((call.group(1) + " " + String.join(" ", args)).trim());
            switch (call.group(1)) {
                case "device-aside" -> {
                    if ("add".equals(args.get(0))) {
                        this.aside.put(args.get(1), args.get(2));
                        this.drivers.putIfAbsent(args.get(1), "vfio-pci");
                    } else {
                        this.aside.remove(args.get(1));
                    }
                }
                case "device-start" -> this.written = true;
                case "screen-read" -> {
                    StringBuilder said = new StringBuilder();
                    if (!this.nomodeset) {
                        said.append(this.display ? "display card0-eDP-1 connected 5120x2880\n"
                            : "display card0-eDP-1 disconnected -\n");
                    }
                    said.append("shows ").append(this.shows).append("\nunit ")
                        .append("console".equals(this.shows) ? "inactive" : "active").append('\n');
                    if (this.graphicsSaid) {
                        said.append("graphics ").append(this.nomodeset ? "off" : "on").append('\n');
                        this.undriven.forEach(card -> said.append("undriven ").append(card).append('\n'));
                    }
                    if (this.lightSaid) {
                        said.append(this.light == null ? "backlight none\n"
                            : "backlight " + this.light + " " + this.level + "\n");
                        said.append("boot ").append(this.boot).append("\nglass ").append(this.glass).append('\n');
                    }
                    return new Result(0, said.toString());
                }
                case "screen-show" -> {
                    this.shows = args.get(0);
                    this.glass = this.lightSaid ? PrivilegedHelper.VERSION : 0;
                    return new Result(0, "shows " + this.shows + "\n");
                }
                case "screen-bright" -> {
                    if (this.light == null) {
                        return new Result(77, "hohenheim-helper: refused: the display of this machine's screen cannot"
                            + " be dimmed from Linux; nothing was done\n");
                    }
                    int now = this.brightInFlight.incrementAndGet();
                    this.brightMostInFlight.accumulateAndGet(now, Math::max);
                    try {
                        CountDownLatch entered = this.brightEntered;
                        if (entered != null) {
                            entered.countDown();
                        }
                        CountDownLatch gate = this.brightGate;
                        if (gate != null) {
                            ThreadWaits.hold(gate);
                        }
                        this.level = Integer.parseInt(args.get(0));
                        return new Result(0, "backlight " + this.light + " " + this.level + "\n");
                    } finally {
                        this.brightInFlight.decrementAndGet();
                        CountDownLatch written = this.brightWritten;
                        if (written != null) {
                            written.countDown();
                        }
                    }
                }
                default -> {
                    return new Result(0, "restarting in 10 seconds\n");
                }
            }
            return new Result(0, "");
        }

        private String read() {
            List<String> lines = new ArrayList<>(List.of("@@apart", String.valueOf(this.groups), "@@pci"));
            for (String line : this.pci) {
                String[] fields = line.split(" ");
                lines.add(String.join(" ", fields[0], fields[1], fields[2], fields[3], fields[4],
                    this.drivers.getOrDefault(fields[0], "-")));
            }
            lines.addAll(List.of("@@route", this.route, "@@drm"));
            lines.addAll(this.drm);
            lines.addAll(List.of("@@cmdline", "BOOT_IMAGE=/boot/vmlinuz root=UUID=0aa4 ro quiet"
                + (this.running ? " " + PrivilegedHelper.DEVICES_START_PARAMETER : ""), "@@firmware", "DMAR", "@@cpu",
                "GenuineIntel", "@@grub"));
            if (this.grub) {
                lines.add("grub");
            }
            lines.add("@@aside");
            this.aside.forEach((address, ids) -> lines.add(address + " " + ids));
            lines.add("@@start");
            if (this.written) {
                lines.add(PrivilegedHelper.DEVICES_START_PARAMETER);
            }
            lines.addAll(List.of("@@end", ""));
            return String.join("\n", lines);
        }
    }

    /** Lambik as its daemon lists it: one graphics card with its sound output, its disk's controller, two cards. */
    private static Map<String, Object> lambikResources() {
        return Map.of(
            "gpu", Map.of("cards", List.of(Map.of("pci_address", "0000:01:00.0"))),
            "pci", Map.of("devices", List.of(
                pci("0000:00:00.0", "Host bridge", 0), pci("0000:01:00.0", "Radeon Pro 5700 XT", 1),
                pci("0000:01:00.1", "Navi 10 HDMI Audio", 1), pci("0000:02:00.0", "NVMe SSD Controller", 2),
                pci("0000:04:00.0", "Ethernet 10G", 3), pci("0000:05:00.0", "SATA controller", 4))),
            "usb", Map.of("devices", List.of()),
            "storage", Map.of("disks", List.of(Map.of("id", "nvme0n1", "type", "nvme", "serial", "C02D4270PN5T",
                "model", "APPLE SSD", "device_id", "nvme-APPLE_SSD_C02D4270PN5T",
                "device_path", "pci-0000:02:00.0-nvme-1"))),
            "network", Map.of("cards", List.of(Map.of("pci_address", "0000:04:00.0",
                "ports", List.of(Map.of("id", "enp4s0"))))));
    }

    /** Nolan as its daemon lists it: every group 0, as a kernel that keeps nothing apart reports them. */
    private static Map<String, Object> nolanResources() {
        return Map.of(
            "gpu", Map.of("cards", List.of(Map.of("pci_address", "0000:00:02.0"))),
            "pci", Map.of("devices", List.of(pci("0000:00:02.0", "Display", 0), pci("0000:00:06.0", "Ethernet", 0),
                pci("0000:00:07.0", "USB controller", 0))),
            "usb", Map.of("devices", List.of()),
            "storage", Map.of("disks", List.of()),
            "network", Map.of("cards", List.of(Map.of("pci_address", "0000:00:06.0",
                "ports", List.of(Map.of("id", "ens6"))))));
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

    /** What the pair's kernel answers the local network's read: enp6s0 on 10.47.0.0/16, the machine at 10.47.1.99. */
    private static final String PAIR_KERNEL = String.join("\n",
        "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT",
        "enp6s0\t00000000\t01002F0A\t0003\t0\t0\t0\t00000000\t0\t0\t0",
        "enp6s0\t00002F0A\t00000000\t0001\t0\t0\t0\t0000FFFF\t0\t0\t0",
        "--hohenheim-addresses--",
        "2: enp6s0    inet 10.47.1.99/16 brd 10.47.255.255 scope global enp6s0",
        "");

    /** Each record's heartbeat observes its machine's screen, as on a live server (ServerScreens#observe). */
    private static void heartbeat(int... serverIds) {
        for (int serverId : serverIds) {
            ServerScreens.observe(server(serverId));
        }
    }

    /** Quarantines a record, or lifts it, as the host probe does: the record alone. */
    private static void quarantine(int serverId, boolean quarantined) {
        Models.get(HostModel.class).find().where(HostModel.ID.eq(serverId))
            .assign(HostModel.QUARANTINED_AT, quarantined ? Now.instant() : null).bypassBehaviours().updateAll();
    }

    /**
     * Puts a host on a machine of its own, as an ssh lane to a host no other record names does (ServerMachines): its
     * daemon answers on a local socket here, which alone makes it this controller's own machine.
     */
    private static void elsewhere(int serverId) {
        Models.get(HostModel.class).find().where(HostModel.ID.eq(serverId))
            .assign(HostModel.SSH_TARGET, "root@" + server(serverId).get(HostModel.NAME) + ".test")
            .bypassBehaviours().updateAll();
    }

    private static final String CHOICE_STAMP = "screen_chosen";

    /** Stores a choice as a controller did before a screen was its machine's: on that record alone, at {@code at}. */
    private static void chooseAsBefore(int serverId, String spelled, Instant at) {
        Row row = server(serverId);
        row.set(HostModel.SCREEN, spelled);
        Map<String, Object> by = new LinkedHashMap<>();
        by.put("by", null);
        HostPreflight.recordKeyed(row, Map.of(CHOICE_STAMP, by), at);
        Models.get(HostModel.class).save(row);
    }

    /** Keeps a screen read as a controller did before a screen was its machine's: each record's own, at {@code at}. */
    private static void readAsBefore(int serverId, String shows, Instant at) {
        Map<String, Object> display = new LinkedHashMap<>();
        display.put("connector", "eDP-1");
        display.put("connected", true);
        display.put("mode", "5120x2880");
        Map<String, Object> read = new LinkedHashMap<>();
        read.put("displays", List.of(display));
        read.put("shows", shows);
        read.put("unit", "console".equals(shows) ? "inactive" : "active");
        Row row = server(serverId);
        HostPreflight.recordKeyed(row, Map.of("screen", read), at);
        Models.get(HostModel.class).save(row);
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> configOf(FakeIncusSocket daemon, int appId) {
        String handle = new InstanceService().resolve(appId).spec().handle();
        return (Map<String, Object>) daemon.daemon.instances.get(handle).getOrDefault("config", Map.of());
    }

    /** @return the id of a native snapshot's record of the app, the daemon holding it with these devices */
    private static int nativeSnapshot(FakeIncusSocket daemon, int appId, String name, Map<String, Object> devices,
                                      List<Integer> snapshots) {
        String handle = new InstanceService().resolve(appId).spec().handle();
        daemon.daemon.snapshotDefinitions.put(handle + "/" + name, Map.of("name", name, "devices", devices));
        Row snapshot = Models.get(InstanceSnapshotModel.class).createEmptyRow();
        snapshot.set(InstanceSnapshotModel.INSTANCE_ID, appId);
        snapshot.set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_COMPLETE);
        snapshot.set(InstanceSnapshotModel.NATIVE_NAME, name);
        Models.get(InstanceSnapshotModel.class).save(snapshot);
        snapshots.add(snapshot.get(InstanceSnapshotModel.ID));
        return snapshot.get(InstanceSnapshotModel.ID);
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
