package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.recovery.PutBack;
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
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.storage.StorageKindInfo;
import be.elevenways.zenit.common.storage.StorageKindRegistry;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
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
 * AIDEV-NOTE: a row whose artifact was being sent names the artifact's checksum. Its storage gone, or this process,
 * before the artifact was read back leaves it {@link BackupStatus#UNCHECKED}: never failed and never removed because
 * nobody could look (40 GB was sent anew for a proxy's restart of 20 s, 2026-12-29). {@link #lookAgain} judges it.
 *
 * @param sha256 the checksum of the artifact as it was made, written before it is sent
 * @param lane the log prefix ("BACKUP", "DUMP")
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record UploadLedger(@NonNull Class<? extends Model> model, @NonNull IntegerField id,
                           @NonNull IntegerField targetId,
                           @NonNull EnumField status, @NonNull StringField remoteKey, @NonNull TextField error,
                           @NonNull StringField sha256, @NonNull DateTimeField createdAt,
                           @NonNull DateTimeField updatedAt, @NonNull String lane) {

    /** What a row interrupted while its storage was closed says until it is settled. */
    public static final String UNKNOWN = "Interrupted by a controller restart mid-upload while its storage was closed:"
        + " whether its copy was written is not known; it is settled when the storage is open again";

    /** What a later look at the artifact of an {@link BackupStatus#UNCHECKED} row established. */
    public interface Looked {

        /** The storage holds it whole: its row is complete. */
        void whole(@NonNull Row row);

        /** The storage does not hold it whole: its row is failed, {@code why} on it. */
        void lost(@NonNull Row row, @NonNull Microcopy why);
    }

    /** @return what a row says while its artifact waits for its check */
    public static @NonNull Microcopy uncheckedWords(@Nullable Integer storageId) {
        Row storage = storageId == null ? null : Models.get(BackupTargetModel.class).findById(storageId);
        return HohenheimMicrocopy.INSTANCE.of("back_up_unchecked")
            .withArg("storage", storage == null ? "-" : String.valueOf((Object) storage.get(BackupTargetModel.NAME)));
    }

    /**
     * Reads back every artifact whose check its storage did not answer, and judges what was read: whole, or not there
     * or not whole. A storage that still does not answer keeps its rows as they are, asked once per call.
     */
    public void lookAgain(@NonNull Looked looked) {
        this.eachStorage(BackupStatus.UNCHECKED, (row, storage) -> {
            if (row.get(this.sha256) == null) {
                // Nothing to judge it by but what it holds: a look through its storage opens it (FoundBackups).
                return;
            }
            String key = row.get(this.remoteKey);
            Microcopy why = null;
            if (!BackupStorages.exists(storage, key)) {
                why = HohenheimMicrocopy.INSTANCE.of("back_up_not_there");
            } else if (!BackupStorages.storedSha256(storage, key).equals(row.get(this.sha256))) {
                why = HohenheimMicrocopy.INSTANCE.of("back_up_not_whole");
            }
            BackupStatus status = why == null ? BackupStatus.COMPLETE : BackupStatus.FAILED;
            // Guarded: a person may have removed the row while its artifact was read. The leftover of a lost one is
            // removed with every other (sweepLeftovers).
            long judged = Models.get(this.model).find().where(this.id.eq(row.get(this.id)))
                .where(this.status.eq(BackupStatus.UNCHECKED.key()))
                .assign(this.status, status.key())
                .assign(this.error, why == null ? null : StoredRefusalWords.line(why)).updateAll();
            if (judged == 0) {
                return;
            }
            Blast.log(this.lane + ": the storage answered again,", key, why == null ? "is there whole"
                : "is not there whole");
            if (why == null) {
                looked.whole(row);
            } else {
                looked.lost(row, why);
            }
        });
    }

    /**
     * Removes what a failed row's artifact may have left on its storage, then forgets its key: a removal its storage
     * did not answer is owed until it did.
     */
    public void sweepLeftovers() {
        this.eachStorage(BackupStatus.FAILED, (row, storage) -> {
            String key = row.get(this.remoteKey);
            BackupStorages.delete(storage, key);
            String said = row.get(this.error);
            Models.get(this.model).find().where(this.id.eq(row.get(this.id)))
                .where(this.status.eq(BackupStatus.FAILED.key()))
                .assign(this.remoteKey, null)
                .assign(this.error, said == null ? null : said.replace(leftWords(key), "")).updateAll();
            Blast.log(this.lane + ": nothing is left of the failed", key);
        });
    }

    /** What is done with one row and its storage; an IOException is the storage's failure. */
    @FunctionalInterface
    private interface StorageWork {
        void on(@NonNull Row row, @NonNull StorageAdapter storage) throws IOException;
    }

    /** Runs the work on every row of the status that names a key, a storage that failed once asked no more. */
    private void eachStorage(@NonNull BackupStatus status, @NonNull StorageWork work) {
        Set<Integer> silent = new HashSet<>();
        for (Row row : Models.get(this.model).find().where(this.status.eq(status.key())).all()) {
            Integer storageId = row.get(this.targetId);
            String key = row.get(this.remoteKey);
            if (storageId == null || key == null || key.isBlank() || silent.contains(storageId)
                    || !keepsFiles(storageId)) {
                continue;
            }
            try {
                work.on(row, BackupStorages.forTarget(storageId));
            } catch (IOException | RuntimeException failed) {
                silent.add(storageId);
                Blast.log(this.lane + ": could not settle", key, "yet -", HohenheimViolations.reasonOf(failed));
            }
        }
    }

    /** Whether something lies under the key, or nobody could look; a closed storage is the caller's to tell. */
    private boolean mayLie(@NonNull Row row, @NonNull String key, @Nullable StorageAdapter opened) {
        Integer storageId = row.get(this.targetId);
        Row storage = storageId == null ? null : Models.get(BackupTargetModel.class).findById(storageId);
        if (storage == null || (opened == null && AreaStorages.closedWords(storage) != null)) {
            return false;
        }
        try {
            return BackupStorages.exists(opened != null ? opened : BackupStorages.forTarget(storageId), key);
        } catch (IOException | RuntimeException unanswered) {
            return true;
        }
    }

    /** What an interrupted row's error adds while its artifact could not be removed. */
    private static @NonNull String leftWords(@NonNull String key) {
        return "; the possibly-committed artifact could not be removed and may remain on the target under " + key;
    }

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
        // AIDEV-NOTE: an archive lies under its key once it is whole, and its checksum was written down before that. In a
        // Hohenheim put back from a recovery archive made while it was being sent, one that lies there was finished
        // after that, so it is no leftover: the look through the storages opens it (PutBack, FoundBackups).
        if (key != null && !key.isBlank() && (row.get(this.sha256) != null
                || (PutBack.standing() != null && this.mayLie(row, key, opened)))) {
            // It was being sent or read back: what its storage holds is judged by its checksum, never thrown away.
            row.set(this.status, BackupStatus.UNCHECKED.key());
            row.set(this.error, StoredRefusalWords.line(uncheckedWords(row.get(this.targetId))));
            ledger.saveWritten(row);
            Blast.log(this.lane + ": interrupted upload", key, "waits for its check");
            return;
        }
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
                row.set(this.remoteKey, null);
            } catch (IOException | RuntimeException unreachable) {
                error += leftWords(key);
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
