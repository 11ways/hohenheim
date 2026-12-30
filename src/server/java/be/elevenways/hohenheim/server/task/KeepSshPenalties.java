package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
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
 * Keeps every server's sshd told which addresses Hohenheim never bans and its memory guard running
 * ({@link UsageTrouble#settleUnread}), on a Hohenheim whose minute reading ({@link ObserveInstanceMemory}) does not run
 * and so does not do it.
 *
 * AIDEV-NOTE: no role gates this, the firewall role neither: its never-ban list says whose addresses must not be locked
 * out whether bans are enforced here or not, and a machine without apps stands still for memory as another does. It is
 * retracted where the minute reading runs, which settles both too:
 * a machine is asked by one task, never by two.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class KeepSshPenalties extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("keep_ssh_penalties");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull KeepSshPenalties newTask() {
        return new KeepSshPenalties();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return new ObserveInstanceMemory().schedules().isEmpty()
            ? List.of(ScheduleDeclaration.fallback("* * * * *")) : List.of();
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        sweep();
    }

    /**
     * Settles the sshd and the memory guard of every server; one that cannot be settled never stops the others.
     *
     * @throws RuntimeException the first server's failure, once every server had its turn: the run is recorded failed
     */
    public static void sweep() {
        RuntimeException failed = null;
        for (Row server : Models.get(HostModel.class).find().all()) {
            try {
                UsageTrouble.settleUnread(server.get(HostModel.ID), Now.instant());
            } catch (RuntimeException unsettled) {
                if (failed == null) {
                    failed = unsettled;
                } else {
                    failed.addSuppressed(unsettled);
                }
            }
        }
        if (failed != null) {
            throw failed;
        }
    }
}
