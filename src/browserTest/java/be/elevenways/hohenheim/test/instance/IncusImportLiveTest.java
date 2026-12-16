package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.IncusStores;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.runtime.IncusMachineImport;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.OperationRunOperations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A machine brought in from a file on a live Incus host by an assistant's tools: a Proxmox-shaped container backup
 * and a qcow2 disk become guests that boot with their files, owners and hostname file and take an address; foreign
 * and damaged files are refused in words before anything exists; the imported container is then stopped, backed up
 * and deleted as any app; the images store the files stage in is given a volume of its own; and a backup declaring
 * far more disk than its pool has is judged by the data it holds.
 *
 * AIDEV-NOTE: the inputs are made on the host by its own tools from the catalog's Alpine images (a container's
 * rootfs packed in the vzdump shape, about 4 MB; the cloud VM image's qcow2 disk, about 90 MB) in a folder of this
 * run that is planted as a storage area of the enrolled server, and everything is removed again at the end.
 */
@Tag("slow") // live lane: needs a real Incus host
class IncusImportLiveTest extends HohenheimHttpTestBase {

    private static final String HOST = "live-incus-import";

    /** How long one import's deploy may take on the live host, a VM's boot included. */
    private static final Duration DEPLOY_BUDGET = Duration.ofMinutes(6);

    private static LiveIncusHost remote;
    private static String enrolledFingerprint;
    private static String folder;
    private static final List<Integer> APPS = new ArrayList<>();

    @BeforeAll
    static void setUp() throws IOException {
        remote = LiveIncusHost.requirePrimary();
        enrolledFingerprint = remote.enrollThroughProduct(HOST, "hohenheim-live-import");
        String tag = McpCalls.letters();
        folder = "/root/live-import-" + tag;
        String source = "live-import-src-" + tag;
        // The inputs, made on the host: an Alpine container prepared as a Proxmox guest (a user, a hostname, the
        // vzdump configuration) and packed from its stopped rootfs with pct.conf first; the cloud VM image's disk;
        // a cut copy of the backup. An image the making pulled into the store is deleted again.
        String script = "set -e\n"
            + "mkdir -p " + folder + "\n"
            + "before=$(incus image list -c f --format csv | sort)\n"
            + "incus launch images:alpine/3.22 " + source + " >/dev/null\n"
            + "for i in $(seq 60); do incus exec " + source + " -- true 2>/dev/null && break; sleep 1; done\n"
            + "incus exec " + source + " -- sh -c 'adduser -D -u 1000 alice && echo hi > /home/alice/note"
            + " && chown alice:alice /home/alice/note && echo proxguest > /etc/hostname && mkdir -p /etc/vzdump"
            + " && echo \"hostname: proxguest\" > /etc/vzdump/pct.conf'\n"
            + "incus stop " + source + "\n"
            + "root=$(ls -d /var/lib/incus/storage-pools/*/containers/" + source + "/rootfs)\n"
            + "tar -C \"$root\" --numeric-owner -cf - ./etc/vzdump/pct.conf ./ | zstd -q -o " + folder
            + "/guest.tar.zst\n"
            + "incus delete -f " + source + "\n"
            + "head -c 1000000 " + folder + "/guest.tar.zst > " + folder + "/damaged.tar.zst\n"
            + "incus image copy images:alpine/3.22/cloud local: --vm --alias " + source + "-vm >/dev/null\n"
            + "incus image export " + source + "-vm " + folder + "/vm >/dev/null\n"
            + "mv " + folder + "/vm.root " + folder + "/guest.qcow2 && rm -f " + folder + "/vm\n"
            + "incus image delete " + source + "-vm\n"
            + "for f in $(incus image list -c f --format csv | sort | comm -13 <(echo \"$before\") -); do"
            + " incus image delete $f || true; done\n"
            + "ls -l " + folder + "\n";
        System.out.println("=== inputs:\n" + remote.hostCommand(600, "bash", "-c", quoted(script)));
    }

    @AfterAll
    static void tearDown() {
        if (remote == null) {
            return;
        }
        // The records stay in this class run's own database; only what lives on the host is removed here.
        InstanceService service = new InstanceService();
        for (int id : APPS) {
            try {
                service.destroy(id);
            } catch (RuntimeException gone) {
                // already destroyed by the journey
            }
            remote.forceDelete(ControllerScope.handle(ControllerScope.KIND_INSTANCE, id));
        }
        try {
            remote.hostCommand("rm", "-rf", "--", folder);
            System.out.println("=== cleanup: " + folder + " removed");
        } catch (IOException failed) {
            System.out.println("=== cleanup: " + folder + " NOT removed: " + failed.getMessage());
        }
        System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
        System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        if (enrolledFingerprint != null) {
            try {
                remote.removeTrustEntry(enrolledFingerprint);
            } catch (IOException ignored) {
                // nothing enrolled, nothing to remove
            }
        }
    }

    @Test
    void anAssistantImportsAContainerBackupAndADiskAsOrdinaryApps() throws Exception {
        Row host = Models.get(HostModel.class).findByName(HOST);
        int hostId = host.get(HostModel.ID);
        int areaId = HostFixtures.plantArea(hostId, "imports", folder, HostFixtures.btrfs());
        AccessContext operator = TenantConduits.operator();
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(server, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String hostCode = McpCalls.code(HostModel.MODEL_ID, hostId, operator);
        IncusClient incus = new HostService().incusClientFor(HOST);

        // 1. An assistant creates a system container from the backup on the server, sized like any guest, and
        //    deploys it; the run ends well.
        String ct = created(admin, "app_system_container_set", Map.of("name", "imported-ct", "host", hostCode,
            "image", folder + "/guest.tar.zst", "image_origin", "imported", "memory_limit_mb", 256,
            "cpu_limit", 1), "step 1");
        int ctId = McpCalls.keyOf(InstanceModel.MODEL_ID, ct);
        deployed(admin, ct, "step 1");
        String ctHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, ctId);

        // 2. It holds the backup's files, owners and hostname file, and takes an address.
        assertThat(remote.hostCommand("incus", "exec", ctHandle, "--", "cat", "/etc/hostname"))
            .as("step 2: the backup's hostname file").isEqualTo("proxguest");
        assertThat(remote.hostCommand("incus", "exec", ctHandle, "--", "stat", "-c", "%U:%u", "/home/alice/note"))
            .as("step 2: alice still owns her file").isEqualTo("alice:1000");
        assertThat(Poll.value("step 2: an address", Duration.ofSeconds(60), Duration.ofSeconds(2),
            () -> LiveIncusHost.ipv4Of(incus, ctHandle))).as("step 2: an address").isNotBlank();
        assertThat(remote.hostCommand("incus", "image", "list", "-c", "d", "--format", "csv"))
            .as("step 2: the transient image is gone").doesNotContain("Imported by Hohenheim");

        // 3. The same for a VM from the qcow2 disk, with a root disk as big as the disk; the catalog's cloud disk is
        //    not signed for Secure Boot, so the operator turns it off as for any such disk.
        String vm = created(admin, "app_vm_set", Map.of("name", "imported-vm", "host", hostCode,
            "image", folder + "/guest.qcow2", "image_origin", "imported", "memory_limit_mb", 512, "cpu_limit", 1,
            "root_disk_gb", 4, "secure_boot", false), "step 3");
        int vmId = McpCalls.keyOf(InstanceModel.MODEL_ID, vm);
        deployed(admin, vm, "step 3");
        String vmHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, vmId);
        assertThat(Poll.value("step 3: the VM's address", Duration.ofMinutes(3), Duration.ofSeconds(3),
            () -> LiveIncusHost.ipv4Of(incus, vmHandle))).as("step 3: the VM boots and takes an address").isNotBlank();
        assertThat(remote.hostCommand("incus", "config", "get", vmHandle, "volatile.base_image"))
            .as("step 3: made from an image the store no longer holds")
            .isNotIn(List.of(remote.hostCommand("incus", "image", "list", "-c", "F", "--format", "csv").split("\n")));

        // 3b. The disk was judged by what it unpacks to, as qemu-img on the server reads it, never less than its
        //     file's blocks: the catalog's cloud disk is compressed, so it takes more once made than its file does.
        String guestDisk = folder + "/guest.qcow2";
        long judgedDisk = Objects.requireNonNull(IncusMachineImport.on(HOST, incus,
            IncusWorkloadType.VIRTUAL_MACHINE).judgeWhole(guestDisk, null, null).data(), "step 3b: data judged");
        long required = Long.parseLong(remote.hostCommand("qemu-img", "measure", "--output=json", "-f", "qcow2",
            "-O", "qcow2", guestDisk).replaceAll("(?s).*\"required\"\\s*:\\s*([0-9]+).*", "$1"));
        long allocated = Long.parseLong(remote.hostCommand("bash", "-c", quoted("echo $(( $(stat -c '%b * %B' "
            + guestDisk + ") ))")));
        System.out.println("=== step 3b: judged " + judgedDisk + ", qemu-img measure required " + required
            + ", allocated " + allocated);
        assertThat(judgedDisk).as("step 3b: what qemu-img reads it unpacks to").isEqualTo(Math.max(required, allocated));

        // 4. Foreign input is refused in words at the create. A damaged backup is admitted by the create, which reads
        //    only its head and first entry, and refused by its deploy, which reads it to its end once before anything
        //    is uploaded: the run says why in words, and the server holds no image and no instance of it.
        McpHttpSession.Answer outside = admin.call("app_system_container_set", Map.of("name", "imported-outside",
            "host", hostCode, "image", "/etc/hostname", "image_origin", "imported"));
        assertThat(outside.text()).as("step 4: a file outside the storage areas")
            .contains("is not inside a storage area of server");
        McpHttpSession.Answer disk = admin.call("app_system_container_set", Map.of("name", "imported-disk",
            "host", hostCode, "image", folder + "/guest.qcow2", "image_origin", "imported"));
        assertThat(disk.text()).as("step 4: a disk given to a container").contains("is not a container archive");
        String damaged = created(admin, "app_system_container_set", Map.of("name", "imported-damaged", "host",
            hostCode, "image", folder + "/damaged.tar.zst", "image_origin", "imported", "memory_limit_mb", 256),
            "step 4: the create admits a damaged backup");
        String damagedRun = followed(admin, started(admin, damaged, "step 4"), "step 4").text();
        System.out.println("=== damaged: " + damagedRun);
        assertThat(damagedRun).as("step 4: THE ASSERTION, the deploy refuses it in words")
            .doesNotContain("status: " + OperationRunStatus.SUCCEEDED.storageKey())
            .contains(folder + "/damaged.tar.zst on server '" + HOST + "' could not be read to its end, so the room"
                + " its machine needs is not known: the file is damaged or incomplete. The server said:");
        assertThat(remote.hostCommand("incus", "image", "list", "-c", "d", "--format", "csv"))
            .as("step 4: no image left").doesNotContain("Imported by Hohenheim");
        assertThat(remote.hostCommand("incus", "list", "-c", "n", "--format", "csv"))
            .as("step 4: THE ASSERTION, no instance left").doesNotContain(ControllerScope.handle(
                ControllerScope.KIND_INSTANCE, McpCalls.keyOf(InstanceModel.MODEL_ID, damaged)));

        // 5. The imported container is an ordinary app: stopped, backed up and deleted.
        InstanceService service = new InstanceService();
        service.stop(ctId);
        assertThat(remote.hostCommand("incus", "list", ctHandle, "-c", "s", "--format", "csv"))
            .as("step 5: stopped").isEqualTo("STOPPED");
        Path targetDir = Files.createTempDirectory("import-backup");
        Row target = Models.get(BackupTargetModel.class).createEmptyRow();
        target.set(BackupTargetModel.NAME, "import-live-target");
        target.set(BackupTargetModel.KIND, "hohenheim:filesystem");
        target.set(BackupTargetModel.SETTINGS, new LinkedHashMap<>(Map.of("path", targetDir.toString())));
        Models.get(BackupTargetModel.class).save(target);
        Row app = Models.get(InstanceModel.class).findById(ctId);
        app.set(InstanceModel.BACKUP_TARGET_ID, target.get(BackupTargetModel.ID));
        Models.get(InstanceModel.class).save(app);
        assertThat(new InstanceBackups().backupNow(ctId)).as("step 5: backed up").isPositive();
        service.destroy(ctId);
        assertThat(remote.hostCommand("incus", "list", "-c", "n", "--format", "csv"))
            .as("step 5: deleted").doesNotContain(ctHandle);
        HardDeletes.byId(Models.get(StorageAreaModel.class), areaId);
    }

    /**
     * A Proxmox backup of the owner's development machine's shape (guest 104, scaled to the test host): privileged,
     * Docker inside, a fixed MAC, a swap and a start order, imported by an assistant with no setting of its own.
     */
    @Test
    void anImportedContainerKeepsTheSettingsItsBackupCarries() throws Exception {
        Row host = Models.get(HostModel.class).findByName(HOST);
        int hostId = host.get(HostModel.ID);
        AccessContext operator = TenantConduits.operator();
        McpHttpSession admin = McpCalls.presetSession(
            Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
            URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String hostCode = McpCalls.code(HostModel.MODEL_ID, hostId, operator);
        String source = "pxa-src-" + McpCalls.letters();
        String input = folder + "/pxa";
        String mac = "bc:24:11:aa:c4:04";

        // 1. The input, made on the host as wave C made its vzdump file: a throwaway pxa- container whose
        //    /etc/vzdump/pct.conf has guest 104's shape, packed from its stopped rootfs with pct.conf first.
        String script = "set -e\n"
            + "before=$(incus image list -c f --format csv | sort)\n"
            + "incus launch images:alpine/3.22 " + source + " >/dev/null\n"
            + "for i in $(seq 60); do incus exec " + source + " -- true 2>/dev/null && break; sleep 1; done\n"
            + "incus exec " + source + " -- sh -c 'mkdir -p /etc/vzdump && printf \"%s\\n\""
            + " \"#guest 104 shape\" \"arch: amd64\" \"cores: 2\" \"features: nesting=1,fuse=1\""
            + " \"hostname: pxa-archdev\" \"memory: 1024\""
            + " \"net0: name=eth0,bridge=vmbr0,hwaddr=BC:24:11:AA:C4:04,ip=dhcp,type=veth\" \"onboot: 1\""
            + " \"rootfs: local-lvm:vm-104-disk-0,size=2G\" \"startup: order=1,up=5\" \"swap: 512\""
            + " \"lxc.cap.drop: \" > /etc/vzdump/pct.conf'\n"
            + "incus stop " + source + "\n"
            + "root=$(ls -d /var/lib/incus/storage-pools/*/containers/" + source + "/rootfs)\n"
            + "mkdir -p " + input + "\n"
            + "tar -C \"$root\" --numeric-owner -cf - ./etc/vzdump/pct.conf ./ | zstd -q -o " + input
            + "/pxa-104.tar.zst\n"
            + "incus delete -f " + source + "\n"
            + "for f in $(incus image list -c f --format csv | sort | comm -13 <(echo \"$before\") -); do"
            + " incus image delete $f || true; done\n"
            + "ls -l " + input + "/pxa-104.tar.zst\n";
        System.out.println("=== input:\n" + remote.hostCommand(600, "bash", "-c", quoted(script)));
        int areaId = HostFixtures.plantArea(hostId, "imports-104", input, HostFixtures.btrfs());

        // 2. An assistant imports it naming nothing but its name, server and file: the answer says what was taken
        //    over and what not.
        McpHttpSession.Answer made = admin.call("app_system_container_set", Map.of("name", "pxa-imported-104",
            "host", hostCode, "image", input + "/pxa-104.tar.zst", "image_origin", "imported"));
        System.out.println("=== create answer:\n" + made.text());
        assertThat(made.error()).as("step 2: " + made.text()).isFalse();
        assertThat(made.text()).as("step 2: what was taken over").contains(
            "Taken over from the backup: Privileged container on.",
            "Taken over from the backup: Run containers inside (nesting) on.",
            "Taken over from the backup: MAC address " + mac + ".",
            "Taken over from the backup: Maximum memory 1 GB.",
            "Taken over from the backup: Swap 512 MB.",
            "Taken over from the backup: CPU limit 2.",
            "Taken over from the backup: Start order 1.",
            "Not carried over: the raw LXC line lxc.cap.drop:.");
        String code = McpCalls.codeIn(made.text(), "AP");
        int appId = McpCalls.keyOf(InstanceModel.MODEL_ID, code);
        APPS.add(appId);
        deployed(admin, code, "step 2");
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, appId);

        // 3. The real instance holds what was taken over.
        String shown = remote.hostCommand("incus", "config", "show", handle);
        System.out.println("=== incus config show " + handle + ":\n" + shown);
        assertThat(remote.hostCommand("incus", "config", "get", handle, "security.privileged"))
            .as("step 3: privileged").isEqualTo("true");
        assertThat(remote.hostCommand("incus", "config", "get", handle, "security.nesting"))
            .as("step 3: nesting").isEqualTo("true");
        assertThat(remote.hostCommand("incus", "config", "device", "get", handle, "eth0", "hwaddr"))
            .as("step 3: the MAC on eth0").isEqualTo(mac);
        assertThat(remote.hostCommand("incus", "config", "get", handle, "limits.memory"))
            .as("step 3: the memory").isEqualTo("1024MiB");
        assertThat(remote.hostCommand("incus", "config", "get", handle, "limits.memory.swap"))
            .as("step 3: the swap").isEqualTo("512MiB");
        assertThat(remote.hostCommand("incus", "config", "get", handle, "limits.cpu"))
            .as("step 3: the cores").isEqualTo("2");
        assertThat(remote.hostCommand("incus", "exec", handle, "--", "cat", "/sys/class/net/eth0/address"))
            .as("step 3: the guest's card has the backup's address").isEqualTo(mac);

        // 4. Docker runs a container inside it, once the guest has taken its address (the deploy does not wait for
        //    the guest's own DHCP); what the package manager and dockerd say is printed whatever the outcome.
        IncusClient incus = new HostService().incusClientFor(HOST);
        assertThat(Poll.value("step 4: an address", Duration.ofSeconds(60), Duration.ofSeconds(2),
            () -> LiveIncusHost.ipv4Of(incus, handle))).as("step 4: an address").isNotBlank();
        String docker = remote.hostCommand(300, "incus", "exec", handle, "--", "sh", "-c", quoted(
            "apk add -q docker 2>&1; (dockerd >/var/log/dockerd.log 2>&1 &);"
                + " for i in $(seq 60); do docker info >/dev/null 2>&1 && break; sleep 1; done;"
                + " docker run --rm hello-world 2>&1; tail -5 /var/log/dockerd.log; true"));
        System.out.println("=== docker run hello-world:\n" + docker);
        assertThat(docker).as("step 4: hello-world ran inside").contains("Hello from Docker!");

        // 5. The app's read says the same lines afterwards.
        assertThat(McpCalls.readLinesNamed(InstanceModel.MODEL_ID, appId, operator,
            InstanceOperationHandlers.FROM_BACKUP)).as("step 5: the read")
            .contains("Taken over from the backup: Privileged container on.",
                "Taken over from the backup: MAC address " + mac + ".");
        new InstanceService().destroy(appId);
        HardDeletes.byId(Models.get(StorageAreaModel.class), areaId);
    }

    /**
     * The images store an import stages in, on a real daemon: given a volume through server_set (refused smaller than
     * what it must take in), the stage lands there and both a Proxmox backup and a qcow2 disk import; resized, it is
     * refused under what it holds and its reserve, and at that least size refuses the next import in words naming it;
     * given back, the images are on the server's own disk and the volume is gone once it reads empty.
     */
    @Test
    void anImagesVolumeTakesTheStageAndRefusesWhatItHasNoRoomFor() throws Exception {
        Row host = Models.get(HostModel.class).findByName(HOST);
        int hostId = host.get(HostModel.ID);
        AccessContext operator = TenantConduits.operator();
        McpHttpSession admin = McpCalls.presetSession(
            Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
            URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String hostCode = McpCalls.code(HostModel.MODEL_ID, hostId, operator);
        String tag = McpCalls.letters();
        String input = folder + "/imp1b";
        String source = "imp1b-src-" + tag;
        String images = "incus_images_volume";

        // 1. The inputs, made on the host: a backup of a container holding 600 MB that does not compress, and the
        //    catalog's cloud disk as qcow2 grown by 300 MB of data (each a few hundred MB).
        String script = "set -e\n"
            + "mkdir -p " + input + "\n"
            + "incus launch images:alpine/3.22 " + source + " >/dev/null\n"
            + "for i in $(seq 60); do incus exec " + source + " -- true 2>/dev/null && break; sleep 1; done\n"
            + "incus exec " + source + " -- sh -c 'mkdir -p /etc/vzdump && printf \"%s\\n\" \"arch: amd64\""
            + " \"hostname: imp1b-guest\" \"memory: 256\" > /etc/vzdump/pct.conf"
            + " && head -c 600000000 /dev/urandom > /root/blob'\n"
            + "incus stop " + source + "\n"
            + "root=$(ls -d /var/lib/incus/storage-pools/*/containers/" + source + "/rootfs)\n"
            + "tar -C \"$root\" --numeric-owner -cf - ./etc/vzdump/pct.conf ./ | zstd -q -o " + input
            + "/guest.tar.zst\n"
            + "incus delete -f " + source + "\n"
            + "cp " + folder + "/guest.qcow2 " + input + "/disk.qcow2\n"
            + "qemu-io -c 'write -P 0x5a 1G 300M' " + input + "/disk.qcow2 >/dev/null\n"
            + "ls -l " + input + "\n";
        System.out.println("=== inputs:\n" + remote.hostCommand(600, "bash", "-c", quoted(script)));
        int areaId = HostFixtures.plantArea(hostId, "imports-imp1b", input, HostFixtures.btrfs());
        try {
            // 2. A volume smaller than the images the daemon holds now and a reserve is refused, saying how big.
            McpHttpSession.Answer small = admin.call("server_set", Map.of("code", hostCode, images, "default:1"));
            System.out.println("=== default:1 -> " + small.text());
            Matcher least = Pattern.compile("ask at least (\\d+) GB").matcher(small.text());
            assertThat(least.find()).as("step 2: too small, saying how big: " + small.text()).isTrue();
            int gigabytes = Integer.parseInt(least.group(1));
            assertThat(remote.hostCommand("incus", "config", "get", "storage.images_volume"))
                .as("step 2: nothing named").isEmpty();

            // 3. Given that size and 3 GB more, the daemon names the volume and its images live there.
            McpHttpSession.Answer given = admin.call("server_set", Map.of("code", hostCode, images,
                "default:" + (gigabytes + 3)));
            assertThat(given.error()).as("step 3: " + given.text()).isFalse();
            assertThat(remote.hostCommand("incus", "config", "get", "storage.images_volume"))
                .as("step 3: named").isEqualTo("default/hohenheim-images");
            assertThat(remote.hostCommand("readlink", "/var/lib/incus/images"))
                .as("step 3: the store is in the volume").endsWith("/custom/default_hohenheim-images");
            System.out.println("=== read: " + McpCalls.readLines(HostModel.MODEL_ID, hostId, operator).get(images));

            // 4. A backup and a disk import through it: each deploy ends well, its transient image gone.
            String ct = created(admin, "app_system_container_set", Map.of("name", "imp1b-ct-" + tag, "host",
                hostCode, "image", input + "/guest.tar.zst", "image_origin", "imported", "memory_limit_mb", 256),
                "step 4");
            deployed(admin, ct, "step 4");
            String vm = created(admin, "app_vm_set", Map.of("name", "imp1b-vm-" + tag, "host", hostCode, "image",
                input + "/disk.qcow2", "image_origin", "imported", "memory_limit_mb", 512, "cpu_limit", 1,
                "root_disk_gb", 4, "secure_boot", false), "step 4");
            deployed(admin, vm, "step 4");
            assertThat(remote.hostCommand("incus", "image", "list", "-c", "d", "--format", "csv"))
                .as("step 4: no transient image left").doesNotContain("Imported by Hohenheim");
            InstanceService service = new InstanceService();
            service.destroy(McpCalls.keyOf(InstanceModel.MODEL_ID, ct));
            service.destroy(McpCalls.keyOf(InstanceModel.MODEL_ID, vm));

            // 5. Resized under what it holds now and its reserve it is refused, as a move is, saying the least; at
            //    that size the next import of a backup that needs twice the file and the store's reserve beyond the
            //    room the store measures free is refused in words naming the store. The backup is sized from that
            //    measure: the 600 MB one, grown past its first entry (which is all a create reads) until it no longer
            //    fits.
            McpHttpSession.Answer under = admin.call("server_set", Map.of("code", hostCode, images, "default:1"));
            System.out.println("=== resized to default:1 -> " + under.text());
            Matcher leastNow = Pattern.compile("ask at least (\\d+) GB").matcher(under.text());
            assertThat(leastNow.find()).as("step 5: resized under its content: " + under.text()).isTrue();
            McpHttpSession.Answer shrunk = admin.call("server_set", Map.of("code", hostCode, images,
                "default:" + leastNow.group(1)));
            assertThat(shrunk.error()).as("step 5: " + shrunk.text()).isFalse();
            // The volume's own room as the create judges it: on btrfs, df of its folder says the whole pool's
            // (measured on Daystrom 2026-12-07: 16 GB by df, 2.2 GB in the volume).
            IncusStores.Store stage = IncusStores.of(Objects.requireNonNull(Models.get(HostModel.class)
                .findByName(HOST)), new HostService().incusClientFor(HOST), IncusStores.Kind.IMAGES, "default");
            long free = stage.space().freeBytes();
            long file = Long.parseLong(remote.hostCommand("stat", "-c", "%s", input + "/guest.tar.zst").trim());
            long fits = Math.max(0, (free - stage.reserve()) / 2);
            long grown = Math.max(file, fits + (64L << 20));
            remote.hostCommand(600, "bash", "-c", quoted("cp " + input + "/guest.tar.zst " + input + "/big.tar.zst"
                + " && head -c " + (grown - file) + " /dev/zero >> " + input + "/big.tar.zst"));
            System.out.println("=== step 5: store free " + free + ", file " + file + ", grown to " + grown);
            McpHttpSession.Answer refused = admin.call("app_system_container_set", Map.of("name",
                "imp1b-refused-" + tag, "host", hostCode, "image", input + "/big.tar.zst", "image_origin",
                "imported"));
            System.out.println("=== refused: " + refused.text());
            assertThat(refused.text()).as("step 5: THE ASSERTION, refused naming the store").contains(
                "The image store of server '" + HOST + "' is volume hohenheim-images on storage pool default, with",
                "Give the server an images volume on a pool with room (incus_images_volume=<pool>:<GB>");

            // 6. Given back: the images are on the server's own disk again and the volume is gone.
            McpHttpSession.Answer back = admin.call("server_set", Map.of("code", hostCode, images, ""));
            assertThat(back.error()).as("step 6: " + back.text()).isFalse();
            assertThat(remote.hostCommand("incus", "config", "get", "storage.images_volume"))
                .as("step 6: nothing named").isEmpty();
            assertThat(remote.hostCommand("bash", "-c", quoted("test -d /var/lib/incus/images"
                + " && ! test -L /var/lib/incus/images && echo folder"))).as("step 6: its own folder")
                .isEqualTo("folder");
            assertThat(remote.hostCommand("incus", "storage", "volume", "list", "default", "-c", "n", "--format",
                "csv")).as("step 6: the volume is gone").doesNotContain("hohenheim-images");
        } finally {
            // A failed step leaves the daemon as it found it: the key unset (asked twice, see IncusStores) and the
            // volume removed.
            System.out.println("=== store cleanup: " + remote.hostCommand(300, "bash", "-c", quoted(
                "incus config get storage.images_volume | grep -q . && { incus config unset storage.images_volume"
                    + " || incus config unset storage.images_volume; }; incus storage volume delete default"
                    + " hohenheim-images 2>&1; incus config get storage.images_volume; true")));
            HardDeletes.byId(Models.get(StorageAreaModel.class), areaId);
        }
    }

    /**
     * A container backup whose configuration declares 5000 GB of disk for the few MB it holds, on a real daemon
     * whose pool has far less free: admitted with the warning, made, and its guest takes no more of the pool than the
     * data judged.
     */
    @Test
    void aBackupDeclaringMoreThanItsPoolIsJudgedByTheDataItHolds() throws Exception {
        Row host = Models.get(HostModel.class).findByName(HOST);
        int hostId = host.get(HostModel.ID);
        AccessContext operator = TenantConduits.operator();
        McpHttpSession admin = McpCalls.presetSession(
            Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
            URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String hostCode = McpCalls.code(HostModel.MODEL_ID, hostId, operator);
        String tag = McpCalls.letters();
        String input = folder + "/imp2";
        String file = input + "/imp2-declared.tar.zst";

        // 1. The input, made on the host from this run's backup: its files repacked with a vzdump configuration
        //    declaring a 4000 GB root filesystem and a backed-up 1000 GB mount point.
        String script = "set -e\n"
            + "mkdir -p " + input + "/tree\n"
            + "zstd -dc " + folder + "/guest.tar.zst | tar -C " + input + "/tree --numeric-owner -xf -\n"
            + "printf '%s\\n' 'arch: amd64' 'hostname: imp2-guest' 'memory: 256'"
            + " 'rootfs: local-lvm:vm-900-disk-0,size=4000G' 'mp0: local-lvm:vm-900-disk-1,mp=/srv,backup=1,size=1000G'"
            + " > " + input + "/tree/etc/vzdump/pct.conf\n"
            + "tar -C " + input + "/tree --numeric-owner -cf - ./etc/vzdump/pct.conf ./ | zstd -q -o " + file + "\n"
            + "rm -rf " + input + "/tree\n"
            + "ls -l " + file + "; zstd -dc " + file + " | wc -c\n"
            + "incus storage info $(incus profile device get default root pool) | grep space\n";
        System.out.println("=== input:\n" + remote.hostCommand(300, "bash", "-c", quoted(script)));
        int areaId = HostFixtures.plantArea(hostId, "imports-imp2", input, HostFixtures.btrfs());
        try {
            // 2. An assistant creates it: admitted without reading the backup through, the answer saying the declared
            //    disk is more than the pool has and that the deploy measures the data first.
            McpHttpSession.Answer made = admin.call("app_system_container_set", Map.of("name", "imp2-ct-" + tag,
                "host", hostCode, "image", file, "image_origin", "imported", "memory_limit_mb", 256));
            System.out.println("=== create answer:\n" + made.text());
            assertThat(made.error()).as("step 2: admitted: " + made.text()).isFalse();
            assertThat(made.text()).as("step 2: the warning").contains("Room: " + file + " declares a disk of ",
                "Its deploy measures the data it holds first and imports it only if that fits; the machine can still"
                    + " grow past the room its pool has.");
            String code = McpCalls.codeIn(made.text(), "AP");
            int appId = McpCalls.keyOf(InstanceModel.MODEL_ID, code);
            APPS.add(appId);

            // 3. Its deploy ends well, and the made guest's files take no more of the pool than the data judged.
            deployed(admin, code, "step 3");
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, appId);
            long judged = IncusMachineImport.on(HOST, new HostService().incusClientFor(HOST),
                IncusWorkloadType.CONTAINER).judgeWhole(file, null, null).data();
            long taken = Long.parseLong(remote.hostCommand("bash", "-c", quoted("du -s -B1 $(ls -d"
                + " /var/lib/incus/storage-pools/*/containers/" + handle + "/rootfs) | cut -f1")).trim());
            System.out.println("=== judged " + judged + " bytes; the made guest's files take " + taken + " bytes");
            assertThat(taken).as("step 3: the guest takes no more than the data judged").isLessThanOrEqualTo(judged);
            assertThat(remote.hostCommand("incus", "exec", handle, "--", "cat", "/etc/hostname"))
                .as("step 3: it holds the backup's files").isEqualTo("proxguest");
            new InstanceService().destroy(appId);
        } finally {
            HardDeletes.byId(Models.get(StorageAreaModel.class), areaId);
        }
    }

    /**
     * A Proxmox backup as vzdump writes it when tar finds a hole in pct.conf (a GNU sparse member of a PAX archive,
     * made here by GNU tar itself on the host), lying in a shared folder of the machine's Docker record, imported by
     * an assistant naming the folder's code and the path inside it: made by the real daemon and running, the sparse
     * file whole in the guest.
     *
     * AIDEV-NOTE: everything this journey makes on the host is named {@code i1b-}; the folder's record is made on a
     * fake host volume storage, its directory by the input script where the folder's area says it is.
     */
    @Test
    void aSparseBackupInASharedFolderOfTheMachineBecomesARunningGuest() throws Exception {
        Row host = Models.get(HostModel.class).findByName(HOST);
        int hostId = host.get(HostModel.ID);
        AccessContext operator = TenantConduits.operator();
        McpHttpSession admin = McpCalls.presetSession(
            Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
            URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String hostCode = McpCalls.code(HostModel.MODEL_ID, hostId, operator);
        String tag = McpCalls.letters();
        String base = "/root/i1b-" + tag;
        String source = "i1b-src-" + tag;
        String file = base + "/pool/shared/tardis/dump/vzdump-lxc-101.tar.zst";

        // 1. The input, made on the host: a throwaway container whose pct.conf holds a hole after its own section,
        //    packed from its stopped rootfs by GNU tar as vzdump packs it (--sparse, PAX), pct.conf first.
        String script = "set -e\n"
            + "mkdir -p " + base + "/pool/shared/tardis/dump\n"
            + "before=$(incus image list -c f --format csv | sort)\n"
            + "incus launch images:alpine/3.22 " + source + " >/dev/null\n"
            + "for i in $(seq 60); do incus exec " + source + " -- true 2>/dev/null && break; sleep 1; done\n"
            + "incus exec " + source + " -- sh -c 'echo i1bguest > /etc/hostname && mkdir -p /etc/vzdump"
            + " && printf \"%s\\n\" \"arch: amd64\" \"hostname: i1bguest\" \"memory: 256\" \"[vzdump]\""
            + " > /etc/vzdump/pct.conf'\n"
            + "incus stop " + source + "\n"
            + "root=$(ls -d /var/lib/incus/storage-pools/*/containers/" + source + "/rootfs)\n"
            + "truncate -s 20000 \"$root/etc/vzdump/pct.conf\"; echo x >> \"$root/etc/vzdump/pct.conf\"\n"
            + "tar -C \"$root\" --numeric-owner --sparse --format=pax -cf - ./etc/vzdump/pct.conf ./ | zstd -q -o "
            + file + "\n"
            + "incus delete -f " + source + "\n"
            + "for f in $(incus image list -c f --format csv | sort | comm -13 <(echo \"$before\") -); do"
            + " incus image delete $f || true; done\n"
            + "echo \"first member: $(zstd -dc " + file + " | tar -t --numeric-owner 2>/dev/null | head -1)\"\n"
            + "echo \"sparse records: $(zstd -dc " + file + " | head -c 2048 | grep -ac GNU.sparse)\"\n"
            + "zstd -dc " + file + " | head -c 2048 | strings | grep -a 'GNU.sparse\\|GNUSparseFile'\n"
            + "ls -l " + file + "\n";
        String made = remote.hostCommand(600, "bash", "-c", quoted(script));
        System.out.println("=== input:\n" + made);
        assertThat(made).as("step 1: a GNU sparse pct.conf first").contains("GNU.sparse.name=./etc/vzdump/pct.conf",
            "GNUSparseFile.");

        // 2. The machine's Docker record beside its Incus record, as on every Incus host, with a storage area holding
        //    the shared folder the backup lies in.
        Row docker = Models.get(HostModel.class).createEmptyRow();
        docker.set(HostModel.NAME, "i1b-docker-" + tag);
        docker.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        docker.set(HostModel.MODE, HostModel.MODE_SSH);
        docker.set(HostModel.SSH_TARGET, host.get(HostModel.SSH_TARGET));
        Models.get(HostModel.class).save(docker);
        int dockerId = docker.get(HostModel.ID);
        assertThat(ServerMachines.sameMachine(docker, host)).as("step 2: one machine, two records").isTrue();
        int areaId = HostFixtures.plantArea(dockerId, "i1b-pool", base + "/pool", HostFixtures.btrfs());
        Integer folderId = null;
        try {
            FakeHostVolumes.install();
            try {
                Row tardis = Models.get(SharedFolderModel.class).createEmptyRow();
                tardis.set(SharedFolderModel.SERVER_ID, dockerId);
                tardis.set(SharedFolderModel.AREA_ID, areaId);
                tardis.set(SharedFolderModel.NAME, "tardis");
                Models.get(SharedFolderModel.class).save(tardis);
                folderId = tardis.get(SharedFolderModel.ID);
            } finally {
                FakeHostVolumes.uninstall();
            }
            String folderCode = McpCalls.code(SharedFolderModel.MODEL_ID, folderId, operator);

            // 3. An assistant imports it by the folder's code and the path inside it, onto the Incus record; the
            //    deploy ends well and the guest runs, holding the backup's files, its sparse pct.conf whole.
            String ct = created(admin, "app_system_container_set", Map.of("name", "i1b-sparse-" + tag, "host",
                hostCode, "image", folderCode + "/dump/vzdump-lxc-101.tar.zst", "image_origin", "imported",
                "memory_limit_mb", 256, "cpu_limit", 1), "step 3");
            deployed(admin, ct, "step 3");
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, McpCalls.keyOf(InstanceModel.MODEL_ID,
                ct));
            String state = remote.hostCommand("incus", "list", handle, "-c", "s", "--format", "csv");
            String hostname = remote.hostCommand("incus", "exec", handle, "--", "cat", "/etc/hostname");
            String config = remote.hostCommand("incus", "exec", handle, "--", "sh", "-c",
                quoted("stat -c %s /etc/vzdump/pct.conf; head -4 /etc/vzdump/pct.conf"));
            System.out.println("=== step 3: " + handle + " " + state + ", hostname " + hostname + ", pct.conf:\n"
                + config);
            assertThat(state).as("step 3: THE ASSERTION, the guest runs").isEqualTo("RUNNING");
            assertThat(hostname).as("step 3: its own files").isEqualTo("i1bguest");
            assertThat(config).as("step 3: the sparse pct.conf whole in the guest")
                .startsWith("20002\narch: amd64\nhostname: i1bguest");
            new InstanceService().destroy(McpCalls.keyOf(InstanceModel.MODEL_ID, ct));
        } finally {
            if (folderId != null) {
                FakeHostVolumes.install();
                try {
                    HardDeletes.byId(Models.get(SharedFolderModel.class), folderId);
                } finally {
                    FakeHostVolumes.uninstall();
                }
            }
            HardDeletes.byId(Models.get(StorageAreaModel.class), areaId);
            HardDeletes.byId(Models.get(HostModel.class), dockerId);
            System.out.println("=== cleanup: " + remote.hostCommand(120, "bash", "-c", quoted("rm -rf -- " + base
                + "; incus delete -f " + source + " 2>/dev/null; echo done")));
        }
    }

    /** @return the code of the app an assistant's create answered with; the app is removed at the end */
    private static String created(McpHttpSession admin, String tool, Map<String, Object> arguments, String step) {
        McpHttpSession.Answer made = admin.call(tool, arguments);
        assertThat(made.error()).as(step + ": " + tool + ": " + made.text()).isFalse();
        String code = McpCalls.codeIn(made.text(), "AP");
        APPS.add(McpCalls.keyOf(InstanceModel.MODEL_ID, code));
        return code;
    }

    /** @return the run a deploy by its tool started */
    private static String started(McpHttpSession admin, String app, String step) {
        McpHttpSession.Answer started = admin.call("deploy", Map.of("code", app));
        assertThat(started.error()).as(step + ": " + started.text()).isFalse();
        return McpCalls.codeIn(started.text(), "RUN");
    }

    private static void deployed(McpHttpSession admin, String app, String step) {
        assertThat(followed(admin, started(admin, app, step), step).text()).as(step + ": the deploy ends well")
            .contains("status: " + OperationRunStatus.SUCCEEDED.storageKey());
    }

    /** @return what the run's read tool tells once the run is no longer running */
    private static McpHttpSession.Answer followed(McpHttpSession session, String run, String step) {
        String read = Objects.requireNonNull(OperationRunOperations.READ.assistantName());
        String running = "status: " + OperationRunStatus.RUNNING.storageKey();
        return Poll.value(step + ": " + run + " ends", DEPLOY_BUDGET, Duration.ofSeconds(2), () -> {
            McpHttpSession.Answer answer = session.call(read, Map.of("code", run));
            return answer.text().contains(running) ? null : answer;
        });
    }

    /** @return the text as one single-quoted word of a POSIX shell */
    private static String quoted(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }
}
