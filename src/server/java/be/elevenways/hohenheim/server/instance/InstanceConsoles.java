package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceLogModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.database.EngineConnections;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.host.HostLeases;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.runtime.ConsoleStream;
import be.elevenways.hohenheim.server.runtime.ConsoleStreamSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.security.KnownValueRedactor;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * THE console hub of the instance tier: at most one live console session per instance,
 * shared by every consumer -- the readiness matcher (the template's {@code readiness_line}:
 * starting -> Running on an observed console line), the graceful-stop path
 * ({@code stop_command} over attach stdin), crash detection (an exit with NO observed
 * stop) with per-instance policy and supervisor-style flap protection, and the admin
 * console WebSocket's live output.
 *
 * AIDEV-NOTE: every status this hub stamps rides the SAME fenced write as the
 * synchronous operations ({@link InstanceOperationGuard#stamp}) -- a readiness flip is
 * a runtime outcome, and an async watcher is exactly the kind of stale controller the
 * fence exists to refuse. Callbacks run on the console pool's threads under the Db scope captured
 * when the watch was armed, so test datasources and the production default both work.
 */
public final class InstanceConsoles {

    /** How many of an app's newest runs a log read of a missing container looks through for its last deploy. */
    private static final int RECENT_RUNS = 5;

    /** How long an armed readiness matcher waits before stamping error. */
    private static final long READINESS_TIMEOUT_MS = 180_000;

    /** How often an awaited readiness line's watch looks whether its console ended and must attach again. */
    private static final long READINESS_REATTACH_MS = 2_000;

    /** How long after a stream's end a workload its daemon still says runs is asked for its exit once more. */
    private static final long END_ASKED_AGAIN_MS = 1_000;

    /** Two automatic retries, then wait for an operator. */
    private static final int FLAP_THRESHOLD = 3;

    // AIDEV-NOTE: AP438 lived 70 seconds per start and was found down every two minutes. A one-minute
    // window could never see even two deaths. A successful start alone says nothing about recovery.
    private static final long FLAP_WINDOW_MS = Duration.ofMinutes(10).toMillis();
    private static final long STABLE_NANOS = Duration.ofMinutes(6).toNanos();

    /**
     * How long a typed line's console is read after it for what the server printed in answer, at most; measured on
     * Now's reading through {@link Pace}, so a test whose fake console said all it will say moves the clock by it.
     */
    public static final Duration PRINTED_WINDOW = Duration.ofMillis(1500);

    /** How long a console that printed in answer may stay quiet before its answer is taken as said. */
    private static final Duration PRINTED_QUIET = Duration.ofMillis(300);

    /** The most characters of a typed line's printed answer that are kept. */
    private static final int PRINTED_MOST = 4000;

    /** How many of the newest log lines a read returns when it asks for none. */
    public static final int DEFAULT_TAIL_LINES = 200;

    /** The most log lines one read returns: the daemon cuts the log, so no answer carries more. */
    public static final int MOST_TAIL_LINES = 2000;

    /**
     * The pumps and readiness checks: a runtime member whose stop first closes every session as the hub's own close
     * ({@link #closeAll}), so each pump writes its episode down and ends before the datasources close, and a
     * readiness check still pending is cancelled.
     *
     * AIDEV-NOTE: DRAIN is right although a pump is a loop living as long as its console: the stop's hook ends every
     * console before the stop waits, and the stop then waits for each pump to write its episode down, which an
     * interrupting CANCEL stop would cut off mid-write. Whatever ends a controller's run WITHOUT a stop (a test class's
     * database leaving the shared runtime) must run that same {@link #closeAll}, or the pumps outlive it.
     */
    private static final JobRunnerGroup.Member PUMPS = consolePool();

    // AIDEV-NOTE: every console registry is keyed by the workload's controller-scoped handle (key()), never the bare
    // record id: record #7 of another controller (every test class's fresh database in a shared JVM) is another
    // workload, so its session, its generation and its crashes are never this one's.
    private static final Map<String, InstanceConsoleSession> SESSIONS = new ConcurrentHashMap<>();

    // AIDEV-NOTE: a session's late callbacks (the readiness timer and match, the exit policy) act only while its
    // generation is current, checked under the record's claim: closeSession retires it for every replacement or end,
    // including a session the pump already dropped from SESSIONS, so a replaced console can never stamp, release
    // ports for or restart the deployment that replaced it.
    // Equality finds the workload; identity fences its callbacks. Only sessions and outstanding watches keep a
    // generation alive, even when a stream ends on its own and nobody ever calls closeSession again.
    record Generation(String key) {}

    private static final Map<Generation, WeakReference<Generation>> GENERATIONS = new WeakHashMap<>();

    private static Generation generation(int instanceId) {
        Generation fresh = new Generation(key(instanceId));
        synchronized (GENERATIONS) {
            WeakReference<Generation> reference = GENERATIONS.get(fresh);
            Generation current = reference == null ? null : reference.get();
            if (current != null) return current;
            GENERATIONS.put(fresh, new WeakReference<>(fresh));
            return fresh;
        }
    }

    private record Crashes(int count, Now.@NonNull Stopwatch last, Now.@Nullable Stopwatch wellSince) {}

    private static final Map<String, Crashes> CRASH_LOG = new ConcurrentHashMap<>();

    // Test seams: shrink the waits so a live test observes the negative halves.
    private static volatile long readinessTimeoutMs = READINESS_TIMEOUT_MS;
    private static volatile long flapWindowMs = FLAP_WINDOW_MS;
    private static volatile @NonNull Duration bootPromptWindow = BootPrompt.WINDOW;

    private InstanceConsoles() {}

    /** Test seam; pass null to restore the defaults. */
    public static void overrideTimingsForTest(@Nullable Long readinessMs, @Nullable Long flapMs) {
        readinessTimeoutMs = readinessMs != null ? readinessMs : READINESS_TIMEOUT_MS;
        flapWindowMs = flapMs != null ? flapMs : FLAP_WINDOW_MS;
    }

    /** Test seam: how long a start watches its console for a boot prompt; pass null to restore the default. */
    public static void overrideBootPromptWindowForTest(@Nullable Duration window) {
        bootPromptWindow = window != null ? window : BootPrompt.WINDOW;
    }

    /**
     * What deploy must know after preparing the watch. {@code session} is null for a
     * DEFERRED attach (the driver refuses a console on a stopped workload): {@link #arm}
     * opens it after start and seeds the matcher from the driver's console backlog.
     *
     * @param bootPrompt the install disc's prompt this start answers, null when no install media sits in a drive
     */
    record Watch(@Nullable InstanceConsoleSession session, @Nullable String readinessLine,
                 @Nullable String stopCommand, @NonNull ConsoleStreamSupport support,
                 InstanceService.@NonNull Resolved resolved,
                 int serverId, @NonNull HostLeases leases, @Nullable Datasource datasource,
                 @NonNull String instanceName, @Nullable BootPrompt bootPrompt, Generation generation) {

        /** The status deploy stamps: starting only when a readiness line will decide. */
        @NonNull String initialStatus() {
            return this.readinessLine != null
                ? InstanceModel.STATUS_STARTING : InstanceModel.STATUS_RUNNING;
        }
    }

    /**
     * Open the console watch for a freshly CREATED (not yet started) workload, so no
     * startup output can be missed. Returns null when nothing needs a console (no
     * matcher data, crash policy none) -- attaching to every instance would be pure
     * overhead. A driver without {@link ConsoleStreamSupport} is a NAMED refusal when
     * the template demands console behaviour; a driver whose console only exists on a
     * RUNNING workload gets a deferred watch instead of a refusal.
     *
     * @throws Violations {@code console_unsupported}
     */
    static @Nullable Watch prepare(InstanceService.@NonNull Resolved resolved, int instanceId,
                                   @NonNull HostLeases leases) {
        Row row = resolved.row();
        // AIDEV-NOTE: the readiness LINE only decides when the template declares
        // readiness_kind=console_line. The other two kinds are a probe after start
        // (InstanceReadiness), and honouring a leftover line beside them would leave a
        // workload stamped `starting` forever while its port probe had already passed.
        String readiness = InstanceReadiness.awaitedLine(row);
        String stopCommand = WorkloadStop.of(row).command();
        boolean restartPolicy = restartsOnCrash(row);
        // A start with install media in a drive watches for the disc's boot prompt (BootPrompt), wherever it can.
        BootPrompt bootPrompt = resolved.runtime() instanceof ConsoleStreamSupport
            ? BootPrompt.awaitedBy(instanceId) : null;
        if (readiness == null && stopCommand == null && !restartPolicy && bootPrompt == null) {
            return null;
        }
        boolean exclusive = resolved.runtime() instanceof ConsoleStreamSupport streaming
            && streaming.consoleExclusive();
        if (exclusive && readiness == null && bootPrompt == null
                || !(resolved.runtime() instanceof ConsoleStreamSupport) && readiness == null && stopCommand == null) {
            // AIDEV-NOTE: restart alone never demands a console: without a stream to watch, the status reconciler
            // catches the unobserved exit at sweep cadence and brings it back. Only a template's console contract
            // (readiness line, stop command) cannot be honoured blind. Restart became the default on 2026-10-07.
            // An EXCLUSIVE console (Incus) is held only while the readiness line or the boot prompt is awaited:
            // holding it keeps the VM's screen and the operator's own console out, Incus reports no exit status a
            // console-observed exit could act on, and the stop command opens the console for itself when the stop
            // comes (tryGracefulStop).
            return null;
        }
        if (!(resolved.runtime() instanceof ConsoleStreamSupport support)) {
            throw HohenheimViolations.instanceRefusal("console_unsupported", row, null);
        }
        closeSession(instanceId);
        Generation generation = generation(instanceId);
        if (support.attachRequiresRunning()) {
            // Incus shape: the attach happens in arm(), AFTER start; the gap between
            // start and attach is closed by seeding the driver's console backlog.
            return new Watch(null, readiness, stopCommand, support, resolved,
                resolved.serverId(), leases, Db.currentOrDefault(), row.get(InstanceModel.NAME), bootPrompt, generation);
        }
        // A fresh deploy is a fresh episode only insofar as the flap window has aged
        // out; rapid deploy-crash cycles stay throttled by design.
        InstanceConsoleSession session = open(support, resolved, instanceId, stopCommand,
            leases, Db.currentOrDefault(), generation);
        return new Watch(session, readiness, stopCommand, support, resolved,
            resolved.serverId(), leases, Db.currentOrDefault(), row.get(InstanceModel.NAME), bootPrompt, generation);
    }

    /** @return whether the record's crash policy starts it again, so its exit is to be seen when it comes */
    private static boolean restartsOnCrash(@NonNull Row app) {
        return InstanceModel.CRASH_RESTART.equals(app.get(InstanceModel.CRASH_POLICY));
    }

    /**
     * Opens the supervising console of a workload that runs and that nobody watches any more: the one its start would
     * hold from {@link #prepare} on, for its crash policy or its stop command. A console that cannot be opened is
     * logged and asked for again by the next sweep.
     *
     * AIDEV-NOTE: found on Robbedoes 2026-12-24: only a start opened it, and every stop of Hohenheim closes them all
     * ({@link #closeAll}), so after Hohenheim was replaced no app and no database server that ran on was watched: a
     * killed MongoDB server was found by the next sweep, 52 seconds later, with five apps waiting, and a stop sent no
     * stop command. The status sweep, which each start of Hohenheim asks for at once, calls this under the record's
     * claim for every workload whose record reads running once its daemon agreed; a stream that was lost
     * (DAEMON_LOST) comes back the same way.
     *
     * @param workload the record as resolved for the observation that found it running
     */
    static void watchAgain(InstanceService.@NonNull Resolved workload, @NonNull HostLeases leases) {
        Row row = workload.row();
        int instanceId = row.get(InstanceModel.ID);
        InstanceConsoleSession watching = SESSIONS.get(key(instanceId));
        if (watching != null && !watching.isEnded()
                || !(workload.runtime() instanceof ConsoleStreamSupport support) || support.consoleExclusive()) {
            return;
        }
        String stopCommand = WorkloadStop.of(row).command();
        if (stopCommand == null && !restartsOnCrash(row)) {
            return;
        }
        try {
            open(support, workload, instanceId, stopCommand, leases, Db.currentOrDefault(), generation(instanceId));
        } catch (RuntimeException unopened) {
            Blast.log("CONSOLE: instance", instanceId, "runs unwatched, its console could not be opened:",
                unopened.getMessage());
        }
    }

    /**
     * Arm the prepared watch AFTER deploy stamped {@link Watch#initialStatus()}: the
     * readiness match flips starting -> Running through the fence, and a timeout
     * stamps error -- an instance whose line never appears must NOT reach Running.
     * A deferred watch attaches HERE (the workload is running now); an attach failure
     * stamps error and refuses the deploy, because a console-dependent contract
     * (readiness, graceful stop, crash detection) cannot be honoured blind.
     *
     * @throws Violations {@code console_open_failed} for a failed deferred attach
     */
    static void arm(@NonNull Watch watch, int instanceId) {
        InstanceConsoleSession session = watch.session();
        if (session == null) {
            try {
                session = attachDeferred(watch, instanceId);
            } catch (Violations refused) {
                if (watch.readinessLine() == null) {
                    // Only the boot prompt wanted it: the start stands, and its operator answers the prompt on the
                    // screen (a console someone else holds, an operator's own incus console).
                    Blast.log("CONSOLE: instance", instanceId, "console not open to answer its boot prompt:",
                        refused.getMessage());
                    return;
                }
                // The deploy's own thread, under its claim: no later generation can exist yet.
                stampIfStatus(watch.leases(), watch.serverId(), watch.instanceName(),
                    instanceId, () -> isCurrent(watch.generation()), watch.initialStatus(), InstanceModel.STATUS_ERROR,
                    "deferred console attach failed", HohenheimActivityAction.WORKLOAD_START_FAILED, null);
                throw refused;
            }
        }
        BootPrompt bootPrompt = watch.bootPrompt();
        if (bootPrompt != null) {
            armBootPrompt(bootPrompt, instanceId, session);
        }
        if (watch.readinessLine() == null) {
            return;
        }
        armReadiness(watch, instanceId, session);
        new ReadinessWatch(watch, instanceId, session, readinessTimeoutMs).start();
    }

    /**
     * Answers the install disc's boot prompt once it stands on the console, then lets an exclusive console go for the
     * screen; past {@link BootPrompt#WINDOW} without it (the root disk booted its own system) it is let go all the
     * same.
     */
    private static void armBootPrompt(@NonNull BootPrompt prompt, int instanceId,
                                      @NonNull InstanceConsoleSession session) {
        session.armBootPrompt(prompt, () -> {
            Blast.log("CONSOLE: instance", instanceId, "answered its install disc's boot prompt");
            releaseIfIdle(session);
        });
        try {
            PUMPS.get().schedule(() -> {
                if (session.stopAwaitingBootPrompt()) {
                    Blast.log("CONSOLE: instance", instanceId, "showed no install disc prompt; its console is let go");
                    releaseIfIdle(session);
                }
            }, bootPromptWindow.toMillis());
        } catch (IllegalStateException stopped) {
            // The runtime stopped: its stop closes every session, this one included.
        }
    }

    /**
     * Watches an armed readiness line until its deadline as a chain of scheduled checks on the console pool: a
     * runtime stop cancels the next check, so a stopping controller stamps nothing for a line it stopped awaiting.
     *
     * AIDEV-NOTE: a guest that reboots ends its console operation (an Alpine cloud VM resets ~30 s after its first
     * start), so the console that watched for the line is gone before the line is printed. While the line is
     * awaited, a deferred watch whose stream ended attaches again, seeded from the backlog. One check runs at a
     * time (each schedules the next), so {@link #watching} has one writer.
     */
    private static final class ReadinessWatch implements Runnable {

        private final @NonNull Watch watch;
        private final int instanceId;
        private final long deadlineMs;
        private final long until;
        private @NonNull InstanceConsoleSession watching;

        ReadinessWatch(@NonNull Watch watch, int instanceId, @NonNull InstanceConsoleSession first, long deadlineMs) {
            this.watch = watch;
            this.instanceId = instanceId;
            this.deadlineMs = deadlineMs;
            this.until = Now.millis() + deadlineMs;
            this.watching = first;
        }

        /** @throws IllegalStateException when the runtime stopped */
        void start() {
            if (this.watching.readinessMatched()) {
                return;
            }
            long left = this.until - Now.millis();
            if (left <= 0) {
                PUMPS.get().schedule(this::giveUp, 0);
            } else {
                PUMPS.get().schedule(this, Math.min(READINESS_REATTACH_MS, left));
            }
        }

        @Override
        public void run() {
            InstanceConsoleSession current = this.watching;
            if (!isCurrent(current)) {
                // Closed or replaced (closeSession, closeAll): the line is no longer awaited by this generation, whose
                // stamp would be refused anyway, and its record's database may be gone.
                return;
            }
            if (current.isEnded() && !current.readinessMatched() && this.watch.session() == null
                    && !current.closedByHub()) {
                this.watching = reattachForReadiness(this.watch, this.instanceId, current);
            }
            if (this.watching.readinessMatched()) {
                return;
            }
            long left = this.until - Now.millis();
            if (left <= 0) {
                this.giveUp();
                return;
            }
            try {
                PUMPS.get().schedule(this, Math.min(READINESS_REATTACH_MS, left));
            } catch (IllegalStateException stopped) {
                // The runtime stopped while this check ran: the line is no longer awaited by anyone.
            }
        }

        private void giveUp() {
            InstanceConsoleSession given = this.watching;
            if (given.isEnded()) {
                // Its console was lost (the daemon went away) and never came back, so the line may well have been
                // printed: that says nothing against the app. The status sweep settles it from what it answers.
                Blast.log("CONSOLE: instance", this.instanceId, "lost its console before its readiness line was seen;"
                    + " the status sweep judges its start");
                return;
            }
            HandlerSupport.inScope(this.watch.datasource(), () ->
                stampIfStatus(this.watch.leases(), this.watch.serverId(), this.watch.instanceName(), this.instanceId,
                    () -> isCurrent(given), InstanceModel.STATUS_STARTING, InstanceModel.STATUS_ERROR,
                    "readiness line not observed within " + this.deadlineMs + "ms",
                    HohenheimActivityAction.WORKLOAD_NEVER_READY, null));
            // Given up on: the line is no longer awaited, so an exclusive console is let go all the same.
            given.stopAwaitingReadiness();
            releaseIfIdle(given);
        }
    }

    /**
     * Attaches a deferred watch's console, seeded from what the daemon buffered before the attach so the readiness
     * scan sees it. The backlog is read BEFORE the attach: an attached Incus VM console's log reads empty (its ring
     * buffer is handed to the attached console), which made a VM miss every line printed while its deploy waited.
     *
     * @throws Violations {@code console_open_failed}
     */
    private static @NonNull InstanceConsoleSession attachDeferred(@NonNull Watch watch, int instanceId) {
        String backlog = "";
        try {
            backlog = watch.support().consoleTail(watch.resolved().spec().handle(), 200);
        } catch (IOException unreadable) {
            Blast.log("CONSOLE: could not seed the console backlog of instance",
                instanceId, "-", unreadable.getMessage());
        }
        InstanceConsoleSession session = open(watch.support(), watch.resolved(), instanceId,
            watch.stopCommand(), watch.leases(), watch.datasource(), watch.generation());
        session.seedBacklog(backlog);
        return session;
    }

    /** @return the session watching for the line again, or the ended one while the console cannot be opened yet */
    private static @NonNull InstanceConsoleSession reattachForReadiness(@NonNull Watch watch, int instanceId,
                                                                       @NonNull InstanceConsoleSession ended) {
        List<InstanceConsoleSession> attached = new ArrayList<>(1);
        try {
            HandlerSupport.inScope(watch.datasource(), () -> attached.add(attachDeferred(watch, instanceId)));
        } catch (Violations refused) {
            Blast.log("CONSOLE: instance", instanceId, "console not open yet for its readiness line:",
                refused.getMessage());
            return ended;
        }
        InstanceConsoleSession session = attached.get(0);
        Blast.log("CONSOLE: instance", instanceId, "console attached again to await its readiness line");
        armReadiness(watch, instanceId, session);
        return session;
    }

    /** Arms the readiness matcher on one session: the line flips starting to running and lets the console go. */
    private static void armReadiness(@NonNull Watch watch, int instanceId, @NonNull InstanceConsoleSession session) {
        session.armReadiness(Objects.requireNonNull(watch.readinessLine()), () -> {
            HandlerSupport.inScope(watch.datasource(), () ->
                stampIfStatus(watch.leases(), watch.serverId(), watch.instanceName(), instanceId,
                    () -> isCurrent(session), InstanceModel.STATUS_STARTING, InstanceModel.STATUS_RUNNING,
                    "readiness line observed on the console", null, null));
            // Seen: an exclusive console has nothing left to watch for, so it is let go for the screen.
            releaseIfIdle(session);
        });
    }

    /**
     * One fenced conditional stamp: only writes when the session's generation is still current and the row still
     * holds {@code expected}, both asked under the record's claim. The status is written once that claim is let go
     * (InstanceOperationGuard's outcomes), so a client that sees running and starts an operation at once is admitted.
     *
     * @param cause  what made {@code status} an error, recorded beside it; null for any other status
     * @param detail the cause's detail as its fact declares it (the exit code), or null
     * @return whether the status was written
     */
    private static boolean stampIfStatus(@NonNull HostLeases leases, int serverId,
                                         @NonNull String name, int instanceId,
                                         @NonNull BooleanSupplier current,
                                         @NonNull String expected, @NonNull String status,
                                         @NonNull String why, @Nullable HohenheimActivityAction cause,
                                         @Nullable String detail) {
        try {
            // Under the record's claim, queued behind whatever operation holds it; the generation and the status are
            // re-read inside it, so an operation that moved the record meanwhile wins and this observation is dropped.
            return InstanceOperationLock.of(leases).exclusive(instanceId, InstanceOperationLock.Contention.QUEUE,
                () -> {
                    if (!current.getAsBoolean()) {
                        Blast.log("CONSOLE: instance", instanceId, "-> not", status, "(" + why
                            + "): a later console generation replaced the observing one");
                        return false;
                    }
                    Row row = Models.get(InstanceModel.class).findById(instanceId);
                    if (row == null || !expected.equals(row.get(InstanceModel.STATUS))) {
                        return false;
                    }
                    leases.requireFence(serverId);
                    if (cause != null) {
                        InstanceOperationGuard.stampError(leases, instanceId, serverId, name, cause, detail);
                    } else {
                        InstanceOperationGuard.stamp(leases, instanceId, serverId, status, name);
                    }
                    Blast.log("CONSOLE: instance", instanceId, "->", status, "(" + why + ")");
                    return true;
                });
        } catch (Violations refused) {
            Blast.log("CONSOLE: instance", instanceId, "status write refused:",
                refused.getMessage());
            return false;
        }
    }

    /**
     * Whether a console of this process still waits for the app's readiness line. False for a start an earlier process
     * watched and for one whose console was lost: nobody will flip that record, so the status sweep settles it.
     */
    static boolean awaitsReadiness(int instanceId) {
        InstanceConsoleSession session = SESSIONS.get(key(instanceId));
        return session != null && !session.isEnded() && session.awaitsReadiness();
    }

    /** Whether a start stamped at this moment still has part of the time a readiness line is given to appear. */
    static boolean readinessWindowOpen(@Nullable Instant started) {
        return started != null && started.plusMillis(readinessTimeoutMs).isAfter(Now.instant());
    }

    /** Whether {@code session} still watches the instance's current deployment: no closeSession came after it. */
    private static boolean isCurrent(@NonNull InstanceConsoleSession session) {
        return isCurrent(session.generation());
    }

    private static boolean isCurrent(Generation generation) {
        synchronized (GENERATIONS) {
            WeakReference<Generation> reference = GENERATIONS.get(generation);
            return reference != null && reference.get() == generation;
        }
    }

    /**
     * The session of an instance, opening one on its RUNNING workload when none exists
     * (the admin console path). An application's console is its serving release's: the
     * session is that release's own, the one its deploy opened. Named refusals for an
     * application nothing serves, a driver without streaming and a workload that is not
     * running.
     *
     * @throws Violations {@code app_not_serving}, {@code console_unsupported}, {@code console_not_running}
     */
    public static @NonNull InstanceConsoleSession ensureSession(int instanceId) {
        int workloadId = ApplicationReleases.requireWorkloadIdOf(instanceId);
        Generation generation = generation(workloadId);
        InstanceConsoleSession existing = SESSIONS.get(generation.key());
        if (existing != null && !existing.isEnded()) {
            return existing;
        }
        InstanceService service = new InstanceService();
        InstanceService.Resolved resolved = service.resolve(workloadId);
        if (!(resolved.runtime() instanceof ConsoleStreamSupport support)) {
            throw HohenheimViolations.instanceRefusal("console_unsupported", resolved.row(), null);
        }
        if (!resolved.liveStatus().running()) {
            throw HohenheimViolations.instanceRefusal("console_not_running", resolved.row(), null);
        }
        String stopCommand = WorkloadStop.of(resolved.row()).command();
        return open(support, resolved, workloadId, stopCommand,
            service.leases(), Db.currentOrDefault(), generation);
    }

    /** @return the asked count within one read's window ({@link #MOST_TAIL_LINES}), the default for none */
    public static int tailLines(@Nullable Integer asked) {
        return asked == null ? DEFAULT_TAIL_LINES : Math.max(1, Math.min(asked, MOST_TAIL_LINES));
    }

    /**
     * The last {@code lines} lines of the workload's captured output -- the one-shot
     * automation-API read beside the streaming console. Works on a stopped container
     * too (the daemon keeps its log); a workload the daemon cannot answer for is a
     * named refusal, never an empty success.
     *
     * AIDEV-NOTE: this asks for CONSOLE, exactly as the streaming socket does at
     * handshake (InstanceConsoleHandler) -- it hands back the SAME captured output. It
     * shipped ungated while /api/v1/instances/{id}/logs resolved its record through
     * InstanceApi's view-only visibility helper, which made the one-shot read a wider
     * door than the stream: a view-only delegate got the console the WebSocket refused
     * them. Redaction below is not a substitute for the gate; it only keeps stored
     * secrets out of output the caller is already entitled to.
     *
     * @param reader who asks, whose read of the app's newest deploy run names it when that deploy left no container;
     *               an app with no container now answers its replaced run's kept output (F52) instead, when it has one
     * @throws Violations {@code instance_not_permitted}, {@code app_not_serving},
     *         {@code console_unsupported}, {@code logs_no_container}, {@code logs_no_container_failed},
     *         {@code logs_unavailable}
     */
    public static @NonNull String tail(int instanceId, int lines, @NonNull AccessContext reader) {
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.CONSOLE);
        int workloadId = ApplicationReleases.requireWorkloadIdOf(instanceId);
        InstanceService.Resolved resolved = new InstanceService().resolve(workloadId);
        if (!(resolved.runtime() instanceof ConsoleStreamSupport support)) {
            throw HohenheimViolations.instanceRefusal("console_unsupported", resolved.row(), null);
        }
        try {
            // The one-shot read bypasses the session, so it carries its own redaction --
            // otherwise the automation API would be the wider door the WebSocket is not.
            return ConsoleRedaction.redactWhole(
                support.consoleTail(resolved.spec().handle(), lines), workloadId);
        } catch (IOException e) {
            if (resolved.liveStatus().state() == ContainerState.ABSENT) {
                Row app = Models.get(InstanceModel.class).findById(instanceId);
                String kept = keptOutput(workloadId, lines);
                if (kept != null) {
                    return reader.text(HohenheimMicrocopy.INSTANCE_CONSOLE.of("kept_run_output")
                        .withArg("name", String.valueOf((Object) (app != null ? app : resolved.row())
                            .get(InstanceModel.NAME)))) + "\n" + kept;
                }
                throw noContainer(app != null ? app : resolved.row(), reader);
            }
            throw HohenheimViolations.instanceRefusal("logs_unavailable", resolved.row(), null);
        }
    }

    /** How many of a workload's newest lines are read for {@link #withLastLines}, and how many of those it says. */
    private static final int LAST_LINES_READ = 200;
    private static final int LAST_LINES_SAID = 10;

    /** How much text {@link #withLastLines} says at most. */
    private static final int LAST_LINES_LENGTH = 1500;

    /** A stack trace's frame, or its count of frames left out: it hides the failure printed above it. */
    private static final Pattern STACK_FRAME =
        Pattern.compile("\\s+(at\\s.*|\\.\\.\\. \\d+ (more|common frames omitted))");

    /**
     * A failure of a workload with the last lines it printed, which say what a person can act on; the failure alone
     * when it printed none or they could not be read.
     */
    public static @NonNull Microcopy withLastLines(@NonNull Microcopy failure, int workloadId) {
        try {
            InstanceService.Resolved resolved = new InstanceService().resolve(workloadId);
            return resolved.runtime() instanceof ConsoleStreamSupport support ? withLastLines(failure, workloadId,
                support.consoleTail(resolved.spec().handle(), LAST_LINES_READ)) : failure;
        } catch (IOException | RuntimeException unread) {
            Blast.log("CONSOLE: the last lines of", workloadId, "could not be read -", unread.getMessage());
            return failure;
        }
    }

    /**
     * {@link #withLastLines(Microcopy, int)} over what was read of its output already.
     *
     * AIDEV-NOTE: redacted here, where the lines enter the words: a refusal is told to its caller before any store that
     * redacts it. A workload whose lines say its database server had no free connection is failed with that first.
     */
    public static @NonNull Microcopy withLastLines(@NonNull Microcopy failure, int workloadId,
                                                   @NonNull String printed) {
        String lines = lastLines(workloadId, printed);
        if (lines == null) {
            return failure;
        }
        Microcopy refused = EngineConnections.refusedWords(workloadId, printed);
        return HohenheimMicrocopy.VIOLATIONS.of("failed_with_last_lines")
            .withArg("failure", refused != null ? refused : failure).withArg("lines", lines);
    }

    /**
     * What a start that found its workload publishing nothing failed of: a program that ended as it started publishes
     * nothing either, and its exit and last lines are why.
     *
     * @return the end of the workload in {@link DeployFailure#EXITED}'s words, else {@code unpublished}
     */
    static @NonNull IOException endedOr(@NonNull IOException unpublished, InstanceService.@NonNull Resolved resolved,
                                        int workloadId, @NonNull InstanceStatus status) {
        if (status.state() != ContainerState.STOPPED
                || !(resolved.runtime() instanceof ConsoleStreamSupport support)) {
            return unpublished;
        }
        String handle = resolved.spec().handle();
        try {
            Integer exit = support.exitCode(handle);
            String lines = lastLines(workloadId, support.consoleTail(handle, LAST_LINES_READ));
            return new DeployFailure.Named(DeployFailure.EXITED, handle + " ended as it started, exit " + exit,
                Map.of("exit", exit == null ? "-" : exit, "lines", lines == null ? "-" : lines), unpublished);
        } catch (IOException | RuntimeException unread) {
            unpublished.addSuppressed(unread);
            return unpublished;
        }
    }

    /** @return the last lines among {@code printed} worth saying, redacted; null when there are none */
    private static @Nullable String lastLines(int workloadId, @NonNull String printed) {
        String lines = ConsoleEpisodes.lastLines(ConsoleRedaction.redactWhole(printed, workloadId).lines()
            .filter(line -> !line.isBlank() && !STACK_FRAME.matcher(line).matches())
            .collect(Collectors.joining("\n")), LAST_LINES_SAID);
        return lines == null ? null : lines.substring(Math.max(0, lines.length() - LAST_LINES_LENGTH));
    }

    /**
     * Keeps the output of the container a re-create is about to replace as one console episode, its newest
     * {@link #MOST_TAIL_LINES} lines redacted, so a crashed run's log outlives its redeploy (F52) in the history the
     * Console tab lists and the sweeper bounds; a run a console session already wrote down is not written twice.
     *
     * AIDEV-NOTE: best effort by design: a container that is not there (a first deploy) or a daemon that cannot answer
     * keeps nothing, and a write of what it read that fails is logged and answered in words; it never throws, so it
     * never fails the deploy or the move that replaces the container (S2: a failed write threw out of a move with the
     * source alive and the copy made).
     *
     * @return why the output read could not be kept, for the run of a caller that says it; null when it was kept or
     *         there was nothing to keep
     */
    static @Nullable Microcopy keepReplacedOutput(InstanceService.@NonNull Resolved resolved, int workloadId) {
        if (!(resolved.runtime() instanceof ConsoleStreamSupport support)) return null;
        String handle = resolved.spec().handle();
        String output;
        try {
            output = support.consoleTail(handle, MOST_TAIL_LINES);
        } catch (IOException | RuntimeException none) {
            return null;
        }
        try {
            String kept = ConsoleRedaction.redactWhole(output, workloadId).strip();
            if (kept.isEmpty()) return null;
            List<Row> newest = Models.get(InstanceLogModel.class).findByInstanceId(workloadId, 1);
            String written = newest.isEmpty() ? null : newest.getFirst().get(InstanceLogModel.LOG_TEXT);
            if (written != null && written.strip().endsWith(kept)) return null;
            InstanceConsoleLogs.sinkFor(workloadId, handle, Db.currentOrDefault()).flush(kept);
            return null;
        } catch (RuntimeException unkept) {
            Blast.log("CONSOLE: the last output of", handle, "could not be kept -", unkept.getMessage());
            return HohenheimMicrocopy.INSTANCE.of("replaced_output_not_kept")
                .withArg("reason", HohenheimViolations.reasonOf(unkept));
        }
    }

    /**
     * Keeps the words a virtual machine's start was refused in as a console episode of its own, so the app's log says
     * why it is down where its emulator left nothing a reader may see; the emulator's own lines never go there.
     *
     * AIDEV-NOTE: a machine whose emulator stopped at once printed nothing on its console, so its log read empty
     * (lambik 2026-12-09); best effort as {@link #keepReplacedOutput} is: a write that fails is logged, never thrown.
     */
    static void keepRefusal(InstanceService.@NonNull Resolved resolved, int workloadId, @NonNull String words) {
        try {
            InstanceConsoleLogs.sinkFor(workloadId, resolved.spec().handle(), Db.currentOrDefault())
                .flush(ConsoleRedaction.redactWhole(words, workloadId).strip());
        } catch (RuntimeException unkept) {
            Blast.log("CONSOLE: the refused start of", resolved.spec().handle(), "could not be kept -",
                unkept.getMessage());
        }
    }

    /**
     * The newest console episode the workload kept, whichever run or session wrote it.
     *
     * @return its last {@code lines} lines; null when it kept none
     */
    private static @Nullable String keptOutput(int workloadId, int lines) {
        List<Row> newest = Models.get(InstanceLogModel.class).findByInstanceId(workloadId, 1);
        return ConsoleEpisodes.lastLines(newest.isEmpty() ? null : newest.getFirst().get(InstanceLogModel.LOG_TEXT),
            lines);
    }

    /**
     * The refusal of a log read of an app the daemon has no container of: never deployed, or its newest deploy failed,
     * whose run the reader may read the reason in.
     *
     * @param app the app the reader asked for, whose runs are read (an application's, never its release's)
     */
    private static @NonNull Violations noContainer(@NonNull Row app, @NonNull AccessContext reader) {
        for (OperationRun run : OperationRuns.recentFor(InstanceOperations.INSTANCE,
                InstanceOperations.INSTANCE.keyOf(app), RECENT_RUNS, reader)) {
            if (run.operation() != InstanceOperations.DEPLOY) {
                continue;
            }
            String code = run.status().isTerminal() && run.status() != OperationRunStatus.SUCCEEDED
                ? DeployFailure.codeOf(run, reader) : null;
            if (code == null) {
                break;
            }
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("logs_no_container_failed")
                .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME))).withArg("run", code));
        }
        return HohenheimViolations.instanceRefusal("logs_no_container", app, null);
    }

    /**
     * Attach a viewer to an instance's console: ensures the session, replays its ring and
     * then follows live. The SAME funnel for the WebSocket handler and for anything else
     * that wants console output, so what a viewer sees is defined in exactly one place --
     * redacted text off the session ring, never the driver's raw stream.
     *
     * @return the detach handle; closing it twice is a no-op
     * @throws Violations {@code console_unsupported}, {@code console_not_running}
     */
    public static @NonNull Subscription subscribe(int instanceId,
                                                  @NonNull Consumer<String> viewer) {
        Viewer attached = attach(instanceId);
        attached.follow(viewer);
        return attached;
    }

    /**
     * Attach to an instance's console WITHOUT following it yet: the viewer learns whether
     * the console is interactive first (a pl-terminal renders raw terminal bytes and a
     * line console differently), then {@link Viewer#follow}s. Same funnel and same
     * session as {@link #subscribe}; keystrokes and resize frames ride the same handle.
     *
     * @throws Violations {@code console_unsupported}, {@code console_not_running}
     */
    public static @NonNull Viewer attach(int instanceId) {
        InstanceConsoleSession attached = ensureSession(instanceId);
        return new Viewer() {

            private @NonNull InstanceConsoleSession session = attached;
            private @Nullable Consumer<String> following;

            @Override
            public boolean interactive() {
                return this.session.interactive();
            }

            @Override
            public void follow(@NonNull Consumer<String> viewer) {
                this.following = viewer;
                if (!this.session.subscribe(viewer)) {
                    // Released as idle between the attach and this follow: its successor serves the viewer.
                    this.session = ensureSession(instanceId);
                    this.session.subscribe(viewer);
                }
            }

            @Override
            public void write(@NonNull String keystrokes) throws IOException {
                this.session.writeRaw(keystrokes);
            }

            @Override
            public void resize(int cols, int rows) throws IOException {
                this.session.resize(cols, rows);
            }

            @Override
            public void close() {
                Consumer<String> viewer = this.following;
                this.following = null;
                if (viewer != null) {
                    this.session.unsubscribe(viewer);
                    releaseIfIdle(this.session);
                }
            }
        };
    }

    /** Detach handle for {@link #subscribe}. */
    public interface Subscription extends AutoCloseable {
        @Override void close();
    }

    /**
     * One viewer's handle on a console: output out, and -- for an INTERACTIVE console
     * only -- keystrokes and geometry in. The write side needs no second capability
     * check: {@code console} already gates the attach, and typing into a terminal one
     * may watch is what a terminal is.
     */
    public interface Viewer extends Subscription {

        /** Whether the workload sits behind a pseudo-terminal. */
        boolean interactive();

        /** Replay the session ring, then follow live chunks (redacted text). */
        void follow(@NonNull Consumer<String> viewer);

        /**
         * Raw keystrokes toward the pseudo-terminal.
         *
         * @throws IOException when the console is not interactive or the write is refused
         */
        void write(@NonNull String keystrokes) throws IOException;

        /**
         * The viewer's terminal geometry, handed to the pseudo-terminal.
         *
         * @throws IOException when the console is not interactive or the driver refuses
         */
        void resize(int cols, int rows) throws IOException;
    }

    /** The live session of an instance, or null. */
    public static @Nullable InstanceConsoleSession peek(int instanceId) {
        InstanceConsoleSession session = SESSIONS.get(key(instanceId));
        return session != null && !session.isEnded() ? session : null;
    }

    /**
     * Send one console command to a running instance (admin console form, schedules
     * later). Routing through the hub is what makes a typed stop command an OBSERVED
     * stop everywhere crash detection looks.
     *
     * @throws Violations {@code console_send_failed} carrying the transport's reason
     */
    public static void sendCommand(int instanceId, @NonNull String command) {
        sent(instanceId, command, false);
    }

    /**
     * {@link #sendCommand}, then what the console printed in the moment after the line ({@link #PRINTED_WINDOW}),
     * redacted as every viewer reads it and bounded: a console's output has no end a reply could be read to, so this
     * is what the server said soon, never all it will say.
     *
     * @return the printed text, empty when the console printed nothing in that moment
     * @throws Violations {@code console_send_failed} carrying the transport's reason
     */
    public static @NonNull String sendCommandReading(int instanceId, @NonNull String command) {
        return sent(instanceId, command, true);
    }

    private static @NonNull String sent(int instanceId, @NonNull String command, boolean reading) {
        // THE console-write gate, on the funnel every surface reaches (CMS form,
        // automation API, schedule step) -- a per-handler copy is how the API ends up
        // a wider door than the UI (see HohenheimAccess.requireOperationCapability).
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.CONSOLE);
        InstanceConsoleSession session = ensureSession(instanceId);
        Printed printed = new Printed();
        if (reading && !session.subscribe(printed)) {
            // Released as idle between the ensure and this read: its successor takes the line.
            session = ensureSession(instanceId);
            session.subscribe(printed);
        }
        StringBuilder text = new StringBuilder();
        try {
            // The subscribe replayed what the console printed before: only what follows the line is its answer.
            printed.chunks.clear();
            // Armed before the line goes: the moment after it starts as it is typed.
            Now.Deadline window = Now.deadline(PRINTED_WINDOW);
            session.sendCommand(command);
            while (reading && text.length() < PRINTED_MOST) {
                String chunk = printed.chunks.poll();
                if (chunk != null) {
                    text.append(chunk);
                    continue;
                }
                Now.Deadline wait = text.isEmpty() ? window
                    : Now.deadline(Duration.ofNanos(Math.min(window.remainingNanos(), PRINTED_QUIET.toNanos())));
                if (wait.passed()) {
                    break;
                }
                CompletableFuture<Void> next = printed.next();
                if (!printed.chunks.isEmpty()) {
                    continue;
                }
                try {
                    Pace.await(next, wait);
                } catch (TimeoutException quiet) {
                    // What came as the wait ended is still the answer.
                    for (String late = printed.chunks.poll(); late != null && text.length() < PRINTED_MOST;
                            late = printed.chunks.poll()) {
                        text.append(late);
                    }
                    break;
                }
            }
        } catch (IOException e) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("console_send_failed")
                .withArg("reason", HohenheimViolations.reasonOf(e)));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException impossible) {
            throw new IllegalStateException("a printed chunk's signal never fails", impossible);
        } finally {
            if (reading) {
                session.unsubscribe(printed);
            }
            releaseIfIdle(session);
        }
        return text.length() > PRINTED_MOST ? text.substring(0, PRINTED_MOST) : text.toString();
    }

    /**
     * What a console printed after a typed line, chunk by chunk, each one waking the reader waiting on {@link #next}:
     * the wait is {@link Pace}'s, so a moved clock ends it as the real one does, and never a raw real-time poll.
     */
    private static final class Printed implements Consumer<String> {

        private final Queue<String> chunks = new ConcurrentLinkedQueue<>();
        private final AtomicReference<CompletableFuture<Void>> arrived = new AtomicReference<>(Pace.wakingFuture());

        @Override
        public void accept(String chunk) {
            this.chunks.add(chunk);
            this.arrived.get().complete(null);
        }

        /** @return the signal of the next chunk; check the queue after taking it, a chunk may have come between */
        @NonNull CompletableFuture<Void> next() {
            CompletableFuture<Void> next = Pace.wakingFuture();
            this.arrived.set(next);
            return next;
        }
    }

    /**
     * Graceful console stop: when stdin is delivered and the template declares a stop command, send it and wait up to
     * the grace window for the workload to exit on its own. An exclusive console nothing holds is opened for the
     * command alone and let go after it, so a stop command never keeps the console between stops.
     *
     * @return true when the workload exited from the console command
     */
    static boolean tryGracefulStop(InstanceService.@NonNull Resolved resolved, int instanceId, int graceSeconds,
                                   @NonNull HostLeases leases) {
        InstanceConsoleSession session = peek(instanceId);
        if (session == null) {
            session = openForStop(resolved, instanceId, leases);
        }
        if (session == null || !session.stdinDelivered() || session.stopCommand() == null) {
            return false;
        }
        session.markSettledByOperation();
        try {
            session.sendCommand(session.stopCommand());
        } catch (IOException e) {
            Blast.log("CONSOLE: graceful stop of instance", instanceId, "could not send"
                + " the stop command:", e.getMessage());
            releaseIfIdle(session);
            return false;
        }
        boolean ended = session.awaitEnd(graceSeconds * 1000L);
        releaseIfIdle(session);
        return ended;
    }

    /**
     * The session a stop opens to send its stop command, for an exclusive console only (any other keeps its session
     * from deploy on); null when nothing is declared or the console cannot be opened (held by someone else), which
     * leaves the stop to the daemon.
     */
    private static @Nullable InstanceConsoleSession openForStop(InstanceService.@NonNull Resolved resolved,
                                                                int instanceId, @NonNull HostLeases leases) {
        String stopCommand = WorkloadStop.of(resolved.row()).command();
        if (stopCommand == null || !(resolved.runtime() instanceof ConsoleStreamSupport support)
                || !support.consoleExclusive()) {
            return null;
        }
        try {
            return open(support, resolved, instanceId, stopCommand, leases, Db.currentOrDefault(),
                generation(instanceId));
        } catch (Violations refused) {
            Blast.log("CONSOLE: could not open the console of instance", instanceId, "for its stop command:",
                refused.getMessage());
            return null;
        }
    }

    /** Mark the coming exit as settled by the operation holding the record's claim (stop, destroy, a move). */
    static void markStopExpected(int instanceId) {
        InstanceConsoleSession session = SESSIONS.get(key(instanceId));
        if (session != null) {
            session.markSettledByOperation();
        }
    }

    /**
     * Declare a value secret on an instance whose console is ALREADY streaming: without
     * this, a variable written while an operator watches would ride the open session in the
     * clear until the next attach. Called from the variable write funnel, never by a caller
     * that merely happens to hold a secret string. It covers only output not yet emitted: an occurrence whose start
     * already streamed is not recognized (KnownValueRedactor.addSecret). A value too short to redact is named (by its
     * key) in the log.
     */
    public static void registerSecret(int instanceId, @NonNull String key, @Nullable String value) {
        InstanceConsoleSession session = peek(instanceId);
        if (session != null && value != null && !session.addSecret(value)) {
            Blast.log("CONSOLE: secret variable", key, "of instance", instanceId, "is shorter than",
                KnownValueRedactor.MIN_LENGTH, "characters and is NOT redacted from its console");
        }
    }

    /** Test seam: write the live episode's history row now instead of at the interval. */
    public static void flushLogNow(int instanceId) {
        InstanceConsoleSession session = peek(instanceId);
        if (session != null) {
            session.flushLogNow();
        }
    }

    /** Close and forget an instance's session (destroy, redeploy replacement). */
    static void closeSession(int instanceId) {
        String key = key(instanceId);
        InstanceConsoleSession session;
        synchronized (GENERATIONS) {
            GENERATIONS.remove(new Generation(key));
            session = SESSIONS.remove(key);
        }
        if (session != null) {
            session.close();
        }
    }

    /**
     * Ends every session as the hub's own close: each pump writes its episode down and ends (no exit policy runs), and
     * the retired generations keep any late callback from stamping and end every readiness watch, a watch whose
     * session already ended by itself included. The pool's stop runs it, and so must whatever ends a controller's
     * run without one.
     */
    public static void closeAll() {
        List<InstanceConsoleSession> closing;
        synchronized (GENERATIONS) {
            GENERATIONS.clear();
            closing = List.copyOf(SESSIONS.values());
            SESSIONS.clear();
        }
        closing.forEach(InstanceConsoleSession::close);
    }

    /** @return the runtime member the pumps and readiness checks run on */
    public static JobRunnerGroup.@NonNull Member pumps() {
        return PUMPS;
    }

    private static JobRunnerGroup.@NonNull Member consolePool() {
        JobRunnerGroup.Member pool = RuntimeJobs.GROUP.member("hh-instance-console", JobRunnerGroup.StopMode.DRAIN);
        pool.whenStopped(InstanceConsoles::closeAll);
        return pool;
    }

    /** Test hook: every live session's count (the leak assertion's subject). */
    public static int liveSessionCount() {
        SESSIONS.values().removeIf(InstanceConsoleSession::isEnded);
        return SESSIONS.size();
    }

    /** Closes and forgets a session nothing needs any more, when its console is exclusive (Incus). */
    private static void releaseIfIdle(@NonNull InstanceConsoleSession session) {
        if (session.releaseIfIdle()) {
            SESSIONS.remove(session.scopeKey(), session);
        }
    }

    // -- internals ------------------------------------------------------------

    private static @NonNull InstanceConsoleSession open(@NonNull ConsoleStreamSupport support,
                                                        InstanceService.@NonNull Resolved resolved,
                                                        int instanceId,
                                                        @Nullable String stopCommand,
                                                        @NonNull HostLeases leases,
                                                        @Nullable Datasource datasource, Generation generation) {
        if (!isCurrent(generation)) {
            throw HohenheimViolations.instanceRefusal("console_open_failed", resolved.row(), null);
        }
        ConsoleStreamSupport.Console console;
        try {
            console = support.openConsole(resolved.spec().handle());
        } catch (IOException e) {
            throw HohenheimViolations.instanceRefusal("console_open_failed", resolved.row(), e);
        }
        int serverId = resolved.serverId();
        String name = resolved.row().get(InstanceModel.NAME);
        // Built HERE, under the caller's Db scope: the pump thread must never have to read
        // the variable table itself. An unreadable table opens a MASKING redactor (every line
        // the placeholder, the failure logged), never a stream that could carry a secret raw.
        String handle = resolved.spec().handle();
        String key = generation.key();
        InstanceConsoleSession session = new InstanceConsoleSession(instanceId, key,
            handle, console, support.consoleExclusive(), (cols, rows) -> support.resizeConsole(handle, cols, rows),
            stopCommand, ConsoleRedaction.redactorFor(instanceId),
            InstanceConsoleLogs.sinkFor(instanceId, resolved.spec().handle(), datasource),
            generation,
            (endedSession, termination, detail) -> handleStreamEnd(endedSession, instanceId,
                serverId, name, support, leases, datasource, termination, detail));
        // A slow attach (including a readiness retry) must never adopt the replacement's generation.
        InstanceConsoleSession winner = null;
        synchronized (GENERATIONS) {
            if (isCurrent(generation)) {
                winner = SESSIONS.compute(key, (ignored, existing) ->
                    existing == null || existing.isEnded() ? session : existing);
            }
        }
        if (winner != session) {
            session.close();
            if (winner != null) return winner;
            throw HohenheimViolations.instanceRefusal("console_open_failed", resolved.row(), null);
        }
        try {
            session.start(PUMPS.get());
        } catch (IllegalStateException stopped) {
            SESSIONS.remove(key, session);
            session.close();
            throw stopped;
        }
        return session;
    }

    /**
     * The exit policy, run once per stream end on the pump thread, which is detached system
     * work (see InstanceConsoleSession), so a crash restart is the system's. An observed stop
     * (console stop command, or an operator stop/destroy) SUPPRESSES crash handling --
     * the same exit is "stopped" with it and "crashed" without it.
     */
    private static void handleStreamEnd(@NonNull InstanceConsoleSession session,
                                        int instanceId, int serverId, @NonNull String name,
                                        @NonNull ConsoleStreamSupport support,
                                        @NonNull HostLeases leases,
                                        @Nullable Datasource datasource,
                                        ConsoleStream.@NonNull Termination termination,
                                        @NonNull String detail) {
        boolean stopObserved = session.stopObserved();
        // Remove only THIS session: a redeploy may already have replaced it.
        SESSIONS.remove(session.scopeKey(), session);
        if (termination == ConsoleStream.Termination.CONSUMER_CLOSED) {
            return;
        }
        if (session.settledByOperation()) {
            // The stop/destroy that marked this exit holds the record's claim and stamps the outcome itself. Queueing
            // for that claim here took it right after the operation let go, so a deploy straight after a stop was
            // refused as an operation in progress. A stop that then failed leaves the outcome to the status reconciler.
            return;
        }
        if (termination == ConsoleStream.Termination.DAEMON_LOST) {
            // UNREACHABLE doctrine: we observed a transport failure, not a workload
            // outcome, so no status is stamped off it.
            Blast.log("CONSOLE: lost the daemon stream of instance", instanceId,
                detail.isEmpty() ? "" : "(" + detail + ")");
            return;
        }
        judgeEnd(session, instanceId, serverId, name, support, leases, datasource, stopObserved, false);
    }

    /**
     * Asks the daemon for the exit a stream's end announced, and runs the exit policy on it.
     *
     * AIDEV-NOTE: a stream ends with its workload's output, which can be a moment before its daemon records the exit
     * (a kill for memory on a loaded server): such an end was once taken for a hiccup and the death left to the next
     * sweep. So a workload said to run is asked for once more, and only then left to a reconciler's turn, which
     * watches it again when it does run ({@link #watchAgain}).
     *
     * @param again whether this is the second asking
     */
    private static void judgeEnd(@NonNull InstanceConsoleSession session, int instanceId, int serverId,
                                 @NonNull String name, @NonNull ConsoleStreamSupport support,
                                 @NonNull HostLeases leases, @Nullable Datasource datasource, boolean stopObserved,
                                 boolean again) {
        HandlerSupport.inScope(datasource, () -> {
            Integer exitCode;
            try {
                exitCode = support.exitCode(session.handle());
            } catch (IOException e) {
                Blast.log("CONSOLE: instance", instanceId, "stream ended but the daemon"
                    + " could not confirm the exit:", e.getMessage());
                return;
            }
            if (exitCode == null && !again) {
                try {
                    PUMPS.get().schedule(() -> ExecutionIdentity.runDetachedAsSystem(
                        HohenheimSystemPurposes.INSTANCE_CONSOLE, () -> judgeEnd(session, instanceId, serverId, name,
                            support, leases, datasource, stopObserved, true)), END_ASKED_AGAIN_MS);
                } catch (IllegalStateException stopped) {
                    // The runtime stopped: the next start's sweep judges the workload.
                }
                return;
            }
            boolean[] observeLater = {exitCode == null};
            if (exitCode == null) {
                Blast.log("CONSOLE: stream of instance", instanceId,
                    "ended while the container still runs; not treating it as an exit");
            } else {
                try {
                    // The whole exit policy runs under the record's claim and only for the current generation: an exit
                    // observed by a console a redeploy already replaced must not stamp, release the replacement's
                    // observed port claims or restart it.
                    InstanceOperationLock.of(leases).exclusive(instanceId, InstanceOperationLock.Contention.QUEUE,
                        () -> {
                            observeLater[0] = applyExitPolicy(session, instanceId, serverId, name, leases,
                                stopObserved, exitCode);
                        });
                } catch (Violations refused) {
                    Blast.log("CONSOLE: exit policy of instance", instanceId, "refused:", refused.getMessage());
                }
            }
            if (observeLater[0]) {
                // Queued once the claim is released: the reconciler's turn observes again under its own claim and
                // brings the workload back if its daemon then says it is down, so the restart is never lost, or
                // watches it again if it runs.
                HandlerSupport.inBackground(() -> new InstanceStatusReconciler(new InstanceService(leases, () -> {}))
                    .takeTurn(instanceId, null));
            }
        });
    }

    /**
     * The exit policy proper, under the record's claim.
     *
     * @return whether the daemon could not be asked about a crash to restart, so a reconciler turn must follow
     */
    private static boolean applyExitPolicy(@NonNull InstanceConsoleSession session, int instanceId, int serverId,
                                           @NonNull String name, @NonNull HostLeases leases, boolean stopObserved,
                                           int exitCode) {
        if (!isCurrent(session)) {
            Blast.log("CONSOLE: exit", exitCode, "of a replaced console of instance", instanceId,
                "is not this deployment's; ignored");
            return false;
        }
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        if (row == null || !(InstanceModel.STATUS_RUNNING.equals(row.get(InstanceModel.STATUS))
                || InstanceModel.STATUS_STARTING.equals(row.get(InstanceModel.STATUS)))) {
            return false;
        }
        if (stopObserved) {
            // A typed stop command settles like an operator stop, keeping the port claims for the next start.
            stampIfAnyRunning(leases, serverId, name, instanceId,
                InstanceModel.STATUS_STOPPED, "observed stop, exit " + exitCode, null, null);
            return false;
        }
        boolean restart = restartsOnCrash(row)
            && InstanceModel.roleRestartsOnCrash(row.get(InstanceModel.RUNTIME_ROLE));
        if (!restart) {
            if (!stampIfAnyRunning(leases, serverId, name, instanceId,
                exitCode == 0 ? InstanceModel.STATUS_STOPPED : InstanceModel.STATUS_ERROR,
                "unexpected exit " + exitCode + ", crash policy none",
                exitCode == 0 ? null : HohenheimActivityAction.WORKLOAD_EXITED, String.valueOf(exitCode))) return false;
            PortLedger.releaseOwnerObserved(InstanceModel.MODEL_ID, instanceId);
            return false;
        }
        // The stream ended before we took the claim. A sweep may already have counted it, or the
        // daemon may have started it again: a running guest is never replaced. A daemon that cannot be asked is no
        // answer either way, so the restart is handed to a reconciler turn rather than lost.
        InstanceService instances = new InstanceService(leases, () -> {});
        ContainerState state;
        try {
            state = instances.observedStatus(instanceId, false).state();
        } catch (RuntimeException couldNotObserve) {
            Blast.log("CONSOLE: could not observe instance", instanceId, "after its exit:",
                couldNotObserve.getMessage());
            state = ContainerState.UNREACHABLE;
        }
        if (state == ContainerState.RUNNING) {
            return false;
        }
        if (state == ContainerState.UNREACHABLE) {
            return true;
        }
        // Clean-exit-as-crash: with the restart policy ANY unobserved exit is a
        // crash, exit code 0 included (game servers "finish" cleanly when they die).
        // Nor is an exit while its database server does not answer a crash of the app: it is not counted, and the
        // bring-back below waits for that server.
        if (!DatabaseWaits.holds(row) && flapExceeded(instanceId)) {
            if (!stampIfAnyRunning(leases, serverId, name, instanceId,
                InstanceModel.STATUS_ERROR,
                "crash loop: " + FLAP_THRESHOLD + " consecutive crashes",
                HohenheimActivityAction.WORKLOAD_CRASH_LOOPED, null)) return false;
            PortLedger.releaseOwnerObserved(InstanceModel.MODEL_ID, instanceId);
            alertCrashLoop(instanceId, name);
            return false;
        }
        Blast.log("CONSOLE: instance", instanceId, "crashed (exit " + exitCode
            + ", no observed stop); crash policy restart -> bringing it back");
        try {
            instances.bringUp(instanceId);
        } catch (Violations refused) {
            Blast.log("CONSOLE: crash restart of instance", instanceId, "refused:",
                refused.getMessage());
            // Still under the record's claim: the refusal becomes the record's ERROR cause, never only this line.
            InstanceOperationGuard.stampRestartRefused(leases, instanceId, serverId, name,
                Set.of(InstanceModel.STATUS_RUNNING, InstanceModel.STATUS_STARTING), refused);
        }
        return false;
    }

    /** Stamp from starting OR running (whichever the exit interrupted). */
    private static boolean stampIfAnyRunning(@NonNull HostLeases leases, int serverId,
                                          @NonNull String name, int instanceId,
                                          @NonNull String status, @NonNull String why,
                                          @Nullable HohenheimActivityAction cause, @Nullable String detail) {
        // Called under the claim, after the generation check: the re-entrant stamps need no second one.
        return stampIfStatus(leases, serverId, name, instanceId, () -> true,
            InstanceModel.STATUS_RUNNING, status, why, cause, detail)
            || stampIfStatus(leases, serverId, name, instanceId, () -> true,
            InstanceModel.STATUS_STARTING, status, why, cause, detail);
    }

    static void forgetCrashes(String handle) {
        CRASH_LOG.remove(handle);
    }

    /** Shared crash-flap clock: the console watch AND the status reconciler both count
     * their observed crashes here, so a workload flapping across BOTH lanes still trips
     * one threshold instead of two half-full ones. */
    static boolean flapExceeded(int instanceId) {
        Crashes episode = CRASH_LOG.compute(key(instanceId), (handle, prior) -> {
            int count = prior == null || prior.last().elapsedNanos() > Now.budgetNanos(Duration.ofMillis(flapWindowMs))
                ? 1 : Math.min(FLAP_THRESHOLD, prior.count() + 1);
            return new Crashes(count, Now.stopwatch(), null);
        });
        return episode.count() >= FLAP_THRESHOLD;
    }

    /** A start after suspension opens a new episode; the automatic attempts before suspension do not. */
    static void started(int instanceId) {
        CRASH_LOG.computeIfPresent(key(instanceId), (handle, prior) ->
            prior.count() >= FLAP_THRESHOLD ? null : new Crashes(prior.count(), prior.last(), null));
    }

    /** End an episode early only on sustained running, never on a start or a single good sample. */
    static void sampleRecovery(int instanceId, @Nullable InstanceStatus live) {
        CRASH_LOG.computeIfPresent(key(instanceId), (handle, prior) -> {
            boolean well = live != null && live.runningStill() && switch (live.health()) {
                case HEALTHY, NONE -> true;
                case STARTING, UNHEALTHY -> false;
            };
            if (!well) {
                return new Crashes(prior.count(), prior.last(), null);
            }
            Now.Stopwatch since = prior.wellSince();
            if (since == null) {
                return new Crashes(prior.count(), prior.last(), Now.stopwatch());
            }
            return since.elapsedNanos() >= STABLE_NANOS ? null : prior;
        });
    }

    static void alertCrashLoop(int instanceId, @NonNull String name) {
        Alerts.trySend(NotificationEvents.INSTANCE_CRASH_LOOP, Alerts.about(InstanceModel.MODEL_ID, instanceId),
            HohenheimMicrocopy.ALERT.of("crash_loop_subject").withArg("name", name),
            HohenheimMicrocopy.ALERT.of("crash_loop_body").withArg("name", name));
    }

    /** The controller-scoped name of an instance's workload: THE key of every console registry here. */
    private static @NonNull String key(int instanceId) {
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);
    }
}
