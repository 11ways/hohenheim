package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The servers' own screens, once a minute: every chosen outside address asked from its own server (its words on the
 * glass when it stops answering), and each server whose screen does not show what is chosen asked again once a read
 * newer than the last try says so (ServerScreens).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class ShowServerScreens extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("show_server_screens");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull ShowServerScreens newTask() {
        return new ShowServerScreens();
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
        if (ServerScreens.askAddresses() + ServerScreens.applyWhereNotShown() == 0) {
            ctx.reportIdle();
        }
    }
}
