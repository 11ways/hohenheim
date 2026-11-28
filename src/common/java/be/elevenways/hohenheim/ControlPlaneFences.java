package be.elevenways.hohenheim;

import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Collection;
import java.util.function.Supplier;

/**
 * Holds a control-plane decision's lease keys until the calling thread's write transaction ends, so a decide-then-write
 * excludes every rival writer of the same keys on both of Hohenheim's engines.
 *
 * AIDEV-NOTE: zenit's {@code Leases.holdUntilTransactionEnds} is the mechanism: on SQLite the open write transaction
 * is the exclusion, on PostgreSQL the lease is pinned into the transaction (its row stays locked until the commit), so
 * a holder stalled past the lease's TTL still keeps a rival out. Outside a transaction a hold is given back at once:
 * every caller runs inside its write's own transaction (a save declared atomic, a remove with hooks, an operation's).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ControlPlaneFences {

    private ControlPlaneFences() {
    }

    /**
     * Holds one key on the model's datasource until the transaction ends.
     *
     * @throws DomainRefusal {@code IN_PROGRESS} when another writer kept the key past the lease wait
     */
    public static void hold(@NonNull Model model, @NonNull String key) {
        if (!Leases.holdUntilTransactionEnds(model.getResolvedDatasource(), key, Leases.DEFAULT_WAIT_SECONDS)) {
            throw busy(key);
        }
    }

    /**
     * Holds every key at once, in the one global order, until the transaction ends.
     *
     * @throws DomainRefusal {@code IN_PROGRESS} naming the key another writer kept past the lease wait
     */
    public static void holdAll(@NonNull Model model, @NonNull Collection<String> keys) {
        String busy = Leases.holdAllUntilTransactionEnds(model.getResolvedDatasource(), keys,
            Leases.DEFAULT_WAIT_SECONDS);
        if (busy != null) {
            throw busy(busy);
        }
    }

    /**
     * Holds the key until the transaction ends, then refuses a choice of a row that is gone: the choice and a delete
     * holding the same key before it decides are then one step, so the choice never names a deleted row.
     *
     * @param chosen the row the write chooses, as criteria on the model
     * @param gone   the choice's refusal when no row matches
     * @throws DomainRefusal {@code IN_PROGRESS} when another writer kept the key past the lease wait
     */
    public static void requireChosen(@NonNull Model model, @NonNull String key, @NonNull Criteria chosen,
                                     @NonNull Supplier<Violations> gone) {
        hold(model, key);
        if (model.find().noCache().where(chosen).first() == null) {
            throw gone.get();
        }
    }

    private static @NonNull DomainRefusal busy(@NonNull String key) {
        return new DomainRefusal(ZenitRefusalReason.IN_PROGRESS, "Timed out after " + Leases.DEFAULT_WAIT_SECONDS
            + " seconds waiting for another writer holding " + key);
    }
}
