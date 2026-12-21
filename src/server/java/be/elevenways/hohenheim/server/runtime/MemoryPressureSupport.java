package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;

/**
 * Capability: the driver says how long all of a running workload's work stood still waiting for memory, as its server's
 * kernel counts it for the workload's own cgroup ({@code memory.pressure}).
 *
 * AIDEV-NOTE: read on the server, never by a command inside the workload: one started in a cgroup that thrashes waits
 * with it (daystrom 2026-12-22, 150 processes in a 128 MB container: 12.9 s for a {@code cat} inside, 0.1 s on the
 * server). And the file's {@code full} line, never {@code some}: {@code some} reads 50% and more for a busy app that
 * still answers in half a second, since one waiting process among many counts.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface MemoryPressureSupport {

    /** How long the read on the server may take. */
    long READ_SECONDS = 10;

    /**
     * @param server the shell of the machine the workload runs on
     * @return the share (0 to 1) of the last minute in which all its work stood still at once; null when that is not
     *         known: it does not run, or its kernel keeps no such count
     * @throws IOException when the daemon could not answer
     */
    @Nullable Double memoryStalled(@NonNull InstanceSpec spec, @NonNull HostShell server) throws IOException;

    /**
     * The one read of it, for a driver that knows the workload's first process.
     *
     * @param first the first process, by its number on the server
     * @param group the workload's own cgroup in that process's cgroup path, a basic regular expression from its start
     */
    static @Nullable Double read(@NonNull HostShell server, long first, @NonNull String group) {
        HostShell.Result read = server.run("group=$(sed -n 's|^0::\\(" + group + "\\).*|\\1|p' /proc/" + first
            + "/cgroup) && [ -n \"$group\" ] && cat \"/sys/fs/cgroup$group/memory.pressure\"", READ_SECONDS);
        return read.ok() ? HostReadings.pressure(read.text().lines().toList(), "full") : null;
    }
}
