package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.zenit.test.support.LeaseObservations;
import be.elevenways.zenit.test.support.EndpointConduit;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.InstanceOperations.PowerResult;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.server.api.ApiConduits;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.operation.OperationInvocation;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.zenit.common.security.SystemPurpose;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.conduit.ConduitAttributes;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationResult;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.operation.PlacementSurface;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.RecordCapabilityRules;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRunModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepRunModel;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.common.task.record.StepStatus;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.task.record.RecordScheduleTestSupport;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Hohenheim's start, stop, restart, backup and snapshot are
 * operations, run from a schedule step and from the API route through one pipeline. Stored power steps keep running,
 * a restart holds one lock, the trigger names the surface that asked, and the services write the activity rows.
 *
 * AIDEV-NOTE: daemon-free, over the backup lane's fake native kind. The API surface is driven through the pipeline
 * exactly as {@code InstanceApi}'s routes build their request; the HTTP wire itself is pinned by
 * {@code TenantInstanceApiTest}, which stays unchanged.
 */
class InstancePowerOperationsTest {
    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final SystemPurpose OTHER_SYSTEM_WORK = SystemPurpose.declare(
        Identifier.of("hohenheim_test", "other_power_work"));

    private static SqlDatasource datasource;
    private static BackupLaneFixture fixture;
    private static UUID tenantId;

    /** A rival's operation; platform threads, as an operation waits for SQLite's lock in native code. */
    private final JobRunner rivals = JobRunner.create("power-rivals");

    @BeforeAll
    static void setUp() throws Exception {
        fixture = BackupLaneFixture.install(APP.database());
        datasource = fixture.datasource;
        Db.run(datasource, () -> tenantId = ApiSupport.user("power-ops@surface.test", "Power Operator"));
    }

    @AfterAll
    static void tearDown() {
        FakeNativeDaemons.DURING_START.set(null);
        BackupLaneFixture.uninstall();
    }

    @AfterEach
    void stopRivals() {
        this.rivals.shutdownNow();
    }

    @Test
    void anInProgressRefusalKeepsTheCoreEdgeAnswer() {
        DomainRefusal refusal = new DomainRefusal(ZenitRefusalReason.IN_PROGRESS, "another command is running");
        EndpointConduit conduit = answering();
        assertThatThrownBy(() -> ApiConduits.refusal(conduit, refusal))
            .as("an unmapped core refusal reaches core unchanged").isSameAs(refusal);
        assertThat(conduit.statusWrites).as("the frozen API adapter writes no replacement status").isEmpty();
    }

    @Test
    void aBackupDuringAReleaseDeployKeepsItsFrozenInProgressBody() {
        Db.run(datasource, () -> {
            var localHost = HostFixtures.captureLocal();
            try {
                // 1. Release-managed instances require Docker; use the shared admitted local-host fixture.
                HostFixtures.makeLocalPlaceable(16L * 1024);
                // A stored record keeps its kind (only kindChangesOf may change it), so the release-managed record
                // is created with that kind rather than re-kinded from the fixture's fake one.
                Row row = Models.get(InstanceModel.class).createEmptyRow();
                row.set(InstanceModel.NAME, "backup-deploy-target");
                row.set(InstanceModel.KIND, InstanceKinds.kindsWhere(handler -> handler.releaseManaged()).getFirst());
                row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
                row.set(InstanceModel.BACKUP_TARGET_ID, fixture.targetId);
                Models.get(InstanceModel.class).save(row);
                int id = row.get(InstanceModel.ID);
                for (String capability : List.of(HohenheimCapabilities.VIEW, HohenheimCapabilities.BACKUPS)) {
                    RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, id, capability, true);
                }
                AccessContext tenant = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(tenantId,
                        "Power Operator")));
                // The backup's command holds no claim of the app (its copies may be sent for hours): its capture asks
                // for the app's own claim, the one the deploy holds.
                String claim = InstanceOperations.KEYS.key(id);
                assertThat(InstanceOperations.BACKUP.command().leaseKey().apply(
                    new OperationInvocation(InstanceOperations.BACKUP.id(), List.of(String.valueOf(id)),
                        null, null, null, Map.of())))
                    .as("step 1: a backup's command never holds the claim a deploy asks for").isNotEqualTo(claim);
                AtomicReference<Throwable> refused = new AtomicReference<>();
                InstanceOperationLock.production().exclusive(id, InstanceOperationLock.Contention.REFUSE, () -> {
                    // The backup waits its moment for the deploy's claim, passing on the moved clock; one queueing for
                    // an hour, as a schedule's does, would not finish, and outwaited would fail.
                    Throwable thrown = catchThrowable(() -> LeaseObservations.outwaited(Leases.of(datasource),
                        claim, () -> Db.supply(datasource, () -> api(InstanceOperations.BACKUP, tenant, id))));
                    assertThat(thrown)
                            .as("step 2: the API refuses after the normal wait, never queues for an hour")
                        .isNotInstanceOf(AssertionError.class);
                    refused.set(thrown);
                });
                // 2. The deploy's claim refuses it as the service refuses a busy app, in the frozen instance wire answer.
                assertThat(refused.get()).as("step 2: a live deploy is contention, not a crash")
                    .isInstanceOfSatisfying(Violations.class, refusal ->
                        assertThat(InstanceOperationLock.refusedAsBusy(refusal)).isTrue());
                EndpointConduit conduit = answering();
                String body = Json.stringify(ApiConduits.refusal(conduit,
                        (Violations) refused.get()).get());
                assertThat(conduit.status).as("step 2: the instance wire remains a 422 refusal").isEqualTo(422);
                assertThat(body).as("step 2: backup during deploy has the byte-identical instance in-progress body")
                    .isEqualTo(
                    "{\"status\":422,\"code\":\"instance_operation_in_progress\",\"message\":\"Another operation on "
                        + "app backup-deploy-target is still running; try again when it has "
                        + "finished\",\"violations\":[{\"code\":"
                        + "\"instance_operation_in_progress\",\"message\":\"Another operation on app "
                        + "backup-deploy-target is still "
                        + "running; try again when it has finished\"}]}");
            } finally {
                localHost.restore();
            }
        });
    }

    @Test
    void scheduledSystemSubjectsHaveAnExplicitAudience() {
        Db.run(datasource, () -> {
            int instanceId = BackupLaneFixture.instanceRecord("system-source-target", fixture.hostId);
            int scheduleId = schedule(instanceId, "declared system stop", null);
            // 1. Every instance operation placed on schedules binds the same explicit system source.
            for (Operation<Row, ?, ?> operation : List.of(InstanceOperations.START, InstanceOperations.STOP,
                    InstanceOperations.RESTART, InstanceOperations.BACKUP, InstanceOperations.SNAPSHOT,
                    InstanceOperations.CONSOLE_COMMAND, InstanceOperations.APP_UPDATE)) {
                Row subject = RecordScheduleTestSupport.asScheduleStep(() -> OperationRequest.of(operation,
                        ZenitPlacementSurface.SCHEDULE_STEP).asSystem(ExecutionIdentity.current(), null)
                    .subjectKeys(List.of(String.valueOf(instanceId)))
                    .loadSubjects().getFirst());
                assertThat(subject.get(InstanceModel.ID)).as("1: system loads the subject of %s", operation.id())
                    .isEqualTo(instanceId);
                assertThatThrownBy(() -> OperationRequest.of(operation, ZenitPlacementSurface.SCHEDULE_STEP)
                    .caller(AccessContext.anonymous()).subjectKeys(List.of(String.valueOf(instanceId))).loadSubjects())
                    .as("1: anonymous gets no subject of %s", operation.id())
                    .isInstanceOfSatisfying(DomainRefusal.class,
                        refusal -> assertThat(refusal.reason()).isSameAs(ZenitRefusalReason.NOT_FOUND));
                assertThatThrownBy(() -> OperationRequest.of(operation, ZenitPlacementSurface.SCHEDULE_STEP)
                    .asSystem(ExecutionIdentity.system(OTHER_SYSTEM_WORK), null)
                    .subjectKeys(List.of(String.valueOf(instanceId))).loadSubjects())
                    .as("1: another system purpose gets no subject of %s", operation.id())
                    .isInstanceOfSatisfying(DomainRefusal.class,
                        refusal -> assertThat(refusal.reason()).isSameAs(ZenitRefusalReason.NOT_FOUND));
            }

            // 2. A schedule with no run_as executes, not just its subject-loading probe.
            new InstanceService().deploy(instanceId);
            assertThat(Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS))
                .as("2: the fixture has a deployed workload and its host fence")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            step(scheduleId, InstanceOperations.STOP, null, StepFailurePolicy.ABORT);
            Row run = new RecordSchedules(datasource).runNow(scheduleId);
            Row stopped = stepRuns(run).getFirst();
            assertThat(stopped.get(RecordScheduleStepRunModel.STATUS))
                .as("2: the system stop loaded and executed its subject; error: %s",
                    stopped.get(RecordScheduleStepRunModel.ERROR)).isEqualTo(StepStatus.OK.storageKey());
            assertThat(Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS))
                .as("2: the system operation stopped the deployed workload").isEqualTo(InstanceModel.STATUS_STOPPED);
        });
    }

    @Test
    void theInstanceOperationsRunFromEverySurfaceJourney() {
        Db.run(datasource, () -> {
            int instanceId = BackupLaneFixture.instanceRecord("ops-target", fixture.hostId);
            for (String capability : List.of(HohenheimCapabilities.VIEW, HohenheimCapabilities.POWER,
                HohenheimCapabilities.BACKUPS, HohenheimCapabilities.SNAPSHOTS)) {
                RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId, capability,
                    true);
            }
            AccessContext tenant = AccessContext.of(TenantConduits.stubFor(
                new UserPrincipal(tenantId, "Power Operator")));
            assertThat(RecordCapabilityRules.of(InstanceModel.MODEL_ID).visibilityCapability())
                .as("instances declare their existing view capability for concealment")
                .isEqualTo(HohenheimCapabilities.VIEW);

            // 1. A scheduled restart runs through the operation, as the schedule's run_as principal, under the
            //    schedule trigger, and the service records its two halves.
            new InstanceService().deploy(instanceId);
            int stoppedBefore = activity(instanceId, HohenheimActivityAction.STOPPED);
            int deployedBefore = activity(instanceId, HohenheimActivityAction.DEPLOYED);
            int restartSchedule = schedule(instanceId, "scheduled restart", tenantId);
            step(restartSchedule, InstanceOperations.RESTART, null, StepFailurePolicy.ABORT);
            Row restartRun = new RecordSchedules(datasource).runNow(restartSchedule);
            Row restartStep = stepRuns(restartRun).get(0);
            assertThat(restartStep.get(RecordScheduleStepRunModel.STATUS)).as("step 1: the scheduled restart ran")
                .isEqualTo(StepStatus.OK.storageKey());
            assertThat(restartStep.get(RecordScheduleStepRunModel.OUTCOME))
                .as("step 1: under the schedule trigger, the instance running again")
                .isEqualTo(InstanceModel.STATUS_RUNNING + " (" + DeployTrigger.SCHEDULE.word() + ")");
            assertThat(DeployTrigger.SCHEDULE.startsStoppedWorkload())
                .as("step 1: with exactly the system trigger's start policy")
                .isEqualTo(DeployTrigger.SYSTEM.startsStoppedWorkload());
            assertThat(activity(instanceId, HohenheimActivityAction.STOPPED) - stoppedBefore)
                .as("step 1: the service recorded the stop half once").isEqualTo(1);
            assertThat(activity(instanceId, HohenheimActivityAction.DEPLOYED) - deployedBefore)
                .as("step 1: and the deploy half once").isEqualTo(1);

            // 2. A restart asked over the API records the API trigger, and a surface that names no trigger is
            //    refused outright, never guessed.
            PowerResult apiRestart = api(InstanceOperations.RESTART, tenant, instanceId).value();
            assertThat(apiRestart).as("step 2: the API restart answers the instance running under the API trigger")
                .isEqualTo(new PowerResult(InstanceModel.STATUS_RUNNING, DeployTrigger.API.word(), false));
            PlacementSurface elsewhere = new PlacementSurface() {
                @Override public Identifier id() { return Identifier.of("test", "elsewhere"); }
                @Override public Microcopy label() { return Microcopy.literal("Elsewhere"); }
                @Override public boolean redrawsRefusedForm() { return false; }
                @Override public boolean acceptsRecordHandles() { return false; }
            };
            assertThatThrownBy(() -> InstanceOperationHandlers.triggerOf(elsewhere))
                .as("step 2: an undeclared surface has no trigger").isInstanceOf(IllegalStateException.class);
            assertThat(InstanceOperationHandlers.triggerOf(CmsPlacementSurface.ADMIN_ACTION))
                .as("step 2: an admin panel click deploys under the manual trigger").isEqualTo(DeployTrigger.MANUAL);

            // 3. The restart holds ONE lock across both halves: a start asked while its deploy half runs is refused
            //    by the in-progress refusal.
            AtomicReference<Throwable> rival = new AtomicReference<>();
            FakeNativeDaemons.DURING_START.set(() -> {
                assertThat(this.rivals.runAsync(() -> Db.run(datasource,
                        () -> rival.set(catchThrowable(() -> api(InstanceOperations.START, tenant, instanceId))))))
                    .as("step 3: a different power verb reaches its refusal immediately")
                    .succeedsWithin(Duration.ofSeconds(5));
            });
            api(InstanceOperations.RESTART, tenant, instanceId);
            assertThat(rival.get()).as("step 3: the rival start is refused while the restart holds the record")
                .isInstanceOfSatisfying(Violations.class, violations -> assertThat(violations.all())
                    .anySatisfy(violation -> assertThat(violation.message().key())
                        .isEqualTo("instance_operation_in_progress")));
            EndpointConduit refusedConduit = answering();
            String refusedBody = Json.stringify(ApiConduits.refusal(refusedConduit,
                (Violations) rival.get()).get());
            assertThat(refusedConduit.status).as("step 3: the frozen /api/v1 adapter still answers 422").isEqualTo(422);
            assertThat(refusedBody).as("step 3: start during restart keeps the byte-identical /api/v1 refusal body")
                .isEqualTo(
                "{\"status\":422,\"code\":\"instance_operation_in_progress\",\"message\":\"Another operation on "
                    + "app ops-target is still running; try again when it has "
                    + "finished\",\"violations\":[{\"code\":"
                    + "\"instance_operation_in_progress\",\"message\":\"Another operation on app ops-target is "
                    + "still "
                    + "running; try again when it has finished\"}]}");

            // 4. Start and stop are idempotent on every surface (R17 P1): a start of the running instance answers
            //    "already running" and deploys nothing; the API stops it, a second stop answers "already stopped"
            //    without touching it, and a scheduled stop of a stopped instance succeeds.
            int deploysBeforeStart = activity(instanceId, HohenheimActivityAction.DEPLOYED);
            assertThat(api(InstanceOperations.START, tenant, instanceId).value())
                .as("step 4: THE ASSERTION, a start of a running instance answers already running")
                .isEqualTo(new PowerResult(InstanceModel.STATUS_RUNNING, null, true));
            assertThat(activity(instanceId, HohenheimActivityAction.DEPLOYED))
                .as("step 4: THE ASSERTION, and deployed nothing").isEqualTo(deploysBeforeStart);
            // 4b. (R17 P1) "Already" is the daemon's word: a record still stored running whose container died is
            //     started for real, and only a daemon that cannot be asked leaves the stored status to decide, told so.
            FakeNativeDaemons.daemonOf(fixture.hostId).get(FakeNativeDaemons.handleOf(instanceId)).running = false;
            assertThat(api(InstanceOperations.START, tenant, instanceId).value())
                .as("step 4b: THE ASSERTION, a start of a dead container stored running starts it")
                .isEqualTo(new PowerResult(InstanceModel.STATUS_RUNNING, DeployTrigger.API.word(), false));
            assertThat(activity(instanceId, HohenheimActivityAction.DEPLOYED))
                .as("step 4b: and deployed it once").isEqualTo(deploysBeforeStart + 1);
            FakeNativeDaemons.UNREACHABLE_HANDLES.add(FakeNativeDaemons.handleOf(instanceId));
            OperationResult<PowerResult> unasked;
            try {
                unasked = api(InstanceOperations.START, tenant, instanceId);
            } finally {
                FakeNativeDaemons.UNREACHABLE_HANDLES.remove(FakeNativeDaemons.handleOf(instanceId));
            }
            assertThat(unasked.value()).as("step 4b: an unreachable daemon leaves the stored running to decide")
                .isEqualTo(new PowerResult(InstanceModel.STATUS_RUNNING, null, true));
            assertThat(unasked.told()).as("step 4b: THE ASSERTION, and the caller is told it could not check")
                .extracting(Microcopy::key).containsExactly("power_could_not_check");
            assertThat(activity(instanceId, HohenheimActivityAction.DEPLOYED))
                .as("step 4b: nothing deployed then").isEqualTo(deploysBeforeStart + 1);

            // 4c. A running guest whose record says error is never refused for Hohenheim's doubt: the person's Start
            //     runs and the record reads running again.
            InstanceModel.withStoppage(Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_ERROR),
                HohenheimActivityAction.WORKLOAD_START_FAILED, "lost answer").bypassBehaviours().updateAll();
            assertThat(api(InstanceOperations.START, tenant, instanceId).value())
                .as("step 4c: THE ASSERTION, the start runs")
                .isEqualTo(new PowerResult(InstanceModel.STATUS_RUNNING, DeployTrigger.API.word(), false));
            assertThat((String) Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS))
                .as("step 4c: and the error record reads running").isEqualTo(InstanceModel.STATUS_RUNNING);
            assertThat(activity(instanceId, HohenheimActivityAction.DEPLOYED))
                .as("step 4c: deployed once more").isEqualTo(deploysBeforeStart + 2);
            String handle = FakeNativeDaemons.handleOf(instanceId);


            PowerResult stopped = api(InstanceOperations.STOP, tenant, instanceId).value();
            assertThat(stopped).as("step 4: the API stop stopped it")
                .isEqualTo(new PowerResult(InstanceModel.STATUS_STOPPED, null, false));
            int stopsAfterFirst = activity(instanceId, HohenheimActivityAction.STOPPED);
            assertThat(api(InstanceOperations.STOP, tenant, instanceId).value())
                .as("step 4: a second stop answers already stopped")
                .isEqualTo(new PowerResult(InstanceModel.STATUS_STOPPED, null, true));
            int stopSchedule = schedule(instanceId, "scheduled stop", tenantId);
            step(stopSchedule, InstanceOperations.STOP, null, StepFailurePolicy.ABORT);
            Row stopStep = stepRuns(new RecordSchedules(datasource).runNow(stopSchedule)).get(0);
            assertThat(stopStep.get(RecordScheduleStepRunModel.STATUS))
                .as("step 4: a scheduled stop of a stopped instance succeeds").isEqualTo(StepStatus.OK.storageKey());
            assertThat(stopStep.get(RecordScheduleStepRunModel.OUTCOME)).as("step 4: as already stopped")
                .isEqualTo("already " + InstanceModel.STATUS_STOPPED);
            assertThat(activity(instanceId, HohenheimActivityAction.STOPPED))
                .as("step 4: neither no-op stop recorded a stop").isEqualTo(stopsAfterFirst);

            // 4d. The page's Stop is a run beside it. Of a stopped app it ends done, saying nothing runs, and records
            //     no stop; refused by the daemon (it holds no such workload) it ends refused in the words the API's
            //     stop has; of a running one it stops it and its step says so.
            OperationRun idle = pageStop(instanceId, "step 4d");
            assertThat(List.of(idle.status(), idle.stepDetail(0).key())).as("step 4d: nothing ran, said so")
                .containsExactly(OperationRunStatus.SUCCEEDED, "power_not_running");
            assertThat(activity(instanceId, HohenheimActivityAction.STOPPED)).as("step 4d: no stop recorded")
                .isEqualTo(stopsAfterFirst);
            new InstanceService().deploy(instanceId);
            var workloads = FakeNativeDaemons.daemonOf(fixture.hostId);
            var workload = workloads.remove(handle);
            OperationRun refusedStop = pageStop(instanceId, "step 4d");
            workloads.put(handle, workload);
            assertThat(refusedStop.status()).as("step 4d: THE ASSERTION, refused in the run")
                .isEqualTo(OperationRunStatus.REFUSED);
            assertThat(refusedStop.outcome().key()).as("step 4d: in the stop's own words")
                .isEqualTo("instance_stop_failed");
            OperationRun stoppedByPage = pageStop(instanceId, "step 4d");
            assertThat(List.of(stoppedByPage.status(), stoppedByPage.stepDetail(0).key(),
                    Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS)))
                .as("step 4d: THE ASSERTION, stopped, its step saying so")
                .containsExactly(OperationRunStatus.SUCCEEDED, "stopped_toast", InstanceModel.STATUS_STOPPED);
            assertThat(activity(instanceId, HohenheimActivityAction.STOPPED)).as("step 4d: one stop recorded")
                .isEqualTo(stopsAfterFirst + 1);

            // 5. Backup and snapshot: the service writes exactly one activity row each, whichever surface asked;
            //    a scheduled snapshot carries its stored note.
            new InstanceService().deploy(instanceId);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                .assign(InstanceModel.BACKUP_TARGET_ID, fixture.targetId)
                .updateAll();
            int backupsBefore = activity(instanceId, HohenheimActivityAction.BACKUP);
            Integer backupId = api(InstanceOperations.BACKUP, tenant, instanceId).value();
            assertThat(backupId).as("step 5: the API backup answers the backup's id").isNotNull();
            assertThat(activity(instanceId, HohenheimActivityAction.BACKUP) - backupsBefore)
                .as("step 5: one backup row, written by the service").isEqualTo(1);
            int snapshotsBefore = activity(instanceId, HohenheimActivityAction.SNAPSHOT);
            int snapshotSchedule = schedule(instanceId, "scheduled snapshot", tenantId);
            step(snapshotSchedule, InstanceOperations.SNAPSHOT, Map.of("note", "nightly"), StepFailurePolicy.ABORT);
            Row snapshotRun = stepRuns(new RecordSchedules(datasource).runNow(snapshotSchedule)).get(0);
            assertThat(snapshotRun.get(RecordScheduleStepRunModel.STATUS)).as("step 5: the scheduled snapshot ran")
                .isEqualTo(StepStatus.OK.storageKey());
            Row taken = Models.get(InstanceSnapshotModel.class).find().noCache()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(instanceId))
                .orderBy(InstanceSnapshotModel.ID, SortOrder.DESC).first();
            assertThat(taken.get(InstanceSnapshotModel.NOTE)).as("step 5: with the stored note")
                .isEqualTo("nightly");
            assertThat(activity(instanceId, HohenheimActivityAction.SNAPSHOT) - snapshotsBefore)
                .as("step 5: one snapshot row, written by the service").isEqualTo(1);

            // 6. A database that is not ready refuses a start with a retriable reason: the API answers it in
            //    today's 422 envelope, byte-identical to the service's own refusal, and a scheduled start under RETRY
            //    is due again rather than refused for good.
            int waiting = BackupLaneFixture.instanceRecord("ops-waiting", fixture.hostId);
            RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, waiting,
                HohenheimCapabilities.POWER, true);
            linkWaitingDatabase(waiting);
            Microcopy notReady = InstanceDatabaseLinks.notReadyReason(waiting);
            assertThat(notReady).as("step 6: the fixture database is not ready").isNotNull();
            Throwable refused = catchThrowable(() -> api(InstanceOperations.START, tenant, waiting));
            assertThat(refused).as("step 6: the start is refused by the retriable reason")
                .isInstanceOfSatisfying(DomainRefusal.class, refusal -> {
                    assertThat(refusal.is(HohenheimRefusalReason.DATABASE_NOT_READY)).isTrue();
                    assertThat(refusal.reason().retriable()).isTrue();
                    assertThat(refusal.externalReceiptKey()).as("step 6: the start is still retriable").isNull();
                });
            EndpointConduit adapterConduit = answering();
            EndpointConduit serviceConduit = answering();
            ActionResult<Object> adapted = ApiConduits.refusal(adapterConduit, (DomainRefusal) refused);
            ActionResult<Object> service = ApiConduits.refusal(serviceConduit, Violations.ofForm(notReady));
            assertThat(adapterConduit.status).as("step 6: the API answers 422, as before").isEqualTo(422)
                .isEqualTo(serviceConduit.status);
            assertThat(adapted.get()).as("step 6: with the very body the service's refusal wrote")
                .isEqualTo(service.get());
            assertThat(String.valueOf(((Map<?, ?>) adapted.get()).get("code")))
                .as("step 6: code database_not_ready").isEqualTo("database_not_ready");
            int waitingSchedule = schedule(waiting, "waiting start", tenantId);
            step(waitingSchedule, InstanceOperations.START, null, StepFailurePolicy.RETRY);
            Row waitingStep = stepRuns(new RecordSchedules(datasource).runNow(waitingSchedule)).get(0);
            assertThat(waitingStep.get(RecordScheduleStepRunModel.STATUS))
                .as("step 6: a scheduled start under RETRY is due again").isEqualTo(StepStatus.DUE.storageKey());

            // 7. A restart whose halt the daemon refused (it holds no such workload) answers that refusal, naming the
            //    app, and stamps the record error; nothing was halted. The refusal is an answer, not an unknown
            //    outcome, so the same invocation, resent once the daemon has the workload back, runs the restart.
            UUID invocation = Uuids.v7();
            var daemon = FakeNativeDaemons.daemonOf(fixture.hostId);
            var removed = daemon.remove(handle);
            assertThat(removed).isNotNull();
            int beforeRestart = activity(instanceId, HohenheimActivityAction.STOPPED);
            Throwable halted = catchThrowable(() -> OperationPipeline.invoke(
                OperationRequest.of(InstanceOperations.RESTART, ZenitPlacementSurface.HTTP_API)
                    .caller(tenant).subjectKeys(List.of(String.valueOf(instanceId))).invocation(invocation)));
            daemon.put(handle, removed);
            assertThat(halted).as("step 7: the refused halt is answered as the refusal it is")
                .isInstanceOfSatisfying(Violations.class, violations -> {
                    assertThat(violations.all()).extracting(violation -> violation.message().key())
                        .containsExactly("instance_stop_failed");
                    assertThat(MicrocopyText.say(violations.all().getFirst().message())).contains("ops-target");
                });
            assertThat(String.valueOf((Object) Models.get(InstanceModel.class).findById(instanceId)
                .get(InstanceModel.STATUS))).as("step 7: the record says the stop failed")
                .isEqualTo(InstanceModel.STATUS_ERROR);
            assertThat(activity(instanceId, HohenheimActivityAction.STOPPED))
                .as("step 7: nothing was halted").isEqualTo(beforeRestart);
            OperationResult<PowerResult> resent = OperationPipeline.invoke(
                OperationRequest.of(InstanceOperations.RESTART, ZenitPlacementSurface.HTTP_API)
                    .caller(tenant).subjectKeys(List.of(String.valueOf(instanceId))).invocation(invocation));
            assertThat(resent.value()).as("step 7: THE ASSERTION, the resent invocation restarts the app")
                .isEqualTo(new PowerResult(InstanceModel.STATUS_RUNNING, DeployTrigger.API.word(), false));
            assertThat(activity(instanceId, HohenheimActivityAction.STOPPED))
                .as("step 7: halted once, by the resent invocation").isEqualTo(beforeRestart + 1);
        });
    }

    /** @return the ended run of the panel's Stop, pressed on the app as the operator */
    private static OperationRun pageStop(int instanceId, String step) {
        AccessContext operator = TenantConduits.operator();
        return RunWaits.ended(RunWaits.runOf(OperationPipeline.invoke(OperationRequest
            .of(InstanceOperations.STOP_NOW, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
            .subjectKeys(List.of(String.valueOf(instanceId))))), operator, step);
    }

    /** The request {@code InstanceApi}'s routes build: the API surface, the key's caller, the visible row. */
    private static <R> OperationResult<R> api(Operation<Row, ?, R> operation, AccessContext caller, int instanceId) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        return OperationPipeline.invoke(OperationRequest.of(operation, ZenitPlacementSurface.HTTP_API)
            .caller(caller)
            .subjects(List.of(row)));
    }

    private static int schedule(int instanceId, String name, @Nullable UUID runAs) {
        Model schedules = Models.get(RecordScheduleModel.class);
        Row schedule = schedules.createEmptyRow();
        schedule.set(RecordScheduleModel.MODEL, InstanceModel.MODEL_ID.toString());
        schedule.set(RecordScheduleModel.RECORD_ID, String.valueOf(instanceId));
        schedule.set(RecordScheduleModel.NAME, name);
        schedule.set(RecordScheduleModel.CRON, "0 4 * * *");
        schedule.set(RecordScheduleModel.ENABLED, true);
        schedule.set(RecordScheduleModel.NEXT_FIRE_AT, Now.instant().plusSeconds(86_400));
        schedule.set(RecordScheduleModel.RUN_AS, runAs);
        schedules.save(schedule);
        return schedule.get(RecordScheduleModel.ID);
    }

    private static void step(int scheduleId, Operation<Row, ?, ?> operation, @Nullable Map<String, Object> input,
                             StepFailurePolicy policy) {
        Model steps = Models.get(RecordScheduleStepModel.class);
        Row step = steps.createEmptyRow();
        step.set(RecordScheduleStepModel.SCHEDULE_ID, scheduleId);
        step.set(RecordScheduleStepModel.POSITION, 1);
        step.set(RecordScheduleStepModel.ACTION, operation.id().toString());
        step.set(RecordScheduleStepModel.INPUT, input);
        step.set(RecordScheduleStepModel.FAILURE_POLICY, policy.storageKey());
        step.set(RecordScheduleStepModel.RETRY_LIMIT, 3);
        steps.save(step);
    }

    private static List<Row> stepRuns(Row run) {
        return Models.get(RecordScheduleStepRunModel.class).findForRun(run.get(RecordScheduleRunModel.ID));
    }

    private static int activity(int instanceId, HohenheimActivityAction action) {
        return RecordedChanges.withFact(Models.get(InstanceModel.class), instanceId, action).size();
    }

    /** A database still provisioning, attached to the instance: what a deploy must not start without. */
    private static void linkWaitingDatabase(int instanceId) {
        Model databases = Models.get(DatabaseModel.class);
        Row database = databases.createEmptyRow();
        database.set(DatabaseModel.NAME, "ops-waiting-db");
        database.set(DatabaseModel.ENGINE, "postgres");
        database.set(DatabaseModel.DB_NAME, "appdb");
        database.set(DatabaseModel.DB_USER, "appuser");
        database.set(DatabaseModel.DB_PASSWORD, "s3cr3t-ops-pw");
        database.set(DatabaseModel.HOST_ID, fixture.hostId);
        database.set(DatabaseModel.STATUS, DatabaseModel.STATUS_PROVISIONING);
        databases.save(database);
        Model links = Models.get(InstanceDatabaseModel.class);
        Row link = links.createEmptyRow();
        link.set(InstanceDatabaseModel.INSTANCE_ID, instanceId);
        link.set(InstanceDatabaseModel.DATABASE_ID, database.get(DatabaseModel.ID));
        link.set(InstanceDatabaseModel.ENV_PREFIX, "APP_DB");
        links.save(link);
    }

    /** A full-page request answering in English, recording the status a refusal writes. */
    private static EndpointConduit answering() {
        return EndpointConduit.fullPageRequest().withAttribute(ConduitAttributes.LOCALES, LocaleChain.ofTags("en"));
    }
}
