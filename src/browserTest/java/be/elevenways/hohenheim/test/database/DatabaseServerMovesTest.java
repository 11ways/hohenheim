package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.server.database.DatabaseServerMoves;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The databases of an app that moves to another server, against a fake daemon standing in for both servers' engines:
 * a shared MySQL database is refused by name while the target engine holds its name or user unrecorded or it has
 * nowhere to be backed up, refused when such a name appears after the plan without anything being dropped, busy for
 * every other operation while its move holds it, and then backed up, landed, compared and switched, its old copy
 * dropped last; and the move's content fingerprint is never taken as empty, for every engine.
 *
 * AIDEV-NOTE: the copy through real engines (a dedicated Mongo, there and back) is AppMoveWithDatabasesLiveTest's;
 * this class proves on fakes what that one cannot reach in its budget: the shared landing, with the real commands.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DatabaseServerMovesTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String ROOT_PASSWORD = "Dsm.root-password-000001";
    private static final String PASSWORD = "Dsm.app-password-0000001";
    private static final ManagedDatabase.Engine MYSQL = ManagedDatabase.Engine.MYSQL;

    /**
     * A shared MySQL database moves with its app from one server's shared MySQL server to the other's, every refusal
     * asked before anything is made and the old copy dropped only once the new one is switched to.
     */
    @Test
    void aSharedDatabaseMovesWithItsAppAndNeverTouchesANameItDidNotMake() throws Exception {
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        DockerClient.overrideLocalTransportForTest(() -> daemon);
        try (DumpTargetFixture backups = DumpTargetFixture.install("dsm-backups")) {
            int src = HostFixtures.admittedDockerHost("dsm-src", 16_384);
            int dst = HostFixtures.admittedDockerHost("dsm-dst", 16_384);
            int srcEngine = engine("dsm-my-src", src);
            int dstEngine = engine("dsm-my-dst", dst);
            String srcHandle = EngineHandles.plantEngine(srcEngine, "dsm-my-src", "mysql",
                InstanceModel.STATUS_RUNNING, src);
            String dstHandle = EngineHandles.plantEngine(dstEngine, "dsm-my-dst", "mysql",
                InstanceModel.STATUS_RUNNING, dst);
            daemon.seedRunning(srcHandle);
            daemon.seedRunning(dstHandle);
            int databaseId = sharedDatabase("dsm-shop", src, srcEngine, "shopdb", "shopuser");
            int app = appRecord("dsm-app", src);
            link(app, databaseId);
            Row appRow = Models.get(InstanceModel.class).findById(app);
            DatabaseService service = new DatabaseService();
            DatabaseServerMoves moves = new DatabaseServerMoves(service);
            List<String> presence = MYSQL.logicalPresenceCommand("root", "shopdb", "shopuser");
            List<String> create = MYSQL.createLogicalCommand("root", "shopdb", "shopuser");
            List<String> drop = MYSQL.dropLogicalCommand("root", "shopdb", "shopuser", true);

            // 1. Its backup, the move's first step, has nowhere to go: refused by name, as a restore over it is.
            daemon.answerCommand(dstHandle, presence, 0, "0 0", "");
            setBackupTarget(databaseId, Integer.MAX_VALUE);
            assertRefusal(() -> moves.plan(appRow, dst, null), "migrate_database_no_backup",
                "step 1: a database that cannot be backed up does not move");
            setBackupTarget(databaseId, null);

            // 2. The target engine holds a database called shopdb that no record describes: refused before anything,
            //    naming the server and the name; the engine was only asked.
            daemon.answerCommand(dstHandle, presence, 0, "1 0", "");
            Violations unrecorded = assertRefusal(() -> moves.plan(appRow, dst, null),
                "migrate_database_name_unrecorded", "step 2: an unrecorded database on the target refuses the move");
            assertThat(List.of(String.valueOf(unrecorded.all().get(0).message().args().get("server")),
                    String.valueOf(unrecorded.all().get(0).message().args().get("name"))))
                .as("step 2: naming the server and the name").containsExactly("dsm-dst", "shopdb");

            // 3. Its user exists there unrecorded: refused naming the user, whose password nothing changed.
            daemon.answerCommand(dstHandle, presence, 0, "0 1", "");
            Violations role = assertRefusal(() -> moves.plan(appRow, dst, null),
                "migrate_database_name_unrecorded", "step 3: an unrecorded user on the target refuses the move");
            assertThat(String.valueOf(role.all().get(0).message().args().get("name")))
                .as("step 3: naming the user").isEqualTo("shopuser");
            assertThat(daemon.execsOn(dstHandle)).extracting(FakeDockerDaemon.Exec::command)
                .as("steps 1-3: the target engine was only asked, never written").containsOnly(presence);

            // 4. A database called shopdb appears on the target after the plan: the copy refuses it at the engine's
            //    lock, before its create, and the rollback drops nothing: what it never made stays whole.
            daemon.answerCommand(dstHandle, presence, 0, "0 0", "");
            DatabaseServerMoves.Plan raced = moves.plan(appRow, dst, null);
            daemon.answerCommand(dstHandle, presence, 0, "1 0", "");
            Throwable appeared = catchThrowable(() -> raced.holding(() -> {
                moves.copyAll(raced);
                return null;
            }));
            assertThat(appeared).as("step 4: the copy refuses the name that appeared").isInstanceOf(IOException.class)
                .hasMessageContaining("already exists");
            assertThat(moves.rollBackAll(appRow, dst)).as("step 4: the rollback has nothing to remove").isTrue();
            assertThat(daemon.execsOn(dstHandle)).extracting(FakeDockerDaemon.Exec::command)
                .as("step 4: nothing was created on the target, and nothing dropped").containsOnly(presence);
            assertThat(stampOf(databaseId)).as("step 4: the record was never stamped").isNull();
            Row backup = Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).first();
            assertThat(backup).as("step 4: the backup the copy took first stays in its Backups tab").isNotNull();

            // 5. The move holds the database: every other operation on it is refused busy, a changed plan is refused
            //    before anything stops, and the move then lands it, compares it, switches it and drops the old copy.
            daemon.clearCommandAnswers();
            daemon.answerCommand(dstHandle, presence, 0, "0 0", "");
            daemon.answerCommand(null, MYSQL.fingerprintCommand("root", "shopdb"), 0,
                "hohenheim-fingerprint\nshopdb.orders 3 9f2c", "");
            daemon.answerCommand(dstHandle, MYSQL.foreignOwnershipCommand("root", "shopdb", "shopuser"), 0, "0", "");
            int other = appRecord("dsm-other", src);
            int extra = sharedDatabase("dsm-extra", src, srcEngine, "extradb", "extrauser");
            daemon.answerCommand(dstHandle, MYSQL.logicalPresenceCommand("root", "extradb", "extrauser"), 0, "0 0",
                "");
            long backupsBefore = Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).count();
            int dstExecsBefore = daemon.execsOn(dstHandle).size();
            DatabaseServerMoves.Plan plan = moves.plan(appRow, dst, null);
            plan.holding(() -> {
                Map<String, Callable<?>> busy = new LinkedHashMap<>();
                busy.put("attaching it to another app", () -> link(other, databaseId));
                busy.put("changing its password", () -> {
                    service.changePassword(databaseId, "Dsm.new-password-0000002");
                    return null;
                });
                busy.put("taking a backup of it", () -> DatabaseBackups.backUp(service, "dsm-shop",
                    InstanceOperationLock.Contention.REFUSE));
                busy.put("restoring a backup into it", () -> DatabaseRestores.restoreInPlace(service,
                    backup.get(DatabaseDumpModel.ID)));
                busy.put("destroying it", () -> {
                    service.destroy("dsm-shop", false);
                    return null;
                });
                busy.put("moving it again", () -> moves.plan(appRow, dst, null).holding(() -> null));
                for (Map.Entry<String, Callable<?>> row : busy.entrySet()) {
                    Throwable refused;
                    try (Racers racers = Racers.named(row.getKey())) {
                        refused = racers.start(row.getKey(), row.getValue()).await(Duration.ofSeconds(30)).failure();
                    }
                    assertThat(refusedBusy(refused))
                        .withFailMessage("step 5: %s during the move is refused database_busy, got %s", row.getKey(),
                            refused)
                        .isTrue();
                }
                Row extraLink = link(app, extra);
                assertRefusal(() -> moves.requireCurrent(plan, appRow), "migrate_database_plan_changed",
                    "step 5: a database attached since the plan refuses the move before anything stops");
                Models.get(InstanceDatabaseModel.class).delete(extraLink);
                moves.requireCurrent(plan, appRow);

                moves.copyAll(plan);
                DatabaseServerMoves.switchAll(appRow, dst);
                moves.retireAll(appRow, dst);
                return null;
            });
            Row moved = Models.get(DatabaseModel.class).findById(databaseId);
            assertThat(List.of(String.valueOf((Object) moved.get(DatabaseModel.HOST_ID)),
                    String.valueOf((Object) moved.get(DatabaseModel.ENGINE_ID)),
                    String.valueOf((Object) moved.get(DatabaseModel.MOVE_SERVER_ID)),
                    String.valueOf((Object) moved.get(DatabaseModel.MOVE_ENGINE_ID))))
                .as("step 5: the record names the target server and its shared server, its stamp cleared")
                .containsExactly(String.valueOf(dst), String.valueOf(dstEngine), "null", "null");
            assertThat(Models.get(DatabaseDumpModel.class).find()
                    .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).count())
                .as("step 5: a backup of the database was taken first").isEqualTo(backupsBefore + 1);
            List<FakeDockerDaemon.Exec> landing = daemon.execsOn(dstHandle).subList(dstExecsBefore,
                daemon.execsOn(dstHandle).size());
            assertThat(landing).extracting(execution -> execution.command().size() > 3
                    && "hohenheim-restore".equals(execution.command().get(3)) ? List.of("restore")
                    : execution.command())
                .as("step 5: on the target: only probes while the move was planned and held, then the copy's probe,"
                    + " the create, the load from the backup, the fingerprint and the ownership check")
                .endsWith(presence, create, List.of("restore"),
                    MYSQL.fingerprintCommand("root", "shopdb"),
                    MYSQL.foreignOwnershipCommand("root", "shopdb", "shopuser"))
                .filteredOn(command -> !command.equals(presence)
                    && !command.equals(MYSQL.logicalPresenceCommand("root", "extradb", "extrauser")))
                .hasSize(4);
            assertThat(landing).filteredOn(execution -> execution.command().equals(create))
                .extracting(FakeDockerDaemon.Exec::env)
                .as("step 5: the user is created once, with the record's own password")
                .containsExactly(MYSQL.logicalEnv(ROOT_PASSWORD, PASSWORD));
            FakeDockerDaemon.Stdin loaded = daemon.stdins().get(daemon.stdins().size() - 1);
            assertThat(List.of(loaded.handle(), loaded.command().get(6), String.valueOf(loaded.bytes().length)))
                .as("step 5: the whole backup was loaded into shopdb on the target")
                .containsExactly(dstHandle, "shopdb", loaded.command().get(4));
            List<FakeDockerDaemon.Exec> left = daemon.execsOn(srcHandle);
            assertThat(left.get(left.size() - 1).command()).as("step 5: the old copy was dropped last")
                .isEqualTo(drop);
        } finally {
            DockerClient.overrideLocalTransportForTest(null);
            daemon.close();
        }
    }

    /**
     * The content fingerprint a move compares is never taken as empty, nor from a script that failed, for every
     * engine: the copy refuses on its old server before anything is backed up or made.
     */
    @ParameterizedTest
    @EnumSource(ManagedDatabase.Engine.class)
    void aFingerprintThatFailedOrCameBackEmptyRefusesTheCopy(ManagedDatabase.Engine engine) throws Exception {
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        DockerClient.overrideLocalTransportForTest(() -> daemon);
        try {
            String token = engine.token();
            int src = HostFixtures.admittedDockerHost("dsm-fp-src-" + token, 16_384);
            int dst = HostFixtures.admittedDockerHost("dsm-fp-dst-" + token, 16_384);
            boolean redis = engine == ManagedDatabase.Engine.REDIS;
            String user = redis ? "default" : "appuser";
            String database = redis ? "0" : "appdb";
            int databaseId = dedicatedDatabase("dsm-fp-" + token, token, src, database, user);
            String handle = EngineHandles.plant(databaseId, "dsm-fp-" + token, token, InstanceModel.STATUS_RUNNING,
                src);
            daemon.seedRunning(handle);
            DatabaseServerMoves.Plan plan = new DatabaseServerMoves.Plan(dst, null,
                List.of(new DatabaseServerMoves.Landing(databaseId, null)));
            DatabaseServerMoves moves = new DatabaseServerMoves(new DatabaseService());
            List<String> fingerprint = engine.fingerprintCommand(user, database);

            // 1. The script exits zero and prints nothing: no fingerprint, so nothing is compared or switched.
            daemon.answerCommand(handle, fingerprint, 0, "", "");
            assertThat(catchThrowable(() -> plan.holding(() -> {
                moves.copyAll(plan);
                return null;
            }))).as("step 1: an empty fingerprint refuses the copy").isInstanceOf(IOException.class)
                .hasMessageContaining("came back empty");

            // 2. A stage of the script fails: its exit refuses the copy as well.
            daemon.answerCommand(handle, fingerprint, 1, "", "hohenheim: no database " + database);
            assertThat(catchThrowable(() -> plan.holding(() -> {
                moves.copyAll(plan);
                return null;
            }))).as("step 2: a failed fingerprint refuses the copy").isInstanceOf(IOException.class)
                .hasMessageContaining("Could not fingerprint");

            assertThat(daemon.execsOn(handle)).extracting(FakeDockerDaemon.Exec::command)
                .as("steps 1-2: the old server ran the fingerprint only").containsExactly(fingerprint, fingerprint);
            assertThat(stampOf(databaseId)).as("steps 1-2: nothing was stamped").isNull();
            assertThat(Models.get(DatabaseDumpModel.class).find()
                    .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).count())
                .as("steps 1-2: and nothing backed up").isZero();
        } finally {
            DockerClient.overrideLocalTransportForTest(null);
            daemon.close();
        }
    }

    /** A shared MySQL database server on this server, its row only. */
    private static int engine(String name, int serverId) {
        Row row = Models.get(DatabaseEngineModel.class).createEmptyRow();
        row.set(DatabaseEngineModel.NAME, name);
        row.set(DatabaseEngineModel.ENGINE, MYSQL.token());
        row.set(DatabaseEngineModel.IMAGE, "mysql:8.4");
        row.set(DatabaseEngineModel.HOST_ID, serverId);
        row.set(DatabaseEngineModel.ROOT_USER, "root");
        row.set(DatabaseEngineModel.ROOT_PASSWORD, ROOT_PASSWORD);
        row.set(DatabaseEngineModel.MEMORY_LIMIT_MB, 1024);
        row.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseEngineModel.class).save(row);
        return row.get(DatabaseEngineModel.ID);
    }

    /** A logical MySQL database record on a shared server. */
    private static int sharedDatabase(String name, int serverId, int engineId, String dbName, String user) {
        Row row = record(name, MYSQL.token(), serverId, dbName, user);
        row.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_SHARED);
        row.set(DatabaseModel.ENGINE_ID, engineId);
        Models.get(DatabaseModel.class).save(row);
        return row.get(DatabaseModel.ID);
    }

    /** A database record of this engine with its own engine. */
    private static int dedicatedDatabase(String name, String engine, int serverId, String dbName, String user) {
        Row row = record(name, engine, serverId, dbName, user);
        Models.get(DatabaseModel.class).save(row);
        return row.get(DatabaseModel.ID);
    }

    private static Row record(String name, String engine, int serverId, String dbName, String user) {
        Row row = Models.get(DatabaseModel.class).createEmptyRow();
        row.set(DatabaseModel.NAME, name);
        row.set(DatabaseModel.ENGINE, engine);
        row.set(DatabaseModel.DB_NAME, dbName);
        row.set(DatabaseModel.DB_USER, user);
        row.set(DatabaseModel.DB_PASSWORD, PASSWORD);
        row.set(DatabaseModel.HOST_ID, serverId);
        row.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        return row;
    }

    private static int appRecord(String name, int serverId) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", TestImages.ALPINE);
        settings.put("command", "sleep 3600");
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.HOST_ID, serverId);
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static Row link(int instanceId, int databaseId) {
        Row row = Models.get(InstanceDatabaseModel.class).createEmptyRow();
        row.set(InstanceDatabaseModel.INSTANCE_ID, instanceId);
        row.set(InstanceDatabaseModel.DATABASE_ID, databaseId);
        Models.get(InstanceDatabaseModel.class).save(row);
        return row;
    }

    private static void setBackupTarget(int databaseId, @Nullable Integer targetId) {
        Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(databaseId))
            .assign(DatabaseModel.BACKUP_TARGET_ID, targetId).updateAll();
    }

    private static @Nullable Object stampOf(int databaseId) {
        return Models.get(DatabaseModel.class).findById(databaseId).get(DatabaseModel.MOVE_SERVER_ID);
    }

    /** @return whether the throwable, or one it wraps, is the {@code database_busy} refusal */
    private static boolean refusedBusy(@Nullable Throwable thrown) {
        for (Throwable at = thrown; at != null; at = at.getCause()) {
            if (at instanceof DomainRefusal refusal && refusal.is(HohenheimRefusalReason.DATABASE_BUSY)) {
                return true;
            }
        }
        return false;
    }

    private static Violations assertRefusal(Runnable action, String key, String description) {
        Throwable thrown = catchThrowable(action::run);
        assertThat(thrown).as(description + " -- as a Violations refusal").isInstanceOf(Violations.class);
        Violations violations = (Violations) thrown;
        assertThat(violations.all().get(0).message().key()).as(description + " -- the refusal key").isEqualTo(key);
        return violations;
    }
}
