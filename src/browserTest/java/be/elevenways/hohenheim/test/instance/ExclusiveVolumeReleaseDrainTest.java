package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An application's release over its folders: an exclusive one swaps stop-before-start, the prior release stopped while
 * it still serves, so its drain finds it already settled and still frees its port claims; one not kept is in no
 * release's snapshot, and a kept one no release could snapshot is refused before anything is built or stopped; a
 * folder declared, moved or taken away is a change the next deploy releases, its nested mount point given to the app's
 * user; so is a graphics card given or taken back, a roll back's container made with the card the app holds.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
class ExclusiveVolumeReleaseDrainTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The mount point of the test world's area of the XFS project-quota kind, which takes no instant snapshot. */
    private static final String SCRATCH_AREA = "/srv/v1-scratch";

    private static SqlDatasource datasource;
    private static FakeDockerDaemon daemon;
    private static FakeHostVolumes volumes;
    private static Integer savedProbeTimeout;
    private static Integer savedProbeInterval;
    private static Integer savedDrain;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        daemon = new FakeDockerDaemon();
        daemon.install();
        volumes = FakeHostVolumes.install();
        savedProbeTimeout = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Releases.PROBE_TIMEOUT_SECONDS);
        savedProbeInterval = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Releases.PROBE_INTERVAL_MS);
        savedDrain = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Releases.DRAIN_SECONDS);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.PROBE_TIMEOUT_SECONDS, 5);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.PROBE_INTERVAL_MS, 50);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 0);
        Db.run(datasource, HostFixtures::admitLocal);
    }

    @AfterAll
    static void tearDown() {
        FakeHostVolumes.uninstall();
        FakeDockerDaemon.restore();
        if (daemon != null) {
            daemon.close();
            daemon = null;
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.PROBE_TIMEOUT_SECONDS, savedProbeTimeout);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.PROBE_INTERVAL_MS, savedProbeInterval);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, savedDrain);
    }

    @Test
    void anExclusiveVolumeSwapStopsThePriorReleaseFirstAndItsDrainStillFreesItsPorts() {
        Db.run(datasource, () -> {
            setBackend(HostFixtures.btrfs());
            int applicationId = application("exclusive-drain", "v1");
            InstanceVolumes.declare(applicationId, "data", "/data", null, true);
            try {
                // 1. v1 serves and holds its port.
                ApplicationReleases.converge(applicationId, Map.of());
                int first = ApplicationReleases.ownedServing(applicationId).get(InstanceModel.ID);
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, first)).as("step 1: v1 holds a port")
                    .isNotEmpty();

                // 2. On a host whose volumes cannot be snapshot, v2 is refused before its candidate exists: the
                //    exclusive swap snapshots first, so v1 is started again and keeps serving. This is why a converge
                //    on such a host leaves the same serving release (the earlier draft's "kept id 9").
                setBackend(VolumeBackend.NONE);
                setSettings(applicationId, "v2");
                ApplicationReleases.converge(applicationId, Map.of());
                assertThat((Object) ApplicationReleases.ownedServing(applicationId).get(InstanceModel.ID))
                    .as("step 2: the refused v2 leaves v1 serving").isEqualTo(first);
                Row refused = latestOp(applicationId);
                assertThat(java.util.List.of(String.valueOf((Object) refused.get(ReleaseOperationModel.STATUS)),
                        String.valueOf((Object) refused.get(ReleaseOperationModel.FAILURE_REASON)).contains("snapshot")))
                    .as("step 2: its operation failed, naming the snapshot")
                    .containsExactly(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), true);

                // 3. On a host that snapshots, v2 swaps in: v1 was stopped BEFORE the candidate started.
                setBackend(HostFixtures.btrfs());
                ApplicationReleases.converge(applicationId, Map.of());
                int second = ApplicationReleases.ownedServing(applicationId).get(InstanceModel.ID);
                assertThat(second).as("step 3: a new release serves").isNotEqualTo(first);
                Row swap = latestOp(applicationId);
                assertThat(String.valueOf((Object) swap.get(ReleaseOperationModel.STEP_LOG)))
                    .as("step 3: the swap stopped the prior release first")
                    .contains("exclusive volume: stopping prior release");

                // 4. THE ASSERTION: the drain finds v1 already settled and still frees its port claims.
                Poll.until("step 4: the swap's drain completes", Duration.ofSeconds(30), Duration.ofMillis(20),
                    () -> ReleaseOperationModel.LIFECYCLE.is(latestOp(applicationId)
                        .get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
                assertThat(String.valueOf((Object) latestOp(applicationId).get(ReleaseOperationModel.STEP_LOG)))
                    .as("step 4: the drain found v1 already settled").contains("superseded release already settled");
                Row retired = Models.get(InstanceModel.class).findById(first);
                assertThat(java.util.List.of(String.valueOf((Object) retired.get(InstanceModel.RUNTIME_ROLE)),
                        String.valueOf((Object) retired.get(InstanceModel.STATUS))))
                    .as("step 4: v1 is the retired, stopped rollback target")
                    .containsExactly(InstanceModel.ROLE_RETIRED, InstanceModel.STATUS_STOPPED);
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, first))
                    .as("step 4: and holds no port claim").isEmpty();
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, second))
                    .as("step 4: while v2 holds one").isNotEmpty();
            } finally {
                ApplicationReleases.destroyFor(applicationId);
                setBackend(VolumeBackend.UNCHECKED);
            }
        });
    }

    /**
     * A throw AFTER the switch of an exclusive-volume app keeps the new release serving: the gate's catch used to
     * destroy the candidate that had just taken the traffic and start the prior writer again, leaving the app with no
     * serving release at all (and two writers, had the prior one still been there).
     */
    @Test
    void aThrowAfterTheSwitchKeepsTheNewReleaseServing() {
        Db.run(datasource, () -> {
            setBackend(HostFixtures.btrfs());
            int applicationId = application("exclusive-after-switch", "v1");
            InstanceVolumes.declare(applicationId, "data", "/data", null, true);
            try {
                // 1. v1 serves.
                ApplicationReleases.converge(applicationId, Map.of());
                int first = ApplicationReleases.ownedServing(applicationId).get(InstanceModel.ID);

                // 2. v2's switch throws after the candidate took the traffic: the prior release vanished under it.
                setSettings(applicationId, "v2");
                daemon.duringNextStart(() -> Models.get(InstanceModel.class).find()
                    .where(InstanceModel.ID.eq(first)).assign(InstanceModel.DELETED_AT, Now.instant()).updateAll());
                assertThat(catchThrowable(() -> ApplicationReleases.converge(applicationId, Map.of())))
                    .as("step 2: the deploy fails after its switch").isNotNull();

                // 3. THE ASSERTION: the candidate is kept serving, its container running.
                Row serving = ApplicationReleases.ownedServing(applicationId);
                assertThat(serving).as("step 3: a release still serves").isNotNull();
                int second = serving.get(InstanceModel.ID);
                assertThat(second).as("step 3: the new one").isNotEqualTo(first);
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(second)))
                    .as("step 3: and its container runs").isTrue();
            } finally {
                ApplicationReleases.destroyFor(applicationId);
                setBackend(VolumeBackend.UNCHECKED);
            }
        });
    }

    /**
     * A folder that is not kept is in no release's snapshot and a roll back leaves it as it is; a kept folder no release
     * of its app could snapshot is refused when it is made, and one made before that rule (Gobelijn's VO17) refuses a
     * release and a roll back BEFORE any pull or build and before the exclusive swap stops anything.
     */
    @Test
    void aFolderThatIsNotKeptIsLeftOutAndOneNoReleaseCouldSnapshotIsRefusedFirstJourney() throws Exception {
        Db.run(datasource, () -> {
            setBackend(HostFixtures.btrfs());
            int local = HostModel.localHostId();
            String server = HostModel.nameOf(local);
            int scratchArea = HostFixtures.plantArea(local, "Scratch", SCRATCH_AREA, HostFixtures.xfs());
            int applicationId = application("not-kept", "v1");
            try {
                // 1. A kept exclusive folder on the first area, which snapshots, and one declared not kept on the XFS
                //    area, which takes no instant snapshot: both made, the second's read saying what not kept means.
                Row data = InstanceVolumes.declareOnHost(applicationId, "data", "/data", null, true, null, null, null,
                    null, null);
                Row scratch = InstanceVolumes.declareOnHost(applicationId, "scratch", "/scratch", null, false, null,
                    null, null, "Scratch", false);
                String dataPath = data.get(InstanceVolumeModel.HOST_PATH);
                String scratchPath = scratch.get(InstanceVolumeModel.HOST_PATH);
                assertThat(List.of(InstanceVolumes.kept(data), InstanceVolumes.kept(scratch), scratchPath))
                    .as("step 1: data kept, scratch not kept and made on the XFS area")
                    .containsExactly(true, false, SCRATCH_AREA + "/" + applicationId + "/scratch");
                assertThat(McpCalls.readLines(InstanceVolumeModel.MODEL_ID, scratch.get(InstanceVolumeModel.ID),
                        TenantConduits.operator()).get("folder"))
                    .as("step 1: its read says it is not kept and asks nothing of its area")
                    .contains("not kept: in no snapshot, release snapshot or backup, and a roll back leaves it")
                    .doesNotContain("its kind asks");

                // 2. A KEPT folder asked onto the XFS area is refused when it is made, naming both ways out; nothing
                //    was made.
                Throwable unkeepable = catchThrowable(() -> InstanceVolumes.declareOnHost(applicationId, "cache",
                    "/cache", null, false, null, null, null, "Scratch", null));
                assertThat(List.of(((Violations) unkeepable).all().getFirst().message().key(),
                        InstanceVolumes.declaredFor(applicationId).size(),
                        Files.exists(volumes.directoryOf(server, SCRATCH_AREA + "/" + applicationId + "/cache"))))
                    .as("step 2: refused when made, nothing made")
                    .containsExactly("volume_kept_needs_snapshots", 2, false);
                assertThat(MicrocopyText.say(((Violations) unkeepable).all().getFirst().message()))
                    .as("step 2: its words name the choice: not kept, or an area that snapshots")
                    .contains("kept false").contains(VolumeBackends.volumeRoot());

                // 3. A kept folder never becomes not kept: its backups were promised.
                Throwable unkept = catchThrowable(() -> InstanceVolumes.declareOnHost(applicationId, "data", "/data",
                    null, true, null, null, null, null, false));
                assertThat(List.of(((Violations) unkept).all().getFirst().message().key(),
                        InstanceVolumes.kept(InstanceVolumes.declaredFor(applicationId).getFirst())))
                    .as("step 3: refused, data still kept").containsExactly("volume_kept_fixed", true);

                // 4. v1 serves; v2's swap snapshots the kept folder only and its log names the one left out.
                ApplicationReleases.converge(applicationId, Map.of());
                int first = ApplicationReleases.ownedServing(applicationId).get(InstanceModel.ID);
                setSettings(applicationId, "v2");
                ApplicationReleases.converge(applicationId, Map.of());
                int second = ApplicationReleases.ownedServing(applicationId).get(InstanceModel.ID);
                assertThat(List.of(second != first,
                        FakeHostVolumes.SEEN.contains("snapshot " + dataPath),
                        FakeHostVolumes.SEEN.contains("snapshot " + scratchPath)))
                    .as("step 4: v2 serves, data snapshotted, scratch never touched").containsExactly(true, true, false);
                assertThat(String.valueOf((Object) latestOp(applicationId).get(ReleaseOperationModel.STEP_LOG)))
                    .as("step 4: the release's log names what it left out")
                    .contains("not kept, so in no snapshot and left as they are: scratch");

                // 5. A newer file in scratch; the roll back to v1 leaves it there, as every file of scratch.
                Poll.until("step 5: v2's drain completes", Duration.ofSeconds(30), Duration.ofMillis(20),
                    () -> ReleaseOperationModel.LIFECYCLE.is(latestOp(applicationId)
                        .get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
                Path newer = volumes.directoryOf(server, scratchPath).resolve("newer.txt");
                write(newer, "written after v2");
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                Row back = ApplicationReleases.ownedServing(applicationId);
                assertThat(List.of(ApplicationReleases.storedSettings(back).get("image"), read(newer),
                        FakeHostVolumes.SEEN.contains("snapshot " + scratchPath)))
                    .as("step 5: v1 serves again, scratch untouched with its newer file in place")
                    .containsExactly(FakeDockerDaemon.digestOf("fake/app:v1"), "written after v2", false);
                int backId = back.get(InstanceModel.ID);

                // 6. A kept folder on the XFS area made before this rule (Gobelijn's VO17): v3 is refused BEFORE its
                //    pull or build and before the exclusive swap stops anything, v1 serving on untouched, the words
                //    naming the choice.
                Poll.until("step 6: the roll back's drain completes", Duration.ofSeconds(30), Duration.ofMillis(20),
                    () -> ReleaseOperationModel.LIFECYCLE.is(latestOp(applicationId)
                        .get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
                Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.ID.eq(scratch.get(InstanceVolumeModel.ID)))
                    .assign(InstanceVolumeModel.KEPT, true).bypassBehaviours().updateAll();
                String servingHandle = FakeDockerDaemon.handleOf(backId);
                int pulls = daemon.callCount("api:POST /images/create");
                int acts = daemon.callsFor(servingHandle).size();
                setSettings(applicationId, "v3");
                ApplicationReleases.converge(applicationId, Map.of());
                Row refused = latestOp(applicationId);
                String log = String.valueOf((Object) refused.get(ReleaseOperationModel.STEP_LOG));
                assertThat(List.of(String.valueOf((Object) refused.get(ReleaseOperationModel.STATUS)),
                        log.contains("refused before the build"), log.contains("resolving the desired spec"),
                        log.contains("exclusive volume: stopping"), daemon.callCount("api:POST /images/create") - pulls,
                        daemon.callsFor(servingHandle).size() - acts, daemon.isRunning(servingHandle),
                        ApplicationReleases.ownedServing(applicationId).get(InstanceModel.ID)))
                    .as("step 6: THE ASSERTION, refused first: no pull, no stop, v1 serving on")
                    .containsExactly(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), true, false,
                        false, 0, 0, true, backId);
                assertThat(String.valueOf((Object) refused.get(ReleaseOperationModel.FAILURE_REASON)))
                    .as("step 6: its words name the folder and the choice").contains("scratch").contains("kept false");

                // 7. A roll back is refused the same way before anything stops.
                Throwable rollbackRefused = catchThrowable(() -> ReleaseEngine.rollback(applicationId,
                    DeployTrigger.MANUAL));
                assertThat(List.of(((Violations) rollbackRefused).all().getFirst().message().key(),
                        daemon.callsFor(servingHandle).size() - acts, daemon.isRunning(servingHandle)))
                    .as("step 7: refused, nothing stopped").containsExactly("volume_no_snapshot_support", 0, true);
            } finally {
                ApplicationReleases.destroyFor(applicationId);
                Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.INSTANCE_ID.eq(applicationId)).delete();
                Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(scratchArea)).delete();
                setBackend(VolumeBackend.UNCHECKED);
            }
        });
    }

    /**
     * A folder declared, moved or taken away after an app's release is a change its next deploy releases, and a deploy
     * that changes nothing names what it compared (ReleaseInputs); a nested folder's mount point, now and as a former
     * release bound it, is given to the app's user before the container is made (its truth on a real daemon:
     * NestedFolderMountPointLiveTest). Red before: Gobelijn 2026-12-16, AP26's VO18, declared after its release,
     * stayed unmounted behind RUN66's "Nothing changed".
     */
    @Test
    void aFolderDeclaredMovedOrTakenAwayIsAChangeTheNextDeployReleasesJourney() {
        Db.run(datasource, () -> {
            setBackend(HostFixtures.btrfs());
            int applicationId = application("folder-changes", "v1");
            Row app = Models.get(InstanceModel.class).findById(applicationId);
            Map<String, Object> ownUser = new LinkedHashMap<>(settingsFor("v1"));
            ownUser.put(ApplicationKind.RUNS_AS_OWN_USER.getName(), true);
            app.set(InstanceModel.SETTINGS, ownUser);
            Models.get(InstanceModel.class).save(app);
            Integer uid = ApplicationKind.runUserOf(Models.get(InstanceModel.class).findById(applicationId));
            InstanceVolumes.declare(applicationId, "data", "/home/site/data", null, false);
            String dataPath = InstanceVolumes.hostPathFor(applicationId, "data");
            String analysisPath = InstanceVolumes.hostPathFor(applicationId, "analysis");
            int filmsId = 0;
            try {
                // 1. v1 serves with data; deployed again nothing changed, and the words name what was compared.
                ApplicationReleases.converge(applicationId, Map.of());
                int first = servingId(applicationId);
                InstanceService.Deployed same = new InstanceService().deployTelling(applicationId,
                    DeployTrigger.MANUAL);
                assertThat(servingId(applicationId)).as("step 1: the same release").isEqualTo(first);
                assertThat(MicrocopyText.say(same.unchanged()))
                    .as("step 1: its words naming the folders among what it compared")
                    .startsWith("Nothing changed: folder-changes already runs this image with the same settings,"
                        + " variables, config files, databases, folders at their paths, shared folders, host ports")
                    .endsWith("network role and devices, so it was not restarted");

                // 2. THE ASSERTION (VO18): analysis declared inside data after v1 is a change the next deploy releases,
                //    and the panel reads it as a change not live yet before that deploy (the same comparison);
                //    the new release binds it, its log names why, it runs as the app's user, and its binds hold the
                //    mount point inside data the Docker driver gives that user before the container is made (this
                //    world's daemon has a runtime of its own, so the giving itself is NestedFolderMountPointLiveTest's).
                InstanceVolumes.declare(applicationId, "analysis", "/home/site/data/analysis", null, false);
                assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(applicationId)))
                    .as("step 2: the declared folder reads as a change not live yet").isTrue();
                InstanceService.Deployed declared = new InstanceService().deployTelling(applicationId,
                    DeployTrigger.MANUAL);
                int second = servingId(applicationId);
                assertThat(List.of(declared.unchanged() == null, second != first,
                        String.valueOf(daemon.bindsOf(FakeDockerDaemon.handleOf(second)).get(analysisPath)),
                        stepLog(applicationId).contains("changed beside its source: folders")))
                    .as("step 2: released, the new release binds analysis, its log says why")
                    .containsExactly(true, true, "/home/site/data/analysis", true);
                assertThat(List.of(String.valueOf(ApplicationReleases.storedSettings(
                        Models.get(InstanceModel.class).findById(second)).get(ApplicationReleases.RUN_USER)),
                        DockerInstanceRuntime.mountPointsWithin(daemon.bindsOf(FakeDockerDaemon.handleOf(second)),
                            List.of())))
                    .as("step 2: it runs as the app's user, and data holds the mount point it is given")
                    .containsExactly(String.valueOf(uid),
                        List.of(new DockerInstanceRuntime.MountPoint(dataPath, "analysis")));

                // 3. Deployed again with nothing changed: the same release, and no change reads as not live.
                drained(applicationId, "step 3");
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 3: nothing changed").isNotNull();
                assertThat(servingId(applicationId)).as("step 3: the same release").isEqualTo(second);
                assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(applicationId)))
                    .as("step 3: nothing reads as not live").isFalse();

                // 4. Its mount path moved out of data: released, bound at the new path. A release other than the one
                //    serving reads its former mount points off the serving one, and the mount point the release before
                //    had inside data is among those the driver gives.
                drained(applicationId, "step 4");
                InstanceVolumes.declare(applicationId, "analysis", "/home/site/analysis", null, false);
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 4: a moved path is a change").isNull();
                int third = servingId(applicationId);
                assertThat(List.of(third != second,
                        String.valueOf(daemon.bindsOf(FakeDockerDaemon.handleOf(third)).get(analysisPath))))
                    .as("step 4: a new release binds it at its new path").containsExactly(true, "/home/site/analysis");
                assertThat(List.of(Set.copyOf(InstanceVolumes.formerMountTargets(second)),
                        DockerInstanceRuntime.mountPointsWithin(daemon.bindsOf(FakeDockerDaemon.handleOf(third)),
                            daemon.bindsOf(FakeDockerDaemon.handleOf(second)).values())))
                    .as("step 4: THE ASSERTION, the serving release's paths, and the former mount point inside data")
                    .containsExactly(Set.of("/home/site/data", "/home/site/analysis"),
                        List.of(new DockerInstanceRuntime.MountPoint(dataPath, "analysis")));

                // 5. Taken away: released, the new release binds data alone.
                drained(applicationId, "step 5");
                InstanceVolumes.forget(applicationId, "analysis");
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 5: a folder taken away is a change").isNull();
                int fourth = servingId(applicationId);
                assertThat(List.of(fourth != third, daemon.bindsOf(FakeDockerDaemon.handleOf(fourth)).keySet()))
                    .as("step 5: a new release binds data alone").containsExactly(true, Set.of(dataPath));

                // 6. A new memory limit (AP26's 8192 MB) is a change of its settings: released with it.
                drained(applicationId, "step 6");
                Map<String, Object> limited = new LinkedHashMap<>(ownUser);
                limited.put("memory_limit_mb", 768);
                Row withLimit = Models.get(InstanceModel.class).findById(applicationId);
                withLimit.set(InstanceModel.SETTINGS, limited);
                Models.get(InstanceModel.class).save(withLimit);
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 6: a limit is a change").isNull();
                int fifth = servingId(applicationId);
                assertThat(List.of(fifth != fourth, String.valueOf(ApplicationReleases.storedSettings(
                        Models.get(InstanceModel.class).findById(fifth)).get("memory_limit_mb"))))
                    .as("step 6: a new release carries the limit").containsExactly(true, "768");

                // 7. A shared folder given while it runs: its container was made without it, so the next deploy
                //    releases, its log naming the shared folders, and the new release binds it.
                drained(applicationId, "step 7");
                Row films = Models.get(SharedFolderModel.class).createEmptyRow();
                films.set(SharedFolderModel.SERVER_ID, HostModel.localHostId());
                films.set(SharedFolderModel.NAME, "folder-changes-films");
                Models.get(SharedFolderModel.class).save(films);
                filmsId = films.get(SharedFolderModel.ID);
                Row use = Models.get(SharedFolderUseModel.class).createEmptyRow();
                use.set(SharedFolderUseModel.FOLDER_ID, filmsId);
                use.set(SharedFolderUseModel.INSTANCE_ID, applicationId);
                use.set(SharedFolderUseModel.CONTAINER_PATH, "/films");
                use.set(SharedFolderUseModel.WRITES, true);
                Models.get(SharedFolderUseModel.class).save(use);
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 7: a shared folder given is a change").isNull();
                int sixth = servingId(applicationId);
                assertThat(List.of(sixth != fifth, String.valueOf(daemon.bindsOf(FakeDockerDaemon.handleOf(sixth))
                        .get(SharedFolders.hostPathOf(films))), stepLog(applicationId).contains(
                        "changed beside its source: shared_folders")))
                    .as("step 7: released, bound, its log naming why").containsExactly(true, "/films", true);

                // 8. Rolled back to the fifth release, then a folder declared: a plain converge keeps the rolled-back
                //    release (the pin) and names the folders it did not release, never "Nothing changed"; a person's
                //    deploy releases them.
                drained(applicationId, "step 8");
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                int rolledBack = servingId(applicationId);
                drained(applicationId, "step 8, the roll back");
                InstanceVolumes.declare(applicationId, "cache", "/home/site/cache", null, false);
                String cachePath = InstanceVolumes.hostPathFor(applicationId, "cache");
                ApplicationReleases.Release pinned = ApplicationReleases.converge(applicationId, Map.of());
                assertThat(List.of(servingId(applicationId) == rolledBack, MicrocopyText.say(pinned.unchanged())))
                    .as("step 8: THE ASSERTION, the rolled-back release stays and the words name the folders")
                    .containsExactly(true, "folder-changes stays on the release it was rolled back to, which already"
                        + " runs, so it was not restarted; its folders at their paths differ from what is declared now"
                        + " and are released by a deploy a person asks for");
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 8: a person's deploy releases").isNull();
                assertThat(String.valueOf(daemon.bindsOf(FakeDockerDaemon.handleOf(servingId(applicationId)))
                        .get(cachePath)))
                    .as("step 8: the new release binds cache").isEqualTo("/home/site/cache");

                // 9. A config file set on the app (config_file_set writes this row) reads as a change not live yet;
                //    the next deploy releases, the new release has the file staged and its log names the config
                //    files; deployed again, nothing changed. Red before 2026-12-17: no release staged its app's config
                //    files, and the deploy answered that nothing changed.
                drained(applicationId, "step 9");
                int eighth = servingId(applicationId);
                Row file = Models.get(InstanceFileModel.class).createEmptyRow();
                file.set(InstanceFileModel.INSTANCE_ID, applicationId);
                file.set(InstanceFileModel.CONTAINER_PATH, "/etc/folder-changes.conf");
                file.set(InstanceFileModel.CONTENT, "mode=strict\n");
                Models.get(InstanceFileModel.class).save(file);
                assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(applicationId)))
                    .as("step 9: the config file reads as a change not live yet").isTrue();
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 9: a config file set is a change").isNull();
                int ninth = servingId(applicationId);
                assertThat(List.of(ninth != eighth, String.valueOf(daemon.filesOf(FakeDockerDaemon.handleOf(ninth))
                        .text("/etc/folder-changes.conf")), stepLog(applicationId).contains(
                        "changed beside its source: config_files")))
                    .as("step 9: THE ASSERTION, released with the file staged, its log naming why")
                    .containsExactly(true, "mode=strict\n", true);
                drained(applicationId, "step 9, released");
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 9: deployed again, nothing changed").isNotNull();
                assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(applicationId)))
                    .as("step 9: nothing reads as not live").isFalse();

                // 10. A graphics card given to the app, computing (Gobelijn's AP26 beside AP2, GP1): its container was
                //     made without it, so the next deploy releases, its log naming the devices; the new release, run as
                //     the app's user, is made with the card's files and AMD's compute door, in the server's groups by
                //     the numbers the server's read gave; deployed again, nothing changed.
                drained(applicationId, "step 10");
                int tenth = servingId(applicationId);
                localServerReads(CARD_SHELL);
                new InstanceDevices().give(applicationId, DeviceType.GPU, "gpu", "pci:0000:03:00.0", true);
                //     (LE6) Before that deploy, the panel reads it as a change not live yet, from the records alone.
                assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(applicationId)))
                    .as("step 10: THE ASSERTION, a card given reads as not live").isTrue();
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 10: a card given is a change").isNull();
                int eleventh = servingId(applicationId);
                String made = FakeDockerDaemon.handleOf(eleventh);
                assertThat(List.of(eleventh != tenth, daemon.devicesOf(made), daemon.deviceGroupsOf(made),
                        String.valueOf(daemon.runUserOf(made)), stepLog(applicationId).contains(
                        "changed beside its source: devices")))
                    .as("step 10: THE ASSERTION, released with the card, its compute door and the server's groups, as"
                        + " its own user, its log naming why")
                    .containsExactly(true, List.of("/dev/dri/renderD128", "/dev/dri/card0", "/dev/kfd"),
                        Set.of("105", "44"), String.valueOf(uid), true);
                assertThat(daemon.devicesOf(FakeDockerDaemon.handleOf(tenth)))
                    .as("step 10: the release before, draining beside it, was made without it").isEmpty();
                //     (LE6) The release records what its container was made with, each file in its group, and its
                //     operation's snapshot names it; nothing reads as not live any more.
                assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(eleventh))
                        .get(ApplicationReleases.DEVICE_FILES))
                    .as("step 10: THE ASSERTION, recorded as made").isEqualTo(Map.of("/dev/dri/card0", "44",
                        "/dev/dri/renderD128", "105", "/dev/kfd", "105"));
                assertThat(String.valueOf((Object) latestOp(applicationId).get(ReleaseOperationModel.SPEC_SNAPSHOT)))
                    .as("step 10: the snapshot names the device files").contains(ApplicationReleases.DEVICE_FILES)
                    .contains("/dev/kfd");
                assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(applicationId)))
                    .as("step 10: released, nothing reads as not live").isFalse();
                drained(applicationId, "step 10, released");
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 10: deployed again, nothing changed").isNotNull();

                // 11. Rolled back to the release before: its container is made again with the card the app holds now,
                //     which the release it leaves holds beside it while it drains.
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                int back = servingId(applicationId);
                assertThat(List.of(back != eleventh, daemon.devicesOf(FakeDockerDaemon.handleOf(back)),
                        daemon.devicesOf(FakeDockerDaemon.handleOf(eleventh))))
                    .as("step 11: the rolled-back release keeps the card, and so did the one it leaves")
                    .containsExactly(true, List.of("/dev/dri/renderD128", "/dev/dri/card0", "/dev/kfd"),
                        List.of("/dev/dri/renderD128", "/dev/dri/card0", "/dev/kfd"));
                drained(applicationId, "step 11");
                assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(applicationId)))
                    .as("step 11: THE ASSERTION (LE6), its record says the card it was made with: nothing reads as not"
                        + " live").isFalse();

                // 12. Taken back: the next deploy releases without it.
                new InstanceDevices().detach(applicationId, "gpu");
                assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(applicationId)))
                    .as("step 12: THE ASSERTION, a card taken back reads as not live").isTrue();
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 12: a card taken back is a change").isNull();
                assertThat(List.of(daemon.devicesOf(FakeDockerDaemon.handleOf(servingId(applicationId))),
                        daemon.deviceGroupsOf(FakeDockerDaemon.handleOf(servingId(applicationId)))))
                    .as("step 12: released without the card").containsExactly(List.of(), Set.of());
            } finally {
                localServerReads(null);
                new InstanceDevices().rowsFor(applicationId).forEach(row -> Models.get(InstanceDeviceModel.class)
                    .delete(row.get(InstanceDeviceModel.ID)));
                ApplicationReleases.destroyFor(applicationId);
                Models.get(SharedFolderUseModel.class).find()
                    .where(SharedFolderUseModel.INSTANCE_ID.eq(applicationId)).delete();
                Models.get(InstanceFileModel.class).find()
                    .where(InstanceFileModel.INSTANCE_ID.eq(applicationId)).delete();
                if (filmsId != 0) {
                    Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.eq(filmsId)).delete();
                }
                Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.INSTANCE_ID.eq(applicationId)).delete();
                setBackend(VolumeBackend.UNCHECKED);
            }
        });
    }

    /** What the local server's files say of its one graphics card, AMD's, each node's group numbered as Gobelijn's. */
    private static final String CARD_SHELL = String.join("\n", "@@apart", "0", "@@pci",
        "0000:03:00.0 0x030000 0 0x1002 0x73df amdgpu", "@@drm", "renderD128 0000:03:00.0", "card0 0000:03:00.0",
        "@@nodes", "/dev/dri/card0 44 video", "/dev/dri/renderD128 105 render", "/dev/kfd 105 render", "@@end", "");

    /** The local server's capabilities before {@link #localServerReads} first read it, put back by its null. */
    private static Object capabilitiesBefore;

    /** The shells installed before {@link #localServerReads} first read it. */
    private static HostShell.Shells shellsBefore;

    /**
     * Reads the local server's devices from {@code shell}, its other shell work its real one's; null puts back the
     * shells and the capabilities it had.
     */
    private static void localServerReads(String shell) {
        Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
        if (shell == null) {
            if (shellsBefore != null) {
                HostShell.SHELLS.restoreInstalled(shellsBefore);
                local.set(HostModel.CAPABILITIES, capabilitiesBefore);
                Models.get(HostModel.class).save(local);
                shellsBefore = null;
            }
            return;
        }
        shellsBefore = HostShell.SHELLS.installed();
        capabilitiesBefore = local.get(HostModel.CAPABILITIES);
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell.SHELLS.install(server -> {
            HostShell own = real.of(server);
            return (script, timeoutSeconds) -> script.contains("'@@nodes'") ? new HostShell.Result(0, shell)
                : own.run(script, timeoutSeconds);
        });
        HostDevices.observe(local);
    }

    /** Waits for the latest release operation's drain: a person's deploy is refused while one holds the app. */
    private static void drained(int applicationId, String step) {
        Poll.until(step + ": the release before drains", Duration.ofSeconds(30), Duration.ofMillis(20),
            () -> ReleaseOperationModel.LIFECYCLE.is(latestOp(applicationId).get(ReleaseOperationModel.STATUS),
                OperationStatus.SUCCEEDED));
    }

    private static int servingId(int applicationId) {
        return ApplicationReleases.ownedServing(applicationId).get(InstanceModel.ID);
    }

    private static String stepLog(int applicationId) {
        return String.valueOf((Object) latestOp(applicationId).get(ReleaseOperationModel.STEP_LOG));
    }


    private static int application(String name, String tag) {
        Row application = Models.get(InstanceModel.class).createEmptyRow();
        application.set(InstanceModel.NAME, name);
        application.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        application.set(InstanceModel.HOST_ID, HostModel.localHostId());
        application.set(InstanceModel.SETTINGS, settingsFor(tag));
        Models.get(InstanceModel.class).save(application);
        return application.get(InstanceModel.ID);
    }

    private static void setSettings(int applicationId, String tag) {
        Row application = Models.get(InstanceModel.class).findById(applicationId);
        application.set(InstanceModel.SETTINGS, settingsFor(tag));
        Models.get(InstanceModel.class).save(application);
    }

    private static Map<String, Object> settingsFor(String tag) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "fake/app");
        settings.put("tag", tag);
        settings.put("container_port", 8080);
        return settings;
    }

    private static void setBackend(VolumeBackend backend) {
        HostFixtures.setVolumeRootKind(HostModel.localHostId(), backend);
    }

    private static void write(Path file, String text) {
        try {
            Files.writeString(file, text);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private static Row latestOp(int applicationId) {
        return Models.get(ReleaseOperationModel.class).find()
            .where(ReleaseOperationModel.FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(ReleaseOperationModel.FOR_ID.eq(applicationId))
            .orderBy(ReleaseOperationModel.ID, SortOrder.DESC)
            .first();
    }
}
