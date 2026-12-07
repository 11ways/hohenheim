package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.DatabaseWrites;
import be.elevenways.hohenheim.server.database.DumpSource;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveBtrfsRoot;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A PostgreSQL database runs the major version it was made with, on a real engine: a new one runs PostgreSQL 19 with
 * the vector and pg_trgm extensions its own user can use, dedicated and on a shared server, through a recreate, a
 * backup and a restore; one stored before images were stored keeps running 17 on its own files, and one stored before
 * extensions were stored is never given one at its deploys.
 *
 * AIDEV-NOTE: the engines run on the live ssh lane's host (daystrom), enrolled as a Docker-over-ssh server, with a
 * volume root of the class's own on its btrfs filesystem (LiveBtrfsRoot): a persistent database keeps its data in a
 * Hohenheim folder, which needs a quota-capable root that the controller may write as root. darkshire's own is ext4
 * under a user without sudo, so it ran only the ephemeral journey (2026-12-07).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real remote Docker host with btrfs; runs via `zenit-dev test --all`
class PostgresMajorLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Unique per live class: the authorized_keys sweep is keyed on this name. */
    private static final String HOST = "pg19-major";
    private static final String OLD_IMAGE = "postgres:17-alpine";
    private static final String PASSWORD = "secret123-major";
    private static final String TENANT_PASSWORD = "secret123-tenant";
    private static final String NEAREST = "SELECT id FROM points ORDER BY v <-> '[3,1,1]' LIMIT 1";
    /** QuirkyQuarters' first migration, exactly. */
    private static final String QQ_TRGM = "CREATE EXTENSION IF NOT EXISTS pg_trgm";
    private static final String TRIGRAMS = "CREATE TABLE words (w text); INSERT INTO words VALUES ('hohenheim'),"
        + " ('hohenhein'), ('kumulus'); CREATE INDEX ON words USING gin (w gin_trgm_ops);"
        + " CREATE INDEX ON words USING gist (w gist_trgm_ops);";
    private static final String SIMILAR = "SELECT string_agg(w, ' ' ORDER BY w) FROM words WHERE w % 'hohenheim'"
        + " AND similarity(w, 'hohenheim') > 0.5";

    private static Boolean savedNftables;
    private static LiveIncusHost remote;
    private static LiveBtrfsRoot volumes;
    private static String savedVolumeRoot;
    private static int hostId;
    private static DockerClient docker;

    @BeforeAll
    static void boot() throws Exception {
        HohenheimEndpoints.init();
        remote = LiveIncusHost.requireSshLane();
        // The engines are isolated in the live host's own kernel through its ssh lane, never in a netns here.
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        volumes = LiveBtrfsRoot.carve(remote.shell(), remote.trustTarget());
        savedVolumeRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, volumes.root());
        Db.run(APP.database(), () -> {
            HostFixtures.admitLocal();
            remote.enrollDockerThroughProduct(HOST);
            hostId = Models.get(HostModel.class).findByName(HOST).get(HostModel.ID);
        });
        docker = new HostService().clientFor(hostId);
    }

    @AfterAll
    static void tearDown() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        if (volumes != null) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedVolumeRoot);
            volumes.close();
        }
        if (remote != null) {
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        }
    }

    /**
     * The cycle a host without a quota-capable volume root runs: ephemeral databases, whose data directory is a tmpfs
     * mounted where the image's major keeps its data.
     */
    @Test
    void anEphemeralDatabaseRunsNineteenWithVectorWhereItsDataIs() throws Exception {
        LiveLane.requireImage(docker, OLD_IMAGE);
        LiveLane.requireImage(docker, ManagedDatabase.Engine.POSTGRES.createdImage(null));

        DatabaseService service = new DatabaseService();
        String tag = Long.toString(System.nanoTime(), 36);
        String old = "pg19eold" + tag;
        String fresh = "pg19enew" + tag;
        String server = HOST;
        Path work = Files.createTempDirectory("postgres-major-ephemeral");
        try (DumpTargetFixture target = DumpTargetFixture.install("postgres-major-ephemeral")) {
            // 1. A new database names no image: it stores the default and runs 19, its data directory inside the
            //    tmpfs and no volume of the daemon's beside it.
            service.create(fresh, ManagedDatabase.Engine.POSTGRES, null, "appuser", PASSWORD, "appdb", true,
                server, ResourceLimits.none(), DatabaseModel.PLACEMENT_DEDICATED);
            Row freshRow = Models.get(DatabaseModel.class).findByName(fresh);
            assertThat(List.<Object>of(String.valueOf((Object) freshRow.get(DatabaseModel.IMAGE)),
                    major(docker, fresh, "appuser", "appdb", PASSWORD),
                    psql(docker, fresh, "appuser", "appdb", PASSWORD, "SHOW data_directory"),
                    tmpfsOf(docker, EngineHandles.of(fresh)), volumeMounts(docker, EngineHandles.of(fresh))))
                .as("step 1: THE ASSERTION, 19 from the stored default, its files in the tmpfs, no daemon volume")
                .containsExactly("pgvector/pgvector:pg19", 19, "/var/lib/postgresql/19/docker",
                    List.of("/var/lib/postgresql"), List.of());

            // 2. Its own user owns both extensions and uses them: a nearest neighbour, and QuirkyQuarters' own
            //    statement, a notice, then a trigram index and a similarity search.
            psql(docker, fresh, "appuser", "appdb", PASSWORD, "CREATE TABLE points (id integer, v vector(3));"
                + " INSERT INTO points VALUES (1, '[1,2,3]'), (2, '[3,2,1]');"
                + " CREATE INDEX ON points USING hnsw (v vector_l2_ops);");
            psql(docker, fresh, "appuser", "appdb", PASSWORD, QQ_TRGM + "; " + TRIGRAMS);
            assertThat(List.of(psql(docker, fresh, "appuser", "appdb", PASSWORD, NEAREST),
                    extensionOwner(docker, fresh, "appuser", "appdb", PASSWORD, "vector"),
                    extensionOwner(docker, fresh, "appuser", "appdb", PASSWORD, "pg_trgm"),
                    psql(docker, fresh, "appuser", "appdb", PASSWORD, SIMILAR)))
                .as("step 2: THE ASSERTION, the nearest neighbour, both extensions the database user's, the similar"
                    + " words")
                .containsExactly("2", "appuser", "appuser", "hohenheim hohenhein");

            // 2b. A tenant beside it, made by the shared servers' own script: its own login, never a superuser. The
            //     extension is made by the server's root, which owns it; the tenant uses it, and a dump made
            //     elsewhere that drops, creates and comments on it loads as the tenant through the product's load.
            ManagedDatabase.Engine postgres = ManagedDatabase.Engine.POSTGRES;
            DockerClient.ExecResult made = docker.exec(EngineHandles.of(fresh),
                postgres.createLogicalCommand("appuser", "tenantdb", "tenantuser", postgres.newDatabaseExtensions()),
                postgres.logicalEnv(PASSWORD, TENANT_PASSWORD), DockerClient.LONG_OP_TIMEOUT_MS);
            assertThat(made.exitCode()).withFailMessage("tenant create failed: %s", made.stderr()).isZero();
            Path elsewhere = work.resolve("elsewhere.sql");
            Files.writeString(elsewhere, "DROP EXTENSION IF EXISTS vector;\n"
                + "CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;\n"
                + "COMMENT ON EXTENSION vector IS 'vector data type and ivfflat and hnsw access methods';\n"
                + "CREATE TABLE elsewhere (id integer, v vector(3));\n"
                + "INSERT INTO elsewhere VALUES (1, '[1,2,3]'), (2, '[3,2,1]');\n"
                + "CREATE INDEX ON elsewhere USING hnsw (v vector_l2_ops);\n");
            new ManagedDatabase(docker).restoreFromFile(EngineHandles.of(fresh), postgres, "tenantuser",
                TENANT_PASSWORD, "tenantdb", DumpSource.file(elsewhere), null);
            psql(docker, fresh, "tenantuser", "tenantdb", TENANT_PASSWORD, QQ_TRGM + "; " + TRIGRAMS);
            assertThat(List.of(
                    psql(docker, fresh, "tenantuser", "tenantdb", TENANT_PASSWORD,
                        "SELECT rolsuper FROM pg_roles WHERE rolname = current_user"),
                    extensionOwner(docker, fresh, "tenantuser", "tenantdb", TENANT_PASSWORD, "vector"),
                    extensionOwner(docker, fresh, "tenantuser", "tenantdb", TENANT_PASSWORD, "pg_trgm"),
                    psql(docker, fresh, "tenantuser", "tenantdb", TENANT_PASSWORD,
                        "SELECT id FROM elsewhere ORDER BY v <-> '[3,1,1]' LIMIT 1"),
                    psql(docker, fresh, "tenantuser", "tenantdb", TENANT_PASSWORD, SIMILAR)))
                .as("step 2b: THE ASSERTION, no superuser, the root's extensions, the dump loaded and searched,"
                    + " QuirkyQuarters' statement a notice and its trigram index made")
                .containsExactly("f", "appuser", "appuser", "2", "hohenheim hohenhein");

            // 3. Backed up without vector but with pg_trgm's own create, the rows moved on, restored in place: the
            //    vector rows and the trigram search are back.
            Row dump = DatabaseBackups.backUp(service, fresh);
            String dumped = DumpTargetFixture.restoredText(dump);
            assertThat(List.of(dumped.contains("EXTENSION IF NOT EXISTS vector"),
                    dumped.contains("CREATE EXTENSION IF NOT EXISTS pg_trgm")))
                .as("step 3: the dump leaves vector out and keeps pg_trgm's create").containsExactly(false, true);
            psql(docker, fresh, "appuser", "appdb", PASSWORD, "DELETE FROM points WHERE id = 2;");
            DatabaseRestores.restoreInPlace(service, dump.get(DatabaseDumpModel.ID));
            assertThat(List.of(psql(docker, fresh, "appuser", "appdb", PASSWORD, NEAREST),
                    psql(docker, fresh, "appuser", "appdb", PASSWORD, SIMILAR)))
                .as("step 3: THE ASSERTION, restored").containsExactly("2", "hohenheim hohenhein");

            // 4. A database made on 17 by name gets pg_trgm, which that image offers, and not vector, which it does
            //    not. As one stored before 2026-12-07 is, its row naming no image and no extensions and its database
            //    without pg_trgm: made again by its deploy, it still runs 17 in 17's data directory, is given no
            //    extension, and a dump of it loads into the 19 one.
            service.create(old, ManagedDatabase.Engine.POSTGRES, OLD_IMAGE, "appuser", PASSWORD, "appdb", true,
                server, ResourceLimits.none(), DatabaseModel.PLACEMENT_DEDICATED);
            assertThat(extensions(docker, old, PASSWORD)).as("step 4: THE ASSERTION, made where its image offers it")
                .isEqualTo("pg_trgm");
            psql(docker, old, "appuser", "appdb", PASSWORD, "DROP EXTENSION pg_trgm;");
            Row oldRow = Models.get(DatabaseModel.class).findByName(old);
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(oldRow.get(DatabaseModel.ID)))
                .assign(DatabaseModel.IMAGE, null).assign(DatabaseModel.EXTENSIONS, null).bypassBehaviours()
                .updateAll();
            oldRow = Models.get(DatabaseModel.class).findByName(old);
            DatabaseInstances.deploy(oldRow, ResourceLimits.none());
            psql(docker, old, "appuser", "appdb", PASSWORD,
                "CREATE TABLE kept (x integer); INSERT INTO kept VALUES (17);");
            assertThat(List.<Object>of(major(docker, old, "appuser", "appdb", PASSWORD),
                    psql(docker, old, "appuser", "appdb", PASSWORD, "SHOW data_directory"),
                    tmpfsOf(docker, EngineHandles.of(old)), extensions(docker, old, PASSWORD)))
                .as("step 4: THE ASSERTION, the old row still runs 17 where 17 keeps its data, given no extension")
                .containsExactly(17, "/var/lib/postgresql/data", List.of("/var/lib/postgresql/data"), "");
            Path oldDump = work.resolve("old.sql");
            Files.writeString(oldDump, DumpTargetFixture.restoredText(DatabaseBackups.backUp(service, old)));
            service.restoreFromFile(fresh, oldDump);
            assertThat(psql(docker, fresh, "appuser", "appdb", PASSWORD, "SELECT x FROM kept"))
                .as("step 4: THE ASSERTION, 17's rows in 19").isEqualTo("17");

            // 5. Deleted: no record and no engine instance stays.
            for (String each : List.of(fresh, old)) {
                int id = Models.get(DatabaseModel.class).findByName(each).get(DatabaseModel.ID);
                service.destroy(each, true);
                assertThat(List.of(Models.get(DatabaseModel.class).findByName(each) == null,
                        DatabaseInstances.owned(id) == null))
                    .as("step 5: " + each + " is gone with its engine").containsExactly(true, true);
            }
        } finally {
            for (String each : List.of(fresh, old)) {
                try {
                    if (Models.get(DatabaseModel.class).findByName(each) != null) {
                        service.destroy(each, true);
                    }
                } catch (IOException | RuntimeException ignored) {
                    // best effort
                }
            }
            FileTrees.deleteQuietly(work);
        }
    }

    /** The same life on persistent folders, which needs a quota-capable volume root. */
    @Test
    void aPersistentDatabaseKeepsItsMajorAndItsRows() throws Exception {
        String newImage = ManagedDatabase.Engine.POSTGRES.createdImage(null);
        LiveLane.requireImage(docker, OLD_IMAGE);
        LiveLane.requireImage(docker, newImage);

        DatabaseService service = new DatabaseService();
        String tag = Long.toString(System.nanoTime(), 36);
        String old = "pg19old" + tag;
        String fresh = "pg19new" + tag;
        String copy = fresh + "-copy";
        String oldCopy = old + "-copy";
        String server = HOST;
        Path work = Files.createTempDirectory("postgres-major-live");
        try (DumpTargetFixture target = DumpTargetFixture.install("postgres-major-live")) {
            // 1. A database as one stored before 2026-12-07 is: made on 17, its row naming no image and no extensions
            //    and its database without pg_trgm. It resolves to 17 and its data folder is 17's.
            service.create(old, ManagedDatabase.Engine.POSTGRES, OLD_IMAGE, "appuser", PASSWORD, "appdb", false,
                server, ResourceLimits.none(), DatabaseModel.PLACEMENT_DEDICATED);
            Row oldRow = Models.get(DatabaseModel.class).findByName(old);
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(oldRow.get(DatabaseModel.ID)))
                .assign(DatabaseModel.IMAGE, null).assign(DatabaseModel.EXTENSIONS, null).bypassBehaviours()
                .updateAll();
            psql(docker, old, "appuser", "appdb", PASSWORD,
                "DROP EXTENSION pg_trgm; CREATE TABLE kept (x integer); INSERT INTO kept VALUES (17);");
            oldRow = Models.get(DatabaseModel.class).findByName(old);
            assertThat(List.of(EngineHost.dedicated(oldRow).resolvedImage(), dataFolderOf(oldRow)))
                .as("step 1: a row naming no image runs 17 on 17's folder")
                .containsExactly(OLD_IMAGE, "/var/lib/postgresql/data");

            // 2. A new database names no image: it stores the default, runs 19 on 19's folder, and its own user has
            //    the vector extension, owns it and uses it.
            service.create(fresh, ManagedDatabase.Engine.POSTGRES, null, "appuser", PASSWORD, "appdb", false,
                server, ResourceLimits.none(), DatabaseModel.PLACEMENT_DEDICATED);
            Row freshRow = Models.get(DatabaseModel.class).findByName(fresh);
            assertThat(List.<Object>of(String.valueOf((Object) freshRow.get(DatabaseModel.IMAGE)),
                    dataFolderOf(freshRow),
                    major(docker, fresh, "appuser", "appdb", PASSWORD)))
                .as("step 2: THE ASSERTION, the default stored, 19 on 19's folder")
                .containsExactly("pgvector/pgvector:pg19", "/var/lib/postgresql", 19);
            psql(docker, fresh, "appuser", "appdb", PASSWORD, "CREATE TABLE points (id integer, v vector(3));"
                + " INSERT INTO points VALUES (1, '[1,2,3]'), (2, '[3,2,1]');"
                + " CREATE INDEX ON points USING hnsw (v vector_l2_ops);");
            assertThat(List.of(psql(docker, fresh, "appuser", "appdb", PASSWORD, NEAREST),
                    extensionOwner(docker, fresh, "appuser", "appdb", PASSWORD, "vector")))
                .as("step 2: the nearest neighbour, and the extension is the database user's")
                .containsExactly("2", "appuser");

            // 3. Both made again by their deploy, as a resize or a recovery does: the new one keeps its rows and
            //    leaves no volume of the daemon's; the old one still runs 17 with its rows and still names no image.
            for (String each : List.of(fresh, old)) {
                Row row = Models.get(DatabaseModel.class).findByName(each);
                DatabaseInstances.deploy(row, ResourceLimits.of(row.get(DatabaseModel.MEMORY_LIMIT_MB),
                    row.get(DatabaseModel.CPU_LIMIT)));
            }
            assertThat(List.<Object>of(psql(docker, fresh, "appuser", "appdb", PASSWORD, NEAREST),
                    volumeMounts(docker, EngineHandles.of(fresh))))
                .as("step 3: THE ASSERTION, the rows survive the recreate on the folder, no daemon volume")
                .containsExactly("2", List.of());
            assertThat(List.<Object>of(major(docker, old, "appuser", "appdb", PASSWORD),
                    psql(docker, old, "appuser", "appdb", PASSWORD, "SELECT x FROM kept"),
                    String.valueOf((Object) Models.get(DatabaseModel.class).findByName(old).get(DatabaseModel.IMAGE)),
                    extensions(docker, old, PASSWORD)))
                .as("step 3: THE ASSERTION, the old database still runs 17 with its rows, naming no image, given no"
                    + " extension")
                .containsExactly(17, "17", "null", "");

            // 4. Backed up and restored into a new database: the same image, the vector rows, the extension there.
            Row dump = DatabaseBackups.backUp(service, fresh);
            assertThat(DumpTargetFixture.restoredText(dump)).as("step 4: the dump leaves vector out")
                .doesNotContain("EXTENSION IF NOT EXISTS vector");
            Row created = DatabaseRestores.restoreToNew(service, dump.get(DatabaseDumpModel.ID), copy).record();
            String copyPassword = Models.get(DatabaseModel.class).findByName(copy).get(DatabaseModel.DB_PASSWORD);
            assertThat(List.of(String.valueOf((Object) created.get(DatabaseModel.IMAGE)),
                    psql(docker, copy, "appuser", "appdb", copyPassword, NEAREST)))
                .as("step 4: THE ASSERTION, the copy runs the same image and answers the same neighbour")
                .containsExactly("pgvector/pgvector:pg19", "2");

            // 5. A dump of the 17 database loads into the 19 one; the same dump as one stored before dumps named
            //    their image, restored into a new database, runs 17 again.
            Row oldDumpRow = DatabaseBackups.backUp(service, old);
            Path oldDump = work.resolve("old.sql");
            Files.writeString(oldDump, DumpTargetFixture.restoredText(oldDumpRow));
            service.restoreFromFile(fresh, oldDump);
            assertThat(psql(docker, fresh, "appuser", "appdb", PASSWORD, "SELECT x FROM kept"))
                .as("step 5: THE ASSERTION, 17's rows in 19").isEqualTo("17");
            Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.ID.eq(oldDumpRow.get(DatabaseDumpModel.ID)))
                .assign(DatabaseDumpModel.IMAGE, null).bypassBehaviours().updateAll();
            Row oldCreated = DatabaseRestores.restoreToNew(service, oldDumpRow.get(DatabaseDumpModel.ID), oldCopy)
                .record();
            String oldCopyPassword = Models.get(DatabaseModel.class).findByName(oldCopy)
                .get(DatabaseModel.DB_PASSWORD);
            assertThat(List.<Object>of(String.valueOf((Object) oldCreated.get(DatabaseModel.IMAGE)),
                    major(docker, oldCopy, "appuser", "appdb", oldCopyPassword),
                    psql(docker, oldCopy, "appuser", "appdb", oldCopyPassword, "SELECT x FROM kept")))
                .as("step 5: THE ASSERTION, a dump naming no image restores into 17, never 19")
                .containsExactly(OLD_IMAGE, 17, "17");

            // 6. Deleted with their data: no record and no engine instance stays.
            for (String each : List.of(copy, oldCopy, fresh, old)) {
                int id = Models.get(DatabaseModel.class).findByName(each).get(DatabaseModel.ID);
                service.destroy(each, true);
                assertThat(List.of(Models.get(DatabaseModel.class).findByName(each) == null,
                        DatabaseInstances.owned(id) == null))
                    .as("step 6: " + each + " is gone, with its own engine").containsExactly(true, true);
            }
        } finally {
            destroyQuietly(service, List.of(copy, oldCopy, fresh, old), List.of());
            FileTrees.deleteQuietly(work);
        }
    }

    /**
     * Two shared servers of one kind and version on one host, each made by name and each holding a database: each
     * database is reached, backed up and deleted without touching the other; on PostgreSQL the server's root owns the
     * extension, the tenant is no superuser and a dump made elsewhere loads as the tenant. A shared server keeps its data
     * in a folder, so a host without a quota-capable volume root skips this, never passes it.
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ManagedDatabase.Engine.class, names = {"POSTGRES", "MYSQL"})
    void twoSharedServersOfOneVersionKeepTheirDatabasesApart(ManagedDatabase.Engine kind) throws Exception {
        LiveLane.requireImage(docker, kind.createdImage(null));

        DatabaseService service = new DatabaseService();
        String tag = Long.toString(System.nanoTime(), 36);
        String server = HOST;
        List<Integer> engines = new ArrayList<>();
        List<String> databases = new ArrayList<>();
        List<String> users = new ArrayList<>();
        List<String> passwords = new ArrayList<>();
        Path work = Files.createTempDirectory("shared-servers-live");
        try (DumpTargetFixture target = DumpTargetFixture.install("shared-servers-live")) {
            // 1. Two servers of the kind's created image, made by name, for administrators only (so no other
            //    database naming none lands on them), and a database on each, naming its server.
            for (int i = 0; i < 2; i++) {
                engines.add((Integer) DatabaseWrites.createEngine(Map.of(
                    DatabaseEngineModel.NAME.getName(), kind.token() + "twin" + i + "-" + tag,
                    DatabaseEngineModel.ENGINE.getName(), kind.token(),
                    DatabaseEngineModel.HOST_ID.getName(), hostId,
                    DatabaseEngineModel.MEMORY_LIMIT_MB.getName(), 512,
                    DatabaseEngineModel.FOR_EVERYONE.getName(), false)));
                databases.add("twin" + i + tag);
                users.add("twinu" + i + tag);
                passwords.add("secret123-twin" + i + "-" + tag);
                service.provisionInserted(service.insertRecord(databases.get(i), kind, null, users.get(i),
                    passwords.get(i), users.get(i), false, server, ResourceLimits.none(),
                    DatabaseModel.STATUS_PROVISIONING, DatabaseModel.PLACEMENT_SHARED, engines.get(i)));
                sql(docker, kind, databases.get(i), users.get(i), passwords.get(i),
                    "CREATE TABLE only" + i + " (x integer); INSERT INTO only" + i + " VALUES (" + (i + 10) + ");");
            }
            List<Object> images = new ArrayList<>();
            List<Object> bound = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                images.add(EngineHost.ofEngine(Models.get(DatabaseEngineModel.class).findById(engines.get(i)))
                    .resolvedImage());
                bound.add(Models.get(DatabaseModel.class).findByName(databases.get(i)).get(DatabaseModel.ENGINE_ID));
            }
            assertThat(List.of(images, bound, List.of(sql(docker, kind, databases.get(0), users.get(0),
                    passwords.get(0), "SELECT x FROM only0"), sql(docker, kind, databases.get(1), users.get(1),
                    passwords.get(1), "SELECT x FROM only1"))))
                .as("step 1: THE ASSERTION, one image twice, each database on the server it named, each reached")
                .containsExactly(List.of(kind.createdImage(null), kind.createdImage(null)), List.copyOf(engines),
                    List.of("10", "11"));

            // 2. Each backup holds its own database and not the other's.
            for (int i = 0; i < 2; i++) {
                String text = DumpTargetFixture.restoredText(DatabaseBackups.backUp(service, databases.get(i)));
                assertThat(List.of(text.contains("only" + i), text.contains("only" + (1 - i))))
                    .as("step 2: THE ASSERTION, " + databases.get(i) + "'s backup is its own")
                    .containsExactly(true, false);
            }

            // 3. PostgreSQL: the server's root owns the extension, the tenant is no superuser, and a dump made
            //    elsewhere that drops, creates and comments on it loads as the tenant.
            if (kind == ManagedDatabase.Engine.POSTGRES) {
                Path elsewhere = work.resolve("elsewhere.sql");
                Files.writeString(elsewhere, "DROP EXTENSION IF EXISTS vector;\n"
                    + "CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;\n"
                    + "COMMENT ON EXTENSION vector IS 'vector data type and ivfflat and hnsw access methods';\n"
                    + "CREATE TABLE points (id integer, v vector(3));\n"
                    + "INSERT INTO points VALUES (1, '[1,2,3]'), (2, '[3,2,1]');\n");
                service.restoreFromFile(databases.get(0), elsewhere);
                sql(docker, kind, databases.get(0), users.get(0), passwords.get(0), QQ_TRGM + "; " + TRIGRAMS);
                assertThat(List.of(sql(docker, kind, databases.get(0), users.get(0), passwords.get(0), NEAREST),
                        extensionOwner(docker, databases.get(0), users.get(0), users.get(0), passwords.get(0),
                            "vector"),
                        extensionOwner(docker, databases.get(0), users.get(0), users.get(0), passwords.get(0),
                            "pg_trgm"),
                        sql(docker, kind, databases.get(0), users.get(0), passwords.get(0), SIMILAR),
                        sql(docker, kind, databases.get(0), users.get(0), passwords.get(0),
                            "SELECT rolsuper FROM pg_roles WHERE rolname = current_user")))
                    .as("step 3: THE ASSERTION, the dump loaded and searched, the root's extensions, QuirkyQuarters'"
                        + " statement a notice and its trigram index made, no superuser")
                    .containsExactly("2", "root", "root", "hohenheim hohenhein", "f");
            }

            // 4. The first deleted with its data: the second still answers, both servers stay.
            service.destroy(databases.get(0), true);
            assertThat(List.of(Models.get(DatabaseModel.class).findByName(databases.get(0)) == null,
                    sql(docker, kind, databases.get(1), users.get(1), passwords.get(1), "SELECT x FROM only1"),
                    Models.get(DatabaseEngineModel.class).findById(engines.get(0)) != null,
                    Models.get(DatabaseEngineModel.class).findById(engines.get(1)) != null))
                .as("step 4: THE ASSERTION, the other database untouched, both servers kept")
                .containsExactly(true, "11", true, true);
            service.destroy(databases.get(1), true);
        } finally {
            destroyQuietly(service, databases, engines);
            FileTrees.deleteQuietly(work);
        }
    }

    /** Removes what a test made, its databases before its servers, as far as it still stands. */
    private static void destroyQuietly(DatabaseService service, List<String> databases, List<Integer> engines) {
        for (String each : databases) {
            try {
                if (Models.get(DatabaseModel.class).findByName(each) != null) {
                    service.destroy(each, true);
                }
            } catch (IOException | RuntimeException ignored) {
                // best effort
            }
        }
        for (int engineId : engines) {
            try {
                DatabaseEngines.destroy(engineId, true);
            } catch (IOException | RuntimeException ignored) {
                // best effort
            }
        }
    }

    /** @return the trimmed output of a statement run as the database's own user over TCP, as an app connects */
    private static String sql(DockerClient docker, ManagedDatabase.Engine kind, String database, String user,
                              String password, String statement) throws IOException {
        if (kind == ManagedDatabase.Engine.POSTGRES) {
            return psql(docker, database, user, user, password, statement);
        }
        DockerClient.ExecResult result = docker.exec(EngineHandles.of(database),
            List.of("mysql", "-h", "127.0.0.1", "-u", user, "-N", "-B", "-D", user, "-e", statement),
            List.of("MYSQL_PWD=" + password));
        assertThat(result.exitCode()).withFailMessage("mysql failed: %s", result.stderr()).isZero();
        return result.stdout().trim();
    }

    /** @return the container path the database's engine mounts its data folder at */
    private static String dataFolderOf(Row database) {
        Row instance = DatabaseInstances.owned(database.get(DatabaseModel.ID));
        assertThat(instance).as("the database owns an engine instance").isNotNull();
        return InstanceVolumes.declaredPaths(instance.get(InstanceModel.ID))
            .get(DatabaseContainerKind.DATA_FOLDER);
    }

    /** @return the server's major version */
    private static int major(DockerClient docker, String database, String user, String db, String password)
            throws IOException {
        return Integer.parseInt(psql(docker, database, user, db, password, "SHOW server_version_num")) / 10_000;
    }

    /** @return the role owning the extension in the database */
    private static String extensionOwner(DockerClient docker, String database, String user, String db,
                                         String password, String extension) throws IOException {
        return psql(docker, database, user, db, password,
            "SELECT extowner::regrole FROM pg_extension WHERE extname = '" + extension + "'");
    }

    /** @return the extensions of a dedicated database's own database, plpgsql aside, by name */
    private static String extensions(DockerClient docker, String database, String password) throws IOException {
        return psql(docker, database, "appuser", "appdb", password,
            "SELECT coalesce(string_agg(extname, ' ' ORDER BY extname), '') FROM pg_extension"
                + " WHERE extname <> 'plpgsql'");
    }

    /** @return the destinations of the container's mounts that are the daemon's volumes */
    private static List<String> volumeMounts(DockerClient docker, String handle) throws IOException {
        List<String> volumes = new ArrayList<>();
        if (docker.inspectContainer(handle).get("Mounts") instanceof List<?> listed) {
            for (Object each : listed) {
                if (each instanceof Map<?, ?> mount && "volume".equals(mount.get("Type"))) {
                    volumes.add(String.valueOf(mount.get("Destination")));
                }
            }
        }
        return volumes;
    }

    /** @return the trimmed tuples-only output of statements run as {@code user} over TCP, as an app connects */
    private static String psql(DockerClient docker, String database, String user, String db, String password,
                               String sql) throws IOException {
        DockerClient.ExecResult result = docker.exec(EngineHandles.of(database),
            List.of("psql", "-h", "127.0.0.1", "-U", user, "-d", db, "-v", "ON_ERROR_STOP=1", "-tAc", sql),
            List.of("PGPASSWORD=" + password));
        assertThat(result.exitCode()).withFailMessage("psql failed: %s", result.stderr()).isZero();
        return result.stdout().trim();
    }

    /** @return the targets of the tmpfs mounts the container was made with */
    private static List<String> tmpfsOf(DockerClient docker, String handle) throws IOException {
        List<String> mounts = new ArrayList<>();
        if (docker.inspectContainer(handle).get("HostConfig") instanceof Map<?, ?> host
                && host.get("Mounts") instanceof List<?> listed) {
            for (Object each : listed) {
                if (each instanceof Map<?, ?> mount && "tmpfs".equals(mount.get("Type"))) {
                    mounts.add(String.valueOf(mount.get("Target")));
                }
            }
        }
        return mounts;
    }
}
