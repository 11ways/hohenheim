package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * A command lane fit for an app inside a kept guest: an app's words run as a chosen user, its standard output and
 * error handed apart to a sink as they arrive, and every process it started ended with it, at its end or at its
 * deadline.
 *
 * AIDEV-NOTE: not {@link ExecSupport}, the operator's exec: that one runs as the workload's own user, merges its output
 * and leaves a command that outlives its timeout running. This one is the contract the Docker task sandbox gives an
 * app (Sandboxes.Run), so the sandbox API answers both tiers in one vocabulary: {@link ExecFrames} in,
 * {@link FramedExec} out, {@link CommandOutput} as the bounded sink.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface GuestCommandSupport {

    /**
     * One command as the app asked it.
     *
     * @param words      its words, never one shell line; the first is the program
     * @param user       the numeric uid inside the guest it runs as, in that same group number, with the groups the
     *                   guest's own database gives the user its passwd names that uid (none for a uid it does not
     *                   name); null for root, with root's groups
     * @param cwd        the directory it starts in; null for the user's home (HOME from the guest's passwd, else /),
     *                   a directory it cannot enter ends it with exit 126 and the shell's words on its standard error
     *                   before it runs
     * @param env        variables set for this command only; HOME and USER come from the guest's passwd unless set
     * @param deadlineMs how long it may run in all; past it every process it started is killed
     * @param processes  the most processes it may hold at once, its own children included (the caller's cap, as the
     *                   installation's sandbox process setting is the Docker task's); lowered to three quarters of the
     *                   guest's own process limit when that is lower
     */
    record GuestCommand(@NonNull List<String> words, @Nullable Integer user, @Nullable String cwd,
                        @NonNull Map<String, String> env, long deadlineMs, int processes) {

        public GuestCommand {
            if (words.isEmpty()) {
                throw new IllegalArgumentException("A command has at least its program as a word");
            }
            if (processes < 1) {
                throw new IllegalArgumentException("A command may hold at least one process, got " + processes);
            }
            words = List.copyOf(words);
            env = Map.copyOf(env);
        }
    }

    /**
     * Runs {@code command} inside the RUNNING guest, its output handed to {@code frames} on the calling thread.
     *
     * @return its exit code, or that its deadline ended it ({@link FramedExec#timedOut}, exit code -1)
     * @throws GuestUnreachable when the guest is stopped
     * @throws GuestCannotHold  when the guest cannot hold the command's process cap and the kill of what it starts
     *                          (no writable cgroup v2 with the pids controller, no /bin/sh), or cannot switch to its user
     *                          with that user's groups (no setpriv or getent): nothing was run
     * @throws IOException      when the daemon cannot run it, {@code frames} failed or did not return within
     *                          {@link ExecWriteBound} (the command's processes are ended first), or a process it
     *                          started could not be ended; an unchecked failure of {@code frames} is thrown as it is
     */
    @NonNull FramedExec runCommand(@NonNull InstanceSpec spec, @NonNull GuestCommand command,
                                   @NonNull ExecFrames frames) throws IOException;
}
