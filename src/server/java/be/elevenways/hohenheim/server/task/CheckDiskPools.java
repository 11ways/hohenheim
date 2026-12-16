package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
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
 * Starts what is due of each server's disk pools and follows what runs ({@link DiskPools#runDue}, each pool's type
 * saying what), hourly: for a RAID 6 pool the weekly scrub and each part's monthly array check, whose findings reach
 * the watcher through the kernel's log and the parts' counters at the storage sweep; for a pool of drives as they are
 * one drive's monthly check at a time, followed until it ends and its damaged files are named.
 *
 * AIDEV-NOTE: a quarantined server and one whose shell is not on its own machine are left alone, as the self-tests
 * are; a server without pools is asked nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class CheckDiskPools extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("check_disk_pools");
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
    public @NonNull CheckDiskPools newTask() {
        return new CheckDiskPools();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(List.of(ScheduleDeclaration.fallback("41 * * * *")),
            HohenheimRoles.Role.INSTANCES);
    }

    @Override
    public void executor(TaskContext ctx) {
        for (Row server : Models.get(HostModel.class).find().all()) {
            if (server.get(HostModel.QUARANTINED_AT) != null || !HostReadings.measurable(server)
                    || Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID)).isEmpty()) {
                continue;
            }
            DiskPools.runDue(server, HostShell.forHost(server), Now.instant());
        }
    }
}
