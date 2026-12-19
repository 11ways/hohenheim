package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.util.StreamRead;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * The snapshot half of the driver seam: a runtime that can capture and restore an
 * instance's persistent volumes implements this BESIDE {@link InstanceRuntime}. A
 * driver that cannot snapshot simply does not implement it, and the services refuse
 * with a named violation -- never a silent no-op. Incus implements this natively
 * (its own snapshot/export API); the Docker driver implements it over the archive
 * endpoints.
 *
 * All methods speak LOGICAL volume names (the instance settings' own keys), never
 * materialized daemon names -- a backup restored to a NEW instance carries the same
 * logical names onto differently-materialized volumes.
 */
public interface VolumeSnapshotSupport extends ImageIdentitySupport {

    /** One captured volume payload: which volume, where it mounts, and the tar written. */
    record CapturedVolume(@NonNull String name, @NonNull String containerPath,
                          @NonNull Path file, long size) {}

    /**
     * Capture each logical volume's contents into {@code directory} as one tar per
     * volume. The workload must EXIST at the daemon (running or stopped); consistency
     * is the CALLER's contract -- the services stop the workload first (cold capture).
     *
     * @param logicalVolumes logical name to container path
     * @param maxBytesPerVolume per-volume size cap, enforced during the read
     * @throws IOException when the workload is absent, a volume cannot be read, or a
     *                     capture exceeds the cap
     */
    @NonNull List<CapturedVolume> captureVolumes(@NonNull InstanceSpec spec,
                                                 @NonNull Map<String, String> logicalVolumes,
                                                 @NonNull Path directory,
                                                 long maxBytesPerVolume) throws IOException;

    /**
     * How much the logical volumes hold right now, read without stopping the workload or writing anything: what a
     * backup's room check judges before anything stops.
     *
     * @return the bytes they hold together, null when the daemon cannot count one of them (a bind of a host folder,
     *         a volume driver that counts nothing)
     * @throws IOException when the daemon cannot be asked
     */
    @Nullable Long volumeBytes(@NonNull InstanceSpec spec, @NonNull Map<String, String> logicalVolumes)
        throws IOException;

    /**
     * Reads one volume's archive as it streams off the daemon, writing nothing: what a move counts a volume the daemon
     * cannot size with, and checks the folders it filled against, without a second copy on disk.
     *
     * @param containerPath where the volume mounts in the workload, which must exist (running or stopped)
     * @throws IOException when the volume cannot be read; a runtime that cannot stream one says so
     */
    default <T> T readVolume(@NonNull InstanceSpec spec, @NonNull String containerPath,
                             @NonNull StreamRead<T> reading) throws IOException {
        throw new IOException("The runtime of '" + spec.handle() + "' cannot read a volume as it streams");
    }

    /**
     * Write captured payloads back into the workload's volumes. The workload must exist
     * and be STOPPED, with freshly recreated volumes -- extraction merges, so restoring
     * over live contents would be a lie shaped like a success.
     *
     * @param tars logical volume name to payload tar
     */
    void restoreVolumes(@NonNull InstanceSpec spec,
                        @NonNull Map<String, String> logicalVolumes,
                        @NonNull Map<String, Path> tars) throws IOException;

    /**
     * Remove the materialized volumes behind the given logical names so a restore can
     * recreate them empty. Refuses (IOException) any volume the daemon does not
     * attribute to this record via its owner labels -- a restore must never delete a
     * stranger's data because of a name collision.
     *
     * @throws IOException when a volume is foreign, in use, or the daemon is unreachable
     */
    void removeVolumesForRestore(@NonNull InstanceSpec spec,
                                 @NonNull Map<String, String> logicalVolumes,
                                 @NonNull Collection<String> names) throws IOException;

    /**
     * The volumes the workload's image keeps beside the declared ones (a Dockerfile's VOLUME no mount covers), by the
     * logical name every lane speaks of them by: they are the app's data, captured, moved and restored with the rest.
     *
     * @return logical name to container path; none for a runtime that keeps none
     * @throws IOException when the daemon cannot say what the image declares
     */
    default @NonNull Map<String, String> imageVolumes(@NonNull InstanceSpec spec) throws IOException {
        return Map.of();
    }

    /**
     * Removes every volume the runtime keeps for the workload's image, whatever path its image declares now: only the
     * app's delete with its data asks it, never a destroy of its workload.
     *
     * @return the daemon names removed or observed absent
     * @throws IOException when the daemon refused one
     */
    default @NonNull List<String> removeImageVolumes(@NonNull InstanceSpec spec) throws IOException {
        return List.of();
    }

    /**
     * The daemon's own name of each of the workload's named volumes, read from its definition alone: what a Borg helper
     * binds by name, never a host path guessed from it.
     *
     * @return logical name to the daemon's volume name, in the order given
     * @throws IOException when one of them is no named volume of the definition (a bind of a host folder, say), or
     *                     the runtime keeps no named volumes
     */
    default @NonNull Map<String, String> daemonVolumeNames(@NonNull InstanceSpec spec,
                                                           @NonNull Map<String, String> logicalVolumes)
            throws IOException {
        throw new IOException("This runtime keeps no named volumes a helper could bind by name");
    }

    /**
     * Makes each named volume EMPTY under the workload's owner labels, each noted once its name was found free and
     * before it is made (LandingSupport's rule): what an in-place restore fills beside the volumes the workload runs on.
     *
     * @throws IOException naming the volume that held a name, refused before anything is made, or the daemon's refusal
     */
    default void makeEmptyVolumes(@NonNull InstanceSpec spec, @NonNull Collection<String> names,
                                  LandingSupport.@NonNull Made made) throws IOException {
        throw new IOException("This runtime keeps no named volumes it could make beside a workload's");
    }

    /**
     * Copies one named volume into a NEW one of the workload's owner labels, mounted at the volume's path in a
     * never-started container of the workload's image, and proves it: every entry's kind, size, owner and mode and
     * every file's content read back the same. The target is noted once its name was found free, before it is made.
     *
     * @param containerPath where the workload mounts the volumes copied
     * @throws IOException when the target is held (nothing copied), or the copy failed or does not read back the same
     */
    default void copyVolumeProven(@NonNull InstanceSpec spec, @NonNull String containerPath, @NonNull String source,
                                  @NonNull String target, LandingSupport.@NonNull Made made) throws IOException {
        throw new IOException("This runtime keeps no named volumes it could copy");
    }
}
