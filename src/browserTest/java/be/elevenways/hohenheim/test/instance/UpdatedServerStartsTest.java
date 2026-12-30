package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.RestoreWaits;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.StandInShells;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server with all its data takes a newer Hohenheim: every app on it starts as before, whatever its rows say of its
 * folders, since holding an app for its data is only for data that went.
 *
 * AIDEV-NOTE: the rows are written as the versions before wrote them: one of before 2026-12-02 carries the stamp M015
 * gave its folders, the moment its row was made; one made since carries a stamp for a plain container alone, and an
 * application, a database server, a workspace or a guest none.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class UpdatedServerStartsTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String PREFIX = "updated-";
    private static final Instant BEFORE = Instant.parse("2026-11-10T09:00:00Z");
    private static final Instant SINCE = Instant.parse("2026-12-10T09:00:00Z");
    private static final Instant LAST_NIGHT = Instant.parse("2026-12-29T22:00:00Z");

    private static FakeApps apps;
    private static StandInShells shells;
    private static int docker;
    private static int incus;

    private FakeHostVolumes storage;

    @BeforeAll
    static void setUp() throws Exception {
        apps = FakeApps.install(APP.database());
        apps.daemon().installContainerKind();
        apps.daemon().installDatabaseKind();
        FakeNativeDaemons.register();
        for (InstanceKindHandler real : List.of(new WorkspaceKind(), new SystemContainerKind(), new VmKind())) {
            InstanceKinds.replace(new OnFakeGuests(real));
        }
        HostShell numbers = new HostShell() {
            @Override
            public HostShell.Result run(String script, long timeoutSeconds) {
                return new HostShell.Result(0, "root:1000000:1000000000");
            }

            @Override
            public boolean elevated() {
                return false;
            }
        };
        HostShell.Shells real = HostShell.SHELLS.require();
        shells = StandInShells.install(server -> server != null && HostModel.RUNTIME_INCUS.equals(server.get(
            HostModel.RUNTIME)) ? numbers : real.of(server));
        Db.run(APP.database(), () -> {
            docker = HostFixtures.admittedDockerHost(PREFIX + "docker", 64 * 1024);
            incus = HostFixtures.admittedIncusHost(PREFIX + "incus");
            HostFixtures.giveVolumeQuota(docker);
            HostFixtures.giveVolumeQuota(incus);
        });
    }

    @AfterAll
    static void tearDown() {
        shells.restore();
        for (InstanceKindHandler real : List.of(new WorkspaceKind(), new SystemContainerKind(), new VmKind())) {
            InstanceKinds.replace(real);
        }
        apps.close();
    }

    /** Every test has a disk of its own, which no app of another one was ever on. */
    @BeforeEach
    void aDiskOfItsOwn() throws Exception {
        this.storage = FakeHostVolumes.install();
        Db.run(APP.database(), () -> {
            Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.HOST_ID.in(List.of(docker, incus)))
                .assign(InstanceModel.HOST_ID, null).updateAll();
            HostFixtures.newStorage(docker);
            HostFixtures.newStorage(incus);
        });
    }

    @AfterEach
    void noDisk() {
        FakeHostVolumes.uninstall();
        Db.run(APP.database(), () -> HardDeletes.where(Models.get(DiskPoolModel.class),
            DiskPoolModel.NAME.startsWith(PREFIX)));
    }

    static Stream<Arguments> kinds() {
        return Stream.of(
            Arguments.of("application", ApplicationKind.ID, Map.of()),
            Arguments.of("container app", DockerContainerKind.ID, Map.of("image", "alpine", "tag", "latest")),
            Arguments.of("database server", DatabaseContainerKind.ID, Map.of()),
            Arguments.of("workspace", WorkspaceKind.ID, Map.of()),
            Arguments.of("system container", SystemContainerKind.ID, Map.of("image", "debian/12")),
            Arguments.of("virtual machine", VmKind.ID, Map.of("image", "alpine/3.22")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void everyAppOfAServerWithItsDataStartsAfterTheUpdate(String name, Identifier kind, Map<String, Object> settings) {
        Db.run(APP.database(), () -> {
            try {
                this.startsAsBefore(name.replace(' ', '-'), kind, settings);
            } catch (IOException failed) {
                throw new IllegalStateException(failed);
            }
        });
    }

    private void startsAsBefore(String name, Identifier kind, Map<String, Object> settings) throws IOException {
        InstanceService service = new InstanceService();
        Row server = Models.get(HostModel.class).findById(hostOf(kind));

        // 1. As the version before left them: one app of before 2026-12-02 with files in its folder, one made since
        //    whose folder was always empty and never measured, with a second folder that is not kept and is gone; one
        //    that never ran and one whose only start failed, neither of which ever had a folder.
        int old = this.app(name + "-old", kind, settings, 0);
        int since = this.app(name + "-since", kind, settings, 1);
        int never = this.app(name + "-never", kind, settings, 2);
        int failed = this.app(name + "-failed", kind, settings, 3);
        for (int id : List.of(old, since)) {
            firstStart(id);
        }
        List<Path> folders = List.of(this.folderOf(old), this.folderOf(since));
        Files.writeString(folders.getFirst().resolve("kept.txt"), "its data");
        InstanceVolumes.declare(since, "cache", "/cache", null, false);
        Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(since))
            .where(InstanceVolumeModel.NAME.eq("cache")).assign(InstanceVolumeModel.KEPT, false).bypassBehaviours()
            .updateAll();
        List<Integer> workloads = List.of(workloadOf(old), workloadOf(since));
        workloads.forEach(service::stop);
        written(old, BEFORE, BEFORE, LAST_NIGHT);
        written(since, SINCE, DockerContainerKind.ID.equals(kind) ? SINCE.plusSeconds(4) : null, null);
        written(never, SINCE, null, null);
        written(failed, SINCE, null, null);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(workloads))
            .assign(InstanceModel.STARTED_AT, LAST_NIGHT).assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING)
            .updateAll();
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(failed))
            .assign(InstanceModel.STARTED_AT, null).assign(InstanceModel.STATUS, InstanceModel.STATUS_ERROR).updateAll();
        assertThat(List.of(Files.exists(this.folderOf(never)), Files.exists(this.folderOf(failed))))
            .as("step 1 anchor: two never had a folder").containsExactly(false, false);

        // 2. The machine starts with the new version, before anything looked at its disk: what ran is brought back, the
        //    app that never ran is given its first start and the failed one is started again.
        workloads.forEach(service::bringUp);
        firstStart(never);
        firstStart(failed);
        this.allRun("step 2", server, List.of(old, since, never, failed));

        // 3. The disk is known from the first look on, and each stops, starts, is restarted and is deployed as before.
        AreaData.watch();
        assertThat((String) Models.get(StorageAreaModel.class).firstOf(hostOf(kind)).get(StorageAreaModel.DATA_IDENTITY))
            .as("step 3: known").isNotNull();
        for (int id : List.of(old, since, never, failed)) {
            int workload = workloadOf(id);
            service.stop(workload);
            service.start(workload, DeployTrigger.MANUAL);
            service.restart(workload);
            service.deploy(workload);
        }
        this.allRun("step 3", server, List.of(old, since, never, failed));

        // 4. The same on a pool of disks, whose place is never known by an identity.
        HostFixtures.newStorage(hostOf(kind));
        Row pool = Models.get(DiskPoolModel.class).createEmptyRow();
        pool.set(DiskPoolModel.SERVER_ID, hostOf(kind));
        pool.set(DiskPoolModel.NAME, PREFIX + "pool");
        pool.set(DiskPoolModel.MOUNT_POINT, StorageAreas.first(server).root());
        pool.set(DiskPoolModel.STATE, DiskPools.State.READY.token());
        pool.set(DiskPoolModel.PART_MIB, 256L);
        pool.set(DiskPoolModel.JOURNAL_MIB, 64L);
        Models.get(DiskPoolModel.class).save(pool);
        for (int id : List.of(old, since)) {
            service.stop(workloadOf(id));
            service.start(workloadOf(id), DeployTrigger.MANUAL);
        }
        this.allRun("step 4", server, List.of(old, since));
        assertThat(Files.readString(folders.getFirst().resolve("kept.txt"))).as("step 4: its files as they were")
            .isEqualTo("its data");
    }

    /**
     * An application that went to another server leaves its former releases where they ran, and its folders went with
     * it: they are no data that is missing there, so the next app on that server starts.
     */
    @Test
    void anAppThatWentToAnotherServerHoldsNoneWhereItWas() {
        Db.run(APP.database(), () -> {
            int gone = this.app("gone", ApplicationKind.ID, Map.of(), 0);
            firstStart(gone);
            new InstanceService().stop(workloadOf(gone));
            this.folderOf(gone).toFile().delete();
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(gone))
                .assign(InstanceModel.HOST_ID, HostModel.localHostId()).updateAll();
            int next = this.app("next", DockerContainerKind.ID, Map.of("image", "alpine", "tag", "latest"), 1);
            firstStart(next);
            this.allRun("the next app", Models.get(HostModel.class).findById(docker), List.of(next));
        });
    }

    private void allRun(String step, Row server, List<Integer> ids) {
        List<Boolean> running = new ArrayList<>();
        for (int id : ids) {
            running.add(new InstanceService().liveStatus(workloadOf(id)).running());
        }
        assertThat(running).as(step + ": THE ASSERTION, every app runs").hasSize(ids.size()).containsOnly(true);
        assertThat(List.of(AreaData.refusedAreas().containsKey((Integer) server.get(HostModel.ID)),
                RestoreWaits.waiting().isEmpty()))
            .as(step + ": THE ASSERTION, nothing is said to be missing and nothing waits").containsExactly(false, true);
    }

    /** @return an app of the kind with its folder declared and not made, as a template makes one */
    private int app(String name, Identifier kind, Map<String, Object> settings, int nth) {
        if (DatabaseContainerKind.ID.equals(kind)) {
            // One general server of each version stands on a server, so each is of its own.
            Row engine = DatabaseEngines.findOrCreateShared(docker, ManagedDatabase.Engine.POSTGRES,
                "postgres:" + (17 - nth));
            return Objects.requireNonNull(DatabaseInstances.ownedBy(EngineHost.ofEngine(engine)))
                .get(InstanceModel.ID);
        }
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, PREFIX + name);
        app.set(InstanceModel.KIND, kind.toString());
        app.set(InstanceModel.HOST_ID, hostOf(kind));
        app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(ApplicationKind.ID.equals(kind)
            ? FakeApps.settingsFor("v1") : settings));
        if (WorkspaceKind.ID.equals(kind)) {
            app.set(InstanceModel.RUNTIME_IMAGE_ID, runtimeImage());
        }
        Models.get(InstanceModel.class).save(app);
        InstanceVolumes.declare(app.get(InstanceModel.ID), "data", "/data", null, false);
        return app.get(InstanceModel.ID);
    }

    private static int runtimeImage() {
        Row image = Models.get(RuntimeImageModel.class).findByName(PREFIX + "image");
        if (image == null) {
            image = Models.get(RuntimeImageModel.class).createEmptyRow();
            image.set(RuntimeImageModel.NAME, PREFIX + "image");
            image.set(RuntimeImageModel.INCUS_IMAGE, "hohenheim/updated");
            image.set(RuntimeImageModel.BUILD_CONTEXT, "images/updated");
            image.set(RuntimeImageModel.DEFAULT_COMMAND, "sleep infinity");
            Models.get(RuntimeImageModel.class).save(image);
        }
        return image.get(RuntimeImageModel.ID);
    }

    /** Starts what never ran: an application by a release, any other by itself. */
    private static void firstStart(int id) {
        if (isApplication(id)) {
            ApplicationReleases.converge(id, Map.of());
        } else {
            new InstanceService().deploy(id, DeployTrigger.MANUAL);
        }
    }

    private static int workloadOf(int id) {
        return isApplication(id) ? ApplicationReleases.ownedServing(id).get(InstanceModel.ID) : id;
    }

    private static boolean isApplication(int id) {
        return ApplicationKind.ID.toString().equals(Models.get(InstanceModel.class).findById(id)
            .get(InstanceModel.KIND));
    }

    private static int hostOf(Identifier kind) {
        return List.of(WorkspaceKind.ID, SystemContainerKind.ID, VmKind.ID).contains(kind) ? incus : docker;
    }

    private Path folderOf(int id) {
        Row app = Models.get(InstanceModel.class).findById(id);
        String folder = DatabaseContainerKind.ID.toString().equals(app.get(InstanceModel.KIND))
            ? DatabaseContainerKind.DATA_FOLDER : "data";
        return this.storage.directoryOf(HostModel.nameOf(app.get(InstanceModel.HOST_ID)),
            InstanceVolumes.hostPathFor(id, folder));
    }

    /** Writes the moments of an app's folders as the version before recorded them. */
    private static void written(int id, Instant made, @Nullable Instant filled, @Nullable Instant measured) {
        Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(id))
            .assign(InstanceVolumeModel.CREATED_AT, made).assign(InstanceVolumeModel.FILLED_AT, filled)
            .assign(InstanceVolumeModel.OBSERVED_AT, measured).bypassBehaviours().updateAll();
    }

    /** A kind of the Incus runtime as it is, its folders made as on a server, its guests in memory. */
    private static final class OnFakeGuests extends ForwardingKindHandler {

        OnFakeGuests(@NonNull InstanceKindHandler real) {
            super(real);
        }

        @Override
        public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
            return new FakeNativeDaemons.FakeNativeKind().runtimeFor(serverName);
        }

        @Override
        public boolean prepareImage(int instanceId, @NonNull String serverName, @NonNull Map<String, Object> settings,
                                    @NonNull Consumer<Microcopy> said) {
            return false;
        }
    }
}
