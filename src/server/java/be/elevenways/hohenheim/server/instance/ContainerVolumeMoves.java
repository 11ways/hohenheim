package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.VolumeSnapshotSupport;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The once-per-app move of a container app's Docker named volumes onto its Hohenheim folders ({@link InstanceVolumes}),
 * and the refusal every lane that would recreate or read the app's volumes answers until it ran.
 *
 * AIDEV-NOTE: an explicit operation, never a step of the next deploy: nothing is quietly changed (F33 finding 4). The
 * files travel the way a backup's restore always carried them: the daemon's archive of each named volume out of the
 * stopped container, unpacked by the daemon through the new container's bind of the folder, so every numeric owner and
 * mode is the daemon's own; the folder is then read back through the container and checked entry by entry (kind,
 * size, owner, mode) and file by file (its content's SHA-256, {@link Tar.Listing}) before the named volume goes. A
 * move is no first use: nothing the image ships is laid under the
 * captured files, so a file the app had deleted does not come back (coordinator's ruling of 2026-12-01).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ContainerVolumeMoves {

    private final @NonNull InstanceService instances;

    public ContainerVolumeMoves() {
        this(new InstanceService());
    }

    ContainerVolumeMoves(@NonNull InstanceService instances) {
        this.instances = instances;
    }

    /**
     * Refuses an app of a kind that mounts host folders while its settings still keep named volumes.
     *
     * @throws Violations {@code container_volumes_not_moved} naming the app, its volumes and the move; for a database
     *                    server's or a database's engine, naming that record by its code instead
     */
    public static void requireMoved(@NonNull InstanceKindHandler handler, @Nullable Integer instanceId,
                                    @NonNull Map<String, ?> settings) {
        Map<String, InstanceKindHandler.NamedVolume> named = instanceId == null ? Map.of()
            : handler.namedVolumesToMove(instanceId, settings);
        if (named.isEmpty()) {
            return;
        }
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        throw notMoved(app, String.valueOf(instanceId), named.keySet());
    }

    /**
     * Refuses a change to the database server or database whose engine still keeps its data on a named volume, BEFORE
     * anything of it is written: the change would recreate the engine, which no deploy does until it moved.
     *
     * @param ownerModel {@code DatabaseEngineModel} or {@code DatabaseModel}
     * @throws Violations naming the record by its code and the move
     */
    public static void requireOwnedMoved(@NonNull Identifier ownerModel, int ownerId) {
        Row engine = DatabaseInstances.ownedByRecord(ownerModel, ownerId);
        if (engine != null && unmoved(engine)) {
            throw notMoved(engine, String.valueOf(ownerId), namedOf(engine).keySet());
        }
    }

    /**
     * The refusal of a lane over unmoved named volumes, in the words of the record its reader knows: the app, or the
     * database server or database whose engine it is, by code (the engine's own app code is no record they can read).
     */
    private static @NonNull Violations notMoved(@Nullable Row app, @NonNull String fallbackName,
                                                @NonNull Set<String> volumes) {
        return Violations.ofForm(notMovedText(app, fallbackName, volumes));
    }

    /**
     * Why a deploy of the app is refused before it runs: its named volumes are not moved; the words
     * {@link #requireMoved} answers.
     *
     * @return the refusal's words, null when the app has nothing to move
     */
    public static @Nullable Microcopy deployRefusal(@NonNull Row instance) {
        Map<String, InstanceKindHandler.NamedVolume> named = namedOf(instance);
        return named.isEmpty() ? null
            : notMovedText(instance, String.valueOf((Object) instance.get(InstanceModel.ID)), named.keySet());
    }

    private static @NonNull Microcopy notMovedText(@Nullable Row app, @NonNull String fallbackName,
                                                   @NonNull Set<String> volumes) {
        var operation = InstanceOperations.MOVE_VOLUMES.label();
        OwnedInstances.Known known = app == null ? null : OwnedInstances.knownAs(app);
        if (known != null && !InstanceModel.MODEL_ID.equals(known.model())) {
            boolean server = DatabaseEngineModel.MODEL_ID.equals(known.model());
            return HohenheimMicrocopy.VIOLATIONS.of(server ? "database_server_volumes_not_moved"
                    : "database_volumes_not_moved")
                .withArg("name", known.name())
                .withArg("code", String.valueOf(RecordCodes.codeUnjudged(known.model(), String.valueOf(known.id()))))
                .withArg("operation", operation);
        }
        return HohenheimMicrocopy.VIOLATIONS.of("container_volumes_not_moved")
            .withArg("name", app == null ? fallbackName : String.valueOf((Object) app.get(InstanceModel.NAME)))
            .withArg("volumes", String.join(", ", volumes))
            .withArg("operation", operation);
    }

    /**
     * A move's refusal or failure, naming the app as its reader knows it ({@link OwnedInstances#knownAs}) and a
     * failure's cause in words ({@link InstanceBackups#captureWords}); the driver's own text goes to the log under
     * FILES, never into the answer (R10 Q3).
     */
    private static @NonNull Violations refusal(@NonNull String key, @NonNull Row app, @Nullable Throwable cause) {
        return refusal(HohenheimMicrocopy.VIOLATIONS.of(key), app, cause);
    }

    /** @return the refusal of a committed move whose end did not finish, naming the call that removes what it left */
    private static @NonNull Violations unfinished(@NonNull Row app, @NonNull Throwable cause) {
        return refusal(HohenheimMicrocopy.VIOLATIONS.of("container_volumes_move_unfinished").withArg("code",
            RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf((Object) app.get(InstanceModel.ID)))),
            app, cause);
    }

    /** {@link #refusal(String, Row, Throwable)} in words that carry more than the app's name. */
    private static @NonNull Violations refusal(@NonNull Microcopy key, @NonNull Row app, @Nullable Throwable cause) {
        Microcopy words = key.withArg("name", OwnedInstances.knownAs(app).said());
        if (cause != null && !(cause instanceof Violations)) {
            Blast.log("FILES: the volume move of instance", app.get(InstanceModel.ID), "failed -",
                HohenheimViolations.reasonOf(cause));
        }
        Violations refused = Violations.ofForm(cause == null ? words
            : words.withArg("reason", InstanceBackups.captureWords(app, cause)));
        if (cause != null) {
            refused.initCause(cause);
        }
        return refused;
    }

    /**
     * What a read and a page say of an app, or of the database server or database whose engine it is, while its named
     * volumes are not moved: that it moves first, and by which action and call, before its deploy, backup or snapshot
     * is taken again (R9: only the refusals said it).
     *
     * @param ownerModel the record the reader knows: {@code InstanceModel}, {@code DatabaseEngineModel} or
     *                   {@code DatabaseModel}
     * @return the words, null when it has nothing to move
     */
    public static @Nullable Microcopy toMove(@NonNull Identifier ownerModel, int ownerId) {
        Row engine = InstanceModel.MODEL_ID.equals(ownerModel) ? Models.get(InstanceModel.class).findById(ownerId)
            : DatabaseInstances.ownedByRecord(ownerModel, ownerId);
        Map<String, InstanceKindHandler.NamedVolume> named = engine == null ? Map.of() : namedOf(engine);
        if (named.isEmpty()) {
            return null;
        }
        String code = String.valueOf(RecordCodes.codeUnjudged(ownerModel, String.valueOf(ownerId)));
        return (InstanceModel.MODEL_ID.equals(ownerModel)
                ? HohenheimMicrocopy.INSTANCE.of("volumes_to_move").withArg("volumes", String.join(", ",
                    named.keySet()))
                : HohenheimMicrocopy.INSTANCE.of("data_to_move"))
            .withArg("operation", InstanceOperations.MOVE_VOLUMES.label()).withArg("code", code);
    }

    /**
     * Moves the named volumes of the engine a database server or a dedicated database owns: the volume move of its
     * engine, which its reader knows by the record's code.
     *
     * @return what moved
     * @throws Violations {@code unknown_instance} when it owns no engine
     */
    public InstanceOperations.@NonNull VolumesMoved moveOwned(@NonNull Identifier ownerModel, int ownerId) {
        Row engine = DatabaseInstances.ownedByRecord(ownerModel, ownerId);
        Integer engineId = engine == null ? null : engine.get(InstanceModel.ID);
        if (engineId == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("unknown_instance"));
        }
        return this.move(engineId);
    }

    /** @return whether the database server or database owns an engine still keeping named volumes */
    public static boolean ownedUnmoved(@NonNull Identifier ownerModel, int ownerId) {
        Row engine = DatabaseInstances.ownedByRecord(ownerModel, ownerId);
        return engine != null && unmoved(engine);
    }

    /** @return whether the app is of a kind that mounts host folders and still keeps named volumes to move */
    public static boolean unmoved(@NonNull Row instance) {
        return !namedOf(instance).isEmpty();
    }

    /** @return the named volumes the app's kind says it still keeps to move, by volume name; empty for none */
    private static @NonNull Map<String, InstanceKindHandler.NamedVolume> namedOf(@NonNull Row instance) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(instance);
        Integer id = instance.get(InstanceModel.ID);
        return handler == null || id == null ? Map.of()
            : handler.namedVolumesToMove(id, InstanceModel.settingsOf(instance));
    }

    /**
     * The volumes of an app still on named volumes, as the daemon-volume lanes read them.
     *
     * @return volume name to container path; empty when it keeps none
     */
    static @NonNull Map<String, String> logicalOf(@NonNull Row instance) {
        Map<String, String> logical = new LinkedHashMap<>();
        namedOf(instance).forEach((name, volume) -> logical.put(name, volume.containerPath()));
        return logical;
    }

    /** @return whether the app declares that daemon name as one of its named volumes now */
    static boolean declaresNamed(@NonNull Row instance, @NonNull String volume) {
        return namedVolumesOf(instance).containsKey(volume);
    }

    /**
     * The named volumes an app's deploy made before its kind mounted host folders, under their daemon names: what a
     * spec mounts to reach them.
     *
     * @return daemon volume name to container path
     */
    private static @NonNull Map<String, String> namedVolumesOf(@NonNull Row instance) {
        Map<String, String> named = new LinkedHashMap<>();
        namedOf(instance).values().forEach(volume -> named.put(volume.daemonName(), volume.containerPath()));
        return named;
    }

    /**
     * The spec that reaches an app's named volumes: its own, mounting them, so the daemon removes or reads them owner
     * verified. An app of any other kind keeps the spec its kind makes.
     */
    static @NonNull InstanceSpec namedVolumeSpec(@NonNull Row instance, @NonNull InstanceSpec spec) {
        return unmoved(instance) ? spec.withVolumes(namedVolumesOf(instance)) : spec;
    }

    /**
     * Whether a start of the workload starts the container it has, as the build before the folders left it over its
     * named volumes: an app whose named volumes are not moved runs only on them, and only a move makes its container
     * anew (R14 U2, U3). Asked before anything is stopped.
     *
     * @return the daemon's status of the container to start; null for an app with nothing to move, which a start
     *         deploys as every start does
     * @throws Violations {@code container_volumes_not_moved_gone} when the container is gone, which only a deploy
     *                    would make again; {@code instance_unreachable} when the daemon could not be asked
     */
    static @Nullable InstanceStatus existingToStart(@NonNull Resolved resolved) {
        Row app = resolved.row();
        if (!unmoved(app)) {
            return null;
        }
        InstanceStatus live = resolved.liveStatus();
        return switch (live.state()) {
            case RUNNING, STOPPED -> live;
            case UNREACHABLE -> throw refusal("instance_unreachable", app, null);
            case ABSENT -> {
                OwnedInstances.Known known = OwnedInstances.knownAs(app);
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("container_volumes_not_moved_gone")
                    .withArg("name", known.said()).withArg("operation", InstanceOperations.MOVE_VOLUMES.label())
                    .withArg("code", String.valueOf(known.code())));
            }
        };
    }

    /**
     * Declares, on a record restored from a backup made while its volumes were named volumes, a folder for each, and
     * takes the named volumes out of its settings: the backup's daemon tars land in them.
     */
    static void declareRestored(@NonNull Row record) {
        Integer id = record.get(InstanceModel.ID);
        if (id == null || !unmoved(record)) {
            return;
        }
        logicalOf(record).forEach((name, path) -> InstanceVolumes.markManaged(
            InstanceVolumes.declare(id, name, path, null, false),
            InstanceTemplates.declaresManaged(record.get(InstanceModel.TEMPLATE_ID), path)));
        // Their folders take the backup's files, never the image's under them.
        InstanceVolumes.markFilled(id, logicalOf(record).keySet());
        dropNamed(id);
    }

    /**
     * Moves the app's named volumes onto its folders; refused on a host without a quota-capable volume root. An engine
     * instance a database owns moves inside its owner's scope, the one its writes take ({@link OwnedInstances}).
     *
     * @return what moved
     * @throws Violations naming why nothing moved, or {@code container_volumes_move_failed} with the reason, the app
     *                    then held stopped in error with its named volumes kept
     */
    public InstanceOperations.@NonNull VolumesMoved move(int instanceId) {
        return exclusiveInOwnScope(this.instances, instanceId, () -> this.moveLocked(instanceId));
    }

    /**
     * Runs a move of an app's folders under its operation lock, refused while another operation holds it, after the
     * caller was found allowed to stop and change it; an engine instance a database owns moves inside its owner's
     * scope, the one its writes take ({@link OwnedInstances}).
     */
    static <T> T exclusiveInOwnScope(@NonNull InstanceService instances, int instanceId,
                                     @NonNull Supplier<T> work) {
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.POWER);
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.CONFIG);
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        String source = app == null ? null : app.get(InstanceModel.GENERATED_BY);
        Identifier ownerModel = app == null ? null : Identifier.tryParse(app.get(InstanceModel.GENERATED_FOR_MODEL));
        Integer ownerId = app == null ? null : app.get(InstanceModel.GENERATED_FOR_ID);
        if (source == null || ownerModel == null || ownerId == null) {
            return instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.REFUSE, work);
        }
        try {
            return OwnedInstances.inScope(source, ownerModel, ownerId,
                () -> instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.REFUSE,
                    work));
        } catch (RuntimeException | Error unchecked) {
            throw unchecked;
        } catch (Exception checked) {
            throw new IllegalStateException(checked);
        }
    }

    private InstanceOperations.@NonNull VolumesMoved moveLocked(int instanceId) {
        Row stored = Models.get(InstanceModel.class).findById(instanceId);
        if (stored == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("unknown_instance"));
        }
        if (!unmoved(stored)) {
            throw refusal("container_volumes_nothing_to_move", stored, null);
        }
        InstanceOperationGuard.requireOperable(stored);
        Map<String, String> logical = logicalOf(stored);
        Map<String, String> declared = InstanceVolumes.declaredPaths(instanceId);
        for (Map.Entry<String, String> volume : logical.entrySet()) {
            String held = declared.get(volume.getKey());
            if (held != null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("container_volumes_name_taken")
                    .withArg("name", OwnedInstances.knownAs(stored).said()).withArg("volume", volume.getKey())
                    .withArg("path", held));
            }
        }
        Map<Integer, Integer> credentials = InstanceDatabaseLinks.credentialGenerations(instanceId);
        Resolved resolved = this.instances.resolve(instanceId);
        resolved.requireImage();
        String serverName = HostModel.nameOf(resolved.serverId());
        // A host whose volume root cannot quota and snapshot takes no folder; the refusal says how to get one.
        VolumeBackends.requireQuotaCapableHost(serverName, resolved.handler().getLabel());
        VolumeSnapshotSupport support = InstanceSnapshots.requireSupport(resolved);
        // The host ports claimed as a deploy claims them, BEFORE anything stops: every container this move makes
        // publishes what the app published, and a claim that cannot be had is refused while the app runs on.
        InstanceSpec named = PortPublications.ensureClaimed(resolved, instanceId).withVolumes(namedVolumesOf(stored));
        InstanceStatus live = resolved.liveStatus();
        if (live.state() == ContainerState.UNREACHABLE) {
            throw refusal("instance_unreachable", stored, null);
        }
        boolean wasRunning = live.running();
        // The status word the move leaves: the one it found, whatever it was (a never deployed app stays created, one
        // in error keeps its error and its stored cause), stopped while the window works when it ran, and running once
        // brought back (R14 U1: an app in error could not be moved and was left capturing).
        String before = String.valueOf((Object) stored.get(InstanceModel.STATUS));
        String settled = wasRunning ? InstanceModel.STATUS_STOPPED : before;
        Path stagingRoot = InstanceBackups.stagingRoot();
        // The room the copy takes, judged before anything stops: the named volumes' size, in the staging folder once
        // (their archive, which rests there between the container over the named volumes and the one over the folders:
        // both carry the app's one name, so the daemon never holds the two at once) and on the volume storage once. The
        // folders are checked against the archive as they stream back, so nothing of them is written twice.
        if (live.state() == ContainerState.ABSENT) {
            // A stopped app whose container is gone: made over its named volumes as the capture makes it (never
            // started), so their size can be read before anything else happens.
            try {
                resolved.runtime().create(named);
            } catch (IOException refused) {
                throw refusal("container_volumes_move_failed", stored, refused);
            }
        }
        long size = volumeSize(support, named, logical, stored);
        requireRoom(stored, "container_volumes_move_room_staging", size, RestoreCapacity.roomIn(stagingRoot));
        requireRoom(stored, "container_volumes_move_room_folders", size,
            InstanceVolumes.availableBytesFor(instanceId, serverName));
        Path staging = stagingRoot.resolve("volume-move-" + instanceId + "-" + UtcStamp.now());
        List<VolumeSnapshotSupport.CapturedVolume> captured = new ArrayList<>();
        Set<String> declaredHere = new LinkedHashSet<>();
        Set<String> madeHere = new LinkedHashSet<>();
        boolean[] committed = new boolean[1];
        // Whether a window's work began: a window that failed before it (its stop, or a fence a rival controller now
        // holds) left the app as it was or as that rival's to settle, so nothing is handed back over it.
        boolean[] worked = new boolean[1];
        try {
            try {
                // The capture changes nothing. Its container is made again over its named volumes first, as its last
                // deploy made it, so the archive reads them whatever stood there.
                InstanceMaintenanceWindow.run(this.instances, resolved,
                    new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_CAPTURING, wasRunning, settled, false,
                        InstanceMaintenanceWindow.Failure.HAND_BACK),
                    () -> {
                        worked[0] = true;
                        resolved.runtime().create(named);
                        Path into = Files.createDirectories(staging.resolve("named"));
                        // Bounded by the room the staging folder has, never by a fixed archive size: an app's data
                        // moves whatever its size, streamed to disk as it arrives.
                        captured.addAll(support.captureVolumes(named, logical, into, RestoreCapacity.roomIn(into)));
                    });
            } catch (IOException | RuntimeException failed) {
                if (worked[0]) {
                    this.handBack(resolved, named, stored, wasRunning, failed);
                }
                throw failed;
            }
            long[] totals = new long[2];
            worked[0] = false;
            // What ended a committed move's window, when only its end failed: reported once the app is up again.
            Throwable ended = null;
            try {
                InstanceMaintenanceWindow.run(this.instances, resolved,
                    new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_RESTORING, false, settled, false,
                        InstanceMaintenanceWindow.Failure.HAND_BACK),
                    () -> {
                        worked[0] = true;
                        logical.forEach((name, path) -> {
                            InstanceVolumes.markManaged(InstanceVolumes.declare(instanceId, name, path, null, false),
                                InstanceTemplates.declaresManaged(stored.get(InstanceModel.TEMPLATE_ID), path));
                            declaredHere.add(name);
                        });
                        madeHere.addAll(InstanceVolumes.materializeAll(instanceId, serverName, null).made().keySet());
                        Set<String> found = new LinkedHashSet<>(logical.keySet());
                        found.removeAll(madeHere);
                        if (!found.isEmpty()) {
                            // Files nothing declared would mix with the moved ones: the move never writes into them.
                            throw new IOException("A folder for " + String.join(", ", found) + " is already on host "
                                + serverName + " though nothing declared it; remove it before the move");
                        }
                        InstanceSpec spec = PortPublications.ensureClaimed(this.instances.resolve(instanceId),
                            instanceId);
                        // Replaces the container over the named volumes, which keep every file until the commit below.
                        resolved.runtime().create(spec);
                        InstanceDatabaseLinks.stampDeployed(credentials);
                        Map<String, Path> tars = new LinkedHashMap<>();
                        captured.forEach(volume -> tars.put(volume.name(), volume.file()));
                        support.restoreVolumes(spec, logical, tars);
                        // Read back as it streams through the container, nothing of it written: every entry the
                        // archive held is in its folder as it was, every file holding the same bytes, and nothing
                        // beside them.
                        for (Map.Entry<String, String> volume : logical.entrySet()) {
                            Tar.Listing landed = support.readVolume(spec, volume.getValue(), Tar::listingOf);
                            long[] checkedTotals = requireSame(stored, volume.getKey(), tars.get(volume.getKey()),
                                landed);
                            totals[0] += checkedTotals[0];
                            totals[1] += checkedTotals[1];
                        }
                        // Committed: the app keeps its folders from here, filled by what they carried (its image
                        // lays nothing under them); only then do the named volumes go.
                        InstanceVolumes.markFilled(instanceId, logical.keySet());
                        dropNamed(instanceId);
                        committed[0] = true;
                    });
            } catch (IOException | RuntimeException failed) {
                if (!committed[0]) {
                    // The named volumes still hold everything: what this run declared and made goes again, so the
                    // move can run anew and nothing but the named volumes claims the files; the app runs on them as
                    // it did.
                    forget(instanceId, serverName, declaredHere, madeHere);
                    if (worked[0]) {
                        this.handBack(resolved, named, stored, wasRunning, failed);
                    }
                    throw failed;
                }
                // Committed, and only the window's end failed (its last status stamp): the app's data is on its
                // folders, so its status is settled once more (a fence a rival holds refuses that, the app then the
                // rival's) and it is started on them below as every committed move starts it, never left down.
                ended = failed;
                try {
                    InstanceOperationGuard.stampSettled(this.instances.leases(), instanceId, resolved.serverId(),
                        settled, stored.get(InstanceModel.NAME));
                } catch (RuntimeException fenced) {
                    failed.addSuppressed(fenced);
                }
            }
            Violations unfinished = ended == null ? null
                : refusal("container_volumes_move_settle_failed", stored, ended);
            try {
                support.removeVolumesForRestore(named, logical, logical.keySet());
            } catch (IOException | RuntimeException kept) {
                // An old copy only, the app on its folders: noted on the app, whose read names it and whose removal
                // of old volumes takes it (InstanceSnapshots.removeLeft), never removed here on a guess.
                InstanceSnapshots.keepMovedVolumes(instanceId, serverName, namedVolumesOf(stored).keySet());
                if (unfinished == null) {
                    unfinished = unfinished(stored, kept);
                } else {
                    unfinished.addSuppressed(kept);
                }
            }
            if (wasRunning) {
                // Started as every start is: its deploy, which now mounts the folders.
                try {
                    TenantWrites.inAuthorizedOperation(() -> this.instances.deploy(instanceId));
                } catch (RuntimeException notStarted) {
                    if (unfinished == null) {
                        throw notStarted;
                    }
                    unfinished.addSuppressed(notStarted);
                }
            }
            if (unfinished != null) {
                throw unfinished;
            }
            settleOwner(stored, wasRunning);
            Blast.log("VOLUMES: moved the named volumes of instance", instanceId, "onto its folders:",
                String.join(", ", logical.keySet()));
            return new InstanceOperations.VolumesMoved(List.copyOf(logical.keySet()), totals[0], totals[1]);
        } catch (IOException | RuntimeException error) {
            if (committed[0]) {
                throw error instanceof Violations refused ? refused
                    : unfinished(stored, error);
            }
            throw error instanceof Violations refused && declaredHere.isEmpty() ? refused
                : refusal("container_volumes_move_failed", stored, error);
        } finally {
            FileTrees.deleteQuietly(staging);
        }
    }

    /**
     * The named volumes' size: as the daemon counts it, else read off their archives as they stream (nothing written),
     * before anything stops.
     *
     * @throws Violations {@code container_volumes_move_failed} naming why they could not be measured; nothing stopped
     */
    private static long volumeSize(@NonNull VolumeSnapshotSupport support, @NonNull InstanceSpec named,
                                   @NonNull Map<String, String> logical, @NonNull Row app) {
        try {
            Long counted = support.volumeBytes(named, logical);
            if (counted != null) {
                return counted;
            }
            long read = 0;
            for (String path : logical.values()) {
                read = Math.addExact(read, support.readVolume(named, path,
                    in -> in.transferTo(OutputStream.nullOutputStream())));
            }
            return read;
        } catch (IOException unmeasured) {
            throw refusal("container_volumes_move_failed", app, unmeasured);
        }
    }

    /**
     * Refuses a move whose copy would not fit, naming what is short, before anything stopped.
     *
     * @throws Violations {@code key} naming the app, the bytes needed (headroom included) and the bytes free
     */
    private static void requireRoom(@NonNull Row app, @NonNull String key, long bytes, long available) {
        long needed = (long) (bytes * RestoreCapacity.HEADROOM_FACTOR);
        if (available < needed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(key)
                .withArg("name", OwnedInstances.knownAs(app).said())
                .withArg("needed", needed).withArg("available", Math.max(0, available)));
        }
    }

    /**
     * Brings the app back as it ran before a failed move: its container made again over the named volumes by the
     * deploy's own path and started, its status word running again. An app that was not running is left as it was:
     * the window already put its status word back.
     */
    private void handBack(@NonNull Resolved resolved, @NonNull InstanceSpec named, @NonNull Row app,
                          boolean wasRunning, @NonNull Throwable failed) {
        if (!wasRunning) {
            return;
        }
        Integer instanceId = app.get(InstanceModel.ID);
        try {
            this.instances.bringBack(resolved, instanceId, named);
            InstanceOperationGuard.stamp(this.instances.leases(), instanceId, resolved.serverId(),
                InstanceModel.STATUS_RUNNING, app.get(InstanceModel.NAME));
        } catch (IOException | RuntimeException notStarted) {
            failed.addSuppressed(notStarted);
            Blast.log("VOLUMES: a failed move could not start instance", instanceId, "again -",
                notStarted.getMessage());
        }
    }

    /** The refusals that say an engine still keeps its data on a named volume: what a move makes untrue. */
    private static final Set<String> NOT_MOVED = Set.of("container_volumes_not_moved",
        "database_server_volumes_not_moved", "database_volumes_not_moved");

    /**
     * @param stored a stored failure reason ({@code StoredRefusalWords})
     * @return whether it says the record's data was not moved yet, which a committed move made stale
     */
    public static boolean saysNotMoved(@Nullable String stored) {
        Microcopy words = StoredRefusalWords.read(stored);
        return words != null && NOT_MOVED.contains(words.key());
    }

    /**
     * Settles the database server or database whose engine just moved: a failed status, and its reason, go where the
     * move started its engine again or where what failed it was that its data had not moved (R10 Q4).
     */
    private static void settleOwner(@NonNull Row app, boolean started) {
        OwnedInstances.Known known = OwnedInstances.knownAs(app);
        if (known.id() == null) {
            return;
        }
        if (DatabaseEngineModel.MODEL_ID.equals(known.model())) {
            DatabaseEngines.settleMoved(known.id(), started);
        } else if (DatabaseModel.MODEL_ID.equals(known.model())) {
            new DatabaseService().settleMoved(known.id(), started);
        }
    }

    /** Forgets what a failed move declared: a folder it made goes with its row, one it found keeps its files. */
    private static void forget(int instanceId, @NonNull String serverName, @NonNull Set<String> declared,
                               @NonNull Set<String> made) {
        for (String name : declared) {
            try {
                if (made.contains(name)) {
                    InstanceVolumes.destroyOne(instanceId, name, serverName);
                } else {
                    InstanceVolumes.forget(instanceId, name);
                }
            } catch (RuntimeException kept) {
                Blast.log("VOLUMES: a failed move could not forget the volume", name, "of instance", instanceId, "-",
                    kept.getMessage());
            }
        }
    }

    /**
     * Checks that every entry the named volume held is in its folder as it was ({@link #requireSame(Row, String,
     * Tar.Listing, Tar.Listing)}).
     *
     * @return the entries checked and the bytes their files hold
     * @throws IOException naming the first entry that differs, is missing, holds other content or is extra
     */
    private static long[] requireSame(@NonNull Row app, @NonNull String volume, @Nullable Path captured,
                                      Tar.@NonNull Listing moved) throws IOException {
        if (captured == null) {
            throw new IOException("Volume '" + volume + "' was read back but never captured");
        }
        return requireSame(app, volume, Tar.listingOf(captured), moved);
    }

    /**
     * Checks that every entry one copy of a folder held is in the other as it was (kind, size, owner and mode), every
     * file holding the same content, and nothing beside them: what a move of a folder compares before it switches.
     *
     * @return the entries checked and the bytes their files hold
     * @throws Tar.CopyDiffers naming the first entry that differs, is missing, holds other content or is extra
     */
    static long[] requireSame(@NonNull Row app, @NonNull String volume, Tar.@NonNull Listing held,
                              Tar.@NonNull Listing moved) throws IOException {
        Tar.Difference difference = held.firstDifference(moved);
        if (difference != null) {
            throw new Tar.CopyDiffers("Volume '" + volume + "' of " + app.get(InstanceModel.NAME) + " in its folder",
                difference);
        }
        return new long[] {held.entries().size(), Tar.fileBytes(held.entries())};
    }

    /** Takes the named volumes out of the app's stored settings, as its kind keeps them, nothing else of them. */
    private static void dropNamed(int instanceId) {
        InstanceModel model = Models.get(InstanceModel.class);
        Row row = model.findById(instanceId);
        InstanceKindHandler handler = row == null ? null : InstanceKinds.handlerOf(row);
        if (handler == null) {
            return;
        }
        Row written = model.createEmptyRow();
        written.set(InstanceModel.ID, instanceId);
        written.set(InstanceModel.SETTINGS, handler.withoutNamedVolumes(InstanceModel.settingsOf(row)));
        model.updateExisting(written);
    }
}
