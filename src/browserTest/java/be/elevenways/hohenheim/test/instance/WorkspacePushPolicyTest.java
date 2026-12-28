package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.host.HostLeases;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.RuntimeImages;
import be.elevenways.hohenheim.server.instance.WorkspaceBuilds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.testsupport.text.InOrder;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.hohenheim.server.ControllerScope;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * WHO asked decides whether a deploy may start a workload nobody currently wants running.
 *
 * AIDEV-NOTE: the defect. {@code InstanceService.deploy} ends by bringing the workload up
 * ({@code WorkspaceBuilds.ensureRunning}), which is right for a person pressing Deploy and
 * wrong for a forge webhook: an operator who stopped a workspace decided something about
 * their host's resources, and a stranger's {@code git push} undoing that spends someone
 * else's machine. The whole journey below runs the PRODUCTION deploy verb -- only the
 * daemon behind it is fake.
 */
class WorkspacePushPolicyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;
    private static int hostId;
    private static FakeWorkspaceDaemon daemon;
    private static Integer savedUidBase;

    @BeforeAll
    static void setUp() throws Exception {
        BackupLaneFixture fixture = BackupLaneFixture.install(APP.database());
        datasource = fixture.datasource;
        hostId = fixture.hostId;
        savedUidBase = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Storage.VOLUME_UID_BASE);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_UID_BASE, 200000);
        daemon = FakeWorkspaceDaemon.install();
    }

    @AfterAll
    static void tearDown() {
        FakeWorkspaceDaemon.uninstall();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_UID_BASE,
            savedUidBase);
        BackupLaneFixture.uninstall();
    }

    /**
     * A push must not resurrect a workspace an operator stopped -- and must still say, on
     * the record, that it arrived and what was decided about it.
     */
    @Test
    void aWebhookDeployOfAStoppedWorkspaceRecordsItselfAndStartsNothing() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int id = workspace("push-policy");
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);

            // 1. A MANUAL deploy of a workspace that has never run brings it up and
            //    deploys its source -- the behaviour the trigger policy must not break.
            WorkspaceBuilds.Outcome manual =
                new WorkspaceBuilds(service).deploy(id, null, null, DeployTrigger.MANUAL);
            assertThat(manual.commitSha())
                .as("step 1: a manual deploy checks the source out")
                .isEqualTo(FakeWorkspaceDaemon.COMMIT);
            assertThat(daemon.isRunning(handle))
                .as("step 1: and leaves the workspace running")
                .isTrue();

            // 2. The operator stops it. That is an intention about their own host.
            service.stop(id);
            assertThat(daemon.isRunning(handle))
                .as("step 2: the operator's stop settles at the daemon")
                .isFalse();

            // 3. THE DEFECT: someone else pushes. The deploy is refused BY NAME, and the
            //    refusal says what was decided rather than blaming a failure.
            Throwable pushed = catchThrowable(() -> new WorkspaceBuilds(service)
                .deploy(id, null, null, DeployTrigger.WEBHOOK));
            assertThat(pushed)
                .as("step 3: a push does not start a workspace someone stopped")
                .isInstanceOf(Violations.class)
                .hasMessageContaining("push_does_not_start_stopped_workload")
                .as("step 3: and names the workspace it is talking about")
                .hasMessageContaining("push-policy");
            assertThat(daemon.isRunning(handle))
                .as("step 3: nothing was started, so nothing was spent")
                .isFalse();

            // 4. The push is nonetheless VISIBLE: the durable operation row says it
            //    arrived, that it was REFUSED rather than broken, and why.
            Row operation = lastOperation(id);
            assertThat((String) operation.get(BuildOperationModel.STATUS))
                .as("step 4: recorded as refused, not as a failure and not as a success")
                .isEqualTo(BuildOperationModel.LIFECYCLE.stored(OperationStatus.REFUSED));
            assertThat((String) operation.get(BuildOperationModel.FAILURE_REASON))
                .as("step 4: carrying the decision in words a user can act on, not a"
                    + " violation key")
                .contains("push-policy")
                .contains("git push")
                .doesNotContain("push_does_not_start_stopped_workload");
            assertThat((String) operation.get(BuildOperationModel.LOG))
                .as("step 4: and the deploy log states it too")
                .contains("not deployed:");

            // 5. FALSIFIED on the TRIGGER, with the state held constant: the identical
            //    call from a person, against the same stopped workspace, starts it.
            WorkspaceBuilds.Outcome byHand =
                new WorkspaceBuilds(service).deploy(id, null, null, DeployTrigger.MANUAL);
            assertThat(byHand.status().running())
                .as("step 5: a manual deploy of the same stopped workspace starts it")
                .isTrue();
            assertThat((String) lastOperation(id).get(BuildOperationModel.STATUS))
                .as("step 5: and records an ordinary success")
                .isEqualTo(BuildOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));

            // 6. FALSIFIED on the STATE, with the trigger held constant: the webhook lane
            //    is untouched for a workspace that is running -- the ordinary push.
            WorkspaceBuilds.Outcome push = new WorkspaceBuilds(service)
                .deploy(id, null, null, DeployTrigger.WEBHOOK);
            assertThat(push.commitSha())
                .as("step 6: a push to a RUNNING workspace deploys exactly as before")
                .isEqualTo(FakeWorkspaceDaemon.COMMIT);
            assertThat((String) lastOperation(id).get(BuildOperationModel.STATUS))
                .as("step 6: and succeeds")
                .isEqualTo(BuildOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
        });
    }

    /**
     * "The daemon says it is down" and "I could not ask the daemon" are different answers,
     * and only the first is an operator's intention.
     */
    @Test
    void anUnreachableHostIsNeverReadAsAnOperatorsStop() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int id = workspace("push-unreachable");

            // 1. Bring it up by hand first, so the record is an ordinary running one.
            new WorkspaceBuilds(service).deploy(id, null, null, DeployTrigger.MANUAL);

            // 2. The host becomes unaddressable. A push arrives.
            daemon.setUnreachable(true);
            Throwable pushed = catchThrowable(() -> new WorkspaceBuilds(service)
                .deploy(id, null, null, DeployTrigger.WEBHOOK));

            // 3. It must NOT be told "you stopped this workspace": an unreachable daemon
            //    is not evidence that anybody stopped anything.
            assertThat(pushed)
                .as("step 3: the push fails, because nothing could be done")
                .isInstanceOf(Violations.class);
            assertThat(String.valueOf(pushed.getMessage()))
                .as("step 3: but never with the trigger policy's refusal")
                .doesNotContain("push_does_not_start_stopped_workload");

            // 4. And it is recorded as a FAILURE, which is what it is -- the refused
            //    status is reserved for a decision, never for a broken host.
            assertThat((String) lastOperation(id).get(BuildOperationModel.STATUS))
                .as("step 4: an unreachable host records a failure, not a refusal")
                .isEqualTo(BuildOperationModel.LIFECYCLE.stored(OperationStatus.FAILED));

            daemon.setUnreachable(false);
        });
    }

    /**
     * A deploy's record reads finished only once the deploy let go of the workspace: a client that waits for its
     * outcome and stops the workspace at once is never refused by the deploy it just read about.
     */
    @Test
    void aDeployReadsFinishedOnlyOnceItLetGoOfTheWorkspace() throws Exception {
        InstanceService service = new InstanceService();
        InstanceOperationLock claims = InstanceOperationLock.of(HostLeases.production());
        int[] id = new int[1];
        Db.run(datasource, () -> {
            id[0] = workspace("push-settling");

            // 1. A deploy run under a claim its caller still holds, as a crash restart or a backup runs it: while the
            //    claim is held, its record reads in flight.
            claims.exclusive(id[0], InstanceOperationLock.Contention.QUEUE, () -> {
                new WorkspaceBuilds(service).deploy(id[0], null, null, DeployTrigger.MANUAL);
                assertThat((String) lastOperation(id[0]).get(BuildOperationModel.STATUS))
                    .as("step 1: a deploy whose claim is still held has not finished")
                    .isEqualTo(BuildOperationModel.LIFECYCLE.stored(OperationStatus.RUNNING));
            });

            // 2. The claim let go: the record reads succeeded, and nothing holds the workspace.
            assertThat((String) lastOperation(id[0]).get(BuildOperationModel.STATUS))
                .as("step 2: succeeded once the claim let go")
                .isEqualTo(BuildOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
            assertThat(claims.runIfIdle(id[0], () -> { })).as("step 2: and the workspace is idle").isTrue();
        });

        // 3. A second deploy runs on its own thread. A client waits for its record to read succeeded and stops the
        //    workspace at once: the stop, which refuses a busy record, is admitted.
        int[] before = new int[1];
        Db.run(datasource, () -> before[0] = lastOperation(id[0]).get(BuildOperationModel.ID));
        try (Racers racers = Racers.named("a deploy and the client acting on its outcome")) {
            Racers.Running<WorkspaceBuilds.Outcome> deploying = racers.start("the second deploy", () ->
                Db.supply(datasource, () -> new WorkspaceBuilds(service).deploy(id[0], null, null,
                    DeployTrigger.MANUAL)));
            Db.run(datasource, () -> {
                Poll.until("step 3: the second deploy reads succeeded", Duration.ofSeconds(30), () -> {
                    Row latest = lastOperation(id[0]);
                    return latest.get(BuildOperationModel.ID) != before[0]
                        && BuildOperationModel.LIFECYCLE.is(latest.get(BuildOperationModel.STATUS),
                            OperationStatus.SUCCEEDED);
                });
                service.stop(id[0]);
                assertThat((String) Models.get(InstanceModel.class).findById(id[0]).get(InstanceModel.STATUS))
                    .as("step 3: the stop right after succeeded ran").isEqualTo(InstanceModel.STATUS_STOPPED);
            });
            assertThat(deploying.await(Duration.ofSeconds(30)).value())
                .as("step 3: the deploy itself succeeded").isNotNull();
        }
    }

    /**
     * The stored reason word reads back onto its member, and anything else fails CLOSED.
     *
     * AIDEV-NOTE: {@code of} used to be the vocabulary's ENTRY point -- every surface
     * passed a free string and this method classified it, answering SYSTEM (the permissive
     * member) for anything it did not recognise. The surfaces now pass MEMBERS, so this is
     * the storage-boundary parser and nothing else; what it reads is a word that was
     * WRITTEN by {@link DeployTrigger#word()}, and a word that was not is unattributable
     * rather than trusted.
     */
    @Test
    void theStoredReasonWordReadsBackAndAnUnknownOneFailsClosed() {
        // 1. The words the shipped surfaces record, and what each decides.
        assertThat(DeployTrigger.of("manual"))
            .as("step 1: the row action's word")
            .isEqualTo(DeployTrigger.MANUAL);
        assertThat(DeployTrigger.of("webhook"))
            .as("step 1: and the forge webhook's")
            .isEqualTo(DeployTrigger.WEBHOOK);
        assertThat(DeployTrigger.of("api"))
            .as("step 1: and the automation API's, which stays its own word")
            .isEqualTo(DeployTrigger.API);
        assertThat(DeployTrigger.WEBHOOK.startsStoppedWorkload())
            .as("step 1: only the webhook is barred from starting a stopped workload")
            .isFalse();

        // 2. The funnel's own default reason resolves, so a deploy that names no trigger
        //    is control-plane convergence and keeps starting what it converges. The stack
        //    adoption lane is one of those: it reaches the funnel with no word at all.
        assertThat(DeployTrigger.of(InstanceService.DEFAULT_DEPLOY_REASON))
            .as("step 2: the default reason is the system trigger")
            .isEqualTo(DeployTrigger.SYSTEM);
        assertThat(DeployTrigger.SYSTEM.startsStoppedWorkload())
            .as("step 2: which may start what it is converging")
            .isTrue();
        assertThat(DeployTrigger.MANUAL.startsStoppedWorkload()
                && DeployTrigger.API.startsStoppedWorkload())
            .as("step 2: and so may a person and an API key holder who asked")
            .isTrue();

        // 3. THE FAIL-CLOSED HALF: an unrecognised word buys NO permission. It used to buy
        //    the permissive classification, so a typo, a renamed member or a new surface
        //    spelling its own word silently earned the right to start a stopped workload.
        assertThat(DeployTrigger.of("adoption").startsStoppedWorkload())
            .as("step 3: an undeclared word may not start a stopped workload")
            .isFalse();
        assertThat(DeployTrigger.of(null).startsStoppedWorkload())
            .as("step 3: and neither may no word at all")
            .isFalse();
        assertThat(DeployTrigger.of("  WEBHOOK  "))
            .as("step 3: while a known word is still read through whitespace and case")
            .isEqualTo(DeployTrigger.WEBHOOK);
    }

    /**
     * A power start tells the truth: a stopped workspace whose build now fails comes back up with the checkout it has
     * and no build, and a first start whose build fails answers the failure over a workspace left down.
     */
    @Test
    void aStartNeverAnswersAFailureOverAWorkspaceThatRuns() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int id = FakeWorkspaceDaemon.sourceWorkspace("start-truth", hostId, "make");
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            try {
                // 1. Its first start deploys its source, as before.
                daemon.buildExitCode = 0;
                assertThat(service.start(id, DeployTrigger.API).running()).as("step 1: the first start runs it")
                    .isTrue();
                int operations = operationCount(id);

                // 2. Stopped, its build now failing: a start brings it back without a checkout or a build.
                service.stop(id);
                daemon.buildExitCode = 1;
                int execs = daemon.execs.size();
                assertThat(service.start(id, DeployTrigger.API).running()).as("step 2: started, no failure answered")
                    .isTrue();
                assertThat(daemon.isRunning(handle)).as("step 2: it runs").isTrue();
                assertThat(daemon.execs).as("step 2: nothing was checked out or built").hasSize(execs);
                assertThat(operationCount(id)).as("step 2: no deploy was recorded").isEqualTo(operations);
                assertThat((String) Models.get(InstanceModel.class).findById(id).get(InstanceModel.STATUS))
                    .as("step 2: the record reads running").isEqualTo(InstanceModel.STATUS_RUNNING);

                // 3. A workspace that never ran, whose build fails: its start answers the failure and leaves it down.
                int fresh = FakeWorkspaceDaemon.sourceWorkspace("start-truth-fresh", hostId, "make");
                Throwable failed = catchThrowable(() -> service.start(fresh, DeployTrigger.API));
                assertThat(failed).as("step 3: the failed build is answered").isInstanceOf(Violations.class)
                    .hasMessageContaining("workspace_build_failed");
                assertThat(daemon.isRunning(ControllerScope.handle(ControllerScope.KIND_INSTANCE, fresh)))
                    .as("step 3: the container brought up for its checkout is down again").isFalse();
                assertThat((String) Models.get(InstanceModel.class).findById(fresh).get(InstanceModel.STATUS))
                    .as("step 3: and the record does not read running")
                    .isNotEqualTo(InstanceModel.STATUS_RUNNING);
            } finally {
                daemon.buildExitCode = 0;
            }
        });
    }

    /**
     * A workspace stops only once all its deploy can make ready is ready, and a deploy whose image cannot be built
     * leaves it running as it was; a restart keeps the image and the checkout it has (Robbedoes, 2026-12-28: a site
     * was down for two minutes while its restart built the runtime image).
     */
    @Test
    void aWorkspaceStopsOnlyOnceWhatItsDeployNeedsIsReady() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int id = FakeWorkspaceDaemon.sourceWorkspace("ready-first", hostId, "make");
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            try {
                service.deploy(id, DeployTrigger.MANUAL);
                String first = daemon.lastCreated().image();

                // 1. Its runtime image has a newer version this host never built. A restart keeps the image and the
                //    checkout it has, and says that the newer one waits. Red on 78b839256: stopped, built, deployed.
                String second = runtimeImageVersion(id, 2);
                daemon.lifecycle.clear();
                int execs = daemon.execs.size();
                List<Microcopy> told = OperationTold.around(() -> {
                    service.restart(id, DeployTrigger.MANUAL);
                    return null;
                }).told();
                assertThat(daemon.lifecycle).as("step 1: THE ASSERTION, away for the stop, the create and the start")
                    .containsExactly("stop", "create:" + first, "start");
                assertThat(daemon.execs).as("step 1: nothing was checked out or built").hasSize(execs);
                assertThat(told).as("step 1: and the person reads what waits").extracting(Microcopy::key)
                    .containsExactly("container_kept_its_image");

                // 2. A deploy takes it: built while the workspace runs, then the checkout and the build inside it, then
                //    the stop. Its log names them in that order.
                daemon.lifecycle.clear();
                service.deploy(id, DeployTrigger.MANUAL);
                assertThat(daemon.lifecycle).as("step 2: THE ASSERTION, ready before it stopped")
                    .containsExactly("build:" + second, "stop", "create:" + second, "start");
                InOrder.assertThat((String) lastOperation(id).get(BuildOperationModel.LOG))
                    .as("step 2: said in that order").contains("building the runtime image",
                        "built the runtime image", "build output",
                        "restarting on what was deployed");

                // 3. The next version cannot be built: the deploy is refused in the build's words and nothing of the
                //    workspace was touched, its checkout included.
                String third = runtimeImageVersion(id, 3);
                daemon.lifecycle.clear();
                int before = daemon.execs.size();
                daemon.failImageBuild = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("runtime_image_build_failed")
                    .withArg("name", "node-22").withArg("reason", "the disk is full"));
                assertThat(catchThrowable(() -> service.deploy(id, DeployTrigger.MANUAL))).as("step 3: refused")
                    .isInstanceOf(Violations.class).hasMessageContaining("runtime_image_build_failed");
                assertThat(daemon.lifecycle).as("step 3: THE ASSERTION, it never stopped")
                    .containsExactly("build:" + third);
                assertThat(daemon.isRunning(handle)).as("step 3: it runs").isTrue();
                assertThat(daemon.execs).as("step 3: its checkout is as it was").hasSize(before);
                assertThat((String) Models.get(InstanceModel.class).findById(id).get(InstanceModel.STATUS))
                    .as("step 3: and reads so").isEqualTo(InstanceModel.STATUS_RUNNING);
                Row refused = lastOperation(id);
                assertThat((String) refused.get(BuildOperationModel.STATUS)).as("step 3: the deploy reads failed")
                    .isEqualTo(BuildOperationModel.LIFECYCLE.stored(OperationStatus.FAILED));
                assertThat((String) refused.get(BuildOperationModel.FAILURE_REASON)).as("step 3: and why")
                    .contains("the disk is full");

                // 4. Stopped, it starts from the image it has: no build is tried.
                service.stop(id);
                daemon.lifecycle.clear();
                assertThat(service.start(id, DeployTrigger.MANUAL).running()).as("step 4: it runs again").isTrue();
                assertThat(daemon.lifecycle).as("step 4: on the image it has")
                    .containsExactly("create:" + second, "start");
            } finally {
                daemon.failImageBuild = null;
                runtimeImageVersion(id, 1);
            }
        });
    }

    /** Gives the workspace's runtime image another version's tag. @return the reference its host runs it as */
    private static String runtimeImageVersion(int instanceId, int version) {
        Row image = RuntimeImages.declaredBy(Models.get(InstanceModel.class).findById(instanceId));
        image.set(RuntimeImageModel.DOCKER_IMAGE, "hohenheim/node-22:" + version);
        image.set(RuntimeImageModel.INCUS_IMAGE, "hohenheim/node-22" + (version == 1 ? "" : "-" + version));
        Models.get(RuntimeImageModel.class).save(image);
        return new InstanceService().resolve(instanceId).spec().image();
    }

    private static int operationCount(int instanceId) {
        return (int) Models.get(BuildOperationModel.class).find()
            .where(BuildOperationModel.FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(BuildOperationModel.FOR_ID.eq(instanceId))
            .count();
    }

    private static Row lastOperation(int instanceId) {
        List<Row> rows = Models.get(BuildOperationModel.class).find()
            .where(BuildOperationModel.FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(BuildOperationModel.FOR_ID.eq(instanceId))
            .orderBy(BuildOperationModel.ID, SortOrder.DESC)
            .all();
        assertThat(rows).as("the deploy recorded a build operation").isNotEmpty();
        return rows.get(0);
    }

    /** A source-declaring workspace on the fixture host, with no port to publish. */
    private static int workspace(String name) {
        return FakeWorkspaceDaemon.sourceWorkspace(name, hostId, null);
    }
}
