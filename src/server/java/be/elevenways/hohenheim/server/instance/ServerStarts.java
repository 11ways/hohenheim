package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.stack.StackRuntime;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/**
 * THE order in which the apps of one server come back after it started: those with a start order one after another,
 * lowest first, each one's wait held after it came up, then every app without one, together, as before.
 *
 * AIDEV-NOTE: Hohenheim is the one starter. A Docker container is made with no restart policy, so only its crash
 * policy brings it back (InstanceStatusReconciler). An Incus daemon starts every guest that ran when it went down by
 * itself at its own start (measured on Incus 7.7 in a pxa- container on daystrom 2026-12-05: boot.autostart unset
 * comes back), and its own order keys do not keep an unordered guest last (boot.autostart.priority 10 and 5 with a
 * delay of 5 s started the unset guest 0.35 s BEFORE the priority-10 one, twice), so on a server where any app has an
 * order every guest of this controller is made telling the daemon to leave its start to Hohenheim (boot.autostart
 * false, InstanceSpec.controllerStarts), and the sweep brings back what the daemon stopped by going down
 * (InstanceRuntime.stoppedByItsServer) whatever its crash policy, as the daemon would have. A server where no app has
 * an order keeps the daemon's own start: nothing changes for it until an operator sets an order.
 *
 * AIDEV-NOTE: the decision to bring an app back outlives the process that took it. On a server that orders starts the
 * sweep WRITES NOTHING for an app it will bring back (InstanceStatusReconciler, Verdict.DUE): the record keeps claiming
 * its workload, so a later sweep (a Hohenheim restart, an interrupted lane) finds it again, and {@link #HELD} keeps
 * this process from handing one record to two lanes. Its correction (status, history line, address handlers) is
 * written at its own turn, under its claim, right before its bring-back on the same claim.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerStarts {

    /** The records a lane of this process holds until their turn ended, so a sweep never hands one to two lanes. */
    private static final Set<Integer> HELD = ConcurrentHashMap.newKeySet();

    /** The servers a lane of this process brings back right now: one lane per server, so its order holds. */
    private static final Set<Integer> LANES = ConcurrentHashMap.newKeySet();

    private ServerStarts() {
    }

    /** @return whether a lane of this process holds the record until its turn ended */
    static boolean holds(int instanceId) {
        return HELD.contains(instanceId);
    }

    /** One app a sweep decided to bring back on a server that orders starts, nothing of it written yet. */
    public record Due(int instanceId, int serverId, @NonNull String name, @NonNull Row record) {
    }

    /** Where one due app comes back, and the stack its workload is a service of. */
    private record Placed(@NonNull Due due, StartOrder.@NonNull Place place, @Nullable Integer stackId,
                          @Nullable Integer serviceId) {
    }

    /** Where a record comes back, and the stack and service a stack service's workload belongs to. */
    private record Where(StartOrder.@NonNull Place place, @Nullable Integer stackId, @Nullable Integer serviceId) {
    }

    /** Ordered ones by their order and group, then by record. */
    private static final Comparator<Placed> STARTS_FIRST = Comparator
        .comparing(Placed::place, StartOrder.STARTS_FIRST).thenComparingInt(placed -> placed.due().instanceId());

    /** Whether a server orders its starts, read once per server for one sweep. */
    static final class Orders {

        private final Map<Integer, Boolean> known = new HashMap<>();

        /** @return whether any live app of the server comes back in a declared order */
        boolean of(int serverId) {
            return this.known.computeIfAbsent(serverId, ServerStarts::ordersStarts);
        }
    }

    /**
     * Bring back every due app, per server in its order: the ordered ones on one background lane that holds each
     * one's wait, then the unordered ones together. A record another lane of this process holds is left to it, and so
     * is a server whose lane still runs: what is due there now is not written, and the sweep after that lane ended
     * brings it back, so one server's apps never run in two lanes beside each other's order.
     */
    static void start(@NonNull InstanceStatusReconciler reconciler, @NonNull List<Due> due) {
        Map<Integer, List<Due>> dueByServer = new LinkedHashMap<>();
        for (Due one : due) {
            dueByServer.computeIfAbsent(one.serverId(), server -> new ArrayList<>()).add(one);
        }
        for (Map.Entry<Integer, List<Due>> server : dueByServer.entrySet()) {
            if (!LANES.add(server.getKey())) {
                continue;
            }
            List<Due> taken = new ArrayList<>();
            try {
                for (Due one : server.getValue()) {
                    if (HELD.add(one.instanceId())) {
                        taken.add(one);
                    }
                }
                List<Placed> ordered = new ArrayList<>();
                List<Placed> unordered = new ArrayList<>();
                List<Row> records = new ArrayList<>();
                taken.forEach(one -> records.add(one.record()));
                List<Where> places = wheresOf(records);
                for (int index = 0; index < taken.size(); index++) {
                    Where where = places.get(index);
                    Placed one = new Placed(taken.get(index), where.place(), where.stackId(), where.serviceId());
                    (one.place().ordered() ? ordered : unordered).add(one);
                }
                ordered.sort(STARTS_FIRST);
                Lane lane = new Lane(reconciler, ordered, unordered, StartNeeds.of(records));
                int serverId = server.getKey();
                HandlerSupport.inBackground(() -> {
                    try {
                        lane.run();
                    } finally {
                        LANES.remove(serverId);
                    }
                });
            } catch (RuntimeException refused) {
                // A lane that never started holds nothing: every record still claims its workload for the next sweep.
                taken.forEach(one -> HELD.remove(one.instanceId()));
                LANES.remove(server.getKey());
                Blast.log("SERVER START: the start order of server", server.getKey(), "did not start -",
                    refused.getMessage(), "- its apps still claim to run, so the next sweep brings them back");
            }
        }
    }

    /**
     * One server's ordered start: the ordered apps one group after another, each group's needs brought back in its
     * turn before it ({@link StartNeeds}), each group's wait after it, then the unordered apps not brought back as a
     * need, together.
     *
     * AIDEV-NOTE: a stop of this process ends the lane between turns and inside a wait (the background pool DRAINs on a
     * stop, so its jobs are told by JobRunner.currentThreadStopping, not interrupted): what it did not hand over still
     * claims its workload for the next process's first sweep. A need that does not serve keeps the apps needing it
     * down in words, and the lane goes on with the next app: one dead engine never holds a server's whole start.
     */
    private static final class Lane {

        private final InstanceStatusReconciler reconciler;
        private final List<Placed> ordered;
        private final List<Placed> unordered;
        private final Map<Integer, StartNeeds.Needs> needs;

        /** Every app of the lane by record. */
        private final Map<Integer, Placed> byId = new LinkedHashMap<>();

        /** The apps this lane holds and has not handed over yet. */
        private final Set<Integer> pending = new LinkedHashSet<>();

        /** Per need brought back that does not serve: its name and why. */
        private final Map<Integer, Down> down = new HashMap<>();

        /** The apps of the lane another one needs, judged whether they serve once their turn ended. */
        private final Set<Integer> needed = new LinkedHashSet<>();

        /** A need that does not serve: its name and why, in its own words. */
        private record Down(@NonNull String need, @NonNull Microcopy reason) {
        }

        private Lane(@NonNull InstanceStatusReconciler reconciler, @NonNull List<Placed> ordered,
                     @NonNull List<Placed> unordered, @NonNull Map<Integer, StartNeeds.Needs> needs) {
            this.reconciler = reconciler;
            this.ordered = ordered;
            this.unordered = unordered;
            this.needs = needs;
            ordered.forEach(one -> this.byId.put(one.due().instanceId(), one));
            unordered.forEach(one -> this.byId.put(one.due().instanceId(), one));
            this.pending.addAll(this.byId.keySet());
            for (Placed one : this.byId.values()) {
                this.needsOf(one).forEach(need -> this.needed.add(need.due().instanceId()));
            }
        }

        void run() {
            try {
                int index = 0;
                while (index < this.ordered.size()) {
                    int end = index + 1;
                    while (end < this.ordered.size() && this.ordered.get(end).place().group()
                            .equals(this.ordered.get(index).place().group())) {
                        end++;
                    }
                    List<Placed> group = this.ordered.subList(index, end);
                    this.takeTurns(group);
                    if (stopping()) {
                        throw new InterruptedException();
                    }
                    index = end;
                    int wait = group.get(group.size() - 1).place().waitSeconds();
                    if (wait > 0) {
                        Pace.sleep(Duration.ofSeconds(wait), JobRunner::currentThreadStopping);
                        if (stopping()) {
                            throw new InterruptedException();
                        }
                    }
                }
                for (Placed one : this.unordered) {
                    int id = one.due().instanceId();
                    if (!this.pending.contains(id)) {
                        continue;
                    }
                    HandlerSupport.inBackground(() -> {
                        try {
                            this.reconciler.takeTurn(id, null);
                        } finally {
                            HELD.remove(id);
                        }
                    });
                    this.pending.remove(id);
                }
            } catch (InterruptedException stopped) {
                if (!JobRunner.currentThreadStopping()) {
                    Thread.currentThread().interrupt();
                }
                Blast.log("SERVER START: stopped while waiting; the", this.pending.size(), "apps after it still claim"
                    + " to run, so the next sweep brings them back in order");
            } catch (RuntimeException failed) {
                Blast.log("SERVER START: the ordered start ended -", failed.getMessage(), "- the", this.pending.size(),
                    "apps after it still claim to run, so the next sweep brings them back in order");
            } finally {
                // Nothing a lane did not take its turn for is lost: those records were never corrected, the next sweep
                // finds them claiming their workload again.
                HELD.removeAll(this.pending);
            }
        }

        /**
         * One group's turns, after what its apps need: a stack's services in the order its own deploy starts them,
         * through the stack's one home of that order (StackRuntime), any other app alone.
         */
        private void takeTurns(@NonNull List<Placed> group) {
            for (Placed one : group) {
                this.bringNeeds(one, new LinkedHashSet<>());
                if (stopping()) {
                    return;
                }
            }
            Integer stackId = group.get(0).stackId();
            if (stackId == null) {
                for (Placed one : group) {
                    // An app another one's turn already brought back as its need takes no second turn.
                    if (this.pending.contains(one.due().instanceId())) {
                        this.bringBack(one);
                    }
                    if (stopping()) {
                        return;
                    }
                }
                return;
            }
            Map<Integer, Placed> byService = new LinkedHashMap<>();
            for (Placed one : group) {
                byService.put(one.serviceId(), one);
            }
            StackRuntime.get().inDependencyOrder(stackId, byService.keySet(), (serviceId, held) -> {
                Placed one = byService.get(serviceId);
                this.turn(one.due().instanceId(),
                    held == null ? this.keptDownOf(one) : new IllegalStateException(held.getMessage(), held));
            });
        }

        /** Brings back what {@code app} needs that this lane still holds, each one's own needs first. */
        private void bringNeeds(@NonNull Placed app, @NonNull Set<Integer> visiting) {
            for (Placed need : this.needsOf(app)) {
                int id = need.due().instanceId();
                if (!this.pending.contains(id) || !visiting.add(id)) {
                    continue;
                }
                this.bringNeeds(need, visiting);
                if (stopping()) {
                    return;
                }
                this.bringBack(need);
            }
        }

        /** One app's turn and, when another app needs it, whether it serves after it. */
        private void bringBack(@NonNull Placed one) {
            int id = one.due().instanceId();
            this.turn(id, this.keptDownOf(one));
            if (this.needed.contains(id) && !stopping()) {
                Down failed = servingFailure(one);
                if (failed != null) {
                    this.down.put(id, failed);
                }
            }
        }

        /** @return the apps of this lane {@code app} needs ({@link StartNeeds}), never one of its own group */
        private @NonNull List<Placed> needsOf(@NonNull Placed app) {
            StartNeeds.Needs of = this.needs.get(app.due().instanceId());
            List<Placed> found = new ArrayList<>();
            if (of == null) {
                return found;
            }
            for (int engine : of.engines()) {
                Placed one = this.byId.get(engine);
                if (one != null) {
                    found.add(one);
                }
            }
            if (of.imageApp() != null) {
                String source = appGroup(of.imageApp());
                for (Placed one : this.byId.values()) {
                    if (one.place().group().equals(source)) {
                        found.add(one);
                    }
                }
            }
            found.removeIf(one -> one.place().group().equals(app.place().group()));
            return found;
        }

        /**
         * @return why a need brought back in a turn does not serve: it does not run, or its kind's wait for it to serve
         *         (a database server answering, InstanceKindHandler.awaitServing) failed; null when it serves
         */
        private static @Nullable Down servingFailure(@NonNull Placed need) {
            int id = need.due().instanceId();
            String name = need.due().name();
            Row row = Models.get(InstanceModel.class).findById(id);
            String status = row == null ? "" : String.valueOf((Object) row.get(InstanceModel.STATUS));
            if (!InstanceModel.STATUS_RUNNING.equals(status) && !InstanceModel.STATUS_STARTING.equals(status)) {
                return new Down(name, Microcopy.literal(status));
            }
            if (DatabaseWaits.holdsBriefly(row)) {
                // It claims to run and waits itself.
                return new Down(name, HohenheimMicrocopy.APP_HEALTH.of("waits_for_database"));
            }
            InstanceKindHandler kind = InstanceKinds.handlerOf(row);
            if (kind == null) {
                return null;
            }
            try {
                kind.awaitServing(id);
                return null;
            } catch (IOException | RuntimeException failed) {
                Blast.log("SERVER START:", name, "runs but does not serve -", failed.getMessage());
                return new Down(name, Microcopy.literal(HohenheimViolations.reasonOf(failed)));
            }
        }

        /** @return why {@code app} is kept down, in words: the first of its needs that does not serve; null for none */
        private @Nullable RuntimeException keptDownOf(@NonNull Placed app) {
            for (Placed need : this.needsOf(app)) {
                Down failed = this.down.get(need.due().instanceId());
                StartNeeds.Needs of = this.needs.get(app.due().instanceId());
                if (failed != null && of != null && of.engines().contains(need.due().instanceId())) {
                    // It starts once the database server answers, however long after this start that is.
                    return DatabaseWaits.waiting(app.due().record(), need.due().record());
                }
                if (failed != null) {
                    return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("start_need_down")
                        .withArg("app", app.due().name()).withArg("need", failed.need())
                        .withArg("reason", failed.reason()));
                }
            }
            return null;
        }

        /** One app's turn, after which this process holds it no longer. */
        private void turn(int instanceId, @Nullable RuntimeException keptDown) {
            try {
                this.reconciler.takeTurn(instanceId, keptDown);
            } catch (RuntimeException failed) {
                Blast.log("SERVER START: the turn of instance", instanceId, "failed -", failed.getMessage());
            } finally {
                this.pending.remove(instanceId);
                HELD.remove(instanceId);
            }
        }
    }

    /** @return whether this process stops: its lane was interrupted, or its pool's stop began */
    static boolean stopping() {
        return Thread.currentThread().isInterrupted() || JobRunner.currentThreadStopping();
    }

    /** @return the start-order group of an app on its own, and of every workload made for it */
    private static @NonNull String appGroup(int instanceId) {
        return "instance:" + instanceId;
    }

    /** @return whether any live app of the server comes back in a declared order, in at most four statements */
    public static boolean ordersStarts(int serverId) {
        List<Row> live = new ArrayList<>();
        for (Row instance : Models.get(InstanceModel.class).find()
                .where(InstanceModel.HOST_ID.eq(serverId)).all()) {
            if (!InstanceModel.SOFT_DELETE.isTrashed(instance)) {
                live.add(instance);
            }
        }
        for (Where where : wheresOf(live)) {
            if (where.place().ordered()) {
                return true;
            }
        }
        return false;
    }

    /** @return where the record comes back ({@link #wheresOf}) */
    public static StartOrder.@NonNull Place placeOf(@NonNull Row instance) {
        return wheresOf(List.of(instance)).get(0).place();
    }

    /**
     * @return where each record comes back, in their order ({@link #wheresOf}), at most three reads: what a restart of
     *         their server says before it is asked (ServerRestart), read here so it is this home's order
     */
    public static @NonNull List<StartOrder.Place> placesOf(@NonNull List<Row> instances) {
        List<StartOrder.Place> places = new ArrayList<>();
        wheresOf(instances).forEach(where -> places.add(where.place()));
        return places;
    }

    /** @return the records in the order their server starts them, those without an order as they were given */
    static @NonNull List<Row> inStartOrder(@NonNull List<Row> instances) {
        List<StartOrder.Place> places = placesOf(instances);
        return IntStream.range(0, instances.size()).boxed()
            .sorted(Comparator.comparing(places::get, StartOrder.STARTS_FIRST)).map(instances::get).toList();
    }

    /**
     * Where each record comes back, in their order: by its own settings, or, for a workload made for a record above
     * it, by that record's (an application's running release by the application's, a stack's service by its
     * stack's); at most three reads whatever their number.
     *
     * AIDEV-NOTE: a workload made for any other record (a managed database's engine) has no order: none of those
     * records declares one, so it comes back with the unordered apps as before.
     */
    private static @NonNull List<Where> wheresOf(@NonNull List<Row> instances) {
        Set<Integer> ownerIds = new LinkedHashSet<>();
        Set<Integer> serviceIds = new LinkedHashSet<>();
        for (Row instance : instances) {
            Identifier ownerModel = Identifier.tryParse(instance.get(InstanceModel.GENERATED_FOR_MODEL));
            Integer ownerId = instance.get(InstanceModel.GENERATED_FOR_ID);
            if (ownerId != null && InstanceModel.MODEL_ID.equals(ownerModel)) {
                ownerIds.add(ownerId);
            } else if (ownerId != null && StackServiceModel.MODEL_ID.equals(ownerModel)) {
                serviceIds.add(ownerId);
            }
        }
        Map<Integer, Row> owners = new HashMap<>();
        if (!ownerIds.isEmpty()) {
            for (Row owner : Models.get(InstanceModel.class).find()
                    .where(InstanceModel.ID.in(List.copyOf(ownerIds))).all()) {
                owners.put(owner.get(InstanceModel.ID), owner);
            }
        }
        Map<Integer, Integer> stackOfService = new HashMap<>();
        if (!serviceIds.isEmpty()) {
            for (Row service : Models.get(StackServiceModel.class).find()
                    .where(StackServiceModel.ID.in(List.copyOf(serviceIds))).all()) {
                Integer stackId = service.get(StackServiceModel.STACK_ID);
                if (stackId != null) {
                    stackOfService.put(service.get(StackServiceModel.ID), stackId);
                }
            }
        }
        Map<Integer, Row> stacks = new HashMap<>();
        if (!stackOfService.isEmpty()) {
            for (Row stack : Models.get(StackModel.class).find()
                    .where(StackModel.ID.in(List.copyOf(new LinkedHashSet<>(stackOfService.values())))).all()) {
                stacks.put(stack.get(StackModel.ID), stack);
            }
        }
        List<Where> wheres = new ArrayList<>();
        for (Row instance : instances) {
            Identifier ownerModel = Identifier.tryParse(instance.get(InstanceModel.GENERATED_FOR_MODEL));
            Integer ownerId = instance.get(InstanceModel.GENERATED_FOR_ID);
            if (ownerId != null && InstanceModel.MODEL_ID.equals(ownerModel)) {
                Row owner = owners.get(ownerId);
                wheres.add(new Where(StartOrder.of(owner == null ? Map.of() : InstanceModel.settingsOf(owner),
                    appGroup(ownerId)), null, null));
            } else if (ownerId != null && StackServiceModel.MODEL_ID.equals(ownerModel)) {
                Integer stackId = stackOfService.get(ownerId);
                Row stack = stackId == null ? null : stacks.get(stackId);
                wheres.add(stack == null ? new Where(StartOrder.of(Map.of(), "stack-service:" + ownerId), null, null)
                    : new Where(StartOrder.of((Object) stack.get(StackModel.START_ORDER),
                        stack.get(StackModel.START_WAIT), "stack:" + stackId), stackId, ownerId));
            } else if (ownerId != null) {
                wheres.add(new Where(StartOrder.of(Map.of(), ownerModel + ":" + ownerId), null, null));
            } else {
                wheres.add(new Where(StartOrder.of(InstanceModel.settingsOf(instance),
                    appGroup(instance.get(InstanceModel.ID))), null, null));
            }
        }
        return wheres;
    }

    /**
     * Once a save that gave an app an order or took its order away has committed: the daemon of its server is told
     * who starts its guests now, Hohenheim while any app there has an order, else the daemon itself.
     *
     * AIDEV-NOTE: an app's save only. A stack's save that gives it an order tells no daemon, and needs not: a stack's
     * services are Docker containers only (StackServiceKind.runtimeFor), whose daemon starts nothing itself, so who
     * starts them is already Hohenheim; were a stack's service ever an Incus guest, a stack's save would call this.
     *
     * @param stored the record before the save, null on a create
     * @param saved  the record as the save leaves it
     */
    public static void applyAfterCommit(@Nullable Row stored, @NonNull Row saved) {
        boolean before = stored != null && placeOf(stored).ordered();
        boolean after = placeOf(saved).ordered();
        Integer serverId = saved.get(InstanceModel.HOST_ID);
        InstanceKindHandler kind = InstanceKinds.handlerOf(saved);
        if (before == after || serverId == null || kind == null) {
            return;
        }
        Models.get(InstanceModel.class).getResolvedDatasource().afterCommit(() -> applyPolicy(serverId, kind));
    }

    /** Tells the server's daemon, in the background, which guests it leaves to Hohenheim's start; none without an app. */
    static void applyPolicy(int serverId) {
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.eq(serverId)).all()) {
            InstanceKindHandler kind = InstanceKinds.handlerOf(app);
            if (kind != null && !InstanceModel.SOFT_DELETE.isTrashed(app)) {
                applyPolicy(serverId, kind);
                return;
            }
        }
    }

    private static void applyPolicy(int serverId, @NonNull InstanceKindHandler kind) {
        HandlerSupport.inBackgroundLogged("SERVER START: the start policy of server " + serverId, () -> {
            try {
                InstanceService.runtimeFor(kind, HostModel.nameOf(serverId))
                    .applyServerStartPolicy(ordersStarts(serverId));
            } catch (IOException refused) {
                Blast.log("SERVER START: the daemon of server", serverId, "refused its start policy -",
                    refused.getMessage());
            }
        });
    }
}
