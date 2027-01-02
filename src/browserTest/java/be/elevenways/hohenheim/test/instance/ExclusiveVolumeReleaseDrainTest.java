package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.test.support.LogLines;
import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.instance.InstanceLogOperations;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.StorageAreas;
import org.checkerframework.checker.nullness.qual.NonNull;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.CopiesRoom;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.ReleaseCopies;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.history.ChangeOp;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationTold;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An application's release over its folders: an exclusive one swaps stop-before-start, the prior release stopped while
 * it still serves, so its drain finds it already settled and still frees its port claims; one not kept is in no
 * release's snapshot, and a kept one no release could snapshot is refused before anything is built or stopped; the copy
 * a release takes of its kept folders is its way back for seven days, then swept, and puts the folders back in place,
 * a failure or a controller's death at any step leaving them whole from one moment; a folder declared, moved or taken
 * away is a change the next deploy releases, its nested mount point given to the app's user; so is a graphics card
 * given or taken back, a roll back's container made with the card the app holds; and every refusal a release can know
 * before its first step is given before it stops, copies or runs anything, in words that name no server to its owner.
 * @author Jelle De Loecker
 * @since  0.9.0
 */
class ExclusiveVolumeReleaseDrainTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The mount point of the test world's area of the XFS project-quota kind, which takes no instant snapshot. */
    private static final String SCRATCH_AREA = "/srv/v1-scratch";

    /** The mount point of the test world's second area of the btrfs kind, which takes instant snapshots. */
    private static final String SECOND_AREA = "/srv/v1-second";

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

                // 3. A kept folder becomes not kept only once confirmed: unconfirmed it is refused in words saying what
                //    the copies taken before keep; confirmed it is not kept, and made kept again it is as it was.
                Throwable unkept = catchThrowable(() -> InstanceVolumes.declareOnHost(applicationId, "data", "/data",
                    null, true, null, null, null, null, false));
                assertThat(List.of(((Violations) unkept).all().getFirst().message().key(),
                        InstanceVolumes.kept(InstanceVolumes.declaredFor(applicationId).getFirst())))
                    .as("step 3: refused unconfirmed, data still kept").containsExactly("volume_kept_confirm", true);
                assertThat(MicrocopyText.say(((Violations) unkept).all().getFirst().message()))
                    .as("step 3: its words say what stays and how to confirm")
                    .contains("taken before keep the files they hold until they are deleted")
                    .contains("confirm_not_kept true");
                Row dropped = InstanceVolumes.declareOnHost(applicationId, "data", "/data", null, true, null, null,
                    null, null, false, true, null);
                Row keptAgain = InstanceVolumes.declareOnHost(applicationId, "data", "/data", null, true, null, null,
                    null, null, true);
                assertThat(List.of(InstanceVolumes.kept(dropped), InstanceVolumes.kept(keptAgain)))
                    .as("step 3: confirmed it is not kept, then kept again").containsExactly(false, true);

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
     * Every refusal a release can know before its first step is given before it stops, copies or runs anything
     * (Gobelijn's RL19 of 2026-12-17): under an app a tenant owns, a server turned trusted-only, one paused and one
     * without the memory refuse the release with the serving release running on untouched, no copy made and no
     * command run; whoever may deploy the app reads why in words that name no server, the operator in the server's
     * own. Admitted with room it releases, copy and command as before; a roll back is refused the same way.
     */
    @Test
    void aRefusalTheReleaseCanKnowFirstStopsCopiesAndRunsNothingJourney() {
        Db.run(datasource, () -> {
            setBackend(HostFixtures.btrfs());
            HostFixtures.LocalHostState host = HostFixtures.captureLocal();
            Runnable budgets = HostFixtures.measuredMemoryIsBookable();
            int applicationId = application("refused-first", "v1");
            UUID ownerId = ApiSupport.user("refused-first@hohenheim.local", "Refused First");
            UserPrincipal owner = new UserPrincipal(ownerId, "Refused First");
            try {
                // 1. An app a tenant owns, with an exclusive kept folder and a command before each deploy: v1 serves.
                RecordGrants.grant(GrantSubjectType.USER, ownerId, InstanceModel.MODEL_ID, applicationId,
                    HohenheimCapabilities.MANAGE, true);
                String dataPath = InstanceVolumes.declareOnHost(applicationId, "data", "/data", null, true, null, null,
                    null, null, null).get(InstanceVolumeModel.HOST_PATH);
                setSettings(applicationId, withCommand("v1"));
                daemon.answerNextOneShot(0, "migrated\n");
                ApplicationReleases.converge(applicationId, Map.of());
                int first = servingId(applicationId);
                String handle = FakeDockerDaemon.handleOf(first);
                assertThat(daemon.isRunning(handle)).as("step 1: v1 serves").isTrue();

                // 2. The server is turned trusted-only: v2 is refused before anything, in the server's words.
                Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
                local.set(HostModel.POSTURE, HostModel.POSTURE_TRUSTED_ONLY);
                Models.get(HostModel.class).save(local);
                Row trustedOnly = refusedFirst(applicationId, withCommand("v2"), handle, dataPath, "step 2");
                assertThat(String.valueOf((Object) trustedOnly.get(ReleaseOperationModel.FAILURE_REASON)))
                    .as("step 2: the operator's words name the server's posture").contains("Trusted only");

                // 3. THE ASSERTION of who reads why: the owner, who may deploy the app, reads it in words naming no
                //    server, never the withheld sentence; the operator reads the server's own words.
                assertThat(newestFailure(applicationId, owner))
                    .as("step 3: the owner reads why, naming no server")
                    .isEqualTo(MicrocopyText.say(HostAdmission.TENANT_WORDS))
                    .doesNotContain(HostModel.nameOf(HostModel.localHostId()));
                assertThat(newestFailure(applicationId, null))
                    .as("step 3: the operator reads the server's words").contains("Trusted only");

                // 4. Back to taking tenant apps but paused: refused the same way.
                HostFixtures.admitLocal();
                local = Models.get(HostModel.class).findById(HostModel.localHostId());
                local.set(HostModel.ADMISSION, HostModel.ADMISSION_CORDONED);
                Models.get(HostModel.class).save(local);
                assertThat(String.valueOf((Object) refusedFirst(applicationId, withCommand("v2"), handle, dataPath,
                        "step 4").get(ReleaseOperationModel.FAILURE_REASON)))
                    .as("step 4: the operator's words say it is not admitted").contains("is not admitted");

                // 5. Admitted with a measured budget, but v2 reserves more than it holds: refused the same way, the
                //    owner reading what it asked.
                HostFixtures.makeLocalPlaceable(4096);
                Map<String, Object> large = withCommand("v2");
                large.put("memory_limit_mb", 900_000);
                assertThat(String.valueOf((Object) refusedFirst(applicationId, large, handle, dataPath, "step 5")
                        .get(ReleaseOperationModel.FAILURE_REASON)))
                    .as("step 5: the operator's words name the memory budget").contains("memory budget free");
                assertThat(newestFailure(applicationId, owner))
                    .as("step 5: the owner reads what the new version reserves")
                    .contains("refused-first got no new release").contains("reserves");

                // 6. With room v2 releases as before: its folder copied, its command run, a new release serving.
                int copies = copiesOf(dataPath);
                setSettings(applicationId, withCommand("v2"));
                daemon.answerNextOneShot(0, "migrated\n");
                ApplicationReleases.converge(applicationId, Map.of());
                int second = servingId(applicationId);
                assertThat(List.of(second != first, copiesOf(dataPath) - copies,
                        stepLog(applicationId).contains("pre-deploy command exited 0")))
                    .as("step 6: v2 serves, one copy taken, its command run").containsExactly(true, 1, true);
                drained(applicationId, "step 6");

                // 7. Trusted-only again: the roll back to v1 is refused before anything stops.
                local = Models.get(HostModel.class).findById(HostModel.localHostId());
                local.set(HostModel.POSTURE, HostModel.POSTURE_TRUSTED_ONLY);
                Models.get(HostModel.class).save(local);
                String secondHandle = FakeDockerDaemon.handleOf(second);
                int acts = daemon.callsFor(secondHandle).size();
                int creates = daemon.callCount("api:POST /containers/create");
                Throwable rollback = catchThrowable(() -> ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL));
                assertThat(List.of(((Violations) rollback).all().getFirst().message().key(),
                        daemon.callsFor(secondHandle).size() - acts, daemon.isRunning(secondHandle),
                        daemon.callCount("api:POST /containers/create") - creates, servingId(applicationId)))
                    .as("step 7: refused in the server's words, nothing stopped or made, v2 serving on")
                    .containsExactly("host_posture_refuses", 0, true, 0, second);
            } finally {
                host.restore();
                budgets.run();
                RecordGrants.revokeAllForSubject(GrantSubjectType.USER, ownerId);
                ApplicationReleases.destroyFor(applicationId);
                Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.INSTANCE_ID.eq(applicationId)).delete();
                setBackend(VolumeBackend.UNCHECKED);
            }
        });
    }

    /**
     * Deploys the app as {@code settings} declare it and asserts its release was refused before anything changed:
     * no stop, no candidate or one-shot made, no pull, no copy of its folder, the serving release running on.
     *
     * @return the refused release's operation
     */
    private static Row refusedFirst(int applicationId, Map<String, Object> settings, String servingHandle,
                                    String dataPath, String step) {
        int serving = servingId(applicationId);
        int acts = daemon.callsFor(servingHandle).size();
        int creates = daemon.callCount("api:POST /containers/create");
        int pulls = daemon.callCount("api:POST /images/create");
        int copies = copiesOf(dataPath);
        setSettings(applicationId, settings);
        ApplicationReleases.converge(applicationId, Map.of());
        Row refused = latestOp(applicationId);
        String log = stepLog(applicationId);
        assertThat(List.of(String.valueOf((Object) refused.get(ReleaseOperationModel.STATUS)),
                log.contains("refused before the build"), log.contains("exclusive volume: stopping"),
                log.contains("pre-deploy"), daemon.callsFor(servingHandle).size() - acts,
                daemon.isRunning(servingHandle), daemon.callCount("api:POST /containers/create") - creates,
                daemon.callCount("api:POST /images/create") - pulls, copiesOf(dataPath) - copies,
                servingId(applicationId)))
            .as(step + ": THE ASSERTION, refused first: nothing stopped, made, pulled, copied or run, the same "
                + "release serving")
            .containsExactly(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), true, false, false, 0,
                true, 0, 0, 0, serving);
        return refused;
    }

    /** @return how many copies of the folder at {@code hostPath} the server was asked to take */
    private static int copiesOf(String hostPath) {
        return (int) FakeHostVolumes.SEEN.stream().filter(("snapshot " + hostPath)::equals).count();
    }

    /**
     * @param reader the account reading, null for the operator
     * @return the newest deploy's failure as the app's deploy list tells {@code reader}
     */
    private static String newestFailure(int applicationId, UserPrincipal reader) {
        UserPrincipal principal = reader == null ? TenantConduits.operatorPrincipal() : reader;
        AccessContext caller = AccessContext.of(TenantConduits.stubFor(principal));
        String[] failure = new String[1];
        TenantConduits.as(principal, () -> failure[0] = Objects.requireNonNull(OperationPipeline.invoke(
                OperationRequest.of(InstanceLogOperations.LIST_DEPLOYS, ZenitPlacementSurface.HTTP_API).caller(caller)
                    .subjects(List.of(Models.get(InstanceModel.class).findById(applicationId))).form(Map.of()))
            .value()).deploys().getFirst().failure());
        return failure[0];
    }

    /** @return the settings of {@code tag} with a command run before each deploy */
    private static Map<String, Object> withCommand(String tag) {
        Map<String, Object> settings = settingsFor(tag);
        settings.put("pre_deploy_command", "migrate --up");
        return settings;
    }

    /**
     * The copy a release takes of an app's kept folders is kept seven days: recorded as one of the app's snapshots and
     * said on its read, its restore refused naming where it lies (an application's kept folders have no in-place
     * restore), never counted against the operator's own snapshots, and deleted with its copies by the sweep once
     * older. A copy taken before that record existed is judged by its name and place; whatever else lies there, a
     * place that cannot be read, a copy its server does not delete and an app in the trash lose nothing.
     */
    @Test
    void aReleasesCopyIsAWayBackForSevenDaysThenTheSweepDeletesExactlyTheOldCopiesJourney() throws Exception {
        Db.run(datasource, () -> {
            setBackend(HostFixtures.btrfs());
            String server = HostModel.nameOf(HostModel.localHostId());
            int applicationId = application("release-copy", "v1");
            Duration offset = Now.offset();
            Integer savedRetention = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Backup.SNAPSHOT_RETENTION);
            try {
                String dataPath = InstanceVolumes.declareOnHost(applicationId, "data", "/data", null, false, null,
                    null, null, null, null).get(InstanceVolumeModel.HOST_PATH);
                String logsPath = InstanceVolumes.declareOnHost(applicationId, "logs", "/logs", null, false, null,
                    null, null, null, null).get(InstanceVolumeModel.HOST_PATH);
                Path marker = volumes.directoryOf(server, dataPath).resolve("marker.txt");

                // 1. v1 serves; v2's release copies both kept folders first and records the copies as one complete
                //    snapshot of the app, made before that release, its log naming it.
                ApplicationReleases.converge(applicationId, Map.of());
                write(marker, "before v2");
                setSettings(applicationId, "v2");
                ApplicationReleases.converge(applicationId, Map.of());
                drained(applicationId, "step 1");
                Row v2 = latestOp(applicationId);
                List<Row> copies = releaseCopies(applicationId);
                assertThat(copies).as("step 1: one copy recorded").hasSize(1);
                Row first = copies.getFirst();
                Map<?, ?> inventory = (Map<?, ?>) first.get(InstanceSnapshotModel.VOLUMES);
                assertThat(List.of(String.valueOf((Object) first.get(InstanceSnapshotModel.STATUS)),
                        String.valueOf((Object) first.get(InstanceSnapshotModel.RELEASE_OPERATION_ID)),
                        inventory.keySet().stream().map(key -> String.valueOf((Object) key)).sorted().toList(),
                        stepLog(applicationId).contains("kept as snapshot ")))
                    .as("step 1: complete, before v2's release, of data and logs, said in its log")
                    .containsExactly(InstanceSnapshotModel.STATUS_COMPLETE, String.valueOf((Object) v2.get(
                        ReleaseOperationModel.ID)), List.of("data", "logs"), true);

                // 2. The app's read says how many copies there are, since when, how long each stays and that the
                //    room they hold is not known.
                assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, applicationId, TenantConduits.operator())
                        .get("copies before releases"))
                    .as("step 2: its read names the copy")
                    .contains("1 copy of its kept folders, made before a release on")
                    .contains("deleted 7 days after it was made")
                    .contains("at the last daily count: not known");

                // 3. Its restore is offered, its read saying what it puts back; the copy holds data as it was before
                //    v2, the folder keeps what was written since, and the app serves on (anAppsFoldersGoBack... restores).
                write(marker, "written after v2");
                String dataCopy = String.valueOf(((Map<?, ?>) inventory.get("data")).get("snapshot"));
                assertThat(List.of(InstanceSnapshotModel.isRestorable(first), read(marker),
                        read(volumes.directoryOf(server, dataCopy).resolve("marker.txt")),
                        daemon.isRunning(FakeDockerDaemon.handleOf(servingId(applicationId)))))
                    .as("step 3: offered, the folder untouched, the copy as before v2")
                    .containsExactly(true, "written after v2", "before v2", true);

                // 4. The operator's own snapshot is never pushed out by release copies: keeping the newest one, the
                //    count retention keeps it and every copy.
                Row own = Models.get(InstanceSnapshotModel.class).createEmptyRow();
                own.set(InstanceSnapshotModel.INSTANCE_ID, applicationId);
                own.set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_COMPLETE);
                own.set(InstanceSnapshotModel.NOTE, "before the upgrade");
                Models.get(InstanceSnapshotModel.class).save(own);
                int ownId = own.get(InstanceSnapshotModel.ID);
                setSettings(applicationId, "v3");
                ApplicationReleases.converge(applicationId, Map.of());
                drained(applicationId, "step 4");
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.SNAPSHOT_RETENTION, 1);
                new InstanceSnapshots().pruneForRetention(applicationId);
                assertThat(List.of(Models.get(InstanceSnapshotModel.class).findById(ownId) != null,
                        releaseCopies(applicationId).size()))
                    .as("step 4: the operator's snapshot and both copies stay").containsExactly(true, 2);

                // 5. Eight days later, v4 takes a third copy; beside data lie copies no row names, as servers hold
                //    them from before the record: one taken ten days ago, one two days ago, one nine days ago its
                //    server will not delete, a folder under another name and a plain file under a copy's name; beside
                //    logs one ten days old, in a place that cannot be read. (LE8) Beside data too, two rollback copies a
                //    restore killed before its journal named them left: ten days old, and two days old in the lower
                //    case a copy at a place its label fixes is written in.
                Now.setOffset(offset.plus(Duration.ofDays(8)));
                setSettings(applicationId, "v4");
                ApplicationReleases.converge(applicationId, Map.of());
                drained(applicationId, "step 5");
                List<Integer> recorded = releaseCopies(applicationId).stream()
                    .map(copy -> (Integer) copy.get(InstanceSnapshotModel.ID)).toList();
                List<String> recordedPaths = releaseCopies(applicationId).stream()
                    .flatMap(copy -> ((Map<?, ?>) copy.get(InstanceSnapshotModel.VOLUMES)).values().stream())
                    .map(entry -> String.valueOf(((Map<?, ?>) entry).get("snapshot"))).toList();
                assertThat(recordedPaths).as("step 5 anchor: three copies of two folders").hasSize(6);
                String oldCopy = plant(server, dataPath + "@predeploy-" + stamp(Duration.ofDays(10)), true);
                String youngCopy = plant(server, dataPath + "@predeploy-" + stamp(Duration.ofDays(2)), true);
                String stuckCopy = plant(server, dataPath + "@predeploy-" + stamp(Duration.ofDays(9)), true);
                String otherName = plant(server, dataPath + "@before-upgrade", true);
                String plainFile = plant(server, dataPath + "@predeploy-" + stamp(Duration.ofDays(11)), false);
                String unreadCopy = plant(server, logsPath + "@predeploy-" + stamp(Duration.ofDays(10)), true);
                String oldRollback = plant(server, dataPath + "@rollback-" + stamp(Duration.ofDays(10)), true);
                String youngRollback = plant(server, dataPath + "@rollback-"
                    + stamp(Duration.ofDays(2)).toLowerCase(Locale.ROOT), true);
                FakeHostVolumes.DESTROY_FAILS.add(stuckCopy);
                FakeHostVolumes.COPIES_UNREAD.add(logsPath);

                // 6. THE ASSERTION: the sweep deletes the copies of v2 and v3 (recorded, eight days old) and the copies
                //    ten days old; it keeps v4's copies, the young ones, the one its server refused, the other name, the
                //    plain file and everything beside logs, each counted; the folder it could not read is said by
                //    name, its app by code and name (2026-12-19: "not read 1" said nothing more).
                String app = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(applicationId))
                    + " release-copy";
                List<String> logged = new CopyOnWriteArrayList<>();
                BlastLog.LogSink previousSink = BlastLog.getLogSink();
                LogLines.captureInto(logged);
                ReleaseCopies.Swept swept;
                try {
                    swept = ReleaseCopies.sweep(List.of(applicationId));
                } finally {
                    BlastLog.setLogSink(previousSink);
                }
                assertThat(swept).as("step 6: what the sweep counts")
                    .isEqualTo(new ReleaseCopies.Swept(4, 2, 2, 1, 1, 0));
                assertThat(logged).as("step 6: the unread folder said by name, with why (2026-12-20)")
                    .contains("RELEASE COPIES: none of the copies of folder logs of " + app + " on " + server
                        + " is deleted, as they were not read - ls: cannot open directory '" + logsPath
                        + "': Permission denied");
                assertThat(List.of(releaseCopies(applicationId).stream()
                        .map(copy -> (Integer) copy.get(InstanceSnapshotModel.ID)).toList(),
                        Models.get(InstanceSnapshotModel.class).findById(ownId) != null))
                    .as("step 6: v2's and v3's copy rows gone, v4's and the operator's snapshot kept")
                    .containsExactly(recorded.subList(2, 3), true);
                List<Boolean> there = new ArrayList<>();
                for (String path : recordedPaths) {
                    there.add(Files.exists(volumes.directoryOf(server, path)));
                }
                assertThat(there).as("step 6: v2's and v3's copies gone from the server, v4's two there")
                    .containsExactly(false, false, false, false, true, true);
                assertThat(List.of(oldCopy, youngCopy, stuckCopy, otherName, plainFile, unreadCopy, oldRollback,
                        youngRollback).stream()
                        .map(path -> Files.exists(volumes.directoryOf(server, path))).toList())
                    .as("step 6: of the copies no row names, only the ones ten days old beside data are gone")
                    .containsExactly(false, true, true, true, true, true, false, true);

                // 7. An app in the trash loses nothing to this sweep: its data goes by its purge.
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(applicationId))
                    .assign(InstanceModel.DELETED_AT, Now.instant()).bypassBehaviours().updateAll();
                Now.setOffset(offset.plus(Duration.ofDays(30)));
                assertThat(ReleaseCopies.sweep(List.of(applicationId)))
                    .as("step 7: nothing swept, nothing counted").isEqualTo(new ReleaseCopies.Swept(0, 0, 0, 0, 0, 0));
                assertThat(List.of(releaseCopies(applicationId).size(),
                        Files.exists(volumes.directoryOf(server, youngCopy))))
                    .as("step 7: its copy and its row stay").containsExactly(1, true);
                Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.ID.eq(applicationId))
                    .assign(InstanceModel.DELETED_AT, null).bypassBehaviours().updateAll();

                // 8. Twenty-two days after v4, its server deleting and reading again: the daily sweep takes v4's copy
                //    and the four copies no row names that aged; the other name and the plain file stay.
                FakeHostVolumes.DESTROY_FAILS.clear();
                FakeHostVolumes.COPIES_UNREAD.clear();
                assertThat(ReleaseCopies.sweep(List.of(applicationId))).as("step 8: what aged goes")
                    .isEqualTo(new ReleaseCopies.Swept(5, 0, 2, 0, 0, 0));

                // 9. Copies no row names, as a server holds them from before the record: one release's of both
                //    folders three hours ago, its two stamps 40 ms apart, and one of data alone two hours ago. v5, v6
                //    and v7 each take a recorded copy: five releases' copies, the first counted once, so v7 deletes
                //    nothing.
                String bothData = plant(server, dataPath + "@predeploy-" + stamp(Duration.ofHours(3)), true);
                String bothLogs = plant(server, logsPath + "@predeploy-"
                    + stamp(Duration.ofHours(3).minusMillis(40)), true);
                String dataAlone = plant(server, dataPath + "@predeploy-" + stamp(Duration.ofHours(2)), true);
                List<String> unrecorded = List.of(bothData, bothLogs, dataAlone, otherName, plainFile);
                for (String tag : List.of("v5", "v6", "v7")) {
                    setSettings(applicationId, tag);
                    ApplicationReleases.converge(applicationId, Map.of());
                    drained(applicationId, "step 9 " + tag);
                }
                assertThat(List.of(releaseCopies(applicationId).size(), unrecorded.stream()
                        .map(path -> Files.exists(volumes.directoryOf(server, path))).toList()))
                    .as("step 9: five releases' copies, all kept").containsExactly(3, List.of(true, true, true, true,
                        true));

                // 10. v8 takes its copy, then its container is refused: a release that failed deletes nothing, though
                //     six releases' copies lie there now.
                setSettings(applicationId, "v8");
                daemon.failNextCreate(new IOException("no room for v8"));
                ApplicationReleases.converge(applicationId, Map.of());
                assertThat(List.of(String.valueOf((Object) latestOp(applicationId).get(ReleaseOperationModel.STATUS)),
                        releaseCopies(applicationId).size(), unrecorded.stream()
                            .map(path -> Files.exists(volumes.directoryOf(server, path))).toList()))
                    .as("step 10: failed, its copy recorded, nothing deleted")
                    .containsExactly(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), 4,
                        List.of(true, true, true, true, true));

                // 11. THE ASSERTION: v9 serves and takes its copy: seven releases' copies leave the five newest, all
                //     recorded; the three copies without a record go, said in its log; the other name and the plain
                //     file beside them stay.
                List<Integer> before = releaseCopies(applicationId).stream()
                    .map(copy -> (Integer) copy.get(InstanceSnapshotModel.ID)).toList();
                setSettings(applicationId, "v9");
                ApplicationReleases.converge(applicationId, Map.of());
                drained(applicationId, "step 11");
                List<Integer> after = releaseCopies(applicationId).stream()
                    .map(copy -> (Integer) copy.get(InstanceSnapshotModel.ID)).toList();
                assertThat(List.of(after.size(), after.containsAll(before), unrecorded.stream()
                        .map(path -> Files.exists(volumes.directoryOf(server, path))).toList()))
                    .as("step 11: THE ASSERTION, the five newest kept, the older ones gone, the foreign entries there")
                    .containsExactly(5, true, List.of(false, false, false, true, true));
                assertThat(stepLog(applicationId)).as("step 11: its log says so")
                    .contains("deleted 3 copies of kept folders older than the 5 newest releases'");

                // 12. (2026-12-18, Gobelijn: "apps busy 1" after a release that failed) v10 takes its copy and its
                //     container is refused: the release gives the app's claim back, and the app's read says why six
                //     releases' copies lie there.
                setSettings(applicationId, "v10");
                daemon.failNextCreate(new IOException("no room for v10"));
                ApplicationReleases.converge(applicationId, Map.of());
                assertThat(List.of(String.valueOf((Object) latestOp(applicationId).get(ReleaseOperationModel.STATUS)),
                        releaseCopies(applicationId).size(),
                        InstanceOperationLock.production().runIfIdle(applicationId, () -> { })))
                    .as("step 12: THE ASSERTION, failed with its copy, and the app is no operation's any more")
                    .containsExactly(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), 6, true);
                assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, applicationId, TenantConduits.operator())
                        .get("copies before releases"))
                    .as("step 12: its read says why there are more than five")
                    .contains("That is more than the 5 newest kept")
                    .contains("as a release that failed deletes none");

                // 13. THE ASSERTION: the daily sweep meets the app held by another operation; it waits for that
                //     operation instead of leaving the app for a day, deleting nothing while it is held, then deletes
                //     the oldest copy: not busy, as it was swept, and its lines name it by code and name. Red before:
                //     counted "apps busy" and left six copies until the next day's sweep; (2026-12-19) named
                //     "application 2" and never said it was swept.
                Thread sweeping = Thread.currentThread();
                CountDownLatch holding = new CountDownLatch(1);
                AtomicInteger whileHeld = new AtomicInteger(-1);
                logged.clear();
                LogLines.captureInto(logged);
                try (Racers others = Racers.named("an operation holding the app during the sweep")) {
                    Racers.Running<Object> holder = others.start("the holding operation", () -> {
                        Db.run(datasource, () -> InstanceOperationLock.production().exclusive(applicationId,
                            InstanceOperationLock.Contention.REFUSE, () -> {
                                holding.countDown();
                                Poll.until("step 13: the sweep waits for the app", Duration.ofSeconds(30),
                                    () -> InstanceOperationLock.production().isQueued(applicationId, sweeping));
                                whileHeld.set(releaseCopies(applicationId).size());
                            }));
                        return null;
                    });
                    Poll.until("step 13 anchor: the app is held", Duration.ofSeconds(30),
                        () -> holding.getCount() == 0);
                    ReleaseCopies.Swept waited = ReleaseCopies.sweep(List.of(applicationId));
                    assertThat(holder.await(Duration.ofSeconds(60)).failure())
                        .as("step 13: the holder saw the sweep wait for it").isNull();
                    assertThat(List.of(whileHeld.get(), waited, releaseCopies(applicationId).size()))
                        .as("step 13: THE ASSERTION, six copies while held, swept once the operation let go: the"
                            + " oldest copy gone, no app busy")
                        .containsExactly(6, new ReleaseCopies.Swept(1, 0, 2, 0, 0, 0), 5);
                } finally {
                    BlastLog.setLogSink(previousSink);
                }
                assertThat(logged.stream().filter(line -> line.startsWith("RELEASE COPIES: " + app)).toList())
                    .as("step 13: held and let go, said by code and name")
                    .containsExactly("RELEASE COPIES: " + app + " is held by another operation; once the other apps"
                            + " are swept, the sweep waits up to " + InstanceOperationLock.QUEUE_SECONDS
                            + " seconds for it to let go",
                        "RELEASE COPIES: " + app + " was let go; sweeping its copies now");

                // 14. (2026-12-20, Gobelijn's AP25: "not read 1" every night for its kept folder on its XFS area) A
                //     kept folder on an area whose kind takes no instant snapshot, kept before that rule, holds no
                //     release copy, as no release can take one there: swept as none without asking its server, which
                //     could not read it. A kept folder on a second btrfs area has its copies read on that area: the
                //     one ten days old goes.
                int local = HostModel.localHostId();
                int scratchArea = HostFixtures.plantArea(local, "Scratch", SCRATCH_AREA, HostFixtures.xfs());
                int secondArea = HostFixtures.plantArea(local, "Second", SECOND_AREA, HostFixtures.btrfs());
                try {
                    Row scratch = InstanceVolumes.declareOnHost(applicationId, "scratch", "/scratch", null, false,
                        null, null, null, "Scratch", false);
                    Models.get(InstanceVolumeModel.class).find()
                        .where(InstanceVolumeModel.ID.eq(scratch.get(InstanceVolumeModel.ID)))
                        .assign(InstanceVolumeModel.KEPT, true).bypassBehaviours().updateAll();
                    String mediaPath = InstanceVolumes.declareOnHost(applicationId, "media", "/media", null, false,
                        null, null, null, "Second", true).get(InstanceVolumeModel.HOST_PATH);
                    String mediaCopy = plant(server, mediaPath + "@predeploy-" + stamp(Duration.ofDays(10)), true);
                    FakeHostVolumes.COPIES_UNREAD.add(scratch.get(InstanceVolumeModel.HOST_PATH));
                    logged.clear();
                    LogLines.captureInto(logged);
                    ReleaseCopies.Swept onAreas;
                    try {
                        onAreas = ReleaseCopies.sweep(List.of(applicationId));
                    } finally {
                        BlastLog.setLogSink(previousSink);
                    }
                    assertThat(List.of(onAreas, mediaPath.startsWith(SECOND_AREA + "/"),
                            Files.exists(volumes.directoryOf(server, mediaCopy))))
                        .as("step 14: THE ASSERTION, the copy on the second area deleted, nothing unread")
                        .containsExactly(new ReleaseCopies.Swept(1, 0, 2, 0, 0, 0), true, false);
                    assertThat(logged).as("step 14: the folder on the XFS area is no folder that was not read")
                        .noneMatch(line -> line.contains("as they were not read"));
                } finally {
                    FakeHostVolumes.COPIES_UNREAD.clear();
                    Models.get(InstanceVolumeModel.class).find()
                        .where(InstanceVolumeModel.INSTANCE_ID.eq(applicationId))
                        .where(InstanceVolumeModel.NAME.in(List.of("scratch", "media"))).delete();
                    Models.get(StorageAreaModel.class).find()
                        .where(StorageAreaModel.ID.in(List.of(scratchArea, secondArea))).delete();
                }
            } finally {
                Now.setOffset(offset);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.SNAPSHOT_RETENTION, savedRetention);
                FakeHostVolumes.DESTROY_FAILS.clear();
                FakeHostVolumes.COPIES_UNREAD.clear();
                ApplicationReleases.destroyFor(applicationId);
                Models.get(InstanceSnapshotModel.class).find()
                    .where(InstanceSnapshotModel.INSTANCE_ID.eq(applicationId)).delete();
                Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.INSTANCE_ID.eq(applicationId)).delete();
                setBackend(VolumeBackend.UNCHECKED);
            }
        });
    }

    /**
     * (2027-01-02: five copies of one app held 48 of 160 GB, unseen until somebody measured) Release copies never fill
     * a storage area by themselves: once the older ones hold a tenth of it together, or it is nearly full, those a
     * newer backup holds that was read back go before their days are over, and the app's history says why. What the
     * last update needs to be undone always stays, and nothing goes without such a backup, while a restore is
     * recorded, or for a size nobody knows. What they hold is said of the app and of its server, and a roll back whose
     * copy is gone says so and names the backup.
     */
    @Test
    void releaseCopiesNeverFillAStorageAreaByThemselvesJourney() {
        Db.run(datasource, () -> {
            setBackend(HostFixtures.btrfs());
            String server = HostModel.nameOf(HostModel.localHostId());
            Row host = Models.get(HostModel.class).findById(HostModel.localHostId());
            int app = application("early-copies", "v1");
            Duration offset = Now.offset();
            try {
                String dataPath = InstanceVolumes.declareOnHost(app, "data", "/data", null, false, null, null, null,
                    null, null).get(InstanceVolumeModel.HOST_PATH);
                Path data = volumes.directoryOf(server, dataPath);
                String area = StorageAreas.first(host).root();

                // 1. Four releases each copy the folder first. The app replaced its 6000 bytes after the third copy, so
                //    the first three share what the newest no longer has: each by itself says nothing of it.
                Models.get(InstanceSnapshotModel.class).find().where(InstanceSnapshotModel.BEFORE_RELEASE.eq(true))
                    .delete();
                write(data.resolve("store"), "a".repeat(6000));
                ApplicationReleases.converge(app, Map.of());
                for (String tag : List.of("v2", "v3", "v4")) {
                    release(app, tag);
                }
                write(data.resolve("store"), "b".repeat(6000));
                release(app, "v5");
                List<Integer> copies = copyIds(app);
                assertThat(copies).as("step 1: a copy per release").hasSize(4);
                areaIs(area, 50_000, 30_000);
                assertThat(ReleaseCopies.sweep(List.of(app))).as("step 1: THE ASSERTION, without a backup none goes")
                    .isEqualTo(NOTHING);
                assertThat(List.of(releaseCopies(app).stream().map(copy -> copy.get(InstanceSnapshotModel.TOTAL_BYTES))
                    .toList(), copyIds(app))).as("step 1: each says 0 of its own")
                    .containsExactly(List.of(0L, 0L, 0L, 0L), copies);
                assertThat(List.of(MicrocopyText.say(Objects.requireNonNull(CopiesRoom.pageWords(app))),
                        McpCalls.readLines(InstanceModel.MODEL_ID, app, TenantConduits.operator())
                            .get("copies before releases"),
                        MicrocopyText.say(Objects.requireNonNull(CopiesRoom.onServer(host).get(area)))))
                    .as("step 1: THE ASSERTION, the page, the app's read and the server say what they hold together")
                    .allSatisfy(said -> assertThat(said).contains("files of 5.9 KB"));
                assertThat(MicrocopyText.say(Objects.requireNonNull(CopiesRoom.pageWords(app))))
                    .as("step 1: how many").contains("4 copies of its folders from before");
                assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, app, TenantConduits.operator())
                    .get("copies before releases")).as("step 1: and when one goes sooner")
                    .contains("the older ones hold 10% of their storage area or that area is 85% full")
                    .contains("The newest one stays");

                // 2. Backups that do not count: one not read back, one begun before the copies, one without the folder.
                Instant after = Now.instant().plusSeconds(1);
                backup(app, after, false, "data");
                backup(app, Now.instant().minus(Duration.ofHours(1)), true, "data");
                backup(app, after, true, "logs");
                assertThat(List.of(ReleaseCopies.sweep(List.of(app)), copyIds(app)))
                    .as("step 2: THE ASSERTION, none goes").containsExactly(NOTHING, copies);

                // 3. One that counts, and still none goes: while a restore is recorded, with the sizes not known and
                //    room on the area, and with the size left out by its setting.
                int good = backup(app, after, true, "data");
                settled(app, InstanceModel.STATUS_RUNNING);
                assertThat(ReleaseCopies.sweep(List.of(app))).as("step 3: a restore is recorded")
                    .isEqualTo(new ReleaseCopies.Swept(0, 0, 0, 0, 0, 1));
                settled(app, null);
                FakeHostVolumes.accounting = FakeHostVolumes.Accounting.OFF;
                assertThat(ReleaseCopies.sweep(List.of(app))).as("step 3: no size is known").isEqualTo(NOTHING);
                assertThat(List.of(MicrocopyText.say(Objects.requireNonNull(CopiesRoom.pageWords(app))),
                        MicrocopyText.say(Objects.requireNonNull(CopiesRoom.onServer(host).get(area)))))
                    .as("step 3: and said so, never as nothing").allSatisfy(said -> assertThat(said)
                        .contains("not known").doesNotContain("0 B"));
                FakeHostVolumes.accounting = FakeHostVolumes.Accounting.ON;
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.COPIES_ROOM_PERCENT, 0);
                assertThat(ReleaseCopies.sweep(List.of(app))).as("step 3: the size left out").isEqualTo(NOTHING);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.COPIES_ROOM_PERCENT, 10);
                assertThat(copyIds(app)).as("step 3: all there").isEqualTo(copies);

                // 4. THE ASSERTION: 6000 of 50000 bytes is over a tenth: the three older ones go, the newest stays, and
                //    the history says how much, of what, and by which backup.
                assertThat(ReleaseCopies.sweep(List.of(app))).as("step 4: three go")
                    .isEqualTo(new ReleaseCopies.Swept(3, 0, 0, 0, 0, 0));
                assertThat(copyIds(app)).as("step 4: the newest stays").isEqualTo(copies.subList(3, 4));
                assertThat(RecordedChanges.of(Models.get(InstanceSnapshotModel.class), copies.getLast(), ChangeOp.UPDATE))
                    .as("step 4: a count is no change of a copy").isEmpty();
                assertThat(went(app)).as("step 4: why").singleElement().satisfies(why -> assertThat(why)
                    .startsWith("3 older, as").contains("held files of 5.9 KB that the newest no longer has")
                    .contains("over 10% of").contains("Backup BK" + good).contains("was read back"));
                assertThat(ReleaseEngine.rollbackLeaves(null)).as("step 4: the last update can be undone, data too")
                    .doesNotContainKey(app);

                // 5. A release that fails takes a copy as well: the newest is then not the one the last update needs,
                //    and both stay, though the area is 90% full and a backup holds them.
                setSettings(app, "v6");
                daemon.failNextCreate(new IOException("no room for v6"));
                ApplicationReleases.converge(app, Map.of());
                int between = backup(app, Now.instant().plusSeconds(1), true, "data");
                areaIs(area, 50_000, 5_000);
                ReleaseCopies.afterBackup(app);
                assertThat(copyIds(app)).as("step 5: THE ASSERTION, the failed release's and the served one's")
                    .hasSize(2).contains(copies.get(3));

                // 6. v6 serves: its copy is the one to keep. The area is nearly full and no size is known: the two
                //    older go after the next backup, by itself, and the history does not guess what they held.
                areaIs(area, 50_000, 30_000);
                Now.setOffset(offset.plus(Duration.ofMinutes(1)));
                release(app, "v6");
                int latest = copyIds(app).getLast();
                areaIs(area, 50_000, 5_000);
                FakeHostVolumes.accounting = FakeHostVolumes.Accounting.OFF;
                ReleaseCopies.afterBackup(app);
                assertThat(copyIds(app)).as("step 6: THE ASSERTION, only the last update's stays")
                    .containsExactly(latest);
                assertThat(went(app).getLast()).as("step 6: why").startsWith("2 older, as").contains("was 90% full")
                    .contains("How much the older ones held is not known").contains("Backup BK" + between);

                // 7. That last copy deleted by a person: the roll back says its data stays and names the backup from
                //    before that release, and so does the answer of the roll back itself.
                new InstanceSnapshots().delete(latest);
                Microcopy leaves = Objects.requireNonNull(ReleaseEngine.rollbackLeaves(null).get(app));
                assertThat(MicrocopyText.say(leaves)).as("step 7: THE ASSERTION, in words")
                    .contains("no copy of them from before the release of").contains("is kept any more")
                    .contains("Backup BK" + between).contains("is the last one from before it");
                FakeHostVolumes.accounting = FakeHostVolumes.Accounting.ON;
                areaIs(area, 50_000, 30_000);
                assertThat(OperationTold.around(() -> {
                    ReleaseEngine.rollback(app, DeployTrigger.MANUAL);
                    return app;
                }).told()).as("step 7: the roll back's own answer").anySatisfy(line -> assertThat(
                    MicrocopyText.say(line)).isEqualTo(MicrocopyText.say(leaves)));
                drained(app, "step 7");
            } finally {
                Now.setOffset(offset);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.COPIES_ROOM_PERCENT, 10);
                FakeHostVolumes.accounting = FakeHostVolumes.Accounting.ON;
                FakeHostVolumes.FREE_UNDER.clear();
                FakeHostVolumes.SIZE_UNDER.clear();
                ApplicationReleases.destroyFor(app);
                Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(app)).delete();
                Models.get(InstanceSnapshotModel.class).find().where(InstanceSnapshotModel.INSTANCE_ID.eq(app))
                    .delete();
                Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(app)).delete();
                setBackend(VolumeBackend.UNCHECKED);
            }
        });
    }

    private static final ReleaseCopies.Swept NOTHING = new ReleaseCopies.Swept(0, 0, 0, 0, 0, 0);

    /** Deploys the app's next version, which copies its kept folders first, and waits until the one before let go. */
    private static void release(int app, String tag) {
        setSettings(app, tag);
        ApplicationReleases.converge(app, Map.of());
        drained(app, tag);
    }

    private static List<Integer> copyIds(int app) {
        return releaseCopies(app).stream().map(copy -> (Integer) copy.get(InstanceSnapshotModel.ID)).toList();
    }

    private static void areaIs(String root, long size, long free) {
        FakeHostVolumes.SIZE_UNDER.put(root, size);
        FakeHostVolumes.FREE_UNDER.put(root, free);
    }

    private static void settled(int app, String handsBack) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
            .assign(InstanceModel.RESTORE_SETTLED, handsBack).bypassBehaviours().updateAll();
    }

    /** @return the id of a complete backup of the app begun then, which holds one folder */
    private static int backup(int app, Instant began, boolean readBack, String folder) {
        Row backup = Models.get(InstanceBackupModel.class).createEmptyRow();
        backup.set(InstanceBackupModel.INSTANCE_ID, app);
        backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
        backup.set(InstanceBackupModel.STARTED_AT, began);
        backup.set(InstanceBackupModel.REMOTE_KEY, folder + "/" + began);
        backup.set(InstanceBackupModel.SHA256, readBack ? "a1" : null);
        backup.set(InstanceBackupModel.SUMMARY, Map.of(InstanceBackupModel.SUMMARY_HOST_VOLUMES, List.of(folder)));
        Models.get(InstanceBackupModel.class).save(backup);
        return backup.get(InstanceBackupModel.ID);
    }

    /** @return why copies of the app went early, as its history says it, oldest first */
    private static List<String> went(int app) {
        return RecordedChanges.withFact(Models.get(InstanceModel.class), app,
            HohenheimActivityAction.RELEASE_COPIES_WENT).stream().map(change -> HohenheimViolations.storedText(
                String.valueOf(change.fact(HohenheimActivityAction.RELEASE_COPIES_WENT)
                    .get(HohenheimActivityAction.REASON_KEY)))).toList();
    }

    /** A controller's death in the middle of an operation: thrown past every catch of the operation, as none runs. */
    private static final class Killed extends Error {
        Killed() {
            super("the controller was killed here");
        }
    }

    /**
     * An app's kept folders go back to how they were before a release: three releases over changing content, a copy
     * whose restore says first what it puts back and what it does not, refused before anything stops where its copy
     * cannot be established or its storage cannot put a folder back; a failure at each step of the order undone whole,
     * the app running on what it held; a controller killed at each step settled at the next boot from one moment; the
     * restore before the second release puts both folders back, keeps what they held as its way back and starts the
     * same release, and that way back, a snapshot no release made, puts them back again.
     */
    @Test
    void anAppsFoldersGoBackToBeforeAReleaseJourney() {
        Db.run(datasource, () -> {
            setBackend(HostFixtures.btrfs());
            String server = HostModel.nameOf(HostModel.localHostId());
            int applicationId = application("release-restore", "v1");
            try {
                String dataPath = InstanceVolumes.declareOnHost(applicationId, "data", "/data", null, false, null,
                    null, null, null, null).get(InstanceVolumeModel.HOST_PATH);
                String logsPath = InstanceVolumes.declareOnHost(applicationId, "logs", "/logs", null, false, null,
                    null, null, null, null).get(InstanceVolumeModel.HOST_PATH);
                InstanceVolumes.declareOnHost(applicationId, "cache", "/cache", null, false, null, null, null, null,
                    false);
                Path data = volumes.directoryOf(server, dataPath).resolve("marker.txt");
                Path logs = volumes.directoryOf(server, logsPath).resolve("log.txt");

                // 1. Three releases over changing content: copy A (before v2) holds "one", copy B (before v3) "two";
                //    "three" stands now, on v3.
                ApplicationReleases.converge(applicationId, Map.of());
                write(data, "one");
                write(logs, "log one");
                setSettings(applicationId, "v2");
                ApplicationReleases.converge(applicationId, Map.of());
                drained(applicationId, "step 1");
                write(data, "two");
                write(logs, "log two");
                setSettings(applicationId, "v3");
                ApplicationReleases.converge(applicationId, Map.of());
                drained(applicationId, "step 1");
                write(data, "three");
                write(logs, "log three");
                List<Row> copies = releaseCopies(applicationId);
                int copyA = copies.get(0).get(InstanceSnapshotModel.ID);
                int copyB = copies.get(1).get(InstanceSnapshotModel.ID);
                int v3 = servingId(applicationId);
                assertThat(copies).as("step 1 anchor: two copies").hasSize(2);

                // 2. Said before the choice, on its read as in its confirmation: which folders, from when, before which
                //    release; that the program stays; what does not come back: the folder not kept, shared folders,
                //    databases.
                String said = McpCalls.readLines(InstanceSnapshotModel.MODEL_ID, copyA, TenantConduits.operator())
                    .get("restore_puts_back");
                assertThat(said).as("step 2: its read says what the restore puts back and what not")
                    .contains("Puts data, logs of release-restore back as they were on")
                    .contains(", just before release ").contains("every file written in them since then is gone")
                    .contains("kept first, as a snapshot of its own").contains("roll_back is the program's own way back")
                    .contains("folders it does not hold (cache)").contains("shared folders (none)")
                    .contains("databases (it uses none)");

                // 3. Refused before anything stops: on ZFS by name, a copy whose place cannot be read, a person's
                //    snapshot whose copy is gone. The app runs on v3 over "three" each time.
                setBackend(HostFixtures.zfs());
                List<String> refusals = new ArrayList<>();
                refusals.add(refusalOf(() -> new InstanceSnapshots().restore(copyA)));
                setBackend(HostFixtures.btrfs());
                FakeHostVolumes.COPIES_UNREAD.add(dataPath);
                refusals.add(refusalOf(() -> new InstanceSnapshots().restore(copyA)));
                FakeHostVolumes.COPIES_UNREAD.clear();
                int gone = personsSnapshot(applicationId, server, Map.of("data", dataPath + "@gone"));
                refusals.add(refusalOf(() -> new InstanceSnapshots().restore(gone)));
                assertThat(refusals).as("step 3: each refused by name")
                    .containsExactly("volume_restore_in_place_unsound", "snapshot_copy_unread", "snapshot_missing");
                assertStanding(applicationId, v3, data, logs, "three", "log three", "step 3");

                // 4. A failure at each step of the order is undone whole: the release that does not stop, the copy
                //    of what stands that fails, the put back failing at its second folder, the start that fails.
                long before = snapshotCount(applicationId);
                daemon.refuseStopOf(FakeDockerDaemon.handleOf(v3));
                String notStopped = refusalOf(() -> new InstanceSnapshots().restore(copyA));
                daemon.allowStopOf(FakeDockerDaemon.handleOf(v3));
                assertThat(notStopped).as("step 4a: a release that did not let go refuses").isNotEqualTo("restored");
                assertStanding(applicationId, v3, data, logs, "three", "log three", "step 4a");
                FakeHostVolumes.DURING_SNAPSHOT.set(() -> {
                    throw new IllegalStateException("no room for the copy of what stands");
                });
                String noCopy = refusalOf(() -> new InstanceSnapshots().restore(copyA));
                FakeHostVolumes.DURING_REVERT.set(onceAt(logsPath, () -> {
                    throw new IllegalStateException("the put back of logs failed");
                }));
                String halfway = refusalOf(() -> new InstanceSnapshots().restore(copyA));
                FakeHostVolumes.DURING_REVERT.set(null);
                assertThat(List.of(noCopy, halfway)).as("step 4b, 4c: undone, said so")
                    .containsExactly("instance_restore_undone", "instance_restore_undone");
                assertStanding(applicationId, v3, data, logs, "three", "log three", "step 4c");
                daemon.duringNextStart(() -> {
                    throw new IllegalStateException("the release does not start on what was put back");
                });
                String notStarted = refusalOf(() -> new InstanceSnapshots().restore(copyA));
                assertThat(notStarted).as("step 4d: undone").isEqualTo("instance_restore_undone");
                assertStanding(applicationId, v3, data, logs, "three", "log three", "step 4d");
                assertThat(snapshotCount(applicationId)).as("step 4: no way back of an undone restore is left")
                    .isEqualTo(before);

                // 5. The controller killed at each step, the next boot settling it: during the copy of what stands
                //    and halfway the put back, the folders come back as they stood; once every folder is back, the
                //    restore stands, with its way back. The same release runs after each.
                FakeHostVolumes.DURING_SNAPSHOT.set(() -> {
                    throw new Killed();
                });
                bootAfterDeath(applicationId, () -> new InstanceSnapshots().restore(copyA));
                assertStanding(applicationId, v3, data, logs, "three", "log three", "step 5a");
                // 5a'. (LE8) Killed once the first folder's copy is taken, before the journal says it is whole: the
                //      journal named where it went before it was taken, so the boot removes it with the restore.
                FakeHostVolumes.DURING_SNAPSHOT.set(() -> FakeHostVolumes.DURING_SNAPSHOT.set(() -> {
                    throw new Killed();
                }));
                bootAfterDeath(applicationId, () -> new InstanceSnapshots().restore(copyA));
                assertStanding(applicationId, v3, data, logs, "three", "log three", "step 5a'");
                FakeHostVolumes.DURING_REVERT.set(onceAt(logsPath, () -> {
                    throw new Killed();
                }));
                bootAfterDeath(applicationId, () -> new InstanceSnapshots().restore(copyA));
                FakeHostVolumes.DURING_REVERT.set(null);
                assertStanding(applicationId, v3, data, logs, "three", "log three", "step 5b");
                assertThat(snapshotCount(applicationId)).as("step 5b: nothing of the way back left").isEqualTo(before);
                daemon.duringNextStart(() -> {
                    throw new Killed();
                });
                bootAfterDeath(applicationId, () -> new InstanceSnapshots().restore(copyB));
                assertStanding(applicationId, v3, data, logs, "two", "log two", "step 5c");
                assertThat(snapshotCount(applicationId)).as("step 5c: its way back kept").isEqualTo(before + 1);

                // 6. THE ASSERTION: back to before the second release. Both folders hold copy A's content, what they
                //    held is the way back the answer names, the same release v3 runs, nothing of the restore is left.
                List<String> told = OperationTold.around(() -> {
                    new InstanceSnapshots().restore(copyA);
                    return null;
                }).told().stream().map(TenantConduits.operator()::text).toList();
                assertStanding(applicationId, v3, data, logs, "one", "log one", "step 6");
                Row wayBack = Models.get(InstanceSnapshotModel.class).find()
                    .where(InstanceSnapshotModel.INSTANCE_ID.eq(applicationId))
                    .orderBy(InstanceSnapshotModel.ID, SortOrder.DESC).first();
                String wayBackCode = McpCalls.code(InstanceSnapshotModel.MODEL_ID,
                    wayBack.get(InstanceSnapshotModel.ID), TenantConduits.operator());
                assertThat(String.join("\n", told)).as("step 6: the answer, from what was read back")
                    .contains("data, logs of release-restore are back as they were on")
                    .contains("kept as snapshot " + wayBackCode + ": restore it to go back")
                    .containsPattern("data (holds [^;]+, as its copy does|is there; what it holds could not be"
                        + " counted)")
                    .containsPattern("logs (holds [^;]+, as its copy does|is there; what it holds could not be"
                        + " counted)")
                    .contains("release-restore runs again, on the same release.");
                Map<?, ?> wayBackHeld = (Map<?, ?>) wayBack.get(InstanceSnapshotModel.VOLUMES);
                assertThat(List.of(Boolean.TRUE.equals(wayBack.get(InstanceSnapshotModel.BEFORE_RELEASE)),
                        read(volumes.directoryOf(server, String.valueOf(((Map<?, ?>) wayBackHeld.get("data"))
                            .get("snapshot"))).resolve("marker.txt"))))
                    .as("step 6: the way back is a snapshot of its own holding what stood").containsExactly(false, "two");

                // 7. The way back, a snapshot no release made, puts what stood back the same way.
                new InstanceSnapshots().restore(wayBack.get(InstanceSnapshotModel.ID));
                assertStanding(applicationId, v3, data, logs, "two", "log two", "step 7");
            } finally {
                FakeHostVolumes.DURING_SNAPSHOT.set(null);
                FakeHostVolumes.DURING_REVERT.set(null);
                FakeHostVolumes.COPIES_UNREAD.clear();
                ApplicationReleases.destroyFor(applicationId);
                Models.get(InstanceSnapshotModel.class).find()
                    .where(InstanceSnapshotModel.INSTANCE_ID.eq(applicationId)).delete();
                Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.INSTANCE_ID.eq(applicationId)).delete();
                setBackend(VolumeBackend.UNCHECKED);
            }
        });
    }

    /** @return a revert hook running {@code work} at the first revert of that folder alone */
    private static Consumer<String> onceAt(String folder, Runnable work) {
        AtomicBoolean done = new AtomicBoolean();
        return path -> {
            if (path.equals(folder) && done.compareAndSet(false, true)) {
                work.run();
            }
        };
    }

    /** @return the message key a restore was refused with; "restored" when it was not */
    private static String refusalOf(Runnable restore) {
        Throwable refused = catchThrowable(restore::run);
        if (refused == null) {
            return "restored";
        }
        if (refused instanceof Violations violations) {
            return violations.all().getFirst().message().key();
        }
        if (refused instanceof DomainRefusal domain && domain.getCause() instanceof Violations violations) {
            return violations.all().getFirst().message().key();
        }
        return refused.toString();
    }

    /**
     * Asserts the app stands on the same release, running, its folders holding these texts, and no restore recorded
     * on it nor any rollback copy left beside its folders but one a snapshot row names.
     */
    private static void assertStanding(int applicationId, int release, Path data, Path logs, String dataText,
                                       String logsText, String step) {
        Row app = Models.get(InstanceModel.class).findById(applicationId);
        assertThat(List.of(servingId(applicationId), daemon.isRunning(FakeDockerDaemon.handleOf(release)),
                read(data), read(logs), String.valueOf((Object) app.get(InstanceModel.RESTORE_SETTLED)),
                Boolean.TRUE.equals(app.get(InstanceModel.RESTORE_PUT_BACK))))
            .as("%s: the same release runs over the folders as one moment left them, no restore recorded", step)
            .containsExactly(release, true, dataText, logsText, "null", false);
        Set<String> named = new HashSet<>();
        for (Row snapshot : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(applicationId)).all()) {
            if (snapshot.get(InstanceSnapshotModel.VOLUMES) instanceof Map<?, ?> inventory) {
                inventory.values().forEach(entry -> {
                    if (entry instanceof Map<?, ?> held) named.add(String.valueOf(held.get("snapshot")));
                });
            }
        }
        List<String> unnamed = new ArrayList<>();
        for (InstanceVolumes.FolderCopies folder : InstanceVolumes.copiesOf(applicationId,
                HostModel.nameOf(HostModel.localHostId()))) {
            for (VolumeOperations.FoundCopy copy : Objects.requireNonNull(folder.copies(), "its copies read")) {
                if (!named.contains(copy.path())) unnamed.add(copy.path());
            }
        }
        assertThat(unnamed).as("%s: no copy beside its folders that no snapshot row names", step).isEmpty();
    }

    /** @return how many snapshot rows the app has */
    private static long snapshotCount(int applicationId) {
        return Models.get(InstanceSnapshotModel.class).find()
            .where(InstanceSnapshotModel.INSTANCE_ID.eq(applicationId)).count();
    }

    /** @return a person's complete snapshot of the app naming these folder copies on the server */
    private static int personsSnapshot(int applicationId, String server, Map<String, String> copies) {
        Map<String, Object> inventory = new LinkedHashMap<>();
        copies.forEach((folder, copy) -> inventory.put(folder, Map.of("path", "/" + folder, "snapshot", copy,
            "server", server, "host", true)));
        Row own = Models.get(InstanceSnapshotModel.class).createEmptyRow();
        own.set(InstanceSnapshotModel.INSTANCE_ID, applicationId);
        own.set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_COMPLETE);
        own.set(InstanceSnapshotModel.NOTE, "my own");
        own.set(InstanceSnapshotModel.VOLUMES, inventory);
        Models.get(InstanceSnapshotModel.class).save(own);
        return own.get(InstanceSnapshotModel.ID);
    }

    /**
     * Runs a restore the controller dies in, then the next boot's settle: the record left as the dead process wrote
     * it, aged so the boot takes it for an earlier process's.
     */
    private static void bootAfterDeath(int applicationId, Runnable restore) {
        assertThat(catchThrowable(restore::run)).as("the controller died").isInstanceOf(Killed.class);
        FakeHostVolumes.DURING_SNAPSHOT.set(null);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(applicationId))
            .assign(InstanceModel.UPDATED_AT, Instant.parse("2020-01-01T00:00:00Z")).bypassBehaviours().updateAll();
        InstanceService.recoverInterrupted();
    }

    /** @return the copies releases recorded of an app, oldest first */
    private static List<Row> releaseCopies(int applicationId) {
        return Models.get(InstanceSnapshotModel.class).find()
            .where(InstanceSnapshotModel.INSTANCE_ID.eq(applicationId))
            .where(InstanceSnapshotModel.BEFORE_RELEASE.eq(true))
            .orderBy(InstanceSnapshotModel.ID, SortOrder.ASC).all();
    }

    /** @return a copy's stamp as a release writes it, {@code ago} before now */
    private static String stamp(Duration ago) {
        return Now.instant().minus(ago).toString().replace(':', '-').replace('.', '-');
    }

    /** Puts a folder (or a plain file) at a copy's place on the fake server, as it holds one from before. */
    private static String plant(String server, String copyPath, boolean folder) {
        Path at = volumes.directoryOf(server, copyPath);
        try {
            if (folder) {
                Files.createDirectories(at);
            } else {
                Files.createDirectories(at.getParent());
                Files.writeString(at, "not a copy");
            }
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
        return copyPath;
    }

    /**
     * Makes a release's container with the real driver on a server of its own, as its settings make it.
     *
     * @param since the release's settings as changed since
     * @return the process cap it was created with, then whether a start leaves the container as it is, by the settings
     *         it was made of and by {@code since}
     */
    private static List<Object> madeByTheDriver(int releaseId, Map<String, Object> since) {
        FakeDockerDaemon server = new FakeDockerDaemon();
        DockerInstanceRuntime driver = server.sharedBridgeDriver();
        InstanceSpec spec = new InstanceService().resolve(releaseId).spec();
        try {
            // The release's image, which its spec names by digest, is on this server as it is on the app's own.
            new DockerClient(server).ensureImage(String.valueOf(since.get("image_ref")), null);
            driver.create(spec);
            return List.of(processCapOf(server, spec.handle()), driver.createdWithLimits(spec),
                driver.createdWithLimits(new ReleaseKind().specFor(releaseId, since)));
        } catch (IOException refused) {
            throw new UncheckedIOException(refused);
        }
    }

    /** @return the process cap a container was created with, as the policy stamped it on its create body */
    private static long processCapOf(FakeDockerDaemon server, String container) {
        Map<?, ?> hostConfig = (Map<?, ?>) Objects.requireNonNull(server.createBodyOf(container), container)
            .get("HostConfig");
        return ((Number) hostConfig.get("PidsLimit")).longValue();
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

                // 6. A new memory limit (AP26's 8192 MB), shared memory size and process limit (Magpie's four browsers
                //    met the server's 512) are a change of its settings: released with them, the release's container
                //    and its pre-deploy command's both holding that /dev/shm and that cap, above the server's own.
                drained(applicationId, "step 6");
                Map<String, Object> limited = new LinkedHashMap<>(ownUser);
                limited.put("memory_limit_mb", 768);
                limited.put("shm_size_mb", 256);
                limited.put("process_limit", 2048);
                limited.put("pre_deploy_command", "migrate --up");
                Row withLimit = Models.get(InstanceModel.class).findById(applicationId);
                withLimit.set(InstanceModel.SETTINGS, limited);
                Models.get(InstanceModel.class).save(withLimit);
                assertThat(new InstanceService().deployTelling(applicationId, DeployTrigger.MANUAL).unchanged())
                    .as("step 6: a limit is a change").isNull();
                int fifth = servingId(applicationId);
                assertThat(List.of(fifth != fourth, String.valueOf(ApplicationReleases.storedSettings(
                        Models.get(InstanceModel.class).findById(fifth)).get("memory_limit_mb"))))
                    .as("step 6: a new release carries the limit").containsExactly(true, "768");
                assertThat(daemon.tmpfsOf(FakeDockerDaemon.handleOf(fifth)))
                    .as("step 6: its container's shared memory").isEqualTo(Map.of("/dev/shm", 256L * 1024 * 1024));
                assertThat(String.valueOf(daemon.createBodyOf(FakeDockerDaemon.handleOf(fifth) + "-predeploy")))
                    .as("step 6: and its pre-deploy command's").contains("Target=/dev/shm", "SizeBytes=268435456");
                Map<String, Object> takenAway = new LinkedHashMap<>(InstanceModel.settingsOf(
                    Models.get(InstanceModel.class).findById(fifth)));
                takenAway.remove("process_limit");
                assertThat(List.of(processCapOf(daemon, FakeDockerDaemon.handleOf(fifth) + "-predeploy"),
                        madeByTheDriver(fifth, takenAway)))
                    .as("step 6: THE ASSERTION, both containers are made with exactly the app's process limit, which"
                        + " its next start leaves as it is, and makes again once it was taken away; red before"
                        + " 2026-12-24, both at the server's 512")
                    .isEqualTo(List.of(2048L, List.of(2048L, true, false)));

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
                // Its drain settles before the app goes: a release still draining holds the app (red before, run 50).
                drained(applicationId, "step 12");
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

    /** The shells installed before {@link #localServerReads} first read it, null for none. */
    private static HostShell.Shells shellsBefore;

    /** Whether {@link #localServerReads} has its shells installed. */
    private static boolean readsInstalled;

    /**
     * Reads the local server's devices from {@code shell}, its other shell work its real one's; null puts back the
     * shells and the capabilities it had.
     *
     * AIDEV-NOTE: the shells before are often none (null), which a put back restores too: an install kept past this
     * class read the controller's own machine as root to every later class of its JVM (RB2: InstanceBackupsTest's
     * storage area, refused as "not mounted" by the root branch). The stand-in answers as its real shell does.
     */
    private static void localServerReads(String shell) {
        Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
        if (shell == null) {
            if (readsInstalled) {
                HostShell.SHELLS.restoreInstalled(shellsBefore);
                local.set(HostModel.CAPABILITIES, capabilitiesBefore);
                Models.get(HostModel.class).save(local);
                shellsBefore = null;
                readsInstalled = false;
            }
            return;
        }
        shellsBefore = HostShell.SHELLS.installed();
        readsInstalled = true;
        capabilitiesBefore = local.get(HostModel.CAPABILITIES);
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell.SHELLS.install(server -> {
            HostShell own = real.of(server);
            return new HostShell() {
                @Override
                public HostShell.@NonNull Result run(@NonNull String script, long timeoutSeconds) {
                    return script.contains("'@@nodes'") ? new HostShell.Result(0, shell)
                        : own.run(script, timeoutSeconds);
                }

                @Override
                public boolean elevated() {
                    return own.elevated();
                }

                @Override
                public @NonNull String machine() {
                    return own.machine();
                }
            };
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
        setSettings(applicationId, settingsFor(tag));
    }

    private static void setSettings(int applicationId, Map<String, Object> settings) {
        Row application = Models.get(InstanceModel.class).findById(applicationId);
        application.set(InstanceModel.SETTINGS, settings);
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
