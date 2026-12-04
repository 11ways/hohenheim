package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstancePlacement;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusMachineImport;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A machine imported from a file on its server, through the create's host verdict and the Incus driver over a fake
 * daemon: every broken or foreign file refused in words before the daemon hears of it, a Proxmox container backup
 * and a qcow2 disk uploaded as they are with their progress told, the transient image deleted after the create, a
 * made machine never read from its file again nor ever deleted by a deploy, and an import that fails or loses its
 * answer leaving no image, volume or instance the daemon did not finish.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class ImportedMachineTest extends HohenheimHttpTestBase {

    private static final long GIB = 1L << 30;

    @Test
    void aMachineIsImportedFromAFileOnItsServerOrRefusedBeforeAnythingExists() throws Exception {
        String host = "imp-host-" + McpCalls.letters();
        int hostId = HostFixtures.admittedIncusHost(host);
        FakeIncusSocket socket = FakeIncusSocket.start();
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
        try {
            Path backup = vzdump(area.resolve("guest.tar.gz"), "./etc/vzdump/pct.conf", "arch: amd64\n");
            Path foreignTar = vzdump(area.resolve("other.tar.gz"), "./etc/hostname", "guest\n");
            Path bigBackup = vzdump(area.resolve("big.tar.gz"), "./etc/vzdump/pct.conf",
                "rootfs: local-lvm:vm-101-disk-0,size=80G\nmp0: local-lvm:vm-101-disk-1,mp=/srv,backup=1,size=30G\n"
                    + "mp1: local-lvm:vm-101-disk-2,mp=/tmp/scratch,size=500G\n[vzdump]\nrootfs: x,size=900G\n");
            Path disk = qcow2(area.resolve("disk.qcow2"), 8 * GIB);
            Path poolSized = qcow2(area.resolve("pool.qcow2"), 100 * GIB);
            Path negative = qcow2(area.resolve("negative.qcow2"), -1L);
            Path zero = qcow2(area.resolve("zero.qcow2"), 0);
            Path huge = qcow2(area.resolve("huge.qcow2"), 1024 * GIB);
            Path raw = Files.write(area.resolve("disk.raw"), new byte[4096]);
            Path away = qcow2(outside.resolve("away.qcow2"), 8 * GIB);
            Path link = Files.createSymbolicLink(area.resolve("link.qcow2"), away);

            // 1. The create's host verdict refuses every broken or foreign file in words, reading only the file's
            //    head through the server's own shell; a good file is admitted. A path with a control character is
            //    refused before the server is asked, and a server that cannot be asked refuses rather than admits.
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), area + "/guest\n.tar.gz", null))
                .as("step 1: a path holding a line break").isEqualTo("import_source_control_character");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), away.toString(), null))
                .as("step 1: a file outside every storage area").isEqualTo("import_source_outside_area");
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
            assertThat(createRefusal(hostId, VmKind.ID.toString(), disk.toString(), 4))
                .as("step 1: a disk bigger than the declared root disk").isEqualTo("import_disk_larger_than_root");
            assertThat(createRefusal(hostId, VmKind.ID.toString(), poolSized.toString(), null))
                .as("step 1: a disk the server's pool has no room for").isEqualTo("import_no_room");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), bigBackup.toString(), null))
                .as("step 1: a backup whose stated root and backed-up mount point outgrow the pool")
                .isEqualTo("import_no_room");
            // The import meets the one pool gate (IncusPools): a pool the server does not hold is refused naming the
            // ones it does, and the room judged is the named pool's own.
            assertThat(createRefusal(hostId, VmKind.ID.toString(), disk.toString(), null, "nvme"))
                .as("step 1: a pool the server does not hold").isEqualTo("storage_pool_unknown");
            daemon.secondPoolUsedBytes = 46 * GIB;
            assertThat(createRefusal(hostId, VmKind.ID.toString(), disk.toString(), null,
                FakeIncusTransport.SECOND_POOL)).as("step 1: a disk the named pool has no room for")
                .isEqualTo("import_no_room");
            daemon.secondPoolUsedBytes = 0;
            assertThat(createRefusal(hostId, VmKind.ID.toString(), disk.toString(), null,
                FakeIncusTransport.SECOND_POOL)).as("step 1: the same disk with room on the named pool").isNull();
            assertThat(createRefusal(otherId, VmKind.ID.toString(), disk.toString(), null))
                .as("step 1: a server whose daemon cannot be asked").isEqualTo("image_unjudged");
            assertThat(createRefusal(hostId, SystemContainerKind.ID.toString(), backup.toString(), null))
                .as("step 1: a Proxmox container backup is admitted").isNull();
            assertThat(createRefusal(hostId, VmKind.ID.toString(), disk.toString(), null))
                .as("step 1: a qcow2 disk is admitted").isNull();
            assertThat(daemon.imageUploads + daemon.instances.size()).as("step 1: nothing uploaded or made")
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

            // 5. A disk the pool has no room for is refused by the driver too, before anything is uploaded.
            daemon.poolTotalBytes = 8 * GIB;
            Throwable full = catchThrowable(() -> vms.create(spec("imp-huge", disk, 9003).build()));
            assertThat(keyOf(full)).as("step 5: no room in the pool").isEqualTo("import_no_room");
            assertThat(daemon.imageUploads).as("step 5: nothing uploaded").isEqualTo(2);
            assertThat(daemon.instances).as("step 5: nothing made").doesNotContainKey("imp-huge");
            daemon.poolTotalBytes = 100 * GIB;

            // 6. A create that cannot unpack the file, or runs out of room in the pool unpacking it (the daemon's
            //    words recorded on Incus 7.3), leaves no image, volume or instance, and says which in words.
            Path second = vzdump(area.resolve("second.tar.gz"), "./etc/vzdump/pct.conf", "arch: amd64\n");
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
        } finally {
            socket.close();
            HardDeletes.byId(Models.get(StorageAreaModel.class), otherAreaId);
            HardDeletes.byId(Models.get(HostModel.class), otherId);
            HardDeletes.byId(Models.get(StorageAreaModel.class), areaId);
            HardDeletes.byId(Models.get(HostModel.class), hostId);
        }
    }

    /** Asserts that the daemon holds no instance named {@code handle}, no custom volume and no imported image. */
    private static void assertNothingLeft(@NonNull FakeIncusTransport daemon, @NonNull String handle,
                                          @NonNull String step) {
        assertThat(daemon.instances).as(step + ": no instance left").doesNotContainKey(handle);
        assertThat(daemon.customVolumes).as(step + ": no volume left").isEmpty();
        assertThat(daemon.importedImages).as(step + ": no image left").isEmpty();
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

    /** @return a gzip tar in the vzdump shape whose first entry is {@code first}, holding {@code firstBody} */
    private static @NonNull Path vzdump(@NonNull Path file, @NonNull String first, @NonNull String firstBody)
            throws IOException {
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
            Tar.Writer tar = new Tar.Writer(out, Tar.Ownerships.AS_ON_DISK);
            for (String name : List.of(first, "./etc/hostname")) {
                byte[] body = (name.equals(first) ? firstBody : name + "\n").getBytes(StandardCharsets.UTF_8);
                tar.addFile(name, body.length, 0644, 0, new ByteArrayInputStream(body));
            }
            byte[] note = "hi\n".getBytes(StandardCharsets.UTF_8);
            tar.addFile("./home/alice/note", note.length, 0644, 0, new ByteArrayInputStream(note),
                new Tar.Owner(1000, 1000));
            tar.finish();
        }
        return file;
    }

    /** @return a qcow2 header declaring a disk of {@code virtualBytes} */
    private static @NonNull Path qcow2(@NonNull Path file, long virtualBytes) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(512);
        header.put(new byte[] {'Q', 'F', 'I', (byte) 0xfb}).putInt(3).putLong(0).putInt(0).putInt(16)
            .putLong(virtualBytes);
        return Files.write(file, header.array());
    }

    private static @Nullable String keyOf(@Nullable Throwable thrown) {
        assertThat(thrown).as("refused in words").isInstanceOf(Violations.class);
        return ((Violations) thrown).all().get(0).message().key();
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
