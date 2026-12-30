package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Each shared folder puts right, hourly, what a writer set otherwise or moved in since its last walk
 * ({@link AccessRepairs#keepAll}): the folder's group and the group's rights, as Repair access gives them, and others'
 * write taken away when the folder's last repair took it; and the whole folder once when its apps need it. At a start
 * too: a restart is when a pool is mounted again and its apps' programs are new.
 *
 * AIDEV-NOTE: a bare schedule list on purpose, as SettleSharedGroups: a shared folder lives on any server whatever
 * its roles. Two installations or two runs never walk one folder at once: the helper holds one lock per folder.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class KeepSharedFolderAccess extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("keep_shared_folder_access");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull KeepSharedFolderAccess newTask() {
        return new KeepSharedFolderAccess();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return List.of(ScheduleDeclaration.bootAndCron("23 * * * *"));
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        if (AccessRepairs.keepAll() == 0) {
            ctx.reportIdle();
        }
    }
}
