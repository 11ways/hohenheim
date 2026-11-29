package be.elevenways.hohenheim.test;

import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test-only interleaving: parks ONE designated thread inside its write's open transaction, at a schema's before-write,
 * after-save or before-remove tier, so a rival writer can be raced against a decision that has not committed yet.
 *
 * AIDEV-NOTE: Schema has no removal API for a before-write hook and the schemas are static, so each tier hook is
 * installed once per JVM, on first use (after the app's boot registered its own hooks, so a before-write park runs
 * after the charge hook), and driven through one volatile parking; a test MUST {@link #clear} it. A parked writer
 * makes no progress: on SQLite it holds the database's write lock and a queued writer gives up as busy after the
 * busy timeout (5 s), so release promptly.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ParkedWrites {

    /** Where in a save the designated thread parks. */
    public enum Tier {
        /** After the before-write hooks registered at boot (the charge, the claim), before the statement. */
        BEFORE_WRITE,
        /** After the statement and the after-save hooks registered at boot, before the commit. */
        AFTER_SAVE,
        /** After the before-remove hooks registered at boot (the in-use decision), before the delete statement. */
        BEFORE_REMOVE
    }

    private static final Map<Schema, Set<Tier>> INSTALLED = new ConcurrentHashMap<>();
    private static volatile @Nullable Parking active;

    private ParkedWrites() {
    }

    /** @return the parking of the next save its {@link Parking#hold held} thread makes on the schema, at the tier */
    public static @NonNull Parking at(@NonNull Schema schema, @NonNull Tier tier) {
        Set<Tier> tiers = INSTALLED.computeIfAbsent(schema, ignored -> ConcurrentHashMap.newKeySet());
        if (tiers.add(tier)) {
            switch (tier) {
                case BEFORE_WRITE -> schema.addBeforeWriteHook(context -> park(schema, tier));
                case AFTER_SAVE -> schema.addAfterSaveHook(context -> park(schema, tier));
                case BEFORE_REMOVE -> schema.addBeforeRemoveHook(context -> park(schema, tier));
            }
        }
        Parking parking = new Parking(schema, tier);
        active = parking;
        return parking;
    }

    /** Ends every parking; a parked thread is let go. */
    public static void clear() {
        Parking parking = active;
        active = null;
        if (parking != null) {
            parking.release();
        }
    }

    private static void park(@NonNull Schema schema, @NonNull Tier tier) {
        Parking parking = active;
        if (parking != null && parking.schema == schema && parking.tier == tier) {
            parking.onSave();
        }
    }

    /**
     * Waits until the racer is steadily queued behind a parked writer on the datasource's engine: at SQLite's writer
     * gate, or on PostgreSQL in a lease wait or a statement waiting on a row lock, seen in eight polls in a row (a
     * statement merely running never stays that long).
     *
     * @throws AssertionError when the racer finished or never queued within the timeout
     */
    public static void awaitQueued(@NonNull Datasource datasource, @NonNull Thread racer, @NonNull String what) {
        boolean singleWriter = datasource.serializesWriteTransactions();
        AtomicInteger seen = new AtomicInteger();
        try {
            Poll.until(what, Duration.ofSeconds(4), () -> {
                if (!racer.isAlive()) {
                    throw new AssertionError(what + ": the racer finished instead of queueing");
                }
                seen.set(queued(racer.getStackTrace(), singleWriter) ? seen.get() + 1 : 0);
                return seen.get() >= 8;
            });
        } catch (AssertionError notQueued) {
            // Where the racer stands instead says why it never queued.
            StringBuilder stack = new StringBuilder();
            for (StackTraceElement frame : racer.getStackTrace()) {
                stack.append("\n    at ").append(frame);
            }
            throw new AssertionError(notQueued.getMessage() + "; the racer stands at:" + stack, notQueued);
        }
    }

    private static boolean queued(@NonNull StackTraceElement @NonNull [] stack, boolean singleWriter) {
        for (StackTraceElement frame : stack) {
            String type = frame.getClassName();
            String method = frame.getMethodName();
            if (singleWriter) {
                if ("be.elevenways.zenit.server.orm.WriterGate".equals(type) && "enter".equals(method)) {
                    return true;
                }
            } else if (type.startsWith("org.postgresql.") || ("be.elevenways.zenit.common.orm.lease.Leases".equals(type)
                    && method.startsWith("hold"))) {
                return true;
            }
        }
        return false;
    }

    /** One designated thread's park: the first save it makes on the schema at the tier. */
    public static final class Parking {

        private final Schema schema;
        private final Tier tier;
        private final CountDownLatch parked = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile @Nullable Thread held;
        private volatile boolean firstArriving;
        private final AtomicBoolean arrived = new AtomicBoolean();

        private Parking(@NonNull Schema schema, @NonNull Tier tier) {
            this.schema = schema;
            this.tier = tier;
        }

        /** Designates the thread whose next save parks; call it on that thread before the save. */
        public void hold(@NonNull Thread thread) {
            this.held = thread;
        }

        /** Designates whichever thread first reaches the park: a thread the test does not run, a request's. */
        public void holdFirstArriving() {
            this.firstArriving = true;
        }

        /** @throws AssertionError when the held thread did not park within ten seconds */
        public void awaitParked() throws InterruptedException {
            if (!this.parked.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("The held writer never reached its park");
            }
        }

        /** Lets the parked thread go on to its commit. */
        public void release() {
            this.release.countDown();
        }

        private void onSave() {
            boolean designated = this.firstArriving ? this.arrived.compareAndSet(false, true)
                : Thread.currentThread() == this.held;
            if (!designated) {
                return;
            }
            this.held = null;
            this.parked.countDown();
            try {
                if (!this.release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("The parked writer was never released");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted at the write park", interrupted);
            }
        }
    }
}
