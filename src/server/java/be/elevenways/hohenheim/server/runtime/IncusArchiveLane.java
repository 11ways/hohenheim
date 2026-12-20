package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.host.IncusStores;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.server.operation.OperationTold;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static be.elevenways.hohenheim.server.runtime.IncusDefinitions.USER_PREFIX;

/**
 * The snapshot, backup and image lane of {@link IncusInstanceRuntime}: the daemon's own
 * pool-resident snapshots, whole-instance export and import, and publishing a stopped
 * workload as an image.
 *
 * AIDEV-NOTE: split out of IncusInstanceRuntime mechanically; the runtime still implements
 * {@link NativeSnapshotSupport} and {@link ImagePublishSupport} and delegates here.
 *
 * @author  Jelle De Loecker
 * @since   0.1.0
 */
final class IncusArchiveLane {

    private final @NonNull IncusInstanceRuntime runtime;
    private final @NonNull IncusClient incus;
    private final @NonNull IncusNetworkPolicy policy;
    private final @NonNull Egress egress;
    private final @NonNull IncusWorkloadType type;

    IncusArchiveLane(@NonNull IncusInstanceRuntime runtime, @NonNull IncusClient incus,
                     @NonNull IncusNetworkPolicy policy, @NonNull Egress egress, @NonNull IncusWorkloadType type) {
        this.runtime = runtime;
        this.incus = incus;
        this.policy = policy;
        this.egress = egress;
        this.type = type;
    }

    void createSnapshot(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException {
        this.incus.createSnapshot(spec.handle(), snapshotName);
    }

    boolean snapshotExists(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException {
        return IncusClient.found(() -> this.incus.snapshot(spec.handle(), snapshotName));
    }

    /**
     * Rolls the workload back onto its pool-resident snapshot.
     *
     * AIDEV-NOTE: the snapshot brings its own root size back with its content (measured on daystrom 2026-12-08,
     * Incus 7.3, btrfs: a container snapshotted at 2 GiB holding 611 MiB, its size lowered to 400 MiB since, is 2 GiB
     * on Incus and on its quota group after the restore; and again 2026-12-08: the snapshot object's own
     * {@code devices.root.size} says that size before, {@link #snapshotRootDiskGb}), so the content always lands under
     * the limit it was taken under and a size lowered since never wedges it. Where it brings back a larger size than
     * the record's, the record follows (InstanceSnapshots.restoreNative, through the ledger), refused before the
     * restore where the owner's disk budget cannot take it; a smaller one is raised back to the record's after it.
     *
     * AIDEV-NOTE: the snapshot brings its devices back too, a device of the server taken back since included (lambik
     * 2026-12-09); the caller checks them against the rows before anything starts it (InstanceDevices.checkRestored).
     */
    void restoreSnapshot(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException {
        this.incus.restoreSnapshot(spec.handle(), snapshotName);
        countPoolAgain(spec);
    }

    /**
     * Asks the guest's root pool to be counted again where Incus's restore left its count inconsistent
     * ({@link IncusRootDiskCount#countAgain}): it drops the subvolume it replaced, born a snapshot and written since,
     * while a snapshot of it holds its tree (measured on Daystrom 2026-12-20). Never fails what was restored.
     */
    private void countPoolAgain(@NonNull InstanceSpec spec) {
        try {
            new IncusRootDiskCount(this.incus, this.runtime.serverName(), ProgressSink.SILENT,
                IncusRootDiskCount.BUDGET).countAgain(rootPoolOf(this.incus.instance(spec.handle())));
        } catch (IOException | RuntimeException unasked) {
            Blast.log("INCUS ROOT DISK: the pool of", spec.handle(), "was not asked to count again after its restore -",
                unasked.getMessage());
        }
    }

    /** @return the guest's pool as a swap asks it where root figures were not read ({@link GuestSwap.PoolCount}) */
    private GuestSwap.@NonNull PoolCount poolCount(@NonNull String pool) {
        return () -> {
            try {
                return new IncusRootDiskCount(this.incus, this.runtime.serverName(), ProgressSink.SILENT,
                    IncusRootDiskCount.BUDGET).countsAgain(pool);
            } catch (RuntimeException unasked) {
                Blast.log("INCUS ROOT DISK: the pool", pool, "was not asked whether it counts -", unasked.getMessage());
                return false;
            }
        };
    }

    /**
     * @return the root size the daemon's snapshot holds, which its restore brings back; null where it holds none
     * @throws IOException when the daemon cannot be asked or holds no such snapshot
     */
    @Nullable Integer snapshotRootDiskGb(@NonNull InstanceSpec spec, @NonNull String snapshotName) throws IOException {
        return IncusDeviceLane.rootSizeOf(this.incus.snapshot(spec.handle(), snapshotName));
    }

    void deleteSnapshot(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException {
        IncusClient.removed(() -> this.incus.deleteSnapshot(spec.handle(), snapshotName));
    }

    long exportBackup(@NonNull InstanceSpec spec, @NonNull Path destination, long maxBytes,
                      boolean withSnapshots) throws IOException {
        return exportThroughTemporary(spec.handle(),
            backupName -> this.incus.createBackup(spec.handle(), backupName, !withSnapshots),
            backupName -> this.incus.exportBackup(spec.handle(), backupName, destination, maxBytes),
            backupName -> this.incus.deleteBackup(spec.handle(), backupName));
    }

    /**
     * @return what the instance's root volume holds at most once exported: what it takes on its pool's filesystem
     *         ({@link IncusStores#instanceVolumeBytes}), never less than the daemon's usage; the usage alone where the
     *         pool keeps no folder of it or the server's shell cannot measure it (said in the log), null when neither
     *         reads
     */
    private @Nullable Long rootBytes(@NonNull String handle) throws IOException {
        Long used = null;
        if (this.incus.instanceState(handle).get("disk") instanceof Map<?, ?> disks
                && disks.get("root") instanceof Map<?, ?> root && root.get("usage") instanceof Number usage) {
            used = usage.longValue();
        }
        Long onHost = null;
        try {
            String pool = IncusDeviceLane.poolOf(this.incus.instance(handle), "root");
            onHost = IncusStores.instanceVolumeBytes(this.runtime.serverName(), pool != null ? pool
                : IncusDefinitions.managedPoolName(this.incus), handle, this.type == IncusWorkloadType.VIRTUAL_MACHINE);
        } catch (IOException unmeasured) {
            Blast.log("INCUS: the root volume of", handle, "was not measured on its server; its export is judged by"
                + " the daemon's usage -", unmeasured.getMessage());
        }
        if (used == null || onHost == null) {
            return onHost != null ? onHost : used;
        }
        return Math.max(used, onHost);
    }

    /**
     * @return what exporting the instance and every data disk it attaches writes, as measured now; null when the
     *         use of one of them reads not
     */
    @Nullable Long exportBytes(@NonNull InstanceSpec spec) throws IOException {
        Long total = rootBytes(spec.handle());
        for (DataDisk disk : dataDisks(this.incus.instance(spec.handle()))) {
            Long used = this.incus.customVolumeUsedBytes(disk.pool(), disk.volume());
            if (total == null || used == null) {
                return null;
            }
            total = Math.addExact(total, used);
        }
        return total;
    }

    /**
     * Judges the backups store once for a whole export of the instance and its data disks: each is written there as
     * a temporary object and removed before the next is, so the store must hold the largest of them beside its
     * reserve. A data disk whose use reads not counts its declared size; a root volume whose use reads not counts
     * nothing, judged against the reserve alone.
     *
     * @param what the app exported, in words
     * @return the warning to tell once when the store lies on the control database's filesystem, else null
     * @throws IOException a refusal in the words of {@code export_store_no_room}, or when the daemon or the server's
     *                     shell cannot be asked
     */
    @Nullable Microcopy judgeExportRoom(@NonNull InstanceSpec spec, @NonNull Microcopy what) throws IOException {
        Long root = rootBytes(spec.handle());
        if (root == null) {
            Blast.log("INCUS: no root volume use read for", spec.handle(), "- its export is judged against the"
                + " reserve alone");
        }
        long largest = root == null ? 0 : root;
        for (DataDisk disk : dataDisks(this.incus.instance(spec.handle()))) {
            Long used = this.incus.customVolumeUsedBytes(disk.pool(), disk.volume());
            Map<String, Object> definition = used != null ? null : this.incus.customVolume(disk.pool(), disk.volume());
            Integer sizeGb = definition != null && definition.get("config") instanceof Map<?, ?> config
                ? IncusDefinitions.parseSizeGb(config.get("size")) : null;
            long bytes = used != null ? used : sizeGb != null ? NativeSnapshotSupport.ExportedDisk.claimedBytes(sizeGb)
                : 0;
            largest = Math.max(largest, bytes);
        }
        String server = this.runtime.serverName();
        long need = largest;
        return IncusStores.sharing(server, () -> {
            IncusStores.Store store = IncusStores.requireExportRoom(server, this.incus, need, what);
            return store == null || server == null ? null : IncusStores.stagingWarning(server, store, what);
        });
    }

    /**
     * Export the volume behind each data disk the definition attaches (the classification
     * {@link IncusDeviceLane#importedDevices} reads back), files named by position so no device name reaches a path.
     */
    @NonNull List<NativeSnapshotSupport.ExportedDisk> exportDisks(@NonNull InstanceSpec spec, @NonNull Path directory,
                                                                  long maxBytes) throws IOException {
        Map<String, Object> instance = this.incus.instance(spec.handle());
        List<NativeSnapshotSupport.ExportedDisk> exported = new ArrayList<>();
        for (DataDisk disk : dataDisks(instance)) {
            String volume = disk.volume();
            String pool = disk.pool();
            Map<String, Object> definition = this.incus.customVolume(pool, volume);
            if (definition == null) {
                throw new IOException("Data disk '" + disk.device() + "' of '" + spec.handle() + "' names volume '"
                    + volume + "', which pool '" + pool + "' does not hold");
            }
            Integer sizeGb = definition.get("config") instanceof Map<?, ?> config
                ? IncusDefinitions.parseSizeGb(config.get("size")) : null;
            if (sizeGb == null || sizeGb <= 0) {
                throw new IOException("Data disk '" + disk.device() + "' (volume '" + volume + "') declares no size,"
                    + " so a restore could not claim it on its host; give the volume a size");
            }
            Path file = directory.resolve("disk-" + (exported.size() + 1) + ".tar");
            long size = exportThroughTemporary(volume,
                backupName -> this.incus.createVolumeBackup(pool, volume, backupName),
                backupName -> this.incus.exportVolumeBackup(pool, volume, backupName, file, maxBytes),
                backupName -> this.incus.deleteVolumeBackup(pool, volume, backupName));
            exported.add(new NativeSnapshotSupport.ExportedDisk(disk.device(), file, size, sizeGb));
        }
        return exported;
    }

    /**
     * One data disk a definition attaches: its device, the custom volume behind it, that volume's pool and the
     * device's own keys.
     */
    private record DataDisk(@NonNull String device, @NonNull String pool, @NonNull String volume,
                            @NonNull Map<String, Object> definition) {
    }

    /**
     * The data disks of an instance object, in definition order: the classification {@link
     * IncusDeviceLane#importedDevices} reads back, each in its named pool or the managed one.
     */
    private @NonNull List<DataDisk> dataDisks(@NonNull Map<String, Object> instance) throws IOException {
        List<DataDisk> disks = new ArrayList<>();
        Map<?, ?> devices = instance.get("devices") instanceof Map<?, ?> map ? map : Map.of();
        for (NativeSnapshotSupport.ImportedDevice device : IncusDeviceLane.importedDevices(instance)) {
            if (device.type() != DeviceType.DISK || device.source() == null) {
                continue;
            }
            String named = IncusDeviceLane.poolOf(instance, device.name());
            Map<String, Object> definition = new LinkedHashMap<>();
            if (devices.get(device.name()) instanceof Map<?, ?> keys) {
                keys.forEach((key, value) -> definition.put(String.valueOf(key), value));
            }
            disks.add(new DataDisk(device.name(), named != null ? named : IncusDefinitions.managedPoolName(this.incus),
                device.source(), definition));
        }
        return disks;
    }

    /** One call against a named daemon-side backup object. */
    @FunctionalInterface
    private interface BackupStep<T> {
        T apply(@NonNull String backupName) throws IOException;
    }

    /** A step that answers nothing. */
    @FunctionalInterface
    private interface BackupAction {
        void run(@NonNull String backupName) throws IOException;
    }

    /**
     * Create a daemon-side backup object, stream its export, and remove it whatever happened: the object is a
     * TEMPORARY (the export tarball is the artifact), and leaving it behind would silently fill the pool. The object
     * is written into the backups store first and held there ({@link IncusStores#sharing}); the store's room was
     * judged once for the whole export ({@link #judgeExportRoom}), before its row began.
     *
     * @return the exported size in bytes
     */
    private long exportThroughTemporary(@NonNull String subject, @NonNull BackupAction create,
                                        @NonNull BackupStep<Long> export, @NonNull BackupAction delete)
            throws IOException {
        return IncusStores.sharing(this.runtime.serverName(), () -> {
            String backupName = "hib-" + Now.millis();
            create.run(backupName);
            try {
                return export.apply(backupName);
            } finally {
                try {
                    delete.run(backupName);
                } catch (IOException cleanupFailed) {
                    Blast.log("INCUS: could not remove temporary backup object", backupName,
                        "of", subject, ":", cleanupFailed.getMessage());
                }
            }
        });
    }

    @NonNull List<NativeSnapshotSupport.ImportedDevice> importBackup(@NonNull InstanceSpec spec,
                                                                     @NonNull Path archive,
                                                                     @NonNull Map<String, Path> disks,
                                                                     boolean extraNics,
                                                                     LandingSupport.@NonNull Made made)
            throws IOException {
        // AIDEV-NOTE: the controller's shared objects are ensured BEFORE the import, on THIS
        // daemon, through the runtime's one ensure. The archive carries the source's device
        // config: its eth0 names this controller's isolation ACL (`security.acls`) and an
        // extra NIC names its `hhx-<token>` bridge, and the daemon validates every device
        // while creating the instance record, so a destination that has never placed one of
        // our workloads (or released them with its last instance) refused the whole import:
        // `Network ACL "hohenheim-<token>-isolation" does not exist` (F1, cold migration
        // daystrom -> nightstrom, 2026-08-29) and `Failed to load network "hhx-<token>"`
        // (restore of a VM with an extra NIC, round r2o). This is the SAME ensure create and
        // attach use (conditional write, verified read-back), never a copy of the source's
        // objects -- and doing it here is strictly safer than after the import: a conditional
        // UPDATE of a stale ACL retriggers every referencing NIC, and before the import the
        // clone that could carry a duplicate MAC does not exist yet.
        this.runtime.ensureSharedObjects(extraNics);
        importWithDisks(spec, archive, disks, made);
        // Re-identification is part of the import contract: the tarball carries the
        // SOURCE instance's user.* labels (until they are replaced the import is
        // attributed to the wrong record -- a crash inside the window leaves an
        // instance the NEW record's next deploy refuses as foreign, visible operator
        // cleanup, never silent adoption) AND the source's volatile NIC MACs, which
        // the daemon refuses beside the still-running source ("MAC address already
        // defined on another NIC"). Dropping the hwaddr keys makes the daemon mint
        // fresh ones at start.
        Map<String, Object> existing = this.incus.instance(spec.handle());
        boolean carriedMacs = existing.get("config") instanceof Map<?, ?> current
            && current.keySet().stream().map(String::valueOf).anyMatch(IncusDefinitions::isVolatileMac);
        IncusClient.DefinitionEdit reidentify = (config, devices) -> {
            config.keySet().removeIf(IncusDefinitions::isVolatileMac);
            spec.ownerLabels().forEach((key, value) -> config.put(USER_PREFIX + key, value));
        };
        // AIDEV-NOTE: the MAC strip is its OWN write, BEFORE the post-import
        // ensureIsolationAcl, and the order is load-bearing. Between import and the
        // strip the clone and its source share a MAC at the daemon, and ANY ACL write in
        // that window makes the daemon re-trigger every referencing NIC and fail 409 on
        // the duplicate (observed live on the source instance, not the clone). This
        // write touches only the clone's own definition -- devices unchanged -- so it
        // cannot trip over other instances.
        if (carriedMacs) {
            this.incus.editInstance(spec.handle(), reidentify);
        }
        // An imported instance re-joins the fleet's isolation exactly like a fresh one:
        // its NIC gets the verified ACL override, so a backup made before isolation
        // existed cannot land an unisolated container. The pre-import ensure above
        // already converged the ACL, so this call writes nothing and is the read-back
        // VERIFICATION that the daemon still carries every tenant-range reject.
        this.policy.ensureIsolationAcl();
        // eth0 and the proxies are rewritten as a converge writes them: the pin the import override placed on this
        // bridge is kept, and every proxy connects to it (the export's proxies still name the source's address).
        this.incus.editInstance(spec.handle(), (config, devices) -> {
            reidentify.apply(config, devices);
            IncusDefinitions.stampNetworkMode(spec, config);
            this.runtime.applyNetworkDevices(spec, config, devices);
            // A device of the server the backup's machine held stays with its holder: the new app starts without it.
            IncusDeviceLane.dropServerDevices(devices);
        });
        this.runtime.verifyIsolated(spec);
        // Read off the SAME definition the import landed (the edits above touch config, network devices and the
        // server's devices only, which the rows never take: DeviceType.keptByCopy).
        return IncusDeviceLane.importedDevices(existing);
    }

    /**
     * Land each disk as a new volume of {@code spec}'s device-volume naming, attributed to {@code spec}, then import
     * the instance with those devices pointed at them and its host-directory devices at {@code spec}'s own
     * directories; each noted in {@code made} before it is asked for, and a failure takes back every volume this call
     * landed.
     * AIDEV-NOTE: the volumes land FIRST because the daemon validates every device while it creates the imported
     * instance: a disk still naming the source's volume fails the import on a host without it ("Storage volume not
     * found"), and on the source's own host it would share the source's disk. A host-directory device is the same
     * hazard one level down: the export names the SOURCE record's directory, so it is re-pointed through the one
     * derivation create uses ({@link IncusDefinitions#bindDevices}); the caller has restored the directories.
     */
    private void importWithDisks(@NonNull InstanceSpec spec, @NonNull Path archive, @NonNull Map<String, Path> disks,
                                 LandingSupport.@NonNull Made made) throws IOException {
        // The archive is taken into the backups store first, which no move may start under.
        IncusStores.sharing(this.runtime.serverName(), () -> {
            importHeld(spec, archive, disks, made);
            return null;
        });
    }

    /** {@link #importWithDisks}, its server's stores held. */
    private void importHeld(@NonNull InstanceSpec spec, @NonNull Path archive, @NonNull Map<String, Path> disks,
                            LandingSupport.@NonNull Made made) throws IOException {
        // The pool and its room for the root disk and every data disk landing are judged before anything lands, as a
        // create's are.
        this.runtime.requirePlaceable(spec, disks.keySet());
        String pool = disks.isEmpty() ? null : IncusPools.poolFor(this.incus, spec.storagePool());
        List<String> landed = new ArrayList<>();
        // An import lands only under names nothing holds: what held one before is no part of it, never noted.
        if (IncusClient.found(() -> this.incus.instance(spec.handle()))) {
            throw new IOException("Instance '" + spec.handle() + "' already exists at the server and was left as it"
                + " is; a restore lands only as a new one");
        }
        Map<String, Map<String, String>> repoint = new LinkedHashMap<>();
        try {
            for (Map.Entry<String, Path> disk : disks.entrySet()) {
                String volume = IncusInstanceRuntime.volumeNameOf(spec, disk.getKey());
                if (this.incus.customVolume(pool, volume) != null) {
                    throw new IOException("Volume '" + volume + "' already exists on pool '" + pool
                        + "' and was left as it is; a restore lands a data disk only on a volume it creates");
                }
                LandingSupport.MadeVolume madeVolume = new LandingSupport.MadeVolume(pool, volume);
                making(() -> made.volume(madeVolume), () -> made.notVolume(madeVolume),
                    () -> this.incus.importVolumeBackup(pool, volume, disk.getValue()));
                landed.add(volume);
                attribute(spec, pool, volume);
                repoint.put(disk.getKey(), Map.of("pool", pool, "source", volume));
            }
            // eth0's pinned address is the one key the daemon validates against THIS host at import (its bridge
            // subnet); a proxy's connect is checked only at start, and an override naming a device the export does
            // not carry refuses the whole import, so the proxies are rewritten after it instead.
            repoint.put(IncusNetworkPolicy.NIC, this.runtime.importedNic(spec));
            IncusDefinitions.bindDevices(spec).forEach((device, definition) -> {
                if (definition instanceof Map<?, ?> bind && bind.get("source") instanceof String source) {
                    repoint.put(device, Map.of("source", source));
                }
            });
            making(() -> made.workload(spec.handle()), () -> made.notWorkload(spec.handle()),
                () -> this.incus.importInstance(archive, spec.handle(), repoint, spec.storagePool()));
        } catch (IOException | RuntimeException failed) {
            for (String volume : landed) {
                try {
                    this.incus.deleteCustomVolume(pool, volume);
                } catch (IOException cleanupFailed) {
                    failed.addSuppressed(cleanupFailed);
                }
            }
            throw failed;
        }
    }

    /** Replace the owner labels an imported volume carried from its source with {@code spec}'s, read back. */
    private void attribute(@NonNull InstanceSpec spec, @NonNull String pool, @NonNull String volume)
            throws IOException {
        Map<String, Object> imported = this.incus.customVolume(pool, volume);
        Map<String, Object> config = new LinkedHashMap<>();
        if (imported != null && imported.get("config") instanceof Map<?, ?> current) {
            current.forEach((key, value) -> config.put(String.valueOf(key), value));
        }
        spec.ownerLabels().forEach((key, value) -> config.put(USER_PREFIX + key, value));
        this.incus.updateCustomVolume(pool, volume, Map.of("config", config));
        Map<String, Object> readBack = this.incus.customVolume(pool, volume);
        if (readBack == null) {
            throw new IOException("Imported volume '" + volume + "' is gone from pool '" + pool + "'");
        }
        IncusDeviceLane.requireOwnedVolume(spec, volume, readBack);
    }

    /**
     * Asks the daemon to make one object under a name found free, noted before the request; a request it refuses as
     * already existing made nothing, so its note is withdrawn ({@link LandingSupport}).
     */
    private static void making(@NonNull Runnable note, @NonNull Runnable withdraw, IncusClient.@NonNull Call request)
            throws IOException {
        note.run();
        try {
            request.run();
        } catch (IncusClient.ApiException refused) {
            if (refused.isAlreadyExists()) {
                withdraw.run();
            }
            throw refused;
        }
    }

    /** The file a system container's identity lives in, emptied in a copy so it makes its own at first boot. */
    private static final String MACHINE_ID = "/etc/machine-id";

    void keepWayBack(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        this.incus.createSnapshot(spec.handle(), name);
        try {
            for (DataDisk disk : dataDisks(this.incus.instance(spec.handle()))) {
                this.incus.createVolumeSnapshot(disk.pool(), disk.volume(), name);
            }
        } catch (IOException | RuntimeException failed) {
            try {
                forgetWayBack(spec, name);
            } catch (IOException cleanupFailed) {
                failed.addSuppressed(cleanupFailed);
            }
            throw failed;
        }
    }

    /**
     * Put the workload back as the way back kept it: its machine with its definition, then every data disk that way
     * back holds; what was never kept is left as it is, and a stand-in a cut-off replace noted is taken back by its
     * notes ({@link LandingSupport#takeBack}), never by its name.
     * AIDEV-NOTE: the way back is kept whole before a replace begins (keepWayBack, then replaceFromBackup), so a piece
     * of it that is missing means the keeping itself was cut off and nothing of the workload was replaced yet: without
     * the machine's snapshot nothing is restored, and a disk without one keeps what it holds, which is what it held.
     * Root and data disks never end up from different moments. The refresh that replaces the machine keeps the
     * workload's own snapshots (proven by IncusSnapshotBackupLiveTest step 12 on Incus 7.3, btrfs), and this way back
     * stands on that. Where the keeping stood whole (InstanceSnapshots journals it), the restore asks for the way
     * back by name first ({@link #wayBackMissing}) and never comes here without it.
     * AIDEV-NOTE: the way back is not converged to the rows as a snapshot's restore is: it was kept by the same
     * restore under the app's claim a moment before, so it brings back exactly the devices the machine held when that
     * restore began; a device without a row it holds was there before and is kept, as a deploy keeps one.
     */
    void returnTo(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        boolean kept = IncusClient.found(() -> this.incus.snapshot(spec.handle(), name));
        if (kept) {
            // A failed start leaves the daemon's own lock holding the instance for a moment: the restore waits it
            // out. The machine first: its snapshot holds the definition as it was, so the disks are read off that
            // one, never off a definition a cut-off replace left naming the stand-in's volumes.
            this.incus.whenIdle(Duration.ofMinutes(1), () -> this.incus.restoreSnapshot(spec.handle(), name));
            returnDisks(spec, name);
        }
    }

    /**
     * {@link NativeSnapshotSupport#wayBackMissing}: the disks are read off the machine's snapshot, never off a
     * definition a refresh may have left naming the stand-in's volumes.
     */
    @NonNull List<String> wayBackMissing(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        List<Map<String, Object>> machine = new ArrayList<>(1);
        if (!IncusClient.found(() -> machine.add(this.incus.snapshot(spec.handle(), name)))) {
            return List.of("the snapshot " + name + " of " + spec.handle());
        }
        List<String> missing = new ArrayList<>();
        for (DataDisk disk : dataDisks(machine.getFirst())) {
            if (!this.incus.volumeSnapshotExists(disk.pool(), disk.volume(), name)) {
                missing.add("the snapshot " + name + " of data disk " + disk.volume() + " in pool " + disk.pool());
            }
        }
        return missing;
    }

    /**
     * {@link #returnTo} for a system container a swap by subvolume may have exchanged: its old subvolume, the one the
     * way back was taken of, exchanged back by the helper (GuestSwap#back) instead of Incus restoring the way back,
     * then each data disk as {@link #returnTo} puts it back. A helper too old for that restores the way back.
     */
    void returnSwapped(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        boolean kept = IncusClient.found(() -> this.incus.snapshot(spec.handle(), name));
        if (!kept) {
            // The aside is noted only once the way back stands: without it, which subvolume is the container's own
            // is not established, and what lies aside may be the only copy of it.
            throw new IOException("The way back " + name + " of " + spec.handle() + " is gone: whether "
                + spec.handle() + " holds its own subvolume is not established");
        }
        // AIDEV-NOTE: measured on Daystrom 2026-12-20 (Incus 7.3): a container whose start failed (its init gone) is
        // said Running by its record a moment later and its state cannot be read ("Invalid PID -1") until it is
        // stopped by force, so the helper, which exchanges only a stopped container, would refuse it (run 348).
        this.incus.whenIdle(Duration.ofMinutes(1), () -> this.runtime.stop(spec.handle(), 10));
        if (GuestSwap.back(this.runtime.serverName(), spec.handle(), rootPoolOf(this.incus.instance(spec.handle())),
                name)) {
            returnDisks(spec, name);
        } else {
            returnTo(spec, name);
        }
        countPoolAgain(spec);
    }

    /** Restores each data disk the workload's definition attaches from its snapshot {@code name}, where one stands. */
    private void returnDisks(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        for (DataDisk disk : dataDisks(this.incus.instance(spec.handle()))) {
            if (this.incus.volumeSnapshotExists(disk.pool(), disk.volume(), name)) {
                this.incus.restoreVolumeSnapshot(disk.pool(), disk.volume(), name);
            }
        }
    }

    void forgetWayBack(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        for (DataDisk disk : dataDisks(this.incus.instance(spec.handle()))) {
            IncusClient.removed(() -> this.incus.deleteVolumeSnapshot(disk.pool(), disk.volume(), name));
        }
        deleteSnapshot(spec, name);
    }

    /**
     * @return the guest's kind, its root pool and each data disk's pool with their drivers, its idmap as read now, and
     *         for a machine its disks' sizes and the firmware and TPM state files its folder keeps
     */
    NativeSnapshotSupport.@NonNull GuestFacts guestFacts(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> instance = this.incus.instance(spec.handle());
        String pool = rootPoolOf(instance);
        Map<?, ?> config = instance.get("config") instanceof Map<?, ?> map ? map : Map.of();
        Object idmap = config.get("volatile.last_state.idmap");
        Map<String, String> diskPools = new LinkedHashMap<>();
        List<DataDisk> dataDisks = dataDisks(instance);
        for (DataDisk disk : dataDisks) {
            if (!diskPools.containsKey(disk.pool())) {
                diskPools.put(disk.pool(), IncusPools.driverOf(this.incus, disk.pool()));
            }
        }
        boolean machine = this.type == IncusWorkloadType.VIRTUAL_MACHINE;
        List<NativeSnapshotSupport.SizedDisk> disks = new ArrayList<>();
        List<String> stateFiles = new ArrayList<>();
        if (machine) {
            Long root = this.incus.volumeTotalBytes(pool, this.type.apiType(), spec.handle());
            if (root == null && instance.get("devices") instanceof Map<?, ?> devices
                    && devices.get(IncusDefinitions.ROOT_DEVICE) instanceof Map<?, ?> rootDevice
                    && rootDevice.get("size") != null) {
                root = IncusDefinitions.parseSizeBytes(String.valueOf(rootDevice.get("size")).trim());
            }
            disks.add(new NativeSnapshotSupport.SizedDisk(IncusDefinitions.ROOT_DEVICE, root));
            for (DataDisk disk : dataDisks) {
                Map<String, Object> definition = this.incus.customVolume(disk.pool(), disk.volume());
                Object size = definition != null && definition.get("config") instanceof Map<?, ?> volume
                    ? volume.get("size") : null;
                disks.add(new NativeSnapshotSupport.SizedDisk(disk.device(), size == null ? null
                    : IncusDefinitions.parseSizeBytes(String.valueOf(size).trim())));
            }
            // AIDEV-NOTE: measured on Daystrom (Incus 7.3, btrfs, 2026-12-19): the daemon writes a VM's firmware
            // variables (OVMF_VARS*.fd, qemu.nvram links to it) and each TPM's swtpm state (tpm.<device>/
            // tpm2-00.permall) into the VM's own folder at its first start, and records its power state from then
            // on; a VM that never ran has neither file, nor that key. Its snapshot holds both files.
            if (config.get("volatile.last_state.power") != null) {
                stateFiles.add(FIRMWARE_VARIABLES);
                Map<?, ?> expanded = instance.get("expanded_devices") instanceof Map<?, ?> map ? map : Map.of();
                for (Map.Entry<?, ?> device : expanded.entrySet()) {
                    if (device.getValue() instanceof Map<?, ?> keys && "tpm".equals(keys.get("type"))) {
                        stateFiles.add("tpm." + device.getKey() + "/" + TPM_STATE);
                    }
                }
            }
        }
        return new NativeSnapshotSupport.GuestFacts(machine, pool, IncusPools.driverOf(this.incus, pool),
            idmap == null ? null : String.valueOf(idmap), Collections.unmodifiableMap(diskPools), List.copyOf(disks),
            List.copyOf(stateFiles));
    }

    /** A machine's firmware variables, as its daemon links them in its folder. */
    private static final String FIRMWARE_VARIABLES = NativeSnapshotSupport.FIRMWARE_VARIABLES;

    /** The file swtpm keeps a TPM 2.0's whole state in, inside the folder its daemon gives it. */
    private static final String TPM_STATE = NativeSnapshotSupport.TPM_STATE;

    /**
     * @return where the hold {@code name} of the guest and of each data disk lies on its server, computed from its
     *         definition and its daemon's folder (IncusStores), held or not
     */
    NativeSnapshotSupport.@NonNull BackupHold backupHoldOf(@NonNull InstanceSpec spec, @NonNull String name)
            throws IOException {
        Map<String, Object> instance = this.incus.instance(spec.handle());
        String server = this.runtime.serverName();
        String guest = IncusStores.instanceSnapshotFolder(server, rootPoolOf(instance), spec.handle(),
            this.type == IncusWorkloadType.VIRTUAL_MACHINE, name);
        List<NativeSnapshotSupport.HeldDisk> disks = new ArrayList<>();
        for (DataDisk disk : dataDisks(instance)) {
            Map<String, Object> definition = this.incus.customVolume(disk.pool(), disk.volume());
            Integer sizeGb = definition != null && definition.get("config") instanceof Map<?, ?> config
                ? IncusDefinitions.parseSizeGb(config.get("size")) : null;
            disks.add(new NativeSnapshotSupport.HeldDisk(disk.device(),
                IncusStores.volumeSnapshotFolder(server, disk.pool(), disk.volume(), name), sizeGb));
        }
        return new NativeSnapshotSupport.BackupHold(guest, List.copyOf(disks));
    }

    /** @return the guest's snapshots named as a backup's hold */
    @NonNull List<String> backupHolds(@NonNull InstanceSpec spec) throws IOException {
        List<String> holds = new ArrayList<>();
        for (String name : this.incus.snapshotNames(spec.handle())) {
            if (name.startsWith(NativeSnapshotSupport.BACKUP_HOLD_PREFIX)) {
                holds.add(name);
            }
        }
        return holds;
    }

    /** @return the pool an instance object's root disk lies in, the managed one where it names none */
    private @NonNull String rootPoolOf(@NonNull Map<String, Object> instance) throws IOException {
        String pool = IncusDeviceLane.poolOf(instance, "root");
        return pool != null ? pool : IncusDefinitions.managedPoolName(this.incus);
    }

    /**
     * Land the export as a stand-in beside the stopped workload on its pool, copy it onto the workload with its
     * disks, and put the workload's own definition back; the stand-in and its volumes are noted in {@code made} before
     * each is asked for and removed again whatever happened, their notes withdrawn once they are gone.
     *
     * AIDEV-NOTE: a refresh copy replaces the target's root AND its definition, the source's volatile MAC included
     * (measured on Incus 7.3: the start then fails on a MAC "already defined on another NIC"), so the definition read
     * before is put back whole, volatile keys included; the target keeps its own snapshots through the refresh, which
     * is what the way back kept before this stands on (IncusSnapshotBackupLiveTest step 12 is the proof, Incus 7.3,
     * btrfs). That is why the swap is a refresh and never a rename of the stand-in into the workload's name: the
     * workload's snapshots (the way back, its operator's snapshots, a backup's hold) belong to the Incus instance and
     * no daemon call moves them to another one. The refresh writes the image again ({@link
     * NativeSnapshotSupport#SWAP_BLOCK}); its room is judged before the workload stops (InstanceBackups). A stand-in
     * filled from a repository beside a machine on a btrfs pool swaps by reflink instead ({@link #replaceFromStandIn},
     * GuestSwap): the same instance keeps the same snapshots, and no image is written again. The stand-in
     * lands only under names nothing holds (importWithDisks): an instance or volume at its name
     * that this replace did not note is a stranger, which refuses the replace naming it and is left as it is. A
     * stand-in an earlier replace left is in that restore's journal and was taken back by it before this one began.
     * AIDEV-NOTE: on a btrfs pool the refresh rsyncs into the target's root under the target's own limit (measured on
     * daystrom 2026-12-08), so where the size put back is below the one the backup was taken under, what the stand-in
     * holds is judged against it before the refresh starts ({@link IncusDeviceLane#requireRootHolds}): one that does
     * not fit is refused in words before anything of the workload is replaced, and the restore around this puts the
     * workload back from the way back it kept, running again where it ran and stopped where it was stopped
     * (InstanceSnapshots.replaceInPlace); the operator raises the size first.
     */
    void replaceFromBackup(@NonNull InstanceSpec spec, @NonNull Path archive, @NonNull Map<String, Path> disks,
                           boolean extraNics, LandingSupport.@NonNull Made made) throws IOException {
        Map<String, Object> before = this.incus.instance(spec.handle());
        requireAttached(spec, before, disks.keySet());
        InstanceSpec standIn = NativeSnapshotSupport.standInOf(spec);
        StandInNotes notes = new StandInNotes(made);
        Exception failed = null;
        try {
            // The first half lands the stand-in (the export imported); the second replaces from it, as a filled one.
            importBackup(standIn, archive, disks, extraNics, notes);
            replaceFrom(spec, before, standIn, disks.keySet());
        } catch (IOException | RuntimeException thrown) {
            failed = thrown;
            throw thrown;
        } finally {
            try {
                this.runtime.takeBack(notes.workload, notes.volumes);
                notes.withdraw();
            } catch (IOException | RuntimeException stuck) {
                // Its notes stay in the restore's journal: the put back or the next boot takes it back by them.
                if (failed == null) {
                    throw stuck;
                }
                failed.addSuppressed(stuck);
            }
        }
    }

    /**
     * The second half of {@link #replaceFromBackup}: the STOPPED workload replaced from a stand-in that already stands
     * landed beside it (a filled one); the stand-in is the caller's to take back by its notes. By reflink, its
     * definition, volatile keys and snapshots are never touched: only the files the archive carries are cloned in by
     * the helper (GuestSwap); by refresh, its definition is put back.
     *
     * @param devices    the data disks the stand-in carries by device name, each one the workload attaches
     * @param stateFiles the state files the archive carries, which a reflink clones beside the image
     */
    void replaceFromStandIn(@NonNull InstanceSpec spec, @NonNull String standIn, @NonNull Collection<String> devices,
                            @NonNull Collection<String> stateFiles, GuestSwap.@NonNull Way way) throws IOException {
        Map<String, Object> before = this.incus.instance(spec.handle());
        requireAttached(spec, before, devices);
        switch (way) {
            case REFLINK -> {
                if (!NativeSnapshotSupport.standInOf(spec).handle().equals(standIn)) {
                    throw new IOException("'" + standIn + "' is not the stand-in of '" + spec.handle() + "'");
                }
                Map<String, String> diskPools = new LinkedHashMap<>();
                for (DataDisk disk : dataDisks(before)) {
                    if (devices.contains(disk.device())) {
                        diskPools.put(disk.device(), disk.pool());
                    }
                }
                GuestSwap.reflink(this.runtime.serverName(), spec.handle(), rootPoolOf(before), diskPools,
                    stateFiles);
            }
            case SUBVOLUME -> {
                if (!NativeSnapshotSupport.standInOf(spec).handle().equals(standIn)) {
                    throw new IOException("'" + standIn + "' is not the stand-in of '" + spec.handle() + "'");
                }
                GuestSwap.subvolume(this.runtime.serverName(), spec.handle(), rootPoolOf(before));
            }
            case REFRESH -> replaceFrom(spec, before, spec.asStandIn(standIn), devices);
        }
    }

    /**
     * How the swap of a stand-in filled from an archive of these sizes and state files writes into {@code spec}'s
     * workload: by reflink only for a machine that passes {@link GuestSwap#refreshWhy} and whose helper says every
     * pool clones without writing and every state file is one its reflink takes; by its subvolume only for a system
     * container on a btrfs pool whose helper says its folder (and its stand-in's, once that stands) can be exchanged
     * (GuestSwap).
     *
     * @param rootBytes a machine's archived root disk size; a container's is not judged
     */
    GuestSwap.@NonNull Way swapOf(@NonNull InstanceSpec spec, long rootBytes, @NonNull Map<String, Integer> disksGb,
                                  @NonNull Collection<String> stateFiles) throws IOException {
        if (this.type == IncusWorkloadType.CONTAINER) {
            Map<String, Object> instance = this.incus.instance(spec.handle());
            String pool = rootPoolOf(instance);
            if (!IncusPools.BTRFS.equals(IncusPools.driverOf(this.incus, pool))) {
                Blast.log("GUEST SWAP: guest", spec.handle(), "swaps by refresh - pool", pool, "is not btrfs");
                return GuestSwap.Way.REFRESH;
            }
            return GuestSwap.probe(this.runtime.serverName(), spec.handle(), pool, Map.of(), List.of(),
                GuestSwap.Way.SUBVOLUME, declaresRootSize(instance), poolCount(pool));
        }
        if (this.type != IncusWorkloadType.VIRTUAL_MACHINE) {
            return GuestSwap.Way.REFRESH;
        }
        Map<String, Object> instance = this.incus.instance(spec.handle());
        String pool = rootPoolOf(instance);
        Long root = GuestSwap.sizeOf(spec.handle(), "root disk",
            () -> this.incus.volumeTotalBytes(pool, this.type.apiType(), spec.handle()));
        String standInPool = disksGb.isEmpty() ? pool : IncusPools.poolFor(this.incus, spec.storagePool());
        Map<String, GuestSwap.HeldDisk> attached = new LinkedHashMap<>();
        for (DataDisk disk : dataDisks(instance)) {
            if (!disksGb.containsKey(disk.device())) {
                continue;
            }
            Long bytes = GuestSwap.sizeOf(spec.handle(), "data disk " + disk.device(), () -> {
                Map<String, Object> volume = this.incus.customVolume(disk.pool(), disk.volume());
                Object size = volume != null && volume.get("config") instanceof Map<?, ?> config ? config.get("size")
                    : null;
                return size == null ? null : IncusDefinitions.parseSizeBytes(String.valueOf(size).trim());
            });
            attached.put(disk.device(), new GuestSwap.HeldDisk(disk.pool(),
                disk.volume().equals(IncusInstanceRuntime.volumeNameOf(spec, disk.device())), bytes));
        }
        String why = GuestSwap.refreshWhy(IncusPools.snapshotIsFolder(IncusPools.driverOf(this.incus, pool)), root,
            rootBytes, disksGb, attached, standInPool);
        if (why != null) {
            Blast.log("GUEST SWAP: guest", spec.handle(), "swaps by refresh -", why);
            return GuestSwap.Way.REFRESH;
        }
        Map<String, String> diskPools = new LinkedHashMap<>();
        disksGb.keySet().forEach(device -> diskPools.put(device, attached.get(device).pool()));
        return GuestSwap.probe(this.runtime.serverName(), spec.handle(), pool, diskPools, stateFiles,
            GuestSwap.Way.REFLINK, false, poolCount(pool));
    }

    /** Removes the old subvolume a swap by subvolume left aside of the container {@code handle} (GuestSwap#drop). */
    void dropSwapAside(@NonNull String handle) throws IOException {
        GuestSwap.drop(this.runtime.serverName(), handle, rootPoolOf(this.incus.instance(handle)));
    }

    /**
     * What the refresh of {@code spec}'s system container from its filled stand-in writes, measured by its server's
     * helper on the pool its root lies in, judged against its root size limit on btrfs ({@link GuestSwap#measured});
     * null where it was not measured.
     */
    @Nullable Long refreshBytes(@NonNull InstanceSpec spec) throws IOException {
        if (this.type != IncusWorkloadType.CONTAINER) {
            throw new IOException("'" + spec.handle() + "' is no system container: only a container's refresh is"
                + " measured by its files");
        }
        Map<String, Object> instance = this.incus.instance(spec.handle());
        String pool = rootPoolOf(instance);
        return GuestSwap.refreshBytes(this.runtime.serverName(), spec.handle(), pool, IncusPools.BTRFS.equals(
            IncusPools.driverOf(this.incus, pool)), declaresRootSize(instance), poolCount(pool));
    }

    /**
     * @return whether the instance's expanded root device declares a {@code size}, its profiles' included: the root
     *         size limit Incus sets on a btrfs subvolume; an answer naming no root device is taken as one that does
     */
    private static boolean declaresRootSize(@NonNull Map<String, Object> instance) {
        if (!(instance.get("expanded_devices") instanceof Map<?, ?> devices)
                || !(devices.get(IncusDefinitions.ROOT_DEVICE) instanceof Map<?, ?> root)) {
            return true;
        }
        return root.get("size") != null && !String.valueOf(root.get("size")).isBlank();
    }

    /**
     * Make a system container or a virtual machine EMPTY and stopped under {@code spec}, noted in {@code made} before
     * each part is asked for: a guest a repository's archive fills ({@link NativeSnapshotSupport#createEmpty}).
     *
     * AIDEV-NOTE: the same create body a deploy's create sends (IncusInstanceRuntime.emptyDefinition), its source
     * {@code none}: the daemon makes the root volume at its size on its pool (a container's with an empty
     * {@code rootfs}, a machine's a sparse {@code root.img} beside {@code backup.yaml}, no firmware variables or TPM
     * state until its first start: measured on Daystrom 2026-12-19, Incus 7.3), and sets the idmap a container will
     * start under. A machine's data disks are made first, each a new block volume under a name nothing holds,
     * attached in the create body, so the machine never exists without them.
     */
    void createEmpty(@NonNull InstanceSpec spec, LandingSupport.@NonNull Made made) throws IOException {
        boolean machine = this.type == IncusWorkloadType.VIRTUAL_MACHINE;
        if (!machine && this.type != IncusWorkloadType.CONTAINER) {
            throw new IOException("REFUSED to make '" + spec.handle() + "' empty: only a system container or a"
                + " virtual machine is filled from a repository's archive");
        }
        Map<String, Integer> disks = machine ? spec.dataDisksGb() : Map.of();
        this.runtime.ensureSharedObjects(false);
        this.runtime.requirePlaceable(spec, disks.keySet());
        if (IncusClient.found(() -> this.incus.instance(spec.handle()))) {
            throw new IOException("Instance '" + spec.handle() + "' already exists at the server and was left as it"
                + " is; a restore lands only as a new one");
        }
        Map<String, Object> definition = this.runtime.emptyDefinition(spec);
        if (!disks.isEmpty()) {
            String pool = IncusPools.poolFor(this.incus, spec.storagePool());
            @SuppressWarnings("unchecked")
            Map<String, Object> devices = (Map<String, Object>) definition.get("devices");
            for (Map.Entry<String, Integer> disk : disks.entrySet()) {
                String volume = IncusInstanceRuntime.volumeNameOf(spec, disk.getKey());
                if (this.incus.customVolume(pool, volume) != null) {
                    throw new IOException("Volume '" + volume + "' already exists on pool '" + pool
                        + "' and was left as it is; a restore fills a data disk only on a volume it creates");
                }
                LandingSupport.MadeVolume madeVolume = new LandingSupport.MadeVolume(pool, volume);
                making(() -> made.volume(madeVolume), () -> made.notVolume(madeVolume),
                    () -> this.incus.createCustomVolume(pool, IncusDeviceLane.blockVolume(spec, volume,
                        disk.getValue())));
                devices.put(disk.getKey(), IncusDeviceLane.diskDevice(spec, pool, volume));
            }
        }
        making(() -> made.workload(spec.handle()), () -> made.notWorkload(spec.handle()),
            () -> this.incus.createInstance(definition));
        this.runtime.verifyIsolated(spec);
    }

    /**
     * @return the guest's own folder on its server, whether its daemon says it is stopped now, and for a machine
     *         each data disk's volume folder and its TPM devices, all from its definition
     */
    NativeSnapshotSupport.@NonNull GuestFolder guestFolder(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> instance = this.incus.instance(spec.handle());
        String pool = rootPoolOf(instance);
        String driver = IncusPools.driverOf(this.incus, pool);
        boolean machine = this.type == IncusWorkloadType.VIRTUAL_MACHINE;
        if (!machine && this.type != IncusWorkloadType.CONTAINER || !IncusPools.snapshotIsFolder(driver)) {
            throw new IOException("'" + spec.handle() + "' lies in the storage pool " + pool + " (" + driver
                + "), which keeps no guest as a folder a helper can fill");
        }
        String server = this.runtime.serverName();
        boolean stopped = "Stopped".equals(instance.get("status"));
        String folder = IncusStores.instanceFolder(server, pool, spec.handle(), machine);
        if (!machine) {
            return NativeSnapshotSupport.GuestFolder.container(folder, stopped);
        }
        Map<String, String> disks = new LinkedHashMap<>();
        Map<String, String> diskPools = new LinkedHashMap<>();
        for (DataDisk disk : dataDisks(instance)) {
            String diskDriver = IncusPools.driverOf(this.incus, disk.pool());
            if (!IncusPools.snapshotIsFolder(diskDriver)) {
                throw new IOException("Data disk '" + disk.device() + "' of '" + spec.handle() + "' lies in the"
                    + " storage pool " + disk.pool() + " (" + diskDriver + "), which keeps no volume as a folder");
            }
            disks.put(disk.device(), IncusStores.volumeFolder(server, disk.pool(), disk.volume()));
            diskPools.put(disk.device(), disk.pool());
        }
        List<String> tpms = new ArrayList<>();
        Map<?, ?> expanded = instance.get("expanded_devices") instanceof Map<?, ?> map ? map : Map.of();
        for (Map.Entry<?, ?> device : expanded.entrySet()) {
            if (device.getValue() instanceof Map<?, ?> keys && "tpm".equals(keys.get("type"))) {
                tpms.add(String.valueOf(device.getKey()));
            }
        }
        return new NativeSnapshotSupport.GuestFolder(folder, stopped, Collections.unmodifiableMap(disks),
            List.copyOf(tpms), Collections.unmodifiableMap(diskPools));
    }

    /** @throws IOException naming a data disk the stand-in carries that the workload no longer attaches */
    private void requireAttached(@NonNull InstanceSpec spec, @NonNull Map<String, Object> before,
                                 @NonNull Collection<String> devices) throws IOException {
        Set<String> attached = new HashSet<>();
        dataDisks(before).forEach(disk -> attached.add(disk.device()));
        for (String device : devices) {
            if (!attached.contains(device)) {
                throw new IOException("The backup carries data disk '" + device + "', which '" + spec.handle()
                    + "' no longer attaches");
            }
        }
    }

    /** Copies the landed stand-in onto the workload with its disks and puts the workload's definition back. */
    private void replaceFrom(@NonNull InstanceSpec spec, @NonNull Map<String, Object> before,
                             @NonNull InstanceSpec standIn, @NonNull Collection<String> devices) throws IOException {
        Map<String, DataDisk> attached = new LinkedHashMap<>();
        dataDisks(before).forEach(disk -> attached.put(disk.device(), disk));
        // Before anything of the workload is replaced: where the size the definition put back below keeps is
        // smaller than the backup's, it must hold what the stand-in holds, or the refresh would fill the root to
        // its limit and fail half-way.
        this.runtime.requireRootHolds(spec, before, standIn.handle());
        this.incus.copyInstance(standIn.handle(), spec.handle(), true, Map.of(), Map.of());
        String standInPool = IncusPools.poolFor(this.incus, standIn.storagePool());
        for (String device : devices) {
            DataDisk target = attached.get(device);
            this.incus.copyCustomVolume(target.pool(), standInPool,
                IncusInstanceRuntime.volumeNameOf(standIn, device), target.volume(), true);
            attribute(spec, target.pool(), target.volume());
        }
        this.incus.putDefinition(spec.handle(), before);
    }

    /** What an in-place restore's stand-in made, noted in the restore's own notes as it is made. */
    private static final class StandInNotes implements LandingSupport.Made {

        private final LandingSupport.@NonNull Made made;
        private @Nullable String workload;
        private final @NonNull List<LandingSupport.MadeVolume> volumes = new ArrayList<>();

        private StandInNotes(LandingSupport.@NonNull Made made) {
            this.made = made;
        }

        @Override
        public void workload(@NonNull String handle) {
            this.made.workload(handle);
            this.workload = handle;
        }

        @Override
        public void volume(LandingSupport.@NonNull MadeVolume volume) {
            this.made.volume(volume);
            this.volumes.add(volume);
        }

        @Override
        public void notWorkload(@NonNull String handle) {
            this.made.notWorkload(handle);
            this.workload = null;
        }

        @Override
        public void notVolume(LandingSupport.@NonNull MadeVolume volume) {
            this.made.notVolume(volume);
            this.volumes.remove(volume);
        }

        /** Withdraws every note once what it names is gone. */
        void withdraw() {
            if (this.workload != null) {
                this.notWorkload(this.workload);
            }
            for (LandingSupport.MadeVolume volume : List.copyOf(this.volumes)) {
                this.notVolume(volume);
            }
        }
    }

    /**
     * Copy the source workload as a new stopped one under {@code spec}: its data disks copied by their pools under
     * {@code spec}'s own volume names and attributed to it, then the machine, its owner labels {@code spec}'s, its
     * eth0 fresh on this daemon and its folders {@code spec}'s; each noted in {@code made} before it is asked for.
     *
     * AIDEV-NOTE: the eth0 override drops what the source's NIC carries that must stay its own: a fixed MAC (the
     * caller's settings no longer name one) and a pinned address; the daemon mints a fresh volatile MAC for a copy.
     * A system container's {@code /etc/machine-id} is emptied so it makes its own at first boot (measured: the copy
     * kept the source's); a VM's files cannot be written while it is stopped, so its machine-id stays the source's.
     */
    @NonNull List<NativeSnapshotSupport.ImportedDevice> copyFrom(@NonNull InstanceSpec source,
                                                                 @NonNull InstanceSpec spec, boolean extraNics,
                                                                 LandingSupport.@NonNull Made made)
            throws IOException {
        this.runtime.ensureSharedObjects(extraNics);
        Map<String, Object> original = this.incus.instance(source.handle());
        List<DataDisk> sourceDisks = dataDisks(original);
        // The pool and its room for the root disk and every data disk copied are judged before anything lands, as a
        // create's are; the copy's pool is the source's (its settings carry the source's).
        this.runtime.requirePlaceable(spec, sourceDisks.stream().map(DataDisk::device).toList());
        // A copy lands only under names nothing holds: what held one before is no part of it, never noted, so its
        // take-back never touches it.
        if (IncusClient.found(() -> this.incus.instance(spec.handle()))) {
            throw new IOException("Instance '" + spec.handle() + "' already exists at the server and was left as it"
                + " is; a copy lands only as a new one");
        }
        Map<String, Object> devices = new LinkedHashMap<>();
        for (DataDisk disk : sourceDisks) {
            String volume = IncusInstanceRuntime.volumeNameOf(spec, disk.device());
            if (this.incus.customVolume(disk.pool(), volume) != null) {
                throw new IOException("Volume '" + volume + "' already exists on pool '" + disk.pool() + "' and was"
                    + " left as it is; a copy lands a data disk only on a volume it creates");
            }
            LandingSupport.MadeVolume madeVolume = new LandingSupport.MadeVolume(disk.pool(), volume);
            making(() -> made.volume(madeVolume), () -> made.notVolume(madeVolume),
                () -> this.incus.copyCustomVolume(disk.pool(), disk.pool(), disk.volume(), volume, false));
            attribute(spec, disk.pool(), volume);
            Map<String, Object> repointed = new LinkedHashMap<>(disk.definition());
            repointed.put("source", volume);
            devices.put(disk.device(), repointed);
        }
        Map<String, Object> network = new LinkedHashMap<>();
        this.runtime.applyNetworkDevices(spec, Map.of(), network);
        devices.put(IncusNetworkPolicy.NIC, network.get(IncusNetworkPolicy.NIC));
        devices.putAll(IncusDefinitions.bindDevices(spec));
        Map<String, Object> config = new LinkedHashMap<>();
        spec.ownerLabels().forEach((key, value) -> config.put(USER_PREFIX + key, value));
        making(() -> made.workload(spec.handle()), () -> made.notWorkload(spec.handle()),
            () -> this.incus.copyInstance(source.handle(), spec.handle(), false, config, devices));
        // The source's proxies and folders ride along under their own names: rewritten as a converge writes them.
        this.incus.editInstance(spec.handle(), (current, definition) -> {
            IncusDefinitions.stampNetworkMode(spec, current);
            this.runtime.applyNetworkDevices(spec, current, definition);
            definition.keySet().removeIf(IncusDefinitions::isBindDevice);
            definition.putAll(IncusDefinitions.bindDevices(spec));
            // A device of the server the source holds stays its own: the copy starts without it.
            IncusDeviceLane.dropServerDevices(definition);
        });
        if (this.type == IncusWorkloadType.CONTAINER && this.incus.fileExists(spec.handle(), MACHINE_ID)) {
            this.incus.writeFile(spec.handle(), MACHINE_ID, "", "0444");
        }
        this.runtime.verifyIsolated(spec);
        return IncusDeviceLane.importedDevices(this.incus.instance(spec.handle()));
    }

    /** Remove the custom volumes a landing made; observed-absent is success. */
    void removeVolumes(@NonNull List<LandingSupport.MadeVolume> volumes) throws IOException {
        for (LandingSupport.MadeVolume volume : volumes) {
            String pool = Objects.requireNonNull(volume.pool(), "an Incus volume lives in a pool");
            IncusClient.removed(() -> this.incus.deleteCustomVolume(pool, volume.name()));
        }
    }

    /**
     * @throws IOException for a RUNNING or absent workload: publishing a live rootfs
     *         would capture a torn filesystem, and Incus's own refusal for that case is
     *         less specific than the state this driver can already read
     */
    @NonNull String publishImage(@NonNull InstanceSpec spec, @NonNull String alias,
                                 @Nullable String description) throws IOException {
        ContainerState state = this.runtime.status(spec.handle()).state();
        if (state != ContainerState.STOPPED) {
            throw new IOException("REFUSED to publish '" + spec.handle() + "' as an image:"
                + " the workload is " + state + " and only a STOPPED workload captures a"
                + " consistent filesystem. Stop it first.");
        }
        return IncusStores.sharing(this.runtime.serverName(),
            () -> this.incus.publishImage(spec.handle(), alias, description));
    }
}
