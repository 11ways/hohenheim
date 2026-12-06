package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.host.DriveSelfTests;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Starts the SMART self-test that is due on each server's drives, one drive of a server at a time
 * ({@link DriveSelfTests}): hourly, so a short test of every drive fits in its week and a long one in its month.
 *
 * AIDEV-NOTE: a quarantined server and one whose shell is not on its own machine are left alone, and a server whose
 * helper refuses is asked again next run. What a test found is read by the storage sweep from the drive's own log.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class RunDriveSelfTests extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("run_drive_self_tests");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull RunDriveSelfTests newTask() {
        return new RunDriveSelfTests();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(List.of(ScheduleDeclaration.fallback("23 * * * *")),
            HohenheimRoles.Role.INSTANCES);
    }

    @Override
    public void executor(TaskContext ctx) {
        for (Row server : Models.get(HostModel.class).find().all()) {
            if (server.get(HostModel.QUARANTINED_AT) != null || !HostReadings.measurable(server)) {
                continue;
            }
            DriveSelfTests.runDue(server, HostShell.forHost(server), Now.instant());
        }
    }
}
