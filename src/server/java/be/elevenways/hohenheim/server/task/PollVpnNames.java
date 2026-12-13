package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.vpn.VpnDeviceNames;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Keeps the VPN's private names in step every minute: the listener on the server's VPN address, the devices' names
 * from the VPN's list, and the one rule the VPN is told for the ending ({@link VpnDeviceNames#poll}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class PollVpnNames extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("poll_vpn_names");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull PollVpnNames newTask() {
        return new PollVpnNames();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(List.of(ScheduleDeclaration.fallback("* * * * *")),
            HohenheimRoles.Role.DNS);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        if (ctx.stopAtCheckpoint()) return;
        VpnDeviceNames.Poll round = VpnDeviceNames.pollRound();
        if (round.failure() != null) {
            ctx.reportBatch(round.published() ? 1 : 0, 1, round.failure());
        }
    }
}
