package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.dns.DynamicDnsClient;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Reports this machine's servers' addresses for every name they keep current, at start and every minute that one is
 * due ({@link DynamicDnsClient#keep}).
 *
 * AIDEV-NOTE: a bare schedule list on purpose, no role gate: a server's own address changes whatever it runs, and the
 * client reports only the names of servers on this machine.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class ReportServerAddresses extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("report_server_addresses");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull ReportServerAddresses newTask() {
        return new ReportServerAddresses();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return List.of(ScheduleDeclaration.bootAndCron("* * * * *"));
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        if (ctx.stopAtCheckpoint()) return;
        DynamicDnsClient.keep().reportTo(ctx);
    }
}
