package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.SystemUsers;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;
import be.elevenways.zenit.common.orm.datasource.Row;
import java.time.Duration;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * THE way this controller runs a shell snippet on a host it manages: locally for a local
 * host, over the pinned ssh lane for an ssh one.
 *
 * AIDEV-NOTE: this is a SEAM, not a convenience. Everything that has to read or change the
 * host filesystem (the volume-backend probe, the btrfs volume operations) goes through it,
 * which is what lets a unit test hand those mechanisms a fake shell and assert on the
 * COMMANDS instead of needing a real kernel. A second hand-rolled Subprocess beside it
 * would put half of that behaviour outside every test that matters.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public interface HostShell {

    /** How long a single snippet may take before the host counts as unanswerable. */
    long TIMEOUT_SECONDS = 20;

    /** One command's outcome; the text is stdout plus stderr, whichever spoke. */
    record Result(int exitCode, @NonNull String text) {

        public boolean ok() {
            return this.exitCode == 0;
        }
    }

    /** Run one shell snippet and report its outcome; never throws for a failing command. */
    default @NonNull Result run(@NonNull String script) {
        return run(script, TIMEOUT_SECONDS);
    }

    /**
     * Runs one snippet for what it prints.
     *
     * @param what what it reads, as its failure names it ({@code the server's routes})
     * @return its text, stdout plus stderr
     * @throws IOException when it fails: no answer is no reading
     */
    default @NonNull String read(@NonNull String script, @NonNull String what) throws IOException {
        Result read = this.run(script);
        if (!read.ok()) {
            throw new IOException(what + " could not be read (" + read.text().trim() + ")");
        }
        return read.text();
    }

    /**
     * Run one shell snippet under an explicit wall-clock cap.
     *
     * AIDEV-NOTE: the cap is an ARGUMENT because building a runtime image on a host takes
     * minutes while a filesystem probe must never hang a preflight for more than seconds.
     * One constant could only be wrong for one of them, and the direction it would be
     * wrong in (a probe that blocks boot) is the worse one.
     */
    @NonNull Result run(@NonNull String script, long timeoutSeconds);

    /** How long one payload transfer (a volume's contents) may take. */
    long PAYLOAD_TIMEOUT_SECONDS = 3600;

    /**
     * Run one snippet whose stdout IS a binary payload, written into {@code sink} as it arrives; the result's text is
     * stderr.
     *
     * AIDEV-NOTE: a default that refuses, so a test's lambda shell (scripts and text only) stays a lambda; the
     * process shell is the one that streams.
     *
     * AIDEV-NOTE: the sink is the caller's and is flushed, never closed: a payload streams into one entry of an
     * archive being written (a backup's folders, InstanceBackups) as well as into a file its caller opened.
     *
     * AIDEV-NOTE: bounded by how long no byte moves, never by how long the whole takes: a backup's folder is read as
     * fast as its storage takes it, and 48 GB over a slow way takes longer than any fixed time guessed here.
     *
     * @param maxBytes       cap on the payload, enforced while it arrives
     * @param timeoutSeconds how long it may move nothing, the sink's own taking of a byte included
     */
    default @NonNull Result runReading(@NonNull String script, @NonNull OutputStream sink, long maxBytes,
                                       long timeoutSeconds) {
        return new Result(1, "this shell cannot stream a payload");
    }

    /** Run one snippet with the file {@code source} as its stdin; the result's text is stdout plus stderr. */
    default @NonNull Result runFeeding(@NonNull String script, @NonNull Path source, long timeoutSeconds) {
        try (InputStream input = Files.newInputStream(source)) {
            return runFeeding(script, input, timeoutSeconds);
        } catch (IOException failed) {
            return new Result(1, String.valueOf(failed.getMessage()));
        }
    }

    /**
     * Run one snippet with {@code source} as its stdin, read as the snippet reads it; the caller closes it.
     *
     * @return the result; its text is stdout plus stderr
     */
    default @NonNull Result runFeeding(@NonNull String script, @NonNull InputStream source, long timeoutSeconds) {
        return new Result(1, "this shell cannot stream a payload");
    }

    /**
     * Run one snippet with {@code input} as its whole stdin: a credential a helper arm reads there reaches no
     * argument, process list or log on the way.
     *
     * AIDEV-NOTE: a default that refuses, as {@link #runReading} does: a test's lambda shell stays a lambda, and a
     * shell that answers it records what it was given.
     */
    default @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
        return new Result(1, "this shell cannot give a snippet its input");
    }

    /**
     * Starts one snippet whose stdin and stdout stay open to the caller while it runs (a relay to a connection on the
     * host), stopped once {@code timeout} passed; the caller closes it.
     *
     * AIDEV-NOTE: a default that refuses, as {@link #runReading} does: a test's lambda shell stays a lambda.
     *
     * @return the running snippet, null when this shell cannot start one or the start was refused
     */
    default @Nullable RunningProcess start(@NonNull String script, @NonNull Duration timeout) {
        return null;
    }

    /**
     * Starts a long program this process follows to its end and stops itself, as {@link #start} does, except that a
     * stop gives it {@code stopGrace} after SIGTERM and the JVM's exit leaves it to its follower's ordered stop.
     *
     * AIDEV-NOTE: on a machine reached by ssh the local process is the ssh client: signalling it stops nothing there,
     * so the follower stops the program on its machine itself, by its identity (SpeedProgram.ask).
     *
     * @return the running program, null when this shell cannot start one or the start was refused
     */
    default @Nullable RunningProcess startFollowed(@NonNull String script, @NonNull Duration timeout,
                                                  @NonNull Duration stopGrace) {
        return null;
    }

    /**
     * Whether snippets already run as root on the host, so a privileged command needs no
     * {@code sudo} in front of it.
     *
     * AIDEV-NOTE: the controller runs UNPRIVILEGED by design (deploy-native.md: narrow
     * sudoers grants, never a root service), and the local lane is a plain
     * {@code sh -c} as the service user. The btrfs volume lane, however, is root work by
     * nature -- chown to a workspace's foreign uid, qgroup limits, subvolume delete and
     * snapshot all refuse to an ordinary user -- so a consumer that must act as root asks
     * this and goes through {@link PrivilegedHelper} (legacy: {@code sudo -n} per binary,
     * see {@code BtrfsVolumeOperations.privileged}).
     * A denied {@code sudo -n} fails loudly with sudo's own text, never silently, which
     * is what turned the starfleet {@code volume_own_failed} into a named sudoers gap.
     * The ssh lane counts as root only when the pinned target logs in as root.
     */
    default boolean elevated() {
        return true;
    }

    /** The {@code sudo -n } prefix a privileged command needs on this shell, or nothing. */
    default @NonNull String sudo() {
        return this.elevated() ? "" : "sudo -n ";
    }

    /** @return the machine this shell reaches, the key of work held once per machine: its ssh target, "" for ours */
    default @NonNull String machine() {
        return "";
    }

    /** The shell for an inventoried host record. */
    static @NonNull HostShell forHost(@NonNull Row server) {
        return SHELLS.require().of(server);
    }

    /** The shell of the controller's own machine. */
    static @NonNull HostShell local() {
        return SHELLS.require().of(null);
    }

    /**
     * The machine a record's shell reaches: its ssh target, null for the controller's own machine. Records naming one
     * machine share everything on it, its privileged helper first (a Docker and an Incus record of one server).
     */
    static @Nullable String machineOf(@NonNull Row server) {
        return HostModel.hasSshLane(server) ? String.valueOf((Object) server.get(HostModel.SSH_TARGET)).trim() : null;
    }

    /** Opens the shell of a host record, or of the controller's own machine for none. */
    interface Shells {

        /** @return the shell of {@code server}, the controller's own machine's for null */
        @NonNull HostShell of(@Nullable Row server);
    }

    /**
     * The seam behind {@link #forHost} and {@link #local}: the process shell, local or over the host's pinned ssh lane.
     *
     * AIDEV-NOTE: the same seam shape as {@code VolumeOperations.HOSTS}: a journey hands one host a shell that answers
     * what its machine would (a program missing there) while every other host keeps its real one.
     */
    PlatformSeam<Shells> SHELLS = PlatformSeam.withDefault(Shells.class, ProcessHostShell::new);

    /**
     * POSIX single-quoting, THE shell quoter of this controller: one shell word for any text, an embedded quote
     * closed, escaped and reopened, null and empty both the empty word.
     *
     * AIDEV-NOTE: the one home: the workspace checkout script, the git ssh command and the live Incus exec used to
     * spell the same expression by hand; HostShellQuoteTest pins what they relied on.
     */
    static @NonNull String quote(@Nullable String value) {
        String text = value == null ? "" : value;
        return "'" + text.replace("'", "'\\''") + "'";
    }

    /** @return each value quoted for the shell, each preceded by one space, ready to follow a command */
    static @NonNull String quoteEach(@NonNull Collection<String> values) {
        StringBuilder quoted = new StringBuilder();
        for (String value : values) {
            quoted.append(' ').append(quote(value));
        }
        return quoted.toString();
    }

    /** The process-backed implementation; local argv or the pinned ssh argv. */
    final class ProcessHostShell implements HostShell {

        /** Cap on the captured output of one snippet; the rest is read and discarded. */
        private static final int MAX_OUTPUT_CHARS = 1024 * 1024;

        private final @Nullable Row server;

        ProcessHostShell(@Nullable Row server) {
            this.server = server;
        }

        @Override
        public boolean elevated() {
            String target = this.server == null ? null : machineOf(this.server);
            if (target != null) {
                return target.startsWith("root@");
            }
            return SystemUsers.daemonRunsAsRoot();
        }

        @Override
        public @NonNull String machine() {
            String target = this.server == null ? null : machineOf(this.server);
            return target == null ? "" : target;
        }

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            List<String> argv = argvFor(script, Duration.ofSeconds(timeoutSeconds), 0);
            if (argv.isEmpty()) {
                return new Result(1, "no ssh lane could be built for this host");
            }

            // AIDEV-NOTE: Subprocess drains the output on its own thread and enforces
            // the deadline with the wait, never a read. Reading inline made the timeout
            // decorative -- readAllBytes blocks until the pipe closes, so a snippet that never
            // finished was waited on forever; a runtime-image build runs for minutes through
            // here, which is where that would have shown up as a thread nobody can free.
            return outcomeOf(argv, Subprocess.of(argv)
                .mergeStderr()
                .collectStdout(MAX_OUTPUT_CHARS), timeoutSeconds, false);
        }

        @Override
        public @NonNull Result runReading(@NonNull String script, @NonNull OutputStream sink, long maxBytes,
                                          long timeoutSeconds) {
            List<String> argv = argvFor(script, null, 0);
            if (argv.isEmpty()) {
                return new Result(1, "no ssh lane could be built for this host");
            }
            // The cap wraps the caller's sink without owning it: Subprocess flushes it at the end and closes nothing.
            return outcomeOf(argv, Subprocess.of(argv)
                .stdoutTo(new CappedSink(sink, maxBytes))
                .stderrLimit(MAX_OUTPUT_CHARS), timeoutSeconds, true);
        }

        @Override
        public @NonNull Result runFeeding(@NonNull String script, @NonNull InputStream source, long timeoutSeconds) {
            List<String> argv = argvFor(script, null, 0);
            if (argv.isEmpty()) {
                return new Result(1, "no ssh lane could be built for this host");
            }
            return outcomeOf(argv, Subprocess.of(argv)
                .stdin(source)
                .mergeStderr()
                .collectStdout(MAX_OUTPUT_CHARS), timeoutSeconds, false);
        }

        @Override
        public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
            byte[] given = input.getBytes(StandardCharsets.UTF_8);
            List<String> argv = argvFor(script, Duration.ofSeconds(timeoutSeconds), given.length);
            if (argv.isEmpty()) {
                return new Result(1, "no ssh lane could be built for this host");
            }
            return outcomeOf(argv, Subprocess.of(argv)
                .stdin(given)
                .mergeStderr()
                .collectStdout(MAX_OUTPUT_CHARS), timeoutSeconds, false);
        }

        @Override
        public @Nullable RunningProcess start(@NonNull String script, @NonNull Duration timeout) {
            return this.started(script, timeout, Duration.ZERO, false);
        }

        @Override
        public @Nullable RunningProcess startFollowed(@NonNull String script, @NonNull Duration timeout,
                                                      @NonNull Duration stopGrace) {
            return this.started(script, timeout, stopGrace, true);
        }

        private @Nullable RunningProcess started(@NonNull String script, @NonNull Duration timeout,
                                                 @NonNull Duration stopGrace, boolean followed) {
            List<String> argv = argvFor(script, null, 0);
            if (argv.isEmpty()) {
                return null;
            }
            try {
                Subprocess process = Subprocess.of(argv)
                    .stdinPipe()
                    .streamStdout()
                    .stderrLimit(MAX_OUTPUT_CHARS)
                    .timeout(timeout)
                    .stopGrace(stopGrace);
                return (followed ? process.ownerStopsAtExit() : process).start();
            } catch (RuntimeException refused) {
                Blast.log("HostShell: could not start a snippet:", refused.getMessage());
                return null;
            }
        }

        /**
         * AIDEV-NOTE: a snippet shares the host's ssh connection as Docker calls do when SshMasters.shares lets it: by
         * how long it may hold its session and how much it hands on stdin, never by what it carries (a keytab or a
         * ruleset rides the same encrypted connection either way). One allowed minutes (a runtime image's build, a
         * pool's change), more than SshMasters.SHARED_STDIN_MAX on stdin, a payload streamed in or out and a relay
         * each connect on their own, so none holds one of the sessions sshd lets a master open. The privileged helper
         * goes through here, so its arms follow the same rule by their caps and inputs.
         *
         * @param cap        what the snippet is allowed, null for a streamed payload or a relay, which never shares
         * @param stdinBytes what it is handed on stdin as a whole
         */
        private @NonNull List<String> argvFor(@NonNull String script, @Nullable Duration cap, long stdinBytes) {
            return this.server != null && machineOf(this.server) != null
                ? sshArgv(this.server, script, cap, stdinBytes)
                : List.of("sh", "-c", script);
        }

        /**
         * @param argv       what ran: a shared call that ran out of its time has its master judged (SshMasters.timedOut)
         * @param stderrText whether the result's text is stderr (stdout carried a payload, whose time is judged by its
     *                   progress)
         */
        private static @NonNull Result outcomeOf(@NonNull List<String> argv, @NonNull Subprocess process,
                                                 long timeoutSeconds, boolean stderrText) {
            try {
                Duration bound = Duration.ofSeconds(timeoutSeconds);
                ProcessOutcome result = (stderrText ? process.idleTimeout(bound) : process.timeout(bound))
                    .stopGrace(Duration.ZERO)
                    .runChecked();
                if (result.termination() == Termination.TIMED_OUT) {
                    SshMasters.timedOut(argv);
                    return new Result(1, "the host command timed out");
                }
                if (result.failure() != null) {
                    return new Result(1, reasonOf(result.failure()));
                }
                return new Result(result.exitCode(),
                    (stderrText ? result.stderr() : result.stdout()).text().trim());
            } catch (InterruptedIOException interrupted) {
                return new Result(1, "the host command was interrupted");
            } catch (IOException failed) {
                return new Result(1, reasonOf(failed));
            }
        }

        /**
         * AIDEV-NOTE: a failed payload sink is wrapped by Subprocess as "writing the stdout of sh failed", its own
         * refusal the cause: the words name each cause after it, or an operator reads no reason (2026-12-18: a 68.7
         * GB backup's cipher bound reached Gobelijn's panel as that line alone).
         *
         * @return the messages of {@code failure} and its causes that carry one, outermost first, each once
         */
        static @NonNull String reasonOf(@NonNull Throwable failure) {
            List<String> messages = new ArrayList<>();
            AsyncFailures.forEachCause(failure, cause -> {
                String message = cause.getMessage();
                if (message != null && !messages.contains(message)) {
                    messages.add(message);
                }
            });
            return messages.isEmpty() ? failure.getClass().getSimpleName() : String.join(": ", messages);
        }

        private static @NonNull List<String> sshArgv(@NonNull Row server, @NonNull String script,
                                                     @Nullable Duration cap, long stdinBytes) {
            try {
                List<String> command = List.of("sh", "-c", quote(script));
                return cap == null ? HostKeys.sshArgv(server, command)
                    : HostKeys.sshArgv(server, command, cap, stdinBytes);
            } catch (RuntimeException refusal) {
                // An unpinned host cannot be reached at all; that refusal is the verdict.
                Blast.log("HostShell: cannot reach host", server.get(HostModel.NAME),
                    "-", refusal.getMessage());
                return List.of();
            }
        }

        /** A payload sink that fails the transfer once it would pass its cap. */
        private static final class CappedSink extends FilterOutputStream {

            private final long maxBytes;
            private long written;

            CappedSink(@NonNull OutputStream target, long maxBytes) {
                super(target);
                this.maxBytes = maxBytes;
            }

            @Override
            public void write(int b) throws IOException {
                count(1);
                this.out.write(b);
            }

            @Override
            public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
                count(length);
                this.out.write(bytes, offset, length);
            }

            private void count(int length) throws IOException {
                this.written += length;
                if (this.written > this.maxBytes) {
                    throw new IOException("the payload passed its cap of " + this.maxBytes + " bytes");
                }
            }
        }
    }
}
