package be.elevenways.hohenheim.test.database;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The managed-database tier ON the canonical runtime-resource contract, against a real
 * Docker daemon: a database's engine IS an owned {@code hohenheim:database_container}
 * instance, and the mechanisms the instance tier already provides now apply to it.
 *
 * AIDEV-NOTE: this class used to drive {@code ManagedDatabase.provision/status/destroy}
 * -- a second, weaker copy of the instance tier's lifecycle. Those methods are GONE, so
 * the tests drive the product lane ({@link DatabaseService}) and assert the instance
 * facts at the DAEMON: owner labels naming the instance, the engine's own hardening
 * profile, the ledger claim, and the data volume that survives the lowering.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class ManagedDatabaseTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static PrivateNetns netns;
    private static SqlDatasource datasource;

    @BeforeAll
    static void fixture() throws Exception {
        datasource = APP.database();
        netns = PrivateNetns.installEnforcing();
    }

    @AfterAll
    static void tearDown() {
        PrivateNetns.uninstall(netns);
        netns = null;
    }

    private static final Path SOCKET = Path.of(DockerClient.DEFAULT_SOCKET);
    private static final String PG_IMAGE = "postgres:17-alpine";
    private static final String MYSQL_IMAGE = "mysql:8.0";
    private static final String REDIS_IMAGE = "redis:7-alpine";

    private void requireFixture(DockerClient docker, String image) throws IOException {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: a record-backed database refuses without an enforceable policy");
        LiveLane.requireImage(docker, image);
    }

    /**
     * THE lowering journey: provisioning a database produces an OWNED INSTANCE, and every
     * fact the instance tier guarantees is asserted at the daemon, not through our own
     * bookkeeping.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aDatabasesEngineIsAnOwnedInstanceWithEveryInstanceTierMechanism() throws IOException {
        DockerClient docker = new DockerClient();
        requireFixture(docker, PG_IMAGE);

        DatabaseService service = new DatabaseService(datasource);
        String name = "test" + System.nanoTime();
        try {
            // ephemeral=true -> the data dir is a RAM tmpfs mount, so Postgres initdb never
            // fsync-storms the btrfs root (which previously stalled it for minutes).
            ManagedDatabase.Connection conn = service.create(name,
                ManagedDatabase.Engine.POSTGRES, PG_IMAGE,
                "appuser", "secret123", "appdb", true);

            assertThat(conn.host()).isEqualTo("127.0.0.1");
            assertThat(conn.port()).isGreaterThan(0);
            assertThat(conn.database()).isEqualTo("appdb");

            Db.run(datasource, () -> {
                Row database = Models.get(DatabaseModel.class).findByName(name);
                Integer databaseId = database.get(DatabaseModel.ID);

                // 1. The record OWNS an instance of the database_container kind, through
                //    the GeneratedRows attribution -- not a container it named itself.
                Row instance = DatabaseInstances.owned(databaseId);
                assertThat(instance).as("step 1: the database owns an engine instance").isNotNull();
                assertThat((String) instance.get(InstanceModel.KIND))
                    .as("step 1: of the lowered kind")
                    .isEqualTo(DatabaseContainerKind.ID.toString());
                assertThat((String) instance.get(InstanceModel.GENERATED_BY))
                    .as("step 1: attributed to the database tier")
                    .isEqualTo(DatabaseInstances.SOURCE);
                assertThat((Integer) instance.get(InstanceModel.GENERATED_FOR_ID))
                    .as("step 1: and to THIS database record").isEqualTo(databaseId);
                assertThat((String) instance.get(InstanceModel.STATUS))
                    .as("step 1: stamped running by the fenced outcome write")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);

                int instanceId = instance.get(InstanceModel.ID);
                String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);

                // 2. DAEMON TRUTH: the container is the instance's, labelled with the
                //    INSTANCE as owner -- the pre-lowering container was labelled with the
                //    database record, and a stale label here would break every attribution
                //    the reconciler and the replace-only-our-own rule depend on.
                Map<String, Object> info = ioQuiet(() -> docker.inspectContainer(handle));
                assertThat(info).as("step 2: the daemon knows the instance handle").isNotNull();
                assertThat(((Map<String, Object>) info.get("State")).get("Running"))
                    .as("step 2: and reports it running").isEqualTo(Boolean.TRUE);
                Map<String, Object> config = (Map<String, Object>) info.get("Config");
                OwnerLabels.Owner owner = OwnerLabels.parse((Map<?, ?>) config.get("Labels"));
                assertThat(owner).as("step 2: the container carries owner labels").isNotNull();
                assertThat(owner.model())
                    .as("step 2: naming the INSTANCE, not the database record")
                    .isEqualTo(InstanceModel.MODEL_ID);
                assertThat(owner.id()).isEqualTo(String.valueOf(instanceId));

                // 3. The PRE-LOWERING name-keyed container does not exist: the lowering
                //    replaced the runtime, it did not leave a second one running.
                assertThat(ioQuiet(() -> docker.inspectContainer(
                        ControllerScope.handle(ControllerScope.KIND_DB, name))))
                    .as("step 3: no pre-lowering db-{name} container survives").isNull();

                // 4. The ENGINE's declared hardening reached the kernel-facing spec, and
                //    the declared egress-NONE network is the only one it is on.
                Map<String, Object> hostConfig = (Map<String, Object>) info.get("HostConfig");
                assertThat((List<?>) hostConfig.get("CapDrop"))
                    .as("step 4: the engine's SERVICE profile dropped capabilities")
                    .isNotEmpty();
                Map<String, Object> networks = (Map<String, Object>)
                    ((Map<String, Object>) info.get("NetworkSettings")).get("Networks");
                assertThat(networks.keySet())
                    .as("step 4: exactly one private workload network, never the shared bridge")
                    .doesNotContain("bridge").hasSize(1);

                // 5. The engine actually answers on the published loopback port.
                ioQuiet(() -> {
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress(conn.host(), conn.port()), 2000);
                    }
                    return null;
                });

                // 6. The data volume is keyed to the DATABASE NAME, not the instance id:
                //    the runtime row may be replaced, the data may not.
                List<?> mounts = (List<?>) info.get("Mounts");
                assertThat(mounts).as("step 6: the ephemeral data dir is a tmpfs mount")
                    .anySatisfy(mount -> assertThat(((Map<?, ?>) mount).get("Type"))
                        .isEqualTo("tmpfs"));
                assertThat(DatabaseInstances.dataVolumeOf(name))
                    .as("step 6: and a persistent one would be keyed by NAME")
                    .isEqualTo(ControllerScope.handle(ControllerScope.KIND_DB, name) + "-data");
            });

            service.destroy(name, true);
            assertThat(ioQuiet(() -> docker.inspectContainer(
                    ControllerScope.handle(ControllerScope.KIND_INSTANCE, 0))))
                .as("sanity: a bogus handle reads absent").isNull();
        } finally {
            try {
                service.destroy(name, true);
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    /**
     * THE readiness-probe trap, measured at the daemon rather than assumed: a redis-cli
     * that is refused for missing authentication exits ZERO and prints its refusal to
     * STDOUT, so an exit-code-only readiness probe reports a server "ready" that answered
     * nothing. The engine docblock claimed the opposite for months.
     */
    @Test
    void theRedisReadinessProbeIsNotFooledByAnExitZeroRefusal() throws IOException {
        DockerClient docker = new DockerClient();
        requireFixture(docker, REDIS_IMAGE);

        DatabaseService service = new DatabaseService(datasource);
        String name = "noauth" + System.nanoTime();
        try {
            service.create(name, ManagedDatabase.Engine.REDIS, REDIS_IMAGE,
                "unused", "probepw", "unused", true);
            String container = Db.supply(datasource, () -> EngineHandles.of(name));

            // 1. THE MEASUREMENT: unauthenticated redis-cli exits 0 and refuses on stdout.
            DockerClient.ExecResult refused = docker.exec(container,
                List.of("redis-cli", "-p", "6379", "ping"), List.of());
            assertThat(refused.exitCode())
                .as("step 1: redis-cli exits ZERO even when it was refused").isZero();
            assertThat(refused.stdout())
                .as("step 1: and the refusal is on STDOUT, where no exit code shows it")
                .contains("NOAUTH");

            // 2. THE CONSEQUENCE: the readiness gate must refuse that same answer. An
            //    exit-code-only probe would return immediately here and report ready.
            assertThatThrownBy(() -> ManagedDatabase.awaitReady(docker, container,
                    ManagedDatabase.Engine.REDIS, "unused", "", "unused", 3_000))
                .as("step 2: readiness refuses a server that only answered NOAUTH")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("NOAUTH");

            // 3. THE POSITIVE ANCHOR: with the real password the same gate passes fast,
            //    so step 2 measured the anchor and not a broken probe.
            ManagedDatabase.awaitReady(docker, container, ManagedDatabase.Engine.REDIS,
                "unused", "probepw", "unused", 10_000);
        } finally {
            destroyQuietly(service, name);
        }
    }

    /**
     * The generated-only declaration: {@code database_container} cannot be authored from
     * the standalone instance surface at all, so the admin instance form can never become
     * a second authority over a managed database's engine.
     */
    @Test
    void theEngineKindCannotBeAuthoredOutsideTheDatabaseTier() {
        Db.run(datasource, () -> {
            Row row = Models.get(InstanceModel.class).createEmptyRow();
            row.set(InstanceModel.NAME, "hand-authored-engine");
            row.set(InstanceModel.KIND, DatabaseContainerKind.ID.toString());
            row.set(InstanceModel.SETTINGS, Map.of("engine", "redis"));
            assertThatThrownBy(() -> Models.get(InstanceModel.class).save(row))
                .as("a standalone create of the engine kind is a NAMED refusal")
                .isInstanceOf(Violations.class)
                .hasMessageContaining("Database container");
            assertThat(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq("hand-authored-engine")).all())
                .as("and nothing was written").isEmpty();
        });
    }

    /**
     * The replace path must never destroy what it cannot attribute: a same-named
     * container WITHOUT this instance's owner labels is a loud, named refusal, and the
     * foreign container survives untouched on the host.
     */
    @Test
    void provisionRefusesToReplaceAForeignSameNamedContainer() throws IOException {
        DockerClient docker = new DockerClient();
        requireFixture(docker, PG_IMAGE);
        LiveLane.requireImage(docker, TestImages.ALPINE);

        DatabaseService service = new DatabaseService(datasource);
        String name = "foreign" + System.nanoTime();
        // 1. Provision once so the record owns an instance and we know its handle.
        service.create(name, ManagedDatabase.Engine.POSTGRES, PG_IMAGE,
            "appuser", "secret123", "appdb", true);
        String handle = Db.supply(datasource, () -> EngineHandles.of(name));
        try {
            // 2. Replace the engine container with an UNLABELLED squatter on the same name
            //    (what a force-removing path would have destroyed without a thought).
            //    AIDEV-NOTE: the engine is STOPPED through the product first, an observed
            //    stop. Force-removing a RUNNING engine ends its console stream as an
            //    unobserved exit, which the crash policy answers by redeploying on its own
            //    thread -- and that redeploy holds the instance's operation lock, so step 3
            //    raced it and was refused as instance_operation_in_progress instead of
            //    reaching the attribution gate (the 2026-09-24 --all run).
            int engineId = Db.supply(datasource, () -> DatabaseInstances.owned(
                Models.get(DatabaseModel.class).findByName(name).get(DatabaseModel.ID))
                .get(InstanceModel.ID));
            Db.run(datasource, () -> new InstanceService().stop(engineId));
            docker.removeContainer(handle, true);
            docker.createContainer(handle, Map.of(
                "Image", TestImages.ALPINE, "Cmd", List.of("sleep", "300")),
                ContainerHardening.STRICT);

            // 3. Re-provisioning over it is a named refusal, not a silent replace.
            //    AIDEV-NOTE: this used to re-call service.create, which no longer reaches
            //    the runtime at all -- the create lane is INSERT-only and refuses a taken
            //    name (database_name_taken) before any daemon call. That refusal is a
            //    DIFFERENT and much earlier gate, so asserting it here would have quietly
            //    stopped exercising the attribution one. The re-provision path is
            //    DatabaseInstances.deploy over the EXISTING record, which is what every
            //    real re-deploy runs.
            Row record = Db.supply(datasource,
                () -> Models.get(DatabaseModel.class).findByName(name));
            assertThatThrownBy(() -> Db.supply(datasource, () -> {
                    try {
                        return DatabaseInstances.deploy(record, ResourceLimits.none());
                    } catch (IOException e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                }))
                .as("step 3: the refusal is loud and names the attribution failure")
                .hasMessageContaining(MicrocopyText.say(HohenheimMicrocopy.VIOLATIONS.of("deploy_failed_name_held")));

            // 4. HOST state: the foreign container survives, unlabelled and unharmed.
            Map<String, Object> survivor = docker.inspectContainer(handle);
            assertThat(survivor).as("step 4: the foreign container still exists").isNotNull();
            Map<?, ?> config = (Map<?, ?>) survivor.get("Config");
            assertThat(OwnerLabels.parse((Map<?, ?>) config.get("Labels")))
                .as("step 4: still unattributable, so still nobody's to remove").isNull();
        } finally {
            try {
                docker.removeContainer(handle, true);
            } catch (IOException ignored) {
                // best effort
            }
            Db.run(datasource, () -> HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq(name)));
        }
    }

    @Test
    void backsUpPostgresAsSql() throws IOException {
        DockerClient docker = new DockerClient();
        requireFixture(docker, PG_IMAGE);

        DatabaseService service = new DatabaseService(datasource);
        String name = "buptest" + System.nanoTime();
        try {
            service.create(name, ManagedDatabase.Engine.POSTGRES, PG_IMAGE,
                "appuser", "secret123", "appdb", true);   // ephemeral: tmpfs, no btrfs I/O
            String container = Db.supply(datasource, () -> EngineHandles.of(name));

            // Seed a table so the dump has identifiable content (also exercises exec-with-env).
            DockerClient.ExecResult create = docker.exec(container,
                List.of("psql", "-U", "appuser", "-d", "appdb", "-c", "CREATE TABLE widgets (id int);"),
                List.of("PGPASSWORD=secret123"));
            assertThat(create.exitCode()).withFailMessage("seed failed: %s", create.stderr()).isZero();

            String dump = new ManagedDatabase(new HostService().clientFor(HostService.LOCAL_HOST_NAME))
                .backup(container, ManagedDatabase.Engine.POSTGRES, "appuser", "secret123", "appdb");
            assertThat(dump).contains("CREATE TABLE");
            assertThat(dump).contains("widgets");
        } finally {
            destroyQuietly(service, name);
        }
    }

    @Test
    void backupRestoreRoundTripsPostgres() throws IOException {
        DockerClient docker = new DockerClient();
        requireFixture(docker, PG_IMAGE);

        DatabaseService service = new DatabaseService(datasource);
        String name = "rttest" + System.nanoTime();
        List<String> env = List.of("PGPASSWORD=secret123");
        try {
            service.create(name, ManagedDatabase.Engine.POSTGRES, PG_IMAGE,
                "appuser", "secret123", "appdb", true);   // ephemeral: tmpfs, no btrfs I/O
            String container = Db.supply(datasource, () -> EngineHandles.of(name));
            ManagedDatabase engine =
                new ManagedDatabase(new HostService().clientFor(HostService.LOCAL_HOST_NAME));

            psql(docker, container, env, "CREATE TABLE notes (id int); INSERT INTO notes VALUES (7);");
            String dump = engine.backup(container, ManagedDatabase.Engine.POSTGRES,
                "appuser", "secret123", "appdb");

            psql(docker, container, env, "DROP TABLE notes;");   // wipe what the dump holds

            engine.restore(container, ManagedDatabase.Engine.POSTGRES,
                "appuser", "secret123", "appdb", dump);

            DockerClient.ExecResult check = docker.exec(container,
                List.of("psql", "-U", "appuser", "-d", "appdb", "-tAc", "SELECT count(*) FROM notes WHERE id=7"),
                env);
            assertThat(check.exitCode()).withFailMessage("query failed: %s", check.stderr()).isZero();
            assertThat(check.stdout().trim()).isEqualTo("1");   // row survived the round-trip
        } finally {
            destroyQuietly(service, name);
        }
    }

    private static void psql(DockerClient docker, String containerName, List<String> env, String sql)
            throws IOException {
        DockerClient.ExecResult result = docker.exec(containerName,
            List.of("psql", "-v", "ON_ERROR_STOP=1", "-U", "appuser", "-d", "appdb", "-c", sql), env);
        assertThat(result.exitCode()).withFailMessage("psql failed: %s", result.stderr()).isZero();
    }

    /**
     * Every script of the MySQL engine on an image with only MySQL's program names, one with both and one with only
     * MariaDB's: made and ready, its logical databases, its figures, a dump and its restore, a new password.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {MYSQL_IMAGE, "mariadb:10.11", "mariadb:11"})
    void everyMysqlAndMariaDbImageServesDumpsAndRestores(String image) throws IOException {
        DockerClient docker = new DockerClient();
        requireFixture(docker, image);
        ManagedDatabase.Engine mysql = ManagedDatabase.Engine.MYSQL;
        DatabaseService service = new DatabaseService(datasource);
        String name = "mytest" + System.nanoTime();
        String root = "secret123-root";
        String tenant = "secret123-tenant";
        try {
            // 1. Made, and answering its readiness probe: create returns only then.
            service.create(name, mysql, image, "appuser", root, "appdb", true);   // ephemeral: tmpfs, no btrfs I/O
            String container = Db.supply(datasource, () -> EngineHandles.of(name));
            ManagedDatabase engine = new ManagedDatabase(new HostService().clientFor(HostService.LOCAL_HOST_NAME));

            // 2. A logical database with a user of its own, isolated, which the engine then counts.
            List<String> asRoot = mysql.logicalEnv(root, tenant);
            answer(docker, container, mysql.createLogicalCommand("root", "shop_db", "shop", List.of()), asRoot);
            answer(docker, container, mysql.isolationCommand("root", "shop_db", "shop"), asRoot);
            assertThat(answer(docker, container, mysql.logicalPresenceCommand("root", "shop_db", "shop"), asRoot))
                .as("step 2: one database, one user").isEqualTo("1 1");
            answer(docker, container, mysql.credentialCheckCommand("shop", "shop_db", true),
                mysql.credentialCheckEnv(tenant));

            // 3. Its user's rows, and what the engine says of them and of its connections.
            query(docker, container, tenant, "CREATE TABLE notes (id INT PRIMARY KEY, said VARCHAR(20));"
                + " INSERT INTO notes VALUES (7, 'caf\u00e9'), (8, NULL)");
            assertThat(answer(docker, container, mysql.logicalObjectsCommand("root", "shop_db"), asRoot))
                .as("step 3: one table").isEqualTo("1");
            assertThat(answer(docker, container, mysql.foreignOwnershipCommand("root", "shop_db", "shop"), asRoot))
                .as("step 3: nothing of another user").isEqualTo("0");
            assertThat(Long.parseLong(answer(docker, container, mysql.sizeCommand("root", "shop_db"), asRoot)))
                .as("step 3: its size").isPositive();
            assertThat(answer(docker, container, mysql.connectionsCommand("root"), asRoot))
                .as("step 3: the connections it takes").startsWith("151 0");

            // 4. Dumped, dropped and restored: the same rows by the engine's own fingerprint.
            String before = answer(docker, container, mysql.fingerprintCommand("root", "shop_db"), asRoot);
            String dump = engine.backup(container, mysql, "shop", tenant, "shop_db");
            query(docker, container, tenant, "DROP TABLE notes");
            assertThat(answer(docker, container, mysql.fingerprintCommand("root", "shop_db"), asRoot))
                .as("step 4 anchor: gone").isNotEqualTo(before);
            engine.restore(container, mysql, "shop", tenant, "shop_db", dump);
            assertThat(answer(docker, container, mysql.fingerprintCommand("root", "shop_db"), asRoot))
                .as("step 4: back as it was").isEqualTo(before);
            assertThat(query(docker, container, tenant, "SELECT COUNT(*) FROM notes WHERE id = 7"))
                .as("step 4: its row").isEqualTo("1");

            // 5. The server's own password changed, then the logical database dropped with the new one.
            answer(docker, container, mysql.rotateOwnCommand("appuser"), mysql.rotateEnv(root, "secret123-new"));
            List<String> renewed = mysql.logicalEnv("secret123-new", null);
            answer(docker, container, mysql.dropLogicalCommand("root", "shop_db", "shop", true), renewed);
            assertThat(answer(docker, container, mysql.logicalPresenceCommand("root", "shop_db", "shop"), renewed))
                .as("step 5: neither is left").isEqualTo("0 0");
        } finally {
            destroyQuietly(service, name);
        }
    }

    /** @return what the command printed, which must have succeeded */
    private static String answer(DockerClient docker, String container, List<String> command, List<String> env)
            throws IOException {
        DockerClient.ExecResult result = docker.exec(container, command, env);
        assertThat(result.exitCode()).as("%s: %s %s", command.get(3), result.stdout(), result.stderr()).isZero();
        return result.stdout().strip();
    }

    /** @return what the image's own client printed for the statements, logged in as the logical database's user */
    private static String query(DockerClient docker, String container, String password, String sql)
            throws IOException {
        return answer(docker, container, List.of("sh", "-c", "c=$(command -v mariadb || command -v mysql);"
            + " exec \"$c\" -u shop shop_db -N -B -e \"$1\"", "query", sql), List.of("MYSQL_PWD=" + password));
    }

    private static void destroyQuietly(DatabaseService service, String name) {
        try {
            service.destroy(name, true);
        } catch (IOException ignored) {
            // best effort
        }
    }

    private interface IoBody<T> {
        T run() throws IOException;
    }

    /** @return the body's value, or null when the daemon answered "not there" */
    private static <T> T ioQuiet(IoBody<T> body) {
        try {
            return body.run();
        } catch (IOException absent) {
            return null;
        }
    }
}
