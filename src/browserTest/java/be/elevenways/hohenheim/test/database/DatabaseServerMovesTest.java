package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.cms.DatabaseParts;
import be.elevenways.hohenheim.server.database.CarriedDatabases;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.server.database.DatabaseServerMoves;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstancePurges;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.testsupport.text.InOrder;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The databases of an app that moves to another server, against a fake daemon standing in for both servers' engines:
 * a shared MySQL database is refused by name while the target engine holds its name or user unrecorded or it has
 * nowhere to be backed up, refused when such a name appears after the plan without anything being dropped, busy for
 * every other operation while its move holds it, and then backed up, landed, compared and switched, its old copy
 * dropped last; the same database carried to another server of the cluster (CarriedDatabases), refused there in
 * its words, landed under its code and taken back; the move's content fingerprint is never taken as empty; and an old
 * engine a move could not remove is named on the database's read and removed by its own call, never while it serves.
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
    private static final ManagedDatabase.Engine POSTGRES = ManagedDatabase.Engine.POSTGRES;

    /** The keys a move's archive is written under: the move's own, never the field keyring of either server. */
    private static final BackupKeys MOVE_KEYS = BackupKeys.single("move-dsm", new SecretKeySpec(new byte[32], "AES"));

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
            List<String> create = MYSQL.createLogicalCommand("root", "shopdb", "shopuser", List.of());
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
     * A database moved onto its server's shared MySQL server whose old engine the move could not remove: its read names
     * that engine, its server, why and the call; the call removes exactly that engine, never while it serves the
     * database, and once removed it has nothing left to do; the Trash then deletes the old engine for good.
     */
    @Test
    void anOldEngineAMoveCouldNotRemoveIsNamedOnItsReadAndRemovedByItsOwnCall() throws Exception {
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        DockerClient.overrideLocalTransportForTest(() -> daemon);
        try {
            int server = HostFixtures.admittedDockerHost("dsm-left-src", 16_384);
            int sharedEngine = engine("dsm-left-shared", server);
            String sharedHandle = EngineHandles.plantEngine(sharedEngine, "dsm-left-shared", "mysql",
                InstanceModel.STATUS_RUNNING, server);
            daemon.seedRunning(sharedHandle);
            int databaseId = dedicatedDatabase("dsm-left", MYSQL.token(), server, "leftdb", "leftuser");
            String oldHandle = EngineHandles.plant(databaseId, "dsm-left", "mysql", InstanceModel.STATUS_RUNNING,
                server);
            daemon.seedRunning(oldHandle);
            int oldEngine = DatabaseInstances.owned(databaseId).get(InstanceModel.ID);
            String code = RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID, String.valueOf(databaseId));
            String call = "database_move_to_shared code=" + code + " cleanup_only=true";
            DatabaseServerMoves moves = new DatabaseServerMoves(new DatabaseService());
            // The switch save of a move onto the shared server: the record shared, its old engine stamped.
            placeShared(databaseId, sharedEngine, server);

            // 1. The daemon refuses to remove the old engine: the stamp stays, and the read names the engine, its
            //    server, what went wrong and the call that removes it.
            daemon.refuseRemovalOf(oldHandle);
            moves.retire(Models.get(DatabaseModel.class).findById(databaseId));
            assertThat(List.of(String.valueOf(stampOf(databaseId)), daemon.exists(oldHandle)))
                .as("step 1: the stamp stands and the old engine stays").containsExactly(String.valueOf(server), true);
            InOrder.assertThat(leftLine(databaseId)).as("step 1: the read names it")
                .contains("db-dsm-left", "dsm-left-src", "What went wrong last time:", call);

            // 2. Where the stamped engine serves the record (its placement changed back), the call refuses and the
            //    engine and its stamp stay.
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(databaseId))
                .assign(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED)
                .assign(DatabaseModel.ENGINE_ID, null).updateAll();
            daemon.allowRemovalOf(oldHandle);
            assertRefusal(() -> finishOldEngine(databaseId), "database_old_engine_failed",
                "step 2: an engine that serves the database is never removed");
            assertThat(List.of(String.valueOf(stampOf(databaseId)), daemon.exists(oldHandle)))
                .as("step 2: the engine and the stamp stay").containsExactly(String.valueOf(server), true);
            placeShared(databaseId, sharedEngine, server);

            // 3. The call removes exactly the old engine: its container gone, its row in the trash, the shared server
            //    untouched, the stamp cleared and the read's line gone.
            finishOldEngine(databaseId);
            Row trashed = Models.get(InstanceModel.class).find().withTrashed().noCache()
                .where(InstanceModel.ID.eq(oldEngine)).first();
            assertThat(List.of(daemon.exists(oldHandle), InstanceModel.SOFT_DELETE.isTrashed(trashed),
                    daemon.exists(sharedHandle), daemon.execsOn(sharedHandle).isEmpty(), stampOf(databaseId) == null))
                .as("step 3: the old engine is removed and trashed, the shared server untouched, the stamp cleared")
                .containsExactly(false, true, true, true, true);
            assertThat(leftLine(databaseId)).as("step 3: the read names nothing left").isNull();

            // 4. A second call finds nothing to remove: it is not offered.
            assertThat(catchThrowable(() -> finishOldEngine(databaseId))).as("step 4: nothing left to remove")
                .isInstanceOf(DomainRefusal.class);

            // 5. The Trash deletes the old engine for good: the shared database's data is on its shared server.
            OperationPipeline.invoke(OperationRequest.of(InstancePurges.PURGE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjects(List.of(trashed))).value();
            assertThat(Models.get(InstanceModel.class).find().withTrashed().noCache()
                    .where(InstanceModel.ID.eq(oldEngine)).first())
                .as("step 5: the old engine's row is deleted for good").isNull();
        } finally {
            DockerClient.overrideLocalTransportForTest(null);
            daemon.close();
        }
    }

    /** Makes the record a logical database on the shared server, its old engine on that server stamped. */
    private static void placeShared(int databaseId, int engineId, int serverId) {
        Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(databaseId))
            .assign(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_SHARED)
            .assign(DatabaseModel.ENGINE_ID, engineId)
            .assign(DatabaseModel.MOVE_SERVER_ID, serverId)
            .assign(DatabaseModel.MOVE_ENGINE_ID, null).updateAll();
    }

    /** The database's own removal of what a move left, as an operator asks it. */
    private static void finishOldEngine(int databaseId) {
        OperationPipeline.invoke(OperationRequest.of(DatabaseParts.FINISH_OLD_ENGINE, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator())
            .subjects(List.of(Models.get(DatabaseModel.class).findById(databaseId)))).value();
    }

    /** @return the line an operator's read of the database by its code gives what a move left, null for none */
    private static @Nullable String leftLine(int databaseId) {
        return McpCalls.readLines(DatabaseModel.MODEL_ID, databaseId, TenantConduits.operator()).values().stream()
            .filter(value -> value.contains("cleanup_only=true")).findFirst().orElse(null);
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

    /**
     * A shared MySQL database moving with its app to another server of the cluster: measured, held and dumped where it
     * leaves, each refusal of the server it goes to asked in its words, landed there under its code, name, user and
     * password and attached to the arriving app, landed again over the leftover a move away left there, taken back
     * when its load does not compare, and deleted for good with the leftover it stayed with.
     *
     * AIDEV-NOTE: one install stands in for both servers (src and dst are two of its hosts); the copy the source keeps
     * is renamed once dumped, as a second server would hold it under its own records.
     */
    @Test
    void aSharedDatabaseMovesWithItsAppToAnotherServerAndBack() throws Exception {
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        DockerClient.overrideLocalTransportForTest(() -> daemon);
        Path folder = Files.createTempDirectory("cd-move-");
        try {
            int src = HostFixtures.admittedDockerHost("cd-src", 16_384);
            int dst = HostFixtures.admittedDockerHost("cd-dst", 16_384);
            int empty = HostFixtures.admittedDockerHost("cd-empty", 16_384);
            int srcEngine = engine("cd-my-src", src);
            int dstEngine = engine("cd-my-dst", dst);
            String srcHandle = EngineHandles.plantEngine(srcEngine, "cd-my-src", "mysql",
                InstanceModel.STATUS_RUNNING, src);
            String dstHandle = EngineHandles.plantEngine(dstEngine, "cd-my-dst", "mysql",
                InstanceModel.STATUS_RUNNING, dst);
            daemon.seedRunning(srcHandle);
            daemon.seedRunning(dstHandle);
            int databaseId = sharedDatabase("cd-shop", src, srcEngine, "shopdb", "shopuser");
            String code = RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID, String.valueOf(databaseId));
            assertThat(code).as("its code").isNotNull();
            int app = appRecord("cd-app", src);
            Row appLink = link(app, databaseId);
            Models.get(InstanceDatabaseModel.class).find().where(InstanceDatabaseModel.ID.eq(
                appLink.get(InstanceDatabaseModel.ID))).assign(InstanceDatabaseModel.ENV_PREFIX, "SHOP").updateAll();
            Row appRow = Models.get(InstanceModel.class).findById(app);
            List<String> presence = MYSQL.logicalPresenceCommand("root", "shopdb", "shopuser");
            List<String> fingerprint = MYSQL.fingerprintCommand("root", "shopdb");
            daemon.answerCommand(srcHandle, MYSQL.sizeCommand("root", "shopdb"), 0, "4096\n", "");
            daemon.answerCommand(null, fingerprint, 0, "hohenheim-fingerprint\nshopdb.orders 3 9f2c", "");
            for (String handle : List.of(srcHandle, dstHandle)) {
                daemon.answerCommand(handle, List.of("mysqldump", "--no-tablespaces", "--single-transaction", "-u",
                    "root", "shopdb"), 0, "CREATE TABLE orders (id int);\n", "");
            }
            daemon.answerCommand(dstHandle, MYSQL.foreignOwnershipCommand("root", "shopdb", "shopuser"), 0, "0", "");

            // 1. Where it leaves: measured by its own server, told to the other server without its password, then
            //    dumped under its lease with the fingerprint it was dumped at.
            CarriedDatabases.Outgoing outgoing = CarriedDatabases.outgoing(appRow);
            assertThat(outgoing.bytes()).as("step 1: its size, as its server said it").isEqualTo(4096L);
            List<Map<String, Object>> plan = outgoing.plan();
            assertThat(List.of(plan.get(0).get("code"), plan.get(0).get("name"), plan.get(0).get("placement"),
                    plan.get(0).get("db_user"), plan.get(0).get("env_prefix"), plan.get(0).containsKey("db_password")))
                .as("step 1: the plan names it, with no password")
                .containsExactly(code, "cd-shop", DatabaseModel.PLACEMENT_SHARED, "shopuser", "SHOP", false);
            Map<String, Object> moved = new LinkedHashMap<>();
            Map<String, Path> dumps = outgoing.holding(() -> outgoing.dump(folder, moved, MOVE_KEYS));
            moved.put(CarriedDatabases.DATABASE_SERVER, "cd-my-dst");
            List<Map<String, Object>> carried = CarriedDatabases.listed(moved.get(CarriedDatabases.DATABASES));
            assertThat(List.of(carried.get(0).get("fingerprint"), carried.get(0).get("db_password"), dumps.size()))
                .as("step 1: dumped once, with its fingerprint and its password inside the archive's part")
                .containsExactly("hohenheim-fingerprint\nshopdb.orders 3 9f2c", PASSWORD, 1);
            Path carriedDump = dumps.values().iterator().next();
            assertThat(List.of(carriedDump.getFileName().toString().endsWith(".sql.hdb"),
                    new String(Files.readAllBytes(carriedDump), StandardCharsets.ISO_8859_1).contains("CREATE TABLE")))
                .as("step 1: the dump is sealed under the move's keys, no plain dump of the database on the disk")
                .containsExactly(true, false);
            CarriedDatabases.Dumps fromArchive = file -> Files.copy(
                dumps.get(BackupArchive.MOVED_PREFIX + file), folder.resolve("landing-" + file),
                StandardCopyOption.REPLACE_EXISTING);

            // 2. Where it lands, every refusal is asked before a ticket, each in its words.
            assertRefusal(() -> CarriedDatabases.requireReceivable(plan, dst, null, null, "cd-app"),
                "move_server_database_name_taken", "step 2: a server holding a database of its name");
            assertThat(CarriedDatabases.leaveBehind(appRow)).as("step 2: the app leaves it behind where it was")
                .containsExactly("cd-shop");
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(databaseId))
                .assign(DatabaseModel.NAME, "cd-shop-left").updateAll();
            assertRefusal(() -> CarriedDatabases.requireReceivable(plan, empty, null, null, "cd-app"),
                "migrate_database_no_server", "step 2: a server without a shared MySQL server");
            // 2a. It lands only on a server of its own image line: where every shared MySQL server runs another, or
            //     where the one named does, it is refused naming both versions before anything stops.
            int newer = engine("cd-my-newer", empty, "mysql:9.1");
            assertRefusal(() -> CarriedDatabases.requireReceivable(plan, empty, null, null, "cd-app"),
                "migrate_database_no_server_version", "step 2a: every shared MySQL server there of another version");
            assertRefusal(() -> CarriedDatabases.requireReceivable(plan, empty, "cd-my-newer", null, "cd-app"),
                "migrate_database_server_version", "step 2a: a named shared server of another version");
            // 2a. A shared PostgreSQL 17 database alike: never onto a server running 19, named or not.
            Map<String, Object> seventeen = new LinkedHashMap<>(plan.get(0));
            seventeen.putAll(Map.of("name", "cd-pg-shop", "engine", POSTGRES.token(), "image", "postgres:17-alpine"));
            int nineteen = engine("cd-pg-newer", empty, POSTGRES, POSTGRES.createdImage(null));
            assertRefusal(() -> CarriedDatabases.requireReceivable(List.of(seventeen), empty, null, null, "cd-app"),
                "migrate_database_no_server_version", "step 2a: every shared PostgreSQL server there runs 19");
            assertRefusal(() -> CarriedDatabases.requireReceivable(List.of(seventeen), empty, "cd-pg-newer", null,
                "cd-app"), "migrate_database_server_version", "step 2a: a named shared PostgreSQL server running 19");
            Models.get(DatabaseEngineModel.class).find().where(DatabaseEngineModel.ID.eq(nineteen)).delete();
            Models.get(DatabaseEngineModel.class).find().where(DatabaseEngineModel.ID.eq(newer)).delete();
            int second = engine("cd-my-dst2", dst);
            assertRefusal(() -> CarriedDatabases.requireReceivable(plan, dst, null, null, "cd-app"),
                "move_server_database_server_choice", "step 2: two shared MySQL servers, none named");
            assertRefusal(() -> CarriedDatabases.requireReceivable(plan, dst, "cd-my-src", null, "cd-app"),
                "migrate_database_server_elsewhere", "step 2: a shared server named that stands elsewhere");
            int holder = sharedDatabase("cd-holder", dst, dstEngine, "shopdb", "holderuser");
            assertRefusal(() -> CarriedDatabases.requireReceivable(plan, dst, "cd-my-dst", null, "cd-app"),
                "database_logical_name_taken", "step 2: its logical name held by another database there");
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.ID.eq(holder));
            daemon.answerCommand(dstHandle, presence, 0, "1 0", "");
            assertRefusal(() -> CarriedDatabases.requireReceivable(plan, dst, "cd-my-dst", null, "cd-app"),
                "migrate_database_name_unrecorded", "step 2: its name on that server's engine, recorded nowhere");
            daemon.answerCommand(dstHandle, presence, 0, "0 0", "");
            CarriedDatabases.requireReceivable(plan, dst, "cd-my-dst", null, "cd-app");

            // 3. It lands before the arriving app starts: made, loaded, compared and attached, under what it had.
            int arrival = appRecord("cd-arrival", dst);
            CarriedDatabases.Landing landing = new CarriedDatabases.Landing();
            CarriedDatabases.land(moved, fromArchive, MOVE_KEYS, arrival, dst, null, folder.resolve("aside"), landing);
            List<Integer> landed = landing.made();
            Row there = Models.get(DatabaseModel.class).findById(landed.get(0));
            assertThat(List.of(String.valueOf((Object) there.get(DatabaseModel.NAME)),
                    String.valueOf(RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID, String.valueOf(landed.get(0)))),
                    String.valueOf((Object) there.get(DatabaseModel.ENGINE_ID)),
                    String.valueOf((Object) there.get(DatabaseModel.DB_USER)),
                    String.valueOf((Object) there.get(DatabaseModel.DB_PASSWORD)),
                    String.valueOf((Object) there.get(DatabaseModel.STATUS))))
                .as("step 3: its name, code, user and password kept, on the chosen server, active")
                .containsExactly("cd-shop", code, String.valueOf(dstEngine), "shopuser", PASSWORD,
                    DatabaseModel.STATUS_ACTIVE);
            Row arrived = Models.get(InstanceDatabaseModel.class).find()
                .where(InstanceDatabaseModel.DATABASE_ID.eq(landed.get(0))).first();
            assertThat(List.of(arrived.get(InstanceDatabaseModel.INSTANCE_ID),
                    arrived.get(InstanceDatabaseModel.ENV_PREFIX)))
                .as("step 3: attached to the arriving app under its prefix").containsExactly(arrival, "SHOP");
            assertThat(daemon.execsOn(dstHandle)).extracting(execution -> execution.command().size() > 3
                    && "hohenheim-restore".equals(execution.command().get(3)) ? List.of("restore")
                    : execution.command())
                .as("step 3: on that server: the probe, the create, the load, the fingerprint and the ownership")
                .endsWith(presence, MYSQL.createLogicalCommand("root", "shopdb", "shopuser", List.of()),
                    List.of("restore"),
                    fingerprint, MYSQL.foreignOwnershipCommand("root", "shopdb", "shopuser"));

            // 4. A move back lands over the leftover the move away left there: its database went into the trash with
            //    it, out of every living list, its name still held; it never blocks the move back, is set aside
            //    (dumped, then dropped) for the landing and is gone for good once the landing succeeded.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(arrival))
                .assign(InstanceModel.MOVE_TO, "cd-elsewhere").updateAll();
            Row leftover = InstanceModel.SOFT_DELETE.trash(Models.get(InstanceModel.class).findById(arrival));
            DatabaseModel databases = Models.get(DatabaseModel.class);
            assertThat(List.of(databases.findById(landed.get(0)) == null,
                    DatabaseModel.SOFT_DELETE.isTrashed(StoredRows.byId(databases, landed.get(0))),
                    databases.nameHolder("cd-shop") != null))
                .as("step 4: the leftover's database is in the trash with it, its name held").containsExactly(true, true,
                    true);
            CarriedDatabases.requireReceivable(plan, dst, "cd-my-dst", leftover, "cd-app");
            int again = appRecord("cd-again", dst);
            CarriedDatabases.Landing landingAgain = new CarriedDatabases.Landing();
            CarriedDatabases.land(moved, fromArchive, MOVE_KEYS, again, dst, leftover, folder.resolve("aside"),
                landingAgain);
            List<Integer> landedAgain = landingAgain.made();
            assertThat(List.of(StoredRows.byId(databases, landed.get(0)) == null,
                    RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID, String.valueOf(landedAgain.get(0)))))
                .as("step 4: the leftover's database deleted for good, the arrival's under the code").containsExactly(
                    true, code);
            assertThat(daemon.execsOn(dstHandle)).extracting(FakeDockerDaemon.Exec::command)
                .as("step 4: the leftover's copy was dumped, then dropped with its data")
                .contains(List.of("mysqldump", "--no-tablespaces", "--single-transaction", "-u", "root", "shopdb"),
                    MYSQL.dropLogicalCommand("root", "shopdb", "shopuser", true));

            // 5. A landing taken back removes what it made; one whose load does not compare takes itself back.
            InstanceModel.SOFT_DELETE.trash(Models.get(InstanceModel.class).findById(again));
            CarriedDatabases.takeBack(landedAgain);
            assertThat(Models.get(DatabaseModel.class).findById(landedAgain.get(0))).as("step 5: taken back").isNull();
            daemon.answerCommand(dstHandle, fingerprint, 0, "hohenheim-fingerprint\nshopdb.orders 2 0000", "");
            int failing = appRecord("cd-failing", dst);
            CarriedDatabases.Landing landingFailing = new CarriedDatabases.Landing();
            assertThat(catchThrowable(() -> CarriedDatabases.land(moved, fromArchive, MOVE_KEYS, failing, dst, null,
                folder.resolve("aside"), landingFailing))).as("step 5: a load that does not compare fails the landing")
                .isInstanceOf(IOException.class).hasMessageContaining("fingerprint");
            assertThat(List.of(landingFailing.made().isEmpty(),
                    Models.get(DatabaseModel.class).findByName("cd-shop") == null))
                .as("step 5: and leaves nothing made").containsExactly(true, true);

            // 6. Where it left, the copy goes into the trash with the app, out of every living list, until the app's
            //    delete for good removes it.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
                .assign(InstanceModel.MOVE_TO, "cd-dst").updateAll();
            Row trashedApp = InstanceModel.SOFT_DELETE.trash(Models.get(InstanceModel.class).findById(app));
            assertThat(List.of(databases.findById(databaseId) == null,
                    DatabaseModel.SOFT_DELETE.isTrashed(StoredRows.byId(databases, databaseId))))
                .as("step 6: in the trash with the app").containsExactly(true, true);
            assertThat(CarriedDatabases.purgeLeftBehind(trashedApp))
                .as("step 6: the delete for good names it").containsExactly("cd-shop-left");
            assertThat(StoredRows.byId(databases, databaseId)).as("step 6: and it is gone for good").isNull();
            assertThat(daemon.execsOn(srcHandle)).extracting(FakeDockerDaemon.Exec::command)
                .as("step 6: dropped with its data where it was")
                .endsWith(MYSQL.dropLogicalCommand("root", "shopdb", "shopuser", true));
            Models.get(DatabaseEngineModel.class).find().where(DatabaseEngineModel.ID.eq(second)).delete();
        } finally {
            DockerClient.overrideLocalTransportForTest(null);
            daemon.close();
            FileTrees.deleteQuietly(folder);
        }
    }

    /** A shared MySQL database server on this server, its row only. */
    private static int engine(String name, int serverId) {
        return engine(name, serverId, "mysql:8.4");
    }

    /** A shared MySQL database server of this image on this server, its row only. */
    private static int engine(String name, int serverId, String image) {
        return engine(name, serverId, MYSQL, image);
    }

    /** A shared database server of this kind and image on this server, its row only. */
    private static int engine(String name, int serverId, ManagedDatabase.Engine kind, String image) {
        Row row = Models.get(DatabaseEngineModel.class).createEmptyRow();
        row.set(DatabaseEngineModel.NAME, name);
        row.set(DatabaseEngineModel.ENGINE, kind.token());
        row.set(DatabaseEngineModel.IMAGE, image);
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
