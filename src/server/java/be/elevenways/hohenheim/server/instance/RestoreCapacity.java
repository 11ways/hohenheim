package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostMode;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostDisk;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.host.SshMasters;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import java.time.Duration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The available-capacity half of "restore verifies checksums AND available capacity
 * before changing live state": the daemon's data root must hold the restored payload
 * with headroom. Local hosts stat the filesystem directly; SSH hosts run {@code df}
 * through the pinned argv. An UNANSWERABLE probe REFUSES -- a capacity check that
 * silently passes when it cannot measure is a check that cannot fail.
 */
public final class RestoreCapacity {

    /** Restored bytes must fit with this much slack (extraction working space). */
    static final double HEADROOM_FACTOR = 1.2;

    private static final long REMOTE_DF_TIMEOUT_MILLIS = 30_000;

    private RestoreCapacity() {}

    /**
     * Dispatches on the host's DECLARED runtime: docker hosts stat the daemon's data
     * root (local fs / ssh df), incus hosts ask the daemon's default storage pool.
     *
     * @throws Violations {@code restore_capacity} (insufficient) or
     *         {@code restore_capacity_unknown} (unmeasurable)
     */
    public static void require(int serverId, long requiredBytes) {
        require(serverId, null, requiredBytes);
    }

    /**
     * {@link #require(int, long)} on the storage pool the guest's disks land on, null for the server's default; a
     * Docker host has no pools and ignores it.
     */
    public static void require(int serverId, @Nullable String pool, long requiredBytes) {
        if (requiredBytes <= 0) {
            return;
        }
        judge(serverId, availableBytesOn(serverId, pool), requiredBytes);
    }

    /**
     * The host-volume half for an existing record: its restored folders land on the storage area they live on (which
     * is not the daemon's data root), so they are judged against what that area has free, with the same headroom.
     *
     * @throws Violations {@code restore_capacity} or {@code restore_capacity_unknown}
     */
    public static void requireVolumeStorage(int serverId, int ownerInstanceId, long requiredBytes) {
        requireVolumeStorage(serverId, requiredBytes,
            () -> InstanceVolumes.availableBytesFor(ownerInstanceId, HostModel.nameOf(serverId)));
    }

    /**
     * {@link #requireVolumeStorage(int, int, long)} for a record not made yet: judged on the area its kind's first
     * folder would be placed on, which need not be the server's first area.
     */
    public static void requireVolumeStorageForNew(int serverId, @NonNull InstanceKindHandler kind,
                                                  long requiredBytes) {
        requireVolumeStorage(serverId, requiredBytes,
            () -> InstanceVolumes.availableBytesForNew(kind, HostModel.nameOf(serverId)));
    }

    private static void requireVolumeStorage(int serverId, long requiredBytes, @NonNull LongSupplier free) {
        if (requiredBytes <= 0) {
            return;
        }
        String reason = "the volume storage did not report its free space";
        long available;
        try {
            available = free.getAsLong();
        } catch (RuntimeException unanswerable) {
            available = -1;
            reason = HohenheimViolations.reasonOf(unanswerable);
        }
        if (available < 0) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("restore_capacity_unknown")
                .withArg("server", HostModel.labelOf(serverId))
                .withArg("reason", reason));
        }
        judge(serverId, available, requiredBytes);
    }

    /**
     * The PROBE half: what the host's storage says is free right now.
     *
     * AIDEV-NOTE: split from {@link #judge} so the decision (headroom arithmetic and
     * both refusal identities) is exercisable without a daemon, while the probe itself
     * is proven against the real hosts in RestoreCapacityLiveTest. Do NOT re-inline
     * them: a capacity check whose arithmetic is only reachable through a live daemon
     * is a check that never gets asserted, which is how this one went untested for
     * three phases.
     *
     * @throws Violations {@code restore_capacity_unknown} when nothing can be measured
     */
    public static long availableBytesOn(int serverId) {
        return availableBytesOn(serverId, null);
    }

    /** @return what the server has free for a guest whose disks land on {@code pool}, null for its default */
    static long availableBytesOn(int serverId, @Nullable String pool) {
        Row server = Models.get(HostModel.class).findById(serverId);
        String runtime = server != null ? HostModel.runtimeOf(server)
            : HostModel.RUNTIME_DOCKER;
        try {
            return HostModel.RUNTIME_INCUS.equals(runtime)
                ? incusAvailableBytes(serverId, pool)
                : availableBytes(serverId,
                    new HostService().clientFor(HostModel.nameOf(serverId)));
        } catch (IOException | RuntimeException error) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("restore_capacity_unknown")
                .withArg("server", HostModel.labelOf(serverId))
                .withArg("reason", HohenheimViolations.reasonOf(error)));
        }
    }

    /**
     * The DECISION half: {@code requiredBytes} must fit in {@code availableBytes} with
     * the extraction headroom on top.
     *
     * @throws Violations {@code restore_capacity} naming the host, the needed figure
     *         (headroom included) and what is actually free
     */
    public static void judge(int serverId, long availableBytes, long requiredBytes) {
        long needed = withHeadroom(requiredBytes);
        if (availableBytes < needed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("restore_capacity")
                .withArg("server", HostModel.labelOf(serverId))
                .withArg("needed", needed)
                .withArg("available", availableBytes));
        }
    }

    /** @return what {@code requiredBytes} needs with the extraction headroom on top */
    public static long withHeadroom(long requiredBytes) {
        return (long) (requiredBytes * HEADROOM_FACTOR);
    }

    /**
     * What the filesystem holding {@code directory} (or its nearest existing parent) has free on this controller: the
     * bound of an archive streamed there, so an app's data is read whatever its size while it fits.
     *
     * @throws Violations {@code restore_capacity_unknown} when the filesystem does not say
     */
    static long roomIn(@NonNull Path directory) {
        try {
            return Files.getFileStore(existingAncestor(directory.toAbsolutePath())).getUsableSpace();
        } catch (IOException unanswerable) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("restore_capacity_unknown")
                .withArg("server", String.valueOf(directory))
                .withArg("reason", HohenheimViolations.reasonOf(unanswerable)));
        }
    }

    /** Free space of the named pool, else of the pool the default profile's root device names (or the first pool). */
    private static long incusAvailableBytes(int serverId, @Nullable String pool) throws IOException {
        IncusClient incus = new HostService().incusClientFor(HostModel.nameOf(serverId));
        return pool == null ? HostDisk.incusSpace(incus).freeBytes() : IncusPools.space(incus, pool).freeBytes();
    }

    private static long availableBytes(int serverId, DockerClient docker) throws IOException {
        return availableBytes(Models.get(HostModel.class).findById(serverId), docker);
    }

    /**
     * What the Docker data disk of the named server has free, read as a restore reads it.
     *
     * @throws IOException when the server is unknown or its disk does not say
     */
    public static long dockerAvailableBytes(@NonNull String serverName, @NonNull DockerClient docker)
            throws IOException {
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw new IOException("Server '" + serverName + "' is not known here");
        }
        return availableBytes(server, docker);
    }

    private static long availableBytes(@Nullable Row server, DockerClient docker) throws IOException {
        Map<String, Object> info = docker.info();
        String dockerRoot = info.get("DockerRootDir") instanceof String root && !root.isBlank()
            ? root : "/var/lib/docker";
        if (!HostMode.SSH.declaredBy(server)) {
            return Files.getFileStore(existingAncestor(Path.of(dockerRoot))).getUsableSpace();
        }
        return remoteAvailable(Objects.requireNonNull(server), dockerRoot);
    }

    /** df needs an existing path; walk up until one exists (containerized roots). */
    private static Path existingAncestor(Path path) {
        Path current = path;
        while (current != null && !Files.exists(current)) {
            current = current.getParent();
        }
        return current != null ? current : Path.of("/");
    }

    private static long remoteAvailable(Row server, String dockerRoot) throws IOException {
        // A short read, so it shares the host's ssh connection (SshMasters) with every other short call to it.
        List<String> argv = HostKeys.sshArgv(server,
            List.of("df", "-B1", "--output=avail", dockerRoot), Duration.ofMillis(REMOTE_DF_TIMEOUT_MILLIS), 0);
        // AIDEV-NOTE: Subprocess waits with the deadline; the inline read-then-wait this
        // replaced blocked on the pipe until ssh exited, so the 30s bound never applied.
        ProcessOutcome result = Subprocess.of(argv)
            .collectStdout(8_192)
            .stderrLimit(8_192)
            .timeout(Duration.ofMillis(REMOTE_DF_TIMEOUT_MILLIS))
            .stopGrace(Duration.ZERO)
            .runChecked();
        if (result.termination() == Termination.TIMED_OUT) {
            SshMasters.timedOut(argv);
            throw new IOException("Remote df timed out");
        }
        if (!result.succeeded()) {
            throw new IOException("Remote df failed (exit " + result.exitCode() + ")");
        }
        String[] lines = result.stdout().text().trim().split("\n");
        try {
            return Long.parseLong(lines[lines.length - 1].trim());
        } catch (NumberFormatException unparseable) {
            throw new IOException("Remote df answered unexpectedly");
        }
    }

}
