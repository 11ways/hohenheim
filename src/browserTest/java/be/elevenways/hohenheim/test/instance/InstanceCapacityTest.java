package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceResize;
import be.elevenways.hohenheim.server.quota.QuotaReconciler;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.quota.Quotas;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The per-HOST memory ledger: the booking is ADJACENT to the instance write (a beforeWrite
 * hook over the core reservation ledger), so two racing creates cannot both spend the last
 * megabyte, and EVERY terminating path hands the booking back.
 *
 * AIDEV-NOTE: the terminating-path coverage is the point, not decoration.
 * InstanceService.destroy soft-deletes through save(), so the remove hooks never fire
 * there -- a release that only rode the remove hooks would leak on every destroy and
 * progressively lock the host out. The soft-delete transition, the restore transition, the
 * HOST CHANGE an admin makes through the CMS form, and the hard delete are each walked
 * below. The MIGRATION lane is deliberately NOT here: it never touches this hook (a fenced
 * updateAll fires none), so it is asserted against the real InstanceMigrations in
 * InstanceMigrationTest.
 *
 * No daemon is contacted: every decision here is over stored record state.
 */
class InstanceCapacityTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String PREFIX = "capacity-";

    private static SqlDatasource datasource;
    private static Runnable budgetRestore;

    private final List<Integer> hosts = new ArrayList<>();
    private final List<Integer> instances = new ArrayList<>();

    /** Its OWN database: a neighbour's live instance row would move every budget here. */
    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        budgetRestore = HostFixtures.measuredMemoryIsBookable();
    }

    @AfterAll
    static void putBackTheBudget() {
        budgetRestore.run();
    }

    @AfterEach
    void cleanUp() {
        Db.run(datasource, () -> {
            for (Integer id : this.instances) {
                HardDeletes.byId(Models.get(InstanceModel.class), id);
            }
            for (Integer id : this.hosts) {
                Models.get(HostModel.class).delete(id);
            }
        });
        this.instances.clear();
        this.hosts.clear();
    }

    private int host(String name, Long memoryMb, Instant probedAt) {
        Row row = Models.get(HostModel.class).createEmptyRow();
        row.set(HostModel.NAME, PREFIX + name);
        row.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        row.set(HostModel.MODE, HostModel.MODE_LOCAL);
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        row.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        Models.get(HostModel.class).save(row);
        HostFixtures.acknowledgePosture(row);
        int id = row.get(HostModel.ID);
        this.hosts.add(id);
        Map<String, Object> facts = new LinkedHashMap<>();
        if (memoryMb != null) {
            facts.put("mem_total", memoryMb * 1024L * 1024L);
        }
        HostPreflight.store(PREFIX + name, new HostPreflight.Report(
            List.of(new HostPreflight.Check("daemon", HostPreflight.STATUS_PASS, true, "ok")),
            facts, true, probedAt, null));
        return id;
    }

    private Row newWorkload(int serverId, String name, Integer memoryMb) {
        return TestWorkloads.dockerContainer(PREFIX + name, serverId, memoryMb);
    }

    private int save(Row row) {
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        this.instances.add(id);
        return id;
    }

    /**
     * The violation identity a refusal carries.
     *
     * AIDEV-NOTE: the description travels INTO the type assertion on purpose. A gate that
     * stopped refusing hands this method null, and a bare "expecting actual not to be
     * null" names neither the gate nor what it failed to stop -- which is the whole point
     * of a counterfactual.
     */
    private static String keyOf(String description, Throwable thrown) {
        assertThat(thrown).as(description).isNotNull();
        assertThat(thrown).as(description).isInstanceOf(Violations.class);
        return ((Violations) thrown).all().get(0).message().key();
    }

    /**
     * One workload walked through every state that changes what a host is carrying:
     * created, resized, migrated, soft-deleted, restored, hard-deleted.
     */
    @Test
    void everyTerminatingAndMovingPathHandsTheBookingBack() {
        Db.run(datasource, () -> {
            int alpha = host("alpha", 2048L, Now.instant());
            int beta = host("beta", 2048L, Now.instant());

            // 1. A create books its DECLARED limit and stamps it on the row.
            Row row = newWorkload(alpha, "walker", 512);
            int id = save(row);
            assertThat(InstanceCapacity.bookedMbOn(alpha))
                .as("step 1: the create booked its 512 MB on alpha").isEqualTo(512);
            assertThat((Integer) Models.get(InstanceModel.class).findById(id)
                    .get(InstanceModel.CAPACITY_MB))
                .as("step 1: and the booked amount is stamped on the row").isEqualTo(512);

            // 2. A workload declaring NO limit is booked at its KIND's footprint -- the
            //    denominator can never be zero, which is what made a limits-only budget
            //    decoration.
            int silent = save(newWorkload(alpha, "undeclared", null));
            assertThat((Integer) Models.get(InstanceModel.class).findById(silent)
                    .get(InstanceModel.CAPACITY_MB))
                .as("step 2: an undeclared workload books the docker kind's 512 MB floor")
                .isEqualTo(512);
            assertThat(InstanceCapacity.bookedMbOn(alpha))
                .as("step 2: alpha now carries both bookings").isEqualTo(1024);

            // 3. A resize charges the DELTA against the same host, never a second booking.
            Row resized = Models.get(InstanceModel.class).findById(id);
            resized.set(InstanceModel.SETTINGS,
                Map.of("image", "fake/image", "memory_limit_mb", 256));
            Models.get(InstanceModel.class).save(resized);
            assertThat(InstanceCapacity.bookedMbOn(alpha))
                .as("step 3: shrinking 512 -> 256 released the delta").isEqualTo(768);

            // 4. An admin REPOINTING the host through the CMS form (the only host change
            //    that reaches this hook) moves the charge in the same write.
            //
            //    AIDEV-NOTE: this step used to claim it covered a MIGRATION. It never did:
            //    a production migration hands the record over with a fenced updateAll,
            //    which fires no write hooks at all, so this shape reported a capability
            //    nothing implemented. The real lane is asserted against the real
            //    InstanceMigrations in InstanceMigrationTest -- never re-title this step.
            Row moved = Models.get(InstanceModel.class).findById(id);
            moved.set(InstanceModel.HOST_ID, beta);
            Models.get(InstanceModel.class).save(moved);
            assertThat(InstanceCapacity.bookedMbOn(alpha))
                .as("step 4: the host it left got its 256 MB back").isEqualTo(512);
            assertThat(InstanceCapacity.bookedMbOn(beta))
                .as("step 4: and the new host carries it now").isEqualTo(256);

            // 5. The SOFT delete -- the only lane InstanceService.destroy takes, and the
            //    one the remove hooks never see -- releases against the host the row was
            //    booked on.
            Row trashed = StoredRows.byId(Models.get(InstanceModel.class), id);
            trashed.set(InstanceModel.DELETED_AT, Now.instant());
            Models.get(InstanceModel.class).save(trashed);
            assertThat(InstanceCapacity.bookedMbOn(beta))
                .as("step 5: a soft delete hands the booking back").isEqualTo(0);
            assertThat(InstanceCapacity.bookedMbOn(alpha))
                .as("step 5: and does not touch the host it left").isEqualTo(512);

            // 6. A restore is a NEW claim on the destination's headroom.
            Row restored = StoredRows.byId(Models.get(InstanceModel.class), id);
            restored.set(InstanceModel.DELETED_AT, null);
            Models.get(InstanceModel.class).save(restored);
            assertThat(InstanceCapacity.bookedMbOn(beta))
                .as("step 6: the restore booked its 256 MB again").isEqualTo(256);

            // 7. The hard delete releases through the remove-hook pairing.
            HardDeletes.byId(Models.get(InstanceModel.class), id);
            this.instances.remove(Integer.valueOf(id));
            assertThat(InstanceCapacity.bookedMbOn(beta))
                .as("step 7: the hard delete handed it back too").isEqualTo(0);
            assertThat(InstanceCapacity.bookedMbOn(alpha))
                .as("step 7: the untouched neighbour still carries its own booking")
                .isEqualTo(512);
        });
    }

    /**
     * An application owns no container: its releases book the host, the record never does,
     * so its memory is never charged twice, and placement prices it at what its first release books.
     */
    @Test
    void anApplicationRecordBooksNothingItsReleasesDo() {
        Db.run(datasource, () -> {
            int alpha = host("alpha", 2048L, Now.instant());

            // 1. The application record books nothing on its host and stamps zero.
            Row application = newWorkload(alpha, "app", 512);
            application.set(InstanceModel.KIND, ApplicationKind.ID.toString());
            int applicationId = save(application);
            assertThat(InstanceCapacity.bookedMbOn(alpha))
                .as("step 1: the application record booked nothing on alpha").isEqualTo(0);
            assertThat((Integer) Models.get(InstanceModel.class).findById(applicationId)
                    .get(InstanceModel.CAPACITY_MB))
                .as("step 1: and stamps zero").isEqualTo(0);

            // 2. So the host's whole budget is still there for the workloads that run: the
            //    shape that refused an application's first release on a small host.
            save(newWorkload(alpha, "release-sized", 2048));
            assertThat(InstanceCapacity.bookedMbOn(alpha))
                .as("step 2: the full 2048 MB went to the running workload").isEqualTo(2048);

            // 3. A record stamped before this rule holds nothing either, so the reconcile
            //    corrects the bucket that stamp inflated.
            Row stale = Models.get(InstanceModel.class).findById(applicationId);
            stale.set(InstanceModel.CAPACITY_MB, 512);
            assertThat(InstanceCapacity.bookedMbOf(stale))
                .as("step 3: a stale 512 MB stamp on an application books nothing").isEqualTo(0);

            // 4. Placement prices the record at what its first release books: a release's own default
            //    without a memory limit (never a doubled swap, which refused every small host), its limit with one.
            InstanceKindHandler applicationKind = InstanceKinds.getHandler(ApplicationKind.ID.toString());
            InstanceKindHandler releaseKind = InstanceKinds.getHandler(ReleaseKind.ID.toString());
            assertThat(InstanceCapacity.footprintMbOf(applicationKind, Map.of()))
                .as("step 4: without a limit it is priced at a release's default")
                .isEqualTo(releaseKind.defaultFootprintMb(Map.of()));
            assertThat(InstanceCapacity.footprintMbOf(applicationKind,
                    Map.of(InstanceKindFields.MEMORY_LIMIT_MB, 48)))
                .as("step 4: with one, at that limit").isEqualTo(48);
        });
    }

    /**
     * Two amounts per app: the host books what an app RESERVES, the runtime caps it at its MAXIMUM, and the owner is
     * charged the maximum. A host of 1,000 MB bookable takes four apps reserving 250 MB of a 512 MB maximum.
     */
    @Test
    void aHostBooksReservationsWhileAppsMayGrowToTheirMaximums() {
        Db.run(datasource, () -> {
            int alpha = host("reserving", 1000L, Now.instant());
            int beta = host("plain", 2048L, Now.instant());

            // 1. Four apps reserving 250 MB fill the host; their maximums sum beside it, booked nowhere.
            List<Integer> four = new ArrayList<>();
            for (int index = 1; index <= 4; index++) {
                four.add(save(TestWorkloads.dockerContainer(PREFIX + "r" + index, alpha, 512, 250)));
            }
            assertThat(InstanceCapacity.bookedMbOn(alpha)).as("step 1: four reservations of 250 MB").isEqualTo(1000);
            assertThat(InstanceCapacity.maximumsMbOn(alpha)).as("step 1: four maximums of 512 MB").isEqualTo(2048);
            Row first = Models.get(InstanceModel.class).findById(four.get(0));
            assertThat((Integer) first.get(InstanceModel.CAPACITY_MB)).as("step 1: the host books the reservation")
                .isEqualTo(250);
            assertThat((Integer) first.get(InstanceModel.QUOTA_MEMORY_MB))
                .as("step 1: the owner is charged the maximum").isEqualTo(512);

            // 2. A fifth is refused, saying what it reserves and that nothing is free.
            Throwable fifth = catchThrowable(
                () -> save(TestWorkloads.dockerContainer(PREFIX + "r5", alpha, 512, 250)));
            assertThat(keyOf("step 2: a fifth reservation", fifth)).isEqualTo("host_capacity_reached");
            var said = ((Violations) fifth).all().get(0).message().args();
            assertThat(Arrays.asList(said.get("needed"), said.get("free"), said.get("held") != null))
                .as("step 2: the refusal names what is asked, what is free and who holds it")
                .containsExactly(ByteUnit.MEGABYTE.bytes(250), 0L, true);

            // 2b. Every holder is named, however many (2026-11-30: a sixth was said as "1 other app (320 MB)"): six
            //     apps fill a host and a seventh is refused naming all six.
            int crowded = host("crowded", 1200L, Now.instant());
            for (int index = 1; index <= 6; index++) {
                save(TestWorkloads.dockerContainer(PREFIX + "c" + index, crowded, 512, 200));
            }
            Throwable seventh = catchThrowable(
                () -> save(TestWorkloads.dockerContainer(PREFIX + "c7", crowded, 512, 200)));
            assertThat(keyOf("step 2b: a seventh reservation", seventh)).isEqualTo("host_capacity_reached");
            Microcopy held = (Microcopy) ((Violations) seventh).all().get(0).message().args().get("held");
            assertThat((List<?>) held.args().get("holders")).as("step 2b: each of the six by itself").hasSize(6)
                .allSatisfy(holder -> assertThat(((Microcopy) holder).key()).isEqualTo("capacity_holder"));

            // 3. Lowering a reservation frees room at once, and asks for no restart: the fifth now fits.
            Map<String, Object> before = InstanceModel.settingsOf(first);
            Map<String, Object> after = new LinkedHashMap<>(before);
            after.put(InstanceKindFields.MEMORY_RESERVED_MB, 125);
            assertThat(InstanceResize.applyOf(before, after, InstanceModel.STATUS_RUNNING,
                    InstanceKinds.handlerOf(first)))
                .as("step 3: a new reservation leaves a running app running").isEqualTo(InstanceResize.Apply.NONE);
            first.set(InstanceModel.SETTINGS, after);
            Models.get(InstanceModel.class).save(first);
            assertThat(InstanceCapacity.bookedMbOn(alpha)).as("step 3: 125 MB freed").isEqualTo(875);
            save(TestWorkloads.dockerContainer(PREFIX + "r5", alpha, 512, 125));
            assertThat(InstanceCapacity.bookedMbOn(alpha)).as("step 3: the fifth fits in it").isEqualTo(1000);

            // 4. The reconciler recounts the reservations, not the maximums.
            Quotas.reserve(InstanceCapacity.bucketOf(alpha), 999, Long.MAX_VALUE);
            assertThat(QuotaReconciler.reconcile().corrections()).as("step 4: the drifted host bucket is corrected")
                .extracting(QuotaReconciler.Correction::bucket).contains(InstanceCapacity.bucketOf(alpha));
            assertThat(InstanceCapacity.bookedMbOn(alpha)).as("step 4: back to what is reserved").isEqualTo(1000);

            // 5. An app stating only its limit books as before the split: reserved = maximum = that limit.
            int plain = save(TestWorkloads.dockerContainer(PREFIX + "limit-only", beta, 300));
            Row plainRow = Models.get(InstanceModel.class).findById(plain);
            assertThat(List.of(InstanceCapacity.bookedMbOn(beta), InstanceCapacity.maximumsMbOn(beta),
                    InstanceCapacity.reservedMbOf(plainRow), InstanceCapacity.maximumMbOf(plainRow)))
                .as("step 5: 300 MB everywhere").containsOnly(300L);

            // 6. A reservation above the maximum is refused, naming both amounts.
            Throwable over = catchThrowable(
                () -> save(TestWorkloads.dockerContainer(PREFIX + "over", beta, 512, 600)));
            assertThat(keyOf("step 6: reserving more than the maximum", over))
                .isEqualTo("memory_reserved_above_maximum");
            assertThat(((Violations) over).all().get(0).fieldName()).as("step 6: on the reservation")
                .isEqualTo(InstanceKindFields.MEMORY_RESERVED_MB);
            var amounts = ((Violations) over).all().get(0).message().args();
            assertThat(Arrays.asList(amounts.get("reserved"), amounts.get("maximum"))).as("step 6: naming both amounts")
                .containsExactly(ByteUnit.MEGABYTE.bytes(600), ByteUnit.MEGABYTE.bytes(512));
            assertThat(InstanceCapacity.bookedMbOn(beta)).as("step 6: nothing was booked for it").isEqualTo(300);

            // 7. The Docker run spec carries both: the maximum as the cap, the reservation as the soft limit.
            Map<String, Object> reserving = new LinkedHashMap<>();
            ResourceLimits.fromSettings(InstanceModel.settingsOf(first), 512).applyTo(reserving);
            assertThat(reserving).as("step 7: Memory is the maximum, MemoryReservation the reservation")
                .containsEntry("Memory", ByteUnit.MEGABYTE.bytes(512))
                .containsEntry("MemoryReservation", ByteUnit.MEGABYTE.bytes(125));
            Map<String, Object> limitOnly = new LinkedHashMap<>();
            ResourceLimits.fromSettings(InstanceModel.settingsOf(plainRow), 512).applyTo(limitOnly);
            assertThat(limitOnly).as("step 7: an app stating only its limit has no soft limit")
                .containsEntry("Memory", ByteUnit.MEGABYTE.bytes(300)).doesNotContainKey("MemoryReservation");
        });
    }

    /**
     * The gate itself: the last megabyte can be spent exactly once, however many creates
     * race for it, and both refusal identities say what the operator should do.
     */
    @Test
    void racingCreatesCannotOverbookAHostAndUnmeasurableHostsRefuseByName() throws Exception {
        int[] hostId = new int[1];
        Db.run(datasource, () -> hostId[0] = host("race", 1024L, Now.instant()));
        int alpha = hostId[0];

        // 1. SIX threads behind a barrier each write a 1024 MB workload onto a host with
        //    exactly 1024 MB of budget: only one can win. The ledger's guarded statement
        //    is the enforcement -- there is no read-then-write anywhere on this path.
        //
        // AIDEV-NOTE: six racers, not two, and the number is load-bearing. With two, a
        // read-then-write "if it fits, book it" implementation over the SAME arithmetic
        // still passed this journey roughly two runs in three -- the losing window is a
        // few microseconds wide. Six racers all read before any of them writes, so the
        // non-atomic shape overbooks reliably. Never lower it to "keep the test fast".
        int racers = 6;
        // A racer carries the test's operator, as any JobRunner job does.
        Racers.Race<Object> race = Racers.race("six 1024 MB creates on 1024 MB of budget", Duration.ofSeconds(60),
            racers, slot -> {
                Db.run(datasource, () -> {
                    Models.get(InstanceModel.class).save(newWorkload(alpha, "racer" + slot, 1024));
                });
                return null;
            });

        Db.run(datasource, () -> {
            List<Row> landed = Models.get(InstanceModel.class).find()
                .where(InstanceModel.NAME.startsWith(PREFIX + "racer")).all();
            for (Row row : landed) {
                this.instances.add(row.get(InstanceModel.ID));
            }
            assertThat(landed)
                .as("step 1: exactly ONE racing 1024 MB create landed").hasSize(1);
            assertThat(InstanceCapacity.bookedMbOn(alpha))
                .as("step 1: the ledger counts exactly the winner's 1024 MB")
                .isEqualTo(1024);
            List<Throwable> refused = race.failures();
            assertThat(refused.size())
                .as("step 1: and the other five were each refused, none silently dropped")
                .isEqualTo(racers - 1);
            Throwable loser = refused.getLast();
            assertThat(keyOf("step 1: the racing loser was REFUSED rather than admitted"
                    + " onto a host with no headroom left", loser))
                .as("step 1: and the refusal is the NAMED host-capacity one, not a 500")
                .isEqualTo("host_capacity_reached");
            // The refusal says what holds the room, by app, and the rule that a trashed app holds none.
            assertThat(HohenheimViolations.textOf(((Violations) loser).all().get(0).message()))
                .as("step 1: the refusal names the app holding the memory")
                .contains((String) landed.get(0).get(InstanceModel.NAME)).contains("in the trash")
                .doesNotContain("{$");

            // 1b. The holder stopped: it keeps its share (deliberate: a stopped app may start again unasked), and the
            //     refusal says so of it, with how much it holds.
            Row holder = Models.get(InstanceModel.class).findById(landed.get(0).get(InstanceModel.ID));
            holder.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
            Models.get(InstanceModel.class).save(holder);
            Throwable whileStopped = catchThrowable(() -> save(newWorkload(alpha, "while-stopped", 1024)));
            assertThat(keyOf("step 1b: a stopped holder still fills the host", whileStopped))
                .isEqualTo("host_capacity_reached");
            assertThat(HohenheimViolations.textOf(((Violations) whileStopped).all().get(0).message()))
                .as("step 1b: the refusal names the stopped app by its name and code, and its share")
                .contains(holder.get(InstanceModel.NAME) + " (" + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID,
                    String.valueOf((Object) holder.get(InstanceModel.ID))) + ", stopped, 1 GB)")
                .doesNotContain("{$");

            // 2. POSITIVE ANCHOR: the refusal is about the LAST megabyte, not about the
            //    host. Freeing the winner lets the same size land immediately.
            int winner = landed.get(0).get(InstanceModel.ID);
            HardDeletes.byId(Models.get(InstanceModel.class), winner);
            this.instances.remove(Integer.valueOf(winner));
            int replacement = save(newWorkload(alpha, "after-free", 1024));
            assertThat(InstanceCapacity.bookedMbOn(alpha))
                .as("step 2: the freed megabytes were spendable again").isEqualTo(1024);
            assertThat((Integer) Models.get(InstanceModel.class).findById(replacement)
                    .get(InstanceModel.CAPACITY_MB))
                .as("step 2: and the replacement carries its own stamp").isEqualTo(1024);

            // 3. A host nothing has measured books WITHOUT being judged, and that is the
            //    scope decision, not an oversight: usage is counted either way, so the
            //    ledger holds honest numbers the moment a preflight lands. Refusing here
            //    would mean a fresh install could not run a single site on its own daemon.
            //    What protects the property that matters is that placement never CHOOSES
            //    such a host -- asserted in InstancePlacementTest, and the budget being
            //    null is the same fact both sides read.
            int blind = host("unmeasured", null, Now.instant());
            assertThat(InstanceCapacity.budgetMbOf(
                    Models.get(HostModel.class).findById(blind)))
                .as("step 3: an unmeasured host has NO budget, not an unlimited one")
                .isNull();
            int blindWorkload = save(newWorkload(blind, "blind", 128));
            assertThat(InstanceCapacity.bookedMbOn(blind))
                .as("step 3: the explicitly-named host still takes the workload, and the"
                    + " booking is COUNTED against it rather than skipped")
                .isEqualTo(128);
            assertThat((Integer) Models.get(InstanceModel.class).findById(blindWorkload)
                    .get(InstanceModel.CAPACITY_MB))
                .as("step 3: stamped like any other booking").isEqualTo(128);

            // 4. A host whose reading is older than the declared freshness bound is in
            //    exactly the same position: a measurement is evidence with a shelf life,
            //    and capacity is the first gate that reads one back for a decision.
            int stale = host("stale", 4096L, Now.instant().minus(Duration.ofDays(30)));
            assertThat(InstanceCapacity.budgetMbOf(
                    Models.get(HostModel.class).findById(stale)))
                .as("step 4: a month-old reading yields NO budget")
                .isNull();

            // 5. POSITIVE ANCHOR for the bound, and the proof it is the AGE that decided:
            //    removing it (0 = the operator's explicit choice to trust a reading of any
            //    age) makes the SAME stored reading the budget again, and the gate that
            //    comes with it can fail.
            Zenit.SETTINGS_VALUES.setValue(
                HohenheimSettings.Capacity.FACTS_MAX_AGE_HOURS, 0);
            try {
                assertThat(InstanceCapacity.budgetMbOf(
                        Models.get(HostModel.class).findById(stale)))
                    .as("step 5: with no bound the old reading is the budget again")
                    .isEqualTo(4096L);
                save(newWorkload(stale, "stale-w", 4096));
                assertThat(InstanceCapacity.bookedMbOn(stale))
                    .as("step 5: and a workload that exactly fills it lands").isEqualTo(4096);
                assertThat(keyOf("step 5: while the NEXT megabyte is refused -- an unbounded"
                        + " reading is still a real budget, not an absent one",
                        catchThrowable(() -> Models.get(InstanceModel.class)
                            .save(newWorkload(stale, "stale-over", 1)))))
                    .as("step 5: by name")
                    .isEqualTo("host_capacity_reached");
            } finally {
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Capacity.FACTS_MAX_AGE_HOURS, 168);
            }
        });
    }
}
