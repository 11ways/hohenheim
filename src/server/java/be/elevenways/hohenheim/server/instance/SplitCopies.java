package be.elevenways.hohenheim.server.instance;

import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What a kept split leaves behind: the copies from before releases that still hold the old folder, and so the room of
 * every file the app removes from the volume. They go by themselves once a backup taken since that was read back holds
 * the volume's files ({@link EarlyCopies}) or their days are over ({@link ReleaseCopies}), or at once when a person
 * asks it and there is such a backup ({@link #drop}).
 *
 * AIDEV-NOTE: which copies hold it is read off when they were taken: up to the moment the split was kept
 * ({@link InstanceVolumeModel#SPLIT_KEPT_AT}). A volume kept before that was written down has the run that kept it; one
 * with neither was never split off as far as anybody knows, and nothing is said of it or deleted.
 *
 * @param volume    the volume the folder became
 * @param folder    the old folder, as its volume's name and its path there
 * @param copies    the release copies that hold it, oldest first, at least one
 * @param kept      when the split was kept: a complete backup started after it holds the volume's files
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record SplitCopies(@NonNull Row volume, @NonNull String folder, @NonNull List<Row> copies,
                          @NonNull Instant kept) {

    /** @return what a volume's kept split left, null when no split of it was kept or no copy holds the old folder */
    public static @Nullable SplitCopies of(@NonNull Row volume) {
        Instant kept = keptAt(volume);
        if (kept == null) return null;
        int instanceId = volume.get(InstanceVolumeModel.INSTANCE_ID);
        Row outer = null;
        String at = volume.get(InstanceVolumeModel.CONTAINER_PATH);
        for (Row other : InstanceVolumes.declaredFor(instanceId)) {
            String mount = other.get(InstanceVolumeModel.CONTAINER_PATH);
            if (at.startsWith(mount.replaceAll("/+$", "") + "/") && (outer == null
                    || mount.length() > ((String) outer.get(InstanceVolumeModel.CONTAINER_PATH)).length())) {
                outer = other;
            }
        }
        if (outer == null || FolderSplits.openFor(volume) != null) return null;
        String from = outer.get(InstanceVolumeModel.NAME);
        List<Row> copies = new ArrayList<>();
        for (Row copy : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(instanceId))
                .where(InstanceSnapshotModel.BEFORE_RELEASE.eq(true))
                .orderBy(InstanceSnapshotModel.ID, SortOrder.ASC).all()) {
            Instant taken = copy.get(InstanceSnapshotModel.CREATED_AT);
            if (taken == null || !InstanceSnapshots.inventoryOf(copy).containsKey(from)) continue;
            if (!taken.isAfter(kept)) copies.add(copy);
        }
        if (copies.isEmpty()) return null;
        String below = FolderSplits.below(outer.get(InstanceVolumeModel.CONTAINER_PATH), at);
        return new SplitCopies(volume, from + "/" + below, List.copyOf(copies), kept);
    }

    /** @return when the volume's split was kept, null for one never split off or whose split is open */
    private static @Nullable Instant keptAt(@NonNull Row volume) {
        Instant kept = volume.get(InstanceVolumeModel.SPLIT_KEPT_AT);
        if (kept != null || !InstanceVolumes.writeOnce(volume)) return kept;
        Row run = Models.get(OperationRunModel.class).find()
            .where(OperationRunModel.OPERATION.eq(VolumeOperations.KEEP_SPLIT.id().toString()))
            .where(OperationRunModel.SUBJECT_KEY.eq(String.valueOf((Object) volume.get(InstanceVolumeModel.ID))))
            .where(OperationRunModel.STATUS.eq(OperationRunStatus.SUCCEEDED.storageKey()))
            .orderBy(OperationRunModel.ID, SortOrder.DESC).first();
        return run == null ? null : run.get(OperationRunModel.ENDED_AT);
    }

    /** @return what they hold, until when, and whether they can go sooner */
    public @NonNull Microcopy words() {
        List<Microcopy> each = new ArrayList<>();
        for (Row copy : this.copies) {
            Long bytes = copy.get(InstanceSnapshotModel.TOTAL_BYTES);
            Microcopy one = HohenheimMicrocopy.VIOLATIONS.of(bytes == null ? "volume_split_copy_unknown"
                : "volume_split_copy").withArg("code", codeOf(copy));
            each.add(bytes == null ? one : one.withArg("bytes", bytes));
        }
        Instant newest = Objects.requireNonNull((Instant) this.copies.getLast().get(InstanceSnapshotModel.CREATED_AT));
        Map<Integer, Row> backed = this.backed(ReadBackBackups.of(this.volume.get(InstanceVolumeModel.INSTANCE_ID)));
        return Microcopy.sentences(List.of(
            this.said("volume_split_copies").withArg("count", this.copies.size())
                .withArg("until", newest.plus(ReleaseCopies.keptFor())).withArg("each", Microcopy.list(each)),
            backed.size() < this.copies.size() ? this.said("volume_split_copies_wait").withArg("since", this.kept)
                : this.said("volume_split_copies_may_go").withArg("backup", newestOf(backed))));
    }

    /**
     * Deletes the copies a kept split left, each judged again under the app's operation claim; one holding a folder no
     * such backup does stays.
     *
     * @throws Violations while a restore of the app is recorded, or no complete backup taken since that was read back
     *                    holds what one of them does, or naming how many the server did not delete
     */
    public static @NonNull Microcopy drop(@NonNull Row volume) {
        int instanceId = volume.get(InstanceVolumeModel.INSTANCE_ID);
        return FolderSplits.held(instanceId, () -> {
            Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(instanceId));
            InstanceOperationGuard.requireOperable(app);
            if (ReleaseCopies.restoreRecorded(instanceId)) {
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("instance_restore_held", app, null));
            }
            SplitCopies left = of(Objects.requireNonNull(Models.get(InstanceVolumeModel.class).findById(
                volume.get(InstanceVolumeModel.ID))));
            if (left == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_split_copies_none")
                    .withArg("name", String.valueOf((Object) volume.get(InstanceVolumeModel.NAME))));
            }
            Map<Integer, Row> backed = left.backed(ReadBackBackups.of(instanceId));
            if (backed.isEmpty()) {
                throw Violations.ofForm(left.said("volume_split_copies_no_backup").withArg("since", left.kept));
            }
            InstanceSnapshots.Pruned gone = new InstanceSnapshots(new InstanceService())
                .pruneReleaseCopies(instanceId, List.copyOf(backed.keySet()));
            CopiesRoom.count(instanceId);
            if (gone.refused() > 0) {
                throw Violations.ofForm(left.said("volume_split_copies_refused").withArg("count", gone.refused())
                    .withArg("deleted", gone.deleted()));
            }
            return left.said("volume_split_copies_gone").withArg("count", gone.deleted())
                .withArg("backup", newestOf(backed));
        });
    }

    /**
     * @return per copy, oldest first, the newest of these backups started since the split was kept that holds the
     *         volume's files and every folder the copy does; a copy none holds is left out
     */
    @NonNull Map<Integer, Row> backed(@NonNull ReadBackBackups backups) {
        Map<Integer, Row> backed = new LinkedHashMap<>();
        for (Row copy : this.copies) {
            Set<String> folders = new HashSet<>(InstanceSnapshots.inventoryOf(copy).keySet());
            folders.add(this.volume.get(InstanceVolumeModel.NAME));
            Row backup = backups.holding(folders, this.kept);
            if (backup != null) {
                backed.put(copy.get(InstanceSnapshotModel.ID), backup);
            }
        }
        return backed;
    }

    /** @return the code of the newest backup among these, at least one */
    private static @NonNull String newestOf(@NonNull Map<Integer, Row> backed) {
        return codeOf(backed.values().stream()
            .max(Comparator.comparingInt(backup -> backup.get(InstanceBackupModel.ID))).orElseThrow());
    }

    private @NonNull Microcopy said(@NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key).withArg("folder", this.folder)
            .withArg("name", String.valueOf((Object) this.volume.get(InstanceVolumeModel.NAME)));
    }

    /** @return the code of a snapshot or a backup as it stands now: no number of it is its row's for good */
    private static @NonNull String codeOf(@NonNull Row made) {
        return RecordCodes.nameUnjudged(made.getModel().getModelId(), String.valueOf((Object) made.get(
            made.getModel().getPrimaryKeyField())));
    }
}
