package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.cache.Cache;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.common.security.SecurityEventTypes;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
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
            "-o", "cat"));
        for (String identifier : IDENTIFIERS) {
            command.add("-t");
            command.add(identifier);
        }
        return List.copyOf(command);
    }

    /**
     * Reads who signed in over the days a sign-in speaks for its address, and nothing else.
     *
     * AIDEV-NOTE: the ACCEPTED lines alone, never a failure: see the class note on replays. Without -q, which hides
     * that this user may not read the system's journal.
     */
    static final List<String> PAST_COMMAND = buildPastCommand();

    private static @NonNull List<String> buildPastCommand() {
        List<String> command = new java.util.ArrayList<>(List.of(ServerPrograms.JOURNALCTL.command(), "--no-pager",
            "-o", "short-unix", "--since", "-" + KnownPeople.REMEMBERED_DAYS + "d", "-g", "^Accepted "));
        for (String identifier : IDENTIFIERS) {
            command.add("-t");
            command.add(identifier);
        }
        return List.copyOf(command);
    }

    private static final Backoff PAST_AGAIN = Backoff.exponential(Duration.ofMinutes(1), 2, Duration.ofHours(1));

    /** How many connections {@link #isNewTry} remembers what it told of. */
    private static final int CONNECTIONS_KEPT = 2_000;

    /** Past what sshd leaves a connection to sign in: a port seen again later is another connection. */
    private static final long CONNECTION_AGE_MS = 10 * 60_000L;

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

        /** One try that failed, once however many lines sshd wrote of it. */
        void failed(@NonNull String ip);

        /** Somebody signed in. */
        void signedIn(@NonNull String ip, @NonNull LocalDate day);

        Logins NOBODY = new Logins() {
            @Override
            public void failed(@NonNull String ip) {
            }

            @Override
            public void signedIn(@NonNull String ip, @NonNull LocalDate day) {
            }
        };
    }

    /**
     * What one connection was told of.
     *
     * @param passwords how many wrong passwords sshd wrote of it
     * @param told      how many tries were told
     */
    private record Tries(int passwords, int told) {
    }

    private final Journal journal;
    private final @Nullable Journal past;
    private final BiConsumer<String, String> sink;
    private final Logins logins;
    private final Pace.Pause pause;
    private final AtomicLong signals = new AtomicLong();

    /** The last connections that failed, by address and port; touched by the thread that reads the journal alone. */
    private final Cache<String, Tries> connections = new Cache<>(CONNECTIONS_KEPT, CONNECTION_AGE_MS);

    private volatile boolean pastUnknown;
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
        // A pipe read, so a platform thread.
        runner.startBlockingThread(this::supervise);
        if (this.past != null) {
            this.pastUnknown = true;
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

    /** What the firewall-role health surface reports. */
    public record Snapshot(boolean configured, boolean running, @Nullable String lastError,
                           long signals) {}

    public @NonNull Snapshot snapshot() {
        return new Snapshot(
            HohenheimSettings.isOn(HohenheimSettings.Security.SSH_WATCH_ENABLED), this.running, this.lastError,
            this.signals.get());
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
        this.pastUnknown = this.pastUnknown && !this.running;
    }

    /** @return whether every sign-in the journal holds was told; journalctl ends with 1 where nothing matched */
    boolean readPast() {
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
                    this.consumePast(line);
                }
            }
            ProcessOutcome outcome = process.await();
            String error = outcome.stderr().text().trim();
            boolean partly = error.contains("not seeing messages") || error.contains("insufficient permissions");
            if (!partly && (outcome.exitCode() == 0 || outcome.exitCode() == 1 && error.isEmpty())) {
                return true;
            }
            if (this.running) {
                Blast.log("SSH WATCH: who signed in before is not known, journalctl exited", outcome.exitCode(), "-",
                    error);
            }
        } catch (IOException | RuntimeException failure) {
            if (this.running) {
                Blast.log("SSH WATCH: who signed in before is not known -", failure.getMessage());
            }
        } finally {
            this.pastChild = null;
        }
        return false;
    }

    /** One line of {@link #PAST_COMMAND}: seconds since 1970, the host, the program, then what sshd wrote. */
    private void consumePast(@NonNull String line) {
        int said = line.indexOf("]: ");
        int dot = line.indexOf('.');
        String ip = said < 0 || dot < 1 || dot > said ? null : SshAuthLine.acceptedFrom(line.substring(said + 3));
        if (ip != null) {
            try {
                this.logins.signedIn(ip, dayOf(Instant.ofEpochSecond(Long.parseLong(line.substring(0, dot)))));
            } catch (NumberFormatException unreadable) {
                Blast.log("SSH WATCH: a sign-in without a readable moment was passed over");
            }
        }
    }

    private static @NonNull LocalDate dayOf(@NonNull Instant moment) {
        return LocalDate.ofInstant(moment, OfficeZone.office());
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
        String accepted = SshAuthLine.acceptedFrom(line);
        if (accepted != null) {
            this.logins.signedIn(accepted, dayOf(Now.instant()));
            return;
        }
        SshAuthLine.Signal signal = SshAuthLine.parse(line);
        if (signal == null) {
            return;
        }
        this.signals.incrementAndGet();
        clearProblem();
        this.sink.accept(signal.eventType(), signal.ip());
        if (this.isNewTry(signal)) {
            this.logins.failed(signal.ip());
        }
    }

    /**
     * Whether a line is a try not told yet: each wrong password is one, and a connection that ended or named nobody
     * who exists without one is one.
     *
     * AIDEV-NOTE: a refused key is none, an agent offers every key it holds; what is no SSH at all is no login.
     */
    private boolean isNewTry(SshAuthLine.@NonNull Signal signal) {
        if (SecurityEventTypes.SSH_PUBLICKEY_FAILED.equals(signal.eventType())
                || SecurityEventTypes.SSH_PROTOCOL_ABUSE.equals(signal.eventType())) {
            return false;
        }
        String connection = signal.ip() + " " + signal.port();
        Tries before = Objects.requireNonNullElse(this.connections.get(connection), new Tries(0, 0));
        int passwords = before.passwords()
            + (SecurityEventTypes.SSH_PASSWORD_FAILED.equals(signal.eventType()) ? 1 : 0);
        boolean tells = Math.max(1, passwords) > before.told();
        this.connections.set(connection, new Tries(passwords, before.told() + (tells ? 1 : 0)));
        return tells;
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
