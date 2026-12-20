package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.QuotaCount;
import be.elevenways.hohenheim.server.runtime.IncusRootDiskCount;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.RootDisk;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRunModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.common.task.record.RunStatus;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Snapshots, backups and the in-place restore of a whole machine (its failure undone included, and its restart in the
 * middle put back at boot) ON THE INCUS DRIVER, against the real remote
 * daemon: a DEBIAN system container with a nightly snapshot schedule executed through
 * the real chain runner, a native snapshot-restore round trip (replace, not merge,
 * proven with in-container data over the host's own CLI), an off-host backup exported
 * and restored to a genuinely NEW instance with manifest/config/data intact, a
 * corrupted artifact refused before anything exists, and an interrupted upload that
 * leaves nothing a restore would accept.
 *
 * OFF-HOST is genuine here without a third machine: the instance runs on the REMOTE
 * Incus host and the filesystem target lives on this controller -- a directory on a
 * separate control-plane host, the stated floor for a different failure domain
 * (unlike the Docker suite, whose instances share this machine and whose off-host
 * clause needs LiveOffHostBackupTest).
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class IncusSnapshotBackupLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String HOST = "live-incus-snap";

    /** The gate names DEBIAN; the daemon caches the image after the first pull. */
    private static final String IMAGE = "debian/13";

    /**
     * Random bytes a guest's backup holds beside its own (about 460 MB): together clearly over a 1 GiB root, and
     * under a 2 GiB one with the room to start.
     */
    private static final long FILLER_BYTES = 768L * 1024 * 1024;

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String enrolledFingerprint;
    private static Path workRoot;
    private static String previousSnapshotPath;
    private static String previousStagingPath;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();

        // ONE database per test class: the controller identity (and therefore every
        // daemon resource name) resolves through the CURRENT datasource, and a Db scope
        // is thread-local -- so a second, unregistered database would hand any
        // thread-hopping work a different controller's token than the records came from.
        datasource = APP.database();

        workRoot = Files.createTempDirectory("hohenheim-incus-backup-test");
        previousSnapshotPath = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Backup.SNAPSHOT_PATH);
        previousStagingPath = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Backup.STAGING_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.SNAPSHOT_PATH,
            workRoot.resolve("snapshots").toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH,
            workRoot.resolve("staging").toString());
        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(
            workRoot.resolve("test-keyring.keys")));

        Db.run(datasource, () -> enrolledFingerprint =
            remote.enrollThroughProduct(HOST, "hohenheim-live-snapshot"));
    }

    @AfterAll
    static void tearDown() {
        if (remote != null) {
            System.out.println("=== cleanup: shared objects -> "
                + remote.releaseControllerSharedObjects());
            System.out.println("=== cleanup: authorized_keys -> "
                + remote.releaseAuthorizedKeys());
        }
        if (remote != null && enrolledFingerprint != null) {
            try {
                remote.removeTrustEntry(enrolledFingerprint);
            } catch (IOException ignored) {
                // nothing enrolled, nothing to remove
            }
        }
        FieldEncryption.installKeyring(null);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.SNAPSHOT_PATH,
            previousSnapshotPath);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH,
            previousStagingPath);
        deleteRecursively(workRoot);
    }

    private static int instanceRecord(String name) {
        Row host = Models.get(HostModel.class).findByName(HOST);
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", IMAGE);
        settings.put("memory_limit_mb", 256);
        settings.put("environment_variables", Map.of("GAME_TOKEN", "s3cret-token"));
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:system_container");
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, host.get(HostModel.ID));
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    @Test
    void nightlyScheduleSnapshotRestoreOffHostBackupAndBothRefusalsOnIncus() {
        Db.run(datasource, () -> {
            int id = instanceRecord("incus-gate");
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            InstanceService service = new InstanceService();
            InstanceSnapshots snapshots = new InstanceSnapshots();
            InstanceBackups backups = new InstanceBackups();
            Integer newId = null;
            String newHandle = null;
            try {
                // 1. A DEBIAN system container through the product funnel, proven at
                //    the daemon over the host's own CLI, and writable inside.
                service.deploy(id);
                assertThat(infoOf(handle))
                    .as("step 1: the host's own CLI sees the Debian container running")
                    .contains("RUNNING");
                exec(handle, "echo v1 > /root/marker");
                assertThat(exec(handle, "cat /root/marker"))
                    .as("step 1: in-container data is writable and readable").isEqualTo("v1");

                // 2. THE NIGHTLY SNAPSHOT SCHEDULE: a real per-record cron schedule
                //    with the snapshot action, executed through the real chain runner
                //    (runNow is the sweeper's own execution lane).
                Row schedule = Models.get(RecordScheduleModel.class).createEmptyRow();
                schedule.set(RecordScheduleModel.MODEL, InstanceModel.MODEL_ID.toString());
                schedule.set(RecordScheduleModel.RECORD_ID, String.valueOf(id));
                schedule.set(RecordScheduleModel.NAME, "Nightly snapshot");
                schedule.set(RecordScheduleModel.CRON, "0 3 * * *");
                schedule.set(RecordScheduleModel.ENABLED, true);
                Models.get(RecordScheduleModel.class).save(schedule);
                int scheduleId = schedule.get(RecordScheduleModel.ID);
                Row step = Models.get(RecordScheduleStepModel.class).createEmptyRow();
                step.set(RecordScheduleStepModel.SCHEDULE_ID, scheduleId);
                step.set(RecordScheduleStepModel.POSITION, 1);
                step.set(RecordScheduleStepModel.ACTION, InstanceOperations.SNAPSHOT.id().toString());
                step.set(RecordScheduleStepModel.OFFSET_SECONDS, 0);
                step.set(RecordScheduleStepModel.FAILURE_POLICY,
                    StepFailurePolicy.ABORT.storageKey());
                step.set(RecordScheduleStepModel.INPUT, Map.of("note", "nightly"));
                Models.get(RecordScheduleStepModel.class).save(step);

                Row run = new RecordSchedules(datasource).runNow(scheduleId);
                assertThat(run.get(RecordScheduleRunModel.STATUS))
                    .as("step 2: the nightly chain completed")
                    .isEqualTo(RunStatus.COMPLETED.storageKey());
                Row snapshot = Models.get(InstanceSnapshotModel.class).find()
                    .where(InstanceSnapshotModel.INSTANCE_ID.eq(id)).first();
                assertThat(snapshot).as("step 2: the schedule produced a snapshot row")
                    .isNotNull();
                assertThat((String) snapshot.get(InstanceSnapshotModel.STATUS))
                    .as("step 2: and it is complete")
                    .isEqualTo(InstanceSnapshotModel.STATUS_COMPLETE);
                String nativeName = snapshot.get(InstanceSnapshotModel.NATIVE_NAME);
                assertThat(nativeName).as("step 2: the native lane recorded the daemon name")
                    .isNotBlank();
                assertThat(query("/1.0/instances/" + handle + "/snapshots"))
                    .as("step 2: the DAEMON holds the snapshot in the instance's pool")
                    .contains(nativeName);
                assertThat(service.liveStatus(id).state())
                    .as("step 2: the capture was LIVE -- the workload never stopped")
                    .isEqualTo(ContainerState.RUNNING);

                // 3. Mutate: change the marker AND add a new file.
                exec(handle, "echo v2 > /root/marker");
                exec(handle, "echo after > /root/created-after-snapshot");

                // 4. Restore: the marker is back to v1, the post-snapshot file is
                //    GONE (a rootfs REPLACE, not a merge) -- and because the redeploy
                //    after restore runs the ordinary funnel, this also proves deploy
                //    CONVERGES instead of recreating from the image (a recreate would
                //    wipe the marker this step asserts).
                int snapshotId = snapshot.get(InstanceSnapshotModel.ID);
                snapshots.restore(snapshotId);
                assertThat(exec(handle, "cat /root/marker"))
                    .as("step 4: restore brought the captured marker back").isEqualTo("v1");
                assertThat(exec(handle,
                        "test -f /root/created-after-snapshot && echo present || echo absent"))
                    .as("step 4: a file created after the capture does not survive restore")
                    .isEqualTo("absent");
                assertThat(service.liveStatus(id).state())
                    .as("step 4: the instance runs again after restore")
                    .isEqualTo(ContainerState.RUNNING);

                // 5. The protected status gates power actions on this driver too.
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_CAPTURING).updateAll();
                assertThat(catchThrowable(() -> service.deploy(id)))
                    .as("step 5: deploy refuses while capturing")
                    .isInstanceOfSatisfying(Violations.class, violations ->
                        assertThat(violations.all()).anySatisfy(violation ->
                            assertThat(violation.message().key()).isEqualTo("instance_busy")));
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();

                // 6. OFF-HOST BACKUP: the instance lives on the remote incus host; the
                //    configured filesystem target lives on THIS controller -- a
                //    different failure domain by construction.
                Path targetDir = workRoot.resolve("target");
                Row targetRow = Models.get(BackupTargetModel.class).createEmptyRow();
                targetRow.set(BackupTargetModel.NAME, "incus-test-target");
                targetRow.set(BackupTargetModel.KIND, "hohenheim:filesystem");
                targetRow.set(BackupTargetModel.SETTINGS, Map.of("path", targetDir.toString()));
                Models.get(BackupTargetModel.class).save(targetRow);
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.BACKUP_TARGET_ID,
                        (Integer) targetRow.get(BackupTargetModel.ID))
                    .updateAll();

                int backupId = backups.backupNow(id);
                Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
                assertThat((String) backup.get(InstanceBackupModel.STATUS))
                    .as("step 6: backup row is complete")
                    .isEqualTo(InstanceBackupModel.STATUS_COMPLETE);
                String key = backup.get(InstanceBackupModel.REMOTE_KEY);
                Path artifact = targetDir.resolve(key);
                assertThat(Files.isRegularFile(artifact))
                    .as("step 6: the committed artifact exists at the controller-side target")
                    .isTrue();
                assertThat(backup.get(InstanceBackupModel.SUMMARY))
                    .as("step 6: the manifest summary declares the payload kind")
                    .isInstanceOfSatisfying(Map.class, summary ->
                        assertThat(summary.get("payload")).isEqualTo("instance_export"));
                assertThat(query("/1.0/instances/" + handle + "/backups"))
                    .as("step 6: no temporary backup object was left at the daemon")
                    .isEqualTo("[]");
                assertThat(service.liveStatus(id).state())
                    .as("step 6: the source instance kept running (live capture)")
                    .isEqualTo(ContainerState.RUNNING);

                // 7. RESTORE TO A GENUINELY NEW INSTANCE: own id, own quota slot, the
                //    manifest's config and secret variable intact, the data intact,
                //    and -- the attribution half -- the daemon attributes the imported
                //    instance to the NEW record, not the source it was exported from.
                //    Its host offers no folder area that can hold a quota: a whole-machine export lands in the
                //    daemon's pool, never a folder (BackupManifest.landsFolders), so that is no reason to refuse it.
                int hostId = Models.get(InstanceModel.class).findById(id).get(InstanceModel.HOST_ID);
                HostFixtures.setVolumeRootKind(hostId, VolumeBackend.UNCHECKED);
                assertThat(StorageAreas.of(Models.get(HostModel.class).findById(hostId)))
                    .as("step 7: the host holds no folder area with a quota").noneMatch(area -> area.kind()
                        .supportsQuota());
                String operatorBucket = HohenheimAccess.packSubjects(Set.of());
                long quotaBefore = OwnerBudget.INSTANCES.usedBy(operatorBucket);
                newId = backups.restoreToNew(backupId, "incus-clone", hostId).instanceId();
                newHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, newId);
                assertThat(newId).as("step 7: the new instance has its own id")
                    .isNotEqualTo(id);
                Row restored = Models.get(InstanceModel.class).findById(newId);
                assertThat((String) restored.get(InstanceModel.STATUS))
                    .as("step 7: the new instance is running")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);
                assertThat(OwnerBudget.INSTANCES.usedBy(operatorBucket))
                    .as("step 7: restore-to-new consumed one quota slot")
                    .isEqualTo(quotaBefore + 1);
                assertThat(restored.get(InstanceModel.SETTINGS))
                    .as("step 7: config and secret variables came through the manifest")
                    .isInstanceOfSatisfying(Map.class, map -> {
                        assertThat(map.get("image")).isEqualTo(IMAGE);
                        assertThat(map.get("environment_variables"))
                            .isInstanceOfSatisfying(Map.class, env ->
                                assertThat(env.get("GAME_TOKEN")).isEqualTo("s3cret-token"));
                    });
                assertThat(exec(newHandle, "cat /root/marker"))
                    .as("step 7: the rootfs data restored into the new instance")
                    .isEqualTo("v1");
                String newLabels = query("/1.0/instances/" + newHandle);
                Map<String, String> expected = OwnerLabels.of(InstanceModel.MODEL_ID, newId);
                expected.forEach((label, value) ->
                    assertThat(newLabels)
                        .as("step 7: the daemon attributes the import to the NEW record"
                            + " (label %s)", label)
                        .contains("\"user." + label + "\": \"" + value + "\""));

                // 8. CORRUPTION GATE: flip one byte of the committed artifact; restore
                //    must refuse by name BEFORE anything exists -- no record, no quota
                //    slot, no instance at the daemon. Step 7 is this refusal's
                //    positive anchor: the same artifact restored fine before the flip.
                byte[] bytes = read(artifact);
                bytes[bytes.length - 40] ^= 0x01;
                write(artifact, bytes);
                long instancesBefore = Models.get(InstanceModel.class).find().count();
                long quotaBeforeCorrupt = OwnerBudget.INSTANCES.usedBy(operatorBucket);
                Set<String> daemonBefore = daemonInstanceHandles();
                assertThat(catchThrowable(() ->
                        backups.restoreToNew(backupId, "never-born", null)))
                    .as("step 8: corrupted backup is a named refusal")
                    .isInstanceOfSatisfying(Violations.class, violations ->
                        assertThat(violations.all()).anySatisfy(violation ->
                            assertThat(violation.message().key()).isEqualTo("backup_corrupt")));
                assertThat(Models.get(InstanceModel.class).find().count())
                    .as("step 8: no instance record was created").isEqualTo(instancesBefore);
                assertThat(OwnerBudget.INSTANCES.usedBy(operatorBucket))
                    .as("step 8: no quota was spent").isEqualTo(quotaBeforeCorrupt);
                Set<String> appeared = daemonInstanceHandles();
                appeared.removeAll(daemonBefore);
                assertThat(appeared)
                    .as("step 8: no instance appeared at the daemon for the refused"
                        + " restore (appeared: %s)", appeared)
                    .noneMatch(IncusSnapshotBackupLiveTest::isOwnHandle);

                // 9. INTERRUPTED UPLOAD: a store that dies mid-stream leaves a FAILED
                //    row, no artifact, no staging debris, and the failed row refuses
                //    restore -- while the source instance keeps running.
                Path interruptedDir = workRoot.resolve("interrupted-target");
                DyingUploadStorage failing = new DyingUploadStorage(interruptedDir);
                StorageAdapter real = new LocalDiskStorageAdapter(interruptedDir);
                AtomicReference<String> attemptedKey = failing.attemptedKey;
                assertThat(catchThrowable(() -> backups.backupNow(id, null, failing)))
                    .as("step 9: the interrupted upload is a named failure")
                    .isInstanceOfSatisfying(Violations.class, violations ->
                        assertThat(violations.all()).anySatisfy(violation ->
                            assertThat(violation.message().key())
                                .isEqualTo("instance_backup_failed")));
                List<Row> failed = Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.INSTANCE_ID.eq(id))
                    .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_FAILED))
                    .all();
                assertThat(failed).as("step 9: exactly one FAILED evidence row").hasSize(1);
                String attempted = attemptedKey.get();
                assertThat(attempted).as("step 9: the upload was attempted").isNotNull();
                assertThat(Files.exists(interruptedDir.resolve(attempted)))
                    .as("step 9: no committed artifact").isFalse();
                assertThat(failing.stagingDebris())
                    .as("step 9: the partial staged file was removed").isEmpty();
                assertThat(catchThrowable(() -> backups.restoreToNew(
                        failed.get(0), real, "never-born", null)))
                    .as("step 9: the failed row is not restorable")
                    .isInstanceOfSatisfying(Violations.class, violations ->
                        assertThat(violations.all()).anySatisfy(violation ->
                            assertThat(violation.message().key())
                                .isEqualTo("backup_not_restorable")));
                assertThat(service.liveStatus(id).state())
                    .as("step 9: the source instance still runs")
                    .isEqualTo(ContainerState.RUNNING);

                // 10. Deleting the snapshot removes it AT THE DAEMON, and its row.
                snapshots.delete(snapshotId);
                assertThat(query("/1.0/instances/" + handle + "/snapshots"))
                    .as("step 10: the daemon-side snapshot is gone").isEqualTo("[]");
                assertThat(Models.get(InstanceSnapshotModel.class).findById(snapshotId))
                    .as("step 10: and so is the row").isNull();

                // 11. IN-PLACE RESTORE of the whole-machine export: the guest stops, its content is replaced, and it
                //     starts again as the SAME record, handle, MAC and address; the daemon-side way back is gone and
                //     no stand-in instance or volume is left.
                IncusClient incus = new HostService().incusClientFor(HOST);
                String mac = mac(handle);
                String address = addressOf(incus, handle, "step 11");
                exec(handle, "echo in-place-v1 > /root/marker && rm -f /root/after-backup");
                int inPlaceBackupId = backups.backupNow(id);
                exec(handle, "echo in-place-v2 > /root/marker && touch /root/after-backup");
                backups.restoreInPlace(inPlaceBackupId, () -> { });
                assertThat((String) Models.get(InstanceModel.class).findById(id).get(InstanceModel.STATUS))
                    .as("step 11: the same record runs again").isEqualTo(InstanceModel.STATUS_RUNNING);
                assertThat(exec(handle, "cat /root/marker"))
                    .as("step 11: the backup's content is back under the same handle").isEqualTo("in-place-v1");
                assertThat(exec(handle, "test -e /root/after-backup && echo there || echo gone"))
                    .as("step 11: replaced, not merged").isEqualTo("gone");
                assertThat(mac(handle)).as("step 11: the same MAC").isEqualTo(mac);
                assertThat(addressOf(incus, handle, "step 11")).as("step 11: the same address").isEqualTo(address);
                assertNoRestoreLeftovers(handle, "step 11");

                // 12. FORCED FAILURE half-way: a backup whose machine cannot boot (its init moved away) is restored in
                //     place; the start fails, the way back puts the old content back and starts it, and the refusal
                //     says so. Nothing of the attempt is left at the daemon.
                exec(handle, "mv /sbin/init /sbin/init.away");
                int unbootableBackupId = backups.backupNow(id);
                exec(handle, "mv /sbin/init.away /sbin/init && echo before-failure > /root/marker");
                assertThat(catchThrowable(() -> backups.restoreInPlace(unbootableBackupId, () -> { })))
                    .as("step 12: the failed restore is undone and named")
                    .isInstanceOfSatisfying(Violations.class, violations ->
                        assertThat(violations.all()).anySatisfy(violation ->
                            assertThat(violation.message().key()).isEqualTo("instance_restore_undone")));
                assertThat(service.liveStatus(id).state()).as("step 12: the guest runs again")
                    .isEqualTo(ContainerState.RUNNING);
                assertThat(exec(handle, "cat /root/marker"))
                    .as("step 12: on the content it had before the attempt").isEqualTo("before-failure");
                assertThat(mac(handle)).as("step 12: the same MAC").isEqualTo(mac);
                assertNoRestoreLeftovers(handle, "step 12");
                System.out.println("=== step 12: incus list after the forced failure:\n"
                    + host("incus", "list", "-c", "ns4", "-f", "csv"));
                System.out.println("=== step 12: incus storage volume list after the forced failure:\n"
                    + volumesOfEveryPool("tn"));

                // 13. (round 2) Hohenheim dies in the middle of an in-place restore of the stopped guest, its way back
                //     kept and its root and definition replaced from an export: at boot the guest is put back from
                //     the way back, runs again on the content and with the MAC it had, the restore is said undone,
                //     and nothing of the attempt is left at the daemon.
                InstanceService.Resolved resolved = service.resolve(id);
                NativeSnapshotSupport machine = (NativeSnapshotSupport) resolved.runtime();
                Path crashExport = workRoot.resolve("crash-export.tar");
                exec(handle, "echo crash-v1 > /root/marker");
                service.stop(id);
                try {
                    machine.exportBackup(resolved.spec(), crashExport, 8L * 1024 * 1024 * 1024, false);
                    service.deploy(id);
                    exec(handle, "echo crash-v2 > /root/marker");
                    service.stop(id);
                    machine.keepWayBack(resolved.spec(), "hib-restore-crash");
                    machine.replaceFromBackup(resolved.spec(), crashExport, Map.of(), false,
                        NativeSnapshotSupport.Made.UNNOTED);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                } finally {
                    deleteRecursively(crashExport);
                }
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_RESTORING)
                    .assign(InstanceModel.RESTORE_WAY_BACK, "hib-restore-crash")
                    .assign(InstanceModel.RESTORE_SETTLED, InstanceModel.STATUS_STOPPED)
                    .assign(InstanceModel.RESTORE_RESTART, true)
                    .assign(InstanceModel.UPDATED_AT, Instant.parse("2020-01-01T00:00:00Z"))
                    .bypassBehaviours().updateAll();
                InstanceService.recoverInterrupted();
                assertThat(List.of(String.valueOf((Object) Models.get(InstanceModel.class).findById(id)
                        .get(InstanceModel.STATUS)), exec(handle, "cat /root/marker"), mac(handle),
                        RecordedChanges.withFact(Models.get(InstanceModel.class), id,
                            HohenheimActivityAction.RESTORE_UNDONE).size()))
                    .as("step 13: THE ASSERTION, put back at boot: running, its content and MAC, said undone")
                    .containsExactly(InstanceModel.STATUS_RUNNING, "crash-v2", mac, 1);
                assertNoRestoreLeftovers(handle, "step 13");

                // 14. (2026-12-20) The in-place restores of steps 11 to 13 (a subvolume swap, one put back by
                //     exchanging its old subvolume back) leave the pool's qgroups consistent once btrfs dropped what
                //     they removed: before helper 74 the failed one was put back by Incus's restore of its way back,
                //     and the old subvolume (born a snapshot, a snapshot of it standing) dropped marked them
                //     inconsistent, which refused every root size after.
                remote.enrollSshLaneThroughProduct(HOST);
                String pool = host("incus", "profile", "device", "get", "default", "root", "pool").trim();
                try {
                    assertThat(remote.qgroupsInconsistentOnPool(pool))
                        .as("step 14: THE ASSERTION, the pool's qgroups consistent after the in-place restores")
                        .isEqualTo("0");
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            } finally {
                destroyQuietly(service, id);
                cleanupAtDaemon(handle);
                if (newId != null) {
                    destroyQuietly(service, newId);
                    cleanupAtDaemon(newHandle);
                }
            }
        });
    }

    /**
     * A root size lowered below what a backup holds refuses its restore in place until it is raised, and a native
     * snapshot brings its own size back, on a guest of its own.
     *
     * AIDEV-NOTE: split from the journey above (2026-12-20): with a backup that truly exceeds 1 GiB both no longer fit
     * one run's 600 s wall, and these steps need nothing of it but a running Debian guest and a backup target.
     */
    @Test
    void aRootSizeLoweredBelowABackupRefusesItsRestoreInPlaceUntilRaised() {
        Db.run(datasource, () -> {
            int id = instanceRecord("incus-size");
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            InstanceService service = new InstanceService();
            InstanceSnapshots snapshots = new InstanceSnapshots();
            InstanceBackups backups = new InstanceBackups();
            try {
                // 1. A Debian system container running, its backups going to a target on this controller, and the
                //    pool its root size limit is read on.
                service.deploy(id);
                assertThat(service.liveStatus(id).state()).as("step 1: it runs").isEqualTo(ContainerState.RUNNING);
                Row targetRow = Models.get(BackupTargetModel.class).createEmptyRow();
                targetRow.set(BackupTargetModel.NAME, "incus-size-target");
                targetRow.set(BackupTargetModel.KIND, "hohenheim:filesystem");
                targetRow.set(BackupTargetModel.SETTINGS, Map.of("path", workRoot.resolve("size-target").toString()));
                Models.get(BackupTargetModel.class).save(targetRow);
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.BACKUP_TARGET_ID, (Integer) targetRow.get(BackupTargetModel.ID))
                    .updateAll();
                remote.enrollSshLaneThroughProduct(HOST);
                String pool = host("incus", "profile", "device", "get", "default", "root", "pool").trim();

                // 2. (G2c, second review) A backup taken at a larger root size, holding more than the lowered one,
                //    and put back in place after the size was lowered is judged before the guest stops: what its
                //    stand-in holds on the pool against the size the guest keeps, refused in words naming what it
                //    would hold, the size and the smallest that would do, the guest running on as it was; with the
                //    size raised first it is put back. Read on the pool itself.
                saveRootGb(id, 2);
                assertThat(limitOnPool(handle, pool, "step 2 at 2 GiB")).as("step 2: 2 GiB on the pool")
                    .isEqualTo("2147483648");
                exec(handle, "head -c " + FILLER_BYTES + " /dev/urandom > /root/filler; sync; echo written");
                int sizedBackupId = backups.backupNow(id);
                exec(handle, "rm -f /root/filler; sync; echo freed");
                saveRootGb(id, 1);
                Throwable lowered = catchThrowable(() -> backups.restoreInPlace(sizedBackupId, () -> { }));
                System.out.println("=== step 2 refusal: " + lowered);
                assertThat(lowered).as("step 2: THE ASSERTION, refused in words naming both figures and the smallest")
                    .isInstanceOfSatisfying(Violations.class, violations -> assertThat(HohenheimViolations.reasonOf(
                        violations)).contains("Put back, this container would hold ")
                        .contains("more than its root disk size of 1 GB allows")
                        .contains("raise its root disk size to at least "));
                assertThat(List.of(service.liveStatus(id).state().toString(),
                        exec(handle, "test -e /root/filler && echo there || echo gone"),
                        limitOnPool(handle, pool, "step 2 after the refusal")))
                    .as("step 2: the guest runs on as it was, its limit kept")
                    .containsExactly(ContainerState.RUNNING.toString(), "gone", "1073741824");
                assertNoRestoreLeftovers(handle, "step 2");
                saveRootGb(id, 2);
                backups.restoreInPlace(sizedBackupId, () -> { });
                assertThat(List.of(exec(handle, "test -e /root/filler && echo there || echo gone"),
                        limitOnPool(handle, pool, "step 2 after the raised restore")))
                    .as("step 2: raised first, the backup is put back under its size")
                    .containsExactly("there", "2147483648");

                // 3. A native snapshot taken at 2 GiB and put back after the size was lowered to 1 GiB brings its own
                //    size back with its content (measured on daystrom 2026-12-08), so its content never lands under a
                //    lower limit; (third review) the record follows what Incus then holds, through the ledger, the
                //    restore saying so, and the deploy after it finds the two agreeing.
                int sizedSnapshot = snapshots.create(id, null);
                exec(handle, "rm -f /root/filler; sync; echo freed");
                saveRootGb(id, 1);
                List<Microcopy> said = OperationTold.around(() -> {
                    snapshots.restore(sizedSnapshot);
                    return null;
                }).told();
                System.out.println("=== step 3 said: " + said.stream().map(HohenheimViolations::textOf).toList());
                assertThat(List.of(host("incus", "config", "device", "get", handle, "root", "size").trim(),
                        limitOnPool(handle, pool, "step 3 after the snapshot's restore"),
                        String.valueOf(RootDisk.declaredGb(InstanceModel.settingsOf(
                            Models.get(InstanceModel.class).findById(id))))))
                    .as("step 3: THE ASSERTION, the snapshot's own size is back with its content, the record too")
                    .containsExactly("2GiB", "2147483648", "2");
                assertThat(said.stream().map(HohenheimViolations::textOf).toList())
                    .as("step 3: the restore says the size changed").anySatisfy(line -> assertThat(line)
                        .contains("brought back the root disk size it was taken with, 2 GB"));
                assertThat(service.deploy(id).state()).as("step 3: its deploy runs it")
                    .isEqualTo(ContainerState.RUNNING);
                assertThat(List.of(exec(handle, "test -e /root/filler && echo there || echo gone"),
                        limitOnPool(handle, pool, "step 3 after the deploy")))
                    .as("step 3: on the snapshot's content, the size kept").containsExactly("there", "2147483648");
                snapshots.delete(sizedSnapshot);
            } finally {
                destroyQuietly(service, id);
                cleanupAtDaemon(handle);
            }
        });
    }

    /**
     * A pool whose quota groups read inconsistent is counted again by Hohenheim itself, never by a command an operator
     * types: by the five-minute sweep, at once after a refusal that found it so and after its own snapshot restore; a
     * pool that reads consistent is asked and nothing is started. The kernel's own lines are the evidence: "qgroup
     * marked inconsistent" and "qgroup scan completed".
     *
     * AIDEV-NOTE: Incus's own restore marks the pool only on some trees: measured on Daystrom 2026-12-20 (run 354 and
     * by hand), a fresh Debian container's snapshot, 20 MB, snapshot, restore marked nothing, while qg2's P1 had; so
     * its steps judge by what the kernel said, and the steps that must see a mark make it the way that always does: a
     * quota group assigned without a rescan (IncusDiskSignalLiveTest).
     */
    @Test
    void aPoolAnIncusRestoreMarkedInconsistentIsCountedAgainByHohenheim() {
        Db.run(datasource, () -> {
            int id = instanceRecord("incus-recount");
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            InstanceService service = new InstanceService();
            InstanceSnapshots snapshots = new InstanceSnapshots();
            try {
                // 1. A Debian system container running with a root size of 3 GiB on a btrfs pool that counts. (Run 356:
                //    its deploy's drop of a subvolume marked the pool, and the size's unverified save asked the count
                //    that cleared it a second later; so the pool is judged once what was asked has ended.)
                service.deploy(id);
                remote.enrollSshLaneThroughProduct(HOST);
                String pool = host("incus", "profile", "device", "get", "default", "root", "pool").trim();
                Row server = Models.get(HostModel.class).findByName(HOST);
                saveRootGb(id, 3);
                assertThat(QuotaCount.awaitCounts(Duration.ofMinutes(3))).as("step 1: what was asked ended").isTrue();
                assertThat(List.of(limitOnPool(handle, pool, "step 1"), flag(pool)))
                    .as("step 1: sized, the pool consistent").containsExactly("3221225472", "0");

                // 2. A pool that reads consistent is asked by the sweep and nothing is started.
                String quiet = kernelMark();
                assertThat(IncusRootDiskCount.sweep()).as("step 2: the sweep asks the server's btrfs pools")
                    .isPositive();
                assertThat(QuotaCount.awaitCounts(Duration.ofMinutes(3))).as("step 2: its asks ended").isTrue();
                assertThat(kernelSaid(quiet, "qgroup scan completed"))
                    .as("step 2: THE ASSERTION, no count started while the pool was consistent").isZero();

                // 3. Incus's own restore, Hohenheim not involved: a snapshot, 20 MB written, another, the first put
                //    back. Where the kernel marked the pool the sweep counts it again, once; where not, nothing.
                String incus = kernelMark();
                restoreByIncus(handle, "qh1-a");
                String marked = flag(pool);
                int marks = kernelSaid(incus, "qgroup marked inconsistent");
                System.out.println("=== step 3: Incus's restore left the flag " + marked + ", kernel marks " + marks);
                IncusRootDiskCount.sweep();
                assertThat(QuotaCount.awaitCounts(Duration.ofMinutes(3))).as("step 3: the sweep's asks ended").isTrue();
                assertThat(List.of(flag(pool), kernelSaid(incus, "qgroup scan completed")))
                    .as("step 3: THE ASSERTION, counted again by the sweep where it was marked, never where not")
                    .containsExactly("0", "1".equals(marked) ? 1 : 0);
                host("incus", "snapshot", "delete", handle, "qh1-a2");
                host("incus", "snapshot", "delete", handle, "qh1-a1");

                // 4. Hohenheim's own snapshot restore asks the count at once: counted again where the kernel marked
                //    the pool, nothing started where it did not.
                String own = kernelMark();
                int first = snapshots.create(id, null);
                exec(handle, "head -c 20971520 /dev/urandom > /root/written; sync; echo written");
                int second = snapshots.create(id, null);
                snapshots.restore(first);
                assertThat(QuotaCount.awaitCounts(Duration.ofMinutes(3))).as("step 4: the asked count ended").isTrue();
                int ownMarks = kernelSaid(own, "qgroup marked inconsistent");
                System.out.println("=== step 4: Hohenheim's restore, kernel marks " + ownMarks);
                assertThat(List.of(kernelSaid(own, "qgroup scan completed"), flag(pool)))
                    .as("step 4: THE ASSERTION, counted again once where its restore marked the pool, else never")
                    .containsExactly(ownMarks > 0 ? 1 : 0, "0");
                snapshots.delete(second);
                snapshots.delete(first);

                // 5. A pool marked inconsistent (a quota group assigned without a rescan): the sweep counts it again,
                //    once, the read says nothing any more, and a lowering then holds. (After the restores: a snapshot
                //    of a root in such a group marks the pool again, and a restore leaves its relation dangling,
                //    which btrfs-progs then cannot list, so the pool reads unknown.)
                String sweep = kernelMark();
                markByQuotaGroup(handle, pool, "1/4701");
                assertThat(flag(pool)).as("step 5: the pool marked inconsistent").isEqualTo("1");
                IncusRootDiskCount.sweep();
                assertThat(QuotaCount.awaitCounts(Duration.ofMinutes(3))).as("step 5: the sweep's asks ended").isTrue();
                assertThat(List.of(flag(pool), kernelSaid(sweep, "qgroup scan completed"),
                        IncusRootDiskCount.countingAgain(server, pool)))
                    .as("step 5: THE ASSERTION, counted again by the sweep, once").containsExactly("0", 1, false);
                saveRootGb(id, 2);
                assertThat(limitOnPool(handle, pool, "step 5 after the lowering"))
                    .as("step 5: then a lowering is judged and holds").isEqualTo("2147483648");

                // 6. Marked again, a lowering is refused in words saying Hohenheim counts the pool again (no command),
                //    which that refusal asked; once counted, the same lowering holds.
                String refusal = kernelMark();
                markByQuotaGroup(handle, pool, "1/4702");
                assertThat(flag(pool)).as("step 6: marked again").isEqualTo("1");
                Throwable refused = catchThrowable(() -> saveRootGb(id, 1));
                System.out.println("=== step 6 refusal: " + refused);
                assertThat(reasonIn(refused)).as("step 6: refused in words naming no command")
                    .contains("Hohenheim is counting the pool again").doesNotContain("btrfs");
                assertThat(QuotaCount.awaitCounts(Duration.ofMinutes(3))).as("step 6: the asked count ended").isTrue();
                assertThat(List.of(flag(pool), kernelSaid(refusal, "qgroup scan completed")))
                    .as("step 6: THE ASSERTION, counted again at the refusal, once").containsExactly("0", 1);
                saveRootGb(id, 1);
                assertThat(limitOnPool(handle, pool, "step 6 after the lowering"))
                    .as("step 6: then the lowering holds").isEqualTo("1073741824");
            } finally {
                // The test's own quota groups go before the root does, and the pool is counted again by Hohenheim.
                host("sh", "-c", HostShell.quote("M=" + PrivilegedHelper.INCUS_POOLS + "/default; id=$(btrfs"
                    + " subvolume show $M/containers/" + handle + " 2>/dev/null | awk '/Subvolume ID:/{print $3}');"
                    + " for g in 1/4701 1/4702; do btrfs qgroup remove --no-rescan 0/$id $g $M >/dev/null 2>&1;"
                    + " btrfs qgroup destroy $g $M >/dev/null 2>&1; done; true"));
                destroyQuietly(service, id);
                cleanupAtDaemon(handle);
                IncusRootDiskCount.sweep();
                QuotaCount.awaitCounts(Duration.ofMinutes(3));
            }
        });
    }

    /** Incus's restore by hand: a snapshot, 20 MB written, a second snapshot, the first put back; both kept. */
    private static void restoreByIncus(String handle, String prefix) {
        host("incus", "snapshot", "create", handle, prefix + "1");
        exec(handle, "head -c 20971520 /dev/urandom > /root/" + prefix + "; sync; echo written");
        host("incus", "snapshot", "create", handle, prefix + "2");
        host("incus", "snapshot", "restore", handle, prefix + "1");
    }

    /** Marks the pool's quota groups inconsistent the way that always does: its root assigned to a parent unscanned. */
    private static void markByQuotaGroup(String handle, String pool, String parent) {
        host("sh", "-c", HostShell.quote("M=" + PrivilegedHelper.INCUS_POOLS + "/" + pool + "; id=$(btrfs subvolume"
            + " show $M/containers/" + handle + " | awk '/Subvolume ID:/{print $3}') && btrfs qgroup create " + parent
            + " $M && btrfs qgroup assign --no-rescan 0/$id " + parent + " $M; true"));
    }

    /** @return the cursor of the remote host's newest kernel line, after which its kernel's lines are counted */
    private static String kernelMark() {
        return host("sh", "-c", HostShell.quote("journalctl -k -n 1 --show-cursor --no-pager"
            + " | sed -n 's/^-- cursor: //p'")).trim();
    }

    /** @return how many kernel lines after the cursor {@code mark} say {@code words} */
    private static int kernelSaid(String mark, String words) {
        return Integer.parseInt(host("sh", "-c", HostShell.quote("journalctl -k --no-pager --after-cursor=\"" + mark
            + "\" | grep -c \"" + words + "\" || true")).trim());
    }

    /** @return btrfs's flag for the pool's qgroups, once what was deleted there was dropped */
    private static String flag(String pool) {
        try {
            return remote.qgroupsInconsistentOnPool(pool);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** @return the reason of the refusal a throwable carries, itself or as a cause, else what it says */
    private static String reasonIn(Throwable thrown) {
        for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
            if (cause instanceof Violations violations) {
                return HohenheimViolations.reasonOf(violations);
            }
        }
        return String.valueOf(thrown);
    }

    // -- plumbing -------------------------------------------------------------

    private static String host(String... command) {
        try {
            return remote.hostCommand(command);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String mac(String handle) {
        try {
            return remote.macOf(handle);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** The guest's address once DHCP has answered. */
    private static String addressOf(IncusClient incus, String handle, String step) {
        return Poll.value(step + ": an address of " + handle, Duration.ofMinutes(2), Duration.ofSeconds(2),
            () -> LiveIncusHost.ipv4Of(incus, handle));
    }

    /** No in-place restore left its way back, its stand-in instance or a stand-in volume at the daemon. */
    private static void assertNoRestoreLeftovers(String handle, String step) {
        assertThat(query("/1.0/instances/" + handle + "/snapshots"))
            .as(step + ": the way back is gone once the restore settled").doesNotContain("hib-restore-");
        assertThat(daemonInstanceHandles()).as(step + ": no stand-in instance")
            .doesNotContain(handle + "-restoring");
        assertThat(volumesOfEveryPool("n"))
            .as(step + ": no stand-in volume").doesNotContain(handle + "-restoring");
    }

    /** Every storage volume of the daemon's pools, in these {@code incus storage volume list} columns. */
    private static String volumesOfEveryPool(String columns) {
        return host("sh", "-c", "'for pool in $(incus storage list -c n -f csv); do incus storage volume list"
            + " \"$pool\" -c " + columns + " -f csv; done'");
    }

    private static String exec(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** @return the root's limit on its btrfs pool, read on the host ({@link LiveIncusHost#rootLimitOnPool}) */
    private static String limitOnPool(String handle, String pool, String when) {
        try {
            return remote.rootLimitOnPool(handle, pool, when);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** Saves the guest's root size through the model, as the panel and the assistant's tools write it. */
    private static void saveRootGb(int id, int rootGb) {
        Row row = Models.get(InstanceModel.class).findById(id);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(row));
        settings.put(RootDisk.SETTING, rootGb);
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
    }

    private static String query(String path) {
        try {
            return remote.query(path);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String infoOf(String handle) {
        try {
            return remote.instanceInfoOrError(handle);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** Every instance handle the daemon currently carries, ours and other classes'. */
    private static Set<String> daemonInstanceHandles() {
        Set<String> handles = new TreeSet<>();
        Matcher matcher = Pattern.compile("/1\\.0/instances/([^\"?]+)")
            .matcher(query("/1.0/instances"));
        while (matcher.find()) {
            handles.add(matcher.group(1));
        }
        return handles;
    }

    /**
     * Whether a daemon handle names an id THIS class could have allocated.
     *
     * AIDEV-NOTE: this replaced a whole-daemon instance COUNT, which was wrong in two
     * ways at once. daystrom is shared by every live Incus class and browserTestIsolated
     * runs them in parallel forks, so a sibling class destroying its own workload inside
     * the window dropped the count and failed this step for a reason it says nothing
     * about (observed 2026-08-05: expected 6, got 5, while IncusCommunityAppLiveTest
     * destroyed instance 4543113 mid-window). Worse in the other direction: a count is
     * blind by construction -- one of OUR instances appearing while one of theirs
     * vanished leaves the count equal and the step reports success, which is exactly the
     * failure this gate exists to catch. Every handle carries this controller's identity
     * token, so judging only handles minted by THIS class's database is both race-free
     * and exact -- no id-proximity heuristic is involved any more.
     * IncusCommunityAppLiveTest's own-handles sweep is the same shape.
     */
    private static boolean isOwnHandle(String daemonHandle) {
        ControllerScope.Scoped scoped = ControllerScope.parse(daemonHandle);
        return scoped != null && scoped.isOurs()
            && ControllerScope.KIND_INSTANCE.equals(scoped.kind());
    }

    private static byte[] read(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static List<Path> stagedBeside(Path file) {
        try {
            return AtomicFiles.staged(file);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static void write(Path file, byte[] bytes) {
        try {
            Files.write(file, bytes);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static void destroyQuietly(InstanceService service, int id) {
        try {
            service.destroy(id);
        } catch (RuntimeException ignored) {
            // daemon cleanup below is the fallback
        }
    }

    private static void cleanupAtDaemon(String handle) {
        remote.forceDelete(handle);
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        } catch (IOException ignored) {
            // best effort
        }
    }
}
