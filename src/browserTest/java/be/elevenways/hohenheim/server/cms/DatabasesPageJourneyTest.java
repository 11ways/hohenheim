package be.elevenways.hohenheim.server.cms;

import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSubject;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.WorkloadTier;
import be.elevenways.hohenheim.app.DashboardStat;
import be.elevenways.hohenheim.host.WorkloadView;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.KeptOldVolumes;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.server.cluster.ClusterNudge;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.EndpointConduit;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.hohenheim.server.database.DatabaseWrites;
import be.elevenways.hohenheim.server.database.EngineConnections;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.DockerReconciler;
import be.elevenways.hohenheim.server.docker.OrphanActions;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.stack.StackInstances;
import be.elevenways.hohenheim.server.stack.StackSpec;
import be.elevenways.hohenheim.server.task.BackupDatabases;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.MicrocopyText.say;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The Databases list and a database's overview say where each runs, which apps use it and when it
 * was last backed up (read from the stored dumps' ledger), and "Back up now" beside them, offered dead
 * where a backup cannot be taken.
 *
 * AIDEV-NOTE: the planted engines claim RUNNING with no container behind them; a reconcile sweep landing mid-journey
 * flipped the engine to stopped and step 2 read "No backup can be made now". No sweep runs now: a test lane's task
 * runtime holds every task type (zenit TaskRuntime).
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
class DatabasesPageJourneyTest extends HohenheimTestBase {

    private static final String PREFIX = "dbpage-";
    private static final String OVERDUE = "the nightly backup has not written a newer one";

    @Test
    void aDatabaseSaysWhereItRunsWhoUsesItAndItsLastBackup() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        try (DumpTargetFixture target = DumpTargetFixture.install(PREFIX + "target")) {
            // 1. A persistent database an app uses, its engine running, and a temporary one nobody uses.
            Row shop = database(cleanup, "shop", false);
            plantEngine(cleanup, shop, InstanceModel.STATUS_RUNNING);
            Row scratch = database(cleanup, "scratch", true);
            Row app = row(cleanup, Models.get(InstanceModel.class), Map.of(InstanceModel.NAME.getName(), PREFIX + "app",
                InstanceModel.KIND.getName(), "hohenheim:docker_container",
                InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image", "alpine")),
                InstanceModel.STATUS.getName(), InstanceModel.STATUS_STOPPED,
                InstanceModel.HOST_ID.getName(), HostModel.localHostId()));
            row(cleanup, Models.get(InstanceDatabaseModel.class), Map.of(
                InstanceDatabaseModel.INSTANCE_ID.getName(), app.get(InstanceModel.ID),
                InstanceDatabaseModel.DATABASE_ID.getName(), shop.get(DatabaseModel.ID),
                InstanceDatabaseModel.ENV_PREFIX.getName(), "DB"));
            String host = HostModel.nameOf(HostModel.localHostId());

            // 2. Before any dump: where it runs, who uses it, "Never" for the persistent one, and the temporary one
            //    is "Not backed up".
            HttpResponse<String> list = adminGet("/admin/" + HohenheimSlugs.DATABASES);
            assertThat(list.statusCode()).as("step 2: the Databases list renders").isEqualTo(200);
            assertThat(list.body()).as("step 2: where each database runs, under its name, its host a column of its own")
                .contains("On a server of its own")
                .as("step 2: the app that uses it").contains(PREFIX + "app")
                .as("step 2: one that nobody uses").contains("No app")
                .as("step 2: a persistent database never dumped").contains("Never")
                .as("step 2: a temporary one is not backed up").contains("Not backed up");
            assertThat(DatabaseParts.backUpUnavailable(shop)).as("step 2: a running database can be backed up now")
                .isNull();
            assertThat(say(DatabaseParts.backUpUnavailable(scratch))).as("step 2: a temporary one cannot")
                .isEqualTo("A temporary database is not backed up.");

            // 3. Three dumps on the target: the list reads the newest, the overview lists them under the retention.
            Instant now = Now.instant();
            Row oldest = dump(shop, 2048, now.minus(2, ChronoUnit.DAYS));
            Row middle = dump(shop, 4096, now.minus(1, ChronoUnit.DAYS));
            Row newest = dump(shop, 18 * 1024 * 1024, now.minus(3, ChronoUnit.HOURS));
            assertThat(DatabaseBackups.stored(shop.get(DatabaseModel.ID))).extracting(DatabaseBackups.Stored::id)
                .as("step 3: the stored dumps, newest first")
                .containsExactly((Integer) newest.get(DatabaseDumpModel.ID), (Integer) middle.get(DatabaseDumpModel.ID),
                    (Integer) oldest.get(DatabaseDumpModel.ID));
            list = adminGet("/admin/" + HohenheimSlugs.DATABASES);
            assertThat(list.body()).as("step 3: the list reads the newest dump's size").contains("18 MB")
                .as("step 3: a dump from last night is not overdue").doesNotContain(OVERDUE);

            HttpResponse<String> overview = adminGet("/admin/" + HohenheimSlugs.DATABASES + "/" + shop
                .get(DatabaseModel.ID)
                + "/page/overview");
            assertThat(overview.statusCode()).as("step 3: the database's overview renders").isEqualTo(200);
            assertThat(overview.body()).as("step 3: the connection names, and where the operator's password is revealed")
                .contains("shopdb", "shopuser")
                .contains("/page/" + HohenheimSlugs.Tab.RESTORE)
                .as("step 3: the apps' environment line under the card's title")
                .contains("Apps that use it get these as environment variables; nobody has to paste them.")
                .as("step 3: the app using it links to its page").contains(PREFIX + "app")
                .as("step 3: every dump with its size").contains("18 MB", "4 KB", "2 KB")
                .as("step 3: and how many are kept, where").contains("dumps, on " + PREFIX + "target");
            Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
            PanelEntry dumpsEntry = Objects.requireNonNull(admin.entryBySlug(HohenheimSlugs.DATABASE_DUMPS));
            PanelEntry databasesEntry = Objects.requireNonNull(admin.entryBySlug(HohenheimSlugs.DATABASES));
            assertThat(dumpsEntry.requiredPermission()).as("step 3: the dumps are read behind the databases' own gate")
                .isEqualTo(databasesEntry.requiredPermission());
            assertThat(admin.accessPermission()).as("step 3: the admin panel's, which admits operators only")
                .isEqualTo(HohenheimPanel.ACCESS);

            // 3b. (LE5) When the nightly dump runs next, from the nightly backup's own schedule (03:00 office time
            //     unless an operator moved it), and when the last one was taken: on the Backups card, beside how many
            //     are kept, and in the database's read; a time that is not known is said as not known.
            Instant next = BackupDatabases.nextRuns().apply(Now.instant());
            assertThat(next).as("step 3b: the nightly backup is scheduled on this server").isNotNull();
            assertThat(List.of(next.isAfter(now), next.atZone(ZoneId.of("Europe/Brussels")).toLocalTime()))
                .as("step 3b: THE ASSERTION, the next run is ahead, at the hour its schedule says")
                .containsExactly(true, LocalTime.of(3, 0));
            assertThat(overview.body()).as("step 3b: THE ASSERTION, the Backups card says both moments")
                .contains("Nightly dump").contains("Next: ").contains(". Last: ").doesNotContain("none yet");
            McpHttpSession reader = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                HohenheimMcpModule.SERVER_NAME)), URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            assertThat(reader.call("read", Map.of("codes", List.of(McpCalls.code(DatabaseModel.MODEL_ID,
                    shop.get(DatabaseModel.ID), TenantConduits.operator())))).text())
                .as("step 3b: THE ASSERTION, and the database's read").contains(DatabaseParts.NIGHTLY_DUMP_LINE)
                .contains("Next: " + next.atZone(ZoneId.of("Europe/Brussels"))
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + ". Last: ")
                .as("step 3b: THE ASSERTION (LE6), in the house form, never a weekday's").doesNotContainPattern(
                    "Next: [A-Z][a-z]{2} \\d");
            assertThat(say(DatabaseParts.nightlyDumpWords(null, null)))
                .as("step 3b: THE ASSERTION, a moment not known is said as not known")
                .isEqualTo("Next: not known, no nightly backup is scheduled on this server. Last: none yet.");

            // 4. The front door: a database row opens its overview, and the overview is the landing tab.
            assertThat(list.body()).as("step 4: a row opens the overview")
                .contains("/admin/" + HohenheimSlugs.DATABASES + "/" + shop.get(DatabaseModel.ID) + "/page/overview");

            // 5. The nightly backup stopped: the newest dump is three days old, so the list warns instead of
            //    reading it as done.
            deleteDump(newest);
            deleteDump(middle);
            dump(shop, 1024, now.minus(3, ChronoUnit.DAYS));
            list = adminGet("/admin/" + HohenheimSlugs.DATABASES);
            assertThat(list.body()).as("step 5: an old newest dump says the nightly backup stopped")
                .contains("1 KB; " + OVERDUE);

            // 6. Back up now leads the heading by position; the once-in-a-lifetime move to a shared engine is neither
            //    the primary button nor in the heading row, only in its More menu.
            List<PanelAction<Row>> actions = DatabaseParts.admin().actions();
            assertThat(actions.get(0).id()).as("step 6: Back up now comes first")
                .isEqualTo(DatabaseParts.BACK_UP_NOW.id());
            PanelAction<Row> move = actions.stream()
                .filter(action -> action.id().equals(DatabaseParts.MOVE_TO_SHARED.id())).findFirst().orElseThrow();
            assertThat(move.style()).as("step 6: the move is not the primary action").isEqualTo(ActionStyle.DEFAULT);
            assertThat(move.inlineOnRecord()).as("step 6: and waits in the heading's More menu").isFalse();

            // 7. The words around the rows: the lead, the create button, and Used by linking each app to
            //    its overview, the overview card's own link.
            list = adminGet("/admin/" + HohenheimSlugs.DATABASES);
            assertThat(list.body()).as("step 7: the list's lead says what it holds")
                .contains("Managed databases your apps use, with their backups.")
                .as("step 7: the header button reads Create database")
                .containsPattern(Pattern.compile("data-cms-create[^>]*>.{0,1000}?Create database", Pattern.DOTALL));
            String appOverview = InstanceParts.recordRoute("admin", app, null).toUrl();
            assertThat(appOverview).as("step 7: the app's front door is its overview")
                .isEqualTo("/admin/" + HohenheimSlugs.INSTANCES + "/" + app.get(InstanceModel.ID) + "/page/"
                    + RecordOverview.SLUG);
            assertThat(list.body()).as("step 7: Used by links the app to that overview")
                .contains("class=\"cms-record-link\" href=\"" + appOverview + "\">" + PREFIX + "app</a>");

            // 8. The Database servers card under the list: each database server by its name, its kind and host, how
            //    many databases it holds and its state, opening it; after the rows, never above them.
            Row engine = row(cleanup, Models.get(DatabaseEngineModel.class), Map.of(
                DatabaseEngineModel.NAME.getName(), PREFIX + "engine", DatabaseEngineModel.ENGINE.getName(), "mysql",
                DatabaseEngineModel.ROOT_USER.getName(), "root", DatabaseEngineModel.ROOT_PASSWORD.getName(), "rootpw",
                DatabaseEngineModel.HOST_ID.getName(), HostModel.localHostId(),
                DatabaseEngineModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            row(cleanup, Models.get(DatabaseModel.class), Map.of(DatabaseModel.NAME.getName(), PREFIX + "shared",
                DatabaseModel.ENGINE.getName(), "mysql", DatabaseModel.PLACEMENT.getName(),
                DatabaseModel.PLACEMENT_SHARED, DatabaseModel.ENGINE_ID.getName(), engine.get(DatabaseEngineModel.ID),
                DatabaseModel.DB_NAME.getName(), "shareddb", DatabaseModel.DB_USER.getName(), "shareduser",
                DatabaseModel.DB_PASSWORD.getName(), "engine-secret-password",
                DatabaseModel.HOST_ID.getName(), HostModel.localHostId(),
                DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            String withEngine = adminGet("/admin/" + HohenheimSlugs.DATABASES).body();
            int card = withEngine.indexOf("data-cms-list-card");
            int engines = withEngine.indexOf("data-cms-list-widgets-below");
            assertThat(engines).as("step 8: the Engines card renders").isPositive();
            assertThat(engines).as("step 8: under the list, never above it").isGreaterThan(card);
            // Up to the toolbar's menu drawn later in the page, whose Database servers item carries that list's own
            // description (board FO135 keeps it on that list).
            int menu = withEngine.indexOf("data-cms-action-hint", engines);
            String below = withEngine.substring(engines, menu < 0 ? withEngine.length() : menu);
            assertThat(below).as("step 8: titled and explained")
                .contains("Database servers")
                .contains("A database server holds many databases, each with its own user.")
                .as("step 8: its lead the Database servers list's own, saying several of one kind share a host")
                .contains("A host may run several of one kind, each for everyone or for one project.")
                .doesNotContain("per host and kind")
                .as("step 8: THE ASSERTION -- each by its name, several of a kind on a host told apart")
                .contains(PREFIX + "engine")
                .as("step 8: its kind and host, how many databases it holds and what its engine does, never the "
                    + "stored \"active\"")
                .contains("MySQL on " + host + ", 1 database, not running")
                .as("step 8: opening the engine")
                .contains("/admin/" + HohenheimSlugs.DATABASE_ENGINES + "/" + engine.get(DatabaseEngineModel.ID)
                + "/open");

            // 9. The list shows the selected database's Overview beside it: nothing while none is selected, each row's
            //    select naming it, and the selected one's connection (password masked), users and backups.
            String plain = adminGet("/admin/" + HohenheimSlugs.DATABASES).body();
            assertThat(plain).as("step 9: no column beside an unselected list").doesNotContain("data-cms-record-beside")
                .as("step 9: a row's select names it").contains("_preview=" + shop.get(DatabaseModel.ID));
            String selected = adminGet("/admin/" + HohenheimSlugs.DATABASES + "?_preview="
                + shop.get(DatabaseModel.ID)).body();
            int beside = selected.indexOf("data-cms-record-beside=");
            assertThat(beside).as("step 9: the selected database stands beside the list").isPositive();
            assertThat(selected.substring(beside)).as("step 9: its Overview's connection facts")
                .contains("shopdb", "shopuser", "Connect with")
                .as("step 9: the password only as the way to its reveal, never its value")
                .contains("Shown on request on the Restore tab")
                .as("step 9: who uses it").contains(PREFIX + "app")
                .as("step 9: its record actions, Back up now among them").contains("Back up now");
            assertThat(selected).as("step 9: the row reads selected").containsPattern(Pattern.compile(
                "data-row-key=\"" + shop.get(DatabaseModel.ID) + "\"[^>]*data-cms-selected"));

            // 10. The operator's New database asks the project first, since it decides the rest, the name beside the
            //     app that uses it, then the kind, the server pick waiting on the kind alone; its words say where a
            //     blank server and a blank host land.
            String form = adminGet("/admin/" + HohenheimSlugs.DATABASES + "/new").body();
            int project = form.indexOf("name=\"project\"");
            int name = form.indexOf("name=\"name\"");
            int usedBy = form.indexOf("name=\"used_by\"");
            int kind = form.indexOf("name=\"engine\"");
            assertThat(project).as("step 10: the project is asked").isPositive();
            assertThat(List.of(project, name, usedBy, kind)).as("step 10: project, name, used by, kind, in that order")
                .isSorted();
            assertThat(form).as("step 10: the server waits on the kind alone, the host following from it, the label"
                    + " in its sentence spelling").contains("Choose kind first").doesNotContain("Choose Kind first")
                .doesNotContain("Choose kind and host first")
                .as("step 10: a blank server's words").contains("made when first needed")
                .as("step 10: a blank host's words").contains("Leave blank for the host of its database server")
                .doesNotContain("Host on which the container will run");

            // 11. The app moves to another server: the record it leaves in the trash takes "shop" into the trash with
            //     it, so the Databases list names it no more while its record is kept; taken out of the trash with the
            //     app (its record naming no server it went to), the list names it again, active as it was. Its engine
            //     goes into the trash and comes back with it: kept, it books no memory on its host, its stopped
            //     container is no orphan to the reconciler and its start is refused in words; back, it books again.
            Model instances = Models.get(InstanceModel.class);
            int appId = app.get(InstanceModel.ID);
            int shopId = shop.get(DatabaseModel.ID);
            String shopRow = "data-row-key=\"" + shopId + "\"";
            Row shopEngine = DatabaseInstances.owned(shopId);
            int engineId = shopEngine.get(InstanceModel.ID);
            int engineHost = HostModel.canonicalHostId((Integer) shopEngine.get(InstanceModel.HOST_ID));
            long bookedBefore = InstanceCapacity.bookedMbOn(engineHost);
            long engineBooked = InstanceCapacity.bookedOfInstance(engineId);
            assertThat(engineBooked).as("step 11: the running engine books memory").isPositive();
            // The app goes into the trash too, and releases its own booking where it books on the same host.
            long appBooked = HostModel.canonicalHostId((Integer) app.get(InstanceModel.HOST_ID)) == engineHost
                ? InstanceCapacity.bookedOfInstance(appId) : 0;
            instances.find().where(InstanceModel.ID.eq(appId)).assign(InstanceModel.MOVE_TO, PREFIX + "elsewhere")
                .updateAll();
            InstanceModel.SOFT_DELETE.trash(instances.findById(appId));
            assertThat(adminGet("/admin/" + HohenheimSlugs.DATABASES).body())
                .as("step 11: the living list names it no more").doesNotContain(shopRow)
                .as("step 11: and still names the database nobody uses").contains(PREFIX + "scratch");
            assertThat(Models.get(DatabaseModel.class).find().onlyTrashed().noCache()
                    .where(DatabaseModel.ID.eq(shopId)).first())
                .as("step 11: in the trash, with the app").isNotNull();
            assertThat(DatabaseInstances.owned(shopId)).as("step 11: no live engine serves it").isNull();
            assertThat(StoredRows.byId(instances, engineId).get(InstanceModel.DELETED_AT))
                .as("step 11: its engine row is in the trash with it").isNotNull();
            assertThat(InstanceCapacity.bookedMbOn(engineHost)).as("step 11: its engine books no memory")
                .isEqualTo(bookedBefore - engineBooked - appBooked);
            assertThat(new DockerReconciler.ModelRecords().liveById(InstanceModel.MODEL_ID, String.valueOf(engineId)))
                .as("step 11: its stopped container is no orphan").isTrue();
            Row kept = StoredRows.byId(Models.get(DatabaseModel.class), shopId);
            Violations notStarted = catchThrowableOfType(() -> DatabaseInstances.start(EngineHost.dedicated(kept),
                DeployTrigger.SYSTEM), Violations.class);
            assertThat(notStarted.all().get(0).message().key()).as("step 11: its start is refused in words")
                .isEqualTo("database_kept_not_powered");
            instances.find().withTrashed().where(InstanceModel.ID.eq(appId)).assign(InstanceModel.MOVE_TO, null)
                .updateAll();
            InstanceModel.SOFT_DELETE.restore(StoredRows.byId(instances, appId));
            assertThat(adminGet("/admin/" + HohenheimSlugs.DATABASES).body())
                .as("step 11: out of the trash with the app, the list names it again").contains(shopRow);
            assertThat((String) Models.get(DatabaseModel.class).findById(shopId).get(DatabaseModel.STATUS))
                .as("step 11: active as it was").isEqualTo(DatabaseModel.STATUS_ACTIVE);
            assertThat(DatabaseInstances.owned(shopId).get(InstanceModel.ID))
                .as("step 11: its engine serves it again").isEqualTo(engineId);
            assertThat(InstanceCapacity.bookedMbOn(engineHost)).as("step 11: and books its memory again")
                .isEqualTo(bookedBefore);
        } finally {
            Models.get(DatabaseDumpModel.class).find().delete();
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    /**
     * One stopped shared database two apps use is ONE problem, at its root, and every surface reads the same verdict:
     * the database's item names the apps it holds back, theirs fold under it, and its list cell, the Engines
     * card, an app's Databases tab and Back up now all say what its engine does.
     */
    @Test
    void aDatabaseDumpIsABackupTheDashboardCounts() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        try (DumpTargetFixture target = DumpTargetFixture.install(PREFIX + "tile-target")) {
            // 1. Whatever the shared database already holds is the baseline; a persistent database without a dump
            //    is one more thing that should be backed up and is not (the Databases list's "Never").
            int[] before = backupsTile();
            Row kept = database(cleanup, "kept", false);
            int[] missing = backupsTile();
            assertThat(missing).as("step 1: the database counts, not yet backed up")
                .containsExactly(before[0], before[1] + 1);
            assertThat(DatabaseParts.backupOf(kept).state()).as("step 1: the list's own verdict says never")
                .isEqualTo(DatabaseParts.BackupState.NEVER);

            // 2. Its nightly dump lands: the tile counts it backed up, by the same verdict the Last backup cell reads,
            //    and names it as the newest copy (once: "0, No app has a backup target" beside a 16-hour-old dump).
            Row nightly = dump(kept, 18 * 1024 * 1024, Now.instant().minus(16, ChronoUnit.HOURS));
            assertThat(DatabaseParts.backupOf(kept).state()).as("step 2: a dump from last night is done")
                .isEqualTo(DatabaseParts.BackupState.DONE);
            assertThat(backupsTile()).as("step 2: the tile counts it backed up")
                .containsExactly(before[0] + 1, before[1] + 1);
            DashboardStat tile = backupsStat();
            assertThat(tile.detail()).as("step 2: and names the newest copy with its size")
                .startsWith("Newest ").endsWith(", 18 MB");

            // 2b. (Feeny 2026-12-05) The next night's backup of it fails while last night's good dump is still recent:
            //     it is not backed up now, the list's verdict and the tile alike. Red before: the tile read only the
            //     newest complete dump and counted it backed up.
            Row failed = dump(kept, 0, Now.instant().minus(1, ChronoUnit.HOURS));
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.eq(failed.get(DatabaseDumpModel.ID)))
                .assign(DatabaseDumpModel.STATUS, BackupStatus.FAILED.key())
                .assign(DatabaseDumpModel.ERROR, "dump refused by the engine")
                .bypassBehaviours()
                .updateAll();
            assertThat(DatabaseParts.backupOf(kept).state()).as("step 2b: the list's verdict says the last one failed")
                .isEqualTo(DatabaseParts.BackupState.FAILED);
            assertThat(backupsTile()).as("step 2b: THE ASSERTION, a failed newest backup is not backed up")
                .containsExactly(before[0], before[1] + 1);
            deleteDump(failed);

            // 3. A dump older than the nightly allows is not a good backup: counted, not backed up.
            stamp(nightly, Now.instant().minus(3, ChronoUnit.DAYS));
            assertThat(backupsTile()).as("step 3: an overdue dump does not count as backed up")
                .containsExactly(before[0], before[1] + 1);

            // 4. A temporary database is never backed up, so it is not counted at all.
            database(cleanup, "scratch", true);
            assertThat(backupsTile()).as("step 4: a temporary database leaves the count alone")
                .containsExactly(before[0], before[1] + 1);

            // 5. An app with no storage of its own follows the installation's default (brief F26: the tile counted
            //    only apps with a storage of their own): it counts, and its completed backup counts it backed up; the
            //    tile reads as many statements with three more such apps.
            int[] apps = backupsTile();
            Row follows = app(cleanup, "follows-default");
            assertThat(backupsTile()).as("step 5: THE ASSERTION, the app the default covers counts")
                .containsExactly(apps[0], apps[1] + 1);
            row(cleanup, Models.get(InstanceBackupModel.class), Map.of(
                InstanceBackupModel.INSTANCE_ID.getName(), follows.get(InstanceModel.ID),
                InstanceBackupModel.STATUS.getName(), InstanceBackupModel.STATUS_COMPLETE,
                InstanceBackupModel.SIZE_BYTES.getName(), 4L * 1024 * 1024));
            assertThat(backupsTile()).as("step 5: and its completed backup counts it backed up")
                .containsExactly(apps[0] + 1, apps[1] + 1);
            // The tile alone reads flat as apps grow: the apps it lists, their newest backups and the databases' dumps
            // each in one read, whatever their number.
            Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
            AccessContext operator = TenantConduits.operator();
            AppDirectory.Wording words = AppDirectory.Wording.of(operator);
            Runnable backupsTileAlone = () -> DashboardStats.backups(admin, operator, words);
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource());
            List<DatasourceProbe.Statements> reads = new ArrayList<>();
            for (int round = 0; round < 2; round++) {
                for (int more = 0; round == 1 && more < 3; more++) {
                    app(cleanup, "follows-default-" + more);
                }
                // Counted warm, the master nudge the writes asked for settled first (InstanceAttentionTest's measure).
                assertThat(ClusterNudge.awaitIdle(Duration.ofSeconds(20))).as("step 5: nudges settled").isTrue();
                backupsTileAlone.run();
                try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                    reads.add(probe.statementsOf(backupsTileAlone));
                }
            }
            reads.get(0).requireFlat(reads.get(1), "step 5: THE ASSERTION, the tile reads flat as apps grow");
            assertThat(backupsTile()).as("step 5: the three counted, none backed up")
                .containsExactly(apps[0] + 1, apps[1] + 4);
        } finally {
            Models.get(DatabaseDumpModel.class).find().delete();
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    /** @return the dashboard's Backups tile for the operator */
    private static DashboardStat backupsStat() {
        Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
        AccessContext operator = TenantConduits.operator();
        return DashboardStats.read(admin, AppDirectory.read(admin, operator), operator).stream()
            .filter(stat -> stat.key().equals("backups")).findFirst().orElseThrow();
    }

    /** @return the Backups tile as {backed up, should be backed up}; "0" reads as nothing to back up */
    private static int[] backupsTile() {
        String value = backupsStat().value();
        if (!value.contains(" of ")) {
            return new int[] {0, Integer.parseInt(value.trim())};
        }
        String[] parts = value.split(" of ");
        return new int[] {Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
    }

    @Test
    void aDatabaseThatDoesNotRunIsOneProblemEverySurfaceReads() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        try (DumpTargetFixture target = DumpTargetFixture.install(PREFIX + "problem-target")) {
            // 1. A shared engine running one database that two apps use: nothing to say.
            Row engine = row(cleanup, Models.get(DatabaseEngineModel.class), Map.of(
                DatabaseEngineModel.NAME.getName(), PREFIX + "shared-engine",
                DatabaseEngineModel.ENGINE.getName(), "mysql",
                DatabaseEngineModel.ROOT_USER.getName(), "root", DatabaseEngineModel.ROOT_PASSWORD.getName(), "rootpw",
                DatabaseEngineModel.HOST_ID.getName(), HostModel.localHostId(),
                DatabaseEngineModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            Row shared = row(cleanup, Models.get(DatabaseModel.class), Map.of(DatabaseModel.NAME.getName(),
                PREFIX + "shared-shop", DatabaseModel.ENGINE.getName(), "mysql", DatabaseModel.PLACEMENT.getName(),
                DatabaseModel.PLACEMENT_SHARED, DatabaseModel.ENGINE_ID.getName(), engine.get(DatabaseEngineModel.ID),
                DatabaseModel.DB_NAME.getName(), "d12shop", DatabaseModel.DB_USER.getName(), "d12shop",
                DatabaseModel.DB_PASSWORD.getName(), "engine-secret-password",
                DatabaseModel.HOST_ID.getName(), HostModel.localHostId(),
                DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            String engineHandle = EngineHandles.plantEngine(engine.get(DatabaseEngineModel.ID), PREFIX
                    + "shared-engine",
                "mysql", InstanceModel.STATUS_RUNNING);
            Row engineInstance = DatabaseInstances.owned(shared.get(DatabaseModel.ID));
            assertThat(engineInstance).as("step 1: the planted engine serves the shared database (" + engineHandle
                + ")").isNotNull();
            cleanup.add(() -> EngineHandles.unplantEngine(engine.get(DatabaseEngineModel.ID), engineInstance));
            Row shopApp = app(cleanup, PREFIX + "shared-shop-app", shared);
            app(cleanup, PREFIX + "shared-blog-app", shared);
            int sharedId = shared.get(DatabaseModel.ID);
            assertThat(DatabaseVerdict.ofDatabase(shared).state()).as("step 1: its engine runs, so it runs")
                .isEqualTo(DatabaseVerdict.State.RUNNING);
            assertThat(rootOf(AttentionCollector.databases(), sharedId)).as("step 1: a running database raises nothing")
                .isNull();
            // The host's Workloads card names the engine once, booked at the memory its owned instance holds in the
            // ledger; the instance it runs as is not listed beside it (once: dbengine-mongo-local and mongo-local).
            List<WorkloadView> workloads = HostOverviewState.workloadsOf(HohenheimSlugs.ADMIN,
                HostModel.localHostId(), 0);
            assertThat(workloads).as("step 1: the engine is listed once, as the engine")
                .filteredOn(view -> view.name().equals(PREFIX + "shared-engine")).singleElement()
                .satisfies(view -> {
                    assertThat(view.tier()).isEqualTo(WorkloadTier.DATABASE_ENGINE);
                    assertThat(view.bookedBytes()).as("step 1: booked at its instance's ledger memory")
                        .isEqualTo(ByteUnit.MEGABYTE.bytes(engineInstance.get(InstanceModel.CAPACITY_MB)));
                });
            assertThat(workloads).as("step 1: its instance is not a second row")
                .noneSatisfy(view -> assertThat(view.name()).isEqualTo(engineInstance.get(InstanceModel.NAME)));
            assertThat(workloads).as("step 1: the shared database books nothing of its own")
                .filteredOn(view -> view.name().equals(PREFIX + "shared-shop")).singleElement()
                .satisfies(view -> assertThat(view.bookedBytes()).isNull());

            // 2. The engine stops. The database is the root: one item titled by the database, with its action, saying
            //    how many apps it holds back, in English and in Dutch.
            engineStatus(engineInstance, InstanceModel.STATUS_STOPPED);
            List<AttentionItem> tier = AttentionCollector.databases();
            AttentionItem root = rootOf(tier, sharedId);
            assertThat(root).as("step 2: the stopped database raises its own item").isNotNull();
            assertThat(say(root.title())).as("step 2: titled in words by the database")
                .isEqualTo("Database " + PREFIX + "shared-shop is not running");
            assertThat(root.title().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 2: in Dutch too").isEqualTo("Database " + PREFIX + "shared-shop draait niet");
            assertThat(say(root.detail())).as("step 2: saying why").isEqualTo("Its database server is not running");
            assertThat(say(root.heldBack())).as("step 2: naming the apps it holds back").isEqualTo("2 apps use it");
            assertThat(say(root.action())).as("step 2: with its action").isEqualTo("Open the database");
            assertThat(root.target().toUrl()).as("step 2: opening the database's front door")
                .isEqualTo("/admin/" + HohenheimSlugs.DATABASES + "/" + sharedId + "/open");

            // 3. Each app's own item names the database as its cause and folds under it: the dashboard's band and the
            //    Databases band draw the root alone, never "Instance Shop" twice over.
            List<AttentionItem> perApp = tier.stream()
                .filter(item -> AttentionSubject.database(sharedId).equals(item.causedBy())).toList();
            assertThat(perApp).as("step 3: one item per app, each caused by the database").hasSize(2);
            List<AttentionItem> dashboard = DashboardAttention.read(AttentionCollector.collect(), true).attention();
            assertThat(dashboard).as("step 3: the dashboard draws the database's item")
                .anySatisfy(item -> assertThat(item.about()).isEqualTo(AttentionSubject.database(sharedId)));
            assertThat(dashboard).as("step 3: and folds the apps' items under it")
                .noneSatisfy(item -> assertThat(item.causedBy()).isEqualTo(AttentionSubject.database(sharedId)));
            assertThat(DashboardAttention.band(tier)).as("step 3: the Databases band folds them the same way")
                .noneSatisfy(item -> assertThat(item.causedBy()).isEqualTo(AttentionSubject.database(sharedId)));
            String list = adminGet("/admin/" + HohenheimSlugs.DATABASES).body();
            assertThat(list).as("step 3: the Databases page leads with the database's item")
                .contains("Database " + PREFIX + "shared-shop is not running").contains("2 apps use it")
                .doesNotContain(PREFIX + "shared-shop-app cannot use its database");

            // 4. One verdict: the list's health glyph, the Engines card, the app's Databases tab and Back up now all
            //    read what the engine does, never the stored "active" the attention item contradicted.
            assertThat(list).as("step 4: the list's health glyph reads not running")
                .contains("data-cms-health=\"" + DatabaseVerdict.State.NOT_RUNNING.tone().token() + "\" title=\""
                    + say(DatabaseVerdict.State.NOT_RUNNING.label()) + "\"")
                .as("step 4: the Engines card says the same").contains("1 database, not running");
            String cannotBackUp = "No backup can be made now. Its database server is not running.";
            assertThat(say(DatabaseParts.backUpUnavailable(shared)))
                    .as("step 4: Back up now is offered dead, saying why")
                .isEqualTo(cannotBackUp);
            assertThat(say(DatabaseParts.neverBackedUpDetail(shared)))
                .as("step 4: Last backup reads the same reason, never \"Back up now\"").isEqualTo(cannotBackUp);
            assertThat(list).as("step 4: the list's Last backup cell says it").contains(cannotBackUp);
            // 4b. Delete is dead while the apps hold it, naming them in words: the Used by cell is where they link.
            assertThat(say(DeleteImpact.databaseInUse(shared))).as("step 4b: the in-use reason names the apps")
                .isEqualTo("Database '" + PREFIX + "shared-shop' is attached to " + PREFIX
                        + "shared-shop-app, " + PREFIX
                    + "shared-blog-app. Detach it on each app's Databases tab first.")
                .as("step 4b: and pastes no path into the sentence").doesNotContain("/admin/");
            String appTab = adminGet("/admin/" + HohenheimSlugs.INSTANCES + "/" + shopApp.get(InstanceModel.ID)
                + "/page/databases").body();
            assertThat(appTab).as("step 4: the app's Databases tab reads the same state cell")
                .contains("data-state=\"" + DatabaseVerdict.State.NOT_RUNNING.token() + "\"");

            // 5. The engine runs again: the item, the apps' items and the not-running words all clear.
            engineStatus(engineInstance, InstanceModel.STATUS_RUNNING);
            assertThat(rootOf(AttentionCollector.databases(), sharedId)).as("step 5: nothing left to say").isNull();
            assertThat(AttentionCollector.databases()).as("step 5: no app is held back")
                .noneSatisfy(item -> assertThat(item.causedBy()).isEqualTo(AttentionSubject.database(sharedId)));
            assertThat(adminGet("/admin/" + HohenheimSlugs.DATABASES).body()).as("step 5: the list reads running")
                .contains("data-cms-health=\"" + DatabaseVerdict.State.RUNNING.tone().token() + "\" title=\""
                    + say(DatabaseVerdict.State.RUNNING.label()) + "\"");
            assertThat(DatabaseParts.backUpUnavailable(shared)).as("step 5: Back up now is live again").isNull();
            assertThat(say(DatabaseParts.neverBackedUpDetail(shared))).as("step 5: Last backup offers it again")
                .isEqualTo("Back up now, or wait for the nightly backup");
            assertThat(DatabaseParts.moveUnavailable(shared)).as("step 5: a serving database may move").isNull();

            // 6. A dedicated database with no engine to run on cannot move onto a shared engine either (the move dumps
            //    it from the engine it leaves): Move to shared engine is offered dead, in the verdict's words.
            Row dedicated = database(cleanup, "own-db", false);
            String cannotMove = "It cannot move now. It has no database server to run on.";
            assertThat(say(DatabaseParts.moveUnavailable(dedicated))).as("step 6: the move says why it is dead")
                .isEqualTo(cannotMove);
            String overview = "/admin/" + HohenheimSlugs.DATABASES + "/" + dedicated.get(DatabaseModel.ID)
                + "/page/overview";
            assertThat(adminGet(overview).body()).as("step 6: its record heading offers More actions")
                .contains("data-cms-record-overflow");
            // The menu draws its items when it first opens, so the move is read where the operator meets it: opened.
            String menu = openedRecordMenu(overview);
            String moveId = "data-action-id=\"" + DatabaseParts.MOVE_TO_SHARED.id() + "\"";
            assertThat(menu).as("step 6: its More actions opened lists Move to shared engine").contains(moveId);
            int move = menu.indexOf(moveId);
            assertThat(menu.substring(move, menu.indexOf("</button>", move)))
                .as("step 6: THE ASSERTION, offered dead with the reason under its label")
                .contains("disabled").contains("data-cms-action-reason").contains(cannotMove);
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    @Test
    void aDestroyRefusesAnAppAttachedSinceItsRequestFirstLooked() {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            Row database = database(cleanup, "late-attach", false);
            int databaseId = database.get(DatabaseModel.ID);
            // 1. The request's delete confirmation reads the database free.
            EndpointConduit request = new EndpointConduit();
            RouteScope.run(request, () -> assertThat(DeleteImpact.workloadsHolding(databaseId))
                .as("step 1: nothing holds it yet").isEmpty());

            // 2. Another writer attaches an app meanwhile (as one would while the destroy waited for a lease): the
            //    same request's destroy refuses it as in use, naming the app, instead of the free answer it read.
            app(cleanup, PREFIX + "late-app", database);
            RouteScope.run(request, () -> {
                Violations refused = catchThrowableOfType(() -> DatabaseWrites.destroy(database), Violations.class);
                assertThat((Throwable) refused).as("step 2: the destroy is refused").isNotNull();
                assertThat(refused.all().get(0).message().key()).as("step 2: as in use")
                    .isEqualTo("database_in_use");
                assertThat(String.valueOf(refused.all().get(0).message().args().get("workloads")))
                    .as("step 2: naming the app").contains(PREFIX + "late-app");
            });
            assertThat(Models.get(DatabaseModel.class).findById(databaseId)).as("step 2: the record stays").isNotNull();
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    /**
     * A database server is started, stopped and restarted by tool and on its page as an app is, through the engine it
     * owns: a stop says which databases and apps lose it, a stopped server reads not running and the apps using it
     * say their database is down, a start or stop that would do nothing answers ok saying so, a restart that could
     * not start the server again is refused before it stops, and a dedicated database's own server powers the same
     * way. No container Hohenheim remakes or removes (a restart, a move, an app's delete) leaves an anonymous volume
     * behind or loses what its image's declared volume holds: that is a kept volume of its own name, which goes only
     * with the app's delete, and a named one an older Hohenheim made survives even that (R14 item 4 and P6, review of
     * 2026-12-06); what such a volume of an older Hohenheim's container held is carried into the kept one at the remake.
     */
    @Test
    void aDatabaseServerIsStartedStoppedAndRestartedLikeAnApp() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        HostFixtures.LocalHostState localBefore = HostFixtures.captureLocal();
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        try {
            daemon.install();
            daemon.installContainerKind();
            daemon.installDatabaseKind();
            FakeHostVolumes.install();
            HostFixtures.makeLocalPlaceable(16L * 1024);
            HostFixtures.giveLocalVolumeQuota();
            // The engine's image declares a volume beside its data, as mongo's declares /data/configdb: every
            // container made from it keeps that path in a named volume of its own (DockerInstanceRuntime).
            daemon.declaresVolumes("postgres:17-alpine", POSTGRES_DATA, "/etc/postgresql");
            daemon.declaresVolumes("fake/app:v1", "/cache");
            McpHttpSession admin = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                HohenheimMcpModule.SERVER_NAME)), URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");

            // 1. A shared postgres server runs, holding one database an app uses; the volume its image declares is
            //    kept under the workload's own name, and no anonymous volume is made.
            Row server = row(cleanup, Models.get(DatabaseEngineModel.class), Map.of(
                DatabaseEngineModel.NAME.getName(), PREFIX + "power-server", DatabaseEngineModel.ENGINE.getName(),
                DatabaseModel.ENGINE_POSTGRES, DatabaseEngineModel.ROOT_USER.getName(), "postgres",
                DatabaseEngineModel.ROOT_PASSWORD.getName(), "rootpw", DatabaseEngineModel.HOST_ID.getName(),
                HostModel.localHostId(), DatabaseEngineModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            int serverId = server.get(DatabaseEngineModel.ID);
            String handle = EngineHandles.plantEngine(serverId, PREFIX + "power-server", DatabaseModel.ENGINE_POSTGRES,
                InstanceModel.STATUS_STOPPED);
            Row engine = DatabaseInstances.ownedBy(EngineHost.ofEngine(server));
            cleanup.add(() -> EngineHandles.unplantEngine(serverId, engine));
            new InstanceService().deploy(engine.get(InstanceModel.ID));
            Row shop = row(cleanup, Models.get(DatabaseModel.class), Map.of(DatabaseModel.NAME.getName(),
                PREFIX + "power-shop", DatabaseModel.ENGINE.getName(), DatabaseModel.ENGINE_POSTGRES,
                DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_SHARED,
                DatabaseModel.ENGINE_ID.getName(), serverId, DatabaseModel.DB_NAME.getName(), "powershop",
                DatabaseModel.DB_USER.getName(), "powershop", DatabaseModel.DB_PASSWORD.getName(), "shop-password-1",
                DatabaseModel.HOST_ID.getName(), HostModel.localHostId(),
                DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            Row shopApp = app(cleanup, PREFIX + "power-shop-app", shop);
            String serverCode = McpCalls.code(DatabaseEngineModel.MODEL_ID, serverId,
                TenantConduits.operator());
            String shopCode = McpCalls.code(DatabaseModel.MODEL_ID, shop.get(DatabaseModel.ID),
                TenantConduits.operator());
            String appCode = McpCalls.code(InstanceModel.MODEL_ID, shopApp.get(InstanceModel.ID),
                TenantConduits.operator());
            String keptConfig = DockerInstanceRuntime.keptImageVolumeName(handle, "/etc/postgresql");
            assertThat(List.of(daemon.isRunning(handle), DatabaseVerdict.ofEngine(server).state(),
                    daemon.anonymousVolumesOf(handle).size(), daemon.hasVolume(keptConfig)))
                .as("step 1: it runs, the volume its image declares kept, none anonymous")
                .containsExactly(true, DatabaseVerdict.State.RUNNING, 0, true);

            // 1b. (B2) Its dumps go to a folder storage on no storage area: the database's read, its page and the
            //     form where its storage is chosen say whether they share drives with its data, and so does its
            //     server's read for each of its databases, by the one derivation an app's read uses: not known here.
            Row dumps = row(cleanup, Models.get(BackupTargetModel.class), Map.of(BackupTargetModel.NAME.getName(),
                PREFIX + "b2-dumps", BackupTargetModel.KIND.getName(), LocalFolderStorageKind.ID.toString(),
                BackupTargetModel.SETTINGS.getName(), Map.of(LocalFolderStorageKind.FOLDER.getName(),
                    Files.createTempDirectory("b2-dumps").toString())));
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(shop.get(DatabaseModel.ID)))
                .assign(DatabaseModel.BACKUP_TARGET_ID, dumps.get(BackupTargetModel.ID)).updateAll();
            String beside = "Its backups go to " + PREFIX + "b2-dumps; whether those share drives with its data is"
                + " not known.";
            assertThat(admin.call("read", Map.of("codes", List.of(shopCode, serverCode))).text())
                .as("step 1b: the database's read and its server's").contains("backups beside data: " + beside)
                .contains("backups beside data: " + PREFIX + "power-shop: " + beside);
            String shopPath = "/admin/" + HohenheimSlugs.DATABASES + "/" + shop.get(DatabaseModel.ID);
            assertThat(adminGet(shopPath + "/page/overview").body()).as("step 1b: its page").contains(beside);
            assertThat(adminGet(shopPath).body()).as("step 1b: under the pick of its storage").contains(beside);
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(shop.get(DatabaseModel.ID)))
                .assign(DatabaseModel.BACKUP_TARGET_ID, (Integer) null).updateAll();

            // 2. Stopped by tool: the answer says which database and app cannot reach it now; it reads not running,
            //    and the app's read says its database is down, in the verdict's words.
            McpHttpSession.Answer stopped = admin.call("power", Map.of("code", serverCode, "action", "stop"));
            assertThat(stopped.error()).as("step 2: " + stopped.text()).isFalse();
            assertThat(stopped.text()).as("step 2: THE ASSERTION, stopped, naming what loses it")
                .contains("status: stopped")
                .contains("Not reachable until it starts again: " + PREFIX + "power-shop, used by " + PREFIX
                    + "power-shop-app");
            assertThat(List.of(daemon.isRunning(handle), DatabaseVerdict.ofEngine(server).state()))
                .as("step 2: its engine stopped, and it reads so").containsExactly(false,
                    DatabaseVerdict.State.NOT_RUNNING);
            assertThat(admin.call("read", Map.of("codes", List.of(appCode))).text())
                .as("step 2: THE ASSERTION, the app's read says its database is down")
                .contains("database " + shopCode + ": Not running: Its database server is not running");

            // 3. (R17 P1) A stop of a stopped server changes nothing and says so in an ok answer, in the words an app's
            //    answer has; nothing is asked of the daemon.
            int stops = daemon.callCount("stop:" + handle);
            McpHttpSession.Answer again = admin.call("power", Map.of("code", serverCode, "action", "stop"));
            assertThat(again.error()).as("step 3: " + again.text()).isFalse();
            assertThat(again.text()).as("step 3: THE ASSERTION, already stopped")
                .contains("status: already " + InstanceModel.STATUS_STOPPED).doesNotContain("Not reachable");
            assertThat(daemon.callCount("stop:" + handle)).as("step 3: nothing stopped").isEqualTo(stops);

            // 4. Started on its page (the panel's own action, a run the page follows): it runs and serves, and the
            //    app's read says nothing of its database any more. Its page's Stop is a run too, whose outcome names
            //    what cannot be reached; asked again it says nothing runs.
            OperationRun started = pagePower(DatabasePower.START_SERVER_NOW, serverId, "step 4");
            assertThat(List.of(started.status(), say(started.stepDetail(0)))).as("step 4: started")
                .containsExactly(OperationRunStatus.SUCCEEDED, PREFIX + "power-server started");
            OperationRun stoppedOnPage = pagePower(DatabasePower.STOP_SERVER_NOW, serverId, "step 4");
            assertThat(List.of(stoppedOnPage.status(), say(stoppedOnPage.stepDetail(0)), daemon.isRunning(handle)))
                .as("step 4: THE ASSERTION, stopped by its page's run")
                .containsExactly(OperationRunStatus.SUCCEEDED, PREFIX + "power-server stopped", false);
            assertThat(say(stoppedOnPage.outcome())).as("step 4: THE ASSERTION, its run says what loses it")
                .contains("Not reachable until it starts again: " + PREFIX + "power-shop, used by " + PREFIX
                    + "power-shop-app");
            assertThat(say(pagePower(DatabasePower.STOP_SERVER_NOW, serverId, "step 4").stepDetail(0)))
                .as("step 4: a second stop says nothing runs").isEqualTo("It is not running");
            assertThat(pagePower(DatabasePower.START_SERVER_NOW, serverId, "step 4").status())
                .as("step 4: started again").isEqualTo(OperationRunStatus.SUCCEEDED);
            assertThat(List.of(daemon.isRunning(handle), DatabaseVerdict.ofEngine(server).state()))
                .as("step 4: THE ASSERTION, it runs and reads so").containsExactly(true,
                    DatabaseVerdict.State.RUNNING);
            assertThat(admin.call("read", Map.of("codes", List.of(appCode))).text())
                .as("step 4: the app's database is not said down").doesNotContain("database " + shopCode + ":");
            assertThat(DatabaseParts.engines().actions()).extracting(PanelAction::id)
                .as("step 4: its page offers the three verbs")
                .contains(DatabasePower.START_SERVER_NOW.id(), DatabasePower.STOP_SERVER_NOW.id(),
                    DatabasePower.RESTART_SERVER_NOW.id());

            // 5. Restarted by tool: it runs again, on a container made anew over the same kept volume, and no
            //    anonymous volume is made or left (P6, review of 2026-12-06: a remake lost what the image's volume
            //    held).
            int starts = daemon.callCount("start:" + handle);
            int remade = daemon.callCount("create:" + handle);
            McpHttpSession.Answer restarted = admin.call("power", Map.of("code", serverCode, "action", "restart"));
            assertThat(restarted.error()).as("step 5: " + restarted.text()).isFalse();
            assertThat(restarted.text()).as("step 5: restarted").contains("status: running");
            assertThat(daemon.callCount("start:" + handle)).as("step 5: started anew").isGreaterThan(starts);
            assertThat(List.of(daemon.callCount("create:" + handle) > remade, daemon.hasVolume(keptConfig),
                    daemon.anonymousVolumes().isEmpty()))
                .as("step 5: THE ASSERTION, made anew, its kept volume still there, nothing anonymous")
                .containsExactly(true, true, true);
            // 5b. (R17 P1) A start of the running server changes nothing: no container is made or started, and the
            //     ok answer says it runs already, as an app's does. Its page's Start stays dead saying so.
            int made = daemon.callCount("create:" + handle);
            int startedBefore = daemon.callCount("start:" + handle);
            McpHttpSession.Answer runningAlready = admin.call("power", Map.of("code", serverCode, "action", "start"));
            assertThat(runningAlready.error()).as("step 5b: " + runningAlready.text()).isFalse();
            assertThat(runningAlready.text()).as("step 5b: THE ASSERTION, already running")
                .contains("status: already " + InstanceModel.STATUS_RUNNING);
            assertThat(List.of(daemon.callCount("create:" + handle), daemon.callCount("start:" + handle)))
                .as("step 5b: THE ASSERTION, nothing made again or started").containsExactly(made, startedBefore);
            PanelAction<Row> pageStart = DatabaseParts.engines().actions().stream()
                .filter(action -> action.id().equals(DatabasePower.START_SERVER_NOW.id())).findFirst().orElseThrow();
            assertThat(say(pageStart.disabledFor(Models.get(DatabaseEngineModel.class)
                    .findById(serverId), TenantConduits.operator())))
                .as("step 5b: its page's Start is dead in words").isEqualTo("It is running already");
            // 5c. (SF2d, SF2e, SF2h) Its container as a Hohenheim before kept volumes made it: /etc/postgresql on an
            //     anonymous volume, holding a file of its own owner and mode. A restart whose copy of that volume ends
            //     short, and one whose copy lands with the file's size, owner and mode but other bytes in it, are each
            //     refused in words naming the path; its container and that anonymous volume stay, with the file, and
            //     nothing the carry made (the fresh copy, the kept volume, the carrier) is left.
            daemon.madeBeforeKeptVolumes(handle);
            daemon.filesOf(handle).directory("/etc/postgresql", "70:70")
                .file("/etc/postgresql/carried.conf", "max_connections = 7\n")
                .owned("/etc/postgresql/carried.conf", "70:70", 0640);
            Set<String> anonymousConfig = daemon.anonymousVolumesOf(handle);
            assertThat(List.of(anonymousConfig.size(), daemon.hasVolume(keptConfig)))
                .as("step 5c anchor: one anonymous volume, no kept one").containsExactly(1, false);
            daemon.shortenNextArchiveRead(600);
            McpHttpSession.Answer uncarried = admin.call("power", Map.of("code", serverCode, "action", "restart"));
            daemon.alterNextCarry();
            McpHttpSession.Answer altered = admin.call("power", Map.of("code", serverCode, "action", "restart"));
            for (McpHttpSession.Answer refused : List.of(uncarried, altered)) {
                assertThat(refused.text()).as("step 5c: THE ASSERTION, refused in words naming the path").contains(
                    "/etc/postgresql").contains("could not be copied into the volume Hohenheim keeps there now");
            }
            assertThat(altered.text()).as("step 5c: THE ASSERTION, the altered copy says which file and how")
                .contains("the copy does not hold what was copied (postgresql/carried.conf holds other bytes in the"
                    + " copy at the same size)").doesNotContain("see the server log");
            assertThat(List.of(uncarried.error(), altered.error(), daemon.exists(handle),
                    daemon.anonymousVolumesOf(handle).equals(anonymousConfig),
                    String.valueOf(daemon.filesOf(handle).text("/etc/postgresql/carried.conf")),
                    daemon.exists(handle + "-carry"), daemon.hasVolume(keptConfig),
                    daemon.hasVolume(keptConfig + "-next")))
                .as("step 5c: THE ASSERTION, both refused; its container and anonymous volume stay, with the file; no"
                    + " carrier, no kept or fresh volume")
                .containsExactly(true, true, true, true, "max_connections = 7\n", false, false, false);
            // 5c'. A Docker data disk without the room the copy takes (its size twice and the reserve) refuses it in
            //      words before anything is copied, the container and its volume again as they were.
            daemon.dockerRoomIs(1024);
            McpHttpSession.Answer roomless = admin.call("power", Map.of("code", serverCode, "action", "restart"));
            daemon.dockerRoomIs(Long.MAX_VALUE / 2);
            assertThat(roomless.text()).as("step 5c': THE ASSERTION, refused for want of room, in words")
                .contains("/etc/postgresql").contains("free on the server's Docker data disk");
            assertThat(List.of(daemon.exists(handle), daemon.anonymousVolumesOf(handle).equals(anonymousConfig),
                    daemon.hasVolume(keptConfig)))
                .as("step 5c': nothing copied, nothing removed").containsExactly(true, true, false);
            // 5d. Restarted again: the file is carried with its owner and mode, read off the old volume itself by the
            //     carrier into a fresh volume, proven by what it holds, and the kept volume made from that copy and
            //     proven again; the anonymous volume goes only once the copy was proven, after the old container went
            //     keeping its volumes.
            McpHttpSession.Answer carried = admin.call("power", Map.of("code", serverCode, "action", "restart"));
            assertThat(carried.text()).as("step 5d: restarted").contains("status: running");
            List<String> acts = daemon.calls();
            assertThat(acts.lastIndexOf("archive-read:" + handle + "-carry"))
                .as("step 5d: read through the carrier before the old container went")
                .isGreaterThanOrEqualTo(0).isLessThan(acts.lastIndexOf("destroy:" + handle));
            assertThat(List.of(daemon.hasVolume(keptConfig), daemon.anonymousVolumes().isEmpty(),
                    String.valueOf(daemon.filesOf(handle).text("/etc/postgresql/carried.conf")),
                    String.valueOf(daemon.filesOf(handle).ownerOf("/etc/postgresql/carried.conf")),
                    daemon.filesOf(handle).modeOf("/etc/postgresql/carried.conf"),
                    String.valueOf(daemon.filesOf(handle).ownerOf("/etc/postgresql")),
                    daemon.hasVolume(keptConfig + "-next")))
                .as("step 5d: THE ASSERTION, the kept volume holds the file as it was, nothing anonymous or fresh left")
                .containsExactly(true, true, "max_connections = 7\n", "70:70", 0640, "70:70", false);
            // 5e. (SF2h) Its container made once more as before kept volumes (/etc/postgresql on an anonymous volume
            //     holding a file of its own) while a kept volume of that path is on the daemon holding another file,
            //     as an earlier life of the app left it: a restart never removes or copies over that kept volume. It
            //     copies nothing, the new container mounts the kept volume as it was, and the old volume is kept
            //     beside it with its file, noted on the engine and said by its health as kept beside.
            int engineId = engine.get(InstanceModel.ID);
            daemon.madeBeforeKeptVolumes(handle);
            daemon.filesOf(handle).file("/etc/postgresql/old.conf", "only in the old one\n");
            Set<String> besideConfig = daemon.anonymousVolumesOf(handle);
            daemon.seedVolume(keptConfig, OwnerLabels.of(InstanceModel.MODEL_ID, engineId));
            daemon.seedVolumeFile(keptConfig, "/kept.conf", "the kept one\n");
            int carrierReads = daemon.callCount("archive-read:" + handle + "-carry");
            McpHttpSession.Answer besideRestart = admin.call("power", Map.of("code", serverCode, "action", "restart"));
            Row besideRow = Models.get(InstanceModel.class).findById(engineId);
            RecordHealth besideHealth = AppHealth.instanceReading(besideRow, false, null).health();
            assertThat(List.of(besideRestart.text().contains("status: running"),
                    daemon.callCount("archive-read:" + handle + "-carry") == carrierReads,
                    String.valueOf(daemon.volumeText(keptConfig, "/kept.conf")),
                    String.valueOf(daemon.volumeText(keptConfig, "/old.conf")),
                    daemon.anonymousVolumes().equals(besideConfig),
                    String.valueOf(daemon.volumeText(besideConfig.iterator().next(), "/old.conf")),
                    KeptOldVolumes.besidePathsOf(besideRow), besideHealth.headline().key(),
                    Objects.requireNonNull(besideHealth.detail()).key()))
                .as("step 5e: THE ASSERTION, restarted copying nothing; the kept volume as it was, the old one"
                    + " kept beside it with its file, noted and said as kept beside")
                .containsExactly(true, true, "the kept one\n", "null", true, "only in the old one\n",
                    List.of("/etc/postgresql"), "old_volume_kept", "old_volume_kept_beside_detail");
            assertThat(List.of(KeptOldVolumes.remove(engineId), daemon.anonymousVolumes().isEmpty()))
                .as("step 5e: the engine's own removal of it takes it").containsExactly(1, true);

            // 6. A dedicated database's own server is stopped and started by its code the same way; nothing uses it.
            Row own = row(cleanup, Models.get(DatabaseModel.class), Map.of(DatabaseModel.NAME.getName(),
                PREFIX + "power-own", DatabaseModel.ENGINE.getName(), DatabaseModel.ENGINE_POSTGRES,
                DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_DEDICATED,
                DatabaseModel.DB_NAME.getName(), "powerown", DatabaseModel.DB_USER.getName(), "powerown",
                DatabaseModel.DB_PASSWORD.getName(), "own-password-1", DatabaseModel.HOST_ID.getName(),
                HostModel.localHostId(), DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            int ownId = own.get(DatabaseModel.ID);
            String ownHandle = EngineHandles.plant(ownId, PREFIX + "power-own", DatabaseModel.ENGINE_POSTGRES,
                InstanceModel.STATUS_STOPPED);
            int ownEngine = DatabaseInstances.owned(ownId).get(InstanceModel.ID);
            cleanup.add(() -> EngineHandles.unplant(ownId, ownEngine));
            // Its engine keeps its data in its own folder, as a server's does.
            OwnedInstances.inScope(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, ownId, () -> {
                InstanceVolumes.declare(ownEngine, DatabaseContainerKind.DATA_FOLDER, POSTGRES_DATA, null, false);
                return null;
            });
            cleanup.add(() -> OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, ownId,
                () -> Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(ownEngine))
                    .delete()));
            String ownCode = McpCalls.code(DatabaseModel.MODEL_ID, ownId, TenantConduits.operator());
            McpHttpSession.Answer ownStarted = admin.call("power", Map.of("code", ownCode, "action", "start"));
            assertThat(ownStarted.error()).as("step 6: " + ownStarted.text()).isFalse();
            assertThat(daemon.isRunning(ownHandle)).as("step 6: its server runs").isTrue();
            McpHttpSession.Answer ownStopped = admin.call("power", Map.of("code", ownCode, "action", "stop"));
            assertThat(ownStopped.text()).as("step 6: THE ASSERTION, stopped, saying no app uses it")
                .contains("status: stopped")
                .contains("Not reachable until it starts again: " + PREFIX + "power-own; no app uses it");
            assertThat(DatabaseVerdict.ofDatabase(Models.get(DatabaseModel.class).findById(ownId)).state())
                .as("step 6: it reads not running").isEqualTo(DatabaseVerdict.State.NOT_RUNNING);
            // 6b. (R17 P4) Its read says it is stopped in its own words, never "its database server", and names its
            //     folder as a server's read does.
            String ownRead = admin.call("read", Map.of("codes", List.of(ownCode))).text();
            assertThat(ownRead).as("step 6b: THE ASSERTION, its own stop and its folder: " + ownRead)
                .contains("status: Not running: " + say(HohenheimMicrocopy.ATTENTION_DETAIL.of(
                    "database_self_stopped")))
                .doesNotContain("Its database server")
                .contains("volume " + DatabaseContainerKind.DATA_FOLDER + ":");
            // 6c. (R17 P3) A shared database is powered through its server: its code is refused naming that server,
            //     never "Nothing here is named", and nothing stops.
            McpHttpSession.Answer sharedPower = admin.call("power", Map.of("code", shopCode, "action", "stop"));
            assertThat(sharedPower.error()).as("step 6c: " + sharedPower.text()).isTrue();
            assertThat(sharedPower.text()).as("step 6c: THE ASSERTION, refused naming the server that powers it")
                .contains(shopCode).contains("power code=" + serverCode).doesNotContain("Nothing here is named");
            assertThat(daemon.isRunning(handle)).as("step 6c: its server still runs").isTrue();
            // 6d. (R18B D3) A database with its own server gets its folder's size limit on database_set; the folder's
            //     own volume_set is refused saying where its limit is set; a shared database's is refused in words.
            McpHttpSession.Answer sized = admin.call("database_set", Map.of("code", ownCode, "size_limit_mb", 64));
            assertThat(sized.error()).as("step 6d: " + sized.text()).isFalse();
            Row ownFolder = InstanceVolumes.declaredFor(ownEngine).getFirst();
            assertThat((Long) ownFolder.get(InstanceVolumeModel.QUOTA_BYTES))
                .as("step 6d: THE ASSERTION, its folder limited to 64 MB").isEqualTo(64L * 1024 * 1024);
            String folderCode = McpCalls.code(InstanceVolumeModel.MODEL_ID,
                ownFolder.get(InstanceVolumeModel.ID), TenantConduits.operator());
            McpHttpSession.Answer byVolume = admin.call("volume_set", Map.of("code", folderCode,
                "size_limit_mb", 32));
            assertThat(byVolume.error()).as("step 6d: volume_set refused " + byVolume.text()).isTrue();
            assertThat(byVolume.text()).as("step 6d: in words saying where its limit is set, never a bare forbidden")
                .contains("database_server_set size_limit_mb").doesNotContain("You are not allowed");
            McpHttpSession.Answer sharedSized = admin.call("database_set", Map.of("code", shopCode,
                "size_limit_mb", 64));
            assertThat(sharedSized.error()).as("step 6d: a shared database refused " + sharedSized.text()).isTrue();
            assertThat(sharedSized.text()).as("step 6d: naming its server's tool").contains("database_server_set");
            // 6e. (R18B N2) A server capped below what its engine's kind books for its shape: its read says so, in
            //     sizes, naming the setting to raise; at its kind's own footprint it says nothing of memory.
            Row ownEngineRow = Models.get(InstanceModel.class).findById(ownEngine);
            Map<String, Object> capped = new LinkedHashMap<>(InstanceModel.settingsOf(ownEngineRow));
            capped.put(InstanceKindFields.MEMORY_LIMIT_MB, 64);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(ownEngine))
                .assign(InstanceModel.SETTINGS, capped).bypassBehaviours().updateAll();
            String cappedRead = admin.call("read", Map.of("codes", List.of(ownCode))).text();
            assertThat(cappedRead).as("step 6e: THE ASSERTION, the read warns of a cap below its engine's need: "
                    + cappedRead)
                .contains("memory: its memory limit of ").contains(" is below the ").contains("memory_limit_mb");
            capped.remove(InstanceKindFields.MEMORY_LIMIT_MB);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(ownEngine))
                .assign(InstanceModel.SETTINGS, capped).bypassBehaviours().updateAll();
            assertThat(admin.call("read", Map.of("codes", List.of(ownCode))).text())
                .as("step 6e: at its kind's own footprint, no memory line").doesNotContain("memory: its memory limit");

            // 7. A server an older Hohenheim left on a named volume, running: its restart could not start it again,
            //    so it is refused before anything stops, naming the move.
            Row legacy = row(cleanup, Models.get(DatabaseEngineModel.class), Map.of(
                DatabaseEngineModel.NAME.getName(), PREFIX + "power-legacy", DatabaseEngineModel.ENGINE.getName(),
                DatabaseModel.ENGINE_POSTGRES, DatabaseEngineModel.ROOT_USER.getName(), "postgres",
                DatabaseEngineModel.ROOT_PASSWORD.getName(), "legacypw", DatabaseEngineModel.HOST_ID.getName(),
                HostModel.localHostId(), DatabaseEngineModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            int legacyId = legacy.get(DatabaseEngineModel.ID);
            int legacyEngine = legacyEngine(cleanup, daemon, legacyId, PREFIX + "power-legacy-data");
            String legacyHandle = FakeDockerDaemon.handleOf(legacyEngine);
            daemon.seedRunning(legacyEngine);
            daemon.filesOf(legacyHandle).directory("/var", "0:0").directory("/var/lib", "0:0")
                .directory("/var/lib/postgresql", "0:0").directory(POSTGRES_DATA, "70:70")
                .file(POSTGRES_DATA + "/PG_VERSION", "17\n").owned(POSTGRES_DATA + "/PG_VERSION", "70:70", 0600);
            String legacyCode = McpCalls.code(DatabaseEngineModel.MODEL_ID, legacyId,
                TenantConduits.operator());
            McpHttpSession.Answer unmoved = admin.call("power", Map.of("code", legacyCode, "action", "restart"));
            assertThat(unmoved.error()).as("step 7: " + unmoved.text()).isTrue();
            assertThat(unmoved.text()).as("step 7: THE ASSERTION, refused naming the move").contains("volume_move")
                .contains(legacyCode);
            assertThat(List.of(daemon.isRunning(legacyHandle), String.valueOf((Object) Models.get(InstanceModel.class)
                    .findById(legacyEngine).get(InstanceModel.STATUS))))
                .as("step 7: THE ASSERTION, nothing stopped").containsExactly(true, InstanceModel.STATUS_RUNNING);

            // 8. Stopped and moved onto its folder, it restarts; neither the move nor the restart left an anonymous
            //    volume behind (P6), and its image's volume is kept under its own name.
            assertThat(admin.call("power", Map.of("code", legacyCode, "action", "stop")).error())
                .as("step 8: stopped").isFalse();
            McpHttpSession.Answer moved = admin.call("volume_move", Map.of("code", legacyCode));
            assertThat(moved.error()).as("step 8: " + moved.text()).isFalse();
            McpHttpSession.Answer legacyStarted = admin.call("power", Map.of("code", legacyCode, "action", "start"));
            assertThat(legacyStarted.text()).as("step 8: it starts once moved").contains("status: running");
            McpHttpSession.Answer legacyRestarted = admin.call("power", Map.of("code", legacyCode,
                "action", "restart"));
            assertThat(legacyRestarted.text()).as("step 8: and restarts").contains("status: running");
            assertThat(List.of(daemon.anonymousVolumes().isEmpty(),
                    daemon.hasVolume(DockerInstanceRuntime.keptImageVolumeName(legacyHandle, "/etc/postgresql"))))
                .as("step 8: THE ASSERTION, nothing anonymous left by the move, its image's volume kept")
                .containsExactly(true, true);

            // 8b. (SF2e) An app whose container a Hohenheim before kept volumes made, /cache on an anonymous volume
            //     holding a file, and a folder declared at /cache since: its restart keeps that old volume rather than
            //     remove it unread, its health names it, and the app's own removal of it (delete old_volumes) takes it,
            //     the app staying.
            Row old = row(cleanup, Models.get(InstanceModel.class), Map.of(InstanceModel.NAME.getName(),
                PREFIX + "power-old-app", InstanceModel.KIND.getName(), "hohenheim:docker_container",
                InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image", "fake/app", "tag", "v1")),
                InstanceModel.HOST_ID.getName(), HostModel.localHostId()));
            int oldId = old.get(InstanceModel.ID);
            new InstanceService().deploy(oldId);
            String oldHandle = FakeDockerDaemon.handleOf(oldId);
            daemon.madeBeforeKeptVolumes(oldHandle);
            daemon.filesOf(oldHandle).file("/cache/warm.bin", "warm\n");
            Set<String> oldCache = daemon.anonymousVolumesOf(oldHandle);
            InstanceVolumes.declare(oldId, "cache", "/cache", null, false);
            cleanup.add(() -> Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.eq(oldId)).delete());
            String oldCode = McpCalls.code(InstanceModel.MODEL_ID, oldId, TenantConduits.operator());
            McpHttpSession.Answer oldRestarted = admin.call("power", Map.of("code", oldCode, "action", "restart"));
            assertThat(oldRestarted.text()).as("step 8b: restarted").contains("status: running");
            Row oldRow = Models.get(InstanceModel.class).findById(oldId);
            assertThat(List.of(oldCache.size(), daemon.anonymousVolumes().containsAll(oldCache),
                    KeptOldVolumes.pathsOf(oldRow),
                    AppHealth.instanceReading(oldRow, false, null).health().headline().key()))
                .as("step 8b: THE ASSERTION, the old volume kept, noted on the app, named by its health")
                .containsExactly(1, true, List.of("/cache"), "old_volume_kept");
            McpHttpSession.Answer dropped = admin.call("delete", Map.of("code", oldCode, "old_volumes", true));
            assertThat(dropped.error()).as("step 8b: " + dropped.text()).isFalse();
            Row droppedRow = Models.get(InstanceModel.class).findById(oldId);
            assertThat(List.of(daemon.anonymousVolumes().isEmpty(), KeptOldVolumes.pathsOf(droppedRow).isEmpty(),
                    daemon.isRunning(oldHandle),
                    "old_volume_kept".equals(AppHealth.instanceReading(droppedRow, false, null).health().headline()
                        .key())))
                .as("step 8b: THE ASSERTION, removed by the app's tool, the app still running, its health clean")
                .containsExactly(true, true, true, false);

            // 8c. (SF2f) A snapshot of an app whose container a Hohenheim before kept volumes made (/cache on an
            //     anonymous volume) is restored: what it held is carried into the kept volume as its container goes,
            //     the snapshot's /cache is put back there, and no anonymous volume is left unread.
            Row snapped = row(cleanup, Models.get(InstanceModel.class), Map.of(InstanceModel.NAME.getName(),
                PREFIX + "power-snap-app", InstanceModel.KIND.getName(), "hohenheim:docker_container",
                InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image", "fake/app", "tag", "v1")),
                InstanceModel.HOST_ID.getName(), HostModel.localHostId()));
            int snappedId = snapped.get(InstanceModel.ID);
            new InstanceService().deploy(snappedId);
            String snappedHandle = FakeDockerDaemon.handleOf(snappedId);
            daemon.madeBeforeKeptVolumes(snappedHandle);
            daemon.filesOf(snappedHandle).file("/cache/state.txt", "at the snapshot\n");
            // The volume lane writes real payloads: under a root this journey owns, never the configured one.
            String snapshotPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Backup.SNAPSHOT_PATH);
            cleanup.add(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.SNAPSHOT_PATH, snapshotPath));
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.SNAPSHOT_PATH,
                Files.createTempDirectory("dbpage-snapshots").toAbsolutePath().toString());
            InstanceSnapshots snapshots = new InstanceSnapshots();
            int snapshotId = snapshots.create(snappedId, "old-style");
            cleanup.add(() -> HardDeletes.where(Models.get(InstanceSnapshotModel.class),
                InstanceSnapshotModel.INSTANCE_ID.eq(snappedId)));
            daemon.filesOf(snappedHandle).file("/cache/state.txt", "after it\n");
            snapshots.restore(snapshotId);
            String snappedKept = DockerInstanceRuntime.keptImageVolumeName(snappedHandle, "/cache");
            assertThat(List.of(String.valueOf(daemon.volumeText(snappedKept, "/state.txt")),
                    daemon.anonymousVolumesOf(snappedHandle).isEmpty(), daemon.anonymousVolumes().isEmpty()))
                .as("step 8c: THE ASSERTION, restored into its kept volume by its logical name, nothing anonymous")
                .containsExactly("at the snapshot\n", true, true);

            // 9. An app deleted by tool: its container goes, and the kept volume of its image is its data, kept as its
            //    folders are, and so is the named volume an older Hohenheim made for it; deleted for good, with its
            //    data, the kept volume goes too.
            Row deleted = row(cleanup, Models.get(InstanceModel.class), Map.of(InstanceModel.NAME.getName(),
                PREFIX + "power-gone-app", InstanceModel.KIND.getName(), "hohenheim:docker_container",
                InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image", "fake/app", "tag", "v1")),
                InstanceModel.HOST_ID.getName(), HostModel.localHostId()));
            int deletedId = deleted.get(InstanceModel.ID);
            new InstanceService().deploy(deletedId);
            String deletedHandle = FakeDockerDaemon.handleOf(deletedId);
            String named = deletedHandle + "-vol-data";
            daemon.seedVolume(named, OwnerLabels.of(InstanceModel.MODEL_ID, deletedId));
            String keptCache = DockerInstanceRuntime.keptImageVolumeName(deletedHandle, "/cache");
            assertThat(daemon.hasVolume(keptCache)).as("step 9 anchor: its image's kept volume").isTrue();
            // (SF2f) Its container as a Hohenheim before kept volumes made it: /cache on an anonymous volume.
            daemon.madeBeforeKeptVolumes(deletedHandle);
            daemon.filesOf(deletedHandle).file("/cache/warm.bin", "kept by its delete\n");
            String deletedCode = McpCalls.code(InstanceModel.MODEL_ID, deletedId, TenantConduits.operator());
            McpHttpSession.Answer gone = admin.call("delete", Map.of("code", deletedCode));
            assertThat(gone.error()).as("step 9: " + gone.text()).isFalse();
            assertThat(List.of(daemon.exists(deletedHandle), daemon.hasVolume(keptCache),
                    daemon.anonymousVolumes().isEmpty(), daemon.hasVolume(named),
                    String.valueOf(daemon.volumeText(keptCache, "/warm.bin"))))
                .as("step 9: THE ASSERTION, its container gone, what its anonymous volume held carried into its kept"
                    + " volume, which is kept, nothing anonymous")
                .containsExactly(false, true, true, true, "kept by its delete\n");
            // (SF2g) A fresh volume a carry left beside its kept one (a crash before its swap) is its data too.
            daemon.seedVolume(keptCache + "-next", OwnerLabels.of(InstanceModel.MODEL_ID, deletedId));
            McpHttpSession.Answer purged = admin.call("delete", Map.of("code", deletedCode, "permanent", true));
            assertThat(purged.error()).as("step 9b: " + purged.text()).isFalse();
            assertThat(List.of(daemon.hasVolume(keptCache), daemon.hasVolume(keptCache + "-next")))
                .as("step 9b: THE ASSERTION, deleted for good, its kept volume goes with its data, and the fresh one a"
                    + " cut carry left").containsExactly(false, false);

            // 10. (SF2g, SF2h) A dedicated database an older Hohenheim deployed before its engine was an app: its
            //     pre-lowering container (named for the database, its labels the database's), running, holds a file
            //     on an anonymous volume where its image declares /etc/postgresql, and beside the kept volume's name
            //     its engine will mount there waits the fresh volume of a carry a crash cut short. A deploy whose copy
            //     ends short fails in words naming the path: the container it stopped for the copy runs again, its
            //     anonymous volume and file as they were, and the leftover and all the carry made are gone. Deployed
            //     again, the file is carried into the kept volume and the old container removed keeping its data
            //     volume: nothing anonymous or fresh is left.
            Row legacyDb = row(cleanup, Models.get(DatabaseModel.class), Map.of(DatabaseModel.NAME.getName(),
                PREFIX + "power-legacy-db", DatabaseModel.ENGINE.getName(), DatabaseModel.ENGINE_POSTGRES,
                DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_DEDICATED,
                DatabaseModel.DB_NAME.getName(), "powerlegacy", DatabaseModel.DB_USER.getName(), "powerlegacy",
                DatabaseModel.DB_PASSWORD.getName(), "legacy-password-1", DatabaseModel.HOST_ID.getName(),
                HostModel.localHostId(), DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            int legacyDbId = legacyDb.get(DatabaseModel.ID);
            String legacyDbHandle = EngineHandles.plant(legacyDbId, PREFIX + "power-legacy-db",
                DatabaseModel.ENGINE_POSTGRES, InstanceModel.STATUS_STOPPED);
            int legacyDbEngine = DatabaseInstances.owned(legacyDbId).get(InstanceModel.ID);
            cleanup.add(() -> dropInstance(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, legacyDbId,
                legacyDbEngine));
            String preLowering = ControllerScope.handle(ControllerScope.KIND_DB, PREFIX + "power-legacy-db");
            daemon.seedContainer(preLowering, OwnerLabels.of(DatabaseModel.MODEL_ID, legacyDbId), "postgres:17-alpine",
                Map.of(POSTGRES_DATA, preLowering + "-data"));
            daemon.runs(preLowering);
            daemon.filesOf(preLowering).file("/etc/postgresql/legacy.conf", "shared_buffers = 9MB\n");
            Set<String> preLoweringAnonymous = daemon.anonymousVolumesOf(preLowering);
            String legacyKept = DockerInstanceRuntime.keptImageVolumeName(legacyDbHandle, "/etc/postgresql");
            daemon.seedVolume(legacyKept + "-next", OwnerLabels.of(InstanceModel.MODEL_ID, legacyDbEngine));
            daemon.seedVolumeFile(legacyKept + "-next", "/legacy.conf", "shared_buffers = 8MB\n");
            daemon.shortenNextArchiveRead(600);
            Throwable cutDeploy = catchThrowable(() -> DatabaseInstances.deploy(EngineHost.dedicated(legacyDb)));
            assertThat(List.of(String.valueOf(cutDeploy).contains("/etc/postgresql"), daemon.isRunning(preLowering),
                    daemon.anonymousVolumesOf(preLowering).equals(preLoweringAnonymous),
                    String.valueOf(daemon.filesOf(preLowering).text("/etc/postgresql/legacy.conf")),
                    daemon.hasVolume(legacyKept), daemon.hasVolume(legacyKept + "-next"),
                    daemon.exists(legacyDbHandle + "-carry")))
                .as("step 10: THE ASSERTION, the cut deploy failed naming the path; the container it stopped runs"
                    + " again with its volume and file as they were; no kept, fresh or carrier left (" + cutDeploy + ")")
                .containsExactly(true, true, true, "shared_buffers = 9MB\n", false, false, false);
            Throwable legacyDeploy = catchThrowable(() -> DatabaseInstances.deploy(EngineHost.dedicated(legacyDb)));
            assertThat(List.of(daemon.exists(preLowering), preLoweringAnonymous.size(),
                    daemon.anonymousVolumes().isEmpty(), String.valueOf(daemon.volumeText(legacyKept, "/legacy.conf")),
                    daemon.hasVolume(legacyKept + "-next"), daemon.hasVolume(preLowering + "-data")))
                .as("step 10: THE ASSERTION, its old container gone, the file carried into the kept volume, nothing"
                    + " anonymous or fresh left, its data volume kept (deploy: " + legacyDeploy + ")")
                .containsExactly(false, 1, true, "shared_buffers = 9MB\n", false, true);

            // 11. (SF2g) A stack service an older Hohenheim ran before services were apps: its pre-lowering container
            //     (named for the stack and service, its labels the stack's) holds a file on an anonymous volume where
            //     its image declares /cache. The stack's deploy of it carries the file into the service's kept volume
            //     and removes that container: nothing anonymous is left.
            Row stack = row(cleanup, Models.get(StackModel.class), Map.of(StackModel.NAME.getName(),
                PREFIX + "legacy-stack", StackModel.ENABLED.getName(), false,
                StackModel.HOST_ID.getName(), HostModel.localHostId()));
            int stackId = stack.get(StackModel.ID);
            Row web = row(cleanup, Models.get(StackServiceModel.class), Map.of(
                StackServiceModel.STACK_ID.getName(), stackId, StackServiceModel.NAME.getName(), "web",
                StackServiceModel.ENABLED.getName(), true, StackServiceModel.IMAGE.getName(), "fake/app:v1"));
            int webId = web.get(StackServiceModel.ID);
            String oldWeb = StackInstances.networkHandle(PREFIX + "legacy-stack") + "-web";
            daemon.seedContainer(oldWeb, OwnerLabels.of(StackModel.MODEL_ID, stackId), "fake/app:v1", Map.of());
            daemon.filesOf(oldWeb).file("/cache/served.txt", "from before the lowering\n");
            StackSpec stackSpec = StackSpec.fromRecords(Models.get(StackModel.class).findById(stackId));
            Throwable stackDeploy = catchThrowable(() -> StackInstances.deploy(stackSpec,
                stackSpec.services().getFirst()));
            Row webInstance = Objects.requireNonNull(StackInstances.owned(webId), "step 11: its instance");
            int webInstanceId = webInstance.get(InstanceModel.ID);
            cleanup.add(() -> dropInstance(StackInstances.SOURCE, StackServiceModel.MODEL_ID, webId, webInstanceId));
            String webKept = DockerInstanceRuntime.keptImageVolumeName(FakeDockerDaemon.handleOf(webInstanceId),
                "/cache");
            assertThat(List.of(daemon.exists(oldWeb), String.valueOf(daemon.volumeText(webKept, "/served.txt")),
                    daemon.anonymousVolumes().isEmpty()))
                .as("step 11: THE ASSERTION, its old container gone, the file carried into the service's kept volume,"
                    + " nothing anonymous left (deploy: " + stackDeploy + ")")
                .containsExactly(false, "from before the lowering\n", true);

            // 12. (SF2g) A container whose app's record is gone, an orphan: the orphan authority removes it keeping
            //     its anonymous volume, noted on its server's own list naming the container and the record its labels
            //     name, which the server's read says; the server's own removal of them (delete old_volumes) takes it.
            int goneApp = 987_651;
            String orphan = ControllerScope.handle(ControllerScope.KIND_INSTANCE, goneApp);
            daemon.seedContainer(orphan, OwnerLabels.of(InstanceModel.MODEL_ID, goneApp), "fake/app:v1", Map.of());
            daemon.filesOf(orphan).file("/cache/orphaned.bin", "still here\n");
            Set<String> orphanAnonymous = daemon.anonymousVolumesOf(orphan);
            int localId = HostModel.localHostId();
            Row finding = row(cleanup, Models.get(ReconcileFindingModel.class), Map.of(
                ReconcileFindingModel.SERVER_NAME.getName(), HostModel.nameOf(localId),
                ReconcileFindingModel.KIND.getName(), DockerReconciler.KIND_CONTAINER,
                ReconcileFindingModel.RESOURCE_NAME.getName(), orphan,
                ReconcileFindingModel.BUCKET.getName(), ReconcileFindingModel.BUCKET_ORPHANED,
                ReconcileFindingModel.EVIDENCE.getName(), "owner_label"));
            OrphanActions.removeOrphan(finding);
            String localCode = McpCalls.code(HostModel.MODEL_ID, localId, TenantConduits.operator());
            String localRead = admin.call("read", Map.of("codes", List.of(localCode))).text();
            assertThat(List.of(daemon.exists(orphan), orphanAnonymous.size(),
                    daemon.anonymousVolumes().equals(orphanAnonymous),
                    String.valueOf(daemon.volumeText(orphanAnonymous.iterator().next(), "/orphaned.bin")),
                    KeptOldVolumes.onServer(Objects.requireNonNull(Models.get(HostModel.class).findById(localId)))
                        .stream().map(KeptOldVolumes.OnServer::path).toList(),
                    localRead.contains("/cache of " + orphan)))
                .as("step 12: THE ASSERTION, the orphan gone, its anonymous volume kept with its file, noted on the"
                    + " server's list and named by its read: " + localRead)
                .containsExactly(false, 1, true, "still here\n", List.of("/cache"), true);
            McpHttpSession.Answer droppedOnServer = admin.call("delete", Map.of("code", localCode,
                "old_volumes", true));
            assertThat(droppedOnServer.error()).as("step 12: " + droppedOnServer.text()).isFalse();
            assertThat(List.of(daemon.anonymousVolumes().isEmpty(), KeptOldVolumes.onServer(Objects.requireNonNull(
                    Models.get(HostModel.class).findById(localId))).isEmpty(), Models.get(HostModel.class)
                    .findById(localId) != null))
                .as("step 12: THE ASSERTION, removed by the server's own removal, the list empty, the server staying")
                .containsExactly(true, true, true);

            // 13. (SF2g) The dedicated database of step 6 goes to the trash keeping its engine, whose container a
            //     Hohenheim before kept volumes made (/etc/postgresql on an anonymous volume holding a file). Its
            //     engine's end without its data (a database server move's, removeData false) removes that container
            //     keeping the file: carried into its kept volume, nothing anonymous left.
            daemon.madeBeforeKeptVolumes(ownHandle);
            daemon.filesOf(ownHandle).file("/etc/postgresql/own.conf", "work_mem = 4MB\n");
            String ownKept = DockerInstanceRuntime.keptImageVolumeName(ownHandle, "/etc/postgresql");
            assertThat(List.of(daemon.anonymousVolumesOf(ownHandle).size(), daemon.hasVolume(ownKept)))
                .as("step 13 anchor: one anonymous volume, no kept one").containsExactly(1, false);
            DatabaseModel.SOFT_DELETE.trash(Objects.requireNonNull(Models.get(DatabaseModel.class).findById(ownId)));
            cleanup.add(() -> dropInstance(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, ownId, ownEngine));
            Row trashedOwn = Objects.requireNonNull(StoredRows.byId(Models.get(DatabaseModel.class), ownId));
            assertThat(DatabaseInstances.isKept(ownEngine)).as("step 13 anchor: its engine kept").isTrue();
            DatabaseInstances.destroyFor(EngineHost.dedicated(trashedOwn), false);
            assertThat(List.of(daemon.exists(ownHandle), String.valueOf(daemon.volumeText(ownKept, "/own.conf")),
                    daemon.anonymousVolumes().isEmpty()))
                .as("step 13: THE ASSERTION, its container gone, the file carried into its kept volume, nothing"
                    + " anonymous left").containsExactly(false, "work_mem = 4MB\n", true);
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
            localBefore.restore();
            FakeHostVolumes.uninstall();
            FakeDockerDaemon.restore();
            daemon.close();
        }
    }

    /**
     * A shared server's connections: the number it starts with, what its page and read say of the running one, a
     * changed number that restarts nothing, the one alert before none is free, and an app that was refused one.
     */
    @Test
    void aDatabaseServerSaysAndTellsHowManyConnectionsAreHeld() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        HostFixtures.LocalHostState localBefore = HostFixtures.captureLocal();
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        try {
            daemon.install();
            daemon.installContainerKind();
            daemon.installDatabaseKind();
            FakeHostVolumes.install();
            HostFixtures.makeLocalPlaceable(16L * 1024);
            HostFixtures.giveLocalVolumeQuota();
            McpHttpSession admin = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                HohenheimMcpModule.SERVER_NAME)), URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");

            // 1. The number worked out: the engine's own up to 1 GiB, then rising by what a connection costs.
            ManagedDatabase.ConnectionRules postgres = ManagedDatabase.Engine.POSTGRES.connectionRules("postgres:17");
            ManagedDatabase.ConnectionRules mysql = ManagedDatabase.Engine.MYSQL.connectionRules("mysql:8.0");
            ManagedDatabase.ConnectionRules maria = ManagedDatabase.Engine.MYSQL.connectionRules("mariadb:10.11");
            assertThat(List.of(postgres.workedOut(256), postgres.workedOut(1024), postgres.workedOut(2048),
                    mysql.workedOut(1024), mysql.workedOut(2048), maria.workedOut(1024), maria.workedOut(2048)))
                .as("step 1: THE ASSERTION, never below the engine's own").containsExactly(100, 100, 270, 151, 355, 151,
                    224);
            assertThat(ManagedDatabase.Engine.MONGO.connectionRules("mongo:8.0")).as("step 1: MongoDB takes none")
                .isNull();

            // 2. A running server of 1 GiB starts with no number of its own, and with a quarter of its memory for its
            //    data; not asked yet, all of it is unknown.
            Row server = row(cleanup, Models.get(DatabaseEngineModel.class), Map.of(
                DatabaseEngineModel.NAME.getName(), PREFIX + "conn-server", DatabaseEngineModel.ENGINE.getName(),
                DatabaseModel.ENGINE_POSTGRES, DatabaseEngineModel.ROOT_USER.getName(), "postgres",
                DatabaseEngineModel.ROOT_PASSWORD.getName(), "rootpw", DatabaseEngineModel.HOST_ID.getName(),
                HostModel.localHostId(), DatabaseEngineModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            int serverId = server.get(DatabaseEngineModel.ID);
            cleanup.add(() -> Models.get(HostAlertLatchModel.class).find()
                .where(HostAlertLatchModel.SUBJECT.eq("database_connections:" + serverId)).delete());
            String handle = EngineHandles.plantEngine(serverId, PREFIX + "conn-server", DatabaseModel.ENGINE_POSTGRES,
                InstanceModel.STATUS_STOPPED);
            Row engine = DatabaseInstances.ownedBy(EngineHost.ofEngine(server));
            int engineInstance = engine.get(InstanceModel.ID);
            cleanup.add(() -> EngineHandles.unplantEngine(serverId, engine));
            new InstanceService().deploy(engineInstance);
            Row shop = row(cleanup, Models.get(DatabaseModel.class), Map.of(DatabaseModel.NAME.getName(),
                PREFIX + "conn-shop", DatabaseModel.ENGINE.getName(), DatabaseModel.ENGINE_POSTGRES,
                DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_SHARED,
                DatabaseModel.ENGINE_ID.getName(), serverId, DatabaseModel.DB_NAME.getName(), "connshop",
                DatabaseModel.DB_USER.getName(), "connshop", DatabaseModel.DB_PASSWORD.getName(), "shop-password-1",
                DatabaseModel.HOST_ID.getName(), HostModel.localHostId(),
                DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            Row shopApp = app(cleanup, PREFIX + "conn-shop-app", shop);
            String serverCode = McpCalls.code(DatabaseEngineModel.MODEL_ID, serverId, TenantConduits.operator());
            String page = "/admin/" + HohenheimSlugs.DATABASE_ENGINES + "/" + serverId + "/page/overview";
            List<String> quarter = List.of("-c", "shared_buffers=256MB", "-c", "effective_cache_size=768MB");
            assertThat(startCommand(engineInstance)).as("step 2: the engine keeps its own number of connections")
                .isEqualTo(quarter);
            assertThat(admin.call("read", Map.of("codes", List.of(serverCode))).text())
                .as("step 2: unknown is said to be unknown").contains("unknown how many are in use");
            assertThat(adminGet(page).body()).as("step 2: on its page too").contains("Unknown: the server has not");

            // 3. The minute's look: the running server's own answer, and the app that holds them by its name.
            List<String> asked = ManagedDatabase.Engine.POSTGRES.connectionsCommand("postgres");
            daemon.answerCommand(handle, asked, 0, "100 3 128\nconnshop 10\npostgres 1\n", "");
            EngineConnections.sweep();
            String looked = admin.call("read", Map.of("codes", List.of(serverCode))).text();
            assertThat(looked).as("step 3: THE ASSERTION")
                .contains("in use: 11 of the 97 apps may hold; the running server takes 100, of which 3 are kept for"
                    + " administrators").contains(PREFIX + "conn-shop-app (10)");
            assertThat(looked).as("step 3: what it keeps its data in now, and what its next restart gives it")
                .contains("128 MB of memory").contains("It is set to 256 MB, used once the server is restarted");
            assertThat(adminGet(page).body()).as("step 3: its page").contains("11 of the 97 apps may hold")
                .contains(PREFIX + "conn-shop-app").contains("10 in use").contains("128 MB of memory")
                .contains("It is set to 256 MB");

            // 4. A person sets 200: stored, told to wait and to be more than its memory carries; nothing is started,
            //    stopped or made anew (no operation claimed the server). A number it cannot start with is refused.
            Object fence = Models.get(InstanceModel.class).findById(engineInstance).get(InstanceModel.CLAIM_FENCE);
            McpHttpSession.Answer set = admin.call("database_server_set", Map.of("code", serverCode,
                "connection_limit", 200));
            assertThat(set.error()).as("step 4: " + set.text()).isFalse();
            assertThat(set.text()).as("step 4: what it says").contains("used once the server is restarted")
                .contains("at most 100 is advised");
            Row after = Models.get(InstanceModel.class).findById(engineInstance);
            assertThat(Arrays.<Object>asList(after.get(InstanceModel.CLAIM_FENCE), after.get(InstanceModel.STATUS),
                    Models.get(DatabaseEngineModel.class).findById(serverId).get(DatabaseEngineModel.STATUS)))
                .as("step 4: THE ASSERTION, nothing that runs was touched")
                .containsExactly(fence, InstanceModel.STATUS_RUNNING, DatabaseModel.STATUS_ACTIVE);
            assertThat(startCommand(engineInstance)).as("step 4: its next start").containsExactly("-c",
                "max_connections=200", "-c", "shared_buffers=256MB", "-c", "effective_cache_size=768MB");
            assertThat(adminGet(page).body()).as("step 4: its page says it waits")
                .contains("It is set to 200, used once the server is restarted").contains("Waits for a restart");
            McpHttpSession.Answer low = admin.call("database_server_set", Map.of("code", serverCode,
                "connection_limit", 3));
            assertThat(low.error()).as("step 4: " + low.text()).isTrue();
            assertThat(low.text()).as("step 4: refused in words").contains("takes 4 to 262");

            // 5. Restarted: what it answered before says nothing now; its new answer is the number set.
            assertThat(admin.call("power", Map.of("code", serverCode, "action", "restart")).error()).isFalse();
            assertThat(admin.call("read", Map.of("codes", List.of(serverCode))).text()).as("step 5: unknown again")
                .contains("unknown how many are in use");
            daemon.answerCommand(handle, asked, 0, "200 3 256\nconnshop 10\n", "");
            EngineConnections.sweep();
            assertThat(admin.call("read", Map.of("codes", List.of(serverCode))).text()).as("step 5: it waits no more")
                .contains("the running server takes 200").doesNotContain("used once the server is restarted");

            // 6. A new memory limit keeps the number a person set; taken off, it is worked out from that memory.
            DatabaseEngines.reserveRow(server, ResourceLimits.of(2048, null));
            assertThat(startCommand(engineInstance)).as("step 6: kept, and a quarter of the new memory")
                .containsExactly("-c", "max_connections=200", "-c", "shared_buffers=512MB", "-c",
                    "effective_cache_size=1536MB");
            Map<String, Object> off = new LinkedHashMap<>(Map.of("code", serverCode));
            off.put("connection_limit", null);
            McpHttpSession.Answer cleared = admin.call("database_server_set", off);
            assertThat(cleared.error()).as("step 6: " + cleared.text()).isFalse();
            assertThat(startCommand(engineInstance)).as("step 6: worked out of what the cache leaves").containsExactly(
                "-c", "max_connections=228", "-c", "shared_buffers=512MB", "-c", "effective_cache_size=1536MB");
            // 6b. A person overrules the quarter: stored, used from the next restart, and told when it is a lot; an
            //     amount no server starts with is refused.
            McpHttpSession.Answer large = admin.call("database_server_set", Map.of("code", serverCode, "cache_mb",
                1536));
            assertThat(large.error()).as("step 6b: " + large.text()).isFalse();
            assertThat(large.text()).as("step 6b: what it says").contains("used once the server is restarted")
                .contains("1.5 GB is more than half of its 2 GB of memory");
            assertThat(startCommand(engineInstance)).as("step 6b: THE ASSERTION").contains("shared_buffers=1536MB");
            assertThat(admin.call("database_server_set", Map.of("code", serverCode, "cache_mb", 0)).text())
                .as("step 6b: refused in words").contains("keeps 1 to 1");
            Map<String, Object> blank = new LinkedHashMap<>(Map.of("code", serverCode));
            blank.put("cache_mb", null);
            assertThat(admin.call("database_server_set", blank).error()).isFalse();
            assertThat(startCommand(engineInstance)).as("step 6b: a quarter again").contains("shared_buffers=512MB");

            // 6c. Each connection is a process of the server: more of them than a container may hold by itself give it
            //     a process limit of its own, and fewer take that away again.
            assertThat(startSpec(engineInstance).limits().processes()).as("step 6c: 228 fit").isNull();
            assertThat(admin.call("database_server_set", Map.of("code", serverCode, "connection_limit", 740)).error())
                .isFalse();
            assertThat(startSpec(engineInstance).limits().processes()).as("step 6c: THE ASSERTION").isEqualTo(804);
            assertThat(admin.call("database_server_set", off).error()).isFalse();
            assertThat(startSpec(engineInstance).limits().processes()).as("step 6c: 228 again").isNull();

            // 7. Short for four looks and roomy again, as in a deploy: nothing is told. Short for five, the last one
            //    a server that refuses even its administrator: told once, and on the dashboard until it has room.
            String title = "Database server " + PREFIX + "conn-server is running out of connections";
            long inbox = Models.get(NotificationInboxModel.class).find().count();
            looks(daemon, handle, asked, "200 3\nconnshop 180\n", 4);
            looks(daemon, handle, asked, "200 3\nconnshop 40\n", 1);
            looks(daemon, handle, asked, "200 3\nconnshop 180\n", 4);
            assertThat(Models.get(NotificationInboxModel.class).find().count()).as("step 7: a peak is not told")
                .isEqualTo(inbox);
            daemon.answerCommand(handle, asked, 2, "", "FATAL:  sorry, too many clients already");
            EngineConnections.sweep();
            long told = Models.get(NotificationInboxModel.class).find().count();
            assertThat(told).as("step 7: THE ASSERTION, five minutes are told").isGreaterThan(inbox);
            looks(daemon, handle, asked, "200 3\nconnshop 180\n", 6);
            assertThat(Models.get(NotificationInboxModel.class).find().count()).as("step 7: once").isEqualTo(told);
            assertThat(AttentionCollector.databases()).as("step 7: on the dashboard, with who holds most")
                .anySatisfy(item -> assertThat(List.of(say(item.title()), say(item.detail())))
                    .satisfies(words -> assertThat(words.get(0)).isEqualTo(title),
                        words -> assertThat(words.get(1)).contains("180 of the 197 connections")
                            .contains(PREFIX + "conn-shop-app (180)")));
            looks(daemon, handle, asked, "200 3\nconnshop 40\n", 5);
            assertThat(AttentionCollector.databases()).as("step 7: gone once it has room")
                .noneSatisfy(item -> assertThat(say(item.title())).isEqualTo(title));

            // 8. An app whose last lines say no connection was free is failed in those words, naming its database and
            //    what helps, never the server; a limit of one role is another matter, as are MySQL's words here.
            int appId = shopApp.get(InstanceModel.ID);
            String exited = say(DeployFailure.refusal(shopApp, new DeployFailure.Named(DeployFailure.EXITED,
                "ended", Map.of("exit", 1, "lines", "FATAL: sorry, too many clients already"))).all().getFirst()
                .message());
            assertThat(exited).as("step 8: THE ASSERTION, a start that was refused")
                .contains("The database server of " + PREFIX + "conn-shop had no free connection for the app")
                .contains("set more connections").contains("sorry, too many clients already")
                .doesNotContain(PREFIX + "conn-server");
            assertThat(say(InstanceConsoles.withLastLines(HohenheimMicrocopy.VIOLATIONS
                    .of("release_pre_deploy_failed").withArg("exit", 1), appId,
                    "FATAL: remaining connection slots are reserved for roles with the SUPERUSER attribute")))
                .as("step 8: a command before a deploy").contains("had no free connection for the app");
            assertThat(Arrays.asList(EngineConnections.refusedWords(appId, "too many connections for role \"x\""),
                EngineConnections.refusedWords(appId, "Too many connections"))).as("step 8: another matter")
                .containsOnlyNulls();
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
            localBefore.restore();
            FakeHostVolumes.uninstall();
            FakeDockerDaemon.restore();
            daemon.close();
        }
    }

    /** What the stored settings of a database server start its container with, null for its image's own command. */
    private static List<String> startCommand(int instanceId) {
        return startSpec(instanceId).command();
    }

    private static InstanceSpec startSpec(int instanceId) {
        return new DatabaseContainerKind().specFor(instanceId, InstanceModel.settingsOf(
            Models.get(InstanceModel.class).findById(instanceId)));
    }

    /** So many looks in a row at a server that answers so. */
    private static void looks(FakeDockerDaemon daemon, String handle, List<String> asked, String answer, int times) {
        daemon.answerCommand(handle, asked, 0, answer, "");
        for (int look = 0; look < times; look++) {
            EngineConnections.sweep();
        }
    }

    /** Removes an instance row its owner's tier made, trashed included, with its folder and variable rows. */
    private static void dropInstance(String source, Identifier ownerModel, int ownerId, int instanceId) {
        OwnedInstances.inScopeUnchecked(source, ownerModel, ownerId, () -> {
            HardDeletes.where(Models.get(InstanceVolumeModel.class), InstanceVolumeModel.INSTANCE_ID.eq(instanceId));
            HardDeletes.where(Models.get(InstanceVariableModel.class), InstanceVariableModel.INSTANCE_ID.eq(instanceId));
            HardDeletes.byId(Models.get(InstanceModel.class), instanceId);
        });
    }
    /** Where the postgres engine of a row naming no image keeps its data inside its container. */
    private static final String POSTGRES_DATA =
        ManagedDatabase.Engine.POSTGRES.dataPath(ManagedDatabase.Engine.POSTGRES.imageOf(null));

    /**
     * @return a database server's engine instance as an older Hohenheim left it: running, its data on the named volume
     *         {@code volume}, its declared folders removed with it
     */
    private static int legacyEngine(List<Runnable> cleanup, FakeDockerDaemon daemon, int serverId, String volume)
            throws Exception {
        int id = OwnedInstances.inScope(DatabaseInstances.SOURCE, DatabaseEngineModel.MODEL_ID, serverId, () -> {
            Row row = Models.get(InstanceModel.class).createEmptyRow();
            row.set(InstanceModel.NAME, "dbengine-" + PREFIX + "power-legacy");
            row.set(InstanceModel.KIND, DatabaseContainerKind.ID.toString());
            row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            row.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
            row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("engine", "postgres", "ephemeral", false,
                DatabaseContainerKind.LEGACY_DATA_VOLUME, volume)));
            Models.get(InstanceModel.class).save(row);
            return row.get(InstanceModel.ID);
        });
        daemon.seedVolume(volume, OwnerLabels.of(InstanceModel.MODEL_ID, id));
        cleanup.add(() -> OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseEngineModel.MODEL_ID,
            serverId, () -> {
                Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(id)).delete();
                HardDeletes.byId(Models.get(InstanceModel.class), id);
            }));
        return id;
    }

    private static AttentionItem rootOf(List<AttentionItem> items, int databaseId) {
        return items.stream().filter(item -> AttentionSubject.database(databaseId).equals(item.about()))
            .findFirst().orElse(null);
    }

    /** A stopped docker app using this database. */
    private static Row app(List<Runnable> cleanup, String name, Row database) {
        Row app = row(cleanup, Models.get(InstanceModel.class), Map.of(InstanceModel.NAME.getName(), name,
            InstanceModel.KIND.getName(), "hohenheim:docker_container",
            InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image", "alpine")),
            InstanceModel.STATUS.getName(), InstanceModel.STATUS_STOPPED,
            InstanceModel.HOST_ID.getName(), HostModel.localHostId()));
        row(cleanup, Models.get(InstanceDatabaseModel.class), Map.of(
            InstanceDatabaseModel.INSTANCE_ID.getName(), app.get(InstanceModel.ID),
            InstanceDatabaseModel.DATABASE_ID.getName(), database.get(DatabaseModel.ID),
            InstanceDatabaseModel.ENV_PREFIX.getName(), "DB"));
        return app;
    }

    /** The engine instance serving a dedicated database, planted with no daemon. */
    private static void plantEngine(List<Runnable> cleanup, Row database, String status) {
        EngineHandles.plant(database.get(DatabaseModel.ID), String.valueOf((Object) database.get(DatabaseModel.NAME)),
            "mysql", status);
        Row planted = DatabaseInstances.owned(database.get(DatabaseModel.ID));
        // A generated row is only removed in its owner's scope (GeneratedRows), as its owner's own teardown does.
        cleanup.add(() -> OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID,
            database.get(DatabaseModel.ID), () -> HardDeletes.row(Models.get(InstanceModel.class), planted)));
    }

    /** What the status reconciler would have stamped, written the way it writes (hook-free). */
    private static void engineStatus(Row engineInstance, String status) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(engineInstance.get(InstanceModel.ID)))
            .assign(InstanceModel.STATUS, status)
            .bypassBehaviours()
            .updateAll();
    }

    private static Row database(List<Runnable> cleanup, String name, boolean ephemeral) {
        return row(cleanup, Models.get(DatabaseModel.class), Map.of(DatabaseModel.NAME.getName(), PREFIX + name,
            DatabaseModel.ENGINE.getName(), "mysql", DatabaseModel.PLACEMENT.getName(),
            DatabaseModel.PLACEMENT_DEDICATED,
            DatabaseModel.DB_NAME.getName(), name + "db", DatabaseModel.DB_USER.getName(), name + "user",
            DatabaseModel.DB_PASSWORD.getName(), name + "-secret-password",
            DatabaseModel.EPHEMERAL.getName(), ephemeral, DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
    }

    /** An app of the operator's keeping a folder (so it owes a backup), with no backup storage of its own. */
    private static Row app(List<Runnable> cleanup, String name) {
        Row app = row(cleanup, Models.get(InstanceModel.class), Map.of(InstanceModel.NAME.getName(), PREFIX + name,
            InstanceModel.KIND.getName(), "hohenheim:docker_container",
            InstanceModel.SETTINGS.getName(), Map.of("image", "alpine", "tag", "latest"),
            InstanceModel.STATUS.getName(), InstanceModel.STATUS_CREATED));
        row(cleanup, Models.get(InstanceVolumeModel.class), Map.of(
            InstanceVolumeModel.INSTANCE_ID.getName(), app.get(InstanceModel.ID),
            InstanceVolumeModel.NAME.getName(), "data", InstanceVolumeModel.CONTAINER_PATH.getName(), "/data"));
        return app;
    }

    /** @return the ended run of a power button of the server's page, pressed as the operator */
    private static OperationRun pagePower(Operation<Row, Void, Void> verb, int serverId, String step) {
        AccessContext operator = TenantConduits.operator();
        return RunWaits.ended(RunWaits.runOf(OperationPipeline.invoke(OperationRequest.of(verb,
                CmsPlacementSurface.ADMIN_ACTION).caller(operator)
            .subjects(List.of(Models.get(DatabaseEngineModel.class).findById(serverId))))), operator, step);
    }

    private static Row row(List<Runnable> cleanup, Model model, Map<String, Object> values) {
        Row row = model.createEmptyRow();
        values.forEach(row::set);
        model.save(row);
        cleanup.add(() -> HardDeletes.row(model, row));
        return row;
    }

    /** A complete stored dump of {@code database} taken at {@code at}, as the dump lane records one. */
    private static Row dump(Row database, long bytes, Instant at) {
        Model dumps = Models.get(DatabaseDumpModel.class);
        Row dump = dumps.createEmptyRow();
        dump.set(DatabaseDumpModel.DATABASE_ID, database.get(DatabaseModel.ID));
        dump.set(DatabaseDumpModel.DATABASE_NAME, database.get(DatabaseModel.NAME));
        dump.set(DatabaseDumpModel.ENGINE, database.get(DatabaseModel.ENGINE));
        dump.set(DatabaseDumpModel.STATUS, BackupStatus.COMPLETE.key());
        dump.set(DatabaseDumpModel.REMOTE_KEY, "planted/" + at.toEpochMilli() + ".sql.hdb");
        dump.set(DatabaseDumpModel.SIZE_BYTES, bytes);
        dumps.save(dump);
        stamp(dump, at);
        dump.set(DatabaseDumpModel.CREATED_AT, at);
        return dump;
    }

    /** The moment a dump was taken, written hook-free (the save stamps its own). */
    private static void stamp(Row dump, Instant at) {
        Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.eq(dump.get(DatabaseDumpModel.ID)))
            .assign(DatabaseDumpModel.CREATED_AT, at)
            .bypassBehaviours()
            .updateAll();
    }

    private static void deleteDump(Row dump) {
        Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.eq(dump.get(DatabaseDumpModel.ID)))
            .delete();
    }
}
