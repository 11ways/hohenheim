package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgChecks;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The backups of an app that may stand in for a copy of its folders that is deleted: complete, and read back from
 * where they lie.
 *
 * AIDEV-NOTE: complete is not read back for every storage. A file storage's backup completes only once its archive was
 * hashed again where it lies ({@link InstanceBackupModel#SHA256}), its never-changing files likewise (FileSets). A
 * Borg backup completes once its archive is listed; its data is read back by the monthly read of its whole repository
 * ({@link BorgChecks.Kind#READ_BACK}), so it counts once one that began after it ended sound and no damage stands.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ReadBackBackups {

    /** Newest first. */
    private final @NonNull List<Row> backups;

    private ReadBackBackups(@NonNull List<Row> backups) {
        this.backups = backups;
    }

    static @NonNull ReadBackBackups of(int instanceId) {
        List<Row> read = new ArrayList<>();
        Map<Integer, Row> storages = new HashMap<>();
        for (Row backup : Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.INSTANCE_ID.eq(instanceId))
                .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE))
                .orderBy(InstanceBackupModel.CREATED_AT, SortOrder.DESC)
                .orderBy(InstanceBackupModel.ID, SortOrder.DESC).all()) {
            if (InstanceBackupModel.isRestorable(backup) && readBack(backup, storages)) {
                read.add(backup);
            }
        }
        return new ReadBackBackups(read);
    }

    private static boolean readBack(@NonNull Row backup, @NonNull Map<Integer, Row> storages) {
        if (backup.get(InstanceBackupModel.SHA256) != null) {
            return true;
        }
        Integer target = backup.get(InstanceBackupModel.TARGET_ID);
        Row storage = target == null ? null
            : storages.computeIfAbsent(target, id -> Models.get(BackupTargetModel.class).findById(id));
        if (!BorgBackups.isBorg(storage)) {
            return false;
        }
        BorgChecks.Facts facts = BorgChecks.factsOf(storage);
        BorgChecks.Ran read = facts.readBack();
        Instant ended = backup.get(InstanceBackupModel.FINISHED_AT);
        // A found archive's row is written when a list finds it: only a read begun after that surely read all of it.
        Instant known = backup.get(InstanceBackupModel.CREATED_AT);
        return read != null && !facts.damaged() && ended != null && known != null && read.at().isAfter(ended)
            && read.at().isAfter(known);
    }

    boolean none() {
        return this.backups.isEmpty();
    }

    /** @return the newest one begun after {@code since} that holds every one of the folders, null for none */
    @Nullable Row holding(@NonNull Collection<String> folders, @NonNull Instant since) {
        for (Row backup : this.backups) {
            Instant began = backup.get(InstanceBackupModel.STARTED_AT);
            if (began != null && began.isAfter(since) && foldersOf(backup).containsAll(folders)) {
                return backup;
            }
        }
        return null;
    }

    /** @return the names of the app's own folders a backup holds: those in its archive and those whose files it lists */
    private static @NonNull Set<String> foldersOf(@NonNull Row backup) {
        Set<String> names = new HashSet<>(InstanceBackupModel.hostVolumesOf(backup));
        InstanceBackupModel.writeOnceOf(backup).forEach(folder -> names.add(String.valueOf(folder.get("name"))));
        return names;
    }
}
