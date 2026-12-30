package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * The controller's identity on a host: one fenced zenit {@link Leases} lease per
 * server, held for the controller's lifetime (heartbeat-renewed) and re-acquired
 * lazily after a loss. The FENCE is the identity every runtime-outcome write is
 * conditional on -- the discipline half of the lease mechanism, which shipped with
 * zero production consumers until here.
 *
 * AIDEV-NOTE: acquisition happens OUTSIDE any transaction by construction of the call
 * sites (CMS row actions and boot paths run untransacted; zenit Leases refuses
 * in-transaction acquisition on SQLite loudly, so a future transacted call site fails
 * fast instead of deadlocking). A lease that was STOLEN (TTL expiry while stalled) is
 * discovered either here via {@link Lease#isHeld()} or by the zero-row guarded write;
 * on discovery the loser drops its hold and ABORTS -- cleanup is the winner's job.
 */
public final class HostLeases {

    private static final LeaseKeys KEYS = LeaseKeys.declare(HohenheimIds.id("host"), "hohenheim_host_");
    static final String KEY_PREFIX = KEYS.prefix();

    /** How long a controller waits for a host's lease before it treats the host as another controller's. */
    public static final int ACQUIRE_WAIT_SECONDS = 5;

    private static final HostLeases PRODUCTION = new HostLeases(Leases::of, Leases.DEFAULT_TTL);

    private final Function<Datasource, Leases> coordinators;
    private final Duration ttl;
    private final Map<Integer, Hold> held = new ConcurrentHashMap<>();

    /**
     * Per host what its lease is taken and given back under, so threads of this controller never take it beside each
     * other.
     *
     * AIDEV-NOTE: a lease excludes the threads of its own process too. Two starts of one server that asked at once both
     * found none held; one took it and kept it, the other waited out {@link #ACQUIRE_WAIT_SECONDS} on it and was refused
     * as if another controller held the host (daystrom 2026-12-30: a database server read "down and was not started
     * again", alert included, seconds after its machine came back).
     */
    private final Map<Integer, Turn> turns = new ConcurrentHashMap<>();

    private record Hold(@NonNull Leases coordinator, @NonNull Lease lease) {}

    /** One host's monitor, and how many borrowers ({@link #borrow}) the lease it holds was taken for; 0 for its own. */
    private static final class Turn {
        private int borrowers;
    }

    /** The production identity: one per JVM, over the datasource the models resolve. */
    public static @NonNull HostLeases production() {
        return PRODUCTION;
    }

    /**
     * @param coordinators usually {@code Leases::of}; tests pass {@code Leases::independent}
     *                     to be a RIVAL controller arbitrated purely by the stored row
     * @param ttl how long a stall may last before the lease is stealable
     */
    public HostLeases(@NonNull Function<Datasource, Leases> coordinators, @NonNull Duration ttl) {
        this.coordinators = coordinators;
        this.ttl = ttl;
    }

    /** @return the lease coordinator of this controller identity over one datasource */
    public @NonNull Function<Datasource, Leases> coordinators() {
        return this.coordinators;
    }

    /** @return how long a stalled holder of this identity keeps what it holds */
    public @NonNull Duration ttl() {
        return this.ttl;
    }

    /** The lease key of one host. */
    public static @NonNull String keyFor(int serverId) {
        return KEYS.key(serverId);
    }

    /**
     * The fence this controller mutates the host under, acquiring (or re-acquiring)
     * the host lease when needed.
     *
     * @throws Violations {@code host_lease_unavailable} when a rival controller holds it
     */
    public long requireFence(int serverId) {
        Lease lease = this.currentLease(serverId, true);
        if (lease == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_lease_unavailable")
                .withArg("server", serverId));
        }
        return lease.fence();
    }

    /** Whether this controller currently holds the host's lease (no acquisition attempt). */
    public boolean isHeld(int serverId) {
        return this.currentLease(serverId, false) != null;
    }

    /**
     * The loser's discovery path: a guarded write matched zero rows, so this
     * controller's authority over the host is gone. Drops the hold (the owner-guarded
     * release cannot touch the winner's row) so the next operation re-arbitrates
     * through a fresh acquisition instead of reusing a dead fence.
     */
    public void fencedOut(int serverId) {
        Hold hold = this.held.remove(serverId);
        if (hold != null) {
            hold.lease().release();
        }
        Blast.slog("hohenheim.host.fenced_out", Map.of(
            "server", serverId,
            "message", "this controller's writes for host " + serverId + " no longer stick;"
                + " a rival controller took the host lease. Aborted without cleanup --"
                + " cleanup is the winner's job."));
    }

    /**
     * Release ONE held host lease, if this controller holds it.
     *
     * AIDEV-NOTE: the counterpart {@link #requireFence} never had, and boot recovery is
     * why it now exists. Every other acquisition is an operation this controller is about
     * to keep driving, so holding for the process lifetime is correct; a settle sweep is
     * the one caller that takes a lease purely to look at somebody else's leftovers, and
     * keeping that one fences the rightful controller out of the host until this process
     * exits. See {@code BootSettle.underBorrowedHostLease}.
     *
     * @return true when a hold was released here
     */
    public boolean release(int serverId) {
        Turn turn = this.turnOf(serverId);
        synchronized (turn) {
            turn.borrowers = 0;
            Hold hold = this.held.remove(serverId);
            if (hold == null) {
                return false;
            }
            try {
                hold.lease().release();
            } catch (RuntimeException ignored) {
                // The row (or its whole database) may already be gone; the lease expires anyway.
            }
            return true;
        }
    }

    /**
     * Takes the host's lease for a look, unless this controller holds it for its own work already; borrowers beside
     * each other share one, given back by the last ({@link #giveBack}).
     *
     * @return whether it was borrowed, so the caller owes a {@link #giveBack}
     * @throws Violations {@code host_lease_unavailable} when a rival controller holds it
     */
    public boolean borrow(int serverId) {
        Turn turn = this.turnOf(serverId);
        synchronized (turn) {
            if (!this.isHeld(serverId)) {
                this.requireFence(serverId);
            } else if (turn.borrowers == 0) {
                return false;
            }
            turn.borrowers++;
            return true;
        }
    }

    /** Ends one {@link #borrow}; the last one releases the lease. */
    public void giveBack(int serverId) {
        Turn turn = this.turnOf(serverId);
        synchronized (turn) {
            if (turn.borrowers > 0 && --turn.borrowers == 0) {
                this.release(serverId);
            }
        }
    }

    private @NonNull Turn turnOf(int serverId) {
        return this.turns.computeIfAbsent(serverId, id -> new Turn());
    }

    /**
     * Release every held host lease (shutdown).
     *
     * AIDEV-NOTE: each release is independent, exactly like {@link #release}: one lease
     * whose row or database is already gone used to throw out of the loop and strand every
     * later lease until its TTL, which is the wait this shutdown step exists to spare a
     * successor controller.
     *
     * @return how many holds were released without error
     */
    public int releaseAll() {
        int released = 0;
        for (Integer serverId : this.held.keySet()) {
            Hold hold = this.held.remove(serverId);
            if (hold == null) {
                continue;
            }
            try {
                hold.lease().release();
                released++;
            } catch (RuntimeException failed) {
                Blast.log("HOST: releasing the lease of host", serverId, "failed;"
                    + " it expires by TTL:", failed.getMessage());
            }
        }
        return released;
    }

    private @Nullable Lease currentLease(int serverId, boolean acquire) {
        Leases coordinator = this.coordinators.apply(currentDatasource());
        Lease live = this.liveLease(serverId, coordinator);
        if (live != null || !acquire) {
            return live;
        }
        synchronized (this.turnOf(serverId)) {
            // Another thread may have taken it while this one waited for its turn.
            live = this.liveLease(serverId, coordinator);
            if (live != null) {
                return live;
            }
            Lease lease = coordinator.acquire(keyFor(serverId), ACQUIRE_WAIT_SECONDS, this.ttl);
            if (lease != null) {
                this.held.put(serverId, new Hold(coordinator, lease));
            }
            return lease;
        }
    }

    /** @return the lease held over {@code coordinator}, null for none; a dead hold is dropped */
    private @Nullable Lease liveLease(int serverId, @NonNull Leases coordinator) {
        Hold hold = this.held.get(serverId);
        if (hold != null && hold.coordinator() == coordinator && hold.lease().isHeld()) {
            return hold.lease();
        }
        if (hold != null) {
            this.held.remove(serverId, hold);
            try {
                // Stops the heartbeat job; the owner-guarded row update is best-effort
                // (a test datasource may already be gone).
                hold.lease().release();
            } catch (RuntimeException ignored) {
                // the row (or its whole database) no longer exists
            }
        }
        return null;
    }

    /** The datasource the models resolve right now: the Db scope when one is active. */
    private static @NonNull Datasource currentDatasource() {
        return Db.currentOrDefault();
    }
}
