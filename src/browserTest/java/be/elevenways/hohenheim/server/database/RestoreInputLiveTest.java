package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A restore's input on real engines of a remote Docker host: a PostgreSQL load whose dump ends early at a statement
 * boundary or carries its own COMMIT changes nothing, our own pg_dump passes the load's scan, a command that stops
 * taking its input fails the exec, and a Redis restore streams its RDB into the data volume, keeps its data when the
 * backup fails its check, renames the data aside and back, and names what it kept when Redis does not start.
 *
 * AIDEV-NOTE: the engines run on the live ssh lane's host (daystrom, prefix bk2b-). The Redis is a bare container
 * with a named volume at /data, made here: a persistent engine through the product needs a quota-capable volume root
 * this host does not have, and the restore only asks that /data is no tmpfs.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real remote Docker host
class RestoreInputLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Unique per live class: the authorized_keys sweep is keyed on this name. */
    private static final String HOST = "bk2b-restore";

    private static final String PG_IMAGE = "postgres:17-alpine";
    private static final String REDIS_IMAGE = "redis:7-alpine";
    private static final String REDIS_DEFAULT_SAVE = "3600 1 300 100 60 10000";

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static Boolean savedNftables;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requireSshLane();
        // The engines are isolated in the live host's own kernel through its ssh lane, never in a netns here.
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        datasource = APP.database();
        Db.run(datasource, () -> {
            HostFixtures.admitLocal();
            remote.enrollDockerThroughProduct(HOST);
        });
    }

    @AfterAll
    static void tearDown() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        if (remote != null) {
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        }
    }

    @Test
    void aRestoreLoadsItsWholeVerifiedInputOrChangesNothing() {
        Db.run(datasource, () -> {
            try {
                journey();
            } catch (Exception failed) {
                throw new AssertionError(failed);
            }
        });
    }

    private static void journey() throws Exception {
        long stamp = System.nanoTime();
        String pgName = "bk2bpg" + stamp;
        String password = "bk2b-pw-" + stamp;
        String redis = "bk2b-redis-" + stamp;
        String volume = "bk2b-rv-" + stamp;
        DatabaseService databases = new DatabaseService();
        int there = Models.get(HostModel.class).findByName(HOST).get(HostModel.ID);
        DockerClient docker = new HostService().clientFor(there);
        Path work = Files.createTempDirectory("bk2b-restore");
        Path staging = null;
        try (DumpTargetFixture target = DumpTargetFixture.install("bk2b-dump-target-" + stamp)) {
            // 1. A real PostgreSQL holding 2000 rows.
            databases.create(pgName, ManagedDatabase.Engine.POSTGRES, PG_IMAGE, "appuser", password, "appdb", true,
                HOST);
            int pgId = Models.get(DatabaseModel.class).findByName(pgName).get(DatabaseModel.ID);
            String pgHandle = DatabaseInstances.handleOf(pgId);
            psql(docker, pgHandle, password, "CREATE TABLE things (n integer); INSERT INTO things"
                + " SELECT g FROM generate_series(1, 2000) g");

            // 2. A plain dump that ends at a statement boundary after its load was told its length: the load is
            //    stopped before its last byte, so its COMMIT never comes and the DROP rolls back.
            Path cut = work.resolve("cut.sql");
            StringBuilder sql = new StringBuilder("DROP TABLE things;\nCREATE TABLE things (n integer);\n");
            int boundary = sql.length();
            for (int n = 0; n < 3000; n++) {
                sql.append("INSERT INTO things VALUES (").append(n).append(");\n");
            }
            Files.writeString(cut, sql, StandardCharsets.US_ASCII);
            DumpSource told = DumpSource.file(cut);
            try (FileChannel file = FileChannel.open(cut, StandardOpenOption.WRITE)) {
                file.truncate(boundary);
            }
            Throwable shortened = catchThrowable(() -> databases.restoreFromFile(pgName, told,
                InstanceOperationLock.Contention.QUEUE));
            System.out.println("BK2B: a dump cut at a statement boundary: " + shortened);
            assertThat(RestoreFailure.wordsOf(shortened)).as("step 2: refused as a dump that changed").isNotNull()
                .satisfies(words -> assertThat(words.key()).isEqualTo("database_restore_dump_changed"));
            assertThat(psql(docker, pgHandle, password, "SELECT count(*) FROM things"))
                .as("step 2: THE ASSERTION, nothing of it committed").isEqualTo("2000");

            // 3. An outside dump with its own COMMIT is refused by the scan before anything is dumped or loaded.
            staging = DatabaseBackups.stagingDirectory("bk2b-outside-");
            Path outside = staging.resolve("upload.sql");
            Files.writeString(outside, "DROP TABLE things;\nCOMMIT;\nCREATE TABLE things (n integer);\n",
                StandardCharsets.US_ASCII);
            long dumpsBefore = dumpsOf(pgId);
            Row pgRow = Models.get(DatabaseModel.class).findById(pgId);
            boolean[] fetched = {false};
            Throwable committing = catchThrowable(() -> DatabaseRestores.restoreOutsideInPlace(databases, pgRow,
                new DatabaseRestores.OutsideDump.Staged(outside), () -> fetched[0] = true));
            System.out.println("BK2B: an outside dump with its own COMMIT: " + committing);
            assertThat(committing).as("step 3: refused as unusable").isInstanceOfSatisfying(DomainRefusal.class,
                refusal -> {
                    assertThat(refusal.getCause()).isNull();
                    assertThat(refusal.words().key()).isEqualTo("database_dump_unusable_detail");
                    Microcopy reason = (Microcopy) refusal.words().args().get("reason");
                    assertThat(reason.key()).isEqualTo("database_dump_own_transaction");
                    assertThat(reason.args().get("statement")).isEqualTo("COMMIT");
                    assertThat(reason.args().get("line")).isEqualTo(2L);
                });
            assertThat(List.of(fetched[0], dumpsOf(pgId),
                    psql(docker, pgHandle, password, "SELECT count(*) FROM things")))
                .as("step 3: before the lock: no pre-restore dump, nothing loaded").containsExactly(false, dumpsBefore,
                    "2000");
            staging = null;

            // 4. Our own pg_dump passes the scan of its first pass and restores in place.
            Row stored = DatabaseBackups.backUp(databases, pgName);
            psql(docker, pgHandle, password, "DELETE FROM things WHERE n > 10");
            DatabaseRestores.restoreInPlace(databases, stored.get(DatabaseDumpModel.ID));
            assertThat(psql(docker, pgHandle, password, "SELECT count(*) FROM things"))
                .as("step 4: our own dump restored whole").isEqualTo("2000");

            // 5. A command that stops taking its input before its end fails the exec, whatever it exits with.
            Throwable early = catchThrowable(() -> docker.execWithStdin(pgHandle,
                List.of("sh", "-c", "head -c 10 >/dev/null"), List.of(), new ByteArrayInputStream(new byte[8 << 20])));
            System.out.println("BK2B: a command that read 10 of 8 MiB: " + early);
            assertThat(early).as("step 5: THE ASSERTION, not fed to the end is a failure")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("stopped taking its input before its end");

            // 6. A Redis with its data in a named volume: an RDB of k=before taken, then k=after saved.
            docker.createVolume(volume, null);
            Map<String, Object> spec = new LinkedHashMap<>();
            spec.put("Image", REDIS_IMAGE);
            spec.put("Cmd", ManagedDatabase.Engine.REDIS.containerCommand());
            spec.put("Env", List.of(ManagedDatabase.Engine.REDIS_PASSWORD + "=" + password));
            spec.put("HostConfig", Map.of("Mounts", List.of(Map.of("Type", "volume", "Source", volume,
                "Target", "/data"))));
            docker.createContainer(redis, spec, ContainerHardening.SERVICE);
            docker.startContainer(redis);
            ManagedDatabase managed = new ManagedDatabase(docker);
            ManagedDatabase.awaitReady(docker, redis, ManagedDatabase.Engine.REDIS, "default", password, "0", 60_000);
            redisCli(docker, redis, password, "SET", "k", "before");
            redisCli(docker, redis, password, "SAVE");
            byte[] rdb = docker.readArchiveFile(redis, "/data/dump.rdb", 64L << 20, in -> in.readAllBytes());
            redisCli(docker, redis, password, "SET", "k", "after");
            redisCli(docker, redis, password, "SAVE");
            BackupKeys keys = BackupKeys.single("bk2b", new SecretKeySpec(new byte[32], "AES"));
            Path artifact = work.resolve("redis.rdb" + DatabaseBackups.ENCRYPTED_SUFFIX);
            DumpForm.sealed(keys).writeFile(artifact, redis, ManagedDatabase.DumpBound.ROOM, plain -> plain.write(rdb));

            // 7. The sealed RDB fails at its tag after its first pass: Redis keeps its data and its autosave, and
            //    nothing of the backup is left in the volume or in /tmp.
            DumpSource sealed = DumpSource.written(artifact, keys);
            byte[] whole = Files.readAllBytes(artifact);
            Path tampered = work.resolve("tampered" + DatabaseBackups.ENCRYPTED_SUFFIX);
            Files.write(tampered, whole);
            DumpSource failing = DumpSource.written(tampered, keys);
            whole[whole.length - 1] ^= 0x01;
            Files.write(tampered, whole);
            Throwable untaken = catchThrowable(() -> managed.restoreFromFile(redis, ManagedDatabase.Engine.REDIS,
                "default", password, "0", failing, null));
            System.out.println("BK2B: a sealed RDB failing at its tag: " + untaken);
            assertThat(RestoreFailure.wordsOf(untaken)).as("step 7: Redis keeps its data").isNotNull()
                .satisfies(words -> assertThat(words.key()).isEqualTo("database_restore_redis_not_taken"));
            assertThat(List.of(redisCli(docker, redis, password, "GET", "k"), listing(docker, redis, "/data"),
                    exec(docker, redis, "find", "/tmp", "-name", "*.rdb"),
                    redisCli(docker, redis, password, "CONFIG", "GET", "save")))
                .as("step 7: THE ASSERTION, its value, only its data file, no RDB in /tmp, autosave as it was")
                .containsExactly("after", "dump.rdb", "", "save\n" + REDIS_DEFAULT_SAVE);

            // 8. The intact RDB restores: the value of the backup, the data it had removed, autosave on again.
            managed.restoreFromFile(redis, ManagedDatabase.Engine.REDIS, "default", password, "0", sealed, null);
            assertThat(List.of(redisCli(docker, redis, password, "GET", "k"), listing(docker, redis, "/data"),
                    redisCli(docker, redis, password, "CONFIG", "GET", "save")))
                .as("step 8: the backup's value, one data file, autosave as the start makes it")
                .containsExactly("before", "dump.rdb", "save\n" + REDIS_DEFAULT_SAVE);

            // 9. A data file an earlier restore kept aside refuses the next one: nothing is touched.
            exec(docker, redis, "touch", "/data/" + ManagedDatabase.RDB_ASIDE);
            Throwable aside = catchThrowable(() -> managed.restoreFromFile(redis, ManagedDatabase.Engine.REDIS,
                "default", password, "0", sealed, null));
            assertThat(RestoreFailure.wordsOf(aside)).as("step 9: refused naming the file").isNotNull()
                .satisfies(words -> assertThat(words.key()).isEqualTo("database_restore_redis_aside_remains"));
            assertThat(listing(docker, redis, "/data")).as("step 9: nothing changed")
                .isEqualTo("dump.rdb\n" + ManagedDatabase.RDB_ASIDE);
            exec(docker, redis, "rm", "/data/" + ManagedDatabase.RDB_ASIDE);

            // 10. An RDB Redis cannot load: it does not start, and the failure names the data it kept aside.
            byte[] broken = "REDIS0011 not an rdb past its magic".getBytes(StandardCharsets.US_ASCII);
            Throwable unstarted = catchThrowable(() -> managed.restoreFromFile(redis, ManagedDatabase.Engine.REDIS,
                "default", password, "0", DumpSource.held(broken), null));
            System.out.println("BK2B: an RDB Redis cannot load: " + unstarted);
            assertThat(RestoreFailure.wordsOf(unstarted)).as("step 10: the data it had is named").isNotNull()
                .satisfies(words -> assertThat(words.key()).isEqualTo("database_restore_redis_kept_aside"));
            assertThat(new String(docker.readArchiveFile(redis, "/data/" + ManagedDatabase.RDB_ASIDE, 64L << 20,
                    in -> in.readAllBytes()), StandardCharsets.ISO_8859_1))
                .as("step 10: THE ASSERTION, the data it had is in the volume under the named file")
                .isEqualTo(new String(rdb, StandardCharsets.ISO_8859_1));
        } finally {
            FileTrees.deleteQuietly(work);
            FileTrees.deleteQuietly(staging);
            try {
                databases.destroy(pgName, true);
            } catch (IOException | RuntimeException alreadyGone) {
                System.out.println("=== cleanup: database " + pgName + " -> " + alreadyGone.getMessage());
            }
            try {
                docker.removeContainer(redis, true);
                docker.removeVolume(volume, true);
            } catch (IOException | RuntimeException alreadyGone) {
                System.out.println("=== cleanup: " + redis + " -> " + alreadyGone.getMessage());
            }
        }
    }

    private static long dumpsOf(int databaseId) {
        return Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).count();
    }

    /** Runs one statement in the database's PostgreSQL as its own user and returns what it printed, tuples only. */
    private static String psql(DockerClient docker, String handle, String password, String sql) throws IOException {
        DockerClient.ExecResult result = docker.exec(handle, List.of(
            "psql", "-U", "appuser", "-d", "appdb", "-v", "ON_ERROR_STOP=1", "-tAc", sql),
            List.of("PGPASSWORD=" + password), DockerClient.LONG_OP_TIMEOUT_MS);
        assertThat(result.exitCode()).withFailMessage("psql failed: %s", result.stderr()).isZero();
        return result.stdout().trim();
    }

    /** Runs redis-cli with the password and returns its trimmed answer; an error answer fails the step. */
    private static String redisCli(DockerClient docker, String handle, String password, String... command)
            throws IOException {
        List<String> full = new java.util.ArrayList<>(List.of("redis-cli", "--no-auth-warning"));
        full.addAll(List.of(command));
        DockerClient.ExecResult result = docker.exec(handle, full, List.of("REDISCLI_AUTH=" + password));
        assertThat(result.stdout()).withFailMessage("redis-cli refused: %s", result.stdout())
            .doesNotContain("NOAUTH").doesNotStartWith("ERR");
        return result.stdout().trim();
    }

    /** @return the names in a container's directory, sorted, one per line */
    private static String listing(DockerClient docker, String handle, String directory) throws IOException {
        return exec(docker, handle, "sh", "-c", "ls -A \"$1\" | sort", "listing", directory);
    }

    private static String exec(DockerClient docker, String handle, String... command) throws IOException {
        DockerClient.ExecResult result = docker.exec(handle, List.of(command));
        assertThat(result.exitCode()).withFailMessage("%s failed: %s", List.of(command), result.stderr()).isZero();
        return result.stdout().trim();
    }
}
