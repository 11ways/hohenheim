package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.GuestDrivers;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.GuestSystem;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.PutOnline;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.IncusStores;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusEndpoint;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.instance.InstancePlacement;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusMachineImport;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.instance.GuestNameServerChoice;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.protoblast.testsupport.thread.ThreadWaits;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.Nested;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.StepAnswers;
import be.elevenways.zenit.common.edit.StepDrawing;
import be.elevenways.zenit.common.edit.StepDrawings;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.test.support.TestAccessContexts;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;

/**
 * A machine imported from a file on its server, through the create's host verdict and the Incus driver over a fake
 * daemon: every broken or foreign file refused in words before the daemon hears of it, a Proxmox container backup
 * and a qcow2 disk uploaded as they are with their progress told, the transient image deleted after the create, a
 * made machine never read from its file again nor ever deleted by a deploy, an import that fails or loses its
 * answer leaving no image, volume or instance the daemon did not finish, the images store it stages in judged
 * for room, its staging beside the control database said as a warning, and given a volume of its own through
 * server_set, its pool judged for the data the file holds (a backup's read through by its deploy alone, never inside
 * its create's transaction) while the disk it declares past the pool's room is said as a warning, and an import in
 * flight holding nothing an assistant's read needs. The file may lie anywhere on its server's machine, a shared folder
 * named by its code; a backup is read as GNU tar writes it, sparse members included; the router an import's name
 * server is set to is read from the server by the create itself; and a Windows guest's import tells its daemon so.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class ImportedMachineTest extends HohenheimHttpTestBase {

    private static final long GIB = 1L << 30;

    /** How long an assistant's read may take while an import streams; the Kumulus rehearsal's went unanswered for 30 s. */
    private static final Duration READ_BOUND = Duration.ofSeconds(5);

    /** The file a {@code qemu-img measure} script reads, shell-quoted. */
    private static final Pattern MEASURED_FILE = Pattern.compile("qemu-img measure .* -O qcow2 '((?:[^']|'\\\\'')*)'");

    @Test
    void aMachineIsImportedFromAFileOnItsServerOrRefusedBeforeAnythingExists() throws Exception {
        String host = "imp-host-" + McpCalls.letters();
        int hostId = HostFixtures.admittedIncusHost(host);
        // The daemon's own directory, where its stores' folders are, on another filesystem than the class database's
        // (a temp folder): an images store beside the control database adds its warning to every import (step 17).
        FakeIncusSocket socket = FakeIncusSocket.start(Files.createTempDirectory(Path.of("/dev/shm"), "imp-incus"));
        Row server = Models.get(HostModel.class).findById(hostId);
        server.set(HostModel.MODE, HostModel.MODE_LOCAL);
        server.set(HostModel.INCUS_URL, socket.url());
        Models.get(HostModel.class).save(server);
        FakeIncusTransport daemon = socket.daemon;
        Path area = Files.createTempDirectory("imp-area").toRealPath();
        Path outside = Files.createTempDirectory("imp-outside").toRealPath();
        int areaId = HostFixtures.plantArea(hostId, "imports", area.toString(), HostFixtures.btrfs());
        int otherId = HostFixtures.admittedIncusHost("imp-gone-" + McpCalls.letters());
        Row other = Models.get(HostModel.class).findById(otherId);
        other.set(HostModel.MODE, HostModel.MODE_LOCAL);
        other.set(HostModel.INCUS_URL, "unix://" + area.resolve("no-daemon.sock"));
        Models.get(HostModel.class).save(other);
        int otherAreaId = HostFixtures.plantArea(otherId, "imports", area.toString(), HostFixtures.btrfs());
        List<Integer> apps = new ArrayList<>();
        // What step 1b made beside this class's server, removed before the servers are.
        List<Runnable> undo = new ArrayList<>();
        // The server's qemu-img stands in for every file: a disk unpacks to its own size, as an uncompressed one
        // does, unless a step names another answer (step 15b), so no run depends on qemu-img on the test machine.
        Map<String, HostShell.Result> unpacked = new ConcurrentHashMap<>();
        HostShell.Shells shellsAtStart = HostShell.SHELLS.installed();
        HostShell.Shells realShells = HostShell.SHELLS.require();
        HostShell.SHELLS.install(row -> qemuImg(realShells.of(row), unpacked));
        try {
            Path backup = HostFixtures.vzdump(area.resolve("guest.tar.gz"), "./etc/vzdump/pct.conf", "arch: amd64\n");
            Path foreignTar = HostFixtures.vzdump(area.resolve("other.tar.gz"), "./etc/hostname", "guest\n");
            Path bigBackup = HostFixtures.vzdump(area.resolve("big.tar.gz"), "./etc/vzdump/pct.conf",
                "rootfs: local-lvm:vm-101-disk-0,size=80G\nmp0: local-lvm:vm-101-disk-1,mp=/srv,backup=1,size=30G\n"
                    + "mp1: local-lvm:vm-101-disk-2,mp=/tmp/scratch,size=500G\n[vzdump]\nrootfs: x,size=900G\n");
            Path disk = qcow2(area.resolve("disk.qcow2"), 8 * GIB);
            Path negative = qcow2(area.resolve("negative.qcow2"), -1L);
            Path zero = qcow2(area.resolve("zero.qcow2"), 0);
            Path huge = qcow2(area.resolve("huge.qcow2"), 1024 * GIB);
            Path raw = Files.write(area.resolve("disk.raw"), new byte[4096]);
            Path away = qcow2(outside.resolve("away.qcow2"), 8 * GIB);
            Path link = Files.createSymbolicLink(area.resolve("link.qcow2"), away);
            // Two files holding 2 MB of data each, declaring 2 GB and 8 GB, and the backup cut short.
            byte[] twoMegabytes = new byte[2 << 20];
            new Random(7).nextBytes(twoMegabytes);
            Path fullBackup = HostFixtures.vzdump(area.resolve("full.tar.gz"), "./etc/vzdump/pct.conf",
                "rootfs: local-lvm:vm-102-disk-0,size=2G\n", twoMegabytes);
            Path fullDisk = qcow2(area.resolve("full.qcow2"), 8 * GIB, twoMegabytes);
            Path cut = Files.write(area.resolve("cut.tar.gz"),
                Arrays.copyOf(Files.readAllBytes(fullBackup), 100_000));

            // 1. The create's host verdict refuses every broken or foreign file in words, reading only the file's
            //    head and a container backup's first entry through the server's own shell; a good file is admitted. A
            //    path with a control character is refused before the server is asked, and a server that cannot be
            //    asked refuses rather than admits. A path outside every area is refused in the same words whether a
            //    file is there or not, so the import tells nothing of the server's other files.
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), area + "/guest\n.tar.gz", null))
                .as("step 1: a path holding a line break").isEqualTo("import_source_control_character");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), away.toString(), null))
                .as("step 1: a file outside every storage area").isEqualTo("import_source_outside_area");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), outside.resolve("absent.tar.gz")
                .toString(), null)).as("step 1: THE ASSERTION, a path outside every area where no file is")
                .isEqualTo("import_source_outside_area");
            assertThat(createRefusal(hostId, VmKind.ID.toString(), area + "/../" + outside.getFileName()
                + "/absent.qcow2", null)).as("step 1: an area's path climbing out of it to no file")
                .isEqualTo("import_source_outside_area");
            assertThat(createRefusal(hostId, VmKind.ID.toString(), link.toString(), null))
                .as("step 1: a link in an area to a file outside it").isEqualTo("import_source_outside_area");
            assertThat(createRefusal(hostId, VmKind.ID.toString(), area.resolve("absent.qcow2").toString(), null))
                .as("step 1: a file that is not there").isEqualTo("import_source_missing");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), foreignTar.toString(), null))
                .as("step 1: a tar that is no vzdump backup").isEqualTo("import_not_vzdump");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), disk.toString(), null))
                .as("step 1: a disk image given to a container").isEqualTo("import_not_container_archive");
            assertThat(createRefusal(hostId, VmKind.ID.toString(), raw.toString(), null))
                .as("step 1: a raw disk, which the daemon would take and then fail to boot")
                .isEqualTo("import_not_qcow2");
            for (Path unusable : List.of(negative, zero, huge)) {
                assertThat(createRefusal(hostId, VmKind.ID.toString(), unusable.toString(), null))
                    .as("step 1: %s states no usable disk size", unusable.getFileName())
                    .isEqualTo("import_disk_unusable");
            }
            // A qcow2 that reads another file of its server is refused from its head, before qemu-img opens it: one
            // naming a backing file, one keeping its data in an external data file. Each would be measured readable
            // here, so its own refusal proves the head was judged first.
            Path backed = qcow2(area.resolve("backed.qcow2"), 8 * GIB, 512L << 32 | 11, 0, new byte[0]);
            Path external = qcow2(area.resolve("external.qcow2"), 8 * GIB, 0, 1L << 2, new byte[0]);
            for (Path reading : List.of(backed, external)) {
                unpacked.put(reading.toString(), new HostShell.Result(1, "qemu-img: measured " + reading));
            }
            assertThat(createRefusal(hostId, VmKind.ID.toString(), backed.toString(), null))
                .as("step 1: THE ASSERTION, a disk naming a backing file").isEqualTo("import_disk_backing");
            assertThat(createRefusal(hostId, VmKind.ID.toString(), external.toString(), null))
                .as("step 1: THE ASSERTION, a disk whose data lies in an external file")
                .isEqualTo("import_disk_data_file");
            assertThat(createRefusal(hostId, VmKind.ID.toString(), disk.toString(), 4))
                .as("step 1: a disk bigger than the declared root disk").isEqualTo("import_disk_larger_than_root");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), cut.toString(), null))
                .as("step 1: a backup cut short is admitted: the create never reads a backup to its end").isNull();
            // The import meets the one pool gate (IncusPools): a pool the server does not hold is refused naming the
            // ones it does, and the room judged is the named pool's own.
            assertThat(createRefusal(hostId, VmKind.ID.toString(), disk.toString(), null, "nvme"))
                .as("step 1: a pool the server does not hold").isEqualTo("storage_pool_unknown");
            daemon.secondPoolUsedBytes = daemon.secondPoolTotalBytes - (1L << 20);
            assertThat(createRefusal(hostId, VmKind.ID.toString(), fullDisk.toString(), null,
                FakeIncusTransport.SECOND_POOL)).as("step 1: a disk whose data the named pool has no room for")
                .isEqualTo("import_no_room");
            daemon.secondPoolUsedBytes = 0;
            assertThat(createRefusal(hostId, VmKind.ID.toString(), fullDisk.toString(), null,
                FakeIncusTransport.SECOND_POOL)).as("step 1: the same disk with room on the named pool").isNull();
            assertThat(createRefusal(otherId, VmKind.ID.toString(), disk.toString(), null))
                .as("step 1: a server whose daemon cannot be asked").isEqualTo("image_unjudged");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), backup.toString(), null))
                .as("step 1: a Proxmox container backup is admitted").isNull();
            assertThat(createRefusal(hostId, VmKind.ID.toString(), disk.toString(), null))
                .as("step 1: a qcow2 disk is admitted").isNull();
            assertThat(daemon.imageUploads + daemon.instances.size()).as("step 1: nothing uploaded or made")
                .isZero();

            // 1b. The file may lie anywhere on the server's machine: in a storage area of the machine's other server
            //     record (its Docker record beside its Incus record, as on every Incus host), or in a shared folder of
            //     that machine named by the folder's code and a path inside it. A path leaving the folder, a code
            //     naming no folder and a folder or area of another machine are refused in words.
            int dockerId = HostFixtures.admittedDockerHost("imp-docker-" + McpCalls.letters(), 4096);
            Row far = Models.get(HostModel.class).createEmptyRow();
            far.set(HostModel.NAME, "imp-far-" + McpCalls.letters());
            far.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
            far.set(HostModel.MODE, HostModel.MODE_SSH);
            far.set(HostModel.SSH_TARGET, "root@192.0.2.77");
            Models.get(HostModel.class).save(far);
            int farId = far.get(HostModel.ID);
            Path poolArea = Files.createTempDirectory("imp-pool-area").toRealPath();
            Path farArea = Files.createTempDirectory("imp-far-area").toRealPath();
            int poolAreaId = HostFixtures.plantArea(dockerId, "pool", poolArea.toString(), HostFixtures.btrfs());
            int farAreaId = HostFixtures.plantArea(farId, "far", farArea.toString(), HostFixtures.btrfs());
            List<Integer> folders = new ArrayList<>();
            undo.add(() -> {
                try {
                    FakeHostVolumes.install();
                } catch (IOException failed) {
                    throw new UncheckedIOException(failed);
                }
                try {
                    folders.forEach(id -> HardDeletes.byId(Models.get(SharedFolderModel.class), id));
                } finally {
                    FakeHostVolumes.uninstall();
                }
                HardDeletes.byId(Models.get(StorageAreaModel.class), poolAreaId);
                HardDeletes.byId(Models.get(StorageAreaModel.class), farAreaId);
                HardDeletes.byId(Models.get(HostModel.class), dockerId);
                HardDeletes.byId(Models.get(HostModel.class), farId);
            });
            Path besideBackup = HostFixtures.vzdump(poolArea.resolve("beside.tar.gz"), "./etc/vzdump/pct.conf",
                "arch: amd64\n");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), besideBackup.toString(), null))
                .as("step 1b: THE ASSERTION, a backup in an area of the machine's Docker record").isNull();
            Path farBackup = HostFixtures.vzdump(farArea.resolve("far.tar.gz"), "./etc/vzdump/pct.conf",
                "arch: amd64\n");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), farBackup.toString(), null))
                .as("step 1b: a backup in an area of another machine").isEqualTo("import_source_outside_area");
            // The folders are made as an operator makes them, on a fake host volume storage: their directories on
            // this machine are made below, where the folders' areas say they are.
            FakeHostVolumes.install();
            Row tardis;
            Row elsewhereFolder;
            try {
                tardis = folder(dockerId, poolAreaId, "tardis", folders);
                elsewhereFolder = folder(farId, farAreaId, "elsewhere", folders);
            } finally {
                FakeHostVolumes.uninstall();
            }
            String tardisCode = Objects.requireNonNull(RecordCodes.codeUnjudged(SharedFolderModel.MODEL_ID,
                String.valueOf((Object) tardis.get(SharedFolderModel.ID))));
            String elsewhereCode = Objects.requireNonNull(RecordCodes.codeUnjudged(SharedFolderModel.MODEL_ID,
                String.valueOf((Object) elsewhereFolder.get(SharedFolderModel.ID))));
            Path dump = Files.createDirectories(poolArea.resolve("shared/tardis/dump"));
            Path inFolder = HostFixtures.vzdump(dump.resolve("vzdump-lxc-101.tar.gz"), "./etc/vzdump/pct.conf",
                "arch: amd64\nhostname: in-folder\n");
            Files.createDirectories(farArea.resolve("shared/elsewhere"));
            Files.copy(inFolder, farArea.resolve("shared/elsewhere/vzdump-lxc-101.tar.gz"));
            String folderFile = tardisCode + "/dump/vzdump-lxc-101.tar.gz";
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), folderFile, null))
                .as("step 1b: THE ASSERTION, a backup in a shared folder of the machine, by its code").isNull();
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), tardisCode + "/../../beside.tar.gz",
                null)).as("step 1b: a path leaving the folder").isEqualTo("import_source_outside_folder");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), elsewhereCode
                + "/vzdump-lxc-101.tar.gz", null)).as("step 1b: THE ASSERTION, a folder of another machine")
                .isEqualTo("import_source_folder_unknown");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), "SF999999/vzdump-lxc-101.tar.gz",
                null)).as("step 1b: a code naming no folder").isEqualTo("import_source_folder_unknown");
            assertThat(daemon.imageUploads + daemon.instances.size()).as("step 1b: nothing uploaded or made")
                .isZero();

            // 2. A Proxmox container backup is uploaded as it is, beside the metadata Hohenheim writes, its progress
            //    told to the end; the machine is made from that image and the image is deleted again.
            IncusInstanceRuntime containers = new IncusInstanceRuntime(new IncusClient(daemon), Egress.OPEN,
                IncusWorkloadType.CONTAINER, host);
            List<Double> told = new ArrayList<>();
            InstanceSpec container = spec("imp-ct", backup, 9001).build();
            containers.create(container, recording(told));
            assertThat(daemon.lastUploadParts).as("step 2: the metadata, then the backup as a container rootfs")
                .containsExactly("metadata", "rootfs");
            assertThat(daemon.lastRootfs).as("step 2: the backup byte for byte").isEqualTo(Files.readAllBytes(backup));
            assertThat(daemon.imageProperties.get("fp-imported-1")).as("step 2: the image names what it is for")
                .containsEntry(OwnerLabels.MADE_FOR, "imp-ct").containsEntry(OwnerLabels.ID, "9001");
            assertThat(told).as("step 2: the upload's progress told to the end").isNotEmpty().endsWith(1.0);
            assertThat(daemon.lastCreateBody.get("source")).as("step 2: made from the imported image")
                .isEqualTo(Map.of("type", "image", "fingerprint", "fp-imported-1"));
            assertThat(daemon.importedImages).as("step 2: the transient image is deleted").isEmpty();

            // 3. A made machine converges and never reads its file again, even once the file is gone.
            Files.delete(backup);
            containers.create(container);
            assertThat(daemon.imageUploads).as("step 3: no second upload").isEqualTo(1);

            // 4. A qcow2 disk becomes a VM's disk image; a classic BIOS is declared to the daemon, Secure Boot off.
            IncusInstanceRuntime vms = new IncusInstanceRuntime(new IncusClient(daemon), Egress.OPEN,
                IncusWorkloadType.VIRTUAL_MACHINE, host);
            vms.create(spec("imp-vm", disk, 9002).legacyBios(true).secureBoot(true).build());
            assertThat(daemon.lastUploadParts).as("step 4: the disk as a VM's rootfs.img")
                .containsExactly("metadata", "rootfs.img");
            @SuppressWarnings("unchecked")
            Map<String, Object> config = (Map<String, Object>) daemon.lastCreateBody.get("config");
            assertThat(config).as("step 4: legacy BIOS, so no Secure Boot")
                .containsEntry("security.csm", "true").containsEntry("security.secureboot", "false");
            assertThat(daemon.importedImages).as("step 4: its image deleted too").isEmpty();

            // 5. A disk whose data the pool has no room for is refused by the driver too, before anything is uploaded:
            //    2 MB of data on a pool with 1 MB free. So is a backup that cannot be read to its end, which only the
            //    driver reads through.
            daemon.poolUsedBytes = daemon.poolTotalBytes - (1L << 20);
            Throwable full = catchThrowable(() -> vms.create(spec("imp-huge", fullDisk, 9003).build()));
            assertThat(keyOf(full)).as("step 5: no room in the pool").isEqualTo("import_no_room");
            daemon.poolUsedBytes = 0;
            assertThat(keyOf(catchThrowable(() -> containers.create(spec("imp-cut", cut, 9015).build()))))
                .as("step 5: a backup cut short").isEqualTo("import_archive_unreadable");
            assertThat(daemon.imageUploads).as("step 5: nothing uploaded").isEqualTo(2);
            assertThat(daemon.instances).as("step 5: nothing made").doesNotContainKey("imp-huge")
                .doesNotContainKey("imp-cut");

            // 6. A create that cannot unpack the file, or runs out of room in the pool unpacking it (the daemon's
            //    words recorded on Incus 7.3), leaves no image, volume or instance, and says which in words.
            Path second = HostFixtures.vzdump(area.resolve("second.tar.gz"), "./etc/vzdump/pct.conf", "arch: amd64\n");
            daemon.refuseNextCreate = true;
            Throwable broken = catchThrowable(() -> containers.create(spec("imp-broken", second, 9004).build()));
            assertThat(DeployFailure.of(broken)).as("step 6: the unpack failed, said in words")
                .isEqualTo(DeployFailure.IMPORT_UNPACK_FAILED);
            daemon.fillPoolOnNextCreate = true;
            Throwable filled = catchThrowable(() -> containers.create(spec("imp-broken", second, 9004).build()));
            assertThat(DeployFailure.of(filled)).as("step 6: the pool filled up, said as no room")
                .isEqualTo(DeployFailure.IMPORT_NO_ROOM);
            assertNothingLeft(daemon, "imp-broken", "step 6");

            // 7. A create the daemon answered whose unfinished mark could not be taken off: the next deploy keeps the
            //    made machine, takes the mark off and imports nothing. A mark set by hand on a made machine is
            //    settled the same way, and one on a machine the daemon is still making refuses the deploy in words.
            daemon.loseNextInstanceEdit = true;
            InstanceSpec marked = spec("imp-marked", second, 9005).build();
            assertThat(catchThrowable(() -> containers.create(marked))).as("step 7: the mark could not be taken off")
                .isInstanceOf(IOException.class);
            assertThat(IncusMachineImport.pendingImage(daemon.instances.get("imp-marked")))
                .as("step 7: the made machine is still marked").isNotNull();
            int uploads = daemon.imageUploads;
            containers.create(marked);
            assertThat(daemon.instances).as("step 7: the made machine is kept").containsKey("imp-marked");
            assertThat(IncusMachineImport.pendingImage(daemon.instances.get("imp-marked")))
                .as("step 7: its mark is gone").isNull();
            configOf(daemon, "imp-ct").put(IncusMachineImport.PENDING_KEY, "fp-by-hand");
            containers.create(container);
            assertThat(IncusMachineImport.pendingImage(daemon.instances.get("imp-ct")))
                .as("step 7: a mark set by hand on a made machine is taken off").isNull();
            configOf(daemon, "imp-ct").put(IncusMachineImport.PENDING_KEY, "fp-by-hand");
            daemon.creating.add("imp-ct");
            assertThat(catchThrowable(() -> containers.create(container))).as("step 7: still being made")
                .isInstanceOf(IOException.class).hasMessageContaining("still being made");
            daemon.creating.clear();
            assertThat(daemon.instances).as("step 7: nothing being made is deleted").containsKey("imp-ct");
            containers.create(container);
            assertThat(daemon.imageUploads).as("step 7: no machine imported again").isEqualTo(uploads);
            assertThat(daemon.importedImages).as("step 7: no image left").isEmpty();

            // 8. A create whose answer never came, after the daemon took it: the image is kept while the server may
            //    still use it and the machine stays marked; the next deploy finds no create running, so the machine
            //    is made: it is kept, its mark and the image go, and nothing is imported again.
            daemon.dropNextCreate = true;
            InstanceSpec dropped = spec("imp-dropped", second, 9006).build();
            Throwable lost = catchThrowable(() -> containers.create(dropped));
            assertThat(lost).as("step 8: the deploy fails").isInstanceOf(IOException.class)
                .isNotInstanceOf(IncusMachineImport.UnpackFailed.class);
            assertThat(daemon.importedImages).as("step 8: the image is kept while the server may use it").hasSize(1);
            uploads = daemon.imageUploads;
            containers.create(dropped);
            assertThat(daemon.instances).as("step 8: the made machine is kept").containsKey("imp-dropped");
            assertThat(IncusMachineImport.pendingImage(daemon.instances.get("imp-dropped")))
                .as("step 8: its mark is gone").isNull();
            assertThat(daemon.imageUploads).as("step 8: nothing imported again").isEqualTo(uploads);
            assertThat(daemon.importedImages).as("step 8: no image left").isEmpty();

            // 9. A create that never reached the daemon leaves its image, found by what it is for: a deploy whose
            //    file is refused removes nothing, the next one removes it before it imports again.
            daemon.loseNextCreate = true;
            InstanceSpec unsent = spec("imp-unsent", second, 9007).build();
            assertThat(catchThrowable(() -> containers.create(unsent))).as("step 9: the create was lost")
                .isInstanceOf(IOException.class);
            assertThat(daemon.importedImages).as("step 9: its image is left").hasSize(1);
            Path kept = Files.move(second, area.resolve("second.kept"));
            assertThat(keyOf(catchThrowable(() -> containers.create(unsent)))).as("step 9: the file is gone")
                .isEqualTo("import_source_missing");
            assertThat(daemon.importedImages).as("step 9: a refused file removes nothing").hasSize(1);
            Files.move(kept, second);
            containers.create(unsent);
            assertThat(daemon.importedImages).as("step 9: the left image went before the new import").isEmpty();
            assertThat(daemon.instances).as("step 9: the machine is made").containsKey("imp-unsent");

            // 10. An upload whose answer never came after the daemon stored the image: the app's destroy finds the
            //     image by what it is for and removes it with the machine.
            daemon.dropNextUploadAnswer = true;
            assertThat(catchThrowable(() -> containers.create(spec("imp-upload", second, 9008).build())))
                .as("step 10: the upload lost its answer").isInstanceOf(IOException.class);
            assertThat(daemon.importedImages).as("step 10: its image is left").hasSize(1);
            containers.destroy("imp-upload");
            assertNothingLeft(daemon, "imp-upload", "step 10");

            // 11. A Proxmox container backup carries its own configuration: an assistant's create takes over into
            //     every setting it leaves at its default what that configuration gives, a value it gives wins, and
            //     its answer and the app's read then say per setting what was taken over and what not. The made
            //     machine's definition on the daemon holds what was taken over. One table of configurations.
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(
                Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
                URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String hostCode = McpCalls.code(HostModel.MODEL_ID, hostId, operator);
            String bridge = "Not carried over: the bridge vmbr0 its network card was on. Choose \"On the local"
                + " network\" for its Network setting to put it on this server's own network, where its MAC address"
                + " keeps the address reserved for it.";
            Map<String, Object> privilegedNested = new LinkedHashMap<>();
            privilegedNested.put("security.privileged", "true");
            privilegedNested.put("security.nesting", "true");
            privilegedNested.put("limits.memory", "4096MiB");
            privilegedNested.put("limits.memory.swap", "2048MiB");
            privilegedNested.put("limits.cpu", "4");
            Map<String, Object> unprivilegedNested = new LinkedHashMap<>();
            unprivilegedNested.put("security.privileged", null);
            unprivilegedNested.put("security.nesting", "true");
            unprivilegedNested.put("limits.memory", "2048MiB");
            unprivilegedNested.put("limits.memory.swap", "512MiB");
            unprivilegedNested.put("limits.cpu", "2");
            Map<String, Object> plain = new LinkedHashMap<>();
            plain.put("security.privileged", null);
            plain.put("security.nesting", null);
            plain.put("limits.memory", "1024MiB");
            List<Imported> table = List.of(
                // The owner's development machine (guest 104) scaled to the fake host: privileged (no unprivileged
                // line), Docker inside (nesting), FUSE (no setting needed), its MAC, swap and raw LXC lines.
                new Imported("guest-104", "#Arch development box with Docker\narch: amd64\ncores: 4\n"
                    + "features: nesting=1,fuse=1\nhostname: archdev\nmemory: 4096\n"
                    + "net0: name=eth0,bridge=vmbr0,hwaddr=BC:24:11:5E:7A:01,ip=dhcp,type=veth\nonboot: 1\n"
                    + "ostype: archlinux\nrootfs: local-lvm:vm-104-disk-0,size=8G\nswap: 2048\n"
                    + "lxc.cgroup2.devices.allow: c 10:229 rwm\n"
                    + "lxc.mount.entry: /dev/fuse dev/fuse none bind,create=file 0 0\nlxc.cap.drop: \n",
                    Map.of(), Map.of("memory_limit_mb", "4096", "swap_limit_mb", "2048", "cpu_limit", "4",
                        "privileged", "true", "nesting", "true", "mac_address", "bc:24:11:5e:7a:01"),
                    privilegedNested, "bc:24:11:5e:7a:01", List.of(
                        "Taken over from the backup: CPU limit 4.",
                        "Taken over from the backup: Run containers inside (nesting) on.",
                        "Taken over from the backup: Maximum memory 4 GB.",
                        "Taken over from the backup: MAC address bc:24:11:5e:7a:01.",
                        "Taken over from the backup: Swap 2 GB.",
                        "Taken over from the backup: Privileged container on.",
                        "Not carried over: its description \"Arch development box with Docker\".",
                        bridge,
                        "Not carried over: Root disk 8 GB; the imported machine's disk takes the room its files need,"
                            + " without a limit.",
                        "Not carried over: the raw LXC line lxc.cgroup2.devices.allow: c 10:229 rwm.",
                        "Not carried over: the raw LXC line lxc.mount.entry: /dev/fuse dev/fuse none"
                            + " bind,create=file 0 0.",
                        "Not carried over: the raw LXC line lxc.cap.drop:.")),
                // An unprivileged dev container with nesting, a start order and a rate; the call gives its own
                // memory, which wins over the backup's.
                new Imported("dev", "arch: amd64\ncores: 2\nfeatures: keyctl=1,nesting=1\nhostname: matthias-dev\n"
                    + "memory: 8192\nnet0: name=eth0,bridge=vmbr0,hwaddr=BC:24:11:5E:7A:02,ip=dhcp,rate=10,type=veth\n"
                    + "ostype: debian\nrootfs: local-zfs:subvol-8000-disk-0,size=4G\nstartup: order=2,up=30,down=60\n"
                    + "swap: 512\nunprivileged: 1\n",
                    Map.of("memory_limit_mb", 2048), Map.of("memory_limit_mb", "2048", "swap_limit_mb", "512",
                        "cpu_limit", "2", "privileged", "false", "nesting", "true", "mac_address", "bc:24:11:5e:7a:02",
                        "network_limit_mbit", "80", "start_order", "2", "start_wait_seconds", "30"),
                    unprivilegedNested, "bc:24:11:5e:7a:02", List.of(
                        "Taken over from the backup: CPU limit 2.",
                        "Taken over from the backup: Run containers inside (nesting) on.",
                        "Taken over from the backup: MAC address bc:24:11:5e:7a:02.",
                        "Taken over from the backup: Network limit 80 Mbit/s.",
                        "Taken over from the backup: Start order 2.",
                        "Taken over from the backup: Wait before the next 30s.",
                        "Taken over from the backup: Swap 512 MB.",
                        "Taken over from the backup: Privileged container off.",
                        "Not carried over: Maximum memory 8 GB from the backup, as this app sets its own.",
                        "Not carried over: features: keyctl=1; this app has no setting for it.",
                        bridge,
                        "Not carried over: Root disk 4 GB; the imported machine's disk takes the room its files need,"
                            + " without a limit.",
                        "Not carried over: startup: down=60; this app has no setting for it.")),
                // A static address behind a firewall on a VLAN, a second card and a key no row names.
                new Imported("web", "arch: amd64\nhostname: web\nmemory: 1024\n"
                    + "net0: name=eth0,bridge=vmbr0,firewall=1,gw=10.47.0.1,hwaddr=BC:24:11:5E:7A:03,"
                    + "ip=10.47.1.80/16,tag=20,type=veth\n"
                    + "net1: name=eth1,bridge=vmbr1,hwaddr=BC:24:11:5E:7A:04,ip=dhcp,type=veth\n"
                    + "nameserver: 192.0.2.53\nunprivileged: 1\nfrobnicate: 7\n[vzdump]\nmemory: 99999\n",
                    Map.of(), Map.of("memory_limit_mb", "1024", "privileged", "false",
                        "mac_address", "bc:24:11:5e:7a:03"),
                    plain, "bc:24:11:5e:7a:03", List.of(
                        "Taken over from the backup: Maximum memory 1 GB.",
                        "Taken over from the backup: MAC address bc:24:11:5e:7a:03.",
                        "Taken over from the backup: Privileged container off.",
                        bridge,
                        "Not carried over: the Proxmox firewall of its network card; its rules are not in the backup.",
                        "Not carried over: the gateway 10.47.0.1 of its network card. Hohenheim writes no address into"
                            + " a guest: it keeps the gateway its own network configuration says.",
                        "Not carried over: the address 10.47.1.80/16 of its network card. Hohenheim writes no address"
                            + " into a guest: it keeps the address its own network configuration says.",
                        "Not carried over: the VLAN tag 20 of its network card; this app is on no VLAN.",
                        "Not carried over: the network card net1: name=eth1,bridge=vmbr1,hwaddr=BC:24:11:5E:7A:04,"
                            + "ip=dhcp,type=veth; only its first card is taken over.",
                        "Name server: the guest asks 192.0.2.53 for names, set in the guest itself.",
                        "Not carried over: frobnicate: 7; this app has no setting for it.")));
            for (Imported row : table) {
                String step = "step 11 (" + row.name() + ")";
                Path file = HostFixtures.vzdump(area.resolve(row.name() + ".tar.gz"), "./etc/vzdump/pct.conf", row.config());
                Map<String, Object> arguments = new LinkedHashMap<>(Map.of("name", "imp-" + row.name() + "-"
                    + McpCalls.letters(), "host", hostCode, "image", file.toString(), "image_origin",
                    ImageOrigin.IMPORTED.key()));
                arguments.putAll(row.given());
                McpHttpSession.Answer made = admin.call("app_system_container_set", arguments);
                assertThat(made.error()).as(step + ": made: " + made.text()).isFalse();
                assertThat(List.of(made.text().split("\n"))).as(step + ": the create's answer says each setting")
                    .containsSubsequence(row.lines());
                int appId = McpCalls.keyOf(InstanceModel.MODEL_ID, McpCalls.codeIn(made.text(), "AP"));
                apps.add(appId);
                Map<String, Object> settings = InstanceModel.settingsOf(Models.get(InstanceModel.class)
                    .findById(appId));
                Map<String, String> held = new LinkedHashMap<>();
                row.settings().keySet().forEach(key -> held.put(key, plain(settings.get(key))));
                assertThat(held).as(step + ": the app's settings").isEqualTo(row.settings());
                assertThat(McpCalls.readLinesNamed(InstanceModel.MODEL_ID, appId, operator,
                    InstanceOperationHandlers.FROM_BACKUP)).as(step + ": the app's read says the same")
                    .containsExactlyElementsOf(row.lines());
                InstanceSpec machine = InstanceKinds.getHandler(SystemContainerKind.ID.toString()).specFor(appId,
                    settings);
                containers.create(machine);
                // An import left at its name server writes nothing into the guest (board FO162 screen 5).
                assertThat(machine.importedNameServer()).as(step + ": its name server left as it is").isNull();
                Map<String, Object> defined = configOf(daemon, machine.handle());
                row.definition().forEach((key, value) -> {
                    if (value == null) {
                        assertThat(defined).as(step + ": the definition has no " + key).doesNotContainKey(key);
                    } else {
                        assertThat(defined).as(step + ": the definition's " + key).containsEntry(key, value);
                    }
                });
                @SuppressWarnings("unchecked")
                Map<String, Object> nic = (Map<String, Object>) ((Map<String, Object>) daemon.instances
                    .get(machine.handle()).get("devices")).get(IncusNetworkPolicy.NIC);
                assertThat(nic.get("hwaddr")).as(step + ": eth0 keeps the backup's address").isEqualTo(row.mac());
            }
            // 11b. A backup naming a name server nothing answers, as the web row's, on the server's local network
            //      (192.0.2.0/24 here): its create says so, asked once from here. A choice to give it the router is
            //      refused in words while the server has no local network; with one that no person's view ever read
            //      (names off, its page never opened, as Gobelijn's), the create reads the router from the server
            //      itself, keeps the choice, and the deploy writes the router into the guest it makes, before its
            //      first start, and says so on the run.
            Path named = HostFixtures.vzdump(area.resolve("named.tar.gz"), "./etc/vzdump/pct.conf",
                "arch: amd64\nmemory: 256\nnameserver: 192.0.2.53\n");
            Map<String, Object> routed = new LinkedHashMap<>(Map.of("name", "imp-routed-" + McpCalls.letters(),
                "host", hostCode, "image", named.toString(), "image_origin", ImageOrigin.IMPORTED.key(),
                GuestNameServerChoice.SETTING, GuestNameServerChoice.ROUTER.token()));
            McpHttpSession.Answer unknownRouter = admin.call("app_system_container_set", routed);
            assertThat(unknownRouter.text()).as("step 11b: refused while the router is not known: "
                + unknownRouter.text()).contains("The router of the local network of " + host + " is not known yet");
            unpacked.put("/proc/net/route", new HostShell.Result(0, String.join("\n",
                "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT",
                "imp0\t00000000\t010200C0\t0003\t0\t0\t0\t00000000\t0\t0\t0",
                "imp0\t000200C0\t00000000\t0001\t0\t0\t0\t00FFFFFF\t0\t0\t0",
                "--hohenheim-addresses--",
                "7: imp0    inet 192.0.2.10/24 brd 192.0.2.255 scope global imp0", "")));
            Models.get(HostModel.class).find().where(HostModel.ID.eq(hostId)).assign(HostModel.LAN_PARENT, "imp0")
                .updateAll();
            Row lan = Models.get(LocalNetworkModel.class).createEmptyRow();
            lan.set(LocalNetworkModel.SERVER_ID, hostId);
            Models.get(LocalNetworkModel.class).save(lan);
            assertThat(lan.get(LocalNetworkModel.READ_AT)).as("step 11b: the network was never read").isNull();
            McpHttpSession.Answer routedMade = admin.call("app_system_container_set", routed);
            Models.get(HostModel.class).find().where(HostModel.ID.eq(hostId)).assign(HostModel.LAN_PARENT, null)
                .updateAll();
            Row lanRead = Objects.requireNonNull(Models.get(LocalNetworkModel.class).findById(lan.get(
                LocalNetworkModel.ID)));
            assertThat(List.of(String.valueOf((Object) lanRead.get(LocalNetworkModel.RANGE)),
                String.valueOf((Object) lanRead.get(LocalNetworkModel.GATEWAY))))
                .as("step 11b: THE ASSERTION, the create read the router from the server itself")
                .containsExactly("192.0.2.0/24", "192.0.2.1");
            assertThat(routedMade.error()).as("step 11b: made: " + routedMade.text()).isFalse();
            assertThat(List.of(routedMade.text().split("\n"))).as("step 11b: what the guest asks, said at the create")
                .contains("Name server: the guest asks 192.0.2.53 for names, set in the guest itself.",
                    "Nothing answers names at 192.0.2.53 now.");
            int routedId = McpCalls.keyOf(InstanceModel.MODEL_ID, McpCalls.codeIn(routedMade.text(), "AP"));
            apps.add(routedId);
            InstanceSpec routedMachine = InstanceKinds.getHandler(SystemContainerKind.ID.toString()).specFor(routedId,
                InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(routedId)));
            assertThat(routedMachine.importedNameServer()).as("step 11b: the router chosen").isEqualTo("192.0.2.1");
            OperationTold.Told<Boolean> routedDeploy = OperationTold.around(() -> {
                try {
                    containers.create(routedMachine);
                } catch (IOException failed) {
                    throw new UncheckedIOException(failed);
                }
                return daemon.instances.containsKey(routedMachine.handle());
            });
            List<String> routedTold = routedDeploy.told().stream().map(operator::text).toList();
            System.out.println("=== step 11b: the deploy told " + routedTold);
            assertThat(routedDeploy.value()).as("step 11b: the guest is made").isTrue();
            assertThat(routedTold).as("step 11b: the deploy says the name server it gave the made guest")
                .anySatisfy(line -> assertThat(line).startsWith("Name server: ").contains("192.0.2.1"));

            // 11c. Only the import itself writes that name server, its own file in hand: the guest made again from
            //      its archive by a restore on its server and by a move to another server, and a deploy that finds the
            //      guest made, each write nothing into it and say no name server.
            Path namedExport = Files.createTempFile("imp-named-export", ".json");
            Files.writeString(namedExport, Json.stringify(daemon.instances.get(routedMachine.handle())));
            daemon.instances.remove(routedMachine.handle());
            List<String> restored = toldBy(operator, () -> containers.importBackup(routedMachine, namedExport,
                Map.of(), false, NativeSnapshotSupport.Made.UNNOTED));
            assertThat(daemon.instances).as("step 11c: the restore made the guest again")
                .containsKey(routedMachine.handle());
            assertThat(restored).as("step 11c: THE ASSERTION, a restore writes no name server")
                .noneMatch(line -> line.startsWith("Name server: "));
            List<String> converged = toldBy(operator, () -> containers.create(routedMachine));
            assertThat(converged).as("step 11c: a deploy finding the guest made writes none")
                .noneMatch(line -> line.startsWith("Name server: "));
            FakeIncusTransport landing = new FakeIncusTransport();
            IncusInstanceRuntime moved = new IncusInstanceRuntime(new IncusClient(landing), Egress.OPEN,
                IncusWorkloadType.CONTAINER, host);
            List<String> landed = toldBy(operator, () -> moved.importBackup(routedMachine, namedExport, Map.of(),
                false, NativeSnapshotSupport.Made.UNNOTED));
            assertThat(landing.instances).as("step 11c: the move made it on the other server")
                .containsKey(routedMachine.handle());
            assertThat(landed).as("step 11c: THE ASSERTION, a move writes no name server")
                .noneMatch(line -> line.startsWith("Name server: "));

            // 11d. The machine wizard asks the import's name server in a step drawn from its Where and Settings
            //      answers (board FO162 screen 5): it says what the guest asks and offers the router at its address,
            //      never this server while it answers no names for the guest, and nothing for a machine that imports
            //      no file. The final answer is judged by those cards, and one that answers the step unseen is refused.
            String dnsName = "imp-dns-" + McpCalls.letters();
            Map<String, Object> importForm = machineForm(dnsName, hostId, Map.of("image", named.toString(),
                ImageOrigin.SETTING, ImageOrigin.IMPORTED.key()), Map.of());
            FormStep drawnStep = nameServerStep(OperationPipeline.drawnInputForm(machineRequest(operator, importForm)));
            assertThat(drawnStep.drawn().asks()).as("step 11d: an import draws the step").isTrue();
            assertThat(drawnStep.description().key()).as("step 11d: THE ASSERTION, the lead says what the guest asks"
                + " and that nothing answers there").isEqualTo("name_server_step_lead_silent");
            assertThat(List.of(arg(drawnStep.description(), "guest"), arg(drawnStep.description(), "servers")))
                .as("step 11d: the guest and the address it asks").containsExactly(dnsName, "192.0.2.53");
            FormSpec routerOnly = OperationPipeline.drawnInputForm(machineRequest(operator, importForm));
            assertThat(cards(routerOnly)).as("step 11d: THE ASSERTION, the router and Leave it; this server answers"
                + " no names here").containsExactly(GuestNameServerChoice.ROUTER.token(),
                    GuestNameServerChoice.LEAVE.token());
            assertThat(arg(cardWords(routerOnly, GuestNameServerChoice.ROUTER), "address"))
                .as("step 11d: the router's address").isEqualTo("192.0.2.1");
            // Names switched on at the server, past the network's hooks (no listener starts in this JVM): a guest that
            // stays hidden behind its server is still offered no card of this server, which answers it no names.
            Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.ID.eq(lan.get(LocalNetworkModel.ID)))
                .assign(LocalNetworkModel.NAMES_ON, true).assign(LocalNetworkModel.ADDRESS, "192.0.2.10").updateAll();
            FormSpec namesOn = OperationPipeline.drawnInputForm(machineRequest(operator, importForm));
            assertThat(cards(namesOn)).as("step 11d: names on, the guest hidden: still the router and Leave it")
                .containsExactly(GuestNameServerChoice.ROUTER.token(), GuestNameServerChoice.LEAVE.token());
            // A guest put on the server's local network (its lan_parent an unmanaged bridge that is up) and names on:
            // this server is offered by its name, at its address on that network.
            Models.get(HostModel.class).find().where(HostModel.ID.eq(hostId)).assign(HostModel.LAN_PARENT, "br0")
                .updateAll();
            daemon.networkStore.put("br0", Map.of("name", "br0", "type", "bridge", "managed", false));
            daemon.networkStates.put("br0", "up");
            FormSpec everyCard = OperationPipeline.drawnInputForm(machineRequest(operator, machineForm(dnsName, hostId,
                Map.of("image", named.toString(), ImageOrigin.SETTING, ImageOrigin.IMPORTED.key(),
                    GuestNetworkMode.SETTING, GuestNetworkMode.LOCAL_NETWORK.token()), Map.of())));
            Models.get(HostModel.class).find().where(HostModel.ID.eq(hostId)).assign(HostModel.LAN_PARENT, null)
                .updateAll();
            daemon.networkStore.remove("br0");
            daemon.networkStates.remove("br0");
            assertThat(cards(everyCard)).as("step 11d: THE ASSERTION, on the local network with names on: this server"
                + " too").containsExactly(GuestNameServerChoice.SERVER.token(), GuestNameServerChoice.ROUTER.token(),
                    GuestNameServerChoice.LEAVE.token());
            assertThat(String.valueOf(offered(everyCard).get(0).label().key())).as("step 11d: named as the server")
                .isEqualTo(host);
            assertThat(arg(cardWords(everyCard, GuestNameServerChoice.SERVER), "address"))
                .as("step 11d: at its address on that network").isEqualTo("192.0.2.10");
            FormSpec noImport = OperationPipeline.drawnInputForm(machineRequest(operator, machineForm(dnsName, hostId,
                Map.of("image", "images:alpine/3.22"), Map.of())));
            assertThat(nameServerStep(noImport).asksNothing()).as("step 11d: THE ASSERTION, no import, no step")
                .isTrue();
            assertThat(noImport.steps()).extracting(FormStep::id).as("step 11d: the wizard walks Where and Settings")
                .containsExactly("where", "settings");
            List<String> machineEntries = List.copyOf(PutOnline.PUT_MACHINE_ONLINE.input().form().entryNames());
            Violations forged = catchThrowableOfType(Violations.class, () -> OperationPipeline.validate(
                machineRequest(operator, machineForm(dnsName, hostId, Map.of("image", named.toString(),
                    ImageOrigin.SETTING, ImageOrigin.IMPORTED.key()), Map.of(GuestNameServerChoice.SETTING,
                    GuestNameServerChoice.SERVER.token(), StepDrawings.SHOWN_FIELD, GuestNameServerChoice.SETTING))),
                machineEntries));
            assertThat(forged.all()).extracting(Violation::path)
                .as("step 11d: THE ASSERTION, a card the step did not offer is refused on the step's choice")
                .contains(GuestNameServerChoice.SETTING);
            Violations unseen = catchThrowableOfType(Violations.class, () -> OperationPipeline.validate(
                machineRequest(operator, machineForm(dnsName, hostId, Map.of("image", named.toString(),
                    ImageOrigin.SETTING, ImageOrigin.IMPORTED.key()), Map.of(GuestNameServerChoice.SETTING,
                    GuestNameServerChoice.ROUTER.token()))), machineEntries));
            assertThat(unseen.all()).extracting(violation -> violation.message().key())
                .as("step 11d: answered before the step was shown").containsExactly("step_not_shown");
            OperationPipeline.validate(machineRequest(operator, machineForm(dnsName, hostId, Map.of("image",
                named.toString(), ImageOrigin.SETTING, ImageOrigin.IMPORTED.key()), Map.of(GuestNameServerChoice.SETTING,
                GuestNameServerChoice.ROUTER.token(), StepDrawings.SHOWN_FIELD, GuestNameServerChoice.SETTING))),
                machineEntries);
            // The JSON lane, as an assistant tool or an API posts the wizard's input, shows nothing: it is judged by the
            // drawn choices alone. The router is taken; this server, which answers this guest no names, is refused.
            Map<String, Object> importJson = machineJson(dnsName, hostId, Map.of("image", named.toString(),
                ImageOrigin.SETTING, ImageOrigin.IMPORTED.key()));
            importJson.put(GuestNameServerChoice.SETTING, GuestNameServerChoice.ROUTER.token());
            OperationPipeline.validate(machineJsonRequest(operator, importJson), machineEntries);
            importJson.put(GuestNameServerChoice.SETTING, GuestNameServerChoice.SERVER.token());
            Violations notDrawn = catchThrowableOfType(Violations.class, () -> OperationPipeline.validate(
                machineJsonRequest(operator, importJson), machineEntries));
            assertThat(notDrawn.all()).extracting(Violation::path, violation -> operator.text(violation.message()))
                .as("step 11d: THE ASSERTION, a JSON choice the step did not draw is refused in words")
                .containsExactly(tuple(GuestNameServerChoice.SETTING, "Choose one of the offered options"));
            // A container and a VM put online without an import: the settings the wizard asks are the kind's own, as
            // origin's derived entry asked them, but for the name server, which origin drew hidden unless the file
            // was imported and which a JSON caller now names on the step, never in the settings.
            Nested originSettings = (Nested) FieldFormEntryRegistry.INSTANCE.deriveEntry(InstanceModel.SETTINGS);
            Nested askedSettings = (Nested) Objects.requireNonNull(PutOnline.PUT_MACHINE_ONLINE.input().form()
                .findEntry(InstanceModel.SETTINGS.getName()));
            assertThat(askedSettings.resolveSubSpec(VmKind.ID.toString()).entryNames())
                .as("step 11d: THE ASSERTION, a VM is asked exactly origin's settings")
                .containsExactlyElementsOf(originSettings.resolveSubSpec(VmKind.ID.toString()).entryNames());
            List<String> originContainer = new ArrayList<>(originSettings.resolveSubSpec(
                SystemContainerKind.ID.toString()).entryNames());
            assertThat(originContainer).as("step 11d: origin's container settings held the name server")
                .contains(GuestNameServerChoice.SETTING);
            originContainer.remove(GuestNameServerChoice.SETTING);
            assertThat(askedSettings.resolveSubSpec(SystemContainerKind.ID.toString()).entryNames())
                .as("step 11d: THE ASSERTION, a container is asked origin's settings but the name server")
                .containsExactlyElementsOf(originContainer);
            Violations inSettings = catchThrowableOfType(Violations.class, () -> OperationPipeline.validate(
                machineJsonRequest(operator, machineJson(dnsName, hostId, Map.of("image", "images:alpine/3.22",
                    GuestNameServerChoice.SETTING, GuestNameServerChoice.LEAVE.token()))), machineEntries));
            assertThat(inSettings.all()).extracting(Violation::path, violation -> violation.message().key())
                .as("step 11d: THE ASSERTION, a JSON name server in a container's settings is refused as unknown")
                .contains(tuple(InstanceModel.SETTINGS.getName() + "." + GuestNameServerChoice.SETTING,
                    "unknown_field"));
            Files.delete(namedExport);
            HardDeletes.byId(Models.get(LocalNetworkModel.class), lan.get(LocalNetworkModel.ID));

            // 11e. The step drawn as every lane draws it, from answers and their caller: a host named by a caller who
            //      picks no hosts draws nothing and runs no command on it, and their post of the wizard, the step
            //      marked shown with a choice, is refused at admission before any command; a file is judged once in a
            //      wizard's walk however often the step is drawn again; a judge failing in a way it does not name draws
            //      nothing instead of failing the wizard, is kept for nothing and asked again on the next draw.
            FormSpec machineInput = PutOnline.PUT_MACHINE_ONLINE.input().form();
            StepDrawing drawing = Objects.requireNonNull(nameServerStep(machineInput).drawing());
            Path walked = Files.copy(named, area.resolve("walked.tar.gz"));
            Path failing = Files.copy(named, area.resolve("failing.tar.gz"));
            AtomicInteger commands = new AtomicInteger();
            AtomicInteger firstEntries = new AtomicInteger();
            HostShell.Shells beforeWalk = HostShell.SHELLS.installed();
            HostShell.Shells walkShells = HostShell.SHELLS.require();
            HostShell.SHELLS.install(row -> row != null && Objects.equals(row.get(HostModel.ID), hostId)
                ? counting(counting(walkShells.of(row), script -> true, commands, null),
                    script -> script.contains("base64 -w0"), firstEntries, failing.toString())
                : walkShells.of(row));
            try {
                AccessContext tenant = TestAccessContexts.withPermissions(HohenheimAccess.INSTANCES_CREATE.value());
                assertThat(drawing.draw(walkAnswers(machineInput, dnsName, hostId, walked, tenant)).asks())
                    .as("step 11e: THE ASSERTION, a host named by a caller who picks none draws nothing").isFalse();
                assertThat(commands).as("step 11e: and runs no command on it").hasValue(0);
                DomainRefusal tenantPost = catchThrowableOfType(DomainRefusal.class, () -> OperationPipeline.invoke(
                    machineRequest(tenant, machineForm(dnsName, hostId, Map.of("image", walked.toString(),
                        ImageOrigin.SETTING, ImageOrigin.IMPORTED.key()), Map.of(GuestNameServerChoice.SETTING,
                        GuestNameServerChoice.ROUTER.token(), StepDrawings.SHOWN_FIELD,
                        GuestNameServerChoice.SETTING)))));
                assertThat(tenantPost).as("step 11e: THE ASSERTION, their post choosing on the step is refused at"
                    + " admission, never a choice dropped").isNotNull().extracting(DomainRefusal::reason)
                    .isEqualTo(ZenitRefusalReason.FORBIDDEN);
                assertThat(commands).as("step 11e: THE ASSERTION, before any command on the host").hasValue(0);
                for (int draw = 1; draw <= 3; draw++) {
                    assertThat(drawing.draw(walkAnswers(machineInput, dnsName, hostId, walked, operator)).asks())
                        .as("step 11e: draw %d of the walk asks the name server", draw).isTrue();
                }
                assertThat(firstEntries).as("step 11e: THE ASSERTION, three draws judged the file once")
                    .hasValue(1);
                for (int draw = 1; draw <= 2; draw++) {
                    assertThat(drawing.draw(walkAnswers(machineInput, dnsName, hostId, failing, operator)).asks())
                        .as("step 11e: THE ASSERTION, draw %d over a judge failing unnamed draws nothing", draw)
                        .isFalse();
                }
                assertThat(firstEntries).as("step 11e: THE ASSERTION, a failed judge is kept for nothing: each draw"
                    + " asks again").hasValue(3);
            } finally {
                HostShell.SHELLS.restoreInstalled(beforeWalk);
            }
            assertThat(drawing.draw(walkAnswers(machineInput, dnsName, hostId, failing, operator)).asks())
                .as("step 11e: THE ASSERTION, once the server answers, the walk's next draw asks the step").isTrue();

            // 12. A principal who may not set a privileged container, nesting or a MAC address is refused each of
            //     them by name with the backup's value, before anything is uploaded or made.
            int uploadsBefore = daemon.imageUploads;
            int instancesBefore = daemon.instances.size();
            Map<String, Object> asked = new LinkedHashMap<>();
            asked.put("image", area.resolve("guest-104.tar.gz").toString());
            asked.put(ImageOrigin.SETTING, ImageOrigin.IMPORTED.key());
            Throwable refusedTenant = catchThrowable(() -> InstanceKinds.getHandler(SystemContainerKind.ID.toString())
                .takeOverImported(host, asked, TestAccessContexts.withPermissions(
                    HohenheimAccess.INSTANCES_CREATE.value())));
            assertThat(refusedTenant).as("step 12: refused in words").isInstanceOf(Violations.class);
            assertThat(((Violations) refusedTenant).all().stream().map(refusal -> operator.text(refusal.message()))
                .toList()).as("step 12: each setting named with the backup's value").containsExactly(
                    "The backup sets Run containers inside (nesting) to on; only an administrator may create a machine"
                        + " with that setting.",
                    "The backup sets MAC address to bc:24:11:5e:7a:01; only an administrator may create a machine with"
                        + " that setting.",
                    "The backup sets Privileged container to on; only an administrator may create a machine with that"
                        + " setting.");
            assertThat(daemon.imageUploads).as("step 12: nothing uploaded").isEqualTo(uploadsBefore);
            assertThat(daemon.instances).as("step 12: nothing made").hasSize(instancesBefore);

            // 13. The images store the file stages in has room for twice the file and a reserve, else the import is
            //     refused naming the store; an operator gives it a volume through server_set, which is refused in
            //     words while it cannot be made safely, judged again when it is resized, said with its repair when
            //     the daemon stops half-way, and given back only where the images fit; an upload that still fills
            //     the store is said as such. The installer spells the same volume names and size rule.
            Map<String, String> read = McpCalls.readLines(HostModel.MODEL_ID, hostId, operator);
            assertThat(read.get(IncusStores.Kind.IMAGES.argument())).as("step 13: no volume yet, said in the read")
                .startsWith("Incus keeps its images and imported machines on the server's own filesystem");
            String images = IncusStores.Kind.IMAGES.argument();
            assertThat(admin.call("server_set", Map.of("code", hostCode, images, "default-pool")).text())
                .as("step 13: no size").contains(images + " takes a pool of server '" + host + "'")
                .doesNotContain("default:");
            assertThat(admin.call("server_set", Map.of("code", hostCode, images, "default-pool:1")).text())
                .as("step 13: smaller than what the store holds and its reserve").contains("ask at least 2 GB");
            daemon.runningTasks.add("Downloading image");
            assertThat(admin.call("server_set", Map.of("code", hostCode, images, "default-pool:20")).text())
                .as("step 13: refused while the daemon runs a task")
                .contains("is running Downloading image now");
            daemon.runningTasks.clear();
            String busy = IncusStores.sharing(host, () -> admin.call("server_set", Map.of("code", hostCode,
                images, "default-pool:20")).text());
            assertThat(busy).as("step 13: refused while an import, a create from an image or a backup holds them")
                .contains("An import, a create from an image or a backup runs on server '" + host + "' now");
            McpHttpSession.Answer withName = admin.call("server_set", Map.of("code", hostCode, "name", host + "-x",
                images, "default-pool:1"));
            assertThat(withName.text()).as("step 13: a refused store refuses the whole call")
                .contains("ask at least");
            assertThat(String.valueOf((Object) Models.get(HostModel.class).findById(hostId).get(HostModel.NAME)))
                .as("step 13: the call's other settings were not written").isEqualTo(host);
            assertThat(daemon.customVolumes).as("step 13: nothing made while refused")
                .doesNotContainKey(IncusStores.Kind.IMAGES.volume());
            //     A move the daemon stops half-way (its store a link into the volume, its files in images.temp) is
            //     said with its repair, and refused again unchanged until root repaired it.
            Path daemonFolder = Path.of(IncusEndpoint.of(Models.get(HostModel.class).findById(hostId))
                .daemonDirectory());
            Path store = daemonFolder.resolve("images");
            Path temp = daemonFolder.resolve("images.temp");
            Files.createDirectories(store);
            daemon.failNextStoreMove = () -> {
                try {
                    Files.move(store, temp);
                    Files.createSymbolicLink(store, daemonFolder.resolve("storage-pools"));
                } catch (IOException unmade) {
                    throw new IllegalStateException(unmade);
                }
            };
            String half = admin.call("server_set", Map.of("code", hostCode, images, "default-pool:20")).text();
            assertThat(half).as("step 13: the half-way move said with its repair, the daemon's words left out")
                .contains("Server '" + host + "' stopped half-way moving its images and imported machines: " + store
                    + " is a link into " + daemonFolder.resolve("storage-pools") + " and the files are in " + temp)
                .contains("As root on the server: remove the link " + store + ", rename " + temp + " to " + store)
                .doesNotContain("rsync");
            assertThat(admin.call("server_set", Map.of("code", hostCode, images, "default-pool:20")).text())
                .as("step 13: asked again unrepaired, refused the same way").contains("stopped half-way");
            assertThat(daemon.serverConfig).as("step 13: nothing named").doesNotContainKey("storage.images_volume");
            Files.delete(store);
            Files.move(temp, store);
            McpHttpSession.Answer given = admin.call("server_set", Map.of("code", hostCode, images,
                "default-pool:20"));
            assertThat(given.error()).as("step 13: repaired, given the volume the failed move made: " + given.text())
                .isFalse();
            assertThat(daemon.customVolumes.get("hohenheim-images")).as("step 13: the volume, sized")
                .containsEntry("config", Map.of("size", "20GiB"));
            assertThat(daemon.serverConfig).as("step 13: the daemon names it")
                .containsEntry("storage.images_volume", "default-pool/hohenheim-images");
            Files.delete(store);
            Files.createSymbolicLink(store, daemonFolder.resolve("storage-pools"));
            assertThat(McpCalls.readLines(HostModel.MODEL_ID, hostId, operator).get(images))
                .as("step 13: the read says the volume and its room")
                .isEqualTo("Incus keeps its images and imported machines on volume default-pool/hohenheim-images;"
                    + " 20 GB free of 20 GB");
            //     A resize is judged as a move is: never under what it holds and its reserve, never past its pool.
            daemon.volumeUsedBytes.put("default-pool/hohenheim-images", 5 * GIB);
            assertThat(admin.call("server_set", Map.of("code", hostCode, images, "default-pool:6")).text())
                .as("step 13: resized under its content and reserve").contains("ask at least 7 GB");
            assertThat(admin.call("server_set", Map.of("code", hostCode, images, "default-pool:200")).text())
                .as("step 13: resized past its pool").contains("Storage pool default-pool on server '" + host
                    + "' has 100 GB free, less than the 195 GB the volume asked may grow by there");
            assertThat(daemon.customVolumes.get("hohenheim-images")).as("step 13: still its size")
                .containsEntry("config", Map.of("size", "20GiB"));
            Path third = HostFixtures.vzdump(area.resolve("third.tar.gz"), "./etc/vzdump/pct.conf", "arch: amd64\n");
            daemon.volumeUsedBytes.put("default-pool/hohenheim-images", 19 * GIB);
            Microcopy noStore = InstancePlacement.createRefusalOn(hostId, InstanceKinds.getHandler(
                SystemContainerKind.ID.toString()), null, Map.<String, Object>of("image", third.toString(),
                ImageOrigin.SETTING, ImageOrigin.IMPORTED.key()), false);
            assertThat(noStore == null ? null : operator.text(noStore))
                .as("step 13: the store's room refuses the import, naming the store and the way out")
                .startsWith("The image store of server '" + host + "' is volume hohenheim-images on storage pool"
                    + " default-pool")
                .contains(", with 1 GB free;")
                .contains("Give the server an images volume on a pool with room (incus_images_volume=<pool>:<GB>");
            daemon.volumeUsedBytes.put("default-pool/hohenheim-images", 0L);
            daemon.fillStoreOnNextUpload = true;
            Throwable filledStore = catchThrowable(() -> containers.create(spec("imp-store", third, 9010).build()));
            assertThat(DeployFailure.of(filledStore)).as("step 13: a store that fills up is said as such")
                .isEqualTo(DeployFailure.IMPORT_STORE_FULL);
            assertThat(operator.text(DeployFailure.reasonOf(filledStore))).as("step 13: naming the store")
                .startsWith("the image store of the server (volume hohenheim-images on storage pool default-pool")
                .contains("filled up while it took in the imported file, before any pool was touched. No image of"
                    + " it was left on the server, which Hohenheim checked.");
            assertThat(daemon.instances).as("step 13: no instance left").doesNotContainKey("imp-store");
            assertThat(daemon.importedImages).as("step 13: no image left").isEmpty();
            //     Given back only where the images and the reserve fit; the volume goes once it reads empty.
            daemon.volumeUsedBytes.put("default-pool/hohenheim-images", 1L << 50);
            assertThat(admin.call("server_set", Map.of("code", hostCode, images, "")).text())
                .as("step 13: no room where the images go back").contains("where its images and imported machines"
                    + " would go back")
                .contains("so they stay on volume default-pool/hohenheim-images");
            assertThat(daemon.serverConfig).as("step 13: still named")
                .containsEntry("storage.images_volume", "default-pool/hohenheim-images");
            daemon.volumeUsedBytes.put("default-pool/hohenheim-images", 0L);
            daemon.busyStoreUnsets = 1;
            daemon.staleUsedReads = 3;
            daemon.staleUsedBytes = 64L << 20;
            McpHttpSession.Answer back = admin.call("server_set", Map.of("code", hostCode, images, ""));
            assertThat(back.error()).as("step 13: given back: " + back.text()).isFalse();
            assertThat(daemon.serverConfig).as("step 13: the second unset ended what the first could not")
                .doesNotContainKey("storage.images_volume");
            assertThat(daemon.customVolumes).as("step 13: its volume removed once it read empty").isEmpty();
            Files.delete(store);
            Files.createDirectories(store);
            //     The backups store moves only while the daemon keeps no backup, which Hohenheim cannot measure.
            String backups = IncusStores.Kind.BACKUPS.argument();
            daemon.instances.put("imp-kept", new LinkedHashMap<>(Map.of("name", "imp-kept", "type", "container",
                "backups", List.of(Map.of("name", "hib-1")))));
            assertThat(admin.call("server_set", Map.of("code", hostCode, backups, "default-pool:5")).text())
                .as("step 13: a kept backup refuses the backups store's move")
                .contains("keeps 1 backups in its backups store now (imp-kept/hib-1)");
            daemon.instances.remove("imp-kept");
            assertThat(daemon.customVolumes).as("step 13: no backups volume made").isEmpty();

            // 14. Room is judged per filesystem: a store folder on the filesystem of the import's pool counts the
            //     file and its reserve against that pool once more; one on another filesystem does not. The pool's
            //     folder is made a link to another filesystem to show the second.
            daemon.poolTotalBytes = 100 * GIB;
            daemon.poolUsedBytes = 99 * GIB;
            assertThat(createRefusal(hostId, VmKind.ID.toString(), disk.toString(), null))
                .as("step 14: a store on the pool's filesystem, 1 GB free for the file, its reserve and 4 KB of data")
                .isEqualTo("import_no_room");
            Path elsewhere = Files.createTempDirectory("imp-pool");
            Files.createDirectories(daemonFolder.resolve("storage-pools"));
            Path poolFolder = Files.createSymbolicLink(daemonFolder.resolve("storage-pools/default-pool"), elsewhere);
            try {
                assertThat(createRefusal(hostId, VmKind.ID.toString(), disk.toString(), null))
                    .as("step 14: a store on another filesystem than the pool's, the same 1 GB").isNull();

                // 15. The pool must hold the data a file holds, never the disk it declares; with the store on another
                //     filesystem the pool's 1 MB is the data's alone. A disk holding 2 MB is refused by its create
                //     naming both sizes (a backup's data its deploy judges, step 16); one declaring far more than the
                //     room but holding less is admitted, and its create and its deploy say the declared disk as a
                //     warning, a backup's create saying that its deploy measures the data first. One table of files.
                daemon.poolUsedBytes = daemon.poolTotalBytes - (1L << 20);
                for (Room row : List.of(
                        new Room(VmKind.ID.toString(), "app_vm_set", fullDisk, "8 GB", "import_no_room", null),
                        new Room(SystemContainerKind.ID.toString(), "app_system_container_set", bigBackup, "110 GB",
                            null, "Its deploy measures the data it holds first and imports it only if that fits"),
                        new Room(VmKind.ID.toString(), "app_vm_set", disk, "8 GB", null,
                            "It holds "))) {
                    String step = "step 15 (" + row.file().getFileName() + ")";
                    Microcopy verdict = InstancePlacement.createRefusalOn(hostId, InstanceKinds.getHandler(row.kind()),
                        null, Map.<String, Object>of("image", row.file().toString(), ImageOrigin.SETTING,
                            ImageOrigin.IMPORTED.key()), false);
                    assertThat(verdict == null ? null : verdict.key()).as(step + ": the create's verdict")
                        .isEqualTo(row.refused());
                    if (verdict != null) {
                        assertThat(operator.text(verdict)).as(step + ": refused naming the data and the declared disk")
                            .startsWith("Storage pool default-pool on server '" + host + "' has 1 MB free, and"
                                + " importing " + row.file() + " needs at least ")
                            .endsWith(" of it for the data its machine holds (it declares a disk of " + row.declared()
                                + ").");
                        continue;
                    }
                    McpHttpSession.Answer made = admin.call(row.tool(), Map.of("name", "imp-declared-"
                        + McpCalls.letters(), "host", hostCode, "image", row.file().toString(), "image_origin",
                        ImageOrigin.IMPORTED.key(), "memory_limit_mb", 512, "cpu_limit", 1));
                    assertThat(made.error()).as(step + ": made: " + made.text()).isFalse();
                    apps.add(McpCalls.keyOf(InstanceModel.MODEL_ID, McpCalls.codeIn(made.text(), "AP")));
                    assertThat(List.of(made.text().split("\n"))).as(step + ": the create says the declared disk")
                        .anySatisfy(line -> assertThat(line).startsWith("Room: " + row.file() + " declares a disk of "
                                + row.declared() + ", more than the 1 MB storage pool default-pool on server '" + host
                                + "' has free. " + row.holds())
                            .endsWith("; the machine can still grow past the room its pool has."));
                }

                // 15b. A qcow2 disk is judged by what qemu-img reads it unpacks to, never by its file's blocks alone:
                //      a compressed disk takes more once made (measured on Daystrom 2026-12-07: 363 MB of file, 760
                //      MiB made, 767 MiB measured). Unpacking past the pool's room is refused naming that data, a
                //      disk qemu-img cannot read is refused in its words, and a server without qemu-img judges the
                //      file's blocks, admitted with a warning naming the program.
                Path compressed = qcow2(area.resolve("compressed.qcow2"), 8 * GIB);
                Map<String, Object> compressedSettings = Map.of("image", compressed.toString(), ImageOrigin.SETTING,
                    ImageOrigin.IMPORTED.key());
                unpacked.put(compressed.toString(), new HostShell.Result(0,
                    "{\n    \"bitmaps\": 0,\n    \"required\": 2097152,\n    \"fully-allocated\": 8590065664\n}"));
                Microcopy grown = InstancePlacement.createRefusalOn(hostId, InstanceKinds.getHandler(
                    VmKind.ID.toString()), null, compressedSettings, false);
                assertThat(grown == null ? null : grown.key()).as("step 15b: unpacking past the pool's 1 MB")
                    .isEqualTo("import_no_room");
                assertThat(Objects.requireNonNull(grown).args().asMap()).as("step 15b: naming what it unpacks to")
                    .containsEntry("data", 2097152L);
                unpacked.put(compressed.toString(), new HostShell.Result(1,
                    "qemu-img: Could not open '" + compressed + "': Image is not in qcow2 format"));
                Microcopy unreadable = InstancePlacement.createRefusalOn(hostId, InstanceKinds.getHandler(
                    VmKind.ID.toString()), null, compressedSettings, false);
                assertThat(unreadable == null ? null : operator.text(unreadable)).as("step 15b: unreadable")
                    .isEqualTo("qemu-img on server '" + host + "' could not read what the disk in " + compressed
                        + " unpacks to, so it is not imported: qemu-img: Could not open '" + compressed + "': Image is"
                        + " not in qcow2 format");
                // An answer that is no JSON, or whose required is no whole number above zero, is no measure.
                for (String odd : List.of("warning: \"required\": 4096", "{\"required\": -4096}", "{\"required\": 0}",
                        "{\"required\": 1.5}", "{\"required\": \"4096\" , \"x\": [}", "{\"fully-allocated\": 4096}")) {
                    unpacked.put(compressed.toString(), new HostShell.Result(0, odd));
                    Microcopy oddRefusal = InstancePlacement.createRefusalOn(hostId, InstanceKinds.getHandler(
                        VmKind.ID.toString()), null, compressedSettings, false);
                    assertThat(oddRefusal == null ? null : oddRefusal.key()).as("step 15b: THE ASSERTION, %s", odd)
                        .isEqualTo("import_disk_unreadable");
                }
                unpacked.put(compressed.toString(), new HostShell.Result(0, "noqemuimg"));
                McpHttpSession.Answer unmeasured = admin.call("app_vm_set", Map.of("name", "imp-unmeasured-"
                    + McpCalls.letters(), "host", hostCode, "image", compressed.toString(), "image_origin",
                    ImageOrigin.IMPORTED.key(), "memory_limit_mb", 512, "cpu_limit", 1));
                assertThat(unmeasured.error()).as("step 15b: admitted without qemu-img: " + unmeasured.text())
                    .isFalse();
                apps.add(McpCalls.keyOf(InstanceModel.MODEL_ID, McpCalls.codeIn(unmeasured.text(), "AP")));
                assertThat(List.of(unmeasured.text().split("\n"))).as("step 15b: with the program named")
                    .anySatisfy(line -> assertThat(line).contains("qemu-img is not installed on").contains(
                        "so the room the disk in " + compressed + " unpacks to is not read before it is copied"));
                unpacked.remove(compressed.toString());
                OperationTold.Told<Boolean> deployed = OperationTold.around(() -> {
                    try {
                        containers.create(spec("imp-declared", bigBackup, 9011).build());
                    } catch (IOException failed) {
                        throw new UncheckedIOException(failed);
                    }
                    return daemon.instances.containsKey("imp-declared");
                });
                assertThat(deployed.value()).as("step 15: the deploy makes the machine declaring 110 GB").isTrue();
                assertThat(deployed.told()).as("step 15: and says the declared disk again, its data measured")
                    .singleElement().satisfies(line -> assertThat(operator.text(line)).startsWith("Room: " + bigBackup
                        + " declares a disk of 110 GB, more than the 1 MB storage pool default-pool").contains(
                        ". It holds "));

                // 16. A backup's data is read through by its deploy alone, which runs in no transaction, never by its
                //     create, which judges inside its write transaction: the create of a backup holding 2 MB beside
                //     the pool's 1 MB commits without reading it through, its deploy reads it once and refuses in the
                //     pool's words before anything is uploaded, the next deploy reads it no more, and once the pool
                //     has room the deploy makes the machine still without reading it again.
                HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
                HostShell.Shells real = HostShell.SHELLS.require();
                AtomicInteger measures = new AtomicInteger();
                HostShell.SHELLS.install(row -> row != null && Objects.equals(row.get(HostModel.ID), hostId)
                    ? counting(real.of(row), script -> script.contains("tar -t --totals"), measures, null)
                    : real.of(row));
                try {
                    McpHttpSession.Answer made = admin.call("app_system_container_set", Map.of("name",
                        "imp-measured-" + McpCalls.letters(), "host", hostCode, "image", fullBackup.toString(),
                        "image_origin", ImageOrigin.IMPORTED.key(), "memory_limit_mb", 512, "cpu_limit", 1));
                    assertThat(made.error()).as("step 16: the create commits: " + made.text()).isFalse();
                    apps.add(McpCalls.keyOf(InstanceModel.MODEL_ID, McpCalls.codeIn(made.text(), "AP")));
                    assertThat(measures.get()).as("step 16: the create read no backup through").isZero();
                    int uploadsMeasured = daemon.imageUploads;
                    InstanceSpec measured = spec("imp-measured", fullBackup, 9014).build();
                    Throwable refused = catchThrowable(() -> containers.create(measured));
                    assertThat(refused).as("step 16: the deploy refuses in the pool's words").isInstanceOf(
                        Violations.class);
                    assertThat(operator.text(((Violations) refused).all().get(0).message()))
                        .as("step 16: naming the data and the declared disk")
                        .startsWith("Storage pool default-pool on server '" + host + "' has 1 MB free, and importing "
                            + fullBackup + " needs at least ")
                        .endsWith(" of it for the data its machine holds (it declares a disk of 2 GB).");
                    assertThat(measures.get()).as("step 16: the deploy read it through once").isEqualTo(1);
                    assertThat(keyOf(catchThrowable(() -> containers.create(measured))))
                        .as("step 16: the next deploy refuses the same").isEqualTo("import_no_room");
                    assertThat(measures.get()).as("step 16: and reads it no more").isEqualTo(1);
                    assertThat(daemon.imageUploads).as("step 16: nothing uploaded").isEqualTo(uploadsMeasured);
                    daemon.poolUsedBytes = 0;
                    containers.create(measured);
                    assertThat(daemon.instances).as("step 16: with room, made").containsKey("imp-measured");
                    assertThat(measures.get()).as("step 16: still read through once").isEqualTo(1);
                } finally {
                    HostShell.SHELLS.restoreInstalled(shellsBefore);
                }
            } finally {
                Files.delete(poolFolder);
                Files.delete(elsewhere);
                daemon.poolUsedBytes = 0;
            }

            // 17. An images store on the filesystem of the control database admits an import with a warning, at the
            //     create and again at the deploy, naming the store and the way out: the file's staging writes slow
            //     every read and write of Hohenheim's own database while it streams (IncusStores.stagingWarning says
            //     what was measured), yet a server of one filesystem must still import. The store is made a link
            //     beside the database.
            Path database = Objects.requireNonNull(HohenheimDatabase.sqliteFile(HohenheimDatabase.resolution().url()),
                "the class database is a SQLite file").toAbsolutePath().normalize();
            Path near = database.getParent();
            while (!Files.isDirectory(near)) {
                near = near.getParent();
            }
            Path beside = Files.createTempDirectory(near, "imp-controller-store");
            Files.delete(store);
            Files.createSymbolicLink(store, beside);
            try {
                String slower = "While it imports: the image store of server '" + host + "' is the filesystem of "
                    + store + ", which holds Hohenheim's own database too. " + third + " is staged there twice over"
                    + " as it streams in, and Hohenheim's own reads and writes on that filesystem wait behind those"
                    + " writes, so its pages and assistant calls slow down until the import ends. An images volume"
                    + " on a pool on another filesystem (incus_images_volume=<pool>:<GB> on the server) keeps them"
                    + " answering.";
                McpHttpSession.Answer made = admin.call("app_system_container_set", Map.of("name", "imp-beside-"
                    + McpCalls.letters(), "host", hostCode, "image", third.toString(), "image_origin",
                    ImageOrigin.IMPORTED.key(), "memory_limit_mb", 512, "cpu_limit", 1));
                assertThat(made.error()).as("step 17: the create admits it: " + made.text()).isFalse();
                apps.add(McpCalls.keyOf(InstanceModel.MODEL_ID, McpCalls.codeIn(made.text(), "AP")));
                assertThat(List.of(made.text().split("\n"))).as("step 17: the create says the warning")
                    .contains(slower);
                OperationTold.Told<Boolean> deployed = OperationTold.around(() -> {
                    try {
                        containers.create(spec("imp-beside", third, 9012).build());
                    } catch (IOException failed) {
                        throw new UncheckedIOException(failed);
                    }
                    return daemon.instances.containsKey("imp-beside");
                });
                assertThat(deployed.value()).as("step 17: the deploy makes the machine").isTrue();
                assertThat(deployed.told().stream().map(line -> operator.text(line)).toList())
                    .as("step 17: and says the warning again").containsExactly(slower);

                // 17b. A guest's export into a backups store on that filesystem says the same of itself, as the
                //      daemon writes the guest's whole data there before it is read off (W2, 2026-12-07: exports
                //      were judged for the store's room alone). It is judged and said ONCE for the whole export,
                //      naming the app by its name and code, and the export itself says nothing.
                Path backupsStore = daemonFolder.resolve("backups");
                Path backupsBeside = Files.createTempDirectory(near, "imp-controller-backups");
                Files.deleteIfExists(backupsStore);
                Files.createSymbolicLink(backupsStore, backupsBeside);
                Path exported = Files.createTempFile("imp-export", ".tar");
                try {
                    Row besideApp = Objects.requireNonNull(Models.get(InstanceModel.class).findById(apps.getLast()));
                    String besideCode = McpCalls.code(InstanceModel.MODEL_ID, apps.getLast(), operator);
                    Microcopy judged = containers.judgeExportRoom(spec("imp-beside", third, 9012).build(),
                        InstanceBackups.exportSubject(besideApp));
                    assertThat(judged == null ? null : operator.text(judged))
                        .as("step 17b: THE ASSERTION, said once, naming the app").isEqualTo("While it exports: the"
                            + " backups store of server '" + host + "' is the filesystem of " + backupsStore + ", which"
                            + " holds Hohenheim's own database too. " + InstanceModel.nameOf(besideApp) + " ("
                            + besideCode + ") is written there whole before it is read off, and Hohenheim's own reads"
                            + " and writes on that filesystem wait behind those writes, so its pages and assistant"
                            + " calls slow down until the export ends. A backups volume on a pool on another"
                            + " filesystem (incus_backups_volume=<pool>:<GB> on the server) keeps them answering.");
                    OperationTold.Told<Long> export = OperationTold.around(() -> {
                        try {
                            return containers.exportBackup(spec("imp-beside", third, 9012).build(), exported, GIB,
                                false);
                        } catch (IOException failed) {
                            throw new UncheckedIOException(failed);
                        }
                    });
                    assertThat(export.value()).as("step 17b: the export is written").isPositive();
                    assertThat(export.told()).as("step 17b: and says it no second time").isEmpty();
                } finally {
                    Files.delete(exported);
                    Files.delete(backupsStore);
                    Files.delete(backupsBeside);
                    Files.createDirectories(backupsStore);
                }
            } finally {
                Files.delete(store);
                Files.delete(beside);
                Files.createDirectories(store);
            }

            // 18. An import in flight holds nothing Hohenheim's reads need: while the daemon holds the upload part-way,
            //     the server's stores held for it, an assistant's read of the server and its list of apps each answer
            //     within the bound, and a move of the store is refused as an import runs; released, the machine is
            //     made and its image deleted.
            FakeIncusTransport.UploadHold hold = FakeIncusTransport.UploadHold.armed();
            daemon.holdNextUpload = hold;
            Path held = HostFixtures.vzdump(area.resolve("held.tar.gz"), "./etc/vzdump/pct.conf", "arch: amd64\n");
            Runnable importing = ExecutionContext.wrap(() -> {
                try {
                    containers.create(spec("imp-held", held, 9013).build());
                } catch (IOException failed) {
                    throw new UncheckedIOException(failed);
                }
            });
            CompletableFuture<Boolean> imported = ThreadWaits.started("imp-held-import", new AtomicReference<>(),
                () -> {
                    importing.run();
                    return true;
                });
            try {
                ThreadWaits.await(hold.reached(), Duration.ofSeconds(30), "step 18: the upload under way");
                for (Map.Entry<String, Map<String, Object>> reading : List.of(
                        Map.entry("read", Map.<String, Object>of("codes", List.of(hostCode))),
                        Map.entry("list", Map.<String, Object>of("kind", "app")))) {
                    Now.Stopwatch took = Now.stopwatch();
                    McpHttpSession.Answer answer = admin.call(reading.getKey(), reading.getValue());
                    assertThat(Duration.ofNanos(took.elapsedNanos())).as("step 18: %s answers while the upload is"
                        + " held", reading.getKey()).isLessThan(READ_BOUND);
                    assertThat(answer.error()).as("step 18: %s: %s", reading.getKey(), answer.text()).isFalse();
                }
                assertThat(admin.call("server_set", Map.of("code", hostCode, images, "default-pool:20")).text())
                    .as("step 18: the import holds the server's stores").contains("An import, a create from an image"
                        + " or a backup runs on server '" + host + "' now");
                assertThat(daemon.instances).as("step 18: not made while the upload is held")
                    .doesNotContainKey("imp-held");
            } finally {
                hold.release().countDown();
            }
            assertThat(imported.get(1, TimeUnit.MINUTES)).as("step 18: the import ends").isTrue();
            assertThat(daemon.instances).as("step 18: the machine is made").containsKey("imp-held");
            assertThat(daemon.importedImages).as("step 18: its image deleted").isEmpty();
            String installer = Files.readString(HostFixtures.INSTALLER);
            assertThat(List.of(IncusStores.Kind.IMAGES.volume(), IncusStores.Kind.BACKUPS.volume(),
                IncusStores.Kind.IMAGES.key(), IncusStores.Kind.BACKUPS.key()))
                .as("step 13: the installer's volume names and keys")
                .containsExactly("hohenheim-images", "hohenheim-backups", "storage.images_volume",
                    "storage.backups_volume");
            assertThat(installer).as("step 13: the installer spells the same rule").contains(
                "for images_kind in images backups", "images_key=\"storage.${images_kind}_volume\"",
                "images_volume=\"hohenheim-$images_kind\"", "\"size=${INCUS_IMAGES_GB}GiB\"",
                "''|0*|*[!0-9]*) fail \"--incus-images-volume takes whole gigabytes");
            // 19. A machine named by a shared folder's code and a path inside it (step 1b) is made from that file,
            //     read where the folder lies on the machine.
            int folderUploads = daemon.imageUploads;
            containers.create(InstanceSpec.builder("imp-folder", folderFile, ResourceLimits.none(),
                    new ContainerHardening.Profile("fake", List.of()), OwnerLabels.of(InstanceModel.MODEL_ID, 9020))
                .imageOrigin(ImageOrigin.IMPORTED).build());
            assertThat(daemon.imageUploads).as("step 19: uploaded once").isEqualTo(folderUploads + 1);
            assertThat(daemon.lastRootfs).as("step 19: THE ASSERTION, the folder's file byte for byte")
                .isEqualTo(Files.readAllBytes(inFolder));
            assertThat(daemon.instances).as("step 19: the machine is made").containsKey("imp-folder");

            // 20. A Windows guest's import, as its form and tool hold it, tells the daemon its system: the made
            //     machine's definition carries image.os=Windows beside its Secure Boot, its tablet and its TPM, its
            //     root disk on NVMe (standard hardware). The same import stating no system writes no image.os.
            //     Red before W1: a Windows guest was made without it, its clock an hour off (daystrom 2026-12-16).
            Map<String, Object> windows = new LinkedHashMap<>();
            windows.put("image", disk.toString());
            windows.put(ImageOrigin.SETTING, ImageOrigin.IMPORTED.key());
            windows.put("secure_boot", true);
            windows.put("tpm", true);
            windows.put(GuestDrivers.SETTING, GuestDrivers.STANDARD.token());
            windows.put(GuestSystem.SETTING, GuestSystem.WINDOWS.token());
            InstanceSpec windowsSpec = new VmKind().specFor(9021, windows);
            vms.create(windowsSpec);
            @SuppressWarnings("unchecked")
            Map<String, Object> windowsMade = (Map<String, Object>) daemon.instances.get(windowsSpec.handle());
            assertThat(windowsMade.get("config")).as("step 20: THE ASSERTION, a Windows guest's definition")
                .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("image.os", "Windows").containsEntry("security.secureboot", "true")
                .containsEntry("raw.qemu.conf", "[device \"hoh_tablet\"]\ndriver = \"usb-tablet\"\n"
                    + "bus = \"qemu_usb.0\"\n");
            assertThat(windowsMade.get("devices")).as("step 20: its TPM, and its root disk on NVMe")
                .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("hohtpm", Map.of("type", "tpm", "path", "/dev/tpm0"))
                .extractingByKey("root").asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("io.bus", "nvme");
            windows.remove(GuestSystem.SETTING);
            InstanceSpec unstatedSpec = new VmKind().specFor(9022, windows);
            vms.create(unstatedSpec);
            assertThat(configOf(daemon, unstatedSpec.handle())).as("step 20: a guest stating no system")
                .doesNotContainKey("image.os").containsEntry("security.secureboot", "true");
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsAtStart);
            socket.close();
            undo.forEach(Runnable::run);
            apps.forEach(app -> HardDeletes.byId(Models.get(InstanceModel.class), app));
            HardDeletes.byId(Models.get(StorageAreaModel.class), otherAreaId);
            HardDeletes.byId(Models.get(HostModel.class), otherId);
            HardDeletes.byId(Models.get(StorageAreaModel.class), areaId);
            HardDeletes.byId(Models.get(HostModel.class), hostId);
        }
    }

    /**
     * One container backup as GNU tar writes it, judged as a deploy judges it: its pct.conf stored whole, or as a GNU
     * sparse member of a PAX archive in each sparse format tar writes (as vzdump does whenever tar finds a hole), is
     * read by its real name with its holes as zeros; a backup whose first member is another file, a sparse one too,
     * is refused naming that member by its real name.
     *
     * @param row      the row's name
     * @param options  GNU tar's format options
     * @param first    the member packed first
     * @param sparse   whether the archive holds a GNU sparse member
     * @param refusal  the refusal's key, null for an admitted backup
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("backupsAsTarWritesThem")
    void aBackupIsReadAsTarWroteIt(@NonNull String row, @NonNull String options, @NonNull String first,
                                   boolean sparse, @Nullable String refusal) throws Exception {
        String host = "imp-tar-" + McpCalls.letters();
        int hostId = HostFixtures.admittedIncusHost(host);
        Path area = Files.createTempDirectory("imp-tar-area").toRealPath();
        int areaId = HostFixtures.plantArea(hostId, "imports", area.toString(), HostFixtures.btrfs());
        try (FakeIncusSocket socket = FakeIncusSocket.start(Files.createTempDirectory(Path.of("/dev/shm"),
                "imp-tar-incus"))) {
            Row server = Models.get(HostModel.class).findById(hostId);
            server.set(HostModel.MODE, HostModel.MODE_LOCAL);
            server.set(HostModel.INCUS_URL, socket.url());
            Models.get(HostModel.class).save(server);
            // Each file holds a hole of whole blocks; pct.conf's lies past its own section, which no read of a
            // configuration goes beyond.
            HostShell.Result made = HostShell.SHELLS.require().of(null).run("set -e; cd "
                + HostShell.quote(area.toString()) + "; mkdir -p tree/etc/vzdump"
                + "; printf 'arch: amd64\\nhostname: sparse-guest\\nmemory: 256\\n[vzdump]\\n'"
                + " > tree/etc/vzdump/pct.conf"
                + "; printf 'notes\\n' > tree/etc/notes"
                + "; for f in tree/etc/vzdump/pct.conf tree/etc/notes; do truncate -s 20000 $f; echo x >> $f; done"
                + "; tar -C tree " + options + " -cf - ./" + first + " ./etc | gzip > backup.tar.gz"
                + "; if gzip -dc backup.tar.gz | grep -aq GNU.sparse; then echo sparse; else echo whole; fi", 60);
            assertThat(made.text().trim()).as(row + ": GNU tar wrote it so (" + made.text() + ")")
                .isEqualTo(sparse ? "sparse" : "whole");
            String backup = area.resolve("backup.tar.gz").toString();
            IncusMachineImport lane = IncusMachineImport.on(host, new IncusClient(socket.daemon),
                IncusWorkloadType.CONTAINER);
            if (refusal == null) {
                IncusMachineImport.Source judged = lane.judgeWhole(backup, null, null);
                assertThat(Objects.requireNonNull(judged.config(), "a backup's configuration").text())
                    .as(row + ": THE ASSERTION, its configuration read").contains("hostname: sparse-guest",
                        "memory: 256");
            } else {
                Violations refused = catchThrowableOfType(Violations.class, () -> lane.judgeWhole(backup, null,
                    null));
                assertThat((Object) refused).as(row + ": refused in words").isNotNull();
                Microcopy words = refused.all().get(0).message();
                assertThat(List.of(words.key(), arg(words, "found"))).as(row + ": THE ASSERTION, naming the member"
                    + " it found by its real name").containsExactly(refusal, "./" + first);
            }
        } finally {
            HardDeletes.byId(Models.get(StorageAreaModel.class), areaId);
            HardDeletes.byId(Models.get(HostModel.class), hostId);
        }
    }

    /** @return the backups as GNU tar writes them: row, tar's options, the first member, sparse, the refusal */
    static @NonNull Stream<Arguments> backupsAsTarWritesThem() {
        String config = "etc/vzdump/pct.conf";
        return Stream.of(
            Arguments.of("plain GNU tar", "--format=gnu", config, false, null),
            Arguments.of("PAX, GNU sparse 0.0", "--format=pax --sparse --sparse-version=0.0", config, true, null),
            Arguments.of("PAX, GNU sparse 0.1", "--format=pax --sparse --sparse-version=0.1", config, true, null),
            Arguments.of("PAX, GNU sparse 1.0", "--format=pax --sparse --sparse-version=1.0", config, true, null),
            Arguments.of("PAX, GNU sparse 1.0, another file first", "--format=pax --sparse --sparse-version=1.0",
                "etc/notes", true, "import_not_vzdump"));
    }

    /** Asserts that the daemon holds no instance named {@code handle}, no custom volume and no imported image. */
    private static void assertNothingLeft(@NonNull FakeIncusTransport daemon, @NonNull String handle,
                                          @NonNull String step) {
        assertThat(daemon.instances).as(step + ": no instance left").doesNotContainKey(handle);
        assertThat(daemon.customVolumes).as(step + ": no volume left").isEmpty();
        assertThat(daemon.importedImages).as(step + ": no image left").isEmpty();
    }

    /**
     * @param which  the scripts counted into {@code counted}
     * @param failOn a file whose counted scripts fail as no shell answer does, null for none
     * @return {@code real}, counting each run of a script {@code which} takes
     */
    private static @NonNull HostShell counting(@NonNull HostShell real, @NonNull Predicate<String> which,
                                               @NonNull AtomicInteger counted, @Nullable String failOn) {
        return new HostShell() {
            @Override
            public HostShell.@NonNull Result run(@NonNull String script, long timeoutSeconds) {
                if (which.test(script)) {
                    counted.incrementAndGet();
                    if (failOn != null && script.contains(failOn)) {
                        throw new IllegalArgumentException("the shell broke reading " + failOn);
                    }
                }
                return real.run(script, timeoutSeconds);
            }

            @Override
            public @Nullable RunningProcess start(@NonNull String script, @NonNull Duration timeout) {
                return real.start(script, timeout);
            }

            @Override
            public boolean elevated() {
                return real.elevated();
            }
        };
    }

    /**
     * @return {@code real}, answering each {@code qemu-img measure} of a file from {@code answers}, else as an
     *         uncompressed disk: its own size; and the read of the server's routes and addresses from
     *         {@code answers}' {@code /proc/net/route} once a step put one there
     */
    private static @NonNull HostShell qemuImg(@NonNull HostShell real, @NonNull Map<String, HostShell.Result> answers) {
        return new HostShell() {
            @Override
            public HostShell.@NonNull Result run(@NonNull String script, long timeoutSeconds) {
                Matcher measured = MEASURED_FILE.matcher(script);
                HostShell.Result kernel = answers.get("/proc/net/route");
                if (kernel != null && script.contains("/proc/net/route")) {
                    return kernel;
                }
                if (!measured.find()) {
                    return real.run(script, timeoutSeconds);
                }
                String file = measured.group(1).replace("'\\''", "'");
                HostShell.Result answer = answers.get(file);
                if (answer != null) {
                    return answer;
                }
                try {
                    return new HostShell.Result(0, "{\n    \"required\": " + Files.size(Path.of(file)) + "\n}");
                } catch (IOException unread) {
                    return new HostShell.Result(1, "qemu-img: Could not open '" + file + "': " + unread);
                }
            }

            @Override
            public @Nullable RunningProcess start(@NonNull String script, @NonNull Duration timeout) {
                return real.start(script, timeout);
            }

            @Override
            public boolean elevated() {
                return real.elevated();
            }
        };
    }

    /**
     * One configuration of the table: what a backup carries, what the create gives itself, and what the app holds,
     * its machine's definition holds (null: no such key) and the create and the read say afterwards.
     */
    private record Imported(@NonNull String name, @NonNull String config, @NonNull Map<String, Object> given,
                            @NonNull Map<String, String> settings, @NonNull Map<String, Object> definition,
                            @NonNull String mac, @NonNull List<String> lines) {
    }

    /**
     * One file of the room table: the kind and tool that make its machine, the disk it declares in words, the key of
     * the create's refusal (null: admitted with a warning) and what that warning says of the data it holds.
     */
    private record Room(@NonNull String kind, @NonNull String tool, @NonNull Path file, @NonNull String declared,
                        @Nullable String refused, @Nullable String holds) {
    }

    /** @return a stored setting as text, a number without a trailing fraction of zeros */
    private static @Nullable String plain(@Nullable Object value) {
        return value instanceof Number number
            ? new BigDecimal(String.valueOf(number)).stripTrailingZeros().toPlainString()
            : value == null ? null : String.valueOf(value);
    }

    /** @return the daemon's stored config of {@code handle}, made writable in place */
    @SuppressWarnings("unchecked")
    private static @NonNull Map<String, Object> configOf(@NonNull FakeIncusTransport daemon, @NonNull String handle) {
        Map<String, Object> stored = daemon.instances.get(handle);
        Map<String, Object> config = new LinkedHashMap<>((Map<String, Object>) stored.get("config"));
        stored.put("config", config);
        return config;
    }

    /** @return the key of the create's host verdict for an imported machine of this kind and file */
    private static @Nullable String createRefusal(int hostId, @NonNull String kind, @NonNull String file,
                                                  @Nullable Integer rootDiskGb) {
        return createRefusal(hostId, kind, file, rootDiskGb, null);
    }

    /** @return {@link #createRefusal(int, String, String, Integer)} for a machine naming its storage pool */
    private static @Nullable String createRefusal(int hostId, @NonNull String kind, @NonNull String file,
                                                  @Nullable Integer rootDiskGb, @Nullable String pool) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", file);
        settings.put(ImageOrigin.SETTING, ImageOrigin.IMPORTED.key());
        if (rootDiskGb != null) {
            settings.put("root_disk_gb", rootDiskGb);
        }
        if (pool != null) {
            settings.put(GuestStoragePool.SETTING, pool);
        }
        Microcopy refusal = InstancePlacement.createRefusalOn(hostId, InstanceKinds.getHandler(kind), null, settings,
            false);
        return refusal == null ? null : refusal.key();
    }

    private static InstanceSpec.@NonNull Builder spec(@NonNull String handle, @NonNull Path file, int owner) {
        return InstanceSpec.builder(handle, file.toString(), ResourceLimits.none(),
                new ContainerHardening.Profile("fake", List.of()), OwnerLabels.of(InstanceModel.MODEL_ID, owner))
            .imageOrigin(ImageOrigin.IMPORTED);
    }

    /** @return a shared folder an operator made on that area of the server, its id kept in {@code made} */
    private static @NonNull Row folder(int serverId, int areaId, @NonNull String name, @NonNull List<Integer> made) {
        Row folder = Models.get(SharedFolderModel.class).createEmptyRow();
        folder.set(SharedFolderModel.SERVER_ID, serverId);
        folder.set(SharedFolderModel.AREA_ID, areaId);
        folder.set(SharedFolderModel.NAME, name);
        Models.get(SharedFolderModel.class).save(folder);
        made.add(folder.get(SharedFolderModel.ID));
        return folder;
    }

    /** Work against a daemon, which may fail as its calls do. */
    @FunctionalInterface
    private interface DaemonWork {
        Object run() throws IOException;
    }

    /** @return what the work told its caller, in the reader's words */
    private static @NonNull List<String> toldBy(@NonNull AccessContext reader, @NonNull DaemonWork work) {
        OperationTold.Told<Object> told = OperationTold.around(() -> {
            try {
                return work.run();
            } catch (IOException failed) {
                throw new UncheckedIOException(failed);
            }
        });
        return told.told().stream().map(reader::text).toList();
    }

    /** @return a qcow2 header declaring a disk of {@code virtualBytes} */
    private static @NonNull Path qcow2(@NonNull Path file, long virtualBytes) throws IOException {
        return qcow2(file, virtualBytes, new byte[0]);
    }

    /** @return {@link #qcow2(Path, long)} followed by {@code data}, which the file allocates */
    private static @NonNull Path qcow2(@NonNull Path file, long virtualBytes, byte @NonNull [] data)
            throws IOException {
        return qcow2(file, virtualBytes, 0, 0, data);
    }

    /**
     * @param backing      header bytes 8 to 19: a backing file's offset (high 64 bits of the value shifted by 32)
     *                     and length (its low 32), zero for none
     * @param incompatible the version 3 header's incompatible feature bits
     * @return a qcow2 header declaring a disk of {@code virtualBytes}, followed by {@code data}
     */
    private static @NonNull Path qcow2(@NonNull Path file, long virtualBytes, long backing, long incompatible,
                                       byte @NonNull [] data) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(512 + data.length);
        header.put(new byte[] {'Q', 'F', 'I', (byte) 0xfb}).putInt(3).putLong(backing >>> 32)
            .putInt((int) backing).putInt(16).putLong(virtualBytes);
        header.putLong(72, incompatible);
        header.position(512);
        header.put(data);
        return Files.write(file, header.array());
    }

    private static @Nullable String keyOf(@Nullable Throwable thrown) {
        assertThat(thrown).as("refused in words").isInstanceOf(Violations.class);
        return ((Violations) thrown).all().get(0).message().key();
    }

    /** @return the machine wizard's whole post: Where, the kind's settings, then the extra fields given */
    private static @NonNull Map<String, Object> machineForm(@NonNull String name, int hostId,
                                                            @NonNull Map<String, Object> settings,
                                                            @NonNull Map<String, Object> more) {
        Map<String, Object> form = new LinkedHashMap<>();
        form.put(InstanceModel.NAME.getName(), name);
        form.put("hostId", String.valueOf(hostId));
        form.put(InstanceModel.KIND.getName(), SystemContainerKind.ID.toString());
        form.put(InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(settings));
        form.putAll(more);
        return form;
    }

    /** @return the machine wizard's operation request over that post, as its page posts it */
    private static @NonNull OperationRequest<Void, PutOnline.Machine, Integer> machineRequest(
            @NonNull AccessContext operator, @NonNull Map<String, Object> form) {
        return OperationRequest.of(PutOnline.PUT_MACHINE_ONLINE, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
            .formInBody(form);
    }

    /** @return the machine wizard's input as a JSON caller sends it: the Where answers and the kind's settings */
    private static @NonNull Map<String, Object> machineJson(@NonNull String name, int hostId,
                                                            @NonNull Map<String, Object> settings) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put(InstanceModel.NAME.getName(), name);
        json.put(InstanceTemplateOperations.HOST_ID.getName(), hostId);
        json.put(InstanceModel.KIND.getName(), SystemContainerKind.ID.toString());
        json.put(InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(settings));
        return json;
    }

    /** @return the machine wizard's operation request over that JSON, as a tool or an API sends it */
    private static @NonNull OperationRequest<Void, PutOnline.Machine, Integer> machineJsonRequest(
            @NonNull AccessContext caller, @NonNull Map<String, Object> json) {
        return OperationRequest.of(PutOnline.PUT_MACHINE_ONLINE, CmsPlacementSurface.ADMIN_ACTION).caller(caller)
            .json(json);
    }

    /** @return the answers the name server step is drawn from: a Linux container importing {@code file} */
    private static @NonNull StepAnswers walkAnswers(@NonNull FormSpec form, @NonNull String name, int hostId,
                                                    @NonNull Path file, @NonNull AccessContext caller) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(InstanceTemplateOperations.NAME.getName(), name);
        values.put(InstanceTemplateOperations.HOST_ID.getName(), hostId);
        values.put(InstanceModel.KIND.getName(), SystemContainerKind.ID.toString());
        values.put(InstanceModel.SETTINGS.getName(), Map.of("image", file.toString(), ImageOrigin.SETTING,
            ImageOrigin.IMPORTED.key()));
        return StepAnswers.of(form, values, null, caller);
    }

    private static @NonNull FormStep nameServerStep(@NonNull FormSpec drawn) {
        return drawn.declaredSteps().stream().filter(step -> step.id().equals(GuestNameServerChoice.SETTING))
            .findFirst().orElseThrow();
    }

    /** @return the choices the drawn name server step offers, in its cards' order */
    private static @NonNull List<Object> cards(@NonNull FormSpec drawn) {
        return offered(drawn).stream().map(FieldOption::value).map(Object.class::cast).toList();
    }

    private static @NonNull Microcopy cardWords(@NonNull FormSpec drawn, @NonNull GuestNameServerChoice choice) {
        return Objects.requireNonNull(offered(drawn).stream().filter(card -> choice.token().equals(card.value()))
            .findFirst().orElseThrow().description());
    }

    private static @NonNull List<? extends FieldOption<?>> offered(@NonNull FormSpec drawn) {
        return ((Select<?>) Objects.requireNonNull(drawn.findEntry(GuestNameServerChoice.SETTING))).options()
            .resolve(null);
    }

    private static @NonNull String arg(@NonNull Microcopy words, @NonNull String name) {
        return String.valueOf(words.args().get(name));
    }

    private static @NonNull ProgressSink recording(@NonNull List<Double> told) {
        return new ProgressSink() {
            @Override
            public void reportProgress(double fraction) {
                told.add(fraction);
            }

            @Override
            public void reportProgress(double fraction, @Nullable String message) {
                told.add(fraction);
            }

            @Override
            public void reportProgressMessage(@NonNull String message) {
            }

            @Override
            public void addProgressParts(int parts) {
            }

            @Override
            public void reportProgressPart() {
            }
        };
    }
}
