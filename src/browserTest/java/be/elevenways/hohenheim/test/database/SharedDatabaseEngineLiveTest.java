package be.elevenways.hohenheim.test.database;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.DatabaseWrites;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveBtrfsRoot;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Shared database engines against a REAL daemon: one engine process holding several
 * managed databases, each with its OWN user that reaches its own logical database and
 * NOTHING else, backed up and restored one logical database at a time, and a dedicated
 * database MOVED onto an engine with its workload following it to the new address.
 *
 * AIDEV-NOTE: every isolation claim is asserted on the ENGINE'S OWN REPLY, and every
 * negative is preceded by the identical probe taken as a POSITIVE ANCHOR from the same
 * container -- "unreachable because the probe is broken" must never be able to pass as
 * "unauthorized". The same discipline as InstanceDatabaseLinkLiveTest, for the same
 * reason: a client that exits zero while the server refused has bitten this repo twice.
 *
 * AIDEV-NOTE: the class owns its own sqlite control plane, so its controller identity --
 * and therefore every daemon resource NAME it mints -- is unique to this fork. It never
 * reads a daemon-wide listing; several forks share one daemon.
 *
 * AIDEV-NOTE: the engines run on the live ssh lane's host (daystrom), enrolled as a Docker-over-ssh server, with a
 * volume root of the class's own on its btrfs filesystem (LiveBtrfsRoot): every engine keeps its data in a Hohenheim
 * folder (a4accd336), which needs a quota-capable root the controller may write as root. darkshire's own is ext4
 * under a user without sudo, so before 2026-12-07 every journey here skipped. The full host the move must still fit
 * is derived from the host's own measured memory, and the preflight measures it again afterwards.
 */
@Tag("slow") // live lane: needs a real remote Docker host with btrfs; runs via `zenit-dev test --all`
class SharedDatabaseEngineLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Unique per live class: the authorized_keys sweep is keyed on this name. */
    private static final String HOST = "shared-engine-live";
    private static final String MONGO_IMAGE = "mongo:7";
    private static final String MYSQL_IMAGE = "mysql:8.0";
    private static final String POSTGRES_IMAGE = "postgres:17-alpine";

    private static SqlDatasource datasource;
    private static Boolean savedNftables;
    private static Path backupRoot;
    private static String originalBackupPath;
    private static LiveIncusHost remote;
    private static LiveBtrfsRoot volumes;
    private static String savedVolumeRoot;
    private static int hostId;
    private static DockerClient docker;

    /** Daemon objects and folders the PRODUCTION lanes should have reclaimed and did not. */
    private static final List<String> leftovers = new ArrayList<>();

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requireSshLane();
        datasource = APP.database();
        // The engines are isolated in the live host's own kernel through its ssh lane, never in a netns here.
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        backupRoot = Files.createTempDirectory("hohenheim-shared-engine-backups");
        originalBackupPath = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Database.BACKUP_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH,
            backupRoot.toString());
        volumes = LiveBtrfsRoot.carve(remote.shell(), remote.trustTarget());
        savedVolumeRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, volumes.root());
        Db.run(datasource, () -> {
            remote.enrollDockerThroughProduct(HOST);
            hostId = Models.get(HostModel.class).findByName(HOST).get(HostModel.ID);
        });
        docker = new HostService().clientFor(hostId);
    }

    @AfterAll
    static void tearDown() {
        if (originalBackupPath != null) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH,
                originalBackupPath);
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        if (volumes != null) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedVolumeRoot);
            volumes.close();
        }
        if (remote != null) {
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        }
        // A separate verdict, deliberately: reporting it inside a journey's finally would
        // REPLACE whatever assertion actually named the defect.
        assertThat(leftovers)
            .as("this class left no engine container or data folder of its own behind")
            .isEmpty();
    }

    // -- journey 1: one engine, two tenants ------------------------------------

    /**
     * TWO shared mongo databases on ONE engine process: both work with their own
     * credentials, neither can read the other, a backup and restore stay inside one
     * logical database, a destroy removes exactly one of them, and the engine outlives
     * its last database only until an operator says otherwise.
     */
    @Test
    void twoLogicalDatabasesShareOneMongoEngineWithoutSharingAnythingElse() throws Exception {
        DockerClient docker = requireDaemon(MONGO_IMAGE);
        Db.run(datasource, () -> {
            try {
                sharedMongoJourney(docker);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static void sharedMongoJourney(DockerClient docker) throws IOException {
        DatabaseService service = new DatabaseService(datasource);
        String nameA = "sharedmga" + System.nanoTime();
        String nameB = "sharedmgb" + System.nanoTime();
        String dbA = "tenanta";
        String dbB = "tenantb";
        String passwordA = "mgpwA1234-shared";
        String passwordB = "mgpwB1234-shared";
        Integer engineId = null;
        String engineFolder = null;
        try {
            // 1. Two shared databases, created synchronously: both active, both SHARED,
            //    both naming the same engine.
            service.create(nameA, ManagedDatabase.Engine.MONGO, MONGO_IMAGE, "usera",
                passwordA, dbA, false, HOST, ResourceLimits.none(),
                DatabaseModel.PLACEMENT_SHARED);
            service.create(nameB, ManagedDatabase.Engine.MONGO, MONGO_IMAGE, "userb",
                passwordB, dbB, false, HOST, ResourceLimits.none(),
                DatabaseModel.PLACEMENT_SHARED);
            DatabaseService.Detail detailA = service.detail(nameA);
            DatabaseService.Detail detailB = service.detail(nameB);
            assertThat(detailA.status()).as("step 1: A provisioned").isEqualTo("active");
            assertThat(detailB.status()).as("step 1: B provisioned").isEqualTo("active");
            assertThat(detailA.placement()).as("step 1: A is shared")
                .isEqualTo(DatabaseModel.PLACEMENT_SHARED);
            assertThat(detailA.engineName()).as("step 1: and names its engine")
                .isEqualTo(detailB.engineName()).isNotBlank();

            // 2. There is exactly ONE engine container, and it is what serves BOTH -- the
            //    entire point of the change, asserted at the daemon rather than inferred.
            Row engineRow = DatabaseEngines.sharedFor(hostId, ManagedDatabase.Engine.MONGO,
                MONGO_IMAGE);
            assertThat(engineRow).as("step 2: the host has a mongo engine row").isNotNull();
            engineId = engineRow.get(DatabaseEngineModel.ID);
            engineFolder = dataFolderOf(DatabaseInstances.ownedOn(EngineHost.ofEngine(engineRow)));
            String engine = EngineHandles.ofEngine(engineRow);
            assertThat(running(docker, engine))
                .as("step 2: the engine container runs").isTrue();
            assertThat(EngineHandles.of(nameA))
                .as("step 2: A is served by the engine container").isEqualTo(engine);
            assertThat(EngineHandles.of(nameB))
                .as("step 2: and so is B -- one process, two databases").isEqualTo(engine);
            assertThat(DatabaseEngines.databasesOn(engineId))
                .as("step 2: the engine row knows both").hasSize(2);

            // 3. A's OWN user works on A's own database: a write and a read-back through
            //    the credential the record carries, authenticating on its own database.
            String wrote = mongo(docker, engine, "usera", passwordA, dbA, dbA,
                "db.probe.insertOne({v: 'forty-two'}); print(db.probe.findOne().v);");
            assertThat(wrote).as("step 3: A's own credential writes and reads back: %s", wrote)
                .contains("forty-two");

            // 4. NEGATIVE CONTROL, with step 3 as its anchor: the SAME credential reaching
            //    for B's database is refused by the engine itself.
            String crossed = mongo(docker, engine, "usera", passwordA, dbA, dbA,
                "print(db.getSiblingDB('" + dbB + "').probe.find().toArray().length);");
            assertThat(crossed.toLowerCase(java.util.Locale.ROOT))
                .as("step 4: A's user is NOT authorized on B's database: %s", crossed)
                .contains("not authorized");
            String ownB = mongo(docker, engine, "userb", passwordB, dbB, dbB,
                "db.probe.insertOne({v: 'b-value'}); print(db.probe.findOne().v);");
            assertThat(ownB).as("step 4 anchor: B's own user works on B, so step 4 is a"
                + " permission boundary and not a broken probe").contains("b-value");

            // 5. The FINGERPRINT of one logical database, the comparison the move relies
            //    on: it names the collection and carries the engine's own hash.
            String fingerprint = fingerprint(docker, engine, engineRow, dbA);
            assertThat(fingerprint).as("step 5: the fingerprint names the collection")
                .contains("probe");
            assertThat(fingerprint).as("step 5: and carries the engine's own hash")
                .contains("md5=");

            // 6. Backup and restore are scoped to ONE logical database: dump A, destroy
            //    its collection, restore, and the document is back.
            Path dumpFile = Files.createTempFile("shared-engine-dump", ".archive");
            try (DatabaseService.BackupStream dump = service.backupStream(nameA)) {
                assertThat(dump.size())
                    .as("step 6: the dump of one logical database is not empty").isPositive();
                Files.copy(dump.content(), dumpFile, StandardCopyOption.REPLACE_EXISTING);
                mongo(docker, engine, "usera", passwordA, dbA, dbA, "db.probe.drop();");
                assertThat(mongo(docker, engine, "usera", passwordA, dbA, dbA,
                        "print('count=' + db.probe.countDocuments({}));"))
                    .as("step 6: the collection really is gone before the restore")
                    .contains("count=0");
                service.restoreFromFile(nameA, dumpFile);
                assertThat(mongo(docker, engine, "usera", passwordA, dbA, dbA,
                        "print('count=' + db.probe.countDocuments({}));"))
                    .as("step 6: the restore put the one document back")
                    .contains("count=1");
            } finally {
                Files.deleteIfExists(dumpFile);
            }
            assertThat(mongo(docker, engine, "userb", passwordB, dbB, dbB,
                    "print('count=' + db.probe.countDocuments({}));"))
                .as("step 6 anchor: and it touched nothing in B")
                .contains("count=1");

            // 7. Destroying A drops exactly A: its user cannot authenticate any more and
            //    its database is gone, while B answers and the ENGINE keeps running.
            service.destroy(nameA, true);
            assertThat(service.detail(nameA)).as("step 7: A's record is gone").isNull();
            String rootList = mongoRoot(engineRow, docker, engine,
                "print(db.adminCommand({listDatabases: 1}).databases"
                    + ".map(function(entry) { return entry.name; }).join(','));");
            assertThat(rootList).as("step 7: the engine no longer holds A's database: %s",
                    rootList).doesNotContain(dbA);
            assertThat(mongo(docker, engine, "usera", passwordA, dbA, dbA, "print('reached');")
                    .toLowerCase(java.util.Locale.ROOT))
                .as("step 7: and A's user cannot authenticate at all any more")
                .doesNotContain("reached");
            assertThat(mongo(docker, engine, "userb", passwordB, dbB, dbB,
                    "print('count=' + db.probe.countDocuments({}));"))
                .as("step 7 anchor: B is untouched by A's destroy").contains("count=1");
            assertThat(running(docker, engine))
                .as("step 7: the engine survives its database's destroy -- recreating one"
                    + " costs a minute and a port").isTrue();

            // 8. The engine cannot go while B lives on it, and the refusal names B.
            final int used = engineId;
            Throwable inUse = catchThrowable(() -> DatabaseEngines.destroy(used, true));
            assertThat(inUse).as("step 8: destroying a used engine is refused")
                .isInstanceOf(Violations.class);
            assertThat(((Violations) inUse).all().get(0).message().key())
                .as("step 8: by name").isEqualTo("database_engine_in_use");
            assertThat(running(docker, engine))
                .as("step 8: and the refusal touched no container").isTrue();

            // 9. With its last database gone the engine is an explicit operator decision:
            //    container, data folder and row all go, verified on the host.
            service.destroy(nameB, true);
            DatabaseEngines.destroy(engineId, true);
            assertThat(Models.get(DatabaseEngineModel.class).findById(used))
                .as("step 9: the engine row is gone").isNull();
            assertThat(exists(docker, engine))
                .as("step 9: and so is its container").isFalse();
            assertThat(folderExists(engineFolder))
                .as("step 9: the data folder followed the explicit removeData").isFalse();
            engineId = null;
            engineFolder = null;
        } finally {
            cleanUpDatabases(service, nameA, nameB);
            cleanUpEngine(docker, engineId, engineFolder);
        }
    }

    // -- journey 2: the move ----------------------------------------------------

    /**
     * A DEDICATED database with a live workload attached MOVES onto the host's shared
     * engine: the data crosses verified, the workload is redeployed onto the new address,
     * the old container goes and its data folder stays as the rollback.
     */
    @Test
    void aDedicatedDatabaseMovesOntoTheSharedEngineAndItsWorkloadFollows() throws Exception {
        DockerClient docker = requireDaemon(MONGO_IMAGE);
        LiveLane.requireImage(docker, TestImages.ALPINE);
        Db.run(datasource, () -> {
            try {
                moveJourney(docker);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static void moveJourney(DockerClient docker) throws IOException {
        DatabaseService service = new DatabaseService(datasource);
        String name = "movemg" + System.nanoTime();
        String database = "moved";
        String user = "moveuser";
        String password = "movepw1234";
        String squatterName = "squat" + System.nanoTime();
        Integer instanceId = null;
        Integer engineId = null;
        String engineFolder = null;
        String dedicatedFolder = null;
        try {
            // 1. A DEDICATED, folder-backed mongo with a workload attached and running.
            service.create(name, ManagedDatabase.Engine.MONGO, MONGO_IMAGE, user, password,
                database, false, HOST, ResourceLimits.none(),
                DatabaseModel.PLACEMENT_DEDICATED);
            Row record = Models.get(DatabaseModel.class).findByName(name);
            int databaseId = record.get(DatabaseModel.ID);
            dedicatedFolder = dataFolderOf(DatabaseInstances.owned(databaseId));
            String dedicatedHandle = EngineHandles.of(name);
            assertThat(service.detail(name).placement())
                .as("step 1: it really starts dedicated")
                .isEqualTo(DatabaseModel.PLACEMENT_DEDICATED);
            assertThat(folderExists(dedicatedFolder))
                .as("step 1: on a data folder of its own").isTrue();

            instanceId = workload("move-workload");
            attach(instanceId, databaseId, "DB");
            new InstanceService().deploy(instanceId);
            String workloadHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE,
                instanceId);
            assertThat(containerEnv(docker, workloadHandle).get("DB_HOST"))
                .as("step 1: the workload is injected with the DEDICATED container")
                .isEqualTo(dedicatedHandle);
            // 1a. The injected address works AS GIVEN: mongosh dials exactly the DATABASE_URL the workload holds,
            //     which names authSource=admin, where a dedicated record's user lives, and writes and reads with it.
            String dedicatedUrl = containerEnv(docker, workloadHandle).get("DATABASE_URL");
            assertThat(dedicatedUrl).as("step 1a: the dedicated URL names where its user lives")
                .endsWith("/" + database + "?authSource=admin");
            assertThat(mongoAt(docker, dedicatedHandle, dedicatedUrl, "db.injected.insertOne({n: 1});"
                    + " print('injected=' + db.getName() + ':' + db.injected.countDocuments({}));"))
                .as("step 1a: the injected value signs in and writes on its database as given")
                .contains("injected=" + database + ":1");

            // 1b. A SQUATTER: a shared record on the host's engine that already owns the
            //     very user name the dedicated record carries. The move must not
            //     re-credential it; the dedicated record's user is renamed instead.
            service.create(squatterName, ManagedDatabase.Engine.MONGO, MONGO_IMAGE, user,
                "squatpw1234-shared", "squat", false, HOST, ResourceLimits.none(),
                DatabaseModel.PLACEMENT_SHARED);
            Row sharedEngine = DatabaseEngines.sharedFor(hostId, ManagedDatabase.Engine.MONGO, MONGO_IMAGE);
            engineId = sharedEngine.get(DatabaseEngineModel.ID);
            engineFolder = dataFolderOf(DatabaseInstances.ownedOn(EngineHost.ofEngine(sharedEngine)));

            // 2. Three documents through the dedicated container, as its own root user.
            mongo(docker, dedicatedHandle, user, password, "admin", "admin",
                "db.getSiblingDB('" + database + "').moved.insertMany("
                    + "[{n: 1}, {n: 2}, {n: 3}]);");
            assertThat(mongo(docker, dedicatedHandle, user, password, "admin", "admin",
                    "print('count=' + db.getSiblingDB('" + database
                        + "').moved.countDocuments({}));"))
                .as("step 2: three documents exist on the dedicated engine")
                .contains("count=3");

            // 2b. A REFUSED move leaves everything as it found it -- the record active and
            //     dedicated, with the reason on it, and the WORKLOAD RUNNING AGAIN. The
            //     dump cap is the one refusal that fires after the consumers were stopped,
            //     which is exactly where the 2026-09-02 defect lived: the consumers were
            //     redeployed while the record still read provisioning, the deploy refused
            //     with database_not_ready, and the site stayed down after a failed move.
            Integer capBefore = Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Database.MAX_DUMP_MB);
            try {
                // 1 MiB: the archive of three tiny documents clears it, so one document of 3 MB of random text pushes
                // the dump over the cap; it is dropped again below. Random: the move's dump is sealed, so deflated,
                // and a repeated character would shrink under the cap.
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.MAX_DUMP_MB, 1);
                mongo(docker, dedicatedHandle, user, password, "admin", "admin",
                    "var pad = ''; while (pad.length < 3000000) { pad += Math.random().toString(36).slice(2); }"
                        + " db.getSiblingDB('" + database + "').filler.insertOne({pad: pad});");
                assertThatThrownBy(() -> service.moveToSharedEngine(name))
                    .as("step 2b: a dump over the cap refuses the move by name while it is written, before anything"
                        + " reaches the shared engine (a sealed dump has no size before it is written)")
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("max_dump_mb")
                    .hasMessageContaining("the partial file was deleted");
                DatabaseService.Detail refused = service.detail(name);
                assertThat(refused.status()).as("step 2b: the record is active again")
                    .isEqualTo("active");
                assertThat(refused.placement()).as("step 2b: and still dedicated")
                    .isEqualTo(DatabaseModel.PLACEMENT_DEDICATED);
                assertThat(refused.failureReason())
                    .as("step 2b: carrying the reason").contains("max_dump_mb");
                assertThat(running(docker, workloadHandle))
                    .as("step 2b: the stopped workload was deployed AGAIN after the refusal")
                    .isTrue();
                mongo(docker, dedicatedHandle, user, password, "admin", "admin",
                    "db.getSiblingDB('" + database + "').filler.drop();");
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.MAX_DUMP_MB,
                    capBefore);
            }

            // 2d. A logical database of the same name already HOLDING data on the shared engine (what a destroy that
            //     kept the data leaves under a name no record describes) refuses the move by name: the dump carries
            //     --clean, so loading it there would replace those contents. They stay as they were.
            // The shared engine the squatter made in step 1b.
            String sharedHandle = EngineHandles.ofEngine(sharedEngine);
            mongoRoot(sharedEngine, docker, sharedHandle,
                "db.getSiblingDB('" + database + "').leftover.insertOne({kept: 1});");
            assertThatThrownBy(() -> service.moveToSharedEngine(name))
                .as("step 2d: a move never loads over existing contents")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("already exists")
                .hasMessageContaining("nothing was switched");
            assertThat(service.detail(name).placement()).as("step 2d: the record stays dedicated")
                .isEqualTo(DatabaseModel.PLACEMENT_DEDICATED);
            assertThat(mongoRoot(sharedEngine, docker, sharedHandle,
                    "print('kept=' + db.getSiblingDB('" + database + "').leftover.countDocuments({}));"))
                .as("step 2d: the existing contents are untouched").contains("kept=1");
            mongoRoot(sharedEngine, docker, sharedHandle, "db.getSiblingDB('" + database + "').dropDatabase();");

            // 2c. THE HOST IS FULL: its reading shrinks to one megabyte short of what the
            //     engine needs beside the dedicated container. The move still succeeds,
            //     because the engine is booked against the memory the dedicated container
            //     is about to give back -- a full host must never refuse the very move
            //     that frees it (the robbedoes trap of 2026-09-02).
            //     The anchor is the host's own reading, measured on it by the preflight: it CAN take the engine.
            long booked = InstanceCapacity.bookedMbOn(hostId);
            long engineMb = ManagedDatabase.Engine.MONGO.sharedFootprintMb();
            assertThat(bookableOnHost())
                .as("step 2c anchor: the host's measured memory takes the engine beside the dedicated container")
                .isGreaterThanOrEqualTo(booked + engineMb);
            HostFixtures.measure(HOST, booked + engineMb - 1 + Zenit.SETTINGS_VALUES
                .getValue(HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB));
            assertThat(bookableOnHost())
                .as("step 2c: the host cannot take the engine beside the dedicated container")
                .isLessThan(booked + engineMb);

            // 3. THE MOVE, synchronously.
            service.moveToSharedEngine(name);
            HostPreflight.runAndStore(HOST);
            DatabaseService.Detail moved = service.detail(name);
            assertThat(moved.placement()).as("step 3: the record is shared now")
                .isEqualTo(DatabaseModel.PLACEMENT_SHARED);
            assertThat(moved.status()).as("step 3: and active").isEqualTo("active");
            assertThat(moved.failureReason()).as("step 3: with no failure recorded").isNull();
            assertThat(moved.engineName()).as("step 3: naming its engine").isNotBlank();
            // 3b. The record's user was RENAMED to its database name, because the
            //     squatter already owned "moveuser" on that engine; the squatter's own
            //     credential is untouched.
            String movedUser = Models.get(DatabaseModel.class).findByName(name)
                .get(DatabaseModel.DB_USER);
            assertThat(movedUser)
                .as("step 3b: a taken user is renamed to the database name")
                .isEqualTo(database)
                .isNotEqualTo(user);

            Row engineRow = DatabaseEngines.sharedFor(hostId, ManagedDatabase.Engine.MONGO,
                MONGO_IMAGE);
            engineId = engineRow.get(DatabaseEngineModel.ID);
            engineFolder = dataFolderOf(DatabaseInstances.ownedOn(EngineHost.ofEngine(engineRow)));
            String engine = EngineHandles.ofEngine(engineRow);

            // 4. The DATA crossed: the engine holds all three documents, readable both by
            //    the controller's root and by the record's OWN credential on its own
            //    database -- the user was recreated there, so authSource is that database.
            assertThat(mongoRoot(engineRow, docker, engine,
                    "print('count=' + db.getSiblingDB('" + database
                        + "').moved.countDocuments({}));"))
                .as("step 4: the engine holds the three documents").contains("count=3");
            assertThat(mongo(docker, engine, movedUser, password, database, database,
                    "print('count=' + db.moved.countDocuments({}));"))
                .as("step 4: and the record's own (renamed) user reads them on its own database")
                .contains("count=3");
            assertThat(mongo(docker, engine, user, "squatpw1234-shared", "squat", "squat",
                    "print('squat=' + db.getName());"))
                .as("step 4: the squatter's credential still works, untouched by the move")
                .contains("squat=squat");

            // 5. The WORKLOAD followed: it was redeployed and now dials the ENGINE, on
            //    the engine's port, authenticating against its own logical database.
            Map<String, String> env = containerEnv(docker, workloadHandle);
            assertThat(env.get("DB_HOST"))
                .as("step 5: the workload now names the ENGINE container").isEqualTo(engine);
            assertThat(env.get("DB_PORT")).as("step 5: on mongo's own port")
                .isEqualTo("27017");
            assertThat(env.get("DATABASE_URL"))
                .as("step 5: and its URL authenticates on its own database")
                .endsWith("?authSource=" + database)
                .contains("@" + engine + ":27017/" + database);
            assertThat(mongoAt(docker, engine, env.get("DATABASE_URL"),
                    "print('injected=' + db.getName() + ':' + db.moved.countDocuments({}));"))
                .as("step 5: and that very value signs in and reads the moved documents as given")
                .contains("injected=" + database + ":3");

            // 6. The OLD runtime is gone -- instance row and container -- while its data
            //    FOLDER deliberately survives as the operator's rollback.
            Row stillThere = Models.get(DatabaseModel.class).findByName(name);
            assertThat(DatabaseInstances.ownedBy(EngineHost.dedicated(stillThere)))
                .as("step 6: the old dedicated instance row is gone").isNull();
            assertThat(exists(docker, dedicatedHandle))
                .as("step 6: and so is its container").isFalse();
            assertThat(folderExists(dedicatedFolder))
                .as("step 6: while the old data folder is KEPT as the rollback").isTrue();

            // 7. The DUMP is kept too, where the nightly prune never looks.
            Path moves = backupRoot.resolve("moves").resolve(name);
            assertThat(Files.isDirectory(moves))
                .as("step 7: the move wrote its rollback dump directory").isTrue();
            try (var entries = Files.list(moves)) {
                List<Path> files = entries.toList();
                assertThat(files).as("step 7: with the dump in it").isNotEmpty();
                assertThat(files.get(0).getFileName().toString())
                    .as("step 7: named as a sealed mongo archive").endsWith(".archive.hdb");
            }

            // 8. NEGATIVE CONTROL: moving again is refused by name -- there is no second
            //    move, and the refusal is not a silent no-op that would look like one.
            assertThatThrownBy(() -> service.moveToSharedEngine(name))
                .as("step 8: a record already on an engine cannot move again")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("database_already_shared");
        } finally {
            // Step 2c shrinks the host reading; a failed move must not leave it shrunk.
            HostPreflight.runAndStore(HOST);
            if (instanceId != null) {
                try {
                    new InstanceService().destroy(instanceId);
                } catch (RuntimeException ignored) {
                    // best effort
                }
            }
            cleanUpDatabases(service, name, squatterName);
            cleanUpEngine(docker, engineId, engineFolder);
            // The old dedicated engine waits in the trash with its folder; its permanent delete removes both, now its
            // owner, the database record, is gone for good.
            HostFixtures.purgeTrash(hostId);
            if (dedicatedFolder != null && folderExists(dedicatedFolder)) {
                leftovers.add(dedicatedFolder);
            }
        }
    }

    // -- journey 3: the SQL engines --------------------------------------------

    /**
     * The mechanism is generic, not Mongo-shaped: a shared MySQL database and a shared
     * PostgreSQL database each get their own logical database and user, answer their own
     * client, fingerprint per table, and are dropped from the engine on destroy.
     */
    @Test
    void mysqlAndPostgresHostLogicalDatabasesThroughTheSameMechanism() throws Exception {
        DockerClient docker = requireDaemon(MYSQL_IMAGE);
        LiveLane.requireImage(docker, POSTGRES_IMAGE);
        Db.run(datasource, () -> {
            try {
                sqlJourney(docker);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static void sqlJourney(DockerClient docker) throws IOException {
        DatabaseService service = new DatabaseService(datasource);
        String mysqlName = "sharedmy" + System.nanoTime();
        String postgresName = "sharedpg" + System.nanoTime();
        String postgresOther = "sharedpgo" + System.nanoTime();
        String mysqlWild = "sharedmyw" + System.nanoTime();
        String mysqlVictim = "sharedmyv" + System.nanoTime();
        String mysqlDatabase = "myshared";
        String postgresDatabase = "pgshared";
        String password = "sqlpw1234-shared";
        Integer mysqlEngineId = null;
        Integer postgresEngineId = null;
        String mysqlFolder = null;
        String postgresFolder = null;
        try {
            // 1. One shared database per SQL engine, created synchronously.
            service.create(mysqlName, ManagedDatabase.Engine.MYSQL, MYSQL_IMAGE, "myuser",
                password, mysqlDatabase, false, HOST, ResourceLimits.none(),
                DatabaseModel.PLACEMENT_SHARED);
            service.create(postgresName, ManagedDatabase.Engine.POSTGRES, POSTGRES_IMAGE,
                "pguser", password, postgresDatabase, false, HOST,
                ResourceLimits.none(), DatabaseModel.PLACEMENT_SHARED);
            assertThat(service.detail(mysqlName).placement())
                .as("step 1: the mysql record is shared")
                .isEqualTo(DatabaseModel.PLACEMENT_SHARED);
            assertThat(service.detail(postgresName).placement())
                .as("step 1: and so is the postgres one")
                .isEqualTo(DatabaseModel.PLACEMENT_SHARED);
            // 1b. A second mysql record spelling the SAME user is refused by name before
            //     anything runs on the engine: MySQL users are engine-global, and the
            //     create script would have re-credentialed the first record's user.
            assertThatThrownBy(() -> service.create(mysqlName + "b",
                    ManagedDatabase.Engine.MYSQL, MYSQL_IMAGE, "myuser", "otherpw1234-shared",
                    "mysharedb", false, HOST, ResourceLimits.none(),
                    DatabaseModel.PLACEMENT_SHARED))
                .as("step 1b: the same logical user on one engine is refused")
                .isInstanceOf(Violations.class)
                .hasMessageContaining("database_logical_user_taken");
            assertThat(Models.get(DatabaseModel.class).findByName(mysqlName + "b"))
                .as("step 1b: and no record was written").isNull();

            Row mysqlEngine = DatabaseEngines.sharedFor(hostId, ManagedDatabase.Engine.MYSQL,
                MYSQL_IMAGE);
            Row postgresEngine = DatabaseEngines.sharedFor(hostId, ManagedDatabase.Engine.POSTGRES,
                POSTGRES_IMAGE);
            mysqlEngineId = mysqlEngine.get(DatabaseEngineModel.ID);
            postgresEngineId = postgresEngine.get(DatabaseEngineModel.ID);
            mysqlFolder = dataFolderOf(DatabaseInstances.ownedOn(EngineHost.ofEngine(mysqlEngine)));
            postgresFolder = dataFolderOf(DatabaseInstances.ownedOn(EngineHost.ofEngine(postgresEngine)));
            String myHandle = EngineHandles.ofEngine(mysqlEngine);
            String pgHandle = EngineHandles.ofEngine(postgresEngine);

            // 2. Each database's OWN credential creates a table and a row inside the
            //    engine -- the grant really is a per-database grant, not a login.
            DockerClient.ExecResult myWrite = docker.exec(myHandle, List.of("mysql",
                "-u", "myuser", mysqlDatabase, "-e",
                "CREATE TABLE probe (id INT); INSERT INTO probe VALUES (42);"),
                List.of("MYSQL_PWD=" + password));
            assertThat(myWrite.exitCode())
                .as("step 2: mysql's own user writes: %s", myWrite.stderr()).isZero();
            DockerClient.ExecResult myRead = docker.exec(myHandle, List.of("mysql",
                "-u", "myuser", mysqlDatabase, "-N", "-e", "SELECT id FROM probe"),
                List.of("MYSQL_PWD=" + password));
            assertThat(myRead.stdout()).as("step 2: and reads back").contains("42");

            DockerClient.ExecResult pgWrite = docker.exec(pgHandle, List.of("psql",
                "-v", "ON_ERROR_STOP=1", "-U", "pguser", "-d", postgresDatabase, "-c",
                "CREATE TABLE probe (id INT); INSERT INTO probe VALUES (42);"),
                List.of("PGPASSWORD=" + password));
            assertThat(pgWrite.exitCode())
                .as("step 2: postgres's own user writes: %s", pgWrite.stderr()).isZero();
            DockerClient.ExecResult pgRead = docker.exec(pgHandle, List.of("psql",
                "-U", "pguser", "-d", postgresDatabase, "-tA", "-c", "SELECT id FROM probe"),
                List.of("PGPASSWORD=" + password));
            assertThat(pgRead.stdout()).as("step 2: and reads back").contains("42");

            // 3. The fingerprint is what the move compares: postgres's names each table, mysql's is the digest of the
            //    database's rows, which never names a tenant's table; a row more changes it.
            String myBefore = fingerprint(docker, myHandle, mysqlEngine, mysqlDatabase);
            assertThat(docker.exec(myHandle, List.of("mysql", "-u", "myuser", mysqlDatabase, "-e",
                    "INSERT INTO probe VALUES (43);"), List.of("MYSQL_PWD=" + password)).exitCode())
                .as("step 3: one row more").isZero();
            assertThat(fingerprint(docker, myHandle, mysqlEngine, mysqlDatabase))
                .as("step 3: mysql's fingerprint covers the table's rows")
                .startsWith("hohenheim-fingerprint").isNotEqualTo(myBefore);
            assertThat(fingerprint(docker, pgHandle, postgresEngine, postgresDatabase))
                .as("step 3: and so does postgres's").contains("probe");

            // 3b. TENANT ISOLATION. A second postgres record's role cannot even CONNECT to
            //     the first record's database: PUBLIC's connect is revoked on create.
            service.create(postgresOther, ManagedDatabase.Engine.POSTGRES, POSTGRES_IMAGE,
                "pgother", password, "pgother", false, HOST, ResourceLimits.none(),
                DatabaseModel.PLACEMENT_SHARED);
            DockerClient.ExecResult crossPg = docker.exec(pgHandle, List.of("psql",
                "-U", "pgother", "-d", postgresDatabase, "-tA", "-c", "SELECT id FROM probe"),
                List.of("PGPASSWORD=" + password));
            assertThat(crossPg.exitCode())
                .as("step 3b: another tenant's role cannot connect to this database: %s",
                    crossPg.stdout()).isNotZero();
            assertThat(crossPg.stderr())
                .as("step 3b: refused by the CONNECT privilege").contains("permission denied");

            // 3c. MySQL: "_" is a GRANT wildcard, so a grant on my_wild used to reach a
            //     database named myxwild on the same engine. The escaped grant does not.
            service.create(mysqlWild, ManagedDatabase.Engine.MYSQL, MYSQL_IMAGE, "wilduser",
                password, "my_wild", false, HOST, ResourceLimits.none(),
                DatabaseModel.PLACEMENT_SHARED);
            service.create(mysqlVictim, ManagedDatabase.Engine.MYSQL, MYSQL_IMAGE, "victimuser",
                password, "myxwild", false, HOST, ResourceLimits.none(),
                DatabaseModel.PLACEMENT_SHARED);
            DockerClient.ExecResult victimWrite = docker.exec(myHandle, List.of("mysql",
                "-u", "victimuser", "myxwild", "-e",
                "CREATE TABLE secret (v INT); INSERT INTO secret VALUES (7);"),
                List.of("MYSQL_PWD=" + password));
            assertThat(victimWrite.exitCode())
                .as("step 3c: the victim writes its own database: %s", victimWrite.stderr()).isZero();
            DockerClient.ExecResult crossMy = docker.exec(myHandle, List.of("mysql",
                "-u", "wilduser", "-N", "-e", "SELECT v FROM myxwild.secret"),
                List.of("MYSQL_PWD=" + password));
            assertThat(crossMy.exitCode())
                .as("step 3c: the wildcard-shaped name reaches nothing else: %s", crossMy.stdout())
                .isNotZero();
            DockerClient.ExecResult ownMy = docker.exec(myHandle, List.of("mysql",
                "-u", "wilduser", "my_wild", "-e", "CREATE TABLE mine (v INT);"),
                List.of("MYSQL_PWD=" + password));
            assertThat(ownMy.exitCode())
                .as("step 3c: while its own database still works: %s", ownMy.stderr()).isZero();

            // 3d. The fingerprint survives a table name the shell would have split (and that used to be pasted into a
            //     root shell verbatim): it still succeeds, and the odd table's row is in it.
            String beforeOdd = fingerprint(docker, myHandle, mysqlEngine, mysqlDatabase);
            DockerClient.ExecResult oddTable = docker.exec(myHandle, List.of("mysql", "-u", "myuser", mysqlDatabase,
                "-e", "CREATE TABLE `odd name` (id INT); INSERT INTO `odd name` VALUES (1);"),
                List.of("MYSQL_PWD=" + password));
            assertThat(oddTable.exitCode())
                .as("step 3d: a table with a space in its name: %s", oddTable.stderr()).isZero();
            assertThat(fingerprint(docker, myHandle, mysqlEngine, mysqlDatabase))
                .as("step 3d: is fingerprinted like any other").isNotEqualTo(beforeOdd);

            // 3e. The boot-and-hourly repair runs clean over both engines.
            assertThat(DatabaseEngines.reconcileIsolation(postgresEngineId))
                .as("step 3e: postgres isolation re-asserts without a failure").isEmpty();
            assertThat(DatabaseEngines.reconcileIsolation(mysqlEngineId))
                .as("step 3e: and so does mysql's").isEmpty();

            // 3g. The empty count: "absent" for no such database, else how many objects of its own it holds. A new
            //     postgres database holds the pg_trgm its engine's root made in it (the image offers no vector), which
            //     is the engine's and counts as nothing; a tenant's table counts once (its row and array types are
            //     part of it), a schema of its own once, and an extension the tenant made itself with every object it
            //     holds. The move's ownership check passes over the root's pg_trgm the same way.
            assertThat(objects(docker, pgHandle, postgresEngine, "nosuchdb")).as("step 3g: postgres, absent")
                .isEqualTo("absent");
            assertThat(objects(docker, myHandle, mysqlEngine, "nosuchdb")).as("step 3g: mysql, absent")
                .isEqualTo("absent");
            assertThat(asTenant(docker, pgHandle, "pgother", password,
                    "SELECT string_agg(extname, ' ' ORDER BY extname) FROM pg_extension WHERE extname <> 'plpgsql'"))
                .as("step 3g anchor: the new database holds the extension its engine's root made").isEqualTo("pg_trgm");
            assertThat(objects(docker, pgHandle, postgresEngine, "pgother"))
                .as("step 3g: a new postgres database holds nothing of its own").isEqualTo("0");
            asTenant(docker, pgHandle, "pgother", password, "CREATE TABLE tenant_table (id INT)");
            assertThat(objects(docker, pgHandle, postgresEngine, "pgother"))
                .as("step 3g: one table of its own counts exactly once").isEqualTo("1");
            assertThat(asRoot(docker, pgHandle, postgresEngine,
                    host -> host.engine().foreignOwnershipCommand(host.rootUser(), "pgother", "pgother")))
                .as("step 3g: the ownership check finds nothing of another role, the root's pg_trgm aside")
                .isEqualTo("0");
            asTenant(docker, pgHandle, "pgother", password, "CREATE SCHEMA extra");
            assertThat(objects(docker, pgHandle, postgresEngine, "pgother"))
                .as("step 3g: a schema of its own counts once").isEqualTo("2");
            asTenant(docker, pgHandle, "pgother", password, "CREATE EXTENSION hstore");
            // Its row and the members the catalog lists for it, but an array type, which is part of its element type
            // (measured on postgres:17-alpine, 2026-12-07: hstore's _hstore and _ghstore are listed members too).
            String hstore = asTenant(docker, pgHandle, "pgother", password, "SELECT 1 + count(*) FROM pg_depend"
                + " WHERE refclassid = 'pg_extension'::regclass AND deptype = 'e' AND refobjid = (SELECT oid FROM"
                + " pg_extension WHERE extname = 'hstore') AND classid IN ('pg_class'::regclass, 'pg_proc'::regclass,"
                + " 'pg_type'::regclass, 'pg_namespace'::regclass) AND NOT (classid = 'pg_type'::regclass AND objid IN"
                + " (SELECT typarray FROM pg_type))");
            System.out.println("=== step 3g: hstore, its row and members but array types " + hstore);
            assertThat(Integer.parseInt(hstore)).as("step 3g anchor: hstore holds routines and types").isGreaterThan(2);
            assertThat(objects(docker, pgHandle, postgresEngine, "pgother"))
                .as("step 3g: an extension the tenant made counts with every object it holds")
                .isEqualTo(String.valueOf(2 + Integer.parseInt(hstore)));
            //    That extension's members are the engine root's (PostgreSQL makes a trusted extension's members the
            //    bootstrap superuser's): the move's ownership check carries them with the database, finding nothing of
            //    another role (a move of this database onto a shared engine was refused here before 2026-12-09).
            assertThat(asTenant(docker, pgHandle, "pgother", password, "SELECT count(*) FROM pg_proc p JOIN pg_depend d"
                + " ON d.classid = 'pg_proc'::regclass AND d.objid = p.oid AND d.deptype = 'e' JOIN pg_extension x"
                + " ON x.oid = d.refobjid AND x.extname = 'hstore' WHERE p.proowner = (SELECT oid FROM pg_roles"
                + " WHERE rolname = current_user)"))
                .as("step 3g anchor: the tenant owns none of hstore's routines").isEqualTo("0");
            assertThat(asRoot(docker, pgHandle, postgresEngine,
                    host -> host.engine().foreignOwnershipCommand(host.rootUser(), "pgother", "pgother")))
                .as("step 3g: the ownership check carries the tenant's own extension").isEqualTo("0");
            assertThat(objects(docker, myHandle, mysqlEngine, "my_wild"))
                .as("step 3g: a mysql database with a table is non-empty").isNotEqualTo("0").matches("[0-9]+");

            // 3f. CHANGE PASSWORD. Each database's user takes a new password inside its engine through the
            //     provisioning re-credential command, and the record stores what the engine took. The ENGINE's own
            //     reply admits the new password and refuses the old one, the admitted probe first as the positive
            //     anchor. Postgres dials the container's own network address: the image trusts the local socket
            //     AND loopback TCP without a password, so only a non-loopback address asks for one.
            DatabaseModel databaseModel = Models.get(DatabaseModel.class);
            DatabaseWrites.changePassword(databaseModel.findByName(postgresName), null);
            String pgPassword = databaseModel.findByName(postgresName).get(DatabaseModel.DB_PASSWORD);
            assertThat(pgPassword).as("step 3f: postgres's record holds a generated password").isNotEqualTo(password);
            List<String> pgProbe = List.of("sh", "-c", "exec psql -h \"$(hostname -i | cut -d ' ' -f 1)\""
                + " -U \"$1\" -d \"$2\" -tA -c 'SELECT id FROM probe'", "hohenheim-probe", "pguser", postgresDatabase);
            DockerClient.ExecResult pgNew = docker.exec(pgHandle, pgProbe, List.of("PGPASSWORD=" + pgPassword));
            assertThat(pgNew.stdout()).as("step 3f: postgres admits the new password: %s", pgNew.stderr())
                .contains("42");
            DockerClient.ExecResult pgOld = docker.exec(pgHandle, pgProbe, List.of("PGPASSWORD=" + password));
            assertThat(pgOld.exitCode()).as("step 3f: and refuses the old one: %s", pgOld.stdout()).isNotZero();
            assertThat(pgOld.stderr()).as("step 3f: by password authentication")
                .contains("password authentication failed");
            String typed = "Typed.mysql-password_01";
            DatabaseWrites.changePassword(databaseModel.findByName(mysqlName), Secret.of(typed));
            assertThat((String) databaseModel.findByName(mysqlName).get(DatabaseModel.DB_PASSWORD))
                .as("step 3f: mysql's record holds the typed password").isEqualTo(typed);
            DockerClient.ExecResult myNew = docker.exec(myHandle, List.of("mysql", "-h", "127.0.0.1",
                "-u", "myuser", mysqlDatabase, "-N", "-e", "SELECT id FROM probe"), List.of("MYSQL_PWD=" + typed));
            assertThat(myNew.stdout()).as("step 3f: mysql admits the new password: %s", myNew.stderr())
                .contains("42");
            DockerClient.ExecResult myOld = docker.exec(myHandle, List.of("mysql", "-h", "127.0.0.1",
                "-u", "myuser", mysqlDatabase, "-N", "-e", "SELECT id FROM probe"), List.of("MYSQL_PWD=" + password));
            assertThat(myOld.exitCode()).as("step 3f: and refuses the old one: %s", myOld.stdout()).isNotZero();
            assertThat(myOld.stderr()).as("step 3f: as access denied").contains("Access denied");
            service.destroy(postgresOther, true);
            service.destroy(mysqlWild, true);
            service.destroy(mysqlVictim, true);

            // 4. Destroy drops the logical database ON the engine, asserted by asking the
            //    engine's own catalogue -- with the pre-destroy listing as the anchor.
            assertThat(mysqlDatabases(docker, myHandle, mysqlEngine))
                .as("step 4 anchor: the engine lists the database before the destroy")
                .contains(mysqlDatabase);
            assertThat(postgresDatabases(docker, pgHandle, postgresEngine))
                .as("step 4 anchor: and so does postgres").contains(postgresDatabase);
            service.destroy(mysqlName, true);
            service.destroy(postgresName, true);
            assertThat(mysqlDatabases(docker, myHandle, mysqlEngine))
                .as("step 4: mysql no longer lists it").doesNotContain(mysqlDatabase);
            assertThat(postgresDatabases(docker, pgHandle, postgresEngine))
                .as("step 4: and neither does postgres").doesNotContain(postgresDatabase);

            // 5. Both engines then go on the operator's explicit word.
            DatabaseEngines.destroy(mysqlEngineId, true);
            DatabaseEngines.destroy(postgresEngineId, true);
            assertThat(exists(docker, myHandle))
                .as("step 5: the mysql engine container is gone").isFalse();
            assertThat(exists(docker, pgHandle))
                .as("step 5: the postgres engine container is gone").isFalse();
            assertThat(folderExists(mysqlFolder))
                .as("step 5: with its data folder").isFalse();
            assertThat(folderExists(postgresFolder))
                .as("step 5: and postgres's").isFalse();
            mysqlEngineId = null;
            postgresEngineId = null;
            mysqlFolder = null;
            postgresFolder = null;
        } finally {
            cleanUpDatabases(service, mysqlName, postgresName, postgresOther, mysqlWild, mysqlVictim);
            cleanUpEngine(docker, mysqlEngineId, mysqlFolder);
            cleanUpEngine(docker, postgresEngineId, postgresFolder);
        }
    }

    // -- helpers ----------------------------------------------------------------

    /**
     * AIDEV-NOTE: every engine of these journeys keeps its data in a Hohenheim folder (a4accd336), which the product
     * makes only on a quota-capable volume root; on darkshire every journey failed on the product's own
     * host_no_volume_quota refusal (2026-12-07), so the class runs on the live host's btrfs (see the class note).
     */
    private static DockerClient requireDaemon(String image) {
        LiveLane.requireImage(docker, image);
        return docker;
    }

    /** @return the host folder a database engine instance keeps its data in, read while the instance exists */
    private static String dataFolderOf(Row engineInstance) {
        assertThat(engineInstance).as("the engine instance exists").isNotNull();
        return InstanceVolumes.hostPathOrPlacement(engineInstance.get(InstanceModel.ID),
            DatabaseContainerKind.DATA_FOLDER);
    }

    /** @return whether the folder is on the live host */
    private static boolean folderExists(String folder) {
        return remote.shell().run("test -d " + HostShell.quote(folder)).ok();
    }

    /** @return what the host's measured reading leaves bookable for its workloads */
    private static long bookableOnHost() {
        return InstanceCapacity.bookableMbOn(hostId,
            InstanceCapacity.budgetMbOf(Models.get(HostModel.class).findById(hostId)));
    }

    /**
     * A mongosh conversation INSIDE the engine container over the very URL shape the
     * product injects into a workload -- credentials, database and {@code authSource} --
     * so a script here can only reach what a real consumer could.
     */
    private static String mongo(DockerClient docker, String handle, String user,
                                String password, String database, String authDatabase,
                                String script) throws IOException {
        String uri = "mongodb://" + user + ":" + password + "@127.0.0.1:27017/" + database
            + "?authSource=" + authDatabase;
        DockerClient.ExecResult result = docker.exec(handle,
            List.of("mongosh", uri, "--quiet", "--eval", script), List.of());
        return result.stdout() + result.stderr();
    }

    /** A mongosh conversation INSIDE the container over exactly {@code uri}, as a workload was given it. */
    private static String mongoAt(DockerClient docker, String handle, String uri, String script) throws IOException {
        DockerClient.ExecResult result = docker.exec(handle, List.of("mongosh", uri, "--quiet", "--eval", script),
            List.of());
        return result.stdout() + result.stderr();
    }

    /** The same, as the ENGINE's controller-owned root user in {@code admin}. */
    private static String mongoRoot(Row engineRow, DockerClient docker, String handle,
                                    String script) throws IOException {
        EngineHost host = EngineHost.ofEngine(engineRow);
        return mongo(docker, handle, host.rootUser(), host.rootPassword(), "admin", "admin",
            script);
    }

    /** The PRODUCT's own fingerprint command, run where the move runs it. */
    private static String fingerprint(DockerClient docker, String handle, Row engineRow,
                                      String database) throws IOException {
        EngineHost host = EngineHost.ofEngine(engineRow);
        DockerClient.ExecResult result = docker.exec(handle,
            host.engine().fingerprintCommand(host.rootUser(), database),
            host.engine().logicalEnv(host.rootPassword(), null));
        assertThat(result.exitCode())
            .as("the fingerprint command must succeed: %s", result.stderr()).isZero();
        return result.stdout();
    }

    /** The PRODUCT's own empty count, trimmed, run where the product runs it. */
    private static String objects(DockerClient docker, String handle, Row engineRow, String database)
            throws IOException {
        return asRoot(docker, handle, engineRow, host -> host.engine().logicalObjectsCommand(host.rootUser(),
            database));
    }

    /** @return what a product command run as the engine's root printed, trimmed; it must succeed */
    private static String asRoot(DockerClient docker, String handle, Row engineRow,
                                 Function<EngineHost, List<String>> command) throws IOException {
        EngineHost host = EngineHost.ofEngine(engineRow);
        DockerClient.ExecResult result = docker.exec(handle, command.apply(host),
            host.engine().logicalEnv(host.rootPassword(), null));
        assertThat(result.exitCode()).as("the engine's root command must succeed: %s", result.stderr()).isZero();
        return result.stdout().trim();
    }

    /** @return what one statement as a postgres database's own user printed, trimmed; it must succeed */
    private static String asTenant(DockerClient docker, String handle, String user, String password, String sql)
            throws IOException {
        DockerClient.ExecResult result = docker.exec(handle, List.of("psql", "-v", "ON_ERROR_STOP=1", "-U", user,
            "-d", user, "-tAc", sql), List.of("PGPASSWORD=" + password));
        assertThat(result.exitCode()).as("%s as %s: %s", sql, user, result.stderr()).isZero();
        return result.stdout().trim();
    }

    private static String mysqlDatabases(DockerClient docker, String handle, Row engineRow)
            throws IOException {
        EngineHost host = EngineHost.ofEngine(engineRow);
        DockerClient.ExecResult result = docker.exec(handle,
            List.of("mysql", "-u", host.rootUser(), "-N", "-e", "SHOW DATABASES"),
            List.of("MYSQL_PWD=" + host.rootPassword()));
        return result.stdout();
    }

    private static String postgresDatabases(DockerClient docker, String handle, Row engineRow)
            throws IOException {
        EngineHost host = EngineHost.ofEngine(engineRow);
        DockerClient.ExecResult result = docker.exec(handle,
            List.of("psql", "-U", host.rootUser(), "-d", "postgres", "-tA", "-c",
                "SELECT datname FROM pg_database"),
            List.of("PGPASSWORD=" + host.rootPassword()));
        return result.stdout();
    }

    private static boolean running(DockerClient docker, String handle) throws IOException {
        Object state = docker.inspectContainer(handle).get("State");
        return state instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("Running"));
    }

    private static boolean exists(DockerClient docker, String handle) {
        try {
            docker.inspectContainer(handle);
            return true;
        } catch (IOException absent) {
            return false;
        }
    }

    private static int workload(String name) {
        Map<String, Object> settings = new LinkedHashMap<>();
        // The pinned reference carries its own tag, so no separate tag setting.
        settings.put("image", TestImages.ALPINE);
        settings.put("command", "sleep 600");
        settings.put("container_port", 8080);
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.HOST_ID, hostId);
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static void attach(int instanceId, int databaseId, String prefix) {
        Row row = Models.get(InstanceDatabaseModel.class).createEmptyRow();
        row.set(InstanceDatabaseModel.INSTANCE_ID, instanceId);
        row.set(InstanceDatabaseModel.DATABASE_ID, databaseId);
        row.set(InstanceDatabaseModel.ENV_PREFIX, prefix);
        Models.get(InstanceDatabaseModel.class).save(row);
    }

    private static Map<String, String> containerEnv(DockerClient docker, String handle)
            throws IOException {
        Map<String, Object> inspect = docker.inspectContainer(handle);
        Map<String, String> env = new LinkedHashMap<>();
        if (inspect.get("Config") instanceof Map<?, ?> config
                && config.get("Env") instanceof List<?> entries) {
            for (Object entry : entries) {
                String text = String.valueOf(entry);
                int eq = text.indexOf('=');
                if (eq > 0) {
                    env.put(text.substring(0, eq), text.substring(eq + 1));
                }
            }
        }
        return env;
    }

    private static void cleanUpDatabases(DatabaseService service, String... names) {
        for (String name : names) {
            try {
                service.destroy(name, true);
            } catch (Exception ignored) {
                // best effort; the assertions are the outcome
            }
            try {
                service.forceDestroyRecord(name);
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
    }

    /**
     * Take the engine down, and RECORD what could not be reclaimed for
     * {@link #tearDown} to answer for.
     */
    private static void cleanUpEngine(DockerClient docker, Integer engineId, String folder) {
        if (engineId != null) {
            String handle = null;
            try {
                Row row = Models.get(DatabaseEngineModel.class).findById(engineId);
                if (row != null) {
                    handle = DatabaseInstances.handleOf(EngineHost.ofEngine(row));
                }
            } catch (RuntimeException ignored) {
                // the row is already gone
            }
            try {
                DatabaseEngines.destroy(engineId, true);
            } catch (Exception refused) {
                try {
                    DatabaseEngines.forceDestroy(engineId);
                } catch (Exception ignored) {
                    // best effort
                }
            }
            if (handle != null && exists(docker, handle)) {
                leftovers.add(handle);
                try {
                    docker.removeContainer(handle, true);
                } catch (IOException ignored) {
                    // the daemon keeps it; the AfterAll assertion reports it
                }
            }
        }
        if (folder != null && folderExists(folder)) {
            leftovers.add(folder);
        }
    }
}
