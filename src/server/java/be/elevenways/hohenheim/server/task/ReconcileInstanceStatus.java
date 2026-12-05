package be.elevenways.hohenheim.server.task;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.files.VolumeHelper;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import be.elevenways.zenit.common.task.TaskStart;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Corrects every instance record whose stored status claims a live workload the runtime
 * does not have -- the sweeper half of {@link InstanceStatusReconciler}.
 */
public class ReconcileInstanceStatus extends ScheduledTask {

    /** The task's catalog id, also the {@code system_task_history.task_type} its runs are stored under. */
    public static final Identifier ID = HohenheimIds.id("reconcile_instance_status");

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull ReconcileInstanceStatus newTask() {
        return new ReconcileInstanceStatus();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        // EVERY TWO MINUTES, and the cadence is the deliberate half of this task.
        //
        // What it costs: one state read per record that CLAIMS a live workload -- the
        // same single call the Overview already makes when an operator opens the page,
        // and nothing at all for a record that is created, stopped or errored. It is the
        // cheapest question the driver seam answers.
        //
        // What it buys: the window during which the product lies about whether someone's
        // box is up. A crashed workspace used to show green forever; at ten minutes
        // (ObserveInstanceDisk's cadence, for a signal that moves slowly by nature) a
        // developer watching their own deploy would still be reading a stale pill long
        // after they gave up. Two minutes is short enough that the badge is believable
        // and long enough that a busy estate is not dialling its daemons constantly.
        //
        // AIDEV-NOTE: the cost that would push this out is a large estate of workloads on
        // REMOTE hosts, where each read is an ssh round trip rather than a local socket
        // call. Batching per host (one daemon list instead of N state reads, the shape
        // DockerReconciler.sweepAll already uses) is the answer there, NOT a rarer sweep.
        //
        // Gated on INSTANCES: the role that owns the workloads whose status this is.
        //
        // AIDEV-NOTE: boot AND cron since R12/R13 P11: after a reboot every record still claims what it ran, and the
        // crash policy's restart is this sweep's correction, so its first run is the first thing after start, never
        // the next two-minute tick; until it judged a record, that record's reads say it is coming back
        // (InstanceStatusReconciler.comingBack). The boot run alone is not enough (W2, 2026-12-05): the task service
        // shares one boot run among the starts of its boot window (zenit tasks.boot_claim_window_seconds, 300 s), and a
        // deploy starts Hohenheim twice within seconds (daystrom: 21:35:37 and 21:35:58), so the second start's boot
        // run is left out and the app read "coming back" until the next tick. Every start asks its own run
        // (askAfterStart), which joins a boot run under way.
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.bootAndCron("*/2 * * * *")),
            HohenheimRoles.Role.INSTANCES);
    }

    /**
     * This process's own first judgement of every record, asked by its start (ServerMain's instance recovery): a run
     * started now, off the schedule, which no other start's boot run stands in for.
     *
     * @return what the task service answered; UNAVAILABLE where this node runs no instances or the type is paused
     */
    public static @NonNull TaskStart askAfterStart() {
        return OffScheduleRuns.start(ID, "as this start's first judgement of every app");
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        List<InstanceStatusReconciler.Outcome> outcomes = new InstanceStatusReconciler().sweep();
        // The file lane's short-lived helpers end here when their own removal failed: one listing per host.
        VolumeHelper.removeExitedEverywhere();
        long corrected = outcomes.stream()
            .filter(o -> o.verdict() == InstanceStatusReconciler.Verdict.CORRECTED).count();
        long unasked = outcomes.stream()
            .filter(o -> o.verdict() == InstanceStatusReconciler.Verdict.COULD_NOT_ASK).count();
        if (corrected > 0 || unasked > 0) {
            Blast.log("INSTANCE RECONCILE:", outcomes.size(), "checked,", corrected,
                "corrected,", unasked, "could not be asked");
        }
    }
}
