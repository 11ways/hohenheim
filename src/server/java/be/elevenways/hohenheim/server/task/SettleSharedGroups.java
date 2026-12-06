package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Settles the shared folders of this installation against their machines' ledgers of group numbers once a day
 * ({@link SharedFolders#settleLedgers}): each folder entered with its own number, a line of a folder whose row is gone
 * released.
 *
 * AIDEV-NOTE: a bare schedule list on purpose: a shared folder lives on any server whatever its roles, and the boot's
 * own settling (ServerMain) runs beside this.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SettleSharedGroups extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("settle_shared_groups");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull SettleSharedGroups newTask() {
        return new SettleSharedGroups();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return List.of(ScheduleDeclaration.fallback("40 4 * * *"));
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        SharedFolders.settleLedgers();
    }
}
