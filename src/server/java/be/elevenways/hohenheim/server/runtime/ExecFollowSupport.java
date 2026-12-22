package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.RawValues;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

/**
 * The FOLLOWED half of the exec seam: one command inside a running workload whose output is handed over as it
 * arrives, for as long as a long run takes (a database import of hours), never held whole; found again by its id
 * after the follower's process ended, and ended on request.
 *
 * AIDEV-NOTE: a driver without it runs only {@link ExecSupport}'s bounded single shot, and a followed run refuses
 * there with a named violation. Letting go of the read (its deadline, a stop) leaves the command running; ending it is
 * {@link #endExec}'s, since an engine without an exec kill (Docker's) needs the command's processes signalled.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface ExecFollowSupport {

    /** Where in the app a followed command's record lies: its token appended, then .pid, .code and .end. */
    String RECORD = "/tmp/.hohenheim-exec-";

    /** The most of a followed command's output its record keeps: the end its words carry. */
    int RECORD_TAIL = 2048;

    /**
     * Runs {@code command} inside the RUNNING workload as {@link ExecSupport#runExec} does, its output handed to
     * {@code frames} on the calling thread until it exits, {@code deadlineMs} passes or the closer handed to
     * {@code started} is run.
     *
     * @param started told the command's id and the closer that lets go of the read at once, from any thread (a stop),
     *                once the command started
     * @return its exit code, or that the read was let go of while the command still ran ({@link FramedExec#timedOut},
     *         exit code -1): by its deadline, or by its closer
     * @throws IOException when the workload is not running, the daemon refused the exec or the read failed
     */
    @NonNull FramedExec followExec(@NonNull InstanceSpec spec, @NonNull List<String> command,
                                   ExecSupport.@NonNull ExecOptions options, long deadlineMs,
                                   @NonNull ExecFrames frames, @NonNull Started started)
            throws IOException;

    /**
     * @return how the command this runtime started under {@code execId} stands now, by the command's own end, never by
     *         the runtime's word for a stream it lost; {@link ExecReading#UNKNOWN} when the runtime no longer knows
     *         it (its daemon restarted, its container was made anew)
     * @throws IOException when the daemon could not be asked
     */
    @NonNull ExecReading readExec(@NonNull InstanceSpec spec, @NonNull String execId) throws IOException;

    /**
     * Ends the command this runtime started under {@code execId} and every process it started: asked to end (TERM),
     * then killed once {@code grace} passed.
     *
     * @return whether it is established gone; false when it may still be running (the runtime no longer knows it, its
     *         processes could not be read or signalled, or one outlived the kill)
     * @throws IOException when the daemon could not be asked
     */
    boolean endExec(@NonNull InstanceSpec spec, @NonNull String execId, @NonNull Duration grace) throws IOException;

    /** What a followed command's runtime tells its follower once the command started. */
    @FunctionalInterface
    interface Started {

        /**
         * @param execId the runtime's id of the command, which finds it again ({@link #readExec}, {@link #endExec})
         * @param letGo  ends the read at once, from any thread; the command runs on
         */
        void started(@NonNull String execId, @NonNull Runnable letGo);
    }

    /**
     * How a command stands as its runtime reads it.
     *
     * @param known    whether the runtime still knows the command
     * @param running  whether it still runs
     * @param exitCode its own exit code once it ended, null while it runs or where its end was not established
     * @param output   the end of what it printed, as the runtime kept it once it ended; empty where it kept none
     */
    record ExecReading(boolean known, boolean running, @Nullable Integer exitCode, @NonNull String output) {

        /** A command its runtime no longer knows. */
        public static final ExecReading UNKNOWN = new ExecReading(false, false, null, "");

        /**
         * @param said a record as read inside the app: {@code code <n>} once the command ended, {@code running} while
         *             it runs, {@code gone} for neither, then an empty line and the end of its output
         */
        static @NonNull ExecReading ofRecord(@NonNull String said) {
            int line = said.indexOf('\n');
            String first = (line < 0 ? said : said.substring(0, line)).strip();
            if (first.equals("running")) {
                return new ExecReading(true, true, null, "");
            }
            String output = line < 0 ? "" : said.substring(line + 1).replaceFirst("^\n", "");
            return new ExecReading(true, false, first.startsWith("code ")
                ? RawValues.parsedInt(first.substring(5).strip()) : null, output);
        }
    }
}
