package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.host.HostLeases;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.security.IsolationUnenforceable;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.lease.ClaimedRows;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;


/**
 * The settle-then-refuse discipline shared by every instance operation: ONE fenced
 * status write (the guarded updateAll every runtime outcome rides) and ONE protected-
 * status gate. While a capture or restore holds the status, deploy and stop REFUSE
 * (the Pterodactyl {@code restoring_backup} lesson); destroy deliberately does NOT --
 * cleanup must always be possible (the HostAdmission doctrine), and destroying a
 * mid-restore instance is the operator's explicit abandon-ship.
 *
 * AIDEV-NOTE: an OUTCOME (a status the record leaves operable, an install that ended) is proven against the fence
 * at once but written only once the operation let go of the record (InstanceOperationLock.stageOutcome, zenit
 * Held.stage): a client that sees it and starts the next operation at once must never meet
 * instance_operation_in_progress from the one it read about. Every other write here first writes a staged outcome, so
 * the record's writes keep their order. Nobody waits for that late write: an operation of this controller that takes
 * the record first writes it before it stamps the record, and a rival controller's claim wins over it.
 */
final class InstanceOperationGuard {

    /** What an automatic restart that was refused records, which a sweep tries again. */
    private static final Set<HohenheimActivityAction> RESTART_REFUSALS = EnumSet.of(
        HohenheimActivityAction.WORKLOAD_RESTART_REFUSED, HohenheimActivityAction.WORKLOAD_DATABASE_AWAITED);

    private InstanceOperationGuard() {}

    /**
     * Refuse while a snapshot capture, restore or migration protects this instance.
     *
     * AIDEV-NOTE: read-then-act, NOT mutual exclusion -- the row was loaded at resolve()
     * and the CAPTURING stamp lands later (after a network health check on the backup
     * lane), so two operations that START close together can both pass this gate. That is
     * accepted, by decision: the gate exists to refuse OBVIOUSLY rival operator actions,
     * data-integrity does not ride on it (backup/snapshot payload names are row-id-unique
     * and every status write is fenced), and making entry atomic is a
     * compare-and-swap-entry redesign shared by all three lanes, not a patch here.
     *
     * @throws Violations {@code instance_busy}; {@code instance_restore_held} while a restore's data is owed its put
     *         back (InstanceModel.RESTORE_PUT_BACK): a start would run it on data from no one moment
     */
    static void requireOperable(@NonNull Row row) {
        String status = row.get(InstanceModel.STATUS);
        // An app moving to another server of the cluster, or arriving from one, says so, never only "migrating".
        MoveWork.require(row);
        if (!InstanceModel.isOperable(row)) {
            throw Violations.ofForm(HohenheimViolations.instanceRefusalText("instance_busy", row, null)
                .withArg("status", status));
        }
        if (Boolean.TRUE.equals(row.get(InstanceModel.RESTORE_PUT_BACK))) {
            throw Violations.ofForm(HohenheimViolations.instanceRefusalText("instance_restore_held", row, null));
        }
    }

    /**
     * Refuse deploy while the template's install lifecycle is unfinished: starting a
     * workload whose install step never completed runs it on half-written data.
     * {@code none} and {@code installed} pass; stop and destroy stay ungated.
     *
     * @throws Violations {@code install_incomplete}
     */
    static void requireInstalled(@NonNull Row row) {
        if (installed(row)) {
            return;
        }
        String state = row.get(InstanceModel.INSTALL_STATE);
        throw Violations.ofForm(HohenheimViolations.instanceRefusalText("install_incomplete", row, null)
            .withArg("state", state));
    }

    static boolean installed(Row row) {
        String state = row.get(InstanceModel.INSTALL_STATE);
        return state == null || InstanceModel.INSTALL_NONE.equals(state) || InstanceModel.INSTALL_INSTALLED.equals(state);
    }

    /**
     * THE fenced install-state write: same guard as {@link #stamp} (the record the
     * operation's claim still owns, live, on this host), assigning the install lifecycle columns
     * while leaving the runtime status untouched. Zero rows is the same hard
     * fenced-out failure.
     *
     * @throws Violations {@code instance_fenced_out}
     */
    static void stampInstall(@NonNull HostLeases leases, int instanceId, int serverId,
                             @NonNull String installState, @Nullable String installError,
                             @NonNull Object instanceName) {
        land(leases, instanceId, serverId, instanceName, !InstanceModel.INSTALL_INSTALLING.equals(installState),
            query -> query
                .assign(InstanceModel.INSTALL_STATE, installState)
                .assign(InstanceModel.INSTALL_ERROR, installError), () -> { });
    }

    /**
     * THE fenced runtime-role write ({@link #stamp}'s guard, assigning only the release
     * role). Zero rows is the same hard fenced-out failure.
     *
     * AIDEV-NOTE: this exists because the release engine used to flip a role with
     * {@code Models.save(row)}, and {@code Models.save} writes EVERY column present on
     * the Row -- a row loaded from the database carries all of them, so the flip
     * rewrote status, claim_fence and image_fingerprint back to whatever they were at
     * load time. It silently undid the volume-name heal (the rollback target kept
     * pointing at the old volume) and, worse, could rewind claim_fence, which is the
     * one column the whole two-controller discipline depends on. A role transition is
     * ONE column; write ONE column.
     *
     * @throws Violations {@code instance_fenced_out}
     */
    static void stampRole(@NonNull HostLeases leases, int instanceId, int serverId,
                          @NonNull String role, @NonNull Object instanceName) {
        land(leases, instanceId, serverId, instanceName, false,
            query -> query.assign(InstanceModel.RUNTIME_ROLE, role), () -> { });
    }

    /**
     * The fenced image-identity write ({@link #stamp}'s guard, assigning only the
     * pinned fingerprint). Zero rows is the same hard fenced-out failure.
     *
     * @throws Violations {@code instance_fenced_out}
     */
    static void stampFingerprint(@NonNull HostLeases leases, int instanceId, int serverId,
                                 @NonNull String fingerprint,
                                 @NonNull Object instanceName) {
        land(leases, instanceId, serverId, instanceName, false,
            query -> query.assign(InstanceModel.IMAGE_FINGERPRINT, fingerprint), () -> { });
    }

    /**
     * THE fenced outcome write: one guarded statement that records the status on the
     * record the operation's claim still owns -- {@code WHERE id = ? AND deleted_at IS NULL
     * AND claim_fence = :claimFence} plus the host scope (InstanceOperationLock.owned). Zero
     * matched rows is a HARD FAILURE, never a shrug: a rival operation took the record over
     * with a later fence, so this one aborts. Cleanup is the winner's job.
     *
     * AIDEV-NOTE: the {@code deleted_at IS NULL} half of every guard in this class is
     * InstanceModel.SOFT_DELETE's: an updateAll is scoped by the find hooks, so a trashed
     * record matches none of these statements without any of them spelling the filter.
     *
     * @throws Violations {@code instance_fenced_out}
     * @throws IllegalArgumentException for {@code error}, which names its cause through {@link #stampError}
     */
    static void stamp(@NonNull HostLeases leases, int instanceId, int serverId,
                      @NonNull String status, @NonNull Object instanceName) {
        requireCause(status, null);
        write(leases, instanceId, serverId, status, instanceName, null, null, false);
    }

    /**
     * {@link #stamp} of a deploy's outcome, stamping the moment it started in the same statement
     * ({@link InstanceModel#STARTED_AT}, the overview's "Started").
     *
     * @throws Violations {@code instance_fenced_out}
     */
    static void stampStarted(@NonNull HostLeases leases, int instanceId, int serverId,
                             @NonNull String status, @NonNull Object instanceName) {
        requireCause(status, null);
        write(leases, instanceId, serverId, status, instanceName, null, null, true);
    }

    /**
     * {@link #stamp} of the status an operation's window found and puts back: an {@code error} it found is put back
     * with the cause the record already stores, never a new one, any other status as {@link #stamp} writes it.
     *
     * AIDEV-NOTE: R14 U1: a volume move of an app in error ended its window with {@link #stamp}, which refuses ERROR,
     * and left the app {@code capturing}. Putting back what was found is no new error, so it names no cause.
     *
     * @throws Violations {@code instance_fenced_out}
     */
    static void stampSettled(@NonNull HostLeases leases, int instanceId, int serverId,
                             @NonNull String status, @NonNull Object instanceName) {
        if (!InstanceModel.STATUS_ERROR.equals(status)) {
            stamp(leases, instanceId, serverId, status, instanceName);
            return;
        }
        write(leases, instanceId, serverId, status, instanceName, null, null, false);
    }

    /**
     * {@link #stamp} of {@code error}, stamping what caused it on the record in the same statement (where its health
     * reads it, WorkloadErrors) and recording it on the record's activity.
     *
     * AIDEV-NOTE: the ONE way a workload reaches ERROR with a cause, and {@link #stamp} refuses ERROR without one:
     * the status alone told a failed start, a failed restore and a crash apart for nobody, so the dashboard claimed a
     * crash for every one of them.
     *
     * @param cause  what happened, a verb whose {@link HohenheimActivityAction#errorCause()} is a cause
     * @param detail the row's detail as the cause's fact declares it (an exit code, a failure's message), or null
     * @throws Violations {@code instance_fenced_out}
     */
    static void stampError(@NonNull HostLeases leases, int instanceId, int serverId, @NonNull Object instanceName,
                           @NonNull HohenheimActivityAction cause, @Nullable String detail) {
        requireCause(InstanceModel.STATUS_ERROR, cause);
        write(leases, instanceId, serverId, InstanceModel.STATUS_ERROR, instanceName, cause, detail, false);
    }

    /**
     * A crash restart the start gates refused leaves the record ERROR with that refusal as its cause, and an inbox
     * item saying it, instead of a log line nobody reads: the workload stays down, and its app read "Not running" (or
     * still "Running") with no reason.
     * Only while the record still holds a status the restart was attempted from; a start that got further stamped its
     * own outcome, and when that outcome is {@code error} (its start failed) the inbox item is written all the same,
     * and a start failure in its own words is stamped as this refused restart, keeping those words as its detail.
     * The observed port claims go as on every crash settle: the daemon said the workload is gone.
     *
     * AIDEV-NOTE: called under the record's claim (the console watch's exit policy, the reconciler's queued restart).
     * Found in R16 (B1): a restart whose start failed stamped its own error first, so no inbox item was ever written.
     * Found on Feeny 2026-12-05: such a restart read "could not be started. It never got to run." on its page, of an
     * app
     * that ran for weeks and crashed.
     *
     * AIDEV-NOTE: a restart cut off because this process stops was not refused: nothing is stamped or sent, the record
     * goes on claiming its workload, and the next start's sweep brings it back. Nor is one that waits for its database
     * server an error while that wait is young: {@link DatabaseWaits} starts it, or has it refused here once it lasted.
     *
     * @param from the statuses the restart was attempted from
     * @return whether the refusal was recorded as the record's cause
     */
    static boolean stampRestartRefused(@NonNull HostLeases leases, int instanceId, int serverId,
                                       @NonNull Object instanceName, @NonNull Set<String> from,
                                       @NonNull RuntimeException refused) {
        if (ServerStarts.stopping()) {
            Blast.log("INSTANCE: the automatic restart of", instanceName, "was cut off by this controller's stop;"
                + " the next start brings it back -", refused.getMessage());
            return false;
        }
        // The outcome this operation staged is what the record says now: a restart that got as far as its own
        // outcome keeps it.
        InstanceOperationLock.of(leases).settle(instanceId);
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        if (row == null) {
            return false;
        }
        if (DatabaseWaits.refusedFor(refused) && DatabaseWaits.holdsBriefly(row)) {
            return false;
        }
        // One that waited long enough to be told and is held once more says nothing new.
        boolean told = DatabaseWaits.refusedFor(refused) && restartRefused(row);
        boolean recorded = from.contains(row.get(InstanceModel.STATUS));
        if (!recorded && !InstanceModel.STATUS_ERROR.equals(row.get(InstanceModel.STATUS))) {
            return false;
        }
        if (recorded) {
            leases.requireFence(serverId);
            stampError(leases, instanceId, serverId, instanceName, restartRefusalOf(refused),
                HohenheimViolations.reasonOf(refused));
            PortLedger.releaseOwnerObserved(InstanceModel.MODEL_ID, instanceId);
        } else if (startFailedByThisRestart(InstanceModel.stoppageCauseOf(row))) {
            // The restart's own start stamped "could not be started", whose words say the app never got to run: it ran
            // and crashed, and what stayed refused is its automatic restart, for the start failure's own reason.
            leases.requireFence(serverId);
            stampError(leases, instanceId, serverId, instanceName, restartRefusalOf(refused),
                row.get(InstanceModel.STOPPAGE_DETAIL));
        }
        // Nobody watched this restart: what keeps the workload down must find an operator (R14 U2: it reached none).
        // Sent once the claim is given back, so an operator who reads it and starts the workload is never refused by
        // the restart it is about.
        if (!told) {
            InstanceOperationLock.of(leases).afterRelease(instanceId, () -> tellRestartRefused(row,
                refused instanceof Violations words && !words.all().isEmpty()
                    ? words.all().getFirst().message() : Microcopy.literal(HohenheimViolations.reasonOf(refused))));
        }
        return recorded;
    }

    /** Tells the administrators that an app is down and its automatic restart was refused. */
    private static void tellRestartRefused(@NonNull Row app, @NonNull Microcopy reason) {
        String said = OwnedInstances.knownAs(app).said();
        Alerts.trySend(NotificationEvents.DEPLOY_FAILED,
            Alerts.about(InstanceModel.MODEL_ID, app.get(InstanceModel.ID)),
            HohenheimMicrocopy.ALERT.of("restart_refused_subject").withArg("name", said),
            HohenheimMicrocopy.ALERT.of("restart_refused_body").withArg("name", said).withArg("reason", reason));
    }

    /** @return whether the record is in error because its automatic restart was refused, which a sweep tries again */
    static boolean restartRefused(@NonNull Row row) {
        return InstanceModel.STATUS_ERROR.equals(row.get(InstanceModel.STATUS))
            && RESTART_REFUSALS.contains(InstanceModel.stoppageCauseOf(row));
    }

    /** @return the cause verb a refused automatic restart records: the wait for a database server says that */
    private static @NonNull HohenheimActivityAction restartRefusalOf(@NonNull RuntimeException refused) {
        return DatabaseWaits.refusedFor(refused) ? HohenheimActivityAction.WORKLOAD_DATABASE_AWAITED
            : HohenheimActivityAction.WORKLOAD_RESTART_REFUSED;
    }

    /**
     * A refused restart was tried again and refused again: the record keeps the moment it went down, no
     * alert and no history line are written, and only a reason that is another now replaces the stored one, with the
     * cause it is of.
     *
     * AIDEV-NOTE: the first refusal told an operator (stampRestartRefused); saying it at every retry would bury that.
     */
    static void stampRestartRefusedAgain(@NonNull HostLeases leases, int instanceId, int serverId,
                                         @NonNull Object instanceName, @NonNull RuntimeException refused) {
        InstanceOperationLock.of(leases).settle(instanceId);
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        if (row == null || !restartRefused(row) || ServerStarts.stopping()) {
            return;
        }
        leases.requireFence(serverId);
        PortLedger.releaseOwnerObserved(InstanceModel.MODEL_ID, instanceId);
        String stored = row.get(InstanceModel.STOPPAGE_DETAIL);
        HohenheimActivityAction cause = restartRefusalOf(refused);
        String said = InstanceModel.stoppageDetailOf(cause, refused.getMessage());
        String reason = InstanceModel.stoppageDetailOf(cause, HohenheimViolations.reasonOf(refused));
        // The first refusal stored one or the other, as its start got further or not.
        if (Objects.equals(stored, said) || Objects.equals(stored, reason)) {
            return;
        }
        land(leases, instanceId, serverId, instanceName, true, query -> query
            .assign(InstanceModel.UPDATED_AT, Now.instant())
            .assign(InstanceModel.STOPPAGE_CAUSE, cause.id().getPath())
            .assign(InstanceModel.STOPPAGE_DETAIL, reason), () -> { });
    }

    /**
     * @return whether an ERROR's stored cause is a start that failed with its own message, which under a restart's
     *         claim is that restart's start; a refusal its host owns (switched-off firewall rules) keeps its cause, so
     *         the dashboard still folds it under the host
     */
    private static boolean startFailedByThisRestart(@Nullable HohenheimActivityAction cause) {
        return cause != null && cause.errorPhase() == HohenheimActivityAction.ErrorPhase.START
            && cause.errorCause() == HohenheimActivityAction.ErrorCause.MESSAGE;
    }

    /**
     * @return the cause verb a failed start records: its host's switched-off per-workload firewall rules when that is
     *         what refused it (the dashboard then folds the workload under its host), else the failure's own message
     */
    static @NonNull HohenheimActivityAction startFailureOf(@NonNull Throwable failure) {
        return IsolationUnenforceable.in(failure) ? HohenheimActivityAction.WORKLOAD_ISOLATION_REFUSED
            : HohenheimActivityAction.WORKLOAD_START_FAILED;
    }

    /**
     * The fenced status write behind {@link #stamp}, {@link #stampStarted} and {@link #stampError}.
     *
     * @param cause   what made the status {@code error}, stamped beside it; null for any other status
     * @param started whether the status is a start's outcome, which stamps its moment
     */
    private static void write(@NonNull HostLeases leases, int instanceId, int serverId,
                              @NonNull String status, @NonNull Object instanceName,
                              @Nullable HohenheimActivityAction cause, @Nullable String detail, boolean started) {
        land(leases, instanceId, serverId, instanceName, isOutcome(status), statusOf(status, cause, detail, started),
            () -> {
                if (cause != null) {
                    recordCause(instanceId, cause, detail);
                }
            });
    }

    /**
     * The columns every fenced status write assigns.
     *
     * AIDEV-NOTE: UPDATED_AT is assigned HERE because this is a set-based updateAll that fires no write hooks --
     * without it a CAPTURING/RESTORING stamp leaves the row's timestamp at whatever save() last wrote, and the boot
     * settle (InstanceService.recoverInterrupted) could not tell a status this process just stamped from one a dead
     * controller left behind. The process-start fence rides this column.
     * AIDEV-NOTE: an operation also CLEARS the observed kill (see InstanceModel.WORKLOAD_KILLED_AT): a deploy, stop
     * or restart replaces the container that carried it, and a kill that survives the operation is re-observed next
     * sweep.
     */
    private static @NonNull UnaryOperator<QueryBuilder<Row>> statusOf(@NonNull String status,
                                                                     @Nullable HohenheimActivityAction cause,
                                                                     @Nullable String detail, boolean started) {
        Instant now = Now.instant();
        return query -> {
            var statement = query
                .assign(InstanceModel.UPDATED_AT, now)
                .assign(InstanceModel.WORKLOAD_KILLED_AT, null);
            if (started) {
                // Started once: a restored app that waited for its database is an ordinary app from here on.
                statement = statement.assign(InstanceModel.STARTED_AT, now).assign(InstanceModel.RESTORE_WAITS, null);
            }
            return InstanceModel.withStatus(statement, status, cause, detail);
        };
    }

    /**
     * Proves the operation still owns the record on this host, writing nothing: the fence-first half of work that
     * changes other records before the record's own outcome is staged.
     *
     * @throws Violations {@code instance_fenced_out}
     */
    static void requireOwned(@NonNull HostLeases leases, int instanceId, int serverId, @NonNull Object instanceName) {
        requireMatched((int) fenced(leases, instanceId, serverId).count(), serverId, instanceName);
    }

    /**
     * A destroy's durable intent, written NOW inside its claim once its cleanup is done: the record reads
     * {@code destroying}, which tells whoever claims it next to finish the destroy ({@link #finishDestroy}) if the end
     * staged after it ({@link #stageEnd}) is dropped by a rival controller's newer claim.
     *
     * @param serverId the host the record must still be on, null for a hostless application
     * @throws Violations {@code instance_fenced_out}
     */
    static void stampDestroying(@NonNull HostLeases leases, int instanceId, @Nullable Integer serverId,
                                @NonNull Object instanceName) {
        InstanceOperationLock lock = InstanceOperationLock.of(leases);
        lock.settle(instanceId);
        requireMatched(statusOf(InstanceModel.STATUS_DESTROYING, null, null, false)
            .apply(scoped(lock.owned(instanceId), serverId)).updateAll(), serverId, instanceName);
    }

    /**
     * A destroy's END: {@code status} and then the record's soft delete as ONE outcome, proven against the fence now
     * and written through it once the destroy let go of the record, so a client that reads the record destroyed may
     * act on it at once (a delete-with-data straight after the destroy is admitted).
     *
     * AIDEV-NOTE: the soft delete must run the model's write hooks (the quota release, the grant cleanup, the trash in
     * the activity), which the fenced updateAll skips by contract, and it hides the record from every fenced write
     * after it. So the end overrides zenit's RowOutcome.write: the status and the trash land in one transaction, both
     * narrowed to the destroy's claim, so a rival controller's newer claim drops the whole end, and an operation of
     * this controller that takes the record first writes it before it stamps (and then finds no live record). A
     * dropped end is not lost: the record still reads {@code destroying} ({@link #stampDestroying}), and the rival
     * that took it writes the end itself ({@link #finishDestroy}). Stage it LAST: any fenced write after it settles it
     * early, inside the claim.
     *
     * @param serverId    the host the record must still be on, null for a hostless application
     * @param status      the status the record ends in
     * @param trash       the soft delete of the record the statement names; returns the rows it trashed
     * @param beforeWrite a test seam run where the end is written (InstanceService's beforeEndWrite)
     * @throws Violations {@code instance_fenced_out} for the proof
     */
    static void stageEnd(@NonNull HostLeases leases, int instanceId, @Nullable Integer serverId,
                         @NonNull String status, @NonNull Object instanceName,
                         @NonNull ToIntFunction<QueryBuilder<Row>> trash, @NonNull Runnable beforeWrite) {
        InstanceOperationLock lock = InstanceOperationLock.of(leases);
        Supplier<QueryBuilder<Row>> owned = lock.ownedLater(instanceId);
        requireMatched((int) scoped(owned.get(), serverId).count(), serverId, instanceName);
        UnaryOperator<QueryBuilder<Row>> stamped = statusOf(status, null, null, false);
        UnfinishedDestroys unfinished = lock.unfinished();
        lock.stageOutcome(instanceId, new ClaimedRows.RowOutcome() {

            /** Whether a write of this end failed: its retries are then UnfinishedDestroys', never this outcome's. */
            private volatile boolean handedOff;

            @Override
            public @NonNull QueryBuilder<Row> assign(@NonNull QueryBuilder<Row> statement) {
                return stamped.apply(scoped(statement, serverId));
            }

            // AIDEV-NOTE: a failed write stays pending in ClaimedRows, and every later claim of the record would
            // replay it (ClaimedRows.overtake, inside a transaction its handOver) outside the budget. So the first
            // failure is counted and refused by name, and every later write of this outcome gives itself up
            // (ABANDONED): ClaimedRows then owes it no more (inside a claimant's transaction once that commits), and
            // the record still reads destroying, which the next claim finishes as budgeted (UnfinishedDestroys).
            @Override
            public ClaimedRows.@NonNull OutcomeWrite write(@NonNull QueryBuilder<Row> assigned) {
                if (this.handedOff) {
                    return ClaimedRows.OutcomeWrite.ABANDONED;
                }
                try {
                    beforeWrite.run();
                    return ClaimedRows.OutcomeWrite.matching(
                        writeEnd(assigned, () -> scoped(owned.get(), serverId), trash));
                } catch (RuntimeException failed) {
                    this.handedOff = true;
                    unfinished.failed(instanceId, instanceName, false, failed);
                    // Thrown, never swallowed: inside a claimant's transaction what the end wrote must roll back.
                    throw unfinished.refusal(instanceId, instanceName, null);
                }
            }

            @Override
            public void lost() {
                requireMatched(0, serverId, instanceName);
            }
        });
    }

    /**
     * Finishes the destroy a record this thread's operation just claimed was left in
     * ({@link InstanceStatus#terminating}): the end the destroy staged, stopped and trashed, written now through this
     * claim. Never runs or resumes it.
     *
     * AIDEV-NOTE: the claim's own fence is the whole authority: the destroy's cleanup was done before its intent was
     * written, so nothing here needs the host's daemon, and a record another claim owns matches nothing. A failed end
     * leaves the record destroying; InstanceOperationLock spaces and bounds the retries ({@link UnfinishedDestroys}).
     *
     * @param trash       the soft delete of the record the statement names; returns the rows it trashed
     * @param beforeWrite a test seam run where the end is written, after the status and before the trash, the way a
     *                    failing write hook of the trash fails (InstanceService's beforeEndWrite)
     * @return whether this ended the record; false when it was not being destroyed
     */
    static boolean finishDestroy(@NonNull InstanceOperationLock lock, int instanceId,
                                 @NonNull ToIntFunction<QueryBuilder<Row>> trash, @NonNull Runnable beforeWrite) {
        Row record = lock.owned(instanceId).first();
        if (record == null || !InstanceModel.isTerminating(record)) {
            return false;
        }
        int ended = writeEnd(statusOf(InstanceModel.STATUS_STOPPED, null, null, false).apply(lock.owned(instanceId)),
            () -> lock.owned(instanceId), statement -> {
                beforeWrite.run();
                return trash.applyAsInt(statement);
            });
        Blast.log("INSTANCE: finished the destroy of", record.get(InstanceModel.NAME), "(" + instanceId + ")",
            ended > 0 ? "- stopped and trashed" : "- another claim took it first");
        return ended > 0;
    }

    /**
     * Records on a record left being destroyed why its end was given up on, in one transaction through the claim:
     * the stoppage {@link HohenheimActivityAction#DESTROY_UNFINISHED} with the failure's first line, then its history
     * fact. The status stays {@code destroying}.
     *
     * @param reason the failure's own words
     * @return whether it was recorded; false when the claim no longer owns the live record
     */
    static boolean stampDestroyUnfinished(@NonNull InstanceOperationLock lock, int instanceId,
                                          @NonNull String reason) {
        HohenheimActivityAction cause = HohenheimActivityAction.DESTROY_UNFINISHED;
        boolean[] stamped = {false};
        Models.get(InstanceModel.class).getResolvedDatasource().withTransaction(transaction -> {
            if (InstanceModel.withStoppage(lock.owned(instanceId), cause, reason).updateAll() > 0) {
                History.event(Models.get(InstanceModel.class), instanceId, InstanceModel.stoppageFact(cause, reason));
                stamped[0] = true;
            }
        });
        return stamped[0];
    }

    /**
     * Writes a destroy's end in one transaction: the stamped status, then the trash, both through the same claim.
     *
     * AIDEV-NOTE: inside an enclosing transaction this one JOINS it (no savepoints), so a failed trash leaves the
     * stopped status written there. The transaction is marked rollback-only before the failure propagates: a caller
     * that catches it inside its callback (a sweep's per-record catch) can never commit stopped-without-trash, which
     * would take the record out of the destroying set with its cleanup done.
     *
     * @return the rows trashed: 0 when the claim no longer owns the live record
     */
    private static int writeEnd(@NonNull QueryBuilder<Row> stamped, @NonNull Supplier<QueryBuilder<Row>> owned,
                                @NonNull ToIntFunction<QueryBuilder<Row>> trash) {
        int[] trashed = {0};
        Models.get(InstanceModel.class).getResolvedDatasource().withTransaction(transaction -> {
            try {
                if (stamped.updateAll() > 0) {
                    trashed[0] = trash.applyAsInt(owned.get());
                }
            } catch (RuntimeException failed) {
                transaction.setRollbackOnly(failed);
                throw failed;
            }
        });
        return trashed[0];
    }

    /** The statement on this host, when the record has one. */
    private static @NonNull QueryBuilder<Row> scoped(@NonNull QueryBuilder<Row> statement, @Nullable Integer serverId) {
        return serverId == null ? statement : statement.where(hostScope(serverId));
    }

    /**
     * THE reconciler's write: {@link #stamp}'s guard, assigning the status the DAEMON was
     * observed in together with the moment it answered.
     *
     * AIDEV-NOTE: separate from {@link #stamp} because the two write different claims.
     * {@code stamp} records what an OPERATION did (including {@code error}, which no
     * daemon ever reported), so folding {@code status_observed_at} into it would stamp
     * "confirmed against the host" onto statuses nothing confirmed. It also deliberately
     * leaves {@code updated_at} ALONE when the status is unchanged, so a confirmation
     * cannot look like a state transition to the boot settle's process-start clock.
     *
     * @param changed          whether the status actually moved (an unchanged one still
     *                         records the confirmation, and only that)
     * @param workloadKilledAt the {@code workload_killed_at} value this observation settles
     *                         to (the caller passes the stored value when it learned nothing)
     * @param cause            what made a changed status {@code error} (a crash nobody watched), recorded as
     *                         {@link #stampError} records it; null for any other status
     * @throws Violations {@code instance_fenced_out}
     */
    static void stampObserved(@NonNull HostLeases leases, int instanceId, int serverId,
                              @NonNull String status, boolean changed,
                              @Nullable Instant workloadKilledAt, @NonNull Object instanceName,
                              @Nullable HohenheimActivityAction cause) {
        requireCause(changed ? status : "", cause);
        Instant observed = Now.instant();
        land(leases, instanceId, serverId, instanceName, isOutcome(status), query -> {
            var statement = query
                .assign(InstanceModel.STATUS_OBSERVED_AT, observed)
                .assign(InstanceModel.WORKLOAD_KILLED_AT, workloadKilledAt);
            if (changed) {
                statement = statement.assign(InstanceModel.UPDATED_AT, observed);
            }
            return InstanceModel.withStatus(statement, status, cause, null);
        }, () -> {
            if (cause != null) {
                recordCause(instanceId, cause, null);
            }
        });
    }

    /**
     * Open a migration window: the same fenced guard as {@link #stamp}, additionally
     * recording the destination host AND the amount the window reserved on it -- the
     * settle releases that stored amount verbatim, never a recompute (see
     * {@code InstanceModel.MIGRATE_RESERVED_MB}). From here until the handoff (or a
     * settle), the record's own host remains the data authority.
     *
     * @param reservedMb what {@code InstanceCapacity.openMigrationWindow} booked
     * @throws Violations {@code instance_fenced_out}
     */
    static void stampMigrating(@NonNull HostLeases leases, int instanceId, int serverId,
                               int targetServerId, long reservedMb,
                               @NonNull Object instanceName) {
        land(leases, instanceId, serverId, instanceName, false, query -> InstanceModel.withStatus(query,
                InstanceModel.STATUS_MIGRATING, null, null)
            .assign(InstanceModel.MIGRATE_TARGET_ID, targetServerId)
            .assign(InstanceModel.MIGRATE_RESERVED_MB, (int) reservedMb), () -> { });
    }

    /**
     * Close a migration window WITHOUT moving the record: clears the destination
     * pointer and stamps {@code status} through the operation's claim (the rollback
     * half of a settle).
     *
     * The DESTINATION's capacity booking (taken when the window opened) is handed back
     * here, because the record is staying where it is -- see
     * {@link InstanceCapacity#openMigrationWindow} for why the release rides the settle
     * rather than the failure.
     *
     * @param reservedTargetServerId the host the window booked, or null when none was
     * @param cause                  what made the status {@code error}, recorded as {@link #stampError} records
     *                               it; null for any other status
     * @throws Violations {@code instance_fenced_out}
     */
    static void clearMigration(@NonNull HostLeases leases, int instanceId, int serverId,
                               @Nullable Integer reservedTargetServerId,
                               @NonNull String status,
                               @NonNull Object instanceName,
                               @Nullable HohenheimActivityAction cause) {
        requireCause(status, cause);
        // The STORED window amount, never a recompute: releasing anything else against
        // the destination is the over-release that clamps its bucket to zero.
        long booked = reservedTargetServerId == null ? 0 : InstanceCapacity.windowReservedOf(
            Models.get(InstanceModel.class).findById(instanceId));
        land(leases, instanceId, serverId, instanceName, isOutcome(status), query -> InstanceModel.withStatus(query
            .assign(InstanceModel.MIGRATE_TARGET_ID, (Object) null)
            .assign(InstanceModel.MIGRATE_RESERVED_MB, (Object) null), status, cause, null), () -> {
                if (reservedTargetServerId != null) {
                    InstanceCapacity.release(reservedTargetServerId, booked);
                }
                if (cause != null) {
                    recordCause(instanceId, cause, null);
                }
            });
    }

    /**
     * Stamps the in-flight fact of a move between servers of the cluster (InstanceModel.MOVE_TO), migrating: the same
     * fenced guard as {@link #stampMigrating}, written at once.
     *
     * @throws Violations {@code instance_fenced_out}
     */
    static void stampMovingAway(@NonNull HostLeases leases, int instanceId, int serverId, @NonNull String target,
                                @NonNull String targetName, boolean restart, @NonNull Object instanceName) {
        land(leases, instanceId, serverId, instanceName, false, query -> InstanceModel.withStatus(query,
                InstanceModel.STATUS_MIGRATING, null, null)
            .assign(InstanceModel.MOVE_TO, target)
            .assign(InstanceModel.MOVE_TO_NAME, targetName)
            .assign(InstanceModel.MOVE_RESTART, restart), () -> { });
    }

    /**
     * Ends a move between servers that left the app here: {@code status} stamped as {@link #clearMigration} stamps it,
     * the in-flight fact cleared.
     *
     * @throws Violations {@code instance_fenced_out}
     */
    static void clearMovingAway(@NonNull HostLeases leases, int instanceId, int serverId, @NonNull String status,
                                @NonNull Object instanceName) {
        land(leases, instanceId, serverId, instanceName, isOutcome(status), query -> InstanceModel.withStatus(query,
                status, null, null)
            .assign(InstanceModel.MOVE_TO, (Object) null)
            .assign(InstanceModel.MOVE_TO_NAME, (Object) null)
            .assign(InstanceModel.MOVE_RESTART, false), () -> { });
    }

    /**
     * THE ownership handoff of a cold migration: one guarded statement that repoints
     * the record at the destination host and closes the migration window. Guarded on the
     * operation's claim and the SOURCE host, so a stale holder cannot hand off a record a
     * rival already owns; the claim, and so the fence, is the record's and moves with it.
     *
     * The SOURCE's capacity booking is handed back once the statement has MATCHED, never
     * before: a handoff that loses the fence changed nothing, so it must move no charge
     * either -- the rival that owns the record answers for its ledger. The destination was
     * already booked when the window opened ({@link InstanceCapacity#openMigrationWindow}),
     * which is where the ordering argument lives. What comes back is what the source
     * actually holds -- the row's stamp, 0 for a hostless row -- and the statement
     * re-stamps CAPACITY_MB to the WINDOW's reserved amount, because from the match on
     * that is what the destination bucket carries for this row; a later release of any
     * other number is the bucket-zeroing over-release.
     *
     * AIDEV-NOTE: this is a set-based updateAll and fires NO write hooks, so
     * InstanceCapacity's rebook hook never sees a migration (and now REFUSES the
     * footprint edits that used to slip through it mid-window). Anything else this
     * statement should keep in step (an owner-side ledger, a derived counter) must
     * likewise be spelled out HERE -- reaching for save() to get hooks would trade away
     * the fence, which is the only thing stopping a stale controller from handing off a
     * record a rival already owns.
     *
     * @param settings the record's settings as it lands, null to keep them: a guest whose storage pool the
     *                 destination lacks lands with it cleared (InstancePlacement.poolOnArrival), in this same fenced
     *                 statement, since its write hooks refuse a changed pool
     * @param image    the image identity the destination's copy runs, null when it reports none: the pin is then
     *                 cleared, as the source's would name an image the destination does not have; the create on the
     *                 destination could not pin it while the record was still the source's
     *                 ({@code InstanceService.pinResolvedImage})
     * @throws Violations {@code instance_fenced_out}
     */
    static void handoff(@NonNull HostLeases leases, int instanceId, int sourceServerId,
                        int targetServerId,
                        @NonNull String status, @NonNull Object instanceName,
                        @Nullable Map<String, Object> settings, @Nullable String image) {
        requireCause(status, null);
        Row stored = Models.get(InstanceModel.class).findById(instanceId);
        long booked = InstanceCapacity.sourceBookedOf(stored);
        long reserved = InstanceCapacity.windowReservedOf(stored);
        land(leases, instanceId, sourceServerId, instanceName, isOutcome(status), query -> {
                InstanceModel.withStatus(query.assign(InstanceModel.HOST_ID, targetServerId)
                    .assign(InstanceModel.MIGRATE_TARGET_ID, (Object) null)
                    .assign(InstanceModel.MIGRATE_RESERVED_MB, (Object) null)
                    .assign(InstanceModel.CAPACITY_MB, (int) reserved)
                    .assign(InstanceModel.IMAGE_FINGERPRINT, image), status, null, null);
                return settings == null ? query : query.assign(InstanceModel.SETTINGS, settings);
            },
            () -> InstanceCapacity.release(sourceServerId, booked));
    }

    /** Whether a status is an operation's outcome: the record leaves it operable, so a client may act on it at once. */
    private static boolean isOutcome(@NonNull String status) {
        InstanceStatus member = InstanceStatus.forToken(status);
        return member != null && member.operable();
    }

    /**
     * THE landing of every guarded write. An outcome is proven against the fence now (the work after it relies on
     * that proof, as it did on the write) and written, with {@code after}, once the operation let go of the record;
     * any other write first writes a staged outcome, then lands with {@code after} now.
     *
     * AIDEV-NOTE: a staged outcome that matches nothing once the record was let go lost to a rival controller's newer
     * claim, whose state stands: it is dropped with its {@code after}, never a failure of the operation that already
     * ended. Matching nothing while still held is the fenced-out failure, as for any other write.
     *
     * @param assignments the write, onto the statement already narrowed to the record this operation owns here
     * @throws Violations {@code instance_fenced_out}, for the proof or a write while the operation holds the record
     */
    private static void land(@NonNull HostLeases leases, int instanceId, int serverId, @NonNull Object instanceName,
                             boolean outcome, @NonNull UnaryOperator<QueryBuilder<Row>> assignments,
                             @NonNull Runnable after) {
        InstanceOperationLock lock = InstanceOperationLock.of(leases);
        if (!outcome) {
            lock.settle(instanceId);
            requireMatched(assignments.apply(fenced(leases, instanceId, serverId)).updateAll(), serverId,
                instanceName);
            after.run();
            return;
        }
        requireMatched((int) fenced(leases, instanceId, serverId).count(), serverId, instanceName);
        lock.stageOutcome(instanceId, new ClaimedRows.RowOutcome() {
            @Override
            public @NonNull QueryBuilder<Row> assign(@NonNull QueryBuilder<Row> owned) {
                return assignments.apply(owned.where(hostScope(serverId)));
            }

            @Override
            public void landed() {
                after.run();
            }

            @Override
            public void lost() {
                requireMatched(0, serverId, instanceName);
            }
        });
    }

    /**
     * Refuses an {@code error} status without a cause, and a cause beside any other status: every ERROR a workload
     * holds says what caused it.
     *
     * @throws IllegalArgumentException for either mismatch
     */
    private static void requireCause(@NonNull String status, @Nullable HohenheimActivityAction cause) {
        boolean error = InstanceModel.STATUS_ERROR.equals(status);
        if (error && (cause == null || !cause.errorCause().isCause())) {
            throw new IllegalArgumentException("An error status names its cause (InstanceOperationGuard.stampError)");
        }
        if (!error && cause != null) {
            throw new IllegalArgumentException("Only an error status records a cause, not " + status);
        }
    }

    /** Records the cause on the record's history ({@link InstanceModel#stoppageFact}). */
    private static void recordCause(int instanceId, @NonNull HohenheimActivityAction cause, @Nullable String detail) {
        History.event(Models.get(InstanceModel.class), instanceId, InstanceModel.stoppageFact(cause, detail));
    }

    /**
     * THE fenced write every stamp makes: this record, through the claim this thread's operation holds on it, still on
     * this host.
     */
    private static @NonNull QueryBuilder<Row> fenced(@NonNull HostLeases leases, int instanceId, int serverId) {
        return InstanceOperationLock.of(leases).owned(instanceId).where(hostScope(serverId));
    }

    /**
     * A fenced write that matched no row lost the record: a rival operation took it over (this holder stalled past
     * its claim's TTL) or it moved off this host. That is the hard fenced-out failure; cleanup is the winner's job.
     *
     * @throws Violations {@code instance_fenced_out}
     */
    private static void requireMatched(int matched, @Nullable Integer serverId, @NonNull Object instanceName) {
        if (matched == 0) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_fenced_out")
                .withArg("name", String.valueOf(instanceName))
                .withArg("server", HostModel.nameOf(serverId)));
        }
    }

    /**
     * The record-must-still-be-on-this-host half of every guard. NULL {@code server_id} is a legal spelling of the
     * local daemon, so the local host matches both spellings; any other host matches only its own id.
     */
    private static @NonNull Criteria hostScope(int serverId) {
        if (serverId == HostModel.localHostId()) {
            return Criteria.or(
                InstanceModel.HOST_ID.isNull(),
                InstanceModel.HOST_ID.eq(serverId));
        }
        return InstanceModel.HOST_ID.eq(serverId);
    }
}
