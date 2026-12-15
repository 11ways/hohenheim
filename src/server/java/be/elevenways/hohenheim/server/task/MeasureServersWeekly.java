package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.speed.SpeedRuns;
import be.elevenways.hohenheim.server.speed.SpeedWeekly;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The servers' weekly measurements, asked once a minute: first every run whose follower is gone is judged by its
 * machine (SpeedRuns.settle), then each server whose weekly time has come is measured, or why it did not start
 * recorded (SpeedWeekly). With no run in the table and no server switched on it costs one indexed read of the running
 * runs, plus one read of the weekly rows once per ten minutes (their model's query cache, which only nominates).
 *
 * AIDEV-NOTE: a bare schedule on purpose: every Hohenheim measures its own machines, whatever its roles.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class MeasureServersWeekly extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("measure_servers_weekly");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull MeasureServersWeekly newTask() {
        return new MeasureServersWeekly();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return List.of(ScheduleDeclaration.fallback("* * * * *"));
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        int settled = SpeedRuns.settle();
        if (SpeedWeekly.runDue() + settled == 0) {
            ctx.reportIdle();
        }
    }
}
