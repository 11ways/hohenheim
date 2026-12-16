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
import be.elevenways.hohenheim.server.runtime.GuestUnreachable;
import be.elevenways.hohenheim.server.util.CommandWords;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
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

    /** How one exec run ended, stored as {@link #token()} under {@link HohenheimActivityAction#OUTCOME_KEY}. */
    public enum Ending {

        /** The command exited zero. */
        OK,

        /** The command exited non-zero, or the runtime refused or lost it. */
        FAILED,

        /** The run outlasted its limit; the command may still be running in the workload. */
        TIMED_OUT,

        /** A followed run's follower let go of it on request; the command may still be running in the workload. */
        STOPPED;

        /** @return the stored token, the variant the history sentence matches on */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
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
     * AIDEV-NOTE: letting go (the limit, or the closer handed to {@code stopWith}) ends the read only; the Engine API
     * has no exec kill, so the ending says the command may still be running rather than claiming it stopped.
     *
     * @param lines    takes each complete, non-blank line of output as it arrives, on this thread; null for none
     * @param stopWith takes the closer that lets go of the command at once, from any thread
     * @throws Violations as {@link #run} does, and {@code exec_unsupported} for a runtime that cannot follow a command
     */
    public @NonNull Followed follow(int instanceId, @NonNull String command, @NonNull Duration limit,
                                    @Nullable Consumer<String> lines, @NonNull Consumer<Runnable> stopWith) {
        Prepared prepared = this.prepare(instanceId, command);
        if (!(prepared.resolved().runtime() instanceof ExecFollowSupport support)) {
            throw HohenheimViolations.instanceRefusal("exec_unsupported", prepared.resolved().row(), null);
        }
        record(instanceId, Change.fact(HohenheimActivityAction.EXEC,
            Map.of(HohenheimActivityAction.COMMAND_KEY, command)));
        AtomicBoolean asked = new AtomicBoolean();
        Tail tail = new Tail(lines);
        CommandOutput output = new CommandOutput(Long.MAX_VALUE, (stderr, text) -> tail.add(text));
        FramedExec framed;
        try {
            framed = support.followExec(prepared.resolved().spec(), prepared.argv(), prepared.options(),
                limit.toMillis(), output, closer -> stopWith.accept(() -> {
                    asked.set(true);
                    closer.run();
                }));
            output.finish();
        } catch (IOException e) {
            recordEnding(instanceId, command, Ending.FAILED);
            throw refusalOf(prepared, e);
        } catch (RuntimeException e) {
            recordEnding(instanceId, command, Ending.FAILED);
            throw e;
        }
        Ending ending = !framed.timedOut() ? framed.exitCode() == 0 ? Ending.OK : Ending.FAILED
            : asked.get() ? Ending.STOPPED : Ending.TIMED_OUT;
        recordEnding(instanceId, command, ending);
        return new Followed(command, framed.exitCode(), tail.text(), ending, limit);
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
        Violations unreachable = GuestUnreachable.refusalOf(e);
        return unreachable != null ? unreachable
            : HohenheimViolations.instanceRefusal("exec_failed", prepared.resolved().row(), e);
    }

    /** One run's words, workload and options, checked. */
    private record Prepared(@NonNull List<String> argv, @NonNull Resolved resolved,
                            ExecSupport.@NonNull ExecOptions options) {
    }

    /**
     * One followed run as it ended.
     *
     * @param exitCode   the command's exit code; -1 when it was let go of before it exited
     * @param outputTail the end of what it printed, both streams in the order they arrived
     * @param limit      how long it was followed at most
     */
    public record Followed(@NonNull String command, int exitCode, @NonNull String outputTail, @NonNull Ending ending,
                           @NonNull Duration limit) {

        /** @return how it ended in words, with the end of its output when it printed any */
        public @NonNull Microcopy words() {
            Microcopy ended = HohenheimMicrocopy.INSTANCE_EXEC.of("followed_ended")
                .withArg("outcome", this.ending.token())
                .withArg("command", this.command)
                .withArg("exit", this.exitCode)
                .withArg("hours", this.limit.toHours());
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

        /** @return the run as the exec tab and a tool answer it */
        public InstanceOperations.@NonNull ExecRun result() {
            return new InstanceOperations.ExecRun(this.exitCode, this.outputTail);
        }

        /**
         * @return {@link #result()} of a command that exited zero
         * @throws Unfinished for any other ending, in {@link #words()}: an exit code other than zero is a failure here
         */
        public InstanceOperations.@NonNull ExecRun finished() {
            if (this.ending != Ending.OK) {
                throw new Unfinished(this);
            }
            return this.result();
        }
    }

    /**
     * A followed command that did not exit zero: a run or a schedule step ends FAILED in its words.
     *
     * AIDEV-NOTE: the refusal is the CAUSE, as ServerProgramInstall.NotInstalled carries it: the work was tried, so
     * the run failed rather than being refused.
     */
    public static final class Unfinished extends RuntimeException {

        Unfinished(@NonNull Followed run) {
            super("the command " + run.ending().token() + " with exit code " + run.exitCode(),
                new DomainRefusal(HohenheimRefusalReason.COMMAND_UNFINISHED, "the command did not exit zero",
                    run.words()), false, false);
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
