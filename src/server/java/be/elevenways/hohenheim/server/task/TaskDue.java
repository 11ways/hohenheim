package be.elevenways.hohenheim.server.task;

import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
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
 * When a scheduled task of Hohenheim's runs next, as its schedules say: what a backup that is due reads.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class TaskDue {

    private TaskDue() {
    }

    /**
     * The task's next run after an instant: the earliest fire after it of the task's stored schedules (what the
     * operator set), else of its declared ones, which a server whose roles leave the task out has none of; the
     * schedules are read once, here.
     *
     * AIDEV-NOTE: a stored schedule switched off fires never ({@link TaskSchedule#nextFireOf} arms none), so a task
     * whose every stored schedule is off answers null: nothing is known to come.
     *
     * @return per instant, the first run after it; null when none is known to come
     */
    public static @NonNull Function<Instant, @Nullable Instant> nextRuns(@NonNull ScheduledTask task) {
        String type = task.id().toString();
        List<Row> stored = Models.get(SystemTaskModel.MODEL_ID) == null ? List.of()
            : Models.get(SystemTaskModel.class).find().where(SystemTaskModel.TYPE.eq(type)).all();
        List<CronExpression> declared = new ArrayList<>();
        if (stored.isEmpty()) {
            for (ScheduleDeclaration schedule : task.schedules()) {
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

    /**
     * @return when the first of the task's stored schedules was made on this installation: nothing it does was due
     *         before; null when none is stored
     */
    public static @Nullable Instant since(@NonNull ScheduledTask task) {
        Instant first = null;
        if (Models.get(SystemTaskModel.MODEL_ID) != null) {
            for (Row schedule : Models.get(SystemTaskModel.class).find()
                    .where(SystemTaskModel.TYPE.eq(task.id().toString())).all()) {
                first = earlier(first, schedule.get(SystemTaskModel.CREATED_AT));
            }
        }
        return first;
    }

    private static @Nullable Instant earlier(@Nullable Instant a, @Nullable Instant b) {
        return a == null ? b : b == null || a.isBefore(b) ? a : b;
    }
}
