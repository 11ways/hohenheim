package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.runtime.CommandOutput;
import be.elevenways.hohenheim.server.runtime.ExecFollowSupport;
import be.elevenways.hohenheim.server.runtime.ExecSupport;
import be.elevenways.hohenheim.server.runtime.FramedExec;
import be.elevenways.hohenheim.server.runtime.GuestCannotHold;
import be.elevenways.hohenheim.server.runtime.GuestUnreachable;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.util.CommandWords;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Run an ARBITRARY command inside an instance's workload -- the surface that ENFORCES the
 * {@code exec} capability, and the reason the gate's "cannot run exec" rule is
 * a real refusal rather than a statement about a feature that does not exist.
 *
 * AIDEV-NOTE: exec is NOT console, and the split is the whole point of this class. The
 * console reaches the workload's OWN primary process over stdin (a game server's chat
 * console); exec starts a NEW program as an arbitrary user, which is root-in-container and
 * therefore a host-escape amplifier. They are separate handlers asking separate
 * capabilities. Conflating them was an earlier
 * defect.
 *
 * AIDEV-NOTE: there is deliberately NO automation-API lane and NO /manage surface. exec is
 * ADMIN-sensitivity, so a tenant can never delegate it or mint it into an API-key scope;
 * offering it on the tenant projection would make the delegated panel the widest door.
 */
public final class InstanceExec {

    /** Hard wall-clock cap on one exec run. */
    static final long EXEC_TIMEOUT_MS = 2 * 60 * 1000;

    /**
     * How long a FOLLOWED command is followed before its follower lets go of it (a database import of hours, a weekly
     * reindex); the command may run on past it.
     */
    public static final Duration FOLLOW_LIMIT = Duration.ofHours(24);

    /** How often a command followed again after a restart is read: its output stream did not survive the restart. */
    static final Duration FOLLOW_AGAIN_PACE = Duration.ofSeconds(2);

    /** How one exec run ended, stored as {@link #token()} under {@link HohenheimActivityAction#OUTCOME_KEY}. */
    public enum Ending {

        /** The command exited zero. */
        OK("ok"),

        /** The command exited non-zero, or the runtime refused or lost it. */
        FAILED("failed"),

        /** The run outlasted its limit; the command may still be running in the workload. */
        TIMED_OUT("timed_out"),

        /**
         * A stop was asked and the command's end could not be established; it may still be running in the workload.
         *
         * AIDEV-NOTE: its token is "stopped" because a stop only let go of the command when that token was first
         * stored (MB1, 2026-12-16): the words a stored fact reads with must stay true for it.
         */
        LET_GO("stopped"),

        /** A stop was asked and the command is established gone. */
        STOPPED("ended_on_request"),

        /**
         * Followed again after a restart, its end could not be established: its runtime no longer knows it, or did not
         * establish the command's own exit code.
         */
        UNKNOWN("unknown"),

        /** Its output ended before its runtime said how it exited, within its limit and unasked: its end is unknown. */
        LOST("lost");

        private final @NonNull String token;

        Ending(@NonNull String token) {
            this.token = token;
        }

        /** @return the stored token, the variant the history sentence matches on */
        public @NonNull String token() {
            return this.token;
        }
    }

    /** Output beyond this is truncated before it reaches a page. */
    private static final int OUTPUT_TAIL_LIMIT = 16 * 1024;

    /** The most of a followed run's last output its words carry, the run's read and a step's failure included. */
    private static final int WORDS_TAIL_LIMIT = 2 * 1024;
    private final @NonNull InstanceService instances;

    public InstanceExec() {
        this(new InstanceService());
    }

    public InstanceExec(@NonNull InstanceService instances) {
        this.instances = instances;
    }

    /** One completed exec run, as the page renders it. */
    public record Run(@NonNull String command, int exitCode, @NonNull String output) {

        public boolean succeeded() {
            return this.exitCode == 0;
        }
    }

    /**
     * Run {@code command} (its words as CommandWords reads them) inside
     * the instance's running workload.
     *
     * @throws Violations {@code instance_not_permitted} when the caller lacks {@code exec},
     *         {@code exec_command_required}, {@code command_unbalanced_quote}, {@code app_not_serving},
     *         {@code exec_unsupported}, {@code exec_failed}, a {@link GuestUnreachable} reason's own words
     */
    public @NonNull Run run(int instanceId, @NonNull String command) {
        Prepared prepared = this.prepare(instanceId, command);
        if (!(prepared.resolved().runtime() instanceof ExecSupport support)) {
            throw HohenheimViolations.instanceRefusal("exec_unsupported", prepared.resolved().row(), null);
        }

        // Recorded on the record, never only in a log line: an arbitrary command inside a tenant workload is exactly
        // the act an audit trail exists for.
        // AIDEV-NOTE: the attempt is recorded BEFORE the run and its ending after it, so a command that timed out or
        // whose runtime failed still leaves both. A timeout is the transport's SocketTimeoutException (the Docker
        // lane's deadline); any other refusal reads as FAILED.
        record(instanceId, Change.fact(HohenheimActivityAction.EXEC,
            Map.of(HohenheimActivityAction.COMMAND_KEY, command)));
        ExecSupport.ExecOutcome outcome;
        try {
            outcome = support.runExec(prepared.resolved().spec(), prepared.argv(), prepared.options(),
                EXEC_TIMEOUT_MS);
        } catch (IOException e) {
            recordEnding(instanceId, command, e instanceof SocketTimeoutException ? Ending.TIMED_OUT : Ending.FAILED);
            throw refusalOf(prepared, e);
        } catch (RuntimeException e) {
            recordEnding(instanceId, command, Ending.FAILED);
            throw e;
        }
        recordEnding(instanceId, command, outcome.succeeded() ? Ending.OK : Ending.FAILED);

        String output = outcome.outputTail();
        if (output.length() > OUTPUT_TAIL_LIMIT) {
            output = output.substring(output.length() - OUTPUT_TAIL_LIMIT);
        }
        return new Run(command, outcome.exitCode(), output);
    }

    /**
     * Runs {@code command} inside the instance's running workload as {@link #run} does, FOLLOWED: its output read as it
     * arrives, each complete line handed to {@code lines}, for up to {@code limit}, the heap holding only its end.
     *
     * AIDEV-NOTE: a stop (the closer handed to {@code stopWith}) lets go of the read, then ends the command and every
     * process it started (TERM, then KILL after the app's grace): the ending says stopped only once that is
     * established. The limit only lets go of the read, so a command past it may still be running.
     *
     * @param lines    takes each complete, non-blank line of output as it arrives, on this thread; null for none
     * @param stopWith takes the closer that stops the command, from any thread
     * @param started  told how to find the command again once it started (a run keeps it for a restart); null for
     *                 none
     * @throws Violations as {@link #run} does, and {@code exec_unsupported} for a runtime that cannot follow a command
     */
    public @NonNull Followed follow(int instanceId, @NonNull String command, @NonNull Duration limit,
                                    @Nullable Consumer<String> lines, @NonNull Consumer<Runnable> stopWith,
                                    @Nullable Consumer<FollowedCommand> started) {
        Prepared prepared = this.prepare(instanceId, command);
        if (!(prepared.resolved().runtime() instanceof ExecFollowSupport support)) {
            throw HohenheimViolations.instanceRefusal("exec_unsupported", prepared.resolved().row(), null);
        }
        record(instanceId, Change.fact(HohenheimActivityAction.EXEC,
            Map.of(HohenheimActivityAction.COMMAND_KEY, command)));
        Instant startedAt = Now.instant();
        AtomicBoolean asked = new AtomicBoolean();
        AtomicReference<String> execId = new AtomicReference<>();
        Tail tail = new Tail(lines);
        CommandOutput output = new CommandOutput(Long.MAX_VALUE, (stderr, text) -> tail.add(text));
        FramedExec framed;
        try {
            framed = support.followExec(prepared.resolved().spec(), prepared.argv(), prepared.options(),
                limit.toMillis(), output, (id, letGo) -> {
                    execId.set(id);
                    if (started != null) {
                        started.accept(new FollowedCommand(instanceId, id, command, startedAt));
                    }
                    stopWith.accept(() -> {
                        asked.set(true);
                        letGo.run();
                    });
                });
            output.finish();
        } catch (IOException e) {
            recordEnding(instanceId, command, Ending.FAILED);
            throw refusalOf(prepared, e);
        } catch (RuntimeException e) {
            recordEnding(instanceId, command, Ending.FAILED);
            throw e;
        }
        Ending ending;
        Integer exitCode = null;
        String outputTail = tail.text();
        if (framed.timedOut()) {
            ending = !asked.get() ? Ending.TIMED_OUT
                : ended(support, prepared.resolved(), execId.get()) ? Ending.STOPPED : Ending.LET_GO;
        } else if (execId.get() == null) {
            // Ended before its runtime named it: no reading but the stream's.
            exitCode = framed.exitCode();
            ending = exitCode == 0 ? Ending.OK : Ending.FAILED;
        } else {
            // The stream's end is not the command's: its runtime says whether and how the command ended.
            End end = awaitEnd(support, prepared.resolved(), execId.get(), startedAt.plus(limit), asked);
            exitCode = end.exitCode();
            ending = end.ending() == Ending.UNKNOWN ? Ending.LOST : end.ending();
            if (end.waited()) {
                outputTail = end.output();
            }
        }
        recordEnding(instanceId, command, ending);
        return new Followed(command, exitCode, outputTail, ending, limit);
    }

    /**
     * Follows a command a run started before its process ended (a restart) again, from what its run kept: its runtime
     * is read every {@link #FOLLOW_AGAIN_PACE} until it ended, its limit counted from its start passed, or a stop ended
     * it; its exit code and the end of its output are what its runtime kept of them.
     *
     * AIDEV-NOTE: the system follows it, not its caller (no request survives a restart), so nothing is checked or
     * started here: the command was the caller's, admitted when it started. A command its runtime no longer knows (a
     * daemon restart, the app made anew, the app gone), or whose own end its runtime did not establish (Docker's 126
     * for a stream it lost), ends {@link Ending#UNKNOWN}, never as success or failure.
     *
     * @param stopWith takes the closer that stops the command, from any thread
     */
    public @NonNull Followed followAgain(@NonNull FollowedCommand kept, @NonNull Duration limit,
                                         @NonNull Consumer<Runnable> stopWith) {
        AtomicBoolean asked = new AtomicBoolean();
        stopWith.accept(() -> asked.set(true));
        Resolved resolved;
        try {
            resolved = this.instances.resolve(ApplicationReleases.requireWorkloadIdOf(kept.instance()));
        } catch (RuntimeException unread) {
            // The app or its workload could not be read: where the command stands is not established.
            resolved = null;
        }
        End end = resolved != null && resolved.runtime() instanceof ExecFollowSupport support
            ? awaitEnd(support, resolved, kept.exec(), kept.started().plus(limit), asked)
            : new End(null, Ending.UNKNOWN, "", false);
        recordEnding(kept.instance(), kept.command(), end.ending());
        return new Followed(kept.command(), end.exitCode(), end.output(), end.ending(), limit);
    }

    /**
     * How a followed command ended as its runtime established it.
     *
     * @param output its output's end as the runtime kept it
     * @param waited whether it was read running first: its stream ended before it did
     */
    private record End(@Nullable Integer exitCode, @NonNull Ending ending, @NonNull String output, boolean waited) {
    }

    /**
     * @return the command's end, read from its runtime every {@link #FOLLOW_AGAIN_PACE} until it ended, the deadline
     *         passed or a stop ended it; {@link Ending#UNKNOWN} where its runtime cannot say
     */
    private static @NonNull End awaitEnd(@NonNull ExecFollowSupport support, @NonNull Resolved resolved,
                                         @NonNull String exec, @NonNull Instant deadline,
                                         @NonNull AtomicBoolean asked) {
        boolean waited = false;
        try {
            while (true) {
                ExecFollowSupport.ExecReading reading = support.readExec(resolved.spec(), exec);
                if (!reading.known()) {
                    return new End(null, Ending.UNKNOWN, "", waited);
                }
                if (!reading.running()) {
                    Integer exitCode = reading.exitCode();
                    return new End(exitCode, exitCode == null ? Ending.UNKNOWN : exitCode == 0 ? Ending.OK
                        : Ending.FAILED, reading.output(), waited);
                }
                waited = true;
                if (asked.get()) {
                    return new End(null, ended(support, resolved, exec) ? Ending.STOPPED : Ending.LET_GO, "", true);
                }
                if (!Now.instant().isBefore(deadline)) {
                    return new End(null, Ending.TIMED_OUT, "", true);
                }
                Pace.sleep(FOLLOW_AGAIN_PACE, asked::get);
            }
        } catch (IOException | RuntimeException unread) {
            // Its daemon could not be asked: where the command stands is not established.
            return new End(null, Ending.UNKNOWN, "", waited);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Following " + exec + " was interrupted", interrupted);
        }
    }

    /** @return whether the command was ended and established gone, within the grace its app stops with */
    private static boolean ended(@NonNull ExecFollowSupport support, @NonNull Resolved resolved,
                                 @Nullable String execId) {
        if (execId == null) {
            return false;
        }
        try {
            return support.endExec(resolved.spec(), execId,
                Duration.ofSeconds(WorkloadStop.of(resolved.row()).graceSeconds()));
        } catch (IOException unread) {
            return false;
        }
    }

    /** What every exec run checks and resolves before it runs: the gate, the words, the serving workload. */
    private @NonNull Prepared prepare(int instanceId, @NonNull String command) {
        // The gate, FIRST and on the funnel: nothing about the instance is resolved for a
        // caller who may not exec, so this is not an existence oracle either.
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.EXEC);

        List<String> argv = CommandWords.split(command, "command");
        if (argv.isEmpty()) {
            throw Violations.ofField("command", command,
                HohenheimMicrocopy.VIOLATIONS.of("exec_command_required"));
        }

        // An application runs nothing itself: the command runs in the release serving it.
        Resolved resolved = this.instances.resolve(ApplicationReleases.requireWorkloadIdOf(instanceId));
        InstanceOperationGuard.requireOperable(resolved.row());
        // The workload's own home, as its spec declares it (a workspace: its home volume); a kind declaring none
        // keeps what the runtime gives its user.
        return new Prepared(argv, resolved, ExecSupport.ExecOptions.inHome(resolved.spec().home()));
    }

    /** @return the refusal of a run the runtime could not carry out */
    private static @NonNull Violations refusalOf(@NonNull Prepared prepared, @NonNull IOException e) {
        Violations unable = GuestUnreachable.refusalOf(e);
        if (unable == null) {
            unable = GuestCannotHold.refusalOf(e);
        }
        return unable != null ? unable
            : HohenheimViolations.instanceRefusal("exec_failed", prepared.resolved().row(), e);
    }

    /** One run's words, workload and options, checked. */
    private record Prepared(@NonNull List<String> argv, @NonNull Resolved resolved,
                            ExecSupport.@NonNull ExecOptions options) {
    }

    /**
     * How to find a followed command again after the follower's process ended: what its run keeps
     * ({@code OperationCall.keepToResume}).
     *
     * @param instance the app it runs in
     * @param exec     its runtime's id
     * @param started  when it started, which its limit counts from
     */
    public record FollowedCommand(int instance, @NonNull String exec, @NonNull String command,
                                  @NonNull Instant started) {

        private static final String INSTANCE = "instance";
        private static final String EXEC = "exec";
        private static final String COMMAND = "command";
        private static final String STARTED = "started";

        /** @return the state a run keeps */
        public @NonNull Map<String, Object> state() {
            Map<String, Object> state = new LinkedHashMap<>();
            state.put(INSTANCE, this.instance);
            state.put(EXEC, this.exec);
            state.put(COMMAND, this.command);
            state.put(STARTED, this.started.toString());
            return state;
        }

        /**
         * @return the command a run kept
         * @throws IllegalArgumentException for a state that names none
         */
        public static @NonNull FollowedCommand of(@NonNull Map<String, Object> state) {
            Integer instance = RawValues.parsedInt(state.get(INSTANCE));
            if (instance == null || !(state.get(EXEC) instanceof String exec) || exec.isBlank()
                    || !(state.get(COMMAND) instanceof String command) || !(state.get(STARTED) instanceof String at)) {
                throw new IllegalArgumentException("A followed command's kept state names no command: " + state);
            }
            try {
                return new FollowedCommand(instance, exec, command, Instant.parse(at));
            } catch (DateTimeParseException malformed) {
                throw new IllegalArgumentException("A followed command's kept start is no instant: " + at, malformed);
            }
        }
    }

    /**
     * One followed run as it ended.
     *
     * @param exitCode   the command's exit code; null when it was not established (let go of, stopped, unknown)
     * @param outputTail the end of what it printed, both streams in the order they arrived; for a command followed
     *                   again, the end its runtime kept, empty where it kept none
     * @param limit      how long it was followed at most
     */
    public record Followed(@NonNull String command, @Nullable Integer exitCode, @NonNull String outputTail,
                           @NonNull Ending ending, @NonNull Duration limit) {

        /** @return how it ended in words, with the end of its output when it printed any */
        public @NonNull Microcopy words() {
            Microcopy ended = HohenheimMicrocopy.INSTANCE_EXEC.of("followed_ended")
                .withArg("outcome", this.ending.token())
                .withArg("command", this.command)
                .withArg("hours", this.limit.toHours());
            if (this.exitCode != null) {
                ended = ended.withArg("exit", this.exitCode);
            }
            String last = this.outputTail.strip();
            if (last.isEmpty()) {
                return ended;
            }
            if (last.length() > WORDS_TAIL_LIMIT) {
                last = last.substring(last.length() - WORDS_TAIL_LIMIT);
            }
            return HohenheimMicrocopy.INSTANCE_EXEC.of("followed_output").withArg("ended", ended)
                .withArg("output", last);
        }

        /**
         * @return the run of a command that exited zero, as the exec tab and a tool answer it
         * @throws Unfinished for an exit code other than zero, a timeout or a stop, in {@link #words()}: anything but
         *                    a zero exit is a failure here
         * @throws DomainRefusal {@code OUTCOME_UNKNOWN} in {@link #words()} for an end that was not established
         */
        public InstanceOperations.@NonNull ExecRun finished() {
            return switch (this.ending) {
                case OK -> new InstanceOperations.ExecRun(Objects.requireNonNull(this.exitCode), this.outputTail);
                case UNKNOWN, LOST -> throw new DomainRefusal(ZenitRefusalReason.OUTCOME_UNKNOWN,
                    "the end of " + this.command + " could not be established", this.words());
                case FAILED, TIMED_OUT, LET_GO, STOPPED -> throw new Unfinished(this);
            };
        }
    }

    /**
     * A followed command that did not exit zero: a run or a schedule step ends FAILED in its words.
     *
     * AIDEV-NOTE: the refusal is the CAUSE: the work was tried, so the run failed rather than being refused. A
     * schedule step throws the refusal itself ({@link #refusal()}): the step's command takes any other exception for an
     * end nobody knows (Commands), and a retriable refusal is what fails a step.
     *
     * AIDEV-NOTE: a background run's first follow is a command outside a transaction too, where Commands takes this
     * exception for an end nobody knows: such a run ended ABANDONED until 2026-12-17 (LE9). Its handler throws
     * OperationRuns.failed in the same words instead (InstanceOperationHandlers.endFollowed).
     */
    public static final class Unfinished extends RuntimeException {

        Unfinished(@NonNull Followed run) {
            this(diagnostic(run), run);
        }

        private Unfinished(@NonNull String diagnostic, @NonNull Followed run) {
            super(diagnostic, new DomainRefusal(HohenheimRefusalReason.COMMAND_UNFINISHED, diagnostic, run.words()),
                false, false);
        }

        /** @return the refusal that says how the command ended, its exit code and the end of its output */
        public @NonNull DomainRefusal refusal() {
            return (DomainRefusal) getCause();
        }

        private static @NonNull String diagnostic(@NonNull Followed run) {
            return "the command " + run.ending().token() + (run.exitCode() == null ? ""
                : " with exit code " + run.exitCode());
        }
    }

    /**
     * The end of a followed run's output, kept within {@link #OUTPUT_TAIL_LIMIT}, each complete line handed on as it
     * arrives.
     */
    private static final class Tail {

        private final @Nullable Consumer<String> lines;
        private final StringBuilder kept = new StringBuilder();
        private final StringBuilder line = new StringBuilder();

        private Tail(@Nullable Consumer<String> lines) {
            this.lines = lines;
        }

        private void add(@NonNull String text) {
            this.kept.append(text);
            if (this.kept.length() > OUTPUT_TAIL_LIMIT) {
                this.kept.delete(0, this.kept.length() - OUTPUT_TAIL_LIMIT);
            }
            if (this.lines == null) {
                return;
            }
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c != '\n' && c != '\r') {
                    this.line.append(c);
                    continue;
                }
                String done = this.line.toString().strip();
                this.line.setLength(0);
                if (!done.isEmpty()) {
                    this.lines.accept(done);
                }
            }
            // A line that never ends (a progress bar) is not kept whole.
            if (this.line.length() > OUTPUT_TAIL_LIMIT) {
                this.line.delete(0, this.line.length() - OUTPUT_TAIL_LIMIT);
            }
        }

        private @NonNull String text() {
            return this.kept.toString();
        }
    }

    /** Records how the run of {@code command} ended. */
    private static void recordEnding(int instanceId, @NonNull String command, @NonNull Ending ending) {
        record(instanceId, Change.fact(HohenheimActivityAction.EXEC_ENDED, Map.of(
            HohenheimActivityAction.COMMAND_KEY, command, HohenheimActivityAction.OUTCOME_KEY, ending.token())));
    }

    private static void record(int instanceId, @NonNull Change change) {
        History.event(Models.get(InstanceModel.class), instanceId, change);
    }
}
