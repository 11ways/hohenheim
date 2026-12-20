package be.elevenways.hohenheim.server.runtime;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.instance.DeviceType;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The NATIVE snapshot half of the driver seam, for runtimes whose persistent state is
 * the whole instance (an Incus system container's rootfs) rather than named volumes:
 * point-in-time snapshots live AT THE DAEMON in the instance's own storage pool, and a
 * backup is the daemon's own whole-instance export tarball. A driver implements
 * exactly one of this or {@link VolumeSnapshotSupport}; a driver with neither gets the
 * named {@code snapshots_unsupported} refusal.
 *
 * AIDEV-NOTE: consistency model. The volume lane captures COLD (the services stop the
 * workload for the copy); this lane captures LIVE and is CRASH-CONSISTENT -- the
 * storage driver's own atomic snapshot stands in for the stop, which is the standard
 * LXD/Incus/Proxmox nightly-snapshot semantic. That difference is this interface's
 * declared contract, not a per-call option.
 */
public interface NativeSnapshotSupport extends WorkloadAttribution, ImageIdentitySupport, LandingSupport {

    /**
     * Create the named daemon-side snapshot of the instance (running or stopped).
     *
     * @throws IOException when the workload is absent or the daemon refuses
     */
    void createSnapshot(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException;

    /**
     * Whether the named snapshot exists at the daemon RIGHT NOW -- restore verifies
     * this before touching any live state.
     *
     * @throws IOException when the daemon cannot be asked (absent answers false)
     */
    boolean snapshotExists(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException;

    /**
     * Roll the STOPPED instance back to the named snapshot (a REPLACE of its whole
     * state, never a merge). The caller settles the workload first.
     */
    void restoreSnapshot(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException;

    /**
     * @return the root disk size, in GiB, the named snapshot holds and its restore brings back; null where it holds
     *         none
     * @throws IOException when the daemon cannot be asked or holds no such snapshot
     */
    @Nullable Integer snapshotRootDiskGb(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException;

    /**
     * Remove the named daemon-side snapshot; observed-absent is success, an
     * unreachable or refusing daemon is not.
     */
    void deleteSnapshot(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException;

    /**
     * Export the whole instance as the daemon's own portable backup tarball
     * (crash-consistent, pool-format-independent), written to {@code destination}.
     *
     * @param maxBytes cap on the exported artifact, enforced during the download
     * @param withSnapshots true carries the daemon-side snapshots inside the tarball
     *                      (the migration lane, so snapshot records survive the move);
     *                      false exports the instance only (the backup lane's shape)
     * @return the exported size in bytes
     */
    long exportBackup(@NonNull InstanceSpec spec, @NonNull Path destination, long maxBytes,
                      boolean withSnapshots) throws IOException;

    /**
     * Export every data disk the workload's definition attaches as the daemon's own portable volume tarball in
     * {@code directory}: the instance export only NAMES them, so a backup carries their contents beside it.
     *
     * AIDEV-NOTE: each disk is captured crash-consistent on its own, right after the instance export; the set is
     * not one atomic point in time (the daemon snapshots each volume separately), which a guest writing across
     * disks during the capture would see.
     *
     * @param maxBytes cap on each exported disk, enforced during the download
     * @return the exported disks in definition order, empty for none
     * @throws IOException when a disk cannot be exported or its declared size is unknown
     */
    @NonNull List<ExportedDisk> exportDisks(@NonNull InstanceSpec spec, @NonNull Path directory, long maxBytes)
        throws IOException;

    /**
     * What {@link #exportBackup} and {@link #exportDisks} write together, as the daemon measures the workload and its
     * data disks now, so a backup's staging room is judged before its capture as a volume backup's is.
     *
     * @return null when the daemon does not read the use of one of them
     * @throws IOException when the daemon cannot be asked
     */
    @Nullable Long exportBytes(@NonNull InstanceSpec spec) throws IOException;

    /**
     * Judges the room the export of the workload and its data disks needs where its daemon writes it first, ONCE for
     * the whole export, before its row begins; the export itself judges nothing.
     *
     * @param what the app exported, in words
     * @return a warning to tell once for the whole export, null for none
     * @throws IOException a refusal in words when the room is not there, or when the daemon cannot be asked
     */
    @Nullable Microcopy judgeExportRoom(@NonNull InstanceSpec spec, @NonNull Microcopy what) throws IOException;

    /**
     * One exported data disk.
     *
     * @param device the device name in the workload's definition
     * @param size   the exported file's size in bytes
     * @param sizeGb the volume's declared size
     */
    record ExportedDisk(@NonNull String device, @NonNull Path file, long size, int sizeGb) {

        /** @return what a disk of {@code sizeGb} claims on the host it lands on: its declared size, never its archive */
        public static long claimedBytes(int sizeGb) {
            return ByteUnit.GIGABYTE.bytes(sizeGb);
        }
    }

    /**
     * Import an exported tarball as a NEW stopped instance under {@code spec.handle()}
     * and stamp {@code spec}'s owner labels onto it -- the import carries the SOURCE
     * instance's labels, and an unattributable window would defeat every ownership
     * guard, so re-attribution is part of this contract, not a caller nicety.
     *
     * @param disks the exported data disks by device name: each lands first as a new volume under {@code spec}'s
     *              own device-volume naming, attributed to {@code spec}, and the imported device is pointed at it; a
     *              disk device without an entry keeps naming the source's volume
     * @param extraNics whether the definition may carry an extra network interface: the controller's shared objects
     *                  it names (the extra-NIC bridge) are ensured on this daemon before the import, as attach and
     *                  deploy ensure them, because the daemon validates every device while it creates the instance
     * @param made      notes each volume the import lands and the instance before it is asked for, as a copy's
     *                  ({@link LandingSupport}); a handle or volume name something holds refuses the import first
     * @return the devices the imported definition carries that Hohenheim models as device rows, in definition order
     *         (empty for none): the export keeps them, so the new record's rows are written from this answer
     */
    @NonNull List<ImportedDevice> importBackup(@NonNull InstanceSpec spec, @NonNull Path archive,
                                               @NonNull Map<String, Path> disks, boolean extraNics,
                                               @NonNull Made made)
        throws IOException;

    /**
     * One device an imported definition carries, as the device-row vocabulary names it.
     *
     * @param source the volume the device names (an ISO for a cdrom, a custom volume for a disk), null for a NIC
     */
    record ImportedDevice(@NonNull String name, @NonNull DeviceType type, @Nullable String source) {
    }

    /**
     * One device a row can name as the workload's definition holds it.
     *
     * @param written the definition's entry under the device's name and each of its further functions' entries
     * @param holds   what of its server a device of the server holds (each card address, a USB device's identity, a
     *                file's path), empty for the app's own devices
     */
    record HeldDevice(@NonNull ImportedDevice device, @NonNull Map<String, Object> written,
                      @NonNull List<String> holds) {
    }

    /**
     * @return by name, in definition order, the devices of the workload's definition a device row can name, each
     *         exactly as a deploy writes it for its row
     * @throws IOException when the daemon cannot be asked or holds no such workload
     */
    @NonNull Map<String, HeldDevice> rowDevices(@NonNull InstanceSpec spec) throws IOException;

    /**
     * Keep the STOPPED workload's way back under {@code name}: a snapshot of the machine and one of each data disk
     * its definition attaches, all at the daemon in their own pools.
     *
     * @throws IOException when one cannot be taken; the ones taken before it are removed again
     */
    void keepWayBack(@NonNull InstanceSpec spec, @NonNull String name) throws IOException;

    /**
     * Put the STOPPED workload back as {@link #keepWayBack} kept it, its machine with its definition first, then each
     * data disk; a way back whose keeping was cut off is put back as far as it was kept, which is all a replace could
     * have changed. A stand-in a cut-off replace noted is the caller's to take back by its notes ({@link #takeBack}).
     */
    void returnTo(@NonNull InstanceSpec spec, @NonNull String name) throws IOException;

    /**
     * {@link #returnTo} for a STOPPED system container whose restore swapped, or was about to swap, by its subvolume
     * (a swap's aside noted): put back on the very subvolume the way back was taken of, never on a snapshot of it, so
     * dropping what lies aside and the way back leaves the pool's qgroups whole (GuestSwap#back).
     */
    void returnSwapped(@NonNull InstanceSpec spec, @NonNull String name) throws IOException;

    /** Remove the way back {@link #keepWayBack} kept; observed-absent is success. */
    void forgetWayBack(@NonNull InstanceSpec spec, @NonNull String name) throws IOException;

    /**
     * What of the way back {@link #keepWayBack} kept under {@code name} the daemon no longer holds, each asked by its
     * name on this workload: its machine's snapshot, and each data disk's that the machine's snapshot attaches.
     *
     * @return each piece that is gone, in words; none when the way back stands whole
     * @throws IOException when the daemon cannot be asked: nothing is established then
     */
    @NonNull List<String> wayBackMissing(@NonNull InstanceSpec spec, @NonNull String name) throws IOException;

    /**
     * Replace the STOPPED workload's machine and the data disks named in {@code disks} with an exported backup's,
     * keeping the workload itself: its handle, its definition (MAC and address included) and its snapshots.
     *
     * AIDEV-NOTE: the export lands first as a stand-in beside the workload, which is then copied onto it at the
     * daemon; the stand-in and its volumes are noted in {@code made} before each is asked for, as a landing's are
     * ({@link LandingSupport}), and removed whatever happened, their notes withdrawn once gone. A name the stand-in
     * would take that something not noted holds refuses the replace naming it, the holder left as it is. The caller
     * keeps the way back first.
     *
     * @param disks the exported data disks by device name, each one the workload attaches
     */
    void replaceFromBackup(@NonNull InstanceSpec spec, @NonNull Path archive, @NonNull Map<String, Path> disks,
                           boolean extraNics, @NonNull Made made) throws IOException;

    /**
     * The second half of {@link #replaceFromBackup}: the STOPPED workload's machine and the data disks named replaced
     * from a stand-in that already stands landed beside it (a guest filled from a repository), keeping the workload
     * itself as that does; the stand-in stays, the caller's to take back by its notes ({@link #takeBack}).
     *
     * @param standIn    the stand-in's handle
     * @param devices    the data disks the stand-in carries by device name, each one the workload attaches
     * @param stateFiles the state files the machine's archive carries ({@link GuestFacts#stateFiles}), which a swap
     *                   by reflink clones beside its image
     * @param way        how the swap writes, as {@link #swapOf} decided it before anything stopped
     */
    void replaceFromStandIn(@NonNull InstanceSpec spec, @NonNull String standIn,
                            @NonNull Collection<String> devices, @NonNull Collection<String> stateFiles,
                            GuestSwap.@NonNull Way way) throws IOException;

    /**
     * Decides, before anything of the workload stops, how the swap of {@link #replaceFromStandIn} will write a
     * stand-in filled from an archive of these sizes and state files into it: by reflink only for a machine whose
     * root and every data disk the stand-in's lie beside on a pool its server's helper says clones without writing,
     * each of the archive's size, every state file named one the helper's reflink takes; by its subvolume only for a
     * system container on a btrfs pool whose server's helper says its folder can be exchanged; a refresh for anything
     * else. Asked again once the stand-in is filled, before the workload stops, the helper judges the stand-in's own
     * files too, and a system container's root against its root size limit (GuestSwap#probed).
     *
     * @param rootBytes  the archive's root disk size; a system container's is not judged
     * @param disksGb    the archive's data disks by device, each in GiB
     * @param stateFiles the state files the archive names ({@link GuestFacts#stateFiles})
     * @throws Violations where a system container's root would not fit its root size limit, or that is not known
     */
    GuestSwap.@NonNull Way swapOf(@NonNull InstanceSpec spec, long rootBytes, @NonNull Map<String, Integer> disksGb,
                                  @NonNull Collection<String> stateFiles) throws IOException;

    /**
     * Measures, once a system container's stand-in is filled and before the container stops, what the refresh of
     * {@link #replaceFromStandIn} will write into it: the bytes of every file of the stand-in that differs from the
     * container's own (GuestSwap#refreshBytes says how, and what the figure leaves out).
     *
     * @return the bytes, null where they could not be measured: an unknown is never taken as nothing written
     * @throws IOException where {@code spec} is no system container, or its definition could not be read
     * @throws Violations where its root on a btrfs pool would not fit its root size limit, or that is not known
     *                    (GuestSwap#measured)
     */
    @Nullable Long refreshBytes(@NonNull InstanceSpec spec) throws IOException;

    /**
     * Removes the old subvolume a swap by subvolume left aside of the system container {@code handle}, once the
     * restore's outcome stands; none standing is nothing to do.
     *
     * @throws IOException where it could not be removed: it stays, a leftover of the restore
     */
    void dropSwapAside(@NonNull String handle) throws IOException;

    /**
     * The blocks the swap of {@link #replaceFromStandIn} writes a machine's disk image in: each one holding any data
     * is written whole, as new extents beside the way back's (InstanceBackups judges its room before the guest stops).
     *
     * AIDEV-NOTE: measured on Daystrom 2026-12-19 (run 302, Incus 7.3, btrfs): the refresh copies a machine's image
     * with {@code dd bs=16M conv=nocreat,sparse}, and the way back's snapshot holds every old extent, so the swap
     * needs the room of a second copy at this granularity (8.05 GB written before the pool was full).
     */
    long SWAP_BLOCK = 16L << 20;

    /** The handle suffix of the stand-in an in-place restore lands or fills beside its workload ({@link #standInOf}). */
    String STAND_IN_SUFFIX = "-restoring";

    /** @return the spec of the stand-in an in-place restore of {@code spec}'s workload lands or fills beside it */
    static @NonNull InstanceSpec standInOf(@NonNull InstanceSpec spec) {
        return spec.asStandIn(spec.handle() + STAND_IN_SUFFIX);
    }

    /**
     * Make the workload under {@code spec} EMPTY and stopped, never started: its root disk on its pool at its size, a
     * machine's data disks as new volumes of {@code spec}'s sizes and its TPM device, its network and folders as a
     * create gives them and its owner's labels, no image anywhere; what fills it is a restore's (a guest from a
     * repository), and a deploy converges onto it after.
     *
     * AIDEV-NOTE: it lands only under a name nothing holds and notes it in {@code made} before it asks for it, as a
     * landing does ({@link LandingSupport}); a failure removes nothing, the caller takes back what was noted.
     *
     * @throws IOException when the daemon refuses, naming a workload that already held the name
     */
    void createEmpty(@NonNull InstanceSpec spec, @NonNull Made made) throws IOException;

    /**
     * Where a guest's own files lie on its server and whether its daemon says it is stopped now, computed from its
     * definition and its daemon's folder (IncusStores), never taken from a caller.
     *
     * @param folder    the guest's folder, holding a system container's {@code rootfs} or a machine's {@code root.img}
     * @param stopped   whether the daemon answers that it is stopped
     * @param disks     a machine's data disks by device name, in definition order, each to its volume's folder holding
     *                  its {@code root.img}; none for a system container
     * @param tpms      a machine's TPM devices by name as its definition expands them; none for a system container
     * @param diskPools a machine's data disks by device name, each to the pool its volume lies in
     */
    record GuestFolder(@NonNull String folder, boolean stopped, @NonNull Map<String, String> disks,
                       @NonNull List<String> tpms, @NonNull Map<String, String> diskPools) {

        /** @return the folder of a system container, which has no data disks or TPM */
        public static @NonNull GuestFolder container(@NonNull String folder, boolean stopped) {
            return new GuestFolder(folder, stopped, Map.of(), List.of(), Map.of());
        }
    }

    /** @return the guest's own folder and whether it is stopped; a root that is no folder on its server is refused */
    @NonNull GuestFolder guestFolder(@NonNull InstanceSpec spec) throws IOException;

    /**
     * Copy the workload {@code source} runs, running or not, as a NEW stopped workload under {@code spec}: its
     * machine and data disks copied by the pool, attributed to {@code spec}, with its own MAC and address.
     *
     * AIDEV-NOTE: the copy lands only under names nothing holds and notes each in {@code made} as a landing does
     * ({@link LandingSupport}). It removes nothing itself when it fails; the caller takes back exactly what was noted
     * ({@link #takeBack}), in process and at boot alike.
     *
     * @param extraNics whether the source carries an extra network interface, whose shared bridge is ensured first
     * @return the devices the copy's definition carries that Hohenheim models as device rows, as {@link #importBackup}
     *         answers them
     * @throws IOException when the copy fails, naming a workload or volume that already held a name it needs
     */
    @NonNull List<ImportedDevice> copyFrom(@NonNull InstanceSpec source, @NonNull InstanceSpec spec, boolean extraNics,
                                           @NonNull Made made) throws IOException;

    // -- holding the guest for a backup to a repository (Borg) ------------------------------------------------------

    /** The name every snapshot a backup holds a guest by starts with; never a person's snapshot (those are rows). */
    String BACKUP_HOLD_PREFIX = "borg-bk";

    /** @return the name of the snapshot backup row {@code backupId} holds its guest and data disks by */
    static @NonNull String backupHoldName(int backupId) {
        return BACKUP_HOLD_PREFIX + backupId;
    }

    /**
     * @return the backup row a hold's snapshot name belongs to, null for a name no backup gives
     */
    static @Nullable Integer backupOfHold(@NonNull String name) {
        if (!name.startsWith(BACKUP_HOLD_PREFIX) || name.length() == BACKUP_HOLD_PREFIX.length()
                || name.length() > BACKUP_HOLD_PREFIX.length() + 9) {
            return null;
        }
        String digits = name.substring(BACKUP_HOLD_PREFIX.length());
        return digits.chars().allMatch(Character::isDigit) ? Integer.valueOf(digits) : null;
    }

    /**
     * What a backup to a repository reads of the guest before it holds anything.
     *
     * @param machine    whether it is a virtual machine
     * @param pool       the pool its root disk lies in
     * @param poolDriver that pool's driver as its daemon names it
     * @param idmap      its {@code volatile.last_state.idmap} as read now, null where it has none
     * @param diskPools  every pool a data disk of it lies in, to that pool's driver, in definition order: its hold
     *                   lies in each of them too
     * @param disks      a machine's disks a backup reads as files, its root first, each with its size as its daemon
     *                   declares it; none for a system container
     * @param stateFiles a machine's firmware variables and TPM state, as paths below its own folder that a hold of it
     *                   carries; none for a system container or a machine that never ran
     */
    record GuestFacts(boolean machine, @NonNull String pool, @NonNull String poolDriver, @Nullable String idmap,
                      @NonNull Map<String, String> diskPools, @NonNull List<SizedDisk> disks,
                      @NonNull List<String> stateFiles) {
    }

    /**
     * One disk of a machine as its daemon declares it.
     *
     * @param device its device name in the machine's definition, {@code root} for its root disk
     * @param bytes  its size, null where the daemon declares none
     */
    record SizedDisk(@NonNull String device, @Nullable Long bytes) {
    }

    /**
     * A machine's firmware variables among its state files ({@link GuestFacts#stateFiles}), as its daemon links them
     * in its folder; every other state file is a TPM's.
     */
    String FIRMWARE_VARIABLES = "qemu.nvram";

    /** The file a machine's disk image is in, in its folder and in each data disk's volume folder. */
    String MACHINE_IMAGE = "root.img";

    /** The file swtpm keeps a TPM 2.0's whole state in, inside the folder {@code tpm.<device>} its daemon gives it. */
    String TPM_STATE = "tpm2-00.permall";

    /** What a machine's device may be named, in its definition and in a TPM's state folder {@code tpm.<device>}. */
    String DEVICE_SHAPE = "[A-Za-z0-9][A-Za-z0-9_-]{0,62}";

    /**
     * What a machine's state file may be named in its archive's manifest: its firmware variables or one TPM's state,
     * nothing else (the helper's guest-swap takes the same list, PrivilegedHelperDriftTest binds the two).
     */
    Pattern STATE_FILE = Pattern.compile(Pattern.quote(FIRMWARE_VARIABLES) + "|tpm\\." + DEVICE_SHAPE + "/"
        + Pattern.quote(TPM_STATE));

    /** @return the guest's facts a backup to a repository is judged by */
    @NonNull GuestFacts guestFacts(@NonNull InstanceSpec spec) throws IOException;

    /**
     * One data disk of a held guest.
     *
     * @param device its device name in the guest's definition
     * @param folder where its snapshot lies on the guest's server
     * @param sizeGb the size its volume declares, null where it declares none
     */
    record HeldDisk(@NonNull String device, @NonNull String folder, @Nullable Integer sizeGb) {
    }

    /**
     * Where a guest's backup hold lies on its server, a folder per part.
     *
     * @param guest the guest's snapshot folder
     * @param disks each data disk its definition attaches, in definition order
     */
    record BackupHold(@NonNull String guest, @NonNull List<HeldDisk> disks) {

        /** @return every folder of the hold, the guest's first */
        public @NonNull List<String> folders() {
            List<String> folders = new ArrayList<>();
            folders.add(this.guest);
            this.disks.forEach(disk -> folders.add(disk.folder()));
            return folders;
        }
    }

    /**
     * Hold the guest, running or stopped, as the snapshot {@code name} of it and of each data disk, at the daemon in
     * their own pools: the same steps as {@link #keepWayBack}, which a snapshot takes while it runs too.
     *
     * @return where the hold lies
     * @throws IOException when one part cannot be held; the parts held before it are removed again
     */
    default @NonNull BackupHold holdForBackup(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        keepWayBack(spec, name);
        try {
            return backupHoldOf(spec, name);
        } catch (IOException | RuntimeException unplaced) {
            try {
                releaseBackupHold(spec, name);
            } catch (IOException notReleased) {
                unplaced.addSuppressed(notReleased);
            }
            throw unplaced;
        }
    }

    /**
     * @return where the hold {@code name} lies on the guest's server, computed from the guest's definition and its
     *         daemon's folder whether or not it is held now: what a helper may bind is judged by this
     * @throws IOException when the daemon cannot be asked
     */
    @NonNull BackupHold backupHoldOf(@NonNull InstanceSpec spec, @NonNull String name) throws IOException;

    /** Remove the hold {@code name} of the guest and its data disks; observed-absent is success. */
    default void releaseBackupHold(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        forgetWayBack(spec, name);
    }

    /** @return the names of the guest's snapshots that start with {@link #BACKUP_HOLD_PREFIX} */
    @NonNull List<String> backupHolds(@NonNull InstanceSpec spec) throws IOException;
}
