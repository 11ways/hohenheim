package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.auth.types.BasicAuthProviderType;
import be.elevenways.hohenheim.server.cms.DnsRecordSets;
import be.elevenways.hohenheim.server.cms.SitePortMoves;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hohenheim's decide-then-write paths raced by two writers on every engine it runs on (the {@code _Sqlite} and
 * {@code _Postgres} classes): a writer is parked inside its open transaction, its rival is seen queued behind it, and
 * once both ended the invariant the decision protects holds.
 *
 * AIDEV-NOTE: the engines queue the rival at different points: SQLite at its writer gate (the parked writer's open
 * write transaction), PostgreSQL at the fence the path takes (a lease pinned into the transaction, or a row lock),
 * which {@link ParkedWrites#awaitQueued} reads off the rival's own stack.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
abstract class ConcurrentWritersTest {

    private static final Duration ENDS = Duration.ofSeconds(20);

    /** Opened per test: a Racers is single-use after close(). */
    private Racers racers;

    @BeforeEach
    void openRacers() {
        this.racers = Racers.named("concurrent control-plane writers");
    }

    @AfterEach
    void cleanUp() {
        ParkedWrites.clear();
        this.racers.close();
    }

    @Test
    void portsMovedIntoASiteAndAnEditOfThatSiteBothSurvive() throws Exception {
        int kept = FreePorts.tcpAndUdp();
        int moved = FreePorts.tcpAndUdp();
        int added = FreePorts.tcpAndUdp();
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        // 1. Two stream sites forwarding to one address: the target holds one port, the source another.
        int targetId = StreamSiteRows.save("race-target-" + suffix, Map.of(String.valueOf(kept), "25/tcp"), true);
        int sourceId = StreamSiteRows.save("race-source-" + suffix, Map.of(String.valueOf(moved), "587/tcp"), true);

        // 2. An edit of the target adds a third port and is parked after its write, before its commit.
        ParkedWrites.Parking parking = ParkedWrites.at(SiteModel.SCHEMA, ParkedWrites.Tier.AFTER_SAVE);
        Racers.Running<Object> edit = this.racers.start("edit adding a port", () -> {
            parking.hold(Thread.currentThread());
            Row target = Models.get(SiteModel.class).findById(targetId);
            Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(target.get(SiteModel.SETTINGS)));
            Map<String, Object> ports = new LinkedHashMap<>(RawValues.map(settings.get("ports")));
            ports.put(String.valueOf(added), "465/tcp");
            settings.put("ports", ports);
            target.set(SiteModel.SETTINGS, settings);
            Models.get(SiteModel.class).save(target);
            return null;
        });
        parking.awaitParked();

        // 3. The move of the source's ports into the target races in, and waits for the edit.
        Racers.Running<Object> move = this.racers.start("move into the edited site", () -> {
            OperationPipeline.invoke(OperationRequest.of(SitePortMoves.MOVE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjects(List.of(Models.get(SiteModel.class).findById(sourceId)))
                .form(Map.of(SitePortMoves.INTO, String.valueOf(targetId))));
            return null;
        });
        ParkedWrites.awaitQueued(datasource(), move.thread(), "step 3: the move queues behind the edit");
        parking.release();
        assertThat(edit.await(ENDS).failure()).as("step 3: the edit commits").isNull();
        assertThat(move.await(ENDS).failure()).as("step 3: the move commits after it").isNull();

        // 4. THE invariant: the target forwards all three ports and holds every one of them in the ledger; neither
        //    writer wrote the other's ports over from a stale read.
        Map<String, Object> ports = RawValues.map(RawValues.map(Models.get(SiteModel.class).findById(targetId)
            .get(SiteModel.SETTINGS)).get("ports"));
        assertThat(ports.keySet()).as("step 4: the target forwards the kept, the added and the moved port")
            .containsExactlyInAnyOrder(String.valueOf(kept), String.valueOf(added), String.valueOf(moved));
        for (int port : List.of(kept, added, moved)) {
            Row claim = PortLedger.holderOf(PortLedger.claimKeyOf(HostModel.localHostId(), "", port, "tcp"));
            assertThat(claim != null && PortLedger.isOwnedBy(claim, SiteModel.MODEL_ID, targetId))
                .as("step 4: the target holds port " + port + " in the ledger").isTrue();
        }
    }

    @Test
    void twoSetsOfOneNameAddItsValueOnce() throws Exception {
        String origin = "race-" + UUID.randomUUID().toString().substring(0, 8) + ".example";
        Row zone = Models.get(DnsZoneModel.class).findById(DnsFixtures.createZone(origin));
        List<Map<String, Object>> records = List.of(Map.of("name", "race", "type", "A", "ttl", 300,
            "values", List.of(Map.of("value", "192.0.2.7"))));

        // 1. A forwarded set of the name is parked after it added the value, before its commit.
        ParkedWrites.Parking parking = ParkedWrites.at(DnsRecordModel.SCHEMA, ParkedWrites.Tier.AFTER_SAVE);
        Racers.Running<Object> first = this.racers.start("first set", () -> {
            parking.hold(Thread.currentThread());
            return DnsRecordSets.applyForwarded(zone, records, TenantConduits.operator(), "peer-a", null);
        });
        parking.awaitParked();

        // 2. A second set of the same name and value races in and waits for the first.
        Racers.Running<Object> second = this.racers.start("second set", () ->
            DnsRecordSets.applyForwarded(zone, records, TenantConduits.operator(), "peer-b", null));
        ParkedWrites.awaitQueued(datasource(), second.thread(), "step 2: the second set queues behind the first");
        parking.release();
        assertThat(first.await(ENDS).failure()).as("step 2: the first set commits").isNull();
        assertThat(second.await(ENDS).failure()).as("step 2: the second set commits after it").isNull();

        // 3. THE invariant: the name holds the value once; the second set found it there and kept it.
        assertThat(Models.get(DnsRecordModel.class).find()
                .where(DnsRecordModel.ZONE_ID.eq(zone.get(DnsZoneModel.ID)))
                .where(DnsRecordModel.NAME.eq("race")).where(DnsRecordModel.TYPE.eq("A")).count())
            .as("step 3: exactly one A record of the name").isEqualTo(1);
    }

    @Test
    void aStorageChosenWhileItsDeleteIsDecidedIsNeverLeftPointingAtNothing() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
        storage.set(BackupTargetModel.NAME, "race-storage-" + suffix);
        storage.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
        storage.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(),
            Files.createTempDirectory("hh-race-storage").toString()));
        Models.get(BackupTargetModel.class).save(storage);
        int storageId = storage.get(BackupTargetModel.ID);
        Row database = Models.get(DatabaseModel.class).createEmptyRow();
        database.set(DatabaseModel.NAME, "race-db-" + suffix);
        database.set(DatabaseModel.ENGINE, "postgres");
        database.set(DatabaseModel.DB_USER, "app");
        database.set(DatabaseModel.DB_NAME, "race_db_" + suffix);
        Models.get(DatabaseModel.class).save(database);
        int databaseId = database.get(DatabaseModel.ID);

        // 1. A database chooses the storage for its dumps and is parked after its write, before its commit.
        ParkedWrites.Parking parking = ParkedWrites.at(DatabaseModel.SCHEMA, ParkedWrites.Tier.AFTER_SAVE);
        Racers.Running<Object> choice = this.racers.start("database choosing the storage", () -> {
            parking.hold(Thread.currentThread());
            Row row = Models.get(DatabaseModel.class).findById(databaseId);
            row.set(DatabaseModel.BACKUP_TARGET_ID, storageId);
            Models.get(DatabaseModel.class).save(row);
            return null;
        });
        parking.awaitParked();

        // 2. The storage's delete races in: its in-use decision waits for the choice.
        Racers.Running<Object> delete = this.racers.start("storage delete", () ->
            Models.get(BackupTargetModel.class).delete(storageId));
        ParkedWrites.awaitQueued(datasource(), delete.thread(), "step 2: the delete queues behind the choice");
        parking.release();
        assertThat(choice.await(ENDS).failure()).as("step 2: the choice commits").isNull();
        Throwable refused = delete.await(ENDS).failure();

        // 3. THE invariant: the delete saw the committed choice and refused in its own words; the storage stays.
        assertThat(violationKey(refused)).as("step 3: the delete is refused because a database chose the storage")
            .isEqualTo("backup_target_database_own");
        assertThat(Models.get(BackupTargetModel.class).findById(storageId)).as("step 3: the storage stays")
            .isNotNull();
        assertThat(Models.get(DatabaseModel.class).findById(databaseId).get(DatabaseModel.BACKUP_TARGET_ID))
            .as("step 3: and the database points at it").isEqualTo(storageId);

        // 4. Once nothing chooses it the delete goes through, and a choice of the deleted storage is refused.
        Row cleared = Models.get(DatabaseModel.class).findById(databaseId);
        cleared.set(DatabaseModel.BACKUP_TARGET_ID, null);
        Models.get(DatabaseModel.class).save(cleared);
        Models.get(BackupTargetModel.class).delete(storageId);
        Row late = Models.get(DatabaseModel.class).findById(databaseId);
        late.set(DatabaseModel.BACKUP_TARGET_ID, storageId);
        Throwable gone = catchingSave(() -> Models.get(DatabaseModel.class).save(late));
        assertThat(violationKey(gone)).as("step 4: a choice of a deleted storage is refused").isEqualTo("storage_gone");
    }

    @Test
    void anAuthProviderChosenWhileItsDeleteIsDecidedIsNeverLeftNamedByASite() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Row provider = Models.get(SiteAuthProviderModel.class).createEmptyRow();
        provider.set(SiteAuthProviderModel.NAME, "race-provider-" + suffix);
        provider.set(SiteAuthProviderModel.PROVIDER_TYPE, BasicAuthProviderType.ID.toString());
        provider.set(SiteAuthProviderModel.CONFIG, Map.of());
        Models.get(SiteAuthProviderModel.class).save(provider);
        int providerId = provider.get(SiteAuthProviderModel.ID);
        Row site = Models.get(SiteModel.class).createEmptyRow();
        site.set(SiteModel.NAME, "Race gated " + suffix);
        site.set(SiteModel.SLUG, "race-gated-" + suffix);
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        site.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
        site.set(SiteModel.ENABLED, false);
        Models.get(SiteModel.class).save(site);
        int siteId = site.get(SiteModel.ID);

        // 1. The site chooses the provider as its login gate and is parked after its write, before its commit.
        ParkedWrites.Parking parking = ParkedWrites.at(SiteModel.SCHEMA, ParkedWrites.Tier.AFTER_SAVE);
        Racers.Running<Object> choice = this.racers.start("site choosing the provider", () -> {
            parking.hold(Thread.currentThread());
            Row row = Models.get(SiteModel.class).findById(siteId);
            row.set(SiteModel.AUTH_PROVIDER_ID, providerId);
            Models.get(SiteModel.class).save(row);
            return null;
        });
        parking.awaitParked();

        // 2. The provider's delete races in: its in-use decision waits for the choice.
        Racers.Running<Object> delete = this.racers.start("provider delete", () ->
            Models.get(SiteAuthProviderModel.class).delete(providerId));
        ParkedWrites.awaitQueued(datasource(), delete.thread(), "step 2: the delete queues behind the choice");
        parking.release();
        assertThat(choice.await(ENDS).failure()).as("step 2: the choice commits").isNull();
        Throwable refused = delete.await(ENDS).failure();

        // 3. THE invariant: the delete saw the committed choice and refused; the site's gate exists.
        assertThat(violationKey(refused)).as("step 3: the delete is refused because a site is gated by it")
            .isEqualTo("auth_provider_in_use");
        assertThat(Models.get(SiteAuthProviderModel.class).findById(providerId)).as("step 3: the provider stays")
            .isNotNull();

        // 4. Once the site lets go the delete goes through, and choosing the deleted provider is refused.
        Row cleared = Models.get(SiteModel.class).findById(siteId);
        cleared.set(SiteModel.AUTH_PROVIDER_ID, null);
        Models.get(SiteModel.class).save(cleared);
        Models.get(SiteAuthProviderModel.class).delete(providerId);
        Row late = Models.get(SiteModel.class).findById(siteId);
        late.set(SiteModel.AUTH_PROVIDER_ID, providerId);
        Throwable gone = catchingSave(() -> Models.get(SiteModel.class).save(late));
        assertThat(violationKey(gone)).as("step 4: a choice of a deleted provider is refused")
            .isEqualTo("auth_provider_gone");
    }

    private static @NonNull Datasource datasource() {
        return Models.get(SiteModel.class).getResolvedDatasource();
    }

    private static Throwable catchingSave(@NonNull Runnable save) {
        try {
            save.run();
            return null;
        } catch (Throwable thrown) {
            return thrown;
        }
    }

    private static String violationKey(Throwable thrown) {
        assertThat(thrown).as("the write was refused with Violations").isInstanceOf(Violations.class);
        return Objects.requireNonNull(((Violations) thrown).all().getFirst().message().key());
    }
}
