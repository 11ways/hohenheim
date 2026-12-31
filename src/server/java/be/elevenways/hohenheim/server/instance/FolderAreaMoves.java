package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.FolderMoveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.files.FileFailure;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * THE move of one folder of an app from the storage area it lives on to another area of the same server: refused in
 * words before anything stops, then the app stopped, the folder copied, every entry compared, the folder's row
 * switched, the old folder removed and the app started again.
 *
 * AIDEV-NOTE: never half-done. Until the switch the folder's row names the old area and the old folder holds every
 * file, so a failure removes what the new area got and hands the app back as it ran; after the switch the app runs on
 * the new folder, and an old folder that could not be removed is only litter, said in the answer, never data lost.
 * A controller that dies in between leaves the move's journal ({@link FolderMoveModel}, written before the app
 * stops): its settle ({@link #settleInterrupted}, at boot or by the status sweep once the dead claim expired) removes
 * what the target got and the copies the move held, hands the app back on its old folder as it ran, and records that
 * the move did not happen (past the switch: removes the old folder instead). A copy it cannot remove is said in an
 * inbox item naming its place and size, since no folder's size counts it.
 * The copy is read from the area kind's own hold (a snapshot, or the XFS copy made while the app stands stopped), the
 * way a backup reads it, and the new folder is read back the same way and compared entry by entry (kind, size, owner,
 * mode) with the check the named-volume move makes (ContainerVolumeMoves.requireSame). Each hold is named by the
 * journal ({@link #holdLabel}), so a restart finds it again.
 *
 * AIDEV-NOTE: kept snapshots of the folder that lie beside it (btrfs, XFS) stay on the area it leaves and are still
 * put back by a copy, so the answer does not count them; one lying inside the folder itself (a ZFS dataset's) goes
 * with the old folder, so a move deleting any is refused in words before anything stops unless its caller passed
 * {@code drop_snapshots}, and the answer counts those. Found in R18 (D4): every kept snapshot used to be counted as
 * one that "can no longer be put back in place", which snapshot_restore then did.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class FolderAreaMoves {

    private final @NonNull InstanceService instances;

    public FolderAreaMoves() {
        this(new InstanceService());
    }

    FolderAreaMoves(@NonNull InstanceService instances) {
        this.instances = instances;
    }

    /**
     * What a move did.
     *
     * @param name     the folder's name
     * @param from     the area it left
     * @param to       the area it lives on now
     * @param entries  the entries compared
     * @param bytes    the bytes their files hold
     * @param leftover the old folder's path when it could not be removed, null when it went
     * @param deleted  the kept snapshots of the folder that lay inside the old folder and went with it
     */
    public record Moved(@NonNull String name, StorageAreas.@NonNull Area from, StorageAreas.@NonNull Area to,
                        long entries, long bytes, @Nullable String leftover, int deleted) {

        /** @return the move as its answer says it */
        public @NonNull Microcopy words() {
            Microcopy moved = HohenheimMicrocopy.STORAGE_AREA.of("moved").withArg("name", this.name)
                .withArg("from", this.from.words()).withArg("to", this.to.words()).withArg("entries", this.entries)
                .withArg("bytes", this.bytes);
            if (this.leftover != null) {
                moved = HohenheimMicrocopy.STORAGE_AREA.of("moved_leftover").withArg("moved", moved)
                    .withArg("path", this.leftover);
            }
            if (this.deleted == 0) {
                return moved;
            }
            return HohenheimMicrocopy.STORAGE_AREA.of("moved_snapshots_deleted").withArg("moved", moved)
                .withArg("count", this.deleted).withArg("area", this.from.words());
        }
    }

    /**
     * Moves one declared folder onto the server's area of that name or mount point; an app that ran is stopped for
     * the copy and started again on its new folder.
     *
     * @param dropSnapshots whether the caller accepts that kept snapshots lying inside the folder go with it
     * @throws Violations naming why before anything stopped (the same area, an area that cannot hold the folder or its
     *                    size limit or in-place mark, room short, its use unknown, kept snapshots it would delete
     *                    without {@code dropSnapshots}, an app that cannot be stopped and started), or
     *                    {@code volume_area_move_failed} with the cause, the app handed back as it ran
     */
    public @NonNull Moved move(@NonNull Row volume, @NonNull String area, boolean dropSnapshots) {
        int ownerId = volume.get(InstanceVolumeModel.INSTANCE_ID);
        int volumeId = volume.get(InstanceVolumeModel.ID);
        // Held open as a maintenance window for its whole span, the journal's end and the history line after its app's
        // window included: a stop in its middle waits for it while the datasource is open (rehearsal R18B N1, P4).
        try (InstanceMaintenanceWindow.Open held = InstanceMaintenanceWindow.opened()) {
            return ContainerVolumeMoves.exclusiveInOwnScope(this.instances, ownerId,
                () -> this.moveLocked(volumeId, area, dropSnapshots));
        }
    }

    private @NonNull Moved moveLocked(int volumeId, @NonNull String area, boolean dropSnapshots) {
        Row volume = Models.get(InstanceVolumeModel.class).findById(volumeId);
        if (volume == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unknown").withArg("name", volumeId));
        }
        int ownerId = volume.get(InstanceVolumeModel.INSTANCE_ID);
        String name = volume.get(InstanceVolumeModel.NAME);
        Row owner = Models.get(InstanceModel.class).findById(ownerId);
        if (owner == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("unknown_instance"));
        }
        InstanceOperationGuard.requireOperable(owner);
        Microcopy unmoved = ContainerVolumeMoves.deployRefusal(owner);
        if (unmoved != null) {
            // Its start after the move would be a deploy, which its named volumes refuse: said before anything stops.
            throw Violations.ofForm(unmoved);
        }
        // AIDEV-NOTE: an application runs no container itself; the release that serves it was made with its folders'
        // paths, and starting it again (what its converge does for an unchanged source) keeps them: measured in
        // DiskPoolJourneyTest, the release still bound the old path after the row switched. Until a move makes a
        // release on the moved folder, it is refused in words before anything stops; volume_set's area places a
        // new folder where it belongs in one act.
        if (InstanceKinds.isReleaseManaged(owner.get(InstanceModel.KIND))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_area_move_releases")
                .withArg("name", name).withArg("app", String.valueOf((Object) owner.get(InstanceModel.NAME))));
        }
        Resolved resolved = this.instances.resolve(ownerId);
        String serverName = HostModel.nameOf(resolved.serverId());
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_host_unknown")
                .withArg("name", serverName));
        }
        InstanceVolumes.Located from = InstanceVolumes.locate(volume, server);
        StorageAreas.Area to = StorageAreas.named(server, area);
        String target = InstanceVolumes.pathOn(to, ownerId, name);
        requireMovable(volume, server, from, to);
        VolumeOperations source = StorageAreas.operations(server, from.area());
        VolumeOperations destination = StorageAreas.operations(server, to);
        Long limit = volume.get(InstanceVolumeModel.QUOTA_BYTES);
        long used = source.measure(from.hostPath(), limit);
        if (used < 0) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_area_use_unknown")
                .withArg("name", name).withArg("area", from.area().words()));
        }
        long needed = requireRoom(name, to, destination, used);
        long free = destination.availableBytes(to.root());
        Path stagingRoot = InstanceBackups.stagingRoot();
        long staged = RestoreCapacity.roomIn(stagingRoot);
        if (staged < 2 * needed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_area_room_staging")
                .withArg("name", name).withArg("needed", 2 * needed).withArg("available", Math.max(0, staged)));
        }
        // Kept snapshots of this folder stay on the area it leaves; one lying inside the folder goes with it, which
        // only a caller naming that loss may ask.
        List<String> keptSnapshots = InstanceSnapshots.keptOfFolder(ownerId, name, serverName);
        int deleted = (int) keptSnapshots.stream().filter(path -> path.startsWith(from.hostPath() + "/")).count();
        if (deleted > 0 && !dropSnapshots) {
            throw Violations.ofField("drop_snapshots", null, HohenheimMicrocopy.VIOLATIONS.of(
                    "volume_area_snapshots_deleted").withArg("name", name).withArg("count", deleted)
                .withArg("area", from.area().words()));
        }
        InstanceStatus live = resolved.liveStatus();
        if (live.state() == ContainerState.UNREACHABLE) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_unreachable")
                .withArg("name", String.valueOf((Object) owner.get(InstanceModel.NAME))));
        }
        boolean wasRunning = live.running();
        String before = String.valueOf((Object) owner.get(InstanceModel.STATUS));
        Path staging = stagingRoot.resolve("area-move-" + volumeId + "-" + UtcStamp.now());
        long[] totals = new long[2];
        boolean[] switched = new boolean[1];
        String[] leftover = new String[1];
        int journal = journal(ownerId, volumeId, from, to, wasRunning ? InstanceModel.STATUS_STOPPED : before,
            wasRunning);
        try {
            // Stopped for the copy: a folder is one point in time only while nothing writes it, on every kind.
            InstanceMaintenanceWindow.run(this.instances, resolved,
                new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_RESTORING, wasRunning,
                    wasRunning ? InstanceModel.STATUS_STOPPED : before, wasRunning,
                    InstanceMaintenanceWindow.Failure.HAND_BACK),
                () -> {
                    Files.createDirectories(staging);
                    Path carried = staging.resolve("from.tar");
                    archived(ownerId, name, source, from.area(), from.hostPath(), holdLabel(journal, FROM_SIDE),
                        carried, free);
                    // A folder the move did not make is never removed by it: one found there stays as it was.
                    boolean found = false;
                    try {
                        if (!InstanceVolumes.makeOn(server, to, volume, target)) {
                            found = true;
                            throw new IOException("a folder is already at " + target + " on " + serverName
                                + " though nothing declared it there; remove it before the move");
                        }
                        madeTarget(journal, target);
                        destination.restore(target, carried, null, false);
                        Path landed = staging.resolve("to.tar");
                        archived(ownerId, name, destination, to, target, holdLabel(journal, TO_SIDE), landed, free);
                        long[] checked = ContainerVolumeMoves.requireSame(owner, name, source.listingOf(carried),
                            destination.listingOf(landed));
                        totals[0] = checked[0];
                        totals[1] = checked[1];
                        InstanceVolumes.switchArea(volume, to, target);
                        switched[0] = true;
                    } catch (IOException | RuntimeException failed) {
                        if (found) {
                            throw failed;
                        }
                        try {
                            destination.destroy(target);
                        } catch (RuntimeException kept) {
                            failed.addSuppressed(kept);
                        }
                        throw failed;
                    }
                    try {
                        source.destroy(from.hostPath());
                    } catch (RuntimeException kept) {
                        leftover[0] = from.hostPath();
                        Blast.log("VOLUMES: the moved folder", from.hostPath(), "could not be removed -",
                            kept.getMessage());
                    }
                    try {
                        InstanceVolumes.pruneOwnerOn(server, ownerId);
                    } catch (RuntimeException kept) {
                        // Only an empty owner folder left behind on the old area: litter, never the move's failure.
                        Blast.log("VOLUMES: could not prune the owner folder of", ownerId, "-", kept.getMessage());
                    }
                });
        } catch (IOException | RuntimeException failed) {
            endJournal(journal);
            Blast.log("FILES: the folder move of", name, "of instance", ownerId, "to", to.root(), "failed -",
                HohenheimViolations.reasonOf(failed));
            Microcopy why = InstanceBackups.captureWords(owner, failed);
            if (!switched[0]) {
                // The heading of the move's history says it did not happen, never the move's past tense (R18 D2); its
                // reason is kept as words, each reader reading it in their own language.
                History.event(Models.get(InstanceModel.class), ownerId, Change.fact(
                    HohenheimActivityAction.VOLUME_MOVE_FAILED, Map.of(HohenheimActivityAction.VOLUME_KEY, name,
                        HohenheimActivityAction.REASON_KEY, ConsoleRedaction.storedLine(why,
                            ConsoleRedaction.secretsOf(ownerId), FileFailure.UNNAMED.words()))));
            }
            // Every refusal of a move that did not happen is said as one: the folder named, where it stays, and why
            // in words, never a step's bare text cut where its process ended (rehearsal R18B P4: "... on the Btrfs
            // backend:"). Past the switch only its start failed.
            Violations refused = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(switched[0]
                    ? "volume_area_moved_not_started" : "volume_area_move_failed")
                .withArg("name", name).withArg("area", to.words())
                .withArg("reason", why));
            refused.initCause(failed);
            throw refused;
        } finally {
            FileTrees.deleteQuietly(staging);
        }
        endJournal(journal);
        Blast.log("VOLUMES: moved folder", name, "of instance", ownerId, "from", from.area().root(), "to",
            to.root());
        return new Moved(name, from.area(), to, totals[0], totals[1], leftover[0], deleted);
    }

    /**
     * Writes a move's journal before its app stops: what a controller restart in its middle reads to undo it. The
     * target folder is added once the move made it ({@link #madeTarget}), so a restart never removes a folder the move
     * found there.
     *
     * @return the journal's row
     */
    private static int journal(int ownerId, int volumeId, InstanceVolumes.@NonNull Located from,
                               StorageAreas.@NonNull Area to, @NonNull String settled, boolean restart) {
        FolderMoveModel model = Models.get(FolderMoveModel.class);
        // A journal a crashed settle left for this folder is no move in flight: the claim held here says so.
        model.find().where(FolderMoveModel.VOLUME_ID.eq(volumeId)).delete();
        Row row = model.createEmptyRow();
        row.set(FolderMoveModel.INSTANCE_ID, ownerId);
        row.set(FolderMoveModel.VOLUME_ID, volumeId);
        row.set(FolderMoveModel.FROM_AREA_ID, from.area().id());
        row.set(FolderMoveModel.FROM_PATH, from.hostPath());
        row.set(FolderMoveModel.TO_AREA_ID, to.id());
        row.set(FolderMoveModel.SETTLED_STATUS, settled);
        row.set(FolderMoveModel.RESTART, restart);
        model.save(row);
        return row.get(FolderMoveModel.ID);
    }

    /** Notes in a move's journal the target folder the move made, which a restart then removes. */
    private static void madeTarget(int journal, @NonNull String target) {
        Models.get(FolderMoveModel.class).find().where(FolderMoveModel.ID.eq(journal))
            .assign(FolderMoveModel.TO_PATH, target).updateAll();
    }

    /** Removes a move's journal once the move ended, either way, in this process. */
    private static void endJournal(int journal) {
        Models.get(FolderMoveModel.class).find().where(FolderMoveModel.ID.eq(journal)).delete();
    }

    /**
     * Settles an app a controller restart left in the middle of a folder's move (its journal says so): the copies the
     * move held and what the target area got are removed, or, past the switch, the old folder; the app is handed back
     * as it ran before the move, on the folder its row names, and its history says the move did not happen (or that
     * it was finished). A held copy that cannot be removed is said in an inbox item.
     *
     * @return false when the app has no move journal: its interrupted status is another operation's
     */
    static boolean settleInterrupted(@NonNull InstanceService instances, @NonNull Resolved resolved) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        FolderMoveModel model = Models.get(FolderMoveModel.class);
        List<Row> moves = model.find().where(FolderMoveModel.INSTANCE_ID.eq(instanceId)).all();
        if (moves.isEmpty()) {
            return false;
        }
        String serverName = HostModel.nameOf(resolved.serverId());
        Row server = Objects.requireNonNull(Models.get(HostModel.class).findByName(serverName));
        String settled = InstanceModel.STATUS_STOPPED;
        boolean restart = false;
        for (Row move : moves) {
            settled = Objects.requireNonNullElse(move.get(FolderMoveModel.SETTLED_STATUS), settled);
            restart |= Boolean.TRUE.equals(move.get(FolderMoveModel.RESTART));
            Row volume = Models.get(InstanceVolumeModel.class).findById(move.get(FolderMoveModel.VOLUME_ID));
            boolean switched = volume != null
                && Objects.equals(volume.get(InstanceVolumeModel.AREA_ID), move.get(FolderMoveModel.TO_AREA_ID))
                && Objects.equals(volume.get(InstanceVolumeModel.HOST_PATH), move.get(FolderMoveModel.TO_PATH));
            Integer litterArea = move.get(switched ? FolderMoveModel.FROM_AREA_ID : FolderMoveModel.TO_AREA_ID);
            String litter = move.get(switched ? FolderMoveModel.FROM_PATH : FolderMoveModel.TO_PATH);
            StorageAreas.Area area = litterArea == null ? null : StorageAreas.byId(server, litterArea);
            // The copies first: one of a ZFS folder lies inside the folder removed below.
            removeHold(instances, instanceId, server, move, FolderMoveModel.FROM_AREA_ID, FolderMoveModel.FROM_PATH,
                FROM_SIDE);
            removeHold(instances, instanceId, server, move, FolderMoveModel.TO_AREA_ID, FolderMoveModel.TO_PATH,
                TO_SIDE);
            if (litter != null && area == null) {
                Blast.log("VOLUMES: the interrupted move's folder", litter, "lies on an area", litterArea,
                    "that is no area of", serverName, "any more; it is left where it is");
            } else if (litter != null) {
                try {
                    StorageAreas.operations(server, area).destroy(litter);
                } catch (RuntimeException kept) {
                    Blast.log("VOLUMES: the interrupted move's folder", litter, "could not be removed -",
                        kept.getMessage());
                }
            }
            if (volume != null) {
                History.event(Models.get(InstanceModel.class), instanceId, Change.fact(switched
                        ? HohenheimActivityAction.VOLUME_REDECLARED : HohenheimActivityAction.VOLUME_MOVE_UNDONE,
                    Map.of(HohenheimActivityAction.VOLUME_KEY, String.valueOf((Object) volume.get(
                        InstanceVolumeModel.NAME)))));
            }
            model.find().where(FolderMoveModel.ID.eq(move.get(FolderMoveModel.ID))).delete();
        }
        String name = resolved.row().get(InstanceModel.NAME);
        InstanceOperationGuard.stampSettled(instances.leases(), instanceId, resolved.serverId(), settled, name);
        if (restart) {
            try {
                TenantWrites.inAuthorizedOperation(() -> instances.deploy(instanceId));
            } catch (RuntimeException failed) {
                Blast.log("VOLUMES: could not start", name, "again after its interrupted move -",
                    failed.getMessage());
            }
        }
        Blast.log("VOLUMES: settled the interrupted folder move of", name, "->", settled);
        return true;
    }

    /**
     * @return the room a copy of this many bytes is asked to have free on the area, headroom included
     * @throws Violations {@code volume_area_room} or {@code volume_area_room_unknown}, naming the folder and the area
     */
    static long requireRoom(@NonNull String name, StorageAreas.@NonNull Area to, @NonNull VolumeOperations on,
                            long bytes) {
        long needed = (long) (bytes * RestoreCapacity.HEADROOM_FACTOR);
        long free = on.availableBytes(to.root());
        if (free < 0) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_area_room_unknown")
                .withArg("name", name).withArg("area", to.words()));
        }
        if (free < needed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_area_room")
                .withArg("name", name).withArg("area", to.words()).withArg("needed", needed)
                .withArg("available", free));
        }
        return needed;
    }

    /**
     * @throws Violations before anything stops: {@code volume_area_same}, {@code volume_area_unusable} for an area
     *                    whose kind holds no folder with a size limit, {@code volume_in_place_unsupported} for an
     *                    in-place mark the area cannot keep
     */
    private static void requireMovable(@NonNull Row volume, @NonNull Row server, InstanceVolumes.@NonNull Located from,
                                       StorageAreas.@NonNull Area to) {
        String name = volume.get(InstanceVolumeModel.NAME);
        if (from.area().id() == to.id()) {
            throw Violations.ofField("area", to.root(), HohenheimMicrocopy.VIOLATIONS.of("volume_area_same")
                .withArg("name", name).withArg("area", to.words()));
        }
        if (!to.kind().supportsQuota()) {
            throw Violations.ofField("area", to.root(), HohenheimMicrocopy.VIOLATIONS.of("volume_area_unusable")
                .withArg("name", name).withArg("area", to.words()).withArg("kind", to.kind().label()));
        }
        if (Boolean.TRUE.equals(volume.get(InstanceVolumeModel.IN_PLACE)) && !to.kind().supportsOverwriteInPlace()) {
            throw Violations.ofField("area", to.root(), HohenheimMicrocopy.VIOLATIONS.of("volume_in_place_unsupported")
                .withArg("name", name).withArg("host", String.valueOf((Object) server.get(HostModel.NAME)))
                .withArg("backend", to.kind().label()));
        }
    }

    /** The side of a move a hold copies: the folder it leaves. */
    public static final String FROM_SIDE = "from";

    /** The side of a move a hold copies: the folder it made. */
    private static final String TO_SIDE = "to";

    /** @return the label of the copy a move holds of one side, named by its journal so a restart finds it */
    public static @NonNull String holdLabel(int journal, @NonNull String side) {
        return "move-" + journal + "-" + side;
    }

    /**
     * Archives a folder through its area kind's own hold, the hold removed whatever the archive did; a hold it cannot
     * remove is said in an inbox item. A copy an earlier move under the same journal number left is removed first.
     */
    private void archived(int ownerId, @NonNull String folder, @NonNull VolumeOperations operations,
                          StorageAreas.@NonNull Area area, @NonNull String hostPath, @NonNull String label,
                          @NonNull Path target, long maxBytes) {
        operations.deleteSnapshot(operations.holdPath(hostPath, label));
        String held = operations.hold(hostPath, label);
        try {
            operations.archive(held, target, maxBytes);
        } finally {
            try {
                operations.deleteSnapshot(held);
            } catch (RuntimeException kept) {
                leftBehind(this.instances, ownerId, folder, area, operations, hostPath, held, kept);
            }
        }
    }

    /** Removes the copy an interrupted move held of one side, when the journal names that side's folder. */
    private static void removeHold(@NonNull InstanceService instances, int instanceId, @NonNull Row server,
                                   @NonNull Row move, @NonNull IntegerField areaField, @NonNull StringField pathField,
                                   @NonNull String side) {
        Integer areaId = move.get(areaField);
        String folder = move.get(pathField);
        StorageAreas.Area area = areaId == null ? null : StorageAreas.byId(server, areaId);
        if (folder == null || area == null) {
            return;   // the side was never made, or its area was given up (said by the folder's own step)
        }
        VolumeOperations operations = StorageAreas.operations(server, area);
        String held = operations.holdPath(folder, holdLabel(move.get(FolderMoveModel.ID), side));
        try {
            operations.deleteSnapshot(held);
        } catch (RuntimeException kept) {
            Row volume = Models.get(InstanceVolumeModel.class).findById(move.get(FolderMoveModel.VOLUME_ID));
            String name = volume == null ? folder : String.valueOf((Object) volume.get(InstanceVolumeModel.NAME));
            leftBehind(instances, instanceId, name, area, operations, folder, held, kept);
        }
    }

    /**
     * Says a copy a move held and could not remove in an inbox item naming its place and size, once the app's claim
     * is given back: no folder's size counts it (R18 D1, 574 MB found by hand).
     */
    private static void leftBehind(@NonNull InstanceService instances, int instanceId, @NonNull String folder,
                                   StorageAreas.@NonNull Area area, @NonNull VolumeOperations operations,
                                   @NonNull String hostPath, @NonNull String held, @NonNull RuntimeException kept) {
        long bytes = measured(operations, held);
        if (bytes < 0) {
            bytes = measured(operations, hostPath);   // the copy holds what the folder held
        }
        Blast.log("VOLUMES: the move's copy", held, "could not be removed -", kept.getMessage());
        Row owner = Models.get(InstanceModel.class).findById(instanceId);
        String app = owner == null ? String.valueOf(instanceId) : OwnedInstances.knownAs(owner).said();
        Microcopy body = HohenheimMicrocopy.ALERT.of(bytes < 0 ? "folder_move_leftover_body_unmeasured"
                : "folder_move_leftover_body").withArg("name", folder).withArg("app", app)
            .withArg("area", area.words()).withArg("path", held).withArg("bytes", Math.max(0, bytes))
            .withArg("reason", HohenheimViolations.reasonOf(kept));
        Microcopy subject = HohenheimMicrocopy.ALERT.of("folder_move_leftover_subject").withArg("name", folder)
            .withArg("app", app);
        instances.operations().afterRelease(instanceId, () -> Alerts.trySend(NotificationEvents.FOLDER_MOVE_LEFTOVER,
            Alerts.about(InstanceModel.MODEL_ID, instanceId), subject, body));
    }

    /** @return the bytes a path holds as its area counts them, -1 when it could not say */
    private static long measured(@NonNull VolumeOperations operations, @NonNull String path) {
        try {
            return operations.usage(path);
        } catch (RuntimeException unmeasured) {
            return -1;
        }
    }
}
