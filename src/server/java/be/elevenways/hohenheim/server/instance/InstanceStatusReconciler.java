package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.application.AppImageFollowers;
import be.elevenways.hohenheim.server.application.ApplicationUpstreams;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.cache.Cache;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.DoomedRows;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.SystemPurpose;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Asks the RUNTIME what is actually running and corrects the stored status column, so a
 * workload that died without anyone watching stops reporting itself alive.
 *
 * AIDEV-NOTE: the defect this exists for (workspace-journey audit, defect 2). Nothing
 * else reconciles instance status: {@code InstanceConsoles.prepare} opens a supervising
 * watch ONLY for a template that declares a readiness line or a stop command, or for
 * {@code crash_policy == restart} -- and a workspace without a template that opted out
 * with crash policy {@code none} has no watch. Its status column is therefore whatever the last
 * operation stamped, forever, and the list pill and the Overview badge both render it.
 * A workspace whose start command died a minute after a successful build showed green
 * until someone pressed Deploy again. A watch ends with the process that opened it, so a sweep also gives a
 * workload it finds running the watch its start had ({@code InstanceConsoles.watchAgain}).
 *
 * It asks the DRIVER SEAM ({@code InstanceRuntime.status}), never a kind-specific probe,
 * so every kind on both runtimes is covered by construction and a new kind inherits it.
 *
 * THE ONE RULE THIS MUST NEVER BREAK: {@link ContainerState#UNREACHABLE} is not evidence.
 * "The daemon says it is gone" ({@code ABSENT}/{@code STOPPED}) and "I could not ask"
 * ({@code UNREACHABLE}, an unresolvable record, a host that will not build a client) are
 * distinct answers here exactly as they are on the enum, and only the first ever writes.
 * A network blip that downgraded every workload on a host would be a worse lie than the
 * one this class fixes.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
@BlastAutoLoad
public final class InstanceStatusReconciler {

    /** What one record's reconciliation decided. */
    public enum Verdict {

        /** The daemon answered and agreed with the record; only the timestamp moved. */
        CONFIRMED,

        /** The daemon answered, disagreed, and the record was corrected to its answer. */
        CORRECTED,

        /** A read-only observation beside an operation failure, never a correction of it. */
        OBSERVED,

        /** A start whose readiness nobody watched any more: what its guest answers says it is ready, so it runs. */
        READY,

        /** Such a start whose guest runs and says nothing of being ready: that it runs is recorded, and only that. */
        UNCONFIRMED,

        /** The daemon could not be asked: NOTHING was written on the record, and nothing is claimed about it. */
        COULD_NOT_ASK,

        /** A transitional record (in flight here, held by a rival, or mid-install). */
        SKIPPED,

        /** A record a destroy was left in ({@code destroying}): its claim wrote the destroy's end. */
        FINISHED,

        /** A capture or restore an earlier process left ({@code capturing}/{@code restoring}): settled after it. */
        SETTLED,

        /**
         * The daemon says it is down and its restart is due: NOTHING is written until its turn,
         * so the record keeps claiming its workload and a later sweep finds it again (ServerStarts).
         */
        DUE
    }

    /**
     * What one pass does with an app it decided to bring back: a sweep on a server that orders starts leaves it to that
     * order unwritten, any other sweep queues its turn at once; an app's turn corrects it and
     * brings it back on the claim the turn holds, or records why its stack kept it down.
     */
    private static final class Pass {

        /** Which servers order their starts; null on an app's turn, which defers nothing. */
        private final ServerStarts.@Nullable Orders orders;

        /** What a sweep left to its server's start order. */
        private final List<ServerStarts.Due> due = new ArrayList<>();

        /** On a turn: why the app's stack kept it down (a dependency that never came up), or null. */
        private final @Nullable RuntimeException keptDown;

        /** On a turn: the bring-back it decided, run on the turn's claim. */
        private @Nullable CrashRestart decided;

        /** The servers whose daemon this pass asked for itself, each once. */
        private final Set<Integer> asked = new HashSet<>();

        /** Those that did not answer: none of their other apps is asked in this pass, each of which waits for a timeout. */
        private final Set<Integer> silent = new HashSet<>();

        /** The servers recorded as not answering that no app of this pass has answered for yet, null until read. */
        private @Nullable Set<Integer> recordedSilent;

        private Pass(ServerStarts.@Nullable Orders orders, @Nullable RuntimeException keptDown) {
            this.orders = orders;
            this.keptDown = keptDown;
        }

        static @NonNull Pass sweep() {
            return new Pass(new ServerStarts.Orders(), null);
        }

        static @NonNull Pass turn(@Nullable RuntimeException keptDown) {
            return new Pass(null, keptDown);
        }

        /**
         * @return whether a sweep leaves this bring-back to its server's start order, written at its turn: on a server
         *         that orders starts, or one a lane of this process already holds (never asked again here)
         */
        boolean defers(int serverId, int instanceId) {
            return this.orders != null && (this.orders.of(serverId) || ServerStarts.holds(instanceId));
        }
    }

    /**
     * @param stored   the status the record carried when the sweep read it
     * @param observed the state the daemon answered with, or null when it never answered
     */
    public record Outcome(int instanceId, @NonNull Verdict verdict, @NonNull String stored,
                          ContainerState observed) {
    }

    // Positive evidence belongs to this process, host and failure only. Never persist it as a successful
    // operation or feed it to routing. A missed sweep ages it out; a negative or lost answer removes it.
    private static final Cache<String, Observation> RUNNING_AFTER_ERROR =
        new Cache<>(4096, Duration.ofMinutes(3).toMillis());

    public static final Object LOADED = new Object();

    static {
        InstanceModel.SCHEMA.addAfterSaveHook(context -> {
            Row row = context.getRow();
            if (row != null && InstanceModel.SOFT_DELETE.isTrashed(row)) {
                forgetAfterCommit(context.resolvedDatasource(), row.get(InstanceModel.ID));
            }
        });
        DoomedRows.handOver(InstanceModel.SCHEMA,
            context -> List.copyOf(context.doomedPrimaryKeys()), (context, keys) -> {
                for (Object id : keys) forgetAfterCommit(context.resolvedDatasource(), (Integer) id);
            });
    }

    private static void forgetAfterCommit(Datasource database, int id) {
        database.afterCommit(() -> Db.run(database, () -> {
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            RUNNING_AFTER_ERROR.remove(handle);
            InstanceConsoles.forgetCrashes(handle);
            RefusedRestarts.forget(id);
            SavedChanges.forget(id);
        }));
    }

    private record Observation(int host, @Nullable Instant failure, @Nullable Instant updated) {
        static @NonNull Observation of(@NonNull Row app) {
            return new Observation(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)),
                app.get(InstanceModel.STOPPAGE_AT), app.get(InstanceModel.UPDATED_AT));
        }
    }

    /** Whether a recent sweep saw this failed record's own guest running, without judging its deployment. */
    public static boolean runningAfterError(@NonNull Row app) {
        Integer id = app.get(InstanceModel.ID);
        return id != null && InstanceModel.STATUS_ERROR.equals(app.get(InstanceModel.STATUS))
            && Observation.of(app).equals(RUNNING_AFTER_ERROR.get(ControllerScope.handle(
                ControllerScope.KIND_INSTANCE, id)));
    }

    private final @NonNull InstanceService instances;

    public InstanceStatusReconciler() {
        this(new InstanceService());
    }

    public InstanceStatusReconciler(@NonNull InstanceService instances) {
        this.instances = instances;
    }

    /**
     * Observe every possible live guest and finish interrupted operations.
     *
     * AIDEV-NOTE: the isolation sweeps' list includes ERROR because the daemon may disagree. Observe it
     * without correcting it: a guest can run while its last operation really did fail. The one exception is a refused
     * automatic restart, which is settled when the guest runs and tried again while it does not (restartAgain).
     */
    private static @NonNull Criteria swept() {
        return Criteria.or(InstanceModel.STATUS.in(InstanceModel.LIVE_GUEST_STATUSES),
            InstanceModel.STATUS.in(InstanceModel.TERMINATING_STATUSES), InstanceService.interruptedStatuses());
    }

    /**
     * Reconcile every record whose status claims a live workload, and finish every destroy a record was left in; the
     * apps it decides to bring back come back in their server's order ({@link ServerStarts}).
     */
    public @NonNull List<Outcome> sweep() {
        List<Outcome> outcomes = new ArrayList<>();
        Pass pass = Pass.sweep();
        // A record another controller finished, or one deleted since, never reaches the sweep again: its count goes.
        this.instances.pruneUnfinishedDestroys();
        for (Row instance : StartNeeds.neededFirst(Models.get(InstanceModel.class).find()
                .where(swept())
                .all())) {
            Integer id = instance.get(InstanceModel.ID);
            if (id == null) {
                continue;
            }
            try {
                outcomes.add(reconcile(id, pass));
            } catch (RuntimeException failed) {
                // One bad record must never end the sweep for the rest of the estate.
                Blast.log("INSTANCE RECONCILE: could not reconcile instance", id, "-",
                    failed.getMessage());
                outcomes.add(new Outcome(id, Verdict.COULD_NOT_ASK,
                    String.valueOf((Object) instance.get(InstanceModel.STATUS)), null));
            }
        }
        ServerStarts.start(this, pass.due);
        return List.copyOf(outcomes);
    }

    /**
     * Reconcile ONE record.
     *
     * Transitional records are skipped by three independent guards, each answering a
     * different question: this controller's per-record operation lock
     * ({@link InstanceOperationLock}) for any operation we are driving right now -- the
     * correction itself runs holding that lock, so no operation can START inside it
     * either -- the install lifecycle for a template whose install step has not
     * finished, and the borrowed HOST LEASE for a rival controller's work.
     */
    public @NonNull Outcome reconcile(int instanceId) {
        Pass pass = Pass.sweep();
        Outcome outcome = reconcile(instanceId, pass);
        ServerStarts.start(this, pass.due);
        return outcome;
    }

    /**
     * An app's turn in its server's start order: observed again and, when the daemon still says it is down and it is
     * still to come back, corrected and brought back on one claim, before the next app's turn; nothing else happens
     * to a record that moved on meanwhile (an operator started or stopped it, it came up).
     *
     * @param keptDown why its stack kept it down (a dependency that never came up): its bring-back is refused in those
     *                 words, as a refused restart is
     */
    @NonNull Outcome takeTurn(int instanceId, @Nullable RuntimeException keptDown) {
        return reconcile(instanceId, Pass.turn(keptDown));
    }

    /** {@link #reconcile(int)} in {@code pass}. */
    private @NonNull Outcome reconcile(int instanceId, @NonNull Pass pass) {
        Row instance = Models.get(InstanceModel.class).find()
            .where(InstanceModel.ID.eq(instanceId))
            .first();
        if (instance == null) {
            return new Outcome(instanceId, Verdict.SKIPPED, "", null);
        }
        String stored = String.valueOf((Object) instance.get(InstanceModel.STATUS));

        // A record a destroy was left in is FINISHED, never observed or corrected: its cleanup is done and only the
        // destroy's end remains, which its claim writes (an operation still holding it is left to it, and a failed end
        // is retried only as UnfinishedDestroys spaces and bounds it).
        if (InstanceModel.isTerminating(instance)) {
            return new Outcome(instanceId, this.instances.finishTerminating(instanceId)
                ? Verdict.FINISHED : Verdict.SKIPPED, stored, null);
        }
        // A capture or restore an EARLIER process left is settled here as at boot, once no operation holds the
        // record (R18 B1: the dead process's claim outlived the boot settle by its TTL); one this process wrote is an
        // operation in flight and stays. Any other protected status (migrating) has its OWN settle. So is a start a
        // backup's capture owed the workload it stopped, whatever its status (InstanceModel.CAPTURE_RESTART).
        if (InstanceModel.STATUS_CAPTURING.equals(stored) || InstanceModel.STATUS_RESTORING.equals(stored)
                || Boolean.TRUE.equals(instance.get(InstanceModel.CAPTURE_RESTART))) {
            return new Outcome(instanceId, this.instances.settleLeftInterrupted(instance)
                ? Verdict.SETTLED : Verdict.SKIPPED, stored, null);
        }
        if (!InstanceModel.isOperable(instance)) {
            return new Outcome(instanceId, Verdict.SKIPPED, stored, null);
        }
        if (!InstanceModel.LIVE_GUEST_STATUSES.contains(stored)) {
            // A direct call or a delayed turn must never turn an operator stop into a crash.
            return new Outcome(instanceId, Verdict.SKIPPED, stored, null);
        }
        // A failed installation is settled enough to observe a surviving guest, never to start one.
        if (!InstanceOperationGuard.installed(instance) && !(InstanceModel.STATUS_ERROR.equals(stored)
                && InstanceModel.INSTALL_FAILED.equals(instance.get(InstanceModel.INSTALL_STATE)))) {
            return new Outcome(instanceId, Verdict.SKIPPED, stored, null);
        }
        int serverId = HostModel.canonicalHostId(instance.get(InstanceModel.HOST_ID));
        Outcome[] outcome = {new Outcome(instanceId, Verdict.SKIPPED, stored, null)};
        // Mid-operation in THIS process (a deploy keeps the record's PREVIOUS status while
        // the container is being replaced, and the daemon honestly disagrees): the record
        // is busy and skipped, this thread's own operation included. An idle record is
        // observed and corrected HOLDING its lock, so no deploy can start in between.
        // The host lease is BORROWED, never seized (BootSettle's contract): a host a rival
        // controller holds is that controller's to reconcile, and one taken purely to
        // look is handed straight back.
        boolean idle = this.instances.operations().runIfIdle(instanceId,
            () -> outcome[0] = underClaim(instanceId, serverId, stored, pass));
        if (!idle) {
            return new Outcome(instanceId, Verdict.SKIPPED, stored, null);
        }
        if (outcome[0].verdict() == Verdict.DUE) {
            if (pass.defers(serverId, instanceId)) {
                pass.due.add(new ServerStarts.Due(instanceId, serverId,
                    String.valueOf((Object) instance.get(InstanceModel.NAME)), instance));
            } else {
                // After releasing this claim, just like an ordered start. Recheck under the new claim:
                // a person can stop it in between, and the daemon can recover or become unreachable.
                HandlerSupport.inBackground(() -> takeTurn(instanceId, null));
            }
        }
        return outcome[0];
    }

    /** A dependent app already holds the engine's claim; recheck under its host lease just as on an ordered turn. */
    void recoverAttached(Row engine) {
        if (!InstanceOperationGuard.installed(engine)) return;
        underClaim(engine.get(InstanceModel.ID), HostModel.canonicalHostId(engine.get(InstanceModel.HOST_ID)),
            engine.get(InstanceModel.STATUS), Pass.turn(null));
    }

    private Outcome underClaim(int instanceId, int serverId, String stored, Pass pass) {
        Outcome[] outcome = {new Outcome(instanceId, Verdict.SKIPPED, stored, null)};
        boolean ran = BootSettle.underBorrowedHostLease(this.instances.leases(), serverId,
            () -> outcome[0] = observeAndCorrect(instanceId, serverId, stored, pass));
        CrashRestart decided = pass.decided;
        if (ran && decided != null) {
            // Settle the correction before the bring-back reads it, without releasing the claim between them.
            this.instances.operations().settle(instanceId);
            if (pass.keptDown != null) {
                decided.refused(this.instances, instanceId, pass.keptDown);
            } else {
                runWanted(this.instances, instanceId, decided.name(), decided);
            }
        }
        return outcome[0];
    }

    /** Ask the daemon under the held lease, then write only what it actually answered. */
    private @NonNull Outcome observeAndCorrect(int instanceId, int serverId,
                                               @NonNull String stored, @NonNull Pass pass) {
        boolean failed = InstanceModel.STATUS_ERROR.equals(stored);
        String key = ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);
        RUNNING_AFTER_ERROR.remove(key);
        if (pass.silent.contains(serverId)) {
            InstanceConsoles.sampleRecovery(instanceId, null);
            return new Outcome(instanceId, Verdict.COULD_NOT_ASK, stored, null);
        }
        InstanceService.Resolved workload;
        InstanceStatus live;
        try {
            workload = this.instances.observedWorkload(instanceId);
            live = workload == null ? new InstanceStatus(ContainerState.ABSENT, null)
                : workload.runtime().observedStatus(workload.spec(), !failed);
        } catch (RuntimeException couldNotAsk) {
            // An unresolvable record or an unaddressable host: a NAMED refusal, and it
            // says nothing whatsoever about whether the workload is running.
            InstanceConsoles.sampleRecovery(instanceId, null);
            askServer(instanceId, serverId, pass);
            return new Outcome(instanceId, Verdict.COULD_NOT_ASK, stored, null);
        }
        ContainerState state = live.state();
        if (state == ContainerState.UNREACHABLE) {
            InstanceConsoles.sampleRecovery(instanceId, null);
            askServer(instanceId, serverId, pass);
            return new Outcome(instanceId, Verdict.COULD_NOT_ASK, stored, state);
        }
        serverAnswered(serverId, pass);

        boolean starting = InstanceModel.STATUS_STARTING.equals(stored) && state == ContainerState.RUNNING;
        if (starting && InstanceConsoles.awaitsReadiness(instanceId)) {
            // The container being up is not the readiness its console is still watched for.
            return new Outcome(instanceId, Verdict.SKIPPED, stored, state);
        }
        // Asked before the record is read again: the console log and the port are more questions to its server.
        boolean ready = starting && this.instances.answersReady(instanceId, live);
        String settled = settledStatusFor(state);

        // Re-read: the daemon call is the widest window in this method, and a deploy that
        // landed inside it has already stamped the truth. Correcting over it would replace
        // a fresh outcome with a stale observation.
        Row fresh = Models.get(InstanceModel.class).find()
            .where(InstanceModel.ID.eq(instanceId))
            .first();
        if (fresh == null || !stored.equals(fresh.get(InstanceModel.STATUS))
                || HostModel.canonicalHostId(fresh.get(InstanceModel.HOST_ID)) != serverId) {
            return new Outcome(instanceId, Verdict.SKIPPED, stored, state);
        }

        if (failed) {
            boolean refusedRestart = InstanceOperationGuard.restartRefused(fresh);
            if (refusedRestart && state.confirmedDown()) {
                return restartAgain(fresh, serverId, state, pass);
            }
            if (!refusedRestart || !live.runningStill()) {
                if (live.runningStill()) {
                    RUNNING_AFTER_ERROR.set(key, Observation.of(fresh));
                }
                return new Outcome(instanceId, Verdict.OBSERVED, stored, state);
            }
            // What failed was bringing it up, and its daemon says it is up: nothing is left to doubt, unlike a
            // failed deploy, whose workload may run on what it had before.
            RefusedRestarts.forget(instanceId);
            settled = InstanceModel.STATUS_RUNNING;
        }
        if (starting) {
            return settleStart(fresh, serverId, live, ready, workload);
        }
        InstanceConsoles.sampleRecovery(instanceId, live);
        boolean changed = !settled.equals(stored);
        boolean down = changed && !InstanceModel.STATUS_RUNNING.equals(settled);
        // A correction here is CRASH-SHAPED by construction: only live claims are
        // corrected, and every operator-driven stop stamps `stopped` synchronously, so a
        // record still claiming a live workload the daemon says is gone died with nobody
        // watching. The crash policy decides what that becomes -- the SAME vocabulary the
        // console watch enforces for supervised workloads, one lane later. A guest its daemon
        // stopped by going down and left to Hohenheim to start comes back whatever its crash
        // policy, as the daemon itself would have brought it back (ServerStarts): every role
        // that ever starts again, a release candidate included, since the daemon would have
        // started it too. A guest that died by itself never answers stoppedByItsServer
        // (measured: Incus rewrites its last state to STOPPED), so a real crash meets its
        // crash policy and the flap guard below.
        boolean startsWithServer = down && this.instances.stoppedByItsServer(instanceId);
        boolean restart = down && comesBackByItself(fresh, startsWithServer);
        if (restart && pass.orders != null) {
            // Even without an order, writing STOPPED before handing over would lose the restart on a
            // controller exit and make a subsequent operator stop indistinguishable from our own write.
            return new Outcome(instanceId, Verdict.DUE, stored, state);
        }
        boolean flapping = restart && !startsWithServer && !DatabaseWaits.holds(fresh)
            && InstanceConsoles.flapExceeded(instanceId);
        if (restart && !flapping) {
            // AIDEV-NOTE: `stopped` is not written before the bring-back, as a restart does not (InstanceService.
            // restart): a controller stopped or killed in the middle of it leaves a record that still claims its
            // workload, which the next start's sweep brings back, and never one that reads as an operator's Stop.
            this.instances.leases().requireFence(serverId);
            recordCorrection(fresh, stored, settled, state, false);
            pass.decided = new CrashRestart(serverId, String.valueOf((Object) fresh.get(InstanceModel.NAME)),
                Set.of(stored), startsWithServer, false);
            return new Outcome(instanceId, Verdict.CORRECTED, stored, state);
        }
        boolean crashed = down;
        if (crashed) {
            // AIDEV-NOTE: `error`, not `stopped` -- an operator stop and an unobserved
            // death must never render as the same pill, and the crashedInstances
            // attention item reads exactly this status. The console lane can additionally
            // see the exit CODE and lets a clean exit settle to `stopped`; the driver
            // seam exposes no exit code, so this lane names what it actually knows.
            settled = InstanceModel.STATUS_ERROR;
        }
        Instant storedKill = fresh.get(InstanceModel.WORKLOAD_KILLED_AT);
        Instant killedAt = workloadKilledAt(live, storedKill);
        this.instances.leases().requireFence(serverId);
        // A crash nobody watched names itself: the daemon reports no exit code, so the cause carries none.
        HohenheimActivityAction cause = !crashed ? null
            : flapping ? HohenheimActivityAction.WORKLOAD_CRASH_LOOPED : HohenheimActivityAction.WORKLOAD_EXITED;
        InstanceOperationGuard.stampObserved(this.instances.leases(), instanceId, serverId,
            settled, changed, killedAt, String.valueOf((Object) fresh.get(InstanceModel.NAME)), cause);
        if (storedKill == null && killedAt != null) {
            Blast.log("INSTANCE RECONCILE:", fresh.get(InstanceModel.NAME),
                "runs, but the daemon reports its workload killed for out-of-memory");
        }
        if (!changed) {
            // The sweep's door of the containers that take their image from an app: a confirmed-running one still on
            // an older version than its app serves follows now (a switch's own attempt was refused or never queued).
            // The row is in hand; an error observation never reaches this branch.
            if (InstanceModel.STATUS_RUNNING.equals(stored)) {
                watchAgain(instanceId, workload);
                AppImageFollowers.followFromSweep(fresh);
                SavedChanges.swept(fresh, live);
            }
            return new Outcome(instanceId, Verdict.CONFIRMED, stored, state);
        }
        if (crashed) {
            // AIDEV-NOTE: the console lane's crash settle (InstanceConsoles) releases the
            // OBSERVED claims exactly like this, for the same reason: the daemon just said the
            // workload is not running, so its published port is free, and `error` is a
            // SERVABLE status -- a claim left behind here is an address the proxy keeps
            // forwarding to after the daemon may have handed it to somebody else. A restart
            // keeps them: its bring-back re-records the claim in place.
            PortLedger.releaseOwnerObserved(InstanceModel.MODEL_ID, instanceId);
        }
        // A CORRECTION is also a routing fact, and only a correction: this record just
        // stopped claiming a live workload, so every handler holding its address must ask
        // again ({@code InstanceModel.SERVABLE_STATUSES} is what the resolution reads). The
        // stamp above is a hook-free updateAll, so nothing else would ever notice. A mere
        // confirmation moves no address and must bump nothing.
        if (!down) {
            // Its ports went with the refusal; the addresses asked again below read them held.
            this.instances.holdPublished(instanceId, live);
            Blast.log("INSTANCE RECONCILE:", fresh.get(InstanceModel.NAME), "runs, though its automatic restart was"
                + " refused; it reads running again");
            ApplicationUpstreams.invalidateForInstance(instanceId);
            watchAgain(instanceId, workload);
            return new Outcome(instanceId, Verdict.CORRECTED, stored, state);
        }
        ApplicationUpstreams.invalidateForInstance(instanceId);
        recordCorrection(fresh, stored, settled, state, flapping);
        if (flapping) {
            InstanceConsoles.alertCrashLoop(instanceId, fresh.get(InstanceModel.NAME));
        }
        return new Outcome(instanceId, Verdict.CORRECTED, stored, state);
    }

    /**
     * Settles a start whose readiness line nobody watches for any more, its guest running: the watch lives in the
     * process that started the app and ends with it (or with a console that was lost), and nothing else flips the record.
     *
     * AIDEV-NOTE: found 2026-12-22 on daystrom: Hohenheim was replaced 24 seconds after it started bb-lobby, the line
     * came 19 seconds after the new process was there, and the app read "coming back" for hours beside a running
     * container. A guest that says nothing of being ready stays `starting`, observed: it is never read as failed, and
     * every later sweep asks it again.
     */
    private @NonNull Outcome settleStart(@NonNull Row app, int serverId, @NonNull InstanceStatus live, boolean ready,
                                         InstanceService.@Nullable Resolved workload) {
        int instanceId = app.get(InstanceModel.ID);
        InstanceConsoles.sampleRecovery(instanceId, live);
        this.instances.leases().requireFence(serverId);
        InstanceOperationGuard.stampObserved(this.instances.leases(), instanceId, serverId,
            ready ? InstanceModel.STATUS_RUNNING : InstanceModel.STATUS_STARTING, ready,
            workloadKilledAt(live, app.get(InstanceModel.WORKLOAD_KILLED_AT)),
            String.valueOf((Object) app.get(InstanceModel.NAME)), null);
        if (ready) {
            Blast.log("INSTANCE RECONCILE:", app.get(InstanceModel.NAME), "starting -> running - nobody watched its"
                + " start any more, and it answers that it is ready");
        }
        watchAgain(instanceId, workload);
        return new Outcome(instanceId, ready ? Verdict.READY : Verdict.UNCONFIRMED, InstanceModel.STATUS_STARTING,
            live.state());
    }

    /** Watches a running workload of the record itself again; an application's is its release's, judged by itself. */
    private void watchAgain(int instanceId, InstanceService.@Nullable Resolved workload) {
        if (workload != null && Integer.valueOf(instanceId).equals(workload.row().get(InstanceModel.ID))) {
            InstanceConsoles.watchAgain(workload, this.instances.leases());
        }
    }

    /**
     * Asks the server of an app that could not be asked whether its daemon answers at all, once a pass, and records one
     * that does not ({@link HostProbe}): every read of its apps then says so, instead of what they last were.
     */
    private void askServer(int instanceId, int serverId, @NonNull Pass pass) {
        if (!pass.asked.add(serverId)) {
            return;
        }
        try {
            this.instances.requireServerAnswers(instanceId);
        } catch (IOException | HostKeys.HostTrustException unanswered) {
            pass.silent.add(serverId);
            recordOnServer(serverId, name -> HostProbe.recordFailure(name, HostProbe.classify(unanswered)));
            return;
        } catch (RuntimeException unresolvable) {
            // The app's own record does not resolve, which says nothing about its server.
            return;
        }
        serverAnswered(serverId, pass);
    }

    /** Records that a server which was recorded as not answering answers again. */
    private static void serverAnswered(int serverId, @NonNull Pass pass) {
        if (pass.recordedSilent == null) {
            pass.recordedSilent = new HashSet<>();
            for (Row server : Models.get(HostModel.class).find().where(HostModel.UNANSWERED_SINCE.isNotNull()).all()) {
                pass.recordedSilent.add(server.get(HostModel.ID));
            }
        }
        if (pass.recordedSilent.remove(serverId)) {
            recordOnServer(serverId, HostProbe::recordSuccess);
        }
    }

    private static void recordOnServer(int serverId, @NonNull Consumer<String> record) {
        Row server = Models.get(HostModel.class).findById(serverId);
        if (server != null) {
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.HOST_PROBE,
                () -> record.accept(server.get(HostModel.NAME)));
        }
    }

    /**
     * Whether a workload that is down with nobody asking is to come back: its server stopped it by going down, or its
     * crash policy restarts it, and its role still starts.
     */
    private static boolean comesBackByItself(@NonNull Row app, boolean startsWithServer) {
        String role = app.get(InstanceModel.RUNTIME_ROLE);
        return startsWithServer ? InstanceModel.roleStartsAgain(role)
            : InstanceModel.CRASH_RESTART.equals(app.get(InstanceModel.CRASH_POLICY))
                && InstanceModel.roleRestartsOnCrash(role);
    }

    /**
     * An app whose automatic restart was refused and whose daemon says it is down is brought back again when that is
     * due ({@link RefusedRestarts}), on the decision its restart was made on; the record is written only by how it ends.
     *
     * AIDEV-NOTE: found 2026-12-21 on Robbedoes: a refused restart was the end of it, so two sites stayed down after
     * what refused them was gone. An operator's stop ({@code stopped}) and a tripped crash guard
     * (WORKLOAD_CRASH_LOOPED) are other records and never come here; the guard is not asked, as a refusal is no crash.
     */
    private @NonNull Outcome restartAgain(@NonNull Row app, int serverId, @NonNull ContainerState state,
                                          @NonNull Pass pass) {
        int instanceId = app.get(InstanceModel.ID);
        String stored = InstanceModel.STATUS_ERROR;
        boolean startsWithServer = this.instances.stoppedByItsServer(instanceId);
        // One refused while its database server was away is wanted whatever its crash policy says: the wait that would
        // have started it ended with the process that kept it (DatabaseWaits).
        boolean wanted = comesBackByItself(app, startsWithServer) || !StartNeeds.of(app).engines().isEmpty();
        if (!wanted || !RefusedRestarts.due(app)) {
            return new Outcome(instanceId, Verdict.OBSERVED, stored, state);
        }
        if (pass.orders != null) {
            return new Outcome(instanceId, Verdict.DUE, stored, state);
        }
        pass.decided = new CrashRestart(serverId, String.valueOf((Object) app.get(InstanceModel.NAME)),
            Set.of(stored), startsWithServer, true);
        return new Outcome(instanceId, Verdict.OBSERVED, stored, state);
    }

    /**
     * A correction is accountability, not decoration: the record just contradicted itself and the operator must be
     * able to see when, and on whose evidence.
     */
    private static void recordCorrection(@NonNull Row app, @NonNull String stored, @NonNull String settled,
                                         @NonNull ContainerState state, boolean flapping) {
        History.event(Models.get(InstanceModel.class), app.get(InstanceModel.ID), Change.fact(
            HohenheimActivityAction.RECONCILED, correctionFact(stored, settled, state, flapping)));
        Blast.log("INSTANCE RECONCILE:", app.get(InstanceModel.NAME), stored, "->", settled, "- daemon says", state);
    }

    /**
     * The body of a correction's fact, for the reader of the log only.
     *
     * AIDEV-NOTE: nothing reads this back; the stoppage a correction to ERROR causes is stamped on the record
     * (InstanceOperationGuard.stampObserved). M017 parsed the corrections stored as text before that once.
     */
    private static @NonNull Map<String, Object> correctionFact(@NonNull String stored, @NonNull String settled,
                                                               @Nullable ContainerState state, boolean flapping) {
        return Map.of(HohenheimActivityAction.FROM_KEY, stored, HohenheimActivityAction.TO_KEY, settled,
            HohenheimActivityAction.DAEMON_STATE_KEY, (state == ContainerState.ABSENT
                ? HohenheimActivityAction.ObservedWorkload.ABSENT
                : HohenheimActivityAction.ObservedWorkload.STOPPED).token(),
            HohenheimActivityAction.CRASH_LOOP_KEY, flapping);
    }

    /**
     * Redeploys one workload on the calling thread, as its crash policy's automatic restart, for a caller that starts
     * several in an order of its own (RemoteFolders.startWaiting): a refusal becomes the record's ERROR cause
     * ({@code InstanceOperationGuard.stampRestartRefused}).
     *
     * @param from the statuses the restart was decided in; a record that left them before the claim came (an operator
     *             stopped or redeployed it meanwhile) is not restarted
     */
    static void redeployHere(@NonNull InstanceService instances, int instanceId, int serverId, @NonNull String name,
                             @NonNull Set<String> from) {
        redeployInBackground(instances, instanceId, name, new CrashRestart(serverId, name, from, false, false),
            Runnable::run);
    }

    /**
     * A redeploy decided away from the record's claim: decided again under it, then run, and a refusal recorded.
     *
     * @author Jelle De Loecker
     * @since  0.10.0
     */
    public interface BackgroundRedeploy {

        /** @return what the redeploy is, for the log ("automatic restart") */
        @NonNull String what();

        /** @return the system purpose the redeploy runs detached under, or null to keep the caller's identity */
        @Nullable SystemPurpose purpose();

        /** @return whether the record, read fresh under its claim, still wants the redeploy */
        boolean stillWanted(@NonNull Row current);

        /** The redeploy itself, under the record's claim. */
        void run(@NonNull InstanceService instances, int instanceId);

        /** Records a refusal of {@link #run}, under the record's claim still. */
        void refused(@NonNull InstanceService instances, int instanceId, @NonNull RuntimeException refused);
    }

    /**
     * THE background redeploy of one record: queued on the background pool, waiting for the record's claim, decided
     * again under it from a fresh read, run, and a refusal recorded as the redeploy says.
     *
     * AIDEV-NOTE: the one home of this composition. The crash policy's restart, a hung workload's restart and a
     * container following its app's new version (AppImageFollowers) all queue here, so a record has exactly one
     * shape of background redeploy and every one of them serializes on the same claim.
     */
    public static void redeployInBackground(@NonNull InstanceService instances, int instanceId, @NonNull String name,
                                            @NonNull BackgroundRedeploy redeploy) {
        redeployInBackground(instances, instanceId, name, redeploy, HandlerSupport::inBackground);
    }

    static void redeployInBackground(@NonNull InstanceService instances, int instanceId, @NonNull String name,
                                     @NonNull BackgroundRedeploy redeploy, @NonNull Executor queue) {
        // The background pool carries the caller's datasource and identity, and a runtime stop waits for the redeploy
        // before the datasources close; a redeploy with a purpose of its own runs detached under it instead.
        queue.execute(() -> {
            SystemPurpose purpose = redeploy.purpose();
            if (purpose == null) {
                redeployUnderClaim(instances, instanceId, name, redeploy);
                return;
            }
            Datasource datasource = Db.currentOrDefault();
            ExecutionIdentity.runDetachedAsSystem(purpose, () -> HandlerSupport.inScope(datasource,
                () -> redeployUnderClaim(instances, instanceId, name, redeploy)));
        });
    }

    /** {@link #redeployInBackground}'s body on the calling thread. */
    private static void redeployUnderClaim(@NonNull InstanceService instances, int instanceId, @NonNull String name,
                                           @NonNull BackgroundRedeploy redeploy) {
        try {
            // AIDEV-NOTE: the caller may still hold this record's claim when it queues the redeploy. The new thread
            // must wait for that claim to leave, then deploy re-entrantly under its own queued claim.
            instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.QUEUE,
                () -> runWanted(instances, instanceId, name, redeploy));
        } catch (RuntimeException refused) {
            Blast.log("INSTANCE RECONCILE:", redeploy.what(), "of instance", name, "refused:", refused.getMessage());
        }
    }

    /** A redeploy on the record's claim the caller holds: decided again from a fresh read, run, a refusal recorded. */
    private static void runWanted(@NonNull InstanceService instances, int instanceId, @NonNull String name,
                                  @NonNull BackgroundRedeploy redeploy) {
        Row current = Models.get(InstanceModel.class).findById(instanceId);
        if (current == null || !redeploy.stillWanted(current)) {
            Blast.log("INSTANCE RECONCILE:", redeploy.what(), "of instance", name,
                "dropped: its status moved on while it waited");
            return;
        }
        try {
            redeploy.run(instances, instanceId);
        } catch (RuntimeException refused) {
            Blast.log("INSTANCE RECONCILE:", redeploy.what(), "of instance", name, "refused:",
                refused.getMessage());
            redeploy.refused(instances, instanceId, refused);
        }
    }

    /**
     * The restart half of {@code crash_policy = restart} for UNWATCHED workloads, and the start of a guest its server
     * stopped by going down: a deploy, its refusal the record's ERROR cause. The console watch restarts a supervised
     * crash the moment it exits, and this is the same decision taken at sweep cadence for a workload nothing was
     * watching -- which is also what brings workloads back after a host reboot (their records still claim
     * {@code running}, the daemon says gone, the correction lands here), in their server's order ({@link ServerStarts}).
     *
     * @param withServer whether its server stopped it by going down, rather than a crash
     * @param again      whether an earlier restart of the same stoppage was refused, so a refusal is no news
     */
    private record CrashRestart(int serverId, @NonNull String name, @NonNull Set<String> from, boolean withServer,
                                boolean again) implements BackgroundRedeploy {

        @Override
        public @NonNull String what() {
            return this.again ? "another try of the refused restart"
                : this.withServer ? "start after its server started" : "automatic restart";
        }

        @Override
        public @Nullable SystemPurpose purpose() {
            return null;
        }

        @Override
        public boolean stillWanted(@NonNull Row current) {
            return this.from.contains(current.get(InstanceModel.STATUS))
                && (!this.again || InstanceOperationGuard.restartRefused(current))
                && HostModel.canonicalHostId(current.get(InstanceModel.HOST_ID)) == this.serverId;
        }

        @Override
        public void run(@NonNull InstanceService instances, int instanceId) {
            // A bring-back, never a rebuild: an app whose named volumes are not moved starts the container it has.
            instances.bringUp(instanceId);
            RefusedRestarts.forget(instanceId);
        }

        @Override
        public void refused(@NonNull InstanceService instances, int instanceId, @NonNull RuntimeException refused) {
            // Under the claim still: the refusal becomes the record's ERROR cause, where the record read "Not
            // running" with no reason.
            if (this.again) {
                InstanceOperationGuard.stampRestartRefusedAgain(instances.leases(), instanceId, this.serverId,
                    this.name, refused);
                RefusedRestarts.refusedAgain(Models.get(InstanceModel.class).findById(instanceId));
                return;
            }
            InstanceOperationGuard.stampRestartRefused(instances.leases(), instanceId, this.serverId, this.name,
                this.from, refused);
        }
    }

    /**
     * The status the daemon's answer settles this record to; a start still to be found ready has its own
     * ({@link #settleStart}).
     *
     * AIDEV-NOTE: {@code ABSENT} and {@code STOPPED} both settle to {@code stopped}, the
     * same fold {@code InstanceService.settleInterrupted} makes -- the status vocabulary
     * has no "the container does not exist" member, and both answers mean the same thing
     * to every reader: nothing is serving and a deploy will bring it back. This is the
     * BASE fold; the caller overlays the crash policy on it (a correction is an
     * unobserved death, so policy none becomes {@code error} and policy restart
     * redeploys).
     */
    private static @NonNull String settledStatusFor(@NonNull ContainerState state) {
        return state == ContainerState.RUNNING ? InstanceModel.STATUS_RUNNING : InstanceModel.STATUS_STOPPED;
    }

    /**
     * The {@code workload_killed_at} value one daemon answer settles to.
     *
     * AIDEV-NOTE: the first observation's moment is KEPT while the kill persists, so the
     * column says since when. A driver that cannot say ({@code UNKNOWN} on a running
     * container) keeps whatever is stored, the same "could not ask writes nothing" rule as
     * {@link ContainerState#UNREACHABLE}; a container that is not running has no workload to
     * be killed inside it, and its corrected status speaks for it instead.
     *
     * @return the moment to store, or null for "no kill known"
     */
    private static @Nullable Instant workloadKilledAt(@NonNull InstanceStatus live,
                                                      @Nullable Instant stored) {
        if (live.state() != ContainerState.RUNNING) {
            return null;
        }
        return switch (live.liveness()) {
            case WORKLOAD_DEAD -> stored != null ? stored : Now.instant();
            case SERVING -> null;
            case UNKNOWN, RESTARTING -> stored;
        };
    }

    /**
     * Whether a record claims a live workload this controller has not judged since it started: every word it holds
     * about it was written by an earlier process, so it may name a container a reboot took away (R12/R13 P11). Its
     * reads say it is coming back until this sweep, which fires first at boot, observes it or a deploy stamps it.
     *
     * AIDEV-NOTE: {@link BootSettle#processStart}'s cross-controller caveat holds here too, harmlessly: a read is no
     * write, and the controller running the workloads' host stamps {@code status_observed_at} every sweep. A row read
     * without those columns is not judged at all (false), never said to be coming back on a guess.
     */
    public static boolean comingBack(@NonNull Row instance) {
        Object status = instance.get(InstanceModel.STATUS);
        if (!InstanceModel.STATUS_RUNNING.equals(status) && !InstanceModel.STATUS_STARTING.equals(status)) {
            return false;
        }
        if (!instance.has(InstanceModel.STATUS_OBSERVED_AT.getName())
                || !instance.has(InstanceModel.UPDATED_AT.getName())
                || !instance.has(InstanceModel.STARTED_AT.getName())) {
            return false;
        }
        for (Instant written : new Instant[] {instance.get(InstanceModel.STATUS_OBSERVED_AT),
                instance.get(InstanceModel.UPDATED_AT), instance.get(InstanceModel.STARTED_AT)}) {
            if (BootSettle.writtenByThisProcess(written)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a start was seen running after it was stamped and still is not known to be ready ({@link #settleStart}):
     * a start somebody still watches is never observed. A row read without those columns is not judged (false).
     */
    static boolean startUnconfirmed(@NonNull Row instance) {
        if (!InstanceModel.STATUS_STARTING.equals(instance.get(InstanceModel.STATUS))
                || !instance.has(InstanceModel.STATUS_OBSERVED_AT.getName())
                || !instance.has(InstanceModel.STARTED_AT.getName())) {
            return false;
        }
        Instant observed = instance.get(InstanceModel.STATUS_OBSERVED_AT);
        Instant started = instance.get(InstanceModel.STARTED_AT);
        return observed != null && (started == null || observed.isAfter(started));
    }
}
