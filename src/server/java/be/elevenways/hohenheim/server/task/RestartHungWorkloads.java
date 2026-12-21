package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.instance.HungWorkloads;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Queues a final restart check after about six minutes without an HTTP answer, or of failed answers from an app stuck
 * waiting for memory.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class RestartHungWorkloads extends ScheduledTask {
    private final @NonNull HungWorkloads watch;

    public RestartHungWorkloads() {
        this(new HungWorkloads());
    }

    public RestartHungWorkloads(@NonNull HungWorkloads watch) {
        this.watch = watch;
    }

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("restart_hung_workloads");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull RestartHungWorkloads newTask() {
        return new RestartHungWorkloads();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.fallback("*/2 * * * *")),
            HohenheimRoles.Role.INSTANCES);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        List<Integer> queued = this.watch.sweep();
        if (!queued.isEmpty()) {
            ctx.report(HohenheimMicrocopy.INSTANCE.of("hung_checks_queued").withArg("count", queued.size()));
        }
    }
}
