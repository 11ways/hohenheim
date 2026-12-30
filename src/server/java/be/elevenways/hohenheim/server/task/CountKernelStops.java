package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.CountryGate;
import be.elevenways.hohenheim.server.security.ListedNetworks;
import be.elevenways.hohenheim.server.traffic.StoppedVisitors;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Reads every minute how many packets this server's kernel dropped of listed networks, refused countries and banned
 * addresses, for the world map of the traffic ({@link StoppedVisitors}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class CountKernelStops extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("count_kernel_stops");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull CountKernelStops newTask() {
        return new CountKernelStops();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(List.of(ScheduleDeclaration.fallback("* * * * *")),
            HohenheimRoles.Role.FIREWALL);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        ListedNetworks.INSTANCE.countNow();
        CountryGate.INSTANCE.countNow();
        BanService.INSTANCE.countDropped();
        StoppedVisitors.tellKernel();
    }
}
