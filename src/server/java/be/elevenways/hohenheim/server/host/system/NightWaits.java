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
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * What large work of a night waits for: a night's install of a server's own updates for a backup, a dump or a deploy
 * that works now, and the sending of the addresses' own files (BackUpSiteFiles) for a backup or a dump.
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

    private static boolean deploying() {
        return deploys(Models.get(ReleaseOperationModel.class), ReleaseOperationModel.STATUS.in(
                ReleaseOperationModel.IN_FLIGHT_STATUSES), ReleaseOperationModel.CREATED_AT,
                ReleaseOperationModel.UPDATED_AT)
            || deploys(Models.get(StackDeploymentModel.class), StackDeploymentModel.STATUS.in(
                StackDeploymentModel.LIFECYCLE.stored(OperationStatus::inFlight)), StackDeploymentModel.CREATED_AT,
                StackDeploymentModel.UPDATED_AT);
    }

    private static boolean deploys(@NonNull Model model, @NonNull Criteria inFlight, @NonNull DateTimeField created,
                                   @NonNull DateTimeField updated) {
        for (Row deploy : model.find().noCache().only(created, updated).where(inFlight).all()) {
            Instant written = deploy.get(updated);
            if (BootSettle.writtenByThisProcess(written != null ? written : deploy.get(created))) {
                return true;
            }
        }
        return false;
    }
}
