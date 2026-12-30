package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.Retention;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.GuestSwap;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.LandingSupport;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.RootDiskSizeSupport;
import be.elevenways.hohenheim.server.runtime.VolumeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.WorkloadLiveness;
import be.elevenways.hohenheim.instance.NamedVolumeSettings;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import java.util.HashMap;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.RefusalReports;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Driver-level snapshots of one instance's volumes: a container's own volumes captured cold (the EXPLICIT
 * consistency model -- the workload is stopped for the copy, then started again so port claims stay honest), its
 * declared host volumes snapshotted at one instant while it is held still the way its kind says (SnapshotPause) and
 * KEPT as those read-only snapshots on the host's volume storage, and verified in-place restore. Snapshots live on the
 * CONTROLLER host and die with it; they are not backups and the model split enforces that distinction.
 *
 * AIDEV-NOTE: a folder's snapshot is the volume backend's own snapshot, never a tar of it on the main disk (R9 P7: a
 * 223 MB tar per snapshot on /, 4.3 GB for a world): instant, and costing no room until files change. Its restore puts
 * the folder back from it ({@link InstanceVolumes#revertAll}); a snapshot taken before (its inventory naming a tar)
 * still restores from its tar.
 *
 * AIDEV-NOTE: restore REFUSES before changing ANY live state: payload checksums, the settings/inventory mapping and
 * daemon capacity are all verified while the workload still runs untouched. Then the replace keeps a way back
 * ({@link #replaceVolumes}): the app is back as it was, running if it ran, whenever the restore cannot finish.
 */
public final class InstanceSnapshots {

    private static final Retention.InstanceCaptures RETENTION = new Retention.InstanceCaptures(
            InstanceSnapshotModel.class,
        InstanceSnapshotModel.ID, InstanceSnapshotModel.INSTANCE_ID, InstanceSnapshotModel.STATUS,
        InstanceSnapshotModel.STATUS_COMPLETE, HohenheimSettings.Backup.SNAPSHOT_RETENTION, "SNAPSHOT");

    /** The inventory key marking a declared host volume's entry ({@link InstanceVolumes}). */
    static final String HOST_ENTRY = "host";

    /** The inventory key of a host volume kept as the volume backend's snapshot: its host path. */
    static final String HOST_SNAPSHOT = "snapshot";

    /** The inventory key naming the server whose volume storage holds a kept host volume snapshot. */
    static final String HOST_SERVER = "server";

    private final @NonNull InstanceService instances;

    public InstanceSnapshots() {
        this(new InstanceService());
    }

    InstanceSnapshots(@NonNull InstanceService instances) {
        this.instances = instances;
    }

    /**
     * Capture every volume of the instance into a new snapshot (cold when a container volume is captured: a running
     * workload is stopped for the copy and started after; its host volumes held still for their snapshot's instant
     * alone, {@link SnapshotPause}).
     *
     * @return the snapshot row id
     * @throws Violations naming the refusal or failure
     */
    public int create(int instanceId, @Nullable String note) {
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.SNAPSHOTS);
        int snapshotId = this.instances.operations().exclusive(instanceId,
            InstanceOperationLock.Contention.REFUSE, () -> createLocked(instanceId, note));
        // Written here, once, on success, whichever surface asked; no surface writes one of its own.
        History.event(Models.get(InstanceModel.class), instanceId,
            Change.fact(HohenheimActivityAction.SNAPSHOT, Map.of(HohenheimActivityAction.SNAPSHOT_KEY, snapshotId)));
        return snapshotId;
    }

    /** {@link #create}'s body; the caller holds the instance's operation lock. */
    private int createLocked(int instanceId, @Nullable String note) {
        Resolved resolved = this.instances.resolve(instanceId);
        InstanceOperationGuard.requireOperable(resolved.row());
        AreaData.requireReadable(instanceId);
        if (resolved.runtime() instanceof NativeSnapshotSupport nativeSupport) {
            return createNative(instanceId, resolved, nativeSupport, note);
        }
        VolumeSnapshotSupport support = requireSupport(resolved);
        Map<String, String> volumes = logicalVolumes(resolved);
        boolean holds = InstanceVolumes.keepsAny(instanceId);
        if (volumes.isEmpty() && !holds) {
            throw HohenheimViolations.instanceRefusal("snapshot_no_volumes", resolved.row(), null);
        }
        // A kept snapshot of a folder on an area that takes no instant snapshot could only be a copy made while the app
        // stands stopped, which a snapshot never asks: refused in words before anything changes.
        InstanceVolumes.requireInstantSnapshots(instanceId, HostModel.nameOf(resolved.serverId()));
        InstanceStatus live = resolved.liveStatus();
        requirePresent(live, resolved);
        boolean wasRunning = live.running();
        // Cold for the daemon lane: its archive of a named volume is no point in time, so the workload stops for the
        // copy. The host volumes are held still for their snapshot's instant alone, the way the kind says, and read
        // from the snapshots once the workload runs again; the capturing stamp still gates rival power actions.
        SnapshotPause pause = SnapshotInstant.pauseFor(resolved.handler(), resolved.row(), wasRunning,
            !volumes.isEmpty(), holds);
        SnapshotInstant.requireSavable(resolved.row(), pause);
        boolean stops = pause == SnapshotPause.STOPPED;
        String prior = wasRunning ? InstanceModel.STATUS_RUNNING : InstanceModel.STATUS_STOPPED;

        // A failed capture hands the workload back, because a capture changes no data; a stop for it goes through the
        // ordinary stop funnel (releasing the port claims verified) and its start through the workload's own start.
        Row[] snapshot = new Row[1];
        Path[] directory = new Path[1];
        Captured[] captured = new Captured[1];
        try {
            try {
                InstanceMaintenanceWindow.run(this.instances, resolved,
                    new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_CAPTURING, stops,
                        stops ? InstanceModel.STATUS_STOPPED : prior, false,
                        InstanceMaintenanceWindow.Failure.HAND_BACK),
                    () -> {
                        snapshot[0] = newSnapshotRow(instanceId, note);
                        // AIDEV-NOTE: the row id is part of the directory name for the reason
                        // createNative spells out for the native name -- the stamp resolves to
                        // the SECOND, so two captures of one instance inside the same second
                        // used to resolve to the SAME directory, and then retention deleting
                        // one row's payload took the other row's tars with it. Same hazard,
                        // same fix, both lanes.
                        String stamp = UtcStamp.now();
                        directory[0] = snapshotRoot().resolve("instance-" + instanceId)
                            .resolve(stamp + "-" + snapshot[0].get(InstanceSnapshotModel.ID));
                        snapshot[0].set(InstanceSnapshotModel.DIRECTORY, directory[0].toString());
                        Models.get(InstanceSnapshotModel.class).saveWritten(snapshot[0]);
                        captured[0] = captureInto(snapshot[0], directory[0], support, resolved, volumes, pause,
                            this.instances.operations());
                    });
            } finally {
                if (stops) {
                    // The RUNTIME the capture stopped comes back as it was, never a new build of it (the backup's
                    // reason: a workspace whose current source does not build could otherwise never be snapshotted).
                    TenantWrites.inAuthorizedOperation(() -> this.instances.deployWorkload(instanceId));
                }
            }
            finish(Objects.requireNonNull(captured[0]), this.instances.operations());
        } catch (IOException | RuntimeException error) {
            // Once its snapshots were held, a failure after (the start, the read, the window's end) keeps nothing of
            // the capture: failed here, once; a failure before is captureInto's own.
            if (captured[0] != null) {
                fail(captured[0], error, this.instances.operations());
            }
            if (error instanceof IOException unreadable) {
                throw HohenheimViolations.instanceRefusal("instance_snapshot_failed", resolved.row(), unreadable);
            }
            throw (RuntimeException) error;
        }
        Blast.log("SNAPSHOT: captured instance", instanceId, "into", directory[0].toString());
        this.instances.operations().afterRelease(instanceId, () -> pruneForRetention(instanceId));
        return snapshot[0].get(InstanceSnapshotModel.ID);
    }

    /**
     * A new snapshot row, CAPTURING until its capture completes or fails: an operator reads a running capture as
     * running, and a capture a killed controller left behind is settled by {@link #recoverInterrupted}.
     */
    private static @NonNull Row newSnapshotRow(int instanceId, @Nullable String note) {
        Row snapshot = Models.get(InstanceSnapshotModel.class).createEmptyRow();
        snapshot.set(InstanceSnapshotModel.INSTANCE_ID, instanceId);
        snapshot.set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_CAPTURING);
        snapshot.set(InstanceSnapshotModel.NOTE, note);
        Models.get(InstanceSnapshotModel.class).save(snapshot);
        return snapshot;
    }

    /**
     * What the held-still part of a capture produced: the daemon volumes' entries, and the host volumes' snapshots
     * still to be read.
     */
    private record Captured(@NonNull Row snapshot, @NonNull Path directory, int instanceId,
                            @NonNull String serverName, @NonNull Map<String, Map<String, Object>> inventory,
                            long total, InstanceVolumes.@NonNull Held held) {
    }

    /**
     * The held-still part of a capture: tar every daemon volume into {@code directory} and snapshot every declared host
     * volume at one instant, inside its kind's pause; any failure removes the payload and fails the row, with its
     * error, once the instance's claim is let go, before it propagates.
     */
    private static @NonNull Captured captureInto(@NonNull Row snapshot, @NonNull Path directory,
                                                 @NonNull VolumeSnapshotSupport support,
                                                 @NonNull Resolved resolved,
                                                 @NonNull Map<String, String> volumes,
                                                 @Nullable SnapshotPause pause,
                                                 @NonNull InstanceOperationLock operations) throws IOException {
        int instanceId = resolved.row().get(InstanceModel.ID);
        try {
            Files.createDirectories(directory);
            var captured = support.captureVolumes(resolved.spec(), volumes, directory,
                RestoreCapacity.roomIn(directory));
            Map<String, Map<String, Object>> inventory = new LinkedHashMap<>();
            long total = 0;
            for (VolumeSnapshotSupport.CapturedVolume volume : captured) {
                inventory.put(volume.name(), inventoryEntry(directory, volume.containerPath(), volume.file(),
                    volume.size(), false));
                total += volume.size();
            }
            String serverName = HostModel.nameOf(resolved.serverId());
            InstanceVolumes.Held held = SnapshotInstant.take(resolved.row(), pause,
                () -> InstanceVolumes.hold(instanceId, serverName, "snapshot"));
            return new Captured(snapshot, directory, instanceId, serverName, inventory, total, held);
        } catch (IOException | RuntimeException error) {
            FileTrees.deleteQuietly(directory);
            failed(snapshot, error);
            operations.afterRelease(instanceId, () -> publish(snapshot));
            throw error;
        }
    }

    /**
     * The rest of a capture once the workload runs again: keep every held host volume's snapshot as the snapshot's
     * payload (recorded on the row at once, so a controller killed before the end leaves them findable), and complete
     * the row once the instance's claim is let go (a client restoring the snapshot it saw complete is never refused by
     * this capture); a failure removes the kept snapshots and is the caller's to settle.
     */
    private static void finish(@NonNull Captured captured, @NonNull InstanceOperationLock operations)
            throws IOException {
        Map<String, Map<String, Object>> inventory = new LinkedHashMap<>(captured.inventory());
        long total = captured.total();
        List<InstanceVolumes.Held.Kept> kept = captured.held().keep();
        Row snapshot = captured.snapshot();
        try {
            for (InstanceVolumes.Held.Kept volume : kept) {
                // One name, one volume: a logical volume and a declared one under the same name could not be told
                // apart by the restore, so the capture refuses rather than keep one of them.
                if (inventory.containsKey(volume.name())) {
                    throw new IOException("Volume '" + volume.name() + "' is declared twice: as a container volume"
                        + " and as a host volume");
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("path", volume.containerPath());
                entry.put(HOST_SNAPSHOT, volume.snapshotPath());
                entry.put(HOST_SERVER, captured.serverName());
                entry.put("size", volume.usedBytes());
                entry.put(HOST_ENTRY, true);
                inventory.put(volume.name(), entry);
                total += volume.usedBytes();
            }
            // AIDEV-NOTE: a NARROW write, never Models.save of the row held here. The row was created before the
            // capture, and the note is operator-editable through InstanceSnapshotResource for that whole window -- a
            // whole-row save rewinds the edit while reporting the capture complete.
            snapshot.set(InstanceSnapshotModel.VOLUMES, inventory);
            publish(snapshot);
        } catch (IOException | RuntimeException failed) {
            removeKept(captured.serverName(), kept.stream().map(InstanceVolumes.Held.Kept::snapshotPath).toList(),
                failed);
            throw failed;
        }
        long capturedTotal = total;
        operations.afterRelease(captured.instanceId(), () -> {
            snapshot.set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_COMPLETE);
            snapshot.set(InstanceSnapshotModel.TOTAL_BYTES, capturedTotal);
            publish(snapshot);
        });
    }

    /** Removes kept host volume snapshots after a failure, which stays the one reported. */
    private static void removeKept(@NonNull String serverName, @NonNull List<String> snapshotPaths,
                                   @NonNull Throwable failure) {
        try {
            InstanceVolumes.deleteSnapshots(serverName, snapshotPaths);
        } catch (RuntimeException kept) {
            failure.addSuppressed(kept);
            Blast.log("SNAPSHOT: could not remove the kept snapshots", snapshotPaths, "-", kept.getMessage());
        }
    }

    /** @return each kept host volume snapshot of a row's inventory, by the server whose storage holds it */
    private static @NonNull Map<String, List<String>> keptSnapshotsOf(@NonNull Row snapshot) {
        Map<String, List<String>> kept = new LinkedHashMap<>();
        for (Map<String, Object> entry : inventoryOf(snapshot).values()) {
            if (entry.get(HOST_SNAPSHOT) instanceof String path && entry.get(HOST_SERVER) instanceof String server) {
                kept.computeIfAbsent(server, ignored -> new ArrayList<>()).add(path);
            }
        }
        return kept;
    }

    /** Removes a capture's payload and held snapshots and fails its row, once the instance's claim is let go. */
    private static void fail(@NonNull Captured captured, @NonNull Throwable error,
                             @NonNull InstanceOperationLock operations) {
        captured.held().close();
        FileTrees.deleteQuietly(captured.directory());
        failed(captured.snapshot(), error);
        operations.afterRelease(captured.instanceId(), () -> publish(captured.snapshot()));
    }

    /**
     * One captured volume's inventory entry.
     *
     * @param host whether it is a declared host volume ({@link InstanceVolumes}), restored on the host's volume
     *             storage rather than through the daemon; absent in a snapshot taken before host volumes were captured
     */
    private static @NonNull Map<String, Object> inventoryEntry(@NonNull Path directory, @NonNull String containerPath,
                                                               @NonNull Path file, long size, boolean host)
            throws IOException {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("path", containerPath);
        entry.put("file", directory.relativize(file).toString());
        entry.put("sha256", BackupArchive.sha256Of(file));
        entry.put("size", size);
        if (host) {
            entry.put(HOST_ENTRY, true);
        }
        return entry;
    }

    /** Stage the FAILED settlement of a capture's row, with what failed it. */
    private static void failed(@NonNull Row snapshot, @NonNull Throwable error) {
        snapshot.set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_FAILED);
        snapshot.set(InstanceSnapshotModel.ERROR, HohenheimViolations.reasonOf(error));
    }

    /** Persist what the capture staged on its row; a row deleted during the capture has nothing left to settle. */
    private static void publish(@NonNull Row snapshot) {
        Models.get(InstanceSnapshotModel.class).saveWrittenUnlessGone(snapshot);
    }

    /**
     * The NATIVE lane's capture: LIVE and crash-consistent (the storage driver's
     * atomic snapshot stands in for the stop -- {@link NativeSnapshotSupport}'s
     * declared consistency model), so the workload keeps running; the CAPTURING stamp
     * still gates rival power actions for the operation's duration.
     */
    private int createNative(int instanceId, @NonNull Resolved resolved,
                             @NonNull NativeSnapshotSupport support, @Nullable String note) {
        InstanceStatus live = resolved.liveStatus();
        requirePresent(live, resolved);
        String prior = live.running() ? InstanceModel.STATUS_RUNNING
            : InstanceModel.STATUS_STOPPED;
        Row[] snapshot = new Row[1];
        String[] nativeName = new String[1];
        try {
            InstanceMaintenanceWindow.run(this.instances, resolved,
                new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_CAPTURING, false,
                    prior, false, InstanceMaintenanceWindow.Failure.HAND_BACK),
                () -> {
                    snapshot[0] = newSnapshotRow(instanceId, note);
                    // AIDEV-NOTE: the row id is part of the daemon-side name, and it has to
                    // be: the stamp resolves to the SECOND, so two captures of one instance
                    // inside the same second used to ask the daemon for the SAME snapshot
                    // name -- the second either fails or aliases the first, and then
                    // retention deleting one row's payload takes the other row's snapshot
                    // with it. That is why the row is saved first.
                    nativeName[0] = "hib-" + UtcStamp.now()
                        + "-" + snapshot[0].get(InstanceSnapshotModel.ID);
                    snapshot[0].set(InstanceSnapshotModel.NATIVE_NAME, nativeName[0]);
                    Models.get(InstanceSnapshotModel.class).saveWritten(snapshot[0]);
                    try {
                        support.createSnapshot(resolved.spec(), nativeName[0]);
                        this.instances.operations().afterRelease(instanceId, () -> {
                            snapshot[0].set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_COMPLETE);
                            publish(snapshot[0]);
                        });
                    } catch (IOException | RuntimeException error) {
                        failed(snapshot[0], error);
                        this.instances.operations().afterRelease(instanceId, () -> publish(snapshot[0]));
                        throw error;
                    }
                });
        } catch (IOException error) {
            throw HohenheimViolations.instanceRefusal("instance_snapshot_failed", resolved.row(), error);
        }
        Blast.log("SNAPSHOT: captured native snapshot", nativeName[0], "of instance", instanceId);
        this.instances.operations().afterRelease(instanceId, () -> pruneForRetention(instanceId));
        return snapshot[0].get(InstanceSnapshotModel.ID);
    }

    /**
     * Restore a snapshot IN PLACE: verify everything first (checksums, inventory
     * mapping, capacity), then replace the instance's volumes with the captured
     * contents -- a REPLACE, never a merge, so files created after the snapshot are
     * gone afterwards. An application's snapshot puts back its kept folders alone ({@link ApplicationFolderRestore}).
     *
     * @throws Violations naming the refusal or failure
     */
    public void restore(int snapshotId) {
        Row snapshot = Models.get(InstanceSnapshotModel.class).findById(snapshotId);
        if (snapshot == null || !InstanceSnapshotModel.isRestorable(snapshot)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("snapshot_not_restorable")
                .withArg("id", snapshotId));
        }
        int instanceId = snapshot.get(InstanceSnapshotModel.INSTANCE_ID);
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.SNAPSHOTS);
        this.instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.REFUSE,
            () -> restoreLocked(instanceId, snapshotId, snapshot));
    }

    /** {@link #restore}'s body; the caller holds the instance's operation lock. */
    private void restoreLocked(int instanceId, int snapshotId, @NonNull Row snapshot) {
        // An application owns no container of its own: its kept folders go back, its serving release stops for it.
        Row stored = Models.get(InstanceModel.class).findById(instanceId);
        if (stored != null && InstanceKinds.isReleaseManaged(stored.get(InstanceModel.KIND))) {
            ApplicationFolderRestore.restore(this.instances, this, stored, snapshot);
            return;
        }
        // Read BEFORE resolve derives the environment (InstanceDatabaseLinks.credentialGenerations says why): the
        // volume lane recreates the workload from that environment, so it records what a deploy records.
        Map<Integer, Integer> credentials = InstanceDatabaseLinks.credentialGenerations(instanceId);
        Resolved resolved = this.instances.resolve(instanceId);
        InstanceOperationGuard.requireOperable(resolved.row());
        String nativeName = snapshot.get(InstanceSnapshotModel.NATIVE_NAME);
        if (nativeName != null && !nativeName.isBlank()) {
            restoreNative(instanceId, resolved, snapshot, nativeName);
            return;
        }
        VolumeSnapshotSupport support = requireSupport(resolved);
        // Refused before anything changes where its folders' storage cannot put one back keeping its other snapshots.
        InstanceVolumes.requireRestorableInPlace(resolved.row(), HostModel.nameOf(resolved.serverId()));
        // The volume lane recreates the workload from its spec.
        resolved.requireImage();
        Map<String, String> volumes = logicalVolumes(resolved);
        Map<String, String> hostVolumes = InstanceVolumes.declaredPaths(instanceId);

        // -- verification, BEFORE any live state changes -----------------------
        Path directory = Path.of(String.valueOf(
            (Object) snapshot.get(InstanceSnapshotModel.DIRECTORY)));
        Map<String, Map<String, Object>> inventory = inventoryOf(snapshot);
        Map<String, Path> tars = new LinkedHashMap<>();
        Map<String, Path> hostTars = new LinkedHashMap<>();
        Map<String, String> hostSnapshots = new LinkedHashMap<>();
        String serverName = HostModel.nameOf(resolved.serverId());
        long total = 0;
        long hostTotal = 0;
        for (Map.Entry<String, Map<String, Object>> entry : inventory.entrySet()) {
            boolean host = Boolean.TRUE.equals(entry.getValue().get(HOST_ENTRY));
            String declaredPath = (host ? hostVolumes : volumes).get(entry.getKey());
            Object capturedPath = entry.getValue().get("path");
            if (declaredPath == null || !declaredPath.equals(capturedPath)) {
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("snapshot_mismatch",
                        resolved.row(), null)
                    .withArg("volume", entry.getKey()));
            }
            if (host && entry.getValue().get(HOST_SNAPSHOT) instanceof String kept) {
                // A folder kept as its backend's snapshot: put back from it on the host that holds it, which is this
                // app's host still, or the snapshot stayed behind on the one it left.
                if (!serverName.equals(entry.getValue().get(HOST_SERVER))) {
                    throw Violations.ofForm(HohenheimViolations.instanceRefusalText("snapshot_missing",
                        resolved.row(), null).withArg("snapshot", kept));
                }
                hostSnapshots.put(entry.getKey(), kept);
                continue;
            }
            Path file = directory.resolve(String.valueOf(entry.getValue().get("file")));
            String expectedSha = String.valueOf(entry.getValue().get("sha256"));
            long expectedSize = entry.getValue().get("size") instanceof Number n
                ? n.longValue() : -1;
            String actualSha;
            long actualSize;
            try {
                actualSize = Files.size(file);
                actualSha = BackupArchive.sha256Of(file);
            } catch (IOException missing) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("snapshot_corrupt")
                    .withArg("volume", entry.getKey())
                    .withArg("reason", HohenheimViolations.reasonOf(missing)));
            }
            if (actualSize != expectedSize || !actualSha.equals(expectedSha)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("snapshot_corrupt")
                    .withArg("volume", entry.getKey())
                    .withArg("reason", "expected sha256 " + expectedSha + " (" + expectedSize
                        + " bytes), found " + actualSha + " (" + actualSize + " bytes)"));
            }
            if (host) {
                hostTars.put(entry.getKey(), file);
                hostTotal += actualSize;
            } else {
                tars.put(entry.getKey(), file);
                total += actualSize;
            }
        }
        RestoreCapacity.require(resolved.serverId(), resolved.spec().storagePool(), total);
        RestoreCapacity.requireVolumeStorage(resolved.serverId(), instanceId, hostTotal);

        InstanceStatus live = resolved.liveStatus();
        requirePresent(live, resolved);
        replaceVolumes(this.instances, resolved, support, volumes, tars, hostTars, hostSnapshots, credentials,
            live.running(), null);
        recordRestore(instanceId, Map.of(HohenheimActivityAction.SNAPSHOT_KEY, snapshotId));
        Blast.log("SNAPSHOT: restored snapshot", snapshotId, "onto instance", instanceId);
    }

    /**
     * Replace the instance's volumes named in {@code tars} and its host volumes named in {@code hostTars} or
     * {@code hostSnapshots} with their contents: the in-place restore of a snapshot and of a backup of the volume
     * lane ({@link #replaceInPlace}).
     *
     * @param hostSnapshots volume name to the host path of the backend snapshot it is put back from
     * @param credentials   the attachments' credential generations, read before {@code resolved} derived its environment
     * @param backupBefore  the backup taken of the app just before, named when its way back cannot be put back; null
     *                      for a snapshot's restore
     * @throws Violations {@code instance_restore_failed} naming why, the app as it was
     */
    static void replaceVolumes(@NonNull InstanceService instances, @NonNull Resolved resolved,
                               @NonNull VolumeSnapshotSupport support, @NonNull Map<String, String> volumes,
                               @NonNull Map<String, Path> tars, @NonNull Map<String, Path> hostTars,
                               @NonNull Map<String, String> hostSnapshots,
                               @NonNull Map<Integer, Integer> credentials, boolean wasRunning,
                               @Nullable Integer backupBefore) {
        replaceVolumes(instances, resolved, support, volumes, tars, hostTars, hostSnapshots, credentials, wasRunning,
            backupBefore, false);
    }

    /**
     * {@link #replaceVolumes(InstanceService, Resolved, VolumeSnapshotSupport, Map, Map, Map, Map, Map, boolean,
     * Integer)}, its host snapshots what the caller unpacked beside the folders in the restore it recorded
     * ({@link #beginRestore}, InstanceVolumes.unpackBeside) when {@code unpacked}: they keep their journal lines and
     * are removed before the restore's record ends.
     */
    static void replaceVolumes(@NonNull InstanceService instances, @NonNull Resolved resolved,
                               @NonNull VolumeSnapshotSupport support, @NonNull Map<String, String> volumes,
                               @NonNull Map<String, Path> tars, @NonNull Map<String, Path> hostTars,
                               @NonNull Map<String, String> hostSnapshots,
                               @NonNull Map<Integer, Integer> credentials, boolean wasRunning,
                               @Nullable Integer backupBefore, boolean unpacked) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        replaceInPlace(instances, resolved, tars.isEmpty() ? null
                : new NamedVolumes(instances, resolved, support, volumes, tars, credentials,
                    InstanceBackups.stagingRoot().resolve("restore-way-back-" + instanceId + "-" + UtcStamp.now())
                        .toAbsolutePath()),
            hostTars, hostSnapshots, wasRunning, backupBefore, unpacked);
    }

    /**
     * Replace a whole virtual machine's content and the data disks named in {@code disks} with a backup's export, and
     * its host volumes with the copies unpacked beside them in the restore the caller recorded ({@link #beginRestore},
     * InstanceVolumes.unpackBeside): the in-place restore of a backup of the native lane ({@link #replaceInPlace}),
     * the machine keeping its record, handle, MAC and address. A system container's lands as a stand-in first
     * ({@link #replaceGuest}).
     *
     * @param export       the backup's whole-machine export
     * @param disks        the backup's data disks by device name
     * @param unpacked     each host volume put back by the copy unpacked beside it; they keep their journal lines and
     *                     are removed before the restore's record ends
     * @param backupBefore the backup taken of the machine just before, named when its way back cannot be put back
     * @throws Violations {@code instance_restore_undone} naming why, the app as it was
     */
    static void replaceMachine(@NonNull InstanceService instances, @NonNull Resolved resolved,
                               @NonNull NativeSnapshotSupport support, @NonNull Path export,
                               @NonNull Map<String, Path> disks, boolean extraNics,
                               @NonNull Map<String, String> unpacked, boolean wasRunning, int backupBefore) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        replaceInPlace(instances, resolved, new MachineContent(support, "hib-restore-" + UtcStamp.now(), instanceId,
                backupBefore, spec -> support.replaceFromBackup(spec, export, disks, extraNics,
                    notingStandIn(instanceId)), new ArrayList<>(), new ArrayList<>()),
            Map.of(), unpacked, wasRunning, backupBefore, true);
    }

    /**
     * Replace a whole system container or virtual machine from the stand-in an in-place restore made beside it, filled
     * from its Borg archive (InstanceBackups.replaceGuestFromRepository) or landed from its export
     * (InstanceBackups.replaceContainerFromExport), noted in the restore's journal it began:
     * the same swap as {@link #replaceMachine} ({@link #replaceInPlace}), the guest keeping its record, handle,
     * definition, MAC and address; the stand-in and its volumes go once the guest holds its root and data disks,
     * their notes withdrawn.
     *
     * @param standIn      the stand-in's handle, filled whole and counted back, stopped
     * @param devices      the data disks the stand-in carries by device name, each one the guest attaches; none for
     *                     a system container
     * @param stateFiles   the state files the guest's archive carries, which a swap by reflink clones in too
     * @param way          how the swap writes, decided before the guest stopped
     * @param unpacked     each host volume put back by the copy unpacked beside it, as {@link #replaceMachine}'s
     * @param backupBefore the backup taken of the guest just before, named when its way back cannot be put back
     * @throws Violations {@code instance_restore_undone} naming why, the guest as it was
     */
    static void replaceGuest(@NonNull InstanceService instances, @NonNull Resolved resolved,
                             @NonNull NativeSnapshotSupport support, @NonNull String standIn,
                             @NonNull Collection<String> devices, @NonNull Collection<String> stateFiles,
                             GuestSwap.@NonNull Way way, @NonNull Map<String, String> unpacked,
                             boolean wasRunning, int backupBefore) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        replaceInPlace(instances, resolved, new MachineContent(support, "hib-restore-" + UtcStamp.now(), instanceId,
                backupBefore, spec -> {
                    notingAside(instanceId, spec, way);
                    support.replaceFromStandIn(spec, standIn, devices, stateFiles, way);
                    Row stored = Models.get(InstanceModel.class).find().noCache()
                        .where(InstanceModel.ID.eq(instanceId)).first();
                    List<LandingSupport.MadeVolume> volumes = stored == null ? List.of()
                        : Journal.of(stored).standInVolumes();
                    support.takeBack(standIn, volumes);
                    LandingSupport.Made notes = notingStandIn(instanceId);
                    notes.notWorkload(standIn);
                    volumes.forEach(notes::notVolume);
                }, new ArrayList<>(), new ArrayList<>()),
            Map.of(), unpacked, wasRunning, backupBefore, true);
    }

    /**
     * Notes, before a swap by subvolume, that the container's old subvolume is left aside under its handle
     * ({@link #SWAP_ASIDE}): a restart before its end finds it by this line, never by its name.
     */
    private static void notingAside(int instanceId, @NonNull InstanceSpec spec, GuestSwap.@NonNull Way way) {
        if (way == GuestSwap.Way.SUBVOLUME) {
            RecordJournal.append(instanceId, InstanceModel.RESTORE_MADE, SWAP_ASIDE, spec.handle());
        }
    }

    /**
     * Removes the old subvolume a container's swap by subvolume left aside, as its journal line names it.
     *
     * @param aside the handle the line names, null for none
     * @return the line that outlives the restore where it could not be removed ({@link #LEFT_STUCK}); none otherwise
     */
    private static @NonNull List<String> dropAside(@NonNull NativeSnapshotSupport support, @Nullable String aside) {
        if (aside == null) {
            return List.of();
        }
        try {
            support.dropSwapAside(aside);
            return List.of();
        } catch (IOException | RuntimeException stuck) {
            Blast.log("SNAPSHOT: could not remove the subvolume the swap of", aside, "left aside -",
                stuck.getMessage());
            return List.of(LEFT_STUCK + " " + SWAP_ASIDE + " " + aside);
        }
    }

    /**
     * Replace a Docker app's volumes with the ones an in-place restore of its Borg archive made and filled beside them
     * (InstanceBackups.replaceFromRepository), noted in the restore's journal it began, and its host volumes with the
     * copies unpacked beside them: the same swap as {@link #replaceVolumes} ({@link #replaceInPlace}), by proven copies
     * ({@link FilledVolumes}).
     *
     * @param beside       each of the app's daemon volumes to the volume filled beside it
     * @param keptSuffix   what each volume's proven copy, its way back, adds to its name
     * @param unpacked     each host volume put back by the copy unpacked beside it, as {@link #replaceMachine}'s
     * @param backupBefore the backup taken of the app just before, named when its way back cannot be put back
     * @return the copies of its volumes kept because whether the app runs on the restored ones could not be
     *         established, or because the app was handed back stopped and the backup taken before could not be found
     *         complete, by volume; none otherwise
     * @throws Violations {@code instance_restore_undone} naming why, the app as it was
     */
    static @NonNull Map<String, String> replaceFilledVolumes(@NonNull InstanceService instances,
                                                             @NonNull Resolved resolved,
                                                             @NonNull VolumeSnapshotSupport support,
                                                             @NonNull Map<String, String> beside,
                                                             @NonNull String keptSuffix,
                                                             @NonNull Map<String, String> unpacked,
                                                             @NonNull Map<Integer, Integer> credentials,
                                                             boolean wasRunning, int backupBefore) {
        FilledVolumes content = new FilledVolumes(instances, resolved, support, beside, keptSuffix, credentials,
            wasRunning, backupBefore);
        replaceInPlace(instances, resolved, content, Map.of(), unpacked, wasRunning, backupBefore, true);
        return content.kept ? Map.copyOf(content.copies) : Map.of();
    }

    /** What a volume filled beside an app's own adds to its name, before the restored backup's id. */
    private static final String BESIDE_INFIX = "-unpack-bk";

    /** @return the name of the volume an in-place restore of the backup {@code backupId} fills beside {@code volume} */
    static @NonNull String besideName(@NonNull String volume, int backupId) {
        return volume + BESIDE_INFIX + backupId;
    }

    /** @return what the proven copy of each volume, the way back of an in-place restore of that backup, adds */
    static @NonNull String keptSuffix(int backupId) {
        return "-kept-bk" + backupId;
    }

    /**
     * @return the app's daemon volume a volume the restore journal of {@code row} notes as filled beside it is named
     *         after, recomputed from its name; null when the journal notes no such volume
     */
    static @Nullable String filledBesideOf(@NonNull Row row, @NonNull String name) {
        int infix = name.lastIndexOf(BESIDE_INFIX);
        boolean noted = infix > 0 && name.substring(infix + BESIDE_INFIX.length()).matches("[0-9]+")
            && LandingJournal.notesVolume(row.get(InstanceModel.RESTORE_MADE), BESIDE_VOLUME, name);
        return noted ? name.substring(0, infix) : null;
    }

    /** @return notes of the volumes an in-place restore fills beside an app's own ({@link #BESIDE_VOLUME}) */
    static LandingSupport.@NonNull Made notingBeside(int instanceId) {
        return LandingJournal.notingInto(instanceId, InstanceModel.RESTORE_MADE, STAND_IN, BESIDE_VOLUME);
    }

    /**
     * Removes the volumes the restore journal {@code journal} notes as filled beside an app's own and, unless
     * {@code keepCopies}, the copies of its volumes made as their way back, and nothing else; the helpers of its fill
     * are ended first. A failure is logged, never thrown.
     *
     * @return the lines of what stays, each as it outlives the restore: the copies kept ({@link #LEFT_KEPT}), and
     *         every one noted when the daemon did not remove them all ({@link #LEFT_STUCK}); none once all are gone
     */
    static @NonNull List<String> takeBackVolumeNotes(@NonNull Resolved resolved, @Nullable String journal,
                                                     boolean keepCopies) {
        return takeBackVolumeNotes(resolved.row().get(InstanceModel.ID), HostModel.nameOf(resolved.serverId()),
            resolved::runtime, journal, keepCopies);
    }

    /**
     * {@link #takeBackVolumeNotes(Resolved, String, boolean)} of the app {@code instanceId} on its server.
     *
     * @param runtime its daemon's driver, asked only when a volume is to go; one it cannot give keeps them all
     */
    private static @NonNull List<String> takeBackVolumeNotes(int instanceId, @NonNull String serverName,
                                                             @NonNull Supplier<InstanceRuntime> runtime,
                                                             @Nullable String journal, boolean keepCopies) {
        List<LandingSupport.MadeVolume> made = new ArrayList<>();
        List<String> madeLines = new ArrayList<>();
        List<String> left = new ArrayList<>();
        boolean beside = false;
        for (RecordJournal.Line line : RecordJournal.lines(journal)) {
            boolean filled = BESIDE_VOLUME.equals(line.kind());
            boolean copy = COPY_VOLUME.equals(line.kind());
            LandingSupport.MadeVolume volume = filled || copy ? LandingJournal.volumeOf(line.values(2)) : null;
            if (volume != null && copy && keepCopies) {
                left.add(LEFT_KEPT + " " + line);
            } else if (volume != null) {
                made.add(volume);
                madeLines.add(LEFT_STUCK + " " + line);
                beside |= filled;
            }
        }
        if (made.isEmpty()) {
            return left;
        }
        // A helper a restart left filling one goes first: the daemon removes no volume in use.
        if (beside && !BorgHelper.endRestores(serverName, instanceId)) {
            Blast.log("SNAPSHOT: a writer of what the restore of", instanceId, "filled beside its volumes on",
                serverName, "could not be ended; removed anyway");
        }
        try {
            if (!(runtime.get() instanceof LandingSupport landing)) {
                throw new IOException("its runtime takes back no volume it made");
            }
            landing.takeBack(null, made);
            return left;
        } catch (IOException | RuntimeException stuck) {
            Blast.log("SNAPSHOT: could not remove the volumes", made, "the restore of", instanceId, "made -",
                stuck.getMessage());
            left.addAll(madeLines);
            return left;
        }
    }

    /**
     * Puts the volumes named in {@code from} in by copies: the workload removed (the daemon removes no volume in use),
     * each volume removed, made again from its source by a proven copy, and the workload made again through the
     * deploy's own path over the filled volumes, so its create lays nothing of its image into them.
     *
     * @param named the app's logical volumes to their daemon names
     * @param from  each daemon volume put in to the volume it is copied from
     */
    private static void swapIn(@NonNull InstanceService instances, @NonNull Resolved resolved,
                               @NonNull VolumeSnapshotSupport support, @NonNull InstanceSpec spec,
                               @NonNull Map<String, String> named, @NonNull Map<String, String> from,
                               @NonNull Map<Integer, Integer> credentials) throws IOException {
        Map<String, String> logical = logicalVolumes(resolved);
        Map<String, String> swapped = new LinkedHashMap<>();
        named.forEach((name, volume) -> {
            if (from.containsKey(volume)) swapped.put(name, volume);
        });
        if (!swapped.values().containsAll(from.keySet())) {
            throw new IOException("the Docker volumes " + from.keySet() + " are not all ones the definition of "
                + spec.handle() + " names " + named.values());
        }
        resolved.runtime().destroy(spec.handle());
        support.removeVolumesForRestore(spec, logical, swapped.keySet());
        for (Map.Entry<String, String> volume : swapped.entrySet()) {
            support.copyVolumeProven(spec, logical.get(volume.getKey()), from.get(volume.getValue()),
                volume.getValue(), LandingSupport.Made.UNNOTED);
        }
        instances.createPrepared(resolved, resolved.row().get(InstanceModel.ID), spec);
        InstanceDatabaseLinks.stampDeployed(credentials);
    }

    /** @return notes of the stand-in an in-place restore makes, kept in the restore's journal ({@link #STAND_IN}) */
    static LandingSupport.@NonNull Made notingStandIn(int instanceId) {
        return LandingJournal.notingInto(instanceId, InstanceModel.RESTORE_MADE, STAND_IN, STAND_IN_VOLUME);
    }

    /** Removes the stand-in and its volumes the restore journal of {@code row} names, and nothing else. */
    static void takeBackStandIn(@NonNull NativeSnapshotSupport support, @NonNull Row row) throws IOException {
        Journal.of(row).takeBackStandIn(support);
    }

    /**
     * Ends a helper a restart left filling the stand-in the journal names, before that stand-in goes: nothing is
     * removed while something still writes into it.
     *
     * @throws IOException when a writer of it could not be ended: the stand-in stays, and so does the record naming it
     */
    private static void endFillers(@NonNull Resolved resolved, @NonNull Journal journal) throws IOException {
        int instanceId = resolved.row().get(InstanceModel.ID);
        if (journal.standIn() != null && !journal.helperless()
                && !BorgHelper.endRestores(HostModel.nameOf(resolved.serverId()), instanceId)) {
            throw new IOException("a writer of the stand-in " + journal.standIn() + " of " + instanceId
                + " could not be ended, so it is not taken back yet");
        }
    }

    /**
     * Notes in the app's restore journal that this restore starts no helper of its own ({@link #NO_HELPER}): one that
     * reads a backup's export, never a repository.
     */
    static void markHelperless(int instanceId) {
        RecordJournal.append(instanceId, InstanceModel.RESTORE_MADE, NO_HELPER);
    }

    /**
     * Ends every helper still writing for the restore recorded on the app, as {@link BorgHelper#endRestores} does; a
     * restore its journal notes as starting none ({@link #NO_HELPER}) has none to end.
     *
     * @return whether none is left
     */
    static boolean endHelpers(int instanceId, @NonNull String serverName) {
        Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId)).first();
        for (RecordJournal.Line line : RecordJournal.lines(row == null ? null : row.get(InstanceModel.RESTORE_MADE))) {
            if (NO_HELPER.equals(line.kind())) {
                return true;
            }
        }
        return BorgHelper.endRestores(serverName, instanceId);
    }

    /** What replaces a whole machine's content, the workload stopped; what it lands beside it is noted first. */
    private interface Replacing {
        void replace(@NonNull InstanceSpec spec) throws IOException;
    }

    /**
     * What an in-place restore replaces beside the host folders, with the way back it keeps first: the volume lane's
     * named volumes or a whole machine. The app records its way back before anything of it changes
     * ({@link #beginRestore}), so a restart in the middle finds it ({@link #settleInterruptedRestore}).
     */
    private interface ReplacedContent {

        /**
         * @return the way back as the app records it: a daemon-side snapshot's name, or a folder of cold copies; null
         *         for one the restore's journal names instead
         */
        @Nullable String wayBack();

        /** Keep the way back of what {@link #replace} changes; the app is stopped. */
        void keep(@NonNull InstanceSpec spec) throws IOException;

        void replace(@NonNull InstanceSpec spec) throws IOException;

        /** Put back what {@link #keep} kept. */
        void putBack(@NonNull InstanceSpec spec) throws IOException;

        /**
         * Establishes that the app, started again, runs on what {@link #replace} put in, before {@link #forget};
         * nothing to establish beyond its deploy by default.
         *
         * @throws IOException when it does not run on it: the way back is put back
         */
        default void confirm(@NonNull InstanceSpec spec) throws IOException {
        }

        /** Let go of the way back once the outcome stands; never thrown over that outcome. */
        void forget(@NonNull InstanceSpec spec);

        /** @return the lines of what {@link #forget} left, each as it outlives the restore; none by default */
        default @NonNull List<String> left() {
            return List.of();
        }

        /**
         * Takes back what was made beside the app for a replace that never began; a failed take-back is not thrown.
         *
         * @return the lines of what stays, each as it outlives the restore ({@link #LEFT_STUCK}); none by default
         */
        default @NonNull List<String> withdraw() {
            return List.of();
        }
    }

    /**
     * The volume lane's named volumes: their way back is a cold copy of each, read from the stopped container into a
     * folder of the controller's staging.
     *
     * AIDEV-NOTE: a restart in the middle puts them back by the restore's journal (G4, 2026-12-04; R5 held the app
     * for a person instead): each copy is noted ("volume NAME FILE") once the whole keep is written, and each volume
     * is noted as begun ("began NAME") before the replace touches it, so a boot puts back from whole copies only and
     * only the volumes the replace may have changed (settleInterruptedRestore); a cut keep is never read.
     */
    private static final class NamedVolumes implements ReplacedContent {
        private final @NonNull InstanceService instances;
        private final @NonNull Resolved resolved;
        private final @NonNull VolumeSnapshotSupport support;
        private final @NonNull Map<String, String> volumes;
        private final @NonNull Map<String, Path> tars;
        private final @NonNull Map<Integer, Integer> credentials;
        private final @NonNull Path staging;
        private final @NonNull Map<String, Path> kept = new LinkedHashMap<>();

        NamedVolumes(@NonNull InstanceService instances, @NonNull Resolved resolved,
                     @NonNull VolumeSnapshotSupport support, @NonNull Map<String, String> volumes,
                     @NonNull Map<String, Path> tars, @NonNull Map<Integer, Integer> credentials,
                     @NonNull Path staging) {
            this.instances = instances;
            this.resolved = resolved;
            this.support = support;
            this.volumes = volumes;
            this.tars = tars;
            this.credentials = credentials;
            this.staging = staging;
        }

        @Override
        public @NonNull String wayBack() {
            return this.staging.toString();
        }

        @Override
        public void keep(@NonNull InstanceSpec spec) throws IOException {
            Map<String, String> named = new LinkedHashMap<>();
            this.tars.keySet().forEach(name -> named.put(name, this.volumes.get(name)));
            Path into = Files.createDirectories(this.staging);
            for (VolumeSnapshotSupport.CapturedVolume volume : this.support.captureVolumes(spec, named, into,
                    RestoreCapacity.roomIn(into))) {
                this.kept.put(volume.name(), volume.file());
            }
            int instanceId = this.resolved.row().get(InstanceModel.ID);
            this.kept.forEach((name, file) -> RecordJournal.append(instanceId, InstanceModel.RESTORE_MADE, KEPT_VOLUME,
                name, file.toAbsolutePath().toString()));
        }

        @Override
        public void replace(@NonNull InstanceSpec spec) throws IOException {
            int instanceId = this.resolved.row().get(InstanceModel.ID);
            this.tars.keySet().forEach(name -> RecordJournal.append(instanceId, InstanceModel.RESTORE_MADE, BEGAN,
                name));
            replaceNamed(this.instances, this.resolved, this.support, spec, this.volumes, this.tars, this.credentials);
        }

        @Override
        public void putBack(@NonNull InstanceSpec spec) throws IOException {
            if (!this.kept.isEmpty()) {
                replaceNamed(this.instances, this.resolved, this.support, spec, this.volumes, this.kept,
                    this.credentials);
            }
        }

        @Override
        public void forget(@NonNull InstanceSpec spec) {
            FileTrees.deleteQuietly(this.staging);
        }
    }

    /**
     * Docker volumes an in-place restore of a Borg backup filled beside the ones the app runs on: Docker renames no
     * volume, so each is put in by copies, every one proven ({@link VolumeSnapshotSupport#copyVolumeProven}).
     *
     * AIDEV-NOTE: the way back is a proven copy of each volume under a name noted before it is made
     * ({@link #COPY_VOLUME}), each confirmed whole ({@link #VOLUME_COPY}) before any volume is emptied; each volume is
     * noted ({@link #SWAPPING}) before it is removed, and the start that follows is confirmed ({@link #SWAPPED}) before
     * any copy goes. A restart before that puts the volumes whose swap began back from their whole copies
     * (settleInterruptedRestore, also from endHandedBack); the copies and the filled volumes go only by their notes.
     * A start whose outcome cannot be established keeps the copies and says so: neither success nor failure. So does
     * an app handed back stopped whose backup taken before cannot be found complete: nothing else holds what it held.
     * What is kept outlives the restore in its journal ({@link #LEFT_KEPT}), for a person to remove.
     */
    private static final class FilledVolumes implements ReplacedContent {

        /** How often, and how far apart, the app is seen running before its start counts as established. */
        private static final int CONFIRM_PROBES = 6;
        private static final Duration CONFIRM_PACE = Duration.ofMillis(500);

        private final @NonNull InstanceService instances;
        private final @NonNull Resolved resolved;
        private final @NonNull VolumeSnapshotSupport support;
        private final @NonNull Map<String, String> beside;
        private final @NonNull String keptSuffix;
        private final @NonNull Map<Integer, Integer> credentials;
        private final int instanceId;
        private final boolean wasRunning;
        private final int backupBefore;
        /** Each volume's whole proven copy, by volume. */
        private final @NonNull Map<String, String> copies = new LinkedHashMap<>();
        private boolean unknown;
        private boolean putBack;
        private boolean kept;
        private @NonNull List<String> left = List.of();

        FilledVolumes(@NonNull InstanceService instances, @NonNull Resolved resolved,
                      @NonNull VolumeSnapshotSupport support, @NonNull Map<String, String> beside,
                      @NonNull String keptSuffix, @NonNull Map<Integer, Integer> credentials, boolean wasRunning,
                      int backupBefore) {
            this.instances = instances;
            this.resolved = resolved;
            this.support = support;
            this.beside = beside;
            this.keptSuffix = keptSuffix;
            this.credentials = credentials;
            this.instanceId = resolved.row().get(InstanceModel.ID);
            this.wasRunning = wasRunning;
            this.backupBefore = backupBefore;
        }

        @Override
        public @Nullable String wayBack() {
            return null;
        }

        @Override
        public void keep(@NonNull InstanceSpec spec) throws IOException {
            Map<String, String> logical = logicalVolumes(this.resolved);
            Map<String, String> named = this.support.daemonVolumeNames(spec, logical);
            LandingSupport.Made notes = LandingJournal.notingInto(this.instanceId, InstanceModel.RESTORE_MADE,
                STAND_IN, COPY_VOLUME);
            for (Map.Entry<String, String> volume : named.entrySet()) {
                if (!this.beside.containsKey(volume.getValue())) {
                    continue;
                }
                String copy = volume.getValue() + this.keptSuffix;
                this.support.copyVolumeProven(spec, logical.get(volume.getKey()), volume.getValue(), copy, notes);
                RecordJournal.append(this.instanceId, InstanceModel.RESTORE_MADE, VOLUME_COPY, volume.getValue(),
                    copy);
                this.copies.put(volume.getValue(), copy);
            }
            if (!this.copies.keySet().equals(this.beside.keySet())) {
                throw new IOException("the volumes filled beside " + this.beside.keySet() + " are not those the"
                    + " definition of " + spec.handle() + " names " + named.values());
            }
        }

        @Override
        public void replace(@NonNull InstanceSpec spec) throws IOException {
            this.beside.keySet().forEach(volume -> RecordJournal.append(this.instanceId, InstanceModel.RESTORE_MADE,
                SWAPPING, volume));
            swapIn(this.instances, this.resolved, this.support, spec, this.support.daemonVolumeNames(spec,
                logicalVolumes(this.resolved)), this.beside, this.credentials);
        }

        @Override
        public void putBack(@NonNull InstanceSpec spec) throws IOException {
            this.putBack = true;
            swapIn(this.instances, this.resolved, this.support, spec, this.support.daemonVolumeNames(spec,
                logicalVolumes(this.resolved)), this.copies, this.credentials);
        }

        @Override
        public void confirm(@NonNull InstanceSpec spec) throws IOException {
            for (int probe = 0; probe < CONFIRM_PROBES; probe++) {
                try {
                    Pace.sleep(CONFIRM_PACE);
                } catch (InterruptedException stopping) {
                    Thread.currentThread().interrupt();
                    this.unknown = true;
                    break;
                }
                InstanceStatus live = this.resolved.runtime().status(spec.handle());
                if (live.state() == ContainerState.UNREACHABLE) {
                    this.unknown = true;
                    break;
                }
                if (!live.running() || live.liveness() != WorkloadLiveness.SERVING) {
                    throw new IOException("it did not keep running on its restored Docker volumes: the daemon says "
                        + live.state() + ", " + live.liveness());
                }
            }
            if (this.unknown) {
                Blast.log("SNAPSHOT: whether", spec.handle(), "runs on its restored Docker volumes could not be"
                    + " established; the copies", this.copies, "are kept");
                return;
            }
            this.beside.keySet().forEach(volume -> RecordJournal.append(this.instanceId, InstanceModel.RESTORE_MADE,
                SWAPPED, volume));
        }

        /**
         * AIDEV-NOTE: the copies go only once the restored volumes stand established: a start seen running on them, or
         * an app handed back stopped whose backup taken before is found complete (its way back then); a put back
         * needs them no more. Otherwise they are kept, the only copy of what the app held.
         */
        @Override
        public void forget(@NonNull InstanceSpec spec) {
            this.kept = !this.putBack && (this.unknown || !this.wasRunning && !backupComplete(this.backupBefore));
            Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(this.instanceId))
                .first();
            if (row != null) {
                this.left = takeBackVolumeNotes(this.resolved, row.get(InstanceModel.RESTORE_MADE), this.kept);
            }
        }

        @Override
        public @NonNull List<String> left() {
            return this.left;
        }
    }

    /** @return whether the backup of that id stands complete now; false for none */
    private static boolean backupComplete(int backupId) {
        Row backup = Models.get(InstanceBackupModel.class).find().noCache()
            .where(InstanceBackupModel.ID.eq(backupId)).first();
        return backup != null && InstanceBackupModel.STATUS_COMPLETE.equals(backup.get(InstanceBackupModel.STATUS));
    }

    /**
     * A whole machine and its data disks: their way back is a daemon-side snapshot of each, under one name, in their
     * own pools ({@link NativeSnapshotSupport#keepWayBack}), which a restart puts back ({@link
     * #settleInterruptedRestore}). The stand-in the replace lands (an export imported) or was given (a guest filled)
     * is noted in the restore's journal as it is made, and only what was noted is ever taken back.
     * AIDEV-NOTE: the way back is asked for by its name on the guest once it is kept (then journaled, {@link
     * #WAY_BACK}), again once the swap is done and again before a put back: a refresh is Incus's copy, and a copy
     * that dropped the guest's snapshots would otherwise leave a put back that restores nothing and says the guest is
     * as it was. One that is gone ends the restore as what it is ({@link #lost}): nothing claimed, nothing started.
     *
     * @param missing what of the way back a put back found gone, filled by it; empty while it stands
     */
    private record MachineContent(@NonNull NativeSnapshotSupport support, @NonNull String wayBack, int instanceId,
                                  int backupBefore, @NonNull Replacing replacing, @NonNull List<String> stuck,
                                  @NonNull List<String> missing)
            implements ReplacedContent {

        @Override
        public void keep(@NonNull InstanceSpec spec) throws IOException {
            this.support.keepWayBack(spec, this.wayBack);
            requireWayBack(this.support, spec, this.wayBack);
            RecordJournal.append(this.instanceId, InstanceModel.RESTORE_MADE, WAY_BACK, this.wayBack);
        }

        @Override
        public void replace(@NonNull InstanceSpec spec) throws IOException {
            this.replacing.replace(spec);
            requireWayBack(this.support, spec, this.wayBack);
        }

        @Override
        public void putBack(@NonNull InstanceSpec spec) throws IOException {
            Row before = Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.ID.eq(this.instanceId)).first();
            try {
                requireWayBack(this.support, spec, this.wayBack);
            } catch (WayBackGone gone) {
                this.missing.addAll(gone.missing);
                // The stand-in goes by its notes even so; one that stays is left for a person by its lines.
                if (before != null) {
                    try {
                        takeBackStandIn(this.support, before);
                    } catch (IOException | RuntimeException stuck) {
                        Blast.log("SNAPSHOT: the stand-in of", this.instanceId, "a restore whose way back is gone"
                            + " made could not be taken back, kept as what the restore left -", stuck.getMessage());
                        standInLines(before.get(InstanceModel.RESTORE_MADE)).forEach(line ->
                            this.stuck.add(LEFT_STUCK + " " + line));
                    }
                }
                throw gone;
            }
            returnBefore(this.support, spec, this.wayBack, before);
            Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(this.instanceId))
                .first();
            if (row != null) {
                takeBackStandIn(this.support, row);
            }
        }

        /**
         * Lets go of the way back and of the old subvolume a container's swap by subvolume left aside: after the
         * container was seen running on what came in, or handed back stopped, as its way back goes. A way back a put
         * back found gone keeps what lies aside ({@link #LEFT_KEPT}), the only old copy then, and what stands of it
         * goes only once the backup taken before is found complete.
         */
        @Override
        public void forget(@NonNull InstanceSpec spec) {
            Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(this.instanceId))
                .first();
            if (!this.missing.isEmpty()) {
                if (backupComplete(this.backupBefore)) {
                    forgetQuietly(this.support, spec, this.wayBack);
                } else {
                    Blast.log("SNAPSHOT: what stands of the way back", this.wayBack, "of", spec.handle(), "is kept:"
                        + " the rest is gone and the backup taken before is not found complete");
                }
                for (RecordJournal.Line line : RecordJournal.lines(row == null ? null
                        : row.get(InstanceModel.RESTORE_MADE))) {
                    if (SWAP_ASIDE.equals(line.kind()) && line.values(1).size() == 1) {
                        this.stuck.add(LEFT_KEPT + " " + line);
                    }
                }
                return;
            }
            forgetQuietly(this.support, spec, this.wayBack);
            try {
                this.stuck.addAll(dropAside(this.support, row == null ? null : Journal.of(row).swapAside()));
            } catch (IOException unread) {
                // Its line is gone with the restore's record: the drop is tried by the handle, one left recorded.
                Blast.log("SNAPSHOT: the restore journal of", spec.handle(), "was not read, what its swap may have"
                    + " left aside is dropped by its handle -", unread.getMessage());
                this.stuck.addAll(dropAside(this.support, spec.handle()));
            }
        }

        @Override
        public @NonNull List<String> left() {
            return List.copyOf(this.stuck);
        }

        /**
         * Takes back the stand-in the restore's journal notes, by the journal's own take-back: the replace never began,
         * so the guest never held what came in. One it cannot take back stays noted for a person, by its lines.
         * AIDEV-NOTE: only a record that cannot be read throws, and then the restore's record stays whole, its
         * stand-in line with it, for the next start to take back (endHandedBack).
         */
        @Override
        public @NonNull List<String> withdraw() {
            Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(this.instanceId))
                .first();
            List<String> made = standInLines(row == null ? null : row.get(InstanceModel.RESTORE_MADE));
            if (made.isEmpty()) {
                return List.of();
            }
            try {
                Journal.of(Objects.requireNonNull(row)).takeBackStandIn(this.support);
                return List.of();
            } catch (IOException | RuntimeException stuck) {
                Blast.log("SNAPSHOT: the stand-in of", this.instanceId, "a restore made before it was refused could"
                    + " not be taken back, kept as what the restore left -", stuck.getMessage());
                return made.stream().map(line -> LEFT_STUCK + " " + line).toList();
            }
        }
    }

    /** A machine's way back that is gone where it must stand whole, each missing piece named. */
    private static final class WayBackGone extends IOException {
        private final @NonNull List<String> missing;

        WayBackGone(@NonNull String wayBack, @NonNull String handle, @NonNull List<String> missing) {
            super("the way back " + wayBack + " of " + handle + " is gone (" + String.join("; ", missing) + "), so"
                + " what it holds now is not established");
            this.missing = List.copyOf(missing);
        }
    }

    /** @throws WayBackGone naming each piece of the way back {@code wayBack} the daemon no longer holds */
    private static void requireWayBack(@NonNull NativeSnapshotSupport support, @NonNull InstanceSpec spec,
                                       @NonNull String wayBack) throws IOException {
        List<String> missing = support.wayBackMissing(spec, wayBack);
        if (!missing.isEmpty()) {
            throw new WayBackGone(wayBack, spec.handle(), missing);
        }
    }

    /**
     * Puts a stopped guest back as its way back kept it: a container whose restore noted a swap by its subvolume on
     * the subvolume itself ({@link NativeSnapshotSupport#returnSwapped}), anything else by its way back.
     *
     * @param row the guest's record, its restore's journal naming what the swap left aside; null for none
     */
    private static void returnBefore(@NonNull NativeSnapshotSupport support, @NonNull InstanceSpec spec,
                                     @NonNull String wayBack, @Nullable Row row) throws IOException {
        if (row != null && Journal.of(row).swapAside() != null) {
            support.returnSwapped(spec, wayBack);
        } else {
            support.returnTo(spec, wayBack);
        }
    }

    /** @return the lines of {@code journal} that note a stand-in or one of its volumes, each whole */
    private static @NonNull List<String> standInLines(@Nullable String journal) {
        List<String> lines = new ArrayList<>();
        for (RecordJournal.Line line : RecordJournal.lines(journal)) {
            if (STAND_IN.equals(line.kind()) || STAND_IN_VOLUME.equals(line.kind())) {
                lines.add(line.toString());
            }
        }
        return lines;
    }

    /**
     * Takes back a stand-in and its volumes a restore left, by the lines that keep them ({@link #standInLines}).
     *
     * @return those lines as they stay ({@link #LEFT_STUCK}) when they could not be taken back; none otherwise
     */
    private static @NonNull List<String> takeBackLeftStandIn(@NonNull Supplier<InstanceRuntime> runtime,
                                                             @NonNull List<String> lines) {
        String handle = null;
        List<LandingSupport.MadeVolume> volumes = new ArrayList<>();
        for (String each : lines) {
            RecordJournal.Line line = RecordJournal.lines(each).getFirst();
            LandingSupport.MadeVolume volume = STAND_IN_VOLUME.equals(line.kind())
                ? LandingJournal.volumeOf(line.values(2)) : null;
            if (STAND_IN.equals(line.kind()) && line.values(1).size() == 1) {
                handle = line.values(1).getFirst();
            } else if (volume != null) {
                volumes.add(volume);
            }
        }
        try {
            if (!(runtime.get() instanceof LandingSupport landing)) {
                throw new IOException("its runtime takes back no stand-in it made");
            }
            landing.takeBack(handle, volumes);
            return List.of();
        } catch (IOException | RuntimeException stuck) {
            Blast.log("SNAPSHOT: could not take back the stand-in", handle, volumes, "a restore left -",
                stuck.getMessage());
            return lines.stream().map(line -> LEFT_STUCK + " " + line).toList();
        }
    }

    /** Removes a machine's way back; a failure is logged, never thrown over the outcome it follows. */
    private static void forgetQuietly(@NonNull NativeSnapshotSupport support, @NonNull InstanceSpec spec,
                                      @NonNull String wayBack) {
        try {
            support.forgetWayBack(spec, wayBack);
        } catch (IOException | RuntimeException stuck) {
            Blast.log("SNAPSHOT: could not remove the way back", wayBack, "of", spec.handle(), "-",
                stuck.getMessage());
        }
    }

    /** A line of the restore's journal: a folder's rollback snapshot, "folder NAME SNAPSHOT". */
    static final String FOLDER = "folder";

    /**
     * A line of the restore's journal: where a folder's rollback snapshot goes, "copying NAME SNAPSHOT", written before
     * it is taken; {@link #FOLDER} says it is whole.
     */
    private static final String COPYING = "copying";

    /** A line of the restore's journal: a named volume's whole cold copy, "volume NAME FILE". */
    private static final String KEPT_VOLUME = "volume";

    /** A line of the restore's journal: the replace of a named volume began, "began NAME". */
    private static final String BEGAN = "began";

    /** A line of the restore's journal: the stand-in a machine's replace made, "standin HANDLE". */
    private static final String STAND_IN = "standin";

    /** A line of the restore's journal: a volume of that stand-in, "standin_volume POOL NAME". */
    private static final String STAND_IN_VOLUME = "standin_volume";

    /**
     * A line of the restore's journal: a machine's way back, asked for by its name once kept and found whole,
     * "way_back NAME"; a settle without it finds the keep cut off, which nothing of the machine followed.
     */
    private static final String WAY_BACK = "way_back";

    /** A line of the restore's journal: a volume filled beside an app's Docker volume, "beside_volume NAME". */
    private static final String BESIDE_VOLUME = "beside_volume";

    /**
     * A line of the restore's journal: a Docker volume's proven copy, its way back, "copy_volume NAME", written once
     * its name was found free and before it is made; {@link #VOLUME_COPY} says it is whole.
     */
    private static final String COPY_VOLUME = "copy_volume";

    /** A line of the restore's journal: a Docker volume's whole proven copy, "volume_copy VOLUME COPY". */
    private static final String VOLUME_COPY = "volume_copy";

    /** A line of the restore's journal: a Docker volume is about to be emptied for its swap, "swapping VOLUME". */
    private static final String SWAPPING = "swapping";

    /** A line of the restore's journal: the app was seen running on that swapped volume, "swapped VOLUME". */
    private static final String SWAPPED = "swapped";

    /**
     * A line of the restore's journal: a system container's swap by subvolume leaves its old subvolume aside,
     * "swap_aside HANDLE", written before the swap (GuestSwap#subvolume).
     */
    private static final String SWAP_ASIDE = "swap_aside";

    /**
     * A line of the restore's journal: the restore starts no helper that writes for it (a backup's export is read by
     * the controller itself), "no_helper", written once it is recorded; a journal without it may have one to end.
     *
     * AIDEV-NOTE: on an Incus server whose machine runs no Docker no helper can be asked (BorgHelper.endRestores says
     * false), so before this line a refused restore of an export kept its stand-in recorded for a start that could
     * never end a helper, and nothing named it (found on Daystrom's nightstrom 2026-12-20).
     */
    private static final String NO_HELPER = "no_helper";

    /**
     * A line of an app's restore journal that outlives its restore, "left_kept LINE": what a restore made and kept on
     * purpose, the only copy of what the app held because the restored data was not established; LINE is the
     * restore's own line. Every restore's journal carries it on ({@link #beginRestore}); only a person removes it
     * ({@link #removeLeft}).
     */
    static final String LEFT_KEPT = "left_kept";

    /** As {@link #LEFT_KEPT}, "left_stuck LINE": what a restore made and its end could not remove. */
    static final String LEFT_STUCK = "left_stuck";

    /**
     * What an app's journal keeps, as "left_stuck moved_volume SERVER NAME", of a Docker named volume a move of its
     * volumes onto its folders could not remove: an old copy only, which only a person removes ({@link #removeLeft}).
     */
    public static final String MOVED_VOLUME = "moved_volume";

    /**
     * Notes on the app the Docker named volumes a committed move of its volumes onto its folders could not remove,
     * each one its server's daemon did not answer absent.
     */
    static void keepMovedVolumes(int instanceId, @NonNull String serverName, @NonNull Collection<String> volumes) {
        InstanceOperationLock.holdingStored(instanceId, () -> {
            Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId))
                .first();
            String journal = row == null ? null : row.get(InstanceModel.RESTORE_MADE);
            for (String volume : volumes) {
                String rest = MOVED_VOLUME + " " + serverName + " " + volume;
                boolean noted = RecordJournal.lines(journal).stream()
                    .anyMatch(line -> LEFT_STUCK.equals(line.kind()) && rest.equals(line.rest()));
                if (!noted && !KeptOldVolumes.absent(serverName, volume)) {
                    RecordJournal.append(instanceId, InstanceModel.RESTORE_MADE, LEFT_STUCK, MOVED_VOLUME, serverName,
                        volume);
                    Blast.log("VOLUMES: kept the named volume", volume, "of instance", instanceId, "on", serverName,
                        "- its move onto its folders could not remove it");
                }
            }
            return null;
        });
    }

    /**
     * What the restore's journal ({@link InstanceModel#RESTORE_MADE}) holds.
     *
     * @param folders        each folder's rollback snapshot, by folder name
     * @param began          the cold copy of each named volume whose replace began, by volume name
     * @param standIn        the stand-in a machine's replace made and did not remove, null for none
     * @param standInVolumes the volumes that stand-in made and did not remove
     * @param copying        each folder's rollback snapshot as planned before it was taken, by folder name
     * @param volumeCopies   each Docker volume's whole proven copy, by volume
     * @param swapping       the Docker volumes whose swap began
     * @param swapped        the swapped Docker volumes the app was seen running on
     * @param wayBackKept    whether a machine's way back stood whole once kept ({@link #WAY_BACK})
     */
    record Journal(@NonNull Map<String, String> folders, @NonNull Map<String, Path> began,
                           @Nullable String standIn, @NonNull List<LandingSupport.MadeVolume> standInVolumes,
                           @NonNull Map<String, String> copying, @NonNull Map<String, String> volumeCopies,
                           @NonNull List<String> swapping, @NonNull Set<String> swapped,
                           @Nullable String swapAside, boolean helperless, boolean wayBackKept) {

        /**
         * @throws IOException for a line it cannot read, or a begun volume or a Docker volume whose swap began without
         *                     its whole copy
         */
        static @NonNull Journal of(@NonNull Row row) throws IOException {
            Map<String, String> folders = new LinkedHashMap<>();
            Map<String, String> copying = new LinkedHashMap<>();
            Map<String, Path> kept = new LinkedHashMap<>();
            Map<String, Path> began = new LinkedHashMap<>();
            List<String> begun = new ArrayList<>();
            String standIn = null;
            List<LandingSupport.MadeVolume> standInVolumes = new ArrayList<>();
            Map<String, String> volumeCopies = new LinkedHashMap<>();
            List<String> swapping = new ArrayList<>();
            Set<String> swapped = new LinkedHashSet<>();
            String swapAside = null;
            boolean helperless = false;
            boolean wayBackKept = false;
            for (RecordJournal.Line line : RecordJournal.lines(row.get(InstanceModel.RESTORE_MADE))) {
                List<String> values = line.values(2);
                LandingSupport.MadeVolume volume = STAND_IN_VOLUME.equals(line.kind())
                    ? LandingJournal.volumeOf(values) : null;
                if (FOLDER.equals(line.kind()) && values.size() == 2) {
                    folders.put(values.get(0), values.get(1));
                } else if (COPYING.equals(line.kind()) && values.size() == 2) {
                    copying.put(values.get(0), values.get(1));
                } else if (KEPT_VOLUME.equals(line.kind()) && values.size() == 2) {
                    kept.put(values.get(0), Path.of(values.get(1)));
                } else if (BEGAN.equals(line.kind()) && values.size() == 1) {
                    begun.add(values.getFirst());
                } else if (STAND_IN.equals(line.kind()) && values.size() == 1) {
                    standIn = values.getFirst();
                } else if (volume != null) {
                    standInVolumes.add(volume);
                } else if (VOLUME_COPY.equals(line.kind()) && values.size() == 2) {
                    volumeCopies.put(values.get(0), values.get(1));
                } else if (SWAPPING.equals(line.kind()) && values.size() == 1) {
                    swapping.add(values.getFirst());
                } else if (SWAPPED.equals(line.kind()) && values.size() == 1) {
                    swapped.add(values.getFirst());
                } else if (SWAP_ASIDE.equals(line.kind()) && values.size() == 1) {
                    swapAside = values.getFirst();
                } else if (NO_HELPER.equals(line.kind()) && values.isEmpty()) {
                    helperless = true;
                } else if (WAY_BACK.equals(line.kind()) && values.size() == 1) {
                    wayBackKept = true;
                } else if (InstanceVolumes.UNPACKING.equals(line.kind()) || InstanceVolumes.UNPACKED.equals(line.kind())
                        || InstanceVolumes.UNPACKING_ON.equals(line.kind())
                        || InstanceVolumes.UNPACKED_ON.equals(line.kind())
                        || BESIDE_VOLUME.equals(line.kind()) || COPY_VOLUME.equals(line.kind())
                        || LEFT_KEPT.equals(line.kind()) || LEFT_STUCK.equals(line.kind())) {
                    // What an unpack made beside the folders, what a fill made beside the Docker volumes and their
                    // copies as planned are no way back: InstanceVolumes.removeUnpacked and takeBackVolumeNotes
                    // remove them.
                    continue;
                } else {
                    throw new IOException("the record of its restore holds a line it cannot read: " + line);
                }
            }
            for (String volume : begun) {
                Path copy = kept.get(volume);
                if (copy == null) {
                    throw new IOException("the replace of named volume " + volume + " began with no whole copy kept");
                }
                began.put(volume, copy);
            }
            for (String volume : swapping) {
                if (!volumeCopies.containsKey(volume)) {
                    throw new IOException("the swap of Docker volume " + volume + " began with no whole copy kept");
                }
            }
            return new Journal(folders, began, standIn, standInVolumes, copying, volumeCopies, List.copyOf(swapping),
                Set.copyOf(swapped), swapAside, helperless, wayBackKept);
        }

        /** @return whether a swap of Docker volumes began and the app was not seen running on every one of them */
        boolean swapUnconfirmed() {
            return !this.swapped.containsAll(this.swapping);
        }

        /**
         * @return each planned rollback snapshot no {@link #FOLDER} line says is whole, by folder name: one a restart
         *         cut off before or while it was taken, which no put back reads and which goes with the restore
         */
        @NonNull Map<String, String> unconfirmed() {
            Map<String, String> left = new LinkedHashMap<>();
            Set<String> whole = new HashSet<>(this.folders.values());
            this.copying.forEach((folder, copy) -> {
                if (!whole.contains(copy)) left.put(folder, copy);
            });
            return left;
        }

        /** Removes the stand-in and its volumes this journal names, and nothing else; none named is nothing to do. */
        void takeBackStandIn(@NonNull LandingSupport support) throws IOException {
            if (this.standIn != null || !this.standInVolumes.isEmpty()) {
                support.takeBack(this.standIn, this.standInVolumes);
            }
        }
    }

    /**
     * Records on the app what a restart in the middle of its in-place restore needs: the way back, that the app is
     * handed back stopped, whether it is started again, the backup taken before and an empty journal.
     *
     * @param wayBack the machine's or named volumes' way back, null for a restore of folders alone
     */
    static void beginRestore(int instanceId, @Nullable String wayBack, @Nullable Integer backupBefore,
                                     boolean restart) {
        beginRestore(instanceId, wayBack, backupBefore, restart, false);
    }

    /**
     * {@link #beginRestore(int, String, Integer, boolean)}; {@code keepJournal} keeps the lines the caller's own
     * record of the same restore journaled already (what it unpacked beside the folders), never an empty one.
     */
    static void beginRestore(int instanceId, @Nullable String wayBack, @Nullable Integer backupBefore,
                             boolean restart, boolean keepJournal) {
        var begun = Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.RESTORE_WAY_BACK, (Object) wayBack)
            .assign(InstanceModel.RESTORE_SETTLED, InstanceModel.STATUS_STOPPED)
            .assign(InstanceModel.RESTORE_RESTART, restart)
            .assign(InstanceModel.RESTORE_BACKUP_ID, (Object) backupBefore)
            .assign(InstanceModel.RESTORE_PUT_BACK, false);
        if (!keepJournal) {
            // What earlier restores left outlives this one too: only a person removes it (removeLeft).
            Row before = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId))
                .first();
            begun = begun.assign(InstanceModel.RESTORE_MADE, String.join("\n",
                leftOf(before == null ? null : before.get(InstanceModel.RESTORE_MADE))));
        }
        begun.updateAll();
    }

    /** Marks on the app that its data is to be put back from the way back, or that it was. */
    static void markPutBack(int instanceId, boolean putBack) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.RESTORE_PUT_BACK, putBack).updateAll();
    }

    /**
     * Takes the folders' rollback point for a restore: where each copy goes noted in the restore's journal before
     * any is taken ({@link #COPYING}), then each copy noted whole once all are ({@link #FOLDER}), the only lines a put
     * back reads; a settle removes a planned copy no FOLDER line confirms ({@link Journal#unconfirmed}).
     *
     * @throws Violations naming the folder the host could not copy; the copies before it are removed
     */
    static InstanceVolumes.@NonNull RollbackPoint takeRollbackPoint(int instanceId, @NonNull String serverName,
                                                                     @NonNull Collection<String> folders) {
        InstanceVolumes.RollbackPoint point = InstanceVolumes.RollbackPoint.plan(instanceId, serverName, folders);
        point.planned().forEach((folder, copy) -> RecordJournal.append(instanceId, InstanceModel.RESTORE_MADE, COPYING,
            folder, copy));
        point.takeCopies();
        point.snapshots().forEach((folder, copy) -> RecordJournal.append(instanceId, InstanceModel.RESTORE_MADE, FOLDER,
            folder, copy));
        return point;
    }

    /** Clears what {@link #beginRestore} recorded. */
    static void endRestore(int instanceId) {
        endRestore(instanceId, List.of());
    }

    /**
     * Clears what {@link #beginRestore} recorded but the journal's lines that outlive it, earlier ones and
     * {@code left}: what this restore made and leaves, kept for a person ({@link #LEFT_KEPT}, {@link #LEFT_STUCK}).
     */
    static void endRestore(int instanceId, @NonNull Collection<String> left) {
        Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId)).first();
        List<String> kept = new ArrayList<>(leftOf(row == null ? null : row.get(InstanceModel.RESTORE_MADE)));
        left.forEach(line -> {
            if (!kept.contains(line)) kept.add(line);
        });
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.RESTORE_WAY_BACK, (Object) null)
            .assign(InstanceModel.RESTORE_SETTLED, (Object) null)
            .assign(InstanceModel.RESTORE_RESTART, false)
            .assign(InstanceModel.RESTORE_BACKUP_ID, (Object) null)
            .assign(InstanceModel.RESTORE_PUT_BACK, false)
            .assign(InstanceModel.RESTORE_MADE, kept.isEmpty() ? null : String.join("\n", kept))
            .updateAll();
    }

    /** @return the lines of a restore journal that outlive its restore, each whole */
    private static @NonNull List<String> leftOf(@Nullable String journal) {
        List<String> left = new ArrayList<>();
        for (RecordJournal.Line line : RecordJournal.lines(journal)) {
            if (LEFT_KEPT.equals(line.kind()) || LEFT_STUCK.equals(line.kind())) {
                left.add(line.toString());
            }
        }
        return left;
    }

    /** @return whether the app keeps what its restores left, none of them recorded now */
    static boolean keepsLeft(@NonNull Row app) {
        return app.get(InstanceModel.RESTORE_SETTLED) == null && !leftOf(app.get(InstanceModel.RESTORE_MADE)).isEmpty();
    }

    /**
     * Removes what the app's restores left, each by the restore's own line, as its end would have; nothing while a
     * restore of it is recorded ({@link #removeLeft(Row, Supplier)}).
     *
     * @return how many it removed
     * @throws Violations {@code restore_left_remove_failed} naming what stays
     */
    static int removeLeft(@NonNull InstanceService instances, int instanceId) {
        return InstanceOperationLock.holdingStored(instanceId, () -> {
            Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId))
                .first();
            if (row == null || !keepsLeft(row)) {
                return 0;
            }
            Resolved resolved = instances.resolve(instanceId);
            return removeLeft(row, resolved::runtime).size();
        });
    }

    /**
     * Removes what a stored app's restores left as its delete with data does, trashed or not (its runtime as its
     * stored kind makes it, never resolved), and the stand-in a restore still recorded on it notes.
     *
     * AIDEV-NOTE: while a restore of it is recorded its settle owns the journal, so what earlier restores left is
     * neither removed nor let go: the delete is refused naming it, never a record lost with nothing removed. Its noted
     * stand-in is taken back here instead, its helpers ended first: no start settles a record that is trashed or gone
     * (the boot settle reads live rows), so one left noted would be named nowhere (found on nightstrom 2026-12-20).
     *
     * @return what it removed, each by its name
     * @throws Violations {@code restore_left_remove_failed} naming what stays
     */
    static @NonNull List<String> removeLeftWithData(int instanceId) {
        return InstanceOperationLock.holdingStored(instanceId, () -> {
            Row row = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
            if (row == null) {
                return List.of();
            }
            String serverName = HostModel.canonicalNameOf(row.get(InstanceModel.HOST_ID));
            Supplier<InstanceRuntime> runtime = () -> {
                InstanceKindHandler handler = InstanceKinds.handlerOf(row);
                if (handler == null) {
                    throw new IllegalStateException("its kind is unknown, so no driver takes its volumes back");
                }
                return InstanceService.runtimeFor(handler, serverName);
            };
            List<String> removed = new ArrayList<>();
            String journal = row.get(InstanceModel.RESTORE_MADE);
            List<String> left = leftOf(journal);
            if (!left.isEmpty() && !keepsLeft(row)) {
                Blast.log("SNAPSHOT: what the restores of", instanceId, "left stays: a restore of it is recorded and"
                    + " settles first -", left);
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("restore_left_remove_failed")
                    .withArg("left", String.join(", ", leftNames(left))));
            }
            List<String> standIn = row.get(InstanceModel.RESTORE_SETTLED) == null ? List.of() : standInLines(journal);
            if (!standIn.isEmpty()) {
                List<String> stays = endHelpers(instanceId, serverName) ? takeBackLeftStandIn(runtime, standIn)
                    : standIn.stream().map(line -> LEFT_STUCK + " " + line).toList();
                if (!stays.isEmpty()) {
                    Blast.log("SNAPSHOT: the stand-in the recorded restore of", instanceId, "notes stays: a writer of"
                        + " it could not be ended or it could not be taken back -", standIn);
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("restore_left_remove_failed")
                        .withArg("left", String.join(", ", leftNames(stays))));
                }
                List<String> others = new ArrayList<>();
                RecordJournal.lines(journal).forEach(line -> {
                    if (!standIn.contains(line.toString())) others.add(line.toString());
                });
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                    .assign(InstanceModel.RESTORE_MADE, others.isEmpty() ? null : String.join("\n", others))
                    .updateAll();
                removed.addAll(leftNames(standIn.stream().map(line -> LEFT_STUCK + " " + line).toList()));
            }
            if (left.isEmpty()) {
                return removed;
            }
            removed.addAll(removeLeft(row, runtime));
            return removed;
        });
    }

    /**
     * Removes what the app {@code row} keeps from its restores, each by the restore's own line: the folders' copies by
     * InstanceVolumes.removeUnpacked, the Docker volumes by {@link #takeBackVolumeNotes}; one established absent is
     * gone, what stays stays noted with the reason it was left for.
     *
     * @return what it removed, each by its name
     * @throws Violations {@code restore_left_remove_failed} naming what stays
     */
    private static @NonNull List<String> removeLeft(@NonNull Row row, @NonNull Supplier<InstanceRuntime> runtime) {
        int instanceId = row.get(InstanceModel.ID);
        List<String> left = leftOf(row.get(InstanceModel.RESTORE_MADE));
        // Each restore's own line, to the line that keeps it: what stays keeps the reason it was left for.
        Map<String, String> made = new LinkedHashMap<>();
        left.forEach(line -> made.put(RecordJournal.lines(line).getFirst().rest(), line));
        String serverName = HostModel.canonicalNameOf(row.get(InstanceModel.HOST_ID));
        // A subvolume a container's swap left aside goes by its server's helper; the rest by the lanes that made it.
        List<String> stays = new ArrayList<>();
        List<String> standIn = new ArrayList<>();
        List<String> others = new ArrayList<>();
        for (String each : made.keySet()) {
            RecordJournal.Line line = RecordJournal.lines(each).getFirst();
            if (SWAP_ASIDE.equals(line.kind()) && line.values(1).size() == 1) {
                stays.addAll(runtime.get() instanceof NativeSnapshotSupport support
                    ? dropAside(support, line.values(1).getFirst()) : List.of(LEFT_STUCK + " " + each));
            } else if (STAND_IN.equals(line.kind()) || STAND_IN_VOLUME.equals(line.kind())) {
                standIn.add(each);
            } else if (MOVED_VOLUME.equals(line.kind()) && line.values(2).size() == 2) {
                // A name the app declares as its named volume again is its live data, never this old copy.
                if (ContainerVolumeMoves.declaresNamed(row, line.values(2).getLast())) {
                    stays.add(LEFT_STUCK + " " + each);
                    continue;
                }
                try {
                    KeptOldVolumes.removeNamed(line.values(2).getFirst(), line.values(2).getLast(), instanceId);
                } catch (RuntimeException refused) {
                    // Refused or unknown, it stays recorded: nothing established it gone.
                    Blast.log("VOLUMES: the named volume", line.values(2).getLast(), "the move of instance",
                        instanceId, "left stays -", refused.getMessage());
                    stays.add(LEFT_STUCK + " " + each);
                }
            } else {
                others.add(each);
            }
        }
        if (!standIn.isEmpty()) {
            stays.addAll(takeBackLeftStandIn(runtime, standIn));
        }
        String journal = String.join("\n", others);
        stays.addAll(InstanceVolumes.removeUnpacked(instanceId, serverName, journal));
        stays.addAll(takeBackVolumeNotes(instanceId, serverName, runtime, journal, false));
        stays.replaceAll(line -> made.getOrDefault(RecordJournal.lines(line).getFirst().rest(), line));
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.RESTORE_MADE, stays.isEmpty() ? null : String.join("\n", stays)).updateAll();
        if (!stays.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("restore_left_remove_failed")
                .withArg("left", String.join(", ", leftNames(stays))));
        }
        return leftNames(left);
    }

    /** @return what each line that outlives a restore names: a Docker volume's name or a folder copy's path */
    private static @NonNull List<String> leftNames(@NonNull Collection<String> left) {
        List<String> names = new ArrayList<>();
        for (String each : left) {
            RecordJournal.Line made = RecordJournal.lines(RecordJournal.lines(each).getFirst().rest()).getFirst();
            if (SWAP_ASIDE.equals(made.kind()) || STAND_IN.equals(made.kind())) {
                names.add(made.values(1).getFirst() + (SWAP_ASIDE.equals(made.kind()) ? GuestSwap.PART : ""));
                continue;
            }
            boolean on = InstanceVolumes.UNPACKING_ON.equals(made.kind())
                || InstanceVolumes.UNPACKED_ON.equals(made.kind());
            LandingSupport.MadeVolume volume = BESIDE_VOLUME.equals(made.kind()) || COPY_VOLUME.equals(made.kind())
                || STAND_IN_VOLUME.equals(made.kind()) ? LandingJournal.volumeOf(made.values(2)) : null;
            names.add(volume != null ? volume.name() : made.values(on ? 3 : 2).getLast());
        }
        return names;
    }

    /**
     * What an app's read says of what its restores left: one line for what was kept as the only copy of what it held,
     * one for what could not be removed, one for the named volumes a move of its volumes onto its folders left;
     * nothing for an app that keeps none, or while a restore of it is recorded.
     *
     * @return per app key its lines
     */
    static @NonNull Map<String, List<RecordReadLines.Line>> leftReadLines(@NonNull List<Row> apps,
                                                                         @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
        for (Row app : apps) {
            if (!keepsLeft(app)) {
                continue;
            }
            List<String> kept = new ArrayList<>();
            List<String> stuck = new ArrayList<>();
            List<String> moved = new ArrayList<>();
            for (String line : leftOf(app.get(InstanceModel.RESTORE_MADE))) {
                boolean fromMove = RecordJournal.lines(RecordJournal.lines(line).getFirst().rest()).getFirst().kind()
                    .equals(MOVED_VOLUME);
                (fromMove ? moved : line.startsWith(LEFT_KEPT + " ") ? kept : stuck).add(line);
            }
            List<RecordReadLines.Line> said = new ArrayList<>();
            if (!kept.isEmpty()) {
                said.add(new RecordReadLines.Line(LEFT_KEPT, access.text(HohenheimMicrocopy.INSTANCE_BACKUP
                    .of("restore_left_kept").withArg("left", String.join(", ", leftNames(kept))))));
            }
            if (!stuck.isEmpty()) {
                said.add(new RecordReadLines.Line(LEFT_STUCK, access.text(HohenheimMicrocopy.INSTANCE_BACKUP
                    .of("restore_left_stuck").withArg("left", String.join(", ", leftNames(stuck))))));
            }
            if (!moved.isEmpty()) {
                said.add(new RecordReadLines.Line(MOVED_VOLUME, access.text(HohenheimMicrocopy.INSTANCE_BACKUP
                    .of("volumes_move_left").withArg("left", String.join(", ", leftNames(moved)))
                    .withArg("code", RecordCodes.nameUnjudged(InstanceModel.MODEL_ID,
                        String.valueOf((Object) app.get(InstanceModel.ID)))))));
            }
            lines.put(String.valueOf((Object) app.get(InstanceModel.ID)), said);
        }
        return lines;
    }

    /**
     * The words naming an app's way back and the backup taken before its restore, for a person who puts it back.
     *
     * AIDEV-NOTE: English operator diagnostics stored as the error's detail, the Restored.notRestored rule: they name
     * daemon snapshots, controller folders and record codes.
     *
     * @param wayBack  the machine's or named volumes' way back, null for a restore of folders alone
     * @param machine  whether the way back is a whole machine's daemon-side snapshot, else a folder of cold copies
     * @param folders  the host folders' rollback snapshots that are kept with it, by folder name
     */
    static @NonNull String wayBackWords(@Nullable String wayBack, boolean machine,
                                                @Nullable Integer backupBefore, @NonNull Map<String, String> folders) {
        List<String> words = new ArrayList<>();
        if (wayBack != null) {
            words.add(machine
                ? "its way back is the snapshot " + wayBack + " of the machine and of each data disk, kept at its server"
                : "its way back is the copy of its named volumes from before the restore, one tar per volume, in the"
                    + " folder " + wayBack + " of the controller, kept");
        }
        if (!folders.isEmpty()) {
            words.add("its folders' way back is the rollback snapshot of each, kept: " + folders);
        }
        if (backupBefore != null) {
            words.add("the backup taken just before the restore is " + RecordCodes.nameUnjudged(
                InstanceBackupModel.MODEL_ID, String.valueOf(backupBefore)));
        }
        return String.join("; ", words);
    }

    /**
     * Settles at boot the in-place restore an app records that must be put back: one a restart cut off before it
     * handed the app back, or whose put back failed or was cut off ({@link InstanceModel#RESTORE_PUT_BACK}).
     *
     * In one pass its folders return to their rollback snapshots, a whole machine with its definition and every data
     * disk to its way back, and the named volumes whose replace began to their whole copies; the way back and the
     * stand-in are removed, the app is handed back as it ran and its history says the restore was undone. A put back
     * that fails holds the app in error, in words naming every way back, which is kept, and leaves the restore
     * recorded and marked, so nothing starts it ({@link InstanceOperationGuard#requireOperable}) and the next boot
     * tries again. A machine's way back kept whole and gone now ends the restore as {@link #settleLost} says.
     *
     * @return whether the app now stands as it was before the restore, running if it ran
     */
    static boolean settleInterruptedRestore(@NonNull InstanceService instances, @NonNull Resolved resolved) {
        Row row = resolved.row();
        String wayBack = row.get(InstanceModel.RESTORE_WAY_BACK);
        int instanceId = row.get(InstanceModel.ID);
        String name = String.valueOf((Object) row.get(InstanceModel.NAME));
        String settled = Objects.requireNonNullElse(row.get(InstanceModel.RESTORE_SETTLED),
            InstanceModel.STATUS_STOPPED);
        boolean restart = Boolean.TRUE.equals(row.get(InstanceModel.RESTORE_RESTART));
        Integer backupBefore = row.get(InstanceModel.RESTORE_BACKUP_ID);
        String serverName = HostModel.nameOf(resolved.serverId());
        boolean machine = resolved.runtime() instanceof NativeSnapshotSupport;
        Map<String, String> folders = Map.of();
        Map<String, String> volumeCopies = Map.of();
        Map<String, String> unconfirmed = Map.of();
        String aside = null;
        markPutBack(instanceId, true);
        try {
            Journal journal = Journal.of(row);
            folders = journal.folders();
            volumeCopies = journal.volumeCopies();
            unconfirmed = journal.unconfirmed();
            InstanceVolumes.RollbackPoint.recorded(instanceId, serverName, folders).putBack();
            if (resolved.runtime() instanceof NativeSnapshotSupport support) {
                if (wayBack != null) {
                    // A way back kept whole and gone now puts nothing back: the machine's state is not established.
                    List<String> missing = journal.wayBackKept() ? support.wayBackMissing(resolved.spec(), wayBack)
                        : List.of();
                    if (!missing.isEmpty()) {
                        return settleLost(instances, resolved, support, journal,
                            new WayBackGone(wayBack, resolved.spec().handle(), missing), backupBefore, folders,
                            unconfirmed);
                    }
                    returnBefore(support, resolved.spec(), wayBack, row);
                }
                endFillers(resolved, journal);
                journal.takeBackStandIn(support);
                aside = journal.swapAside();
            } else if (!journal.began().isEmpty()) {
                putBackNamed(instances, instanceId, journal.began());
            }
            if (!journal.swapping().isEmpty()) {
                putBackSwapped(instances, instanceId, journal);
            }
        } catch (IOException | RuntimeException notPutBack) {
            InstanceOperationGuard.stampError(instances.leases(), instanceId, resolved.serverId(), name,
                HohenheimActivityAction.WORKLOAD_RESTORE_STRANDED, wayBackWords(wayBack, machine, backupBefore,
                    folders) + copiesWords(volumeCopies) + " - " + HohenheimViolations.reasonOf(notPutBack));
            Blast.log("SNAPSHOT: could not put back the interrupted restore of", name, "- way back", wayBack,
                folders, "kept, tried again at the next start -", notPutBack.getMessage());
            return false;
        }
        List<String> left = new ArrayList<>(forgetRecorded(resolved, wayBack, folders, unconfirmed, false));
        if (resolved.runtime() instanceof NativeSnapshotSupport support) {
            left.addAll(dropAside(support, aside));
        }
        endRestore(instanceId, left);
        InstanceOperationGuard.stampSettled(instances.leases(), instanceId, resolved.serverId(), settled, name);
        History.event(Models.get(InstanceModel.class), instanceId,
            Change.fact(HohenheimActivityAction.RESTORE_UNDONE, Map.of()));
        Blast.log("SNAPSHOT: put back the interrupted restore of", name, "->", settled);
        return !restart || startAfterRestore(instances, resolved);
    }

    /**
     * Ends at boot a restore to put back whose machine's way back, kept whole, is gone: nothing puts the machine back,
     * so what it holds is not established; it is held stopped in error, never started, and the restore ends, its
     * folders already put back, its stand-in taken back and what stays named by its journal ({@link #LEFT_KEPT},
     * {@link #LEFT_STUCK}). What stands of the way back goes only once the backup taken before is found complete.
     *
     * @return false: the app does not stand as it was
     */
    private static boolean settleLost(@NonNull InstanceService instances, @NonNull Resolved resolved,
                                      @NonNull NativeSnapshotSupport support, @NonNull Journal journal,
                                      @NonNull WayBackGone gone, @Nullable Integer backupBefore,
                                      @NonNull Map<String, String> folders, @NonNull Map<String, String> unconfirmed) {
        Row row = resolved.row();
        int instanceId = row.get(InstanceModel.ID);
        List<String> left = new ArrayList<>();
        try {
            endFillers(resolved, journal);
            journal.takeBackStandIn(support);
        } catch (IOException | RuntimeException stuck) {
            Blast.log("SNAPSHOT: the stand-in of", instanceId, "a restore whose way back is gone made could not be"
                + " taken back, kept as what the restore left -", stuck.getMessage());
            standInLines(row.get(InstanceModel.RESTORE_MADE)).forEach(line -> left.add(LEFT_STUCK + " " + line));
        }
        String wayBack = backupBefore != null && backupComplete(backupBefore)
            ? row.get(InstanceModel.RESTORE_WAY_BACK) : null;
        left.addAll(forgetRecorded(resolved, wayBack, folders, unconfirmed, true));
        endRestore(instanceId, left);
        InstanceOperationGuard.stampError(instances.leases(), instanceId, resolved.serverId(),
            row.get(InstanceModel.NAME), HohenheimActivityAction.WORKLOAD_RESTORE_FAILED, lostWords(gone, backupBefore));
        Blast.log("SNAPSHOT: the interrupted restore of", row.get(InstanceModel.NAME), "cannot be put back -",
            gone.getMessage());
        return false;
    }

    /** Puts the named volumes whose replace began back from their whole copies, the container made again for them. */
    private static void putBackNamed(@NonNull InstanceService instances, int instanceId,
                                     @NonNull Map<String, Path> began) throws IOException {
        // Read BEFORE resolve derives the environment (InstanceDatabaseLinks.credentialGenerations says why).
        Map<Integer, Integer> credentials = InstanceDatabaseLinks.credentialGenerations(instanceId);
        Resolved current = instances.resolve(instanceId);
        replaceNamed(instances, current, requireSupport(current), PortPublications.ensureClaimed(current, instanceId),
            logicalVolumes(current), began, credentials);
    }

    /**
     * Puts the Docker volumes whose swap began back from their whole proven copies ({@link #swapIn}), the container
     * made again over them.
     */
    private static void putBackSwapped(@NonNull InstanceService instances, int instanceId,
                                       @NonNull Journal journal) throws IOException {
        // Read BEFORE resolve derives the environment (InstanceDatabaseLinks.credentialGenerations says why).
        Map<Integer, Integer> credentials = InstanceDatabaseLinks.credentialGenerations(instanceId);
        Resolved current = instances.resolve(instanceId);
        VolumeSnapshotSupport support = requireSupport(current);
        InstanceSpec spec = PortPublications.ensureClaimed(current, instanceId);
        Map<String, String> from = new LinkedHashMap<>();
        journal.swapping().forEach(volume -> from.put(volume, journal.volumeCopies().get(volume)));
        swapIn(instances, current, support, spec, support.daemonVolumeNames(spec, logicalVolumes(current)), from,
            credentials);
    }

    /** @return the words naming the proven copies of an app's Docker volumes kept as their way back, empty for none */
    private static @NonNull String copiesWords(@NonNull Map<String, String> copies) {
        return copies.isEmpty() ? "" : "; its Docker volumes' way back is the proven copy of each, kept at its"
            + " server: " + copies;
    }

    /**
     * Lets go of a restore's way back and its folders' rollback snapshots, the ones its journal confirms whole and the
     * ones it only planned; a failure is logged, never thrown.
     *
     * @param keepCopies whether what may hold the only old contents stays, as nothing established it may go: the copies
     *                   of its Docker volumes and the old subvolume a container's swap left aside, each kept for a
     *                   person ({@link #LEFT_KEPT})
     * @return the lines of what it made and leaves, each as it outlives the restore
     */
    private static @NonNull List<String> forgetRecorded(@NonNull Resolved resolved, @Nullable String wayBack,
                                                        @NonNull Map<String, String> folders,
                                                        @NonNull Map<String, String> unconfirmed, boolean keepCopies) {
        if (wayBack != null) {
            if (resolved.runtime() instanceof NativeSnapshotSupport support) {
                forgetQuietly(support, resolved.spec(), wayBack);
            } else {
                FileTrees.deleteQuietly(Path.of(wayBack));
            }
        }
        String serverName = HostModel.nameOf(resolved.serverId());
        int instanceId = resolved.row().get(InstanceModel.ID);
        InstanceVolumes.RollbackPoint.recorded(instanceId, serverName, folders).close();
        InstanceVolumes.RollbackPoint.recorded(instanceId, serverName, unconfirmed).close();
        // What an in-place restore of a backup unpacked beside the folders is never a way back: it goes (RB2), its
        // writer ended first when a restart left one running (a Borg extract); so do the Docker volumes it filled
        // beside the app's, and their copies once nothing is put back from them and nothing keeps them.
        List<String> left = new ArrayList<>(InstanceVolumes.removeUnpacked(instanceId, serverName,
            resolved.row().get(InstanceModel.RESTORE_MADE)));
        left.addAll(takeBackVolumeNotes(resolved, resolved.row().get(InstanceModel.RESTORE_MADE), keepCopies));
        // The old subvolume aside goes only by a journal read whole (endHandedBack drops it by its line); else it is
        // kept, its line read as it stands, never forgotten.
        if (keepCopies) {
            for (RecordJournal.Line line : RecordJournal.lines(resolved.row().get(InstanceModel.RESTORE_MADE))) {
                if (SWAP_ASIDE.equals(line.kind()) && line.values(1).size() == 1) {
                    left.add(LEFT_KEPT + " " + line);
                }
            }
        }
        return left;
    }

    /**
     * Ends at boot an in-place restore that handed its app back before a restart cut off its last steps (its proof,
     * the removal of its way back or the end of its record): the restored data stands, as it would have, its way back
     * is removed, and an app that ran and was not started again yet is started now; the backup taken before the
     * restore stays the way back.
     *
     * @return whether the app stands as the restore left it, running if it ran
     */
    static boolean endHandedBack(@NonNull InstanceService instances, @NonNull Resolved resolved) {
        Row row = resolved.row();
        boolean restart = Boolean.TRUE.equals(row.get(InstanceModel.RESTORE_RESTART));
        Map<String, String> folders = Map.of();
        Map<String, String> unconfirmed = Map.of();
        Journal journal = null;
        List<String> left = new ArrayList<>();
        // What a swap by subvolume left aside goes only after the way back, a snapshot of it (GuestSwap#drop says why).
        String aside = null;
        // The copies of its Docker volumes go only by a journal read whole: an unreadable one may hide a swap half
        // done, whose copies then hold the only old contents; they are kept, its outcome unknown.
        boolean keepCopies = true;
        try {
            journal = Journal.of(row);
            folders = journal.folders();
            unconfirmed = journal.unconfirmed();
            keepCopies = false;
            if (journal.swapUnconfirmed()) {
                // Its Docker volumes were swapped and nothing saw it run on them: put back from their copies.
                return settleInterruptedRestore(instances, resolved);
            }
            if (resolved.runtime() instanceof NativeSnapshotSupport support) {
                endFillers(resolved, journal);
                journal.takeBackStandIn(support);
                aside = journal.swapAside();
            }
        } catch (IOException unread) {
            if (journal != null && journal.standIn() != null) {
                // A stand-in still noted is never orphaned: the record naming it stays for the next start.
                Blast.log("SNAPSHOT: the stand-in", journal.standIn(), "of", row.get(InstanceModel.NAME),
                    "stays recorded, taken back at the next start -", unread.getMessage());
                return false;
            }
            Blast.log("SNAPSHOT: the restore journal of", row.get(InstanceModel.NAME), "could not be read or its"
                + " stand-in not taken back, its folders' rollback snapshots stay", keepCopies
                ? "and the copies of its Docker volumes and what its swap left aside are kept, whether its restore"
                    + " stands unknown -" : "-",
                unread.getMessage());
            // A journal read whole and handed back: what its swap left aside goes, as the end it was cut off from does.
            if (journal != null) {
                aside = journal.swapAside();
            }
        }
        left.addAll(forgetRecorded(resolved, row.get(InstanceModel.RESTORE_WAY_BACK), folders, unconfirmed,
            keepCopies));
        if (resolved.runtime() instanceof NativeSnapshotSupport support) {
            left.addAll(dropAside(support, aside));
        }
        endRestore(row.get(InstanceModel.ID), left);
        return !restart || !InstanceModel.STATUS_STOPPED.equals(row.get(InstanceModel.STATUS))
            || startAfterRestore(instances, resolved);
    }

    /**
     * Starts at boot an app that ran before its in-place restore, as every start is; a start that fails holds it in
     * error for that cause, in its state and its history.
     *
     * @return whether it started
     */
    private static boolean startAfterRestore(@NonNull InstanceService instances, @NonNull Resolved resolved) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        try {
            TenantWrites.inAuthorizedOperation(() -> instances.deploy(instanceId));
            return true;
        } catch (RuntimeException notStarted) {
            try {
                InstanceOperationGuard.stampError(instances.leases(), instanceId, resolved.serverId(),
                    resolved.row().get(InstanceModel.NAME), HohenheimActivityAction.WORKLOAD_START_FAILED,
                    "it ran before its restore, which a restart of Hohenheim cut off, and could not be started again"
                        + " - " + HohenheimViolations.reasonOf(notStarted));
            } catch (RuntimeException fenced) {
                notStarted.addSuppressed(fenced);
            }
            Blast.log("SNAPSHOT: could not start", resolved.row().get(InstanceModel.NAME),
                "again after its interrupted restore -", notStarted.getMessage());
            return false;
        }
    }

    /**
     * Replace {@code content} and the host volumes named in {@code hostTars} or {@code hostSnapshots}, everything
     * verified by then, the host ports claimed before anything stops.
     *
     * AIDEV-NOTE: never a point of no return (R9 N1: a restore that could not start the app left it destroyed, in
     * error, until a hand-made deploy). The data replaced keeps its way back until the restore's outcome stands: the
     * folders a rollback point of their backend's snapshots, the daemon's named volumes a cold copy in staging, a whole
     * machine a daemon-side snapshot of it and its disks, recorded on the app before anything of it changes so a
     * restart in the middle finds it ({@link #settleInterruptedRestore}). The container is made again only where
     * named volumes must go (the daemon removes none in use), through the deploy's own path; a restore of folders keeps
     * the container it has. An app that ran is started as every start is, its deploy, which proves the restored data;
     * when anything fails the data is put back and the app started again on it, so it is as it was, running if it ran,
     * and the answer is a sentence. An app that was stopped is handed back stopped: nothing proves its restored data,
     * so its way back goes with the restore, every kind alike, and the answer names the backup taken before the
     * restore as its way back (restored_in_place_unproven).
     * AIDEV-NOTE: a put back that fails (R1, 2026-12-04) leaves the data at no one moment, so nothing of it is let go:
     * the way back, the folders' rollback point and the restore's record are kept, the app is held in error in words
     * naming them, nothing starts it, and a machine's record stays marked to put back, which the next boot tries
     * again (settleInterruptedRestore). The mark is set before every put back begins, so a restart in the middle of
     * one is that same case.
     * AIDEV-NOTE: the folders' rollback snapshots are the restore's journal too (G4, 2026-12-04: a restart put the
     * machine back and left the folders from the backup), written right after they are taken and before any folder
     * is replaced, so a boot puts them back with the machine in one pass. Where each goes is written before it is
     * taken ({@link #takeRollbackPoint}), so a restart between the two leaves no copy its settle cannot name (LE8).
     *
     * @param content      what is replaced beside the folders, null for folders alone
     * @param backupBefore the backup taken of the app just before, named when its way back cannot be put back; null
     *                     for a snapshot's restore
     */
    private static void replaceInPlace(@NonNull InstanceService instances, @NonNull Resolved resolved,
                                       @Nullable ReplacedContent content, @NonNull Map<String, Path> hostTars,
                                       @NonNull Map<String, String> hostSnapshots, boolean wasRunning,
                                       @Nullable Integer backupBefore, boolean unpacked) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        String serverName = HostModel.nameOf(resolved.serverId());
        Set<String> folders = new LinkedHashSet<>(hostTars.keySet());
        folders.addAll(hostSnapshots.keySet());
        InstanceVolumes.RollbackPoint[] point = new InstanceVolumes.RollbackPoint[1];
        boolean[] replacing = new boolean[1];
        boolean stranded = false;
        InstanceSpec spec = null;
        try {
            // The host ports claimed as a deploy claims them, BEFORE the window stops anything: the container made
            // again publishes what the app published, and a claim that cannot be had is refused while it runs on.
            InstanceSpec claimed = PortPublications.ensureClaimed(resolved, instanceId);
            spec = claimed;
            // Recorded before the window stops anything: a restart from here on finds what to put back
            // (settleInterruptedRestore), or, once the app is handed back, that its restore stands (endHandedBack).
            beginRestore(instanceId, content == null ? null : content.wayBack(), backupBefore, wasRunning, unpacked);
            // Handed back stopped either way: a running app is started again below, a stopped one stays as it was. The
            // record's own status is no source for it, since the fresh backup's window may still be settling it
            // (a stopped app was once handed back "capturing", 2026-12-04), exactly as a capture hands back by the
            // live state alone.
            try {
                InstanceMaintenanceWindow.run(instances, resolved,
                    new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_RESTORING, wasRunning,
                        InstanceModel.STATUS_STOPPED, false, InstanceMaintenanceWindow.Failure.HAND_BACK),
                    () -> {
                        point[0] = takeRollbackPoint(instanceId, serverName, folders);
                        if (content != null) {
                            content.keep(claimed);
                        }
                        replacing[0] = true;
                        if (content != null) {
                            content.replace(claimed);
                        }
                        InstanceVolumes.revertAll(instanceId, serverName, hostSnapshots);
                        InstanceVolumes.replaceAll(instanceId, serverName, hostTars,
                            resolved.handler().volumeOwnerUid(instanceId, serverName));
                    });
            } catch (IOException | RuntimeException failed) {
                if (replacing[0]) {
                    try {
                        if (!putBack(resolved, claimed, point[0], content, failed)) {
                            stranded = true;
                            throw held(instances, resolved, point[0], content, backupBefore, failed);
                        }
                    } catch (WayBackGone gone) {
                        throw lost(instances, resolved, backupBefore, gone, failed);
                    }
                }
                if (wasRunning) {
                    // The window's end may be what failed (its settled stamp): settled once more, so the start below
                    // finds no protected status; a fence a rival holds refuses it, the app then the rival's.
                    try {
                        InstanceOperationGuard.stamp(instances.leases(), instanceId, resolved.serverId(),
                            InstanceModel.STATUS_STOPPED, resolved.row().get(InstanceModel.NAME));
                    } catch (RuntimeException fenced) {
                        failed.addSuppressed(fenced);
                    }
                    startAgain(instances, instanceId, failed);
                }
                if (replacing[0] || !(failed instanceof Violations)) {
                    throw HohenheimViolations.instanceRefusal("instance_restore_undone", resolved.row(), failed);
                }
                throw failed;
            }
            if (wasRunning) {
                try {
                    // Proven as every start is: its deploy, on the data it was given.
                    TenantWrites.inAuthorizedOperation(() -> instances.deploy(instanceId));
                    if (content != null) {
                        content.confirm(claimed);
                    }
                } catch (IOException | RuntimeException notStarted) {
                    try {
                        if (!putBack(resolved, claimed, point[0], content, notStarted)) {
                            stranded = true;
                            throw held(instances, resolved, point[0], content, backupBefore, notStarted);
                        }
                    } catch (WayBackGone gone) {
                        throw lost(instances, resolved, backupBefore, gone, notStarted);
                    }
                    startAgain(instances, instanceId, notStarted);
                    throw HohenheimViolations.instanceRefusal("instance_restore_undone", resolved.row(), notStarted);
                }
            }
        } catch (Violations | DomainRefusal refused) {
            throw refused;
        } catch (IOException | RuntimeException error) {
            // A failure is a sentence naming the app, never the driver's exception text alone.
            throw HohenheimViolations.instanceRefusal("instance_restore_undone", resolved.row(), error);
        } finally {
            // The way back goes BEFORE the restore's record ends (R6, 2026-12-04): a restart between the two finds
            // the app handed back and its restore standing, and removes what is left of the way back (endHandedBack),
            // where the other order would leave a way back named nowhere. A stranded restore lets go of nothing.
            if (!stranded) {
                if (point[0] != null) {
                    point[0].close();
                }
                if (content != null && spec != null) {
                    content.forget(spec);
                }
                List<String> left = new ArrayList<>(content == null ? List.of() : content.left());
                // A replace that never began (its port claim, the record's start, the stop, the rollback point or the
                // way back failed) takes back the stand-in made for it BEFORE the record naming it ends: an end that
                // erased its line would leave it named nowhere, a stranger to the next restore.
                if (content != null && !replacing[0]) {
                    left.addAll(content.withdraw());
                }
                if (unpacked) {
                    left.addAll(InstanceVolumes.removeUnpackedCopies(serverName, hostSnapshots));
                }
                endRestore(instanceId, left);
            }
        }
    }

    /**
     * The named volumes replaced with the captured ones: the daemon removes none in use, so the container goes and is
     * made again through the deploy's own path over the fresh volumes, then they take the tars.
     */
    private static void replaceNamed(@NonNull InstanceService instances, @NonNull Resolved resolved,
                                     @NonNull VolumeSnapshotSupport support, @NonNull InstanceSpec spec,
                                     @NonNull Map<String, String> volumes, @NonNull Map<String, Path> tars,
                                     @NonNull Map<Integer, Integer> credentials) throws IOException {
        resolved.runtime().destroy(spec.handle());
        support.removeVolumesForRestore(spec, volumes, tars.keySet());
        instances.createPrepared(resolved, resolved.row().get(InstanceModel.ID), spec);
        InstanceDatabaseLinks.stampDeployed(credentials);
        support.restoreVolumes(spec, volumes, tars);
    }

    /**
     * Puts the data back as it was before the restore began, the app marked to put back while it does; what it could
     * not do rides on the failure.
     *
     * @return whether everything was put back
     * @throws WayBackGone when a machine's way back is gone: nothing puts it back, its folders were put back first
     */
    private static boolean putBack(@NonNull Resolved resolved, @NonNull InstanceSpec spec,
                                   InstanceVolumes.@Nullable RollbackPoint point, @Nullable ReplacedContent content,
                                   @NonNull Throwable failure) throws WayBackGone {
        int instanceId = resolved.row().get(InstanceModel.ID);
        try {
            markPutBack(instanceId, true);
            if (point != null) {
                point.putBack();
            }
            if (content != null) {
                content.putBack(spec);
            }
            markPutBack(instanceId, false);
            return true;
        } catch (WayBackGone gone) {
            Blast.log("SNAPSHOT: a failed restore of instance", instanceId, "finds its way back gone -",
                gone.getMessage());
            throw gone;
        } catch (IOException | RuntimeException notPutBack) {
            failure.addSuppressed(notPutBack);
            Blast.log("SNAPSHOT: a failed restore could not put the data of instance", instanceId, "back -",
                notPutBack.getMessage());
            return false;
        }
    }

    /**
     * Holds the app in error after its put back failed, in words naming every way back, which stays with the
     * restore's record, marked to put back, so nothing starts it and the next boot tries again.
     *
     * AIDEV-NOTE: the restore changed the app's data and could not put it back, so its refusal is an outcome nobody
     * established (a run ends ABANDONED), never an answer about its input. Until zenit 31b3fa2b8 (2026-12-13) the
     * command layer turned these Violations into that outcome itself; since, a Violations is an answer (DeployFailure
     * says the same of a deploy).
     *
     * @return the refusal the restore answers with
     */
    private static @NonNull DomainRefusal held(@NonNull InstanceService instances, @NonNull Resolved resolved,
                                               InstanceVolumes.@Nullable RollbackPoint point,
                                               @Nullable ReplacedContent content, @Nullable Integer backupBefore,
                                               @NonNull Throwable failed) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        Map<String, String> folders = point == null ? Map.of() : point.snapshots();
        String words = wayBackWords(content == null ? null : content.wayBack(), content instanceof MachineContent,
            backupBefore, folders) + copiesWords(content instanceof FilledVolumes filled ? filled.copies : Map.of());
        // Marked once more: a put back whose own mark failed must still be retried, never taken for one that handed
        // the app back (endHandedBack would let go of the way back and start the app).
        try {
            markPutBack(instanceId, true);
        } catch (RuntimeException unmarked) {
            failed.addSuppressed(unmarked);
        }
        try {
            InstanceOperationGuard.stampError(instances.leases(), instanceId, resolved.serverId(),
                resolved.row().get(InstanceModel.NAME), HohenheimActivityAction.WORKLOAD_RESTORE_STRANDED,
                words + " - " + HohenheimViolations.reasonOf(failed));
        } catch (RuntimeException fenced) {
            failed.addSuppressed(fenced);
        }
        return RefusalReports.interrupted("restore", HohenheimViolations.instanceRefusal("instance_restore_stranded",
            resolved.row(), new IOException(words + " - " + HohenheimViolations.reasonOf(failed), failed)));
    }

    /**
     * Holds the app stopped in error after a failed restore whose put back found its machine's way back gone: what it
     * holds now is not established, so nothing starts it and nothing says it is as it was; the restore ends, what it
     * leaves named by its journal ({@link #LEFT_KEPT}, {@link #LEFT_STUCK}), as no later start can put it back.
     *
     * AIDEV-NOTE: an outcome nobody established, as {@link #held}'s: the run ends ABANDONED, never failed or done.
     *
     * @return the refusal the restore answers with
     */
    private static @NonNull DomainRefusal lost(@NonNull InstanceService instances, @NonNull Resolved resolved,
                                               @Nullable Integer backupBefore, @NonNull WayBackGone gone,
                                               @NonNull Throwable failed) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        failed.addSuppressed(gone);
        String words = lostWords(gone, backupBefore) + " - " + HohenheimViolations.reasonOf(failed);
        try {
            InstanceOperationGuard.stampError(instances.leases(), instanceId, resolved.serverId(),
                resolved.row().get(InstanceModel.NAME), HohenheimActivityAction.WORKLOAD_RESTORE_FAILED, words);
        } catch (RuntimeException fenced) {
            failed.addSuppressed(fenced);
        }
        return RefusalReports.interrupted("restore", HohenheimViolations.instanceRefusal(
            "instance_restore_way_back_gone", resolved.row(), new IOException(words, failed)));
    }

    /** @return the words naming what of a machine's way back is gone and the backup taken just before its restore */
    private static @NonNull String lostWords(@NonNull WayBackGone gone, @Nullable Integer backupBefore) {
        String before = wayBackWords(null, true, backupBefore, Map.of());
        return gone.getMessage() + " and nothing started it" + (before.isEmpty() ? "" : "; " + before);
    }

    /** Starts an app that ran again after a failed restore, as every start is; a refusal rides on the failure. */
    private static void startAgain(@NonNull InstanceService instances, int instanceId, @NonNull Throwable failure) {
        try {
            TenantWrites.inAuthorizedOperation(() -> instances.deploy(instanceId));
        } catch (RuntimeException notStarted) {
            failure.addSuppressed(notStarted);
            Blast.log("SNAPSHOT: a failed restore could not start instance", instanceId, "again -",
                notStarted.getMessage());
        }
    }

    /**
     * An in-place restore's window: past the point of no return the payload may be
     * half-written, so a failure holds the record in {@code error} and starts nothing.
     */
    private static InstanceMaintenanceWindow.@NonNull Plan restoreWindow(boolean wasRunning) {
        return new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_RESTORING, wasRunning,
            InstanceModel.STATUS_STOPPED, wasRunning, InstanceMaintenanceWindow.Failure.HOLD_ERROR);
    }


    /**
     * Record the restore on the INSTANCE record.
     *
     * AIDEV-NOTE: explicit, and in the authority rather than the CMS row action, because
     * an in-place restore is a REPLACE that destroys everything written since the
     * snapshot and writes its whole state through InstanceOperationGuard.stamp -- an
     * updateAll whose one captured field, the status, is recorded without saying why.
     * The wrapper that used to be the only "accountability" here recorded literally
     * nothing, the same silent-success shape as the OrphanActions claim.
     */
    private static void recordRestore(int instanceId, @NonNull Map<String, ?> body) {
        History.event(Models.get(InstanceModel.class), instanceId,
            Change.fact(HohenheimActivityAction.RESTORED_SNAPSHOT, body));
    }

    /**
     * The NATIVE lane's in-place restore: verify the daemon still HOLDS the snapshot
     * before any live state changes, settle the workload, roll back, redeploy.
     *
     * AIDEV-NOTE: no capacity check here on purpose -- a pool-resident rollback moves
     * no bytes onto the host (the snapshot already lives in the instance's own pool),
     * and the daemon's own operation is the authority that fails loudly if the pool
     * cannot complete it.
     * The one thing judged before it is the owner's disk budget for a root size the snapshot brings back larger than
     * the record's ({@link #rootBroughtBack}): the record follows what Incus holds afterwards.
     */
    private void restoreNative(int instanceId, @NonNull Resolved resolved,
                               @NonNull Row snapshot, @NonNull String nativeName) {
        if (!(resolved.runtime() instanceof NativeSnapshotSupport support)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("snapshots_unsupported")
                .withArg("kind", String.valueOf((Object) resolved.row().get(InstanceModel.KIND))));
        }
        // -- verification, BEFORE any live state changes -----------------------
        InstanceStatus live = resolved.liveStatus();
        requirePresent(live, resolved);
        try {
            if (!support.snapshotExists(resolved.spec(), nativeName)) {
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("snapshot_missing",
                        resolved.row(), null)
                    .withArg("snapshot", nativeName));
            }
        } catch (IOException unanswerable) {
            throw HohenheimViolations.instanceRefusal("instance_restore_failed", resolved.row(), unanswerable);
        }
        boolean wasRunning = live.running();
        Integer recorded = RootDisk.declaredGb(InstanceModel.settingsOf(resolved.row()));
        Integer brought;
        boolean preRead = true;
        try {
            brought = rootBroughtBack(support, resolved, nativeName, recorded);
        } catch (IOException unread) {
            if (RootDiskSizeSupport.interrupted(unread)) {
                Thread.currentThread().interrupt();
                throw HohenheimViolations.instanceRefusal("instance_restore_failed", resolved.row(), unread);
            }
            // A size that could not be read first never refuses the restore, as on origin 930161f5d: the record
            // follows what Incus holds after it.
            Blast.log("SNAPSHOT: the root size of snapshot", nativeName, "could not be read before its restore -",
                unread.getMessage());
            brought = null;
            preRead = false;
        }

        // -- the point of no return --------------------------------------------
        // The devices come back to the record's rows after the daemon's restore and before the window starts the
        // app again, each one taken off said as it goes: a snapshot holds the devices its machine had, never a grant.
        try {
            InstanceMaintenanceWindow.runDeciding(this.instances, resolved, restoreWindow(wasRunning), () -> {
                support.restoreSnapshot(resolved.spec(), nativeName);
                return InstanceDevices.checkRestored(resolved, support, nativeName, OperationTold::tell);
            });
        } catch (IOException error) {
            throw HohenheimViolations.instanceRefusal("instance_restore_failed", resolved.row(), error);
        }
        recordRestore(instanceId, Map.of(HohenheimActivityAction.NATIVE_SNAPSHOT_KEY, nativeName));
        if (!preRead) {
            brought = rootHeldAfter(resolved, recorded);
        }
        if (brought != null && (recorded == null || brought > recorded)) {
            followRoot(instanceId, nativeName, brought, recorded);
        } else if (brought != null) {
            raiseBack(resolved, nativeName, brought, recorded);
        }
        Blast.log("SNAPSHOT: restored native snapshot", nativeName, "onto instance", instanceId);
    }

    /**
     * The root size a native snapshot's restore brings back where it differs from the record's, read from the daemon
     * before anything changes; a larger size the owner's disk budget cannot take refuses the restore here.
     *
     * AIDEV-NOTE: only a kind whose root is a folder of its pool (a system container) is asked: its size may have
     * been lowered since the snapshot, and Incus then holds the snapshot's larger size after the restore (measured on
     * daystrom 2026-12-08, IncusArchiveLane.restoreSnapshot); a machine's root only grows and is left as before. A
     * SMALLER size (raised since the snapshot) needs no budget: the root is raised back after the restore.
     *
     * @return the size Incus will hold, null where it holds the record's or none
     * @throws Violations  the budget's refusal naming the snapshot's size
     * @throws IOException when the daemon could not be asked, which the restore goes on past
     */
    private static @Nullable Integer rootBroughtBack(@NonNull NativeSnapshotSupport support, @NonNull Resolved resolved,
                                                     @NonNull String nativeName, @Nullable Integer recorded)
            throws IOException {
        if (!resolved.handler().rootIsPoolFolder()) {
            return null;
        }
        Integer taken = support.snapshotRootDiskGb(resolved.spec(), nativeName);
        if (taken == null || taken.equals(recorded)) {
            return null;
        }
        if (recorded != null && taken < recorded) {
            return taken;
        }
        Microcopy over = RootDiskChanges.overBudget(resolved.row(), taken, HohenheimViolations.instanceRefusalText(
                "snapshot_root_over_budget", resolved.row(), null)
            .withArg("snapshot", nativeName).withArg("size", ByteUnit.GIGABYTE.bytes(taken)));
        if (over != null) {
            throw Violations.ofForm(over);
        }
        return taken;
    }

    /**
     * The root size Incus holds after a native snapshot's restore whose snapshot could not be read before it, so the
     * record follows it afterwards (charged then, or said where the budget cannot take it).
     *
     * @return that size where it differs from the record's, null where it does not or cannot be read either
     */
    private static @Nullable Integer rootHeldAfter(@NonNull Resolved resolved, @Nullable Integer recorded) {
        if (!resolved.handler().rootIsPoolFolder() || !(resolved.runtime() instanceof RootDiskSizeSupport sizes)) {
            return null;
        }
        try {
            Integer held = sizes.rootDiskGb(resolved.spec());
            return held == null || held.equals(recorded) ? null : held;
        } catch (IOException unread) {
            if (RootDiskSizeSupport.interrupted(unread)) {
                Thread.currentThread().interrupt();
            }
            Blast.log("SNAPSHOT: the root size of", String.valueOf((Object) resolved.row().get(InstanceModel.NAME)),
                "could not be read after its restore either -", unread.getMessage());
            return null;
        }
    }

    /**
     * The record set to the root size Incus holds after a native snapshot's restore, through the ledger, and said;
     * where the budget refuses it after all (another took it meanwhile), what Incus and the record hold is said.
     */
    private static void followRoot(int instanceId, @NonNull String nativeName, int brought,
                                   @Nullable Integer recorded) {
        try {
            RootDiskChanges.recordHeld(instanceId, brought);
            OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("root_disk_follows_snapshot")
                .withArg("snapshot", nativeName).withArg("size", ByteUnit.GIGABYTE.bytes(brought))
                .withArg("was", RootDiskSizeSupport.sizeOf(recorded, true)));
        } catch (Violations refused) {
            Microcopy reason = refused.all().isEmpty() ? HohenheimMicrocopy.VIOLATIONS.of("root_disk_daemon_failed")
                .withArg("said", HohenheimViolations.reasonOf(refused)) : refused.all().getFirst().message();
            OperationTold.tell(HohenheimMicrocopy.VIOLATIONS.of("root_disk_holds_other").withArg("reason", reason)
                .withArg("incus", RootDiskSizeSupport.sizeOf(brought, true))
                .withArg("record", RootDiskSizeSupport.sizeOf(recorded, true)));
            Blast.log("SNAPSHOT: the record of instance", instanceId, "keeps its root size after the restore -",
                refused.getMessage());
        }
    }

    /**
     * The root raised back to the record's size after a native snapshot's restore brought back a smaller one, through
     * the gate as a save's raise (which needs no room), so an install whose sizes were only ever raised ends as on
     * origin, where the next stopped deploy grew it back; where the raise cannot be done the restore stands and says
     * Incus holds the smaller size. Nothing is refused or stopped here.
     */
    private static void raiseBack(@NonNull Resolved resolved, @NonNull String nativeName, int brought,
                                  @NonNull Integer recorded) {
        if (!(resolved.runtime() instanceof RootDiskSizeSupport sizes)) {
            return;
        }
        Microcopy reason;
        try {
            sizes.changeRootDisk(resolved.spec(), recorded, recorded, RootDiskSizeSupport.SAVE_BOUND);
            if (recorded.equals(sizes.rootDiskGb(resolved.spec()))) {
                return;
            }
            // A root that is no quota group (another pool) is grown by its next stopped deploy, as before.
            reason = HohenheimMicrocopy.VIOLATIONS.of("root_disk_grows_at_deploy");
        } catch (Violations refused) {
            reason = refused.all().isEmpty() ? HohenheimMicrocopy.VIOLATIONS.of("root_disk_daemon_failed")
                .withArg("said", HohenheimViolations.reasonOf(refused)) : refused.all().getFirst().message();
        } catch (IOException failed) {
            if (RootDiskSizeSupport.interrupted(failed)) {
                Thread.currentThread().interrupt();
            }
            reason = HohenheimMicrocopy.VIOLATIONS.of("root_disk_daemon_failed")
                .withArg("said", HohenheimViolations.reasonOf(failed));
        }
        OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("root_disk_snapshot_smaller")
            .withArg("snapshot", nativeName).withArg("size", ByteUnit.GIGABYTE.bytes(brought))
            .withArg("record", ByteUnit.GIGABYTE.bytes(recorded)).withArg("reason", reason));
        Blast.log("SNAPSHOT: the root of", String.valueOf((Object) resolved.row().get(InstanceModel.NAME)),
            "keeps the snapshot's", brought, "GiB after the restore, its record", recorded, "GiB");
    }

    /**
     * Count-based retention: keep the newest N COMPLETE snapshots of this instance and
     * remove the rest, payload included. Runs when a capture completes -- the same place
     * and the same rule as {@code InstanceBackups.pruneForRetention}, deliberately, so
     * there is ONE retention discipline rather than a second sweeper.
     *
     * AIDEV-NOTE: a prune that cannot reach the payload must not delete the row -- true of
     * BOTH lanes now (the daemon-side snapshot AND the controller-side tars), and the
     * refusal is caught here so a single stuck payload cannot fail the CAPTURE that just
     * succeeded. The row stays and the next completed capture tries again. The sweep runs
     * the UNCHECKED delete on purpose: re-asking for the capability per row made a refusal
     * indistinguishable from a stuck payload in this very catch. FAILED rows are never
     * counted and never pruned: they hold no payload and they are the evidence.
     *
     * AIDEV-NOTE: ordered by ID, not by created_at (the backup lane orders the same way
     * now). A native snapshot's name is stamped to the SECOND, so two captures inside one
     * second carry the same created_at and a timestamp sort would pick between them
     * arbitrarily -- which snapshot survives must not be arbitrary.
     *
     * AIDEV-NOTE: a release's copies ({@link InstanceSnapshotModel#BEFORE_RELEASE}) are never counted here: an app
     * released ten times would otherwise push every snapshot its operator took out of the newest N. They go by their
     * own age rule, {@link #pruneReleaseCopies}.
     */
    public void pruneForRetention(int instanceId) {
        RETENTION.sweep(instanceId, null, InstanceSnapshotModel.BEFORE_RELEASE.eq(false),
            old -> deleteAuthorized(old.get(InstanceSnapshotModel.ID)));
    }

    /**
     * Records the copies a release took of an app's kept folders as one complete snapshot of the app, restorable as any
     * other ({@link #restore}) until {@link #pruneReleaseCopies} takes it.
     *
     * @param kept each folder's copy, as {@link InstanceVolumes#snapshotAll} took it
     * @return the snapshot's id
     */
    public static int recordBeforeRelease(int instanceId, @NonNull String serverName, int operationId,
                                          @NonNull List<InstanceVolumes.Held.Kept> kept) {
        return recordKept(instanceId, serverName, kept, operationId);
    }

    /**
     * Records the rollback copies an application's folder restore took of what its folders held just before, as one
     * complete snapshot of the app: the restore's way back, restorable and kept as any snapshot a person took.
     *
     * @param copies folder name to the host path of its rollback copy
     * @return the snapshot's id
     */
    static int recordWayBack(int instanceId, @NonNull String serverName, @NonNull Map<String, String> copies) {
        Map<String, String> mounted = InstanceVolumes.declaredPaths(instanceId);
        List<InstanceVolumes.Held.Kept> kept = new ArrayList<>();
        copies.forEach((folder, copy) -> kept.add(new InstanceVolumes.Held.Kept(folder,
            Objects.requireNonNullElse(mounted.get(folder), ""), copy, 0)));
        return recordKept(instanceId, serverName, kept, null);
    }

    /**
     * One complete snapshot row of folder copies kept on a server.
     *
     * @param releaseOperationId the release they were taken before, null for copies no release took
     */
    private static int recordKept(int instanceId, @NonNull String serverName,
                                  @NonNull List<InstanceVolumes.Held.Kept> kept, @Nullable Integer releaseOperationId) {
        Map<String, Map<String, Object>> inventory = new LinkedHashMap<>();
        for (InstanceVolumes.Held.Kept volume : kept) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("path", volume.containerPath());
            entry.put(HOST_SNAPSHOT, volume.snapshotPath());
            entry.put(HOST_SERVER, serverName);
            entry.put(HOST_ENTRY, true);
            inventory.put(volume.name(), entry);
        }
        Row snapshot = Models.get(InstanceSnapshotModel.class).createEmptyRow();
        snapshot.set(InstanceSnapshotModel.INSTANCE_ID, instanceId);
        snapshot.set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_COMPLETE);
        snapshot.set(InstanceSnapshotModel.BEFORE_RELEASE, releaseOperationId != null);
        snapshot.set(InstanceSnapshotModel.RELEASE_OPERATION_ID, releaseOperationId);
        snapshot.set(InstanceSnapshotModel.VOLUMES, inventory);
        snapshot.set(InstanceSnapshotModel.CREATED_AT, Now.instant());
        Models.get(InstanceSnapshotModel.class).save(snapshot);
        return snapshot.get(InstanceSnapshotModel.ID);
    }

    /** What one prune of a release's copies did: rows deleted with their copies, rows kept because a delete failed. */
    public record Pruned(int deleted, int refused) {
    }

    /**
     * Deletes, with their copies on the server, an app's recorded release copies made at or before {@code cutoff}; a
     * row whose copies the server did not remove stays for the next sweep, counted.
     *
     * AIDEV-NOTE: only rows marked {@link InstanceSnapshotModel#BEFORE_RELEASE}, which nothing but
     * {@link #recordBeforeRelease} writes: an operator's snapshot is never taken by this, whatever its age.
     */
    public @NonNull Pruned pruneReleaseCopies(int instanceId, @NonNull Instant cutoff) {
        return this.pruneReleaseCopies(instanceId, InstanceSnapshotModel.CREATED_AT.lte(cutoff));
    }

    /** {@link #pruneReleaseCopies(int, Instant)} of the app's recorded release copies with these ids. */
    public @NonNull Pruned pruneReleaseCopies(int instanceId, @NonNull Collection<Integer> ids) {
        return ids.isEmpty() ? new Pruned(0, 0)
            : this.pruneReleaseCopies(instanceId, InstanceSnapshotModel.ID.in(List.copyOf(ids)));
    }

    private @NonNull Pruned pruneReleaseCopies(int instanceId, @NonNull Criteria which) {
        int deleted = 0;
        int refused = 0;
        for (Row old : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(instanceId))
                .where(InstanceSnapshotModel.BEFORE_RELEASE.eq(true))
                .where(which)
                .orderBy(InstanceSnapshotModel.ID, SortOrder.ASC).all()) {
            Integer id = old.get(InstanceSnapshotModel.ID);
            try {
                deleteAuthorized(id);
                deleted++;
            } catch (RuntimeException kept) {
                refused++;
                Blast.log("SNAPSHOT: a release's copy", id, "of instance", instanceId, "stays for a later sweep:",
                    HohenheimViolations.reasonOf(kept));
            }
        }
        return new Pruned(deleted, refused);
    }

    /** @return the host path of every folder copy one snapshot row names */
    static @NonNull Set<String> keptPathsOfRow(@NonNull Row snapshot) {
        Set<String> paths = new LinkedHashSet<>();
        keptSnapshotsOf(snapshot).values().forEach(paths::addAll);
        return paths;
    }

    /** @return the host path of every folder copy any snapshot row of the instance names, whatever its status */
    static @NonNull Set<String> keptPathsOf(int instanceId) {
        Set<String> paths = new LinkedHashSet<>();
        for (Row snapshot : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(instanceId)).all()) {
            keptSnapshotsOf(snapshot).values().forEach(paths::addAll);
        }
        return paths;
    }

    /**
     * Boot recovery: settle every capture a killed controller left behind, and reclaim its payload.
     *
     * A CAPTURING row is settled FAILED, naming the interruption, and its payload reclaimed: the directory (volume
     * lane) or the daemon-side snapshot (native lane). FAILED rows are swept for payload too, because an older release
     * stamped a capture FAILED from its start, so the captures it left interrupted read FAILED with their payload
     * still there, and a native capture that failed mid-call may leave its daemon snapshot. Same fence as
     * {@code InstanceBackups.recoverInterrupted}: only rows whose last write predates THIS process's start are
     * touched -- captures are synchronous and in-process, so such a row cannot belong to a live capture. The ROW is
     * kept: it is the evidence, and after this sweep it holds no payload.
     */
    public void recoverInterrupted() {
        List<Row> unsettled = Models.get(InstanceSnapshotModel.class).find()
            .where(InstanceSnapshotModel.STATUS.in(List.of(InstanceSnapshotModel.STATUS_CAPTURING,
                InstanceSnapshotModel.STATUS_FAILED)))
            .all();
        for (Row row : unsettled) {
            Instant written = row.get(InstanceSnapshotModel.UPDATED_AT);
            if (written == null) {
                written = row.get(InstanceSnapshotModel.CREATED_AT);
            }
            if (BootSettle.writtenByThisProcess(written)) {
                continue;   // written by THIS process: a capture in flight, not a corpse
            }
            Object id = row.get(InstanceSnapshotModel.ID);
            String directory = row.get(InstanceSnapshotModel.DIRECTORY);
            if (directory != null && !directory.isBlank()
                    && Files.exists(Path.of(directory))) {
                try {
                    FileTrees.delete(Path.of(directory));
                    Blast.log("SNAPSHOT: reclaimed interrupted capture", id,
                        "payload at", directory);
                } catch (IOException undeletable) {
                    Blast.log("SNAPSHOT: could not reclaim interrupted capture", id,
                        "payload at", directory, "- retried at the next boot:",
                        HohenheimViolations.reasonOf(undeletable));
                }
            }
            // The folders' snapshots a capture kept (its inventory is written as soon as it keeps them).
            keptSnapshotsOf(row).forEach((server, paths) -> {
                try {
                    InstanceVolumes.deleteSnapshots(server, paths);
                } catch (RuntimeException undeletable) {
                    Blast.log("SNAPSHOT: could not reclaim the kept snapshots", paths, "of interrupted capture", id,
                        "- retried at the next boot:", undeletable.getMessage());
                }
            });
            String nativeName = row.get(InstanceSnapshotModel.NATIVE_NAME);
            if (nativeName != null && !nativeName.isBlank()) {
                reclaimNative(row, nativeName);
            }
            if (InstanceSnapshotModel.STATUS_CAPTURING.equals(row.get(InstanceSnapshotModel.STATUS))) {
                row.set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_FAILED);
                row.set(InstanceSnapshotModel.ERROR, "Interrupted by a controller restart mid-capture");
                Models.get(InstanceSnapshotModel.class).saveWritten(row);
                Blast.log("SNAPSHOT: settled interrupted capture row", id, "as failed");
            }
        }
        // An app's folder of the snapshot root its last snapshot left empty before deletes removed it (R10 Q8:
        // instance-29 and instance-46 stayed from an earlier release): litter, gone at boot.
        Path root = snapshotRoot();
        try (Stream<Path> folders = Files.isDirectory(root) ? Files.list(root) : Stream.empty()) {
            folders.filter(folder -> folder.getFileName().toString().startsWith("instance-")
                    && Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS))
                .forEach(InstanceSnapshots::removeWhenEmpty);
        } catch (IOException unlisted) {
            Blast.log("SNAPSHOT: could not look for empty folders in", root, "-", unlisted.getMessage());
        }
    }

    /** The native half of {@link #recoverInterrupted}: observed-absent is a no-op. */
    private void reclaimNative(@NonNull Row row, @NonNull String nativeName) {
        Object id = row.get(InstanceSnapshotModel.ID);
        int instanceId = row.get(InstanceSnapshotModel.INSTANCE_ID);
        Resolved resolved;
        try {
            resolved = this.instances.resolve(instanceId);
        } catch (Violations instanceGone) {
            return;   // a destroyed instance took its pool snapshots with it
        }
        if (!(resolved.runtime() instanceof NativeSnapshotSupport support)) {
            return;
        }
        try {
            if (support.snapshotExists(resolved.spec(), nativeName)) {
                support.deleteSnapshot(resolved.spec(), nativeName);
                Blast.log("SNAPSHOT: reclaimed interrupted native capture", id,
                    "(" + nativeName + ")");
            }
        } catch (IOException unreachable) {
            Blast.log("SNAPSHOT: could not reclaim interrupted native capture", id,
                "(" + nativeName + ") - retried at the next boot:", HohenheimViolations.reasonOf(unreachable));
        }
    }

    /** Remove a snapshot's payload (controller files or the daemon-side snapshot) and its row. */
    public void delete(int snapshotId) {
        HohenheimAccess.requireOperationCapability(
            instanceOf(snapshotId), HohenheimCapabilities.SNAPSHOTS);
        deleteAuthorized(snapshotId);
    }

    /**
     * The delete the retention sweep runs: the capability was already proven for the
     * INSTANCE by whoever entered the operation, and re-asking per snapshot only made the
     * sweep's {@code catch (Violations)} unable to tell a refusal from an unreachable
     * payload. The gate stays on every public entry point; it just is not asked twice.
     */
    void deleteAuthorized(int snapshotId) {
        Row snapshot = Models.get(InstanceSnapshotModel.class).findById(snapshotId);
        if (snapshot == null) {
            return;
        }
        int instanceId = snapshot.get(InstanceSnapshotModel.INSTANCE_ID);
        // The folders' snapshots first, refusing as the payload directory does: a row outlives what it points at.
        keptSnapshotsOf(snapshot).forEach((server, paths) -> {
            try {
                InstanceVolumes.deleteSnapshots(server, paths);
            } catch (RuntimeException undeletable) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("snapshot_delete_failed")
                    .withArg("snapshot", String.join(", ", paths))
                    .withArg("reason", HohenheimViolations.reasonOf(undeletable)));
            }
        });
        String directory = snapshot.get(InstanceSnapshotModel.DIRECTORY);
        if (directory != null && !directory.isBlank()) {
            // The VOLUME lane's payload, and it refuses exactly as the native lane does:
            // this used to swallow every IO error and delete the row anyway, which left
            // the tars on disk with nothing left to point at them.
            requireRemoved(Path.of(directory), directory);
            // Its instance's folder of the snapshot root goes with its last snapshot (R9 P7: empty folders stayed).
            removeWhenEmpty(Path.of(directory).getParent());
        }
        String nativeName = snapshot.get(InstanceSnapshotModel.NATIVE_NAME);
        if (nativeName != null && !nativeName.isBlank()) {
            deleteNativePayload(instanceId, nativeName);
        }
        Models.get(InstanceSnapshotModel.class).find()
            .where(InstanceSnapshotModel.ID.eq(snapshotId))
            .delete();
    }

    /** @throws Violations {@code snapshot_not_restorable} for a snapshot that is gone */
    private static int instanceOf(int snapshotId) {
        Row snapshot = Models.get(InstanceSnapshotModel.class).findById(snapshotId);
        if (snapshot == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("snapshot_not_restorable")
                .withArg("id", snapshotId));
        }
        return snapshot.get(InstanceSnapshotModel.INSTANCE_ID);
    }

    /**
     * Remove a controller-side payload directory or REFUSE, so the row outlives a payload
     * that is still on disk.
     *
     * @throws Violations {@code snapshot_delete_failed} naming the IO error
     */
    private static void requireRemoved(@NonNull Path root, @NonNull String label) {
        try {
            FileTrees.delete(root);
        } catch (IOException failure) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("snapshot_delete_failed")
                .withArg("snapshot", label)
                .withArg("reason", HohenheimViolations.reasonOf(failure)));
        }
    }

    /** Removes a folder that holds nothing; one holding anything, or absent, stays. */
    private static void removeWhenEmpty(@Nullable Path folder) {
        if (folder == null) {
            return;
        }
        try (var entries = Files.list(folder)) {
            if (entries.findAny().isEmpty()) {
                Files.delete(folder);
            }
        } catch (IOException kept) {
            // Absent, or another capture wrote into it meanwhile: it stays, which is litter at most.
        }
    }

    /**
     * Remove the daemon-side snapshot behind a native row. Observed-absent is success;
     * an unreachable or refusing daemon KEEPS the row -- deleting the record while the
     * pool still holds the payload would be a step that does less than it claims. A
     * destroyed instance took its pool snapshots with it, so an unresolvable record is
     * a verified no-op.
     */
    private void deleteNativePayload(int instanceId, @NonNull String nativeName) {
        Resolved resolved;
        try {
            resolved = this.instances.resolve(instanceId);
        } catch (Violations instanceGone) {
            return;
        }
        if (!(resolved.runtime() instanceof NativeSnapshotSupport support)) {
            return;
        }
        try {
            support.deleteSnapshot(resolved.spec(), nativeName);
        } catch (IOException error) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("snapshot_delete_failed")
                .withArg("snapshot", nativeName)
                .withArg("reason", HohenheimViolations.reasonOf(error)));
        }
    }

    // -- shared with InstanceBackups ------------------------------------------

    /** The snapshot half of the driver seam, or a loud named refusal. */
    static @NonNull VolumeSnapshotSupport requireSupport(@NonNull Resolved resolved) {
        if (resolved.runtime() instanceof VolumeSnapshotSupport support) {
            return support;
        }
        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("snapshots_unsupported")
            .withArg("kind", String.valueOf((Object) resolved.row().get(InstanceModel.KIND))));
    }

    /**
     * Logical volume name to container path of the daemon's volumes, from the instance settings, and those the
     * workload's image keeps beside them ({@link VolumeSnapshotSupport#imageVolumes}): THE list every lane that
     * captures, moves, restores or removes an app's data reads. A kind that mounts declared host volumes has none of
     * its own once its named volumes moved; those left over from before must be moved first.
     *
     * @throws Violations {@code container_volumes_not_moved} naming the move, for such a kind's app that still has them;
     *                    {@code instance_unreachable} when the daemon cannot say what the image declares
     */
    static @NonNull Map<String, String> logicalVolumes(@NonNull Resolved resolved) {
        return logicalVolumes(resolved, resolved.runtime());
    }

    /** {@link #logicalVolumes(Resolved)} with the image's volumes read from {@code runtime} (a move's other end). */
    static @NonNull Map<String, String> logicalVolumes(@NonNull Resolved resolved, @NonNull InstanceRuntime runtime) {
        Map<String, String> volumes = new LinkedHashMap<>();
        if (resolved.handler().supportsVolumes()) {
            ContainerVolumeMoves.requireMoved(resolved.handler(), resolved.row().get(InstanceModel.ID),
                InstanceModel.settingsOf(resolved.row()));
        } else {
            volumes.putAll(logicalVolumes(resolved.row()));
        }
        putImageVolumes(resolved, runtime, volumes);
        return volumes;
    }

    /** Adds the volumes the workload's image keeps, as the runtime reads them off its image. */
    private static void putImageVolumes(@NonNull Resolved resolved, @NonNull InstanceRuntime runtime,
                                        @NonNull Map<String, String> volumes) {
        if (!(runtime instanceof VolumeSnapshotSupport support)) {
            return;
        }
        try {
            support.imageVolumes(resolved.spec()).forEach(volumes::putIfAbsent);
        } catch (IOException unread) {
            throw HohenheimViolations.instanceRefusal("instance_unreachable", resolved.row(), unread);
        }
    }

    /**
     * The named volumes of a record that may already be soft-deleted: a folder-mounting kind's that no move carried
     * yet, any other kind's declared ones.
     */
    static @NonNull Map<String, String> logicalVolumes(@NonNull Row row) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(row);
        return handler != null && handler.supportsVolumes() ? ContainerVolumeMoves.logicalOf(row)
            : NamedVolumeSettings.of(InstanceModel.settingsOf(row));
    }

    /**
     * Where the daemon tars of a backup land in a new record: its named volumes, or for a kind that mounts declared
     * host volumes those, which a backup made while they were named volumes carries as daemon tars
     * ({@link ContainerVolumeMoves#declareRestored}); and the volumes its image keeps.
     */
    static @NonNull Map<String, String> daemonRestoreTargets(@NonNull Resolved resolved) {
        Map<String, String> targets = new LinkedHashMap<>(resolved.handler().supportsVolumes()
            ? InstanceVolumes.declaredPaths(resolved.row().get(InstanceModel.ID)) : logicalVolumes(resolved.row()));
        putImageVolumes(resolved, resolved.runtime(), targets);
        return targets;
    }

    /** Refuse an ABSENT or UNREACHABLE workload with a named violation. */
    static void requirePresent(@NonNull InstanceStatus live, @NonNull Resolved resolved) {
        if (live.state() == ContainerState.ABSENT) {
            throw HohenheimViolations.instanceRefusal("instance_workload_absent", resolved.row(), null);
        }
        if (live.state() == ContainerState.UNREACHABLE) {
            throw HohenheimViolations.instanceRefusal("instance_unreachable", resolved.row(), null);
        }
    }

    static long maxArchiveBytes() {
        return HohenheimSettings.positiveMbAsBytes(HohenheimSettings.Backup.MAX_ARCHIVE_MB);
    }


    private static Path snapshotRoot() {
        return Path.of(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Backup.SNAPSHOT_PATH));
    }

    @SuppressWarnings("unchecked")
    static @NonNull Map<String, Map<String, Object>> inventoryOf(@NonNull Row snapshot) {
        Object raw = snapshot.get(InstanceSnapshotModel.VOLUMES);
        if (raw instanceof Map<?, ?> map) {
            Map<String, Map<String, Object>> typed = new LinkedHashMap<>();
            map.forEach((key, value) -> {
                if (value instanceof Map<?, ?> entry) {
                    typed.put(String.valueOf(key), (Map<String, Object>) entry);
                }
            });
            return typed;
        }
        return Map.of();
    }

    /**
     * The kept snapshots of one folder of an app on a server: what a move of that folder strands, since they stay
     * on the area it leaves (and a snapshot lying inside the folder itself, a ZFS dataset's, goes with it).
     *
     * @return the host path of each one, in the order the app's snapshots were taken; failed captures left out
     */
    static @NonNull List<String> keptOfFolder(int instanceId, @NonNull String volume, @NonNull String serverName) {
        List<String> kept = new ArrayList<>();
        for (Row snapshot : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(instanceId))
                .where(InstanceSnapshotModel.STATUS.ne(InstanceSnapshotModel.STATUS_FAILED))
                .orderBy(InstanceSnapshotModel.ID, SortOrder.ASC).all()) {
            Map<String, Object> entry = inventoryOf(snapshot).get(volume);
            if (entry != null && Boolean.TRUE.equals(entry.get(HOST_ENTRY))
                    && serverName.equals(entry.get(HOST_SERVER)) && entry.get(HOST_SNAPSHOT) instanceof String path) {
                kept.add(path);
            }
        }
        return kept;
    }


}
