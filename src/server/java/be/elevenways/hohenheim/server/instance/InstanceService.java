package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.backup.computers.ComputerCare;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.application.AppImageFollowers;
import be.elevenways.hohenheim.server.application.ApplicationDeploys;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.sandbox.SandboxFolders;
import be.elevenways.hohenheim.server.sandbox.SandboxKeys;
import be.elevenways.hohenheim.server.application.ApplicationUpstreams;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.cms.DeleteImpact;
import be.elevenways.hohenheim.server.database.DatabaseEnvInjection;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.PortReach;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.server.host.HostLeases;
import be.elevenways.hohenheim.server.quota.ChargedModel;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.CreatedBindingSupport;
import be.elevenways.hohenheim.server.runtime.FileStagingSupport;
import be.elevenways.hohenheim.server.runtime.FolderFirstUseSupport;
import be.elevenways.hohenheim.server.runtime.GuestGroup;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.ImageIdentitySupport;
import be.elevenways.hohenheim.server.runtime.PreDeploySupport;
import be.elevenways.hohenheim.server.runtime.VolumeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.WorkloadAttribution;
import be.elevenways.hohenheim.server.source.GitCheckout;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Objects;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Orchestrates instance records through the driver seam: deploy (create + start +
 * record-after port claim), stop, verified destroy + soft delete, and live status.
 * Refusals are thrown as {@link Violations} with named reasons so the admin surface
 * shows the operator what actually happened -- never a bare 500, never a silent
 * success.
 *
 * AIDEV-NOTE: every operation runs under the HOST LEASE (HostLeases) and every write
 * recording a runtime outcome is CONDITIONAL ON THE FENCE (stampGuarded): a stale
 * controller's write matches zero rows, zero rows is a hard failure, and the loser
 * ABORTS without touching the ledger -- parking claims on the fenced-out path would
 * park the WINNER's fresh rows. The daemon still obeys a stale controller (nothing
 * we mint changes that); what the fence guarantees is that a stale controller's
 * operation cannot STICK -- the database refuses the outcome and the winner's next
 * deploy reconciles the daemon through the owner labels (removeIfOwnedBy).
 *
 * AIDEV-NOTE: power accountability lives HERE, in the one funnel, not on the surfaces.
 * Two reasons, both structural. First, the outcome write is {@code stampGuarded}, a
 * set-based updateAll that fires NO model hooks -- so nothing is recorded unless it is
 * recorded explicitly (the same trap {@link InstanceMigrations#recordMigration} and
 * {@link InstanceSnapshots#recordRestore} document: a {@code Change} declares what a write
 * records, and a write that is no recorded save has nothing to declare it on). Second, until
 * 2026-08-08 only the automation API recorded power actions, so the SAME operation was
 * audited over /api/v1 and silent from the admin panel and from /manage -- an audit
 * trail with a hole in it, read by operators as complete. Recording in the service
 * means every caller inherits it: panel row action, API, schedule chain, release
 * engine, crash restart. WHICH surface it was stays answerable through the activity
 * row's own {@code origin} column (web/api/system), which is why the API lane no
 * longer carries a second, hand-written row of its own.
 */
public final class InstanceService {

    /** Publications bind loopback (DockerInstanceRuntime.HOST_BIND_ADDRESS's ledger spelling). */
    private static final String BIND_ADDRESS = "127.0.0.1";

    /** How long a computer that could not hold its folders' groups is given to stop again. */
    private static final int GUEST_GROUPS_STOP_SECONDS = 10;

    /** The trigger a deploy records when its caller names none. */
    public static final String DEFAULT_DEPLOY_REASON = DeployTrigger.SYSTEM.word();

    /**
     * Run one runtime operation holding the record's operation lock; re-entrant on the
     * same thread, and a second operation on the same record is REFUSED while one runs.
     *
     * AIDEV-NOTE: this was an in-flight SET, and a set is not a lock: a second deploy ran
     * beside the first (two create() calls replacing each other's container), and the
     * first one's finally cleared the mark while the second still ran. The reconciler
     * question the set used to answer ("is anybody mid-operation on the record?") is now
     * {@link InstanceOperationLock#runIfIdle}, asked through the same claim.
     *
     * AIDEV-NOTE: the reconciler still needs that question, for the transitional story: a
     * deploy is not marked by any status -- the record keeps its PREVIOUS status until the
     * fenced stamp at the very end -- so between {@code create} and that stamp the daemon
     * legitimately disagrees with a record that says {@code running}. The host LEASE cannot
     * answer it: {@code HostLeases.requireFence} acquires on miss and then holds for the
     * process lifetime, so "we hold host X" means "no RIVAL drives X", never "we are idle on
     * X". The record's claim answers it for every controller at once.
     *
     * AIDEV-NOTE: the upstream invalidation lives HERE, at the one funnel deploy, stop and
     * destroy all pass through, rather than in each kind's lane. Only the release engine
     * used to invalidate, so a site exposing a WORKSPACE or a DOCKER CONTAINER (both kinds
     * declare supportsSiteUpstream, neither bumps any generation) froze its resolved address
     * at route-build time: routes built while the workload was down answered 503 forever,
     * and -- worse -- a loopback publication's host port is EPHEMERAL, so after a restart the
     * site kept forwarding to a number the daemon may already have handed to somebody else's
     * container. One placement covers every kind, including the ones added later.
     *
     * It runs in a finally, and on the INNER scopes of a nested operation too, because a
     * failed or partial operation moves the address exactly as a settled one does -- a
     * refused stop parks the claims, and the next resolution must see that.
     *
     * @throws Violations {@code instance_operation_in_progress} when another operation holds
     *         the record
     */
    private <T> T operation(int instanceId, @NonNull Supplier<T> body) {
        return operation(instanceId, body, false);
    }

    private <T> T operation(int instanceId, @NonNull Supplier<T> body, boolean stored) {
        try {
            return stored
                ? this.operations.exclusiveStored(instanceId, InstanceOperationLock.Contention.REFUSE, body)
                : this.operations.exclusive(instanceId, InstanceOperationLock.Contention.REFUSE, body);
        } finally {
            ApplicationUpstreams.invalidateForInstance(instanceId);
        }
    }

    private final HostLeases leases;

    /** The per-record operation locks of this controller identity. */
    private final InstanceOperationLock operations;

    /** Test seam: runs between the daemon operations and the fenced outcome write. */
    private final Runnable beforeOutcomeWrite;

    /** Test seam: runs as a destroy's staged end is written, once the destroy let go of the record. */
    private final Runnable beforeEndWrite;

    /** Told how far a deploy's long daemon work is (an imported machine's upload); silent unless a run asks. */
    private @NonNull ProgressSink progress = ProgressSink.SILENT;

    public InstanceService() {
        this(HostLeases.production(), () -> {});
    }

    /**
     * Test seam: a rival controller is an InstanceService over a rival {@link HostLeases};
     * the pause hook is the injectable SIGSTOP between daemon work and the outcome write.
     */
    public InstanceService(@NonNull HostLeases leases, @NonNull Runnable beforeOutcomeWrite) {
        this(leases, beforeOutcomeWrite, () -> {});
    }

    /**
     * Test seam: {@code beforeEndWrite} runs where a destroy's late end is written, after its release: the window a
     * rival controller's claim can take the record in.
     */
    public InstanceService(@NonNull HostLeases leases, @NonNull Runnable beforeOutcomeWrite,
                           @NonNull Runnable beforeEndWrite) {
        this.leases = leases;
        this.operations = InstanceOperationLock.of(leases);
        this.beforeOutcomeWrite = beforeOutcomeWrite;
        this.beforeEndWrite = beforeEndWrite;
    }

    /** @return this service, telling {@code progress} how far its deploys' long daemon work is */
    public @NonNull InstanceService reportingTo(@NonNull ProgressSink progress) {
        this.progress = progress;
        return this;
    }

    /**
     * How a deploy lane brings a workload up: the one fact on which an app whose named volumes are not moved yet
     * ({@link ContainerVolumeMoves}) is refused or started.
     *
     * AIDEV-NOTE: R14 U2, U3 (2026-12-02): such an app runs only on the container that holds its named volumes, which
     * only a move makes anew. A start of it (a power start or restart, an automatic restart after a crash or a reboot)
     * starts that container as the build before the folders left it; a lane that makes the workload anew is refused
     * before anything changes. Any other app is deployed the same way either way.
     */
    public enum Bring {

        /**
         * Up with its settings as they are now, made anew from the image its container has ({@link #imageAtHand}). An
         * unmoved app's own container is started; refused, before anything stops, when it is gone.
         */
        START,

        /** Made anew from its spec, its declared image included: refused for an unmoved app before anything changes. */
        RENEW,

        /**
         * Up in the container it has, never on a new build, a pull or its source: an app that went down by itself, and
         * one a backup's capture stopped for its snapshot (InstanceBackups). Made otherwise than declared, it is made
         * again from the image it has ({@link #standing}); gone, or on a runtime that cannot tell how it was made, it
         * is made anew as {@link #RENEW} makes it. An unmoved app is brought up as {@link #START} brings it.
         */
        RESUME
    }

    /**
     * THE deploy verb, and the one place a kind decides what deploying it MEANS.
     *
     * AIDEV-NOTE: three lanes, chosen here and nowhere else. A release-managed record
     * converges a release; a workspace that DECLARES a repository deploys its SOURCE
     * (checkout + build + restart, {@link WorkspaceBuilds}); everything else is the plain
     * workload half. The fold lives on the service rather than on the surfaces because
     * the row action, the automation API, the schedule chain and the crash restart all
     * reach it -- a surface that had to know which verb its kind wanted is how the
     * workspace's git deploy ended up reachable ONLY from a forge webhook.
     *
     * @throws Violations naming the failure; the record is stamped {@code error}
     */
    public @NonNull InstanceStatus deploy(int instanceId) {
        return deploy(instanceId, DeployTrigger.SYSTEM);
    }

    /**
     * {@link #deploy(int)} with the trigger that asked for it.
     *
     * AIDEV-NOTE: a MEMBER, never a word. The trigger decides whether this deploy may
     * start a workload an operator stopped ({@link DeployStartPolicy}), and while it
     * travelled as a free-form string every surface was one typo away from buying the
     * permissive classification. The word survives only where the deploy is RECORDED.
     */
    public @NonNull InstanceStatus deploy(int instanceId, @NonNull DeployTrigger trigger) {
        return deployTelling(instanceId, trigger).status();
    }

    /**
     * What one deploy did: the status it left, and why nothing changed when it changed nothing.
     *
     * @param unchanged the words saying nothing changed (a release-managed app whose serving release already runs its
     *                  source and settings, left running); null for a deploy that deployed or started something
     */
    public record Deployed(@NonNull InstanceStatus status, @Nullable Microcopy unchanged) {
    }

    /**
     * {@link #deploy(int, DeployTrigger)}, answering whether it changed anything: what a deploy run tells its caller.
     *
     * AIDEV-NOTE: only a release-managed app can be left as it was: its converge reuses the serving release when the
     * source and settings are the same (ApplicationReleases.convergeLocked). Every other kind's Deploy makes its
     * container anew and starts it, the redeploy the person asked for, so it never says "nothing changed" (S1).
     */
    public @NonNull Deployed deployTelling(int instanceId, @NonNull DeployTrigger trigger) {
        // Before the claim on purpose: a move starting after this check holds the claim (MoveWork.waitsOut).
        if (MoveWork.waitsOut(liveRow(instanceId), trigger)) {
            return new Deployed(liveStatus(instanceId), null);
        }
        return operation(instanceId, () -> deployNow(instanceId, trigger, Bring.RENEW));
    }

    /**
     * THE start verb of every surface's power start: {@link #deploy(int, DeployTrigger)}, except that a workspace
     * deploying its source comes back up with the checkout it already has.
     *
     * AIDEV-NOTE: found 2026-11-24 on the rehearsal host. A start of a stopped source workspace ran the whole source
     * deploy: its bring-up started the container for the checkout, the build then failed, and power start answered
     * that failure over a workspace that was running. A start is not a deploy: once the workspace ran, its files are in
     * its home and only Deploy fetches and builds new ones. A workspace that never ran still deploys its source on its
     * first start; when that fails, the container brought up for the checkout is taken down again, so the answer and
     * the record agree.
     *
     * @throws Violations naming why it did not start; the workspace is then left down
     */
    public @NonNull InstanceStatus start(int instanceId, @NonNull DeployTrigger trigger) {
        // The system's own start of an app in a move waits it out, before the claim the move holds is asked.
        if (MoveWork.waitsOut(liveRow(instanceId), trigger)) {
            return liveStatus(instanceId);
        }
        return operation(instanceId, () -> {
            Row row = liveRow(instanceId);
            // An app in a move starts only as that move's step (the landing's first start).
            MoveWork.require(row);
            if (!WorkspaceBuilds.deploysSource(row)) {
                return deployNow(instanceId, trigger, Bring.START).status();
            }
            if (!deploysSourceFirst(row)) {
                admitDeploy(instanceId, trigger, Bring.START);
                return deployWorkloadNow(instanceId, trigger, null, Halt.NONE, Bring.START);
            }
            try {
                return deployNow(instanceId, trigger, Bring.START).status();
            } catch (RuntimeException failed) {
                if (liveStatus(instanceId).state() == ContainerState.RUNNING) {
                    stop(instanceId);
                }
                throw failed;
            }
        });
    }

    /** @return whether the record is a workspace that never ran, whose first bring-up deploys its source */
    private static boolean deploysSourceFirst(@Nullable Row row) {
        return row != null && InstanceModel.STATUS_CREATED.equals(row.get(InstanceModel.STATUS))
            && WorkspaceBuilds.deploysSource(row);
    }

    /**
     * THE automatic bring-back of a workload that stopped with nobody asking (a crash, a reboot): the container it has,
     * on the system's trigger ({@link Bring#RESUME}).
     *
     * AIDEV-NOTE: found 2026-12-21 on Robbedoes: it was a deploy, so two sites whose runtime image had a new version
     * that could not be built stayed down, their own containers standing beside it. What a site ran a minute ago needs
     * no build, no pull and no source. An application itself is never brought up here: its release is.
     *
     * AIDEV-NOTE: only this start waits for the app's database servers ({@link DatabaseWaits}), once they were
     * started: nobody watches it, so an app that exits for a database still recovering stayed down.
     *
     * @throws Violations naming why it did not come back
     */
    public @NonNull InstanceStatus bringUp(int instanceId) {
        return operation(instanceId, () -> {
            if (releaseManaged(instanceId)) {
                return deployNow(instanceId, DeployTrigger.SYSTEM, Bring.START).status();
            }
            admitDeploy(instanceId, DeployTrigger.SYSTEM, Bring.RESUME);
            DatabaseWaits.requireServing(instanceId);
            return deployWorkloadNow(instanceId, DeployTrigger.SYSTEM, null, Halt.NONE, Bring.RESUME);
        });
    }

    /** {@link Bring#RESUME} on the system's trigger, after every gate a start asks; the caller holds the lock. */
    private @NonNull InstanceStatus resumeNow(int instanceId) {
        admitDeploy(instanceId, DeployTrigger.SYSTEM, Bring.RESUME);
        return deployWorkloadNow(instanceId, DeployTrigger.SYSTEM, null, Halt.NONE, Bring.RESUME);
    }

    /**
     * THE start of a workload a backup's capture stopped for its snapshot: the container it was stopped in, as it was
     * ({@link Bring#RESUME}), after every gate a start asks; never a new build, nor a new container while the one it
     * has is made as declared.
     *
     * AIDEV-NOTE: found 2026-12-17 on Daystrom (BG2d): the capture's start was a deploy, which made the container
     * anew; an app with kept folders on Btrfs then stood still 17 s for a snapshot of an instant, 6 s of it the remake.
     *
     * @throws Violations naming why it did not start; the record is stamped {@code error}
     */
    public @NonNull InstanceStatus startCaptured(int instanceId) {
        return operation(instanceId, () -> resumeNow(instanceId));
    }

    /**
     * THE deploy admission every lane asks before it spends anything: the power gate and
     * the databases-ready guard, thrown as the same named Violations on every surface.
     *
     * AIDEV-NOTE: public because the application layer is a deploy lane of its own that
     * surfaces reach WITHOUT this service (the automation API, the forge webhook, the
     * rollback verb): ApplicationDeploys and ReleaseEngine.rollback ask it, so none of
     * them is a wider door than the HTML lane's power check. Asked on the CALLER's thread
     * -- the power half reads the request's tenant identity, which a background thread
     * does not carry (off-conduit work is operator/system work and passes, see
     * HohenheimAccess.requireOperationCapability).
     *
     * @throws Violations {@code instance_not_permitted} or {@code database_not_ready}
     */
    public static void requireDeployAdmitted(int instanceId) {
        // The ONE power gate: a tenant-originated call must hold power; operator and system
        // work (crash restarts, schedule chains, installs) runs outside a request and passes.
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.POWER);
        // Every lane assembles its environment through DatabaseEnvInjection, which
        // fail-softs: a database that is still provisioning (or failed) would drop its
        // whole variable family and the workload would boot without credentials looking
        // healthy.
        InstanceDatabaseLinks.requireReady(instanceId);
        // A device of its server the app holds and the server no longer has refuses the start, naming it, before
        // anything is stopped or made (a gone USB device is optional and refuses nothing).
        InstanceDevices.requirePresent(instanceId);
    }

    /** {@link #deploy(int, DeployTrigger)}'s body, bringing it up as {@code bring} says; the caller holds the lock. */
    private @NonNull Deployed deployNow(int instanceId, @NonNull DeployTrigger trigger, @NonNull Bring bring) {
        // Above the fold, so all three lanes and every surface -- row action, automation
        // API, schedule chain -- answer the same way.
        admitDeploy(instanceId, trigger, bring);
        // A release-managed record owns no container: deploying it means checking the
        // source out and converging a RELEASE. The branch is here, after the gate and
        // before any driver work, so every existing power surface deploys an application
        // with nothing wired at the call site.
        if (releaseManaged(instanceId)) {
            ApplicationReleases.Release release = ApplicationDeploys.deploy(instanceId, null, null, trigger);
            // A new release refused while the prior one kept serving is a deploy that did not happen: said so,
            // never answered as the status of the release that still serves.
            if (release.refused() != null) throw release.refused();
            return new Deployed(release.status(), release.unchanged());
        }
        // The workspace's own fold, on exactly the same terms: WorkspaceBuilds stays THE
        // mechanism and brings the workload up through deployWorkload below, so this is a
        // branch and never a second deploy path.
        Row row = liveRow(instanceId);
        if (WorkspaceBuilds.deploysSource(row)) {
            return new Deployed(new WorkspaceBuilds(this).deploy(instanceId, null, null, trigger).status(), null);
        }
        if (row != null && bring == Bring.RENEW) {
            RuntimeImages.requireDeployable(row);
        }
        return new Deployed(deployWorkloadNow(instanceId, trigger, null, Halt.NONE, bring), null);
    }

    /**
     * The admission every deploy of {@link #deploy} and {@link #restart} asks first, then whether an app whose named
     * volumes are not moved can be brought up as {@code bring} says, and only then the databases it needs up: a refused
     * one starts nothing (R14).
     */
    private void admitDeploy(int instanceId, @NonNull DeployTrigger trigger, @NonNull Bring bring) {
        requireDeployAdmitted(instanceId);
        Row row = liveRow(instanceId);
        if (row != null && InstanceModel.INSTALL_FAILED.equals(row.get(InstanceModel.INSTALL_STATE))) {
            InstanceOperationGuard.requireInstalled(row);
        }
        if (row != null && ContainerVolumeMoves.unmoved(row)) {
            Resolved resolved = resolve(instanceId);
            switch (bring) {
                case RENEW -> ContainerVolumeMoves.requireMoved(resolved.handler(), instanceId, resolved.settings());
                case START, RESUME -> ContainerVolumeMoves.existingToStart(resolved);
            }
        }
        startAttachedDatabases(instanceId, trigger);
    }

    /**
     * Brings up each attached database's serving workload the daemon reports down, so this deploy's environment
     * carries its credentials.
     *
     * AIDEV-NOTE: found 2026-11-16 on Robbedoes. After a host reboot the crash restarts ran side by side and every app
     * was deployed before its database's container existed: DatabaseEnvInjection skipped the family
     * (container_not_running), and the Node apps waited forever on an undefined DATABASE_URL behind a 503. The check
     * runs under the database's own claim, so a database its own restart already brought up is left alone, and the
     * trigger and the engine's own restart policy decide whether to start it. Only a deliberate request can lift
     * an explicit stop or suspension. The start
     * runs as declared system work (a tenant holds no power over a shared engine, and starting what its app needs is
     * the installation's convergence), and a start that fails leaves the deploy as it was before: the injection reports
     * the database as unresolved. Which engines those are is {@link StartNeeds}'s answer, the one a server's ordered
     * start reads too.
     */
    private void startAttachedDatabases(int instanceId, @NonNull DeployTrigger trigger) {
        Row instance = liveRow(instanceId);
        if (instance == null) {
            return;
        }
        for (int servingId : StartNeeds.of(instance).engines()) {
            try {
                this.operations.exclusive(servingId, InstanceOperationLock.Contention.QUEUE, () -> {
                    ContainerState state = observedStatus(servingId, false).state();
                    Row current = liveRow(servingId);
                    if (!state.confirmedDown() || current == null
                            || DeployStartPolicy.declineToStartStored(trigger, current, current) != null) {
                        return;
                    }
                    String stored = current.get(InstanceModel.STATUS);
                    if (!trigger.pressedByPerson() && (InstanceModel.STATUS_STOPPED.equals(stored)
                            || InstanceModel.STATUS_ERROR.equals(stored)
                            || InstanceModel.restartWithheldOf(current) != HohenheimActivityAction.RestartWithheld.NONE)) {
                        return;
                    }
                    ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.DATABASE_START, () -> {
                        if (!trigger.pressedByPerson() && (InstanceModel.STATUS_RUNNING.equals(stored)
                                || InstanceModel.STATUS_STARTING.equals(stored))) {
                            // This may be the first observer of the death. Take the engine's turn here,
                            // before injecting credentials, rather than starting it behind the sweep's back.
                            new InstanceStatusReconciler(this).recoverAttached(current);
                        } else {
                            start(servingId, trigger);
                        }
                    });
                });
            } catch (RuntimeException failed) {
                Blast.log("INSTANCE: could not start database workload", servingId, "before instance", instanceId,
                    "-", failed.getMessage());
            }
        }
    }

    @FunctionalInterface
    public interface RestoreVolumes {
        void restore(@NonNull Resolved resolved) throws IOException;
    }

    /** Restore into the created, stopped workload inside the ordinary fenced deployment. */
    public @NonNull InstanceStatus deployRestored(int instanceId,
                                                  @NonNull RestoreVolumes restoreVolumes) {
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.CONFIG);
        return operation(instanceId,
            () -> deployWorkloadNow(instanceId, DeployTrigger.SYSTEM, restoreVolumes, Halt.NONE, Bring.RENEW));
    }

    /**
     * Run a command once in a one-shot container of a release that is created but not deployed, under the release's
     * operation lock: its own spec with the command replaced, its variables in the environment, every link network
     * the release joins joined before start under no alias of the release ({@link WorkloadLinks#joinBeforeStart}).
     *
     * @param argv      the command split on whitespace, never substituted
     * @param timeoutMs the time limit; the one-shot is force-removed when it passes
     * @return the outcome, a timed-out run included
     * @throws Violations {@code release_pre_deploy_unavailable} on a driver without one-shots,
     *         {@code instance_deploy_failed} when the daemon refuses or cannot be reached
     */
    public PreDeploySupport.@NonNull Outcome runPreDeploy(int instanceId, @NonNull List<String> argv,
                                                         long timeoutMs, int tailLines) {
        return operation(instanceId, () -> {
            HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.POWER);
            Resolved resolved = resolve(instanceId);
            resolved.requireImage();
            if (!(resolved.runtime() instanceof PreDeploySupport support)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("release_pre_deploy_unavailable"));
            }
            this.leases.requireFence(resolved.serverId());
            RemoteFolders.requireThere(instanceId);
            Map<String, String> env = new LinkedHashMap<>(resolved.spec().env());
            env.putAll(resolved.variables());
            try {
                // The volume directories the one-shot binds must exist before its create, as for the workload's own.
                prepareHost(resolved, instanceId, true);
                return support.runPreDeploy(resolved.spec(), argv, env, timeoutMs, tailLines,
                    oneShot -> WorkloadLinks.joinBeforeStart(resolved, instanceId, oneShot, false));
            } catch (IOException failed) {
                throw DeployFailure.refusal(resolved.row(), failed);
            }
        });
    }

    /**
     * Ends the one-shot of {@link #runPreDeploy} a stopped Hohenheim left running for this release.
     *
     * @throws IllegalStateException when its server could not establish it gone, so it may still write
     */
    public void endPreDeploy(int instanceId) {
        Resolved resolved = resolve(instanceId);
        if (resolved.runtime() instanceof PreDeploySupport support) {
            try {
                support.endPreDeploy(resolved.spec());
            } catch (IOException unestablished) {
                throw new IllegalStateException("the command before each deploy of " + resolved.spec().handle()
                    + " may still run: " + unestablished.getMessage(), unestablished);
            }
        }
    }

    /**
     * The kind's host preparation ({@link InstanceKindHandler#prepareForDeploy}), then the first use of each folder it
     * names never filled: the files the workload's image ships at its path, as Docker fills a new named volume, and the
     * fill recorded on the volume.
     *
     * AIDEV-NOTE: the first use is a RECORDED fact (InstanceVolumeModel.FILLED_AT), never read off a folder that is
     * empty or was "made just now" (R9: a folder volume_set made before the deploy was never filled, so a plain image
     * app got neither the image's files nor its user's ownership). A folder emptied on purpose after its first use
     * stays empty; a move or a restore ({@code firstUse} false) lays nothing under the files it carries and records the
     * fill. A fill is recorded as begun (InstanceVolumeModel.FILL_BEGAN_AT) before its first byte: a folder found
     * holding files with no fill begun is its owner's and is recorded as filled with nothing laid in, while one whose
     * fill began and never completed is emptied and filled again. A first use that fails records no fill.
     *
     * @throws IOException when the driver could not lay the image's files in
     */
    static void prepareHost(@NonNull Resolved resolved, int instanceId, boolean firstUse) throws IOException {
        prepareImage(resolved, instanceId, words -> { });
        prepareFolders(resolved, instanceId, resolved.spec(), firstUse);
    }

    /**
     * The image the kind builds on the host itself, made present there ({@link InstanceKindHandler#prepareImage}).
     *
     * @param said hears what is being built and what was, while the workload it is for may still run
     * @return false for an image Hohenheim does not build, which the runtime fetches
     */
    static boolean prepareImage(@NonNull Resolved resolved, int instanceId, @NonNull Consumer<Microcopy> said) {
        return resolved.handler().prepareImage(instanceId, HostModel.nameOf(resolved.serverId()),
            resolved.settings(), said);
    }

    /** Says on the run this service reports to what its bring-up does now. */
    private void say(@NonNull Microcopy words) {
        this.progress.reportProgressMessage(HohenheimViolations.textOf(words));
    }

    /** {@link #prepareHost} without the image: a new folder takes its first files from {@code spec}'s. */
    private static void prepareFolders(@NonNull Resolved resolved, int instanceId, @NonNull InstanceSpec spec,
                                       boolean firstUse) throws IOException {
        String serverName = HostModel.nameOf(resolved.serverId());
        Map<String, String> unfilled = resolved.handler().prepareForDeploy(instanceId, serverName,
            resolved.settings());
        if (unfilled.isEmpty()) {
            return;
        }
        if (!firstUse) {
            InstanceVolumes.markFilled(instanceId, unfilled.keySet());
            return;
        }
        if (!(resolved.runtime() instanceof FolderFirstUseSupport support)) {
            throw new IOException("The runtime of '" + resolved.spec().handle()
                + "' cannot give a new folder the files its image ships");
        }
        Map<String, String> nameAt = new LinkedHashMap<>();
        unfilled.forEach((name, path) -> nameAt.put(path, name));
        Set<String> begun = InstanceVolumes.fillsBegun(instanceId);
        List<String> unfinished = new ArrayList<>();
        unfilled.forEach((name, path) -> {
            if (begun.contains(name)) unfinished.add(path);
        });
        Set<String> filled = support.fillFirstUse(spec, unfilled.values(), unfinished,
            new FolderFirstUseSupport.FillRecord() {
                @Override
                public void began(@NonNull String containerPath) {
                    InstanceVolumes.markFillBegun(instanceId, nameAt.get(containerPath), true);
                }

                @Override
                public void emptied(@NonNull String containerPath) {
                    InstanceVolumes.markFillBegun(instanceId, nameAt.get(containerPath), false);
                }
            });
        List<String> names = new ArrayList<>();
        filled.forEach(path -> names.add(nameAt.get(path)));
        // The image's own directory laid at a path takes its owner with it: a folder whose declaration names an owner
        // is given back to it before the workload first runs on it.
        InstanceVolumes.ownDeclaredAfterFill(instanceId, serverName, names);
        InstanceVolumes.markFilled(instanceId, names);
    }

    /**
     * Create (replacing only an own leftover container) and start the instance's
     * workload, then record the observed published port in the ledger (record-after:
     * the OwnerLabels landed at create, so a crash inside the window stays attributable).
     *
     * AIDEV-NOTE: the WORKLOAD half of {@link #deploy}, with none of its kind folds. A
     * source-deploying kind calls THIS to bring its container up and back, which is what
     * keeps {@code deploy -> WorkspaceBuilds.deploy -> restart -> deploy} from being a
     * cycle. It asks the power gate itself so no in-package caller can be a wider door.
     *
     * @throws Violations naming the failure; the record is stamped {@code error}
     */
    @NonNull InstanceStatus deployWorkload(int instanceId) {
        return operation(instanceId,
            () -> deployWorkloadNow(instanceId, DeployTrigger.SYSTEM, null, Halt.NONE, Bring.RENEW));
    }

    /** Whether, and after what, a bring-up halts the workload that runs. */
    private enum Halt {

        /** Not asked for: the create replaces what runs. Only a container started again as it is, is halted first. */
        NONE,

        /**
         * Once all it is made from is at hand: the restart of a record that owns its container, which never writes
         * {@code stopped}.
         */
        WHEN_READY,

        /** As {@link #WHEN_READY}, its caller having made its image present ({@link #prepareImage}) already. */
        IMAGE_READY
    }

    /**
     * {@link #deployWorkload}'s body; the operation lock is the wrapper's job.
     *
     * @param halt  whether the workload that runs is halted between what can be made ready and the create
     * @param bring whether an app whose named volumes are not moved starts the container it has or is refused
     */
    private @NonNull InstanceStatus deployWorkloadNow(int instanceId,
                                                      @NonNull DeployTrigger trigger,
                                                      @Nullable RestoreVolumes restoreVolumes,
                                                      @NonNull Halt halt, @NonNull Bring bring) {
        return Objects.requireNonNull(deployWorkloadNow(instanceId, trigger, restoreVolumes, halt, bring, null));
    }

    /** Recovery admits only the owned running workload, never a build, create or replacement. */
    boolean restartRunning(int instanceId, @NonNull Predicate<InstanceStatus> admitHalt) {
        return operation(instanceId, () -> {
            Row row = liveRow(instanceId);
            if (row == null || InstanceKinds.isReleaseManaged(row.get(InstanceModel.KIND))
                    || MoveWork.waitsOut(row, DeployTrigger.SYSTEM)) return false;
            requireDeployAdmitted(instanceId);
            return deployWorkloadNow(instanceId, DeployTrigger.SYSTEM, null, Halt.WHEN_READY, Bring.START, admitHalt)
                != null;
        });
    }

    private @Nullable InstanceStatus deployWorkloadNow(int instanceId, @NonNull DeployTrigger trigger,
                                                       @Nullable RestoreVolumes restoreVolumes, @NonNull Halt halt,
                                                       @NonNull Bring bring,
                                                       @Nullable Predicate<InstanceStatus> admitHalt) {
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.POWER);
        // Read BEFORE resolve derives the environment (InstanceDatabaseLinks.credentialGenerations says why), and
        // recorded on the attachments once the workload is up: what its health compares a password change against.
        Map<Integer, Integer> credentials = InstanceDatabaseLinks.credentialGenerations(instanceId);
        Resolved resolved = resolve(instanceId);
        resolved.requireImage();
        // The trigger policy for every kind that owns a container directly -- a preview
        // refreshed by a push is the lane that reaches here on a third party's trigger.
        // The STORED status is the evidence: it is what an operator's stop wrote, and a
        // record nobody ever deployed is `created`, never `stopped`.
        Microcopy declined =
            DeployStartPolicy.declineToStartStored(trigger, resolved.row(), resolved.row());
        if (declined != null) {
            throw Violations.ofForm(declined);
        }
        // Settle-then-refuse: a start under a live capture/restore corrupts the very
        // data those operations exist to protect; a start before the template's install
        // step completed runs the workload on half-written data.
        InstanceOperationGuard.requireOperable(resolved.row());
        InstanceOperationGuard.requireInstalled(resolved.row());
        // Asked again on the workload half, for the same reason the power gate is: an
        // in-package caller (restart, a source build's bring-up) must not be a wider door.
        InstanceDatabaseLinks.requireReady(instanceId);
        this.leases.requireFence(resolved.serverId());
        // The predicate (and the reasoning behind it) lives on OwnedInstances.isPlacementGated,
        // so the instance overview can explain this refusal by asking the SAME question.
        if (OwnedInstances.isPlacementGated(resolved.handler(), resolved.row())) {
            HostAdmission.requireInstancePlacement(resolved.serverId(),
                resolved.handler().isolation(),
                resolved.row().get(InstanceModel.QUOTA_BUCKET));
        }
        // An app that uses a folder on another machine never starts on its empty mount point: the folder is mounted now,
        // or the start is refused in words, before anything is stopped (RemoteFolders). So is one whose own data, or a
        // database server's it needs, is not at its place (AreaData).
        try {
            RemoteFolders.requireThere(instanceId, restoreVolumes != null);
        } catch (Violations away) {
            // The press is kept as the wish to run: the record waits as one whose restart was refused, which the
            // place's return starts (RemoteFolders.startWaiting) and a stop in the meantime ends.
            Object stored = resolved.row().get(InstanceModel.STATUS);
            if (restoreVolumes == null && (InstanceModel.STATUS_STOPPED.equals(stored)
                    || InstanceModel.STATUS_CREATED.equals(stored))) {
                stampGuardedError(resolved, HohenheimActivityAction.WORKLOAD_RESTART_REFUSED, away.getMessage());
            }
            throw away;
        }
        // An app whose named volumes are not moved: made anew it is refused, started it starts the container it has,
        // and one whose container is gone is refused; each decided here, before anything is stopped (R14 U2, U3).
        InstanceStatus existing = switch (bring) {
            case RENEW -> {
                ContainerVolumeMoves.requireMoved(resolved.handler(), instanceId, resolved.settings());
                yield null;
            }
            case START -> ContainerVolumeMoves.existingToStart(resolved);
            case RESUME -> resumable(resolved);
        };
        InstanceSpec held = null;
        if (admitHalt != null) {
            InstanceSpec heldSpec = PortPublications.heldSpec(resolved, instanceId);
            InstanceStatus running = resolved.runtime().observedStatus(heldSpec, true);
            if (!running.running() || !admitHalt.test(running)) return null;
            // A guest whose definition drifted is still restarted, made anew as declared (the bring-up's own path),
            // never skipped in silence.
            boolean drifted;
            try {
                drifted = !madeOtherwise(resolved, heldSpec).isEmpty();
                // Made again from the image it has, so an image that cannot be made never leaves it halted.
                if (drifted) existing = running;
            } catch (IOException unknown) {
                drifted = true;
            }
            if (drifted) {
                Blast.log("INSTANCE: restart of", heldSpec.handle(), "finds it made otherwise than declared;"
                    + " it is made again");
            } else {
                held = heldSpec;
            }
        }
        // What the workload's claims are before this deploy claims its spec's ports: a failure while the former
        // workload still runs gives back exactly what the attempt changed (PortPublications.undoAttempt).
        Map<Integer, String> claimsBefore = PortPublications.claimsBefore(instanceId);
        InstanceConsoles.Watch watch = null;
        boolean started = false;
        // Whether this deploy made the container, so its environment is the one resolved now.
        boolean made = false;
        // Whether the workload this one replaces was let go of: until then it runs watched, as it was.
        boolean letGo = false;
        try {
            // AIDEV-NOTE: found 2026-12-28 on Robbedoes: a restart stopped a live site and only then built its runtime
            // image, two minutes it was down for. All that can be made ready is ready before the halt below, and one
            // that fails leaves the workload running; the time away is the halt, the create and the start alone.
            Ready ready = held != null || existing != null ? new Ready(resolved.spec().image(), existing, null)
                : ready(resolved, instanceId, bring, halt, restoreVolumes == null);
            existing = ready.standing();
            // Pre-allocation honesty: a UDP/public/fixed-port publication claims its host
            // port in the ledger BEFORE the container exists; record-after specs pass unchanged.
            InstanceSpec spec = held != null ? held
                : PortPublications.ensureClaimed(resolved, instanceId).withImage(ready.image());
            // A restart's stop half. A container of its own that runs is halted too: started again, it runs anew as a
            // deploy would have made it.
            if (halt != Halt.NONE || (existing != null && existing.running())) {
                say(HohenheimMicrocopy.INSTANCE.of("bring_stopping")
                    .withArg("name", InstanceModel.nameOf(resolved.row())));
                haltForRestart(resolved, instanceId, held == null);
                say(HohenheimMicrocopy.INSTANCE.of("bring_starting")
                    .withArg("name", InstanceModel.nameOf(resolved.row())));
            }
            // A previous run's console session (if any) watches a container this
            // deploy is about to replace, and a shell's process lives in it: end both
            // before the daemon work starts.
            letGo = true;
            InstanceConsoles.closeSession(instanceId);
            InstanceShell.closeSessionsOf(instanceId, InstanceShell.EndReason.WORKLOAD_ENDED);
            String handle;
            if (held != null) {
                handle = held.handle();
                if (resolved.runtime().observedStatus(held, false).state() != ContainerState.STOPPED) {
                    throw new IOException("Cannot confirm ownership of the halted workload");
                }
            } else {
                Prepared prepared = existing == null
                    ? madeAnew(resolved, instanceId, spec, bring)
                    : standing(resolved, instanceId, spec);
                handle = prepared.handle();
                made = prepared.made();
                if (ready.noImage() != null) {
                    tellWithoutNewImage(instanceId, ready.noImage());
                }
            }
            if (restoreVolumes != null) {
                restoreVolumes.restore(resolved);
            }
            // The console attaches BETWEEN create and start (docker run's own order),
            // so a readiness line printed in the first instant cannot be missed.
            watch = InstanceConsoles.prepare(resolved, instanceId, this.leases);
            // A port this start claimed may still be held by the container it replaces, a moment after its exit.
            PortPublications.startOnClaims(resolved.runtime(), handle, spec);
            settleGuestGroups(resolved, instanceId, handle);
            InstanceStatus status = held == null ? resolved.runtime().status(handle)
                : resolved.runtime().observedStatus(held, true);
            if (held != null && !status.runningStill()) {
                throw new IOException("Cannot confirm that the owned workload restarted");
            }
            // Assert the DAEMON's binding against the declaration BEFORE any outcome
            // write: a mismatch (wrong bind address, wrong pre-allocated number) stops
            // the workload and refuses the deploy -- never a success report over a bind
            // nothing declared.
            try {
                PortPublications.verifyPublished(resolved, spec, status);
            } catch (PortPublications.PublicationMismatch unpublished) {
                throw InstanceConsoles.endedOr(unpublished, resolved, instanceId, status);
            }
            // The template's DECLARED readiness, for the two kinds that can only be
            // answered once the workload is up and its host port is known. console_line
            // is the console hub's and was already armed above.
            InstanceReadiness.await(resolved.row(), status,
                PublishedPortProbe.forHost(resolved.serverId()));
            this.beforeOutcomeWrite.run();
            // The fence gate comes BEFORE any ledger write: a stale controller that
            // reached the ledger first would delete the winner's fresh port claim.
            // With a readiness matcher the stamp is STARTING; the matcher's own
            // fenced write flips it to RUNNING when the line is observed. The stamp also
            // records the start's moment on the record.
            InstanceOperationGuard.stampStarted(this.leases, instanceId, resolved.serverId(),
                watch != null ? watch.initialStatus() : InstanceModel.STATUS_RUNNING,
                String.valueOf((Object) resolved.row().get(InstanceModel.NAME)));
            started = true;
            InstanceConsoles.started(instanceId);
            AccessRepairs.appStarted(resolved.row());
            recordObservedPorts(resolved, instanceId, spec, status);
            if (watch != null) {
                InstanceConsoles.arm(watch, instanceId);
            }
            // The published port is fresh (loopback publications are ephemeral), so any
            // generated SRV rows riding this proxy re-reconcile now.
            GameDomains.afterInstanceDeploy(instanceId);
            // A container started as it was carries the credentials it was made with: only a made one stamps them.
            if (made) InstanceDatabaseLinks.stampDeployed(credentials);
            recordPower(instanceId, HohenheimActivityAction.DEPLOYED, resolved);
            return status;
        } catch (IOException e) {
            if (letGo) {
                InstanceConsoles.closeSession(instanceId);
            }
            throw failedDeploy(resolved, instanceId, e, claimsBefore, bring);
        } catch (Violations | DomainRefusal refused) {
            // stampGuarded (fenced out) or the console's own named refusal: never
            // leave a console session attached to a deploy this controller lost.
            if (letGo) {
                InstanceConsoles.closeSession(instanceId);
            }
            throw refused;
        } catch (RuntimeException failed) {
            // A failure Hohenheim recognises before the start was stamped is a failed deploy in its own words (the
            // hardening policy's refusal); any other is left as it was thrown, as a controller that died there leaves
            // it, and the run it ends says it is unknown (DeployFailure.inRun).
            if (started || DeployFailure.of(failed) == DeployFailure.UNKNOWN) {
                throw failed;
            }
            if (letGo) {
                InstanceConsoles.closeSession(instanceId);
            }
            throw failedDeploy(resolved, instanceId, failed, claimsBefore, bring);
        }
    }

    /**
     * Records every record-after publication's observed port in the ledger.
     *
     * AIDEV-NOTE: in ONE call: the ledger supersedes whatever observed claims the owner held that are not in the set,
     * so a call per publication kept only the last one.
     */
    private static void recordObservedPorts(@NonNull Resolved resolved, int instanceId, @NonNull InstanceSpec spec,
                                            @NonNull InstanceStatus status) {
        Map<Integer, String> observedPorts = new LinkedHashMap<>();
        for (var publication : spec.publications()) {
            if (publication.requiresPreallocation()) {
                // A pre-allocated claim already exists (written before create);
                // re-recording it here would rewrite the row without its mode and
                // turn the stable reservation back into an ephemeral one.
                continue;
            }
            var observed = spec.publications().size() == 1
                ? (status.publishedPorts().isEmpty()
                    ? null : status.publishedPorts().get(0))
                : status.publishedFor(publication.containerPort(), publication.protocol());
            if (observed != null) {
                observedPorts.put(observed.hostPort(), publication.name());
            }
        }
        if (!observedPorts.isEmpty()) {
            PortLedger.recordObservedNamed(resolved.serverId(), BIND_ADDRESS, observedPorts,
                "tcp", InstanceModel.MODEL_ID, instanceId);
        }
    }

    /**
     * Holds again the host ports a workload publishes that was found running after its refused start let them go: a
     * parked claim it serves is held, a port its daemon picked is recorded.
     */
    void holdPublished(int instanceId, @NonNull InstanceStatus running) {
        Resolved resolved = resolve(instanceId);
        Map<Integer, String> held = new LinkedHashMap<>();
        PortPublications.claimsBefore(instanceId).keySet()
            .forEach(claim -> held.put(claim, PortAllocationModel.STATUS_HELD));
        PortPublications.undoAttempt(resolved, instanceId, held, running);
        recordObservedPorts(resolved, instanceId, PortPublications.heldSpec(resolved, instanceId), running);
    }

    /**
     * A container ready to start.
     *
     * @param made whether this start made it, so its environment is the one resolved now
     */
    private record Prepared(@NonNull String handle, boolean made) {
    }

    /**
     * What a workload is brought up from, at hand on its server while the one it replaces may still run.
     *
     * @param image    the image its container is made of
     * @param standing the container it has, which is started instead of a new one; null when it is made anew
     * @param noImage  why the image it asked for could not be had, so that {@code standing} is started; null when it is
     */
    private record Ready(@NonNull String image, @Nullable InstanceStatus standing, @Nullable Exception noImage) {
    }

    /**
     * Makes ready all a workload made anew needs that can be made while the one it replaces runs: its image, then its
     * host prepared (volume directories with their quota and ownership), because a bind whose source does not exist is
     * silently created root-owned by the daemon.
     *
     * @param firstUse whether a folder never filled takes the image's files; a restore's folders take its own only
     */
    private @NonNull Ready ready(@NonNull Resolved resolved, int instanceId, @NonNull Bring bring, @NonNull Halt halt,
                                 boolean firstUse) throws IOException {
        String image;
        try {
            image = imageAtHand(resolved, instanceId, bring, halt);
        } catch (IOException | RuntimeException noImage) {
            InstanceStatus stands = standsWithoutImage(resolved, bring, noImage);
            if (stands == null) {
                throw noImage;
            }
            return new Ready(resolved.spec().image(), stands, noImage);
        }
        prepareFolders(resolved, instanceId, resolved.spec().withImage(image), firstUse);
        return new Ready(image, null, null);
    }

    /**
     * The image a workload is made anew from, held by its server: for a {@link Bring#START} the one its container has,
     * else the declared one, built there when Hohenheim builds it; one its runtime fetches is fetched by the create,
     * and before that only where the workload is halted first.
     *
     * AIDEV-NOTE: THE rule of an app's image: its deploy takes a changed or newer one; its start and its restart keep
     * the one it has, and say so where another waits. So do an application's release, a system container and a machine,
     * and so does {@link Bring#RESUME}. A container that takes its image from an app is deployed by that app's
     * releases: every bring-up of it takes what that app serves (AppImageFollowers).
     */
    private @NonNull String imageAtHand(@NonNull Resolved resolved, int instanceId, @NonNull Bring bring,
                                        @NonNull Halt halt) throws IOException {
        String declared = resolved.spec().image();
        if (bring == Bring.START && resolved.row().get(InstanceModel.IMAGE_APP_ID) == null
                && resolved.runtime() instanceof ImageIdentitySupport support) {
            String own = support.ownImage(resolved.spec());
            if (own != null) {
                if (!own.equals(declared)) {
                    OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("container_kept_its_image"));
                }
                return own;
            }
        }
        boolean built = halt == Halt.IMAGE_READY || prepareImage(resolved, instanceId, this::say);
        if (!built && halt != Halt.NONE) {
            resolved.runtime().fetchImage(resolved.spec());
        }
        return declared;
    }

    /**
     * The stopped container a start falls back to when its image cannot be had, on the image it has.
     *
     * AIDEV-NOTE: a {@link Bring#RENEW} asked for the new image and stays refused, and so does any bring-up of a
     * workload that runs: it runs on as it was, never halted for a start of the same container.
     *
     * @return its status; null where it has none or it runs, or {@code failure} is no want of an image
     */
    private static @Nullable InstanceStatus standsWithoutImage(@NonNull Resolved resolved, @NonNull Bring bring,
                                                               @NonNull Exception failure) {
        boolean noImage = !(failure instanceof IOException)
            || DeployFailure.of(failure) == DeployFailure.IMAGE_UNAVAILABLE;
        InstanceStatus stands = noImage && bring == Bring.START ? resumable(resolved) : null;
        return stands == null || stands.running() ? null : stands;
    }

    /** Tells the caller of a start which image was not taken up, and why. */
    private static void tellWithoutNewImage(int instanceId, @NonNull Exception noImage) {
        Blast.log("INSTANCE: the image of instance", instanceId, "could not be had; its own container is started -",
            noImage.getMessage());
        OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("container_started_without_new_image")
            .withArg("reason", HohenheimViolations.reasonOf(noImage)));
    }

    /**
     * The workload's container made anew from {@code spec}, all it needs made ready ({@link #ready}). The image is
     * asked for before the old container is replaced, so a start whose image its create cannot fetch still has that.
     */
    private @NonNull Prepared madeAnew(@NonNull Resolved resolved, int instanceId, @NonNull InstanceSpec spec,
                                       @NonNull Bring bring) throws IOException {
        try {
            return new Prepared(createPrepared(resolved, instanceId, spec), true);
        } catch (IOException refused) {
            InstanceStatus stands = standsWithoutImage(resolved, bring, refused);
            if (stands == null) {
                throw refused;
            }
            Prepared prepared = standing(resolved, instanceId, spec);
            tellWithoutNewImage(instanceId, refused);
            return prepared;
        }
    }

    /**
     * The container the workload has, ready to start without its image being made or fetched: as it is, or, made
     * otherwise than it is declared now ({@link #startsOtherwise}), made again from the image it has.
     *
     * @throws IOException when its daemon could not tell how it was made, or refused what it is given
     */
    private @NonNull Prepared standing(@NonNull Resolved resolved, int instanceId, @NonNull InstanceSpec spec)
            throws IOException {
        List<Microcopy> otherwise = startsOtherwise(resolved, instanceId, spec);
        if (!otherwise.isEmpty()) {
            return new Prepared(remakeAsDeclared(resolved, instanceId, spec, otherwise), true);
        }
        // A folder taken away that it does not mount is let go of, as a create lets it go.
        SharedFolders.settleTakenAway(instanceId);
        furnish(resolved, instanceId, spec);
        return new Prepared(resolved.spec().handle(), false);
    }

    /**
     * The container a start without its image starts: an unmoved app's as {@link Bring#START} finds it, any other's
     * when its daemon says it stands and its runtime can tell how it was made (CreatedBindingSupport), so that
     * {@link #startsOtherwise} judges it; a runtime that cannot tell has it made anew.
     *
     * AIDEV-NOTE: absence of evidence is no evidence: a runtime that cannot read how its container was made would be
     * judged made as declared, and one made with a host port left to the daemon then came up on another port
     * (found 2026-12-17 in ApplicationBackupRecoveryTest's wrapping runtime).
     *
     * @return its status, null when it is made anew (gone, unjudgeable, or its daemon did not answer)
     */
    private static @Nullable InstanceStatus resumable(@NonNull Resolved resolved) {
        if (ContainerVolumeMoves.unmoved(resolved.row())) {
            return ContainerVolumeMoves.existingToStart(resolved);
        }
        if (!(resolved.runtime() instanceof CreatedBindingSupport)) {
            return null;
        }
        InstanceStatus live;
        try {
            live = resolved.liveStatus();
        } catch (RuntimeException unanswered) {
            Blast.log("INSTANCE: the container of instance", resolved.row().get(InstanceModel.ID),
                "cannot be started as it is: its daemon did not say its state -", unanswered.getMessage());
            return null;
        }
        return switch (live.state()) {
            case STOPPED, RUNNING -> live;
            case ABSENT, UNREACHABLE -> {
                Blast.log("INSTANCE: the container of instance", resolved.row().get(InstanceModel.ID),
                    "cannot be started as it is: it reads", live.state());
                yield null;
            }
        };
    }

    /**
     * Settles a deploy that failed before its start was stamped: a workload that still runs (the one it had, which a
     * failure before the create left as it was, or one the failure left started) keeps {@code running}, and the port
     * claims the attempt changed are settled to what it publishes (PortPublications.undoAttempt); any other record is
     * stamped {@code error} with the failure's words and its port claims released. The refusal in those words is what
     * the deploy answers either way.
     *
     * AIDEV-NOTE: the status says what runs, and the failed deploy is said by the run it ends (DeployFailure.inRun).
     * Stamping {@code error} over a container that ran on its former image told an operator the app was down while
     * it served (W3, 2026-12-07): the Docker driver asks for the image before it removes the old container, and an
     * Incus converge leaves the guest running.
     *
     * AIDEV-NOTE: a deploy that fails while this process stops says nothing about the workload, so its record and its
     * claims stay as they were and the next start's sweep asks its daemon. On Robbedoes (2026-12-21) a restart cut off
     * by an update of Hohenheim left a site {@code error} for a night. A refused restart that is tried again and fails
     * is told by its caller (InstanceOperationGuard.stampRestartRefusedAgain).
     *
     * @param claimsBefore the claims before the attempt (PortPublications.claimsBefore); null where the attempt claimed
     *                     nothing its caller has not settled already
     */
    private @NonNull Violations failedDeploy(@NonNull Resolved resolved, int instanceId, @NonNull Exception failure,
                                             @Nullable Map<Integer, String> claimsBefore, @NonNull Bring bring) {
        Violations refused = DeployFailure.refusal(resolved.row(), failure);
        InstanceStatus still = runningStill(resolved);
        if (still != null) {
            // The claims it serves stay held; the ones the attempt added for the spec it did not reach are released.
            if (claimsBefore != null) {
                PortPublications.undoAttempt(resolved, instanceId, claimsBefore, still);
            }
            // A second failed attempt is not proof that the previous failure was resolved.
            if (!InstanceModel.STATUS_ERROR.equals(resolved.row().get(InstanceModel.STATUS))) {
                stampGuarded(resolved, InstanceModel.STATUS_RUNNING);
            }
            return refused;
        }
        InstanceConsoles.closeSession(instanceId);
        if (ServerStarts.stopping()) {
            return refused;
        }
        if (bring == Bring.RESUME && InstanceOperationGuard.restartRefused(resolved.row())) {
            PortLedger.releaseOwner(InstanceModel.MODEL_ID, instanceId);
            return refused;
        }
        // Fence first, ledger second: a fenced-out loser must not park the
        // winner's claims. Whatever the previous deploy held is unverifiable
        // for a still-fenced controller: park, never delete.
        // The host's own lines (an emulator's) go to the stored detail only, which an operator alone reads.
        String hostLines = DeployFailure.hostLinesOf(failure);
        String reason = HohenheimViolations.reasonOf(refused);
        stampGuardedError(resolved, InstanceOperationGuard.startFailureOf(failure),
            hostLines == null ? reason : reason + "\n" + hostLines);
        if (DeployFailure.of(failure) == DeployFailure.MACHINE_DID_NOT_START) {
            // Its own log says why it is down in the refusal's words: the emulator printed nothing its owner sees.
            InstanceConsoles.keepRefusal(resolved, instanceId, reason);
        }
        PortLedger.releaseOwner(InstanceModel.MODEL_ID, instanceId);
        return refused;
    }

    /**
     * AIDEV-NOTE: running means serving: a container its daemon restarts in a loop reads running between its exits
     * (Docker's State.Running is true while State.Restarting is; measured on daystrom 2026-12-07), so a workload whose
     * liveness says restarting or dead does not run still, and its failed deploy reads {@code error}.
     *
     * @return the record's workload status where its daemon says it runs and serves; null where it does not, or does
     *         not answer
     */
    private static @Nullable InstanceStatus runningStill(@NonNull Resolved resolved) {
        try {
            InstanceStatus status = resolved.runtime().observedStatus(resolved.spec(), true);
            return status.runningStill() ? status : null;
        } catch (RuntimeException unanswered) {
            return null;
        }
    }

    /**
     * Gives a computer that just started the groups of the folders it writes in (SharedFolders.guestGroupsOf), so its
     * users run with them; a guest that cannot hold them is stopped again, never left running half set up.
     *
     * @throws IOException the refusal in its DeployFailure words, the guest stopped
     */
    private static void settleGuestGroups(@NonNull Resolved resolved, int instanceId, @NonNull String handle)
            throws IOException {
        List<GuestGroup> groups = SharedFolders.guestGroupsOf(instanceId);
        if (groups == null) {
            return;
        }
        try {
            resolved.runtime().settleGuestGroups(handle, groups);
        } catch (IOException refused) {
            try {
                resolved.runtime().stop(handle, GUEST_GROUPS_STOP_SECONDS);
            } catch (IOException | RuntimeException stopping) {
                refused.addSuppressed(stopping);
            }
            throw refused;
        }
    }

    /**
     * THE container a workload is made as, for every lane that makes one to run: the deploy, and a failed volume move
     * bringing its app back. Created from {@code spec}, whose host ports are claimed
     * ({@link PortPublications#ensureClaimed}), with its devices and config files, its link networks joined by the
     * pre-start hooks; not started.
     *
     * @return the container's handle
     */
    @NonNull String createPrepared(@NonNull Resolved resolved, int instanceId, @NonNull InstanceSpec declared)
            throws IOException {
        // Where the server's apps come back in order, the daemon is told in the create itself to leave their start to
        // Hohenheim, so no write after it can fail and leave a made guest with the daemon's own start (ServerStarts).
        // Its cards on networks of one's own are read from its member rows at every create, each network written to
        // its machine first, so a change of them takes at the next start (OwnNetworks).
        // A guest using a folder on another machine, or on a file system mounted on its own, is left to Hohenheim's
        // start too, which waits for that folder.
        InstanceSpec spec = declared.withControllerStarts(ServerStarts.ordersStarts(resolved.serverId())
                || SharedFolders.usesFolderThatMayBeAway(instanceId))
            .withNetworkCards(OwnNetworks.cardsFor(instanceId));
        // The run this create replaces keeps its last output where the Console tab and a log read of a missing
        // container find it: a crashed run's log is never lost to its redeploy (F52). Best effort: a write that fails
        // is logged there and never fails this deploy, whose run has no step to say it in from here (S2).
        InstanceConsoles.keepReplacedOutput(resolved, instanceId);
        // What a tier still needs of the container this create replaces is taken before it is touched.
        InstancePreStartHooks.beforeReplace(resolved, instanceId);
        String handle = resolved.runtime().create(spec, this.progress);
        // The workload is made with the app's uses as they are now: a folder taken away while the last one ran is
        // let go of here, as this one no longer mounts it (SharedFolders).
        SharedFolders.settleTakenAway(instanceId);
        // Pin honesty, recorded from DAEMON truth right after create: the resolved image identity behind the mutable
        // alias is what the record answers with, and what an absent-workload recreate resolves from.
        pinResolvedImage(resolved, spec);
        furnish(resolved, instanceId, spec);
        return handle;
    }

    /**
     * What a container gets between its create and every start of it, made now or before: its devices, its config and
     * secret files as they are now, its link networks with their policy, and who may reach it.
     *
     * AIDEV-NOTE: a server's restart takes the kernel's rules with it, and an app's program may have removed the secret
     * file it read at its last start, so a container started as it is needs all of this as a new one does. The rules of
     * the workload's own network are the runtime's to write at each start (DockerInstanceRuntime.start).
     */
    private void furnish(@NonNull Resolved resolved, int instanceId, @NonNull InstanceSpec spec) throws IOException {
        // Desired devices reconcile BEFORE start: a recreated workload comes back with its disks and NICs, never
        // silently without them.
        new InstanceDevices(this).reconcile(resolved, instanceId);
        stageConfigFiles(resolved, instanceId, false);
        stageSecretFiles(resolved, instanceId);
        // Recreating the container drops every non-primary network: the owning tiers re-establish their link networks
        // here, BEFORE start, with their policy enforced -- a workload must never serve without its links. Every
        // registered hook, in declared weight order; each gates itself.
        InstancePreStartHooks.run(resolved, instanceId);
        // Who may reach it is in the kernel before anything forwards a port to it (PortReach): a move's destination,
        // a restore and a deploy alike.
        PortReach.apply(resolved, instanceId, spec);
    }

    /**
     * Makes the workload's container again from {@code spec} as {@link #createPrepared} makes it and starts it, its
     * published ports checked against the daemon's: an app an operation took down runs again as it ran.
     *
     * @throws IOException when the daemon refused the create or the start
     */
    void bringBack(@NonNull Resolved resolved, int instanceId, @NonNull InstanceSpec spec) throws IOException {
        String handle = createPrepared(resolved, instanceId, spec);
        PortPublications.startOnClaims(resolved.runtime(), handle, spec);
        PortPublications.verifyPublished(resolved, spec, resolved.runtime().status(handle));
    }

    /** Why a container is made again: it was made on other host ports than its claims. */
    public static final Microcopy MADE_AGAIN_PORTS = HohenheimMicrocopy.INSTANCE.of("container_made_again");

    /** Why a container is made again: a shared folder was given, changed or taken away since it was made. */
    public static final Microcopy MADE_AGAIN_FOLDERS = HohenheimMicrocopy.INSTANCE.of("container_made_again_folders");

    /** Why a container is made again: its app became or stopped being a network's way out since it was made. */
    public static final Microcopy MADE_AGAIN_GATEWAY = HohenheimMicrocopy.INSTANCE.of("container_made_again_gateway");

    /** Why a container is made again: a device of its server was given, taken back or made to compute since. */
    public static final Microcopy MADE_AGAIN_DEVICES = HohenheimMicrocopy.INSTANCE.of("container_made_again_devices");

    /** Why a container is made again at its start: its networks are others than it was made on, or are gone. */
    private static final Microcopy MADE_AGAIN_NETWORKS =
        HohenheimMicrocopy.INSTANCE.of("container_made_again_networks");

    /** Why a container is made again at its start: its memory, swap, cpu or process limit changed since it was made. */
    private static final Microcopy MADE_AGAIN_LIMITS = HohenheimMicrocopy.INSTANCE.of("container_made_again_limits");

    /** Why a container is made again at its start: a value of its environment, a database's password among them. */
    private static final Microcopy MADE_AGAIN_ENVIRONMENT =
        HohenheimMicrocopy.INSTANCE.of("container_made_again_environment");

    /**
     * {@link #madeOtherwise}, with what a start alone asks: a running workload waits with these for its next start.
     *
     * AIDEV-NOTE: a limit is compared, never written into the standing container: Docker reads a 0 in an update as "no
     * change", so a limit that was taken away could not be. The image and the hardening it was made with are not
     * asked: both take a deploy. A variable that was taken away is not seen either, as the container cannot tell it
     * from one its image sets, nor from a database's that does not answer now. An unmoved app is asked madeOtherwise
     * alone: its own container is what holds it on its named volumes until its move (R14 U3).
     *
     * @return empty when the container can be started as it is
     */
    private static @NonNull List<Microcopy> startsOtherwise(@NonNull Resolved resolved, int instanceId,
                                                            @NonNull InstanceSpec spec) throws IOException {
        List<Microcopy> otherwise = madeOtherwise(resolved, spec);
        if (resolved.runtime() instanceof CreatedBindingSupport created
                && !ContainerVolumeMoves.unmoved(resolved.row())) {
            // Reading its cards writes each network of one's own to its machine, whose rules a restart took too.
            if (!created.createdOnNetworks(spec.withNetworkCards(OwnNetworks.cardsFor(instanceId)))) {
                otherwise.add(MADE_AGAIN_NETWORKS);
            }
            if (!created.createdWithLimits(spec)) {
                otherwise.add(MADE_AGAIN_LIMITS);
            }
            if (!created.createdWithEnvironment(spec)) {
                otherwise.add(MADE_AGAIN_ENVIRONMENT);
            }
        }
        return otherwise;
    }

    /**
     * {@link #madeOtherwise} of an instance's container, its host ports as it holds them now: what a caller deciding
     * whether it may be left running as it is reads.
     *
     * @return the words of each difference, among {@link #MADE_AGAIN_PORTS}, {@link #MADE_AGAIN_FOLDERS},
     *         {@link #MADE_AGAIN_GATEWAY} and {@link #MADE_AGAIN_DEVICES}; empty when none
     * @throws IOException when the daemon could not tell
     */
    public @NonNull List<Microcopy> madeOtherwiseThanDeclared(int instanceId) throws IOException {
        Resolved resolved = resolve(instanceId);
        return madeOtherwise(resolved, PortPublications.heldSpec(resolved, instanceId));
    }

    /**
     * What an app's own container was made otherwise than it is declared now, each as the words its remake
     * tells: its host ports (an older build's {@code "HostPort":""}, R16 B1), its host folders and groups (a
     * shared folder given, changed or taken away since it was made, SharedFolders), what a network's way out is
     * given (it became or stopped being one since, GatewayRole), and its devices (a graphics card given, taken back or
     * made to compute since, InstanceDevices).
     *
     * @return empty when it can be started as it is
     */
    private static @NonNull List<Microcopy> madeOtherwise(@NonNull Resolved resolved, @NonNull InstanceSpec spec)
            throws IOException {
        List<Microcopy> otherwise = new ArrayList<>();
        if (!PortPublications.holdsClaims(resolved.runtime(), spec)) {
            otherwise.add(MADE_AGAIN_PORTS);
        }
        if (resolved.runtime() instanceof CreatedBindingSupport created && !created.createdWithBinds(spec)) {
            otherwise.add(MADE_AGAIN_FOLDERS);
        }
        if (resolved.runtime() instanceof CreatedBindingSupport created && !created.createdInRole(spec)) {
            otherwise.add(MADE_AGAIN_GATEWAY);
        }
        if (resolved.runtime() instanceof CreatedBindingSupport created && !created.createdWithDevices(spec)) {
            otherwise.add(MADE_AGAIN_DEVICES);
        }
        return otherwise;
    }

    /**
     * Makes an app's own container again as it is declared now: from the image that container runs (never built or
     * pulled again), over its folders, or over its named volumes when those are not moved, through
     * {@link #createPrepared}.
     *
     * AIDEV-NOTE: the one re-create without the app's image (R16 B1): started as it is, a container whose
     * configuration asks the daemon for a host port other than its claim would serve where neither the proxy nor the
     * firewall look, and one made before a shared folder was given or taken away would never get that change (its
     * health asking for a restart that does not help). Only what differs makes it again (startsOtherwise). The move's
     * own hand-back makes it over its named volumes the same way. Every start that reaches it, a person's power start
     * or restart, says so to its caller (R17 item 5); a crash's automatic restart has no caller and logs it.
     *
     * @param told what differed, in the words the caller is told
     * @return the new container's handle
     * @throws IOException when the daemon no longer has its image, or refused the create
     */
    private @NonNull String remakeAsDeclared(@NonNull Resolved resolved, int instanceId,
                                             @NonNull InstanceSpec claimed, @NonNull List<Microcopy> told)
            throws IOException {
        InstanceSpec spec = ContainerVolumeMoves.namedVolumeSpec(resolved.row(), claimed);
        if (resolved.runtime() instanceof ImageIdentitySupport support) {
            String own = support.ownImage(spec);
            if (own != null) {
                spec = spec.withImage(own);
            }
        }
        if (!ContainerVolumeMoves.unmoved(resolved.row())) {
            prepareFolders(resolved, instanceId, spec, true);
        }
        Blast.log("INSTANCE: the container of instance", instanceId,
            "was made otherwise than it is declared now; made again from the image it runs:",
            told.stream().map(Microcopy::key).toList());
        String handle = createPrepared(resolved, instanceId, spec);
        told.forEach(OperationTold::tell);
        return handle;
    }

    /**
     * Stop the workload. Every port claim SURVIVES a confirmed stop: a pre-allocated one is the stable number DNS
     * points at, and an observed (record-after) one is the number the next start asks the daemon for again
     * ({@link PortPublications#ensureClaimed}), so a restart or a backup's stop and start keeps the instance's ports.
     * A stopped record is not servable, so nothing routes to the kept number meanwhile. Only a destroy, or the drain
     * that settles a release which never starts again ({@code ReleaseEngine.completeDrain}), releases them.
     *
     * @throws Violations naming the failure; the claims are parked, the status untouched
     */
    public void stop(int instanceId) {
        operation(instanceId, () -> {
            stopNow(instanceId);
            return null;
        });
    }

    /**
     * Ends a failed release of which nothing runs in stopped, for a Stop of its application; one its daemon still
     * runs is stopped as any other.
     *
     * AIDEV-NOTE: the daemon is asked under the release's own claim. One that does not answer is no "nothing runs":
     * the status stays and the Stop refuses.
     *
     * @throws Violations {@code instance_stop_failed} when the daemon does not answer, the status untouched
     */
    public void settleStopped(int releaseId) {
        operation(releaseId, () -> {
            HohenheimAccess.requireOperationCapability(releaseId, HohenheimCapabilities.POWER);
            Resolved resolved = resolve(releaseId);
            InstanceOperationGuard.requireOperable(resolved.row());
            ContainerState live = resolved.liveStatus().state();
            if (live == ContainerState.UNREACHABLE) {
                throw HohenheimViolations.instanceRefusal("instance_stop_failed", resolved.row(),
                    new IOException("its server did not answer whether it runs"));
            }
            if (live == ContainerState.RUNNING) {
                stopNow(releaseId);
                return null;
            }
            this.leases.requireFence(resolved.serverId());
            stampGuarded(resolved, InstanceModel.STATUS_STOPPED);
            recordPower(releaseId, HohenheimActivityAction.STOPPED, resolved);
            return null;
        });
    }

    /**
     * Stops a running workload because the place of a shared folder it uses is closing under it (a drive of its pool
     * went away): ERROR with that cause, so the place's opening starts it again ({@link RemoteFolders#startWaiting})
     * while a workload someone stopped stays stopped. A workload not running is left as it is.
     *
     * @return whether it was running and is stopped now
     * @throws Violations naming why it could not be stopped
     */
    public boolean stopAsItsPlaceCloses(int instanceId) {
        Row powered = poweredRow(instanceId);
        if (powered == null || !InstanceModel.STATUS_RUNNING.equals(powered.get(InstanceModel.STATUS))) {
            return false;
        }
        int workloadId = powered.get(InstanceModel.ID);
        return operation(workloadId, () -> {
            Resolved resolved = resolve(workloadId);
            if (!InstanceModel.STATUS_RUNNING.equals(resolved.row().get(InstanceModel.STATUS))) {
                return false;
            }
            InstanceOperationGuard.requireOperable(resolved.row());
            this.leases.requireFence(resolved.serverId());
            try {
                halt(resolved, workloadId);
            } catch (IOException e) {
                throw stopFailed(resolved, workloadId, e);
            }
            stampGuardedError(resolved, HohenheimActivityAction.WORKLOAD_PLACE_CLOSED, null);
            return true;
        });
    }

    /**
     * THE one answer of a power start or stop asked of a record already in that state, an app's and a database
     * engine's alike: nothing runs (no container is made again, nothing restarts) and the caller says it already was.
     * "Already" is the daemon's word: the workload runs (a start) or does not (a stop) AND the record says so; where
     * the two disagree (a stored running whose container died, a running guest whose record says error) the verb runs
     * and brings both to the asked state. Only when the daemon cannot be asked does the stored status decide alone,
     * and the caller is told it could not check.
     *
     * AIDEV-NOTE: judged under the record's operation lock, never before it: a restart keeps the stored running while
     * it holds the record (halt-then-deploy), so a start asked meanwhile must meet the in-progress refusal, not be told
     * the app runs. The daemon is asked under the lock too, as the status reconciler asks it (R17 P1 follow-up).
     *
     * @param asked the status token the verb brings the record to: running for a start, stopped for a stop
     * @param verb  the start or stop, run under the same hold when the record is not {@code asked}
     * @return false when the record already was {@code asked} and {@code verb} did not run
     * @throws Violations {@code instance_operation_in_progress} when another operation holds the record
     */
    public boolean unlessAlready(int instanceId, @NonNull String asked, @NonNull Runnable verb) {
        return operation(instanceId, () -> {
            if (alreadyIs(instanceId, asked)) {
                return false;
            }
            verb.run();
            return true;
        });
    }

    /** {@link #unlessAlready}'s judgement: the daemon's live state with the stored one, the stored alone as fallback. */
    private boolean alreadyIs(int instanceId, @NonNull String asked) {
        // AIDEV-NOTE: Hohenheim never refuses a person's start or stop for its own doubt (the owner's rule after the
        // 2026-12-12 audit): an unanswered daemon falls back to the record and says so, it never refuses.
        boolean stored = asked.equals(poweredStatus(instanceId));
        ContainerState live;
        try {
            live = liveStatus(instanceId).state();
        } catch (RuntimeException couldNotAsk) {
            live = ContainerState.UNREACHABLE;
        }
        if (live == ContainerState.UNREACHABLE) {
            if (stored) {
                OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("power_could_not_check"));
            }
            return stored;
        }
        boolean running = live == ContainerState.RUNNING;
        return stored && running == InstanceModel.STATUS_RUNNING.equals(asked);
    }

    /**
     * The status a power verb brings a record to and answers with: an app deploying through releases has none of its
     * own (its record is never stamped), so its serving release's is read; every other record's is its own stored one.
     *
     * @return the status token, empty for a record that is gone or an app that serves no release
     */
    public static @NonNull String poweredStatus(int instanceId) {
        Row powered = poweredRow(instanceId);
        return powered == null ? "" : String.valueOf((Object) powered.get(InstanceModel.STATUS));
    }

    /**
     * @return the record whose status a power verb brings to its state: an app deploying through releases its serving
     *         release's, every other record itself; null for a record that is gone or an app that serves no release
     */
    public static @Nullable Row poweredRow(int instanceId) {
        return releaseManaged(instanceId) ? ApplicationReleases.ownedServing(instanceId) : liveRow(instanceId);
    }

    /** {@link #stop}'s body; the operation lock is the wrapper's job. */
    private void stopNow(int instanceId) {
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.POWER);
        if (releaseManaged(instanceId)) {
            // The app's own history says it, as any app's does: its release's is read on no page of it, so nobody
            // could tell who stopped it, or since when.
            if (ApplicationReleases.stopFor(instanceId)) {
                History.event(Models.get(InstanceModel.class), instanceId,
                    Change.fact(HohenheimActivityAction.STOPPED));
            }
            return;
        }
        Resolved resolved = resolve(instanceId);
        // An operator stop mid-capture/mid-restore would stamp STOPPED over the
        // protected status and un-protect the operation; destroy stays ungated.
        InstanceOperationGuard.requireOperable(resolved.row());
        this.leases.requireFence(resolved.serverId());
        try {
            halt(resolved, instanceId);
            stampGuarded(resolved, InstanceModel.STATUS_STOPPED);
            // The claims stay: see the method's doc.
            recordPower(instanceId, HohenheimActivityAction.STOPPED, resolved);
        } catch (IOException e) {
            throw stopFailed(resolved, instanceId, e);
        }
    }

    /**
     * The stop of a workload, shared by a Stop and a restart's halt: the coming exit marked OBSERVED (crash detection
     * must not fire on an operator stop), shells ended, its stop command tried over stdin, then the daemon's stop --
     * its idempotent no-op after a successful console stop, and the enforcement (the stop signal, then SIGKILL after
     * the grace) when there was none. The command and the grace are the app's, else its template's
     * ({@link WorkloadStop}).
     *
     * @throws IOException when the daemon did not confirm the stop
     */
    private void halt(@NonNull Resolved resolved, int instanceId) throws IOException {
        InstanceConsoles.markStopExpected(instanceId);
        InstanceShell.closeSessionsOf(instanceId, InstanceShell.EndReason.WORKLOAD_ENDED);
        int grace = WorkloadStop.of(resolved.row()).graceSeconds();
        boolean graceful = InstanceConsoles.tryGracefulStop(resolved, instanceId, grace, this.leases);
        if (graceful) {
            Blast.log("INSTANCE: stop of", resolved.spec().handle(),
                "settled via the console stop command");
        }
        resolved.runtime().stop(resolved.spec().handle(), grace);
        this.beforeOutcomeWrite.run();
    }

    /**
     * A restart's halt: the workload stopped, recorded as the stop it is, and the status left as it was until the
     * deploy's own outcome stamp.
     *
     * AIDEV-NOTE: a daemon that answers "no such container" means nothing runs, and the deploy goes on to create it;
     * that tolerance is the restart's alone, so a Stop of an absent container keeps refusing as it always did.
     *
     * @throws Violations {@code instance_stop_failed}, the record stamped {@code error}, as a Stop refuses
     */
    private void haltForRestart(@NonNull Resolved resolved, int instanceId, boolean mayCreate) {
        try {
            halt(resolved, instanceId);
        } catch (IOException e) {
            if (mayCreate && e instanceof DockerClient.ApiException answered && answered.isNotFound()) {
                Blast.log("INSTANCE: restart of", resolved.spec().handle(), "found no container; creating it");
                return;
            }
            throw stopFailed(resolved, instanceId, e);
        }
        recordPower(instanceId, HohenheimActivityAction.STOPPED, resolved);
    }

    /**
     * A stop the daemon did not confirm: the record stamped {@code error}, its claims parked, the refusal named; both
     * left as they were while this process stops ({@link #failedDeploy}).
     */
    private @NonNull Violations stopFailed(@NonNull Resolved resolved, int instanceId, @NonNull IOException e) {
        if (ServerStarts.stopping()) {
            return HohenheimViolations.instanceRefusal("instance_stop_failed", resolved.row(), e);
        }
        stampGuardedError(resolved, HohenheimActivityAction.WORKLOAD_STOP_FAILED, e.getMessage());
        PortLedger.releaseOwner(InstanceModel.MODEL_ID, instanceId);
        return HohenheimViolations.instanceRefusal("instance_stop_failed", resolved.row(), e);
    }

    /**
     * Verified teardown + soft delete: the container is removed (or observed absent),
     * the port claims are released as observed, and only then is the record trashed
     * (deleted_at, which InstanceModel.SOFT_DELETE hides from every default read, grant
     * liveness included). Named volumes survive --
     * the reconciler reports them as orphans until an operator decides -- and every site
     * that exposed the workload is DISABLED rather than left serving a permanent 503
     * ({@link InstanceExposure}); the site itself, its hostnames and its certificate are
     * never touched.
     *
     * AIDEV-NOTE: the trash is the destroy's OUTCOME, staged last and written once the destroy let go of the record
     * ({@link InstanceOperationGuard#stageEnd}): a client that reads the record destroyed and asks to delete its data
     * at once is never refused by the destroy it just read about. Everything the record takes with it (reservations,
     * schedules, game domains, database links, exposing sites, the checkout) goes BEFORE, under the claim, and then
     * the record's durable intent, {@code destroying} ({@link InstanceOperationGuard#stampDestroying}), still under
     * the claim: a rival controller that claims the record before the end is published drops that end, and the
     * intent is what makes it FINISH the destroy instead of running a record whose cleanup is done
     * (InstanceOperationLock). The trash itself rides the soft delete's save(), never a set-based updateAll,
     * because the instance-quota release lives in a beforeWrite hook on the deleted_at transition and updateAll is
     * hook-free by contract; the end narrows it to the destroy's claim instead.
     *
     * @throws Violations when the daemon cannot confirm removal: the record is KEPT
     *         (status {@code error}), the claims are parked, and the operator retries;
     *         {@code instance_destroy_unfinished} when the record was left being destroyed and its end failed or is
     *         held back by its retry budget
     */
    public void destroy(int instanceId) {
        destroy(instanceId, UnfinishedDestroys.Policy.AUTOMATIC);
    }

    /**
     * {@link #destroy(int)} under an explicit policy: only an operator's Delete is {@code REQUESTED}, which finishes a
     * record left being destroyed even where its automatic retries stopped (UnfinishedDestroys), and so does every
     * generated row an owner's requested Delete tears down with it (an application's releases and previews, a
     * database's or engine's engine instance, a stack's or service's workloads); every background teardown (release
     * recovery and reclamation, preview expiry, a database move, a stack deploy's prune) stays {@code AUTOMATIC}.
     */
    public void destroy(int instanceId, UnfinishedDestroys.@NonNull Policy policy) {
        // A record an earlier destroy left being destroyed: this destroy is its end, when the policy admits it now.
        if (this.operations.finishTerminating(instanceId, policy, this.beforeEndWrite)) {
            return;
        }
        operation(instanceId, () -> {
            destroyNow(instanceId, policy);
            return null;
        });
    }

    /** {@link #destroy}'s body; the operation lock is the wrapper's job. */
    private void destroyNow(int instanceId, UnfinishedDestroys.@NonNull Policy policy) {
        // Destroy is its OWN verb, not a power action: stopping is reversible, this is not.
        // Through the SHARED resolver, so the panel's dead Delete and this refusal are one
        // decision with one text (HohenheimAccess.destroyUnavailableReason).
        HohenheimAccess.requireDestroyPermitted(instanceId);
        // Ownership BEFORE any teardown, by the attribution guard's own rule: the staged trash
        // would refuse an owned record outside its owner's scope only after its workload is gone.
        Row stored = liveRow(instanceId);
        if (stored != null) {
            OwnedInstances.requireRemovable(stored);
            // An app in a move is destroyed by that move alone: deleted here meanwhile, it could end on no server.
            MoveWork.require(stored);
            // Nor while its backup is sent to a repository: that backup reads it from copies its delete would take.
            InstancePurges.requireNotSending(stored);
        }
        if (releaseManaged(instanceId)) {
            // Containers that take their image from this app would be left running nothing: refused by name, in the
            // words the panel's dead Delete shows (DeleteImpact.applicationsFollowed). Only an app pays the read.
            Microcopy followed = stored == null ? null : DeleteImpact.applicationsFollowed(List.of(stored)).get(0);
            if (followed != null) {
                throw Violations.ofForm(followed);
            }
            // Its computers go with it, their disks too, as its confirmation named them; one its server keeps
            // refuses the delete, as its row names the app (RESTRICT). Then its task sandboxes, which are no data:
            // they and the key that reaches them go before anything else of the app, and a sandbox its server cannot
            // remove now refuses the delete too.
            if (!Computers.removeAllOf(instanceId)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("computers_not_removed"));
            }
            // Its own folders go after its computers, which were their only users, as its confirmation named them.
            if (!SandboxFolders.removeAllOf(instanceId)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("folders_not_removed"));
            }
            if (!SandboxKeys.withdrawFrom(instanceId)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("sandboxes_not_removed"));
            }
            ApplicationReleases.destroyFor(instanceId, policy);
            // App links die with either of their apps, their networks with them (soft delete fires no hook).
            AppLinks.deleteForInstance(instanceId);
            OwnNetworks.deleteForInstance(instanceId);
            GitCheckout.discard(InstanceModel.MODEL_ID, instanceId);
            InstanceExposure.disableForDestroyedInstance(instanceId);
            Row application = liveRow(instanceId);
            Object applicationName = application == null ? instanceId
                : String.valueOf((Object) application.get(InstanceModel.NAME));
            InstanceOperationGuard.stampDestroying(this.leases, instanceId, null, applicationName);
            InstanceOperationGuard.stageEnd(this.leases, instanceId, null, InstanceModel.STATUS_STOPPED,
                applicationName, InstanceService::trash, this.beforeEndWrite);
            return;
        }
        Resolved resolved = resolve(instanceId);
        this.leases.requireFence(resolved.serverId());
        String outcome;
        try {
            // Destroy is an intended end: never a crash, and no session survives it.
            InstanceConsoles.markStopExpected(instanceId);
            InstanceConsoles.closeSession(instanceId);
            InstanceShell.closeSessionsOf(instanceId, InstanceShell.EndReason.WORKLOAD_ENDED);
            if (LandingJournal.journaled(resolved.row())) {
                // A copy that never landed: exactly what it made at the daemon goes, never what held one of its names
                // before (LandingJournal); its device rows go with the record.
                String made = LandingJournal.takeBack(resolved);
                new InstanceDevices(this).forgetRows(instanceId);
                outcome = "- what its landing made taken back ("
                    + (made == null ? "no container" : "container " + made) + "), nothing else of its name touched";
            } else {
                resolved.runtime().destroy(resolved.spec().handle());
                outcome = "- container removed, volumes kept";
                // Device rows and their daemon-side volumes die WITH the workload,
                // verified -- destroy soft-deletes the record, so nothing else would ever
                // release those reservations or reclaim those volumes.
                new InstanceDevices(this).destroyCleanup(resolved, instanceId);
            }
            // Destroy is the operator's abandon-ship during a migration too (the
            // ungated-cleanup doctrine): an import already landed on the destination
            // must not outlive its record as an orphan -- removed when the daemon
            // still attributes it to this record, and ONLY then.
            destroyAbandonedMigrationCopy(resolved);
            // Who might reach its ports goes with it: a chain left behind would filter the next holder of the port.
            PortReach.remove(instanceId, resolved.serverId());
        } catch (IOException e) {
            stampGuardedError(resolved, HohenheimActivityAction.WORKLOAD_REMOVE_FAILED, e.getMessage());
            PortLedger.releaseOwner(InstanceModel.MODEL_ID, instanceId);
            throw HohenheimViolations.instanceRefusal("instance_destroy_failed", resolved.row(), e);
        }
        this.beforeOutcomeWrite.run();
        String name = String.valueOf((Object) resolved.row().get(InstanceModel.NAME));
        // Fence first, cleanup second: a fenced-out loser must not release the winner's reservations.
        InstanceOperationGuard.requireOwned(this.leases, instanceId, resolved.serverId(), name);
        // End of life: pre-allocated reservations die WITH the instance -- unlike stop,
        // which keeps them (the stable number is what DNS points at across restarts).
        PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, instanceId);
        // Schedules must die with their record, and destroy SOFT-deletes (remove hooks
        // never fire here), so the cleanup is explicit -- nothing else will do it.
        new RecordSchedules(Db.currentOrDefault())
            .deleteForRecord(InstanceModel.MODEL_ID, instanceId);
        // Game-domain mappings die with either of their instances, the same explicit-
        // cleanup shape as schedules: generated DNS rows and forced-hosts entries come
        // down rather than dangle at a dead backend.
        GameDomains.deleteForInstance(instanceId);
        // Database attachments die with the instance for the same reason, and their link
        // networks come down with them: a soft-deleted record fires no remove hooks, so a
        // surviving row would keep a dead workload named in the database's in-use refusal
        // and keep its link network at the daemon forever.
        InstanceDatabaseLinks.deleteForInstance(instanceId);
        // App links die with either of their apps for the same reason, their link networks with them.
        AppLinks.deleteForInstance(instanceId);
        // Its places on networks of one's own go with it for the same reason, their names with them.
        OwnNetworks.deleteForInstance(instanceId);
        // A site that exposed this workload has no backend any more, and nothing else
        // consults sites.instance_id on a teardown -- so it would keep its hostnames,
        // its DNS records and its certificate while answering 503 forever. It is
        // DISABLED, never deleted: the hostnames, certificates and access rules are the
        // SITE's, and re-pointing it at another instance is one toggle away.
        InstanceExposure.disableForDestroyedInstance(instanceId);
        GitCheckout.discard(InstanceModel.MODEL_ID, instanceId);
        // The durable intent, still inside the claim: everything above is done, only the end remains.
        InstanceOperationGuard.stampDestroying(this.leases, instanceId, resolved.serverId(), name);
        // The end, LAST: stopped and trashed once the claim is let go (see the method's note).
        InstanceOperationGuard.stageEnd(this.leases, instanceId, resolved.serverId(), InstanceModel.STATUS_STOPPED,
            name, InstanceService::trash, this.beforeEndWrite);
        Blast.log("INSTANCE: destroyed", resolved.spec().handle(), outcome
            + "; the record is trashed once the destroy lets go of it");
    }

    /**
     * Record a settled power operation on the INSTANCE record, naming the daemon handle
     * it settled against; a failed operation is answered by the {@code error} status
     * stamp and its named refusal, not by an activity row claiming it happened.
     */
    private static void recordPower(int instanceId, @NonNull HohenheimActivityAction action,
                                    @NonNull Resolved resolved) {
        History.event(Models.get(InstanceModel.class), instanceId,
            Change.fact(action, Map.of(HohenheimActivityAction.HANDLE_KEY, resolved.spec().handle())));
    }

    /** Remove a mid-migration destination copy the daemon attributes to this record. */
    private static void destroyAbandonedMigrationCopy(@NonNull Resolved resolved) {
        Integer targetId = resolved.row().get(InstanceModel.MIGRATE_TARGET_ID);
        if (targetId == null || targetId == resolved.serverId()) {
            return;
        }
        try {
            // The named-refusal funnel, caught below: destroy is the abandon-ship verb
            // and must not be BLOCKED by a destination host that became unaddressable.
            InstanceRuntime target = runtimeFor(resolved.handler(),
                HostModel.nameOf(targetId));
            if (target instanceof WorkloadAttribution support
                    && support.claimOf(resolved.spec())
                        == WorkloadAttribution.WorkloadClaim.OURS) {
                InstanceMigrations.removeMigrationCopy(target, resolved, HostModel.nameOf(targetId));
            }
        } catch (IOException | Violations cleanupFailed) {
            Blast.log("INSTANCE: destroy could not remove the mid-migration copy of",
                resolved.spec().handle(), "on server", targetId, ":",
                cleanupFailed.getMessage());
        }
    }

    /**
     * THE release-role transition: a fenced SINGLE-COLUMN write, never a whole-row save.
     *
     * AIDEV-NOTE: deliberately does NOT go through {@link #resolve}. A role flip is
     * control-plane bookkeeping that must not acquire preconditions it does not need --
     * resolve() refuses a blank image and an unknown kind, and the switch half of a
     * gated release cannot afford to fail on a spec question after the candidate is
     * already taking traffic. It reads the host off the row and stamps through the
     * release record's own claim, so a stale holder's flip matches zero rows exactly like
     * every other outcome write. No capability gate: the role is not a request-reachable verb, and
     * the operation that owns it (a site release) gated itself at the site tier.
     *
     * @throws Violations {@code instance_not_found} or {@code instance_fenced_out}
     */
    public void assignRuntimeRole(int instanceId, @NonNull String role) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        if (row == null) {
            throw InstanceOperationLock.notFound(instanceId);
        }
        int serverId = HostModel.canonicalHostId(row.get(InstanceModel.HOST_ID));
        this.leases.requireFence(serverId);
        // The release's own claim, queued: the caller holds the application's (the documented lock order), and a
        // reconciler glance at the release must delay the switch, never fail it. The ledger follows the role in the
        // same claim: a release that retires hands its memory back (InstanceModel.roleHoldsMemory).
        this.operations.exclusive(instanceId, InstanceOperationLock.Contention.QUEUE, () -> {
            InstanceOperationGuard.stampRole(this.leases, instanceId, serverId, role,
                String.valueOf((Object) row.get(InstanceModel.NAME)));
            ChargedModel.INSTANCES.resettle(instanceId);
        });
    }

    /** Typed live status straight off the daemon; never throws. */
    public @NonNull InstanceStatus liveStatus(int instanceId) {
        if (releaseManaged(instanceId)) {
            // An application's live state IS its serving release's; with nothing serving
            // the honest answer is ABSENT, not an exception from a driver it has none of.
            InstanceStatus serving = ApplicationReleases.liveStatus(instanceId);
            return serving != null ? serving : new InstanceStatus(ContainerState.ABSENT, null);
        }
        Resolved resolved = resolve(instanceId);
        return resolved.liveStatus();
    }

    /** An automatic decision needs attribution as well as a matching handle. */
    @NonNull InstanceStatus observedStatus(int instanceId, boolean probe) {
        Resolved workload = observedWorkload(instanceId);
        return workload == null ? new InstanceStatus(ContainerState.ABSENT, null)
            : workload.runtime().observedStatus(workload.spec(), probe);
    }

    /**
     * @return the workload an automatic decision about the record observes: its own, or an application's serving
     *         release's; null for an application nothing serves
     */
    @Nullable Resolved observedWorkload(int instanceId) {
        if (!releaseManaged(instanceId)) {
            return resolve(instanceId);
        }
        Row serving = ApplicationReleases.ownedServing(instanceId);
        return serving == null ? null : resolve(serving.get(InstanceModel.ID));
    }

    /** {@link InstanceReadiness#answersReady} of the record's workload, {@code live} its status as observed just now. */
    boolean answersReady(int instanceId, @NonNull InstanceStatus live) {
        return InstanceReadiness.answersReady(resolve(instanceId), live);
    }

    /**
     * Asks the daemon of the server the record runs on whether it answers, about no workload.
     *
     * @throws IOException naming why it does not
     */
    void requireServerAnswers(int instanceId) throws IOException {
        resolve(instanceId).runtime().requireAnswers();
    }

    /**
     * Whether the record's stopped workload was stopped by its server going down and its daemon leaves its start to
     * Hohenheim ({@link InstanceRuntime#stoppedByItsServer}); false for an application, whose releases answer for
     * themselves, and whenever it cannot be asked.
     */
    public boolean stoppedByItsServer(int instanceId) {
        if (releaseManaged(instanceId)) {
            return false;
        }
        try {
            Resolved resolved = resolve(instanceId);
            return resolved.runtime().stoppedByItsServer(resolved.spec().handle());
        } catch (RuntimeException unresolved) {
            return false;
        }
    }

    /** Whether this record's kind deploys through the release engine instead of a driver. */
    private static boolean releaseManaged(int instanceId) {
        Row row = liveRow(instanceId);
        return row != null && InstanceKinds.isReleaseManaged(row.get(InstanceModel.KIND));
    }

    /** The record as it stands, or null when it is missing or trashed. */
    private static @Nullable Row liveRow(int instanceId) {
        return Models.get(InstanceModel.class).findById(instanceId);
    }

    /**
     * Soft-delete a record whose runtime consequences are already settled: THE trash write of
     * every destroy lane, container and application alike, written as the destroy's staged end.
     *
     * AIDEV-NOTE: an application has no container, so what makes ITS delete safe is
     * that {@code ApplicationReleases.destroyFor} refused unless every release was verified
     * gone first. The application lane used to save deleted_at bare -- recorded as a plain
     * "update" and judged by TenantWrites as a tenant authoring a frozen column -- while the
     * container lane wrapped it; both now take this one write.
     *
     * @param record the record, narrowed to the claim of the destroy that ends it
     * @return the rows trashed: 0 when the record is missing, already trashed or another claim took it
     */
    static int trash(@NonNull QueryBuilder<Row> record) {
        // The soft delete is the behaviour's own: it writes deleted_at alone (the quota release,
        // grant cleanup and claim releases ride that transition), and the destroy verb wrapped
        // around it is what the activity log records, since the behaviour's own verb yields to it.
        // The write is the CONTINUATION of a destroy whose capability gate ran at the funnel;
        // TenantWrites' instance rule would otherwise read it as a tenant authoring a frozen
        // column (see inAuthorizedOperation's contract).
        //
        // This delete is the ONE hook-firing write in the whole teardown, so the verb belongs
        // around it rather than around the caller's call: every destroy caller (the release
        // engine, preview expiry, database teardown) records the same trash of the record.
        int[] trashed = {0};
        TenantWrites.inAuthorizedOperation(() -> trashed[0] = record.delete());
        return trashed[0];
    }

    /**
     * {@link #trash} as the FINISH of a destroy an earlier operation authorized and left being destroyed, inside
     * GeneratedRows' removal-only scope, so a record an owning tier generated (a database's, an engine's, a stack
     * service's) ends under the unscoped sweep and boot settle as it would under its owner's scope.
     *
     * AIDEV-NOTE: only {@link InstanceOperationLock}'s finish of a record that reads {@code destroying}, narrowed to
     * its claim, may take this: the scope lets that soft delete through the ownership guard and authors nothing. A
     * destroy started now keeps {@link #trash}, so an unscoped destroy of an owned record is still refused there.
     *
     * @return the rows trashed
     */
    static int trashFinishing(@NonNull QueryBuilder<Row> record) {
        int[] trashed = {0};
        GeneratedRows.sweeping(() -> trashed[0] = trash(record));
        return trashed[0];
    }

    // -- the fence discipline -------------------------------------------------

    /**
     * THE fenced outcome write ({@link InstanceOperationGuard#stamp}): the status, on the
     * record this operation's claim still owns. Zero matched rows is a HARD FAILURE, never
     * a shrug: a rival operation took the record over with a later fence, so this one
     * aborts. Cleanup is the winner's job.
     *
     * @throws Violations {@code instance_fenced_out}
     */
    private void stampGuarded(@NonNull Resolved resolved, @NonNull String status) {
        InstanceOperationGuard.stamp(this.leases, resolved.row().get(InstanceModel.ID),
            resolved.serverId(), status,
            String.valueOf((Object) resolved.row().get(InstanceModel.NAME)));
    }

    /** {@link #stampGuarded} of {@code error}, naming what caused it. */
    private void stampGuardedError(@NonNull Resolved resolved, @NonNull HohenheimActivityAction cause,
                                   @Nullable String detail) {
        InstanceOperationGuard.stampError(this.leases, resolved.row().get(InstanceModel.ID),
            resolved.serverId(), String.valueOf((Object) resolved.row().get(InstanceModel.NAME)), cause, detail);
    }

    /** The lease set this service mutates hosts under (shared with snapshot/backup ops). */
    @NonNull HostLeases leases() {
        return this.leases;
    }

    /** The per-record operation locks this service serializes on (shared with snapshot/backup/migration ops). */
    @NonNull InstanceOperationLock operations() {
        return this.operations;
    }

    /**
     * Record the daemon's RESOLVED image identity on the record (fenced write), read
     * right after create so "what is actually running" is answerable from the row.
     * Drivers without an identity-reporting capability leave the column untouched.
     *
     * AIDEV-NOTE: a move's copy is made on its destination while the record is still the source's: the fence (this
     * host) matches no row there, and a pin of the destination's image on a record whose source copy may yet win
     * would lie. The move's handoff pins it ({@link #imageOf}); here it is left alone. Found 2026-12-09: a move to a
     * server whose image of the same tag was another build failed fenced-out after its import.
     */
    private void pinResolvedImage(@NonNull Resolved resolved, @NonNull InstanceSpec spec)
            throws IOException {
        if (HostModel.canonicalHostId(resolved.row().get(InstanceModel.HOST_ID)) != resolved.serverId()) {
            return;
        }
        String observed = imageOf(resolved.runtime(), spec);
        if (observed == null || observed.equals(resolved.row().get(InstanceModel.IMAGE_FINGERPRINT))) {
            return;
        }
        InstanceOperationGuard.stampFingerprint(this.leases,
            resolved.row().get(InstanceModel.ID), resolved.serverId(), observed,
            String.valueOf((Object) resolved.row().get(InstanceModel.NAME)));
    }

    /** @return the image identity the workload runs on that runtime, null for a driver that reports none or a blank */
    static @Nullable String imageOf(@NonNull InstanceRuntime runtime, @NonNull InstanceSpec spec) throws IOException {
        if (!(runtime instanceof ImageIdentitySupport support)) {
            return null;
        }
        String observed = support.imageIdentity(spec).id();
        return observed == null || observed.isBlank() ? null : observed;
    }

    /**
     * Render and place the instance's config files into the CREATED workload (before
     * start), {@code {{KEY}}} placeholders resolved against its variables; a file whose part Hohenheim owns gets only
     * that part ({@link OwnedFileParts#carried}). A driver without file staging refuses when files exist -- never a
     * silently missing config.
     *
     * AIDEV-NOTE: a release stages its application's files, then its own, one of its own winning at the same path: the
     * application holds them (config_file_set names an app), the release is what runs. Until 2026-12-17 a release
     * staged only its own, which no surface makes, so an app's config file never reached any release of it while
     * config_file_set promised it at the next deploy (stageSecretFiles had the same gap until 0.10.0).
     */
    private static void stageConfigFiles(@NonNull Resolved resolved, int instanceId, boolean withdrawing)
            throws IOException {
        stageConfigFiles(resolved, instanceId, withdrawing, file -> true);
    }

    /** {@link #stageConfigFiles(Resolved, int, boolean)} of the files {@code which} picks alone. */
    private static void stageConfigFiles(@NonNull Resolved resolved, int instanceId, boolean withdrawing,
                                         @NonNull Predicate<Row> which) throws IOException {
        Map<String, Row> byPath = new LinkedHashMap<>();
        int ownerId = ApplicationReleases.linkOwnerOf(resolved.row());
        Row owner = ownerId == instanceId ? null : Models.get(InstanceModel.class).findById(ownerId);
        if (owner != null) {
            for (Row file : OwnedFileParts.applicable(owner,
                    Models.get(InstanceFileModel.class).findByInstanceId(ownerId))) {
                byPath.put(file.get(InstanceFileModel.CONTAINER_PATH), file);
            }
        }
        for (Row file : OwnedFileParts.applicable(resolved.row(),
                Models.get(InstanceFileModel.class).findByInstanceId(instanceId))) {
            byPath.put(file.get(InstanceFileModel.CONTAINER_PATH), file);
        }
        List<Row> files = byPath.values().stream().filter(which).toList();
        if (files.isEmpty()) {
            return;
        }
        if (!(resolved.runtime() instanceof FileStagingSupport staging) || !staging.stagesFiles()) {
            throw HohenheimViolations.instanceRefusal("files_unsupported", resolved.row(), null);
        }
        List<FileStagingSupport.StagedFile> staged = new ArrayList<>();
        for (Row file : files) {
            String mode = file.get(InstanceFileModel.MODE);
            // A generated file is written from what declared it (a certificate's chain and key), never from the row.
            String rendered = GeneratedInstanceFiles.rendered(file);
            String content = rendered != null ? rendered
                : InstanceVariables.substitute(Objects.requireNonNullElse(file.get(InstanceFileModel.CONTENT), ""),
                    resolved.variables());
            staged.add(new FileStagingSupport.StagedFile(
                file.get(InstanceFileModel.CONTAINER_PATH), content,
                mode == null || mode.isBlank() ? "0644" : mode));
        }
        staging.stageFiles(resolved.spec().handle(),
            OwnedFileParts.carried(resolved.row(), resolved.runtime(), resolved.spec().handle(), staged, withdrawing),
            resolved.spec().ownerLabels());
    }

    /**
     * Stage the app's file-delivered secrets ({@link VariableDelivery#FILE}) into the CREATED workload, before it
     * starts: the one way such a value reaches it, never its environment or its config files' substitutions.
     *
     * AIDEV-NOTE: at create only, never on a restage of a running workload: the app's program reads such a file at its
     * start and removes it (the KDC's launcher does), so a later push would leave a key lying in a running app. The
     * staging lane writes through the daemon's archive copy and logs nothing it carries.
     *
     * AIDEV-NOTE: a release stages its application's files under its own (ApplicationReleases.linkOwnerOf): the
     * application holds the secrets (its sandbox key, a template's FILE question), the release is what runs. Before
     * 0.10.0 a release staged only its own, an unhandled case rather than a choice: git history shows file delivery
     * and this method arrived together in a96840402 (2026-12-07, the Kerberos KDC app), whose one consumer is a
     * container (DockerContainerKind), never a release, and nothing in it decided against an application's files.
     * The owner's files are staged first, so a release's own file of the same name wins.
     */
    private static void stageSecretFiles(@NonNull Resolved resolved, int instanceId) throws IOException {
        InstanceVariables variables = new InstanceVariables();
        Map<String, String> files = new LinkedHashMap<>();
        int ownerId = ApplicationReleases.linkOwnerOf(resolved.row());
        if (ownerId != instanceId) {
            files.putAll(variables.filesFor(ownerId));
        }
        files.putAll(variables.filesFor(instanceId));
        if (files.isEmpty()) {
            return;
        }
        if (!(resolved.runtime() instanceof FileStagingSupport staging) || !staging.stagesFiles()) {
            throw HohenheimViolations.instanceRefusal("files_unsupported", resolved.row(), null);
        }
        List<FileStagingSupport.StagedFile> staged = new ArrayList<>();
        files.forEach((key, value) -> staged.add(new FileStagingSupport.StagedFile(VariableDelivery.filePath(key),
            value, "0400", true)));
        staging.stageFiles(resolved.spec().handle(), staged, resolved.spec().ownerLabels());
    }

    /**
     * Re-render and push the instance's config files into its PRESENT container (the
     * game-domains materialize-on-change path). ABSENT is a deliberate no-op -- deploy
     * stages unconditionally -- and every other failure is loud.
     *
     * @param withdrawing whether the push carries a write whose rows were made from the files the container holds,
     *                    so an owned entry they lack was withdrawn by it ({@link FileFormat#carry})
     * @throws IOException when the container is there but the push fails
     */
    public void restageConfigFiles(int instanceId, boolean withdrawing) throws IOException {
        restageConfigFiles(instanceId, withdrawing, file -> true);
    }

    /**
     * {@link #restageConfigFiles(int, boolean)} of the files {@code which} picks alone: a write that changed only those
     * (a renewed certificate's two files) leaves every other file of the container as it is.
     */
    public void restageConfigFiles(int instanceId, boolean withdrawing, @NonNull Predicate<Row> which)
            throws IOException {
        Resolved resolved = resolve(instanceId);
        ContainerState state = resolved.liveStatus().state();
        if (state == ContainerState.ABSENT) {
            return;
        }
        if (state == ContainerState.UNREACHABLE) {
            // The rows are the source of truth and deploy re-stages unconditionally;
            // an unreachable daemon DEFERS convergence, loudly, instead of bricking
            // the control-plane write.
            Blast.log("INSTANCE: daemon unreachable; config files of", instanceId,
                "will be staged at the next deploy");
            return;
        }
        stageConfigFiles(resolved, instanceId, withdrawing, which);
    }

    // -- resolution -----------------------------------------------------------

    /**
     * @param imageRefusal why a container that takes its image from an app can run nothing now
     *                     ({@link AppImageFollowers#sourceOf}), or null
     */
    public record Resolved(@NonNull Row row, @NonNull InstanceKindHandler handler,
                           @NonNull InstanceRuntime runtime,
                           @NonNull InstanceSpec spec, int serverId,
                           @NonNull Map<String, String> variables,
                           @NonNull Map<String, Object> settings,
                           @Nullable Microcopy imageRefusal) {

        /** @return the daemon's status of this workload, read now; never throws */
        public @NonNull InstanceStatus liveStatus() {
            return this.runtime.status(this.spec.handle());
        }

        /**
         * Asked by every path that creates a workload from this spec; a verb on a workload that exists, or never will,
         * does not need an image.
         *
         * @throws Violations the reason a container that takes its image from an app can run nothing now, on
         *         {@code image_app_id}; else {@code instance_image_required} for a blank image the kind's settings
         *         do not allow
         */
        public void requireImage() {
            if (this.imageRefusal != null) {
                throw Violations.ofField(InstanceModel.IMAGE_APP_ID.getName(),
                    this.row.get(InstanceModel.IMAGE_APP_ID), this.imageRefusal);
            }
            if (this.spec.image().isBlank() && !this.handler.allowsBlankImage(this.settings)) {
                throw Violations.ofField("settings.image", "",
                    HohenheimMicrocopy.VIOLATIONS.of("instance_image_required"));
            }
        }
    }

    // -- interrupted capture/restore recovery ---------------------------------------

    /**
     * Boot recovery: settle every instance a killed controller left {@code capturing} or
     * {@code restoring} -- statuses only the in-process outcome paths ever clear, so a
     * controller kill used to leave the record refusing deploy, stop, backup, snapshot
     * and restore FOREVER, with destroy as the only escape.
     *
     * The discriminator is the process-start fence InstanceBackups/InstanceSnapshots
     * already settle by: captures and restores are synchronous and in-process, so a
     * status written before this process existed belongs to a dead controller and one
     * this process wrote is a live operation and untouchable
     * ({@code InstanceOperationGuard.stamp} assigns UPDATED_AT for exactly this read).
     *
     * AIDEV-NOTE: the clock is the SECOND guard; the host lease is the first. The query is
     * scoped only by status, so on a multi-process deployment it also returns rows another
     * controller is working on right now -- and that controller's clock is not ours, so the
     * process-start comparison would happily read its live capture as a corpse. Every row
     * is therefore settled through {@code BootSettle.underBorrowedHostLease}: a host a rival
     * holds is skipped (its work is its own to settle) and a host taken purely to
     * settle is handed straight back, instead of {@code settleInterrupted -> requireFence}
     * seizing it for this process's lifetime and fencing the rightful controller out.
     *
     * AIDEV-NOTE: a record whose claim is still held is left, and settled again by the status sweep
     * (InstanceStatusReconciler, every two minutes), never here by waiting. Found in R18 (B1): a restart while a
     * folder move stopped its app found the dead process's claim not yet expired (leases carry no process identity,
     * only a TTL), left the record restoring, and nothing tried again until the next boot. The claim is never reaped:
     * a dead holder's lease runs out by its TTL, and the sweep after that settles the record under its own claim.
     *
     * A record a destroy left {@code destroying} is FINISHED first, before anything settles the protected statuses:
     * its cleanup is done and only its end remains ({@link #finishInterruptedDestroys}).
     */
    public static void recoverInterrupted() {
        InstanceService service = new InstanceService();
        service.finishInterruptedDestroys();
        List<Row> stuck = Models.get(InstanceModel.class).find()
            .where(Criteria.or(interruptedStatuses(), InstanceModel.RESTORE_SETTLED.isNotNull(),
                InstanceModel.LANDING.eq(true), InstanceModel.CAPTURE_RESTART.eq(true)))
            .all();
        for (Row row : stuck) {
            service.settleLeftInterrupted(row);
        }
    }

    /** @return the statuses only an in-process outcome path clears, which a dead controller leaves behind */
    static @NonNull Criteria interruptedStatuses() {
        return Criteria.or(
            InstanceModel.STATUS.eq(InstanceModel.STATUS_CAPTURING),
            InstanceModel.STATUS.eq(InstanceModel.STATUS_RESTORING));
    }

    /**
     * Settles one {@code capturing}/{@code restoring} record an earlier process left, when no operation holds it and
     * no rival controller holds its host; one this process wrote, or one still held, is left as it is.
     *
     * @return whether the record was settled
     */
    boolean settleLeftInterrupted(@NonNull Row row) {
        Instant written = row.get(InstanceModel.UPDATED_AT);
        if (written == null) {
            written = row.get(InstanceModel.CREATED_AT);
        }
        if (BootSettle.writtenByThisProcess(written)) {
            return false;   // written by THIS process: a live operation, not a corpse
        }
        int id = row.get(InstanceModel.ID);
        Integer serverId = row.get(InstanceModel.HOST_ID);
        boolean[] settled = {false};
        try {
            // Only a record nobody holds: a live operation's claim (this controller's or a rival's)
            // means the status is that operation's to finish, whatever the clock says.
            Runnable settle = () -> {
                boolean idle = this.operations.runIfIdle(id, () -> {
                    settled[0] = this.settleInterrupted(id);
                    if (!settled[0]) {
                        Blast.log("INSTANCE: did not settle interrupted",
                            row.get(InstanceModel.STATUS), "state of", id,
                            "- the daemon did not answer, or what the record owes failed and its state says why");
                    }
                });
                if (!idle) {
                    Blast.log("INSTANCE: interrupted", row.get(InstanceModel.STATUS), "state of", id,
                        "is held by an operation; settled by a status sweep once its claim is free");
                }
            };
            if (serverId == null) {
                settle.run();   // hostless row: no lease to borrow, nothing to fence
            } else {
                BootSettle.underBorrowedHostLease(this.leases(), serverId, settle);
            }
        } catch (RuntimeException error) {
            Blast.log("INSTANCE: settling interrupted state of", id,
                "failed:", error.getMessage());
        }
        return settled[0];
    }

    /**
     * Finishes every destroy a record was left in ({@link InstanceModel#TERMINATING_STATUSES}): its cleanup was done
     * before the status was written, so its claim writes the end, stopped and trashed. A record an operation still
     * holds (the destroy itself, or a rival's) is left to it, and so is one whose retries are spaced or held
     * ({@link UnfinishedDestroys}).
     *
     * @return the ids it ended
     */
    @NonNull List<Integer> finishInterruptedDestroys() {
        this.operations.pruneUnfinished();
        List<Integer> ended = new ArrayList<>();
        for (Row row : Models.get(InstanceModel.class).find()
                .where(InstanceModel.STATUS.in(InstanceModel.TERMINATING_STATUSES))
                .all()) {
            int id = row.get(InstanceModel.ID);
            try {
                if (this.finishTerminating(id)) {
                    ended.add(id);
                }
            } catch (RuntimeException failed) {
                // One record must never stop the rest; a failed end is counted inside, this is the claim itself.
                Blast.log("INSTANCE: could not finish the destroy of", id, "-", failed.getMessage());
            }
        }
        return List.copyOf(ended);
    }

    /**
     * Finishes the destroy a record was left in when an automatic finish of it is due
     * ({@link InstanceOperationLock#finishTerminating}); a failed end is counted, never thrown outside a transaction.
     *
     * @return whether this ended the record
     */
    boolean finishTerminating(int instanceId) {
        return this.operations.finishTerminating(instanceId, UnfinishedDestroys.Policy.AUTOMATIC,
            this.beforeEndWrite);
    }

    /** Forgets the unfinished destroys of records another controller finished or that are gone. */
    void pruneUnfinishedDestroys() {
        this.operations.pruneUnfinished();
    }

    /**
     * Settles one record an earlier process left mid-operation ({@link #settleProtectedStatus}), then starts the
     * workload a backup's capture stopped and never started again ({@link InstanceModel#CAPTURE_RESTART}).
     *
     * @return true when the record was settled and owes no start; false when the daemon did not answer, or when what
     *         the record owes (a take-back, a put back, a start) failed and its state says so
     */
    boolean settleInterrupted(int instanceId) {
        if (!settleProtectedStatus(instanceId)) {
            return false;
        }
        Row row = liveRow(instanceId);
        return row == null || !Boolean.TRUE.equals(row.get(InstanceModel.CAPTURE_RESTART))
            || startOwedByCapture(resolve(instanceId));
    }

    /**
     * Starts at boot the workload a backup's capture stopped, as the capture would have, unless it runs already; the
     * mark is cleared once the daemon answered, before the start, so a start that fails holds it in error for that
     * cause and is not tried again, and one the daemon did not answer is asked again at a later settle.
     *
     * @return whether it runs; false when the daemon did not answer or the start failed
     */
    private boolean startOwedByCapture(@NonNull Resolved resolved) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        this.leases.requireFence(resolved.serverId());
        InstanceStatus live;
        try {
            live = resolved.liveStatus();
        } catch (RuntimeException unanswered) {
            return false;   // refusing to answer is not evidence; the mark stays for the next settle
        }
        if (live.state() == ContainerState.UNREACHABLE) {
            return false;
        }
        owesCaptureStart(instanceId, false);
        if (live.running()) {
            return true;
        }
        try {
            TenantWrites.inAuthorizedOperation(() -> startCaptured(instanceId));
            Blast.log("INSTANCE: started", resolved.row().get(InstanceModel.NAME), "again, which a backup had stopped"
                + " for its snapshot when a restart of Hohenheim cut it off");
            return true;
        } catch (RuntimeException notStarted) {
            try {
                InstanceOperationGuard.stampError(this.leases, instanceId, resolved.serverId(),
                    resolved.row().get(InstanceModel.NAME), HohenheimActivityAction.WORKLOAD_START_FAILED,
                    "it ran before its backup stopped it for its snapshot, which a restart of Hohenheim cut off, and"
                        + " could not be started again - " + HohenheimViolations.reasonOf(notStarted));
            } catch (RuntimeException fenced) {
                notStarted.addSuppressed(fenced);
            }
            Blast.log("INSTANCE: could not start", resolved.row().get(InstanceModel.NAME),
                "again after its interrupted backup -", notStarted.getMessage());
            return false;
        }
    }

    /** Marks that a backup's capture stopped the running workload and owes it its start, or that it tried it. */
    static void owesCaptureStart(int instanceId, boolean owes) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.CAPTURE_RESTART, owes)
            .assign(InstanceModel.UPDATED_AT, Now.instant())
            .updateAll();
    }

    /**
     * Settle one dead-controller {@code capturing}/{@code restoring} record, or one an in-place restore or the making
     * of a new app left recorded.
     *
     * A capture never changes the payload it reads, so the settle takes DAEMON truth
     * (a killed native-lane capture leaves the workload running, a killed cold-lane one
     * leaves it stopped). An interrupted RESTORE may have half-written the volume, so it
     * settles to {@code error} without asking the daemon -- the workload's presence says
     * nothing about the payload's integrity, and an operator must decide; a folder's move between storage areas, which
     * holds it restoring too, is undone by its journal instead (FolderAreaMoves.settleInterrupted), and so is an
     * in-place restore by the way back it recorded (InstanceSnapshots.settleInterruptedRestore), also when it handed
     * its app back and its put back failed or was cut off; one that handed its app back otherwise stands
     * (InstanceSnapshots.endHandedBack). A new app a restore or a copy was making and that never landed is taken back
     * whole (InstanceBackups.takeBackUnlanded).
     *
     * @return true when the record was settled; false when the daemon did not answer, or when what the record owes
     *         (a take-back, a put back, a start) failed and its state says so
     */
    private boolean settleProtectedStatus(int instanceId) {
        // An application owns no container to resolve: the restore of its kept folders it records is settled by the
        // folders' own journal, its serving release started as it stands (ApplicationFolderRestore).
        Row stored = liveRow(instanceId);
        // Only its folders' restore: one recording a way back of named volumes (an older lane) is settled below as it
        // was recorded. The backup a restore took first is no way back of its own: its folders' journal settles it.
        // AIDEV-NOTE: until 2026-12-17 a recorded backup sent an app's restore of a backup below, the lane of a
        // container's volumes, so the journal of what it fetched and put back was never read after a restart.
        if (stored != null && InstanceKinds.isReleaseManaged(stored.get(InstanceModel.KIND))
                && stored.get(InstanceModel.RESTORE_SETTLED) != null
                && stored.get(InstanceModel.RESTORE_WAY_BACK) == null) {
            this.leases.requireFence(HostModel.canonicalHostId(stored.get(InstanceModel.HOST_ID)));
            return ApplicationFolderRestore.settleInterrupted(stored);
        }
        Resolved resolved = resolve(instanceId);
        Row row = resolved.row();
        if (Boolean.TRUE.equals(row.get(InstanceModel.LANDING))) {
            this.leases.requireFence(resolved.serverId());
            return new InstanceBackups(this).takeBackUnlanded(instanceId);
        }
        String status = row.get(InstanceModel.STATUS);
        boolean capturing = InstanceModel.STATUS_CAPTURING.equals(status);
        boolean restoreRecorded = row.get(InstanceModel.RESTORE_SETTLED) != null;
        if (!capturing && !InstanceModel.STATUS_RESTORING.equals(status)) {
            if (!restoreRecorded) {
                return true;   // settled by someone else meanwhile
            }
            this.leases.requireFence(resolved.serverId());
            return Boolean.TRUE.equals(row.get(InstanceModel.RESTORE_PUT_BACK))
                ? InstanceSnapshots.settleInterruptedRestore(this, resolved)
                : InstanceSnapshots.endHandedBack(this, resolved);
        }
        String settled;
        if (capturing) {
            InstanceStatus live;
            try {
                live = resolved.liveStatus();
            } catch (RuntimeException unreachable) {
                return false;   // refusing to answer is not evidence; defer
            }
            settled = live.running()
                ? InstanceModel.STATUS_RUNNING : InstanceModel.STATUS_STOPPED;
        } else {
            // A folder's move between areas holds the record restoring too: its journal undoes it as it ran, and an
            // in-place restore's record puts back what it replaced.
            this.leases.requireFence(resolved.serverId());
            if (FolderAreaMoves.settleInterrupted(this, resolved)) {
                return true;
            }
            if (restoreRecorded) {
                return InstanceSnapshots.settleInterruptedRestore(this, resolved);
            }
            settled = InstanceModel.STATUS_ERROR;
        }
        this.leases.requireFence(resolved.serverId());
        if (InstanceModel.STATUS_ERROR.equals(settled)) {
            // A restore a controller restart cut off: its cause row says so, and is the settle's record.
            InstanceOperationGuard.stampError(this.leases, instanceId, resolved.serverId(), row.get(InstanceModel.NAME),
                HohenheimActivityAction.WORKLOAD_RESTORE_INTERRUPTED, null);
        } else {
            InstanceOperationGuard.stamp(this.leases, instanceId, resolved.serverId(),
                settled, row.get(InstanceModel.NAME));
            History.event(Models.get(InstanceModel.class), instanceId, Change.fact(
                HohenheimActivityAction.SETTLED_INTERRUPTED, Map.of(HohenheimActivityAction.FROM_KEY, status,
                    HohenheimActivityAction.TO_KEY, settled)));
        }
        Blast.log("INSTANCE: settled interrupted", status, "state of",
            row.get(InstanceModel.NAME), "->", settled);
        return true;
    }

    /**
     * Destroy the workload AND the data its volumes hold.
     *
     * AIDEV-NOTE: a SEPARATE verb from {@link #destroy}, not a boolean on it, because the
     * two have different consequences and different confirmations. An ordinary destroy is
     * recoverable in the only sense that matters -- the bytes are still on the host, and a
     * re-created instance mounts them again. This one is not, which is why its surface
     * asks the operator to type the instance's name.
     *
     * @return the host paths that were removed
     * @throws Violations naming whatever refused; the volumes are removed only AFTER the
     *         container is verifiably gone, so a failed destroy never takes the data with it
     */
    public @NonNull List<String> destroyWithData(int instanceId) {
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.DESTROY);
        return operation(instanceId, () -> destroyWithDataNow(instanceId), true);
    }

    /** {@link #destroyWithData}'s body; the caller holds the operation lock. */
    private @NonNull List<String> destroyWithDataNow(int instanceId) {
        // Trashed included: removing a destroyed record's data is this verb's whole point.
        Row row = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
        if (row == null) {
            throw InstanceOperationLock.notFound(instanceId);
        }
        // A trashed record too: its data are what a backup being sent reads.
        InstancePurges.requireNotSending(row);
        // AIDEV-NOTE: an ALREADY destroyed record still has its data, and that is the whole
        // reason an ordinary destroy keeps it. "I deleted the workspace last week, now
        // remove its files" has to work, so the container teardown is conditional and the
        // volume removal is not -- an unconditional destroy() here refused with
        // instance_not_found and left the bytes on the host forever.
        if (!InstanceModel.SOFT_DELETE.isTrashed(row)) {
            destroy(instanceId);
        }
        List<String> removed = removeEverythingKept(row);
        History.event(Models.get(InstanceModel.class), instanceId, Change.fact(HohenheimActivityAction.DELETED_DATA,
            Map.of(HohenheimActivityAction.REMOVED_KEY, List.copyOf(removed))));
        Blast.log("INSTANCE: deleted data of", row.get(InstanceModel.NAME), "-",
            removed.isEmpty() ? "nothing to remove" : String.join(", ", removed));
        return removed;
    }

    /**
     * Removes everything a trashed or verifiably stopped instance keeps beside its row: its checkout, its folders and
     * named volumes, and its variables; shared by delete with data and the trash's permanent delete.
     *
     * @return the folders and named volumes removed or observed absent
     */
    static @NonNull List<String> removeEverythingKept(@NonNull Row row) {
        int instanceId = row.get(InstanceModel.ID);
        // A checkout outlives no delete; this also clears one a record trashed by an older controller left behind.
        GitCheckout.discard(InstanceModel.MODEL_ID, instanceId);
        if (ComputerBackupsKind.isPlace(row)) {
            ComputerCare.removeCopies(instanceId);
        }
        List<String> removed = removeData(row);
        // Its variables are its data too: a record deleted with its data keeps none a list could still name.
        InstanceVariables.removeAllOwn(instanceId);
        if (ComputerBackupsKind.isPlace(row)) {
            ComputerBackups.forget(instanceId);
        }
        return removed;
    }

    /**
     * Removes what an instance whose workload is verifiably gone kept on its host: every declared folder, and the named
     * volumes no move carried yet (owner-verified by the daemon); its rows of them go too. An application's are its
     * releases' as well: each release its destroys took to the trash gives up its kept image volumes, the old volumes a
     * remake of it kept and its named volumes, as a container's own delete with its data does. What its restores left
     * goes too (InstanceSnapshots.removeLeftWithData).
     *
     * @return the folders and named volumes removed or observed absent, and what its restores left that was removed
     * @throws Violations {@code instance_data_destroy_failed} when the daemon refused, {@code
     *                    restore_left_remove_failed} naming what its restores left that stays
     */
    public static @NonNull List<String> removeData(@NonNull Row row) {
        int instanceId = row.get(InstanceModel.ID);
        String serverName = HostModel.canonicalNameOf(row.get(InstanceModel.HOST_ID));
        List<String> removed = new ArrayList<>(removeNamedVolumes(row, serverName));
        removed.addAll(InstanceVolumes.destroyAll(instanceId, serverName));
        // The old volumes a removal of its container kept rather than remove unread are its data too: read anew, as
        // the destroy just before this may have noted more.
        KeptOldVolumes.remove(instanceId);
        // What its restores left (copies of its volumes, volumes filled beside, folder copies unpacked) is its data
        // too, named nowhere once the record is gone: one that stays refuses, naming it, and claims nothing gone.
        removed.addAll(InstanceSnapshots.removeLeftWithData(instanceId));
        // AIDEV-NOTE: only releases in the trash, each of which its destroy verified gone
        // (ApplicationReleases.destroyFor trashes a release after its container): a live one keeps its data.
        if (InstanceKinds.isReleaseManaged(row.get(InstanceModel.KIND))) {
            for (Row release : ApplicationReleases.destroyedInstances(instanceId)) {
                removed.addAll(removeData(release));
            }
        }
        return removed;
    }

    /**
     * Remove the NAMED daemon volumes an instance's deployment created, owner-verified
     * per volume by the driver; the rootfs-stateful drivers own none.
     *
     * AIDEV-NOTE: this is the half "Delete with data" never delivered (F5, 2026-08-29):
     * {@link InstanceVolumes#destroyAll} only knows the host-directory rows, while a
     * docker container's {@code volumes} setting materializes {@code <handle>-vol-<name>}
     * daemon volumes that survived every delete-with-data, dialog wording notwithstanding.
     * The spec is derived from the STORED settings (never {@link #resolve}, which refuses
     * a soft-deleted record, and this verb must work on one), and the driver refuses a
     * same-named volume the daemon does not attribute to this record.
     *
     * @return the materialized volume names that were removed or observed absent
     * @throws Violations {@code instance_data_destroy_failed} when the daemon refused
     */
    private static @NonNull List<String> removeNamedVolumes(@NonNull Row row,
                                                            @NonNull String serverName) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(row);
        // An application runs no container of its own: its releases' are removed by their own rows (removeData).
        if (handler == null || handler.releaseManaged()) {
            return List.of();
        }
        // A kind whose named volumes are its owner's (a stack service's, scoped to its stack) leaves them to the
        // owner's own delete: a live sibling row mounts the same volumes.
        boolean ownersVolumes = switch (handler.namedVolumes()) {
            case KEPT -> true;
            case MOVED, NONE -> false;
        };
        Map<String, String> logical = ownersVolumes ? Map.of() : InstanceSnapshots.logicalVolumes(row);
        InstanceRuntime runtime = handler.runtimeFor(serverName);
        if (!(runtime instanceof VolumeSnapshotSupport volumes)) {
            return List.of();
        }
        InstanceSpec spec = Objects.requireNonNull(storedSpec(row));
        List<String> removed = new ArrayList<>();
        try {
            if (!logical.isEmpty()) {
                volumes.removeVolumesForRestore(spec, logical, logical.keySet());
                removed.addAll(spec.volumes().keySet());
            }
            // The volumes its image keeps are its own whoever's its named volumes are: by its handle and its labels.
            removed.addAll(volumes.removeImageVolumes(spec));
        } catch (IOException e) {
            throw HohenheimViolations.instanceRefusal("instance_data_destroy_failed", row, e);
        }
        return removed;
    }

    /**
     * The spec of a stored instance, trashed included, made of its stored settings by its kind
     * ({@link InstanceKindHandler#storedSpecFor}): what a removal of its daemon side reads; null for a record of no
     * known kind.
     *
     * AIDEV-NOTE: never {@link #resolve}, which refuses a soft-deleted record; the published ports, whose container
     * part may name a variable the stored settings never substitute, are no part of it (found 2026-11-30: a delete with
     * data answered an unanswered-port error after the app was gone). A container app whose named volumes were never
     * moved onto folders mounts them again, by the one derivation of their names (ContainerVolumeMoves).
     */
    public static @Nullable InstanceSpec storedSpec(@NonNull Row row) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(row);
        if (handler == null) {
            return null;
        }
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(row));
        settings.remove(PublishedPort.FIELD);
        return ContainerVolumeMoves.namedVolumeSpec(row, handler.storedSpecFor(row.get(InstanceModel.ID), settings));
    }

    /**
     * Stop and deploy again, in one verb.
     *
     * AIDEV-NOTE: THE restart composition, and there is exactly one: the restart operation
     * ({@code InstanceOperations.RESTART}) runs it from every surface, and so does a container following its app's
     * new version (AppImageFollowers). It used to live
     * inline in the scheduled power action and nowhere else, so the CMS surface
     * that wanted a restart button had to either hand-roll the pair (two independent
     * gate checks, two toasts, and a UI-side window where the workload is down with
     * nothing recording why) or grow a schedule to press it. The pair belongs to the
     * service every surface funnels through.
     * Both halves ask {@link HohenheimCapabilities#POWER} themselves; this method deliberately
     * adds no gate of its own, so a restart can never be a wider door than a stop.
     */
    public void restart(int instanceId) {
        restart(instanceId, DeployTrigger.SYSTEM);
    }

    /**
     * {@link #restart(int)} on a named trigger, for the surfaces where a person asked.
     *
     * AIDEV-NOTE: a record that owns its container restarts HALT-THEN-DEPLOY since 2026-11-23: every gate of the
     * deploy first, then the halt, then the create, and no {@code stopped} is written in between. Its stop and its
     * deploy are still recorded, so a person's Restart reads the same; what changed is that a controller stopped or
     * killed between the two halves leaves a record that claims {@code running} over a container that is gone, which
     * the status sweep corrects and restarts (or reports), instead of a {@code stopped} no boot could tell from an
     * operator's Stop. A workspace that deploys its source restarts so too since 2026-12-28, on the checkout it has as
     * its {@link #start} does: stopped and deployed, it was down for its whole checkout and build.
     *
     * AIDEV-NOTE: a release-managed app RELEASES FIRST, while its live release still serves: a changed variable or
     * source is a new health-gated release, and one refused (its image cannot be made, its candidate is unhealthy)
     * refuses the restart with the live release running. Only an app whose release is unchanged is then stopped and
     * started from the image it has. On Gobelijn (2026-12-16 18:04) a restart after a variable change stopped the live
     * container first and left the site down 18 minutes while the release's image build failed.
     */
    public void restart(int instanceId, @NonNull DeployTrigger trigger) {
        restart(instanceId, trigger, Bring.START);
    }

    /**
     * {@link #restart(int, DeployTrigger)}, its deploy half bringing the workload up as {@code bring} says: a
     * restart that must run the workload anew (a container following its app's new version) is {@link Bring#RENEW},
     * refused before its halt for an app whose named volumes are not moved.
     *
     * @return false when the system's own restart waited out the app's move ({@link MoveWork#waitsOut}): nothing ran
     */
    public boolean restart(int instanceId, @NonNull DeployTrigger trigger, @NonNull Bring bring) {
        if (MoveWork.waitsOut(liveRow(instanceId), trigger)) {
            return false;
        }
        // ONE hold across both halves: another operation must not land between the stop
        // and the start and find the workload down for a reason nobody recorded.
        operation(instanceId, () -> {
            Row row = liveRow(instanceId);
            if (row != null && InstanceKinds.isReleaseManaged(row.get(InstanceModel.KIND))) {
                // Unchanged: its serving release restarts as a container of its own does, every gate before the halt.
                Row serving = deployNow(instanceId, trigger, Bring.RENEW).unchanged() == null ? null
                    : ApplicationReleases.ownedServing(instanceId);
                if (serving != null) {
                    int servingId = serving.get(InstanceModel.ID);
                    ApplicationReleases.inScopeUnchecked(instanceId, () -> restart(servingId, trigger, Bring.START));
                    ApplicationUpstreams.invalidate(instanceId);
                }
            } else if (deploysSourceFirst(row)) {
                start(instanceId, trigger);
            } else {
                admitDeploy(instanceId, trigger, bring);
                deployWorkloadNow(instanceId, trigger, null, Halt.WHEN_READY, bring);
            }
            return null;
        });
        return true;
    }

    /** @return whether that apply reaches the running workload without a restart, as its runtime says */
    public boolean bringsInPlace(int instanceId, InstanceResize.@NonNull Apply apply) {
        return switch (apply) {
            case NONE, RESTART -> false;
            case REACH -> true;
            case CEILINGS -> !releaseManaged(instanceId) && resolve(instanceId).runtime().updatesCeilingsInPlace();
            case PORTS -> bringsInPlace(instanceId, InstanceResize.Apply.CEILINGS)
                && resolve(instanceId).runtime().updatesPublicationsInPlace();
        };
    }

    /**
     * Bring a live workload's saved memory and cpu ceilings to its daemon: in place where its runtime updates them so
     * ({@link InstanceRuntime#updatesCeilingsInPlace}), nothing restarting, else by a deploy that makes it anew.
     *
     * @throws Violations the deploy's refusal, or the daemon's refusal of the in-place update in its words
     */
    public void applyCeilings(int instanceId) {
        // Its deploy is the system's: an app in a move converges its stored ceilings at its next start.
        if (MoveWork.waitsOut(liveRow(instanceId), DeployTrigger.SYSTEM)) {
            return;
        }
        operation(instanceId, () -> {
            Resolved resolved = resolve(instanceId);
            // Stopped between the save's commit and this apply: the next start converges the stored ceilings.
            if (!InstanceResize.isLive(resolved.row().get(InstanceModel.STATUS))) {
                return null;
            }
            if (!resolved.runtime().updatesCeilingsInPlace()) {
                deploy(instanceId, DeployTrigger.SYSTEM);
                return null;
            }
            HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.POWER);
            try {
                resolved.runtime().updateCeilings(resolved.spec());
            } catch (IOException refused) {
                throw DeployFailure.refusal(resolved.row(), refused);
            }
            return null;
        });
    }

    /**
     * Bring a live workload's saved published ports, and its ceilings with them, to its daemon: in place where its
     * runtime updates both so ({@link PortPublications#updateInPlace}), nothing restarting, its claims settled to what
     * the daemon publishes after; else by a deploy that makes it anew.
     *
     * AIDEV-NOTE: both facts are asked because the in-place lane writes the ceilings too: a runtime taking ports in
     * place but not ceilings would lose a ceiling saved beside a port.
     *
     * @throws Violations the claim's refusal, the deploy's, or the daemon's refusal of the in-place update in its words
     */
    public void applyPublications(int instanceId) {
        if (MoveWork.waitsOut(liveRow(instanceId), DeployTrigger.SYSTEM)) {
            return;
        }
        operation(instanceId, () -> {
            Resolved resolved = resolve(instanceId);
            if (!InstanceResize.isLive(resolved.row().get(InstanceModel.STATUS))) {
                return null;
            }
            if (!resolved.runtime().updatesPublicationsInPlace() || !resolved.runtime().updatesCeilingsInPlace()) {
                deploy(instanceId, DeployTrigger.SYSTEM);
                return null;
            }
            HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.POWER);
            try {
                PortPublications.updateInPlace(resolved, instanceId);
            } catch (PortPublications.PublicationMismatch stopped) {
                // The verification stopped the workload: settled as a failed deploy, its claims released.
                throw failedDeploy(resolved, instanceId, stopped, null, Bring.RENEW);
            } catch (IOException refused) {
                // The daemon kept the definition it had, so the workload runs on as it was.
                throw DeployFailure.refusal(resolved.row(), refused);
            }
            // A game address rides the game port's host port, which this may have moved.
            GameDomains.afterInstanceDeploy(instanceId);
            return null;
        });
    }

    /**
     * Bring a live workload's saved change of who may reach it to its server's kernel, nothing restarting: its ports
     * as they are held and its list, written again (PortReach); a stopped workload takes it at its next start.
     *
     * @throws Violations the kernel's refusal in its words; the workload runs on with the rules it had
     */
    public void applyReach(int instanceId) {
        if (MoveWork.waitsOut(liveRow(instanceId), DeployTrigger.SYSTEM)) {
            return;
        }
        operation(instanceId, () -> {
            Resolved resolved = resolve(instanceId);
            if (!InstanceResize.isLive(resolved.row().get(InstanceModel.STATUS))) {
                return null;
            }
            try {
                PortReach.apply(resolved, instanceId, PortPublications.heldSpec(resolved, instanceId));
            } catch (IOException refused) {
                throw DeployFailure.refusal(resolved.row(), refused);
            }
            return null;
        });
    }

    /**
     * {@link #restart} without the kind folds, for the source-deploying lane that IS one
     * of those folds -- see {@link #deployWorkload}. It is a deploy, so the workload comes back on its declared image,
     * which the caller made present ({@link #prepareImage}).
     *
     * @return the status the workload came back with
     */
    @NonNull InstanceStatus restartWorkload(int instanceId) {
        return operation(instanceId, () -> deployWorkloadNow(instanceId, DeployTrigger.SYSTEM, null,
            Halt.IMAGE_READY, Bring.RENEW));
    }

    /**
     * Load the record and resolve its kind handler, host, variables and spec (variables
     * merge into the env and substitute inside the command -- see InstanceVariables).
     *
     * AIDEV-NOTE: a blank image is NOT refused here (since 2026-10-12): every verb resolves, and only a path that
     * creates a workload from the spec asks {@link Resolved#requireImage}. Refusing here made an imageless record's
     * detach, stop and destroy answer "an image is required before this instance can be deployed".
     *
     * @throws Violations for a missing/trashed record or an unknown kind
     */
    public Resolved resolve(int instanceId) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        if (row == null) {
            throw InstanceOperationLock.notFound(instanceId);
        }
        InstanceKindHandler handler = InstanceKinds.handlerOf(row);
        if (handler == null) {
            throw Violations.ofField("kind", row.get(InstanceModel.KIND),
                HohenheimMicrocopy.VIOLATIONS.of("instance_kind_unknown")
                    .withArg("kind", String.valueOf((Object) row.get(InstanceModel.KIND))));
        }
        Map<String, Object> settings = InstanceModel.settingsOf(row);
        InstanceVariables instanceVariables = new InstanceVariables();
        Map<String, String> declared = instanceVariables.valuesFor(instanceId);
        // An attached managed database's connection family is DERIVED here, at resolve
        // time, and stored nowhere -- the property DatabaseEnvInjection exists to keep, and
        // the reason a rotated credential needs no rewrite of any settings map. It sits
        // UNDER everything the operator authored (see applyToSettings) and rides
        // Resolved.variables(), so it substitutes into command, cloud_init and staged
        // config files exactly like a declared variable does.
        // What the tier that owns the workload gives it (InstancePreStartHook.environment) lies under that family.
        Map<String, String> derived = InstanceVariables.layered(InstancePreStartHooks.environment(row),
            DatabaseEnvInjection.envForInstance(instanceId, null));
        Map<String, String> variables = InstanceVariables.layered(derived, declared);
        settings = instanceVariables.applyToSettings(settings, declared, derived);
        // A container that takes its image from an app runs what that app serves NOW: injected here, in the one place
        // a spec is built, so nothing is copied onto the record and nothing can drift. A refusal leaves the image as
        // stored (empty for every container the write guard admitted) and rides Resolved, so a create answers in its
        // words and a stop or delete still resolves.
        AppImageFollowers.Source source = AppImageFollowers.sourceOf(row);
        if (source != null && source.refusal() == null) {
            settings = new LinkedHashMap<>(settings);
            settings.put(InstanceKindFields.IMAGE, source.image());
            settings.remove("tag");
        }
        InstanceSpec spec = handler.specFor(instanceId, settings);
        // The record's pinned resolved image identity rides the spec: a driver that
        // resolves by fingerprint recreates an ABSENT workload from the pin, never by
        // re-resolving the mutable alias (cleared on image change by the write hook). A
        // container following an app never: its pin is what it ran, not what it must run.
        String pinned = row.get(InstanceModel.IMAGE_FINGERPRINT);
        if (source == null && pinned != null && !pinned.isBlank()) {
            spec = spec.withImageFingerprint(pinned);
        }
        // THE canonical host key -- null folds to the local daemon, any other spelling
        // was already normalized onto servers.id by the model's beforeValidate hook.
        int serverId = HostModel.canonicalHostId(row.get(InstanceModel.HOST_ID));
        String serverName = HostModel.nameOf(serverId);
        // The kind's declared runtime must MATCH the host's declared runtime before any
        // client is built: a docker kind resolved against an incus host (or vice versa)
        // is a named refusal, never a client aimed at the wrong daemon.
        Row server = Models.get(HostModel.class).findById(serverId);
        String hostRuntime = server != null ? HostModel.runtimeOf(server)
            : HostModel.RUNTIME_DOCKER;
        InstanceKinds.requireRuntimeMatch(serverName, hostRuntime, handler.supportedRuntimes());
        return new Resolved(row, handler, runtimeFor(handler, serverName), spec, serverId,
            variables, settings, source == null ? null : source.refusal());
    }

    /**
     * Build the kind's driver for a host, turning an UNADDRESSABLE host into a NAMED
     * refusal.
     *
     * AIDEV-NOTE: found 2026-08-07 while lowering the database tier. Client construction
     * can throw on its own -- {@code HostKeys.sshArgv} refuses an unpinned host or one
     * with no client identity with a HostTrustException, which is an IllegalStateException
     * -- and that escaped {@link #resolve} raw, so deploy/stop/destroy of an instance on
     * such a host produced a bare 500 instead of telling the operator to scan and confirm
     * the host key. This class's whole contract is "refusals are named Violations, never a
     * bare 500", so the gap was a contradiction of its own docblock, not a missing nicety.
     *
     * AIDEV-NOTE: package-visible since 2026-08-12. The migration lane builds
     * DESTINATION runtimes too (survey and submit), and bypassing this funnel let an
     * unpinned SSH host's HostTrustException escape destinationsFor raw -- ONE
     * unpinnable host in the estate 500ed the whole migrate page.
     *
     * @throws Violations {@code instance_host_unreachable}, naming the host and the reason
     */
    static @NonNull InstanceRuntime runtimeFor(@NonNull InstanceKindHandler handler,
                                               @NonNull String serverName) {
        try {
            return handler.runtimeFor(serverName);
        } catch (Violations alreadyNamed) {
            throw alreadyNamed;
        } catch (RuntimeException unaddressable) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_host_unreachable")
                .withArg("name", serverName)
                .withArg("reason", HohenheimViolations.reasonOf(unaddressable)));
        }
    }

    /**
     * Runs {@code body} holding the record's claim, for work outside this package that spans several verbs (a move to
     * another server); re-entrant on this thread, so the verbs it calls take the same claim again.
     *
     * @throws Violations {@code instance_operation_in_progress} when another operation holds the record
     */
    public <T> T holdingClaim(int instanceId, @NonNull Supplier<T> body) {
        return this.operations.exclusive(instanceId, InstanceOperationLock.Contention.REFUSE, body);
    }

    /**
     * Stamps the app as moving to another server of the cluster ({@link InstanceModel#MOVE_TO}): migrating, so nothing
     * starts, deploys or changes it here until its move settles; for work holding its claim.
     *
     * AIDEV-NOTE: an outcome the claim's earlier verbs staged (the capture's) is written first, so it neither stands as
     * the status before nor lands over the stamp when the claim is released.
     *
     * @return the status it had before the stamp, which a move taken back restores
     */
    public @NonNull String markMovingAway(int instanceId, @NonNull String target, @NonNull String targetName,
                                          boolean restart) {
        MoveWork.marking();
        this.operations.settle(instanceId);
        Row row = Objects.requireNonNull(liveRow(instanceId), "the app moving away");
        String before = row.get(InstanceModel.STATUS);
        InstanceOperationGuard.stampMovingAway(this.leases, instanceId, HostModel.canonicalHostId(
            row.get(InstanceModel.HOST_ID)), target, targetName, restart, String.valueOf((Object) row.get(
            InstanceModel.NAME)));
        return before;
    }

    /**
     * Ends a move between servers that left the app here: {@code status} (what it was before the move stamped it),
     * its in-flight fact cleared, written at once so the caller may start it again under the claim it holds.
     */
    public void clearMovingAway(int instanceId, @NonNull String status) {
        Row row = Objects.requireNonNull(liveRow(instanceId), "the app that stays");
        InstanceOperationGuard.clearMovingAway(this.leases, instanceId, HostModel.canonicalHostId(
            row.get(InstanceModel.HOST_ID)), status, String.valueOf((Object) row.get(InstanceModel.NAME)));
        this.operations.settle(instanceId);
    }

    /**
     * Runs {@code settle} for the app when no operation holds it, under its host's lease borrowed as a boot settle
     * borrows it (BootSettle), so a live move's claim keeps its window to itself.
     *
     * @return false when an operation held the app, or a rival controller its host, and nothing ran
     */
    public boolean settleWhenIdle(int instanceId, @NonNull Runnable settle) {
        Row row = liveRow(instanceId);
        Integer serverId = row == null ? null : row.get(InstanceModel.HOST_ID);
        boolean[] idle = {false};
        Runnable guarded = () -> idle[0] = this.operations.runIfIdle(instanceId, settle);
        if (serverId == null) {
            guarded.run();
            return idle[0];
        }
        return BootSettle.underBorrowedHostLease(this.leases, HostModel.canonicalHostId(serverId), guarded)
            && idle[0];
    }
}
