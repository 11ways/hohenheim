package be.elevenways.hohenheim.server.runtime;

import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.instance.DeviceType;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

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
public interface NativeSnapshotSupport extends WorkloadAttribution, ImageIdentitySupport {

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
     * @return the devices the imported definition carries that Hohenheim models as device rows, in definition order
     *         (empty for none): the export keeps them, so the new record's rows are written from this answer
     */
    @NonNull List<ImportedDevice> importBackup(@NonNull InstanceSpec spec, @NonNull Path archive,
                                               @NonNull Map<String, Path> disks, boolean extraNics)
        throws IOException;

    /**
     * One device an imported definition carries, as the device-row vocabulary names it.
     *
     * @param source the volume the device names (an ISO for a cdrom, a custom volume for a disk), null for a NIC
     */
    record ImportedDevice(@NonNull String name, @NonNull DeviceType type, @Nullable String source) {
    }

    /**
     * Keep the STOPPED workload's way back under {@code name}: a snapshot of the machine and one of each data disk
     * its definition attaches, all at the daemon in their own pools.
     *
     * @throws IOException when one cannot be taken; the ones taken before it are removed again
     */
    void keepWayBack(@NonNull InstanceSpec spec, @NonNull String name) throws IOException;

    /**
     * Put the STOPPED workload back as {@link #keepWayBack} kept it, its machine with its definition first, then each
     * data disk, and remove a stand-in {@link #replaceFromBackup} left; a way back whose keeping was cut off is put
     * back as far as it was kept, which is all a replace could have changed.
     */
    void returnTo(@NonNull InstanceSpec spec, @NonNull String name) throws IOException;

    /** Remove the way back {@link #keepWayBack} kept; observed-absent is success. */
    void forgetWayBack(@NonNull InstanceSpec spec, @NonNull String name) throws IOException;

    /**
     * Replace the STOPPED workload's machine and the data disks named in {@code disks} with an exported backup's,
     * keeping the workload itself: its handle, its definition (MAC and address included) and its snapshots.
     *
     * AIDEV-NOTE: the export lands first as a stand-in beside the workload, which is then copied onto it at the
     * daemon; the stand-in and its volumes are removed whatever happened. The caller keeps the way back first.
     *
     * @param disks the exported data disks by device name, each one the workload attaches
     */
    void replaceFromBackup(@NonNull InstanceSpec spec, @NonNull Path archive, @NonNull Map<String, Path> disks,
                           boolean extraNics) throws IOException;

    /**
     * Copy the workload {@code source} runs, running or not, as a NEW stopped workload under {@code spec}: its
     * machine and data disks copied by the pool, attributed to {@code spec}, with its own MAC and address.
     *
     * AIDEV-NOTE: the copy lands only under names nothing holds and notes each in {@code made} once it found the name
     * free, BEFORE the request that makes it: a copy cut off at any point has noted everything it may have made, and
     * nothing it found there before. It removes nothing itself when it fails; the caller takes back exactly what was
     * noted ({@link #takeBack}), in process and at boot alike.
     *
     * @param extraNics whether the source carries an extra network interface, whose shared bridge is ensured first
     * @return the devices the copy's definition carries that Hohenheim models as device rows, as {@link #importBackup}
     *         answers them
     * @throws IOException when the copy fails, naming a workload or volume that already held a name it needs
     */
    @NonNull List<ImportedDevice> copyFrom(@NonNull InstanceSpec source, @NonNull InstanceSpec spec, boolean extraNics,
                                           @NonNull Made made) throws IOException;

    /**
     * Remove the workload and the volumes a copy noted it made ({@link #copyFrom}), and nothing else; observed-absent
     * is success.
     *
     * @param workload the workload's handle, null when the copy never asked for it
     */
    void takeBack(@Nullable String workload, @NonNull List<MadeVolume> volumes) throws IOException;

    /** Notes what a copy makes at the daemon, each before the request that makes it. */
    interface Made {

        void workload(@NonNull String handle);

        void volume(@NonNull MadeVolume volume);
    }

    /** A custom volume a copy made, in its pool. */
    record MadeVolume(@NonNull String pool, @NonNull String name) {
    }
}
