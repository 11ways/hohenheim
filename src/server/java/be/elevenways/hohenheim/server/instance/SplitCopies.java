package be.elevenways.hohenheim.server.instance;

import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.hohenheim.HohenheimMicrocopy;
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
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * What a kept split leaves behind: the copies from before releases that still hold the old folder, and so the room of
 * every file the app removes from the volume. They go by themselves ({@link ReleaseCopies}), or at once when a person
 * asks it and a backup taken since holds the volume's files ({@link #drop}).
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
        Row backup = this.backup();
        return Microcopy.sentences(List.of(
            this.said("volume_split_copies").withArg("count", this.copies.size())
                .withArg("until", newest.plus(ReleaseCopies.KEPT_FOR)).withArg("each", Microcopy.list(each)),
            backup == null ? this.said("volume_split_copies_wait").withArg("since", this.kept)
                : this.said("volume_split_copies_may_go").withArg("backup", InstanceBackupModel.CODE.prefix()
                    + backup.get(InstanceBackupModel.ID))));
    }

    /**
     * Deletes the copies a kept split left, each judged again under the app's operation claim.
     *
     * @throws Violations while no complete backup taken since holds the volume's files, or naming how many the server
     *                    did not delete
     */
    public static @NonNull Microcopy drop(@NonNull Row volume) {
        int instanceId = volume.get(InstanceVolumeModel.INSTANCE_ID);
        return FolderSplits.held(instanceId, () -> {
            InstanceOperationGuard.requireOperable(Objects.requireNonNull(
                Models.get(InstanceModel.class).findById(instanceId)));
            SplitCopies left = of(Objects.requireNonNull(Models.get(InstanceVolumeModel.class).findById(
                volume.get(InstanceVolumeModel.ID))));
            if (left == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_split_copies_none")
                    .withArg("name", String.valueOf((Object) volume.get(InstanceVolumeModel.NAME))));
            }
            Row backup = left.backup();
            if (backup == null) {
                throw Violations.ofForm(left.said("volume_split_copies_no_backup").withArg("since", left.kept));
            }
            List<Integer> ids = left.copies.stream().map(copy -> (Integer) copy.get(InstanceSnapshotModel.ID)).toList();
            InstanceSnapshots.Pruned gone = new InstanceSnapshots(new InstanceService())
                .pruneReleaseCopies(instanceId, ids);
            ReleaseCopies.countRoom(instanceId);
            if (gone.refused() > 0) {
                throw Violations.ofForm(left.said("volume_split_copies_refused").withArg("count", gone.refused())
                    .withArg("deleted", gone.deleted()));
            }
            return left.said("volume_split_copies_gone").withArg("count", gone.deleted())
                .withArg("backup", InstanceBackupModel.CODE.prefix() + backup.get(InstanceBackupModel.ID));
        });
    }

    /** @return the newest complete backup started since that holds the volume's files, null for none */
    private @Nullable Row backup() {
        String name = this.volume.get(InstanceVolumeModel.NAME);
        for (Row backup : Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.INSTANCE_ID.eq(this.volume.get(InstanceVolumeModel.INSTANCE_ID)))
                .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE))
                .orderBy(InstanceBackupModel.ID, SortOrder.DESC).all()) {
            Instant started = backup.get(InstanceBackupModel.STARTED_AT);
            if (started != null && started.isAfter(this.kept) && InstanceBackupModel.writeOnceOf(backup).stream()
                    .anyMatch(folder -> name.equals(folder.get("name")))) {
                return backup;
            }
        }
        return null;
    }

    private @NonNull Microcopy said(@NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key).withArg("folder", this.folder)
            .withArg("name", String.valueOf((Object) this.volume.get(InstanceVolumeModel.NAME)));
    }

    private static @NonNull String codeOf(@NonNull Row copy) {
        return InstanceSnapshotModel.CODE.prefix() + copy.get(InstanceSnapshotModel.ID);
    }
}
