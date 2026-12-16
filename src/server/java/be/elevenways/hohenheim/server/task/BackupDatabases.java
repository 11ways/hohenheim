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
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import be.elevenways.zenit.common.task.orm.SystemTaskModel;
import be.elevenways.zenit.server.task.TaskSchedule;
import be.elevenways.zenit.server.task.schedule.CronExpression;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Scheduled task that dumps each running, persistent managed database through {@link DatabaseBackups}, which
 * prunes old dumps per the retention setting. Stopped and temporary (tmpfs) databases are skipped. Runs daily.
 */
public class BackupDatabases extends ScheduledTask {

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
     * The nightly backup's next run after an instant: the earliest fire after it of the task's stored schedules (what
     * the operator set), else of its declared ones, which a server without the databases role has none of; the
     * schedules are read once, here.
     *
     * @return per instant, the first run after it; null when none is known to come
     */
    public static @NonNull Function<Instant, @Nullable Instant> nextRuns() {
        List<Row> stored = Models.get(SystemTaskModel.MODEL_ID) == null ? List.of()
            : Models.get(SystemTaskModel.class).find().where(SystemTaskModel.TYPE.eq(ID.toString())).all();
        List<CronExpression> declared = new ArrayList<>();
        if (stored.isEmpty()) {
            for (ScheduleDeclaration schedule : new BackupDatabases().schedules()) {
                declared.add(CronExpression.parse(schedule.cron()));
            }
        }
        return after -> {
            Instant due = null;
            for (Row schedule : stored) {
                due = earlier(due, TaskSchedule.nextFireOf(schedule, after));
            }
            for (CronExpression cron : declared) {
                due = earlier(due, cron.nextFireAfter(after).orElse(null));
            }
            return due;
        };
    }

    private static @Nullable Instant earlier(@Nullable Instant a, @Nullable Instant b) {
        return a == null ? b : b == null || a.isBefore(b) ? a : b;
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

    /** One run's honest tally: what was dumped, and every database that was not, with why. */
    public record Outcome(int backedUp, @NonNull List<String> failures) {
        /** Keep each diagnostic in history, including when a different database was backed up. */
        public void reportTo(@NonNull TaskContext ctx) {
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

    /** Dump every running, text-dumpable managed database, then prune old dumps. */
    public static Outcome backupAll(DatabaseService databaseService) {
        return backupAll(databaseService, null);
    }

    private static Outcome backupAll(DatabaseService databaseService, @Nullable TaskContext ctx) {
        int backedUp = 0;
        List<String> failures = new ArrayList<>();
        for (DatabaseService.Summary db : databaseService.summaries()) {
            if (ctx != null && ctx.stopAtCheckpoint()) break;
            if (db.ephemeral()) {
                // tmpfs databases are declared throwaway: dumping them wastes
                // space and a dump failure would fire a false BACKUP_FAILED alert.
                continue;
            }
            if (db.containerState() == ContainerState.UNREACHABLE) {
                failures.add(DatabaseBackups.unreachable(db.name()));
                continue;
            }
            if (!db.running()) {
                continue;
            }
            // The one caller that QUEUEs behind a running dump or restore (DatabaseContentLock): it runs unattended.
            String failure = DatabaseBackups.backUpOrAlert(databaseService, db.name(),
                InstanceOperationLock.Contention.QUEUE);
            if (failure == null) {
                backedUp++;
            } else {
                failures.add(failure);
            }
        }
        Blast.log("TASK: BackupDatabases backed up", backedUp, "databases");
        return new Outcome(backedUp, failures);
    }
}
