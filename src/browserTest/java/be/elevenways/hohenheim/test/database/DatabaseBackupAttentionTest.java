package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.cms.DatabaseAttention;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DumpOverCap;
import be.elevenways.hohenheim.server.database.ReservedDiskOutput;
import be.elevenways.hohenheim.server.task.CheckBackupsDue;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A database dump that fails, or a database whose backups have gone quiet, reads as attention on the panel, not only
 * as an alert a mail transport may never deliver; a dump is staged on the disk with the most room, and one its disk
 * has no room for is refused before it starts or stopped while it is written, naming that disk's folder.
 *
 * AIDEV-NOTE: the incident (Robbedoes, 2026-09-09 to 2026-10-30): invulassistent's dump failed nightly for "no space
 * left on device" with no mail transport configured, unseen until the full disk took the shared Mongo engine down.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DatabaseBackupAttentionTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final long GIB = 1024L * 1024 * 1024;

    private static SqlDatasource datasource;

    @BeforeAll
    static void setUp() {
        datasource = APP.database();
    }

    @Test
    void aFailingOrQuietDatabaseBackupIsAttentionInFlatReads() {
        Db.run(datasource, () -> {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STALE_AFTER_DAYS, 7);
            int shop = database("attn-dump-shop", false, InstanceModel.STATUS_RUNNING);
            database("attn-dump-scratch", true, InstanceModel.STATUS_RUNNING);
            database("attn-dump-stopped", false, InstanceModel.STATUS_STOPPED);

            // 1. Made a moment ago, nothing is due yet: no backup has been missed, so nothing asks anyone (S2.9).
            assertThat(raised()).as("step 1: THE ASSERTION -- a database younger than its first backup window")
                .isEmpty();
            // Two days old, the nightly backup was due and never dumped it: the durable database that runs reads
            // "never backed up". A temporary one, which the nightly backup skips by design, and a stopped one, which it
            // cannot dump and whose own item says it is not running, say nothing here.
            Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.startsWith("attn-dump-"))
                .assign(DatabaseModel.CREATED_AT, Now.instant().minus(2, ChronoUnit.DAYS)).updateAll();
            assertThat(raised()).as("step 1: only the durable running database, never backed up once it was due")
                .containsExactly("database_backup_never warning /admin/databases/" + shop + "/page/backups");

            // 2. Its newest attempt failed: the failure, in its own words, as an error on the administrators' dashboard.
            dump(shop, BackupStatus.FAILED, "No space left on device");
            List<AttentionItem> failing = collect();
            assertThat(failing).extracting(item -> item.title().key() + " " + item.severity().key())
                .as("step 2: failing and never backed up").containsExactlyInAnyOrder(
                    "database_backup error", "database_backup_never warning");
            assertThat(failing).filteredOn(item -> item.title().key().equals("database_backup"))
                .extracting(item -> item.detail().key())
                .as("step 2: in the failure's own words").containsExactly("No space left on device");

            // 3. A fresh complete dump: silence.
            dump(shop, BackupStatus.COMPLETE, null);
            assertThat(raised()).as("step 3: a fresh dump silences both").isEmpty();

            // 4. That dump aged past the window: stale, even while nothing failed since.
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.DATABASE_ID.eq(shop))
                .assign(DatabaseDumpModel.CREATED_AT, Now.instant().minus(30, ChronoUnit.DAYS)).updateAll();
            assertThat(raised()).as("step 4: stale")
                .containsExactly("database_backup_stale warning /admin/databases/" + shop + "/page/backups");

            // 5. Flat reads: three times the databases, the same statements, each count taken warm (the framework's
            //    flat-count measure, which names the statements of both when they differ). Only this thread is
            //    counted: the read runs here, and a code refill or task tick of another thread on the shared
            //    datasource (a linked_servers read) is no statement of it.
            DatasourceProbe probe = DatasourceProbe.on(datasource);
            try (DatasourceProbe.Armed only = probe.measuringOnlyThisThread()) {
                collect();
                DatasourceProbe.Statements few = probe.statementsOf(DatabaseBackupAttentionTest::collect);
                for (int i = 0; i < 4; i++) {
                    int more = database("attn-dump-more-" + i, false, InstanceModel.STATUS_RUNNING);
                    dump(more, BackupStatus.FAILED, "target refused");
                }
                collect();
                few.requireFlat(probe.statementsOf(DatabaseBackupAttentionTest::collect),
                    "step 5: flat as databases grow");
            }
        });
    }

    /**
     * A database the nightly backup dumps that has no complete dump six hours after the night it was due: told once
     * (CheckBackupsDue), not again, and once more when a complete dump came; a failed dump is told by its own alert, so
     * this one leaves it as it stands.
     */
    @Test
    void aDumpThatDoesNotComeInTimeIsToldOnceAndOnceWhenItCame() {
        Db.run(datasource, () -> {
            CheckBackupsDue.sweep(Now.instant());
            int shop = database("overdue-dump-shop", false, InstanceModel.STATUS_RUNNING);
            int stopped = database("overdue-dump-stopped", false, InstanceModel.STATUS_STOPPED);

            // 1. Made a moment ago: its first night is still to come.
            assertThat(CheckBackupsDue.sweep(Now.instant()).toldDatabases()).as("step 1: nothing due yet")
                .doesNotContain(shop, stopped);

            // 2. Two days old and never dumped: told once, the stopped one (never dumped nightly) not at all.
            Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.startsWith("overdue-dump-"))
                .assign(DatabaseModel.CREATED_AT, Now.instant().minus(2, ChronoUnit.DAYS)).updateAll();
            assertThat(CheckBackupsDue.sweep(Now.instant()).toldDatabases()).as("step 2: THE ASSERTION, told once")
                .contains(shop).doesNotContain(stopped);
            assertThat(overdueMark(shop)).as("step 2: stored").isNotNull();
            assertThat(CheckBackupsDue.sweep(Now.instant()).toldDatabases()).as("step 2: not again")
                .doesNotContain(shop);

            // 3. A dump that failed is its own alert: the mark stands, nothing is told here.
            dump(shop, BackupStatus.FAILED, "No space left on device");
            CheckBackupsDue.Swept failed = CheckBackupsDue.sweep(Now.instant());
            assertThat(List.of(failed.toldDatabases().contains(shop), failed.onTimeDatabases().contains(shop),
                overdueMark(shop) != null)).as("step 3: left as it stands").containsExactly(false, false, true);

            // 4. A complete dump: told once that it came, the mark cleared.
            dump(shop, BackupStatus.COMPLETE, null);
            assertThat(CheckBackupsDue.sweep(Now.instant()).onTimeDatabases()).as("step 4: THE ASSERTION, it came")
                .contains(shop);
            assertThat(overdueMark(shop)).as("step 4: cleared").isNull();
            assertThat(CheckBackupsDue.sweep(Now.instant()).onTimeDatabases()).as("step 4: not again")
                .doesNotContain(shop);
        });
    }

    private static @Nullable Instant overdueMark(int databaseId) {
        return Models.get(DatabaseModel.class).find().noCache().where(DatabaseModel.ID.eq(databaseId)).first()
            .get(DatabaseModel.BACKUP_OVERDUE_AT);
    }

    @Test
    void aDumpItsDiskHasNoRoomForIsRefusedBeforeItStartsAndStagedOnTheDiskWithMostRoom() throws Exception {
        String staging = "/srv/fast/.hohenheim-staging/database-staging/dump-1";
        ShippedCatalogs catalogs = new ShippedCatalogs();

        // 1. A step must leave the 2 GiB reserve free: a dump estimated at 10 GiB needs 12 GiB, so 11 is refused with
        //    the operator's words naming the staging folder whose disk was measured and both sizes.
        Throwable refused = catchThrowable(() -> DatabaseBackups.judgeRoom("invulassistent", staging, 11 * GIB,
            10 * GIB));
        assertThat(refused).as("step 1: refused").isInstanceOf(DumpOverCap.class)
            .hasMessageContaining("(" + staging + ")").hasMessageContaining("nothing was written");
        assertThat(DumpOverCap.wordsOf(refused)).as("step 1: in words").isNotNull()
            .satisfies(words -> {
                assertThat(words.key()).isEqualTo("dump_no_room");
                assertThat(words.args().get("folder")).isEqualTo(staging);
                assertThat(words.args().get("free")).isEqualTo(11 * GIB);
                assertThat(words.args().get("needed")).isEqualTo(12 * GIB);
                assertThat(words.resolve(LocaleChain.ofTags("en"), catalogs))
                    .startsWith("the disk the dump is staged on (" + staging + ") has ")
                    .contains("Nothing was written");
            });

        // 2. With room, nothing is refused; a database never dumped needs only the reserve.
        DatabaseBackups.judgeRoom("invulassistent", staging, 12 * GIB, 10 * GIB);
        DatabaseBackups.judgeRoom("new-database", staging, 2 * GIB, 0);
        assertThat(catchThrowable(() -> DatabaseBackups.judgeRoom("new-database", staging, GIB, 0)))
            .as("step 2: below the reserve even an empty database is refused").isInstanceOf(DumpOverCap.class);

        // 3. THE EXACT HALF: a database that grew since its last dump is stopped WHILE it streams, before the disk
        //    drops under the reserve: here the disk shrinks by what is written, and the write stops in time. It had
        //    written, so it says the partial file was deleted, which its writer does.
        long chunk = ReservedDiskOutput.CHECK_EVERY_BYTES;
        long[] free = {2 * GIB + 3 * chunk};
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        byte[] block = new byte[(int) chunk];
        Throwable stopped = catchThrowable(() -> {
            try (ReservedDiskOutput out = new ReservedDiskOutput(sink, () -> free[0], "growing", staging, 2 * GIB)) {
                for (int i = 0; i < 10; i++) {
                    out.write(block, 0, block.length);
                    free[0] -= block.length;
                }
            }
        });
        assertThat(stopped).as("step 3: the write is stopped by name").isInstanceOf(DumpOverCap.class)
            .hasMessageContaining("ran short").hasMessageContaining("the partial file was deleted");
        assertThat(DumpOverCap.wordsOf(stopped)).as("step 3: in its own words, naming the folder").isNotNull()
            .satisfies(words -> {
                assertThat(words.key()).isEqualTo("dump_ran_short");
                assertThat(words.args().get("folder")).isEqualTo(staging);
                assertThat(words.resolve(LocaleChain.ofTags("nl"), catalogs)).contains("(" + staging + ")")
                    .contains("gedeeltelijke bestand is verwijderd").contains(" u ");
            });
        assertThat(free[0]).as("step 3: and the reserve was never touched").isGreaterThanOrEqualTo(2 * GIB);

        // 3a. A disk under the reserve before the first byte refuses as step 1 does: nothing was written.
        Throwable before = catchThrowable(() -> new ReservedDiskOutput(sink, () -> GIB, "growing", staging, 2 * GIB));
        assertThat(DumpOverCap.wordsOf(before)).as("step 3a: nothing was written").isNotNull()
            .satisfies(words -> assertThat(words.key()).isEqualTo("dump_no_room"));

        // 3b. One write larger than the window a read covers is judged on its own length before it lands: with room
        //     for the reserve and one window only, a write of a window and a byte never reaches the disk.
        ByteArrayOutputStream untouched = new ByteArrayOutputStream();
        Throwable large = catchThrowable(() -> {
            try (ReservedDiskOutput out = new ReservedDiskOutput(untouched, () -> 2 * GIB + chunk, "growing", staging,
                    2 * GIB)) {
                out.write(new byte[(int) chunk + 1], 0, (int) chunk + 1);
            }
        });
        assertThat(DumpOverCap.wordsOf(large)).as("step 3b: the large write is refused").isNotNull()
            .satisfies(words -> assertThat(words.args().get("needed")).isEqualTo(2 * GIB + chunk + 1));
        assertThat(untouched.size()).as("step 3b: and nothing of it was written").isZero();

        // 4. The target has a reserve of its own: a dump of 3 GiB on a target with 4 GiB free would leave less than
        //    the reserve, so it is refused before it is stored, in words naming both sizes; 5 GiB free takes it.
        Throwable full = catchThrowable(() -> DatabaseBackups.judgeTargetRoom("invulassistent", 4 * GIB, 3 * GIB));
        assertThat(DumpOverCap.wordsOf(full)).as("step 4: the target refuses it in words").isNotNull()
            .satisfies(words -> {
                assertThat(words.key()).isEqualTo("dump_target_no_room");
                assertThat(words.args().get("free")).isEqualTo(4 * GIB);
                assertThat(words.args().get("needed")).isEqualTo(5 * GIB);
            });
        DatabaseBackups.judgeTargetRoom("invulassistent", 5 * GIB, 3 * GIB);

        // 5. THE CHOICE (Feeny 2026-12-06: the configured root on a 29 GB root filesystem beside areas with 98 and
        //    158 GB): a dump is staged on the disk with the most free space, the configured root first of equals.
        Path configured = Path.of("/var/lib/hohenheim/data/backups/database-staging");
        Path fast = Path.of("/srv/fast/.hohenheim-staging/database-staging");
        Path bulk = Path.of("/srv/bulk/.hohenheim-staging/database-staging");
        DatabaseBackups.StagingDisk root = new DatabaseBackups.StagingDisk(configured, null, 29 * GIB);
        DatabaseBackups.StagingDisk fastArea = new DatabaseBackups.StagingDisk(fast, Path.of("/srv/fast"), 98 * GIB);
        DatabaseBackups.StagingDisk bulkArea = new DatabaseBackups.StagingDisk(bulk, Path.of("/srv/bulk"), 158 * GIB);
        assertThat(DatabaseBackups.ranked(List.of(root, fastArea, bulkArea)))
            .as("step 5: THE ASSERTION, the area with the most room first, the root filesystem last")
            .extracting(DatabaseBackups.StagingDisk::root).containsExactly(bulk, fast, configured);
        DatabaseBackups.StagingDisk tied = new DatabaseBackups.StagingDisk(fast, Path.of("/srv/fast"), 29 * GIB);
        assertThat(DatabaseBackups.ranked(List.of(root, tied)))
            .as("step 5: of two disks with as much room, the configured root")
            .extracting(DatabaseBackups.StagingDisk::root).containsExactly(configured, fast);
        assertThat(DatabaseBackups.ranked(List.of(root)))
            .as("step 5: a machine without areas stages in the configured root")
            .extracting(DatabaseBackups.StagingDisk::root).containsExactly(configured);
    }

    /** A database whose dedicated engine instance reads {@code engineStatus}. */
    private static int database(String name, boolean ephemeral, String engineStatus) {
        Row row = Models.get(DatabaseModel.class).createEmptyRow();
        row.set(DatabaseModel.NAME, name);
        row.set(DatabaseModel.ENGINE, "postgres");
        row.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        row.set(DatabaseModel.EPHEMERAL, ephemeral);
        row.set(DatabaseModel.HOST_ID, HostModel.localHostId());
        Models.get(DatabaseModel.class).save(row);
        int id = row.get(DatabaseModel.ID);
        EngineHandles.plant(id, name, "postgres", engineStatus);
        return id;
    }

    private static void dump(int databaseId, BackupStatus status, String error) {
        Row row = Models.get(DatabaseDumpModel.class).createEmptyRow();
        row.set(DatabaseDumpModel.DATABASE_ID, databaseId);
        row.set(DatabaseDumpModel.STATUS, status.key());
        row.set(DatabaseDumpModel.ERROR, error);
        if (status == BackupStatus.COMPLETE) {
            row.set(DatabaseDumpModel.REMOTE_KEY, "attention/" + databaseId + "-" + System.nanoTime() + ".enc");
        }
        Models.get(DatabaseDumpModel.class).save(row);
    }

    private static List<AttentionItem> collect() {
        List<AttentionItem> items = new ArrayList<>();
        DatabaseAttention.databaseBackups(items);
        return items;
    }

    /** Each item as "titleKey severity url". */
    private static List<String> raised() {
        List<String> rendered = new ArrayList<>();
        for (AttentionItem item : collect()) {
            rendered.add(item.title().key() + " " + item.severity().key() + " "
                + (item.target() == null ? "" : item.target().toUrl()));
        }
        return rendered;
    }
}
