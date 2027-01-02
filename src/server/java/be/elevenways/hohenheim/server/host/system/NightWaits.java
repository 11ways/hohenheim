package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.StackDeploymentModel;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.database.DatabaseContentLock;
import be.elevenways.hohenheim.server.files.SiteFileBackups;
import be.elevenways.hohenheim.server.instance.BackupTurn;
import be.elevenways.hohenheim.server.task.BackUpSiteFiles;
import be.elevenways.hohenheim.server.task.BackupDatabases;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.server.task.TaskRuntime;
import be.elevenways.zenit.server.task.TaskService;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * What large work of a night waits for: a night's install of a server's own updates for a backup, a dump or a deploy
 * that works now, the sending of the addresses' own files (BackUpSiteFiles) for a backup or a dump, and the recovery
 * archive (BackupControlPlane) for every backup.
 *
 * AIDEV-NOTE: a row that says "uploading" is no evidence of work: a killed process leaves one, and one whose storage
 * is closed keeps saying it (UploadLedger). A backup or dump counts only while something shows it is alive: the claim
 * its work holds and renews, or the follower of its Borg helper. A deploy's row counts when this process wrote it,
 * since the boot settles every older one ({@link BootSettle}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NightWaits {

    private NightWaits() {
    }

    /** @return "backup", "dump" or "deploy"; null when none works */
    static @Nullable String busy() {
        if (SiteFileBackups.sending()) {
            return "backup";
        }
        String sending = sending();
        return sending != null ? sending : deploying() ? "deploy" : null;
    }

    /** @return "backup" or "dump" while one of an app or a database is made or sent; null when none is */
    public static @Nullable String sending() {
        List<Integer> apps = new ArrayList<>();
        for (Row backup : Models.get(InstanceBackupModel.class).find().noCache()
                .only(InstanceBackupModel.INSTANCE_ID)
                .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_UPLOADING)).all()) {
            if (BorgBackups.follows(backup.get(InstanceBackupModel.ID))) {
                return "backup";
            }
            if (backup.get(InstanceBackupModel.INSTANCE_ID) != null) {
                apps.add(backup.get(InstanceBackupModel.INSTANCE_ID));
            }
        }
        // A backup holds its turn until its storage read it back, long after it let go of the app itself.
        if (BackupTurn.anyHeld(apps)) {
            return "backup";
        }
        List<Integer> databases = new ArrayList<>();
        for (Row dump : Models.get(DatabaseDumpModel.class).find().noCache().only(DatabaseDumpModel.DATABASE_ID)
                .where(DatabaseDumpModel.STATUS.eq(BackupStatus.UPLOADING.key())).all()) {
            if (dump.get(DatabaseDumpModel.DATABASE_ID) != null) {
                databases.add(dump.get(DatabaseDumpModel.DATABASE_ID));
            }
        }
        return DatabaseContentLock.anyHeld(databases) ? "dump" : null;
    }

    /**
     * @return whether a backup or dump is made or sent now, or a pass over the databases or the addresses' own files
     *         is under way, between two of which nothing is sent
     */
    public static boolean backingUp() {
        TaskService tasks = TaskRuntime.service();
        return SiteFileBackups.sending() || sending() != null || uploadingHere() || (tasks != null
            && (tasks.isTaskRunning(BackupDatabases.ID.toString())
                || tasks.isTaskRunning(BackUpSiteFiles.ID.toString())));
    }

    /**
     * @return whether a backup or dump this process began has not ended yet. Its turn or lease says so too, but for
     *         the moments in which a busy machine is late to renew one.
     */
    private static boolean uploadingHere() {
        return writtenHere(Models.get(InstanceBackupModel.class), InstanceBackupModel.STATUS.eq(
                InstanceBackupModel.STATUS_UPLOADING), InstanceBackupModel.CREATED_AT, InstanceBackupModel.UPDATED_AT)
            || writtenHere(Models.get(DatabaseDumpModel.class), DatabaseDumpModel.STATUS.eq(BackupStatus.UPLOADING.key()),
                DatabaseDumpModel.CREATED_AT, DatabaseDumpModel.UPDATED_AT);
    }

    private static boolean deploying() {
        return writtenHere(Models.get(ReleaseOperationModel.class), ReleaseOperationModel.STATUS.in(
                ReleaseOperationModel.IN_FLIGHT_STATUSES), ReleaseOperationModel.CREATED_AT,
                ReleaseOperationModel.UPDATED_AT)
            || writtenHere(Models.get(StackDeploymentModel.class), StackDeploymentModel.STATUS.in(
                StackDeploymentModel.LIFECYCLE.stored(OperationStatus::inFlight)), StackDeploymentModel.CREATED_AT,
                StackDeploymentModel.UPDATED_AT);
    }

    /** @return whether a row in flight was last written by this process */
    private static boolean writtenHere(@NonNull Model model, @NonNull Criteria inFlight, @NonNull DateTimeField created,
                                       @NonNull DateTimeField updated) {
        for (Row row : model.find().noCache().only(created, updated).where(inFlight).all()) {
            Instant written = row.get(updated);
            if (BootSettle.writtenByThisProcess(written != null ? written : row.get(created))) {
                return true;
            }
        }
        return false;
    }
}
