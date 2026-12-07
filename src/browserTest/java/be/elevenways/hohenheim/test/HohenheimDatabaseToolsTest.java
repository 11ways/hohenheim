package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.cms.AppKindWrites;
import be.elevenways.hohenheim.server.cms.DatabaseRecordWrites;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.project.ProjectPeople;
import be.elevenways.hohenheim.server.project.ProjectRoles;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpCoverage;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The database tier and backup tools through the real MCP endpoint, as an administrator's key: an engine and a
 * database created and changed, an engine made one project's own and a database made for that project (on the host of
 * the engine it lands on), a MongoDB and its server made naming the memory a restore needs and a project's own one
 * placed on a host with room for that, a password that goes in and never comes out, a database attached to an app (the
 * link titled by both) and detached, one attached as it is made, a database on a server that failed to start failed
 * with the server's reason and both deleted, a backup target created, changed, tested, held by the dumps of a deleted
 * database until they are deleted, and deleted, and a backup restore routed by in_place; and a row per create argument
 * the database tool documents, each stored by the create.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class HohenheimDatabaseToolsTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "mcp-db-";

    @Test
    void anAdministratorSetsDatabasesAndBackupTargetsByToolsAlone() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            HostFixtures.makeLocalPlaceable(16L * 1024);
            // Its engines keep their data in Hohenheim folders: the host holds a quota for them, on a hermetic storage.
            HostFixtures.giveLocalVolumeQuota();
            FakeHostVolumes.install();
            cleanUp.push(FakeHostVolumes::uninstall);
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");

            // 1. A shared engine is created by name and kind; its ceiling changes, its name does not. The tool is
            //    database_server_set now: its former name still changes the engine, and says once what it is called.
            McpHttpSession.Answer engine = admin.call("database_server_set", Map.of("name", PREFIX + "engine-" + tag,
                "engine", DatabaseModel.ENGINE_POSTGRES, "memory_limit_mb", 256));
            assertThat(engine.error()).as("step 1: " + engine.text()).isFalse();
            String engineCode = codeIn(engine.text(), "DE");
            int engineId = keyOf(DatabaseEngineModel.MODEL_ID, engineCode, cleanUp);
            assertThat((String) row(DatabaseEngineModel.MODEL_ID, engineId).get(DatabaseEngineModel.IMAGE))
                .as("step 1: THE ASSERTION, a new server stores the image it runs, PostgreSQL 19 with pgvector")
                .isEqualTo("pgvector/pgvector:pg19");
            McpHttpSession.Answer resized = admin.call("database_engine_set",
                Map.of("code", engineCode, "memory_limit_mb", 512));
            assertThat(resized.error()).as("step 1: " + resized.text()).isFalse();
            assertThat(resized.text()).as("step 1: what changed, by the former name").contains(engineCode)
                .contains("memory_limit_mb", "The tool database_engine_set is now called database_server_set.");
            assertThat((Integer) row(DatabaseEngineModel.MODEL_ID, engineId).get(DatabaseEngineModel.MEMORY_LIMIT_MB))
                .as("step 1: the new ceiling").isEqualTo(512);
            McpHttpSession.Answer renamed = admin.call("database_server_set",
                Map.of("code", engineCode, "name", "elsewhere"));
            assertThat(renamed.error()).as("step 1: a name is fixed: " + renamed.text()).isTrue();
            assertThat(renamed.text()).as("step 1: the refusal names it").contains("name");
            // 1a. The kind's former word lists the servers under the word they have now, said once.
            McpHttpSession.Answer servers = admin.call("list", Map.of("kind", "database_engine"));
            assertThat(servers.error()).as("step 1a: " + servers.text()).isFalse();
            assertThat(servers.text()).as("step 1a: THE ASSERTION, listed by the former word")
                .contains("The kind database_engine is now called database_server.", engineCode);

            // 1b. Made one project's own by tool, the engine's read names that project by code and name, each fact by
            //     the argument setting it; only_for without for_everyone false is refused by name, never dropped.
            String projectName = PREFIX + "project-" + tag;
            int projectId = ApiSupport.project(projectName);
            String projectCode = McpCalls.code(ProjectModel.MODEL_ID, projectId, TenantConduits.operator());
            McpHttpSession.Answer dropped = admin.call("database_server_set", Map.of("name",
                PREFIX + "dropped-" + tag, "engine", DatabaseModel.ENGINE_POSTGRES, "only_for", projectCode));
            assertThat(dropped.error()).as("step 1b: " + dropped.text()).isTrue();
            assertThat(dropped.text()).as("step 1b: the refusal says what it needs")
                .contains("only_for applies only when for_everyone is false");
            assertThat(Models.get(DatabaseEngineModel.class).find()
                .where(DatabaseEngineModel.NAME.eq(PREFIX + "dropped-" + tag)).count()).as("step 1b: none made")
                .isZero();
            McpHttpSession.Answer reserved = admin.call("database_server_set", Map.of("code", engineCode,
                "for_everyone", false, "only_for", projectCode));
            assertThat(reserved.error()).as("step 1b: " + reserved.text()).isFalse();
            String engineRead = admin.call("read", Map.of("codes", List.of(engineCode))).text();
            assertThat(engineRead).as("step 1b: THE ASSERTION, the project by code and name under its argument")
                .containsPattern("(?m)^only_for\\b[^\\n]*: " + projectCode + "\\b[^\\n]*" + Pattern.quote(projectName))
                .containsPattern("(?m)^for_everyone\\b")
                .doesNotContain("(set in the panel): " + projectId);

            // 2. A create without its engine says what it needs; a dedicated database is created with a password that
            //    no answer repeats, its database name and user derived from its name as a project's are.
            McpHttpSession.Answer lacking = admin.call("database_set", Map.of("name", PREFIX + "lacking-" + tag));
            assertThat(lacking.error()).as("step 2: " + lacking.text()).isTrue();
            assertThat(lacking.text()).as("step 2: what a create needs").contains("name and engine");
            String password = "fixture-password-" + tag;
            String databaseName = PREFIX + "db-" + tag;
            McpHttpSession.Answer created = admin.call("database_set", Map.of("name", databaseName,
                "engine", DatabaseModel.ENGINE_POSTGRES, "placement", DatabaseModel.PLACEMENT_DEDICATED,
                "password", password, "memory_limit_mb", 256));
            assertThat(created.error()).as("step 2: " + created.text()).isFalse();
            assertThat(created.text()).as("step 2: the password never comes out").doesNotContain(password);
            String databaseCode = codeIn(created.text(), "DB");
            int databaseId = keyOf(DatabaseModel.MODEL_ID, databaseCode, cleanUp);
            assertThat((String) row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.DB_PASSWORD))
                .as("step 2: the password given is the one stored").isEqualTo(password);
            assertThat((String) row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.DB_NAME))
                .as("step 2: the database name derived").isEqualTo(databaseName.replace('-', '_'));
            assertThat((String) row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.DB_USER))
                .as("step 2: and its user").isEqualTo(TenantDatabases.userNameFor(databaseName));
            assertThat((String) row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.IMAGE))
                .as("step 2: THE ASSERTION, and so does a new dedicated database").isEqualTo("pgvector/pgvector:pg19");
            assertThat(admin.call("read", Map.of("codes", List.of(databaseCode))).text())
                .as("step 2: a read shows no password").doesNotContain(password);

            // 2b. A database made for no project on that project's own engine is refused, saying whose it is and what
            //     to do; an engine named beside a placement that is not shared is refused by name, never dropped.
            String localCode = McpCalls.code(HostModel.MODEL_ID, HostModel.localHostId(),
                TenantConduits.operator());
            McpHttpSession.Answer outside = admin.call("database_set", Map.of("name", PREFIX + "out" + tag,
                "engine", DatabaseModel.ENGINE_POSTGRES, "placement", DatabaseModel.PLACEMENT_SHARED,
                DatabaseRecordWrites.ENGINE, engineCode, "host", localCode));
            assertThat(outside.error()).as("step 2b: " + outside.text()).isTrue();
            assertThat(outside.text()).as("step 2b: THE ASSERTION, whose server it is and how to use it")
                .contains("is only for " + projectName).contains(projectCode);
            McpHttpSession.Answer unplaced = admin.call("database_set", Map.of("name", PREFIX + "un" + tag,
                "engine", DatabaseModel.ENGINE_POSTGRES, "placement", DatabaseModel.PLACEMENT_DEDICATED,
                DatabaseRecordWrites.ENGINE, engineCode, "project", projectCode));
            assertThat(unplaced.error()).as("step 2b: " + unplaced.text()).isTrue();
            assertThat(unplaced.text()).as("step 2b: the engine needs a shared database")
                .contains(DatabaseRecordWrites.ENGINE + " applies only when placement is shared");
            McpHttpSession.Answer derives = admin.call("database_set", Map.of("name", PREFIX + "dn" + tag,
                "engine", DatabaseModel.ENGINE_POSTGRES, "project", projectCode, "db_name", "elsewhere"));
            assertThat(derives.error()).as("step 2b: " + derives.text()).isTrue();
            assertThat(derives.text()).as("step 2b: a project's database names its own").contains("db_name");
            assertThat(Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.contains(tag)).count())
                .as("step 2b: nothing was made").isEqualTo(1L);

            // 2c. A database made for the project by an administrator's tool, given name, engine and project alone,
            //     is that project's and lands on the project's own engine, its default; its read names that engine by
            //     the argument that sets it and the project as a fact of its own, and a list and a read name it by the
            //     name given, never the stored one its project's prefix leads.
            String given = PREFIX + "p" + tag;
            McpHttpSession.Answer forProject = admin.call("database_set", Map.of("name", given,
                "engine", DatabaseModel.ENGINE_POSTGRES, "project", projectCode));
            assertThat(forProject.error()).as("step 2c: " + forProject.text()).isFalse();
            String projectDatabase = codeIn(forProject.text(), "DB");
            int projectDatabaseId = keyOf(DatabaseModel.MODEL_ID, projectDatabase, cleanUp);
            assertThat((Integer) row(DatabaseModel.MODEL_ID, projectDatabaseId).get(DatabaseModel.ENGINE_ID))
                .as("step 2c: THE ASSERTION, on the project's own engine").isEqualTo(engineId);
            Row owner = Projects.projectOf(DatabaseModel.MODEL_ID, String.valueOf(projectDatabaseId));
            assertThat(owner).as("step 2c: the project's").isNotNull();
            assertThat((Integer) owner.get(ProjectModel.ID)).as("step 2c: that project").isEqualTo(projectId);
            String storedName = row(DatabaseModel.MODEL_ID, projectDatabaseId).get(DatabaseModel.NAME);
            assertThat(storedName).as("step 2c: stored under its project's prefix").isNotEqualTo(given)
                .endsWith("-" + given);
            assertThat(forProject.text()).as("step 2c: the create answer names it as given").contains(given)
                .doesNotContain(storedName);
            assertThat(admin.call("read", Map.of("codes", List.of(projectDatabase))).text())
                .as("step 2c: its engine by the argument")
                .containsPattern("(?m)^" + DatabaseRecordWrites.ENGINE + "\\b[^\\n]*" + engineCode)
                .as("step 2c: THE ASSERTION, the project by code and name under its argument")
                .containsPattern("(?m)^project\\b[^\\n]*: " + projectCode + "\\b[^\\n]*" + Pattern.quote(projectName))
                .as("step 2c: the name given, never the stored one").contains(given).doesNotContain(storedName);
            assertThat(admin.call("list", Map.of("kind", "database", "search", given)).text())
                .as("step 2c: listed by the name given beside its project")
                .contains(projectDatabase + " " + given).contains(projectCode).doesNotContain(storedName);

            // 2d. A project whose own engine lives on another host: the administrator's database for it, given no
            //     host, runs on that engine's host; a host named beside it that is not that one is refused.
            int farHost = HostFixtures.admittedDockerHost(PREFIX + "far-host-" + tag, 16384);
            HostFixtures.giveVolumeQuota(farHost);
            cleanUp.push(() -> removeHostAndWorkloads(farHost));
            String farHostCode = McpCalls.code(HostModel.MODEL_ID, farHost, TenantConduits.operator());
            String farName = PREFIX + "far-project-" + tag;
            String farCode = McpCalls.code(ProjectModel.MODEL_ID, ApiSupport.project(farName),
                TenantConduits.operator());
            McpHttpSession.Answer farEngine = admin.call("database_server_set", Map.of("name",
                PREFIX + "far-engine-" + tag, "engine", DatabaseModel.ENGINE_POSTGRES, "host", farHostCode,
                "for_everyone", false, "only_for", farCode));
            assertThat(farEngine.error()).as("step 2d: " + farEngine.text()).isFalse();
            int farEngineId = keyOf(DatabaseEngineModel.MODEL_ID, codeIn(farEngine.text(), "DE"), cleanUp);
            McpHttpSession.Answer far = admin.call("database_set", Map.of("name", PREFIX + "far" + tag,
                "engine", DatabaseModel.ENGINE_POSTGRES, "project", farCode));
            assertThat(far.error()).as("step 2d: " + far.text()).isFalse();
            int farDatabaseId = keyOf(DatabaseModel.MODEL_ID, codeIn(far.text(), "DB"), cleanUp);
            assertThat((Integer) row(DatabaseModel.MODEL_ID, farDatabaseId).get(DatabaseModel.HOST_ID))
                .as("step 2d: THE ASSERTION, on the host of the engine it lands on").isEqualTo(farHost);
            assertThat((Integer) row(DatabaseModel.MODEL_ID, farDatabaseId).get(DatabaseModel.ENGINE_ID))
                .as("step 2d: that project's engine").isEqualTo(farEngineId);
            McpHttpSession.Answer near = admin.call("database_set", Map.of("name", PREFIX + "near" + tag,
                "engine", DatabaseModel.ENGINE_POSTGRES, "project", farCode, "host", localCode));
            assertThat(near.error()).as("step 2d: " + near.text()).isTrue();
            assertThat(near.text()).as("step 2d: another host named is refused, saying where the engine runs")
                .contains("runs on " + PREFIX + "far-host-" + tag);
            assertThat(Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.contains("near" + tag))
                .count()).as("step 2d: nothing was made").isZero();

            // 2e. The administrator's own database, for no project, on a server of another host, given no host, runs on
            //     that server's host, as a project's does; another host named beside it is refused alike.
            McpHttpSession.Answer farShared = admin.call("database_server_set", Map.of("name",
                PREFIX + "far-shared-" + tag, "engine", DatabaseModel.ENGINE_POSTGRES, "host", farHostCode));
            assertThat(farShared.error()).as("step 2e: " + farShared.text()).isFalse();
            String farSharedCode = codeIn(farShared.text(), "DE");
            keyOf(DatabaseEngineModel.MODEL_ID, farSharedCode, cleanUp);
            McpHttpSession.Answer ownFar = admin.call("database_set", Map.of("name", PREFIX + "ownfar" + tag,
                "engine", DatabaseModel.ENGINE_POSTGRES, DatabaseRecordWrites.ENGINE, farSharedCode));
            // Shared is the default placement: the server is named without restating it (the rehearsal's call).
            assertThat(ownFar.error()).as("step 2e: " + ownFar.text()).isFalse();
            String ownFarCode = codeIn(ownFar.text(), "DB");
            int ownFarId = keyOf(DatabaseModel.MODEL_ID, ownFarCode, cleanUp);
            assertThat((Integer) row(DatabaseModel.MODEL_ID, ownFarId).get(DatabaseModel.HOST_ID))
                .as("step 2e: THE ASSERTION, on the host of the server it names").isEqualTo(farHost);
            assertThat(Projects.projectOf(DatabaseModel.MODEL_ID, String.valueOf(ownFarId)))
                .as("step 2e: no project's").isNull();
            McpHttpSession.Answer ownNear = admin.call("database_set", Map.of("name", PREFIX + "ownnear" + tag,
                "engine", DatabaseModel.ENGINE_POSTGRES, "placement", DatabaseModel.PLACEMENT_SHARED,
                DatabaseRecordWrites.ENGINE, farSharedCode, "host", localCode));
            assertThat(ownNear.error()).as("step 2e: " + ownNear.text()).isTrue();
            assertThat(ownNear.text()).as("step 2e: another host named is refused, naming the server and where it runs")
                .contains("Database server '" + PREFIX + "far-shared-" + tag + "' runs on " + PREFIX + "far-host-" + tag);
            assertThat(Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.contains("ownnear" + tag))
                .count()).as("step 2e: nothing was made").isZero();

            // 2f. A MongoDB made now names its own memory limit, the 1536 MB a restore of a sizable dump was measured
            //     to need, where its create gives none: a dedicated database and a server alike. An ephemeral one
            //     names none and keeps its tmpfs footprint; a limit given is kept (CreateArgument.MEMORY_LIMIT).
            McpHttpSession.Answer mongo = admin.call("database_set", Map.of("name", PREFIX + "mongo" + tag,
                "engine", DatabaseModel.ENGINE_MONGO, "placement", DatabaseModel.PLACEMENT_DEDICATED));
            assertThat(mongo.error()).as("step 2f: " + mongo.text()).isFalse();
            int mongoId = keyOf(DatabaseModel.MODEL_ID, codeIn(mongo.text(), "DB"), cleanUp);
            assertThat((Integer) row(DatabaseModel.MODEL_ID, mongoId).get(DatabaseModel.MEMORY_LIMIT_MB))
                .as("step 2f: THE ASSERTION, a new MongoDB stores 1536").isEqualTo(1536);
            McpHttpSession.Answer mongoServer = admin.call("database_server_set", Map.of("name",
                PREFIX + "mongo-server-" + tag, "engine", DatabaseModel.ENGINE_MONGO));
            assertThat(mongoServer.error()).as("step 2f: " + mongoServer.text()).isFalse();
            int mongoServerId = keyOf(DatabaseEngineModel.MODEL_ID, codeIn(mongoServer.text(), "DE"), cleanUp);
            assertThat((Integer) row(DatabaseEngineModel.MODEL_ID, mongoServerId)
                .get(DatabaseEngineModel.MEMORY_LIMIT_MB)).as("step 2f: and so does a new MongoDB server")
                .isEqualTo(1536);
            McpHttpSession.Answer fleeting = admin.call("database_set", Map.of("name", PREFIX + "fleeting" + tag,
                "engine", DatabaseModel.ENGINE_MONGO, "placement", DatabaseModel.PLACEMENT_DEDICATED,
                "ephemeral", true));
            assertThat(fleeting.error()).as("step 2f: " + fleeting.text()).isFalse();
            int fleetingId = keyOf(DatabaseModel.MODEL_ID, codeIn(fleeting.text(), "DB"), cleanUp);
            assertThat((Integer) row(DatabaseModel.MODEL_ID, fleetingId).get(DatabaseModel.MEMORY_LIMIT_MB))
                .as("step 2f: an ephemeral one names none").isNull();

            // 2g. (SM1) A MongoDB on a server of its own, for a project whose hosts are one with room for 512 MB but
            //     not the 1536 its row books, and one with room for that: its host is picked for the 1536 it books.
            //     Only the small host allowed, it is refused in the pick's words and nothing is made (red before: picked
            //     at the kind's 512, it was made there and its engine could never start); both allowed, it lands on
            //     the second.
            long reserve = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB);
            double ratio = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Capacity.MEMORY_OVERCOMMIT_RATIO);
            int smallHost = HostFixtures.admittedDockerHost(PREFIX + "small-" + tag,
                reserve + (long) Math.ceil(1024 / ratio));
            int roomyHost = HostFixtures.admittedDockerHost(PREFIX + "roomy-" + tag,
                reserve + (long) Math.ceil(2048 / ratio));
            for (int host : List.of(smallHost, roomyHost)) {
                HostFixtures.giveVolumeQuota(host);
                cleanUp.push(() -> removeHostAndWorkloads(host));
            }
            assertThat(List.of(InstanceCapacity.budgetMbOf(row(HostModel.MODEL_ID, smallHost)),
                    InstanceCapacity.budgetMbOf(row(HostModel.MODEL_ID, roomyHost))))
                .as("step 2g: room for 1 GB on the first, 2 GB on the second").containsExactly(1024L, 2048L);
            String roomName = PREFIX + "room-" + tag;
            int roomId = ApiSupport.project(roomName);
            String roomCode = McpCalls.code(ProjectModel.MODEL_ID, roomId, TenantConduits.operator());
            // The project's own person makes it: placed on the hosts the project allows, as an administrator's is not.
            UUID creatorId = ApiSupport.user(PREFIX + "room-creator-" + tag + "@db.test", PREFIX + "Room Creator");
            ProjectPeople.setRole(TenantConduits.operator(), Models.get(ProjectModel.class).findById(roomId),
                new SubjectTag(GrantSubjectType.USER, creatorId), ProjectRoles.CREATOR, List.of());
            McpHttpSession creator = McpCalls.presetSession(server, endpoint, creatorId, PREFIX + "Room Creator");
            cleanUp.push(() -> HardDeletes.where(Models.get(DatabaseModel.class),
                DatabaseModel.NAME.contains("cramped" + tag)));
            String smallCode = McpCalls.code(HostModel.MODEL_ID, smallHost, TenantConduits.operator());
            String roomyCode = McpCalls.code(HostModel.MODEL_ID, roomyHost, TenantConduits.operator());
            McpHttpSession.Answer smallOnly = admin.call("project_allowance_set", Map.of("code", roomCode,
                "database_servers_" + DatabaseModel.ENGINE_MONGO, List.of(codeIn(mongoServer.text(), "DE")),
                "own_database_servers", true, "hosts", List.of(smallCode)));
            assertThat(smallOnly.error()).as("step 2g: " + smallOnly.text()).isFalse();
            McpHttpSession.Answer cramped = creator.call("database_set", Map.of("name", PREFIX + "cramped" + tag,
                "engine", DatabaseModel.ENGINE_MONGO, "project", roomCode,
                "placement", DatabaseModel.PLACEMENT_DEDICATED));
            assertThat(List.of(cramped.error(), Models.get(DatabaseModel.class).find()
                    .where(DatabaseModel.NAME.contains("cramped" + tag)).count()))
                .as("step 2g: THE ASSERTION, refused by the pick, nothing made: " + cramped.text())
                .containsExactly(true, 0L);
            assertThat(cramped.text()).as("step 2g: in the pick's words, for what its row books")
                .contains("out of memory").contains("1.5 GB");
            McpHttpSession.Answer both = admin.call("project_allowance_set", Map.of("code", roomCode,
                "hosts", List.of(smallCode, roomyCode)));
            assertThat(both.error()).as("step 2g: " + both.text()).isFalse();
            McpHttpSession.Answer roomy = creator.call("database_set", Map.of("name", PREFIX + "roomy" + tag,
                "engine", DatabaseModel.ENGINE_MONGO, "project", roomCode,
                "placement", DatabaseModel.PLACEMENT_DEDICATED));
            assertThat(roomy.error()).as("step 2g: " + roomy.text()).isFalse();
            int roomyId = keyOf(DatabaseModel.MODEL_ID, codeIn(roomy.text(), "DB"), cleanUp);
            assertThat(List.<Object>of(row(DatabaseModel.MODEL_ID, roomyId).get(DatabaseModel.HOST_ID),
                    row(DatabaseModel.MODEL_ID, roomyId).get(DatabaseModel.MEMORY_LIMIT_MB),
                    InstanceCapacity.bookedMbOn(roomyHost)))
                .as("step 2g: THE ASSERTION, on the second host, booking there the 1536 it stores")
                .containsExactly(roomyHost, 1536, 1536L);

            // 3. Its ceiling changes; a password and a generated one at once are refused by name, and a password
            //    change runs the Change password button's availability (a database that does not serve yet).
            McpHttpSession.Answer ceiling = admin.call("database_set",
                Map.of("code", databaseCode, "memory_limit_mb", 384));
            assertThat(ceiling.error()).as("step 3: " + ceiling.text()).isFalse();
            assertThat((Integer) row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.MEMORY_LIMIT_MB))
                .as("step 3: the new ceiling").isEqualTo(384);
            McpHttpSession.Answer twice = admin.call("database_set", Map.of("code", databaseCode,
                "password", "another-password-" + tag, "generate_password", true));
            assertThat(twice.error()).as("step 3: " + twice.text()).isTrue();
            assertThat(twice.text()).as("step 3: the refusal names it").contains("generate_password");
            McpHttpSession.Answer notServing = admin.call("database_set", Map.of("code", databaseCode,
                "password", "another-password-" + tag));
            assertThat(notServing.error()).as("step 3: not serving: " + notServing.text()).isTrue();
            assertThat(notServing.text()).as("step 3: the refusal names it").contains("password")
                .doesNotContain("another-password-" + tag);
            McpHttpSession.Answer frozen = admin.call("database_set", Map.of("code", databaseCode, "db_user", "x"));
            assertThat(frozen.error()).as("step 3: credentials are fixed: " + frozen.text()).isTrue();
            assertThat(frozen.text()).as("step 3: the refusal names it").contains("db_user");
            // 3b. The image a database or server runs keeps its line: naming it again changes nothing, a pin of the
            //     same repository and major is stored for the next recreate, another line is refused in words that
            //     say why and how to move instead, nothing written. A shared database runs its server's image, which
            //     its read shows and which a pin of it changes on the server. A row stored before images were stored
            //     names none and keeps running 17, on 17's data folder.
            String pin = "pgvector/pgvector:0.8.7-pg19";
            McpHttpSession.Answer same = admin.call("database_set", Map.of("code", databaseCode,
                "image", "pgvector/pgvector:pg19"));
            assertThat(same.error()).as("step 3b: its own image: " + same.text()).isFalse();
            McpHttpSession.Answer pinned = admin.call("database_set", Map.of("code", databaseCode, "image", pin));
            assertThat(pinned.error()).as("step 3b: a pin of its line: " + pinned.text()).isFalse();
            McpHttpSession.Answer older = admin.call("database_set", Map.of("code", databaseCode,
                "image", "postgres:17-alpine"));
            assertThat(older.error()).as("step 3b: another line: " + older.text()).isTrue();
            assertThat(older.text()).as("step 3b: THE ASSERTION, why and what to do instead")
                .contains("runs " + pin + ", and only another tag of that image line")
                .contains("back the database up, make a new database with that image and restore the backup");
            McpHttpSession.Answer serverImage = admin.call("database_server_set", Map.of("code", engineCode,
                "image", "postgres:18"));
            assertThat(serverImage.error()).as("step 3b: a server's other line: " + serverImage.text()).isTrue();
            assertThat(serverImage.text()).as("step 3b: in a server's words")
                .contains("Database server").contains("make a new database server with that image");
            McpHttpSession.Answer serverPin = admin.call("database_server_set", Map.of("code", engineCode,
                "image", pin));
            assertThat(serverPin.error()).as("step 3b: a server's pin of its line: " + serverPin.text()).isFalse();
            assertThat(List.of((String) row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.IMAGE),
                    (String) row(DatabaseEngineModel.MODEL_ID, engineId).get(DatabaseEngineModel.IMAGE)))
                .as("step 3b: THE ASSERTION, the pins stored, the refused lines not").containsExactly(pin, pin);
            McpHttpSession.Answer sharedPin = admin.call("database_set", Map.of("code", ownFarCode, "image", pin));
            assertThat(sharedPin.error()).as("step 3b: a shared database's pin: " + sharedPin.text()).isTrue();
            assertThat(sharedPin.text()).as("step 3b: THE ASSERTION, it is its server's to pin")
                .contains("runs the image of its database server " + PREFIX + "far-shared-" + tag);
            assertThat(List.of(String.valueOf((Object) row(DatabaseModel.MODEL_ID, ownFarId).get(DatabaseModel.IMAGE)),
                    EngineHost.runningImage(row(DatabaseModel.MODEL_ID, ownFarId))))
                .as("step 3b: THE ASSERTION, a shared database's own column is not what it runs")
                .containsExactly("null", "pgvector/pgvector:pg19");
            assertThat(admin.call("read", Map.of("codes", List.of(ownFarCode))).text())
                .as("step 3b: its read shows the image its server runs")
                .containsPattern("(?m)^image\\b[^\\n]*: pgvector/pgvector:pg19$");
            int stored = FixtureRows.record(DatabaseModel.class, cleanUp, row -> {
                row.set(DatabaseModel.NAME, PREFIX + "stored-" + tag);
                row.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
                row.set(DatabaseModel.DB_USER, "storeduser");
                row.set(DatabaseModel.DB_PASSWORD, "stored-password-1");
                row.set(DatabaseModel.DB_NAME, "storeddb");
                row.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
            });
            String storedImage = EngineHost.dedicated(row(DatabaseModel.MODEL_ID, stored)).resolvedImage();
            assertThat(List.of(storedImage, ManagedDatabase.Engine.POSTGRES.dataPath(storedImage)))
                .as("step 3b: THE ASSERTION, a row naming no image runs 17 on 17's folder")
                .containsExactly("postgres:17-alpine", "/var/lib/postgresql/data");

            // 4. The database is attached to an app on its host, its prefix changed, then detached by delete.
            int appId = FixtureRows.record(InstanceModel.class, cleanUp, row -> {
                row.set(InstanceModel.NAME, PREFIX + "app-" + tag);
                row.set(InstanceModel.KIND, "hohenheim:docker_container");
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest")));
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            });
            String appCode = McpCalls.code(InstanceModel.MODEL_ID, appId, TenantConduits.operator());
            McpHttpSession.Answer attached = admin.call("app_database_set",
                Map.of("app", appCode, "database", databaseCode, "env_prefix", "MAIN"));
            assertThat(attached.error()).as("step 4: " + attached.text()).isFalse();
            String linkCode = codeIn(attached.text(), "DL");
            int linkId = keyOf(InstanceDatabaseModel.MODEL_ID, linkCode, cleanUp);
            McpHttpSession.Answer prefixed = admin.call("app_database_set", Map.of("code", linkCode, "env_prefix",
                "SHOP"));
            assertThat(prefixed.error()).as("step 4: " + prefixed.text()).isFalse();
            assertThat((String) row(InstanceDatabaseModel.MODEL_ID, linkId).get(InstanceDatabaseModel.ENV_PREFIX))
                .as("step 4: the new prefix").isEqualTo("SHOP");
            McpHttpSession.Answer moved = admin.call("app_database_set", Map.of("code", linkCode, "app", appCode));
            assertThat(moved.error()).as("step 4: an attachment never moves: " + moved.text()).isTrue();
            assertThat(moved.text()).as("step 4: the refusal names it").contains("app");
            // 4a. The link is titled by its two sides, the database and the app by the names people see, in a list
            //     and a read, and a read names both by code.
            String linkTitle = databaseName + " on " + PREFIX + "app-" + tag;
            assertThat(admin.call("list", Map.of("kind", "app_database")).text())
                .as("step 4a: THE ASSERTION, listed by both sides, never by its prefix or its class and id")
                .containsPattern("\\b" + linkCode + "\\b[^\\n]*" + Pattern.quote(linkTitle));
            assertThat(admin.call("read", Map.of("codes", List.of(linkCode))).text())
                .as("step 4a: a read names it so, and both sides by code").contains(linkTitle)
                .containsPattern("\\b" + databaseCode + "\\b").containsPattern("\\b" + appCode + "\\b");
            //     A page of links is titled in one read per side however many links it holds: the link to a second app
            //     titled alone, then beside the first, costs no read of either side the one did not.
            int otherAppId = FixtureRows.record(InstanceModel.class, cleanUp, row -> {
                row.set(InstanceModel.NAME, PREFIX + "other-" + tag);
                row.set(InstanceModel.KIND, "hohenheim:docker_container");
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest")));
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            });
            InstanceDatabaseModel links = Models.get(InstanceDatabaseModel.class);
            Row link = row(InstanceDatabaseModel.MODEL_ID, linkId);
            Row otherLink = links.createEmptyRow();
            otherLink.set(InstanceDatabaseModel.INSTANCE_ID, otherAppId);
            otherLink.set(InstanceDatabaseModel.DATABASE_ID, databaseId);
            String otherTitle = databaseName + " on " + PREFIX + "other-" + tag;
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) links.getResolvedDatasource());
            probe.reset();
            assertThat(links.resolveDisplayTitles(List.of(otherLink), null, TenantConduits.operator()))
                .as("step 4a: one link titled").containsExactly(otherTitle);
            int appReads = probe.queriesAgainst(InstanceModel.MODEL_ID);
            int databaseReads = probe.queriesAgainst(DatabaseModel.MODEL_ID);
            probe.reset();
            assertThat(links.resolveDisplayTitles(List.of(link, otherLink), null, TenantConduits.operator()))
                .as("step 4a: two links titled").containsExactly(linkTitle, otherTitle);
            assertThat(probe.queriesAgainst(InstanceModel.MODEL_ID))
                .as("step 4a: THE ASSERTION, the apps of two links read as often as of one").isLessThanOrEqualTo(appReads);
            assertThat(probe.queriesAgainst(DatabaseModel.MODEL_ID))
                .as("step 4a: and their databases").isLessThanOrEqualTo(databaseReads);
            assertThat(admin.call("describe", Map.of("code", databaseCode)).text())
                .as("step 4: describe names the change").contains("database_set code=" + databaseCode);
            McpHttpSession.Answer detached = admin.call("delete", Map.of("code", linkCode));
            assertThat(detached.error()).as("step 4: " + detached.text()).isFalse();
            assertThat(Models.get(InstanceDatabaseModel.class).findById(linkId)).as("step 4: detached").isNull();

            // 4b. An administrator's own database made with the app that uses it, by the argument a project's people
            //     use, is attached to that app as it is made; its read names the app by code and name.
            McpHttpSession.Answer usedBy = admin.call("database_set", Map.of("name", PREFIX + "used" + tag,
                "engine", DatabaseModel.ENGINE_POSTGRES, "placement", DatabaseModel.PLACEMENT_DEDICATED,
                "memory_limit_mb", 256, DatabaseRecordWrites.USED_BY.getName(), appCode));
            assertThat(usedBy.error()).as("step 4b: " + usedBy.text()).isFalse();
            String usedByCode = codeIn(usedBy.text(), "DB");
            int usedById = keyOf(DatabaseModel.MODEL_ID, usedByCode, cleanUp);
            Row usedLink = Models.get(InstanceDatabaseModel.class).find()
                .where(InstanceDatabaseModel.DATABASE_ID.eq(usedById)).first();
            assertThat(usedLink).as("step 4b: THE ASSERTION, attached as it is made").isNotNull();
            cleanUp.push(() -> HardDeletes.row(Models.get(InstanceDatabaseModel.class), usedLink));
            assertThat((Integer) usedLink.get(InstanceDatabaseModel.INSTANCE_ID)).as("step 4b: to that app")
                .isEqualTo(appId);
            assertThat(admin.call("read", Map.of("codes", List.of(usedByCode))).text())
                .as("step 4b: its read names the app by code and name under its argument")
                .containsPattern("(?m)^" + DatabaseRecordWrites.USED_BY.getName() + "\\b[^\\n]*: " + appCode
                    + "\\b[^\\n]*" + Pattern.quote(PREFIX + "app-" + tag))
                .as("step 4b: no project, being the operator's own").doesNotContainPattern("(?m)^project\\b");

            // 4c. A database on a server that failed to start is failed itself, with the server's reason, and both
            //     can be deleted by tool: the database first, then the server it no longer hosts. The fake daemon's
            //     server never publishes a port, so it never serves.
            Poll.until("step 4c: the database's provisioning ended", Duration.ofSeconds(20), () -> !DatabaseModel
                .STATUS_PROVISIONING.equals(row(DatabaseModel.MODEL_ID, projectDatabaseId).get(DatabaseModel.STATUS)));
            Row failedServer = row(DatabaseEngineModel.MODEL_ID, engineId);
            assertThat((String) failedServer.get(DatabaseEngineModel.STATUS)).as("step 4c: the server failed")
                .isEqualTo(DatabaseModel.STATUS_FAILED);
            Row onFailed = row(DatabaseModel.MODEL_ID, projectDatabaseId);
            assertThat((String) onFailed.get(DatabaseModel.STATUS))
                .as("step 4c: THE ASSERTION, the database is failed, never provisioning").isEqualTo(
                    DatabaseModel.STATUS_FAILED);
            String storedReason = onFailed.get(DatabaseModel.FAILURE_REASON);
            Microcopy kept = StoredRefusalWords.read(storedReason);
            assertThat(kept).as("step 4c: THE ASSERTION, its reason is kept as words, never one language's text")
                .isNotNull();
            assertThat(kept.key()).as("step 4c: the words of its server not starting")
                .isEqualTo("database_engine_not_started");
            assertThat(HohenheimViolations.storedText(storedReason)).as("step 4c: with its server's reason")
                .startsWith("Its database server '" + PREFIX + "engine-" + tag + "' did not start: ")
                .doesNotContain("1 violation(s)");
            assertThat(kept.resolve(LocaleChain.ofTags("nl"), MessageResolvers.getDefault()))
                .as("step 4c: which a Dutch reader reads in Dutch")
                .startsWith("Haar databaseserver '" + PREFIX + "engine-" + tag + "' startte niet: ");
            assertThat(StoredRefusalWords.read(failedServer.get(DatabaseEngineModel.FAILURE_REASON)))
                .as("step 4c: and so is the server's own reason").isNotNull();
            // 4d. Its record form, which shows that reason, saved with a change of its own: the reason it keeps is the
            //     stored line, never the words its reader was shown.
            PanelResourceCalls.Answer saved = PanelResourceCalls.saveRecordForm("admin", HohenheimSlugs.DATABASES,
                projectDatabaseId, null, Map.of(DatabaseModel.DUMPS_KEPT.getInputName(), "3"),
                TenantConduits.operator());
            Row savedFailed = row(DatabaseModel.MODEL_ID, projectDatabaseId);
            assertThat(List.of(saved.status() < 400,
                    String.valueOf((Object) savedFailed.get(DatabaseModel.DUMPS_KEPT)),
                    String.valueOf((Object) savedFailed.get(DatabaseModel.FAILURE_REASON))))
                .as("step 4d: THE ASSERTION, saved, its change stored and its failure reason as it was (%s)",
                    saved.result())
                .containsExactly(true, "3", storedReason);
            McpHttpSession.Answer failedGone = admin.call("delete", Map.of("code", projectDatabase));
            assertThat(failedGone.error()).as("step 4c: a failed database is deleted: " + failedGone.text()).isFalse();
            assertThat(Models.get(DatabaseModel.class).findById(projectDatabaseId)).as("step 4c: it is gone").isNull();
            McpHttpSession.Answer serverGone = admin.call("delete", Map.of("code", engineCode));
            assertThat(serverGone.error()).as("step 4c: then its server: " + serverGone.text()).isFalse();
            assertThat(Models.get(DatabaseEngineModel.class).findById(engineId)).as("step 4c: gone too").isNull();

            // 5. A storage on a folder of this machine is created by its kind's word and settings, its folder changed,
            //    tested and deleted.
            Path folder = Files.createTempDirectory("hh-db-tools");
            Path other = Files.createTempDirectory("hh-db-tools-other");
            cleanUp.push(() -> folder.toFile().delete());
            cleanUp.push(() -> other.toFile().delete());
            McpHttpSession.Answer target = admin.call("backup_target_set", Map.of("name", PREFIX + "target-" + tag,
                "kind", "storage_local_folder", "settings", Map.of("folder", folder.toString())));
            assertThat(target.error()).as("step 5: " + target.text()).isFalse();
            String targetCode = codeIn(target.text(), "BT");
            int targetId = keyOf(BackupTargetModel.MODEL_ID, targetCode, cleanUp);
            assertThat(String.valueOf(row(BackupTargetModel.MODEL_ID, targetId).get(BackupTargetModel.KIND)))
                .as("step 5: the word is stored as its kind").isEqualTo(LocalFolderStorageKind.ID.toString());
            McpHttpSession.Answer spelled = admin.call("backup_target_set", Map.of("name", PREFIX + "spelled-" + tag,
                "kind", LocalFolderStorageKind.ID.toString(), "settings", Map.of("folder", folder.toString())));
            assertThat(spelled.error()).as("step 5: a stored key is no word: " + spelled.text()).isTrue();
            assertThat(spelled.text()).as("step 5: the refusal names it").contains("kind");
            McpHttpSession.Answer twin = admin.call("backup_target_set", Map.of("name", PREFIX + "target-" + tag,
                "kind", "storage_local_folder", "settings", Map.of("folder", other.toString())));
            assertThat(twin.error()).as("step 5: a name a storage holds is refused: " + twin.text()).isTrue();
            assertThat(twin.text()).as("step 5: in words, never the database's")
                .contains("A storage named " + PREFIX + "target-" + tag + " exists already")
                .doesNotContain("Duplicate");
            McpHttpSession.Answer repointed = admin.call("backup_target_set",
                Map.of("code", targetCode, "settings", Map.of("folder", other.toString())));
            assertThat(repointed.error()).as("step 5: " + repointed.text()).isFalse();
            assertThat(String.valueOf(((Map<?, ?>) row(BackupTargetModel.MODEL_ID, targetId)
                .get(BackupTargetModel.SETTINGS)).get("folder"))).as("step 5: the new folder")
                .isEqualTo(other.toString());
            McpHttpSession.Answer tested = admin.call("test", Map.of("code", targetCode));
            assertThat(tested.text()).as("step 5: it can be reached").contains("test: passed");

            // 5b. The database takes that storage and a number kept of its own by tool, as the rehearsal called it:
            //     both are stored, a read says them, the next dump lands in that storage, and a null clears both.
            McpHttpSession.Answer own = admin.call("database_set", Map.of("code", databaseCode,
                "backup_target", targetCode, "dumps_kept", 2));
            assertThat(own.error()).as("step 5b: " + own.text()).isFalse();
            assertThat((Integer) row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.BACKUP_TARGET_ID))
                .as("step 5b: THE ASSERTION, its storage is stored").isEqualTo(targetId);
            assertThat((Integer) row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.DUMPS_KEPT))
                .as("step 5b: and its number kept").isEqualTo(2);
            assertThat(admin.call("read", Map.of("codes", List.of(databaseCode))).text())
                .as("step 5b: a read says both").contains(targetCode).contains("dumps_kept: 2");
            Row dump = DatabaseBackups.backUp(DumpTargetFixture.scriptedDumps(new AtomicInteger()),
                String.valueOf((Object) row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.NAME)));
            assertThat((Integer) dump.get(DatabaseDumpModel.TARGET_ID)).as("step 5b: the dump went to its storage")
                .isEqualTo(targetId);
            assertThat(other.resolve(String.valueOf((Object) dump.get(DatabaseDumpModel.REMOTE_KEY))))
                .as("step 5b: and lies in its folder").exists();
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.eq((Integer) dump.get(
                DatabaseDumpModel.ID))).delete();
            Map<String, Object> cleared = new HashMap<>(Map.of("code", databaseCode));
            cleared.put("backup_target", null);
            cleared.put("dumps_kept", null);
            McpHttpSession.Answer back = admin.call("database_set", cleared);
            assertThat(back.error()).as("step 5b: " + back.text()).isFalse();
            assertThat(row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.BACKUP_TARGET_ID))
                .as("step 5b: back to the server's storage").isNull();
            assertThat(row(DatabaseModel.MODEL_ID, databaseId).get(DatabaseModel.DUMPS_KEPT))
                .as("step 5b: and its number").isNull();

            // 6. A backup restore routes by in_place: a host is for a new app only, and an incomplete backup is not
            //    restored.
            //    A failed one whose end is unknown (settled at boot: begun, never ended) reads no length of time.
            int backupId = FixtureRows.record(InstanceBackupModel.class, cleanUp, row -> {
                row.set(InstanceBackupModel.INSTANCE_ID, appId);
                row.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_FAILED);
                row.set(InstanceBackupModel.STARTED_AT, Instant.parse("2026-11-30T02:27:51Z"));
            });
            String backupCode = McpCalls.code(InstanceBackupModel.MODEL_ID, backupId,
                TenantConduits.operator());
            String hostCode = McpCalls.code(HostModel.MODEL_ID, HostModel.localHostId(),
                TenantConduits.operator());
            McpHttpSession.Answer hostInPlace = admin.call("backup_restore",
                Map.of("code", backupCode, "in_place", true, "host", hostCode));
            assertThat(hostInPlace.error()).as("step 6: " + hostInPlace.text()).isTrue();
            assertThat(hostInPlace.text()).as("step 6: the refusal names it").contains("host");
            assertThat(admin.call("backup_restore", Map.of("code", backupCode, "host", hostCode)).error())
                .as("step 6: a failed backup is not restored").isTrue();
            assertThat(admin.call("read", Map.of("codes", List.of(backupCode))).text())
                .as("step 6: a backup without its end tells no length of time, nor its raw start")
                .doesNotContain("took:", "started_at", "2026-11-30T02:27:51");

            // 6b. A complete backup's read tells its size and how long it took, both in their wording, and the app's
            //     history names the storage it was given by that storage's code, never its id (2026-11-30: no size
            //     and no duration in "read BK5"; "Backup target set to 6").
            Instant began = Instant.parse("2026-11-30T02:15:26Z");
            int completeId = FixtureRows.record(InstanceBackupModel.class, cleanUp, row -> {
                row.set(InstanceBackupModel.INSTANCE_ID, appId);
                row.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
                row.set(InstanceBackupModel.SIZE_BYTES, 2_806_694_254L);
                row.set(InstanceBackupModel.STARTED_AT, began);
                row.set(InstanceBackupModel.FINISHED_AT, began.plusSeconds(244));
            });
            String completeCode = McpCalls.code(InstanceBackupModel.MODEL_ID, completeId,
                TenantConduits.operator());
            assertThat(admin.call("read", Map.of("codes", List.of(completeCode))).text())
                .as("step 6b: a read says its size, as a size, and how long it took, as a length")
                .contains("size: 2.6 GB", "took: 4m4s").doesNotContain("2806694254", "started_at", "finished_at");
            McpHttpSession.Answer targeted = admin.call("app_docker_container_set", Map.of("code", appCode,
                "backup_target", targetCode));
            assertThat(targeted.error()).as("step 6b: " + targeted.text()).isFalse();
            assertThat(targeted.text()).as("step 6b: where backups go is no workload setting: no deploy is owed")
                .doesNotContain("next deploy");
            assertThat(admin.call("history", Map.of("code", appCode)).text())
                .as("step 6b: the history names the storage by its code").contains(targetCode)
                .doesNotContain("set to " + targetId);
            Map<String, Object> untargeted = new HashMap<>(Map.of("code", appCode));
            untargeted.put("backup_target", null);
            assertThat(admin.call("app_docker_container_set", untargeted).error()).as("step 6b: cleared again")
                .isFalse();

            // 6c. A database deleted for good leaves its dumps on the storage, kept as the way back to it (Kumulus
            //     rehearsal: refused "In use by 2 databases", the users being 3 leftover dumps): the storage's delete
            //     is refused naming them as what they are, and once those dumps are deleted by their codes it goes.
            String goneKey = PREFIX + "gone-" + tag + ".sql.hdb";
            Files.writeString(other.resolve(goneKey), "sealed");
            int goneDump = FixtureRows.record(DatabaseDumpModel.class, cleanUp, row -> {
                row.set(DatabaseDumpModel.DATABASE_ID, 987654);
                row.set(DatabaseDumpModel.DATABASE_NAME, PREFIX + "gone-" + tag);
                row.set(DatabaseDumpModel.ENGINE, DatabaseModel.ENGINE_MONGO);
                row.set(DatabaseDumpModel.TARGET_ID, targetId);
                row.set(DatabaseDumpModel.REMOTE_KEY, goneKey);
                row.set(DatabaseDumpModel.STATUS, BackupStatus.COMPLETE.key());
            });
            McpHttpSession.Answer held = admin.call("delete", Map.of("code", targetCode));
            assertThat(held.error()).as("step 6c: refused: " + held.text()).isTrue();
            assertThat(held.text()).as("step 6c: THE ASSERTION, the dumps of a deleted database named as such")
                .contains("1 stored dump of a deleted database").contains("Database backups")
                .doesNotContain("In use by");
            McpHttpSession.Answer dumpGone = admin.call("delete", Map.of("code",
                McpCalls.code(DatabaseDumpModel.MODEL_ID, goneDump, TenantConduits.operator())));
            assertThat(dumpGone.error()).as("step 6c: the dump deleted by its code: " + dumpGone.text()).isFalse();
            assertThat(other.resolve(goneKey)).as("step 6c: its file with it").doesNotExist();

            // 7. The target is deleted by its code.
            McpHttpSession.Answer targetGone = admin.call("delete", Map.of("code", targetCode));
            assertThat(targetGone.error()).as("step 7: " + targetGone.text()).isFalse();
            assertThat(Models.get(BackupTargetModel.class).findById(targetId)).as("step 7: it is gone").isNull();
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            local.restore();
        }
    }

    /**
     * Every argument database_set documents for a create, each given beside a name and a kind, and what the create
     * stores for it: an argument answered "created" and dropped is a red row (Kumulus rehearsal, 2026-12-06:
     * backup_target was dropped on create, so the next dump restore refused for want of a storage).
     */
    enum CreateArgument {
        NAME(DatabaseModel.NAME.getInputName(), true, world -> Map.of(),
            (world, made) -> assertThat((String) made.get(DatabaseModel.NAME)).startsWith(PREFIX + "row-")),
        ENGINE(DatabaseModel.ENGINE.getInputName(), true, world -> Map.of(),
            (world, made) -> assertThat((String) made.get(DatabaseModel.ENGINE))
                .isEqualTo(DatabaseModel.ENGINE_POSTGRES)),
        PLACEMENT(DatabaseModel.PLACEMENT.getInputName(), true, world -> Map.of(),
            (world, made) -> assertThat((String) made.get(DatabaseModel.PLACEMENT))
                .isEqualTo(DatabaseModel.PLACEMENT_DEDICATED)),
        DATABASE_SERVER(DatabaseRecordWrites.ENGINE, false,
            world -> Map.of(DatabaseRecordWrites.ENGINE, world.serverCode()),
            (world, made) -> assertThat((Integer) made.get(DatabaseModel.ENGINE_ID)).isEqualTo(world.serverId)),
        DB_NAME(DatabaseModel.DB_NAME.getInputName(), true, world -> Map.of("db_name", "row_given_db"),
            (world, made) -> assertThat((String) made.get(DatabaseModel.DB_NAME)).isEqualTo("row_given_db")),
        DB_USER(DatabaseModel.DB_USER.getInputName(), true, world -> Map.of("db_user", "row_given_user"),
            (world, made) -> assertThat((String) made.get(DatabaseModel.DB_USER)).isEqualTo("row_given_user")),
        PASSWORD(DatabaseModel.DB_PASSWORD.getInputName(), true,
            world -> Map.of(DatabaseModel.DB_PASSWORD.getInputName(), "row-given-password-" + world.tag),
            (world, made) -> assertThat((String) made.get(DatabaseModel.DB_PASSWORD))
                .isEqualTo("row-given-password-" + world.tag)),
        IMAGE(DatabaseModel.IMAGE.getInputName(), true, world -> Map.of("image", "postgres:16-alpine"),
            (world, made) -> assertThat((String) made.get(DatabaseModel.IMAGE)).isEqualTo("postgres:16-alpine")),
        EPHEMERAL(DatabaseModel.EPHEMERAL.getInputName(), true, world -> Map.of("ephemeral", true),
            (world, made) -> assertThat((Boolean) made.get(DatabaseModel.EPHEMERAL)).isTrue()),
        MEMORY_LIMIT(DatabaseModel.MEMORY_LIMIT_MB.getInputName(), true,
            world -> Map.of(DatabaseModel.MEMORY_LIMIT_MB.getInputName(), 256),
            (world, made) -> assertThat((Integer) made.get(DatabaseModel.MEMORY_LIMIT_MB)).isEqualTo(256)),
        CPU_LIMIT(DatabaseModel.CPU_LIMIT.getInputName(), true,
            world -> Map.of(DatabaseModel.CPU_LIMIT.getInputName(), 0.5),
            (world, made) -> assertThat((Double) made.get(DatabaseModel.CPU_LIMIT)).isEqualTo(0.5)),
        DUMPS_KEPT(DatabaseModel.DUMPS_KEPT.getInputName(), true, world -> Map.of("dumps_kept", 3),
            (world, made) -> assertThat((Integer) made.get(DatabaseModel.DUMPS_KEPT)).isEqualTo(3)),
        BACKUP_TARGET(AppKindWrites.BACKUP_TARGET, true,
            world -> Map.of(AppKindWrites.BACKUP_TARGET, world.storageCode()),
            (world, made) -> assertThat((Integer) made.get(DatabaseModel.BACKUP_TARGET_ID))
                .isEqualTo(world.storageId)),
        HOST(DatabaseRecordWrites.HOST, true, world -> Map.of(DatabaseRecordWrites.HOST, world.localCode()),
            (world, made) -> assertThat((Integer) made.get(DatabaseModel.HOST_ID))
                .isEqualTo(HostModel.localHostId())),
        USED_BY(DatabaseRecordWrites.USED_BY.getName(), true,
            world -> Map.of(DatabaseRecordWrites.USED_BY.getName(), world.appCode()),
            (world, made) -> assertThat(Models.get(InstanceDatabaseModel.class).find()
                .where(InstanceDatabaseModel.DATABASE_ID.eq((Integer) made.get(DatabaseModel.ID)))
                .where(InstanceDatabaseModel.INSTANCE_ID.eq(world.appId)).count()).isEqualTo(1L)),
        PROJECT(DatabaseRecordWrites.PROJECT.getName(), false,
            world -> Map.of(DatabaseRecordWrites.PROJECT.getName(), world.projectCode()),
            (world, made) -> assertThat((Integer) Objects.requireNonNull(Projects.projectOf(
                    DatabaseModel.MODEL_ID, String.valueOf((Object) made.get(DatabaseModel.ID)))).get(ProjectModel.ID))
                .isEqualTo(world.projectId));

        final String argument;
        final boolean dedicated;
        final Function<RowWorld, Map<String, Object>> given;
        final BiConsumer<RowWorld, Row> stored;

        /** @param dedicated whether the create says placement dedicated beside it, as no server or project is named */
        CreateArgument(String argument, boolean dedicated, Function<RowWorld, Map<String, Object>> given,
                       BiConsumer<RowWorld, Row> stored) {
            this.argument = argument;
            this.dedicated = dedicated;
            this.given = given;
            this.stored = stored;
        }
    }

    /** What a create row names beside its argument, each made the first time a row asks for it. */
    static final class RowWorld {

        final McpHttpSession admin;
        final String tag;
        final Deque<Runnable> cleanUp;
        Integer serverId;
        Integer storageId;
        Integer appId;
        Integer projectId;

        RowWorld(McpHttpSession admin, String tag, Deque<Runnable> cleanUp) {
            this.admin = admin;
            this.tag = tag;
            this.cleanUp = cleanUp;
        }

        String localCode() {
            return McpCalls.code(HostModel.MODEL_ID, HostModel.localHostId(), TenantConduits.operator());
        }

        /** @return a shared PostgreSQL server for everyone, by its code */
        String serverCode() {
            McpHttpSession.Answer made = this.admin.call("database_server_set", Map.of("name",
                PREFIX + "row-server-" + this.tag, "engine", DatabaseModel.ENGINE_POSTGRES));
            assertThat(made.error()).as("a server: " + made.text()).isFalse();
            String code = codeIn(made.text(), "DE");
            this.serverId = keyOf(DatabaseEngineModel.MODEL_ID, code, this.cleanUp);
            return code;
        }

        /** @return a storage on a folder of this machine, by its code */
        String storageCode() {
            try {
                Path folder = Files.createTempDirectory("hh-db-row");
                this.cleanUp.push(() -> folder.toFile().delete());
                McpHttpSession.Answer made = this.admin.call("backup_target_set", Map.of("name",
                    PREFIX + "row-storage-" + this.tag, "kind", "storage_local_folder", "settings",
                    Map.of("folder", folder.toString())));
                assertThat(made.error()).as("a storage: " + made.text()).isFalse();
                String code = codeIn(made.text(), "BT");
                this.storageId = keyOf(BackupTargetModel.MODEL_ID, code, this.cleanUp);
                return code;
            } catch (IOException failed) {
                throw new UncheckedIOException(failed);
            }
        }

        /** @return an app on this machine, by its code */
        String appCode() {
            this.appId = FixtureRows.record(InstanceModel.class, this.cleanUp, row -> {
                row.set(InstanceModel.NAME, PREFIX + "row-app-" + this.tag);
                row.set(InstanceModel.KIND, "hohenheim:docker_container");
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest")));
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            });
            return McpCalls.code(InstanceModel.MODEL_ID, this.appId, TenantConduits.operator());
        }

        /** @return a project with a PostgreSQL server of its own, by its code */
        String projectCode() {
            this.projectId = ApiSupport.project(PREFIX + "row-project-" + this.tag);
            String code = McpCalls.code(ProjectModel.MODEL_ID, this.projectId, TenantConduits.operator());
            McpHttpSession.Answer server = this.admin.call("database_server_set", Map.of("name",
                PREFIX + "row-own-server-" + this.tag, "engine", DatabaseModel.ENGINE_POSTGRES, "for_everyone", false,
                "only_for", code));
            assertThat(server.error()).as("the project's server: " + server.text()).isFalse();
            keyOf(DatabaseEngineModel.MODEL_ID, codeIn(server.text(), "DE"), this.cleanUp);
            return code;
        }
    }

    /** The rows above are exactly the arguments database_set documents for a create: one added without a row is red. */
    @Test
    void everyCreateArgumentDatabaseSetDocumentsHasItsRow() {
        Set<String> documented = new TreeSet<>();
        for (FormEntry entry : DatabaseRecordWrites.DATABASES.create().input().form().entries()) {
            documented.add(entry.name());
        }
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHostTool tool = McpCoverage.offered(server, TenantConduits.operator()).stream()
            .filter(offered -> offered.name().equals("database_set")).findFirst().orElseThrow();
        Map<?, ?> properties = (Map<?, ?>) tool.inputSchema(TenantConduits.operator()).get("properties");
        assertThat(properties.keySet().stream().map(String::valueOf).toList())
            .as("step 1: the tool documents every argument its create takes").containsAll(documented);
        assertThat(Arrays.stream(CreateArgument.values()).map(row -> row.argument).toList())
            .as("step 2: THE ASSERTION, a row for each of them, and for nothing else")
            .containsExactlyInAnyOrderElementsOf(documented);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(CreateArgument.class)
    void aDatabaseCreateStoresEveryArgumentItDocuments(CreateArgument argument) throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            HostFixtures.makeLocalPlaceable(16L * 1024);
            HostFixtures.giveLocalVolumeQuota();
            FakeHostVolumes.install();
            cleanUp.push(FakeHostVolumes::uninstall);
            RowWorld world = new RowWorld(McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin"), McpCalls.letters(), cleanUp);
            Map<String, Object> call = new HashMap<>(Map.of("name",
                // A project's label is at most 32 characters: the row's number and at most 8 letters of its tag.
                PREFIX + "row-" + argument.ordinal() + "-" + world.tag.substring(0, Math.min(8, world.tag.length())),
                "engine", DatabaseModel.ENGINE_POSTGRES));
            if (argument.dedicated) {
                call.put("placement", DatabaseModel.PLACEMENT_DEDICATED);
            }
            call.putAll(argument.given.apply(world));
            McpHttpSession.Answer created = world.admin.call("database_set", call);
            assertThat(created.error()).as(argument.argument + ": " + created.text()).isFalse();
            int id = keyOf(DatabaseModel.MODEL_ID, codeIn(created.text(), "DB"), cleanUp);
            // An attachment made with it goes before it.
            cleanUp.push(() -> HardDeletes.where(Models.get(InstanceDatabaseModel.class),
                InstanceDatabaseModel.DATABASE_ID.eq(id)));
            argument.stored.accept(world, row(DatabaseModel.MODEL_ID, id));
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            local.restore();
        }
    }

    /** Removes a host and the workloads its records made there, each as its owner's own write. */
    private static void removeHostAndWorkloads(int host) {
        // The containers made on the host are workloads its records own, with their variables and volumes, which no
        // host is removed under.
        InstanceModel workloads = Models.get(InstanceModel.class);
        for (Row workload : workloads.find().where(InstanceModel.HOST_ID.eq(host)).all()) {
            Integer id = workload.get(InstanceModel.ID);
            OwnedInstances.inScopeUnchecked(workload.get(InstanceModel.GENERATED_BY),
                Objects.requireNonNull(Identifier.tryParse(workload.get(InstanceModel.GENERATED_FOR_MODEL))),
                workload.get(InstanceModel.GENERATED_FOR_ID), () -> {
                    HardDeletes.where(Models.get(InstanceVariableModel.class),
                        InstanceVariableModel.INSTANCE_ID.eq(id));
                    HardDeletes.where(Models.get(InstanceVolumeModel.class), InstanceVolumeModel.INSTANCE_ID.eq(id));
                    HardDeletes.row(workloads, workload);
                });
        }
        HardDeletes.byId(Models.get(HostModel.class), host);
    }

    /** @return the first code of the kind an answer names */
    private static String codeIn(String text, String prefix) {
        Matcher code = Pattern.compile("\\b" + prefix + "\\d+\\b").matcher(text);
        assertThat(code.find()).as("a " + prefix + " code in: " + text).isTrue();
        return code.group();
    }

    /** @return the key of the record a code names, deleted again at the end */
    private static int keyOf(Identifier model, String code, Deque<Runnable> cleanUp) {
        int id = Integer.parseInt(Objects.requireNonNull(RecordCodes.keyOfCode(model, code), code));
        cleanUp.push(() -> HardDeletes.byId(Models.get(model), id));
        return id;
    }

    private static Row row(Identifier model, int id) {
        return Objects.requireNonNull(Models.get(model).findById(id), "record " + id);
    }
}
