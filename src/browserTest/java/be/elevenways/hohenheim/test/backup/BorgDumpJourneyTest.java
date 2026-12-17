package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgDumps;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgSheet;
import be.elevenways.hohenheim.server.cms.HohenheimSecrets;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.DumpSource;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.backup.RecoveryArchive;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A database's dumps and this Hohenheim's own recovery archive in a Borg repository (design BG0 module 5), against the
 * same real {@code borg serve} and Borg image as BorgRepositoryJourneyTest: a PostgreSQL database dumped twice with one
 * row changed (the second adds little), its older dump found again without a row and restored into a new database; a
 * dump cut off in the middle and an archive of a dump's name with another size, both settled by the next dump; the
 * keep rule per database beside an app's archives, append-only, and a removed database's archives; then the recovery
 * archive refused until the passphrase itself was shown, taken, and opened by a fresh client with the sheet's
 * commands.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: needs the Docker socket and internet for the image build; runs via `zenit-dev test --all`
class BorgDumpJourneyTest extends HohenheimHttpTestBase {

    private static final String SERVER = HostModel.LOCAL_HOST_NAME;
    private static final String PG_IMAGE = "postgres:17-alpine";
    private static final String PASSWORD = "bg5-dump-secret-7731";
    /** About 32 MB of dump: some sixteen of Borg's chunks, so the one a changed row lies in is a small part of it. */
    static final int ROWS = 800_000;

    @Test
    void aDumpGoesPlainTheNextAddsLittleAndTheOlderOneIsFoundAndRestored() throws Exception {
        BorgServer repositories = BorgRepositoryJourneyTest.server();
        DockerClient docker = new HostService().clientFor(SERVER);
        LiveLane.requireImage(docker, PG_IMAGE);
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "dumps");
        String path = world.path();
        String passphrase = world.passphrase();
        int storageId = world.storageId();
        AccessContext operator = TenantConduits.operator();
        DatabaseService service = new DatabaseService();
        String name = "bg5db" + world.tag().toLowerCase();
        String copy = name + "-older";
        try {
            // 1. A PostgreSQL database dumping to the repository: its dump is an archive of its own, named by the
            //    database's code and the row, holding one file of exactly the dump's plain size, COMPLETE only once
            //    found there; the database's password is nowhere in the archive's account.
            Row database = database(service, docker, name, PASSWORD, storageId, ROWS, true);
            int databaseId = database.get(DatabaseModel.ID);
            String code = Objects.requireNonNull(RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID,
                String.valueOf(databaseId)));
            String before = EngineHandles.psql(docker, name, PASSWORD, "SELECT note FROM things WHERE x = 7");
            long started = System.nanoTime();
            Row first = DatabaseBackups.backUp(service, name);
            long firstMs = (System.nanoTime() - started) / 1_000_000;
            String firstName = first.get(DatabaseDumpModel.REMOTE_KEY);
            long firstSize = first.get(DatabaseDumpModel.SIZE_BYTES);
            assertThat((String) first.get(DatabaseDumpModel.STATUS)).as("step 1").isEqualTo("complete");
            assertThat(firstName).as("step 1: its own archive").matches("hohenheim-" + ControllerIdentity.token()
                + "-" + code + "-[0-9]{8}T[0-9]{6}Z-" + first.get(DatabaseDumpModel.ID));
            Map<String, Object> info = archiveInfo(path, passphrase, firstName);
            Map<String, Object> stats = RawValues.map(info.get("stats"));
            assertThat(((Number) stats.get("nfiles")).longValue()).as("step 1: one file").isEqualTo(1);
            assertThat(((Number) stats.get("original_size")).longValue()).as("step 1: THE ASSERTION, Borg holds"
                + " exactly the dump's size").isEqualTo(firstSize);
            assertThat(chunkerOf(info)).as("step 1: a dump's own small chunks")
                .isEqualTo(BorgDumps.DUMP_CHUNKER);
            assertThat(BorgRepositoryJourneyTest.borg(path, passphrase, "list", "--short",
                BorgHelper.ARCHIVE_PREFIX + firstName).output().strip()).as("step 1: the dump's file")
                .isEqualTo(name + ".sql");
            assertThat(repositories.exec("sh", "-c", "set -e; home=$(mktemp -d); export HOME=$home"
                + " BORG_BASE_DIR=$home BORG_PASSPHRASE=\"$1\"; /usr/local/bin/borg extract --stdout \"$2::$3\""
                + " | head -c 512; rm -rf \"$home\"", "plain", passphrase, path, firstName))
                .as("step 1: sent PLAIN, as pg_dump wrote it").contains("PostgreSQL database dump");
            // The repository's path holds the passphrase (attach plants it for masking): the path is set aside.
            assertThat((info + " " + first).replace(path, "<the repository's path>"))
                .as("step 1: no password anywhere").doesNotContain(PASSWORD).doesNotContain(passphrase);

            // 2. One row changed, which PostgreSQL moves to the table's end: the dump differs in two places, and with
            //    a dump's small chunks the second adds a few of them, never a sizeable part of the first.
            EngineHandles.psql(docker, name, PASSWORD, "UPDATE things SET note = 'changed' WHERE x = 7");
            started = System.nanoTime();
            Row second = DatabaseBackups.backUp(service, name);
            long secondMs = (System.nanoTime() - started) / 1_000_000;
            long firstAdded = added(first);
            long secondAdded = added(second);
            System.out.println("BG5 STEP 2: dump " + firstSize + " bytes plain; first added " + firstAdded + " in "
                + firstMs + " ms, second added " + secondAdded + " in " + secondMs + " ms");
            assertThat(secondAdded).as("step 2: THE ASSERTION, a moved row adds a few small chunks")
                .isLessThan(256 * 1024L).isLessThan(firstAdded / 20);

            // 3. The older dump's row lost, as on a fresh Hohenheim: a whole read finds its archive again as a dump
            //    row with its size and checksum, and the apps' read makes no app backup of it.
            int firstId = first.get(DatabaseDumpModel.ID);
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.eq(firstId)).delete();
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(world.name())));
            Row found = Objects.requireNonNull(Models.get(DatabaseDumpModel.class).find().noCache()
                .where(DatabaseDumpModel.REMOTE_KEY.eq(firstName)).first(), "step 3: found");
            assertThat(RawValues.map(found.get(DatabaseDumpModel.SUMMARY))).as("step 3: found")
                .containsEntry(InstanceBackupModel.SUMMARY_FOUND, true);
            assertThat((Long) found.get(DatabaseDumpModel.SIZE_BYTES)).as("step 3: its size").isEqualTo(firstSize);
            assertThat((String) found.get(DatabaseDumpModel.SHA256)).as("step 3: its checksum")
                .isEqualTo(first.get(DatabaseDumpModel.SHA256));
            assertThat((Integer) found.get(DatabaseDumpModel.DATABASE_ID)).as("step 3: its database")
                .isEqualTo(databaseId);
            assertThat(Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.REMOTE_KEY.eq(firstName))
                .count()).as("step 3: no app backup of it").isZero();

            // 4. The found older dump restores into a new database: read back out of the repository, size and
            //    checksum compared, and it holds the row as it was before the change.
            started = System.nanoTime();
            DatabaseRestores.restoreToNew(service, found.get(DatabaseDumpModel.ID), copy);
            long restoreMs = (System.nanoTime() - started) / 1_000_000;
            String copyPassword = Objects.requireNonNull(Models.get(DatabaseModel.class).findByName(copy))
                .get(DatabaseModel.DB_PASSWORD);
            System.out.println("BG5 STEP 4: restored in " + restoreMs + " ms");
            assertThat(EngineHandles.psql(docker, copy, copyPassword, "SELECT note FROM things WHERE x = 7"))
                .as("step 4: THE ASSERTION, the older row").isEqualTo(before);
            assertThat(EngineHandles.psql(docker, copy, copyPassword, "SELECT count(*) FROM things"))
                .as("step 4: every row")
                .isEqualTo(String.valueOf(ROWS));

            // 5. Append-only and one daily: the next dump removes nothing, the older complete dump included.
            assertThat(world.admin().call("backup_target_set", Map.of("code", McpCalls.code(BackupTargetModel.MODEL_ID,
                storageId, operator), "settings", Map.of("append_only", true, "keep_daily", 1))).error()).isFalse();
            Row third = DatabaseBackups.backUp(service, name);
            assertThat(BorgRepositoryJourneyTest.archives(path, passphrase)).as("step 5: THE ASSERTION, nothing"
                + " removed").contains(firstName, second.get(DatabaseDumpModel.REMOTE_KEY),
                third.get(DatabaseDumpModel.REMOTE_KEY));
        } finally {
            for (String each : List.of(copy, name)) {
                try {
                    service.destroy(each, true);
                } catch (IOException | RuntimeException ignored) {
                    // gone already, or never made
                }
            }
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.TARGET_ID.eq(storageId)).delete();
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    @Test
    void aCutOrMissizedDumpNeverCountsAndTheNextDumpSettlesIt() throws Exception {
        BorgRepositoryJourneyTest.server();
        DockerClient docker = new HostService().clientFor(SERVER);
        LiveLane.requireImage(docker, PG_IMAGE);
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "cut");
        String path = world.path();
        String passphrase = world.passphrase();
        int storageId = world.storageId();
        DatabaseService service = new DatabaseService();
        String name = "bg5ct" + world.tag().toLowerCase();
        List<Path> scratch = new ArrayList<>();
        try {
            Row database = database(service, docker, name, PASSWORD, storageId, 1000, true);
            String code = Objects.requireNonNull(RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID,
                String.valueOf((Object) database.get(DatabaseModel.ID))));

            // 1. A dump cut off in the middle (its source ends at half): Borg keeps nothing of it, and its row,
            //    left sending as by a Hohenheim that stopped, is no restore's candidate.
            BorgBackups.Repository repository = BorgBackups.repositoryOf(
                Objects.requireNonNull(BorgRepositoryJourneyTest.named(world.name())), SERVER);
            Path cut = Files.createTempFile("bg5-cut", ".sql");
            scratch.add(cut);
            byte[] random = new byte[4 * 1024 * 1024];
            new Random(5).nextBytes(random);
            Files.write(cut, random);
            DumpSource whole = DumpSource.file(cut);
            try (RandomAccessFile truncated = new RandomAccessFile(cut.toFile(), "rw")) {
                truncated.setLength(random.length / 2);
            }
            Row half = sending(database, storageId);
            int halfId = half.get(DatabaseDumpModel.ID);
            BorgDumps.making(halfId);
            Throwable cutOff;
            try {
                cutOff = catchThrowable(() -> BorgDumps.send(repository, half, "cut.sql", whole.size(),
                    "0".repeat(64), whole::open));
            } finally {
                BorgDumps.made(halfId);
            }
            String halfName = Objects.requireNonNull(Models.get(DatabaseDumpModel.class).findById(halfId))
                .get(DatabaseDumpModel.REMOTE_KEY);
            System.out.println("BG5 CUT 1: " + cutOff);
            assertThat(cutOff).as("step 1: not sent").isInstanceOf(BackupStorages.Failure.class);
            assertThat(BorgRepositoryJourneyTest.archives(path, passphrase)).as("step 1: THE ASSERTION, no part of it")
                .noneMatch(each -> each.startsWith(halfName));
            assertThat(DatabaseDumpModel.isRestorable(Objects.requireNonNull(Models.get(DatabaseDumpModel.class)
                .findById(halfId)))).as("step 1: never a restore's candidate").isFalse();

            // 2. An archive under a sending dump's name holding another size than the dump's.
            Row planted = sending(database, storageId);
            String plantedName = "hohenheim-" + ControllerIdentity.token() + "-" + code + "-20261217T000000Z-"
                + planted.get(DatabaseDumpModel.ID);
            planted.set(DatabaseDumpModel.REMOTE_KEY, plantedName);
            planted.set(DatabaseDumpModel.SIZE_BYTES, 999_999L);
            Models.get(DatabaseDumpModel.class).saveWritten(planted);
            assertThat(BorgRepositoryJourneyTest.borg(path, passphrase, "create", BorgHelper.ARCHIVE_PREFIX
                + plantedName, "/etc/hostname").exitCode()).as("setup: the archive of another size").isZero();

            // 3. The next dump first settles 1 (not in the repository) and 2 (its archive removed), in words, then
            //    is made whole itself.
            Row next = DatabaseBackups.backUp(service, name);
            Row halfSettled = Objects.requireNonNull(Models.get(DatabaseDumpModel.class).findById(halfId));
            Row plantedSettled = Objects.requireNonNull(Models.get(DatabaseDumpModel.class).findById(
                planted.get(DatabaseDumpModel.ID)));
            AccessContext operator = TenantConduits.operator();
            System.out.println("BG5 CUT 3: " + halfSettled.get(DatabaseDumpModel.ERROR) + " | "
                + plantedSettled.get(DatabaseDumpModel.ERROR));
            assertThat((String) halfSettled.get(DatabaseDumpModel.STATUS)).as("step 3: the cut one failed")
                .isEqualTo("failed");
            assertThat((String) plantedSettled.get(DatabaseDumpModel.STATUS)).as("step 3: the other size failed")
                .isEqualTo("failed");
            assertThat(operator.text(Objects.requireNonNull(StoredRefusalWords.read(plantedSettled.get(
                DatabaseDumpModel.ERROR))))).as("step 3: in words").contains("not counted as made")
                .contains("That archive was removed.");
            assertThat((String) next.get(DatabaseDumpModel.STATUS)).as("step 3: the next dump").isEqualTo("complete");
            assertThat(BorgRepositoryJourneyTest.archives(path, passphrase)).as("step 3: THE ASSERTION, only the whole"
                + " dump").contains((String) next.get(DatabaseDumpModel.REMOTE_KEY)).doesNotContain(plantedName)
                .noneMatch(each -> each.startsWith(halfName));
        } finally {
            try {
                service.destroy(name, true);
            } catch (IOException | RuntimeException ignored) {
                // never made
            }
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.TARGET_ID.eq(storageId)).delete();
            scratch.forEach(FileTrees::deleteQuietly);
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    @Test
    void theKeepRuleRemovesOnlyThisDatabasesOwnAndARemovedDatabasesStay() throws Exception {
        BorgRepositoryJourneyTest.server();
        DockerClient docker = new HostService().clientFor(SERVER);
        LiveLane.requireImage(docker, PG_IMAGE);
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "kept");
        String path = world.path();
        String passphrase = world.passphrase();
        int storageId = world.storageId();
        AccessContext operator = TenantConduits.operator();
        DatabaseService service = new DatabaseService();
        String name = "bg5kp" + world.tag().toLowerCase();
        try {
            // 1. Two dumps of a small database, the older one's row lost and found again: a found dump is a
            //    person's to remove, never the keep rule's.
            Row database = database(service, docker, name, PASSWORD, storageId, 1000, true);
            int databaseId = database.get(DatabaseModel.ID);
            Row first = DatabaseBackups.backUp(service, name);
            Row second = DatabaseBackups.backUp(service, name);
            String firstName = first.get(DatabaseDumpModel.REMOTE_KEY);
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.eq(
                first.get(DatabaseDumpModel.ID))).delete();
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(world.name())));
            assertThat(RawValues.map(Objects.requireNonNull(Models.get(DatabaseDumpModel.class).find().noCache()
                .where(DatabaseDumpModel.REMOTE_KEY.eq(firstName)).first(), "step 1: found")
                .get(DatabaseDumpModel.SUMMARY))).as("step 1: found").containsEntry(InstanceBackupModel.SUMMARY_FOUND,
                true);

            // 2. An app's backup beside them, then one daily: what the next dump removes is exactly the database's
            //    own older complete dump; the found dump and the app's archive stay.
            int appBackup = new InstanceBackups().backupNow(world.app());
            String appArchive = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(appBackup))
                .get(InstanceBackupModel.REMOTE_KEY);
            assertThat(world.admin().call("backup_target_set", Map.of("code", McpCalls.code(BackupTargetModel.MODEL_ID,
                storageId, operator), "settings", Map.of("keep_daily", 1))).error()).as("step 2: set").isFalse();
            List<Object> named = new ArrayList<>();
            for (Row row : BorgDumps.removedByNext(Objects.requireNonNull(BorgRepositoryJourneyTest.named(
                    world.name())), databaseId, Now.instant())) {
                named.add(row.get(DatabaseDumpModel.ID));
            }
            assertThat(named).as("step 2: what the next dump removes").containsExactly(second.get(DatabaseDumpModel.ID));
            Row third = DatabaseBackups.backUp(service, name);
            List<String> kept = BorgRepositoryJourneyTest.archives(path, passphrase);
            assertThat(kept).as("step 2: THE ASSERTION, only the named one went")
                .contains(firstName, appArchive, third.get(DatabaseDumpModel.REMOTE_KEY))
                .doesNotContain((String) second.get(DatabaseDumpModel.REMOTE_KEY));
            assertThat(Models.get(DatabaseDumpModel.class).findById(second.get(DatabaseDumpModel.ID)))
                .as("step 2: and its row").isNull();

            // 3. The database removed: its archives and rows stay.
            service.destroy(name, true);
            assertThat(BorgRepositoryJourneyTest.archives(path, passphrase)).as("step 3: its archives stay")
                .isEqualTo(kept);
            assertThat(Models.get(DatabaseDumpModel.class).findById(third.get(DatabaseDumpModel.ID)))
                .as("step 3: and its rows").isNotNull();
        } finally {
            try {
                service.destroy(name, true);
            } catch (IOException | RuntimeException ignored) {
                // gone already (step 3), or never made
            }
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.TARGET_ID.eq(storageId)).delete();
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    @Test
    void theRecoveryArchiveWaitsForThePassphraseShownThenOpensOnAFreshMachine() throws Exception {
        BorgServer repositories = BorgRepositoryJourneyTest.server();
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "recovery");
        AccessContext operator = TenantConduits.operator();
        Path work = Files.createTempDirectory("bg5-recovery");
        String saved = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET);
        try {
            Path file = work.resolve("control.db");
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file);
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE kept (note TEXT)");
                statement.execute("INSERT INTO kept VALUES ('the install')");
            }
            SqliteDatasource control = new SqliteDatasource("jdbc:sqlite:" + file.toAbsolutePath());
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, world.name());

            // 1. Nobody was shown the passphrase: refused in the board's words before anything is made.
            Throwable refused = catchThrowable(() -> ControlPlaneBackups.backupToRepository(control,
                FieldEncryption.requireKeyring(), storage(world), work.resolve("staging"), null));
            String words = "Not for the recovery archive yet: the passphrase that opens this repository is inside"
                + " that archive, and nobody has been shown it. Press Show the key and passphrase on this storage's"
                + " page first, and keep a copy.";
            assertThat(refused).as("step 1: refused").isInstanceOf(Violations.class);
            assertThat(operator.text(((Violations) refused).all().getFirst().message())).as("step 1: in its words")
                .isEqualTo(words);
            assertThat(operator.text(Objects.requireNonNull(ControlPlaneBackups.destinationRefusal())))
                .as("step 1: the task asks the same").isEqualTo(words);
            assertThat(BorgRepositoryJourneyTest.archives(world.path(), world.passphrase()))
                .as("step 1: nothing sent").noneMatch(each -> each.contains("-recovery-"));

            // 2. The repository key alone shown: the passphrase still was not, so the item stays and so does the
            //    refusal.
            BorgRepositoryJourneyTest.reveal(operator, HohenheimSecrets.BORG_REPOSITORY_KEY, world.storageId(),
                "repository_key");
            assertThat(BorgRepositoryJourneyTest.attention(operator, world.name())).as("step 2: still on the dashboard")
                .isTrue();
            assertThat(BorgSheet.neverShown(storage(world))).as("step 2: never shown").isTrue();
            assertThat(ControlPlaneBackups.destinationRefusal()).as("step 2: THE ASSERTION, still refused")
                .isNotNull();

            // 3. The passphrase shown: the item goes and the archive is taken, found again whole.
            BorgRepositoryJourneyTest.reveal(operator, HohenheimSecrets.BORG_PASSPHRASE, world.storageId(),
                "passphrase");
            assertThat(BorgRepositoryJourneyTest.attention(operator, world.name())).as("step 3: the item went")
                .isFalse();
            ControlPlaneBackups.Archive archive = ControlPlaneBackups.backupToRepository(control,
                FieldEncryption.requireKeyring(), storage(world), work.resolve("staging"), null);
            System.out.println("BG5 RECOVERY 3: " + archive.key());
            assertThat(archive.key()).as("step 3: its name").matches("hohenheim-" + ControllerIdentity.token()
                + "-recovery-[0-9]{8}T[0-9]{6}Z");
            assertThat(ControlPlaneBackups.listBackups()).as("step 3: listed").contains(archive.key());
            assertThat(chunkerOf(archiveInfo(world.path(), world.passphrase(), archive.key())))
                .as("step 3: sealed, never alike: Borg's default chunks").isEqualTo("buzhash,19,23,21,4095");

            // 4. A fresh machine: a plain Borg client with the address's path and the passphrase alone, no cache and
            //    no key, runs the sheet's two commands and holds exactly the archive Hohenheim made.
            String sheet = BorgSheet.sheetOf(storage(world), operator);
            assertThat(sheet).as("step 4: the sheet's way back").contains("--glob-archives 'hohenheim-*-recovery-*'",
                "borg extract --stdout ", "hohenheim-offline --restore-control-plane /opt/hohenheim/tmp/recovery.zrec",
                "echo '[" + repositories.host() + "]:" + repositories.port() + " ");
            String fresh = repositories.exec("sh", "-c", "set -e; home=$(mktemp -d); export HOME=$home"
                + " BORG_BASE_DIR=$home BORG_PASSPHRASE=\"$1\";"
                + " name=$(/usr/local/bin/borg list --short --glob-archives 'hohenheim-*-recovery-*' \"$2\" | tail -n 1);"
                + " echo \"$name\"; /usr/local/bin/borg extract --stdout \"$2::$name\" > \"$home/recovery.zrec\";"
                + " sha256sum \"$home/recovery.zrec\"; rm -rf \"$home\"", "fresh", world.passphrase(), world.path());
            System.out.println("BG5 RECOVERY 4: " + fresh);
            assertThat(fresh).as("step 4: THE ASSERTION, the same bytes by the sheet's commands")
                .startsWith(archive.key() + "\n").contains(archive.sha256());

            // 5. Hohenheim's own fetch reads it back with size and checksum compared, and it opens: both halves
            //    verified, the keys the archive was made with.
            Path fetched = ControlPlaneBackups.fetchFromTarget(archive.key());
            try {
                RecoveryArchive.Manifest opened = RecoveryArchive.verify(fetched);
                assertThat(opened.keyIds()).as("step 5: it opens with its keys").isEqualTo(archive.manifest().keyIds());
            } finally {
                ControlPlaneBackups.deleteFetched(fetched);
            }
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, saved);
            FileTrees.deleteQuietly(work);
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /** @return a dump row sending to the storage, as a dump begins it */
    private static @NonNull Row sending(@NonNull Row database, int storageId) {
        Row row = Models.get(DatabaseDumpModel.class).createEmptyRow();
        row.set(DatabaseDumpModel.DATABASE_ID, database.get(DatabaseModel.ID));
        row.set(DatabaseDumpModel.DATABASE_NAME, database.get(DatabaseModel.NAME));
        row.set(DatabaseDumpModel.ENGINE, database.get(DatabaseModel.ENGINE));
        row.set(DatabaseDumpModel.DB_NAME, database.get(DatabaseModel.DB_NAME));
        row.set(DatabaseDumpModel.TARGET_ID, storageId);
        row.set(DatabaseDumpModel.STATUS, BackupStatus.UPLOADING.key());
        Models.get(DatabaseDumpModel.class).save(row);
        return row;
    }

    private static @NonNull Row storage(BorgRepositoryJourneyTest.@NonNull Attached world) {
        return Objects.requireNonNull(BorgRepositoryJourneyTest.named(world.name()));
    }

    /** @return what a dump added to the repository, as Borg said */
    static long added(@NonNull Row dump) {
        return ((Number) RawValues.map(dump.get(DatabaseDumpModel.SUMMARY))
            .get(InstanceBackupModel.SUMMARY_ADDED_BYTES)).longValue();
    }

    /** @return the chunker an archive was made with, as {@code --chunker-params} spells it */
    static @NonNull String chunkerOf(@NonNull Map<String, Object> info) {
        List<String> parts = new ArrayList<>();
        for (Object part : RawValues.list(info.get("chunker_params"))) {
            parts.add(part instanceof Number number ? String.valueOf(number.longValue()) : String.valueOf(part));
        }
        return String.join(",", parts);
    }

    /** @return Borg's own account of one archive, read by a client of the test's own */
    private static @NonNull Map<String, Object> archiveInfo(@NonNull String path, @NonNull String passphrase,
                                                            @NonNull String archive) throws IOException {
        BorgHelper.Outcome read = BorgRepositoryJourneyTest.borg(path, passphrase, "info", "--json",
            BorgHelper.ARCHIVE_PREFIX + archive);
        assertThat(read.exitCode()).as("borg info " + read.errors()).isZero();
        return RawValues.map(RawValues.list(RawValues.map(new Dry().parse(read.output())).get("archives"))
            .getFirst());
    }

    /**
     * @return a PostgreSQL database dumping to the storage, holding {@code rows} rows of {@code things}
     *
     * AIDEV-NOTE: the table's pages are full (PostgreSQL's default), so an UPDATE moves its row to the table's end and
     * the next dump differs in two places: the case a dump's own chunker was ruled for (BorgDumps.DUMP_CHUNKER). With
     * Borg's default chunker it added half of the first dump (run 157); a table keeping room in its pages hid it.
     */
    static @NonNull Row database(@NonNull DatabaseService service, @NonNull DockerClient docker, @NonNull String name,
                                 @NonNull String password, int storageId, int rows, boolean ephemeral)
            throws IOException {
        service.create(name, ManagedDatabase.Engine.POSTGRES, PG_IMAGE, "appuser", password, "appdb", ephemeral,
            SERVER, ResourceLimits.none(), DatabaseModel.PLACEMENT_DEDICATED);
        Row database = Objects.requireNonNull(Models.get(DatabaseModel.class).findByName(name));
        database.set(DatabaseModel.BACKUP_TARGET_ID, storageId);
        Models.get(DatabaseModel.class).save(database);
        EngineHandles.psql(docker, name, password, "CREATE TABLE things (x integer PRIMARY KEY, note text);"
            + " INSERT INTO things SELECT g, md5(g::text) FROM generate_series(1, " + rows + ") g;");
        return database;
    }
}
