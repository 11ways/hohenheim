package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.RefusalReports;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * An application's kept folders put back in place from copies of them: a release's copy, a person's own snapshot of
 * it, or a backup's archive unpacked beside them as such copies (InstanceBackups); the program, its databases and its
 * shared folders stay as they are.
 *
 * AIDEV-NOTE: THE ORDER IS THE SAFETY. Under the app's operation claim: every copy established there and whole on the
 * app's server (a missing or unreadable one refuses before anything stops); its running releases stopped and
 * established let go; the restore recorded on the app (InstanceSnapshots.beginRestore) and its put back marked owed;
 * what the folders hold now kept as a snapshot of its own (the rollback point, each copy's place journaled before it is
 * taken and the copy once whole, all before any folder changes (InstanceSnapshots.takeRollbackPoint), then recorded
 * as a snapshot row, the answer's way back); each folder put back from the copy; the mark lifted only
 * once every folder is back and read back present and that release's command before each deploy ran on them
 * (ApplicationReleases.prepareRestored); the same serving release started again (never a new release).
 * Nothing the folders held is deleted before what replaces it stands: btrfs's revert deletes a folder only after the
 * rollback point holds it.
 *
 * AIDEV-NOTE: a controller killed between two steps is settled at boot by {@link #settleInterrupted}, reached through
 * InstanceService.settleInterrupted as every recorded in-place restore is: a put back still owed puts every folder
 * back from the rollback point as one whole (and lets go of the way back, now the same content); one handed back
 * keeps what was restored and its way back. Either starts the serving release if it ran. A put back that fails holds
 * the app in error naming each folder's rollback copy, and the next boot tries again.
 *
 * AIDEV-NOTE: a copy on btrfs is a read-only subvolume, made in one instant, so one that is there is whole. ZFS is
 * refused by name before anything stops (InstanceVolumes.requireRestorableInPlace: its revert destroys the later
 * snapshots); XFS takes no copy before a release or for a snapshot, so no such copy exists there.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ApplicationFolderRestore {

    private ApplicationFolderRestore() {
    }

    /**
     * Puts the app's kept folders back as the snapshot holds them; the caller holds the app's operation claim.
     *
     * @throws Violations naming why nothing changed, or that a failure halfway was undone
     * @throws DomainRefusal the app held in error because a failure halfway could not be undone
     */
    static void restore(@NonNull InstanceService instances, @NonNull InstanceSnapshots snapshots, @NonNull Row app,
                        @NonNull Row snapshot) {
        InstanceOperationGuard.requireOperable(app);
        int appId = app.get(InstanceModel.ID);
        String serverName = HostModel.nameOf(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
        Map<String, String> copies = requireCopies(app, snapshot, serverName);
        PutBack done = putBack(instances, snapshots, app, copies);
        History.event(Models.get(InstanceModel.class), appId, Change.fact(HohenheimActivityAction.RESTORED_SNAPSHOT,
            Map.of(HohenheimActivityAction.SNAPSHOT_KEY, snapshot.get(InstanceSnapshotModel.ID))));
        tellRestored(app, snapshot.get(InstanceSnapshotModel.CREATED_AT), copies.keySet(), done);
        Blast.log("SNAPSHOT: put back the folders", copies.keySet(), "of application", appId, "from snapshot",
            snapshot.get(InstanceSnapshotModel.ID), "- the way back is snapshot", done.wayBack());
    }

    /**
     * What a put back left: the snapshot that is its way back, each folder as read back, whether the app ran and its
     * status once started again (null when it did not run).
     */
    record PutBack(int wayBack, @NonNull List<InstanceVolumes.FolderRead> read, boolean wasRunning,
                   @Nullable InstanceStatus started) {
    }

    /**
     * Puts the app's kept folders back from copies of them in the snapshot tree of their server, in the order the
     * class doc names; the caller holds the app's operation claim and keeps or deletes the copies after.
     *
     * @param copies folder name to the host path of the copy it goes back to
     * @throws Violations naming why nothing changed, or that a failure halfway was undone
     * @throws DomainRefusal the app held in error because a failure halfway could not be undone
     */
    static @NonNull PutBack putBack(@NonNull InstanceService instances, @NonNull InstanceSnapshots snapshots,
                                    @NonNull Row app, @NonNull Map<String, String> copies) {
        return putBack(instances, snapshots, app, copies, false, null);
    }

    /**
     * {@link #putBack(InstanceService, InstanceSnapshots, Row, Map)} inside a restore the caller recorded, the copies
     * an unpack of a backup's archive it journaled there (InstanceVolumes.unpackBeside), and with what goes back in
     * the same stop after the folders.
     *
     * AIDEV-NOTE: begun, the copies are no way back but the caller's unpack: they are removed before the restore's
     * record ends, on every way out, so its journal names them until they are gone (RB2). {@code whileStopped} runs
     * once the folders stand put back and read back, before the app starts: its failure puts the folders back as they
     * were and its own refusal is answered. What it changed itself before failing is its own to say (an owned folder
     * replaced part way names the backup taken just before as its way back, SandboxFolders.restore): only the folders
     * this puts back are undone, and a start that fails after both undoes the folders alone.
     *
     * @param begun        whether the caller recorded the restore (InstanceSnapshots.beginRestore) and unpacked the
     *                     copies in it
     * @param whileStopped what goes back too while the app stands stopped, null for nothing
     */
    static @NonNull PutBack putBack(@NonNull InstanceService instances, @NonNull InstanceSnapshots snapshots,
                                    @NonNull Row app, @NonNull Map<String, String> copies, boolean begun,
                                    @Nullable Runnable whileStopped) {
        int appId = app.get(InstanceModel.ID);
        String serverName = HostModel.nameOf(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
        Map<String, String> unpacked = begun ? copies : null;
        try {
            InstanceOperationGuard.requireOperable(app);
            InstanceVolumes.requireRestorableInPlace(app, serverName);
            InstanceVolumes.requireCopiesThere(appId, serverName, copies, app);
        } catch (RuntimeException refused) {
            if (begun) {
                endRestore(appId, serverName, unpacked);
            }
            throw refused;
        }

        Row serving = ApplicationReleases.ownedServing(appId);
        boolean wasRunning = serving != null
            && instances.liveStatus(serving.get(InstanceModel.ID)).running();
        if (!begun) {
            // Recorded before anything stops: a restart from here on finds it (settleInterrupted).
            InstanceSnapshots.beginRestore(appId, null, null, wasRunning);
        }
        try {
            letGo(app);
        } catch (RuntimeException notLetGo) {
            endRestore(appId, serverName, unpacked);
            startAgain(appId, wasRunning, notLetGo);
            throw notLetGo instanceof Violations || notLetGo instanceof DomainRefusal ? notLetGo
                : HohenheimViolations.instanceRefusal("app_restore_not_stopped", app, notLetGo);
        }

        InstanceVolumes.RollbackPoint point = null;
        int wayBack;
        List<InstanceVolumes.FolderRead> read;
        boolean alongside = false;
        try {
            // From here a restart owes the folders their put back, until every one is back and read back.
            InstanceSnapshots.markPutBack(appId, true);
            point = InstanceSnapshots.takeRollbackPoint(appId, serverName, copies.keySet());
            wayBack = InstanceSnapshots.recordWayBack(appId, serverName, point.snapshots());
            InstanceVolumes.revertAll(appId, serverName, copies);
            read = InstanceVolumes.readBack(appId, serverName, copies);
            requirePresent(read);
            if (whileStopped != null) {
                alongside = true;
                whileStopped.run();
                alongside = false;
            }
            // While a restart still owes the folders their put back: a command cut off part way is undone with them.
            TenantWrites.inAuthorizedOperation(() -> ApplicationReleases.prepareRestored(appId));
            InstanceSnapshots.markPutBack(appId, false);
        } catch (RuntimeException failed) {
            undo(snapshots, app, serverName, point, wasRunning, failed, unpacked);
            // What went back alongside refused in its own words, which name what it did and the way back; the folders
            // stand as they were again.
            if (alongside && (failed instanceof Violations || failed instanceof DomainRefusal)) {
                throw failed;
            }
            throw HohenheimViolations.instanceRefusal("instance_restore_undone", app, failed);
        }

        InstanceStatus started = null;
        if (wasRunning) {
            try {
                started = startServing(appId);
            } catch (RuntimeException notStarted) {
                // The folders stand as restored and the app does not start on them: they go back as they were, once
                // the release that may still run on them (a start whose probe failed) is established let go again.
                try {
                    InstanceSnapshots.markPutBack(appId, true);
                    letGo(app);
                } catch (RuntimeException notLetGo) {
                    notStarted.addSuppressed(notLetGo);
                    throw strand(app, point.snapshots(), notStarted);
                }
                undo(snapshots, app, serverName, point, true, notStarted, unpacked);
                throw HohenheimViolations.instanceRefusal("instance_restore_undone", app, notStarted);
            }
        }
        // The rollback point is the way back's payload now: kept, never closed.
        endRestore(appId, serverName, unpacked);
        return new PutBack(wayBack, read, wasRunning, started);
    }

    /**
     * @return folder name to the host path of its copy, every entry of the snapshot a kept copy on the app's server
     *         of a folder the app still declares at the same mount path
     * @throws Violations {@code snapshot_app_payload_unsupported}, {@code snapshot_mismatch} or {@code snapshot_missing}
     */
    private static @NonNull Map<String, String> requireCopies(@NonNull Row app, @NonNull Row snapshot,
                                                              @NonNull String serverName) {
        Map<String, Map<String, Object>> inventory = InstanceSnapshots.inventoryOf(snapshot);
        String nativeName = snapshot.get(InstanceSnapshotModel.NATIVE_NAME);
        if (inventory.isEmpty() || (nativeName != null && !nativeName.isBlank())) {
            throw Violations.ofForm(HohenheimViolations.instanceRefusalText("snapshot_app_payload_unsupported", app,
                null).withArg("id", snapshot.get(InstanceSnapshotModel.ID)));
        }
        Map<String, String> declared = InstanceVolumes.declaredPaths(app.get(InstanceModel.ID));
        Map<String, String> copies = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : inventory.entrySet()) {
            Map<String, Object> held = entry.getValue();
            if (!Boolean.TRUE.equals(held.get(InstanceSnapshots.HOST_ENTRY))
                    || !(held.get(InstanceSnapshots.HOST_SNAPSHOT) instanceof String copy)) {
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("snapshot_app_payload_unsupported",
                    app, null).withArg("id", snapshot.get(InstanceSnapshotModel.ID)));
            }
            String mounted = declared.get(entry.getKey());
            if (mounted == null || !mounted.equals(held.get("path"))) {
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("snapshot_mismatch", app, null)
                    .withArg("volume", entry.getKey()));
            }
            if (!serverName.equals(held.get(InstanceSnapshots.HOST_SERVER))) {
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("snapshot_missing", app, null)
                    .withArg("snapshot", copy));
            }
            copies.put(entry.getKey(), copy);
        }
        return copies;
    }

    /**
     * Stops every release of the app that runs (the serving one, and one still draining) and establishes each let go
     * of its folders: its container read back stopped or gone.
     *
     * @throws Violations {@code app_restore_not_let_go} naming the state a release was read in
     */
    private static void letGo(@NonNull Row app) {
        int appId = app.get(InstanceModel.ID);
        TenantWrites.inAuthorizedOperation(() -> ApplicationReleases.stopFor(appId));
        InstanceService instances = new InstanceService();
        for (Row release : ApplicationReleases.ownedInstances(appId)) {
            ContainerState state = instances.liveStatus(release.get(InstanceModel.ID)).state();
            if (state != ContainerState.STOPPED && state != ContainerState.ABSENT) {
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("app_restore_not_let_go", app, null)
                    .withArg("state", state.name().toLowerCase(Locale.ROOT)));
            }
        }
    }

    /** @throws IllegalStateException naming the first folder not read back there after its put back */
    private static void requirePresent(@NonNull List<InstanceVolumes.FolderRead> read) {
        for (InstanceVolumes.FolderRead folder : read) {
            // Not told (a place this controller may not look into) is no absence: the revert itself answered.
            if (Boolean.FALSE.equals(folder.present())) {
                throw new IllegalStateException("folder " + folder.name() + " is not there after its put back");
            }
        }
    }

    /**
     * Puts every folder back as the rollback point holds it, lets go of the way back (the same content now), lifts the
     * mark and starts the serving release again if it ran; a put back that fails holds the app in error.
     *
     * @param unpacked the copies a caller's unpack made in the restore, removed before it ends; null for none
     * @throws DomainRefusal the app held, when its folders could not be put back
     */
    private static void undo(@NonNull InstanceSnapshots snapshots, @NonNull Row app, @NonNull String serverName,
                             InstanceVolumes.@Nullable RollbackPoint point, boolean wasRunning,
                             @NonNull RuntimeException failed, @Nullable Map<String, String> unpacked) {
        int appId = app.get(InstanceModel.ID);
        try {
            if (point != null) {
                point.putBack();
            }
        } catch (RuntimeException notPutBack) {
            failed.addSuppressed(notPutBack);
            throw strand(app, point.snapshots(), failed);
        }
        try {
            // Lifted BEFORE the way back goes: a death after it finds the folders standing, never a put back owed
            // from copies already deleted.
            InstanceSnapshots.markPutBack(appId, false);
            forgetWayBack(snapshots, appId, serverName, point == null ? Map.of() : point.snapshots());
            endRestore(appId, serverName, unpacked);
        } catch (RuntimeException unrecorded) {
            // The folders stand as they were; a record left behind is ended by the next boot (nothing to put back).
            failed.addSuppressed(unrecorded);
        }
        startAgain(appId, wasRunning, failed);
    }

    /**
     * Ends the restore's record, the copies an unpack made in it removed first: its journal names them until they are
     * gone. One that could not be removed is logged by its path.
     */
    private static void endRestore(int appId, @NonNull String serverName, @Nullable Map<String, String> unpacked) {
        List<String> left = unpacked == null ? List.of()
            : InstanceVolumes.removeUnpackedCopies(serverName, unpacked);
        InstanceSnapshots.endRestore(appId, left);
    }

    /** Holds the app in error, every folder's rollback copy named and kept, its put back owed to the next boot. */
    private static @NonNull DomainRefusal strand(@NonNull Row app, @NonNull Map<String, String> folders,
                                                 @NonNull RuntimeException failed) {
        int appId = app.get(InstanceModel.ID);
        String words = InstanceSnapshots.wayBackWords(null, false, null, folders);
        try {
            InstanceSnapshots.markPutBack(appId, true);
            InstanceOperationGuard.stampError(new InstanceService().leases(), appId,
                HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)), app.get(InstanceModel.NAME),
                HohenheimActivityAction.WORKLOAD_RESTORE_STRANDED, words + " - " + HohenheimViolations.reasonOf(failed));
        } catch (RuntimeException unheld) {
            failed.addSuppressed(unheld);
        }
        return RefusalReports.interrupted("restore", HohenheimViolations.instanceRefusal("instance_restore_stranded",
            app, new IOException(words + " - " + HohenheimViolations.reasonOf(failed), failed)));
    }

    /**
     * Deletes the way-back snapshot rows naming only these rollback copies, each with its copies, then the copies no
     * row named: what an undone restore leaves of its way back.
     */
    private static void forgetWayBack(@NonNull InstanceSnapshots snapshots, int appId, @NonNull String serverName,
                                      @NonNull Map<String, String> folders) {
        Set<String> copies = new LinkedHashSet<>(folders.values());
        if (copies.isEmpty()) {
            return;
        }
        for (Row row : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(appId)).all()) {
            Set<String> named = InstanceSnapshots.keptPathsOfRow(row);
            if (!named.isEmpty() && copies.containsAll(named)) {
                try {
                    snapshots.deleteAuthorized(row.get(InstanceSnapshotModel.ID));
                } catch (RuntimeException kept) {
                    Blast.log("SNAPSHOT: the way back", row.get(InstanceSnapshotModel.ID), "of an undone restore of",
                        appId, "stays -", HohenheimViolations.reasonOf(kept));
                }
            }
        }
        Set<String> left = new LinkedHashSet<>(copies);
        left.retainAll(InstanceSnapshots.keptPathsOf(appId));
        Map<String, String> unnamed = new LinkedHashMap<>();
        folders.forEach((folder, copy) -> {
            if (!left.contains(copy)) {
                unnamed.put(folder, copy);
            }
        });
        InstanceVolumes.RollbackPoint.recorded(appId, serverName, unnamed).close();
    }

    /** Starts the serving release again when it ran; a refusal rides on the failure, never over it. */
    private static void startAgain(int appId, boolean wasRunning, @NonNull RuntimeException failure) {
        if (!wasRunning) {
            return;
        }
        try {
            startServing(appId);
        } catch (RuntimeException notStarted) {
            failure.addSuppressed(notStarted);
            Blast.log("SNAPSHOT: application", appId, "could not be started again after its folders' restore -",
                notStarted.getMessage());
        }
    }

    /** @return the serving release's status, started as it stands under the app's own authority */
    private static @Nullable InstanceStatus startServing(int appId) {
        InstanceStatus[] started = new InstanceStatus[1];
        TenantWrites.inAuthorizedOperation(() -> started[0] = ApplicationReleases.startServing(appId));
        return started[0];
    }

    /**
     * Settles at boot an application's folder restore a restart cut off: a put back still owed puts every folder back
     * from the rollback point and lets go of the way back; one handed back keeps what was restored and its way back.
     * Either ends the record and starts the serving release if it ran; a put back that fails holds the app in error
     * and leaves the record for the next boot.
     *
     * @return whether the app stands as one moment left it, running if it ran
     */
    static boolean settleInterrupted(@NonNull Row app) {
        int appId = app.get(InstanceModel.ID);
        String serverName = HostModel.nameOf(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
        boolean owed = Boolean.TRUE.equals(app.get(InstanceModel.RESTORE_PUT_BACK));
        boolean restart = Boolean.TRUE.equals(app.get(InstanceModel.RESTORE_RESTART));
        Map<String, String> folders = Map.of();
        Map<String, String> unconfirmed = Map.of();
        try {
            InstanceSnapshots.Journal journal = InstanceSnapshots.Journal.of(app);
            folders = journal.folders();
            unconfirmed = journal.unconfirmed();
            if (owed) {
                ApplicationReleases.endPreparing(appId);
                InstanceVolumes.RollbackPoint.recorded(appId, serverName, folders).putBack();
            }
            // The folders it owns that a put back replaced go back from their way back when one is owed, before the
            // record may end; handed back, those copies go.
            List<String> notBack = SharedFolders.settleSwaps(appId, app.get(InstanceModel.RESTORE_MADE), owed);
            if (owed && !notBack.isEmpty()) {
                throw new IllegalStateException("the folders it owns were not put back from " + notBack);
            }
        } catch (IOException | RuntimeException unsettled) {
            if (owed) {
                strand(app, folders, unsettled instanceof RuntimeException runtime ? runtime
                    : new IllegalStateException(unsettled.getMessage(), unsettled));
                Blast.log("SNAPSHOT: could not put back the interrupted folder restore of application", appId,
                    "- its rollback copies", folders, "kept, tried again at the next start -", unsettled.getMessage());
                return false;
            }
            // Handed back: what was restored stands; copies a journal no longer names stay where they lie.
            Blast.log("SNAPSHOT: the restore journal of application", appId, "could not be read; what was restored"
                + " stands -", unsettled.getMessage());
        }
        if (owed) {
            // Lifted BEFORE the way back goes, as an undone restore does it.
            InstanceSnapshots.markPutBack(appId, false);
            forgetWayBack(new InstanceSnapshots(), appId, serverName, folders);
            History.event(Models.get(InstanceModel.class), appId,
                Change.fact(HohenheimActivityAction.RESTORE_UNDONE, Map.of()));
        } else {
            // The way back is the rollback copies a snapshot row names; one no row names yet (cut off before it was
            // recorded) holds the folders as they are now, so it goes.
            Map<String, String> unnamed = new LinkedHashMap<>();
            Set<String> named = InstanceSnapshots.keptPathsOf(appId);
            folders.forEach((folder, copy) -> {
                if (!named.contains(copy)) {
                    unnamed.put(folder, copy);
                }
            });
            InstanceVolumes.RollbackPoint.recorded(appId, serverName, unnamed).close();
        }
        // A copy planned and never confirmed whole (a restart cut off its taking) holds nothing a put back reads.
        InstanceVolumes.RollbackPoint.recorded(appId, serverName, unconfirmed).close();
        // What an in-place restore of a backup unpacked beside the folders is never a way back: it goes (RB2).
        InstanceSnapshots.endRestore(appId, InstanceVolumes.removeUnpacked(appId, serverName,
            app.get(InstanceModel.RESTORE_MADE)));
        Blast.log("SNAPSHOT: settled the interrupted folder restore of application", appId,
            owed ? "- put back as it was" : "- the restored folders stand");
        if (!restart) {
            return true;
        }
        Row serving = ApplicationReleases.ownedServing(appId);
        if (serving != null && new InstanceService().liveStatus(serving.get(InstanceModel.ID)).running()) {
            return true;
        }
        try {
            startServing(appId);
            return true;
        } catch (RuntimeException notStarted) {
            Blast.log("SNAPSHOT: application", appId, "ran before its interrupted folder restore and could not be"
                + " started again -", notStarted.getMessage());
            return false;
        }
    }

    // -- words ----------------------------------------------------------------------------------------------------

    /**
     * What a restore of an application's snapshot puts back and what it does not, said before the choice: the
     * confirmation's body and the snapshot's read.
     *
     * @return null for a snapshot that is not an application's
     */
    public static @Nullable Microcopy choiceWords(@NonNull Row snapshot) {
        Row app = Models.get(InstanceModel.class).findById(snapshot.get(InstanceSnapshotModel.INSTANCE_ID));
        if (app == null || !InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND))) {
            return null;
        }
        int appId = app.get(InstanceModel.ID);
        Map<String, Map<String, Object>> inventory = InstanceSnapshots.inventoryOf(snapshot);
        String nativeName = snapshot.get(InstanceSnapshotModel.NATIVE_NAME);
        if (inventory.isEmpty() || (nativeName != null && !nativeName.isBlank()) || inventory.values().stream()
                .anyMatch(entry -> !(entry.get(InstanceSnapshots.HOST_SNAPSHOT) instanceof String))) {
            return null;   // refused by its restore in its own words (snapshot_app_payload_unsupported)
        }
        Set<String> held = inventory.keySet();
        List<String> others = new ArrayList<>();
        for (Row volume : InstanceVolumes.declaredFor(appId)) {
            String name = volume.get(InstanceVolumeModel.NAME);
            if (name != null && !held.contains(name)) {
                others.add(name);
            }
        }
        Instant taken = snapshot.get(InstanceSnapshotModel.CREATED_AT);
        Integer release = snapshot.get(InstanceSnapshotModel.RELEASE_OPERATION_ID);
        String releaseCode = release == null ? null
            : RecordCodes.codeUnjudged(ReleaseOperationModel.MODEL_ID, String.valueOf(release));
        List<Microcopy> databases = databaseWords(appId, taken);
        Microcopy words = HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restore_choice")
            .withArg("folders", String.join(", ", held))
            .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME)))
            .withArg("when", taken == null ? Instant.EPOCH : taken)
            .withArg("others", listOrNone(others))
            .withArg("shared", listOrNone(sharedFolderNames(appId)));
        words = words.withArg("release", releaseCode == null ? Microcopy.literal("")
            : HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restore_before_release").withArg("release", releaseCode));
        return words.withArg("databases", databases.isEmpty()
            ? HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restore_no_database")
            : HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restore_databases").withArg("count", databases.size())
                .withArg("each", Microcopy.list(databases)));
    }

    /** @return the names, or the word for none */
    static @NonNull Microcopy listOrNone(@NonNull List<String> names) {
        return names.isEmpty() ? HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restore_none")
            : Microcopy.literal(String.join(", ", names));
    }

    /** @return the names of the shared folders the app reaches: the ones it owns and the ones given to it */
    private static @NonNull List<String> sharedFolderNames(int appId) {
        Set<String> names = new LinkedHashSet<>();
        for (Row owned : Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId))) {
            names.add(String.valueOf((Object) owned.get(SharedFolderModel.NAME)));
        }
        List<Integer> given = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).find()
                .where(SharedFolderUseModel.INSTANCE_ID.eq(appId))
                .where(SharedFolderUseModel.TAKEN_AWAY_AT.isNull()).all()) {
            given.add(use.get(SharedFolderUseModel.FOLDER_ID));
        }
        if (!given.isEmpty()) {
            for (Row folder : Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.in(given)).all()) {
                names.add(String.valueOf((Object) folder.get(SharedFolderModel.NAME)));
            }
        }
        return List.copyOf(names);
    }

    /**
     * @return per database the app uses, its name and the restorable dump of it nearest to {@code taken}, or that none
     *         is known
     */
    static @NonNull List<Microcopy> databaseWords(int appId, @Nullable Instant taken) {
        List<Integer> ids = new ArrayList<>();
        for (Row link : Models.get(InstanceDatabaseModel.class).find()
                .where(InstanceDatabaseModel.INSTANCE_ID.eq(appId)).all()) {
            ids.add(link.get(InstanceDatabaseModel.DATABASE_ID));
        }
        List<Microcopy> words = new ArrayList<>();
        if (ids.isEmpty()) {
            return words;
        }
        for (Row database : Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.in(ids))
                .orderBy(DatabaseModel.ID, SortOrder.ASC).all()) {
            words.add(databaseWord(database.get(DatabaseModel.ID), String.valueOf((Object) database.get(
                DatabaseModel.NAME)), taken));
        }
        return words;
    }

    /** @return a database by its name with its restorable dump nearest to {@code taken}, or that none is known */
    static @NonNull Microcopy databaseWord(int databaseId, @NonNull String name, @Nullable Instant taken) {
        Row nearest = nearestDump(databaseId, taken);
        return nearest == null
            ? HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restore_database_no_dump").withArg("database", name)
            : HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restore_database").withArg("database", name)
                .withArg("dump", dumpCode(nearest))
                .withArg("at", (Instant) nearest.get(DatabaseDumpModel.CREATED_AT));
    }

    /**
     * @return the restorable dump of a database nearest to {@code taken}, before or after it; null when none is known
     *         or the moment is not
     */
    static @Nullable Row nearestDump(int databaseId, @Nullable Instant taken) {
        if (taken == null) {
            return null;
        }
        Row nearest = null;
        long nearestGap = Long.MAX_VALUE;
        // A dump outlives its database (DatabaseDumpModel): one of a database deleted since is found by its id.
        for (Row dump : Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).all()) {
            Instant at = dump.get(DatabaseDumpModel.CREATED_AT);
            if (at == null || !DatabaseDumpModel.isRestorable(dump)) {
                continue;
            }
            long gap = Duration.between(at, taken).abs().toSeconds();
            if (gap < nearestGap) {
                nearest = dump;
                nearestGap = gap;
            }
        }
        return nearest;
    }

    /** @return a dump's short code, or its number where it has none */
    static @NonNull String dumpCode(@NonNull Row dump) {
        String code = RecordCodes.codeUnjudged(DatabaseDumpModel.MODEL_ID,
            String.valueOf((Object) dump.get(DatabaseDumpModel.ID)));
        return code == null ? "#" + dump.get(DatabaseDumpModel.ID) : code;
    }

    /** Says what the restore read back: the folders, the way back, each folder's bytes, and whether the app runs. */
    static void tellRestored(@NonNull Row app, @Nullable Instant taken, @NonNull Set<String> folders,
                             @NonNull PutBack done) {
        String name = String.valueOf((Object) app.get(InstanceModel.NAME));
        String code = RecordCodes.codeUnjudged(InstanceSnapshotModel.MODEL_ID, String.valueOf(done.wayBack()));
        OperationTold.tell(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restored")
            .withArg("folders", String.join(", ", folders)).withArg("name", name)
            .withArg("when", taken == null ? Instant.EPOCH : taken)
            .withArg("way_back", code == null ? "#" + done.wayBack() : code));
        for (InstanceVolumes.FolderRead folder : done.read()) {
            OperationTold.tell(folder.words());
        }
        OperationTold.tell(!done.wasRunning()
            ? HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restored_stopped").withArg("name", name)
            : done.started() != null && done.started().running()
                ? HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restored_running").withArg("name", name)
                : HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restored_not_running").withArg("name", name));
    }
}
