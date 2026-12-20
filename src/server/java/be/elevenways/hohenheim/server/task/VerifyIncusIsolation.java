package be.elevenways.hohenheim.server.task;

import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.incus.IncusKernelIsolation;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.PortReach;
import be.elevenways.hohenheim.server.network.WayOutWatch;
import be.elevenways.hohenheim.server.runtime.IncusRootDiskCount;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * The reconciler that closes the Incus kernel-isolation window: every running Incus
 * workload's live tap is re-checked against the daemon host's ACTUAL nftables, repaired
 * through the daemon's own re-apply lever, and STOPPED when the repair does not take.
 *
 * AIDEV-NOTE: why a SWEEP and not a check at start. The divergence is created INSIDE
 * incusd, after start, when it restarts QEMU for a guest reset a tenant can force at
 * will (upstream v7.3.0: a failed NIC detach skips the firewall teardown, leaving chains
 * that name the dead tap while the new tap matches nothing -- see IncusKernelIsolation).
 * Deploy-time verification cannot see a hole that does not exist yet, and there is no
 * event we can hang a re-check on that is not itself racing the daemon's own stop/start.
 * Nothing outside incusd can PREVENT the window opening; what a sweep does is make it
 * BOUNDED and self-closing -- there is no state in which a diverged workload stays
 * reachable indefinitely or invisibly, which is the difference between closing the hole
 * and merely checking more often. Upstream has no reconciler of its own (confirmed
 * against v7.3.0 and main, 2026-08-05), and no released version fixes the race, so this
 * is a permanent mechanism and not a version-gated bridge.
 *
 * AIDEV-NOTE: a workload whose isolation cannot be restored is
 * STOPPED, and that is deliberate even though stopping a tenant's VM is a real
 * availability decision. The repair runs FIRST, so a transient daemon race costs no
 * availability at all; only a workload the daemon REFUSES to re-isolate is stopped. What
 * is at stake in the other direction is not the workload's own data but every OTHER
 * tenant's: an unisolated VM reaches its peers, the host and the metadata range, and it
 * is the only strong boundary we have on shared iron. A stopped workload is a visible,
 * recoverable failure an operator can act on; an unisolated running one is an invisible,
 * unrecoverable one nobody learns about. A host whose kernel cannot be read at all is a
 * different case and is NOT stopped: it is reported every run as unverifiable, because
 * refusing to answer is not evidence of a leak.
 */
public class VerifyIncusIsolation extends ScheduledTask {

    /**
     * One host's outcome; every list names workloads, never a bare count.
     *
     * @param held   troubles standing as an earlier sweep said them: carried in the run's reports, never alerted again
     * @param unsaid the troubles of its server's input chain this outcome says for the first time, which the report
     *               marks said
     */
    public record HostOutcome(@NonNull String server, boolean verifiable,
                              @NonNull List<String> enforced, @NonNull List<String> repaired,
                              @NonNull List<String> stopped, @NonNull List<String> errors,
                              @NonNull List<String> held, @NonNull List<IncusKernelIsolation.InputTrouble> unsaid) {

        public HostOutcome(@NonNull String server, boolean verifiable, @NonNull List<String> enforced,
                           @NonNull List<String> repaired, @NonNull List<String> stopped,
                           @NonNull List<String> errors) {
            this(server, verifiable, enforced, repaired, stopped, errors, List.of(), List.of());
        }
    }

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("verify_incus_isolation");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull VerifyIncusIsolation newTask() {
        return new VerifyIncusIsolation();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        // Every five minutes: the window this bounds is opened by a tenant-forcible guest
        // reset, so the cadence IS the exposure. Boot included -- a controller that was
        // down while a daemon restarted a VM must not inherit the hole silently.
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.bootAndCron("*/5 * * * *")),
            HohenheimRoles.Role.INSTANCES);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    /** How this sweep names itself to an operator, in alerts and in the failure it throws. */
    public static final String SWEEP = "Incus workload isolation";

    @Override
    public void executor(TaskContext ctx) {
        // A sweep this server's own stop cut short still says everything it did before the cut (S2):
        // VerifyWorkloadIsolation#sweep's note.
        if (ctx.stopAtCheckpoint()) return;
        report(sweep(new IsolationFindings.StopCut(() -> IsolationFindings.draining(ctx)))).publish(ctx);
        // A btrfs pool whose quota groups read inconsistent (an Incus snapshot restore marks them), and a btrfs storage
        // area whose count does, are counted again on the same cadence, in the background (IncusRootDiskCount#sweep,
        // StorageAreas#countAgain).
        try {
            IncusRootDiskCount.sweep();
        } catch (RuntimeException failed) {
            Blast.log(SWEEP, "could not ask the servers' pools to be counted again -", failed.getMessage());
        }
        try {
            StorageAreas.countAgain();
        } catch (RuntimeException failed) {
            Blast.log(SWEEP, "could not ask the servers' storage areas to be counted again -", failed.getMessage());
        }
    }

    /**
     * Translate one sweep's outcomes into what an operator must be told; see
     * {@link VerifyWorkloadIsolation#report} for why the split is structural.
     *
     * @return the findings, publishable by the caller
     */
    public static @NonNull IsolationFindings report(@NonNull List<HostOutcome> outcomes) {
        IsolationFindings findings = new IsolationFindings(SWEEP);
        for (HostOutcome outcome : outcomes) {
            // An Incus host is unverifiable for one reason: nothing reads the firewall of its daemon's machine.
            findings.host("INCUS ISOLATION:", " (no nft lane to the daemon's host)",
                IsolationFindings.noFirewallLane(), outcome.server(), outcome.verifiable(), outcome.enforced(),
                outcome.repaired(), "STOPPED", outcome.stopped(), outcome.errors());
            findings.carried(outcome.server(), outcome.held());
            // Said now: "already said" is this report's, never whoever first met the trouble.
            outcome.unsaid().forEach(IncusKernelIsolation.InputTrouble::reported);
        }
        return findings;
    }

    /**
     * Sweep every Incus host that carries a live workload; the executor only reports.
     *
     * AIDEV-NOTE: the status filter is {@link InstanceModel#LIVE_GUEST_STATUSES}, shared
     * with {@link VerifyWorkloadIsolation}, and it must stay shared. This sweep used to
     * filter {@code running} alone, so an Incus workload sitting in {@code starting} -- the
     * status deploy stamps for every template with a readiness line -- was on the bridge and
     * never kernel-verified. Two sweeps of the same design answering the same question
     * differently is how one of them ends up wrong without anyone noticing.
     */
    public static @NonNull List<HostOutcome> sweep() {
        return sweep(new IsolationFindings.StopCut(IsolationFindings::serverStopping));
    }

    private static @NonNull List<HostOutcome> sweep(IsolationFindings.@NonNull StopCut cut) {
        return sweep(IncusKernelIsolation::forHost, id -> new InstanceService().stop(id), cut);
    }

    /**
     * {@link #sweep()} with its verifier per host and its stop of a workload given.
     *
     * AIDEV-NOTE: nothing thrown while one workload, bridge or host is judged ends the sweep: it is said in that
     * host's outcome and the rest are judged, the networks' and the reach sweeps included (an {@link Error} is not
     * caught). Before 2026-12-08 one host's fault skipped every later host and both network sweeps.
     */
    static @NonNull List<HostOutcome> sweep(@NonNull Function<Row, IncusKernelIsolation> verifiers,
                                            @NonNull IntConsumer stop) {
        return sweep(verifiers, stop, new IsolationFindings.StopCut(IsolationFindings::serverStopping));
    }

    private static @NonNull List<HostOutcome> sweep(@NonNull Function<Row, IncusKernelIsolation> verifiers,
                                                    @NonNull IntConsumer stop, IsolationFindings.@NonNull StopCut cut) {
        Map<Integer, List<Row>> byServer = new LinkedHashMap<>();
        for (Row instance : Models.get(InstanceModel.class).find()
                .where(InstanceModel.STATUS.in(InstanceModel.LIVE_GUEST_STATUSES))
                .all()) {
            Object raw = instance.get(InstanceModel.HOST_ID);
            if (raw instanceof Number serverId) {
                byServer.computeIfAbsent(serverId.intValue(), key -> new ArrayList<>())
                    .add(instance);
            }
        }

        List<HostOutcome> outcomes = new ArrayList<>();
        for (Map.Entry<Integer, List<Row>> entry : byServer.entrySet()) {
            String name = HostModel.nameOf(entry.getKey());
            try {
                Row server = Models.get(HostModel.class).findById(entry.getKey());
                if (server == null || !HostModel.isIncus(server)) {
                    continue;
                }
                outcomes.add(sweepHost(server, entry.getValue(), cut, verifiers, stop));
            } catch (RuntimeException failed) {
                outcomes.add(new HostOutcome(name, false, List.of(), List.of(), List.of(),
                    List.of("the sweep of this server failed, its workloads run on: " + failed.getMessage())));
            }
            if (cut.happened()) {
                Blast.log(SWEEP, "stopped judging at", name, "- this server is stopping; what it did before is said");
                break;
            }
        }
        if (!cut.happened()) {
            healIdleHosts(byServer.keySet(), verifiers, outcomes);
            // Networks of one's own carry the rules of their ONE state on their machine's kernel, which a restart
            // forgets, and so does every app's who-may-reach-it (PortReach), Docker apps' included: one sweep of both.
            List<OwnNetworks.Swept> swept = new ArrayList<>(guarded("networks of one's own",
                () -> OwnNetworks.sweep(stop), outcomes));
            swept.addAll(guarded("who may reach each app", () -> PortReach.sweep(stop), outcomes));
            for (OwnNetworks.Swept network : swept) {
                outcomes.add(new HostOutcome("network " + network.network(), network.verifiable(), network.enforced(),
                    network.repaired(), network.stopped(), network.errors()));
            }
            // A way out through an app whose tunnel died passes nothing while its container runs on: probed here, on
            // the same cadence, and restarted once by the restart a person's Restart runs (WayOutWatch).
            try {
                WayOutWatch.sweep(id -> new InstanceService().restart(id, DeployTrigger.SYSTEM,
                    InstanceService.Bring.START));
            } catch (RuntimeException failed) {
                Blast.log(SWEEP, "could not watch the networks' ways out -", failed.getMessage());
            }
        }
        return List.copyOf(outcomes);
    }

    /** @return one network sweep's outcomes, or none and its failure said as an outcome of its own */
    private static @NonNull List<OwnNetworks.Swept> guarded(@NonNull String what,
                                                           @NonNull Supplier<List<OwnNetworks.Swept>> sweep,
                                                           @NonNull List<HostOutcome> outcomes) {
        try {
            return sweep.get();
        } catch (RuntimeException failed) {
            outcomes.add(new HostOutcome(what, false, List.of(), List.of(), List.of(),
                List.of("could not be swept: " + failed.getMessage())));
            return List.of();
        }
    }

    /**
     * Removes the input chains this controller left on the Incus servers it has no live workload on, where a release
     * could not run, and says each server's input-chain troubles no report said yet; a server whose kernel cannot be
     * reached keeps them.
     */
    private static void healIdleHosts(@NonNull Set<Integer> swept,
                                      @NonNull Function<Row, IncusKernelIsolation> verifiers,
                                      @NonNull List<HostOutcome> outcomes) {
        for (Row server : Models.get(HostModel.class).find().all()) {
            try {
                Object id = server.get(HostModel.ID);
                if (!HostModel.isIncus(server) || id instanceof Number number && swept.contains(number.intValue())) {
                    continue;
                }
                IncusKernelIsolation isolation = verifiers.apply(server);
                if (!isolation.available()) {
                    continue;
                }
                isolation.releaseHostInput();
                List<String> errors = new ArrayList<>();
                List<String> held = new ArrayList<>();
                List<IncusKernelIsolation.InputTrouble> unsaid = new ArrayList<>();
                sort(isolation.unsaidHostInput(), errors, held, unsaid);
                if (!unsaid.isEmpty()) {
                    outcomes.add(new HostOutcome(String.valueOf((Object) server.get(HostModel.NAME)), true, List.of(),
                        List.of(), List.of(), List.copyOf(errors), List.copyOf(held), List.copyOf(unsaid)));
                }
            } catch (RuntimeException unreachable) {
                // A server without a client or a trusted lane holds nothing this sweep can reach.
            }
        }
    }

    /**
     * Sorts troubles of a server's input chain: one no report said yet is an error, or carried once when it holds
     * again; one said before is carried.
     */
    private static void sort(@NonNull List<IncusKernelIsolation.InputTrouble> troubles, @NonNull List<String> errors,
                             @NonNull List<String> held, @NonNull List<IncusKernelIsolation.InputTrouble> unsaid) {
        for (IncusKernelIsolation.InputTrouble trouble : troubles) {
            (trouble.unsaid() && trouble.stands() ? errors : held).add(trouble.text());
            if (trouble.unsaid()) {
                unsaid.add(trouble);
            }
        }
    }

    /**
     * @param cut whether this server's own stop cut the sweep short: a kernel read or a repair failing after it began
     *            drops that verdict and judges no further workload, and what was done before is kept
     *            ({@link VerifyWorkloadIsolation#sweep}'s note)
     */
    private static @NonNull HostOutcome sweepHost(@NonNull Row server, @NonNull List<Row> instances,
                                                  IsolationFindings.@NonNull StopCut cut,
                                                  @NonNull Function<Row, IncusKernelIsolation> verifiers,
                                                  @NonNull IntConsumer stop) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        IncusKernelIsolation isolation;
        try {
            isolation = verifiers.apply(server);
        } catch (RuntimeException unreachable) {
            return new HostOutcome(name, false, List.of(), List.of(), List.of(),
                List.of(String.valueOf(unreachable.getMessage())));
        }
        if (!isolation.available()) {
            return new HostOutcome(name, false, List.of(), List.of(), List.of(), List.of());
        }

        List<String> enforced = new ArrayList<>();
        List<String> repaired = new ArrayList<>();
        List<String> stopped = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<String> held = new ArrayList<>();
        List<IncusKernelIsolation.InputTrouble> unsaid = new ArrayList<>();
        for (Row instance : instances) {
            String handle = "workload " + instance.get(InstanceModel.ID);
            try {
                int id = ((Number) instance.get(InstanceModel.ID)).intValue();
                handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
                if (!judge(isolation, id, handle, enforced, repaired, stopped, errors, held, unsaid, cut, stop)) {
                    break;
                }
            } catch (RuntimeException failed) {
                // One workload's fault never ends the judging of the others; the workload runs on.
                errors.add(handle + ": could not be judged: " + failed.getMessage());
            }
        }
        if (!cut.happened()) {
            // A cut sweep says none: what it met stays unsaid for the next one.
            isolation.releaseHostInput();
            sort(isolation.unsaidHostInput(), errors, held, unsaid);
        }
        return new HostOutcome(name, true, List.copyOf(enforced), List.copyOf(repaired),
            List.copyOf(stopped), List.copyOf(errors), List.copyOf(held), List.copyOf(unsaid));
    }

    /**
     * Judges one workload: its ACL's kernel rules, repaired or it is stopped, then what it may reach of its server
     * itself (IncusKernelIsolation.enforceHostInput), whose trouble never stops it and is an error only until a report
     * said it; said, it is held.
     *
     * @return false when this server's stop cut the sweep short and no further workload is judged
     */
    private static boolean judge(@NonNull IncusKernelIsolation isolation, int id, @NonNull String handle,
                                 @NonNull List<String> enforced, @NonNull List<String> repaired,
                                 @NonNull List<String> stopped, @NonNull List<String> errors,
                                 @NonNull List<String> held, @NonNull List<IncusKernelIsolation.InputTrouble> unsaid,
                                 IsolationFindings.@NonNull StopCut cut, @NonNull IntConsumer stop) {
        boolean diverged;
        try {
            diverged = !isolation.inspect(handle).enforced();
        } catch (IncusKernelIsolation.NoLiveInterface unnamed) {
            // NOT an unreadable kernel: the daemon ANSWERED, and its answer is
            // impossible for a workload it is running. Left in the errors bucket this
            // was indistinguishable from a host refusing to answer -- no repair, no
            // stop, and no way for anyone to tell the two apart -- while the guest can
            // still be on the wire through a tap whose NAME the daemon merely lost.
            // It joins the ordinary repair-then-contain walk below; enforce() reloads
            // the device, and a workload still unnameable afterwards is stopped.
            diverged = true;
        } catch (IOException unreadable) {
            if (cut.cuts()) {
                return false;
            }
            errors.add(handle + ": " + unreadable.getMessage());
            return true;
        }
        if (diverged) {
            try {
                isolation.enforce(handle);
                repaired.add(handle);
            } catch (IOException unrepairable) {
                if (cut.cuts()) {
                    return false;
                }
                // The declared refusal: unisolated and unrepairable means not reachable.
                errors.add(handle + ": " + unrepairable.getMessage());
                try {
                    stop.accept(id);
                    stopped.add(handle);
                } catch (RuntimeException stopFailed) {
                    errors.add(handle + ": could not stop an unisolated workload: "
                        + stopFailed.getMessage());
                }
                return true;
            }
        }
        IncusKernelIsolation.HostInput input = isolation.enforceHostInput(handle);
        if (!input.troubles().isEmpty() && cut.cuts()) {
            return false;
        }
        sort(input.troubles(), errors, held, unsaid);
        if (!diverged) {
            (input.written().isEmpty() ? enforced : repaired).add(handle);
        }
        return true;
    }
}
