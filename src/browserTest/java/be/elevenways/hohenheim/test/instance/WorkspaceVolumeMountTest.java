package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.cms.VolumeParts;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceExec;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.server.runtime.ExecSupport;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * What a workspace's DECLARED volumes actually mount, through the production deploy verb.
 *
 * AIDEV-NOTE: the defect, found 2026-08-23. {@code WorkspaceKind.specFor} hardcoded its
 * bind map to the single {@code home} entry while {@code prepareForDeploy} created, quota'd
 * and chowned EVERY declared volume and discarded the map it got back. An operator could
 * declare a volume on a workspace, watch the Volumes tab report its usage against the host
 * directory, and have the container write to its ephemeral rootfs at that path -- lost on
 * the next deploy, with the UI still showing a quota'd volume. The application tier never
 * had it: its releases carry {@code mountsFor}'s own result.
 *
 * The live halves ({@code WorkspaceDockerLiveTest}, {@code WorkspaceIncusLiveTest})
 * prove the same mounts against real daemons; neither half replaces the other.
 */
class WorkspaceVolumeMountTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String KIND = WorkspaceKind.ID.toString();
    private static final String DATA_PATH = "/srv/hoh-vol";

    private static SqlDatasource datasource;
    private static int hostId;
    private static FakeWorkspaceDaemon daemon;
    private static String savedDataPath;
    private static Integer savedUidBase;

    @BeforeAll
    static void setUp() throws Exception {
        BackupLaneFixture fixture = BackupLaneFixture.install(APP.database());
        datasource = fixture.datasource;
        hostId = fixture.hostId;
        savedDataPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        savedUidBase = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Storage.VOLUME_UID_BASE);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, DATA_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_UID_BASE, 200000);
        daemon = FakeWorkspaceDaemon.install();
    }

    @AfterAll
    static void tearDown() {
        FakeWorkspaceDaemon.uninstall();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, savedDataPath);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_UID_BASE,
            savedUidBase);
        BackupLaneFixture.uninstall();
    }

    /**
     * A volume declared on a workspace is mounted by the container it deploys, stays
     * mounted across a redeploy, and shows up as a root the Files tab can browse.
     */
    @Test
    void aDeclaredVolumeIsMountedByTheWorkloadAndBrowsableAndSurvivesARedeploy() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int id = workspace("ws-volume-mount");
            String home = DATA_PATH + "/volumes/" + id + "/home";
            String data = DATA_PATH + "/volumes/" + id + "/data";

            // 1. The operator declares a second volume, exactly as the Volumes tab does:
            //    a name, a container path and a quota. Nothing else is configured.
            InstanceVolumes.declare(id, "data", "/data", 256L * 1024L * 1024L, false);

            // 2. THE DEFECT. Deploying used to hand the daemon a bind map with the home
            //    entry and nothing else, so /data inside the container was ephemeral
            //    rootfs while the tab reported a quota'd host directory behind it.
            service.deploy(id, DeployTrigger.MANUAL);
            assertThat(daemon.lastCreated().binds())
                .as("step 2: the container mounts the declared data volume beside its home")
                .containsEntry(data, "/data")
                .containsEntry(home, WorkspaceKind.HOME_PATH)
                .hasSize(2);

            // 3. The host preparation that CREATES, quotas and chowns those directories
            //    runs before the container that binds them: a bind whose source is missing
            //    is created root-owned by the daemon, which the workspace cannot write to.
            assertThat(daemon.events)
                .as("step 3: every create is preceded by the host preparation")
                .containsSubsequence("prepare:" + id, "create:" + handleOf(id));

            // 4. And the Files tab follows with nothing wired at its call site: its roots
            //    are the spec's mounts, so the new volume is browsable the moment it is
            //    mounted.
            assertThat(new InstanceFiles(service).volumeRoots(FileRoot.app(id)))
                .as("step 4: both mounts are file-browser roots")
                .contains("/data", WorkspaceKind.HOME_PATH);

            // 5. A REDEPLOY keeps both. The home volume is a real declared row by now
            //    (prepareForDeploy declares it on the first deploy), which is the case in
            //    which the kind's guaranteed home entry could have become a second mount.
            WorkspaceKind.ensureHomeDeclared(id, Map.of());
            assertThat(InstanceVolumes.declaredFor(id))
                .as("step 5: two declarations now, home included")
                .hasSize(2);
            service.deploy(id, DeployTrigger.MANUAL);
            assertThat(daemon.lastCreated().binds())
                .as("step 5: the redeployed container mounts the same two directories")
                .containsExactlyInAnyOrderEntriesOf(
                    Map.of(home, WorkspaceKind.HOME_PATH, data, "/data"));
            assertThat(daemon.events)
                .as("step 5: and the redeploy re-prepared the host before recreating it,"
                    + " so a directory removed between deploys is back before the bind")
                .containsSubsequence("prepare:" + id, "create:" + handleOf(id),
                    "prepare:" + id, "create:" + handleOf(id));

            // 6. The INCUS lane comes free because it derives its disk devices from the
            //    same spec.binds(). The spec asserted above is fed to the real driver over
            //    a fake daemon: two disk devices, each with its own host source and path.
            assertThat(incusDisksOf(daemon.lastCreated()))
                .as("step 6: the Incus driver mounts both directories as disk devices")
                .containsEntry(data, "/data")
                .containsEntry(home, WorkspaceKind.HOME_PATH);

            // 7. FALSIFIED: a workspace that declares nothing extra still mounts exactly
            //    its home, so step 2 is the declaration reaching the daemon and not a
            //    driver that mounts whatever it finds.
            int bare = workspace("ws-volume-bare");
            service.deploy(bare, DeployTrigger.MANUAL);
            assertThat(daemon.lastCreated().binds())
                .as("step 7: an undeclared workspace mounts its home and nothing else")
                .containsExactly(Map.entry(DATA_PATH + "/volumes/" + bare + "/home",
                    WorkspaceKind.HOME_PATH));
        });
    }

    /**
     * A command run from the Console tab starts in the workspace's home and sees it as HOME, as the workspace's own
     * user: it ran in / with an empty HOME, so ~ never reached the files the workspace keeps. Each run is audited before
     * it starts and again with how it ended, so a run that timed out is on the record too.
     */
    @Test
    void aCommandRunsInTheWorkspaceHomeAsItsUser() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int id = workspace("ws-exec-home");
            service.deploy(id, DeployTrigger.MANUAL);
            try {
                daemon.start(handleOf(id));
            } catch (IOException unreachable) {
                throw new UncheckedIOException(unreachable);
            }

            // 1. The command runs, and the workload runs as the workspace's own uid.
            InstanceExec.Run run = new InstanceExec(service).run(id, "pwd");
            assertThat(run.exitCode()).as("step 1: the command ran").isZero();
            assertThat(daemon.lastCreated().runUser()).as("step 1: the workload runs as the workspace's uid")
                .isNotNull();

            // 2. It starts in the home and sees it as HOME.
            ExecSupport.ExecOptions options = daemon.execOptions.get(daemon.execOptions.size() - 1);
            assertThat(options.workdir()).as("step 2: the command starts in the workspace home")
                .isEqualTo(WorkspaceKind.HOME_PATH);
            assertThat(options.env()).as("step 2: and HOME names that home")
                .containsEntry("HOME", WorkspaceKind.HOME_PATH);

            // 3. The run is on the record before it ran and with how it ended.
            assertThat(execTrail(id)).as("step 3: the attempt, then its ending")
                .containsExactly("exec pwd", "exec_ended pwd ok");

            // 4. A command that exits non-zero ends as failed.
            daemon.buildExitCode = 3;
            try {
                assertThat(new InstanceExec(service).run(id, "false").exitCode()).as("step 4: it exited 3")
                    .isEqualTo(3);
            } finally {
                daemon.buildExitCode = 0;
            }
            assertThat(execTrail(id)).as("step 4: a non-zero exit ends as failed").endsWith("exec false",
                "exec_ended false failed");

            // 5. A run the deadline ended is refused, and still recorded: its attempt and that it timed out.
            daemon.nextExecFailure = new SocketTimeoutException("Docker exec of 'sleep 600' did not finish");
            assertThat(catchThrowable(() -> new InstanceExec(service).run(id, "sleep 600")))
                .as("step 5: the timed-out run is refused").isInstanceOf(Violations.class);
            assertThat(execTrail(id)).as("step 5: the attempt and its timeout are both on the record")
                .endsWith("exec sleep 600", "exec_ended sleep 600 timed_out");
        });
    }

    /**
     * Two volumes at one container path refuse BY NAME, rather than handing the daemon two
     * directories for one path.
     */
    @Test
    void twoVolumesDeclaringOneContainerPathRefuseByName() {
        Db.run(datasource, () -> {
            int id = workspace("ws-volume-clash");

            // 1. Two declarations, one path. Harmless while the second was never mounted;
            //    a broken container now that every declaration reaches the spec.
            InstanceVolumes.declare(id, "data", "/data", null, false);
            InstanceVolumes.declare(id, "cache", "/data", null, false);

            Throwable refused = catchThrowable(() ->
                InstanceKinds.getHandler(KIND).specFor(id, Map.of()));
            assertThat(refused)
                .as("step 1: the derivation refuses the collision")
                .isInstanceOf(Violations.class)
                .as("step 1: naming the path and BOTH volumes, so it is actionable")
                .hasMessageContaining("volume_container_path_conflict");
            assertThat(String.valueOf(refused.getMessage()))
                .as("step 1: the offending volumes are named")
                .contains("data")
                .contains("cache");

            // 2. And the workspace's own home is not a special case: a declaration that
            //    claims HOME_PATH collides with the mount the kind guarantees.
            int shadowed = workspace("ws-volume-shadow");
            InstanceVolumes.declare(shadowed, "shadow", WorkspaceKind.HOME_PATH, null, false);
            assertThat(catchThrowable(() ->
                    InstanceKinds.getHandler(KIND).specFor(shadowed, Map.of())))
                .as("step 2: a volume claiming the home path refuses as well")
                .isInstanceOf(Violations.class)
                .hasMessageContaining("volume_container_path_conflict");

            // 3. FALSIFIED: re-declare the clashing volume at a path of its own and the
            //    same three mounts derive, so the refusal is about the collision and not
            //    about declaring more than one volume.
            InstanceVolumes.declare(id, "cache", "/cache", null, false);
            assertThat(InstanceKinds.getHandler(KIND).specFor(id, Map.of()).binds())
                .as("step 3: three distinct paths mount three directories")
                .hasSize(3);
        });
    }

    /**
     * A system container and a virtual machine take Hohenheim folders the way a container app does: their declared
     * volumes are disk devices of the machine, written at its create and again at every converge, so a folder declared
     * after the machine was made appears in it; a guest without the agent that mounts them is refused one in words,
     * and a machine's own disk is one line beside its folders.
     */
    @Test
    void aSystemContainerAndAVirtualMachineMountTheirDeclaredFoldersLikeAContainerApp() {
        Db.run(datasource, () -> {
            // 1. A system container declaring a folder: its spec binds it, and the Incus driver makes it a disk device
            //    of the container, never shifted (the controller gives the folder to the uid its root maps to).
            Map<String, Object> lxcSettings = Map.of("image", "debian/12");
            int lxc = machine("lxc-folders", SystemContainerKind.ID.toString(), lxcSettings);
            InstanceVolumes.declare(lxc, "data", "/srv/data", null, false);
            String data = DATA_PATH + "/volumes/" + lxc + "/data";
            InstanceKindHandler lxcKind = InstanceKinds.getHandler(SystemContainerKind.ID.toString());
            InstanceSpec lxcSpec = lxcKind.specFor(lxc, lxcSettings);
            assertThat(lxcSpec.binds()).as("step 1: the container's spec binds its declared folder")
                .containsExactly(Map.entry(data, "/srv/data"));
            FakeIncusTransport incus = new FakeIncusTransport();
            IncusInstanceRuntime containers = new IncusInstanceRuntime(new IncusClient(incus), Egress.OPEN,
                IncusWorkloadType.CONTAINER, null);
            createOn(containers, lxcSpec);
            assertThat(foldersOf(incus, lxcSpec.handle())).as("step 1: a disk device of the container")
                .containsExactly(Map.entry(data, "/srv/data"));
            assertThat(String.valueOf(incus.lastCreateBody.get("devices")))
                .as("step 1: never shifted, which an inert kernel feature would leave unwritable").doesNotContain("shift");

            // 2. A folder declared after the machine was made: its next deploy's converge writes it as a device too.
            InstanceVolumes.declare(lxc, "logs", "/var/log/app", null, false);
            createOn(containers, lxcKind.specFor(lxc, lxcSettings));
            assertThat(foldersOf(incus, lxcSpec.handle())).as("step 2: THE ASSERTION, both folders are devices now")
                .containsEntry(data, "/srv/data")
                .containsEntry(DATA_PATH + "/volumes/" + lxc + "/logs", "/var/log/app")
                .hasSize(2);

            // 3. A virtual machine declaring a folder: the same declaration, the same device, which its guest agent
            //    mounts at the path.
            Map<String, Object> vmSettings = Map.of("image", "alpine/3.22");
            int vm = machine("vm-folders", VmKind.ID.toString(), vmSettings);
            InstanceVolumes.declare(vm, "data", "/srv/data", null, false);
            InstanceSpec vmSpec = InstanceKinds.getHandler(VmKind.ID.toString()).specFor(vm, vmSettings);
            FakeIncusTransport vms = new FakeIncusTransport();
            createOn(new IncusInstanceRuntime(new IncusClient(vms), Egress.OPEN, IncusWorkloadType.VIRTUAL_MACHINE,
                null), vmSpec);
            assertThat(foldersOf(vms, vmSpec.handle())).as("step 3: a shared directory of the guest")
                .containsExactly(Map.entry(DATA_PATH + "/volumes/" + vm + "/data", "/srv/data"));

            // 4. A guest without the agent mounts no folder: it is refused one in words before one is offered, and a
            //    folder its template declared refuses its deploy, never a folder that silently never appears.
            Map<String, Object> agentless = Map.of("image", "alpine/3.22", "guest_agent", false);
            int bare = machine("vm-agentless", VmKind.ID.toString(), agentless);
            Row bareRow = Models.get(InstanceModel.class).findById(bare);
            assertThat(MicrocopyText.say(Objects.requireNonNull(new VmKind().foldersRefusal(bareRow))))
                .as("step 4: the refusal says why").contains("vm-agentless").contains("never appear");
            assertThat(new VmKind().foldersRefusal(Models.get(InstanceModel.class).findById(vm)))
                .as("step 4: a guest with the agent is given folders").isNull();
            InstanceVolumes.declare(bare, "data", "/srv/data", null, false);
            Throwable refused = catchThrowable(() -> new VmKind().prepareForDeploy(bare, "local", agentless));
            assertThat(((Violations) refused).all().getFirst().message().key())
                .as("step 4: its deploy is refused by name").isEqualTo("vm_folders_need_agent");

            // 5. A machine's own disk is no folder: one line beside them, as its runtime last measured it.
            Row measured = Models.get(InstanceModel.class).findById(vm);
            measured.set(InstanceModel.DISK_USED_BYTES, 3L * 1024 * 1024 * 1024);
            measured.set(InstanceModel.DISK_LIMIT_BYTES, 20L * 1024 * 1024 * 1024);
            measured.set(InstanceModel.DISK_OBSERVED_AT, Instant.parse("2026-12-01T10:00:00Z"));
            assertThat(MicrocopyText.say(VolumeParts.ownDisk(measured)))
                .as("step 5: used of its size, kept with the machine")
                .contains("The machine's own disk").contains(" used of ").contains("kept with the machine");
            assertThat(new SystemContainerKind().keepsOwnDisk() && new VmKind().keepsOwnDisk()
                    && !new DockerContainerKind().keepsOwnDisk())
                .as("step 5: the Incus machines keep one, a container app none").isTrue();
        });
    }

    /** Creates (or converges) the spec's machine on the fake daemon. */
    private static void createOn(IncusInstanceRuntime driver, InstanceSpec spec) {
        try {
            driver.create(spec);
        } catch (IOException refused) {
            throw new IllegalStateException("the fake incus daemon refused the create", refused);
        }
    }

    /** The folder devices the daemon holds for a machine now, as host source -> path inside it. */
    private static Map<String, String> foldersOf(FakeIncusTransport incus, String handle) {
        Map<String, String> sources = new LinkedHashMap<>();
        if (incus.instances.get(handle).get("devices") instanceof Map<?, ?> devices) {
            for (Object value : devices.values()) {
                if (value instanceof Map<?, ?> device && device.get("source") != null) {
                    sources.put(String.valueOf(device.get("source")), String.valueOf(device.get("path")));
                }
            }
        }
        return sources;
    }

    /** A machine row of an Incus kind, stored on no host: what its declarations and spec read. */
    private static int machine(String name, String kind, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    // -- fixtures ---------------------------------------------------------------

    /** The disk devices the real Incus driver derives from a spec, over a fake daemon holding the spec's build. */
    private static Map<String, String> incusDisksOf(InstanceSpec spec) {
        FakeIncusTransport incus = new FakeIncusTransport();
        incus.imageAliases.put("hohenheim/node-22", "fp-node-22");
        // A prepared pin is checked in the store before the create (a41ddeeef): the server holds the build it names.
        if (spec.imageFingerprint() != null) {
            incus.imageStore.add(spec.imageFingerprint());
        }
        try {
            new IncusInstanceRuntime(new IncusClient(incus), Egress.OPEN,
                IncusWorkloadType.CONTAINER, null).create(spec);
        } catch (IOException refused) {
            throw new IllegalStateException("the fake incus daemon refused the create",
                refused);
        }
        return diskSourcesOf(incus);
    }

    /** The disk devices of the last Incus create body, as host source -> container path. */
    @SuppressWarnings("unchecked")
    private static Map<String, String> diskSourcesOf(FakeIncusTransport incus) {
        Map<String, String> sources = new LinkedHashMap<>();
        Object devices = incus.lastCreateBody.get("devices");
        if (devices instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                if (value instanceof Map<?, ?> device && device.get("source") != null) {
                    sources.put(String.valueOf(device.get("source")),
                        String.valueOf(device.get("path")));
                }
            }
        }
        return sources;
    }

    private static String handleOf(int instanceId) {
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);
    }

    /** The record's exec facts, oldest first, as "exec command" and "exec_ended command outcome". */
    private static List<String> execTrail(int instanceId) {
        List<String> trail = new ArrayList<>();
        for (RecordedChanges.Recorded recorded : RecordedChanges.of(Models.get(InstanceModel.class), instanceId)) {
            Map<String, Object> started = recorded.fact(HohenheimActivityAction.EXEC);
            if (started != null) {
                trail.add("exec " + started.get(HohenheimActivityAction.COMMAND_KEY));
            }
            Map<String, Object> ended = recorded.fact(HohenheimActivityAction.EXEC_ENDED);
            if (ended != null) {
                trail.add("exec_ended " + ended.get(HohenheimActivityAction.COMMAND_KEY) + " "
                    + ended.get(HohenheimActivityAction.OUTCOME_KEY));
            }
        }
        return trail;
    }

    /** A bare workspace on the fixture's host; no repository, so its deploy is the plain
     * workload half. */
    private static int workspace(String name) {
        RuntimeImageModel images = Models.get(RuntimeImageModel.class);
        Row image = images.findByName("volume-mount-image");
        if (image == null) {
            image = images.createEmptyRow();
            image.set(RuntimeImageModel.NAME, "volume-mount-image");
            image.set(RuntimeImageModel.INCUS_IMAGE, "hohenheim/node-22");
            image.set(RuntimeImageModel.DOCKER_IMAGE, "hohenheim/node-22:1");
            image.set(RuntimeImageModel.DEFAULT_COMMAND, "npm start");
            image.set(RuntimeImageModel.BUILD_CONTEXT, "images/node-22");
            image.set(RuntimeImageModel.ENABLED, true);
            images.save(image);
        }
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, KIND);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<String, Object>());
        row.set(InstanceModel.HOST_ID, hostId);
        row.set(InstanceModel.RUNTIME_IMAGE_ID, image.get(RuntimeImageModel.ID));
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }
}
