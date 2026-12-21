package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.InstanceDatabaseNetworks;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler.Verdict;
import be.elevenways.hohenheim.server.instance.InstancePurges;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A database container REPLACED by a lane outside the database tier (the reconciler's crash restart, an operator
 * restart) rejoins the link network of every workload attached to the databases it serves; an attachment of an app in
 * the trash is never retried, and one never outlives its app's record.
 *
 * AIDEV-NOTE: the defect this exists for (Robbedoes, 2026-10-30): the shared Mongo engine died, the reconciler
 * redeployed it through the generic instance deploy, and the fresh container sat on its own network only. Only
 * DatabaseEngines' own lanes rejoined the link networks, so six apps failed to resolve the engine for 8 hours. The
 * fake daemon drops a recreated container from every link network, as a real daemon does, which is what makes a
 * missing rejoin visible here; the kernel policy of those networks remains the live lane's to prove.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class DatabaseLinkRejoinTest {

    /** Bounded wait: the crash restart runs on its own thread. */
    private static final Duration WAIT = Duration.ofSeconds(10);

    private static final String PREFIX = "rejoin-";

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;
    private static FakeDockerDaemon daemon;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        daemon = new FakeDockerDaemon();
        daemon.install();
        daemon.installContainerKind();
        daemon.installDatabaseKind();
        // The shared engine keeps its data in a Hohenheim folder: the host's volumes can quota, on hermetic storage.
        FakeHostVolumes.install();
        Db.run(datasource, () -> {
            HostFixtures.admitLocal();
            HostFixtures.makeLocalPlaceable(16L * 1024);
            HostFixtures.giveLocalVolumeQuota();
        });
    }

    @AfterAll
    static void tearDown() {
        FakeDockerDaemon.restore();
        FakeHostVolumes.uninstall();
        if (daemon != null) {
            daemon.close();
            daemon = null;
        }
    }

    @Test
    void aReplacedSharedEngineRejoinsEveryAttachedWorkloadsLinkNetwork() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();

            // 1. A shared mongo engine, its container deployed through the instance contract.
            Row engine = save(Models.get(DatabaseEngineModel.class), Map.of(
                DatabaseEngineModel.NAME.getName(), PREFIX + "mongo",
                DatabaseEngineModel.ENGINE.getName(), ManagedDatabase.Engine.MONGO.token(),
                DatabaseEngineModel.ROOT_USER.getName(), "root",
                DatabaseEngineModel.ROOT_PASSWORD.getName(), "root-secret-password-1",
                DatabaseEngineModel.HOST_ID.getName(), HostModel.localHostId(),
                DatabaseEngineModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            int engineId = engine.get(DatabaseEngineModel.ID);
            String engineHandle = EngineHandles.plantEngine(engineId, PREFIX + "mongo",
                ManagedDatabase.Engine.MONGO.token(), InstanceModel.STATUS_RUNNING);
            int engineInstance = DatabaseInstances.ownedBy(EngineHost.ofEngine(engine)).get(InstanceModel.ID);
            service.deploy(engineInstance);
            assertThat(daemon.isRunning(engineHandle)).as("step 1: the engine runs").isTrue();

            // 2. A logical database on it, attached to a plain workload that deploys: the workload's link network
            //    holds exactly the workload and the engine.
            Row database = save(Models.get(DatabaseModel.class), Map.of(
                DatabaseModel.NAME.getName(), PREFIX + "shop",
                DatabaseModel.ENGINE.getName(), ManagedDatabase.Engine.MONGO.token(),
                DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_SHARED,
                DatabaseModel.ENGINE_ID.getName(), engineId,
                DatabaseModel.DB_NAME.getName(), "shopdb", DatabaseModel.DB_USER.getName(), "shopuser",
                DatabaseModel.DB_PASSWORD.getName(), "shop-secret-password-1",
                DatabaseModel.HOST_ID.getName(), HostModel.localHostId(),
                DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
            int databaseId = database.get(DatabaseModel.ID);
            assertThat(DatabaseInstances.servedBy(Models.get(InstanceModel.class).findById(engineInstance)))
                .as("step 2: the engine instance serves the logical database")
                .containsExactly(databaseId);
            int appId = container(PREFIX + "app");
            save(Models.get(InstanceDatabaseModel.class), Map.of(
                InstanceDatabaseModel.INSTANCE_ID.getName(), appId,
                InstanceDatabaseModel.DATABASE_ID.getName(), databaseId,
                InstanceDatabaseModel.ENV_PREFIX.getName(), "DB"));
            service.deploy(appId);
            String appHandle = FakeDockerDaemon.handleOf(appId);
            Set<String> links = daemon.linkNetworksOf(appHandle);
            assertThat(links).as("step 2: the workload joined one link network").hasSize(1);
            String link = links.iterator().next();
            assertThat(daemon.linkMembersOf(link)).as("step 2: and the engine is its other member")
                .containsExactlyInAnyOrder(appHandle, engineHandle);

            // 3. THE INCIDENT: the engine dies with nobody watching, the reconciler corrects the record and its
            //    restart policy redeploys the engine through the generic instance deploy.
            int startsBefore = daemon.callCount("start:" + engineHandle);
            daemon.killWorkload(engineHandle);
            assertThat(new InstanceStatusReconciler().reconcile(engineInstance).verdict())
                .as("step 3: restart of the dead engine is due").isEqualTo(Verdict.DUE);
            Poll.until("step 3: the crash restart started the engine again", WAIT,
                () -> daemon.callCount("start:" + engineHandle) > startsBefore && daemon.isRunning(engineHandle));
            Poll.until("step 3: the crash restart settled", WAIT,
                () -> new InstanceStatusReconciler().reconcile(engineInstance).verdict() == Verdict.CONFIRMED);
            assertThat(daemon.linkMembersOf(link))
                .as("step 3: the restarted engine is back on the workload's link network")
                .containsExactlyInAnyOrder(appHandle, engineHandle);

            // 4. An operator restart replaces the container as well, and rejoins as well.
            int startsBeforeRestart = daemon.callCount("start:" + engineHandle);
            service.restart(engineInstance);
            assertThat(daemon.callCount("start:" + engineHandle))
                .as("step 4 anchor: the restart recreated and started the engine").isGreaterThan(startsBeforeRestart);
            assertThat(daemon.linkMembersOf(link))
                .as("step 4: the restarted engine is back on the workload's link network")
                .containsExactlyInAnyOrder(appHandle, engineHandle);

            // 5. The engine is dropped from the network outside any deploy lane: the repair sweep joins it again and
            //    says it did, and a sweep over healthy networks joins nothing.
            daemon.disconnectOutside(link, engineHandle);
            assertThat(daemon.linkMembersOf(link)).as("step 5 anchor: the engine is off the network")
                .containsExactly(appHandle);
            assertThat(InstanceDatabaseNetworks.repairAll().joined()).as("step 5: the sweep repaired one membership")
                .isEqualTo(1);
            assertThat(daemon.linkMembersOf(link)).as("step 5: the engine is back on the workload's link network")
                .containsExactlyInAnyOrder(appHandle, engineHandle);
            assertThat(InstanceDatabaseNetworks.repairAll().joined()).as("step 5: a healthy network needs no repair")
                .isZero();

            // 6. THE REBOOT (Robbedoes, 2026-11-16): every container is gone at once, and the app's crash restart
            //    runs while the engine's record still claims it runs. The app's deploy starts the engine first, so
            //    it is created with its database's connection variables instead of none.
            daemon.killWorkload(engineHandle);
            daemon.killWorkload(appHandle);
            assertThat(daemon.isRunning(engineHandle)).as("step 6 anchor: the engine is down").isFalse();
            int appStarts = daemon.callCount("start:" + appHandle);
            assertThat(new InstanceStatusReconciler().reconcile(appId).verdict())
                .as("step 6: the dead app is due before the engine").isEqualTo(Verdict.DUE);
            Poll.until("step 6: the crash restart started the app again", WAIT,
                () -> daemon.callCount("start:" + appHandle) > appStarts && daemon.isRunning(appHandle));
            assertThat(daemon.isRunning(engineHandle)).as("step 6: the app's deploy started its engine").isTrue();
            assertThat(daemon.envOf(appHandle)).as("step 6: the app was created with its database's URL")
                .containsKeys("DATABASE_URL", "DB_URL");
            assertThat(daemon.linkMembersOf(link)).as("step 6: and both sit on the link network again")
                .containsExactlyInAnyOrder(appHandle, engineHandle);

            // 6b. Death one was seen by the engine's sweep, deaths two and three by the app first.
            assertThat(HandlerSupport.awaitBackgroundIdle(WAIT)).as("step 6b: previous starts settled").isTrue();
            daemon.killWorkload(engineHandle);
            daemon.killWorkload(appHandle);
            int beforeLoop = daemon.callCount("start:" + engineHandle);
            assertThat(new InstanceStatusReconciler().reconcile(appId).verdict()).isEqualTo(Verdict.DUE);
            assertThat(HandlerSupport.awaitBackgroundIdle(WAIT)).as("step 6b: app's turn ended").isTrue();
            assertThat(daemon.isRunning(engineHandle)).as("step 6b: no indirect restart").isFalse();
            assertThat(InstanceModel.restartWithheldOf(Models.get(InstanceModel.class).findById(engineInstance)))
                .isEqualTo(HohenheimActivityAction.RestartWithheld.BY_CRASH_LOOP);
            assertThat(new InstanceStatusReconciler().reconcile(engineInstance).verdict()).isEqualTo(Verdict.OBSERVED);
            service.deploy(appId, DeployTrigger.SYSTEM);
            assertThat(daemon.callCount("start:" + engineHandle)).as("step 6b: neither path rearmed it")
                .isEqualTo(beforeLoop);

            // 6c. A deliberate start recovers it. A later automated deploy respects an explicit stop.
            service.start(engineInstance, DeployTrigger.MANUAL);
            assertThat(daemon.isRunning(engineHandle)).isTrue();
            service.stop(engineInstance);
            service.deploy(appId, DeployTrigger.SYSTEM);
            assertThat(daemon.isRunning(engineHandle)).isFalse();
            service.deploy(appId, DeployTrigger.MANUAL);
            assertThat(daemon.isRunning(engineHandle)).isTrue();

            // 6d. An explicit attempt fails. Neither another app deploy nor a sweep retries the engine.
            service.stop(engineInstance);
            daemon.failNextCreate(new IOException("engine creation refused"));
            service.deploy(appId, DeployTrigger.MANUAL);
            InstanceModel records = Models.get(InstanceModel.class);
            assertThat(InstanceModel.stoppageCauseOf(records.findById(engineInstance)))
                .isEqualTo(HohenheimActivityAction.WORKLOAD_START_FAILED);
            int failedStarts = daemon.callCount("start:" + engineHandle);
            service.deploy(appId, DeployTrigger.SYSTEM);
            service.deploy(appId, DeployTrigger.SYSTEM);
            assertThat(daemon.callCount("start:" + engineHandle)).isEqualTo(failedStarts);
            InstanceModel.withStoppage(records.find().where(InstanceModel.ID.eq(engineInstance))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_ERROR),
                HohenheimActivityAction.WORKLOAD_RESTART_REFUSED, "restart refused").bypassBehaviours().updateAll();
            service.deploy(appId, DeployTrigger.SYSTEM);
            assertThat(daemon.callCount("start:" + engineHandle)).as("step 6d: no app's deploy retries it")
                .isEqualTo(failedStarts);

            // 6e. A refused automatic restart is the sweep's own to try again, and the engine is back.
            assertThat(new InstanceStatusReconciler().sweep())
                .filteredOn(outcome -> outcome.instanceId() == engineInstance)
                .extracting(InstanceStatusReconciler.Outcome::verdict).containsExactly(Verdict.DUE);
            assertThat(HandlerSupport.awaitBackgroundIdle(WAIT)).isTrue();
            assertThat(daemon.callCount("start:" + engineHandle)).isEqualTo(failedStarts + 1);
            assertThat(daemon.isRunning(engineHandle)).isTrue();
            assertThat(InstanceModel.stoppageCauseOf(records.findById(engineInstance))).isNull();

            // 7. The app moves away to another server: its record is the leftover in the trash, its database still
            //    attached to it. The sweep neither rejoins it nor retries it, and leaves its attachment for its own
            //    delete (live, 2026-12-04: "could not rejoin ... instance_not_found" every five minutes).
            InstanceModel instances = Models.get(InstanceModel.class);
            instances.find().where(InstanceModel.ID.eq(appId)).assign(InstanceModel.MOVE_TO, "elsewhere").updateAll();
            InstanceModel.SOFT_DELETE.trash(instances.findById(appId));
            InstanceDatabaseNetworks.Repair afterMove = InstanceDatabaseNetworks.repairAll();
            assertThat(List.of(afterMove.joined(), afterMove.failed()))
                .as("step 7: nothing rejoined and nothing retried").containsExactly(0, 0);
            assertThat(Models.get(InstanceDatabaseModel.class).findByInstanceId(appId))
                .as("step 7: the leftover keeps its attachment").hasSize(1);

            // 8. Another app attached to the same database is deleted for good from the trash by the operator: its
            //    attachment goes with its record, and the database stays where step 7 left it, in the trash with the
            //    app that moved away.
            int otherId = container(PREFIX + "other");
            save(Models.get(InstanceDatabaseModel.class), Map.of(
                InstanceDatabaseModel.INSTANCE_ID.getName(), otherId,
                InstanceDatabaseModel.DATABASE_ID.getName(), databaseId,
                InstanceDatabaseModel.ENV_PREFIX.getName(), "OTHER"));
            Row other = InstanceModel.SOFT_DELETE.trash(instances.findById(otherId));
            OperationPipeline.invoke(OperationRequest.of(InstancePurges.PURGE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjects(List.of(other))).value();
            assertThat(List.of(Models.get(InstanceDatabaseModel.class).findByInstanceId(otherId).size(),
                    Models.get(DatabaseModel.class).find().withTrashed().noCache()
                        .where(DatabaseModel.ID.eq(databaseId)).first() != null))
                .as("step 8: no attachment names the purged app; the database stays, kept with the app that moved")
                .containsExactly(0, true);

            // 9. An attachment a purge before this one left behind, naming an app record that no longer exists: the
            //    sweep's first step removes it and says so once.
            Row stale = save(Models.get(InstanceDatabaseModel.class), Map.of(
                InstanceDatabaseModel.INSTANCE_ID.getName(), otherId,
                InstanceDatabaseModel.DATABASE_ID.getName(), databaseId,
                InstanceDatabaseModel.ENV_PREFIX.getName(), "STALE"));
            String said = "link " + stale.get(InstanceDatabaseModel.ID) + " (app " + otherId + ", database "
                + databaseId + ")";
            assertThat(InstanceDatabaseNetworks.repairAll().orphans()).as("step 9: the sweep removed it and said so")
                .contains(said);
            assertThat(Models.get(InstanceDatabaseModel.class).findById(stale.get(InstanceDatabaseModel.ID)))
                .as("step 9: it is gone").isNull();
            assertThat(InstanceDatabaseNetworks.repairAll().orphans()).as("step 9: and it is said once")
                .doesNotContain(said);
        });
    }

    /** A plain docker-container record with an ephemeral loopback publication. */
    private static int container(String name) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "fake/app");
        settings.put("tag", "v1");
        settings.put("container_port", 8080);
        Row instance = Models.get(InstanceModel.class).createEmptyRow();
        instance.set(InstanceModel.NAME, name);
        instance.set(InstanceModel.KIND, DockerContainerKind.ID.toString());
        instance.set(InstanceModel.HOST_ID, HostModel.localHostId());
        instance.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(instance);
        return instance.get(InstanceModel.ID);
    }

    private static Row save(Model model, Map<String, Object> values) {
        Row row = model.createEmptyRow();
        values.forEach(row::set);
        model.save(row);
        return row;
    }
}
