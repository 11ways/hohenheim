package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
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
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The once-per-app move of a container app's Docker named volumes onto its Hohenheim folders ({@link InstanceVolumes}),
 * and the refusal every lane that would recreate or read the app's volumes answers until it ran.
 *
 * AIDEV-NOTE: an explicit operation, never a step of the next deploy: nothing is quietly changed (F33 finding 4). The
 * files travel the way a backup's restore always carried them: the daemon's archive of each named volume out of the
 * stopped container, unpacked by the daemon through the new container's bind of the folder, so every numeric owner and
 * mode is the daemon's own; the folder is then read back through the container and checked entry by entry (kind,
 * size, owner, mode) before the named volume goes. A move is no first use: nothing the image ships is laid under the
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
     * @throws Violations {@code container_volumes_not_moved} naming the app, its volumes and the move
     */
    public static void requireMoved(@NonNull InstanceKindHandler handler, @Nullable Integer instanceId,
                                    @NonNull Map<String, ?> settings) {
        Map<String, InstanceKindHandler.NamedVolume> named = instanceId == null ? Map.of()
            : handler.namedVolumesToMove(instanceId, settings);
        if (named.isEmpty()) {
            return;
        }
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("container_volumes_not_moved")
            .withArg("name", app == null ? String.valueOf(instanceId) : String.valueOf((Object) app.get(
                InstanceModel.NAME)))
            .withArg("volumes", String.join(", ", named.keySet()))
            .withArg("operation", InstanceOperations.MOVE_VOLUMES.label()));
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
     * Declares, on a record restored from a backup made while its volumes were named volumes, a folder for each, and
     * takes the named volumes out of its settings: the backup's daemon tars land in them.
     */
    static void declareRestored(@NonNull Row record) {
        Integer id = record.get(InstanceModel.ID);
        if (id == null || !unmoved(record)) {
            return;
        }
        logicalOf(record).forEach((name, path) -> InstanceVolumes.declare(id, name, path, null, false));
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
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.POWER);
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.CONFIG);
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        String source = app == null ? null : app.get(InstanceModel.GENERATED_BY);
        Identifier ownerModel = app == null ? null : Identifier.tryParse(app.get(InstanceModel.GENERATED_FOR_MODEL));
        Integer ownerId = app == null ? null : app.get(InstanceModel.GENERATED_FOR_ID);
        if (source == null || ownerModel == null || ownerId == null) {
            return this.instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.REFUSE,
                () -> this.moveLocked(instanceId));
        }
        try {
            return OwnedInstances.inScope(source, ownerModel, ownerId,
                () -> this.instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.REFUSE,
                    () -> this.moveLocked(instanceId)));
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
            throw HohenheimViolations.instanceRefusal("container_volumes_nothing_to_move", stored, null);
        }
        InstanceOperationGuard.requireOperable(stored);
        Map<String, String> logical = logicalOf(stored);
        Map<String, String> declared = InstanceVolumes.declaredPaths(instanceId);
        for (Map.Entry<String, String> volume : logical.entrySet()) {
            String held = declared.get(volume.getKey());
            if (held != null) {
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("container_volumes_name_taken",
                    stored, null).withArg("volume", volume.getKey()).withArg("path", held));
            }
        }
        Map<Integer, Integer> credentials = InstanceDatabaseLinks.credentialGenerations(instanceId);
        Resolved resolved = this.instances.resolve(instanceId);
        resolved.requireImage();
        String serverName = HostModel.nameOf(resolved.serverId());
        // A host whose volume root cannot quota and snapshot takes no folder; the refusal says how to get one.
        VolumeBackends.requireQuotaCapableHost(serverName, resolved.handler().getLabel());
        VolumeSnapshotSupport support = InstanceSnapshots.requireSupport(resolved);
        InstanceSpec named = resolved.spec().withVolumes(namedVolumesOf(stored));
        InstanceStatus live = resolved.liveStatus();
        if (live.state() == ContainerState.UNREACHABLE) {
            throw HohenheimViolations.instanceRefusal("instance_unreachable", stored, null);
        }
        boolean wasRunning = live.running();
        Path staging = InstanceBackups.stagingRoot().resolve("volume-move-" + instanceId + "-" + UtcStamp.now());
        List<VolumeSnapshotSupport.CapturedVolume> captured = new ArrayList<>();
        Set<String> declaredHere = new LinkedHashSet<>();
        Set<String> madeHere = new LinkedHashSet<>();
        boolean[] committed = new boolean[1];
        try {
            try {
                // The capture changes nothing. Its container is made again over its named volumes first, as its last
                // deploy made it, so the archive reads them whatever stood there.
                InstanceMaintenanceWindow.run(this.instances, resolved,
                    new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_CAPTURING, wasRunning,
                        InstanceModel.STATUS_STOPPED, false, InstanceMaintenanceWindow.Failure.HAND_BACK),
                    () -> {
                        resolved.runtime().create(named);
                        captured.addAll(support.captureVolumes(named, logical,
                            Files.createDirectories(staging.resolve("named")), InstanceSnapshots.maxArchiveBytes()));
                    });
            } catch (IOException | RuntimeException failed) {
                if (wasRunning) {
                    this.handBack(resolved, named, stored, failed);
                }
                throw failed;
            }
            long[] totals = new long[2];
            InstanceMaintenanceWindow.run(this.instances, resolved,
                new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_RESTORING, false,
                    InstanceModel.STATUS_STOPPED, wasRunning, InstanceMaintenanceWindow.Failure.HOLD_ERROR),
                () -> {
                    logical.forEach((name, path) -> {
                        InstanceVolumes.declare(instanceId, name, path, null, false);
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
                    resolved.runtime().destroy(named.handle());
                    InstanceSpec spec = this.instances.resolve(instanceId).spec();
                    resolved.runtime().create(spec);
                    InstanceDatabaseLinks.stampDeployed(credentials);
                    Map<String, Path> tars = new LinkedHashMap<>();
                    captured.forEach(volume -> tars.put(volume.name(), volume.file()));
                    support.restoreVolumes(spec, logical, tars);
                    Path checked = Files.createDirectories(staging.resolve("moved"));
                    for (VolumeSnapshotSupport.CapturedVolume back : support.captureVolumes(spec, logical, checked,
                            InstanceSnapshots.maxArchiveBytes())) {
                        long[] checkedTotals = requireSame(stored, back.name(), tars.get(back.name()), back.file());
                        totals[0] += checkedTotals[0];
                        totals[1] += checkedTotals[1];
                    }
                    // Committed: the app keeps its folders from here; only then do the named volumes go.
                    dropNamed(instanceId);
                    committed[0] = true;
                    support.removeVolumesForRestore(named, logical, logical.keySet());
                });
            Blast.log("VOLUMES: moved the named volumes of instance", instanceId, "onto its folders:",
                String.join(", ", logical.keySet()));
            return new InstanceOperations.VolumesMoved(List.copyOf(logical.keySet()), totals[0], totals[1]);
        } catch (IOException | RuntimeException error) {
            if (committed[0]) {
                throw HohenheimViolations.instanceRefusal("container_volumes_move_unfinished", stored, error);
            }
            // The named volumes still hold everything: what this run declared and made goes again, so the move can
            // run anew and nothing but the named volumes claims the files.
            forget(instanceId, serverName, declaredHere, madeHere);
            throw error instanceof Violations refused && declaredHere.isEmpty() ? refused
                : HohenheimViolations.instanceRefusal("container_volumes_move_failed", stored, error);
        } finally {
            FileTrees.deleteQuietly(staging);
        }
    }

    /** Starts the container the failed capture made again over the named volumes: the app runs as it did. */
    private void handBack(@NonNull Resolved resolved, @NonNull InstanceSpec named, @NonNull Row app,
                          @NonNull Throwable failed) {
        try {
            resolved.runtime().start(named.handle());
            InstanceOperationGuard.stamp(this.instances.leases(), app.get(InstanceModel.ID), resolved.serverId(),
                InstanceModel.STATUS_RUNNING, app.get(InstanceModel.NAME));
        } catch (IOException | RuntimeException notStarted) {
            failed.addSuppressed(notStarted);
            Blast.log("VOLUMES: a failed move could not start instance", app.get(InstanceModel.ID), "again -",
                notStarted.getMessage());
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
     * Checks that every entry the named volume held is in its folder as it was (kind, size, owner and mode), and
     * nothing beside them.
     *
     * @return the entries checked and the bytes their files hold
     * @throws IOException naming the first entry that differs, is missing or is extra
     */
    private static long[] requireSame(@NonNull Row app, @NonNull String volume, @Nullable Path captured,
                                      @NonNull Path readBack) throws IOException {
        if (captured == null) {
            throw new IOException("Volume '" + volume + "' was read back but never captured");
        }
        Map<String, Tar.Entry> moved = entriesOf(readBack);
        long entries = 0;
        long bytes = 0;
        Map<String, Tar.Entry> held = entriesOf(captured);
        for (Map.Entry<String, Tar.Entry> each : held.entrySet()) {
            Tar.Entry entry = each.getValue();
            Tar.Entry landed = moved.get(each.getKey());
            if (landed == null || landed.kind() != entry.kind() || landed.size() != entry.size()
                    || !landed.owner().equals(entry.owner()) || landed.mode() != entry.mode()) {
                throw new IOException("Volume '" + volume + "' of " + app.get(InstanceModel.NAME) + ": '"
                    + entry.name() + "' " + (landed == null ? "is missing in its folder" : "differs in its folder ("
                    + describe(landed) + " instead of " + describe(entry) + ")"));
            }
            entries++;
            bytes += entry.kind() == Tar.Kind.FILE ? entry.size() : 0;
        }
        for (String name : moved.keySet()) {
            if (!held.containsKey(name)) {
                throw new IOException("Volume '" + volume + "' of " + app.get(InstanceModel.NAME) + ": '" + name
                    + "' is in its folder but was never in its named volume");
            }
        }
        return new long[] {entries, bytes};
    }

    private static @NonNull String describe(Tar.@NonNull Entry entry) {
        return entry.kind() + " " + entry.size() + " bytes, " + entry.owner().uid() + ":" + entry.owner().gid()
            + " mode " + Integer.toOctalString(entry.mode());
    }

    /** @return a tar's entries by their names, a directory's trailing slash dropped */
    private static @NonNull Map<String, Tar.Entry> entriesOf(@NonNull Path tar) throws IOException {
        Map<String, Tar.Entry> entries = new LinkedHashMap<>();
        try (InputStream in = Files.newInputStream(tar)) {
            Tar.Reader reader = new Tar.Reader(in);
            for (Tar.Entry entry = reader.next(); entry != null; entry = reader.next()) {
                entries.put(entry.name().replaceAll("/+$", ""), entry);
            }
        }
        return entries;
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
