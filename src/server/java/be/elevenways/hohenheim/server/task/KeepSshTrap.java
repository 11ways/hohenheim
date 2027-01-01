package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.security.SshTrap;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Every minute, and as Hohenheim starts: this server's SSH trap as its switch has it ({@link SshTrap#minute}).
 *
 * AIDEV-NOTE: no role gates this. Where the firewall role was taken away the trap says so and its way is closed, and one
 * switched off is still taken away. The work runs on the trap's own lane, so a run is over at once and leaves no row:
 * how the trap stands is on its own page.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class KeepSshTrap extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("keep_ssh_trap");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull KeepSshTrap newTask() {
        return new KeepSshTrap();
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
        SshTrap.INSTANCE.minute();
        ctx.reportIdle();
    }
}
