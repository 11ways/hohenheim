package be.elevenways.hohenheim.server.task;

import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.TaskStart;
import be.elevenways.zenit.server.task.TaskRuntime;
import be.elevenways.zenit.server.task.TaskService;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.function.Function;

/**
 * Starts a Hohenheim task now, off its schedule, through the task service that runs its schedules on this node.
 *
 * AIDEV-NOTE: a type that is paused (an operator's pause, a test lane's hold) or that has no schedule on this node (its
 * role is off, HohenheimRoles.schedulesWhen) starts nothing, as its schedule would not. One run of a type at a time
 * stays true: a run under way is answered RUNNING and joined (TaskService.startOrJoin), or followed by one more run
 * once it ended (TaskService.startOrQueue), never doubled.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class OffScheduleRuns {

    private OffScheduleRuns() {
    }

    /**
     * @param why what asked for the run, for the log line of a refused start
     * @return STARTED or RUNNING when a run of the task is under way now; UNAVAILABLE when none started, a refused start
     *         (a client install keeps the task at home) included, which is logged
     */
    public static @NonNull TaskStart start(@NonNull Identifier task, @NonNull String why) {
        return ask(task, why, tasks -> tasks.startOrJoin(task.toString(), null));
    }

    /**
     * {@link #start}, except that a run already under way is followed by one more, started once it ended: what asked
     * is answered by a run that started after it ({@link TaskService#startOrQueue}).
     *
     * @param why what asked for the run, for the log line of a refused start
     * @return STARTED; RUNNING when a run was under way and one more follows it; UNAVAILABLE when none started or is
     *         owed, a refused start included, which is logged
     */
    public static @NonNull TaskStart startOrQueue(@NonNull Identifier task, @NonNull String why) {
        return ask(task, why, tasks -> tasks.startOrQueue(task.toString()));
    }

    private static @NonNull TaskStart ask(@NonNull Identifier task, @NonNull String why,
                                          @NonNull Function<TaskService, TaskStart> start) {
        TaskService tasks = TaskRuntime.service();
        if (tasks == null || tasks.isPaused(task) || tasks.schedulesForType(task.toString()).isEmpty()) {
            return TaskStart.UNAVAILABLE;
        }
        try {
            return start.apply(tasks);
        } catch (RuntimeException refused) {
            Blast.log("TASKS:", task, "did not start", why, "-", refused.getMessage());
            return TaskStart.UNAVAILABLE;
        }
    }
}
