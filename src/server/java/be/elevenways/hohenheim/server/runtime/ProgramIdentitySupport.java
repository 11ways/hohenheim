package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * Capability: the driver reads who a RUNNING workload's own programs run as, from its server's {@code /proc}.
 *
 * AIDEV-NOTE: only a driver whose processes ARE the app implements it (Docker, which runs an application's release
 * too): a system container's or machine's processes are a whole computer's, whose users are its owner's, so a driver
 * without it is said as "not read" wherever who an app runs as is asked (FolderReach), never as a guess.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface ProgramIdentitySupport {

    /**
     * @return every process of the workload, the first one included; null when it does not run
     * @throws IOException when the daemon or the server's {@code /proc} could not be read
     */
    @Nullable List<HostProcesses.Program> programs(@NonNull InstanceSpec spec) throws IOException;
}
