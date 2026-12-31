package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.files.SiteFileBackups;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Reads back what a storage stopped answering for while it was sent, and removes what a failed backup left there:
 * neither is judged or forgotten before its storage answered.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SettleSentBackups extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("settle_sent_backups");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull SettleSentBackups newTask() {
        return new SettleSentBackups();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(List.of(ScheduleDeclaration.fallback("*/5 * * * *")),
            HohenheimRoles.Role.INSTANCES, HohenheimRoles.Role.DATABASES,
            HohenheimRoles.Role.PROXY);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        if (ctx.stopAtCheckpoint()) return;
        InstanceBackups.settleSent();
        if (ctx.stopAtCheckpoint()) return;
        DatabaseBackups.settleSent();
        if (ctx.stopAtCheckpoint()) return;
        SiteFileBackups.settleSent();
    }
}
