package be.elevenways.hohenheim.server.task;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.docker.DockerReconciler;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.InstancePurges;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * Attributes every Docker container, volume and network on every inventoried server
 * to its owning record and persists the findings (report-only; the dashboard reads
 * the stored result -- per-render daemon probing is refused by design), then drops a
 * release kept for roll back whose container a swept daemon no longer has, and deletes
 * for good the releases in the trash whose app is gone for good.
 */
public class ReconcileDockerResources extends ScheduledTask {

    /** The task's catalog id: the Docker servers' heartbeat ({@link ServerHeartbeats}). */
    public static final Identifier ID = HohenheimIds.id("reconcile_docker_resources");

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull ReconcileDockerResources newTask() {
        return new ReconcileDockerResources();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        // Hourly. This sweep is the Docker servers' heartbeat, which reads their storage, drives and programs; its
        // first
        // run after a start is asked by the boot once its recovery settled (ServerMain's "first heartbeat" step), never
        // as a boot fire: a boot fire runs before that recovery (S2), see ServerHeartbeats. The sweep is a handful of
        // list calls per daemon. Gated on every role that runs containers it attributes.
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.fallback("41 * * * *")),
            HohenheimRoles.Role.STACKS, HohenheimRoles.Role.DATABASES, HohenheimRoles.Role.PROXY,
            HohenheimRoles.Role.INSTANCES);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        DockerReconciler.Sweep sweep = DockerReconciler.sweepAll(new HostService());
        Map<String, List<DockerReconciler.Finding>> results = sweep.findings();
        for (Map.Entry<String, List<DockerReconciler.Finding>> entry : results.entrySet()) {
            long orphaned = entry.getValue().stream()
                .filter(f -> f.bucket() == DockerReconciler.Bucket.ORPHANED).count();
            long colliding = entry.getValue().stream()
                .filter(f -> f.bucket() == DockerReconciler.Bucket.FOREIGN_COLLIDING).count();
            if (orphaned > 0 || colliding > 0) {
                Blast.log("DOCKER RECONCILE:", entry.getKey(), "-", entry.getValue().size(),
                    "resources,", orphaned, "orphaned,", colliding, "colliding");
            }
        }
        try {
            int dropped = ReleaseEngine.dropVanishedKept(results.keySet());
            if (dropped > 0) {
                Blast.log("DOCKER RECONCILE:", dropped, "kept release(s) without a container dropped");
            }
            int left = InstancePurges.purgeLeftReleases();
            if (left > 0) {
                Blast.log("DOCKER RECONCILE:", left, "release(s) of apps that are gone deleted from the trash");
            }
        } catch (RuntimeException unread) {
            // The findings above are stored either way; the next sweep looks again.
            Blast.log("DOCKER RECONCILE: releases not checked -", unread.getMessage());
        }
        if (!sweep.unrecorded().isEmpty()) {
            // Not the servers' failure: the run failed here, and its history is where that is said.
            throw new IllegalStateException("The Docker sweep was not finished for " + sweep.unrecorded());
        }
    }
}
