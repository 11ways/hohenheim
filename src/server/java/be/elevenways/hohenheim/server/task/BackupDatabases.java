package be.elevenways.hohenheim.server.task;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Scheduled task that dumps each persistent managed database through {@link DatabaseBackups}, which prunes old dumps
 * per the retention setting. Temporary (tmpfs) databases and those somebody stopped are skipped. What fails for a
 * reason that can pass is tried once more after the others, once its engine serves again. Runs daily.
 */
public class BackupDatabases extends ScheduledTask {

    /** How long one pass waits, for all its databases together, until the engines of those it owes a try serve. */
    private static final Duration SECOND_TRY_WAIT = Duration.ofMinutes(2);

    /** How often a pass that waits looks whether one of them serves. */
    private static final Duration LOOK_EVERY = Duration.ofSeconds(1);

    /** The task's id, by which its schedules and runs are stored. */
    public static final Identifier ID = HohenheimIds.id("backup_databases");

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    /**
     * When the first nightly backup after a database was made is due: the earliest fire after it of the task's stored
     * schedules (what the operator set), else of its declared ones; the schedules are read once, here.
     *
     * AIDEV-NOTE: a database younger than this asks nothing of anyone, so "never backed up" waits for it (S2.9); a
     * schedule that never fires again is no reason for silence, so it answers the moment the database was made, and a
     * database that says nothing of when it was made is due at once.
     *
     * @return the due instant by when a database was made
     */
    public static @NonNull Function<@Nullable Instant, Instant> firstDue() {
        Function<Instant, @Nullable Instant> next = nextRuns();
        return made -> {
            if (made == null) {
                return Instant.EPOCH;
            }
            Instant due = next.apply(made);
            return due == null ? made : due;
        };
    }

    /**
     * The nightly backup's next run after an instant ({@link TaskDue#nextRuns}); a server without the databases
     * role declares no schedule of it.
     *
     * @return per instant, the first run after it; null when none is known to come
     */
    public static @NonNull Function<Instant, @Nullable Instant> nextRuns() {
        return TaskDue.nextRuns(new BackupDatabases());
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull BackupDatabases newTask() {
        return new BackupDatabases();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.fallback("0 3 * * *")),
            HohenheimRoles.Role.DATABASES);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    /**
     * One run's honest tally.
     *
     * @param backedUp    how many databases were dumped, at the first try or the second
     * @param failures    every database that was not, with how its last try ended
     * @param secondTries every database that was only at the second try, with why its first failed
     */
    public record Outcome(int backedUp, @NonNull List<String> failures, @NonNull List<Microcopy> secondTries) {
        /** Keep each diagnostic in history, including when a different database was backed up. */
        public void reportTo(@NonNull TaskContext ctx) {
            for (Microcopy made : secondTries) {
                ctx.report(made);
            }
            for (String failure : failures) {
                ctx.report(failure);
            }
            if (!failures.isEmpty()) {
                ctx.reportBatch(backedUp, failures.size(), HohenheimMicrocopy.HOHENHEIM.of("backup_batch")
                    .withArg("done", backedUp).withArg("failed", failures.size())
                    .withArg("reasons", Microcopy.list(failures.stream().map(Microcopy::literal).toList())));
            }
        }
    }

    @Override
    public void executor(TaskContext ctx) {
        if (ctx.stopAtCheckpoint()) return;
        backupAll(new DatabaseService(), ctx).reportTo(ctx);
    }

    /** Dump every text-dumpable managed database that is meant to run, then prune old dumps. */
    public static Outcome backupAll(DatabaseService databaseService) {
        return backupAll(databaseService, null);
    }

    /** {@link #backupAll(DatabaseService)} of a run, which ends at its next step, or its wait, when asked to stop. */
    public static Outcome backupAll(DatabaseService databaseService, @Nullable TaskContext ctx) {
        return backupAll(databaseService, ctx, name -> true);
    }

    /** {@link #backupAll(DatabaseService, TaskContext)} of the databases whose name is wanted alone. */
    public static Outcome backupAll(DatabaseService databaseService, @Nullable TaskContext ctx,
                                    @NonNull Predicate<String> wanted) {
        int backedUp = 0;
        List<String> failures = new ArrayList<>();
        SecondTries owed = new SecondTries(databaseService, ctx);
        for (DatabaseService.Summary db : databaseService.summaries()) {
            if (stopped(ctx)) break;
            if (!wanted.test(db.name())) {
                continue;
            }
            if (db.ephemeral()) {
                // tmpfs databases are declared throwaway: dumping them wastes
                // space and a dump failure would fire a false BACKUP_FAILED alert.
                continue;
            }
            if (!db.running() && !db.meantToRun()) {
                // Somebody stopped it, or it was never started: nobody expects a dump of it.
                continue;
            }
            DatabaseBackups.Missed missed = db.running() ? attempt(databaseService, db.name())
                : db.containerState() == ContainerState.UNREACHABLE ? DatabaseBackups.unreachable(db.name())
                : DatabaseBackups.notRunning(db.name());
            if (missed == null) {
                backedUp++;
            } else if (missed.again()) {
                owed.add(missed);
            } else {
                failures.add(missed.told());
            }
        }
        List<Microcopy> secondTries = new ArrayList<>();
        for (DatabaseBackups.Missed first = owed.next(); first != null; first = owed.next()) {
            DatabaseBackups.Missed second = attempt(databaseService, first.name());
            if (second == null) {
                backedUp++;
                secondTries.add(HohenheimMicrocopy.HOHENHEIM.of("backup_second_try").withArg("name", first.name())
                    .withArg("reason", first.reason()));
            } else {
                failures.add(second.told());
            }
        }
        // Their engines did not serve again in time, or the run was stopped: their first try is how it ended.
        for (DatabaseBackups.Missed left : owed.left()) {
            failures.add(left.told());
        }
        Blast.log("TASK: BackupDatabases backed up", backedUp, "databases,", secondTries.size(), "at the second try,",
            failures.size(), "failed");
        return new Outcome(backedUp, failures, secondTries);
    }

    /** The one caller that QUEUEs behind a running dump or restore (DatabaseContentLock): it runs unattended. */
    private static DatabaseBackups.@Nullable Missed attempt(@NonNull DatabaseService service, @NonNull String name) {
        return DatabaseBackups.attempt(service, name, InstanceOperationLock.Contention.QUEUE);
    }

    private static boolean stopped(@Nullable TaskContext ctx) {
        return ctx != null && ctx.stopAtCheckpoint();
    }

    /**
     * The databases a pass owes a second try, handed out one by one as their engines serve.
     *
     * AIDEV-NOTE: found on Robbedoes 2026-12-24: the kernel killed a shared MongoDB server during the dump of its
     * first database, the next two were tried within 0.2 seconds of it, and the pass had ended when the server was
     * back 48 seconds later: three databases without a backup that night. The wait holds no lock, and the one that
     * failed last is tried first: a dump that took its server down may do so again, and the others then have theirs.
     */
    private static final class SecondTries {

        private final @NonNull DatabaseService service;
        private final @Nullable TaskContext ctx;
        private final List<DatabaseBackups.Missed> owed = new ArrayList<>();

        /** What is left of {@link #SECOND_TRY_WAIT}; a dump's own time is not taken from it. */
        private long waitNanos = Now.budgetNanos(SECOND_TRY_WAIT);

        SecondTries(@NonNull DatabaseService service, @Nullable TaskContext ctx) {
            this.service = service;
            this.ctx = ctx;
        }

        void add(DatabaseBackups.@NonNull Missed missed) {
            this.owed.add(missed);
        }

        /** @return those never handed out, in the pass's order */
        @NonNull List<DatabaseBackups.Missed> left() {
            return List.copyOf(this.owed);
        }

        /**
         * Waits for a database whose engine serves.
         *
         * @return it, owed no more; null when none is owed, none served in time or the run is to stop
         */
        DatabaseBackups.@Nullable Missed next() {
            while (!this.owed.isEmpty() && !stopped(this.ctx)) {
                Now.Stopwatch waited = Now.stopwatch();
                DatabaseBackups.Missed serving = this.serving();
                if (serving == null && !this.owed.isEmpty() && waited.elapsedNanos() < this.waitNanos) {
                    try {
                        Pace.sleep(Duration.ofNanos(Math.min(LOOK_EVERY.toNanos(),
                            this.waitNanos - waited.elapsedNanos())), () -> this.ctx != null && this.ctx.shouldStop());
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
                this.waitNanos -= waited.elapsedNanos();
                if (serving != null || this.waitNanos <= 0) {
                    return serving;
                }
            }
            return null;
        }

        /** One look at each, the last to fail first; one deleted meanwhile is owed nothing any more. */
        private DatabaseBackups.@Nullable Missed serving() {
            DatabaseService.LookRound round = new DatabaseService.LookRound();
            for (int at = this.owed.size() - 1; at >= 0; at--) {
                switch (this.service.look(this.owed.get(at).name(), round)) {
                    case SERVES -> {
                        return this.owed.remove(at);
                    }
                    case GONE -> Blast.log("BACKUP: database", this.owed.remove(at).name(),
                        "was deleted while its second try waited");
                    case DOWN -> { }
                }
            }
            return null;
        }
    }
}
