package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.backup.borg.BorgAhead;
import be.elevenways.hohenheim.server.backup.computers.ComputerCare;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.NetworkPosture;
import be.elevenways.hohenheim.server.runtime.WorkloadLane;
import be.elevenways.hohenheim.server.runtime.WorkloadNetworks;
import be.elevenways.hohenheim.server.security.WorkloadNetwork;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.traffic.AppDestinations;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import be.elevenways.zenit.common.task.TaskStart;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * The reconciler that closes the Docker tiers' reboot window: every policied workload
 * network (instances, site releases, managed databases, stacks, link networks) is
 * re-checked against the daemon host's ACTUAL nftables, repaired through the verified
 * applier, and CONTAINED when the repair does not take.
 *
 * AIDEV-NOTE: renamed from VerifyDockerIsolation 2026-08-06 when the managed-process tier
 * joined it. The unit stopped being "a policied Docker network" -- a host process has no
 * network to key on, only its run-as uid -- and a class called ...Docker... sweeping host
 * processes is exactly the drift these notes exist to prevent. One mechanism, one schedule,
 * one repair-failure policy for every tier the Incus sweep does not own.
 *
 * AIDEV-NOTE: why a SWEEP and not only re-apply at start. Measured on daystrom
 * 2026-08-06 (real host reboot): Docker networks and their subnets survive a reboot,
 * nftables rules do not, and an unless-stopped container -- every stack service's
 * default -- is restarted by the DAEMON at boot, through no code path of ours. The
 * rebooted host served real HTTP from a stack container to a host-bound service while
 * {@code nft list table inet hohenheim_net} answered "No such file or directory".
 * Instances, site releases and managed databases carry NO restart policy, so they come
 * back stopped and re-apply on their next deploy/start -- but a sweep still covers them:
 * records saying RUNNING with chains missing is the same divergence one operator
 * {@code docker start} away from being live. A daemon restart alone does NOT open the
 * window (kernel state survives; also measured). Boot + five minutes, the
 * {@link VerifyIncusIsolation} shape: the window becomes bounded and self-closing
 * instead of lasting until the next deploy.
 *
 * AIDEV-NOTE: what happens when repair fails, per condition:
 * a host with enforcement OFF is reported unverifiable and nothing is stopped (the
 * pre-enforcement decision: deploy refuses, running workloads keep working); a kernel
 * that cannot be READ is reported unverifiable and nothing is stopped (refusing to
 * answer is not evidence of a leak, the Incus rule); only a workload whose divergence
 * is OBSERVED and whose re-apply is REFUSED is contained -- stacks and instances and
 * databases are stopped, link networks are severed by disconnecting their members
 * (both endpoints keep running on their own policied networks; the next deploy
 * re-attaches with the policy enforced). Repair runs first, so a transient failure
 * costs no availability; what is at stake otherwise is every other tenant on the host.
 */
public class VerifyWorkloadIsolation extends ScheduledTask {

    /** The task's catalog id, also the {@code system_task_history.task_type} its runs are stored under. */
    public static final Identifier ID = HohenheimIds.id("verify_workload_isolation");

    /**
     * One host's outcome; every list names workloads, never a bare count.
     *
     * @param why  why an unverifiable host could not be read, in words; null on a verifiable host or one the sweep
     *             cannot word
     * @param held workloads whose kernel listing stands as an earlier sweep said it (WorkloadNetworkPolicy.Kept#HELD):
     *             carried in the run's reports, never alerted again
     */
    public record HostOutcome(@NonNull String server, boolean verifiable,
                              @NonNull List<String> enforced, @NonNull List<String> repaired,
                              @NonNull List<String> contained, @NonNull List<String> errors,
                              @Nullable Microcopy why, @NonNull List<String> held) {

        /** An outcome with nothing held. */
        public HostOutcome(@NonNull String server, boolean verifiable, @NonNull List<String> enforced,
                           @NonNull List<String> repaired, @NonNull List<String> contained,
                           @NonNull List<String> errors, @Nullable Microcopy why) {
            this(server, verifiable, enforced, repaired, contained, errors, why, List.of());
        }

        /** An outcome with no worded reason and nothing held. */
        public HostOutcome(@NonNull String server, boolean verifiable, @NonNull List<String> enforced,
                           @NonNull List<String> repaired, @NonNull List<String> contained,
                           @NonNull List<String> errors) {
            this(server, verifiable, enforced, repaired, contained, errors, null);
        }
    }

    /** The escalation for one workload whose policy is diverged AND unrepairable. */
    public interface Containment {
        @NonNull String contain() throws Exception;
    }

    /**
     * One policied network the kernel must carry, with its declared egress, and what the destination reader needs of
     * it (AppDestinations).
     *
     * @param party      who its members are when it is a workload's own network, null for a link network
     * @param countedFor the app its outgoing connections count under, null when they are not counted
     * @param database   the database it links that app to, null for any other network
     */
    private record Expected(@NonNull String network, @NonNull Egress egress,
                            @NonNull String workload, @NonNull Containment containment,
                            AppDestinations.@Nullable Party party, @Nullable Integer countedFor,
                            @Nullable Integer database) {
    }

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull VerifyWorkloadIsolation newTask() {
        return new VerifyWorkloadIsolation();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        // Boot included: the reboot IS the trigger this sweep exists for, and the
        // daemon restarts unless-stopped containers before our controller is up.
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.bootAndCron("*/5 * * * *")),
            HohenheimRoles.Role.INSTANCES, HohenheimRoles.Role.STACKS,
            HohenheimRoles.Role.DATABASES, HohenheimRoles.Role.PROXY);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    /** How this sweep names itself to an operator, in alerts and in the failure it throws. */
    public static final String SWEEP = "Workload isolation";

    @Override
    public void executor(TaskContext ctx) {
        // A sweep this server's own stop cut short still says everything it did before the cut (S2): what it repaired
        // or cut off is said as always, only the verdict the stop killed is dropped (sweep's note).
        if (ctx.stopAtCheckpoint()) return;
        report(sweep(() -> IsolationFindings.draining(ctx))).publish(ctx);
        // The sweep takes a former Hohenheim's Borg away (sweepHelpers); this puts the present one where computers back
        // up, at the boot after an update first, before one of them would wait for it.
        BorgAhead.everywhere();
        ComputerCare.everywhere();
    }

    /**
     * Starts the sweep now, off its schedule, because the ports an app may reach its own host on changed.
     *
     * AIDEV-NOTE: a paused type (an operator's pause, a test lane's hold) starts nothing, as its schedule would not.
     * A sweep already under way may have checked some networks before the change committed; the next five-minute run
     * repairs those, because isEnforced compares the whole chain. A refused start (a client install keeps the task at
     * home) is logged and changes nothing else.
     */
    public static void sweepNow() {
        if (OffScheduleRuns.start(ID, "after the public ports changed") == TaskStart.RUNNING) {
            Blast.log(SWEEP, "was already running when the public ports changed; its next run applies them");
        }
    }

    /**
     * Translate one sweep's outcomes into what an operator must be told.
     *
     * AIDEV-NOTE: the split is structural, never a string match on the error text. An
     * UNVERIFIABLE host is one whose kernel we could not read at all (enforcement switched
     * off, no Docker client) -- nothing was stopped and nothing is claimed, so it rides the
     * transition-only tier. On a VERIFIABLE host the sweep DID read the kernel, so anything
     * left in errors() is a workload it could not verify or could not repair while its
     * neighbours keep running, and contained() means one was actually cut off: both are the
     * security-consequential half and alert every run. Parsing the messages to tell them
     * apart would re-couple this to wording that changes.
     *
     * @return the findings, publishable by the caller
     */
    public static @NonNull IsolationFindings report(@NonNull List<HostOutcome> outcomes) {
        IsolationFindings findings = new IsolationFindings(SWEEP);
        for (HostOutcome outcome : outcomes) {
            findings.host("WORKLOAD ISOLATION:", "", outcome.why(), outcome.server(), outcome.verifiable(),
                outcome.enforced(), outcome.repaired(), "CONTAINED", outcome.contained(), outcome.errors());
            findings.carried(outcome.server(), outcome.held());
        }
        return findings;
    }

    /** Sweep every non-Incus host's workloads plus this controller's processes. */
    public static @NonNull List<HostOutcome> sweep() {
        return sweep(IsolationFindings::serverStopping);
    }

    /**
     * {@link #sweep()}, asking {@code stopping} whether this server's own stop has begun each time a kernel read or a
     * repair fails: one that has drops that one verdict and judges no further workload or host.
     *
     * AIDEV-NOTE: a service stop kills the helper a read or a repair runs as (exit 143, 137): that failure is the stop,
     * not the kernel, and a sweep that judged it cut apps off during a deploy's restart (Starfleet 2026-12-04). A kill
     * from outside while the server is not stopping stays the finding it always was. Everything the sweep did before
     * the cut stays in the cut host's outcome and is published (S2): a workload it already cut off is stopped after the
     * restart too, and only this sweep's findings say why. Only a full sweep can retire destination accounting
     * for hosts it did not plan.
     */
    public static @NonNull List<HostOutcome> sweep(@NonNull BooleanSupplier stopping) {
        Map<Integer, List<Expected>> inventory = new LinkedHashMap<>();
        Map<Integer, List<String>> inventoryErrors = new LinkedHashMap<>();
        collectInstances(inventory, inventoryErrors);
        collectLinks(inventory);
        // A server where a backup's Borg helper may run for hours is swept for it even when none of its apps runs.
        for (String server : BorgBackups.sendingServers()) {
            Row row = Models.get(HostModel.class).findByName(server);
            if (row != null) {
                inventory.putIfAbsent(row.get(HostModel.ID), new ArrayList<>());
            }
        }

        List<HostOutcome> outcomes = new ArrayList<>();
        Set<Integer> planned = new HashSet<>();
        IsolationFindings.StopCut cut = new IsolationFindings.StopCut(stopping);
        for (Integer serverId : allKeys(inventory, inventoryErrors)) {
            Row server = Models.get(HostModel.class).findById(serverId);
            if (server != null && HostModel.isIncus(server)) {
                continue;   // the Incus tier has its own kernel-truth sweep
            }
            outcomes.add(sweepHost(serverId, inventory.getOrDefault(serverId, List.of()),
                inventoryErrors.getOrDefault(serverId, List.of()), planned, cut));
            if (cut.happened()) {
                Blast.log(SWEEP, "stopped judging at", HostModel.nameOf(serverId),
                    "- this server is stopping; what it did before is said");
                break;
            }
        }
        if (!cut.happened()) AppDestinations.retain(planned);
        return List.copyOf(outcomes);
    }

    // -- one host ---------------------------------------------------------------

    /**
     * AIDEV-NOTE: the destination accounting rides this sweep (AppDestinations.reconcile) because it reads the same
     * networks and the same kernel; it runs after the isolation verdicts, never changes one and never throws, so the
     * isolation chains are checked exactly as before and an accounting failure only reaches the dashboard.
     *
     * @param planned grows by the host when its destination plan is published
     * @param cut     whether this server's own stop cut the sweep short; a host it cut keeps what was done before
     */
    private static @NonNull HostOutcome sweepHost(int serverId, @NonNull List<Expected> expected,
                                                  @NonNull List<String> inventoryErrors,
                                                  @NonNull Set<Integer> planned,
                                                  IsolationFindings.@NonNull StopCut cut) {
        String name = HostModel.nameOf(serverId);
        // One pass over the host's networks: which of them reach the sandbox door is read once, not per network.
        WorkloadNetworkPolicy policy = WorkloadNetworkPolicy.forHost(name).pass();
        if (!policy.isEnabled()) {
            // The pre-enforcement decision: deploys refuse, running workloads keep
            // working, and the sweep says ON THE RECORD that it cannot verify them.
            List<String> errors = new ArrayList<>(inventoryErrors);
            errors.add("per-workload enforcement is off (security.nftables_enabled); "
                + (expected.size() == 1 ? "1 workload network" : expected.size() + " workload networks")
                + " can be neither verified nor repaired");
            return new HostOutcome(name, false, List.of(), List.of(), List.of(),
                List.copyOf(errors), IsolationFindings.enforcementOff(expected.size()));
        }
        DockerClient docker;
        try {
            docker = new HostService().clientFor(name);
        } catch (RuntimeException unreachable) {
            List<String> errors = new ArrayList<>(inventoryErrors);
            errors.add("no Docker client for this host: " + unreachable.getMessage());
            return new HostOutcome(name, false, List.of(), List.of(), List.of(),
                List.copyOf(errors), IsolationFindings.daemonUnreachable());
        }

        List<String> enforced = new ArrayList<>();
        List<String> repaired = new ArrayList<>();
        List<String> contained = new ArrayList<>();
        List<String> errors = new ArrayList<>(inventoryErrors);
        List<String> held = new ArrayList<>();
        AppDestinations.Planner planner = new AppDestinations.Planner(serverId, name, policy::publicPorts);
        for (Expected item : expected) {
            WorkloadNetwork network;
            Map<String, Object> inspect;
            try {
                if (docker.findNetworkByName(item.network()) == null) {
                    // No network at the daemon: nothing is attached to it, so there is
                    // nothing to protect; the next deploy recreates it WITH its policy.
                    continue;
                }
                inspect = docker.inspectNetwork(item.network());
                network = WorkloadNetwork.fromInspect(inspect);
            } catch (IOException | RuntimeException daemonBroken) {
                errors.add(item.workload() + ": daemon state unreadable, isolation"
                    + " UNCONFIRMED: " + daemonBroken.getMessage());
                // Its accounting is kept as it stands: an unreadable daemon is no reason to drop its counters.
                planner.unread(item.network());
                continue;
            }
            planner.network(network, inspect, item.party(), item.countedFor(), item.database());
            WorkloadNetworkPolicy.Reading reading;
            try {
                reading = policy.read(network, item.egress());
            } catch (IOException unreadable) {
                if (cut.cuts()) {
                    break;
                }
                // An unreadable kernel is "unverifiable", never "unenforced": nothing
                // is contained on a host that merely refuses to answer.
                errors.add(item.workload() + ": kernel unreadable, isolation"
                    + " UNCONFIRMED: " + unreadable.getMessage());
                continue;
            }
            WorkloadNetworkPolicy.Keeping keeping;
            try {
                keeping = policy.keep(reading);
            } catch (IOException unrepairable) {
                if (cut.cuts()) {
                    break;
                }
                // The declared refusal: observed diverged and unrepairable means the
                // workload does not stay reachable.
                errors.add(item.workload() + ": " + unrepairable.getMessage());
                try {
                    contained.add(item.containment().contain());
                } catch (Exception containFailed) {
                    errors.add(item.workload() + ": containment failed: "
                        + containFailed.getMessage());
                }
                continue;
            }
            // What was repaired says what it mended, so a real break is told from a kernel that lists otherwise.
            switch (keeping.kept()) {
                case ENFORCED -> enforced.add(item.workload());
                case REPAIRED -> {
                    repaired.add(item.workload());
                    Blast.log(SWEEP, "repaired", item.workload(), "-", keeping.difference());
                }
                case NOT_AS_WRITTEN -> errors.add(item.workload() + ": isolation not known, the kernel lists its"
                    + " chains otherwise than written and every rule is there: " + keeping.difference());
                case RETURNED -> errors.add(item.workload() + ": isolation not known, another writer puts back in its"
                    + " chains what the last repair took away, every rule there; not written again while so: "
                    + keeping.difference());
                case HELD -> held.add(item.workload() + ": isolation not known, the kernel lists its chains"
                    + " otherwise than written, unchanged since said: " + keeping.difference());
            }
        }
        sweepHelpers(name, docker, policy, enforced, repaired, contained, errors, held, cut);
        if (!cut.happened()) {
            try {
                AppDestinations.reconcile(policy, planner.build());
                planned.add(serverId);
            } catch (RuntimeException unplanned) {
                Blast.log(SWEEP, "could not plan the destination accounting of", name, "-", unplanned.getMessage());
            }
        }
        return new HostOutcome(name, true, List.copyOf(enforced), List.copyOf(repaired),
            List.copyOf(contained), List.copyOf(errors), null, List.copyOf(held));
    }

    /**
     * Judges every Borg helper's network on the server as a workload's: the one destination its labels name, its rules
     * kept or mended, the helper stopped when they cannot be kept; and what a dead helper left is removed.
     *
     * AIDEV-NOTE: a helper has no record, so the inventory cannot name it: its network carries its destination
     * (WorkloadNetworks.REACHES), the one fact the rules are derived from. A network naming none is never trusted.
     */
    private static void sweepHelpers(@NonNull String server, @NonNull DockerClient docker,
                                     @NonNull WorkloadNetworkPolicy policy, @NonNull List<String> enforced,
                                     @NonNull List<String> repaired, @NonNull List<String> contained,
                                     @NonNull List<String> errors, @NonNull List<String> held,
                                     IsolationFindings.@NonNull StopCut cut) {
        if (cut.happened()) {
            return;
        }
        BorgHelper.removeLeftovers(docker, policy);
        // A former Hohenheim's Borg image goes once no helper uses it.
        BorgImage.removeOld(docker);
        String prefix = ControllerScope.kindPrefix(ControllerScope.KIND_BORG);
        List<Object> networks;
        try {
            networks = docker.listNetworks();
        } catch (IOException unread) {
            errors.add("Borg helpers: daemon state unreadable, isolation UNCONFIRMED: " + unread.getMessage());
            return;
        }
        for (Object entry : networks) {
            if (!(entry instanceof Map<?, ?> listed) || !(listed.get("Name") instanceof String network)
                    || !network.startsWith(prefix) || !network.endsWith(WorkloadNetworks.SUFFIX)) {
                continue;
            }
            String helper = network.substring(0, network.length() - WorkloadNetworks.SUFFIX.length());
            String workload = "Borg helper " + helper;
            Map<String, Object> inspect;
            try {
                inspect = docker.inspectNetwork(network);
            } catch (IOException | RuntimeException gone) {
                continue;   // removed since it was listed: nothing is attached to it any more
            }
            InetSocketAddress destination = WorkloadNetworks.reachesOf(inspect.get("Labels"));
            if (destination == null) {
                errors.add(workload + ": its network names no destination, so its rules cannot be judged");
                contained.add(stopHelper(server, helper));
                continue;
            }
            WorkloadNetworkPolicy.Keeping keeping;
            try {
                keeping = policy.keep(policy.readReaching(WorkloadNetwork.fromInspect(inspect), destination));
            } catch (IOException unkept) {
                if (cut.cuts()) {
                    return;
                }
                errors.add(workload + ": " + unkept.getMessage());
                contained.add(stopHelper(server, helper));
                continue;
            }
            switch (keeping.kept()) {
                case ENFORCED -> enforced.add(workload);
                case REPAIRED -> {
                    repaired.add(workload);
                    Blast.log(SWEEP, "repaired", workload, "-", keeping.difference());
                }
                case NOT_AS_WRITTEN -> errors.add(workload + ": isolation not known, the kernel lists its chains"
                    + " otherwise than written and every rule is there: " + keeping.difference());
                case RETURNED -> errors.add(workload + ": isolation not known, another writer puts back in its"
                    + " chains what the last repair took away, every rule there: " + keeping.difference());
                case HELD -> held.add(workload + ": isolation not known, the kernel lists its chains otherwise"
                    + " than written, unchanged since said: " + keeping.difference());
            }
        }
    }

    /** @return the containment's line: a helper whose rules cannot be kept is stopped, its backup told why */
    private static @NonNull String stopHelper(@NonNull String server, @NonNull String helper) {
        BorgHelper.stop(server, helper);
        return "stopped Borg helper " + helper + " on " + server;
    }

    // -- inventory ----------------------------------------------------------------

    /**
     * Docker-kind instance rows whose record claims a live workload, site release
     * containers and managed-database engines included. The declared egress comes from the
     * KIND's own driver, so a database engine's {@link Egress#NONE} is enforced here with
     * no per-tier collector.
     *
     * AIDEV-NOTE: the filter is {@link InstanceModel#LIVE_GUEST_STATUSES}, shared with
     * {@link VerifyIncusIsolation}. It gained {@code error} with that move: a readiness
     * timeout stamps error and stops nothing, so an errored record routinely names a
     * container that is still up and was never swept.
     */
    private static void collectInstances(@NonNull Map<Integer, List<Expected>> inventory,
                                         @NonNull Map<Integer, List<String>> errors) {
        boolean instancesRole = HohenheimRoles.enabled(HohenheimRoles.Role.INSTANCES);
        boolean proxyRole = HohenheimRoles.enabled(HohenheimRoles.Role.PROXY);
        boolean databasesRole = HohenheimRoles.enabled(HohenheimRoles.Role.DATABASES);
        if (!instancesRole && !proxyRole && !databasesRole) {
            return;
        }
        for (Row row : Models.get(InstanceModel.class).find()
                .where(InstanceModel.STATUS.in(InstanceModel.LIVE_GUEST_STATUSES))
                .all()) {
            Integer id = row.get(InstanceModel.ID);
            // An owned instance answers to the role of the tier that OWNS it: a site
            // release is the PROXY role's, a managed database's engine is the DATABASES
            // role's (which is what its own bespoke collector used to key on before the
            // database tier lowered onto this contract), everything else is INSTANCES'.
            String owner = row.get(InstanceModel.GENERATED_FOR_MODEL);
            boolean allowed;
            if (SiteModel.MODEL_ID.toString().equals(owner)) {
                allowed = proxyRole;
            } else if (DatabaseModel.MODEL_ID.toString().equals(owner)) {
                allowed = databasesRole;
            } else {
                allowed = instancesRole;
            }
            if (!allowed) {
                continue;
            }
            InstanceKindHandler handler = InstanceKinds.handlerOf(row);
            if (handler == null
                    || !handler.supportedRuntimes().contains(HostModel.RUNTIME_DOCKER)) {
                continue;   // unknown kinds fail their own lanes; Incus has its own sweep
            }
            int serverId = HostModel.canonicalHostId(row.get(InstanceModel.HOST_ID));
            InstanceService.Resolved resolved;
            try {
                resolved = new InstanceService().resolve(id);
            } catch (RuntimeException unresolvable) {
                errors.computeIfAbsent(serverId, key -> new ArrayList<>())
                    .add("instance " + id + " cannot be resolved, isolation UNCONFIRMED: "
                        + unresolvable.getMessage());
                continue;
            }
            if (!(resolved.runtime() instanceof DockerInstanceRuntime runtime)
                    || runtime.posture() != NetworkPosture.PRIVATE) {
                continue;   // a SHARED_BRIDGE kind declared no per-workload network
            }
            String handle = resolved.spec().handle();
            // Who the network's members are, and whether its connections are counted: an app's own network that
            // reaches the internet and reads its counters (the Network tab's rule); a database's engine is no app.
            AppDestinations.Party party = DatabaseModel.MODEL_ID.toString().equals(owner)
                ? new AppDestinations.Party(null, row.get(InstanceModel.GENERATED_FOR_ID))
                : new AppDestinations.Party(ApplicationReleases.linkOwnerOf(row), null);
            Integer countedFor = runtime.egress() == Egress.OPEN && InstanceKinds.offers(row, WorkloadLane.LIVE_STATS)
                ? party.appId() : null;
            inventory.computeIfAbsent(serverId, key -> new ArrayList<>()).add(new Expected(
                WorkloadNetworks.networkName(handle), runtime.egress(), handle,
                () -> {
                    new InstanceService().stop(id);
                    return "stopped instance " + handle;
                }, party, countedFor, null));
        }
    }

    /**
     * Link networks of every kind (WorkloadLinks): app-to-database pairs, game proxy pairs, stacks and app links, each
     * with the egress its kind declares, enumerated here or the sweep would read every one of them as an unexpected
     * network and sever running workloads from each other.
     */
    private static void collectLinks(@NonNull Map<Integer, List<Expected>> inventory) {
        for (WorkloadLinks.Live link : WorkloadLinks.live()) {
            addLink(inventory, link.serverId(), link.handle(), link.egress(), link.countedFor(), link.database());
        }
    }

    /**
     * @param countedFor the app whose connections over it are counted, null when none are
     * @param database   the database it links that app to
     */
    private static void addLink(@NonNull Map<Integer, List<Expected>> inventory, int serverId,
                                @NonNull String handle, @NonNull Egress egress, @Nullable Integer countedFor,
                                @Nullable Integer database) {
        String network = WorkloadNetworks.networkName(handle);
        inventory.computeIfAbsent(serverId, key -> new ArrayList<>()).add(new Expected(
            network, egress, "link " + handle,
            () -> severLink(serverId, network), null, countedFor, database));
    }

    // -- containment ---------------------------------------------------------------

    /**
     * Disconnect every member of an unrepairable link network: no member then holds an
     * address in the unpoliced subnet, both endpoints keep running on their own
     * (verified) networks, and the next deploy re-attaches with the policy enforced.
     */
    private static @NonNull String severLink(int serverId, @NonNull String network)
            throws IOException {
        DockerClient docker = new HostService().clientFor(HostModel.nameOf(serverId));
        Map<String, Object> inspect = docker.inspectNetwork(network);
        List<String> members = new ArrayList<>();
        if (inspect.get("Containers") instanceof Map<?, ?> attached) {
            for (Object value : attached.values()) {
                if (value instanceof Map<?, ?> member
                        && member.get("Name") instanceof String memberName
                        && !memberName.isEmpty()) {
                    members.add(memberName);
                }
            }
        }
        for (String member : members) {
            docker.disconnectContainerFromNetwork(network, member, true);
        }
        return "severed link network '" + network + "' (disconnected " + members + ")";
    }

    // -- helpers ---------------------------------------------------------------------

    private static @NonNull List<Integer> allKeys(@NonNull Map<Integer, List<Expected>> inventory,
                                                  @NonNull Map<Integer, List<String>> errors) {
        List<Integer> keys = new ArrayList<>(inventory.keySet());
        for (Integer key : errors.keySet()) {
            if (!keys.contains(key)) {
                keys.add(key);
            }
        }
        return keys;
    }
}
