package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.instance.ReleaseCopies;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Deletes, once a day, the copies releases took of apps' kept folders once they are older than
 * {@link ReleaseCopies#keptFor} or than an app's {@link ReleaseCopies#keptNewest} newest ({@link ReleaseCopies#sweep}
 * says what decides each one).
 *
 * AIDEV-NOTE: its own task, as no retention task ran on a clock before: the snapshot and backup retention runs when a
 * capture completes, which an app not released again never does, so its last copies would stay for ever.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class CleanOldReleaseCopies extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("clean_old_release_copies");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy()).withArg("days", ReleaseCopies.keptFor().toDays())
            .withArg("kept", ReleaseCopies.keptNewest());
    }

    @Override
    public @NonNull CleanOldReleaseCopies newTask() {
        return new CleanOldReleaseCopies();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(List.of(ScheduleDeclaration.fallback("40 4 * * *")),
            HohenheimRoles.Role.INSTANCES);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy())
            .withArg("days", ReleaseCopies.keptFor().toDays()).withArg("kept", ReleaseCopies.keptNewest());
    }

    @Override
    public void executor(TaskContext ctx) {
        ReleaseCopies.sweep();
    }
}
