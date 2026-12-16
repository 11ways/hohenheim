package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An application's release over its folders: an exclusive one swaps stop-before-start, the prior release stopped while
 * it still serves, so its drain finds it already settled and still frees its port claims; one not kept is in no
 * release's snapshot, and a kept one no release could snapshot is refused before anything is built or stopped.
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
