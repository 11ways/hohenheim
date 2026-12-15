package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.files.ServedFolders;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Looks every minute at what each server serves its computers ({@link ServedFolders#settleAll}): written where it is
 * not as set, read back; its first run after a start writes every server that serves once.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SettleServedFolders extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("settle_served_folders");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull SettleServedFolders newTask() {
        return new SettleServedFolders();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(List.of(ScheduleDeclaration.fallback("* * * * *")),
            HohenheimRoles.Role.INSTANCES);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        if (ctx.stopAtCheckpoint()) return;
        ServedFolders.settleAll().reportTo(ctx);
    }
}
