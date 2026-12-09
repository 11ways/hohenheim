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
 * The servers' own screens, once a minute: first each backlight set where the brightness its programme holds now is
 * not the one written last in this start of its machine, then each server whose screen does not show what its
 * programme holds now asked again once a read newer than the last try says so (ServerScreens), and only then every
 * chosen outside address asked from its own server (its words on the glass when it stops answering).
 *
 * AIDEV-NOTE: the order keeps an edge of brightness hours within seconds: edges lie on whole minutes, the task runs at
 * second 0, and asking an outside address may take up to 30 s per machine, so the backlight goes first. A row of
 * nothing needs no task: the unit asks the screen's page again at its edge and switches the outputs off itself.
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
        if (ServerScreens.applyBrightness() + ServerScreens.applyWhereNotShown() + ServerScreens.askAddresses() == 0) {
            ctx.reportIdle();
        }
    }
}
