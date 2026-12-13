package be.elevenways.hohenheim.server.instance;

import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.host.PlacementRefusal;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntPredicate;

/**
 * WHERE a new instance lands, and who gets to decide.
 *
 * THE DECISION on "placement authority": a
 * tenant NEVER names a host. An operator names hosts by ADMITTING them and declaring a
 * posture; the control plane picks one from that declared set. A request-supplied
 * {@code server_id} is honoured for an ADMIN (who is the operator) and IGNORED
 * OUTRIGHT for everyone else -- not validated, not defaulted, ignored -- so no tenant
 * input reaches placement on any surface, and there is no shape a forged field could
 * take that would matter.
 *
 * THE ELIGIBLE SET IS DECIDED BEFORE THE SCORE, and it is decided by asking the DEPLOY
 * PATH'S OWN AUTHORITY. This class used to re-state a subset of
 * {@link HostAdmission#requireInstancePlacement} inline -- admission, posture, verified
 * identity -- which meant every gate added to the deploy path since was missing here, and
 * placement could CHOOSE a host whose deploy then refused by name (the kernel-truth gate
 * was the live instance of that; the prepared-image constraint was the other). A wrong
 * eligible set is a worse defect than a wrong score, so the predicate now CALLS the gate
 * instead of imitating it, and a kind that has host-specific requirements of its own
 * answers for them through {@link InstanceKindHandler#requirePlaceableOn}.
 *
 * Three things stay placement's OWN, because they are not deploy refusals:
 * the {@code dedicated} posture's exclusivity (a host that accepts this owner would accept
 * the deploy fine -- it is the CO-LOCATION that placement must not create), the runtime
 * match, and the exclude argument.
 *
 * SUPERSEDED 2026-08-12, on the exclusivity clause only -- the runtime match and the
 * exclude argument stay placement's own. Exclusivity is now
 * {@link HostAdmission#requireDedicationRespected}, called from the gate, because the
 * premise above does not survive this class's OWN admin lane: {@link #forActor} honours a
 * caller-supplied {@code server_id} for an admin and returns it without ever walking
 * {@link #chooseForOwner}, so the check at the bottom of this file never ran for the one
 * actor who can name a host -- an admin could place a second tenant's workload onto a
 * dedicated machine and the deploy would accept it. Dedication is
 * "enforced by the allocator, not operator memory"; a rule only the tenant path runs is
 * operator memory. In the gate it binds every lane, and this class keeps consulting the
 * gate rather than re-stating it.
 *
 * Selection among the survivors is MOST REMAINING HEADROOM, lowest id as the tie-break: a
 * host with 128 GB and two small workloads outranks one with 4 GB and one large VM, which
 * a count of rows could never express. It is still deterministic, so a placement is
 * reproducible and testable, and never a function of anything the caller sent.
 *
 * CORRECTED 2026-08-13, and the worked example above is why. The score used to be FEWEST
 * BOOKED MEMORY -- the instance bucket alone, compared across hosts -- which answers a
 * different question from the one the example asks in two independent ways. It is
 * BUDGET-BLIND: a 4 GB host holding nothing scores 0 and outranks a 128 GB host holding
 * 1 GB, so the example's own 128 GB machine loses to any idle small one. (It was also
 * blind to the host-user process tier's separate bucket, deleted with that
 * lane.) Nothing ever overspent -- the eligibility CEILING has always been
 * {@link InstanceCapacity#bookableMbOn} and is unchanged -- but the fleet was packed onto
 * whichever machine happened to hold the fewest instance megabytes. The score is now the
 * same subtraction the ceiling and the {@code no_placement_capacity} refusal already
 * report: {@code bookable - booked}, maximised.
 *
 * AIDEV-NOTE: the owner label compared on a dedicated host is the QUOTA BUCKET, which
 * is the packed manage-subject set the create charged. It is deliberately the same
 * derivation HohenheimAccess.creationOwnerSubjects feeds, so "who is charged", "who
 * holds the grant" and "who may share this host" can never be three different answers.
 * HostAdmission still runs at DEPLOY: this chooser decides, that gate enforces, and a
 * host cordoned between the two refuses the deploy rather than silently placing.
 */
public final class InstancePlacement {

    /**
     * What a create knows about the workload it is placing, beyond its runtime: enough to
     * ask a host whether it could run THIS, and to price it against the host's budget.
     *
     * @param handler the kind, or null when the caller could not resolve one
     * @param settings the workload's settings, as the record will carry them
     * @param supportedRuntimes the daemon flavours it can run on; derived from the kind
     *        by {@link #of}, and carried explicitly only so a kind-less caller can still
     *        route by runtime
     * @param arrivesWhole true when the whole instance is imported (a restore, a migration), so the host is never
     *        asked for the image a new workload is built from ({@link InstanceKindHandler#requireImageOn})
     * @param declaresVolumes whether it, or the template it is made from, declares a host volume, which a kind whose
     *        records mount volumes only when they declare one asks ({@link InstanceKindHandler#requirePlaceableOn})
     * @param standsOn the hosts where what it books already stands (the shared database engine a new database goes
     *        on), so placed there it books nothing more; null for none
     */
    public record Workload(@Nullable InstanceKindHandler handler,
                           @NonNull Map<String, Object> settings,
                           @NonNull Set<String> supportedRuntimes,
                           boolean arrivesWhole,
                           boolean declaresVolumes,
                           @Nullable IntPredicate standsOn) {

        /** The workload a create is about: the kind decides the runtime and the price; it declares no volume yet. */
        public static @NonNull Workload of(@Nullable InstanceKindHandler handler,
                                           @NonNull Map<String, Object> settings) {
            return new Workload(handler, settings, runtimesOf(handler), false, false, null);
        }

        /** The workload an EXISTING record describes (the migration/drain lane): it moves whole, with its volumes. */
        public static @NonNull Workload of(@Nullable InstanceKindHandler handler,
                                           @NonNull Row instance) {
            Integer id = instance.get(InstanceModel.ID);
            return imported(handler, InstanceModel.settingsOf(instance))
                .declaring(id != null && InstanceVolumes.declaresAny(id));
        }

        /** A workload imported whole from an export (a restore): placed like a create, minus the image question. */
        public static @NonNull Workload imported(@Nullable InstanceKindHandler handler,
                                                 @NonNull Map<String, Object> settings) {
            return new Workload(handler, settings, runtimesOf(handler), true, false, null);
        }

        /** @return this workload, declaring host volumes or not */
        public @NonNull Workload declaring(boolean volumes) {
            return new Workload(this.handler, this.settings, this.supportedRuntimes, this.arrivesWhole, volumes,
                this.standsOn);
        }

        /** @return this workload, booking nothing more on the hosts {@code stands} accepts */
        public @NonNull Workload standing(@NonNull IntPredicate stands) {
            return new Workload(this.handler, this.settings, this.supportedRuntimes, this.arrivesWhole,
                this.declaresVolumes, stands);
        }

        /**
         * The runtime-only shape: no kind-specific eligibility and NO priced footprint.
         *
         * AIDEV-NOTE: only for a caller that genuinely has no kind (the runtime-routing
         * tests). It books nothing, so it would be admitted onto a host with no headroom
         * left -- never reach for it on a create path, where the kind is always known.
         */
        public static @NonNull Workload forRuntime(@NonNull String runtime) {
            return new Workload(null, Map.of(), Set.of(runtime), false, false, null);
        }

        private static @NonNull Set<String> runtimesOf(@Nullable InstanceKindHandler handler) {
            return handler != null ? handler.supportedRuntimes() : Set.of(HostModel.RUNTIME_DOCKER);
        }

        int footprintMb() {
            return this.handler == null ? 0
                : InstanceCapacity.footprintMbOf(this.handler, this.settings);
        }

        /** @return what it books placed on {@code serverId}: nothing where what it books already stands */
        int footprintMbOn(int serverId) {
            return this.standsOn != null && this.standsOn.test(serverId) ? 0 : footprintMb();
        }

        /**
         * The boundary this workload provides, derived from the kind exactly like the
         * footprint is -- a kind-less caller answers SHARED_KERNEL, because the weakest
         * isolation is the only conservative answer to "we do not know".
         */
        @NonNull WorkloadIsolation isolation() {
            return this.handler == null ? WorkloadIsolation.SHARED_KERNEL
                : this.handler.isolation();
        }
    }

    private InstancePlacement() {
    }

    /**
     * The host a create by {@code ctx} lands on.
     *
     * AN ACTOR WHO NAMES NO HOST GETS THE CHOOSER (corrected 2026-08-26). An admin used
     * to get the local daemon back UNCONDITIONALLY for a Docker-capable workload with no
     * host named -- no admission, no posture, no capacity, none of the gates every other
     * placement walks. A fresh installation's local row is {@code blocked} until an
     * operator admits it, so the create form that narrows its host pick to ELIGIBLE hosts
     * (and therefore offers nothing at all) still landed the submit on the blocked
     * machine: the visible form and the authoritative write disagreed, which is the one
     * thing a placement decision may never do. An admin who chooses nothing now either
     * lands on a host that ACCEPTS the workload or is refused by name.
     *
     * THE SEAM IS "IS THERE AN ACTOR", and it is the signature's own fact rather than a
     * guess: a null {@code ctx} is in-process work (there is no HTTP caller today that
     * passes one -- every create surface hands over the requesting context), so it has no
     * form, no picker and nobody to show a refusal to, and it keeps the implicit local
     * daemon. What it does NOT keep is a pass at deploy: {@link HostAdmission} runs there
     * either way, so a system create aimed at a blocked local daemon refuses to RUN
     * rather than running unadmitted. AIDEV-NOTE: the remaining hole is that this lane
     * still bypasses the eligible set; closing it means every fixture that creates
     * without an actor must first admit AND measure a host.
     *
     * @param requested the caller-supplied host; honoured for admins, IGNORED otherwise
     * @throws Violations one of three, each naming what to DO: {@code no_placement_capacity}
     *         (eligible hosts, all out of memory), {@code host_capacity_unproven} (eligible
     *         hosts, none measured -- run preflight on the named one) or
     *         {@code no_placement_available} (nothing accepts this owner's workload at all).
     *         Never a silent fall back to the local daemon on an ACTOR's create
     */
    public static int forActor(@Nullable AccessContext ctx, @Nullable Integer requested,
                               @NonNull Workload workload) {
        return forActor(ctx, requested, workload, HohenheimAccess.INSTANCES_CREATE);
    }

    /**
     * {@link #forActor(AccessContext, Integer, Workload)} for a thing whose global create permission is
     * {@code unbound} (a managed database's is its own): a create without it is bound by a project's allowance.
     */
    public static int forActor(@Nullable AccessContext ctx, @Nullable Integer requested,
                               @NonNull Workload workload, @NonNull Permission unbound) {
        if (requested != null && (ctx == null || HohenheimAccess.isAdmin(ctx))) {
            return requested;
        }
        if (ctx == null && workload.supportedRuntimes().contains(HostModel.RUNTIME_DOCKER)) {
            // The implicit local daemon is a DOCKER host; a kind that CANNOT run on Docker
            // has no implicit default and walks the chooser even here.
            return HostModel.localHostId();
        }
        // A create a project's allowance binds (a role's, into the project) is placed on the project's hosts only.
        Set<String> owner = HohenheimAccess.creationOwnerSubjects(ctx);
        return chooseAmong(OwnerBudget.INSTANCES.bucketOf(HohenheimAccess.packSubjects(owner)), workload, null,
            ProjectAllowances.placeableHosts(ctx, owner, unbound));
    }

    /**
     * @param packedOwner the packed manage-subject set the new instance will answer to
     * @return the chosen host id
     * @throws Violations {@code no_placement_capacity}, {@code host_capacity_unproven} or
     *         {@code no_placement_available}
     */
    public static int chooseForOwner(@NonNull String packedOwner, @NonNull Workload workload) {
        return chooseForBucket(OwnerBudget.INSTANCES.bucketOf(packedOwner), workload, null);
    }

    /**
     * The chooser over an already-derived quota bucket -- the migration/drain lane,
     * where the workload's stored {@code QUOTA_BUCKET} is the owner claim and the
     * host being drained must never be its own destination.
     *
     * @param bucket the charged bucket key (a stored {@code InstanceModel.QUOTA_BUCKET})
     * @param excludeServerId a host that may not be chosen, or null
     * @throws Violations {@code no_placement_capacity}, {@code host_capacity_unproven} or
     *         {@code no_placement_available}
     */
    public static int chooseForBucket(@NonNull String bucket, @NonNull Workload workload,
                                      @Nullable Integer excludeServerId) {
        return chooseAmong(bucket, workload, excludeServerId, null);
    }

    /**
     * {@link #chooseForBucket} among the allowed hosts only.
     *
     * @param allowed the hosts that may be chosen, null for every host; empty chooses none
     */
    private static int chooseAmong(@NonNull String bucket, @NonNull Workload workload,
                                   @Nullable Integer excludeServerId, @Nullable Set<Integer> allowed) {
        Integer chosen = null;
        long chosenFreeMb = Long.MIN_VALUE;
        // Distinguishing "nothing accepts this workload" from "everything is full" is the
        // whole difference between an operator admitting a host and an operator finding
        // one that already refused for another reason.
        boolean somethingWasFull = false;
        Integer unmeasured = null;
        // A host that passed every ADMISSION gate and was excluded only by the kind's own
        // requirement carries the one refusal an operator can act on directly (publish
        // this image on that host), so it is kept rather than folded into a generic
        // "nothing accepts this workload".
        Violations kindRefusal = null;
        // Why each host passed over by admission takes no app, with what changes it: the refusal an operator acts on
        // when nothing accepts the app (found on the fresh-install rehearsal: the bare refusal named no host).
        List<Microcopy> refusedHosts = new ArrayList<>();
        long largestFreeMb = -1;
        // The emptiest full host, whose holders the refusal names so the caller knows what to free.
        Integer emptiestFull = null;
        int footprint = workload.footprintMb();

        for (Row server : Models.get(HostModel.class).find()
                .orderBy(HostModel.ID, SortOrder.ASC).all()) {
            Integer serverId = server.get(HostModel.ID);
            if (serverId == null || serverId.equals(excludeServerId) || allowed != null && !allowed.contains(serverId)
                    || !workload.supportedRuntimes().contains(HostModel.runtimeOf(server))) {
                continue;
            }
            // AIDEV-NOTE: this call IS the deploy gate, not a copy of it. Adding a refusal to
            // HostAdmission.requireInstancePlacement automatically narrows the eligible set, which is the property
            // this seam exists to hold -- do NOT re-inline admission, posture, isolation, dedication or identity
            // checks here, however convenient the early exit looks.
            Microcopy admission = HostAdmission.instancePlacementRefusal(serverId, workload.isolation(), bucket);
            if (admission != null) {
                refusedHosts.add(PlacementRefusal.withRemedy(admission));
                continue;
            }
            KindGate gate = kindGateFor(serverId, workload);
            if (!gate.placeable()) {
                if (gate.reason() != null) {
                    kindRefusal = gate.reason();
                }
                continue;
            }
            Long budget = InstanceCapacity.budgetMbOf(server);
            if (budget == null) {
                // Eligible in every other respect, but nothing has measured it: it cannot
                // be RATIONED, so it is not something to reason about here. The operator
                // is told which host to preflight rather than left with a bare "nothing
                // accepts this".
                unmeasured = serverId;
                continue;
            }
            // The SAME ceiling the write is judged against, never a second expression that
            // happens to agree: this used to compare against the bare budget while
            // InstanceCapacity.reserve subtracted the managed-process tier's bookings, so
            // on any host running child processes placement could choose a host whose
            // write then refused host_capacity_reached by name.
            long bookable = InstanceCapacity.bookableMbOn(serverId, budget);
            long booked = InstanceCapacity.bookedMbOn(serverId);
            long free = bookable - booked;
            if (workload.footprintMbOn(serverId) > free) {
                somethingWasFull = true;
                if (emptiestFull == null || free > largestFreeMb) emptiestFull = serverId;
                largestFreeMb = Math.max(largestFreeMb, free);
                continue;
            }
            // AIDEV-NOTE: the SAME `free` the refusal above quotes and the write judges
            // against, maximised -- never `booked` on its own, which is budget-blind and
            // blind to the managed-process tier (see the class docblock's 2026-08-13
            // correction). The comparison is strict, and the walk is ordered by id ASC,
            // which is what makes the lowest id the tie-break without a second clause.
            if (free > chosenFreeMb) {
                chosen = serverId;
                chosenFreeMb = free;
            }
        }

        if (chosen == null) {
            if (kindRefusal != null) {
                throw kindRefusal;
            }
            if (somethingWasFull) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("no_placement_capacity")
                    .withArg("needed", ByteUnit.MEGABYTE.bytes(footprint))
                    .withArg("free", ByteUnit.MEGABYTE.bytes(Math.max(0, largestFreeMb)))
                    .withArg("held", InstanceCapacity.heldOn(Objects.requireNonNull(emptiestFull))));
            }
            if (unmeasured != null) {
                throw Violations.ofForm(capacityUnproven(HostModel.labelOf(unmeasured)));
            }
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("no_placement_available").withArg("hosts",
                TenantWrites.isTenantOriginated() ? List.of(HohenheimMicrocopy.VIOLATIONS.of("placement_hosts_withheld"))
                    : refusedHosts.isEmpty() ? List.of(HohenheimMicrocopy.VIOLATIONS.of("placement_no_host"))
                    : refusedHosts));
        }
        return chosen;
    }

    /**
     * @param name the host's name ({@link HostModel#labelOf})
     * @return the chooser's refusal of a host it cannot ration: no memory reading inside the freshness bound
     */
    private static @NonNull Microcopy capacityUnproven(@NonNull String name) {
        return PlacementRefusal.CAPACITY_UNPROVEN.text().withArg("name", name);
    }

    /**
     * Why the chooser would place no new app on this host, or null when it would: THE host-level placement verdict
     * the Hosts list, the host page, the attention band and the checklist read.
     *
     * AIDEV-NOTE: it asks what {@link #chooseForBucket} asks of every host, minus the one workload-specific question
     * (the kind's own placeability): the admission gate for every isolation a kind on this runtime provides (refused
     * only when all refuse, so a VM-isolated Incus host that takes VMs reads as taking apps), with the owner of a
     * workload already there (a dedicated host takes its owner's apps), else the operator, whose own new app a
     * trusted-only host takes, then the memory budget the chooser rations
     * against: an unmeasured host, and a host without room for the smallest new app (the booking rule,
     * {@link InstanceCapacity#fullRefusal}), take none. An admitted host the chooser never picks (a stale memory reading)
     * therefore never reads "Takes new apps" (as Starfleet's local host once did, measured 2026-08-29), nor does a
     * full one (Starfleet's local host with 3 MB free, 2026-10-14).
     *
     * @return the first refusal in the gate's own words, null when an ordinary new app could land here
     */
    public static @Nullable Microcopy hostRefusal(@NonNull Row server) {
        return hostRefusals(List.of(server)).apply(server);
    }

    /**
     * {@link #hostRefusal} of each of these hosts, the workloads they hold and the memory booked on them read once for
     * all of them: a list of hosts reads as many statements for one host as for many.
     *
     * @return the verdict of each of these hosts; one bad host record throws for that host alone
     */
    public static @NonNull Function<Row, @Nullable Microcopy> hostRefusals(@NonNull List<Row> servers) {
        List<Integer> ids = new ArrayList<>();
        for (Row server : servers) {
            Integer id = server.get(HostModel.ID);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<Integer, List<Row>> residents = KeyedRows.byAsked(Models.get(InstanceModel.class).find()
            .orderBy(InstanceModel.ID, SortOrder.ASC), InstanceModel.HOST_ID, ids);
        Map<Integer, Long> booked = InstanceCapacity.bookedMbOn(ids);
        return server -> hostRefusal(server, residents, booked);
    }

    /**
     * @param residents the workloads on each host, by server id
     * @param booked    the memory booked on each host, by server id
     */
    private static @Nullable Microcopy hostRefusal(@NonNull Row server, @NonNull Map<Integer, List<Row>> residents,
                                                   @NonNull Map<Integer, Long> booked) {
        Integer serverId = server.get(HostModel.ID);
        if (serverId == null) {
            return PlacementRefusal.NOT_ADMITTED.text()
                .withArg("name", String.valueOf((Object) server.get(HostModel.NAME)));
        }
        List<Row> held = residents.getOrDefault(serverId, List.of());
        String owner = held.isEmpty() ? OwnerBudget.INSTANCES.operatorBucket()
            : held.get(0).get(InstanceModel.QUOTA_BUCKET);
        Microcopy first = null;
        String runtime = HostModel.runtimeOf(server);
        for (WorkloadIsolation isolation : InstanceKinds.isolationsOn(runtime)) {
            Microcopy refusal = HostAdmission.instancePlacementRefusal(server, isolation, owner, () -> held);
            if (refusal == null) {
                return InstanceCapacity.budgetMbOf(server) == null ? capacityUnproven(HostModel.labelOf(server))
                    : InstanceCapacity.fullRefusal(server, booked.getOrDefault(serverId, 0L),
                        smallestNewAppMbOn(runtime));
            }
            if (first == null) {
                first = refusal;
            }
        }
        return first;
    }

    /**
     * What the smallest new app a user can create on this runtime books, priced as the chooser prices a create
     * ({@link Workload#footprintMb}) at its kind's default settings: what "full" means without a requested size.
     *
     * @return the memory in MB, 0 when no such kind books any (such a host is never full)
     */
    static long smallestNewAppMbOn(@NonNull String runtime) {
        long smallest = 0;
        for (String kind : InstanceKinds.kindsWhere(handler -> handler.supportedRuntimes().contains(runtime))) {
            if (!InstanceKinds.isUserDeployable(kind)) {
                continue;
            }
            long footprint = Workload.of(InstanceKinds.getHandler(kind), Map.of()).footprintMb();
            if (footprint > 0 && (smallest == 0 || footprint < smallest)) {
                smallest = footprint;
            }
        }
        return smallest;
    }

    /**
     * Why a workload of this kind cannot be placed on this host, or null when it can: THE kind-on-host verdict the
     * create form's host pick, the restore dialog and the migrate page show beside each host, and their writes refuse by.
     *
     * AIDEV-NOTE: the runtime the host runs, then the admission gate for the kind's isolation and the owner it is
     * charged to, then the kind's own placeability (a volume kind needs a quota-capable data root): the same three
     * questions {@link #chooseForBucket} asks of every host, minus capacity, which the write books. Never add a branch
     * here that one of those gates does not own. A caller without the workload's settings passes an empty map; the
     * default placeability reads none.
     *
     * @param bucket the quota bucket the workload is, or will be, charged to
     * @param declaresVolumes whether the workload, or the template it is made from, declares a host volume
     * @return the first refusal in the gate's own words
     */
    public static @Nullable Microcopy kindRefusalOn(int serverId, @NonNull InstanceKindHandler kind,
                                                    @Nullable String bucket, @NonNull Map<String, Object> settings,
                                                    boolean declaresVolumes) {
        Row server = Models.get(HostModel.class).findById(serverId);
        if (server != null) {
            Microcopy runtime = InstanceKinds.runtimeMismatch(String.valueOf((Object) server.get(HostModel.NAME)),
                HostModel.runtimeOf(server), kind.supportedRuntimes());
            if (runtime != null) {
                return runtime;
            }
        }
        Microcopy admission = HostAdmission.instancePlacementRefusal(serverId, kind.isolation(), bucket);
        if (admission != null || server == null) {
            return admission;
        }
        try {
            kind.requirePlaceableOn(String.valueOf((Object) server.get(HostModel.NAME)), settings, declaresVolumes);
            return null;
        } catch (Violations refused) {
            List<Violation> all = refused.all();
            if (all.isEmpty()) {
                throw new IllegalStateException("A kind refused a host without naming a reason");
            }
            return all.get(0).message();
        }
    }

    /**
     * A guest's settings as they land on {@code targetServerId}: the storage pool it names kept when that server's
     * Incus holds it or when the guest stays on its own server, else cleared, so it lands on that server's default
     * pool, with words saying which pool it was and which it is now.
     *
     * AIDEV-NOTE: THE one place a guest arriving elsewhere (a restore to a new record, a move) decides its pool, read
     * before the kind gate judges it. On its own server the named pool stays required: the kind gate refuses it in
     * words when it is gone. A target that cannot be asked keeps the pool, and the kind gate then refuses in words that
     * the server could not be asked; nothing is cleared on a guess. A source that is not known (the backed-up record
     * is gone) counts as another server.
     *
     * @param sourceServerId the server the guest is on or was backed up from, null when not known
     */
    public static @NonNull Arrival poolOnArrival(int targetServerId, @Nullable Integer sourceServerId,
                                                 @NonNull Map<String, Object> settings) {
        String declared = GuestStoragePool.declaredIn(settings);
        Row server = Models.get(HostModel.class).findById(targetServerId);
        if (declared == null || server == null || !HostModel.isIncus(server)
                || Objects.equals(sourceServerId, targetServerId)) {
            return new Arrival(settings, null);
        }
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        String landing;
        try {
            IncusClient incus = new HostService().incusClientFor(serverName);
            if (IncusPools.names(incus).contains(declared)) {
                return new Arrival(settings, null);
            }
            landing = IncusPools.poolFor(incus, null);
        } catch (IOException | RuntimeException unanswered) {
            Blast.log("PLACEMENT: pools of", serverName, "not read for an arriving guest -", unanswered.getMessage());
            return new Arrival(settings, null);
        }
        Map<String, Object> cleared = new LinkedHashMap<>(settings);
        cleared.remove(GuestStoragePool.SETTING);
        return new Arrival(cleared, HohenheimMicrocopy.INSTANCE.of("storage_pool_on_arrival")
            .withArg("was", declared).withArg("server", serverName).withArg("pool", landing));
    }

    /**
     * The settings a guest lands with, and the words saying its storage pool changed, null when it did not.
     */
    public record Arrival(@NonNull Map<String, Object> settings, @Nullable Microcopy told) {
    }

    /**
     * Why a NEW workload of this kind and settings cannot be created on this host, or null when it can: THE verdict a
     * create's host pick shows beside each host (the Where step of "Put something online", the instance create form,
     * a template create), so a full host is refused there and not only in the run.
     *
     * AIDEV-NOTE: the kind-on-host verdict ({@link #kindRefusalOn}), the image the new workload is built from (the
     * half {@link #kindGateFor} asks of every new workload, so an imported machine's unreadable file is refused at its
     * create, before anything exists on the host), then room for the workload's footprint, priced as the chooser
     * prices it ({@link Workload#footprintMb}) and judged by the write's own booking rule
     * ({@link InstanceCapacity#roomRefusal}); never a second capacity check. A form that does not know the requested
     * memory yet passes the settings it has (none: the kind's default footprint; a template's: its own), and the run
     * judges the final number again when it books. A daemon that cannot be asked about the image refuses nothing
     * here: the run asks it again.
     *
     * @param declaresVolumes whether the workload, or the template it is made from, declares a host volume
     */
    public static @Nullable Microcopy createRefusalOn(int serverId, @NonNull InstanceKindHandler kind,
                                                      @Nullable String bucket, @NonNull Map<String, Object> settings,
                                                      boolean declaresVolumes) {
        Microcopy refusal = kindRefusalOn(serverId, kind, bucket, settings, declaresVolumes);
        if (refusal == null) {
            refusal = imageRefusalOn(serverId, kind, settings);
        }
        return refusal != null ? refusal : roomRefusalOn(serverId, kind, settings);
    }

    /** Prices the requested settings without reserving any of the server's memory. */
    public static @Nullable Microcopy roomRefusalOn(int serverId, @NonNull InstanceKindHandler kind,
                                                    @NonNull Map<String, Object> settings) {
        return InstanceCapacity.roomRefusal(serverId, Workload.of(kind, settings).footprintMb());
    }

    /**
     * @return why the host cannot build the workload from its image, null when it can
     *
     * AIDEV-NOTE: fail closed. A judge that could not judge (the server or its daemon not answering, a probe answer
     * of no known shape) refuses, naming the server: an unjudged file is never passed on to a create.
     */
    private static @Nullable Microcopy imageRefusalOn(int serverId, @NonNull InstanceKindHandler kind,
                                                      @NonNull Map<String, Object> settings) {
        String serverName = HostModel.nameOf(serverId);
        try {
            kind.requireImageOn(serverName, settings);
            return null;
        } catch (Violations refused) {
            return refused.all().isEmpty() ? null : refused.all().get(0).message();
        } catch (RuntimeException unaskable) {
            Blast.log("PLACEMENT: the image of a", kind.getLabel(), "on server", serverName, "could not be judged -",
                unaskable.getMessage());
            return HohenheimMicrocopy.VIOLATIONS.of("image_unjudged").withArg("server", String.valueOf(serverName));
        }
    }

    /** {@link #createRefusalOn} for a kind named by its identifier; one no handler answers is refused by name. */
    public static @Nullable Microcopy createRefusalOn(int serverId, @Nullable String kind, @Nullable String bucket,
                                                      @NonNull Map<String, Object> settings, boolean declaresVolumes) {
        InstanceKindHandler handler = InstanceKinds.getHandler(kind);
        if (handler == null) {
            return HohenheimMicrocopy.VIOLATIONS.of("instance_kind_unknown").withArg("kind", String.valueOf(kind));
        }
        return createRefusalOn(serverId, handler, bucket, settings, declaresVolumes);
    }

    /**
     * The kind's verdict on one host: placeable, refused for a reason worth telling an
     * operator, or simply unaskable.
     */
    private record KindGate(boolean placeable, @Nullable Violations reason) {

        static final KindGate OK = new KindGate(true, null);

        /** Excluded, with nothing an operator could act on -- an unreachable daemon. */
        static final KindGate UNASKABLE = new KindGate(false, null);
    }

    /**
     * Ask the KIND whether this host could run these settings.
     *
     * AIDEV-NOTE: a named refusal is KEPT because this host already passed every admission
     * gate, so "publish that image here" is the one actionable sentence in the whole walk;
     * folding it into no_placement_available is what would make
     * {@code host_prepared_image_missing} unreachable microcopy. An unreachable daemon is
     * excluded SILENTLY: the deploy there would fail on the same daemon, and pointing the
     * operator at a transient connection error as though it were the placement reason is
     * worse than the generic refusal.
     */
    private static @NonNull KindGate kindGateFor(int serverId, @NonNull Workload workload) {
        if (workload.handler() == null) {
            return KindGate.OK;
        }
        try {
            String serverName = HostModel.nameOf(serverId);
            workload.handler().requirePlaceableOn(serverName, workload.settings(), workload.declaresVolumes());
            if (!workload.arrivesWhole()) {
                workload.handler().requireImageOn(serverName, workload.settings());
            }
            return KindGate.OK;
        } catch (Violations refused) {
            return new KindGate(false, refused);
        } catch (RuntimeException unreachable) {
            return KindGate.UNASKABLE;
        }
    }

}
