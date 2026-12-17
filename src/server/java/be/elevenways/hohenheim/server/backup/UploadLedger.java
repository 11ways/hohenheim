package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.storage.StorageKindInfo;
import be.elevenways.zenit.common.storage.StorageKindRegistry;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import be.elevenways.zenit.server.storage.StorageAdapter;

/**
 * The columns of a ledger of artifacts on a backup target (instance backups, database dumps), the boot settle every
 * such ledger needs (a row a killed controller left {@link BackupStatus#UPLOADING} becomes FAILED, its
 * possibly-committed artifact removed) and the delete of a row together with its artifact.
 *
 * AIDEV-NOTE: a row is settled only when its last write predates THIS process's start ({@link BootSettle}): an upload
 * is a synchronous in-process operation, so none recorded before this process existed can still run. A target that
 * refuses the removal keeps the key in the FAILED row's error, so the evidence still names what may survive remotely.
 *
 * AIDEV-NOTE: a row whose storage is closed (a storage area whose drive is away, AreaStorages) is NOT settled: whether
 * its copy was written is not known while nothing can be read there, so it stays uploading with its error saying so,
 * its stamps untouched, and is settled once a backup or dump opens that storage again ({@link #settleOpened}).
 *
 * @param lane the log prefix ("BACKUP", "DUMP")
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record UploadLedger(@NonNull Class<? extends Model> model, @NonNull IntegerField id,
                           @NonNull IntegerField targetId,
                           @NonNull EnumField status, @NonNull StringField remoteKey, @NonNull TextField error,
                           @NonNull DateTimeField createdAt, @NonNull DateTimeField updatedAt,
                           @NonNull String lane) {

    /** What a row interrupted while its storage was closed says until it is settled. */
    public static final String UNKNOWN = "Interrupted by a controller restart mid-upload while its storage was closed:"
        + " whether its copy was written is not known; it is settled when the storage is open again";

    /** Settles every row of this ledger an earlier process left uploading, but those whose storage is closed. */
    public void settleInterrupted() {
        for (Row row : this.stuck(null)) {
            this.settle(row, null);
        }
    }

    /**
     * Settles the rows an earlier process left uploading to one storage, now open: what a backup or dump that opened
     * it runs first, so a row left while it was closed is settled once it is there again.
     */
    public void settleOpened(int storageId, @NonNull StorageAdapter opened) {
        for (Row row : this.stuck(storageId)) {
            this.settle(row, opened);
        }
    }

    /** @return the rows an earlier process left uploading, to one storage or to any for null */
    private @NonNull List<Row> stuck(@Nullable Integer storageId) {
        var query = Models.get(this.model).find().where(this.status.eq(BackupStatus.UPLOADING.key()));
        if (storageId != null) {
            query = query.where(this.targetId.eq(storageId));
        }
        List<Row> stuck = new ArrayList<>();
        for (Row row : query.all()) {
            // A row an earlier process left; one sent to a storage that keeps no files under keys (a Borg
            // repository) is followed by its own lane (BorgBackups.settleInterrupted), never failed here.
            if (!BootSettle.writtenByThisProcess(this.writtenAt(row)) && keepsFiles(row.get(this.targetId))) {
                stuck.add(row);   // a row written by THIS process is a live upload, not a corpse
            }
        }
        return stuck;
    }

    /** @return when a row was last written */
    private @Nullable Instant writtenAt(@NonNull Row row) {
        Instant written = row.get(this.updatedAt);
        return written != null ? written : row.get(this.createdAt);
    }

    /** @return whether the row's storage keeps files under keys, by its kind's fact; true for a storage unknown */
    private static boolean keepsFiles(@Nullable Integer storageId) {
        Row storage = storageId == null ? null : Models.get(BackupTargetModel.class).findById(storageId);
        if (storage == null) {
            return true;
        }
        try {
            StorageKindInfo kind = StorageKindRegistry.REGISTRY.get(HohenheimStorages.kindOf(storage));
            return kind == null || kind.keepsFiles();
        } catch (IllegalArgumentException unknown) {
            return true;
        }
    }

    /**
     * Settles one interrupted row FAILED, its possibly-committed artifact removed through {@code opened} or its
     * storage as resolved now; a row whose storage is closed is left uploading, saying its outcome is not known.
     */
    private void settle(@NonNull Row row, @Nullable StorageAdapter opened) {
        Model ledger = Models.get(this.model);
        String key = row.get(this.remoteKey);
        if (opened == null) {
            Integer storageId = row.get(this.targetId);
            Row storage = storageId == null ? null : Models.get(BackupTargetModel.class).findById(storageId);
            Microcopy closed = storage == null ? null : AreaStorages.closedWords(storage);
            if (closed != null) {
                // Its stamps kept as they were: it stays an earlier process's row, settled once the storage opens.
                ledger.find().where(this.id.eq(row.get(this.id))).assign(this.error, UNKNOWN)
                    .assign(this.updatedAt, this.writtenAt(row)).updateAll();
                Blast.log(this.lane + ": interrupted upload", key, "left unsettled: its storage is closed");
                return;
            }
        }
        String error = "Interrupted by a controller restart mid-upload";
        if (key != null && !key.isBlank()) {
            try {
                BackupStorages.delete(opened != null ? opened : BackupStorages.forTarget(row.get(this.targetId)), key);
            } catch (IOException | RuntimeException unreachable) {
                error += "; the possibly-committed artifact could not be removed"
                    + " and may remain on the target under " + key;
                Blast.log(this.lane + ": could not remove interrupted upload", key);
            }
        }
        row.set(this.status, BackupStatus.FAILED.key());
        row.set(this.error, error);
        ledger.saveWritten(row);
        Blast.log(this.lane + ": settled interrupted upload row", key, "as failed");
    }

    /**
     * Removes a row's artifact from its target, then the row.
     *
     * @throws Violations {@code backup_delete_failed} when the target cannot be reached; the row stays
     */
    public void delete(@NonNull Row row) {
        delete(row, null, null);
    }

    /**
     * Removes a row's artifact from its target, through the caller's in-hand target when the row was written to it.
     *
     * AIDEV-NOTE: {@code currentTarget} exists for the explicit-target flow (InstanceBackups' retention sweep): a row
     * whose target id cannot be re-resolved (null, from the tests/re-target overload) made {@code targetFor} throw,
     * so retention kept the row FOREVER while its artifact stayed on the target. When the sweep runs inside a backup
     * that holds the very target such a row was written to, that in-hand handle is used instead.
     *
     * @param currentTargetId the target id the calling operation used, or null
     * @param currentTarget   the resolved target of the calling operation, or null
     * @throws Violations {@code backup_delete_failed} when the target cannot be reached; the row stays
     */
    public void delete(@NonNull Row row, @Nullable Integer currentTargetId, @Nullable StorageAdapter currentTarget) {
        String key = row.get(this.remoteKey);
        if (key != null && !key.isBlank()) {
            try {
                Integer rowTargetId = row.get(this.targetId);
                StorageAdapter target = currentTarget != null && Objects.equals(rowTargetId, currentTargetId)
                    ? currentTarget
                    : BackupStorages.forTarget(rowTargetId);
                BackupStorages.delete(target, key);
            } catch (IOException | RuntimeException unreachable) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_delete_failed")
                    .withArg("reason", BackupStorages.unavailable()));
            }
        }
        Models.get(this.model).find().where(this.id.eq(row.get(this.id))).delete();
    }
}
