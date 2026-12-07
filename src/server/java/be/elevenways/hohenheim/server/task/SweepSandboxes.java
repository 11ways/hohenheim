package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.sandbox.SandboxKeys;
import be.elevenways.hohenheim.server.sandbox.Sandboxes;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Gives each app with a sandbox budget its sandbox key and takes it from one without, then destroys every idle, stopped
 * or orphaned sandbox.
 *
 * AIDEV-NOTE: every minute and at boot: the idle time is counted in minutes, and a restart that lost a container's
 * working folder (it lives in memory) or left a container no row names is corrected at its first run.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SweepSandboxes extends ScheduledTask {

    /** The task's catalog id, also the {@code system_task_history.task_type} its runs are stored under. */
    public static final Identifier ID = HohenheimIds.id("sweep_sandboxes");

    @Override
    public @NonNull Identifier id() {
        return ID;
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
    public @NonNull SweepSandboxes newTask() {
        return new SweepSandboxes();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        // Gated on INSTANCES: the role that owns the app servers' daemons the sandboxes run on.
        return HohenheimRoles.schedulesWhen(List.of(ScheduleDeclaration.bootAndCron("* * * * *")),
            HohenheimRoles.Role.INSTANCES);
    }

    @Override
    public void executor(TaskContext ctx) {
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> {
            int keys = SandboxKeys.reconcile();
            int removed = Sandboxes.sweep();
            if (keys > 0 || removed > 0) {
                Blast.log("SANDBOX SWEEP:", keys, "keys minted or withdrawn,", removed, "sandboxes removed");
            }
        });
    }
}
