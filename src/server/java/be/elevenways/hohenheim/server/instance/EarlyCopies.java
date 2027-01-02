package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * The release copies of an app that go before their days are over, so that they never fill a drive by themselves
 * (Jelle, 2027-01-02: five copies of one app held 48 of 160 GB until somebody measured). Two rules, each asking for a
 * backup begun after the copy that is complete, was read back ({@link ReadBackBackups}) and holds every folder the
 * copy holds:
 * a copy from before a split that was kept goes as soon as such a backup holds the split-off volume too, the newest
 * copy as well; any other once the app's older copies hold {@link HohenheimSettings.Releases#COPIES_ROOM_PERCENT} of
 * their storage area together, or once that area is so full that its server warns of it.
 *
 * AIDEV-NOTE: what the second rule never takes: the newest copy, and the newest one of a release that took traffic (a
 * failed release after it took a copy too, so the newest alone would not undo the last update). Room that is not known
 * is no room: what was counted counts as "at least", and with nothing counted only the full area decides. An area
 * whose size or fill cannot be read makes nothing go.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class EarlyCopies {

    private EarlyCopies() {
    }

    /**
     * Deletes what may go of one app, under its claim, and writes why in its history; the caller left an app whose
     * restore is recorded alone.
     *
     * @param counted whether the copies were counted just now ({@link CopiesRoom#count}), else they are counted here
     */
    static InstanceSnapshots.@NonNull Pruned go(@NonNull InstanceSnapshots snapshots, int owner, boolean counted) {
        ReadBackBackups backups = CopiesRoom.of(owner).isEmpty() ? null : ReadBackBackups.of(owner);
        if (backups == null || backups.none()) {
            return new InstanceSnapshots.Pruned(0, 0);
        }
        InstanceSnapshots.Pruned split = ofKeptSplits(snapshots, owner, backups);
        InstanceSnapshots.Pruned older = ofOlder(snapshots, owner, backups, counted);
        return new InstanceSnapshots.Pruned(split.deleted() + older.deleted(), split.refused() + older.refused());
    }

    private static InstanceSnapshots.@NonNull Pruned ofKeptSplits(@NonNull InstanceSnapshots snapshots, int owner,
                                                                  @NonNull ReadBackBackups backups) {
        int deleted = 0;
        int refused = 0;
        for (Row volume : InstanceVolumes.declaredFor(owner)) {
            SplitCopies left = SplitCopies.of(volume);
            if (left == null) {
                continue;
            }
            InstanceSnapshots.Pruned pruned = letGo(snapshots, owner, left.backed(backups),
                HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_went_split").withArg("folder", left.folder())
                    .withArg("name", String.valueOf((Object) volume.get(InstanceVolumeModel.NAME))));
            deleted += pruned.deleted();
            refused += pruned.refused();
        }
        return new InstanceSnapshots.Pruned(deleted, refused);
    }

    /** What the older copies of an app hold on one storage area, and which of them a backup holds. */
    private record OnArea(@NonNull Row server, StorageAreas.@NonNull Area area,
                          @NonNull List<Map<String, Object>> older, @NonNull Map<Integer, Row> covered) {
    }

    private static InstanceSnapshots.@NonNull Pruned ofOlder(@NonNull InstanceSnapshots snapshots, int owner,
                                                             @NonNull ReadBackBackups backups, boolean counted) {
        List<Row> copies = CopiesRoom.of(owner);
        Set<Integer> stays = staying(copies);
        if (copies.stream().noneMatch(copy -> !stays.contains((Integer) copy.get(InstanceSnapshotModel.ID))
                && holding(backups, copy) != null)) {
            return new InstanceSnapshots.Pruned(0, 0);
        }
        if (!counted) {
            CopiesRoom.count(owner);
            copies = CopiesRoom.of(owner);
        }
        Map<String, OnArea> areas = new LinkedHashMap<>();
        Map<String, Row> servers = new HashMap<>();
        Map<String, Function<String, StorageAreas.Area>> places = new HashMap<>();
        for (Row copy : copies) {
            int id = copy.get(InstanceSnapshotModel.ID);
            if (stays.contains(id)) {
                continue;
            }
            Row backup = holding(backups, copy);
            for (Map<String, Object> entry : InstanceSnapshots.inventoryOf(copy).values()) {
                if (!(entry.get(InstanceSnapshots.HOST_SNAPSHOT) instanceof String path)
                        || !(entry.get(InstanceSnapshots.HOST_SERVER) instanceof String name)) {
                    continue;
                }
                Row server = servers.computeIfAbsent(name, each -> Models.get(HostModel.class).findByName(each));
                if (server == null) {
                    continue;
                }
                StorageAreas.Area area = places.computeIfAbsent(name, each -> InstanceVolumes.areasOfCopies(server))
                    .apply(path);
                OnArea on = areas.computeIfAbsent(name + "\n" + area.mount(), key -> new OnArea(server, area,
                    new ArrayList<>(), new LinkedHashMap<>()));
                on.older.add(entry);
                if (backup != null) {
                    on.covered.put(id, backup);
                }
            }
        }
        int deleted = 0;
        int refused = 0;
        Set<Integer> gone = new HashSet<>();
        for (OnArea on : areas.values()) {
            on.covered.keySet().removeAll(gone);
            Microcopy why = on.covered.isEmpty() ? null : why(on);
            if (why == null) {
                continue;
            }
            InstanceSnapshots.Pruned pruned = letGo(snapshots, owner, on.covered, why);
            gone.addAll(on.covered.keySet());
            deleted += pruned.deleted();
            refused += pruned.refused();
        }
        return new InstanceSnapshots.Pruned(deleted, refused);
    }

    /** @return why the older copies on an area go now, null while they hold little there and it has room */
    private static @Nullable Microcopy why(@NonNull OnArea on) {
        DiskSpace space = StorageAreas.spaceOf(on.server, on.area);
        if (space == null) {
            return null;
        }
        CopiesRoom.Held held = CopiesRoom.Held.of(on.older, true);
        int share = Objects.requireNonNullElse(Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Releases.COPIES_ROOM_PERCENT), 0);
        boolean much = share > 0 && held.bytes() != null && held.bytes() >= space.totalBytes() / 100.0 * share;
        if (!much && space.fill().severity() == null) {
            return null;
        }
        return held.into(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of(much ? "release_copies_went_room"
                : "release_copies_went_full"), "room", "how")
            .withArg("area", on.area.words()).withArg("share", Percent.of(share)).withArg("full", space.percentUsed());
    }

    private static @Nullable Row holding(@NonNull ReadBackBackups backups, @NonNull Row copy) {
        return backups.holding(InstanceSnapshots.inventoryOf(copy).keySet(), CopiesRoom.takenAt(copy));
    }

    /**
     * @param copies an app's copies, newest first
     * @return the ids of those the app needs to be rolled back: the newest, and the newest of a release that served
     */
    private static @NonNull Set<Integer> staying(@NonNull List<Row> copies) {
        Set<Integer> stays = new HashSet<>();
        for (Row copy : copies) {
            Integer release = copy.get(InstanceSnapshotModel.RELEASE_OPERATION_ID);
            Row operation = release == null ? null : Models.get(ReleaseOperationModel.class).findById(release);
            boolean served = operation != null && ReleaseOperationModel.TRAFFIC_TAKEN_STATUSES.contains(
                String.valueOf((Object) operation.get(ReleaseOperationModel.STATUS)));
            if (stays.isEmpty() || served) {
                stays.add(copy.get(InstanceSnapshotModel.ID));
            }
            if (served) {
                break;
            }
        }
        return stays;
    }

    /**
     * Deletes copies, each by the backup that holds all it did: the app's history gets a line per such backup, so none
     * says a backup holds what only another does.
     */
    private static InstanceSnapshots.@NonNull Pruned letGo(@NonNull InstanceSnapshots snapshots, int owner,
                                                           @NonNull Map<Integer, Row> backed, @NonNull Microcopy why) {
        Map<Integer, Row> backups = new LinkedHashMap<>();
        Map<Integer, List<Integer>> byBackup = new LinkedHashMap<>();
        backed.forEach((copy, backup) -> {
            backups.put(backup.get(InstanceBackupModel.ID), backup);
            byBackup.computeIfAbsent(backup.get(InstanceBackupModel.ID), id -> new ArrayList<>()).add(copy);
        });
        int deleted = 0;
        int refused = 0;
        for (Map.Entry<Integer, List<Integer>> going : byBackup.entrySet()) {
            InstanceSnapshots.Pruned pruned = snapshots.pruneReleaseCopies(owner, going.getValue());
            deleted += pruned.deleted();
            refused += pruned.refused();
            tell(owner, pruned, why.withArg("backup", RecordCodes.nameUnjudged(
                InstanceBackupModel.MODEL_ID, String.valueOf(going.getKey())))
                .withArg("at", Objects.requireNonNull(InstanceBackupModel.madeAt(backups.get(going.getKey())))));
        }
        return new InstanceSnapshots.Pruned(deleted, refused);
    }

    /** Writes in the app's history that copies went early and why; nothing when none did. */
    private static void tell(int owner, InstanceSnapshots.@NonNull Pruned pruned, @NonNull Microcopy why) {
        if (pruned.deleted() == 0) {
            return;
        }
        String line = Objects.requireNonNull(StoredRefusalWords.line(why.withArg("count", pruned.deleted())));
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.RELEASE_COPIES, () -> History.event(
            Models.get(InstanceModel.class), owner, Change.fact(HohenheimActivityAction.RELEASE_COPIES_WENT,
                Map.of(HohenheimActivityAction.REASON_KEY, line))));
        Blast.log("RELEASE COPIES:", pruned.deleted(), "of app", owner, "went early -", why.key());
    }
}
