package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.Retention;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.VolumeSnapshotSupport;
import be.elevenways.hohenheim.instance.NamedVolumeSettings;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
    private static final String HOST_ENTRY = "host";

    /** The inventory key of a host volume kept as the volume backend's snapshot: its host path. */
    private static final String HOST_SNAPSHOT = "snapshot";

    /** The inventory key naming the server whose volume storage holds a kept host volume snapshot. */
    private static final String HOST_SERVER = "server";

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
        if (resolved.runtime() instanceof NativeSnapshotSupport nativeSupport) {
            return createNative(instanceId, resolved, nativeSupport, note);
        }
        VolumeSnapshotSupport support = requireSupport(resolved);
        Map<String, String> volumes = logicalVolumes(resolved);
        boolean holds = InstanceVolumes.declaresAny(instanceId);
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
     * gone afterwards.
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
            live.running());
        recordRestore(instanceId, Map.of(HohenheimActivityAction.SNAPSHOT_KEY, snapshotId));
        Blast.log("SNAPSHOT: restored snapshot", snapshotId, "onto instance", instanceId);
    }

    /**
     * Replace the instance's volumes named in {@code tars} and its host volumes named in {@code hostTars} or
     * {@code hostSnapshots} with their contents: the in-place restore of a snapshot and of a backup. Everything is
     * verified by then, the host ports claimed before anything stops.
     *
     * AIDEV-NOTE: never a point of no return (R9 N1: a restore that could not start the app left it destroyed, in
     * error, until a hand-made deploy). The data replaced keeps its way back until the app is proven: the folders a
     * rollback point of their backend's snapshots, the daemon's named volumes a cold copy in staging. The container is
     * made again only where named volumes must go (the daemon removes none in use), through the deploy's own path; a
     * restore of folders keeps the container it has. Then the app is started as every start is, its deploy, when it
     * ran; when anything fails the data is put back and the app started again on it, so it is as it was, running if it
     * ran, and the answer is a sentence.
     *
     * @param hostSnapshots volume name to the host path of the backend snapshot it is put back from
     * @param credentials   the attachments' credential generations, read before {@code resolved} derived its environment
     * @throws Violations {@code instance_restore_failed} naming why, the app as it was
     */
    static void replaceVolumes(@NonNull InstanceService instances, @NonNull Resolved resolved,
                               @NonNull VolumeSnapshotSupport support, @NonNull Map<String, String> volumes,
                               @NonNull Map<String, Path> tars, @NonNull Map<String, Path> hostTars,
                               @NonNull Map<String, String> hostSnapshots,
                               @NonNull Map<Integer, Integer> credentials, boolean wasRunning) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        String serverName = HostModel.nameOf(resolved.serverId());
        String before = String.valueOf((Object) resolved.row().get(InstanceModel.STATUS));
        Set<String> folders = new LinkedHashSet<>(hostTars.keySet());
        folders.addAll(hostSnapshots.keySet());
        Map<String, String> named = new LinkedHashMap<>();
        tars.keySet().forEach(name -> named.put(name, volumes.get(name)));
        Path staging = InstanceBackups.stagingRoot().resolve("restore-way-back-" + instanceId + "-" + UtcStamp.now());
        InstanceVolumes.RollbackPoint[] point = new InstanceVolumes.RollbackPoint[1];
        Map<String, Path> kept = new LinkedHashMap<>();
        boolean[] replacing = new boolean[1];
        try {
            // The host ports claimed as a deploy claims them, BEFORE the window stops anything: the container made
            // again publishes what the app published, and a claim that cannot be had is refused while it runs on.
            InstanceSpec spec = PortPublications.ensureClaimed(resolved, instanceId);
            try {
                InstanceMaintenanceWindow.run(instances, resolved,
                    new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_RESTORING, wasRunning,
                        wasRunning ? InstanceModel.STATUS_STOPPED : before, false,
                        InstanceMaintenanceWindow.Failure.HAND_BACK),
                    () -> {
                        point[0] = InstanceVolumes.RollbackPoint.take(instanceId, serverName, folders);
                        if (!named.isEmpty()) {
                            // The named volumes as they are, read cold from the stopped container: their way back.
                            Path into = Files.createDirectories(staging);
                            for (VolumeSnapshotSupport.CapturedVolume volume : support.captureVolumes(spec, named,
                                    into, RestoreCapacity.roomIn(into))) {
                                kept.put(volume.name(), volume.file());
                            }
                        }
                        replacing[0] = true;
                        if (!named.isEmpty()) {
                            replaceNamed(instances, resolved, support, spec, volumes, tars, credentials);
                        }
                        InstanceVolumes.revertAll(instanceId, serverName, hostSnapshots);
                        InstanceVolumes.replaceAll(instanceId, serverName, hostTars,
                            resolved.handler().volumeOwnerUid(instanceId, serverName));
                    });
            } catch (IOException | RuntimeException failed) {
                if (replacing[0]) {
                    putBack(instances, resolved, support, spec, volumes, point[0], kept, credentials, failed);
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
                } catch (RuntimeException notStarted) {
                    putBack(instances, resolved, support, spec, volumes, point[0], kept, credentials, notStarted);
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
            if (point[0] != null) {
                point[0].close();
            }
            FileTrees.deleteQuietly(staging);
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

    /** Puts the data back as it was before the restore began; what it could not do rides on the failure. */
    private static void putBack(@NonNull InstanceService instances, @NonNull Resolved resolved,
                                @NonNull VolumeSnapshotSupport support, @NonNull InstanceSpec spec,
                                @NonNull Map<String, String> volumes, InstanceVolumes.@Nullable RollbackPoint point,
                                @NonNull Map<String, Path> kept, @NonNull Map<Integer, Integer> credentials,
                                @NonNull Throwable failure) {
        try {
            if (point != null) {
                point.putBack();
            }
            if (!kept.isEmpty()) {
                replaceNamed(instances, resolved, support, spec, volumes, kept, credentials);
            }
        } catch (IOException | RuntimeException notPutBack) {
            failure.addSuppressed(notPutBack);
            Blast.log("SNAPSHOT: a failed restore could not put the data of instance", resolved.row().get(
                InstanceModel.ID), "back -", notPutBack.getMessage());
        }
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

        // -- the point of no return --------------------------------------------
        try {
            InstanceMaintenanceWindow.run(this.instances, resolved, restoreWindow(wasRunning),
                () -> support.restoreSnapshot(resolved.spec(), nativeName));
        } catch (IOException error) {
            throw HohenheimViolations.instanceRefusal("instance_restore_failed", resolved.row(), error);
        }
        recordRestore(instanceId, Map.of(HohenheimActivityAction.NATIVE_SNAPSHOT_KEY, nativeName));
        Blast.log("SNAPSHOT: restored native snapshot", nativeName, "onto instance", instanceId);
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
     */
    public void pruneForRetention(int instanceId) {
        RETENTION.sweep(instanceId, old -> deleteAuthorized(old.get(InstanceSnapshotModel.ID)));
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
    private void deleteAuthorized(int snapshotId) {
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
     * Logical volume name to container path of the daemon's named volumes, from the instance settings: none for a kind
     * that mounts declared host volumes, whose named volumes left over from before must be moved first.
     *
     * @throws Violations {@code container_volumes_not_moved} naming the move, for such a kind's app that still has them
     */
    static @NonNull Map<String, String> logicalVolumes(@NonNull Resolved resolved) {
        if (resolved.handler().supportsVolumes()) {
            ContainerVolumeMoves.requireMoved(resolved.handler(), resolved.row().get(InstanceModel.ID),
                InstanceModel.settingsOf(resolved.row()));
            return Map.of();
        }
        return logicalVolumes(resolved.row());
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
     * ({@link ContainerVolumeMoves#declareRestored}).
     */
    static @NonNull Map<String, String> daemonRestoreTargets(@NonNull Resolved resolved) {
        return resolved.handler().supportsVolumes()
            ? InstanceVolumes.declaredPaths(resolved.row().get(InstanceModel.ID)) : logicalVolumes(resolved.row());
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
    private static @NonNull Map<String, Map<String, Object>> inventoryOf(@NonNull Row snapshot) {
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
