package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The databases an app takes along to another server, against REAL engines on this machine's Docker: each engine's
 * size answer for known data or its refusal in words, a MongoDB, a MySQL and a PostgreSQL database dumped with their
 * fingerprint, landed as their own engine of the same image and read there with the name, user and password kept and
 * their floating-point values as the dump says them, a row changed after the dump told by the fingerprint, a landing
 * whose fingerprint does not match taken back to nothing, and a move back over the leftover setting the leftover's
 * database aside and giving it back, rows and login, when that landing fails.
 *
 * AIDEV-NOTE: one install stands in for both servers. Its source half (outgoing, dump, leaveBehind) and its target
 * half (requireReceivable, land, takeBack) run against real engines here, the source destroyed once dumped since one
 * install holds one record of a name. The engines are dedicated and ephemeral: a shared database server and a
 * persistent engine keep their data in a Hohenheim folder, which only a btrfs or ZFS volume root holds, and this
 * lane's machine has neither (LiveLane.requireLocalVolumeRoot). The shared landing on real engines and the hop between
 * two installs are the rehearsal on two real servers.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Execution(ExecutionMode.SAME_THREAD) // the rows share one control plane and this machine's daemon
@Tag("slow") // live lane: needs the local Docker daemon and its engine images
class CarriedDatabasesLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The keys a move's archive is written under, which its dumps are sealed under too. */
    private static final BackupKeys MOVE_KEYS = BackupKeys.single("move-pxd", new SecretKeySpec(new byte[32], "AES"));

    private static final String MONGO_IMAGE = "mongo:7";
    /** The office's source engine is 8.0: its dumps restore only into 8. */
    private static final String MONGO_8_IMAGE = "mongo:8.0";
    private static final String MONGO_MEASURE = "db.measures.insertMany([{n: 1, f: 0.1, d: 1 / 3,"
        + " c: NumberDecimal('0.3333333333')}, {n: 2, f: 1e-7, d: 1e-7, c: NumberDecimal('0.0000001')},"
        + " {n: 3, f: 0.123456789, d: 1.7976931348623157e308, c: NumberDecimal('12345678901234567890.1234567890')},"
        + " {n: 4, f: 16777217, d: 9007199254740993, c: NumberDecimal('-0.5')}]); print('ok')";
    private static final String MONGO_MEASURED =
        "print(EJSON.stringify(db.measures.find({}, {_id: 0}).sort({n: 1}).toArray(), {relaxed: false}))";
    private static final String MONGO_CHANGE = "db.measures.updateOne({n: 1}, {$set: {d: 2}}); print('ok')";
    private static final String MONGO_NUMBERS =
        "print(db.things.find({}, {_id: 0}).sort({n: 1}).toArray().map(d => d.n).join(','))";
    private static final String MYSQL_IMAGE = "mysql:8.0";
    private static final String POSTGRES_IMAGE = "postgres:17-alpine";
    private static final String REDIS_IMAGE = "redis:7-alpine";

    /** What each size row writes: 4000 rows (documents, keys) of 1000 bytes each. */
    private static final int ROWS = 4000;
    private static final long DATA_BYTES = ROWS * 1000L;

    private static final String STAMP = Long.toString(System.nanoTime() % 1_000_000_000L);

    private static SqlDatasource datasource;
    private static PrivateNetns netns;
    private static DockerClient docker;

    @BeforeAll
    static void setUp() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(Path.of(DockerClient.DEFAULT_SOCKET)),
            "Docker socket not present");
        docker = new DockerClient();
        for (String image : List.of(MONGO_IMAGE, MONGO_8_IMAGE, MYSQL_IMAGE, POSTGRES_IMAGE, REDIS_IMAGE,
                TestImages.ALPINE)) {
            LiveLane.requireImage(docker, image);
        }
        netns = PrivateNetns.installEnforcing();
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: the instance tier refuses to deploy unprotected");
        datasource = APP.database();
        Db.run(datasource, HostFixtures::admitLocal);
    }

    @AfterAll
    static void tearDown() {
        if (datasource != null) {
            Db.run(datasource, () -> {
                DatabaseService service = new DatabaseService();
                for (Row database : Models.get(DatabaseModel.class).find().noCache().all()) {
                    try {
                        service.destroyById(database.get(DatabaseModel.ID), true);
                    } catch (IOException | RuntimeException kept) {
                        System.out.println("=== cleanup: database " + database.get(DatabaseModel.NAME) + " -> "
                            + kept.getMessage());
                    }
                }
            });
        }
        PrivateNetns.uninstall(netns);
        netns = null;
    }

    /** One engine's size answer, each a row; the last one's engine is stopped and cannot answer. */
    enum Measured {
        POSTGRES(ManagedDatabase.Engine.POSTGRES, POSTGRES_IMAGE),
        MYSQL(ManagedDatabase.Engine.MYSQL, MYSQL_IMAGE),
        MONGO(ManagedDatabase.Engine.MONGO, MONGO_IMAGE),
        MONGO_8(ManagedDatabase.Engine.MONGO, MONGO_8_IMAGE),
        REDIS(ManagedDatabase.Engine.REDIS, REDIS_IMAGE),
        UNANSWERED(ManagedDatabase.Engine.MONGO, MONGO_IMAGE);

        final ManagedDatabase.Engine engine;
        final String image;

        Measured(ManagedDatabase.Engine engine, String image) {
            this.engine = engine;
            this.image = image;
        }
    }

    /**
     * A database holding 4000 rows of 1000 bytes is measured by its own engine as the move's check measures it: at
     * least the data put in and at most twice it plus the engine's own 16 MiB; an engine that is stopped cannot
     * answer and the move is refused in words before anything stops.
     *
     * AIDEV-NOTE: the Redis row asks the engine's answer straight (DatabaseService.measure): a move refuses an
     * ephemeral Redis before it measures (its restore needs a restart it does not survive), and only an ephemeral
     * engine runs on this lane's machine.
     */
    @ParameterizedTest
    @EnumSource(Measured.class)
    void eachEngineMeasuresItsDatabaseOrTheMoveIsRefused(Measured row) {
        Db.run(datasource, () -> {
            DatabaseService service = new DatabaseService();
            String name = "pxdsize" + row.name().toLowerCase() + STAMP;
            String password = "pxd-size-" + STAMP;
            Integer app = null;
            try {
                // 1. A database of the engine holding known data, used by an app.
                service.create(name, row.engine, row.image, "sizeuser", password, "sizedb", true,
                    HostService.LOCAL_HOST_NAME, ResourceLimits.none(), DatabaseModel.PLACEMENT_DEDICATED);
                Row database = Models.get(DatabaseModel.class).findByName(name);
                fill(row.engine, database, password);
                app = appRecord("pxd-size-app-" + row.name().toLowerCase() + STAMP);
                attach(app, database.get(DatabaseModel.ID), "SIZE");
                Row appRow = Models.get(InstanceModel.class).findById(app);

                if (row == Measured.UNANSWERED) {
                    // 2. Its engine stopped: it cannot answer, and the move is refused in those words.
                    DatabaseInstances.stop(EngineHost.dedicated(database));
                    Throwable refused = catchThrowable(() -> CarriedDatabases.outgoing(appRow));
                    System.out.println("=== UNANSWERED: " + refused);
                    assertThat(refused).as("step 2: refused in words").isInstanceOf(Violations.class);
                    assertThat(((Violations) refused).all().get(0).message().key()).as("step 2: as unmeasured")
                        .isEqualTo("move_server_database_unmeasured");
                    return;
                }
                // 2. Its engine's answer, as the move's check asks it.
                EngineHost host = EngineHost.dedicated(database);
                long bytes = row == Measured.REDIS
                    ? service.measure(host, service.handleOf(database, host), "sizedb")
                    : CarriedDatabases.outgoing(appRow).bytes();
                System.out.println("=== " + row + ": " + DATA_BYTES + " bytes put in, the engine answered " + bytes);
                assertThat(bytes).as("step 2: at least the data put in").isGreaterThanOrEqualTo(DATA_BYTES);
                assertThat(bytes).as("step 2: and within twice it plus the engine's own")
                    .isLessThanOrEqualTo(2 * DATA_BYTES + 16L * 1024 * 1024);
                if (row == Measured.REDIS) {
                    // 3. Redis is compared by its data, never its key count: a value changed in place (the same
                    //    key, the same length) moves its fingerprint, and the value put back answers it again.
                    String handle = service.handleOf(database, host);
                    String before = service.fingerprint(host, handle, "sizedb");
                    redis(handle, password, "SET", "k1", "y".repeat(1000));
                    String changed = service.fingerprint(host, handle, "sizedb");
                    redis(handle, password, "SET", "k1", "x".repeat(1000));
                    String back = service.fingerprint(host, handle, "sizedb");
                    System.out.println("=== REDIS: fingerprinted " + before.replace('\n', '|') + "; changed "
                        + changed.replace('\n', '|'));
                    assertThat(before).as("step 3: every key's digest beside the count")
                        .matches("(?s)hohenheim-fingerprint\\ndb0 keys=" + ROWS + " sha1=[0-9a-f]{40}");
                    assertThat(List.of(changed.equals(before), back.equals(before)))
                        .as("step 3: a changed value moves it, the value put back answers it again")
                        .containsExactly(false, true);
                }
            } catch (Exception failed) {
                throw new AssertionError(failed);
            } finally {
                removeApp(app);
                destroy(service, name);
            }
        });
    }

    /**
     * The engines of his sites a move carries, each a row of the carry journey with what its client writes and reads:
     * measures whose floating-point values do not survive a short print (0.1, 1/3, 1e-7, a large value, an integer a
     * FLOAT cannot hold), one of them changed, and the numbers of its rows. MongoDB walks the move back too.
     */
    enum Carried {
        MONGO(ManagedDatabase.Engine.MONGO, MONGO_IMAGE, "admin", MONGO_MEASURE, MONGO_MEASURED, MONGO_CHANGE,
            MONGO_NUMBERS),
        MONGO_8(ManagedDatabase.Engine.MONGO, MONGO_8_IMAGE, "admin", MONGO_MEASURE, MONGO_MEASURED, MONGO_CHANGE,
            MONGO_NUMBERS),
        MYSQL(ManagedDatabase.Engine.MYSQL, MYSQL_IMAGE, null,
            "CREATE TABLE measures (n INT PRIMARY KEY, f FLOAT, d DOUBLE, c DECIMAL(30,10)); INSERT INTO measures"
                + " VALUES (1, 0.1, 1e0 / 3, 1 / 3), (2, 1e-7, 1e-7, 0.0000001), (3, 0.123456789,"
                + " 1.7976931348623157e300, 12345678901234567890.1234567890), (4, 16777217, 9007199254740993, -0.5);",
            "SELECT n, f, d, c FROM measures ORDER BY n",
            "UPDATE measures SET d = 2 WHERE n = 1;",
            "SELECT GROUP_CONCAT(n ORDER BY n) FROM things"),
        POSTGRES(ManagedDatabase.Engine.POSTGRES, POSTGRES_IMAGE, null,
            "CREATE TABLE measures (n INT PRIMARY KEY, f REAL, d DOUBLE PRECISION, c NUMERIC(30,10)); INSERT INTO"
                + " measures VALUES (1, 0.1, 1e0 / 3, 1.0 / 3), (2, 1e-7, 1e-7, 0.0000001), (3, 0.123456789,"
                + " 1.7976931348623157e300, 12345678901234567890.1234567890), (4, 16777217, 9007199254740993, -0.5);",
            "SELECT n, f, d, c FROM measures ORDER BY n",
            "UPDATE measures SET d = 2 WHERE n = 1;",
            "SELECT string_agg(n::text, ',' ORDER BY n) FROM things");

        final ManagedDatabase.Engine engine;
        final String image;

        /** The database its own user authenticates in, null for the one it uses. */
        final String authDatabase;

        /** Writes the measures; reads them back as the client prints them; changes one of them. */
        final String measure;
        final String measured;
        final String change;

        /** Reads the numbers of the rows "things" holds, in order, comma-separated. */
        final String numbers;

        Carried(ManagedDatabase.Engine engine, String image, String authDatabase, String measure, String measured,
                String change, String numbers) {
            this.engine = engine;
            this.image = image;
            this.authDatabase = authDatabase;
            this.measure = measure;
            this.measured = measured;
            this.change = change;
            this.numbers = numbers;
        }
    }

    /**
     * A database moves with its app as its own engine of the same image: measured, dumped with its fingerprint, its
     * engine stopped where it left, landed and compared, read with the kept login under its name and code and its
     * floating-point values as the dump says them, though MySQL's stored floats differ in bits its dump does not print;
     * a row changed there no longer fingerprints as the dump did; taken back to no record and no engine; a landing
     * whose fingerprint differs taken back to nothing. MongoDB then moves back over the leftover: a landing that fails
     * gives the leftover's database back with its own rows, one that succeeds replaces it.
     */
    @ParameterizedTest
    @EnumSource(Carried.class)
    void aDatabaseIsCarriedAndComparedOnARealEngine(Carried row) {
        Db.run(datasource, () -> {
            try {
                carryJourney(row);
            } catch (Exception failed) {
                throw new AssertionError(failed);
            }
        });
    }

    private static void carryJourney(Carried row) throws Exception {
        DatabaseService service = new DatabaseService();
        String kind = row.name().toLowerCase();
        String name = "pxdshop" + kind + STAMP;
        String password = "pxd-shop-" + STAMP;
        String dbName = "shop" + kind;
        String user = "shopuser" + kind;
        Login login = new Login(user, password, dbName, row.authDatabase == null ? dbName : row.authDatabase);
        List<Integer> apps = new ArrayList<>();
        Path folder = Files.createTempDirectory("pxd-carry-");
        try {
            // 1. An app uses its database, holding rows 1 to 3 and the measures; MySQL's stored measures checksummed.
            service.create(name, row.engine, row.image, user, password, dbName, true, HostService.LOCAL_HOST_NAME,
                ResourceLimits.none(), DatabaseModel.PLACEMENT_DEDICATED);
            Row source = Models.get(DatabaseModel.class).findByName(name);
            int sourceId = source.get(DatabaseModel.ID);
            String code = RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID, String.valueOf(sourceId));
            write(row, handleOf(sourceId), login, 1, 2, 3);
            talk(row, handleOf(sourceId), login, row.measure);
            String measuredHere = talk(row, handleOf(sourceId), login, row.measured);
            String checksumHere = row.engine == ManagedDatabase.Engine.MYSQL
                ? talk(row, handleOf(sourceId), login, "CHECKSUM TABLE measures") : null;
            int app = appRecord("pxd-shop-app-" + kind + STAMP);
            apps.add(app);
            attach(app, sourceId, "SHOP");
            Row appRow = Models.get(InstanceModel.class).findById(app);

            // 2. Where it leaves: measured, dumped with its fingerprint, its engine stopped as the app goes to the
            //    trash; its delete for good there removes it with its engine, which frees the name for the landing as
            //    only one install stands for both servers here.
            CarriedDatabases.Outgoing outgoing = CarriedDatabases.outgoing(appRow);
            System.out.println("=== " + row + ": measured " + outgoing.bytes() + " bytes");
            List<Map<String, Object>> plan = outgoing.plan();
            Map<String, Object> moved = new LinkedHashMap<>();
            Map<String, Path> dumps = outgoing.holding(() -> outgoing.dump(folder.resolve("out"), moved, MOVE_KEYS));
            System.out.println("=== " + row + ": dumped at fingerprint " + String.valueOf(CarriedDatabases.listed(
                moved.get(CarriedDatabases.DATABASES)).get(0).get("fingerprint")).replace('\n', '|'));
            CarriedDatabases.Dumps fromArchive = file -> Files.copy(dumps.get(BackupArchive.MOVED_PREFIX + file),
                folder.resolve("landing-" + file), StandardCopyOption.REPLACE_EXISTING);
            assertRefusal(() -> CarriedDatabases.requireReceivable(plan, HostModel.localHostId(), null, null, "app"),
                "move_server_database_name_taken", "step 2: its name held here");
            assertThat(CarriedDatabases.leaveBehind(appRow)).as("step 2: left behind").containsExactly(name);
            assertThat(DatabaseInstances.liveStatus(EngineHost.dedicated(source)).running())
                .as("step 2: the engine it left is stopped").isFalse();
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
                .assign(InstanceModel.MOVE_TO, "elsewhere").updateAll();
            Row leftBehind = InstanceModel.SOFT_DELETE.trash(Models.get(InstanceModel.class).findById(app));
            EngineHost sourceHost = EngineHost.dedicated(source);
            assertThat(CarriedDatabases.purgeLeftBehind(leftBehind)).as("step 2: its delete for good there removes it")
                .containsExactly(name);
            assertThat(DatabaseInstances.ownedOn(sourceHost)).as("step 2: with its engine").isNull();
            CarriedDatabases.requireReceivable(plan, HostModel.localHostId(), null, null, "app");

            // 3. Landed for the arriving app as its own engine of the same image, compared, and read with the kept
            //    login under its name and code.
            int arrival = appRecord("pxd-shop-arrival-" + kind + STAMP);
            apps.add(arrival);
            CarriedDatabases.Landing landing = new CarriedDatabases.Landing();
            CarriedDatabases.land(moved, fromArchive, MOVE_KEYS, arrival, HostModel.localHostId(), null,
                folder.resolve("aside"), landing);
            int landedId = landing.made().get(0);
            Row landed = Models.get(DatabaseModel.class).findById(landedId);
            String readThere = talk(row, handleOf(landedId), login, row.numbers);
            System.out.println("=== " + row + ": read on the landed engine with the kept login: " + readThere);
            assertThat(List.of(String.valueOf((Object) landed.get(DatabaseModel.NAME)),
                    String.valueOf(RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID, String.valueOf(landedId))),
                    String.valueOf((Object) landed.get(DatabaseModel.PLACEMENT)),
                    String.valueOf((Object) landed.get(DatabaseModel.IMAGE)),
                    String.valueOf((Object) landed.get(DatabaseModel.DB_USER)),
                    String.valueOf((Object) landed.get(DatabaseModel.DB_PASSWORD)), readThere))
                .as("step 3: its name, code, placement, image, user and password kept; the rows read there")
                .containsExactly(name, code, DatabaseModel.PLACEMENT_DEDICATED, row.image, user, password, "1,2,3");
            String measuredThere = talk(row, handleOf(landedId), login, row.measured);
            System.out.println("=== " + row + ": the measures where they left: " + measuredHere.replace('\n', '|')
                + "; where they landed: " + measuredThere.replace('\n', '|'));
            assertThat(measuredThere).as("step 3: the measures read there as the dump says them, as where they left")
                .isEqualTo(measuredHere);
            if (checksumHere != null) {
                String checksumThere = talk(row, handleOf(landedId), login, "CHECKSUM TABLE measures");
                System.out.println("=== " + row + ": CHECKSUM TABLE where they left " + checksumHere
                    + ", where they landed " + checksumThere);
                assertThat(checksumThere).as("step 3: though the stored floats differ in bits the dump does not print")
                    .isNotEqualTo(checksumHere);
            }

            // 4. A row changed after the dump: the landed database no longer fingerprints as the dump travelled,
            //    which is the comparison its landing makes.
            EngineHost landedHost = EngineHost.dedicated(landed);
            talk(row, handleOf(landedId), login, row.change);
            String carriedFingerprint = String.valueOf(CarriedDatabases.listed(moved.get(CarriedDatabases.DATABASES))
                .get(0).get("fingerprint"));
            String changedFingerprint = service.fingerprint(landedHost, service.handleOf(landed, landedHost), dbName);
            System.out.println("=== " + row + ": the fingerprint after a changed row: "
                + changedFingerprint.replace('\n', '|'));
            assertThat(changedFingerprint).as("step 4: a changed row no longer fingerprints as the dump did")
                .isNotEqualTo(carriedFingerprint);

            // 5. Taken back, as a landing that fails later is once its app was taken back: no record and no engine.
            takenBack(arrival);
            CarriedDatabases.takeBack(landing);
            assertThat(List.of(Models.get(DatabaseModel.class).findById(landedId) == null,
                    DatabaseInstances.ownedOn(landedHost) == null))
                .as("step 5: no record and no engine").containsExactly(true, true);

            // 6. A landing whose fingerprint does not match fails, and its take-back leaves nothing.
            int mismatched = appRecord("pxd-shop-mismatch-" + kind + STAMP);
            apps.add(mismatched);
            CarriedDatabases.Landing failing = new CarriedDatabases.Landing();
            Throwable differs = catchThrowable(() -> CarriedDatabases.land(tampered(moved), fromArchive, MOVE_KEYS,
                mismatched,
                HostModel.localHostId(), null, folder.resolve("aside"), failing));
            System.out.println("=== " + row + ": the mismatched landing said: " + differs);
            assertThat(differs).as("step 6: refused by its fingerprint").hasMessageContaining("fingerprint");
            List<EngineHost> made = new ArrayList<>();
            for (Integer id : failing.made()) {
                made.add(EngineHost.dedicated(Models.get(DatabaseModel.class).findById(id)));
            }
            takenBack(mismatched);
            CarriedDatabases.takeBack(failing);
            assertThat(List.of(Models.get(DatabaseModel.class).findByName(name) == null,
                    made.stream().allMatch(host -> DatabaseInstances.ownedOn(host) == null)))
                .as("step 6: no record and no engine").containsExactly(true, true);
            if (row != Carried.MONGO) {
                return;
            }

            // 7. A move back over the leftover: a copy that landed is the leftover in the trash, holding a row 4 of
            //    its own; a landing that fails sets it aside and gives it back with its own rows and login.
            int leftoverApp = appRecord("pxd-shop-leftover-" + kind + STAMP);
            apps.add(leftoverApp);
            CarriedDatabases.Landing kept = new CarriedDatabases.Landing();
            CarriedDatabases.land(moved, fromArchive, MOVE_KEYS, leftoverApp, HostModel.localHostId(), null,
                folder.resolve("aside"), kept);
            write(row, handleOf(kept.made().get(0)), login, 4);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(leftoverApp))
                .assign(InstanceModel.MOVE_TO, "elsewhere").updateAll();
            Row leftover = InstanceModel.SOFT_DELETE.trash(Models.get(InstanceModel.class).findById(leftoverApp));
            CarriedDatabases.requireReceivable(plan, HostModel.localHostId(), null, leftover, "app");
            int back = appRecord("pxd-shop-back-" + kind + STAMP);
            apps.add(back);
            CarriedDatabases.Landing overLeftover = new CarriedDatabases.Landing();
            assertThat(catchThrowable(() -> CarriedDatabases.land(tampered(moved), fromArchive, MOVE_KEYS, back,
                HostModel.localHostId(), leftover, folder.resolve("aside"), overLeftover)))
                .as("step 7: the landing over the leftover fails").hasMessageContaining("fingerprint");
            takenBack(back);
            CarriedDatabases.takeBack(overLeftover);
            // The leftover is in the trash, so the database given back to it is in the trash with it, its own engine
            // kept there beside it (DatabaseInstances.keptBy), which serves no app and is reached by its own handle.
            //
            // AIDEV-NOTE: the leftover's engine is left running here, never stopped as a move away stops it: this
            // lane's engines are ephemeral (tmpfs), and a stopped one would have lost the row 4 this step reads.
            Row givenBack = Models.get(DatabaseModel.class).find().withTrashed().noCache()
                .where(DatabaseModel.NAME.eq(name)).first();
            assertThat(List.of(givenBack != null, givenBack != null && DatabaseModel.SOFT_DELETE.isTrashed(givenBack)))
                .as("step 7: the leftover's database is back under its name, in the trash with the leftover")
                .containsExactly(true, true);
            int givenBackId = givenBack.get(DatabaseModel.ID);
            Row keptEngine = DatabaseInstances.keptBy(EngineHost.dedicated(givenBack));
            assertThat(keptEngine).as("step 7: its engine kept in the trash beside it").isNotNull();
            String readBack = talk(row, ControllerScope.handle(ControllerScope.KIND_INSTANCE,
                keptEngine.get(InstanceModel.ID)), login, row.numbers);
            System.out.println("=== " + row + ": the leftover's database given back reads " + readBack);
            assertThat(List.of(readBack, String.valueOf((Object) Models.get(InstanceDatabaseModel.class).find()
                    .where(InstanceDatabaseModel.DATABASE_ID.eq(givenBackId)).first()
                    .get(InstanceDatabaseModel.INSTANCE_ID))))
                .as("step 7: with its own rows, read with its login, attached to the leftover")
                .containsExactly("1,2,3,4", String.valueOf(leftoverApp));

            // 8. A landing over the leftover that succeeds: the arriving rows there, the leftover's copy gone.
            int again = appRecord("pxd-shop-again-" + kind + STAMP);
            apps.add(again);
            CarriedDatabases.Landing overAgain = new CarriedDatabases.Landing();
            CarriedDatabases.land(moved, fromArchive, MOVE_KEYS, again, HostModel.localHostId(), leftover,
                folder.resolve("aside"), overAgain);
            assertThat(List.of(String.valueOf(Models.get(DatabaseModel.class).find().withTrashed()
                    .noCache().where(DatabaseModel.ID.eq(givenBackId)).first() == null),
                    talk(row, handleOf(overAgain.made().get(0)), login, row.numbers)))
                .as("step 8: the leftover's copy gone, the arriving rows there").containsExactly("true", "1,2,3");
            takenBack(again);
            CarriedDatabases.takeBack(overAgain.made());
        } finally {
            for (Integer app : apps) {
                removeApp(app);
            }
            destroy(service, name);
            FileTrees.deleteQuietly(folder);
        }
    }

    // -- the world ----------------------------------------------------------------------------------------------

    /** @return the moved part with every database's fingerprint replaced by one its dump was never taken at */
    private static Map<String, Object> tampered(Map<String, Object> moved) {
        Map<String, Object> copy = new LinkedHashMap<>(moved);
        List<Map<String, Object>> databases = new ArrayList<>();
        for (Map<String, Object> database : CarriedDatabases.listed(moved.get(CarriedDatabases.DATABASES))) {
            Map<String, Object> changed = new LinkedHashMap<>(database);
            changed.put("fingerprint", "hohenheim-fingerprint\nnot-what-was-dumped");
            databases.add(changed);
        }
        copy.put(CarriedDatabases.DATABASES, databases);
        return copy;
    }

    private static int appRecord(String name) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", TestImages.ALPINE);
        settings.put("command", "sleep 3600");
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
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

    /** The arriving app put out of use, as a failed landing takes its record back before its databases. */
    private static void takenBack(int app) {
        InstanceModel.SOFT_DELETE.trash(Models.get(InstanceModel.class).findById(app));
    }

    private static void removeApp(Integer app) {
        if (app == null) {
            return;
        }
        Models.get(InstanceDatabaseModel.class).find().where(InstanceDatabaseModel.INSTANCE_ID.eq(app)).delete();
        HardDeletes.byId(Models.get(InstanceModel.class), app);
    }

    private static void destroy(DatabaseService service, String name) {
        try {
            Row database = Models.get(DatabaseModel.class).findByName(name);
            if (database != null) {
                Models.get(InstanceDatabaseModel.class).find()
                    .where(InstanceDatabaseModel.DATABASE_ID.eq(database.get(DatabaseModel.ID))).delete();
                service.destroyById(database.get(DatabaseModel.ID), true);
            }
        } catch (IOException | RuntimeException kept) {
            System.out.println("=== cleanup: database " + name + " -> " + kept.getMessage());
        }
    }

    private static void assertRefusal(Runnable action, String key, String description) {
        Throwable thrown = catchThrowable(action::run);
        System.out.println("=== " + description + ": " + thrown);
        assertThat(thrown).as(description + " -- as a Violations refusal").isInstanceOf(Violations.class);
        assertThat(((Violations) thrown).all().get(0).message().key()).as(description + " -- the refusal key")
            .isEqualTo(key);
    }

    // -- the engines, through their own clients ----------------------------------------------------------------------

    private static String handleOf(int databaseId) {
        String handle = DatabaseInstances.handleOf(databaseId);
        assertThat(handle).as("database %s has an engine", databaseId).isNotNull();
        return handle;
    }

    /** How the app logs in: its user and password, its database and the database it authenticates in. */
    private record Login(String user, String password, String database, String authDatabase) {
    }

    /** Writes rows (documents) of these numbers into the table (collection) "things", logged in as the app is. */
    private static void write(Carried row, String handle, Login login, int... numbers) throws IOException {
        boolean mongo = row.engine == ManagedDatabase.Engine.MONGO;
        StringBuilder values = new StringBuilder();
        for (int number : numbers) {
            values.append(values.isEmpty() ? "" : ",").append(mongo ? "{n: " + number + "}" : "(" + number + ")");
        }
        talk(row, handle, login, mongo ? "db.things.insertMany([" + values + "]); print('ok')"
            : "CREATE TABLE IF NOT EXISTS things (n INT PRIMARY KEY); INSERT INTO things VALUES " + values + ";");
    }

    /** @return what the engine's own client printed for the script (mongosh) or statements (SQL), logged in as the app */
    private static String talk(Carried row, String handle, Login login, String script) throws IOException {
        return switch (row.engine) {
            case MONGO -> mongo(handle, login.user(), login.password(), login.database(), login.authDatabase(), script);
            case MYSQL -> ok(docker.exec(handle, List.of("mysql", "-h", "127.0.0.1", "-u", login.user(),
                login.database(), "-N", "-B", "-e", script), List.of("MYSQL_PWD=" + login.password())));
            case POSTGRES -> ok(docker.exec(handle, List.of("psql", "-v", "ON_ERROR_STOP=1", "-q", "-h", "127.0.0.1",
                "-U", login.user(), "-d", login.database(), "-tA", "-c", script),
                List.of("PGPASSWORD=" + login.password())));
            case REDIS -> throw new IllegalArgumentException("a Redis database carries no rows of a table");
        };
    }

    /** Fills a database with 4000 rows (documents, keys) of 1000 bytes, logged in as the app is. */
    private static void fill(ManagedDatabase.Engine engine, Row database, String password) throws IOException {
        String handle = handleOf(database.get(DatabaseModel.ID));
        switch (engine) {
            case POSTGRES -> ok(docker.exec(handle, List.of("psql", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-U",
                "sizeuser", "-d", "sizedb", "-c", "CREATE TABLE things AS SELECT g AS n, repeat('x', 1000) AS pad"
                    + " FROM generate_series(1, " + ROWS + ") g"), List.of("PGPASSWORD=" + password)));
            case MYSQL -> ok(docker.exec(handle, List.of("mysql", "-h", "127.0.0.1", "-u", "sizeuser", "sizedb", "-e",
                "SET SESSION cte_max_recursion_depth = " + (ROWS + 1) + "; CREATE TABLE things (n INT PRIMARY KEY,"
                    + " pad VARCHAR(1000)); INSERT INTO things WITH RECURSIVE s(n) AS (SELECT 1 UNION ALL SELECT n + 1"
                    + " FROM s WHERE n < " + ROWS + ") SELECT n, REPEAT('x', 1000) FROM s;"),
                List.of("MYSQL_PWD=" + password)));
            case MONGO -> mongo(handle, "sizeuser", password, "sizedb", "admin",
                "db.things.insertMany(Array.from({length: " + ROWS + "}, (_, i) => ({n: i, pad: 'x'.repeat(1000)})));"
                    + " print('ok')");
            case REDIS -> ok(docker.exec(handle, List.of("redis-cli", "--no-auth-warning", "-a", password, "EVAL",
                "for i = 1, " + ROWS + " do redis.call('SET', 'k' .. i, string.rep('x', 1000)) end return 'ok'", "0"),
                List.of()));
        }
    }

    /** Runs one command on a Redis engine with its password, which must answer OK. */
    private static void redis(String handle, String password, String... command) throws IOException {
        List<String> argv = new ArrayList<>(List.of("redis-cli", "--no-auth-warning", "-a", password));
        argv.addAll(List.of(command));
        assertThat(ok(docker.exec(handle, argv, List.of()))).as("redis answered %s", List.of(command))
            .isEqualTo("OK");
    }

    /** A mongosh conversation inside the engine over the URL shape the product gives an app. */
    private static String mongo(String handle, String user, String password, String database, String authDatabase,
                                String script) throws IOException {
        String uri = "mongodb://" + user + ":" + password + "@127.0.0.1:27017/" + database + "?authSource="
            + authDatabase;
        return ok(docker.exec(handle, List.of("mongosh", uri, "--quiet", "--eval", script), List.of()));
    }

    private static String ok(DockerClient.ExecResult result) {
        assertThat(result.exitCode()).withFailMessage("the engine's client failed: %s %s", result.stdout(),
            result.stderr()).isZero();
        return result.stdout().trim();
    }
}
