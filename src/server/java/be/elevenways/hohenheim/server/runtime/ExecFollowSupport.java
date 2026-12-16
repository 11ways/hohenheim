package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

/**
 * The FOLLOWED half of the exec seam: one command inside a running workload whose output is handed over as it
 * arrives, for as long as a long run takes (a database import of hours), never held whole.
 *
 * AIDEV-NOTE: a driver without it runs only {@link ExecSupport}'s bounded single shot, and a followed run refuses
 * there with a named violation. Letting go of a command (its deadline, or a stop) ends the READ only: an engine
 * without an exec kill (Docker's) leaves the command running in the workload, which every caller says in words.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface ExecFollowSupport {

    /**
     * Runs {@code command} inside the RUNNING workload as {@link ExecSupport#runExec} does, its output handed to
     * {@code frames} on the calling thread until it exits, {@code deadlineMs} passes or the closer handed to
     * {@code stopWith} is run.
     *
     * @param stopWith takes the closer that lets go of the command at once, from any thread (a run's stop)
     * @return its exit code, or that the read was let go of while the command still ran ({@link FramedExec#timedOut},
     *         exit code -1): by its deadline, or by its closer
     * @throws IOException when the workload is not running, the daemon refused the exec or the read failed
     */
    @NonNull FramedExec followExec(@NonNull InstanceSpec spec, @NonNull List<String> command,
                                   ExecSupport.@NonNull ExecOptions options, long deadlineMs,
                                   @NonNull ExecFrames frames, @NonNull Consumer<Runnable> stopWith)
            throws IOException;
}
