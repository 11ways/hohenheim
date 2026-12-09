package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.WorkloadNetworks;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.OperatorIdentity;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An app that uses a real MongoDB moves to a real remote Docker host with its database and back: the documents written
 * on one side are read on the other through the same name, user and password, each move takes a backup of the
 * database first, a database busy with a dump refuses the move before the app stops, and a move failing half-way
 * leaves the app running on its old host with its old database and nothing on the other; the copies a move retires wait
 * in the trash there until their delete for good removes them with what their engine's image keeps.
 *
 * AIDEV-NOTE: the source is the controller's local Docker, the destination the live ssh lane's host (daystrom),
 * enrolled through the product's own ssh ceremony and declared a Docker host as WorkspaceDockerLiveTest does. The
 * database is ephemeral (tmpfs) so neither host keeps a data folder: what is proven is the copy, not the storage.
 * Each host isolates its workloads in its own kernel: the controller's in a private netns standing for it (its nft
 * needs a password here), the live host's through its ssh lane, so the app on the live host is judged where it runs.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs the local Docker daemon and a real remote Docker host
class AppMoveWithDatabasesLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Unique per live class: the authorized_keys sweep is keyed on this name. */
    private static final String HOST = "pxh-dbmove";

    /**
     * The engine image both hosts run.
     *
     * AIDEV-NOTE: 4.4, the last line without AVX: mongod 5.0 and later dies of SIGILL (exit 132) on daystrom's CPU,
     * found by this class's first live run on 2026-12-04. Its shell is the legacy {@code mongo}, not mongosh.
     */
    private static final String MONGO_IMAGE = "mongo:4.4";
    private static final Duration BOUND = Duration.ofSeconds(60);

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static PrivateNetns netns;
    private static Boolean savedNftables;
    private static HostShell shell;
    private static final List<String> pulledThere = new ArrayList<>();

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requireSshLane();
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(Path.of(DockerClient.DEFAULT_SOCKET)),
            "Docker socket not present");
        DockerClient local = new DockerClient();
        LiveLane.requireImage(local, MONGO_IMAGE);
        LiveLane.requireImage(local, TestImages.ALPINE);
        // The controller's kernel is the netns; the live host's own kernel takes its workloads' rules (enforcement on).
        netns = PrivateNetns.installEnforcingOnController();
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: the instance tier refuses to deploy unprotected");
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        datasource = APP.database();
        Db.run(datasource, () -> {
            HostFixtures.admitLocal();
            remote.enrol(HOST);
            remote.enrollSshLaneThroughProduct(HOST);
            Row host = Models.get(HostModel.class).findByName(HOST);
            host.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
            host.set(HostModel.MODE, HostModel.MODE_SSH);
            host.set(HostModel.INCUS_URL, null);
            Models.get(HostModel.class).save(host);
            remote.admitThroughProduct(HOST);
            shell = HostShell.forHost(Models.get(HostModel.class).findByName(HOST));
            // Only the images this class pulls there go again at teardown.
            for (String image : List.of(MONGO_IMAGE, TestImages.ALPINE)) {
                if (!shell.run("docker image inspect " + HostShell.quote(image) + " >/dev/null 2>&1").ok()) {
                    pulledThere.add(image);
                }
            }
        });
    }

    @AfterAll
    static void tearDown() {
        PrivateNetns.uninstall(netns);
        netns = null;
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        if (shell != null) {
            for (String image : pulledThere) {
                shell.run("docker rmi " + HostShell.quote(image) + " >/dev/null 2>&1; true", 120);
            }
        }
        if (remote != null) {
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        }
    }

    @Test
    void aMongoBackedAppMovesWithItsDatabaseToARemoteHostAndBack() {
        Db.run(datasource, () -> {
            try {
                journey();
            } catch (Exception failed) {
                throw new AssertionError(failed);
            }
        });
    }

    private static void journey() throws Exception {
        int local = HostModel.localHostId();
        int there = Models.get(HostModel.class).findByName(HOST).get(HostModel.ID);
        DatabaseService databases = new DatabaseService();
        InstanceService instances = new InstanceService();
        long stamp = System.nanoTime();
        String name = "pxhmongo" + stamp;
        String password = "pxh-pw-" + stamp;
        Integer app = null;
        try (DumpTargetFixture backups = DumpTargetFixture.install("pxh-dbmove-backups-" + stamp)) {
            // 1. A running app on the local host uses a real Mongo holding three documents; its network's forward
            //    chain is in the controller's kernel (the netns standing for it).
            databases.create(name, ManagedDatabase.Engine.MONGO, MONGO_IMAGE, "appuser", password, "appdb", true,
                HostService.LOCAL_HOST_NAME);
            int databaseId = Models.get(DatabaseModel.class).findByName(name).get(DatabaseModel.ID);
            mongo(local, databaseId, password,
                "db.getSiblingDB('appdb').things.insertMany([{ n: 1 }, { n: 2 }, { n: 3 }])");
            app = appRecord("pxh-app-" + stamp, local);
            attach(app, databaseId);
            instances.deploy(app);
            int appId = app;
            assertThat(statusOf(appId)).as("step 1: the app runs on the local host")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            String forward = forwardChainOf(appId);
            String here = netns.inHost("nft", "list", "chain", "inet", WorkloadNetworkPolicy.table(), forward).stdout();
            System.out.println("=== step 1: the controller's kernel\n" + here);
            assertThat(here.lines().map(String::strip).toList()).as("step 1: the app's forward chain, hooked, here")
                .contains("chain " + forward + " {", "type filter hook forward priority filter - 10; policy accept;");

            // 2. A dump holding the database's content lease refuses the move before the app stops.
            CountDownLatch holding = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CompletableFuture<Void> holder = new CompletableFuture<>();
            JobRunner.startVirtualThread(() -> ExecutionIdentity.runDetachedAsSystem(OperatorIdentity.PURPOSE,
                () -> Db.run(datasource, () -> {
                    try {
                        DatabaseContentLock.exclusive(databaseId, InstanceOperationLock.Contention.REFUSE, () -> {
                            holding.countDown();
                            Poll.until("the test lets the holder go", BOUND, () -> release.getCount() == 0);
                            return null;
                        });
                        holder.complete(null);
                    } catch (Throwable failure) {
                        holder.completeExceptionally(failure);
                    }
                })));
            assertThat(holding.await(BOUND.toMillis(), TimeUnit.MILLISECONDS))
                .as("step 2: the holder has the lease").isTrue();
            Throwable busy = catchThrowable(() -> new InstanceMigrations().migrateTo(appId, there));
            release.countDown();
            holder.get(BOUND.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(busy).as("step 2: the move is refused busy")
                .isInstanceOfSatisfying(DomainRefusal.class,
                    refusal -> assertThat(refusal.reason()).isEqualTo(HohenheimRefusalReason.DATABASE_BUSY));
            assertThat(statusOf(appId)).as("step 2: and the app was never stopped")
                .isEqualTo(InstanceModel.STATUS_RUNNING);

            // 3. A move failing after the app landed there rolls everything back: the app runs on the local host
            //    with its database there, holding its documents, and the copy made on the remote host is gone.
            InstanceMigrations failing = new InstanceMigrations(instances, step -> {
                if ("imported".equals(step)) {
                    throw new IllegalStateException("pxh: a failure after the app landed on the remote host");
                }
            });
            assertThat(catchThrowable(() -> failing.migrateTo(appId, there)))
                .as("step 3: the failure reaches the caller").isNotNull();
            assertThat(hostOf(appId)).as("step 3: the app stays on the local host")
                .isEqualTo(local);
            assertThat(statusOf(appId)).as("step 3: running again").isEqualTo(InstanceModel.STATUS_RUNNING);
            Row rolledBack = Models.get(DatabaseModel.class).findById(databaseId);
            assertThat((Object) rolledBack.get(DatabaseModel.HOST_ID)).as("step 3: the database stays local")
                .isEqualTo(local);
            assertThat((Object) rolledBack.get(DatabaseModel.MOVE_SERVER_ID)).as("step 3: its stamp is cleared")
                .isNull();
            assertThat(DatabaseInstances.ownedOn(EngineHost.dedicated(rolledBack).onServer(there)))
                .as("step 3: and the engine the move made on the remote host is gone").isNull();
            assertThat(mongo(local, databaseId, password, "db.getSiblingDB('appdb').things.countDocuments({})"))
                .as("step 3: the local database holds its three documents").isEqualTo("3");

            // 4. The move: a backup of the database is taken first (in its Backups tab), the app and its database land
            //    on the remote host; the documents are read there with the same user and password, and the local
            //    engine is retired.
            long backupsBefore = Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).count();
            new InstanceMigrations().migrateTo(appId, there);
            assertThat(Models.get(DatabaseDumpModel.class).find()
                    .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).count())
                .as("step 4: the move took a backup of the database first").isEqualTo(backupsBefore + 1);
            assertThat(hostOf(appId)).as("step 4: the app runs on the remote host")
                .isEqualTo(there);
            assertThat(statusOf(appId)).as("step 4: running").isEqualTo(InstanceModel.STATUS_RUNNING);
            Row moved = Models.get(DatabaseModel.class).findById(databaseId);
            assertThat(Arrays.asList((Object) moved.get(DatabaseModel.HOST_ID), moved.get(DatabaseModel.DB_NAME),
                    moved.get(DatabaseModel.DB_USER), moved.get(DatabaseModel.MOVE_SERVER_ID)))
                .as("step 4: the database names the remote host, its name and user kept, the stamp cleared")
                .containsExactly(there, "appdb", "appuser", null);
            String readThere = mongo(there, databaseId, password,
                "db.getSiblingDB('appdb').things.find({}, { _id: 0 }).sort({ n: 1 }).toArray()"
                    + ".map(d => d.n).join(',')");
            System.out.println("=== step 4: documents read on " + HOST + ": " + readThere);
            assertThat(readThere).as("step 4: the three documents are on the remote host").isEqualTo("1,2,3");
            assertThat(DatabaseInstances.ownedOn(EngineHost.dedicated(moved).onServer(local)))
                .as("step 4: the local engine was retired").isNull();
            //    THE ASSERTION of the isolation: the app's forward chain is in the live host's OWN kernel, read there
            //    through its ssh lane, where the app now runs.
            String kernel = remote.hostCommand("nft", "list", "chain", "inet", WorkloadNetworkPolicy.table(), forward);
            System.out.println("=== step 4: " + HOST + "'s kernel\n" + kernel);
            assertThat(kernel.lines().map(String::strip).toList())
                .as("step 4: the app's forward chain, hooked, in the live host's kernel")
                .contains("chain " + forward + " {", "type filter hook forward priority filter - 10; policy accept;");

            // 5. A document written there comes back with the app.
            mongo(there, databaseId, password, "db.getSiblingDB('appdb').things.insertOne({ n: 4 })");
            new InstanceMigrations().migrateTo(appId, local);
            Row back = Models.get(DatabaseModel.class).findById(databaseId);
            assertThat(List.of(hostOf(appId), (Object) back.get(DatabaseModel.HOST_ID)))
                .as("step 5: the app and its database are back on the local host").containsExactly(local, local);
            String readHere = mongo(local, databaseId, password,
                "db.getSiblingDB('appdb').things.find({}, { _id: 0 }).sort({ n: 1 }).toArray()"
                    + ".map(d => d.n).join(',')");
            System.out.println("=== step 5: documents read back on the local host: " + readHere);
            assertThat(readHere).as("step 5: with the document written there").isEqualTo("1,2,3,4");
            assertThat(DatabaseInstances.ownedOn(EngineHost.dedicated(back).onServer(there)))
                .as("step 5: and nothing of it is left on the remote host").isNull();

            // 6. The copies the moves retired there wait in its trash with what their engine's image keeps (a volume
            //    labelled their own); their delete for good through the Trash removes those volumes there too.
            List<Integer> retired = new ArrayList<>();
            for (Row engine : Models.get(InstanceModel.class).find().onlyTrashed().noCache()
                    .where(InstanceModel.GENERATED_FOR_MODEL.eq(DatabaseModel.MODEL_ID.toString()))
                    .where(InstanceModel.GENERATED_FOR_ID.eq(databaseId))
                    .where(InstanceModel.HOST_ID.eq(there)).all()) {
                retired.add(engine.get(InstanceModel.ID));
            }
            String kept = labelledVolumes(retired);
            System.out.println("=== step 6: the retired copies " + retired + " keep on " + HOST + ": " + kept);
            assertThat(kept).as("step 6: a retired copy keeps its image's volume there, labelled its own")
                .isNotBlank();
            HostFixtures.purgeTrash(there);
            assertThat(labelledVolumes(retired)).as("step 6: their delete for good removes it there").isBlank();
        } finally {
            cleanUp(databases, instances, app, name, there);
        }
    }

    /** Prints an expression evaluated in the database's engine on that server, as its own user, by the legacy shell. */
    private static String mongo(int serverId, int databaseId, String password, String eval) {
        try {
            String handle = DatabaseInstances.handleOf(databaseId);
            assertThat(handle).as("database %s has an engine", databaseId).isNotNull();
            DockerClient.ExecResult result = new HostService().clientFor(serverId).exec(handle, List.of(
                "mongo", "--username", "appuser", "--password", password, "--authenticationDatabase", "admin",
                "--quiet", "--eval", "print(" + eval + ")"));
            assertThat(result.exitCode()).withFailMessage("mongo failed: %s", result.stderr()).isZero();
            return result.stdout().trim();
        } catch (IOException failed) {
            throw new AssertionError("mongosh could not run on server " + serverId, failed);
        }
    }

    /** @return the names of the volumes on the remote host labelled as these engine instances' of this controller */
    private static String labelledVolumes(List<Integer> engines) {
        StringBuilder found = new StringBuilder();
        for (Integer engine : engines) {
            found.append(shell.run("docker volume ls -q --filter " + HostShell.quote("label=" + OwnerLabels.CONTROLLER
                + "=" + ControllerIdentity.token()) + " --filter " + HostShell.quote("label=" + OwnerLabels.MODEL + "="
                + InstanceModel.MODEL_ID) + " --filter " + HostShell.quote("label=" + OwnerLabels.ID + "=" + engine))
                .text().trim());
        }
        return found.toString();
    }

    /** @return the name of the forward chain of the app's own network, the same on every host */
    private static String forwardChainOf(int appId) {
        String network = WorkloadNetworks.networkName(ControllerScope.handle(ControllerScope.KIND_INSTANCE, appId));
        return WorkloadNetworkPolicy.forwardChain(WorkloadNetworkPolicy.chainKey(network));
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

    private static void attach(int instanceId, int databaseId) {
        Row row = Models.get(InstanceDatabaseModel.class).createEmptyRow();
        row.set(InstanceDatabaseModel.INSTANCE_ID, instanceId);
        row.set(InstanceDatabaseModel.DATABASE_ID, databaseId);
        row.set(InstanceDatabaseModel.ENV_PREFIX, "MONGO");
        Models.get(InstanceDatabaseModel.class).save(row);
    }

    private static Object hostOf(int instanceId) {
        return HostModel.canonicalHostId(Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.HOST_ID));
    }

    private static String statusOf(int instanceId) {
        return Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS);
    }

    private static void cleanUp(DatabaseService databases, InstanceService instances, Integer app, String name,
                                int there) {
        if (app != null) {
            try {
                instances.destroyWithData(app);
            } catch (RuntimeException alreadyGone) {
                System.out.println("=== cleanup: app " + app + " -> " + alreadyGone.getMessage());
            }
        }
        try {
            databases.destroy(name, true);
        } catch (IOException | RuntimeException alreadyGone) {
            System.out.println("=== cleanup: database " + name + " -> " + alreadyGone.getMessage());
        }
        // What the moves retired on the remote host waits in its trash: deleted for good, or its volumes stay there.
        try {
            HostFixtures.purgeTrash(there);
        } catch (RuntimeException kept) {
            System.out.println("=== cleanup: the trash of " + HOST + " -> " + kept.getMessage());
        }
    }
}
