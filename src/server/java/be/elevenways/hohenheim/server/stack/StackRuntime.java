package be.elevenways.hohenheim.server.stack;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.RuntimeImageBuilds;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.StackDeploymentModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.DockerReclaim;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Lifecycle entry point for managed stacks: explicit deploy/stop/rollback (never
 * save-triggered), one worker per stack so operations on the same stack serialize
 * while different stacks proceed in parallel, and status refresh with alerting on
 * health transitions.
 *
 * AIDEV-NOTE: stack accountability lives HERE, in the one funnel, for the reason
 * {@link be.elevenways.hohenheim.server.instance.InstanceService} states for instance
 * power: the surfaces would each need their own copy, and the status write is a
 * set-based {@code updateAll} that records nothing, so only an explicit
 * {@code History.event} makes the operation answerable.
 * What made the stack tier the LAST silent tier is the thread hop: every operation runs
 * on the stack's own worker and {@code Accountability} is a ThreadLocal, so a row
 * written there is unattributed system work unless the dispatching thread's execution
 * context is captured and re-entered -- which {@link #onLane} does for every hop of
 * {@link #onWorker} and {@link #submitAsync}, sync and async. WHICH surface acted stays answerable through the
 * activity row's own {@code origin} column: {@code web} for a panel action, {@code
 * system} for the adoption and boot-recovery callers.
 */
public class StackRuntime {





    /** {@link #runDeploy}'s reason for a rollback (the deployment record's own word). */
    private static final String REASON_ROLLBACK = "rollback";

    private static final StackRuntime INSTANCE = new StackRuntime();

    /** How long {@link #stopWorkers} waits for one interrupted worker to end. */
    private static final long WORKER_STOP_TIMEOUT_MS = 10_000L;

    private final ConcurrentHashMap<Integer, JobRunner> workers = new ConcurrentHashMap<>();

    /** The stack id whose worker the current thread IS, for re-entrant onWorker calls. */
    private static final ThreadLocal<Integer> CURRENT_STACK = new ThreadLocal<>();
    private final Function<String, DockerClient> clientFor;
    private final @Nullable Datasource datasource;

    private StackRuntime() {
        HostService servers = new HostService();
        this.clientFor = servers::clientFor;
        this.datasource = null;
    }

    /** Test seam: fixed Docker client and datasource, synchronous helpers below. */
    public StackRuntime(@NonNull DockerClient docker, @NonNull Datasource datasource) {
        this.clientFor = serverName -> docker;
        this.datasource = datasource;
    }

    public static @NonNull StackRuntime get() {
        return INSTANCE;
    }

    // -- async admin operations ----------------------------------------------

    /**
     * Queue a deploy of the stack's CURRENT records.
     *
     * AIDEV-NOTE: the deployment row is minted HERE, at queue time, and handed to the
     * worker -- never first inside {@code runDeploy}. The QA pass of 2026-08-29 found a
     * stack reading "Failed" with "No deployments yet": whatever killed that first attempt
     * did so before the worker's own record existed, and the boot sweep then stamped the
     * status without a row to carry the reason. A queued intent now always has a row, and
     * every path that settles it ({@code runDeploy}, the worker guard in
     * {@code submitAsync}, {@link #resetInterruptedDeploys}) finalizes that same row.
     */
    public void deployAsync(int stackId, @NonNull String reason) {
        Integer recordId = scoped(() -> StackDeploymentRecords.started(stackId, reason));
        setStatus(stackId, StackModel.STATUS_DEPLOYING);
        submitAsync(stackId, () -> runDeploy(stackId, reason, null, recordId), recordId);
    }

    /** Queue a re-deploy of the newest successful deployment's spec snapshot. */
    public void rollbackAsync(int stackId) {
        Integer recordId = scoped(() -> StackDeploymentRecords.started(stackId, REASON_ROLLBACK));
        setStatus(stackId, StackModel.STATUS_DEPLOYING);
        submitAsync(stackId, () -> {
            StackSpec snapshot = scoped(() -> latestSnapshot(stackId));
            if (snapshot == null) {
                String failure = "No successful deployment to roll back to";
                Blast.log("STACK: no successful deployment to roll back to for stack", stackId);
                // Nothing was touched, so "failed" would lie about possibly-healthy
                // containers: release the deploying claim and recompute from live state, THEN settle the row (see
                // runDeploy on the order).
                setStatus(stackId, StackModel.STATUS_INACTIVE);
                refreshStatus(stackId);
                scoped(() -> {
                    StackDeploymentRecords.finished(stackId, recordId, false,
                        DeployFailure.NOTHING_TO_ROLL_BACK.said(Map.of()), "FAILED: " + failure + '\n', null);
                    return null;
                });
                return;
            }
            runDeploy(stackId, REASON_ROLLBACK, snapshot, recordId);
        }, recordId);
    }

    /** Queue a stop of every stack container (reverse dependency order). */
    public void stopAsync(int stackId) {
        submitAsync(stackId, () -> {
            try {
                runStop(stackId);
            } catch (Exception e) {
                Blast.log("STACK: stop failed for stack", stackId, "-", reasonOf(stackId, e));
                refreshStatus(stackId);
            }
        });
    }

    // -- synchronous operations ----------------------------------------------
    // Every synchronous operation ALSO runs on the stack's worker: a caller-thread
    // Docker mutation racing a queued deploy is exactly the interleaving the
    // one-worker-per-stack design exists to prevent.

    /** Deploy synchronously (tests, scripted use); throws on failure. */
    public void deploy(int stackId, @NonNull String reason) throws IOException {
        Integer recordId = scoped(() -> StackDeploymentRecords.started(stackId, reason));
        IOException failure = onWorker(stackId, () -> runDeploy(stackId, reason, null, recordId));
        if (failure != null) {
            throw failure;
        }
    }

    /** Roll back synchronously to the newest successful snapshot; throws on failure. */
    public void rollback(int stackId) throws IOException {
        StackSpec snapshot = scoped(() -> latestSnapshot(stackId));
        if (snapshot == null) {
            throw new DeployFailure.Named(DeployFailure.NOTHING_TO_ROLL_BACK,
                "No successful deployment to roll back to", Map.of());
        }
        Integer recordId = scoped(() -> StackDeploymentRecords.started(stackId, REASON_ROLLBACK));
        IOException failure = onWorker(stackId,
            () -> runDeploy(stackId, REASON_ROLLBACK, snapshot, recordId));
        if (failure != null) {
            throw failure;
        }
    }

    /** Stop synchronously; throws on failure. */
    public void stop(int stackId) throws IOException {
        onWorker(stackId, () -> {
            if (!runStop(stackId)) {
                throw new IOException("Stack " + stackId + " does not exist");
            }
            return null;
        });
    }

    /**
     * The stop ITSELF, shared by both surfaces so neither can be the audited one.
     *
     * @return false when the stack does not exist (the async caller's silent no-op)
     */
    private boolean runStop(int stackId) throws IOException {
        StackSpec spec = scoped(() -> teardownSpec(stackId));
        if (spec == null) {
            return false;
        }
        stopServices(spec);
        setStatus(stackId, StackModel.STATUS_STOPPED);
        recordSettled(stackId, Change.fact(HohenheimActivityAction.STOPPED));
        return true;
    }

    /**
     * Remove every owned container and the network; owned volumes only when
     * {@code removeVolumes}. Used by record deletion. Serializes behind any
     * queued deploy so the queued work cannot recreate containers after this
     * removed them.
     *
     * The worker is deliberately NOT retired: removing it from the map opens a
     * window where a concurrent submission mints a SECOND lane (two threads
     * mutating the same Docker resources) or is refused by a stopped one after
     * a queue-time status claim (a permanently wedged "deploying" row). An idle
     * lane per ever-touched stack id holds no thread, so keeping it costs nothing.
     */
    public void destroy(int stackId, boolean removeVolumes) throws IOException {
        destroy(stackId, removeVolumes, UnfinishedDestroys.Policy.AUTOMATIC);
    }

    /**
     * {@link #destroy(int, boolean)}, every service's workload destroyed under {@code policy}: the stack's requested
     * Delete is the one way to retry a workload whose destroy was left unfinished.
     */
    public void destroy(int stackId, boolean removeVolumes, UnfinishedDestroys.@NonNull Policy policy)
            throws IOException {
        onWorker(stackId, () -> {
            // Unordered on purpose: a broken dependency graph must not make a stack
            // undeletable, and teardown does not need the order.
            StackSpec spec = scoped(() -> teardownSpec(stackId));
            if (spec == null) {
                return null;
            }
            destroyServices(spec, removeVolumes, policy);
            setStatus(stackId, StackModel.STATUS_INACTIVE);
            return null;
        });
    }

    /**
     * Boot sweep: a deploy interrupted by a crash or restart must not own the status
     * forever -- {@code refreshStatus} defers to a "running" deploy, so a stale
     * {@code deploying} row would disable monitoring and alerting permanently.
     */
    public void resetInterruptedDeploys() {
        List<Row> stuck = scoped(() -> Models.get(StackModel.class)
            .find().where(StackModel.STATUS.eq(StackModel.STATUS_DEPLOYING)).all());
        for (Row stack : stuck) {
            Integer stackId = stack.get(StackModel.ID);
            Blast.log("STACK: deploy of stack", stackId,
                "was interrupted by a restart; recomputing status from live containers");
            // The row the interrupted deploy left "running" settles as FAILED with the one reason a restart can give,
            // so the Deployments tab explains the stack's failed status; the stack lets go of deploying first, as
            // every deployment row settles (runDeploy).
            setStatus(stackId, StackModel.STATUS_FAILED);
            scoped(() -> StackDeploymentRecords.failRunning(stackId, INTERRUPTED_BY_RESTART));
            refreshStatus(stackId);
        }
    }

    /** The line the log of a deployment the controller restarted under ends with; its words are DeployFailure.INTERRUPTED. */
    public static final String INTERRUPTED_BY_RESTART =
        "Interrupted by a controller restart before it could finish";

    /** Run a stack operation on its worker and wait, unwrapping the checked failure.
     *  Re-entrant: a call from within the same stack's worker runs inline, so worker
     *  tasks (a rollback's status refresh) never deadlock the single lane. */
    private <T> T onWorker(int stackId, @NonNull Callable<T> body) throws IOException {
        if (Integer.valueOf(stackId).equals(CURRENT_STACK.get())) {
            try {
                return body.call();
            } catch (IOException | RuntimeException | Error direct) {
                throw direct;
            } catch (Exception other) {
                throw new IOException(String.valueOf(other), other);
            }
        }
        Object[] result = new Object[1];
        Exception[] failure = new Exception[1];
        try {
            workerFor(stackId).runAsync(onLane(() -> {
                CURRENT_STACK.set(stackId);
                try {
                    result[0] = body.call();
                } catch (Exception thrown) {
                    failure[0] = thrown;
                } finally {
                    CURRENT_STACK.remove();
                }
            })).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while operating on stack " + stackId, e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IOException(String.valueOf(cause), cause);
        }
        if (failure[0] instanceof IOException io) {
            throw io;
        }
        if (failure[0] instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure[0] != null) {
            throw new IOException(String.valueOf(failure[0]), failure[0]);
        }
        @SuppressWarnings("unchecked")
        T typed = (T) result[0];
        return typed;
    }

    /**
     * How many containers currently carry the stack's ownership label, decided on
     * its worker (the rename gate must not interleave with a running operation).
     *
     * @throws IOException when the stack is unknown or Docker cannot answer
     */
    public int ownedContainerCount(int stackId) throws IOException {
        return onWorker(stackId, () -> {
            StackSpec spec = scoped(() -> teardownSpec(stackId));
            if (spec == null) {
                throw new IOException("Stack " + stackId + " does not exist");
            }
            return liveWorkloadCount(spec);
        });
    }

    /** Live per-service states, best-effort; empty when the stack is unknown. */
    public @NonNull Map<String, ServiceState> serviceStates(int stackId) {
        try {
            return onWorker(stackId, () -> {
                // Unordered: an admin page must still show live state for a stack whose
                // dependency graph is currently invalid.
                StackSpec spec = scoped(() -> teardownSpec(stackId));
                if (spec == null) {
                    return Map.of();
                }
                try {
                    return serviceStates(spec);
                } catch (Exception e) {
                    return Map.of();
                }
            });
        } catch (IOException e) {
            return Map.of();
        }
    }

    /**
     * Recompute and persist the stack's aggregate status from live container states,
     * alerting on a transition into degraded/failed. Runs ON the stack's worker: a
     * monitor tick that read "active" just before a stop or deploy must never stomp
     * the operation's own status with a stale aggregate mid-mutation.
     *
     * @return the persisted status
     */
    public @NonNull String refreshStatus(int stackId) {
        try {
            return onWorker(stackId, () -> refreshStatusOnWorker(stackId));
        } catch (IOException e) {
            Blast.log("STACK: status refresh failed for stack", stackId, "-", e.getMessage());
            return StackModel.STATUS_INACTIVE;
        }
    }

    private @NonNull String refreshStatusOnWorker(int stackId) {
        Row stack = scoped(() -> Models.get(StackModel.class).findById(stackId));
        if (stack == null) {
            return StackModel.STATUS_INACTIVE;
        }
        String previous = stack.get(StackModel.STATUS);
        if (StackModel.STATUS_DEPLOYING.equals(previous)) {
            return previous;   // a running deploy owns the status until it finishes
        }

        StackSpec spec = scoped(() -> StackSpec.fromRecordsUnordered(stack));
        Map<String, ServiceState> states;
        try {
            // Even a spec with ZERO services runs the live status: the label sweep can
            // still surface orphaned containers of deleted services, and reading such a
            // stack as "inactive" would unlock renaming and orphan them permanently.
            states = serviceStates(spec);
        } catch (Exception e) {
            Blast.log("STACK: status refresh failed for stack", stackId, "-", e.getMessage());
            return previous != null ? previous : StackModel.STATUS_INACTIVE;
        }
        String next = states.isEmpty() ? StackModel.STATUS_INACTIVE : aggregate(states, previous);

        if (!next.equals(previous)) {
            setStatus(stackId, next);
            boolean turnedBad = (StackModel.STATUS_DEGRADED.equals(next) || StackModel.STATUS_FAILED.equals(next))
                && StackModel.STATUS_ACTIVE.equals(previous);
            if (turnedBad) {
                // The states that TRIGGERED the transition, not a fresh Docker round-trip
                // that may already show something else.
                Alerts.trySend(NotificationEvents.STACK_HEALTH, Alerts.about(StackModel.MODEL_ID, stackId),
                    HohenheimMicrocopy.ALERT.of(StackModel.STATUS_FAILED.equals(next) ? "stack_failed_subject"
                        : "stack_degraded_subject").withArg("name", spec.name()),
                    HohenheimMicrocopy.ALERT.of("stack_unhealthy_body").withArg("states", tokens(states)));
            }
        }
        return next;
    }

    /** Refresh every enabled stack's status (the scheduled monitor's body). */
    public void refreshAllStatuses() {
        List<Row> stacks = scoped(() -> Models.get(StackModel.class)
            .find().where(StackModel.ENABLED.eq(true)).all());
        for (Row stack : stacks) {
            refreshStatus(stack.get(StackModel.ID));
        }
    }

    // -- volume purge ---------------------------------------------------------

    /**
     * Tear the stack down and destroy every volume it owns: the operator's way to
     * reclaim the disk a stack's DATA occupies. The containers must GO, not merely
     * stop -- Docker refuses to remove a volume attached to any container, stopped
     * ones included, so a stop-only purge would fail on every mounted volume. The
     * next deploy recreates everything from the records, minus the data.
     *
     * External (adopted) volumes never carry our ownership label and survive.
     *
     * @throws IOException when the stack does not exist, or Docker refuses
     */
    public void purgeVolumes(int stackId) throws IOException {
        onWorker(stackId, () -> {
            StackSpec spec = scoped(() -> teardownSpec(stackId));
            if (spec == null) {
                throw new IOException("Stack " + stackId + " does not exist");
            }
            // Not a Delete: the stack survives a purge, so a held workload keeps its budget for the stack's Delete.
            destroyServices(spec, true, UnfinishedDestroys.Policy.AUTOMATIC);
            setStatus(stackId, StackModel.STATUS_INACTIVE);
            recordSettled(stackId, Change.fact(HohenheimActivityAction.VOLUMES_PURGED));
            return null;
        });
    }

    /** Queue a stop-and-purge of the stack's owned volumes. */
    public void purgeVolumesAsync(int stackId) {
        submitAsync(stackId, () -> {
            try {
                purgeVolumes(stackId);
            } catch (Exception e) {
                Blast.log("STACK: volume purge failed for stack", stackId, "-", reasonOf(stackId, e));
                refreshStatus(stackId);
            }
        });
    }

    // -- disk reclaim ---------------------------------------------------------

    /**
     * Reclaim superseded and dangling images on every daemon that hosts a stack, and say for every host what was done.
     * {@link DockerReclaim} owns the rules; this owns the WIRING -- which image
     * references count as declared, which is every image any stack service names on
     * that server, enabled or not (a disabled stack's image must stay pinned so
     * re-enabling it does not have to re-pull).
     *
     * Deliberately NOT on a stack worker: image storage is per DAEMON, not per
     * stack, so there is no stack whose queue this belongs in. Deploys are kept
     * safe by the in-flight check instead: a server with a DEPLOYING stack is
     * skipped, and the sweep re-checks before every removal (a deploy claims its
     * status before it pulls, so a mid-pull image can never be swept).
     *
     * AIDEV-NOTE: a host running no stack is left alone by the stack pass ({@link SweepSkip#NO_STACK}): the attribution
     * set is what stacks declare, and an app's superseded images include the release images its rollback deploys again,
     * which no sweep may remove. Sweeping app hosts is a decision of its own, not a widening of this set. The second
     * pass is that decision for ONE repository: every Docker host's built runtime images
     * (RuntimeImageBuilds.REPOSITORY), of which it keeps every runtime image's current one and every one a release
     * there records it stands on, so an old recipe's image goes once no release uses it.
     *
     * @param minimumAge images younger than this are kept
     * @param includeUnattributed also remove images carrying no reference at all
     * @return one sweep per host, in host order: what it removed, or why it was left alone or not finished (a daemon
     *         that cannot be connected to or does not answer is logged and said, never failing the others' sweep)
     */
    public @NonNull List<Sweep> reclaimImages(@NonNull Duration minimumAge, boolean includeUnattributed) {
        Map<String, Set<String>> referencesByServer = scoped(this::declaredImagesByHost);
        Set<String> servers = new LinkedHashSet<>(scoped(() -> {
            List<String> names = new ArrayList<>();
            for (Row server : Models.get(HostModel.class).find().orderBy(HostModel.ID, SortOrder.ASC).all()) {
                names.add(String.valueOf((Object) server.get(HostModel.NAME)));
            }
            return names;
        }));
        servers.addAll(referencesByServer.keySet());
        List<Sweep> sweeps = new ArrayList<>();
        Instant now = Now.instant();

        for (String serverName : servers) {
            sweeps.add(this.sweepOn(serverName, referencesByServer.get(serverName), minimumAge, includeUnattributed,
                now));
        }
        return sweeps;
    }

    /** @param references the images its stacks declare, null for a host running no stack */
    private @NonNull Sweep sweepOn(@NonNull String serverName, @Nullable Set<String> references,
                                   @NonNull Duration minimumAge, boolean includeUnattributed, @NonNull Instant now) {
        DockerReclaim.Outcome runtime = null;
        try {
            runtime = this.reclaimRuntimeImages(serverName, minimumAge, now);
            if (references == null) {
                return new Sweep(serverName, null, SweepSkip.NO_STACK, runtime);
            }
            if (deployInFlightOn(serverName)) {
                Blast.log("STACK: image reclaim skipped on server", serverName, "- deploy in flight");
                return new Sweep(serverName, null, SweepSkip.DEPLOYING, runtime);
            }
            DockerReclaim reclaim = new DockerReclaim(this.daemonOf(serverName), minimumAge, includeUnattributed,
                () -> deployInFlightOn(serverName));
            return new Sweep(serverName, reclaim.reclaimImages(references, now), null, runtime);
        } catch (IOException e) {
            Blast.log("STACK: image reclaim failed on server", serverName, "-", e.getMessage());
            return new Sweep(serverName, null, SweepSkip.UNREACHABLE, runtime);
        }
    }

    /**
     * The second pass on one host: its built runtime images that no runtime image's recipe and no release there keep.
     *
     * @return what it removed; null on a host that runs no Docker
     * @throws IOException when its daemon cannot be connected to or does not answer
     */
    private DockerReclaim.@Nullable Outcome reclaimRuntimeImages(@NonNull String serverName,
                                                                 @NonNull Duration minimumAge, @NonNull Instant now)
            throws IOException {
        RuntimeImageBuilds.Kept kept = scoped(() -> {
            Row server = Models.get(HostModel.class).findByName(serverName);
            return server == null || !HostModel.runsDocker(server) ? null : RuntimeImageBuilds.keptOn(serverName);
        });
        if (kept == null) {
            return null;
        }
        return new DockerReclaim(this.daemonOf(serverName), minimumAge, false, null)
            .reclaimRepositories(RuntimeImageBuilds.REPOSITORY, kept.references(), kept.imageIds(), now);
    }

    /**
     * AIDEV-NOTE: a host with no pinned key, no client key or an SSH store that cannot be written refuses unchecked
     * (HostKeys), before its daemon is asked anything. Between hosts that is one more host left alone: thrown on, it
     * ended the cleanup of every other host, the nightly one included (2026-12-16 to 2026-12-22).
     *
     * @throws IOException when Hohenheim cannot connect to the host's daemon
     */
    private @NonNull DockerClient daemonOf(@NonNull String serverName) throws IOException {
        try {
            return this.clientFor.apply(serverName);
        } catch (RuntimeException refused) {
            throw new IOException(HohenheimViolations.reasonOf(refused), refused);
        }
    }

    /**
     * What the image cleanup did on one host.
     *
     * @param outcome what the stack pass removed, null when the host was left alone
     * @param skipped why the stack pass left it alone, null when it was swept
     * @param runtime what the runtime image pass removed, null when it did not run there
     */
    public record Sweep(@NonNull String server, DockerReclaim.@Nullable Outcome outcome, @Nullable SweepSkip skipped,
                        DockerReclaim.@Nullable Outcome runtime) {

        /** @return the sweep in words: what it removed and reclaimed (none said as 0), or why the host was left */
        public @NonNull Microcopy words() {
            if (this.skipped != null) {
                return this.skipped.words(this.server);
            }
            DockerReclaim.Outcome done = this.outcome == null ? DockerReclaim.Outcome.EMPTY : this.outcome;
            return HohenheimMicrocopy.STACK.of("image_sweep_host").withArg("name", this.server)
                .withArg("removed", done.removed()).withArg("bytes", done.bytes()).withArg("left", done.skipped());
        }

        /** @return every sweep in words: the totals, then each host's own clauses */
        public static @NonNull Microcopy said(@NonNull List<Sweep> sweeps) {
            DockerReclaim.Outcome total = DockerReclaim.Outcome.EMPTY;
            List<Microcopy> hosts = new ArrayList<>(sweeps.size());
            for (Sweep sweep : sweeps) {
                if (sweep.outcome() != null) {
                    total = total.plus(sweep.outcome());
                }
                hosts.add(sweep.words());
                if (sweep.runtime() != null) {
                    total = total.plus(sweep.runtime());
                    hosts.add(HohenheimMicrocopy.STACK.of("image_sweep_runtime_images").withArg("name", sweep.server())
                        .withArg("removed", sweep.runtime().removed()).withArg("bytes", sweep.runtime().bytes())
                        .withArg("left", sweep.runtime().skipped()));
                }
            }
            return HohenheimMicrocopy.STACK.of("image_sweep_done").withArg("removed", total.removed())
                .withArg("bytes", total.bytes()).withArg("hosts", List.copyOf(hosts));
        }
    }

    /** Why the image cleanup left a host alone. */
    public enum SweepSkip {

        /** No stack runs there: only the images stacks declare are the sweep's to remove. */
        NO_STACK("image_sweep_no_stack"),

        /** A stack deploys there now, and the pull may be under way. */
        DEPLOYING("image_sweep_deploying"),

        /** Its Docker daemon could not be connected to, or did not answer, maybe after part of its images went. */
        UNREACHABLE("image_sweep_unreachable");

        private final String key;

        SweepSkip(@NonNull String key) {
            this.key = key;
        }

        /** @return why the host was left alone, naming it */
        public @NonNull Microcopy words(@NonNull String server) {
            return HohenheimMicrocopy.STACK.of(this.key).withArg("name", server);
        }
    }

    /** Whether any stack on this server is currently deploying (or rolling back). */
    private boolean deployInFlightOn(@NonNull String serverName) {
        return scoped(() -> !Models.get(StackModel.class).find()
            .where(StackModel.HOST_ID.eq(HostModel.canonicalHostId(serverName)))
            .where(StackModel.STATUS.eq(StackModel.STATUS_DEPLOYING))
            .all().isEmpty());
    }

    /** Every image reference declared by a stack service, grouped by the stack's server. */
    private @NonNull Map<String, Set<String>> declaredImagesByHost() {
        Map<String, Set<String>> byServer = new LinkedHashMap<>();
        for (Row stack : Models.get(StackModel.class).find().all()) {
            // AIDEV-NOTE: the pre-FK version keyed on the raw server_name STRING and
            // SKIPPED blank/null ones, so a "local by omission" stack's image references
            // never entered the keep set beside an explicit "local" stack's -- the
            // two-spellings bug class. The canonical FK folds them into one host.
            String serverName = HostModel.nameOf(stack.get(StackModel.HOST_ID));
            Set<String> references = byServer.computeIfAbsent(serverName, key -> new LinkedHashSet<>());
            for (Row service : Models.get(StackServiceModel.class)
                    .findByStackId(stack.get(StackModel.ID))) {
                String image = service.get(StackServiceModel.IMAGE);
                if (image != null && !image.isBlank()) {
                    references.add(image.trim());
                }
            }
        }
        return byServer;
    }

    /**
     * Every service good = active; none running = failed (or stays stopped after an
     * explicit stop); a mix = degraded. Which state is good is {@link ServiceState#good()}.
     */
    private static @NonNull String aggregate(@NonNull Map<String, ServiceState> states, @Nullable String previous) {
        int good = 0;
        for (ServiceState state : states.values()) {
            if (state.good()) {
                good++;
            }
        }
        if (good == states.size()) {
            return StackModel.STATUS_ACTIVE;
        }
        if (good == 0) {
            return StackModel.STATUS_STOPPED.equals(previous)
                ? StackModel.STATUS_STOPPED : StackModel.STATUS_FAILED;
        }
        return StackModel.STATUS_DEGRADED;
    }

    /** @return the states as an operator reads them in an alert: each service with its state's token */
    private static @NonNull String tokens(@NonNull Map<String, ServiceState> states) {
        Map<String, String> tokens = new LinkedHashMap<>();
        states.forEach((service, state) -> tokens.put(service, state.token()));
        return String.valueOf(tokens);
    }

    // -- internals -------------------------------------------------------------

    /**
     * Resolve records (or use the given snapshot), deploy, persist history and the
     * final status.
     *
     * @return the failure, or null on success (async callers log it, sync rethrow)
     */
    private @Nullable IOException runDeploy(int stackId, String reason, @Nullable StackSpec snapshot,
                                            @Nullable Integer queuedRecordId) {
        // Claim the status HERE, not only at queue time: a deploy queued behind another
        // one must re-claim it when it actually starts, or the monitor sees the first
        // deploy's "active" while containers are mid-replace and fires a false alert.
        setStatus(stackId, StackModel.STATUS_DEPLOYING);
        StringBuilder log = new StringBuilder();
        // The row was minted when the deploy was QUEUED; a queue-time persistence failure
        // (null) gets one more try here, so a settled deploy is never row-less by accident.
        Integer recordId = queuedRecordId != null
            ? queuedRecordId : scoped(() -> StackDeploymentRecords.started(stackId, reason));
        try {
            StackSpec spec = snapshot != null ? snapshot : scoped(() -> currentSpec(stackId));
            if (spec == null) {
                throw new IOException("Stack " + stackId + " does not exist");
            }

            runDeployOnWorker(spec, line -> log.append(line).append('\n'));

            String specSnapshot = Zenit.DRY.stringify(spec.toMap());
            // AIDEV-NOTE: the stack lets go of its deploying status BEFORE the deployment row reads finished: a client
            // that waits for the row's outcome and acts on the stack at once (a stop applies only to an active stack)
            // is never turned away by the deploy it just read about. The same order on every settle below.
            setStatus(stackId, StackModel.STATUS_ACTIVE);
            scoped(() -> {
                StackDeploymentRecords.finished(stackId, recordId, true, null, log.toString(), specSnapshot);
                return null;
            });
            // The SETTLED operation, never the queued intent: a deploy that failed is
            // answered by its failed status and its deployment record, not by an
            // activity row claiming it happened (the instance tier's rule).
            recordSettled(stackId, REASON_ROLLBACK.equals(reason) ? Change.fact(HohenheimActivityAction.ROLLED_BACK)
                : Change.fact(HohenheimActivityAction.DEPLOYED, Map.of(HohenheimActivityAction.TRIGGER_KEY, reason)));
            return null;
        } catch (Throwable e) {
            // Throwable, not Exception: an Error thrown on the worker would otherwise
            // vanish into the executor's unread future and leave the status stuck.
            // Redacted at the append, through the stack's secrets: the in-memory log, the stored row, this log line
            // and the returned failure never hold the raw reason, which may quote a service's credential. A failure
            // DeployFailure recognises (a carry refused, a port taken) is stored in its words, never its own text.
            String safeFailure = scoped(() -> ConsoleRedaction.redactedReason(StackModel.MODEL_ID, stackId,
                HohenheimViolations.textOf(DeployFailure.storedReason(e))));
            log.append("FAILED: ").append(safeFailure).append('\n');
            setStatus(stackId, StackModel.STATUS_FAILED);
            scoped(() -> {
                StackDeploymentRecords.finished(stackId, recordId, false, DeployFailure.storedWords(e), log.toString(),
                    null);
                return null;
            });
            Blast.log("STACK: deploy failed for stack", stackId, "-", safeFailure);
            if (e instanceof Error error) {
                throw error;
            }
            return e instanceof IOException io ? io : new IOException(safeFailure, e);
        }
    }


    // -- the orchestration half (what did NOT lower) ---------------------------

    /**
     * How long a dependency may take to reach its declared condition. Compose semantics,
     * kept in the PRODUCT tier: an instance answers "is this workload running/healthy",
     * while "may this workload start yet" is a statement about OTHER records.
     */
    private static final long CONDITION_POLL_MS = 500;
    private static final long STARTED_WAIT_CAP_MS = 30_000;
    private static final long HEALTHY_WAIT_BASE_MS = 120_000;

    /**
     * Deploy every enabled service as an owned instance, in dependency order, gating each
     * on its declared conditions -- and destroy the workloads of services that left the
     * records first, so a renamed service's old container cannot hold the host port the
     * new one is about to claim.
     */
    private void runDeployOnWorker(@NonNull StackSpec spec, @NonNull Consumer<String> log)
            throws IOException {
        log.accept("Deploying stack '" + spec.name() + "' (" + spec.services().size()
            + " services)");
        scoped(() -> {
            pruneOrphanedWorkloads(spec, log);
            return null;
        });

        for (StackSpec.ServiceSpec service : spec.services()) {
            awaitDependencies(spec, service, log);
            log.accept("Deploying service '" + service.name() + "' (" + service.image() + ")");
            IOException failure = scopedThrowing(() -> StackInstances.deploy(spec, service));
            if (failure != null) {
                throw failure;
            }
            log.accept("Started " + service.name());
        }

        // Only once every service owns an instance on its own network is the pre-lowering
        // shared network certainly unused; retiring it earlier would cut a still-running
        // legacy container off from its siblings.
        scoped(() -> {
            StackInstances.retireLegacyNetwork(spec);
            return null;
        });
        log.accept("Stack '" + spec.name() + "' deployed");
    }

    /**
     * Destroy the workloads of services this stack no longer declares: disabled ones, and
     * -- by ATTRIBUTION, across every stack -- ones whose record was deleted, which is the
     * only evidence left once the row is gone.
     */
    private void pruneOrphanedWorkloads(@NonNull StackSpec spec, @NonNull Consumer<String> log) {
        Set<Integer> wanted = new LinkedHashSet<>();
        for (StackSpec.ServiceSpec service : spec.services()) {
            wanted.add(service.serviceId());
        }
        for (Row service : Models.get(StackServiceModel.class).findByStackId(spec.stackId())) {
            Integer serviceId = service.get(StackServiceModel.ID);
            if (serviceId == null || wanted.contains(serviceId)
                    || StackInstances.owned(serviceId) == null) {
                continue;
            }
            log.accept("Removing the workload of disabled service '"
                + service.get(StackServiceModel.NAME) + "'");
            try {
                StackInstances.destroyFor(serviceId);
            } catch (IOException e) {
                log.accept("Could not remove it: " + e.getMessage());
            }
        }
        for (Row instance : Models.get(InstanceModel.class).find()
                .where(InstanceModel.GENERATED_FOR_MODEL.eq(StackServiceModel.MODEL_ID.toString()))
                .all()) {
            Integer serviceId = instance.get(InstanceModel.GENERATED_FOR_ID);
            if (serviceId == null
                    || Models.get(StackServiceModel.class).findById(serviceId) != null) {
                continue;
            }
            log.accept("Removing the workload of deleted service record " + serviceId);
            try {
                StackInstances.destroyFor(serviceId);
            } catch (IOException e) {
                log.accept("Could not remove it: " + e.getMessage());
            }
        }
    }

    /**
     * Block until every declared dependency of {@code service} reaches its condition.
     *
     * @throws IOException naming the dependency when it turns unhealthy or times out --
     *         a service whose dependency never came up must not start pretending it did
     */
    private void awaitDependencies(@NonNull StackSpec spec, StackSpec.@NonNull ServiceSpec service,
                                   @NonNull Consumer<String> log) throws IOException {
        for (StackSpec.DependsSpec dependency : service.dependsOn()) {
            StackSpec.ServiceSpec target = null;
            for (StackSpec.ServiceSpec candidate : spec.services()) {
                if (candidate.name().equals(dependency.service())) {
                    target = candidate;
                    break;
                }
            }
            if (target == null) {
                throw new DeployFailure.Named(DeployFailure.DEPENDENCY_UNKNOWN, "Service '" + service.name()
                    + "' depends on unknown or disabled service '" + dependency.service() + "'",
                    dependencyWords(service, dependency));
            }
            boolean needHealthy = StackServiceModel.CONDITION_HEALTHY.equals(dependency.condition());
            if (needHealthy && target.healthCmd() == null) {
                // A dependency gated on health whose target declares no check would wait
                // out its whole deadline and then fail: say so immediately, by name.
                throw new DeployFailure.Named(DeployFailure.DEPENDENCY_UNCHECKED, "Service '" + service.name()
                    + "' waits for '" + dependency.service() + "' to be healthy, but that service declares"
                    + " no health check", dependencyWords(service, dependency));
            }
            long deadline = Now.millis() + (needHealthy
                ? HEALTHY_WAIT_BASE_MS + target.healthStartPeriodSeconds() * 1000L
                : STARTED_WAIT_CAP_MS);
            log.accept("Waiting for '" + dependency.service() + "' to be "
                + (needHealthy ? "healthy" : "running"));

            int targetId = target.serviceId();
            while (true) {
                InstanceStatus status = scoped(() -> StackInstances.liveStatus(targetId));
                if (needHealthy
                    ? status.health() == InstanceStatus.HealthState.HEALTHY
                    : status.running()) {
                    break;
                }
                if (needHealthy && status.health() == InstanceStatus.HealthState.UNHEALTHY) {
                    throw new DeployFailure.Named(DeployFailure.DEPENDENCY_UNHEALTHY, "Dependency '"
                        + dependency.service() + "' became unhealthy", dependencyWords(service, dependency));
                }
                if (Now.millis() > deadline) {
                    throw new DeployFailure.Named(DeployFailure.DEPENDENCY_TIMED_OUT,
                        "Timed out waiting for dependency '" + dependency.service() + "' to become "
                            + (needHealthy ? "healthy" : "running") + " (state: " + ServiceState.of(status).token() + ")",
                        dependencyWords(service, dependency));
                }
                try {
                    Pace.sleep(Duration.ofMillis(CONDITION_POLL_MS), JobRunner::currentThreadStopping);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new DeployFailure.Named(DeployFailure.DEPENDENCY_WAIT_ENDED,
                        "Interrupted while waiting for dependency '" + dependency.service() + "'",
                        dependencyWords(service, dependency));
                }
                if (JobRunner.currentThreadStopping()) {
                    // The process stops: its pool's stop waits for this job, so the wait ends here, not at its bound.
                    throw new DeployFailure.Named(DeployFailure.DEPENDENCY_WAIT_ENDED,
                        "Stopped while waiting for dependency '" + dependency.service() + "'",
                        dependencyWords(service, dependency));
                }
            }
        }
    }

    /** @return the words a failed wait of {@code service} for {@code dependency} names them by */
    private static @NonNull Map<String, String> dependencyWords(StackSpec.@NonNull ServiceSpec service,
                                                                StackSpec.@NonNull DependsSpec dependency) {
        return Map.of("service", service.name(), "dependency", dependency.service());
    }

    /**
     * Hands these services of the stack to {@code start} in the order its deploy starts them, each once its declared
     * dependencies reached their condition as a deploy waits for them, with null, or with why a dependency kept it
     * down.
     *
     * AIDEV-NOTE: the one ordering of a stack's services (runDeployOnWorker's), which a server's ordered start follows
     * (ServerStarts) instead of a second one. A stack whose dependency graph no longer resolves hands its services
     * over in record order without waits, as its teardown resolves them: a broken graph never keeps a stack down after
     * its server started. A service the records no longer enable (disabled since) is handed over last, without waits.
     */
    public void inDependencyOrder(int stackId, @NonNull Set<Integer> serviceIds,
                                  @NonNull BiConsumer<Integer, @Nullable IOException> start) {
        Row stack = scoped(() -> Models.get(StackModel.class).findById(stackId));
        StackSpec spec = null;
        boolean ordered = true;
        if (stack != null) {
            try {
                spec = scoped(() -> StackSpec.fromRecords(stack));
            } catch (IllegalStateException broken) {
                spec = scoped(() -> StackSpec.fromRecordsUnordered(stack));
                ordered = false;
                Blast.log("STACK:", stack.get(StackModel.NAME), "- its services' dependencies do not resolve (",
                    broken.getMessage(), "), so they come back in record order, none waiting for another");
            }
        }
        Set<Integer> left = new LinkedHashSet<>(serviceIds);
        if (spec != null) {
            StackSpec resolved = spec;
            for (StackSpec.ServiceSpec service : resolved.services()) {
                if (!left.remove(service.serviceId())) {
                    continue;
                }
                IOException keptDown = null;
                if (ordered) {
                    try {
                        awaitDependencies(resolved, service, line -> Blast.log("STACK:", resolved.name(), "-", line));
                    } catch (IOException dependency) {
                        if (Thread.currentThread().isInterrupted() || JobRunner.currentThreadStopping()) {
                            // Stopped while it waited (a stopping Hohenheim): no refusal of the service, which keeps
                            // claiming its workload for the next sweep, and nothing after it is handed over.
                            return;
                        }
                        keptDown = dependency;
                    }
                }
                start.accept(service.serviceId(), keptDown);
            }
        }
        for (int serviceId : left) {
            start.accept(serviceId, null);
        }
    }

    /** Stop every service's workload, dependents first (reverse dependency order). */
    private void stopServices(@NonNull StackSpec spec) throws IOException {
        List<StackSpec.ServiceSpec> reversed = new ArrayList<>(spec.services());
        java.util.Collections.reverse(reversed);
        for (StackSpec.ServiceSpec service : reversed) {
            IOException failure = scopedThrowing(() -> {
                StackInstances.stop(service.serviceId());
                return null;
            });
            if (failure != null) {
                throw failure;
            }
        }
    }

    /**
     * Verified teardown of the whole stack: every owned workload (services still declared
     * AND ones whose row was disabled since), then the shared network, then -- only when
     * asked -- the volumes the stack's name scopes, and what each destroyed workload kept beside its row (the kept
     * volumes of its image, the old volumes its removals kept).
     */
    private void destroyServices(@NonNull StackSpec spec, boolean removeVolumes,
                                 UnfinishedDestroys.@NonNull Policy policy) throws IOException {
        List<StackSpec.ServiceSpec> reversed = new ArrayList<>(spec.services());
        java.util.Collections.reverse(reversed);
        Map<Integer, Integer> destroyed = new LinkedHashMap<>();
        for (StackSpec.ServiceSpec service : reversed) {
            Integer[] instance = new Integer[1];
            IOException failure = scopedThrowing(() -> {
                instance[0] = StackInstances.destroyFor(service.serviceId(), policy);
                return null;
            });
            if (failure != null) {
                throw failure;
            }
            destroyed.put(service.serviceId(), instance[0]);
        }
        // Services disabled or removed since the last deploy still own a workload; "destroy
        // the stack" must mean the whole stack, not just what the current spec declares.
        for (Map.Entry<Integer, Row> owned : scoped(() ->
                StackInstances.ownedByStack(spec.stackId())).entrySet()) {
            if (destroyed.containsKey(owned.getKey())) {
                continue;
            }
            Integer[] instance = new Integer[1];
            IOException failure = scopedThrowing(() -> {
                instance[0] = StackInstances.destroyFor(owned.getKey(), policy);
                return null;
            });
            if (failure != null) {
                throw failure;
            }
            destroyed.put(owned.getKey(), instance[0]);
        }
        StackInstances.removeNetwork(spec.serverName(), spec.name());
        if (removeVolumes) {
            // The last deployed snapshot joins the declared set: a mount dropped from the
            // records since then still names a volume the stack created.
            StackSpec deployed = scoped(() -> latestSnapshot(spec.stackId()));
            StackInstances.removeOwnedVolumes(spec,
                deployed != null ? List.of(deployed) : List.of());
            for (Map.Entry<Integer, Integer> each : destroyed.entrySet()) {
                if (each.getValue() == null) {
                    continue;
                }
                IOException failure = scopedThrowing(() -> {
                    StackInstances.removeDataOf(each.getKey(), each.getValue());
                    return null;
                });
                if (failure != null) {
                    throw failure;
                }
            }
        }
    }

    /** How many of the stack's owned workloads the daemon reports as present. */
    private int liveWorkloadCount(@NonNull StackSpec spec) {
        int live = 0;
        for (Integer serviceId : scoped(() ->
                StackInstances.ownedByStack(spec.stackId())).keySet()) {
            ContainerState state = scoped(() -> StackInstances.liveStatus(serviceId)).state();
            if (state != ContainerState.ABSENT) {
                live++;
            }
        }
        return live;
    }

    /**
     * Live per-service state, best-effort. Services whose record was disabled but whose
     * workload still exists are reported too, keyed by service id with {@link ServiceState#ORPHANED}:
     * records and reality disagree, and the operator must see that as degraded, not
     * active (which would also unlock renaming and orphan the workload for good).
     */
    private @NonNull Map<String, ServiceState> serviceStates(@NonNull StackSpec spec) {
        Map<String, ServiceState> states = new LinkedHashMap<>();
        Set<Integer> declared = new LinkedHashSet<>();
        for (StackSpec.ServiceSpec service : spec.services()) {
            declared.add(service.serviceId());
            states.put(service.name(),
                ServiceState.of(scoped(() -> StackInstances.liveStatus(service.serviceId()))));
        }
        for (Map.Entry<Integer, Row> owned : scoped(() ->
                StackInstances.ownedByStack(spec.stackId())).entrySet()) {
            if (!declared.contains(owned.getKey())) {
                states.put(String.valueOf(owned.getValue().get(InstanceModel.NAME)), ServiceState.ORPHANED);
            }
        }
        return states;
    }

    private @Nullable StackSpec currentSpec(int stackId) {
        Row stack = Models.get(StackModel.class).findById(stackId);
        return stack != null ? StackSpec.fromRecords(stack) : null;
    }

    /** Spec for stop/destroy: resolved without dependency ordering, so a broken graph
     *  can still be torn down. */
    private @Nullable StackSpec teardownSpec(int stackId) {
        Row stack = Models.get(StackModel.class).findById(stackId);
        return stack != null ? StackSpec.fromRecordsUnordered(stack) : null;
    }

    @SuppressWarnings("unchecked")
    private @Nullable StackSpec latestSnapshot(int stackId) {
        Row deployment = Models.get(StackDeploymentModel.class).findLatestSuccessful(stackId);
        if (deployment == null) {
            return null;
        }
        Object parsed = Zenit.DRY.parse(deployment.get(StackDeploymentModel.SPEC));
        if (!(parsed instanceof Map<?, ?> map)) {
            return null;
        }
        return StackSpec.fromMap((Map<String, Object>) map);
    }

    private void setStatus(int stackId, String status) {
        // ONE-column atomic write: a load-mutate-save here writes the whole stale row
        // back and silently reverts an admin's concurrent form save.
        scoped(() -> {
            Models.get(StackModel.class).find()
                .where(StackModel.ID.eq(stackId))
                .assign(StackModel.STATUS, status)
                .updateAll();
            return null;
        });
    }

    /** Queue fire-and-forget work on the stack's lane, stamped for re-entrant onWorker calls. */
    private void submitAsync(int stackId, @NonNull Runnable body) {
        submitAsync(stackId, body, null);
    }

    /**
     * Queue fire-and-forget work that owns a deployment row.
     *
     * AIDEV-NOTE: nobody reads the executor's future, so a Throwable escaping {@code
     * body} used to vanish with the stack left claiming "deploying" and the row (if any)
     * "running" forever -- exactly the row-less "Failed" the boot sweep then produced.
     * The guard is the LAST line of defence behind {@code runDeploy}'s own catch: it
     * settles the row and the status, logs, and never rethrows into the void.
     *
     * @param recordId the deployment row this work must settle, null when it has none
     */
    private void submitAsync(int stackId, @NonNull Runnable body, @Nullable Integer recordId) {
        workerFor(stackId).fireAndForget(onLane(() -> {
            CURRENT_STACK.set(stackId);
            try {
                body.run();
            } catch (Throwable e) {
                String failure = HohenheimViolations.reasonOf(e);
                if (recordId != null) {
                    setStatus(stackId, StackModel.STATUS_FAILED);
                }
                // Redacted through the stack's secrets; a null record id stores nothing.
                scoped(() -> {
                    StackDeploymentRecords.finished(stackId, recordId, false, DeployFailure.storedWords(e),
                        "FAILED: " + failure + '\n', null);
                    return null;
                });
                String safeFailure = scoped(() -> ConsoleRedaction.redactedReason(StackModel.MODEL_ID, stackId,
                    failure));
                Blast.log("STACK: queued work failed for stack", stackId, "-", safeFailure);
            } finally {
                CURRENT_STACK.remove();
            }
        }));
    }

    /**
     * Raise lane work to system authority inside the DISPATCHING thread's execution context, so a
     * tenant's stack operation stays attributed to the tenant.
     *
     * AIDEV-NOTE: the lane's JobRunner entry point captures the context on the caller's thread
     * and re-enters it around the work, and a stack operation was gated where it was asked for,
     * so it runs as system work on that caller's behalf ({@code ExecutionIdentity.onBehalfOf}).
     * Adoption and boot recovery dispatch from system threads and stay the system's.
     */
    private static @NonNull Runnable onLane(@NonNull Runnable work) {
        return () -> ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.STACK, work);
    }

    /** Record a SETTLED stack operation on the stack record, on the worker's datasource. */
    private void recordSettled(int stackId, @NonNull Change change) {
        scoped(() -> {
            History.event(Models.get(StackModel.class), stackId, change);
            return null;
        });
    }

    private JobRunner workerFor(int stackId) {
        // Lanes are never retired (see destroy): an idle serial lane lets its thread time out,
        // so a lane per ever-touched stack id costs next to nothing, and a daemon one never
        // holds the JVM open.
        return workers.computeIfAbsent(stackId, id -> JobRunner.createDaemonSerial("stack-" + id));
    }

    /**
     * Interrupts every stack's worker and waits for each, so no deploy still writes once the runtime closes the
     * datasource; idempotent.
     *
     * AIDEV-NOTE: an interrupted deploy is what a crash leaves behind, and the next boot's resetInterruptedDeploys
     * sweep settles it. A lane asked for afterwards is a fresh one: the stop is the process's last.
     */
    public void stopWorkers() {
        for (JobRunner worker : workers.values()) {
            worker.shutdown(JobRunnerGroup.StopMode.CANCEL);
        }
        for (Map.Entry<Integer, JobRunner> worker : workers.entrySet()) {
            if (!worker.getValue().stop(JobRunnerGroup.StopMode.CANCEL, WORKER_STOP_TIMEOUT_MS)) {
                Blast.log("STACKS: the worker of stack", worker.getKey(), "still ran",
                    WORKER_STOP_TIMEOUT_MS, "ms after the stop");
            }
        }
    }

    /** A scoped body that may fail the way the daemon work it wraps fails. */
    @FunctionalInterface
    private interface ThrowingWork<T> {
        T run() throws IOException;
    }

    /**
     * Run daemon work inside the datasource scope and hand back its failure instead of
     * throwing through {@link #scoped}, whose Db.run body cannot carry a checked exception.
     */
    private <T> @Nullable IOException scopedThrowing(@NonNull ThrowingWork<T> body) {
        return scoped(() -> {
            try {
                body.run();
                return null;
            } catch (IOException failure) {
                return failure;
            }
        });
    }

    /** @return a failure's reason redacted through the stack's secrets, for a log line */
    private @NonNull String reasonOf(int stackId, @NonNull Throwable failure) {
        return scoped(() -> ConsoleRedaction.reasonOf(StackModel.MODEL_ID, stackId, failure));
    }

    /** Run model access on the injected datasource when one is set (tests). */
    private <T> T scoped(@NonNull Supplier<T> body) {
        if (this.datasource == null) {
            return body.get();
        }
        Object[] result = new Object[1];
        Db.run(this.datasource, () -> result[0] = body.get());
        @SuppressWarnings("unchecked")
        T typed = (T) result[0];
        return typed;
    }
}
