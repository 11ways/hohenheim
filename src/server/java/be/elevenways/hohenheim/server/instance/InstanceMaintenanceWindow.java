package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.protoblast.common.Blast;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * THE protected-status window a capture or restore runs its work inside: settle the
 * workload, stamp the protected status, run the work, and end the window whatever the
 * work threw.
 *
 * AIDEV-NOTE: this sequence used to be written out six times (snapshot capture and
 * restore on both lanes, backup capture on both lanes, restore-to-new), each with its own
 * exception net, and several nets caught only IOException. A named refusal thrown in the
 * middle (RestoreCapacity.require, backup_payload_mismatch, a fenced-out stamp of a helper)
 * therefore left the record {@code restoring} or {@code capturing} with the workload down
 * until the next boot settled it -- every power verb refuses a protected status, so the
 * operator could not even start it again. The window is ended here in ONE place and for
 * every throwable, and the caller still sees the work's own failure first.
 *
 * The migration window is NOT this shape and does not use it: its failure is settled from
 * daemon truth (InstanceMigrations.settle decides rollback or forward completion), never
 * by stamping a fixed status.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceMaintenanceWindow {

    /** How long a stop waits for the open windows to end; a window past it is settled by the next boot's sweep. */
    private static final Duration END_WAIT = Duration.ofSeconds(60);

    /** Each open window's end, which a stop waits for ({@link #awaitEnded}). */
    private static final Set<CompletableFuture<Void>> OPEN = ConcurrentHashMap.newKeySet();

    private InstanceMaintenanceWindow() {
    }

    /**
     * Waits, within {@link #END_WAIT}, until every window open now has ended: a stop step, run while the datasource is
     * still open, so a window whose work the stop interrupted puts its record back itself (rehearsal R18B N1).
     */
    public static void awaitEnded() {
        List<CompletableFuture<Void>> open = List.copyOf(OPEN);
        if (open.isEmpty()) return;
        try {
            CompletableFuture.allOf(open.toArray(CompletableFuture[]::new))
                .get(END_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException unended) {
            Blast.log("INSTANCE: a maintenance window was still open", END_WAIT, "into the stop; the next boot settles"
                + " it");
        }
    }
    /** An open window, ended by its close; a stop waits for it ({@link #awaitEnded}). */
    static final class Open implements AutoCloseable {

        private final CompletableFuture<Void> ended = new CompletableFuture<>();

        private Open() {
            OPEN.add(this.ended);
        }

        @Override
        public void close() {
            OPEN.remove(this.ended);
            this.ended.complete(null);
        }
    }

    /**
     * @return a window held open until its close: the record's own window ({@link #run}), and around it the work that
     *     settles what the window leaves (a folder move's journal and history), so a stop waits for both
     */
    static @NonNull Open opened() {
        return new Open();
    }

    /** The work done while the protected status holds the record. */
    @FunctionalInterface
    interface Work {
        void run() throws IOException;
    }

    /** Work that decides whether the plan's redeploy still starts the workload after it: false keeps it stopped. */
    @FunctionalInterface
    interface DecidingWork {
        boolean run() throws IOException;
    }

    /** What the record becomes when the work fails. */
    enum Failure {

        /**
         * The work changed no workload data (a capture): the record settles exactly as on
         * success and a workload the window stopped is started again, best effort.
         */
        HAND_BACK,

        /**
         * Past the point of no return (a restore): the payload may be half-written, so the
         * record is stamped {@code error} and nothing is started -- an operator decides.
         */
        HOLD_ERROR
    }

    /**
     * One window's shape.
     *
     * @param protectedStatus the status that holds the record while the work runs
     * @param stopFirst       stop the workload through the ordinary stop funnel first
     * @param settledStatus   the status the record ends in when the work succeeded; {@code error} only where the
     *                        record was found in it, put back with its stored cause
     *                        ({@link InstanceOperationGuard#stampSettled})
     * @param redeploy        start the workload again after the window (a stopped one)
     * @param onFailure       what a failed work leaves behind
     */
    record Plan(@NonNull String protectedStatus, boolean stopFirst,
                @NonNull String settledStatus, boolean redeploy, @NonNull Failure onFailure) {
    }

    /**
     * Run {@code work} inside the window described by {@code plan}.
     *
     * A failure of the post-success redeploy propagates unchanged (the deploy stamped its own
     * outcome); a failure of the post-failure hand-back is attached to the work's failure as
     * suppressed, so the work's failure stays primary.
     *
     * @throws IOException whatever the work threw, after the window ended
     */
    static void run(@NonNull InstanceService instances, @NonNull Resolved resolved,
                    @NonNull Plan plan, @NonNull Work work) throws IOException {
        runDeciding(instances, resolved, plan, () -> {
            work.run();
            return true;
        });
    }

    /**
     * {@link #run}, where the work decides whether the plan's redeploy starts the workload: one it keeps stopped
     * settles exactly as a plan without a redeploy does.
     *
     * @throws IOException whatever the work threw, after the window ended
     */
    static void runDeciding(@NonNull InstanceService instances, @NonNull Resolved resolved,
                            @NonNull Plan plan, @NonNull DecidingWork work) throws IOException {
        // The window holds the record's own claim for its whole span (re-entered when the caller already holds it):
        // an application's backup opens it over the serving RELEASE, a record its own claim does not cover, so it
        // waits out a reconciler's glance at that release instead of failing the backup.
        IOException[] failed = new IOException[1];
        try (Open open = opened()) {
            instances.operations().exclusive(resolved.row().get(InstanceModel.ID),
                InstanceOperationLock.Contention.QUEUE, () -> {
                    try {
                        window(instances, resolved, plan, work);
                    } catch (IOException failure) {
                        failed[0] = failure;
                    }
                });
        }
        if (failed[0] != null) {
            throw failed[0];
        }
    }

    private static void window(@NonNull InstanceService instances, @NonNull Resolved resolved,
                               @NonNull Plan plan, @NonNull DecidingWork work) throws IOException {
        int instanceId = resolved.row().get(InstanceModel.ID);
        String name = resolved.row().get(InstanceModel.NAME);
        if (plan.stopFirst()) {
            TenantWrites.inAuthorizedOperation(() -> instances.stop(instanceId));
        }
        instances.leases().requireFence(resolved.serverId());
        InstanceOperationGuard.stamp(instances.leases(), instanceId, resolved.serverId(),
            plan.protectedStatus(), name);
        boolean mayStart;
        try {
            mayStart = work.run();
        } catch (IOException | RuntimeException | Error failure) {
            endAfterFailure(instances, resolved, plan, failure);
            throw failure;
        }
        InstanceOperationGuard.stampSettled(instances.leases(), instanceId, resolved.serverId(),
            plan.settledStatus(), name);
        if (plan.redeploy() && mayStart) {
            TenantWrites.inAuthorizedOperation(() -> instances.deploy(instanceId));
        }
    }

    /** Replace the protected status after a failed work; never masks the work's failure. */
    private static void endAfterFailure(@NonNull InstanceService instances,
                                        @NonNull Resolved resolved, @NonNull Plan plan,
                                        @NonNull Throwable failure) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        String ended = switch (plan.onFailure()) {
            case HAND_BACK -> plan.settledStatus();
            case HOLD_ERROR -> InstanceModel.STATUS_ERROR;
        };
        try {
            if (plan.onFailure() == Failure.HOLD_ERROR) {
                // Held in error past the point of no return: the restore's own failure is what the record says.
                InstanceOperationGuard.stampError(instances.leases(), instanceId, resolved.serverId(),
                    resolved.row().get(InstanceModel.NAME), HohenheimActivityAction.WORKLOAD_RESTORE_FAILED,
                    failure.getMessage());
            } else {
                InstanceOperationGuard.stampSettled(instances.leases(), instanceId, resolved.serverId(), ended,
                    resolved.row().get(InstanceModel.NAME));
            }
        } catch (RuntimeException stampFailed) {
            // Fenced out: the record is a rival controller's now and so is its settle.
            failure.addSuppressed(stampFailed);
            Blast.log("INSTANCE: could not end the", plan.protectedStatus(), "window of",
                instanceId, "-", stampFailed.getMessage());
            return;
        }
        boolean handBack = switch (plan.onFailure()) {
            case HAND_BACK -> plan.redeploy();
            case HOLD_ERROR -> false;
        };
        if (!handBack) {
            return;
        }
        try {
            TenantWrites.inAuthorizedOperation(() -> instances.deploy(instanceId));
        } catch (RuntimeException restartFailed) {
            failure.addSuppressed(restartFailed);
            Blast.log("INSTANCE: could not restart instance", instanceId, "after a failed",
                plan.protectedStatus(), "window -", restartFailed.getMessage());
        }
    }
}
