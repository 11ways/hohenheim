package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.WorkloadErrors;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.common.orm.history.ActionModel;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.zenit.common.security.AccountabilityOrigin;
import be.elevenways.zenit.common.security.ZenitPrincipalKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A crash restart is the SYSTEM's reaction, whoever opened the console session that observed the crash: a
 * CONSOLE-only viewer's session restarts the workload and the restart is attributed to the system, never refused
 * as that viewer's missing POWER.
 *
 * @author Jelle De Loecker
 * @since 0.2.0
 */
class InstanceConsoleCrashRestartTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Bounded wait: the exit policy runs on the console pump thread. */
    private static final Duration WAIT = Duration.ofSeconds(10);

    private static final String HOST = "console-crash-host";

    private static SqlDatasource datasource;
    private static int hostId;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        FakeNativeDaemons.register();
        Db.run(datasource, () -> hostId = HostFixtures.admittedIncusHost(HOST));
    }

    @AfterEach
    void closeStreams() {
        FakeNativeDaemons.resetStreams();
    }

    @Test
    void aCrashObservedThroughAConsoleOnlyViewersSessionRestartsAsTheSystem() {
        Db.run(datasource, () -> {
            // 1. A running workload with no console watch of its own: no restart policy yet.
            int instanceId = instanceRecord("crash-restart");
            new InstanceService().deploy(instanceId);
            String handle = FakeNativeDaemons.handleOf(instanceId);
            FakeNativeDaemons.FakeWorkload workload = FakeNativeDaemons.daemonOf(hostId).get(handle);
            assertThat(workload.running).as("step 1: the workload runs").isTrue();
            assertThat(FakeNativeDaemons.CONSOLE_STREAMS.get(handle))
                .as("step 1: nothing attached a console yet").isNull();
            assertThat(InstanceConsoles.peek(instanceId))
                .as("step 1: the console hub has no live session either").isNull();

            // 2. The operator turns on the restart policy; the running workload keeps its (absent) watch.
            Row row = Models.get(InstanceModel.class).findById(instanceId);
            row.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART);
            Models.get(InstanceModel.class).save(row);
            assertThat(InstanceConsoles.peek(instanceId))
                .as("step 2: changing the policy alone does not open a session").isNull();

            // 3. A tenant holding CONSOLE and not POWER opens the console: THIS session is the watch.
            UUID viewerId = ApiSupport.user("crash-viewer@hohenheim.local", "Crash Viewer");
            UserPrincipal viewer = new UserPrincipal(viewerId, "Crash Viewer");
            RecordGrants.grant(GrantSubjectType.USER, viewerId, InstanceModel.MODEL_ID, instanceId,
                HohenheimCapabilities.CONSOLE, true);
            assertThat(List.of(
                    HohenheimAccess.hasInstanceCapability(viewer, instanceId, HohenheimCapabilities.CONSOLE),
                    HohenheimAccess.hasInstanceCapability(viewer, instanceId, HohenheimCapabilities.POWER)))
                .as("step 3: the viewer may watch the console and may not power the instance")
                .containsExactly(true, false);
            TenantConduits.as(viewer, () -> InstanceConsoles.subscribe(instanceId, chunk -> { }));
            FakeNativeDaemons.ScriptedStream stream = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);
            assertThat(stream).as("step 3: the viewer's attach opened the session").isNotNull();
            int deploysBefore = deploys(instanceId).size();

            // 4. The workload dies with no observed stop: the daemon ends the stream in order.
            workload.running = false;
            stream.endFromDaemon();

            // 5. The restart policy redeployed it, as the system and not as the viewer.
            Poll.until("step 5: the crash restart deployed the workload again", WAIT,
                () -> deploys(instanceId).size() > deploysBefore && workload.running);
            assertThat((String) Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS))
                .as("step 5: the record is running again, never left down by a refused restart")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            List<RecordedChanges.Recorded> restarts = deploys(instanceId);
            RecordedChanges.Recorded restart = restarts.get(restarts.size() - 1);
            // System work names the system principal as its actor (zenit 133dccf4), never the viewer.
            assertThat(Map.of(
                    "actorKind", String.valueOf((Object) restart.action().get(ActionModel.ACTOR_KIND)),
                    "origin", String.valueOf(restart.origin())))
                .as("step 5: the restart is the system's action, never the viewer's")
                .isEqualTo(Map.of("actorKind", ZenitPrincipalKind.SYSTEM.id().toString(),
                    "origin", AccountabilityOrigin.SYSTEM.token()));

            // 6. It dies again while its daemon cannot be asked about it: the exit policy cannot observe the death,
            //    so it hands the restart to a reconciler turn, which asks again and brings it back. Never lost.
            Poll.until("step 6: the restarted deployment's console is attached", WAIT,
                () -> FakeNativeDaemons.CONSOLE_STREAMS.get(handle) != stream);
            FakeNativeDaemons.ScriptedStream restarted = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);
            int deploysBeforeUnanswered = deploys(instanceId).size();
            workload.unansweredStatusReads = 1;
            workload.running = false;
            restarted.endFromDaemon();
            Poll.until("step 6: THE ASSERTION, the unobserved crash was restarted by the queued turn", WAIT,
                () -> deploys(instanceId).size() > deploysBeforeUnanswered && workload.running);
            assertThat(workload.unansweredStatusReads).as("step 6: the exit policy's read went unanswered")
                .isNotPositive();
        });
    }

    @Test
    void aCrashRestartTheGatesRefuseIsRecordedAsTheWorkloadsCause() {
        Db.run(datasource, () -> {
            // 1. A running workload with the restart policy, its console watched.
            int instanceId = instanceRecord("crash-refused");
            Row row = Models.get(InstanceModel.class).findById(instanceId);
            row.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART);
            Models.get(InstanceModel.class).save(row);
            new InstanceService().deploy(instanceId);
            String handle = FakeNativeDaemons.handleOf(instanceId);
            FakeNativeDaemons.FakeWorkload workload = FakeNativeDaemons.daemonOf(hostId).get(handle);
            InstanceConsoles.subscribe(instanceId, chunk -> { });
            FakeNativeDaemons.ScriptedStream stream = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);
            assertThat(stream).as("step 1: the console watch is open").isNotNull();

            // 2. Its host stops taking workloads, then the workload dies: the restart is refused by the start gate.
            HostModel servers = Models.get(HostModel.class);
            String admission = servers.findById(hostId).get(HostModel.ADMISSION);
            servers.find().where(HostModel.ID.eq(hostId)).assign(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED)
                .bypassBehaviours().updateAll();
            try {
                workload.running = false;
                stream.endFromDaemon();

                // 3. The refusal is the record's ERROR cause, never only a log line: before, the app read "Not
                //    running" (or still "Running") with no reason.
                Poll.until("step 3: the refused restart leaves the record in error", WAIT,
                    () -> InstanceModel.STATUS_ERROR.equals(
                        Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS)));
                Row stopped = Models.get(InstanceModel.class).findById(instanceId);
                assertThat(InstanceModel.stoppageCauseOf(stopped))
                    .as("step 3: the refused restart is stored as the cause")
                    .isEqualTo(HohenheimActivityAction.WORKLOAD_RESTART_REFUSED);
                assertThat((String) stopped.get(InstanceModel.STOPPAGE_DETAIL))
                    .as("step 3: with the refusal's own words").isNotBlank();
            } finally {
                servers.find().where(HostModel.ID.eq(hostId)).assign(HostModel.ADMISSION, admission)
                    .bypassBehaviours().updateAll();
            }

            // 4. (Feeny 2026-12-05) Another workload's restart gets past the gates and its START fails: the record
            //    is still the refused restart's, in the start's own words, its page says the restart was refused
            //    (never "It never got to run" of an app that ran and crashed) and an administrator's inbox says it.
            UUID admin = ApiSupport.user("crash-admin-" + UUID.randomUUID() + "@hohenheim.local", "Crash Admin");
            GrantService.createDirectGrant(GrantSubjectType.USER, admin, HohenheimSources.ADMIN_ACCESS.value(), true);
            int failing = instanceRecord("crash-start-failed");
            Row restarting = Models.get(InstanceModel.class).findById(failing);
            restarting.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART);
            Models.get(InstanceModel.class).save(restarting);
            new InstanceService().deploy(failing);
            String failingHandle = FakeNativeDaemons.handleOf(failing);
            InstanceConsoles.subscribe(failing, chunk -> { });
            FakeNativeDaemons.ScriptedStream failingStream = FakeNativeDaemons.CONSOLE_STREAMS.get(failingHandle);
            FakeNativeDaemons.FAIL_NEXT_START.set(new IOException("the daemon could not start " + failingHandle));
            FakeNativeDaemons.daemonOf(hostId).get(failingHandle).running = false;
            failingStream.endFromDaemon();
            // The start's own failure stamps error first; the refused restart's stamp follows under the same claim.
            Poll.until("step 4: the restart whose start failed is recorded as the refused restart", WAIT,
                () -> HohenheimActivityAction.WORKLOAD_RESTART_REFUSED == InstanceModel.stoppageCauseOf(
                    Models.get(InstanceModel.class).findById(failing)));
            Row down = Models.get(InstanceModel.class).findById(failing);
            WorkloadErrors.Reading reading = WorkloadErrors.readingOf(down, true);
            assertThat(List.of(String.valueOf(InstanceModel.stoppageCauseOf(down)),
                    MicrocopyText.say(reading.worded()),
                    reading.technical() == null ? "" : MicrocopyText.say(reading.technical())))
                .as("step 4: THE ASSERTION, the refused restart with the start's words; red before: 'could not be"
                    + " started' and 'It never got to run.'")
                .satisfiesExactly(
                    cause -> assertThat(cause).isEqualTo(String.valueOf(
                        HohenheimActivityAction.WORKLOAD_RESTART_REFUSED)),
                    worded -> assertThat(worded).contains("crash-start-failed stopped and its automatic restart"
                        + " was refused").doesNotContain("never got to run"),
                    technical -> assertThat(technical).contains(String.valueOf((Object) down.get(
                        InstanceModel.STOPPAGE_DETAIL))).isNotBlank());
            Row inbox = Poll.value("step 4: the inbox item of the refused restart", WAIT,
                () -> Models.get(NotificationInboxModel.class).find().noCache()
                    .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.DEPLOY_FAILED.token() + ":"
                        + Alerts.about(InstanceModel.MODEL_ID, failing))).first());
            assertThat(inbox.get(NotificationInboxModel.TITLE) + " " + inbox.get(NotificationInboxModel.BODY))
                .as("step 4: the inbox says it is down and its restart was refused")
                .contains("crash-start-failed").contains("is down and was not started again")
                .contains("its automatic restart was refused");
        });
    }

    /**
     * A database server that ran on while Hohenheim was replaced is watched again by the new process's first sweep, so
     * its death is seen when it comes and its crash policy starts it at once, within the crash loop's limits; what
     * nobody asked to be watched stays unwatched.
     *
     * AIDEV-NOTE: found on Robbedoes 2026-12-24: only a start opened the watch, so a MongoDB server the kernel killed
     * was found by the next sweep, 52 seconds later, with five apps waiting for it.
     */
    @Test
    void aCrashAfterHohenheimWasReplacedIsSeenWhenItComes() {
        Db.run(datasource, () -> {
            // 1. A database server runs, watched since its start, beside an app whose policy starts nothing again.
            //    Hohenheim is replaced: both run on, and every watch ended with the old process.
            Row engine = Models.get(DatabaseEngineModel.class).createEmptyRow();
            engine.set(DatabaseEngineModel.NAME, "replaced-engine");
            engine.set(DatabaseEngineModel.ENGINE, DatabaseModel.ENGINE_MONGO);
            engine.set(DatabaseEngineModel.HOST_ID, hostId);
            engine.set(DatabaseEngineModel.ROOT_USER, "root");
            engine.set(DatabaseEngineModel.ROOT_PASSWORD, "engine-root-pw");
            engine.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
            Models.get(DatabaseEngineModel.class).save(engine);
            int server = instanceRecord("replaced-engine");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(server))
                .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART).updateAll();
            int plain = instanceRecord("replaced-plain");
            new InstanceService().deploy(server);
            new InstanceService().deploy(plain);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(server))
                .assign(InstanceModel.GENERATED_BY, DatabaseEngines.SOURCE)
                .assign(InstanceModel.GENERATED_FOR_MODEL, DatabaseEngineModel.MODEL_ID.toString())
                .assign(InstanceModel.GENERATED_FOR_ID, (Integer) engine.get(DatabaseEngineModel.ID)).updateAll();
            String handle = FakeNativeDaemons.handleOf(server);
            FakeNativeDaemons.FakeWorkload workload = FakeNativeDaemons.daemonOf(hostId).get(handle);
            FakeNativeDaemons.ScriptedStream old = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);
            assertThat(old).as("step 1: watched since its start").isNotNull();
            InstanceConsoles.closeAll();
            assertThat(InstanceConsoles.peek(server)).as("step 1: the watch ended with the old process").isNull();

            // 2. The new process's first sweep finds it running and watches it again, once; the other stays unwatched.
            InstanceStatusReconciler sweep = new InstanceStatusReconciler();
            assertThat(List.of(sweep.reconcile(server).verdict(), sweep.reconcile(plain).verdict()))
                .as("step 2: both run on").containsOnly(InstanceStatusReconciler.Verdict.CONFIRMED);
            FakeNativeDaemons.ScriptedStream watching = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);
            assertThat(watching).as("step 2: THE ASSERTION, watched again").isNotSameAs(old);
            sweep.reconcile(server);
            assertThat(FakeNativeDaemons.CONSOLE_STREAMS.get(handle)).as("step 2: by one watch").isSameAs(watching);
            assertThat(InstanceConsoles.peek(plain)).as("step 2: nothing asked to watch the other").isNull();

            // 3. The kernel kills it. Its console ends a moment before its daemon says it exited, and no sweep comes:
            //    it is started again all the same. Red before: down until the next sweep.
            int starts = deploys(server).size();
            workload.lateExitReads = 1;
            workload.running = false;
            watching.endFromDaemon();
            Poll.until("step 3: THE ASSERTION, started again with no sweep", WAIT, () -> workload.running
                && deploys(server).size() == starts + 1 && InstanceModel.STATUS_RUNNING.equals(statusOf(server)));
            assertThat(workload.lateExitReads).as("step 3: the late exit was asked for again").isNegative();

            // 4. The limits of a crash loop stand: a second death starts it once more, the third leaves it down.
            for (int death = 2; death <= 3; death++) {
                boolean back = death == 2;
                FakeNativeDaemons.ScriptedStream current = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);
                workload.running = false;
                current.endFromDaemon();
                Poll.until("step 4: death " + death + " is judged", WAIT, () -> workload.running == back
                    && statusOf(server).equals(back ? InstanceModel.STATUS_RUNNING : InstanceModel.STATUS_ERROR)
                    && (InstanceConsoles.peek(server) != null) == back);
            }
            assertThat(InstanceModel.stoppageCauseOf(Models.get(InstanceModel.class).findById(server)))
                .as("step 4: suspended as a crash loop").isEqualTo(HohenheimActivityAction.WORKLOAD_CRASH_LOOPED);
            assertThat(deploys(server)).as("step 4: two starts of its own in all").hasSize(starts + 2);
        });
    }

    /**
     * A crash restart whose dead container's host port the daemon still holds a moment after it reported the exit
     * waits for that port, bounded, and runs again on it.
     *
     * AIDEV-NOTE: found on Feeny 2026-12-05: "crash policy restart -> redeploying", the deploy refused one second
     * later as "address already in use" on the port the dead container held, and the app stayed down for 19 hours
     * until an operator's start bound that same port at once.
     */
    @Test
    void aCrashRestartWaitsForThePortItsDeadContainerStillHolds() throws Exception {
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        daemon.installContainerKind();
        daemon.streamConsoles();
        try {
            Db.run(datasource, () -> {
                HostFixtures.admitLocal();
                // 1. A container app on its own loopback host port, its crash policy restart, its console watched.
                int appId = containerApp("crash-port-held");
                new InstanceService().deploy(appId);
                String handle = FakeDockerDaemon.handleOf(appId);
                int port = daemon.hostPortOf(handle);
                FakeNativeDaemons.ScriptedStream stream = daemon.consoleOf(handle);
                assertThat(List.of(daemon.isRunning(handle), port > 0, stream != null))
                    .as("step 1: it runs on a host port, its console watched").containsExactly(true, true, true);

                // 2. It dies, and the daemon keeps its port bound a moment longer than its exit: the restart asks for
                //    that very port (its record still says running) and is refused once, as the daemon refuses it.
                daemon.killWorkloadHoldingItsPort(handle);
                stream.endFromDaemon();
                Poll.until("step 2: the crashed app runs again", WAIT, () -> daemon.isRunning(handle)
                    && InstanceModel.STATUS_RUNNING.equals(statusOf(appId)));

                // 3. THE ASSERTION: the restart met the port still held, started again once it was let go and runs on
                //    the same port, never left in error. Red before: start-refused-port, then error, nothing more.
                List<String> calls = daemon.callsFor(handle);
                List<String> starts = calls.subList(calls.lastIndexOf("killed:" + handle), calls.size()).stream()
                    .filter(call -> call.startsWith("start")).toList();
                Row app = Models.get(InstanceModel.class).findById(appId);
                assertThat(List.of(starts, daemon.hostPortOf(handle),
                        String.valueOf(InstanceModel.stoppageCauseOf(app))))
                    .as("step 3: THE ASSERTION, refused once by the held port, then started on that same port")
                    .containsExactly(List.of("start-refused-port:" + handle, "start:" + handle), port, "null");
            });
        } finally {
            FakeDockerDaemon.restore();
            daemon.close();
        }
    }

    /**
     * An app made from no template stops as gracefully as a template-made one: its own stop command on the console,
     * then the daemon's stop with its own grace, or the default grace where it sets none; and that command typed on its
     * console is a stop someone asked for, never a crash its restart policy brings back.
     */
    @Test
    void anAppWithoutATemplateStopsGracefullyAndItsTypedStopIsNoCrash() {
        Db.run(datasource, () -> {
            // 1. An app that says nothing of its stop gets the default grace from the daemon's stop.
            int plain = instanceRecord("stop-default");
            new InstanceService().deploy(plain);
            new InstanceService().stop(plain);
            assertThat(FakeNativeDaemons.STOP_GRACES.get(FakeNativeDaemons.handleOf(plain)))
                .as("step 1: the stop gave it the default grace").isEqualTo(InstanceKindFields.STOP_GRACE_SECONDS);
            // 1b. (R17 P5) The words name the grace a stop gives where it is set: the setting's help states that very
            //     default, and the container tool names the setting, never a number of its own.
            assertThat(MicrocopyText.say(InstanceKindFields.stopGraceHelp()))
                .as("step 1b: THE ASSERTION, the setting's help names the default the stop gave")
                .contains(InstanceKindFields.STOP_GRACE_SECONDS + " seconds when neither the app nor its template");
            assertThat(MicrocopyText.say(HohenheimMicrocopy.HOHENHEIM.of("mcp_tool_app_docker_container_set")))
                .as("step 1b: THE ASSERTION, the tool names the setting")
                .contains("power stop and restart give it stop_grace_seconds").doesNotContain("10 s");

            // 2. An app with its own stop command and grace, restarted on a crash: a Stop sends the command, the
            //    workload exits on it, and the daemon's stop carries its grace.
            int own = instanceRecord("stop-own");
            Row row = Models.get(InstanceModel.class).findById(own);
            row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image", InstanceKindFields.STOP_COMMAND, "stop",
                InstanceKindFields.STOP_GRACE, 45));
            row.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART);
            Models.get(InstanceModel.class).save(row);
            new InstanceService().deploy(own);
            String handle = FakeNativeDaemons.handleOf(own);
            FakeNativeDaemons.ScriptedStream first = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);
            assertThat(first).as("step 2: its stop command opened a console watch at deploy").isNotNull();
            first.exitOn("stop");
            new InstanceService().stop(own);
            assertThat(first.stdinWrites()).as("step 2: the Stop sent its own stop command").containsExactly("stop\n");
            assertThat(FakeNativeDaemons.STOP_GRACES.get(handle)).as("step 2: and the daemon's stop its own grace")
                .isEqualTo(45);
            assertThat((String) Models.get(InstanceModel.class).findById(own).get(InstanceModel.STATUS))
                .as("step 2: it reads stopped").isEqualTo(InstanceModel.STATUS_STOPPED);

            // 3. Started again, "stop" typed on its console: the workload exits, and the exit is the stop asked for.
            new InstanceService().deploy(own);
            FakeNativeDaemons.ScriptedStream second = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);
            FakeNativeDaemons.FakeWorkload workload = FakeNativeDaemons.daemonOf(hostId).get(handle);
            int deploysBefore = deploys(own).size();
            workload.running = false;
            InstanceConsoles.sendCommand(own, "stop");
            second.endFromDaemon();
            Poll.until("step 3: the typed stop settles as stopped", WAIT, () -> InstanceModel.STATUS_STOPPED.equals(
                Models.get(InstanceModel.class).findById(own).get(InstanceModel.STATUS)));
            Poll.never("step 3: and its restart policy never brings it back", Duration.ofMillis(1500),
                () -> deploys(own).size() > deploysBefore || workload.running);
        });
    }

    private static List<RecordedChanges.Recorded> deploys(int instanceId) {
        return RecordedChanges.withFact(Models.get(InstanceModel.class), instanceId, HohenheimActivityAction.DEPLOYED);
    }

    private static String statusOf(int instanceId) {
        return String.valueOf((Object) Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS));
    }

    /** A container app on this server's own daemon, publishing its port 8080 on loopback, restarted on a crash. */
    private static int containerApp(String name) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "fake/app");
        settings.put("tag", "v1");
        settings.put("container_port", 8080);
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, DockerContainerKind.ID.toString());
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static int instanceRecord(String name) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
        row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
        row.set(InstanceModel.HOST_ID, hostId);
        // This journey starts from a workload nobody watches: opt out of the restart default until step 2.
        row.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_NONE);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }
}
