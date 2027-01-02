package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.orm.crypto.KeyringGuard;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The backup lane's shared fixture: a private migrated database, a fake native daemon, an
 * admitted incus host and a filesystem backup target on a temp directory.
 *
 * AIDEV-NOTE: this exists because the backup journeys had to be SPLIT ACROSS LANES.
 * {@code InstanceBackupsTest} is daemon-free and belongs in the default lane; exactly one
 * of its journeys needs a filesystem that can refuse a delete (i.e. a non-root process),
 * which is a {@code LiveLane} need and therefore a @Tag("slow") CLASS -- so keeping them
 * together cost the default lane seven hermetic journeys. Both classes install THIS, so
 * the split cost no fixture drift; a change to the shape belongs here and nowhere else.
 */
public final class BackupLaneFixture {

    final SqlDatasource datasource;
    public final int hostId;
    public final int targetId;
    final Path targetRoot;
    final StorageAdapter target;

    private BackupLaneFixture(SqlDatasource datasource, int hostId, int targetId,
                              Path targetRoot, StorageAdapter target) {
        this.datasource = datasource;
        this.hostId = hostId;
        this.targetId = targetId;
        this.targetRoot = targetRoot;
        this.target = target;
    }

    /**
     * Install the lane over the class's database: staging + target directories, a keyring, the fake native kind,
     * one admitted incus host and one target record.
     *
     * @param datasource the test class's served database
     */
    public static BackupLaneFixture install(SqlDatasource datasource) throws Exception {

        Path staging = Files.createTempDirectory("hohenheim-backup-staging");
        staging.toFile().deleteOnExit();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH,
            staging.toAbsolutePath().toString());
        Path targetRoot = Files.createTempDirectory("hohenheim-backup-target");
        targetRoot.toFile().deleteOnExit();
        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(
            staging.resolve("test-ring.keys")));
        // The database may have recorded the key of its boot, and a recovery archive is refused for a pair that differs.
        KeyringGuard.syncMarkerToActiveKey(datasource);

        FakeNativeDaemons.register();
        int[] ids = new int[2];
        StorageAdapter[] target = new StorageAdapter[1];
        Db.run(datasource, () -> {
            ids[0] = HostFixtures.admittedIncusHost("backup-test-host");
            Row record = Models.get(BackupTargetModel.class).createEmptyRow();
            // Spelled as a folder target was stored before storages (hohenheim:filesystem, path): every backup of the
            // lane goes through such a row as the storage layer reads it, never a hand-built adapter.
            record.set(BackupTargetModel.NAME, "backup-test-target");
            record.set(BackupTargetModel.KIND, "hohenheim:filesystem");
            record.set(BackupTargetModel.SETTINGS,
                Map.of("path", targetRoot.toAbsolutePath().toString()));
            Models.get(BackupTargetModel.class).save(record);
            ids[1] = record.get(BackupTargetModel.ID);
            target[0] = BackupStorages.forTarget(ids[1]);
        });
        return new BackupLaneFixture(datasource, ids[0], ids[1], targetRoot, target[0]);
    }

    /** Hand the process-global keyring back; the install is the only thing that took one. */
    public static void uninstall() {
        FieldEncryption.installKeyring(null);
    }

    /** An instance record of the fake native kind, placed on the fixture's host. */
    public static int instanceRecord(String name, int serverId) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
        row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
        row.set(InstanceModel.HOST_ID, serverId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** The remote key of one backup row, with the controller-token prefix asserted. */
    static String remoteKeyOf(int backupId) {
        Row row = Models.get(InstanceBackupModel.class).findById(backupId);
        assertThat(row).as("backup row %s exists", backupId).isNotNull();
        String key = row.get(InstanceBackupModel.REMOTE_KEY);
        assertThat(key).as("backup row %s carries a remote key", backupId).isNotBlank();
        assertThat(key)
            .as("the controller token still leads the key (two CONTROLLERS sharing a"
                + " target was the first collision, and it must stay fixed)")
            .startsWith(ControllerIdentity.token() + "/");
        return key;
    }

    /**
     * @param due whether the sweep fires it; one that is not runs only when a step asks for it by id
     * @return an instance schedule of one backup_instance step under {@code policy}, system authority
     */
    public static int schedule(int instanceId, String name, StepFailurePolicy policy, boolean due) {
        RecordScheduleModel schedules = Models.get(RecordScheduleModel.class);
        Row schedule = schedules.createEmptyRow();
        schedule.set(RecordScheduleModel.MODEL, InstanceModel.MODEL_ID.toString());
        schedule.set(RecordScheduleModel.RECORD_ID, String.valueOf(instanceId));
        schedule.set(RecordScheduleModel.NAME, name);
        schedule.set(RecordScheduleModel.CRON, "0 3 * * *");
        schedule.set(RecordScheduleModel.ENABLED, true);
        schedule.set(RecordScheduleModel.NEXT_FIRE_AT,
            due ? Now.instant().minusSeconds(60) : Now.instant().plusSeconds(86_400));
        schedules.save(schedule);
        int scheduleId = schedule.get(RecordScheduleModel.ID);

        RecordScheduleStepModel steps = Models.get(RecordScheduleStepModel.class);
        Row step = steps.createEmptyRow();
        step.set(RecordScheduleStepModel.SCHEDULE_ID, scheduleId);
        step.set(RecordScheduleStepModel.POSITION, 1);
        step.set(RecordScheduleStepModel.ACTION, InstanceOperations.BACKUP.id().toString());
        step.set(RecordScheduleStepModel.FAILURE_POLICY, policy.storageKey());
        step.set(RecordScheduleStepModel.RETRY_LIMIT, 3);
        steps.save(step);
        return scheduleId;
    }

    /** Gives the app a kept folder of its own: data worth a backup (BackupSchedules#holdingData). */
    public static void folder(int app) {
        Row volume = Models.get(InstanceVolumeModel.class).createEmptyRow();
        volume.set(InstanceVolumeModel.INSTANCE_ID, app);
        volume.set(InstanceVolumeModel.NAME, "data");
        volume.set(InstanceVolumeModel.CONTAINER_PATH, "/data");
        Models.get(InstanceVolumeModel.class).save(volume);
    }
}
