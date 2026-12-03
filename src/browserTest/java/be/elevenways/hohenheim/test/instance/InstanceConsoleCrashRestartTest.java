package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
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

import java.time.Duration;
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
        });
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
