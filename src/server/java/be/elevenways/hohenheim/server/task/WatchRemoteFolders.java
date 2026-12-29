package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The shared folders on other machines, once a minute: each mounted where its machine answers and it is not, marked
 * there or away with its alert, and the apps whose start it refused while away started again once two watches in a
 * row found it back (RemoteFolders.watch, every folder at once). So for a storage area whose data was not there
 * (AreaData.watch).
 *
 * AIDEV-NOTE: no boot run of its own: a quiet run leaves no history row, and an app's start never mounts a folder
 * (RemoteFolders.requireThere only reads it, bounded), so after a machine's boot this minute mounts its folders and the
 * apps refused meanwhile start once it found them there twice.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class WatchRemoteFolders extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("watch_remote_folders");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull WatchRemoteFolders newTask() {
        return new WatchRemoteFolders();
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
        int areas = AreaData.watch();
        if (RemoteFolders.watch() + areas == 0) {
            ctx.reportIdle();
        }
    }
}
