package be.elevenways.hohenheim.server.instance;

import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.host.HostCapacityView;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.auth.ReadableRecords;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.PlacementRefusal;
import be.elevenways.hohenheim.server.quota.ChargedDimension;
import be.elevenways.hohenheim.server.quota.ChargedModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.quota.QuotaExceeded;
import be.elevenways.zenit.common.orm.quota.Quotas;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.ToIntBiFunction;

/**
 * PER-HOST memory capacity: the InstanceQuota shape, but the bucket is a HOST rather than
 * an owner, so the thing being rationed is physics instead of policy.
 *
 * THE PRODUCT DECISION (the owner's, 2026-11-25):
 *
 * An app declares TWO amounts. Its RESERVED memory ({@code memory_reserved_mb}) is what it
 * is guaranteed, and is what this ledger books against its host. Its MAXIMUM
 * ({@code memory_limit_mb}) is what it may grow to, and is the cgroup / VM memory cap the
 * driver enforces. An app that states only the maximum reserves all of it, exactly as
 * before the split, and one that states neither books its KIND's declared footprint
 * ({@link InstanceKindHandler#defaultFootprintMb}): the denominator is never zero, the
 * exact defect that made a limits-summed budget decoration. The booking is therefore no
 * longer the cap: charge == reservation, cap == maximum, and reservation <= maximum is
 * refused otherwise ({@code memory_reserved_above_maximum}). The sum of maximums is shown
 * beside the booking ({@link #maximumsMbOn}) and is never booked.
 *
 * Robbedoes on 2026-11-25 is why, in the owner's own figures: 18 apps booked 10,880 of 11,683 MB at their caps
 * while using about a third, and a new 1 GB app was refused. The memory health checks
 * ({@link MemoryHealth}) say when a reservation is too small or far too large.
 *
 * The two honest questions, answered:
 *
 * 1. The reservations exceed the host: the reservation refuses BY NAME
 *    ({@code host_capacity_reached}, naming the host, what was asked and what is free),
 *    and placement never offers such a host in the first place, so the common path is a
 *    different host rather than a refusal. Overcommit is available and DELIBERATE: the ONE
 *    ratio ({@code capacity.memory_overcommit_ratio}) multiplies the bookable total the
 *    reservations are booked against, and the setting's own description says who settles
 *    that bet.
 * 2. The reservations fit but the host is really full: apps grow past their reservations
 *    up to their maximums, so this CAN happen now, by the operator's own declaration; the
 *    Docker soft limit ({@code MemoryReservation}) is the kernel's promise to reclaim an app
 *    down to its reservation first, and the host-memory and near-maximum checks say it
 *    before the OOM killer does. Anything NOT booked -- page cache, the daemon itself,
 *    disk and CPU -- is what {@code capacity.host_memory_reserve_mb} exists for.
 *
 * AIDEV-NOTE: a workload is booked on its RECORD'S EXISTENCE, not on whether it is
 * running. A stopped guest can be started again without asking anyone, so a control plane
 * that only booked running workloads would accept guests it then could not start -- the
 * refusal would land on START, after the operator already believed the thing existed. The
 * visible consequence, and it is intended: a fleet of defined-but-stopped guests consumes
 * the host budget. Freeing it means destroying a record (or shrinking its declared
 * memory), which is exactly the decision an operator should be making.
 *
 * AIDEV-NOTE: the budget is read from the STORED preflight fact {@code mem_total}, which
 * is a measurement, and measurements go stale. An unreadable or too-old reading yields NO
 * budget -- never an unlimited one -- and a host with no budget is one
 * {@link InstancePlacement} refuses to CHOOSE, by its own name
 * ({@code host_capacity_unproven}, telling the operator which host to preflight). The
 * freshness bound is {@code capacity.facts_max_age_hours}, and it answers a different
 * question from {@code hosts.contact_max_age_minutes}: this one asks how old a MEASUREMENT
 * may be before it stops being a budget, that one asks how long a host may go without
 * ANSWERING before it stops receiving work. A host can fail either independently -- a
 * chatty daemon nobody has preflighted in a year, or a freshly preflighted host that went
 * silent an hour later -- so neither bound subsumes the other. The kernel-truth gate
 * deliberately still has no bound at all, for the reason recorded on
 * {@code HostAdmission.requireKernelTruth}: it pairs its stored evidence with a LIVE read
 * of whether the record still declares the lane.
 *
 * AIDEV-NOTE: every terminating path must release, and InstanceService.destroy soft-
 * deletes through save() so the remove hooks NEVER fire there. The transitions
 * {@link ChargedModel} runs for {@link #HOST_MEMORY} are therefore the whole contract:
 * create, soft-delete, restore, HOST CHANGE (an admin repointing InstanceModel.HOST_ID
 * through the CMS form -- NOT the migration handoff, which is a fenced updateAll that fires
 * no hooks at all and moves its charge explicitly through openMigrationWindow), footprint
 * change, and hard delete. A refusal later in the same charge hook (the root disk) unwinds
 * this booking; a refusal after the hook does so only inside an ambient transaction, and
 * the QuotaReconciler repairs the rest.
 */
public final class InstanceCapacity {

    /** Consumer-namespaced bucket prefix; the host id follows it. */
    static final String BUCKET_PREFIX = "hohenheim:host_mem_mb:";

    private InstanceCapacity() {
    }

    /** The capacity bucket of one host; host ids are short, so this never needs folding. */
    public static @NonNull String bucketOf(int serverId) {
        return BUCKET_PREFIX + serverId;
    }

    /** How much workload memory (MB) is currently booked on a host. */
    public static long bookedMbOn(int serverId) {
        return Quotas.usedOf(bucketOf(serverId));
    }

    /** {@link #bookedMbOn(int)} of several hosts in one read of the ledger, by server id. */
    public static @NonNull Map<Integer, Long> bookedMbOn(@NonNull Collection<Integer> serverIds) {
        Map<String, Integer> byBucket = new HashMap<>();
        for (Integer serverId : serverIds) {
            byBucket.put(bucketOf(serverId), serverId);
        }
        Map<Integer, Long> booked = new HashMap<>();
        if (!byBucket.isEmpty()) {
            Quotas.usedOf(byBucket.keySet()).forEach((bucket, used) -> booked.put(byBucket.get(bucket), used));
        }
        return booked;
    }

    /**
     * THE ceiling the instance tier is judged against on one host.
     *
     * AIDEV-NOTE: ONE derivation, on purpose, and it is the fix for a chooser and a write
     * that disagreed -- {@link #reserve} and {@link InstancePlacement#chooseForBucket} once
     * compared against different numbers, so placement could CHOOSE a host whose write then
     * refused {@code host_capacity_reached}. Both sides call THIS; never re-spell it at a
     * call site. The subtraction it used to carry was the managed-process tier's separate
     * bucket, deleted with the host-user lane; the instance tier
     * is now the only bucket on a host.
     */
    public static long bookableMbOn(int serverId, long budgetMb) {
        return Math.max(0, budgetMb);
    }

    /**
     * THE capacity ledger of one host as every surface reads it: the admin overview page's
     * bar and facts, and the {@code /api/v1/hosts} lane behind {@code hoh host}.
     *
     * AIDEV-NOTE: one derivation on purpose. The panel and the CLI quoting different
     * numbers for the same host is the whole reason the operator was reading
     * {@code docker stats} instead. {@code measured} false is an explicit state, never a
     * zero budget: a host whose reading cannot carry a decision is not an empty host.
     */
    public static @NonNull HostCapacityView viewOf(@NonNull Row server, int serverId) {
        Long budget = budgetMbOf(server);
        boolean hasReading = server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> map
            && map.get(HostPreflight.MEM_TOTAL_FACT) instanceof Number;
        Instant measuredAt = HostPreflight.factMeasuredAt(server, HostPreflight.MEM_TOTAL_FACT);
        if (measuredAt == null && hasReading) {
            measuredAt = server.get(HostModel.PROBED_AT);
        }
        Integer maxAge = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Capacity.FACTS_MAX_AGE_HOURS);
        return new HostCapacityView(
            budget != null,
            budget == null && hasReading,
            budget != null ? Math.clamp(budget, 0, Integer.MAX_VALUE) : 0,
            Math.clamp(bookedMbOn(serverId), 0, Integer.MAX_VALUE),
            budget != null ? Math.clamp(bookableMbOn(serverId, budget), 0, Integer.MAX_VALUE) : 0,
            measuredAt != null ? measuredAt.toString() : null,
            maxAge != null ? maxAge : 0,
            Math.clamp(maximumsMbOn(serverId), 0, Integer.MAX_VALUE));
    }

    // -- the budget -----------------------------------------------------------

    /**
     * The bookable workload memory (MB) of a host, or null when the stored reading cannot
     * carry a decision (never probed, no memory fact, or older than the freshness bound).
     */
    public static @Nullable Long budgetMbOf(@NonNull Row server) {
        Long totalMb = totalMbOf(server);
        if (totalMb == null) {
            return null;
        }
        Double ratio = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Capacity.MEMORY_OVERCOMMIT_RATIO);
        long bookable = totalMb - reserveMb();
        if (bookable <= 0) {
            return 0L;
        }
        double factor = ratio == null || ratio <= 0 ? 1.0 : ratio;
        return (long) (bookable * factor);
    }

    /** The memory (MB) every host keeps back from booking, for everything that is not a booked workload. */
    public static int reserveMb() {
        Integer reserve = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB);
        return reserve == null ? 0 : Math.max(0, reserve);
    }

    /** @return the host's total memory (MB) as last measured, null when never or too long ago to carry a decision */
    public static @Nullable Long totalMbOf(@NonNull Row server) {
        return readingIsFresh(server) ? measuredMemoryMbOf(server) : null;
    }

    /** The host's measured total memory in MB, from the stored preflight facts. */
    private static @Nullable Long measuredMemoryMbOf(@NonNull Row server) {
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(HostPreflight.MEM_TOTAL_FACT) instanceof Number bytes)) {
            return null;
        }
        long mb = bytes.longValue() / ByteUnit.MEGABYTE.factor();
        return mb > 0 ? mb : null;
    }

    /**
     * Whether the stored reading is inside the declared freshness bound.
     *
     * AIDEV-NOTE: the age is the MEASUREMENT's own, never {@code probed_at}. Since
     * {@link be.elevenways.hohenheim.server.host.HostPreflight#store} merges rather than
     * replaces, a preflight that could not reach the daemon stamps {@code probed_at} while
     * re-measuring nothing -- reading that column here would refresh the apparent age of a
     * number the run never looked at, which is the same lie the wholesale replace told in
     * the other direction. The fallback exists only for records stored before per-fact
     * provenance, whose reading really is as old as their last probe.
     */
    private static boolean readingIsFresh(@NonNull Row server) {
        Instant measuredAt = HostPreflight.factMeasuredAt(server,
            HostPreflight.MEM_TOTAL_FACT);
        if (measuredAt == null) {
            measuredAt = server.get(HostModel.PROBED_AT);
        }
        return HostPreflight.measuredRecently(measuredAt);
    }

    // -- the footprint --------------------------------------------------------

    /**
     * The memory (MB) one instance row is booked at, its RESERVED amount: its declared reservation, else its declared
     * maximum, else its kind's declared footprint.
     *
     * @return the footprint, or 0 when the kind is unknown (a kind whose handler class is
     *         gone cannot be deployed either, so booking nothing for it is honest)
     */
    public static int footprintMbOf(@NonNull Row instance) {
        return amountOf(instance, InstanceCapacity::footprintMbOf);
    }

    /** The same derivation from a kind and its settings, before any record exists. */
    public static int footprintMbOf(@NonNull InstanceKindHandler handler,
                                    @NonNull Map<String, Object> settings) {
        return ResourceLimits.fromSettings(settings, handler.defaultFootprintMb(settings))
            .bookedMemoryMb();
    }

    /** The memory cap (MB) of a kind with these settings: the declared maximum, else the kind's footprint. */
    public static int maximumMbOf(@NonNull InstanceKindHandler handler, @NonNull Map<String, Object> settings) {
        return ResourceLimits.fromSettings(settings, handler.defaultFootprintMb(settings))
            .maximumMemoryMb();
    }

    /** @return one row's amount by {@code derivation}, 0 for an unknown kind or a role that holds no memory */
    private static int amountOf(@NonNull Row instance,
                                @NonNull ToIntBiFunction<InstanceKindHandler, Map<String, Object>> derivation) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(instance);
        if (handler == null || !InstanceModel.roleHoldsMemory(instance.get(InstanceModel.RUNTIME_ROLE))) {
            return 0;
        }
        return derivation.applyAsInt(handler, InstanceModel.settingsOf(instance));
    }

    /**
     * The memory (MB) an app reserves as its settings declare it now: the guaranteed amount its host books for it, and
     * what the memory health checks ({@link MemoryHealth}) hold its use against.
     *
     * AIDEV-NOTE: the ONE reading of "reserved" outside the booking itself. A record whose releases book for it (an
     * application) reserves nothing itself.
     */
    public static long reservedMbOf(@NonNull Row instance) {
        return booksNothing(InstanceKinds.handlerOf(instance)) ? 0 : footprintMbOf(instance);
    }

    /** The memory (MB) an app may grow to, the cap its runtime enforces; 0 when it holds none. */
    public static long maximumMbOf(@NonNull Row instance) {
        return booksNothing(InstanceKinds.handlerOf(instance)) ? 0
            : amountOf(instance, InstanceCapacity::maximumMbOf);
    }

    /** Whether the app's own settings declare a reserved memory; without one its host books all of its maximum. */
    static boolean reservesExplicitly(@NonNull Row instance) {
        return ResourceLimits.fromSettings(InstanceModel.settingsOf(instance)).reservedMb() != null;
    }

    /**
     * The sum of the maximums (MB) of the apps booked on a host: what they may all grow to together, shown beside
     * what is booked; nothing is booked against it and no ratio applies to it.
     */
    public static long maximumsMbOn(int serverId) {
        long sum = 0;
        for (Row instance : Models.get(InstanceModel.class).find()
                .where(InstanceModel.HOST_ID.eq(serverId)).all()) {
            sum += maximumMbOf(instance);
        }
        return sum;
    }

    /**
     * Refuses a reservation above the maximum on a write that leaves the row live, naming both amounts.
     *
     * AIDEV-NOTE: unlike {@link #effectiveMb} this has no {@link #booksNothing} guard, on purpose: an application
     * books nothing itself, but its settings are the declaration every release it deploys inherits, so a reservation
     * above its maximum is refused on the application rather than on its next deploy.
     *
     * @throws Violations {@code memory_reserved_above_maximum} on {@code memory_reserved_mb}
     */
    static void requireReservationWithinMaximum(@NonNull Row row, @Nullable Row stored) {
        InstanceKindHandler handler = InstanceKinds.getHandler(row.afterWrite(InstanceModel.KIND, stored));
        if (handler == null) {
            return;
        }
        Map<String, Object> settings = settingsAfterWrite(row, stored);
        Integer reserved = ResourceLimits.fromSettings(settings).reservedMb();
        int maximum = maximumMbOf(handler, settings);
        if (reserved != null && maximum > 0 && reserved > maximum) {
            throw Violations.ofField(InstanceKindFields.MEMORY_RESERVED_MB, reserved,
                HohenheimMicrocopy.VIOLATIONS.of("memory_reserved_above_maximum")
                    .withArg("reserved", ByteUnit.MEGABYTE.bytes(reserved))
                    .withArg("maximum", ByteUnit.MEGABYTE.bytes(maximum)));
        }
    }

    // -- the gate -------------------------------------------------------------

    /**
     * Book {@code amountMb} on a host, atomically against its budget.
     *
     * AIDEV-NOTE: THE scope decision, and it is the difference between a gate and a
     * roadblock. A host with no usable reading is NOT refused here -- the booking still
     * happens (usage is counted either way, the MAX_INSTANCES_PER_OWNER precedent
     * verbatim) and it is judged against nothing. That is not "pretending capacity
     * exists": {@link InstancePlacement} never CHOOSES an unmeasured host, so the only way
     * to land on one is for an operator to name it, or for an operator-tier workload (a
     * site's lowered container on the implicit local daemon) to be converged onto it. Both
     * are explicit operator choices about the operator's own machine, and refusing them
     * would mean a fresh install could not run a single site until someone ran preflight.
     * The moment a preflight lands, the ledger already holds honest numbers.
     *
     * The property that matters survives intact: on every host placement can choose, the
     * denominator is a real measurement and this gate CAN fail.
     *
     * @throws Violations {@code host_capacity_reached} when the workload does not fit
     */
    public static void reserve(int serverId, long amountMb) {
        if (amountMb <= 0) {
            return;
        }
        try {
            Quotas.reserve(bucketOf(serverId), amountMb, limitMbOn(serverId));
        } catch (QuotaExceeded full) {
            throw Violations.ofForm(capacityReached(serverId, amountMb, full.getLimit() - full.getUsed()));
        }
    }

    /**
     * Why {@code amountMb} would not fit on this host now, or null when it would: {@link #reserve}'s own question
     * (its limit, the booked amount, the guard {@code used <= limit - amount}) asked without booking, for a form that
     * judges a host before the write books it.
     *
     * AIDEV-NOTE: the answer can go stale before the write, which stays the arbiter; a host with no usable reading is
     * never refused here, exactly as {@link #reserve} books it against nothing.
     */
    public static @Nullable Microcopy roomRefusal(int serverId, long amountMb) {
        Long free = freeMbShortOf(serverId, amountMb);
        return free == null ? null : capacityReached(serverId, amountMb, free);
    }

    /**
     * {@link #roomRefusal}'s question, answered with a figure for a refusal worded by its caller.
     *
     * @return what this host can still book now, never below 0, when {@code amountMb} would not fit; null when it would
     */
    public static @Nullable Long freeMbShortOf(int serverId, long amountMb) {
        long free = freeMbOn(serverId);
        return fits(amountMb, free) ? null : Math.max(0, free);
    }

    /**
     * Why this host takes no new app at all, or null: {@link #roomRefusal}'s rule asked for the smallest new app, worded
     * for a reader with no workload in hand (the Hosts list, the host pick's line).
     *
     * @param server     the host's row, already read
     * @param bookedMb   what is booked on it now ({@link #bookedMbOn})
     * @param smallestMb what the smallest new app books at its kind's default; 0 when none books memory (never full)
     */
    public static @Nullable Microcopy fullRefusal(@NonNull Row server, long bookedMb, long smallestMb) {
        long free = limitMbOn(server, server.get(HostModel.ID)) - bookedMb;
        return fits(smallestMb, free) ? null : PlacementRefusal.FULL.text()
            .withArg("name", HostModel.labelOf(server))
            .withArg("free", ByteUnit.MEGABYTE.bytes(Math.max(0, free)))
            .withArg("smallest", ByteUnit.MEGABYTE.bytes(smallestMb));
    }

    /** {@link #reserve}'s guard ({@code used <= limit - amount}) asked without booking; nothing always fits. */
    private static boolean fits(long amountMb, long freeMb) {
        return amountMb <= 0 || amountMb <= freeMb;
    }

    /** @return what {@link #reserve} could still book on this host now; unbounded without a usable reading */
    private static long freeMbOn(int serverId) {
        return limitMbOn(serverId) - bookedMbOn(serverId);
    }

    /** @return the cap {@link #reserve} judges a booking on this host against; unbounded without a usable reading */
    private static long limitMbOn(int serverId) {
        return limitMbOn(Models.get(HostModel.class).findById(serverId), serverId);
    }

    /** @param server the host's row, null for one that is gone */
    private static long limitMbOn(@Nullable Row server, int serverId) {
        Long budget = server == null ? null : budgetMbOf(server);
        return budget == null ? Long.MAX_VALUE : bookableMbOn(serverId, budget) + pendingReleaseOn(serverId);
    }

    /** @return whether every violation of a refused write is the host ledger's own capacity refusal */
    public static boolean isCapacityRefusal(@NonNull Violations refused) {
        return !refused.isEmpty() && refused.all().stream()
            .allMatch(violation -> CAPACITY_REACHED.equals(violation.message().key()));
    }

    private static final String CAPACITY_REACHED = "host_capacity_reached";

    private static @NonNull Microcopy capacityReached(int serverId, long neededMb, long freeMb) {
        return HohenheimMicrocopy.VIOLATIONS.of(CAPACITY_REACHED)
            .withArg("name", HostModel.labelOf(serverId))
            .withArg("needed", ByteUnit.MEGABYTE.bytes(neededMb))
            .withArg("free", ByteUnit.MEGABYTE.bytes(Math.max(0, freeMb)))
            .withArg("held", heldOn(serverId));
    }

    /**
     * What holds a host's booked memory, for a refusal that ran out of it: every app holding some, largest first, each
     * by its code and name as the caller may read it, the ones it may not read summed, and what no live app holds; the
     * rule it rests on is said too: an app in the trash and a retired release hold none (trashing releases a booking,
     * a restore books it again), so freeing memory means deleting, or shrinking, one of the apps named.
     */
    static @NonNull Microcopy heldOn(int serverId) {
        List<Row> rows = Models.get(InstanceModel.class).find().where(Criteria.or(
            InstanceModel.HOST_ID.eq(serverId), InstanceModel.MIGRATE_TARGET_ID.eq(serverId))).all();
        String bucket = bucketOf(serverId);
        Map<Row, Long> held = new HashMap<>();
        long accounted = 0;
        for (Row row : rows) {
            long amount = 0;
            for (ChargedDimension.Charge charge : HOST_MEMORY.reconciled(row)) {
                if (bucket.equals(charge.bucket())) amount += charge.amount();
            }
            if (amount > 0) held.put(row, amount);
            accounted += amount;
        }
        List<Row> largest = new ArrayList<>(held.keySet());
        largest.sort(Comparator.comparing(held::get, Comparator.reverseOrder()));
        List<Microcopy> holders = new ArrayList<>();
        long others = 0;
        int unnamed = 0;
        for (Row row : largest) {
            OwnedInstances.Known known = appSaid(row);
            if (known == null) {
                others += held.get(row);
                unnamed++;
            } else {
                // A stopped app is said as stopped: it keeps its share while it stops (the rule above), which is the
                // one holder an operator may not expect.
                boolean stopped = InstanceModel.STATUS_STOPPED.equals(row.get(InstanceModel.STATUS));
                holders.add(HohenheimMicrocopy.VIOLATIONS.of(stopped ? "capacity_holder_stopped" : "capacity_holder")
                    .withArg("app", known.name()).withArg("code", String.valueOf(known.code()))
                    .withArg("booked", ByteUnit.MEGABYTE.bytes(held.get(row))));
            }
        }
        if (unnamed > 0) {
            holders.add(HohenheimMicrocopy.VIOLATIONS.of("capacity_holders_other").withArg("count", unnamed)
                .withArg("booked", ByteUnit.MEGABYTE.bytes(others)));
        }
        long unaccounted = bookedMbOn(serverId) - accounted;
        if (unaccounted > 0) {
            holders.add(HohenheimMicrocopy.VIOLATIONS.of("capacity_held_by_none")
                .withArg("booked", ByteUnit.MEGABYTE.bytes(unaccounted)));
        }
        return holders.isEmpty() ? HohenheimMicrocopy.VIOLATIONS.of("capacity_held_by_nothing")
            : HohenheimMicrocopy.VIOLATIONS.of("capacity_held_by").withArg("holders", List.copyOf(holders));
    }

    /**
     * @return an app as its reader knows it ({@link OwnedInstances#knownAs}: a database server's engine as that
     *         server), null when the work in flight may not read that record
     */
    private static OwnedInstances.@Nullable Known appSaid(@NonNull Row app) {
        OwnedInstances.Known known = OwnedInstances.knownAs(app);
        return ReadableRecords.readable(known.model(), known.id()) ? known : null;
    }

    /** Per thread: host id -> memory a workload this thread is replacing is about to release. */
    private static final ThreadLocal<Map<Integer, Long>> PENDING_RELEASE =
        ThreadLocal.withInitial(HashMap::new);

    /**
     * Run {@code body} with {@code amountMb} on {@code serverId} counted as ABOUT TO BE
     * RELEASED, so a reservation the body takes may exceed the host budget by exactly
     * that much -- the shape of a database moving onto a shared engine: the engine must
     * be booked while the dedicated container it absorbs still holds its charge, and a
     * full host refused the engine for the very memory the move was freeing (robbedoes,
     * 2026-09-02: 9,984 booked of 10,915, engine 1,024, dedicated 512 about to go).
     *
     * AIDEV-NOTE: this is a CREDIT ON THE LIMIT, never a release: the bucket really is
     * charged for both until the replaced workload's row is destroyed, which is the
     * migration window's "booked on both" rule again. A move that fails after the
     * reservation leaves the host over its budget by at most the credit -- the
     * survivable direction (placement refuses one workload too many until the next
     * successful move or an operator resize) -- and never hands memory out twice. Host
     * side only: the owner memory quota is tenant policy and the engine is charged to
     * the operator regardless.
     */
    public static <T> T withPendingRelease(int serverId, long amountMb, @NonNull Supplier<T> body) {
        if (amountMb <= 0) {
            return body.get();
        }
        Map<Integer, Long> credits = PENDING_RELEASE.get();
        long before = credits.getOrDefault(serverId, 0L);
        credits.put(serverId, before + amountMb);
        try {
            return body.get();
        } finally {
            if (before == 0) {
                credits.remove(serverId);
            } else {
                credits.put(serverId, before);
            }
            if (credits.isEmpty()) {
                PENDING_RELEASE.remove();
            }
        }
    }

    private static long pendingReleaseOn(int serverId) {
        return PENDING_RELEASE.get().getOrDefault(serverId, 0L);
    }

    /** Hand booked memory back; a non-positive amount is a no-op, never a clamp slog. */
    public static void release(int serverId, long amountMb) {
        if (amountMb > 0) {
            Quotas.release(bucketOf(serverId), amountMb);
        }
    }

    // -- the migration window -------------------------------------------------

    /**
     * THE migration ledger contract, and the reason it is a pair of explicit calls rather
     * than a hook: {@link InstanceOperationGuard#handoff} repoints the host with a FENCED
     * {@code updateAll}, which by the ORM's own contract fires no write hooks -- so
     * the host-memory rebook never ran on a migration or a drain. The source kept its charge
     * forever (a fully drained host read as fully booked and {@code chooseForBucket} then
     * refused it {@code no_placement_capacity} -- draining a host removed it from the pool
     * permanently), the destination booked nothing, and a later {@code save()} could not
     * heal it because a rebook moves nothing when host and amount both match.
     *
     * ORDERING, which is the real question, since the ledger move and the fenced write can
     * never be one statement: the destination is booked when the migration WINDOW OPENS
     * (here), and the source is released only when the fenced handoff has MATCHED. For the
     * whole window the workload is charged on BOTH hosts, which is exactly right -- its
     * data really does exist on both -- and over-conservative is the only acceptable
     * direction: booked on both refuses one placement too many, booked on NEITHER hands
     * the same megabytes out twice.
     *
     * That also makes the crash windows settle honestly, because the ledger is a table and
     * survives the controller: a killed controller leaves the destination booking behind,
     * and the boot settle performs exactly ONE of the two releases -- forward
     * ({@code handoff}) releases the source, rollback ({@code clearMigration}) releases the
     * destination. Neither ever re-reserves, so a crash cannot double-book. The one
     * remaining gap is deliberate and is why this runs BEFORE {@code stampMigrating}: a
     * kill between the two statements leaks a destination booking no settle will find,
     * because the record never became recoverable. Booked-too-much is survivable
     * (a preflight-driven number an operator can see); the reverse order would have a
     * settle release a booking that was never taken, and an over-release is the shape that
     * ZEROES a bucket and wipes every other live workload's charge on that host.
     *
     * AIDEV-NOTE: the reserved amount is RETURNED so {@code stampMigrating} can persist
     * it as {@code MIGRATE_RESERVED_MB} in the very statement that opens the window, and
     * both settle halves release that stored amount ({@link #windowReservedOf}) instead
     * of recomputing it. The recompute was the drift bug: a window is minutes long, and
     * any change to the row's booked amount inside it (a footprint edit, a kind default
     * changing across an upgrade) made the settle release a number the window never
     * reserved -- the over-release shape the paragraph above names. The mid-window freeze
     * ({@link #refuseMidWindowMove}) closes the editing lane; the stamp closes every other one.
     *
     * @return the amount (MB) reserved on the destination
     * @throws Violations {@code host_capacity_reached} when the destination has no room
     */
    static long openMigrationWindow(int instanceId, int targetServerId) {
        long amount = bookedOfInstance(instanceId);
        reserve(targetServerId, amount);
        return amount;
    }

    /** What one instance record holds against a host bucket; 0 for an absent record. */
    public static long bookedOfInstance(int instanceId) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        return row == null ? 0 : bookedOf(row);
    }

    /**
     * The exact amount the open migration window reserved on the destination: the stamp
     * written by {@code stampMigrating}, else (a window opened before the stamp existed)
     * the old recompute, logged because it can be the wrong number.
     */
    static long windowReservedOf(@Nullable Row stored) {
        if (stored == null) {
            return 0;
        }
        Integer reserved = stored.get(InstanceModel.MIGRATE_RESERVED_MB);
        if (reserved != null) {
            return reserved;
        }
        long derived = bookedOf(stored);
        Blast.log("CAPACITY: migration window of instance", stored.get(InstanceModel.ID),
            "carries no reserved stamp; releasing the current booking", derived);
        return derived;
    }

    /**
     * What the SOURCE host is actually holding for a mid-migration row: its stamp, or 0
     * for a hostless row -- a row with no host was never booked anywhere
     * ({@link #book} skips it), so a handoff from the implicit local daemon must not
     * release a charge the local bucket never received.
     */
    static long sourceBookedOf(@Nullable Row stored) {
        if (stored == null || stored.get(InstanceModel.HOST_ID) == null) {
            return 0;
        }
        return bookedOf(stored);
    }

    // -- the dimension ----------------------------------------------------------

    /**
     * The host-memory dimension of {@link ChargedModel#INSTANCES}: a live row's footprint on
     * the host it names, the booked amount stamped as {@code capacity_mb} so the release
     * always hands back exactly what was taken even after the settings change.
     *
     * AIDEV-NOTE: the bucket FOLLOWS the row's host, so a host change is a bucket move --
     * ChargedModel releases the source first and then reserves the destination. The reverse
     * would need the destination's headroom while the source still holds the charge, so
     * migrating between two equally full hosts would refuse itself; a refused destination
     * now also unwinds the source release, so the record neither moves nor loses its booking.
     * A row with no host (the implicit local daemon's null spelling) was never booked.
     */
    public static final ChargedDimension HOST_MEMORY = new ChargedDimension() {

        @Override
        public @NonNull String key() {
            return "host_memory";
        }

        @Override
        public @NonNull String prefix() {
            return BUCKET_PREFIX;
        }

        @Override
        public @Nullable Charge held(@NonNull Row stored) {
            Integer serverId = stored.get(InstanceModel.HOST_ID);
            if (serverId == null) {
                return null;
            }
            return new Charge(bucketOf(serverId), bookedMbOf(stored),
                stored.get(InstanceModel.CAPACITY_MB) == null);
        }

        @Override
        public @Nullable Charge claim(@NonNull Row row, @Nullable Row stored,
                                      @NonNull Transition transition) {
            Integer serverId = row.afterWrite(InstanceModel.HOST_ID, stored);
            Charge claim = serverId == null ? null
                : new Charge(bucketOf(serverId), effectiveFootprintMb(row, stored), false);
            if (transition == Transition.REBOOK && stored != null) {
                refuseMidWindowMove(stored, claim);
            }
            return claim;
        }

        @Override
        public void reserve(@NonNull String bucket, long amount) {
            InstanceCapacity.reserve(hostIdOf(bucket), amount);
        }

        @Override
        public void stamp(@NonNull Row row, @Nullable Charge charge) {
            row.set(InstanceModel.CAPACITY_MB, charge == null ? 0 : (int) charge.amount());
        }

        /** A reservation above the maximum is no booking at all: it is refused before anything is charged. */
        @Override
        public void validate(@NonNull Row row, @Nullable Row stored) {
            requireReservationWithinMaximum(row, stored);
        }

        /**
         * A live row mid-migration holds its booking on the SOURCE and the open window's on
         * the DESTINATION ({@code migrate_reserved_mb}); the reconcile must count both, or it
         * releases the window's booking as drift and the settle then over-releases.
         */
        @Override
        public @NonNull List<Charge> reconciled(@NonNull Row live) {
            List<Charge> charges = new ArrayList<>();
            Charge held = this.held(live);
            if (held != null) {
                charges.add(held);
            }
            Integer target = live.get(InstanceModel.MIGRATE_TARGET_ID);
            if (target != null) {
                Integer reserved = live.get(InstanceModel.MIGRATE_RESERVED_MB);
                charges.add(new Charge(bucketOf(target),
                    reserved != null ? Math.max(0, reserved) : bookedMbOf(live), reserved == null));
            }
            return charges;
        }
    };

    /**
     * THE mid-window freeze (paired with the MIGRATE_RESERVED_MB
     * stamp).
     *
     * AIDEV-NOTE: the charge hook runs on ANY save of a live row -- a plain CMS form edit
     * included -- and a migration window is minutes long. Letting a footprint or host change
     * land mid-window restamps CAPACITY_MB and shifts the source bucket while the window's
     * destination booking stays at the OLD amount, so the settle's arithmetic can no longer
     * match what was reserved. Amount-neutral edits (a rename) stay allowed; requireOperable
     * cannot cover this lane because it guards only the service funnels.
     *
     * @throws Violations {@code instance_busy} when the write would move a mid-window booking
     */
    private static void refuseMidWindowMove(@NonNull Row stored,
                                            ChargedDimension.@Nullable Charge claim) {
        ChargedDimension.Charge held = HOST_MEMORY.held(stored);
        boolean moves = held == null ? claim != null : !held.sameBooking(claim);
        if (moves && InstanceModel.STATUS_MIGRATING.equals(stored.get(InstanceModel.STATUS))) {
            throw Violations.ofForm(HohenheimViolations.instanceRefusalText("instance_busy", stored, null)
                .withArg("status", InstanceModel.STATUS_MIGRATING));
        }
    }

    /** The host id behind one of this dimension's buckets -- the inverse of {@link #bucketOf}. */
    private static int hostIdOf(@NonNull String bucket) {
        return Integer.parseInt(bucket.substring(BUCKET_PREFIX.length()));
    }

    /**
     * THE amount one instance row holds against its host bucket: the STAMP when it has
     * one, else the footprint its settings imply.
     *
     * AIDEV-NOTE: public because every OTHER reader of this fact -- the reconciler's
     * expected-bucket sum and the host API's per-workload rows -- must get the number the
     * release will actually hand back. Two spellings of "what is this row booked at" is
     * how a reconciler reports drift that does not exist.
     */
    public static long bookedMbOf(@NonNull Row instance) {
        if (booksNothing(InstanceKinds.handlerOf(instance))) {
            return 0;
        }
        Integer stamped = instance.get(InstanceModel.CAPACITY_MB);
        return Math.max(0, stamped != null ? stamped : footprintMbOf(instance));
    }

    /**
     * Whether a record of this kind books no memory of its own, on the host or the owner.
     *
     * AIDEV-NOTE: a release-managed record (an application) owns no container; each of its
     * releases is a workload and books itself. Booking the record too charged an application
     * twice (three times mid-swap), so a host with room for the release refused its first
     * deploy. Placement still asks room for the record's footprint, which is what its releases
     * will need. A stamp written before this rule is ignored, and the boot reconcile corrects
     * the bucket it inflated.
     */
    static boolean booksNothing(@Nullable InstanceKindHandler handler) {
        return handler != null && (handler.releaseManaged() || handler.runsNothing());
    }

    /**
     * {@link #bookedMbOf} on a RELEASE path, which slogs the missing stamp.
     *
     * AIDEV-NOTE: the fallback exists for rows written before the stamp column and for a
     * row the backfill could not price; it is slogged rather than silent, because a
     * release computed from settings that changed since is exactly the accounting drift
     * the stamp exists to prevent. The slog lives HERE and not in the shared arithmetic:
     * a read of the host page must not sound an accounting alarm.
     */
    private static long bookedOf(@NonNull Row stored) {
        if (stored.get(InstanceModel.CAPACITY_MB) == null) {
            Blast.log("CAPACITY: instance", stored.get(InstanceModel.ID),
                "carries no booked amount; releasing the derived footprint",
                footprintMbOf(stored));
        }
        return bookedMbOf(stored);
    }

    /**
     * The RESERVED amount the write will END UP being charged on its host -- a partial CMS update carries
     * only the changed keys (the {@code Row.afterWrite} idiom), so pricing the staged
     * row alone would charge a settings-less edit as a zero-footprint workload.
     */
    static int effectiveFootprintMb(@NonNull Row row, @Nullable Row stored) {
        return effectiveMb(row, stored, InstanceCapacity::footprintMbOf);
    }

    /**
     * The MAXIMUM the write will end up declaring, what {@link InstanceQuota}'s per-OWNER memory budget books.
     *
     * AIDEV-NOTE: the owner books the maximum, the host the reservation, on purpose. The host budget is physics, and
     * the overcommit ratio is the operator's bet on it; the owner budget is policy, "may this tenant have it", and a
     * tenant who could lower its reservation to escape its budget while keeping a large maximum would hold memory no
     * budget granted. Both read the same settings through {@link #effectiveMb}: one derivation, two amounts.
     */
    static int effectiveMaximumMb(@NonNull Row row, @Nullable Row stored) {
        return effectiveMb(row, stored, InstanceCapacity::maximumMbOf);
    }

    private static int effectiveMb(@NonNull Row row, @Nullable Row stored,
                                   @NonNull ToIntBiFunction<InstanceKindHandler, Map<String, Object>> derivation) {
        InstanceKindHandler handler = InstanceKinds.getHandler(row.afterWrite(InstanceModel.KIND, stored));
        if (handler == null || booksNothing(handler)
                || !InstanceModel.roleHoldsMemory(row.afterWrite(InstanceModel.RUNTIME_ROLE, stored))) {
            return 0;
        }
        return derivation.applyAsInt(handler, settingsAfterWrite(row, stored));
    }

    /** @return the settings the write leaves on the row: the staged ones when it carries them, else the stored */
    private static @NonNull Map<String, Object> settingsAfterWrite(@NonNull Row row, @Nullable Row stored) {
        return row.has(InstanceModel.SETTINGS.getName()) || stored == null
            ? InstanceModel.settingsOf(row) : InstanceModel.settingsOf(stored);
    }
}
