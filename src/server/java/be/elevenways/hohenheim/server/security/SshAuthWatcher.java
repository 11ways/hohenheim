package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.common.time.OfficeZone;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.function.BiConsumer;

/**
 * SSH brute-force detection: tails the local sshd journal and feeds every recognized
 * authentication failure to the SAME {@link ThreatScorer} that scores hostname scanning,
 * so crossing the threshold produces an ordinary auto-ban row through the ordinary funnel
 * (this installation's own addresses are never scored, and the auto-ban budget applies because
 * it lives at that funnel). This is what replaces fail2ban.
 *
 * AIDEV-NOTE: the CHILD-PROCESS LIFECYCLE is the whole risk here, so it is stated once.
 * We spawn {@code journalctl -f -n 0 -o cat -t sshd -t sshd-session -t sshd-auth} and read its stdout line by line on
 * one platform thread. {@code -n 0} means the follow starts at NOW: replaying the journal's
 * backlog at every boot would re-score attacks that are hours old and mass-ban on a
 * restart loop. The child is a long-lived pipe, so three failure modes are handled
 * explicitly and none of them may become a crash loop: (1) journalctl cannot be executed
 * or the journal is unreadable -- the service user is not in the systemd-journal group --
 * which shows up as an IMMEDIATE non-zero exit, is reported ONCE per distinct message and
 * lands in {@link #snapshot()} for the dashboard; (2) the child dies later (log rotation,
 * systemd restart), which is retried with 1s doubling to 60s, the delay resetting after a
 * run that stayed up a full minute; (3) shutdown, where {@link #stop()} stops the child
 * so the JVM never leaves an orphan journalctl behind. Everything the watcher can do is
 * OBSERVATION: it never touches nftables or the bans table itself.
 *
 * @author Jelle De Loecker
 * @since  0.3.0
 */
public final class SshAuthWatcher {

    /** THE process-wide watcher; boot decides whether it ever starts. */
    public static final SshAuthWatcher INSTANCE = new SshAuthWatcher();

    /**
     * The syslog identifiers sshd logs under. OpenSSH 9.8 split the daemon into
     * {@code sshd} (the listener), {@code sshd-session} (one per connection, where every
     * authentication failure is logged since then) and {@code sshd-auth} (10.0+). Tailing
     * only {@code sshd} on such a host watches the listener's dozen lines a day and bans
     * nobody, which is exactly what happened on Debian 13 (see SshAuthWatchTest).
     */
    static final List<String> IDENTIFIERS = List.of("sshd", "sshd-session", "sshd-auth");

    /** The follow starts at NOW: a backlog replay would mass-ban on every restart. */
    static final List<String> COMMAND = buildCommand();

    private static @NonNull List<String> buildCommand() {
        List<String> command = new java.util.ArrayList<>(List.of(ServerPrograms.JOURNALCTL.command(), "-f", "-n", "0",
            "-o", "short-unix"));
        for (String identifier : IDENTIFIERS) {
            command.add("-t");
            command.add(identifier);
        }
        return List.copyOf(command);
    }

    /**
     * Reads of before the start who signed in, over the days that speaks for its address, and which logins failed,
     * over the days those count.
     *
     * AIDEV-NOTE: what failed before is only counted ({@link LoginTries}), never scored: see the class note on replays.
     * Without -q, which hides that this user may not read the system's journal.
     */
    static final List<String> PAST_COMMAND = buildPastCommand();

    private static @NonNull List<String> buildPastCommand() {
        List<String> command = new java.util.ArrayList<>(List.of(ServerPrograms.JOURNALCTL.command(), "--no-pager",
            "-o", "short-unix", "--since", "-" + KnownPeople.REMEMBERED_DAYS + "d", "-g", "^(Accepted |Failed "
                + "|Invalid user |error: maximum authentication |Connection (closed|reset) by (invalid|authenticating) "
                + "|Disconnected from authenticating )"));
        for (String identifier : IDENTIFIERS) {
            command.add("-t");
            command.add(identifier);
        }
        return List.copyOf(command);
    }

    private static final Backoff PAST_AGAIN = Backoff.exponential(Duration.ofMinutes(1), 2, Duration.ofHours(1));

    private static final Backoff SUPERVISION =
            Backoff.exponential(Duration.ofSeconds(1), 2, Duration.ofSeconds(60));

    /** A run that lasted this long is a healthy one; the next failure restarts the ladder. */
    private static final long HEALTHY_RUN_MS = 60_000;

    /** How long {@link #stop} waits for the supervising thread to end. */
    private static final long STOP_TIMEOUT_MS = 5_000L;

    /** How the watcher starts its child; injectable so tests never spawn journalctl. */
    public interface Journal {
        @NonNull RunningProcess start() throws IOException;
    }

    /** What the watch tells besides each line to score. */
    interface Logins {

        /**
         * One line of a login that did not work, of which sshd writes several.
         *
         * @param live whether it was written just now, false for one of before the start
         */
        default void failed(SshAuthLine.@NonNull Signal line, @NonNull Instant at, boolean live) {
        }

        /** A connection left before it signed in. */
        default void left(SshAuthLine.@NonNull Connection connection, @NonNull Instant at, boolean live) {
        }

        /** Somebody signed in. */
        default void signedIn(SshAuthLine.@NonNull Connection connection, @NonNull Instant at, boolean live) {
        }

        /** Who signed in, and by what: told right after {@link #signedIn}, of the same line. */
        default void signedInAs(SshAuthLine.@NonNull SignIn signIn, @NonNull Instant at, boolean live) {
        }

        /** Who signed in before the start, all at once with the last day of each; kept once this returns. */
        default void signedInBefore(@NonNull Map<String, LocalDate> lastDays) {
        }

        /** Nothing of before the start is unknown any more. */
        default void pastKnown() {
        }

        Logins NOBODY = new Logins() {
        };
    }

    private final Journal journal;
    private final @Nullable Journal past;
    private final BiConsumer<String, String> sink;
    private final Logins logins;
    private final Pace.Pause pause;
    private final AtomicLong signals = new AtomicLong();

    private volatile boolean pastUnknown;

    /** Why the last reading of before the start failed, null for none. */
    private volatile @Nullable String pastError;
    private volatile @Nullable RunningProcess pastChild;

    private volatile boolean running;
    private volatile @Nullable JobRunner threads;
    private volatile @Nullable RunningProcess child;
    private volatile @Nullable String lastError;
    private volatile @Nullable String reportedError;

    private SshAuthWatcher() {
        this(SshAuthWatcher::spawn, () -> Subprocess.of(PAST_COMMAND).streamStdout().start(),
            HohenheimSecurity::failedAtSsh, new HohenheimSecurity.SshLogins(), Pace.Pause.REAL);
    }

    /** Test constructor: inject the child and the scoring sink. */
    SshAuthWatcher(@NonNull Journal journal, @NonNull BiConsumer<String, String> sink) {
        this(journal, sink, Pace.Pause.REAL);
    }

    /** Test constructor: additionally inject how a backoff is waited out. */
    SshAuthWatcher(@NonNull Journal journal, @NonNull BiConsumer<String, String> sink,
                   Pace.@NonNull Pause pause) {
        this(journal, null, sink, Logins.NOBODY, pause);
    }

    /** @param past reads the sign-ins of before the start, null for none to read */
    SshAuthWatcher(@NonNull Journal journal, @Nullable Journal past, @NonNull BiConsumer<String, String> sink,
                   @NonNull Logins logins, Pace.@NonNull Pause pause) {
        this.journal = journal;
        this.past = past;
        this.sink = sink;
        this.logins = logins;
        this.pause = pause;
    }

    /** @return whether who signed in before the start is known by now, or is not looked for because nothing is watched */
    boolean knowsThePast() {
        return !this.pastUnknown;
    }

    /**
     * Start the supervising thread; idempotent, so a repeated boot does not fork a second
     * journalctl. Detached: the scoring it drives is the system's reaction, never its starter's.
     */
    public synchronized void start() {
        if (this.running) {
            return;
        }
        this.running = true;
        JobRunner runner = JobRunner.create("ssh-auth-watch", JobRunner.CallerContext.DETACHED);
        this.threads = runner;
        this.pastUnknown = this.past != null;
        // Pipe reads, so platform threads.
        runner.startBlockingThread(this::supervise);
        if (this.past != null) {
            runner.startBlockingThread(this::learnThePast);
        }
        Blast.slog("hohenheim.ssh_watch_started", Map.of("command", String.join(" ", COMMAND)));
    }

    /**
     * Stop supervising, destroy the child and return once the supervising thread ended; idempotent.
     *
     * AIDEV-NOTE: it WAITS: the shutdown drains the ban writer next, and a line the supervisor was still scoring
     * would queue its ban after that drain.
     */
    public synchronized void stop() {
        this.running = false;
        RunningProcess current = this.child;
        if (current != null) {
            current.stop();
        }
        RunningProcess reading = this.pastChild;
        if (reading != null) {
            reading.stop();
        }
        JobRunner runner = this.threads;
        this.threads = null;
        if (runner != null && !runner.stop(JobRunnerGroup.StopMode.CANCEL, STOP_TIMEOUT_MS)) {
            Blast.log("SSH WATCH: the supervisor still ran", STOP_TIMEOUT_MS, "ms after the stop");
        }
    }

    /**
     * What the firewall-role health surface reports.
     *
     * @param pastError why it is not known who signed in before the start, so nobody is banned over failed logins
     */
    public record Snapshot(boolean configured, boolean running, @Nullable String lastError,
                           long signals, @Nullable String pastError) {}

    public @NonNull Snapshot snapshot() {
        return new Snapshot(
            HohenheimSettings.isOn(HohenheimSettings.Security.SSH_WATCH_ENABLED), this.running, this.lastError,
            this.signals.get(), this.pastUnknown ? this.pastError : null);
    }

    /** Test seam: the number of recognized lines that reached the scorer. */
    long signalCount() {
        return this.signals.get();
    }

    private void supervise() {
        Backoff.Attempts restarts = SUPERVISION.attempts();
        while (this.running) {
            long startedAt = Now.millis();
            boolean clean = runOnce();
            if (!this.running) {
                return;
            }
            if (clean && Now.millis() - startedAt >= HEALTHY_RUN_MS) {
                restarts.reset();
            }
            try {
                this.pause.pause(restarts.next(null));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void learnThePast() {
        Backoff.Attempts again = PAST_AGAIN.attempts();
        while (this.running && !this.readPast()) {
            try {
                this.pause.pause(again.next(null));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (this.running) {
            this.pastUnknown = false;
            this.logins.pastKnown();
        }
    }

    /** @return whether all the journal holds was told; journalctl ends with 1 where nothing matched */
    boolean readPast() {
        Map<String, LocalDate> lastSignIns = new HashMap<>();
        try {
            RunningProcess process = Objects.requireNonNull(this.past).start();
            this.pastChild = process;
            if (!this.running) {
                process.stop();
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.stdout(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    this.consumePast(line, lastSignIns);
                }
            }
            ProcessOutcome outcome = process.await();
            String error = outcome.stderr().text().trim();
            boolean partly = error.contains("not seeing messages") || error.contains("insufficient permissions");
            if (!partly && (outcome.exitCode() == 0 || outcome.exitCode() == 1 && error.isEmpty())) {
                this.logins.signedInBefore(lastSignIns);
                this.pastError = null;
                return true;
            }
            this.pastFailed("journalctl exited " + outcome.exitCode() + ": " + (error.isEmpty() ? "no error output" : error));
        } catch (IOException | RuntimeException failure) {
            this.pastFailed(String.valueOf(failure.getMessage()));
        } finally {
            this.pastChild = null;
        }
        return false;
    }

    private void pastFailed(@NonNull String why) {
        this.pastError = why;
        if (this.running) {
            Blast.log("SSH WATCH: who signed in before is not known, so no failed login bans yet -", why);
        }
    }

    /**
     * What journalctl wrote of one line of sshd.
     *
     * @param at      null where the line carries no moment, as one written before it was asked for
     * @param process the process that wrote it, 0 where the line does not say
     */
    private record Written(@Nullable Instant at, long process, @NonNull String said) {

        /** Seconds since 1970, the host, the program with its process, then what sshd wrote. */
        private static final Pattern STAMPED = Pattern.compile("(\\d{1,12})\\.\\d+ \\S+ [\\w-]+\\[(\\d{1,10})\\]: (.*)");

        static @NonNull Written of(@NonNull String line) {
            Matcher stamped = STAMPED.matcher(line);
            return stamped.matches() ? new Written(Instant.ofEpochSecond(Long.parseLong(stamped.group(1))),
                Long.parseLong(stamped.group(2)), stamped.group(3)) : new Written(null, 0, line);
        }
    }

    /** One line of {@link #PAST_COMMAND}. */
    private void consumePast(@NonNull String line, @NonNull Map<String, LocalDate> lastSignIns) {
        Written written = Written.of(line);
        if (written.at() == null) {
            return;   // journalctl's own words, such as that nothing matched
        }
        SshAuthLine.Connection in = this.tell(written, written.at(), false);
        if (in != null) {
            lastSignIns.merge(in.ip(), LocalDate.ofInstant(written.at(), OfficeZone.office()),
                (one, other) -> one.isAfter(other) ? one : other);
        }
    }

    /**
     * Tells what one line says of a login.
     *
     * @return the connection it says somebody signed in over, null for every other line
     */
    private SshAuthLine.@Nullable Connection tell(@NonNull Written written, @NonNull Instant at, boolean live) {
        String line = written.said();
        SshAuthLine.Connection in = SshAuthLine.accepted(line);
        if (in != null) {
            this.logins.signedIn(in, at, live);
            SshAuthLine.SignIn signIn = SshAuthLine.signIn(line, written.process());
            if (signIn != null) {
                this.logins.signedInAs(signIn, at, live);
            }
            return in;
        }
        SshAuthLine.Connection left = SshAuthLine.leftUnsigned(line);
        if (left != null) {
            this.logins.left(left, at, live);
            return null;
        }
        SshAuthLine.Signal signal = SshAuthLine.parse(line);
        if (signal != null) {
            this.logins.failed(signal, at, live);
        }
        return null;
    }

    /**
     * One child's whole life: spawn, drain, classify, score.
     *
     * @return true when the child ran and exited on its own terms, false when it could not
     *         run or died reporting an error
     */
    private boolean runOnce() {
        RunningProcess process;
        try {
            process = this.journal.start();
        } catch (IOException | RuntimeException e) {
            reportProblem("journalctl could not be started: " + e.getMessage());
            return false;
        }
        this.child = process;
        if (!this.running) {
            // stop() ran while the child was spawning and found none to end: this run ends it.
            process.stop();
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.stdout(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                consume(line);
            }
        } catch (IOException e) {
            // A closed pipe during shutdown is normal; anything else is the child dying.
            if (this.running) {
                reportProblem("sshd journal stream ended: " + e.getMessage());
            }
        } finally {
            this.child = null;
        }
        ProcessOutcome outcome;
        try {
            outcome = process.await();
        } catch (CompletionException interrupted) {
            process.stop();
            return false;
        }
        if (!this.running) {
            return true;
        }
        if (outcome.exitCode() != 0) {
            String stderr = outcome.stderr().text().trim();
            reportProblem("journalctl exited " + outcome.exitCode() + ": "
                + (stderr.isEmpty() ? "no error output" : stderr));
            return false;
        }
        clearProblem();
        return true;
    }

    /** Score one journal line; unrecognized lines are ignored silently by design. */
    void consume(@Nullable String line) {
        if (line == null) {
            return;
        }
        Written written = Written.of(line);
        SshAuthLine.Signal signal = SshAuthLine.parse(written.said());
        if (signal != null) {
            this.signals.incrementAndGet();
            clearProblem();
            this.sink.accept(signal.eventType(), signal.ip());
        }
        this.tell(written, Now.instant(), true);
    }

    /**
     * Loud ONCE per distinct message: an unreadable journal is a permanent condition that
     * retries every minute, and a line per retry is a log flood nobody reads.
     */
    private void reportProblem(@NonNull String message) {
        this.lastError = message;
        if (message.equals(this.reportedError)) {
            return;
        }
        this.reportedError = message;
        Blast.slog("hohenheim.ssh_watch_unavailable", Map.of("error", message));
        Blast.log("SSH WATCH: not watching sshd -", message,
            "(the service user needs to be in the systemd-journal group)");
    }

    private void clearProblem() {
        this.lastError = null;
        this.reportedError = null;
    }

    private static @NonNull RunningProcess spawn() {
        return Subprocess.of(COMMAND).streamStdout().start();
    }
}
