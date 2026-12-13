package be.elevenways.hohenheim.test.backup;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.storage.sftp.server.SftpStorageAdapter;
import be.elevenways.zenit.storage.sftp.server.SftpStorageProblem;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveRemoteHost;
import be.elevenways.hohenheim.test.instance.TestWorkloads;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.protoblast.common.util.Cleanups;
import be.elevenways.protoblast.common.util.Closeables;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The guarantee no single machine could meet: an instance backup exported to
 * a target on a GENUINELY DIFFERENT machine, verified there, and restored FROM there.
 *
 * The source instance runs on this workstation's daemon; the artifact's only home is
 * the remote host from {@link LiveRemoteHost}. The proof that it really left this
 * machine is not the target object's own word: the committed artifact is re-hashed BY
 * THE REMOTE, listed by an independent ssh exchange that also reports the remote's
 * {@code uname -n}, and the restore reads the bytes back across the wire before
 * anything is created locally.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class LiveOffHostBackupTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final Path SOCKET = Path.of(DockerClient.DEFAULT_SOCKET);

    private static SqlDatasource datasource;
    private static LiveRemoteHost remote;
    private static PrivateNetns netns;
    private static Path workRoot;
    private static String previousSnapshotPath;
    private static String previousStagingPath;
    private static String previousDataPath;
    private static String previousVolumeRoot;
    private static Path volumeRoot;
    /** An independent ssh lane to the remote, never through the backup target. */
    private static LiveRemoteHost.Shell shell;
    private static int remoteServerId;

    /** The host record the backup target points at. */
    private static final String REMOTE_HOST_NAME = "offhost-backup-host";

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveRemoteHost.requireAvailable();

        // ONE database per test class: the controller identity (and therefore every
        // daemon resource name) resolves through the CURRENT datasource, and a Db scope
        // is thread-local -- so a second, unregistered database would hand any
        // thread-hopping work a different controller's token than the records came from.
        datasource = APP.database();

        workRoot = Files.createTempDirectory("hohenheim-offhost-backup");
        previousSnapshotPath = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Backup.SNAPSHOT_PATH);
        previousStagingPath = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Backup.STAGING_PATH);
        previousDataPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        previousVolumeRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.SNAPSHOT_PATH,
            workRoot.resolve("snapshots").toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH,
            workRoot.resolve("staging").toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH,
            workRoot.resolve("controller-data").toString());
        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(
            workRoot.resolve("test-keyring.keys")));

        shell = remote.verifiedShell();
        // The destination is an ENROLLED HOST, walked through the real ceremony: enrol,
        // scan, and confirm the digest the operator recorded out of band. Nothing here
        // pastes a key line into a backup target -- there is nowhere left to paste one.
        Db.run(datasource, () -> {
            Row host = remote.enrol(REMOTE_HOST_NAME);
            HostKeys.ScanResult scan = HostKeys.scanAndPin(host);
            assertThat(scan.fingerprint())
                .as("setup: the scanned key is the one the operator read on the host itself")
                .isEqualTo(remote.fingerprint());
            HostKeys.confirm(Models.get(HostModel.class).findByName(REMOTE_HOST_NAME));
            remoteServerId = Models.get(HostModel.class)
                .findByName(REMOTE_HOST_NAME).get(HostModel.ID);
        });

        netns = PrivateNetns.installEnforcing();
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (workRoot == null) {
            return;
        }
        Closeables.closeAll(List.<AutoCloseable>of(
            () -> {
                if (shell != null) {
                    shell.removeBackupDirectory();
                }
            },
            () -> PrivateNetns.uninstall(netns),
            LiveOffHostBackupTest::restoreSettings,
            LiveOffHostBackupTest::removeEmptyVolumeRoot,
            () -> deleteTree(workRoot)));
    }

    private static void restoreSettings() {
        FieldEncryption.installKeyring(null);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.SNAPSHOT_PATH,
            previousSnapshotPath);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH,
            previousStagingPath);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH,
            previousDataPath);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, previousVolumeRoot);
    }

    private static void removeEmptyVolumeRoot() throws IOException {
        // The product removes the subvolumes and their owner directories. Never walk a surviving mount.
        if (volumeRoot != null) {
            Files.deleteIfExists(volumeRoot.resolve(VolumeOperations.SNAPSHOT_DIRECTORY));
            Files.delete(volumeRoot);
        }
    }

    /**
     * Export to the other machine, prove the artifact is THERE and nowhere here, then
     * restore a new instance from it.
     */
    @Test
    void anInstanceBacksUpToAnotherMachineAndRestoresFromIt() throws IOException {
        DockerClient docker = new DockerClient();
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        LiveLane.requireImage(docker, TestImages.ALPINE);
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: the instance tier refuses to deploy unprotected");

        // The JVM temp directory can be tmpfs. Keep real volumes in a private, worker-owned directory on disk.
        Path parent = Path.of(System.getProperty("hohenheim.live.local.volumeParent", "build")).toRealPath();
        volumeRoot = Files.createTempDirectory(parent, "hohenheim-offhost-volumes-");
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, volumeRoot.toString());
        Db.run(datasource, () -> {
            // Measured, not only admitted: the restore in step 6 places a new instance, and placement refuses a host
            // whose capacity is unproven (host_capacity_unproven, run 1960).
            HostFixtures.makeLocalPlaceable(4096);
            LiveLane.requireLocalVolumeRoot();

            // 1. A configured SSH target pointing at the ENROLLED host record for the
            //    OTHER machine, whose pin an operator confirmed out of band in setUp.
            String remoteBase = run(shell::createBackupDirectory);
            Row targetRow = Models.get(BackupTargetModel.class).createEmptyRow();
            targetRow.set(BackupTargetModel.NAME, "offhost");
            targetRow.set(BackupTargetModel.KIND, "hohenheim:ssh");
            targetRow.set(BackupTargetModel.SETTINGS, Map.of(
                "server", HostModel.registryKeyOf(remoteServerId),
                "path", remoteBase));
            Models.get(BackupTargetModel.class).save(targetRow);
            assertThat((String) Models.get(HostModel.class).findById(remoteServerId)
                    .get(HostModel.ADMISSION))
                .as("step 1: the destination is a STORAGE host -- never admitted for"
                    + " placement, and it does not need to be")
                .isEqualTo(HostModel.ADMISSION_BLOCKED);
            StorageAdapter target = BackupStorages.of(targetRow);
            run(() -> {
                BackupStorages.requireUsable(target);
                return null;
            });
            assertThat(run(shell::backupFiles))
                .as("step 1: the SFTP check removed its probe from the provisioned directory").isEmpty();

            int id = instanceRecord("offhost-source", alpineSettings());
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.BACKUP_TARGET_ID,
                    (Integer) targetRow.get(BackupTargetModel.ID))
                .updateAll();
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            Cleanups instances = new Cleanups();
            instances.add(() -> service.destroyWithData(id));
            try {
                // 2. Deploy the source instance locally and plant a marker in its volume.
                service.deploy(id);
                run(() -> exec(docker, handle, "echo off-host-precious > /data/marker"));

                // 3. Back it up. Completion means the REMOTE re-hashed the committed
                //    artifact and agreed with what we uploaded -- the product's own
                //    honesty rule, now spanning two machines.
                int backupId = backups.backupNow(id);
                Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
                assertThat((String) backup.get(InstanceBackupModel.STATUS))
                    .as("step 3: the backup row is complete")
                    .isEqualTo(InstanceBackupModel.STATUS_COMPLETE);
                String key = backup.get(InstanceBackupModel.REMOTE_KEY);
                String recordedSha = backup.get(InstanceBackupModel.SHA256);
                assertThat(recordedSha).as("step 3: with a remote-computed sha256")
                    .matches("[0-9a-f]{64}");
                assertThat(service.liveStatus(id).state())
                    .as("step 3: and the source instance runs again after the cold capture")
                    .isEqualTo(ContainerState.RUNNING);

                // 4. The artifact is on the OTHER machine. This exchange is independent
                //    of the target object: its own ssh, its own sha256sum, and it names
                //    the host it ran on, which is not this one.
                String remoteFile = remoteBase + "/" + key;
                String[] answer = run(() -> shell.exec("uname -n; sha256sum -b "
                    + HostShell.quote(remoteFile) + " | cut -d' ' -f1; stat -c %s "
                    + HostShell.quote(remoteFile))).split("\\s+");
                assertThat(answer[0])
                    .as("step 4: the artifact lives on a machine that is not this one")
                    .isNotEqualTo(LiveRemoteHost.localHostname());
                assertThat(answer[1])
                    .as("step 4: and its bytes there hash to what the row recorded")
                    .isEqualTo(recordedSha);
                assertThat(Long.parseLong(answer[2]))
                    .as("step 4: with real bytes, not an empty committed name")
                    .isGreaterThan(0L);
                assertThat(run(shell::backupFiles))
                    .as("step 4: only the committed archive, no staging debris").isEqualTo(key);

                // 5. Nothing of the artifact is left on this machine: staging is empty,
                //    so the restore below can only come across the wire.
                assertThat(run(() -> archivesUnder(workRoot.resolve("staging"))))
                    .as("step 5: no local copy of the archive remains").isEmpty();

                // 6. Restore to a NEW instance, reading the bytes back from the other
                //    machine and re-verifying them before anything is created.
                int newId = backups.restoreToNew(backupId, "offhost-clone",
                    Models.get(InstanceModel.class).findById(id).get(InstanceModel.HOST_ID)).instanceId();
                String newHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, newId);
                assertThat(newId).as("step 6: the restore produced a NEW instance")
                    .isNotEqualTo(id);
                instances.add(() -> service.destroyWithData(newId));
                Row restored = Models.get(InstanceModel.class).findById(newId);
                assertThat((String) restored.get(InstanceModel.STATUS))
                    .as("step 6: which is running").isEqualTo(InstanceModel.STATUS_RUNNING);
                assertThat(run(() -> exec(docker, newHandle, "cat /data/marker")))
                    .as("step 6: with the volume data that crossed the wire twice")
                    .isEqualTo("off-host-precious");

                // 7. The destination host's pin no longer matches what the real machine
                //    offers -- a substituted host, as far as anything here can tell. The
                //    exchange must die at verification, and exists() must say so by
                //    RAISING. Answering "absent" for a host it never reached is the
                //    retention sweep deleting a row whose artifact is fine.
                HostModel serverModel = Models.get(HostModel.class);
                Row destination = serverModel.findById(remoteServerId);
                String realPin = destination.get(HostModel.HOST_KEY);
                destination.set(HostModel.HOST_KEY, run(
                    LiveOffHostBackupTest::foreignHostKeyLine));
                serverModel.save(destination);
                // The pin change released the storage opened on the old one; resolving again reads the new pin.
                SftpStorageAdapter changed = (SftpStorageAdapter) BackupStorages.of(targetRow);
                assertThat(changed.presentedHostKey()).isNull();
                assertThat(catchThrowable(() -> BackupStorages.exists(changed, key)))
                    .as("step 7: an exchange with an untrusted server never answers absent")
                    .isInstanceOf(BackupStorages.Failure.class).hasNoCause();
                assertThat(changed.presentedHostKey() != null)
                    .as("step 7: that exists exchange itself encountered an unpinned key").isTrue();
                assertThat(catchThrowable(() -> BackupStorages.requireUsable(changed)))
                    .as("step 7: the exact trust refusal, without the key or endpoint")
                    .isInstanceOfSatisfying(BackupStorages.Failure.class, failure ->
                        assertThat(failure.words()).isEqualTo(SftpStorageProblem.HOST_KEY_UNKNOWN.copy()));

                // 7b. QUARANTINE, against the real machine: with the true pin back in
                //     place but an offered key on record, the destination is refused by
                //     NAME before a single byte is exchanged.
                destination.set(HostModel.HOST_KEY, realPin);
                destination.set(HostModel.HOST_KEY_OFFERED, "ssh-ed25519 AAAAsomethingelse");
                serverModel.save(destination);
                assertThat(catchThrowable(() -> BackupStorages.of(targetRow)))
                    .as("step 7b: a quarantined destination host is refused by name")
                    .isInstanceOfSatisfying(Violations.class, violations ->
                        assertThat(violations.all()).anySatisfy(violation ->
                            assertThat(violation.message().key()).isEqualTo("host_quarantined")));
                destination.set(HostModel.HOST_KEY_OFFERED, null);
                serverModel.save(destination);

                // 8. exists() answers about the REMOTE, and delete really removes it
                //    there -- a retention sweep acts on this answer.
                assertThat(run(() -> BackupStorages.exists(BackupStorages.of(targetRow), key)))
                    .as("step 8: the target reports the remote artifact present").isTrue();
                backups.delete(backupId);
                assertThat(run(() -> shell.exec("test -f " + HostShell.quote(remoteFile)
                    + " && echo YES || echo NO")))
                    .as("step 8: and deleting the backup removed it FROM THE REMOTE")
                    .isEqualTo("NO");
                assertThat(run(() -> BackupStorages.exists(BackupStorages.of(targetRow), key)))
                    .as("step 8: which the target now reports as absent").isFalse();
            } catch (Throwable failed) {
                // A missing volume privilege can refuse both deployment and removal. Keep the first refusal.
                try {
                    instances.runReversed();
                } catch (Throwable cleanupFailed) {
                    failed.addSuppressed(cleanupFailed);
                }
                throw failed;
            }
            instances.runReversed();
        });
    }

    // -- plumbing -------------------------------------------------------------

    /** A freshly minted, genuinely valid ed25519 public key that is NOT the host's. */
    private static String foreignHostKeyLine() throws IOException {
        Path directory = Files.createTempDirectory("hohenheim-offhost-decoy");
        try {
            Path key = directory.resolve("decoy");
            ProcessOutcome minted = Subprocess.of("ssh-keygen", "-q", "-t", "ed25519",
                "-N", "", "-C", "decoy", "-f", key.toString())
                .mergeStderr().timeout(Duration.ofSeconds(30)).runChecked();
            if (!minted.succeeded()) {
                throw new IOException("ssh-keygen did not produce a decoy key: " + minted.describe());
            }
            return HostKeys.keyLineOf(Files.readString(directory.resolve("decoy.pub"),
                StandardCharsets.UTF_8));
        } finally {
            deleteTree(directory);
        }
    }

    private static List<Path> archivesUnder(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (var walk = Files.walk(root)) {
            List<Path> found = new ArrayList<>();
            walk.filter(path -> path.getFileName().toString().endsWith(".hib"))
                .forEach(found::add);
            return found;
        }
    }

    private static int instanceRecord(String name, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, TestWorkloads.DOCKER_KIND);
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        TestWorkloads.declareVolumes(id, Map.of("data", "/data"));
        return id;
    }

    private static Map<String, Object> alpineSettings() {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", TestImages.ALPINE);
        settings.put("command", TestImages.IDLE_UNTIL_STOPPED_LINE);
        settings.put("container_port", 8080);
        return settings;
    }

    private static String exec(DockerClient docker, String handle, String command)
            throws IOException {
        DockerClient.ExecResult result = docker.exec(handle, List.of("sh", "-c", command));
        assertThat(result.exitCode())
            .as("exec '" + command + "' succeeds (stderr: " + result.stderr() + ")")
            .isEqualTo(0);
        return result.stdout().trim();
    }

    private interface ThrowingSupplier<T> {
        T get() throws IOException;
    }

    private static <T> T run(ThrowingSupplier<T> supplier) {
        try {
            return supplier.get();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (var walk = Files.walk(root)) {
            List<Path> paths = new ArrayList<>(walk.toList());
            for (int index = paths.size() - 1; index >= 0; index--) {
                Files.deleteIfExists(paths.get(index));
            }
        }
    }
}
