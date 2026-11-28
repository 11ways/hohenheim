package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.proxy.RouteClaims;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The route-claim arbiter with concurrent writers: two writers racing for OVERLAPPING claims that spell different
 * keys (no unique index can refuse them) leave exactly one claim, and the loser is told in the route conflict's own
 * words, on every engine Hohenheim runs on (the {@code _Sqlite} and {@code _Postgres} classes).
 *
 * AIDEV-NOTE: the engines queue the loser at different points, which is all a subclass says: SQLite at its writer
 * gate (the holder's open write transaction is the exclusion), PostgreSQL at the claim space's lease
 * (RouteClaims.serializeClaims), where its transaction is already open and its scan not yet run.
 *
 * AIDEV-NOTE: Racers runs each writer on a platform thread: a writer queued inside the SQLite driver's native code
 * would pin a virtual thread's carrier, and the queueing is read off that very thread's stack.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
abstract class RouteClaimRaceTest {

    /** Opened per test: a Racers is single-use after close(). */
    private Racers racers;

    /**
     * @return the class and method of the frame a writer waits in while another writer holds the claim, on this
     *         class's engine
     */
    protected abstract @NonNull String @NonNull [] queuedFrame();

    @BeforeEach
    void openRacers() {
        this.racers = Racers.named("route claim race writers");
    }

    @AfterEach
    void cleanUp() {
        SiteDomainWriteBarrier.clear();
        this.racers.close();
    }

    @Test
    void anAllInterfacesRowAndASingleAddressRowCannotBothClaimOneHostname() throws Exception {
        String contested = "overlap.example.com";
        Model domainModel = Models.get(SiteDomainModel.class);

        // 1. Two LIVE sites, no domains yet. One will claim the hostname on every interface, the other on a single
        //    pinned address: overlapping listener sets, therefore ONE route, but two DIFFERENT unique keys.
        Row siteAny = site("Overlap Any", "overlap-any");
        Row sitePinned = site("Overlap Pinned", "overlap-pinned");

        // 2. Writer A (all interfaces) starts and is parked AFTER its conflict scan passed and BEFORE its row
        //    reaches the datasource.
        SiteEnableWriteBarrier.Coordinator coordinator = new SiteEnableWriteBarrier.Coordinator();
        SiteDomainWriteBarrier.install(coordinator);
        Racers.Running<Object> writeA = this.racers.start("writer A on every interface", () -> {
            coordinator.holdWriteOf(Thread.currentThread());
            domainModel.save(domain(domainModel, siteAny, contested, null));
            return null;
        });
        assertThat(coordinator.awaitParked())
            .as("step 2: writer A must reach the barrier past its conflict scan").isTrue();

        // 3. Writer B (pinned address) races in while A is parked. Its scan cannot see A's unwritten row, so only
        //    the arbiter can keep the invariant: B must be queued behind A, observed on its own stack.
        Racers.Running<Object> writeB = this.racers.start("writer B on one address", () -> {
            domainModel.save(domain(domainModel, sitePinned, contested, "127.0.0.1"));
            return null;
        });
        String[] frame = queuedFrame();
        Poll.until("step 3: writer B must be queued behind writer A's claim, not arrive late",
            Duration.ofSeconds(3), () -> {
                for (StackTraceElement element : writeB.thread().getStackTrace()) {
                    if (frame[0].equals(element.getClassName()) && frame[1].equals(element.getMethodName())) {
                        return true;
                    }
                }
                return false;
            });
        assertThat(writeB.isRunning()).as("step 3: writer B is still waiting while A holds the claim").isTrue();

        // 4. Release A and let both writers finish (promptly: a writer queued on SQLite gives up as busy after its
        //    busy timeout if the holder parks too long).
        coordinator.releaseHeldWriter();
        Throwable failureOfA = writeA.await(Duration.ofSeconds(15)).failure();
        Throwable failureOfB = writeB.await(Duration.ofSeconds(15)).failure();

        // 5. THE invariant: the storage never holds two claims routing considers one route.
        assertThat(domainModel.find().where(SiteDomainModel.HOSTNAME.eq(contested))
                .where(SiteDomainModel.LIVE_ROUTE_KEY.isNotNull()).count())
            .as("step 5: exactly one stored claim on the contested route: an all-interfaces and a single-address"
                + " claim must never coexist")
            .isEqualTo(1);

        // 6. A came first and holds the claim space across scan and write, so A wins and B is refused with the
        //    readable cross-site route conflict.
        assertThat(failureOfA).as("step 6: the first writer's claim must succeed").isNull();
        assertThat(failureOfB).as("step 6: the loser is TOLD, never silently accepted")
            .isInstanceOf(Violations.class);
        assertThat(hasViolation((Violations) failureOfB, "hostname", "route_taken_other_site"))
            .as("step 6: the refusal names the route conflict on 'hostname'").isTrue();
    }

    @Test
    void aClaimantStalledPastItsLeaseStillKeepsAnotherProcessOutOfTheClaimSpace() throws Exception {
        String contested = "stalled.example.com";
        Model domainModel = Models.get(SiteDomainModel.class);
        Datasource datasource = domainModel.getResolvedDatasource();
        Row siteAny = site("Stalled Any", "stalled-any");
        // Another process's coordinator, its lease time anchored before the clock moves below.
        Leases otherProcess = Leases.independent(datasource);
        otherProcess.now();

        // 1. Writer A is parked past its conflict scan inside its transaction, holding the claim space. It stalls
        //    there: its heartbeat stops and the clock moves past the lease's TTL, so the lease reads expired.
        SiteEnableWriteBarrier.Coordinator coordinator = new SiteEnableWriteBarrier.Coordinator();
        SiteDomainWriteBarrier.install(coordinator);
        Racers.Running<Object> writeA = this.racers.start("writer A stalling", () -> {
            coordinator.holdWriteOf(Thread.currentThread());
            domainModel.save(domain(domainModel, siteAny, contested, null));
            return null;
        });
        assertThat(coordinator.awaitParked()).as("step 1: writer A reaches the barrier past its scan").isTrue();
        // On SQLite no lease is held: the open write transaction is the exclusion, and a writer's wait there is no
        // lease time to move.
        boolean leased = !datasource.serializesWriteTransactions();
        if (leased) {
            assertThat(Leases.of(datasource).stallHeld(RouteClaims.claimSpaceKey()))
                .as("step 1: A's heartbeat stops").isTrue();
            Now.setOffset(Leases.DEFAULT_TTL.plusSeconds(5));
        }
        try {
            // 2. Another process asks for the claim space: it is not granted while A's transaction is open, however
            //    long A stalls (PostgreSQL: the lease is pinned into A's transaction; SQLite: A holds the writer).
            Racers.Running<Lease> other = this.racers.start("another process claiming",
                () -> otherProcess.acquire(RouteClaims.claimSpaceKey(), 60));
            Poll.never("step 2: the other process is granted the claim space while A's claim is uncommitted",
                Duration.ofSeconds(2), () -> !other.isRunning());

            // 3. A commits; only then does the other process hold the space, and it reads A's claim.
            coordinator.releaseHeldWriter();
            assertThat(writeA.await(Duration.ofSeconds(15)).failure()).as("step 3: A's claim commits").isNull();
            Lease taken = other.await(Duration.ofSeconds(30)).value();
            assertThat(taken).as("step 3: the other process holds the claim space after A").isNotNull();
            assertThat(domainModel.find().where(SiteDomainModel.HOSTNAME.eq(contested))
                    .where(SiteDomainModel.LIVE_ROUTE_KEY.isNotNull()).count())
                .as("step 3: and decides on A's committed claim").isEqualTo(1);
            taken.release();
        } finally {
            Now.setOffset(Duration.ZERO);
        }
    }

    /** Persist an enabled static site. */
    private static Row site(String name, String slug) {
        Model siteModel = Models.get(SiteModel.class);
        Row row = siteModel.createEmptyRow();
        row.set(SiteModel.NAME, name);
        row.set(SiteModel.SLUG, slug);
        row.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        row.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        row.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
        row.set(SiteModel.ENABLED, true);
        siteModel.save(row);
        return row;
    }

    private static Row domain(Model domainModel, Row site, String hostname, String listenOn) {
        Row row = domainModel.createEmptyRow();
        row.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
        row.set(SiteDomainModel.HOSTNAME, hostname);
        row.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        if (listenOn != null) {
            row.set(SiteDomainModel.LISTEN_ON, listenOn);
        }
        return row;
    }

    private static boolean hasViolation(Violations violations, String field, String key) {
        for (Violation violation : violations.all()) {
            if (field.equals(violation.fieldName()) && key.equals(violation.message().key())) {
                return true;
            }
        }
        return false;
    }
}
