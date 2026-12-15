package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.zenit.bench.RunSummary;
import be.elevenways.zenit.bench.words.BenchWords;
import be.elevenways.zenit.bench.Family;
import be.elevenways.zenit.bench.Json;
import be.elevenways.zenit.bench.JsonProgress;
import be.elevenways.zenit.bench.LeftOutReason;
import be.elevenways.zenit.bench.Outcome;
import be.elevenways.zenit.bench.ResultFile;
import be.elevenways.zenit.bench.RunResult;
import be.elevenways.zenit.bench.Scratch;
import be.elevenways.zenit.bench.Watchdog;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.lease.RunClaims;
import be.elevenways.zenit.common.orm.model.ModelChanges;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.live.LiveServer;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.peer.SharedStates;
import be.elevenways.protoblast.common.thread.JobRunner;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * THE home of measuring a machine (board FO178): one run of the program at a time per machine, started by an operator
 * or by the weekly run, fed by its progress lines, stopped by SIGTERM, and recorded whatever happens.
 *
 * AIDEV-NOTE: the one rule of ownership: a measurement belongs to its FOLLOWER, the process that started it, which
 * follows it to its end and is the only one that signals it, reads its result into the row or removes its files while
 * it lives. The row names the follower by a token written before the row ({@link SpeedRunModel#FOLLOWER}), and the
 * follower holds that token's lease for the run's life: zenit's run-ownership rule (RunClaims, a heartbeated lease)
 * says whether it still lives. Everyone else only reads. For a run whose follower is provably gone the settle step
 * ({@link #settle}) never signals: the program still running there (proven ours by its exact result path) is left and
 * looked at again next minute; gone with a result file that reads, that file is the program's own established
 * outcome, stored as what it says and marked picked up; gone without one is "outcome unknown"; a machine that does not
 * answer changes nothing; only then is that run's result file removed by its stored path, and the program's own
 * leftover sweep run once for that machine. A run whose program never started (no result path) ends "outcome unknown"
 * only once its follower is gone. Every act of a follower (storing the run's path, launching the program, signalling
 * it, writing progress or the end, removing a file) first proves its lease is still its own, and every write to the
 * row is conditional on the row still running under its token ({@link #own}): a write that changed no row means "not
 * mine any more", and the follower stops there, launches nothing, signals nothing and removes nothing. The settle step
 * re-reads a row after taking its lease and before judging it. "Never two measurements on one machine" holds on the
 * machine: the launch takes a lock there (SpeedProgram.LOCK) for the program's life.
 *
 * AIDEV-NOTE: what no lease can fence: a follower that proved its lease the moment before launching and then froze
 * for longer than a lease lives launches a program whose row was meanwhile judged. That window is the launch call
 * itself; the program then runs to its own end under the machine's lock, and its result file is swept by its next
 * start in that folder.
 *
 * AIDEV-NOTE: a run lives and dies with its follower: when Hohenheim stops (the runtime leaves READY, or the
 * shutdown step {@link #stopFollowed} runs) the follower asks its program to stop by its identity, waits for the
 * program's own bounded stop and ends the row "stopped", Hohenheim restarted. The numbers: the service stops with
 * TimeoutStopSec=60 and KillMode=control-group (tools/install-host.sh), so systemd sends SIGTERM to a program on
 * Hohenheim's own machine at the same moment; the program ends within {@link #PROGRAM_STOP} (25 s) of any stop, the
 * follower waits {@link #STOP_GRACE} (30 s) and the shutdown step waits at most that, well inside the 60 s. On a
 * machine reached by ssh the follower's identity-checked SIGTERM is the only request, with the same bound; there
 * systemd's SIGTERM ends the local ssh client at once, so the follower sees no end. A delivered stop is therefore
 * written on the running row the moment it lands (Followed.deliveredForRestart), and whoever then finds the program
 * gone without a result, the follower or the settle step after the next start, ends it "stopped", Hohenheim restarted;
 * an undelivered one leaves "outcome unknown". On Hohenheim's own machine systemd's SIGTERM can stop the program
 * before the shutdown step marks the run: a stop nobody here asked, seen while this Hohenheim stops, is that restart.
 * The followed process is left out of the JVM's subprocess reaper so it is not
 * killed before that (HostShell.startFollowed). A crash or a power cut is what {@link #settle} is for.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedRuns {

    private static final LeaseKeys KEYS = LeaseKeys.declare(HohenheimIds.id("speed_machine"), "hohenheim_speed_");

    /** The follower leases, one per run, keyed by the run's follower token. */
    public static final LeaseKeys RUN_KEYS = LeaseKeys.declare(HohenheimIds.id("speed_run"),
        "hohenheim_measurement_");

    /** Hohenheim's own ceiling: the program's 15 minutes, its forced end 20 s after that and its 20 s result write. */
    static final Duration CEILING = Duration.ofMinutes(16);

    /**
     * The program's own bound on ending after SIGTERM (zenit-bench docs/thresholds.md): its forced end
     * Watchdog.GRACE_SECONDS after any stop, then its shutdown hooks' Scratch.CLOSE_MILLIS; a stopped run writes no
     * result. 25 s today.
     *
     * AIDEV-NOTE: a SIGTERM that lands while the program writes a measured run's result waits for that write, which
     * is bounded by zenit-bench's Main.RESULT_SECONDS (20 s, package-private there), equal to the forced end's grace.
     */
    static final Duration PROGRAM_STOP = Duration.ofSeconds(Watchdog.GRACE_SECONDS).plusMillis(Scratch.CLOSE_MILLIS);

    /**
     * What the follower gives its program after SIGTERM, and the shutdown step's whole wait: the program's bound and a
     * margin for the follower's last writes. 30 s today, inside the service's 60 s stop time.
     */
    public static final Duration STOP_GRACE = PROGRAM_STOP.plusSeconds(5);

    /** The followed process's own stop, a backstop never reached while this class follows it. */
    private static final Duration BACKSTOP = CEILING.plus(STOP_GRACE).plusSeconds(60);

    /** How often a run's progress is written at most, beside every family's end. */
    private static final Duration PROGRESS_EVERY = Duration.ofMillis(500);

    /** How long one wait for the program's next bytes lasts, so a stop and the ceiling are seen in time. */
    private static final Duration TURN = Duration.ofMillis(250);

    /** Announced keyed by a server record when a run of its machine changed, so its Speed tab redraws. */
    public static final Identifier CHANGED = HohenheimIds.id("speed_runs");

    /** The runs this process follows, by run id: whoever follows a run here holds its lease. */
    private static final Map<Integer, Followed> FOLLOWING = new ConcurrentHashMap<>();

    /** How many times runs or weekly times changed in this process: what SpeedStates reads its documents again by. */
    private static final AtomicLong CHANGES = new AtomicLong();

    /** Drains a program this process stopped following, so its lines never block it; it signals nothing. */
    private static final JobRunner LET_GO = JobRunner.createProcessGlobal("speed-let-go");

    /** Delivers a stop on a thread of its own, so a machine slow to answer never holds up reading the program. */
    private static final JobRunner SIGNALS = JobRunner.createProcessGlobal("speed-signal");

    /** When an undelivered stop is tried again. */
    private static final Backoff SIGNAL_AGAIN = Backoff.exponential(Duration.ofSeconds(1), 2, Duration.ofSeconds(30));

    /** What asked for a run. */
    public enum Trigger {
        PERSON("person"),
        WEEKLY("weekly"),
        FILE("file");

        private final String key;

        Trigger(@NonNull String key) {
            this.key = key;
        }

        public @NonNull String key() {
            return this.key;
        }
    }

    /** Why a measurement did not start: never two on one machine, and a running one is known only by its machine. */
    public enum Skip {
        ALREADY_MEASURING("already-measuring"),
        /** A run of this machine is running and its machine did not answer whether its program still lives. */
        MACHINE_NOT_ANSWERED("machine-not-answered"),
        /** Another server record of the same machine already had it measured in this weekly hour. */
        SECOND_RECORD("second-record");

        private final String key;

        Skip(@NonNull String key) {
            this.key = key;
        }

        public @NonNull String key() {
            return this.key;
        }

        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.SPEED.of("speed_skip_" + BenchWords.token(this.key));
        }

        /** @return the skip a stored key names; one this build does not know is null, logged once */
        public static @Nullable Skip ofKey(@Nullable String key) {
            for (Skip skip : values()) {
                if (skip.key.equals(key)) {
                    return skip;
                }
            }
            BenchWords.unknownMember(Skip.class, key);
            return null;
        }
    }

    /** Why a run ended as it did when that is Hohenheim's own knowledge, never the program's word. */
    public enum OwnReason {
        /** The program said it wrote its result and Hohenheim could not read it. */
        RESULT_NOT_READ("result-not-read"),
        /** The program's lines stopped before its end was said, and its machine says it is gone. */
        NO_END_SEEN("no-end-seen"),
        /** Hohenheim failed while following it, before its program started. */
        HOHENHEIM_ERROR("hohenheim-error"),
        /** Its follower was lost, and its machine says it is gone without a result. */
        NOT_FOLLOWED("not-followed"),
        /** Its follower was lost before its program started; the machine was never asked. */
        NEVER_STARTED("never-started"),
        /** Every server record of its machine was removed, so no machine can ever be asked how it ended. */
        SERVER_REMOVED("server-removed"),
        /** Its follower was lost, and the result its program wrote was read afterwards. */
        PICKED_UP("picked-up"),
        /** Hohenheim's own ceiling passed and it asked the program to stop. */
        CEILING("hohenheim-ceiling"),
        /** Hohenheim stopped, and its own stop request reached the program first. */
        RESTARTED("hohenheim-restarted"),
        /** Hohenheim saw the program end "stopped" while it was stopping itself, its own stop not known to reach it. */
        STOPPING("hohenheim-stopping");

        private final String key;

        OwnReason(@NonNull String key) {
            this.key = key;
        }

        public @NonNull String key() {
            return this.key;
        }

        /** @return its words; the ceiling's say how long Hohenheim let the program run (CEILING) */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.SPEED.of("speed_reason_" + BenchWords.token(this.key))
                .withArg("after", SpeedRuns.CEILING);
        }
    }

    /** What a stop reached. */
    public enum Stopped {
        /** SIGTERM was delivered to the program. */
        ASKED,
        /** The program has not started yet; it is sent SIGTERM the moment it says its process. */
        PENDING,
        /** A run is running there that this process does not follow, or its machine did not answer. */
        NOT_DELIVERED,
        /** No run is running there. */
        NOTHING
    }

    /** What a caller hears of a run as it goes: the operation run's steps, or nothing for the weekly run. */
    public interface Listener {

        Listener NONE = new Listener() {
        };

        /** One family ended, in the program's order: measured with its score, or left out with why. */
        default void familyEnded(@NonNull Family family, @Nullable Double score, @Nullable LeftOutReason leftOut) {
        }

        /** Where the family being measured stands. */
        default void passing(@NonNull Family family, int step, int steps) {
        }

        /** @param stop runs once a stop is asked, so the caller's stop reaches the program */
        default void onStop(@NonNull Runnable stop) {
        }
    }

    /** A run this process follows: its lease and token, where its program lives and what was asked of it. */
    static final class Followed {

        final int runId;
        final String machine;
        final String token;
        final Lease lease;
        final CompletableFuture<Void> ended = new CompletableFuture<>();
        volatile @Nullable HostShell shell;
        volatile @Nullable String resultFile;
        volatile boolean started;
        volatile boolean stopAsked;
        volatile boolean restart;
        volatile boolean lost;
        private final AtomicBoolean signalled = new AtomicBoolean();
        private final AtomicBoolean asking = new AtomicBoolean();
        private volatile int misses;
        private volatile Instant askAgainAt = Instant.EPOCH;

        Followed(int runId, @NonNull String machine, @NonNull String token, @NonNull Lease lease) {
            this.runId = runId;
            this.machine = machine;
            this.token = token;
            this.lease = lease;
        }

        /** @return whether its lease is still its own, read now; once not, never again */
        boolean mine() {
            if (this.lost || !this.lease.confirmHeld()) {
                this.lost = true;
            }
            return !this.lost;
        }

        /** @return whether SIGTERM reached its program; sent once, whoever asks first, again only after a miss */
        boolean signal() {
            HostShell on = this.shell;
            String path = this.resultFile;
            if (on == null || path == null || !this.signalled.compareAndSet(false, true)) {
                return this.signalled.get();
            }
            boolean delivered = this.mine() && SpeedProgram.ask(on, path, true, false) == SpeedProgram.Seen.STOPPED;
            if (!delivered) {
                this.signalled.set(false);
            } else if (this.restart) {
                this.deliveredForRestart();
            }
            return delivered;
        }

        /**
         * Records on the running row that Hohenheim's own stop reached the program because Hohenheim stops: whoever
         * finds the program gone without a result then knows it was stopped, Hohenheim restarted (on a machine reached
         * by ssh, systemd ends the local client before the follower sees the end).
         */
        private void deliveredForRestart() {
            try {
                own(this.runId, this.token).and(SpeedRunModel.OUTCOME.eq(SpeedOutcome.RUNNING.key()))
                    .assign(SpeedRunModel.REASON, OwnReason.RESTARTED.key()).updateAll();
            } catch (RuntimeException failed) {
                // Not recorded, its pick-up reads "outcome unknown": nothing claims a stop it cannot show.
                Blast.log("SPEED: a delivered stop of a measurement of", this.machine, "was not recorded -",
                    failed.getMessage());
            }
        }

        /** Asks for SIGTERM on its own thread, one ask at a time, an undelivered one again after a back-off. */
        void signalSoon() {
            if (this.signalled.get() || Now.instant().isBefore(this.askAgainAt)
                    || !this.asking.compareAndSet(false, true)) {
                return;
            }
            try {
                SIGNALS.startBlockingThread(() -> {
                    try {
                        if (!this.signal()) {
                            this.misses++;
                            this.askAgainAt = SIGNAL_AGAIN.nextAt(this.misses);
                        }
                    } catch (RuntimeException failed) {
                        this.misses++;
                        this.askAgainAt = SIGNAL_AGAIN.nextAt(this.misses);
                        Blast.log("SPEED: a stop of a measurement of", this.machine, "was not delivered -",
                            failed.getMessage());
                    } finally {
                        this.asking.set(false);
                    }
                });
            } catch (RuntimeException refused) {
                this.asking.set(false);
                Blast.log("SPEED: a stop of a measurement of", this.machine, "could not be asked -",
                    refused.getMessage());
            }
        }

        boolean signalled() {
            return this.signalled.get();
        }
    }

    /** How the settle step judged a running run. */
    enum Judged {
        /** Its follower lives, here or in another process: nobody else touches it. */
        FOLLOWED,
        /** Its follower is gone and its program still runs on its machine: left, looked at again next minute. */
        ALIVE,
        /** Its follower is gone and its machine did not answer: nothing changed. */
        NOT_ANSWERED,
        /** It ended, as what its machine established. */
        ENDED
    }

    private SpeedRuns() {
    }

    /** @return the machine key of a server record's machine */
    public static @NonNull String machineOf(@NonNull Row server) {
        return ServerMachines.keyOf(server);
    }

    /** @return the follower leases of this process */
    private static @NonNull Leases leases() {
        return Leases.of(Models.get(SpeedRunModel.class).getResolvedDatasource());
    }

    /** @return the runs' ownership as judged by a lease coordinator; an unleased row is judged by its start */
    private static @NonNull RunClaims claims(@NonNull Leases leases) {
        return RunClaims.of(leases, RUN_KEYS).unleasedFor(CEILING.plus(STOP_GRACE));
    }

    /** @return a running row's follower lease key */
    private static @NonNull String keyOf(@NonNull Row row) {
        String token = row.get(SpeedRunModel.FOLLOWER);
        return RUN_KEYS.key(token == null ? "run-" + idOf(row) : token);
    }

    /** @see #open(Row, Trigger, String, boolean, Integer) */
    public static int open(@NonNull Row server, @NonNull Trigger trigger, @Nullable String askedBy, boolean disk)
            throws SpeedProgram.Refused {
        return open(server, trigger, askedBy, disk, null);
    }

    /**
     * Opens a run of the server's machine, followed by this process: its follower's lease is taken first, then its
     * row is written "running" naming it. Refused while a run of the machine is followed or its program still runs.
     *
     * @param hostId the server record whose weekly time asks, or null
     * @return the run's id, for {@link #measure} on this process
     * @throws SpeedProgram.Refused while the machine is being measured, or its running run's machine did not answer
     */
    public static int open(@NonNull Row server, @NonNull Trigger trigger, @Nullable String askedBy, boolean disk,
                           @Nullable Integer hostId) throws SpeedProgram.Refused {
        String machine = machineOf(server);
        Leases leases = leases();
        Lease machineLease = leases.tryAcquire(KEYS.key(machine));
        if (machineLease == null) {
            throw refusedBy(Skip.ALREADY_MEASURING);
        }
        try {
            Row running = running(machine);
            if (running != null) {
                switch (judge(running, leases, new HashSet<>())) {
                    case FOLLOWED, ALIVE -> throw refusedBy(Skip.ALREADY_MEASURING);
                    case NOT_ANSWERED -> throw refusedBy(Skip.MACHINE_NOT_ANSWERED);
                    case ENDED -> { }
                }
            }
            String token = UUID.randomUUID().toString().replace("-", "");
            Lease lease = claims(leases).take(RUN_KEYS.key(token), null);
            if (lease == null) {
                throw new IllegalStateException("the lease of a new measurement's follower could not be taken");
            }
            Followed followed = null;
            try {
                SpeedRunModel model = Models.get(SpeedRunModel.class);
                Row row = model.createEmptyRow();
                row.set(SpeedRunModel.MACHINE, machine);
                row.set(SpeedRunModel.TRIGGER, trigger.key());
                row.set(SpeedRunModel.ASKED_BY, askedBy);
                row.set(SpeedRunModel.WITHOUT_DISK, !disk);
                row.set(SpeedRunModel.HOST_ID, hostId);
                row.set(SpeedRunModel.FOLLOWER, token);
                row.set(SpeedRunModel.STARTED_AT, Now.instant());
                row.set(SpeedRunModel.OUTCOME, SpeedOutcome.RUNNING.key());
                model.save(row);
                Followed opened = new Followed(idOf(row), machine, token, lease);
                followed = opened;
                FOLLOWING.put(opened.runId, opened);
                lease.whenLost(() -> opened.lost = true);
                announce(idsOf(machine));
                return opened.runId;
            } catch (RuntimeException failed) {
                // Nobody will follow it: its entry goes, its end completes, and its row (no path) is the settle step's.
                if (followed != null) {
                    FOLLOWING.remove(followed.runId, followed);
                    followed.ended.complete(null);
                }
                release(lease);
                throw failed;
            }
        } finally {
            machineLease.release();
        }
    }

    private static SpeedProgram.@NonNull Refused refusedBy(@NonNull Skip skip) {
        return new SpeedProgram.Refused("speed_skip_" + BenchWords.token(skip.key()), Map.of(), false);
    }

    /** @return the run of this machine that is running, or null */
    public static @Nullable Row running(@NonNull String machine) {
        return Models.get(SpeedRunModel.class).find().noCache().where(SpeedRunModel.MACHINE.eq(machine))
            .and(SpeedRunModel.OUTCOME.eq(SpeedOutcome.RUNNING.key()))
            .only(SpeedRunModel.MACHINE, SpeedRunModel.FOLDER, SpeedRunModel.RESULT_PATH, SpeedRunModel.ARCHIVE,
                SpeedRunModel.FOLLOWER, SpeedRunModel.STARTED_AT).first();
    }

    /**
     * Measures a run {@link #open} opened on this process: unpacks the program on the machine when needed, runs it,
     * follows its lines and records how it ended. Runs on the calling thread until the program ended, or until this
     * process let go of it (its lease lost, its machine silent), which the settle step then judges.
     *
     * @param runId    the run {@link #open} wrote
     * @param listener what the caller hears as it goes
     * @return how it ended; running when it was let go; how another judged it once it was not this follower's any more
     */
    public static @NonNull SpeedOutcome measure(@NonNull Row server, int runId, boolean disk,
                                                @NonNull Listener listener) {
        Followed followed = FOLLOWING.get(runId);
        if (followed == null) {
            throw new IllegalStateException("run " + runId + " was not opened by this process");
        }
        String machine = followed.machine;
        List<Object> ids = idsOf(machine);
        try {
            Row shellRecord = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
            if (shellRecord == null) {
                return end(runId, followed.token, ids, SpeedOutcome.CANNOT_MEASURE, null,
                    refusalOf("speed_refused_no_shell", Map.of()));
            }
            SpeedProgram.Installed installed;
            try {
                installed = SpeedProgram.install(shellRecord);
            } catch (SpeedProgram.Refused refused) {
                return end(runId, followed.token, ids, refused.machineFact() ? SpeedOutcome.CANNOT_MEASURE
                    : SpeedOutcome.NOT_STARTED, null, refusalOf(refused.key(), refused.args()));
            }
            String resultFile = installed.resultFile(runId, followed.token);
            // Everything that finds and judges this run later is stored before its program starts, and only while the
            // run is still this follower's: an unpack that outlived its lease launches nothing.
            if (!followed.mine() || own(runId, followed.token)
                    .assign(SpeedRunModel.FOLDER, installed.tested())
                    .assign(SpeedRunModel.RESULT_PATH, resultFile)
                    .assign(SpeedRunModel.ARCHIVE, installed.sha256())
                    .updateAll() == 0) {
                return notMine(runId);
            }
            followed.shell = installed.shell();
            followed.resultFile = resultFile;
            return follow(runId, ids, installed, followed, disk, guarded(listener, machine));
        } catch (Throwable failed) {
            Blast.log("SPEED: following a measurement of", machine, "failed -", failed);
            SpeedOutcome settled = afterFailure(runId, followed.token, ids);
            if (failed instanceof Error error) {
                throw error;
            }
            return settled;
        } finally {
            FOLLOWING.remove(runId, followed);
            release(followed.lease);
            followed.ended.complete(null);
        }
    }

    /** @return the rows a follower writes: its run, only while still running under its token */
    private static @NonNull QueryBuilder<Row> own(int runId, @Nullable String token) {
        QueryBuilder<Row> query = Models.get(SpeedRunModel.class).find().where(SpeedRunModel.ID.eq(runId))
            .and(SpeedRunModel.OUTCOME.eq(SpeedOutcome.RUNNING.key()));
        return token == null ? query.and(SpeedRunModel.FOLLOWER.isNull())
            : query.and(SpeedRunModel.FOLLOWER.eq(token));
    }

    /** @return how a run stands that is no longer this follower's: as whoever judged it wrote it */
    private static @NonNull SpeedOutcome notMine(int runId) {
        Row row = Models.get(SpeedRunModel.class).find().noCache().where(SpeedRunModel.ID.eq(runId))
            .only(SpeedRunModel.OUTCOME).first();
        return row == null ? SpeedOutcome.OUTCOME_UNKNOWN : SpeedOutcome.ofKey(row.get(SpeedRunModel.OUTCOME));
    }

    /** @return the listener, whose failures are logged once and never end the following */
    private static @NonNull Listener guarded(@NonNull Listener listener, @NonNull String machine) {
        AtomicBoolean logged = new AtomicBoolean();
        return new Listener() {
            @Override
            public void familyEnded(@NonNull Family family, @Nullable Double score, @Nullable LeftOutReason leftOut) {
                this.guard(() -> listener.familyEnded(family, score, leftOut));
            }

            @Override
            public void passing(@NonNull Family family, int step, int steps) {
                this.guard(() -> listener.passing(family, step, steps));
            }

            @Override
            public void onStop(@NonNull Runnable stop) {
                this.guard(() -> listener.onStop(stop));
            }

            private void guard(@NonNull Runnable told) {
                try {
                    told.run();
                } catch (RuntimeException failed) {
                    if (logged.compareAndSet(false, true)) {
                        Blast.log("SPEED: what a measurement of", machine, "told its caller failed; it goes on -",
                            failed);
                    }
                }
            }
        };
    }

    /**
     * @return how a run stands that Hohenheim failed to follow: never started, it is outcome unknown; started, it is
     *         let go, and the settle step judges it by its machine once the lease is given back
     */
    private static @NonNull SpeedOutcome afterFailure(int runId, @NonNull String token, @NonNull List<Object> ids) {
        try {
            Row row = own(runId, token).noCache().only(SpeedRunModel.MACHINE, SpeedRunModel.RESULT_PATH).first();
            if (row == null) {
                return notMine(runId);
            }
            if (row.get(SpeedRunModel.RESULT_PATH) == null) {
                return end(runId, token, ids, SpeedOutcome.OUTCOME_UNKNOWN, OwnReason.HOHENHEIM_ERROR.key(), null);
            }
            return SpeedOutcome.RUNNING;
        } catch (RuntimeException failed) {
            Blast.log("SPEED: run", runId, "is left to the next settle -", failed.getMessage());
            return SpeedOutcome.RUNNING;
        }
    }

    /** Launches the run's program, while the run is still this follower's, and follows it to its end. */
    private static @NonNull SpeedOutcome follow(int runId, @NonNull List<Object> ids,
                                                SpeedProgram.@NonNull Installed installed,
                                                @NonNull Followed followed, boolean disk,
                                                @NonNull Listener listener) throws IOException {
        String resultFile = Objects.requireNonNull(followed.resultFile);
        if (!followed.mine()) {
            return notMine(runId);
        }
        RunningProcess process = installed.shell().startFollowed(installed.command(resultFile, disk), BACKSTOP,
            STOP_GRACE);
        if (process == null) {
            return end(runId, followed.token, ids, SpeedOutcome.NOT_STARTED, null,
                refusalOf("speed_refused_start", Map.of()));
        }
        Lines lines = new Lines(process);
        try {
            return following(runId, ids, installed, followed, listener, process, lines);
        } catch (IOException | RuntimeException | Error failed) {
            // Whatever went wrong here, its program is let go the proper way, never left with a full, unread pipe.
            letGo(process, lines);
            throw failed;
        }
    }

    private static @NonNull SpeedOutcome following(int runId, @NonNull List<Object> ids,
                                                   SpeedProgram.@NonNull Installed installed,
                                                   @NonNull Followed followed, @NonNull Listener listener,
                                                   @NonNull RunningProcess process, @NonNull Lines lines)
            throws IOException {
        String resultFile = Objects.requireNonNull(followed.resultFile);
        listener.onStop(() -> stop(followed.machine));
        boolean ready = ServerZenitRuntime.isReady();
        Progress progress = new Progress();
        Map<String, Object> finished = null;
        Instant written = Instant.EPOCH;
        Now.Deadline ceiling = Now.deadline(CEILING);
        Now.Deadline grace = null;
        boolean ownCeiling = false;
        boolean ended = false;
        boolean busy = false;
        boolean progressFailed = false;
        try {
            while (grace == null || !grace.passed()) {
                if (followed.lost) {
                    // Someone else may own it now: nothing here signals, reads or writes it any more.
                    letGo(process, lines);
                    return notMine(runId);
                }
                if (ready && !followed.restart && !ServerZenitRuntime.isReady()) {
                    followed.restart = true;
                    followed.stopAsked = true;
                }
                String line = lines.next(TURN);
                if (line == null && lines.ended()) {
                    ended = true;
                    break;
                }
                if (line != null) {
                    Long pid = SpeedProgram.pidOf(line);
                    if (!followed.started && SpeedProgram.BUSY.equals(line.trim())) {
                        busy = true;
                    } else if (pid != null) {
                        followed.started = true;
                        if (own(runId, followed.token).assign(SpeedRunModel.PID, pid).updateAll() == 0) {
                            letGo(process, lines);
                            return notMine(runId);
                        }
                    } else if (parse(line) instanceof Map<?, ?> said) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> event = (Map<String, Object>) said;
                        boolean familyEnded = progress.hear(event, listener);
                        if (JsonProgress.Event.FINISHED.key().equals(event.get("event"))) {
                            finished = event;
                        }
                        Instant now = Now.instant();
                        if (familyEnded || Duration.between(written, now).compareTo(PROGRESS_EVERY) >= 0) {
                            written = now;
                            try {
                                if (!writeProgress(runId, followed.token, ids, progress)) {
                                    letGo(process, lines);
                                    return notMine(runId);
                                }
                            } catch (RuntimeException failed) {
                                // A progress the row misses is no reason to stop reading the program.
                                if (!progressFailed) {
                                    progressFailed = true;
                                    Blast.log("SPEED: the progress of a measurement of", followed.machine,
                                        "was not written; following goes on -", failed.getMessage());
                                }
                            }
                        }
                    }
                }
                if (followed.started && followed.stopAsked) {
                    followed.signalSoon();
                }
                if (ceiling.passed() && grace == null) {
                    ownCeiling = true;
                    followed.stopAsked = true;
                    followed.signalSoon();
                    grace = Now.deadline(STOP_GRACE);
                }
                if (followed.signalled() && grace == null) {
                    grace = Now.deadline(STOP_GRACE);
                }
            }
        } catch (IOException lost) {
            Blast.log("SPEED: the lines of a measurement of", followed.machine, "were lost -", lost.getMessage());
        }
        if (!followed.mine()) {
            // Lost meanwhile: whoever judges it now reads what the program left; nothing here writes or removes.
            letGo(process, lines);
            return notMine(runId);
        }
        if (!followed.started) {
            process.close();
            return busy ? end(runId, followed.token, ids, SpeedOutcome.SKIPPED, Skip.ALREADY_MEASURING.key(), null)
                : end(runId, followed.token, ids, SpeedOutcome.NOT_STARTED, null,
                    refusalOf("speed_refused_start", Map.of()));
        }
        if (!ended || finished == null) {
            // Its end was not seen: the follower closes its local process (a local program outlived its own stop's
            // grace), and its machine says whether the program is gone; gone, the result it may have written is its
            // outcome; alive or silent, the run is let go to the settle step.
            process.close();
            return switch (SpeedProgram.ask(installed.shell(), resultFile, false, false)) {
                case GONE -> pickUp(runId, followed.token, ids, installed.shell(), resultFile, null,
                    OwnReason.NO_END_SEEN, followed.restart && followed.signalled());
                case ALIVE, STOPPED, NOT_ANSWERED -> SpeedOutcome.RUNNING;
            };
        }
        process.close();
        Outcome outcome = BenchWords.member(Outcome.class, String.valueOf(finished.get("outcome")), null);
        String failure = finished.get("failure") instanceof String said ? said : null;
        boolean resultWritten = Boolean.TRUE.equals(finished.get("resultWritten"));
        SpeedOutcome said = outcome == null ? SpeedOutcome.OUTCOME_UNKNOWN : SpeedOutcome.of(outcome);
        String result = null;
        RunSummary summary = null;
        if (said.measuredSomething() && resultWritten) {
            result = SpeedProgram.fetch(installed.shell(), resultFile);
            summary = result == null ? null : summaryOf(runId, followed.machine, result);
        }
        if (said.measuredSomething() && summary == null) {
            // The program measured, and its numbers did not reach Hohenheim: Hohenheim's failure, not the program's.
            said = SpeedOutcome.OUTCOME_UNKNOWN;
            failure = OwnReason.RESULT_NOT_READ.key();
            result = null;
        } else if (said == SpeedOutcome.STOPPED && ownCeiling) {
            failure = OwnReason.CEILING.key();
        } else if (said == SpeedOutcome.STOPPED && followed.restart && followed.signalled.get()) {
            // This Hohenheim's own stop, asked because it stops, reached the program: Hohenheim was restarted.
            failure = OwnReason.RESTARTED.key();
        } else if (said == SpeedOutcome.STOPPED && (followed.restart
                || !followed.stopAsked && !ServerZenitRuntime.isReady())) {
            // Seen ending "stopped" while this Hohenheim stops, no stop of its own known to have reached it: on its
            // own machine systemd's SIGTERM reaches the program with Hohenheim's, often before the shutdown step.
            failure = OwnReason.STOPPING.key();
        }
        if (!write(runId, followed.token, ids, said, failure, null, result, summary)) {
            return notMine(runId);
        }
        // The end is this follower's: its result file goes, by its path.
        installed.shell().run("rm -f -- " + HostShell.quote(resultFile));
        return said;
    }

    /** Lets go of a program: its lines are drained until it ends, and nothing signals it. */
    private static void letGo(@NonNull RunningProcess process, @NonNull Lines lines) {
        try {
            LET_GO.startBlockingThread(() -> {
                try {
                    while (!lines.ended()) {
                        lines.next(TURN);
                    }
                } catch (IOException gone) {
                    // Its output closed with it.
                }
                process.await();
                process.close();
            });
        } catch (RuntimeException refused) {
            Blast.log("SPEED: a measurement let go is not drained -", refused.getMessage());
        }
    }

    /**
     * Takes in a run whose program is gone: the result file it wrote, read and parsed, is its outcome whatever it is
     * (also stopped or could not run, which keep nothing); without one, a run Hohenheim's own stop reached as it
     * restarted ended "stopped", Hohenheim restarted (a stopped run writes no result), and any other ends outcome
     * unknown, as does one whose result does not read. Only when that end was written is the run's result file
     * removed by its path.
     *
     * @param found   why, when a result was read; null for the program's own word alone
     * @param none    why, when none was
     * @param ourStop whether Hohenheim's own stop was delivered to it because Hohenheim restarted
     */
    private static @NonNull SpeedOutcome pickUp(int runId, @Nullable String token, @NonNull List<Object> ids,
                                                @NonNull HostShell shell, @NonNull String resultFile,
                                                @Nullable OwnReason found, @NonNull OwnReason none, boolean ourStop) {
        String result = SpeedProgram.fetch(shell, resultFile);
        SpeedOutcome outcome = result == null && ourStop ? SpeedOutcome.STOPPED : SpeedOutcome.OUTCOME_UNKNOWN;
        String reason = result == null && ourStop ? OwnReason.RESTARTED.key() : none.key();
        String kept = null;
        RunSummary summary = null;
        if (result != null) {
            outcome = SpeedOutcome.of(ResultFile.fromJson(result).outcome());
            reason = found == null ? null : found.key();
            if (outcome.measuredSomething()) {
                Row row = Models.get(SpeedRunModel.class).find().noCache().where(SpeedRunModel.ID.eq(runId))
                    .only(SpeedRunModel.MACHINE).first();
                String machine = row == null ? null : row.get(SpeedRunModel.MACHINE);
                summary = machine == null ? null : summaryOf(runId, machine, result);
                if (summary == null) {
                    outcome = SpeedOutcome.OUTCOME_UNKNOWN;
                    reason = OwnReason.RESULT_NOT_READ.key();
                } else {
                    kept = result;
                }
            }
        }
        if (!write(runId, token, ids, outcome, reason, null, kept, summary)) {
            return notMine(runId);
        }
        shell.run("rm -f -- " + HostShell.quote(resultFile));
        return outcome;
    }

    /** @return the result's summary, compared with the machine's newest earlier result; null when it does not read */
    private static @Nullable RunSummary summaryOf(int runId, @NonNull String machine, @NonNull String result) {
        RunResult now;
        try {
            now = ResultFile.fromJson(result);
        } catch (RuntimeException unreadable) {
            return null;
        }
        Row before = Models.get(SpeedRunModel.class).find().noCache().where(SpeedRunModel.MACHINE.eq(machine))
            .and(SpeedRunModel.ID.ne(runId)).and(SpeedRunModel.RESULT.isNotNull())
            .orderBy(SpeedRunModel.STARTED_AT, SortOrder.DESC).orderBy(SpeedRunModel.ID, SortOrder.DESC)
            .only(SpeedRunModel.RESULT).first();
        RunResult earlier = null;
        if (before != null) {
            try {
                earlier = ResultFile.fromJson(Objects.requireNonNull(before.get(SpeedRunModel.RESULT)));
            } catch (RuntimeException unreadable) {
                Blast.log("SPEED: the result of run", idOf(before), "does not read; nothing is compared -",
                    unreadable.getMessage());
            }
        }
        return RunSummary.of(now, earlier == null ? null : Long.valueOf(idOf(Objects.requireNonNull(before))),
            earlier);
    }

    /**
     * Asks the machine's running measurement to stop, when this process follows it: the program gets SIGTERM only
     * once its process is proven this run's, ends between two steps and removes its scratch file. A stopped run keeps
     * nothing. A run another process follows is that process's to stop.
     */
    public static @NonNull Stopped stop(@NonNull String machine) {
        for (Followed followed : FOLLOWING.values()) {
            if (followed.machine.equals(machine)) {
                followed.stopAsked = true;
                if (!followed.started) {
                    return Stopped.PENDING;
                }
                return followed.signal() ? Stopped.ASKED : Stopped.NOT_DELIVERED;
            }
        }
        return running(machine) == null ? Stopped.NOTHING : Stopped.NOT_DELIVERED;
    }

    /**
     * The shutdown step: asks every run this process follows to stop because Hohenheim stops, and waits at most
     * {@link #STOP_GRACE} (the program's own bound and a margin) until each follower recorded its end ("stopped",
     * Hohenheim restarted).
     *
     * @return how many runs it asked
     */
    public static int stopFollowed() {
        List<Followed> followed = List.copyOf(FOLLOWING.values());
        List<CompletableFuture<Void>> ends = new ArrayList<>();
        for (Followed each : followed) {
            each.restart = true;
            each.stopAsked = true;
            ends.add(each.ended);
        }
        if (ends.isEmpty()) {
            return 0;
        }
        try {
            CompletableFuture.allOf(ends.toArray(CompletableFuture[]::new))
                .get(STOP_GRACE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException unended) {
            Blast.log("SPEED: a measurement was still followed", STOP_GRACE, "into the stop; the next start settles it");
        }
        return followed.size();
    }

    /**
     * Marks every run this process follows as seen while Hohenheim stops, its own stop not asked: the moment systemd's
     * SIGTERM reaches a program on Hohenheim's own machine before the shutdown step's does.
     *
     * AIDEV-NOTE: a seam for SpeedJourneyTest, which cannot stop its own JVM; in production the follower reaches this
     * state itself when the runtime stops being ready while it reads, and its own stop then finds the program gone.
     *
     * @return how many runs it marked
     */
    static int seenStopping() {
        List<Followed> followed = List.copyOf(FOLLOWING.values());
        for (Followed each : followed) {
            each.restart = true;
        }
        return followed.size();
    }

    /**
     * The settle step, with this process's leases: every run left "running" whose follower is gone is judged by its
     * machine, never signalled. Runs at start and every minute (MeasureServersWeekly); asks the machines, so off the
     * boot thread.
     *
     * @return how many runs it found whose follower is gone
     */
    public static int settle() {
        return settle(leases());
    }

    /**
     * The settle step as seen by a lease coordinator: this process's, or another's.
     *
     * @return how many runs it found whose follower is gone
     */
    static int settle(@NonNull Leases leases) {
        List<Row> rows = Models.get(SpeedRunModel.class).find().noCache()
            .where(SpeedRunModel.OUTCOME.eq(SpeedOutcome.RUNNING.key()))
            .only(SpeedRunModel.MACHINE, SpeedRunModel.FOLDER, SpeedRunModel.RESULT_PATH, SpeedRunModel.ARCHIVE,
                SpeedRunModel.FOLLOWER, SpeedRunModel.STARTED_AT).all();
        if (rows.isEmpty()) {
            return 0;
        }
        Map<String, Instant> started = new LinkedHashMap<>();
        for (Row row : rows) {
            started.put(keyOf(row), row.get(SpeedRunModel.STARTED_AT));
        }
        Set<String> gone = claims(leases).abandoned(started);
        Set<String> cleared = new HashSet<>();
        int judged = 0;
        for (Row row : rows) {
            if (!gone.contains(keyOf(row))) {
                continue;
            }
            judged++;
            try {
                judge(row, leases, cleared);
            } catch (RuntimeException failed) {
                Blast.log("SPEED: a running measurement could not be judged -", failed.getMessage());
            }
        }
        return judged;
    }

    /**
     * Judges one running run: a living follower's is left alone; one whose follower is gone is taken (its lease, so no
     * second judge acts beside this one), read again, and judged by its machine, never signalled.
     *
     * @param cleared the machines whose leftovers this settle already had the program sweep
     */
    private static @NonNull Judged judge(@NonNull Row found, @NonNull Leases leases, @NonNull Set<String> cleared) {
        Lease taken = claims(leases).take(keyOf(found), found.get(SpeedRunModel.STARTED_AT));
        if (taken == null) {
            return Judged.FOLLOWED;
        }
        try {
            int runId = idOf(found);
            String token = found.get(SpeedRunModel.FOLLOWER);
            // Read again under the lease: what was read before it may have ended or moved on since.
            Row row = own(runId, token).noCache().only(SpeedRunModel.MACHINE, SpeedRunModel.FOLDER,
                SpeedRunModel.RESULT_PATH, SpeedRunModel.ARCHIVE, SpeedRunModel.REASON).first();
            if (row == null) {
                return Judged.ENDED;
            }
            String machine = row.get(SpeedRunModel.MACHINE);
            String resultPath = row.get(SpeedRunModel.RESULT_PATH);
            List<Object> ids = machine == null ? List.of() : idsOf(machine);
            if (resultPath == null) {
                // Its program starts only after its path is stored: nothing of it ever ran, and nothing was asked.
                end(runId, token, ids, SpeedOutcome.OUTCOME_UNKNOWN, OwnReason.NEVER_STARTED.key(), null);
                return Judged.ENDED;
            }
            List<Row> records = machine == null ? List.of() : ServerMachines.recordsOfMachine(machine);
            if (records.isEmpty()) {
                // No record of its machine is left, so nothing can ever be asked how it ended.
                end(runId, token, ids, SpeedOutcome.OUTCOME_UNKNOWN, OwnReason.SERVER_REMOVED.key(), null);
                return Judged.ENDED;
            }
            Row shellRecord = ServerMachines.shellRecord(records);
            if (shellRecord == null) {
                return Judged.NOT_ANSWERED;
            }
            HostShell shell = HostShell.forHost(shellRecord);
            return switch (SpeedProgram.ask(shell, resultPath, false, false)) {
                case ALIVE, STOPPED -> Judged.ALIVE;
                case NOT_ANSWERED -> Judged.NOT_ANSWERED;
                case GONE -> {
                    pickUp(runId, token, ids, shell, resultPath, OwnReason.PICKED_UP, OwnReason.NOT_FOLLOWED,
                        OwnReason.RESTARTED.key().equals(row.get(SpeedRunModel.REASON)));
                    String folder = row.get(SpeedRunModel.FOLDER);
                    String archive = row.get(SpeedRunModel.ARCHIVE);
                    if (folder != null && archive != null && cleared.add(machine)) {
                        Blast.log("SPEED: the leftovers of a lost measurement on", machine, "-",
                            SpeedProgram.clearLeftovers(shell, folder, archive, resultPath));
                    }
                    yield Judged.ENDED;
                }
            };
        } finally {
            release(taken);
        }
    }

    private static void release(@NonNull Lease lease) {
        try {
            lease.release();
        } catch (RuntimeException failed) {
            Blast.log("SPEED: a measurement's lease could not be given back; its TTL frees it -", failed.getMessage());
        }
    }

    /** Records a weekly run that did not start, with why: skipping is an action, never silent. */
    public static void skipped(@NonNull Row server, @NonNull Skip why) {
        SpeedRunModel model = Models.get(SpeedRunModel.class);
        Row row = model.createEmptyRow();
        Instant now = Now.instant();
        Object hostId = server.get(HostModel.ID);
        row.set(SpeedRunModel.MACHINE, machineOf(server));
        row.set(SpeedRunModel.TRIGGER, Trigger.WEEKLY.key());
        row.set(SpeedRunModel.HOST_ID, hostId instanceof Number number ? number.intValue() : null);
        row.set(SpeedRunModel.STARTED_AT, now);
        row.set(SpeedRunModel.ENDED_AT, now);
        row.set(SpeedRunModel.OUTCOME, SpeedOutcome.SKIPPED.key());
        row.set(SpeedRunModel.REASON, why.key());
        model.save(row);
        announce(idsOf(machineOf(server)));
    }

    /** @return the skip a refusal of {@link #open} names, or null for another refusal */
    public static @Nullable Skip skipOf(SpeedProgram.@NonNull Refused refused) {
        for (Skip skip : Skip.values()) {
            if (refused.key().equals("speed_skip_" + BenchWords.token(skip.key()))) {
                return skip;
            }
        }
        return null;
    }

    /** @return the runs of a machine, newest first, at most {@code limit}, whole: for tests and one run's detail */
    public static @NonNull List<Row> runsOf(@NonNull String machine, int limit) {
        return Models.get(SpeedRunModel.class).find().noCache().where(SpeedRunModel.MACHINE.eq(machine))
            .orderBy(SpeedRunModel.STARTED_AT, SortOrder.DESC).orderBy(SpeedRunModel.ID, SortOrder.DESC).limit(limit)
            .all();
    }

    /**
     * Ends a run that holds no result, only while it is still running under its follower's token: a later word never
     * overwrites an end.
     *
     * @return the outcome written, or how the run stands when it was not this writer's any more
     */
    private static @NonNull SpeedOutcome end(int runId, @Nullable String token, @NonNull List<Object> ids,
                                             @NonNull SpeedOutcome outcome, @Nullable String reason,
                                             @Nullable String refusal) {
        return write(runId, token, ids, outcome, reason, refusal, null, null) ? outcome : notMine(runId);
    }

    /**
     * Writes a run's end, with its result and summary when it holds one, only while it is still running under its
     * follower's token.
     *
     * @return whether it was written: false means the run is not this writer's any more
     */
    private static boolean write(int runId, @Nullable String token, @NonNull List<Object> ids,
                                 @NonNull SpeedOutcome outcome, @Nullable String reason, @Nullable String refusal,
                                 @Nullable String result, @Nullable RunSummary summary) {
        int written = own(runId, token)
            .assign(SpeedRunModel.OUTCOME, outcome.key())
            .assign(SpeedRunModel.REASON, reason)
            .assign(SpeedRunModel.REFUSAL, refusal)
            .assign(SpeedRunModel.RESULT, result)
            .assign(SpeedRunModel.SUMMARY, summary == null ? null : summary.json())
            .assign(SpeedRunModel.ENDED_AT, Now.instant())
            .updateAll();
        if (written > 0) {
            announce(ids);
        }
        return written > 0;
    }

    /** @return a refusal as a run keeps it: its key and its text arguments (SpeedProgram.wordsOf says it) */
    private static @NonNull String refusalOf(@NonNull String key, @NonNull Map<String, String> args) {
        Map<String, Object> kept = new LinkedHashMap<>();
        kept.put("words", key);
        kept.put("args", new LinkedHashMap<>(args));
        return Json.line(kept);
    }

    /** @return whether it was written: false means the run is not this follower's any more */
    private static boolean writeProgress(int runId, @NonNull String token, @NonNull List<Object> ids,
                                         @NonNull Progress progress) {
        if (own(runId, token).assign(SpeedRunModel.PROGRESS, progress.json()).updateAll() == 0) {
            return false;
        }
        redraw(ids);
        return true;
    }

    /** Tells every open Speed tab of the server's machine that its runs or its weekly time changed. */
    public static void changed(@NonNull Row server) {
        List<Object> ids = new ArrayList<>();
        for (Row record : ServerMachines.recordsOf(server)) {
            ids.add(record.get(HostModel.ID));
        }
        announce(ids);
    }

    /** @return the ids of the server records on a machine, read once per run so its lines announce without a query */
    static @NonNull List<Object> idsOf(@NonNull String machine) {
        List<Object> ids = new ArrayList<>();
        for (Row record : ServerMachines.recordsOfMachine(machine)) {
            ids.add(record.get(HostModel.ID));
        }
        return ids;
    }

    /** @return how many times runs or weekly times changed in this process, so a reader knows when to read again */
    static long changes() {
        return CHANGES.get();
    }

    /**
     * Tells the open Speed tabs, and this server's master that its speed state and what its servers offer may have
     * moved (a measurement running is why Measure now is not offered); a failure here never fails the write it
     * follows. A progress line only redraws ({@link #redraw}): the master hears a run open and end.
     */
    private static void announce(@NonNull List<Object> ids) {
        CHANGES.incrementAndGet();
        redraw(ids);
        try {
            Datasource datasource = Models.get(SpeedRunModel.class).getResolvedDatasource();
            SharedStates.changed(SpeedStates.KIND, datasource);
            SharedStates.changed(CarriedOperations.OFFERS, datasource);
        } catch (RuntimeException failed) {
            Blast.log("SPEED: the master was not told of a change -", failed.getMessage());
        }
    }

    /** Tells the open Speed tabs; a failure here is logged and never fails the write it follows. */
    private static void redraw(@NonNull List<Object> ids) {
        if (ids.isEmpty()) {
            return;
        }
        try {
            LiveServer.INVALIDATIONS.changed(CHANGED, ModelChanges.Keys.of(ids.toArray()));
        } catch (RuntimeException failed) {
            Blast.log("SPEED: open Speed tabs were not told of a change -", failed.getMessage());
        }
    }

    static int idOf(@NonNull Row row) {
        return ((Number) Objects.requireNonNull(row.get(SpeedRunModel.ID))).intValue();
    }

    private static @Nullable Object parse(@NonNull String line) {
        try {
            return Json.parse(line);
        } catch (RuntimeException notJson) {
            return null;
        }
    }

    /** The program's standard output split into lines, each wait for it bounded. */
    private static final class Lines {

        private final RunningProcess process;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private final byte[] buffer = new byte[8192];
        private boolean closed;

        Lines(@NonNull RunningProcess process) {
            this.process = process;
        }

        /** @return whether standard output ended and every line was taken */
        boolean ended() {
            return this.closed && this.pending.size() == 0;
        }

        /** @return the next whole line, or null when none came within {@code wait} or the output ended */
        @Nullable String next(@NonNull Duration wait) throws IOException {
            String line = this.take();
            if (line != null) {
                return line;
            }
            if (this.closed) {
                return this.pending.size() > 0 ? this.rest() : null;
            }
            int read = this.process.readStdout(this.buffer, 0, this.buffer.length, Now.deadline(wait));
            if (read < 0) {
                this.closed = true;
                return this.pending.size() > 0 ? this.rest() : null;
            }
            this.pending.write(this.buffer, 0, read);
            return this.take();
        }

        private @Nullable String take() {
            byte[] bytes = this.pending.toByteArray();
            for (int at = 0; at < bytes.length; at++) {
                if (bytes[at] == '\n') {
                    String line = new String(bytes, 0, at, StandardCharsets.UTF_8);
                    this.pending.reset();
                    this.pending.write(bytes, at + 1, bytes.length - at - 1);
                    return line;
                }
            }
            return null;
        }

        private @NonNull String rest() {
            String line = this.pending.toString(StandardCharsets.UTF_8);
            this.pending.reset();
            return line;
        }
    }

    /** Where one family of a running measurement stands, as kept in the run's progress. */
    public enum FamilyState {
        WAITING("waiting"),
        RUNNING("running"),
        MEASURED("measured"),
        LEFT_OUT("left-out");

        private final String key;

        FamilyState(@NonNull String key) {
            this.key = key;
        }

        public @NonNull String key() {
            return this.key;
        }

        /** @return the state a kept key names; one this build does not know reads as waiting, logged once */
        public static @NonNull FamilyState ofKey(@Nullable Object key) {
            for (FamilyState state : values()) {
                if (state.key.equals(key)) {
                    return state;
                }
            }
            BenchWords.unknownMember(FamilyState.class, String.valueOf(key));
            return WAITING;
        }
    }

    /**
     * A running measurement as its lines said it: per family waiting, running (its pass), measured (its score) or
     * left out (why), and how long it said it still takes.
     */
    static final class Progress {

        @Nullable Double secondsLeft;
        @Nullable Double estimatedSeconds;
        final Map<String, Map<String, Object>> families = new LinkedHashMap<>();
        private int told;

        Progress() {
            for (Family family : Family.values()) {
                Map<String, Object> state = new LinkedHashMap<>();
                state.put("state", FamilyState.WAITING.key());
                this.families.put(family.key(), state);
            }
        }

        /**
         * Takes one line in and tells the listener what ended, in the program's family order.
         *
         * @return whether a family ended with this line
         */
        boolean hear(@NonNull Map<String, Object> event, @NonNull Listener listener) {
            Family family = event.get("family") instanceof String key ? BenchWords.member(Family.class, key, null)
                : null;
            JsonProgress.Event said = BenchWords.member(JsonProgress.Event.class, String.valueOf(event.get("event")),
                null);
            if (said == null) {
                return false;
            }
            boolean ended = switch (said) {
                case LEFT_OUT -> {
                    if (family != null) {
                        Map<String, Object> state = this.families.get(family.key());
                        state.put("state", FamilyState.LEFT_OUT.key());
                        state.put("reason", event.get("reason"));
                    }
                    yield family != null;
                }
                case STAGE -> {
                    if (family != null) {
                        Map<String, Object> state = this.families.get(family.key());
                        state.put("state", FamilyState.RUNNING.key());
                        state.put("stage", event.get("stage"));
                        state.put("step", event.get("step"));
                        state.put("steps", event.get("steps"));
                        if (event.get("step") instanceof Number step && event.get("steps") instanceof Number steps) {
                            listener.passing(family, step.intValue(), steps.intValue());
                        }
                    }
                    if (event.get("secondsLeft") instanceof Number left) {
                        this.secondsLeft = left.doubleValue();
                    }
                    yield false;
                }
                case MEASURED -> {
                    if (family != null) {
                        Map<String, Object> state = this.families.get(family.key());
                        state.put("state", FamilyState.MEASURED.key());
                        state.put("score", event.get("score"));
                    }
                    yield family != null;
                }
                case STARTED -> {
                    if (event.get("estimatedSeconds") instanceof Number estimated) {
                        this.secondsLeft = estimated.doubleValue();
                        this.estimatedSeconds = estimated.doubleValue();
                    }
                    yield false;
                }
                case FINISHED, CLEARED -> false;
            };
            if (ended) {
                this.tell(listener);
            }
            return ended;
        }

        /** Tells the listener every family that ended, in order, up to the first that has not. */
        private void tell(@NonNull Listener listener) {
            List<Family> order = List.of(Family.values());
            while (this.told < order.size()) {
                Family next = order.get(this.told);
                Map<String, Object> state = this.families.get(next.key());
                boolean told = switch (FamilyState.ofKey(state.get("state"))) {
                    case MEASURED -> {
                        listener.familyEnded(next, state.get("score") instanceof Number score ? score.doubleValue()
                            : null, null);
                        yield true;
                    }
                    case LEFT_OUT -> {
                        listener.familyEnded(next, null, BenchWords.member(LeftOutReason.class,
                            String.valueOf(state.get("reason")), null));
                        yield true;
                    }
                    case WAITING, RUNNING -> false;
                };
                if (!told) {
                    return;
                }
                this.told++;
            }
        }

        @NonNull String json() {
            Map<String, Object> kept = new LinkedHashMap<>();
            kept.put("secondsLeft", this.secondsLeft);
            kept.put("estimatedSeconds", this.estimatedSeconds);
            kept.put("families", this.families);
            return Json.line(kept);
        }

        /** @return a stored progress's families' states and seconds left, or null for none */
        static @Nullable Map<?, ?> read(@Nullable String stored) {
            return stored != null && parse(stored) instanceof Map<?, ?> kept ? kept : null;
        }
    }
}
