package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.host.system.SystemUpdates;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The servers' own updates, asked once a minute: the end of every install nobody follows is read, a server not read for
 * a day is read, and each night's install that is due is started or written down as skipped (SystemUpdates). An idle
 * minute costs two small queries beside the read of the servers, however many machines there are.
 *
 * AIDEV-NOTE: a bare schedule on purpose: every Hohenheim keeps its own machines, whatever its roles.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class KeepSystemsUpdated extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("keep_systems_updated");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull KeepSystemsUpdated newTask() {
        return new KeepSystemsUpdated();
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
        if (SystemUpdates.runDue() == 0) {
            ctx.reportIdle();
        }
    }
}
