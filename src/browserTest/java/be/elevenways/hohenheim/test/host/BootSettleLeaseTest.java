package be.elevenways.hohenheim.test.host;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.host.HostLeases;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.test.support.LeaseObservations;
import be.elevenways.protoblast.testsupport.thread.ThreadWaits;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The boot-recovery discipline: what a settle sweep may touch, and under what authority.
 *
 * WHY IT EXISTS: five sweeps settled work a killed controller left behind, and each
 * carried its own copy of the same process-start clock comparison. Two defects lived in
 * that shape. The clock compared ANOTHER controller's timestamps against THIS JVM's start
 * (several hohenheim processes over one control-plane database is a supported deployment
 * -- HohenheimRoles splits the roles across processes), and the settle itself reached
 * {@code HostLeases.requireFence}, which ACQUIRES on miss and holds for the process
 * lifetime: a boot sweep therefore seized the lease of every host any stuck record sat on
 * and fenced the rightful controller out of hosts this process never intended to drive.
 *
 * {@code BootSettle} is the one helper all five now share, and the lease -- not the clock
 * -- is the authority: a host a rival holds is skipped, and a host taken purely to settle
 * is handed straight back.
 */
class BootSettleLeaseTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;

    private static final int HOST = 4242;

    /** A host nobody in this class took before. */
    private static final int BUSY_HOST = 4243;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
    }

    @Test
    void aSettleBorrowsTheHostLeaseAndSkipsAHostARivalHolds() {
        Db.run(datasource, () -> {
            HostLeases mine = new HostLeases(Leases::of, Leases.DEFAULT_TTL);
            AtomicInteger ran = new AtomicInteger();

            // 1. THE CLOCK, which is the second guard and only judges rows this controller
            //    could have written. Anything stamped before this JVM started is a corpse;
            //    anything stamped inside its lifetime is a live operation; an unstamped row
            //    reads as a corpse, matching every copy this replaced.
            assertThat(BootSettle.writtenByThisProcess(
                    BootSettle.processStart().minusSeconds(60)))
                .as("step 1: a write from before this process started is a corpse")
                .isFalse();
            assertThat(BootSettle.writtenByThisProcess(Now.instant()))
                .as("step 1: a write from this process's lifetime is a live operation")
                .isTrue();
            assertThat(BootSettle.writtenByThisProcess(null))
                .as("step 1: an unstamped row reads as a corpse")
                .isFalse();

            // 2. THE BORROW: nobody holds the host, so the settle runs -- and the lease is
            //    handed back afterwards. (Pre-fix the settle went through requireFence,
            //    which keeps the hold for the process lifetime.)
            assertThat(mine.isHeld(HOST))
                .as("step 2 precondition: this controller holds nothing yet").isFalse();
            assertThat(BootSettle.underBorrowedHostLease(mine, HOST, ran::incrementAndGet))
                .as("step 2: an unheld host is settled")
                .isTrue();
            assertThat(ran.get()).as("step 2: and the settle body really ran").isEqualTo(1);
            assertThat(mine.isHeld(HOST))
                .as("step 2: THE FIX -- a lease taken purely to settle is released again,"
                    + " so the sweep never fences the host's real controller out")
                .isFalse();

            // 3. A lease this controller ALREADY held is its own and is KEPT: the borrow
            //    must not release authority the caller acquired for real work.
            mine.requireFence(HOST);
            assertThat(BootSettle.underBorrowedHostLease(mine, HOST, ran::incrementAndGet))
                .as("step 3: an already-held host is settled too").isTrue();
            assertThat(ran.get()).as("step 3: the body ran again").isEqualTo(2);
            assertThat(mine.isHeld(HOST))
                .as("step 3: and the pre-existing hold survives the settle")
                .isTrue();
            mine.release(HOST);

            // 4. A RIVAL CONTROLLER holds the host: the settle is SKIPPED entirely. Its
            //    records are that controller's to settle -- it is the one whose clock the
            //    timestamps belong to, and the one whose live operation must not be
            //    "recovered" out from under it.
            Leases rivalCoordinator = Leases.independent(datasource);
            HostLeases rival = new HostLeases(d -> rivalCoordinator, Leases.DEFAULT_TTL);
            rival.requireFence(HOST);
            // The skip comes once the controller's host-lease wait passed, on the moved clock.
            assertThat(outwaitedHostLease(() -> BootSettle.underBorrowedHostLease(mine, HOST, ran::incrementAndGet)))
                .as("step 4: a host another controller holds is skipped, not seized")
                .isFalse();
            assertThat(ran.get())
                .as("step 4: STATE -- the settle body never ran").isEqualTo(2);
            assertThat(mine.isHeld(HOST))
                .as("step 4: and this controller took no lease on it")
                .isFalse();

            // 5. Once the rival lets go, the same sweep settles normally -- the skip is a
            //    deferral to the owner, never a permanent refusal.
            rival.release(HOST);
            assertThat(BootSettle.underBorrowedHostLease(mine, HOST, ran::incrementAndGet))
                .as("step 5: with the host free again the settle proceeds")
                .isTrue();
            assertThat(ran.get()).as("step 5: and the body ran").isEqualTo(3);
            assertThat(mine.isHeld(HOST))
                .as("step 5: still borrowed, still returned").isFalse();
        });
    }

    /**
     * The starts of one server's apps run beside each other after a boot, each under the server's lease: they share it.
     * Until 2026-12-30 those that did not take it first waited five seconds and were refused, as if another
     * controller held the host (daystrom's database server read down, with an alert).
     */
    @Test
    void threadsOfOneControllerShareTheLeaseOfAHost() throws Exception {
        HostLeases mine = new HostLeases(Leases::of, Leases.DEFAULT_TTL);
        try {
            // 1. Eight at once on a host nobody holds: one takes the lease, every one goes on under it.
            CyclicBarrier together = new CyclicBarrier(8);
            List<CompletableFuture<Long>> asked = new ArrayList<>();
            for (int thread = 1; thread <= 8; thread++) {
                asked.add(started("lease-" + thread, () -> {
                    together.await(10, TimeUnit.SECONDS);
                    return mine.requireFence(BUSY_HOST);
                }));
            }
            Set<Long> fences = new HashSet<>();
            for (CompletableFuture<Long> one : asked) {
                fences.add(one.get(20, TimeUnit.SECONDS));
            }
            assertThat(fences).as("step 1: THE ASSERTION, one lease for all").hasSize(1);
            mine.release(BUSY_HOST);

            // 2. Two borrow it beside each other and the first one ends: the other keeps it to its own end.
            CountDownLatch inside = new CountDownLatch(1);
            CountDownLatch end = new CountDownLatch(1);
            CompletableFuture<Boolean> second = new CompletableFuture<>();
            boolean ran = Db.supply(datasource, () -> BootSettle.underBorrowedHostLease(mine, BUSY_HOST, () -> {
                started("second-borrower", () -> BootSettle.underBorrowedHostLease(mine, BUSY_HOST, () -> {
                    inside.countDown();
                    awaited(end);
                })).whenComplete((settled, failed) -> second.complete(settled));
                awaited(inside);
            }));
            assertThat(ran).as("step 2: the first ran").isTrue();
            assertThat(Db.supply(datasource, () -> mine.isHeld(BUSY_HOST)))
                .as("step 2: THE ASSERTION, still held for the second").isTrue();
            end.countDown();
            assertThat(second.get(10, TimeUnit.SECONDS)).as("step 2: the second ran").isTrue();
            assertThat(Db.supply(datasource, () -> mine.isHeld(BUSY_HOST))).as("step 2: and gave it back").isFalse();
        } finally {
            Db.run(datasource, mine::releaseAll);
        }
    }

    /** Runs the work on a thread of its own, on the class's database. */
    private static <T> CompletableFuture<T> started(String name, Callable<T> work) {
        return ThreadWaits.started(name, new AtomicReference<>(), () -> Db.supply(datasource, () -> {
            try {
                return work.call();
            } catch (RuntimeException failed) {
                throw failed;
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        }));
    }

    private static void awaited(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).as("the other thread came").isTrue();
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    /** Runs the call past this controller's wait for the host's lease, which a rival holds. */
    private static <T> T outwaitedHostLease(Callable<T> call) {
        try {
            return LeaseObservations.outwaited(Leases.of(datasource), HostLeases.keyFor(HOST),
                Duration.ofSeconds(HostLeases.ACQUIRE_WAIT_SECONDS), call);
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }
}
