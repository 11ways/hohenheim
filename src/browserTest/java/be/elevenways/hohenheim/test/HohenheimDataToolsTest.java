package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.cms.BackupTargetParts;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.host.JoinedVolumeKind;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.host.VolumeBackendRegistry;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpCoverage;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSurface;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.command.CommandReceiptModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.storage.sftp.server.SftpStorageProblem;
import be.elevenways.zenit.test.support.TestAccessContexts;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.FixtureRows.record;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The data tools through the real MCP endpoint, as an administrator's key: an app using a database is not moved
 * away from it, a dump is restored by its code, a database's move routes by cleanup_only, a backup target is tested
 * and deleted, a snapshot's note is changed, the file tools refuse what they cannot do and app_move's copy flag reaches
 * the copy of an app, which an app's customer is refused.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class HohenheimDataToolsTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "mcp-data-";

    private static final Pattern RUN_CODE = Pattern.compile("RUN\\d+");

    @Test
    void anAdministratorMovesRestoresAndTestsDataByToolsAlone() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        AccessContext operator = TenantConduits.operator();
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            HostFixtures.makeLocalPlaceable(16L * 1024);
            // A restored database's engine keeps its data in a Hohenheim folder: the host holds a quota for it, on a
            // hermetic storage.
            HostFixtures.giveLocalVolumeQuota();
            FakeHostVolumes.install();
            cleanUp.push(FakeHostVolumes::uninstall);
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");

            // 1. An app on the local host using a database there, and a second admitted host.
            int appId = record(InstanceModel.class, cleanUp, row -> {
                row.set(InstanceModel.NAME, PREFIX + "app-" + tag);
                row.set(InstanceModel.KIND, "hohenheim:docker_container");
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest")));
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            });
            int databaseId = record(DatabaseModel.class, cleanUp, row -> {
                row.set(DatabaseModel.NAME, PREFIX + "db-" + tag);
                row.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
                row.set(DatabaseModel.DB_NAME, "appdb");
                row.set(DatabaseModel.DB_USER, "appuser");
                row.set(DatabaseModel.DB_PASSWORD, "fixture-password-" + tag);
                row.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED);
                row.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
            });
            int linkId = record(InstanceDatabaseModel.class, cleanUp, row -> {
                row.set(InstanceDatabaseModel.INSTANCE_ID, appId);
                row.set(InstanceDatabaseModel.DATABASE_ID, databaseId);
                row.set(InstanceDatabaseModel.ENV_PREFIX, "DB");
            });
            int betaId = HostFixtures.admittedDockerHost(PREFIX + "beta-" + tag, 16L * 1024);
            cleanUp.push(() -> HardDeletes.byId(Models.get(HostModel.class), betaId));
            String appCode = McpCalls.code(InstanceModel.MODEL_ID, appId, operator);
            String betaCode = McpCalls.code(HostModel.MODEL_ID, betaId, operator);

            // 2. The database moves with the app, so a host that cannot hold it refuses the move by the database's name
            //    before anything stops, and nothing moved.
            String moveRequest = UUID.randomUUID().toString();
            Map<String, Object> move = Map.of("code", appCode, "host", betaCode, "request", moveRequest);
            McpHttpSession.Answer refused = admin.call("app_move", move);
            assertThat(refused.error()).as("step 2: " + refused.text()).isTrue();
            assertThat(refused.text()).as("step 2: the database is named").contains(PREFIX + "db-" + tag)
                .contains("cannot move with the app");
            assertThat((Integer) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.HOST_ID))
                .as("step 2: the app stayed").isEqualTo(HostModel.localHostId());
            CommandReceiptModel receipts = new CommandReceiptModel(Models.get(InstanceModel.class)
                .getResolvedDatasource());
            assertThat(receipts.find().where(CommandReceiptModel.KEY.eq(moveRequest)).count())
                .as("step 2: the refused move claimed no request").isZero();

            // 3. Detached (delete DL), that reason is gone.
            String linkCode = McpCalls.code(InstanceDatabaseModel.MODEL_ID, linkId, operator);
            McpHttpSession.Answer detached = admin.call("delete", Map.of("code", linkCode));
            assertThat(detached.error()).as("step 3: " + detached.text()).isFalse();
            assertThat(admin.call("app_move", move).text())
                .as("step 3: no database holds the app back").doesNotContain("cannot move with the app");

            // 4. A database's move routes by cleanup_only: no earlier move left an engine to remove.
            String databaseCode = McpCalls.code(DatabaseModel.MODEL_ID, databaseId, operator);
            McpHttpSession.Answer cleanup = admin.call("database_move_to_shared",
                Map.of("code", databaseCode, "cleanup_only", true));
            assertThat(cleanup.error()).as("step 4: nothing to clean up: " + cleanup.text()).isTrue();
            // The move itself is told as started, never as done: it runs on behind the answer (this one ends at its
            // refused dump, the database back on its own engine).
            int movedId = record(DatabaseModel.class, cleanUp, row -> {
                row.set(DatabaseModel.NAME, PREFIX + "moved-" + tag);
                row.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
                row.set(DatabaseModel.DB_NAME, "moveddb");
                row.set(DatabaseModel.DB_USER, "moveduser");
                row.set(DatabaseModel.DB_PASSWORD, "fixture-password-moved-" + tag);
                row.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED);
                row.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
            });
            String movedEngine = EngineHandles.plant(movedId, PREFIX + "moved-" + tag, DatabaseModel.ENGINE_POSTGRES,
                InstanceModel.STATUS_RUNNING);
            int movedEngineId = DatabaseInstances.owned(movedId).get(InstanceModel.ID);
            cleanUp.push(() -> EngineHandles.unplant(movedId, movedEngineId));
            apps.daemon().seedRunning(movedEngine);
            apps.daemon().refuseNextExec(1, "dump refused");
            McpHttpSession.Answer started = admin.call("database_move_to_shared",
                Map.of("code", McpCalls.code(DatabaseModel.MODEL_ID, movedId, operator), "cleanup_only", false));
            assertThat(started.text()).as("step 4: a started move").isEqualTo("The move has started and runs in the"
                + " background: read the database, which shows Provisioning until it is done.");
            Poll.until("step 4: the started move ended", Duration.ofSeconds(10),
                () -> !DatabaseModel.STATUS_PROVISIONING.equals(Models.get(DatabaseModel.class).find().noCache()
                    .where(DatabaseModel.ID.eq(movedId)).first().get(DatabaseModel.STATUS)));

            // 5. A complete dump of it: describe names the restore, a restore needs its new name, and in place takes
            //    none; with a name the restore starts as a run.
            int dumpId = record(DatabaseDumpModel.class, cleanUp, row -> {
                row.set(DatabaseDumpModel.DATABASE_NAME, PREFIX + "db-" + tag);
                row.set(DatabaseDumpModel.DATABASE_ID, databaseId);
                row.set(DatabaseDumpModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
                row.set(DatabaseDumpModel.STATUS, "complete");
                row.set(DatabaseDumpModel.SIZE_BYTES, 12_345_678L);
                // A restorable dump names the committed key of its file (DatabaseDumpModel.isRestorable).
                row.set(DatabaseDumpModel.REMOTE_KEY, PREFIX + "dump-" + tag + ".sql.gz");
            });
            String dumpCode = McpCalls.code(DatabaseDumpModel.MODEL_ID, dumpId, operator);
            assertThat(admin.call("describe", Map.of("code", dumpCode)).text()).as("step 5: describe names the restore")
                .contains("database_dump_restore code=" + dumpCode);
            assertThat(admin.call("database_dump_restore", Map.of("code", dumpCode)).error())
                .as("step 5: a restore into a new database needs its name").isTrue();
            McpHttpSession.Answer inPlaceNamed = admin.call("database_dump_restore",
                Map.of("code", dumpCode, "in_place", true, "name", "elsewhere"));
            assertThat(inPlaceNamed.error()).as("step 5: in place takes no name: " + inPlaceNamed.text()).isTrue();
            assertThat(inPlaceNamed.text()).as("step 5: the refusal names it").contains("name");
            McpHttpSession.Answer restored = admin.call("database_dump_restore",
                Map.of("code", dumpCode, "name", PREFIX + "restored-" + tag));
            assertThat(restored.error()).as("step 5: " + restored.text()).isFalse();
            Matcher run = RUN_CODE.matcher(restored.text());
            assertThat(run.find()).as("step 5: a run: " + restored.text()).isTrue();
            // No engine answers in this lane: the run ends (as it may), and only then is its database cleared.
            McpCalls.followed(admin, run.group(), "step 5");
            cleanUp.push(() -> Models.get(DatabaseModel.class).find()
                .where(DatabaseModel.NAME.eq(PREFIX + "restored-" + tag)).all()
                .forEach(row -> HardDeletes.row(Models.get(DatabaseModel.class), row)));

            // 5b. Its host with no room for the new engine: the restore is refused before any run starts, in the words
            //     the engine's booking would refuse with, and nothing is created under the name.
            HostFixtures.makeLocalPlaceable(768);
            McpHttpSession.Answer full = admin.call("database_dump_restore",
                Map.of("code", dumpCode, "name", PREFIX + "unplaced-" + tag));
            assertThat(full.error()).as("step 5b: refused " + full.text()).isTrue();
            assertThat(full.text()).as("step 5b: why, in the booking's words, never calling the engine an app (R18B P6)")
                .contains("has too little of its memory budget free for this").doesNotContain("for this app");
            assertThat(full.text()).as("step 5b: THE ASSERTION (R10 Q2), a server is called a server; red on eb5e8894")
                .contains("Server '").doesNotContain("Host '");
            assertThat(RUN_CODE.matcher(full.text()).find()).as("step 5b: no run started").isFalse();
            assertThat(Models.get(DatabaseModel.class).findByName(PREFIX + "unplaced-" + tag))
                .as("step 5b: nothing created").isNull();
            HostFixtures.makeLocalPlaceable(16L * 1024);

            // 5b'. (LE5) Where a restore into a new database lands is said by the dump's read before anything is made:
            //      from a database of its own container, in a container of its own; from a database on a database
            //      server that can hold it, beside it there; from one whose server cannot (it runs another version),
            //      in a container of its own, saying why. A placement is chosen by name; one of no such name is
            //      refused before any run starts.
            String sourceName = PREFIX + "db-" + tag;
            String localName = HostModel.nameOf(HostModel.localHostId());
            assertThat(admin.call("read", Map.of("codes", List.of(dumpCode))).text())
                .as("step 5b': THE ASSERTION, as its source lives").contains("in a database container of its own on "
                    + localName + ", as " + sourceName + " has");
            String engineName = PREFIX + "pg-" + tag;
            int pgServerId = record(DatabaseEngineModel.class, cleanUp, row -> {
                row.set(DatabaseEngineModel.NAME, engineName);
                row.set(DatabaseEngineModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
                row.set(DatabaseEngineModel.HOST_ID, HostModel.localHostId());
                row.set(DatabaseEngineModel.ROOT_USER, "postgres");
                row.set(DatabaseEngineModel.ROOT_PASSWORD, "fixture-root-" + tag);
                row.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
            });
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(databaseId))
                .assign(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_SHARED)
                .assign(DatabaseModel.ENGINE_ID, pgServerId).updateAll();
            assertThat(admin.call("read", Map.of("codes", List.of(dumpCode))).text())
                .as("step 5b': THE ASSERTION, beside its source on the server that holds it")
                .contains("on database server " + engineName + ", beside " + sourceName);
            Models.get(DatabaseEngineModel.class).find().where(DatabaseEngineModel.ID.eq(pgServerId))
                .assign(DatabaseEngineModel.IMAGE, "pgvector/pgvector:pg19").updateAll();
            assertThat(admin.call("read", Map.of("codes", List.of(dumpCode))).text())
                .as("step 5b': THE ASSERTION, a server of another version cannot hold it, said with why")
                .contains("in a database container of its own on " + localName + ", since database server "
                    + engineName + " cannot hold it: it runs pgvector/pgvector:pg19, and the dump was taken from"
                    + " postgres:17-alpine");
            Row dumpRow = Objects.requireNonNull(Models.get(DatabaseDumpModel.class).findById(dumpId));
            assertThat(MicrocopyText.say(DatabaseRestores.landingOf(dumpRow, DatabaseModel.PLACEMENT_SHARED).words()))
                .as("step 5b': asked shared, a server of the dump's version, made on its host, saying why not there")
                .isEqualTo("on a new database server of its kind and version on " + localName + ", as chosen;"
                    + " database server " + engineName + " cannot hold it: it runs pgvector/pgvector:pg19, and the dump"
                    + " was taken from postgres:17-alpine");
            McpHttpSession.Answer sideways = admin.call("database_dump_restore",
                Map.of("code", dumpCode, "name", PREFIX + "sideways-" + tag, "placement", "sideways"));
            assertThat(sideways.error()).as("step 5b': a placement of no such name is refused " + sideways.text())
                .isTrue();
            assertThat(RUN_CODE.matcher(sideways.text()).find()).as("step 5b': no run started").isFalse();

            // 5b''. (LE9) A database server is named as database_set takes it: one that cannot hold the dump is
            //       refused by name before any run; one that can takes it, said as asked, and a host with no room for
            //       a container of its own refuses no call that names it; beside a container of its own it is
            //       refused. A dump whose database is gone lands on the server it lived on, which it remembers.
            Row named = Objects.requireNonNull(Models.get(DatabaseDumpModel.class).findById(dumpId));
            assertThat(MicrocopyText.say(((Violations) catchThrowable(() -> DatabaseRestores.landingOf(named, null,
                    pgServerId))).all().getFirst().message()))
                .as("step 5b'': a server of another version is refused by name")
                .startsWith("Database server " + engineName + " cannot hold this dump: it runs pgvector");
            Models.get(DatabaseEngineModel.class).find().where(DatabaseEngineModel.ID.eq(pgServerId))
                .assign(DatabaseEngineModel.IMAGE, null).updateAll();
            assertThat(MicrocopyText.say(DatabaseRestores.landingOf(named, null, pgServerId).words()))
                .as("step 5b'': one that can hold it takes it").isEqualTo("on database server " + engineName
                    + ", as asked");
            assertThat(catchThrowable(() -> DatabaseRestores.landingOf(named, DatabaseModel.PLACEMENT_DEDICATED,
                    pgServerId))).as("step 5b'': a server and a container of its own exclude each other")
                .isInstanceOf(Violations.class);
            HostFixtures.makeLocalPlaceable(768);
            McpHttpSession.Answer onServer = admin.call("database_dump_restore", Map.of("code", dumpCode,
                "name", PREFIX + "named-" + tag, "database_server",
                McpCalls.code(DatabaseEngineModel.MODEL_ID, pgServerId, operator)));
            assertThat(onServer.error()).as("step 5b'': THE ASSERTION, no room for a container of its own refuses no"
                + " call naming a server: " + onServer.text()).isFalse();
            Matcher onServerRun = RUN_CODE.matcher(onServer.text());
            assertThat(onServerRun.find()).as("step 5b'': a run: " + onServer.text()).isTrue();
            McpCalls.followed(admin, onServerRun.group(), "step 5b''");
            cleanUp.push(() -> Models.get(DatabaseModel.class).find()
                .where(DatabaseModel.NAME.eq(PREFIX + "named-" + tag)).all()
                .forEach(row -> HardDeletes.row(Models.get(DatabaseModel.class), row)));
            HostFixtures.makeLocalPlaceable(16L * 1024);
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.eq(dumpId))
                .assign(DatabaseDumpModel.DATABASE_ID, Integer.MAX_VALUE)
                .assign(DatabaseDumpModel.DATABASE_SERVER_ID, pgServerId).updateAll();
            assertThat(admin.call("read", Map.of("codes", List.of(dumpCode))).text())
                .as("step 5b'': THE ASSERTION, its database gone, on the server it lived on")
                .contains("on database server " + engineName + ", where its database lived");
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.eq(dumpId))
                .assign(DatabaseDumpModel.DATABASE_ID, databaseId)
                .assign(DatabaseDumpModel.DATABASE_SERVER_ID, null).updateAll();
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(databaseId))
                .assign(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED)
                .assign(DatabaseModel.ENGINE_ID, null).updateAll();

            // 5c. A database's code loads a dump file into it in place only: without in_place it is refused naming
            //     the choice, and no run starts.
            McpHttpSession.Answer notInPlace = admin.call("database_dump_restore", Map.of("code", databaseCode,
                "app", appCode, "path", "/data/ledger.sql.gz"));
            assertThat(notInPlace.error()).as("step 5c: refused " + notInPlace.text()).isTrue();
            assertThat(notInPlace.text()).as("step 5c: naming the choice").contains("in_place");
            assertThat(RUN_CODE.matcher(notInPlace.text()).find()).as("step 5c: no run started").isFalse();

            //     In place, naming no file at all: refused at the call, by what it lacks, and no run starts (R3: it
            //     became a run that failed).
            McpHttpSession.Answer noSource = admin.call("database_dump_restore", Map.of("code", databaseCode,
                "in_place", true));
            assertThat(noSource.error()).as("step 5c: refused " + noSource.text()).isTrue();
            assertThat(noSource.text()).as("step 5c: naming what it lacks").contains("Name where the dump file is");
            assertThat(RUN_CODE.matcher(noSource.text()).find()).as("step 5c: no run started").isFalse();

            // 5d. An app without a backup target is told the tool and argument that set one, and the tool making a
            //     storage, never the panel's "Configuration, under Backups".
            McpHttpSession.Answer noTarget = admin.call("back_up", Map.of("code", appCode));
            assertThat(noTarget.error()).as("step 5d: refused: " + noTarget.text()).isTrue();
            assertThat(noTarget.text()).as("step 5d: in the tool's words")
                .contains("app_docker_container_set backup_target").contains("backup_target_set")
                .doesNotContain("Configuration");

            // 5e. A database whose engine runs, with a storage for its dumps: back_up answers the run it started on it,
            //     and that run, followed, dumped it to that storage, where its dump now lies, and names that dump.
            String engineHandle = EngineHandles.plant(databaseId, PREFIX + "db-" + tag, DatabaseModel.ENGINE_POSTGRES,
                InstanceModel.STATUS_RUNNING);
            int engineId = Objects.requireNonNull(DatabaseInstances.owned(databaseId)).get(InstanceModel.ID);
            cleanUp.push(() -> EngineHandles.unplant(databaseId, engineId));
            apps.daemon().seedRunning(engineHandle);
            DumpTargetFixture dumps = DumpTargetFixture.install(PREFIX + "dumps-" + tag);
            cleanUp.push(dumps::close);
            McpHttpSession.Answer backedUp = admin.call("back_up", Map.of("code", databaseCode));
            assertThat(backedUp.error()).as("step 5e: " + backedUp.text()).isFalse();
            Matcher backUpRun = RUN_CODE.matcher(backedUp.text());
            assertThat(backUpRun.find()).as("step 5e: THE ASSERTION, the answer names its run: " + backedUp.text())
                .isTrue();
            assertThat(backedUp.text()).as("step 5e: started on the database")
                .contains(databaseCode + ": " + backUpRun.group());
            String followedRun = McpCalls.followed(admin, backUpRun.group(), "step 5e").text();
            assertThat(followedRun).as("step 5e: the run dumped it to its storage")
                .contains("status: " + OperationRunStatus.SUCCEEDED.storageKey()).contains("to its backup target");
            List<Row> madeDumps = Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId))
                .and(DatabaseDumpModel.TARGET_ID.eq(dumps.targetId())).all();
            assertThat(madeDumps).as("step 5e: its dump lies on that storage").hasSize(1);
            assertThat(followedRun).as("step 5e: and the run names that dump by its code")
                .contains(" as " + McpCalls.code(DatabaseDumpModel.MODEL_ID,
                    madeDumps.getFirst().get(DatabaseDumpModel.ID), operator));

            // 5f. That storage is now this installation's default (settings_backups_set backup_target): the app of
            //     step 5d, which still chose none, follows it, read at backup time, and its read says so (R6: a new
            //     app was refused while the default existed).
            Row followingApp = Models.get(InstanceModel.class).findById(appId);
            assertThat((Object) followingApp.get(InstanceModel.BACKUP_TARGET_ID)).as("step 5f: nothing copied onto it")
                .isNull();
            assertThat(InstanceBackups.backupRefusal(followingApp)).as("step 5f: THE ASSERTION, no longer refused")
                .isNull();
            assertThat(InstanceBackups.targetOf(followingApp)).as("step 5f: its backups go to the default")
                .isEqualTo(new InstanceBackups.Target(dumps.targetId(), dumps.name(), true));
            String storageCode = McpCalls.code(BackupTargetModel.MODEL_ID, dumps.targetId(), operator);
            assertThat(admin.call("read", Map.of("codes", List.of(appCode))).text())
                .as("step 5f: the read names that storage as the installation's default")
                .contains("backups go to: " + storageCode + " " + dumps.name() + ", this installation's default");

            // 5g. (R11 P3) back_up of an app holds no tool call for a whole backup: it answers at once with the code of
            //     its run, and the run's read says when it is done. Red on fee07841a: the call waited for the backup
            //     and answered no run.
            McpHttpSession.Answer appBackup = admin.call("back_up", Map.of("code", appCode));
            assertThat(appBackup.error()).as("step 5g: " + appBackup.text()).isFalse();
            Matcher appRun = RUN_CODE.matcher(appBackup.text());
            assertThat(appRun.find()).as("step 5g: THE ASSERTION, the answer names its run: " + appBackup.text())
                .isTrue();
            assertThat(appBackup.text()).as("step 5g: started on the app").contains(appCode + ": " + appRun.group());
            assertThat(McpCalls.followed(admin, appRun.group(), "step 5g").text())
                .as("step 5g: its read says it ended").doesNotContain("status: " + OperationRunStatus.RUNNING
                    .storageKey());

            // 6. A backup target on a folder of this machine is tested by its code.
            String marker = "fixture-secret-folder-" + tag;
            Path folder = Files.createTempDirectory(marker);
            cleanUp.push(() -> folder.toFile().delete());
            int targetId = record(BackupTargetModel.class, cleanUp, row -> {
                row.set(BackupTargetModel.NAME, PREFIX + "target-" + tag);
                row.set(BackupTargetModel.KIND, "hohenheim:filesystem");
                row.set(BackupTargetModel.SETTINGS, Map.of("path", folder.toString()));
            });
            McpHttpSession.Answer tested = admin.call("test",
                Map.of("code", McpCalls.code(BackupTargetModel.MODEL_ID, targetId, operator)));
            assertThat(tested.error()).as("step 6: " + tested.text()).isFalse();
            assertThat(tested.text()).as("step 6: it can be reached").contains("test: passed");

            // 6a. Make the probe's scratch folder unwritable even to root. Its diagnostic quotes the path.
            Path probe = folder.resolve(".tmp");
            Files.deleteIfExists(probe);
            Files.writeString(probe, marker);
            cleanUp.push(() -> probe.toFile().delete());
            String targetCode = McpCalls.code(BackupTargetModel.MODEL_ID, targetId, operator);
            Map<String, Object> check = Map.of("code", targetCode, "request", UUID.randomUUID().toString());
            McpHttpSession.Answer unavailable = admin.call("test", check);
            assertThat(unavailable.error()).isFalse();
            assertThat(unavailable.text()).as("step 6a: the operator reads the check's own reason")
                .contains("test failed: ");
            Files.delete(probe);
            assertThat(admin.call("test", check).text()).as("step 6a: same safe receipt after repair")
                .isEqualTo(unavailable.text());
            assertThat(admin.call("test", Map.of("code", targetCode)).text()).contains("test: passed");

            // 6b. Replay the former wire shape after repair: a diagnostic could itself be valid DRY.
            String request = (String) check.get("request");
            Microcopy trust = SftpStorageProblem.HOST_KEY_UNKNOWN.copy();
            for (String legacy : List.of(marker, Zenit.DRY.stringify(Microcopy.literal(marker)),
                    Zenit.DRY.stringify(trust.withArg("detail", marker)),
                    Zenit.DRY.stringify(trust.withFallback(marker)), Zenit.DRY.stringify(trust))) {
                String result = Zenit.DRY.stringify(new BackupTargetParts.TestOutcome(PREFIX + "target-" + tag,
                    legacy, null));
                assertThat(receipts.find().where(CommandReceiptModel.KEY.eq(request))
                    .assign(CommandReceiptModel.RESULT, result).updateAll()).isEqualTo(1);
                McpHttpSession.Answer replayed = admin.call("test", check);
                assertThat(replayed.error()).isFalse();
                assertThat(replayed.text()).contains("test failed: ")
                    .contains(legacy.equals(Zenit.DRY.stringify(trust)) ? "host key" : "Check the backup target");
            }

            // 6c. (B1) A storage put on a storage area of this machine by the area's name alone: Hohenheim makes its
            //     folder there and the storage keeps its backups in it; an area of shared folders only is refused in
            //     words, nothing stored.
            String areaName = "b1area" + tag;
            Path areaRoot = Files.createTempDirectory("b1-area");
            int areaId = HostFixtures.plantArea(HostModel.localHostId(), areaName, areaRoot.toString(),
                HostFixtures.btrfs());
            cleanUp.push(() -> HardDeletes.byId(Models.get(StorageAreaModel.class), areaId));
            int joinedId = HostFixtures.plantArea(HostModel.localHostId(), "b1join" + tag, "/srv/pool/b1join" + tag,
                VolumeBackendRegistry.require(JoinedVolumeKind.ID));
            cleanUp.push(() -> HardDeletes.byId(Models.get(StorageAreaModel.class), joinedId));
            McpHttpSession.Answer sharedOnly = admin.call("backup_target_set", Map.of("name", PREFIX + "join-" + tag,
                "area", "b1join" + tag));
            assertThat(sharedOnly.error()).as("step 6c: " + sharedOnly.text()).isTrue();
            assertThat(sharedOnly.text()).as("step 6c: refused in words").contains("holds shared folders only");
            McpHttpSession.Answer onArea = admin.call("backup_target_set", Map.of("name", PREFIX + "area-" + tag,
                "area", areaName));
            assertThat(onArea.error()).as("step 6c: " + onArea.text()).isFalse();
            Row areaStorage = Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
                .where(BackupTargetModel.NAME.eq(PREFIX + "area-" + tag)).first(), "step 6c: the storage is stored");
            cleanUp.push(() -> HardDeletes.row(Models.get(BackupTargetModel.class), areaStorage));
            Path areaFolder = areaRoot.resolve(PrivilegedHelper.BACKUPS_FOLDER);
            assertThat(String.valueOf(((Map<?, ?>) areaStorage.get(BackupTargetModel.SETTINGS)).get("folder")))
                .as("step 6c: its folder the area's").isEqualTo(areaFolder.toString());
            assertThat(Files.isDirectory(areaFolder)).as("step 6c: made there").isTrue();
            assertThat(admin.call("test", Map.of("code", McpCalls.code(BackupTargetModel.MODEL_ID,
                areaStorage.get(BackupTargetModel.ID), operator))).text()).as("step 6c: it can be reached")
                .contains("test: passed");

            // 6d. (B2) Whether its backups share drives with the data they hold, read off the drives behind each place:
            //     a folder no backup holds (kept false) on that area counts for nothing, its kept folder on the first
            //     area (the server's own system drive) is on other drives than the storage on the area; a folder
            //     storage on no area lies on the system drive too, so beside that kept folder.
            record(HostDriveModel.class, cleanUp, row -> {
                row.set(HostDriveModel.SERVER_ID, HostModel.localHostId());
                row.set(HostDriveModel.IDENTITY, "b2-system-" + tag);
                row.set(HostDriveModel.SERIAL, "b2-system-" + tag);
                row.set(HostDriveModel.HOLDS, "[{\"kind\":\"system\"}]");
            });
            record(HostDriveModel.class, cleanUp, row -> {
                row.set(HostDriveModel.SERVER_ID, HostModel.localHostId());
                row.set(HostDriveModel.IDENTITY, "b2-area-" + tag);
                row.set(HostDriveModel.SERIAL, "b2-area-" + tag);
                row.set(HostDriveModel.HOLDS, "[{\"kind\":\"filesystem\",\"type\":\"btrfs\",\"mount\":\""
                    + areaRoot + "\"}]");
            });
            for (Map<String, Object> declared : List.of(
                    Map.<String, Object>of("owner", appCode, "name", "b1data", "container_path", "/b1data", "area",
                        areaName, "kept", false),
                    Map.<String, Object>of("owner", appCode, "name", "b2keep", "container_path", "/b2keep", "area",
                        StorageAreas.first(HostModel.localHostRow()).root()))) {
                McpHttpSession.Answer made = admin.call("volume_set", declared);
                assertThat(made.error()).as("step 6d: " + made.text()).isFalse();
            }
            cleanUp.push(() -> Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.eq(appId))
                .where(InstanceVolumeModel.NAME.in(List.of("b1data", "b2keep"))).delete());
            Path systemFolder = Files.createTempDirectory("b2-system-backups");
            int systemStorage = record(BackupTargetModel.class, cleanUp, row -> {
                row.set(BackupTargetModel.NAME, PREFIX + "system-" + tag);
                row.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
                row.set(BackupTargetModel.SETTINGS, Map.of("folder", systemFolder.toString()));
            });
            Integer chosenBefore = Models.get(InstanceModel.class).findById(appId).get(InstanceModel.BACKUP_TARGET_ID);
            //     Only what a backup holds can be lost with it: with no schedule and no complete backup of it (step
            //     5g's, if it ended, counted as failed), the storage beside its data is judged by nothing; one complete
            //     backup kept and the storage's drives are judged against its kept folder.
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(appId))
                .assign(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_FAILED).bypassBehaviours().updateAll();
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                .assign(InstanceModel.BACKUP_TARGET_ID, systemStorage).updateAll();
            assertThat(admin.call("read", Map.of("codes", List.of(appCode))).text())
                .as("step 6d: in no backup, nothing is said beside its data").doesNotContain("backups beside data");
            record(InstanceBackupModel.class, cleanUp, row -> {
                row.set(InstanceBackupModel.INSTANCE_ID, appId);
                row.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
                row.set(InstanceBackupModel.STARTED_AT, Now.instant());
                row.set(InstanceBackupModel.FINISHED_AT, Now.instant());
            });
            for (Map.Entry<Integer, String> chosen : Map.of(
                    (Integer) areaStorage.get(BackupTargetModel.ID), PREFIX + "area-" + tag
                        + ", on other drives than its data.",
                    systemStorage, PREFIX + "system-" + tag
                        + ", on the same drives as its data: a lost drive loses both.").entrySet()) {
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                    .assign(InstanceModel.BACKUP_TARGET_ID, chosen.getKey()).updateAll();
                assertThat(admin.call("read", Map.of("codes", List.of(appCode))).text())
                    .as("step 6d: the read says where its backups go against the data they hold")
                    .contains("backups beside data: Its backups go to " + chosen.getValue());
            }
            // 6e. (SM2) The kept folder made not kept through volume_set: refused unconfirmed in words saying what the
            //     backups taken before keep, nothing changed; confirmed it is not kept, and with no kept folder left
            //     its backups are judged beside nothing.
            Row keptFolder = Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.eq(appId)).where(InstanceVolumeModel.NAME.eq("b2keep")).first();
            String keptCode = McpCalls.code(InstanceVolumeModel.MODEL_ID, keptFolder.get(InstanceVolumeModel.ID),
                operator);
            McpHttpSession.Answer unconfirmed = admin.call("volume_set",
                Map.<String, Object>of("code", keptCode, "kept", false));
            assertThat(List.of(unconfirmed.error(), unconfirmed.text().contains("confirm_not_kept true"),
                    unconfirmed.text().contains("backups taken before keep the files they hold"),
                    InstanceVolumes.kept(Models.get(InstanceVolumeModel.class).findById(
                        keptFolder.get(InstanceVolumeModel.ID)))))
                .as("step 6e: refused unconfirmed, its words say what stays, still kept: " + unconfirmed.text())
                .containsExactly(true, true, true, true);
            McpHttpSession.Answer confirmed = admin.call("volume_set",
                Map.<String, Object>of("code", keptCode, "kept", false, "confirm_not_kept", true));
            assertThat(confirmed.error()).as("step 6e: " + confirmed.text()).isFalse();
            assertThat(List.of(InstanceVolumes.kept(Models.get(InstanceVolumeModel.class).findById(
                    keptFolder.get(InstanceVolumeModel.ID))),
                    admin.call("read", Map.of("codes", List.of(appCode))).text().contains("backups beside data")))
                .as("step 6e: confirmed not kept, and no kept folder is judged beside its backups")
                .containsExactly(false, false);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                .assign(InstanceModel.BACKUP_TARGET_ID, chosenBefore).updateAll();

            // 7. A snapshot's note is changed by its code; a call naming neither a snapshot nor an app is refused, and
            //    an incomplete snapshot is not put back.
            int snapshotId = record(InstanceSnapshotModel.class, cleanUp, row -> {
                row.set(InstanceSnapshotModel.INSTANCE_ID, appId);
                row.set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_FAILED);
            });
            String snapshotCode = McpCalls.code(InstanceSnapshotModel.MODEL_ID, snapshotId, operator);
            McpHttpSession.Answer noted = admin.call("snapshot_set",
                Map.of("code", snapshotCode, "note", "before upgrade " + tag));
            assertThat(noted.error()).as("step 7: " + noted.text()).isFalse();
            assertThat(noted.text()).as("step 7: the snapshot's code").contains(snapshotCode);
            assertThat((String) Models.get(InstanceSnapshotModel.class).findById(snapshotId)
                .get(InstanceSnapshotModel.NOTE)).as("step 7: the note is kept").isEqualTo("before upgrade " + tag);
            assertThat(admin.call("snapshot_set", Map.of("note", "nowhere")).error())
                .as("step 7: neither a snapshot nor an app").isTrue();
            assertThat(admin.call("snapshot_restore", Map.of("code", snapshotCode)).error())
                .as("step 7: a failed snapshot is not put back").isTrue();
            // (R10 Q10) The tool says what a failed restore does now: it puts the app's data back and starts it again,
            // never "leaves the app in error". Red on eb5e8894.
            assertThat(admin.tools().stream().filter(tool -> "snapshot_restore".equals(tool.get("name")))
                    .map(tool -> String.valueOf(tool.get("description"))).findFirst().orElse(""))
                .as("step 7: THE ASSERTION, snapshot_restore's description")
                .contains("puts the app's data back as it was and starts it again if it ran")
                .doesNotContain("leaves the app in error, not started. This");

            // 7b. Every kind that belongs to an app lists by the app's code, a dump by its database's.
            McpHttpSession.Answer snapshots = admin.call("list", Map.of("kind", "snapshot", "of", appCode));
            assertThat(snapshots.error()).as("step 7b: " + snapshots.text()).isFalse();
            assertThat(snapshots.text()).as("step 7b: the app's snapshot").contains(snapshotCode);
            for (String kind : List.of("backup", "volume", "app_device")) {
                McpHttpSession.Answer listed = admin.call("list", Map.of("kind", kind, "of", appCode));
                assertThat(listed.error()).as("step 7b: " + kind + " of the app: " + listed.text()).isFalse();
            }
            assertThat(admin.call("list", Map.of("kind", "database_dump", "of", databaseCode)).text())
                .as("step 7b: the database's dump").contains(dumpCode);
            assertThat(admin.call("read", Map.of("codes", List.of(dumpCode))).text())
                .as("step 7b: a dump's read states its size, in words").containsPattern("(?m)^size: \\S")
                .doesNotContain("12345678");

            // 7c. Taking a snapshot of an app is the write that must not run twice: request applies to it too.
            Map<?, ?> snapshotArguments = (Map<?, ?>) McpCoverage.offered(server, operator).stream()
                .filter(tool -> tool.name().equals("snapshot_set")).findFirst().orElseThrow()
                .inputSchema(operator).get("properties");
            assertThat(String.valueOf(((Map<?, ?>) snapshotArguments.get("request")).get("description")))
                .as("step 7c: request is for every code snapshot_set takes").doesNotContain("Only for code");
            assertThat(admin.call("snapshot_set", Map.of("code", appCode)).text())
                .as("step 7c: an app without volumes, said as an app").doesNotContain("Instance");

            // 8. The file tools name the app's file calls; a folder takes no content (refused before any file is
            //    touched), and this stopped app without volumes has nothing to read.
            assertThat(admin.call("describe", Map.of("code", appCode)).text()).as("step 8: describe names them")
                .contains("file_read code=" + appCode).contains("file_write code=" + appCode);
            McpHttpSession.Answer folderText = admin.call("file_write",
                Map.of("code", appCode, "path", "/data/notes", "folder", true, "content", "text"));
            assertThat(folderText.error()).as("step 8: a folder takes no content: " + folderText.text()).isTrue();
            assertThat(folderText.text()).as("step 8: the refusal names it").contains("content");
            assertThat(admin.call("file_read", Map.of("code", appCode)).error())
                .as("step 8: no volume to read").isTrue();
            McpHttpSession.Answer appRead = admin.call("read", Map.of("codes", List.of(appCode)));
            assertThat(appRead.text()).as("step 8: the app's read says how files get in, here that SFTP is off and"
                + " where an administrator switches it on, never a settings key, and that one file goes in by tool")
                .contains("files: SFTP is off on this server")
                .contains("then file_write with upload")
                .contains("An administrator switches SFTP on, at once: on local's page, or with server_set serves_sftp"
                    + " true.")
                .doesNotContain(HohenheimSettings.Sftp.ENABLED.getPath());
            assertThat(appRead.text()).as("step 8: what its host books for it, set no reserved memory (R3, H15)")
                .contains("memory booked: ").contains("because no reserved memory is set");
            // 8a. An app on a Node.js that would not read its limit: its read says what Hohenheim sets in its
            //     environment beside the variables the list names, with the figure and where it comes from.
            Row noded = Models.get(InstanceModel.class).findById(appId);
            Object plain = noded.get(InstanceModel.SETTINGS);
            noded.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "hohenheim/node-16:2",
                "memory_limit_mb", 1024)));
            Models.get(InstanceModel.class).save(noded);
            assertThat(admin.call("read", Map.of("codes", List.of(appCode))).text()).as("step 8a: told its memory")
                .contains("environment NODE_OPTIONS: --max-old-space-size=704 (Set by Hohenheim: ");
            noded.set(InstanceModel.SETTINGS, plain);
            Models.get(InstanceModel.class).save(noded);
            assertThat(appRead.text()).as("step 8a: another image's app is told nothing")
                .doesNotContain("environment NODE_OPTIONS");
            // 8b. A file past the tools' bound is refused in words that name the way it does go, SFTP, and who turns
            //     it on, never "here"; a managed file, a folder holding one and an archive entry landing on one name the
            //     tool that sets it, never a panel tab.
            assertThat(operator.text(McpToolSurface.forTool(HohenheimMicrocopy.VIOLATIONS.of("files_too_large")
                    .withArg("bytes", InstanceFiles.maxFileBytes()))))
                .as("step 8b: THE ASSERTION, the bound's tool words").contains("SFTP")
                .contains("only whoever runs the server turns SFTP on").contains("request_upload_path");
            assertThat(operator.text(McpToolSurface.forTool(HohenheimMicrocopy.VIOLATIONS.of("files_managed_config"))))
                .as("step 8b: a managed file's").contains("config_file_set").doesNotContain("Provisioning");
            for (String managed : List.of("files_managed_ancestor", "files_archive_managed")) {
                assertThat(operator.text(McpToolSurface.forTool(HohenheimMicrocopy.VIOLATIONS.of(managed)
                        .withArg("entry", "config/app.yml"))))
                    .as("step 8b: " + managed).contains("config_file_set").doesNotContain("Provisioning");
            }

            // 8c. SFTP running: the app's read says how files get in, and whether what the caller calls with is a
            //     password that works there: the assistant's key, carrying every scope of the password, is told it is
            //     one; the account's own session, which is no key, is told the way in, never that it works.
            List<Runnable> sftpRestore = new ArrayList<>();
            try {
                SftpTestClient.startServer(sftpRestore);
                assertThat(admin.call("read", Map.of("codes", List.of(appCode))).text())
                    .as("step 8c: THE ASSERTION, a key carrying the files' scopes is told it is a password there")
                    .contains("go in by SFTP").contains("the key you are calling with now is one");
                assertThat(operator.text(Objects.requireNonNull(HohenheimSftp.waysIn(List.of(String.valueOf(appId)),
                        operator, true).get(String.valueOf(appId)))))
                    .as("step 8c: a caller that is no such key is told the way in, never that it works")
                    .contains("go in by SFTP").doesNotContain("the key you are calling with now is one");
                // 8d. A reader with no address of its own (a service's key, as an assistant on a host calls with)
                //     has no SFTP sign-in: the way in names whose sign-in it takes, never an empty user (AP26 read
                //     "user ;" on Gobelijn, 2026-12-16).
                AccessContext service = AccessContext.detached(TestAccessContexts.service(9_701, "Host assistant"));
                assertThat(operator.text(Objects.requireNonNull(HohenheimSftp.waysIn(List.of(String.valueOf(appId)),
                        service, true).get(String.valueOf(appId)))))
                    .as("step 8d: THE ASSERTION, whose sign-in, never an empty user")
                    .contains("user <that person's address>." + appCode).contains("has no SFTP sign-in")
                    .doesNotContain("user ;");
            } finally {
                HohenheimSftp.stop();
                sftpRestore.forEach(Runnable::run);
            }

            // 9. The backup target is deleted by its code.
            McpHttpSession.Answer targetGone = admin.call("delete",
                Map.of("code", McpCalls.code(BackupTargetModel.MODEL_ID, targetId, operator)));
            assertThat(targetGone.error()).as("step 9: " + targetGone.text()).isFalse();
            assertThat(Models.get(BackupTargetModel.class).findById(targetId)).as("step 9: it is gone").isNull();

            // 10. app_move copy=true routes to the copy of an app, which a docker container is not offered: the tool
            //     names the app it does not apply to and no new app exists.
            long appsBefore = Models.get(InstanceModel.class).find().count();
            McpHttpSession.Answer notCopied = admin.call("app_move", Map.of("code", appCode, "copy", true));
            assertThat(notCopied.error()).as("step 10: " + notCopied.text()).isTrue();
            assertThat(notCopied.text()).as("step 10: the copy does not apply to the app, named")
                .contains("cannot be copied").contains(PREFIX + "app-" + tag);
            assertThat(Models.get(InstanceModel.class).find().count()).as("step 10: no new app").isEqualTo(appsBefore);

            // 10a. app_move copy=true beside a server or another Hohenheim to move to is refused in words, never a
            //      copy that ignores where it was asked to go: a copy lands on the app's own server.
            for (Map<String, Object> elsewhere : List.of(Map.<String, Object>of("server", "HS1"),
                    Map.<String, Object>of("to", "hohenheim", "hohenheim", "elsewhere"))) {
                Map<String, Object> call = new LinkedHashMap<>(elsewhere);
                call.put("code", appCode);
                call.put("copy", true);
                McpHttpSession.Answer refusedCopy = admin.call("app_move", call);
                assertThat(List.of(refusedCopy.error(), refusedCopy.text().isBlank(),
                        Models.get(InstanceModel.class).find().count()))
                    .as("step 10a (%s): THE ASSERTION, refused in words, no new app (%s)", elsewhere.keySet(),
                        refusedCopy.text())
                    .containsExactly(true, false, appsBefore);
            }

            // 10b. A customer who manages the app is refused its copy by the operator gate, before the app is judged:
            //      a copy places a new app on a host, which only an operator decides, and no new app exists.
            UUID customer = ApiSupport.user(PREFIX + "copy-" + tag + "@hohenheim.local", "Copy customer");
            cleanUp.push(() -> Models.get(UserModel.class).delete(customer));
            RecordGrants.grant(GrantSubjectType.USER, customer, InstanceModel.MODEL_ID, appId,
                HohenheimCapabilities.MANAGE, true);
            McpHttpSession own = McpCalls.presetSession(server, endpoint, customer, "Copy customer");
            McpHttpSession.Answer tenantCopy = own.call("app_move", Map.of("code", appCode, "copy", true));
            assertThat(List.of(tenantCopy.error(), tenantCopy.text().contains("cannot be copied"),
                    Models.get(InstanceModel.class).find().count()))
                .as("step 10b: THE ASSERTION, refused before the app is judged, no new app (%s)", tenantCopy.text())
                .containsExactly(true, false, appsBefore);
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            local.restore();
        }
    }
}
