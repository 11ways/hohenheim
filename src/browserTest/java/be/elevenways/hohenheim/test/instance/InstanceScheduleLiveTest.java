package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSurface;
import be.elevenways.zenit.test.support.LeftRuns;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.instance.InstanceExec;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.runtime.ExecFollowSupport;
import be.elevenways.hohenheim.server.runtime.ExecSupport;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.StandIn;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRunModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRuns;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepRunModel;
import be.elevenways.zenit.common.task.record.RunStatus;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.common.task.record.StepStatus;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Record schedules against a REAL daemon: the Pterodactyl-parity chain ("warn the
 * players, then restart"), an exec step completing on exit code 0 and failing on any other, the same command as a
 * followed background run, a stop ending it and a restart of the controller during it followed again, live grant
 * revocation stopping a stored schedule, the
 * migrated backup schedule producing a real artifact, and schedules dying with their
 * record through the SOFT-delete destroy path. Every record assertion reads the
 * database; every workload assertion reads the daemon.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class InstanceScheduleLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The interval of every wait here: each probe is a daemon or database round trip. */
    private static final Duration POLL_INTERVAL = Duration.ofMillis(100);

    private static final Path SOCKET = Path.of(DockerClient.DEFAULT_SOCKET);

    private static SqlDatasource datasource;
    private static PrivateNetns netns;
    private static Path workRoot;
    private static String previousSnapshotPath;
    private static String previousStagingPath;

    @BeforeAll
    static void setUp() throws Exception {
        // ONE database per test class: the controller identity (and therefore every
        // daemon resource name) resolves through the CURRENT datasource, and a Db scope
        // is thread-local -- so a second, unregistered database would hand any
        // thread-hopping work a different controller's token than the records came from.
        datasource = APP.database();

        workRoot = Files.createTempDirectory("hohenheim-schedule-test");
        previousSnapshotPath = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Backup.SNAPSHOT_PATH);
        previousStagingPath = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Backup.STAGING_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.SNAPSHOT_PATH,
            workRoot.resolve("snapshots").toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH,
            workRoot.resolve("staging").toString());
        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(
            workRoot.resolve("test-keyring.keys")));

        netns = PrivateNetns.installEnforcing();
    }

    @AfterAll
    static void tearDown() {
        PrivateNetns.uninstall(netns);
        netns = null;
        FieldEncryption.installKeyring(null);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.SNAPSHOT_PATH,
            previousSnapshotPath);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH,
            previousStagingPath);
    }

    private static void assumeLiveDaemon() {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: the instance tier refuses to deploy unprotected");
    }

    // -- fixtures -------------------------------------------------------------

    private static int consoleInstance(String name) {
        Row template = Models.get(InstanceTemplateModel.class).createEmptyRow();
        template.set(InstanceTemplateModel.NAME, name + "-template");
        template.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        template.set(InstanceTemplateModel.STOP_COMMAND, "exit");
        Models.get(InstanceTemplateModel.class).save(template);

        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        // No command: alpine's /bin/sh reads console lines from OpenStdin stdin.
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", TestImages.ALPINE);
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.TEMPLATE_ID, template.get(InstanceTemplateModel.ID));
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        TestWorkloads.declareVolumes(id, Map.of("data", "/data"));
        return id;
    }

    private static int schedule(int instanceId, String name, UUID runAs) {
        Row row = Models.get(RecordScheduleModel.class).createEmptyRow();
        row.set(RecordScheduleModel.MODEL, InstanceModel.MODEL_ID.toString());
        row.set(RecordScheduleModel.RECORD_ID, String.valueOf(instanceId));
        row.set(RecordScheduleModel.NAME, name);
        row.set(RecordScheduleModel.CRON, "0 4 * * *");
        row.set(RecordScheduleModel.ENABLED, true);
        row.set(RecordScheduleModel.RUN_AS, runAs);
        Models.get(RecordScheduleModel.class).save(row);
        return row.get(RecordScheduleModel.ID);
    }

    private static void step(int scheduleId, int position, String action, int offsetSeconds,
                             Map<String, Object> input) {
        Row row = Models.get(RecordScheduleStepModel.class).createEmptyRow();
        row.set(RecordScheduleStepModel.SCHEDULE_ID, scheduleId);
        row.set(RecordScheduleStepModel.POSITION, position);
        row.set(RecordScheduleStepModel.ACTION, action);
        row.set(RecordScheduleStepModel.OFFSET_SECONDS, offsetSeconds);
        row.set(RecordScheduleStepModel.FAILURE_POLICY, StepFailurePolicy.ABORT.storageKey());
        if (input != null) {
            row.set(RecordScheduleStepModel.INPUT, input);
        }
        Models.get(RecordScheduleStepModel.class).save(row);
    }

    private static String containerId(DockerClient docker, String handle) {
        try {
            Object id = docker.inspectContainer(handle).get("Id");
            return id == null ? "" : id.toString();
        } catch (IOException e) {
            return "";
        }
    }

    private static String execRead(DockerClient docker, String handle, String command) {
        try {
            DockerClient.ExecResult result = docker.exec(handle, List.of("sh", "-c", command));
            return result.exitCode() == 0 ? result.stdout().trim() : "";
        } catch (IOException e) {
            return "";
        }
    }

    /** @return Docker's id of {@code script} run by {@code sh -c} in the app, its follower letting go as it starts */
    private static String startUnfollowed(DockerClient docker, String handle, String script) {
        AtomicReference<String> started = new AtomicReference<>();
        try {
            docker.execFramed(handle, List.of("sh", "-c", script), List.of(), null, null, 15_000,
                (stderr, data) -> { }, (exec, letGo) -> {
                    started.set(exec);
                    letGo.run();
                });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Objects.requireNonNull(started.get(), "the exec started");
    }

    /** @return whether Docker still runs the exec a run kept, by Docker's id, its record's token after a colon */
    private static boolean runsInDocker(DockerClient docker, String exec) {
        try {
            DockerClient.ExecState state = docker.execState(exec.contains(":") ? exec.substring(0, exec.indexOf(':'))
                : exec);
            return state != null && state.running();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @return how to find the program a background run follows again, as the run kept it */
    private static InstanceExec.FollowedCommand keptBy(long runId) {
        Row run = Models.get(OperationRunModel.class).find().noCache().where(OperationRunModel.ID.eq(runId)).first();
        return InstanceExec.FollowedCommand.of(RawValues.map(Zenit.DRY.parse(Objects.requireNonNull(
            (String) run.get(OperationRunModel.RESUME_STATE), "the run kept no state"))));
    }

    /** @return a background run of the operator's as a controller that died while following the program leaves it */
    private static long leftBehind(int instanceId, String exec, String command) {
        return LeftRuns.leftBehind(InstanceOperations.EXEC_IN_BACKGROUND.id(), Uuids.v7(),
            StandIn.credited(TenantConduits.operator().principal()).reference(),
            Objects.requireNonNull(InstanceOperations.EXEC_IN_BACKGROUND.subjectType()).id().toString(),
            String.valueOf(instanceId), new InstanceExec.FollowedCommand(instanceId, exec, command, Now.instant())
                .state(), 1);
    }

    /**
     * Sweeps until the run has a verdict, moving {@link Now} onto each pending step's due time: a step with an
     * offset is a due row, which the sweep runs once the clock reaches it.
     */
    private static Row finished(RecordSchedules recordSchedules, Row run) {
        if (run == null) {
            return null;
        }
        int runId = run.get(RecordScheduleRunModel.ID);
        return Poll.value("run " + runId + " has a verdict", Duration.ofSeconds(60), POLL_INTERVAL, () -> {
            RecordSchedules.awaitRunningSteps(Duration.ofSeconds(60));
            Row pending = Models.get(RecordScheduleStepRunModel.class).find().noCache()
                .where(RecordScheduleStepRunModel.RUN_ID.eq(runId))
                .and(RecordScheduleStepRunModel.ENDED_AT.isNull())
                .orderBy(RecordScheduleStepRunModel.DUE_AT, SortOrder.ASC).first();
            Instant due = pending == null ? null : pending.get(RecordScheduleStepRunModel.DUE_AT);
            Instant now = Now.instant();
            if (due != null && due.isAfter(now)) {
                Now.setOffset(Now.offset().plus(Duration.between(now, due)));
            }
            recordSchedules.runDue(null);
            RecordSchedules.awaitRunningSteps(Duration.ofSeconds(60));
            Row current = Models.get(RecordScheduleRunModel.class).find().noCache()
                .where(RecordScheduleRunModel.ID.eq(runId)).first();
            return RunStatus.RUNNING.storageKey().equals(current.get(RecordScheduleRunModel.STATUS)) ? null : current;
        });
    }

    /** The run's steps through the one reader, as status and error maps. */
    private static List<Map<String, Object>> stepsOf(Row run) {
        List<Map<String, Object>> outcomes = new ArrayList<>();
        for (RecordScheduleRuns.Step step : RecordScheduleRuns.steps(run)) {
            Map<String, Object> outcome = new HashMap<>();
            outcome.put(RecordScheduleRunModel.KEY_STATUS, step.status() == null ? null : step.status().storageKey());
            outcome.put(RecordScheduleRunModel.KEY_ERROR, step.error());
            outcomes.add(outcome);
        }
        return outcomes;
    }

    // -- the journey ----------------------------------------------------------

    @Test
    void warnRestartRevocationBackupAndDestroyJourney() throws Exception {
        assumeLiveDaemon();
        DockerClient docker = new DockerClient();
        // finished() moves the clock onto due steps; the journey hands it back as it found it.
        Duration clockOffset = Now.offset();

        // The schedule's OWNER: a real user with a real manage grant, both revocable.
        UUID tenantId = ApiSupport.user("schedule-tenant@hohenheim.local", "Schedule Tenant");

        Db.run(datasource, () -> {
            HostFixtures.admitLocal();
            LiveLane.requireLocalVolumeRoot();
            int id = consoleInstance("schedule-journey");
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            InstanceService service = new InstanceService();
            RecordSchedules recordSchedules = new RecordSchedules(datasource);

            RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, id,
                HohenheimCapabilities.MANAGE, true);
            RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, id,
                HohenheimCapabilities.BACKUPS, true);

            try {
                // 1. Deploy and reach a live console-capable workload.
                service.deploy(id);
                Poll.until("step 1: the instance record reaches running",
                    Duration.ofMillis(15_000), POLL_INTERVAL, () -> InstanceModel.STATUS_RUNNING.equals(
                        Models.get(InstanceModel.class).findById(id).get(InstanceModel.STATUS)));
                String beforeRestart = containerId(docker, handle);
                assertThat(beforeRestart).as("step 1: the daemon runs a container").isNotEmpty();

                // 2. THE Pterodactyl-parity chain: warn on the console, restart 2s later.
                int chainId = schedule(id, "restart with warning", tenantId);
                step(chainId, 1, InstanceOperations.CONSOLE_COMMAND.id().toString(), 0,
                    Map.of("command", "echo warned >> /data/marker"));
                step(chainId, 2, InstanceOperations.RESTART.id().toString(), 2, null);

                // The restart waits its 2 s offset as a due row; the clock moves onto it and the sweep runs it.
                Row chainRun = finished(recordSchedules, recordSchedules.runNow(chainId));
                assertThat(chainRun).as("step 2: the chain ran").isNotNull();
                assertThat(chainRun.get(RecordScheduleRunModel.STATUS))
                    .as("step 2: both steps completed")
                    .isEqualTo(RunStatus.COMPLETED.storageKey());

                // 3. Host truth: the warning reached the workload's console (persisted
                //    on the volume across the restart) and the restart REPLACED the
                //    container (new daemon id) while the record says running again.
                Poll.until("step 3: the restart produced a NEW container",
                    Duration.ofMillis(15_000), POLL_INTERVAL, () -> {
                    String now = containerId(docker, handle);
                    return !now.isEmpty() && !now.equals(beforeRestart);
                });
                Poll.until("step 3: and the record is running again",
                    Duration.ofMillis(15_000), POLL_INTERVAL, () -> InstanceModel.STATUS_RUNNING.equals(
                        Models.get(InstanceModel.class).findById(id).get(InstanceModel.STATUS)));
                String marker = execRead(docker, handle, "cat /data/marker");
                assertThat(marker)
                    .as("step 3: the console warning was really delivered before the restart")
                    .isEqualTo("warned");

                // 3a. (MB1) An exec step, the weekly reindex's shape: a new program in the app, under the system's
                //     authority as a per-record schedule is, whose exit code 0 completes its step with that code as
                //     its outcome and whose work is the workload's.
                int execScheduleId = schedule(id, "Weekly reindex", null);
                step(execScheduleId, 1, InstanceOperations.EXEC.id().toString(), 0,
                    Map.of("command", "sh -c 'echo indexed >> /data/reindexed'"));
                Row execRun = recordSchedules.runNow(execScheduleId);
                assertThat(execRun.get(RecordScheduleRunModel.STATUS)).as("step 3a: the exec chain completed")
                    .isEqualTo(RunStatus.COMPLETED.storageKey());
                assertThat(Models.get(RecordScheduleStepRunModel.class).find().noCache()
                        .where(RecordScheduleStepRunModel.RUN_ID.eq((Integer) execRun.get(RecordScheduleRunModel.ID)))
                        .first().get(RecordScheduleStepRunModel.OUTCOME))
                    .as("step 3a: its step's outcome is the exit code").isEqualTo("exit code 0");
                assertThat(execRead(docker, handle, "cat /data/reindexed")).as("step 3a: the program really ran")
                    .isEqualTo("indexed");

                // 3b. An exec step whose program exits 3 FAILS its step in words carrying the code, and its chain
                //     aborts: a reindex that failed never reads as done.
                int failingScheduleId = schedule(id, "Failing reindex", null);
                step(failingScheduleId, 1, InstanceOperations.EXEC.id().toString(), 0,
                    Map.of("command", "sh -c 'echo no index here; exit 3'"));
                Row failedRun = recordSchedules.runNow(failingScheduleId);
                assertThat(failedRun.get(RecordScheduleRunModel.STATUS)).as("step 3b: the chain aborted")
                    .isEqualTo(RunStatus.ABORTED.storageKey());
                assertThat(stepsOf(failedRun).getFirst().get(RecordScheduleRunModel.KEY_STATUS))
                    .as("step 3b: the exec step FAILED").isEqualTo(StepStatus.FAILED.storageKey());
                assertThat(String.valueOf(stepsOf(failedRun).getFirst().get(RecordScheduleRunModel.KEY_ERROR)))
                    .as("step 3b: its error names the exit code").contains("exit code 3");

                // 3c. The same program as a BACKGROUND run, the hours-long import's shape: its run answers at once,
                //     keeps how to find the program again (Docker's id of it, which Docker reads as running), shows
                //     the program's last line while it runs, and ends with the exit code and the end of its output in
                //     words.
                long followedId = RunWaits.runOf(OperationPipeline.invoke(OperationRequest.of(
                        InstanceOperations.EXEC_IN_BACKGROUND, McpToolSurface.MCP_TOOL)
                    .caller(TenantConduits.operator()).subjectKeys(List.of(String.valueOf(id)))
                    .invocation(Uuids.v7()).form(Map.of("command", "sh -c 'echo importing; sleep 4; echo imported'"))));
                OperationRun importing = Poll.value("step 3c: the run shows the program's line while it runs",
                    Duration.ofSeconds(15), POLL_INTERVAL, () -> {
                        OperationRun now = OperationRuns.of(followedId, TenantConduits.operator());
                        return now != null && now.progressMessage() != null
                            && "importing".equals(TenantConduits.operator().text(now.progressMessage())) ? now : null;
                    });
                assertThat(importing.status().isTerminal()).as("step 3c: while it still runs").isFalse();
                InstanceExec.FollowedCommand kept = keptBy(followedId);
                assertThat(List.of(kept.instance(), kept.command(), runsInDocker(docker, kept.exec())))
                    .as("step 3c: the run kept the program Docker runs")
                    .isEqualTo(List.of(id, "sh -c 'echo importing; sleep 4; echo imported'", true));
                OperationRun imported = RunWaits.ended(followedId, TenantConduits.operator(), "step 3c",
                    Duration.ofSeconds(15));
                assertThat(imported.status()).as("step 3c: it succeeded").isEqualTo(OperationRunStatus.SUCCEEDED);
                assertThat(Objects.requireNonNull(imported.outcome()).resolve(LocaleChain.ofTags("en"),
                        Zenit.getMessageResolver())).as("step 3c: its words, the end of its output included")
                    .isEqualTo("sh -c 'echo importing; sleep 4; echo imported' finished with exit code 0."
                        + " Its last output: importing\nimported");

                // 3c2. (LE9) A background program that falls SILENT, then ends by itself with exit 2, the shape of
                //      the install script that read "abandoned, the outcome is unknown" on 2026-12-17: its end is
                //      established (Docker's stream and the program's record both say exit 2), so the run FAILED in
                //      words carrying the code and the end of its output, never abandoned.
                String silent = "sh -c 'echo installing; sleep 3; echo pip failed >&2; exit 2'";
                long silentId = RunWaits.runOf(OperationPipeline.invoke(OperationRequest.of(
                        InstanceOperations.EXEC_IN_BACKGROUND, McpToolSurface.MCP_TOOL)
                    .caller(TenantConduits.operator()).subjectKeys(List.of(String.valueOf(id)))
                    .invocation(Uuids.v7()).form(Map.of("command", silent))));
                OperationRun silentEnd = RunWaits.ended(silentId, TenantConduits.operator(), "step 3c2",
                    Duration.ofSeconds(15));
                assertThat(List.of(silentEnd.status(), Objects.requireNonNull(silentEnd.outcome()).resolve(
                        LocaleChain.ofTags("en"), Zenit.getMessageResolver())))
                    .as("step 3c2: THE ASSERTION, an established exit 2 is a failure in its own words")
                    .isEqualTo(List.of(OperationRunStatus.FAILED, silent + " failed with exit code 2."
                        + " Its last output: installing\npip failed"));

                // 3d. A stop ENDS the program and what it started (the sleep its shell runs), signalled inside the
                //     app: the run ends with its step undone in words saying it stopped, and neither runs any more.
                long stoppedId = RunWaits.runOf(OperationPipeline.invoke(OperationRequest.of(
                        InstanceOperations.EXEC_IN_BACKGROUND, McpToolSurface.MCP_TOOL)
                    .caller(TenantConduits.operator()).subjectKeys(List.of(String.valueOf(id)))
                    .invocation(Uuids.v7()).form(Map.of("command", "sh -c 'echo waiting; sleep 29'"))));
                Poll.until("step 3d: the long program runs", Duration.ofSeconds(15), POLL_INTERVAL, () -> {
                    OperationRun now = OperationRuns.of(stoppedId, TenantConduits.operator());
                    return now != null && now.progressMessage() != null
                        && "waiting".equals(TenantConduits.operator().text(now.progressMessage()));
                });
                assertThat(execRead(docker, handle, "ps -o args | grep -c '^sleep 29$' || true"))
                    .as("step 3d: its sleep runs before the stop").isEqualTo("1");
                assertThat(OperationRuns.requestStop(stoppedId, TenantConduits.operator()))
                    .as("step 3d: the stop is taken").isTrue();
                OperationRun stopped = RunWaits.ended(stoppedId, TenantConduits.operator(), "step 3d",
                    Duration.ofSeconds(15));
                assertThat(stopped.leftAnyUndone()).as("step 3d: its step is left undone").isTrue();
                assertThat(Objects.requireNonNull(stopped.stepDetail(0)).resolve(LocaleChain.ofTags("en"),
                        Zenit.getMessageResolver())).as("step 3d: in words saying it stopped")
                    .startsWith("sh -c 'echo waiting; sleep 29' was stopped on request: it and the programs running"
                        + " under it have ended.");
                assertThat(execRead(docker, handle,
                        "ps -o args | grep -c -e '^sleep 29$' -e '^sh -c echo waiting' || true"))
                    .as("step 3d: THE ASSERTION, neither the shell nor its sleep runs in the workload").isEqualTo("0");

                // 3e. A RESTART of the controller in the middle of a followed program: the program runs on in the
                //     app, and its run is left open with what it kept, as a controller that died leaves it. The next
                //     sweep follows it again and ends the run with the exit code Docker establishes after the
                //     restart; one whose program Docker no longer knows ends abandoned, saying so.
                String unfollowed = startUnfollowed(docker, handle, "sleep 3; exit 4");
                assertThat(runsInDocker(docker, unfollowed)).as("step 3e: the program runs on without its follower")
                    .isTrue();
                long resumedId = leftBehind(id, unfollowed, "sh -c 'sleep 3; exit 4'");
                long lostId = leftBehind(id, "mb2-no-such-exec", "sh -c 'sleep 600'");
                OperationRuns.sweepAbandoned();
                OperationRun resumed = RunWaits.ended(resumedId, TenantConduits.operator(), "step 3e",
                    Duration.ofSeconds(20));
                assertThat(List.of(resumed.status(), Objects.requireNonNull(resumed.outcome()).resolve(
                        LocaleChain.ofTags("en"), Zenit.getMessageResolver())))
                    .as("step 3e: THE ASSERTION, followed again to Docker's own exit code")
                    .isEqualTo(List.of(OperationRunStatus.FAILED, "sh -c 'sleep 3; exit 4' failed with exit code 4."));
                OperationRun lost = RunWaits.ended(lostId, TenantConduits.operator(), "step 3e",
                    Duration.ofSeconds(20));
                assertThat(lost.status()).as("step 3e: an end nobody can establish is no success nor failure")
                    .isEqualTo(OperationRunStatus.ABANDONED);
                assertThat(Objects.requireNonNull(lost.outcome()).resolve(LocaleChain.ofTags("en"),
                        Zenit.getMessageResolver())).as("step 3e: in words saying so")
                    .startsWith("sh -c 'sleep 600' was running when Hohenheim restarted, and how it ended could not"
                        + " be established");

                // 3f. (LE4) A follower that dies while its program still prints, as a restart of Hohenheim leaves it:
                //     Docker loses the program's stream and reads it ended with 126, its own word, while the program
                //     runs on. Followed again, the run ends with the program's own exit code and the end of its
                //     output, kept by the program's record in the app, never with Docker's 126.
                InstanceService.Resolved resolved = service.resolve(id);
                AtomicReference<String> printing = new AtomicReference<>();
                String program = "echo fetched; sleep 2; echo checked >&2; exit 5";
                try {
                    ((ExecFollowSupport) resolved.runtime()).followExec(resolved.spec(), List.of("sh", "-c", program),
                        ExecSupport.ExecOptions.inHome(null), 15_000, (stderr, data) -> { }, (exec, letGo) -> {
                            printing.set(exec);
                            letGo.run();
                        });
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                long printedId = leftBehind(id, printing.get(), "sh -c '" + program + "'");
                OperationRuns.sweepAbandoned();
                OperationRun printed = RunWaits.ended(printedId, TenantConduits.operator(), "step 3f",
                    Duration.ofSeconds(20));
                assertThat(List.of(printed.status(), Objects.requireNonNull(printed.outcome()).resolve(
                        LocaleChain.ofTags("en"), Zenit.getMessageResolver())))
                    .as("step 3f: THE ASSERTION, the program's own end and output after its stream was lost")
                    .isEqualTo(List.of(OperationRunStatus.FAILED, "sh -c 'echo fetched; sleep 2; echo checked >&2;"
                        + " exit 5' failed with exit code 5. Its last output: fetched\nchecked"));

                // 4. REVOKE the manage grant. The stored schedule must stop working:
                //    no console line, no restart -- host state, not a log line.
                RecordGrants.revoke(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, id,
                    HohenheimCapabilities.MANAGE);
                String beforeRevoked = containerId(docker, handle);

                Row revokedRun = recordSchedules.runNow(chainId);
                assertThat(revokedRun.get(RecordScheduleRunModel.STATUS))
                    .as("step 4: the run aborted on the refused step")
                    .isEqualTo(RunStatus.ABORTED.storageKey());
                assertThat(stepsOf(revokedRun).get(0).get(RecordScheduleRunModel.KEY_STATUS))
                    .as("step 4: the console step was REFUSED, not executed")
                    .isEqualTo(StepStatus.REFUSED.storageKey());
                assertThat(execRead(docker, handle, "cat /data/marker"))
                    .as("step 4: no second console line reached the workload")
                    .isEqualTo("warned");
                assertThat(containerId(docker, handle))
                    .as("step 4: and no restart happened -- the container is untouched")
                    .isEqualTo(beforeRevoked);

                // 5. The migrated backup path: a per-record backup schedule (system
                //    authority, the M061 shape) produces a real COMPLETE artifact.
                Path targetDir = workRoot.resolve("target");
                Row targetRow = Models.get(BackupTargetModel.class).createEmptyRow();
                targetRow.set(BackupTargetModel.NAME, "schedule-target");
                targetRow.set(BackupTargetModel.KIND, "hohenheim:filesystem");
                targetRow.set(BackupTargetModel.SETTINGS, Map.of("path", targetDir.toString()));
                Models.get(BackupTargetModel.class).save(targetRow);
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.BACKUP_TARGET_ID,
                        (Integer) targetRow.get(BackupTargetModel.ID))
                    .updateAll();

                int backupScheduleId = schedule(id, "Nightly backup", null);
                step(backupScheduleId, 1, InstanceOperations.BACKUP.id().toString(), 0, null);

                Row backupRun = recordSchedules.runNow(backupScheduleId);
                assertThat(backupRun.get(RecordScheduleRunModel.STATUS))
                    .as("step 5: the backup chain completed")
                    .isEqualTo(RunStatus.COMPLETED.storageKey());
                Row backup = Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.INSTANCE_ID.eq(id)).first();
                assertThat(backup).as("step 5: a backup row exists").isNotNull();
                assertThat(backup.get(InstanceBackupModel.STATUS))
                    .as("step 5: and it is complete")
                    .isEqualTo(InstanceBackupModel.STATUS_COMPLETE);
                assertThat(RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY))
                        .get(InstanceBackupModel.SUMMARY_SNAPSHOT))
                    .as("step 5: its app, saying nothing of how it is held still, was stopped for the snapshot alone")
                    .isEqualTo("stopped");
                assertThat(Files.isRegularFile(
                        targetDir.resolve(backup.get(InstanceBackupModel.REMOTE_KEY))))
                    .as("step 5: the artifact really exists at the target").isTrue();

                // 6. Destroy SOFT-deletes the record (remove hooks never fire), and the
                //    schedules must die with it anyway.
                service.destroy(id);
                assertThat(StoredRows.byId(Models.get(InstanceModel.class), id)
                        .get(InstanceModel.DELETED_AT))
                    .as("step 6: the record is soft-deleted, not removed").isNotNull();
                assertThat(Models.get(RecordScheduleModel.class)
                        .findForRecord(InstanceModel.MODEL_ID, id))
                    .as("step 6: every schedule of the record is gone").isEmpty();
                assertThat(Models.get(RecordScheduleStepModel.class).find()
                        .where(RecordScheduleStepModel.SCHEDULE_ID.in(
                            List.of(chainId, backupScheduleId))).count())
                    .as("step 6: their steps are gone").isEqualTo(0);
                assertThat(Models.get(RecordScheduleRunModel.class).find()
                        .where(RecordScheduleRunModel.SCHEDULE_ID.in(
                            List.of(chainId, backupScheduleId))).count())
                    .as("step 6: their run history is gone").isEqualTo(0);
            } finally {
                try {
                    new InstanceService().destroy(id);
                } catch (RuntimeException ignored) {
                    // Already destroyed in step 6; leave no container behind either way.
                }
                // Destroy KEEPS the data folder by design (orphan doctrine); the test tidies its own.
                try {
                    InstanceVolumes.destroyAll(id, HostModel.nameOf(HostModel.localHostId()));
                } catch (RuntimeException ignored) {
                    // never made
                }
                Now.setOffset(clockOffset);
            }
        });
    }
}
