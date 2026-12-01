package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.server.cms.InstanceParts;
import be.elevenways.hohenheim.server.game.GameAsk;
import be.elevenways.hohenheim.server.game.GameAsks;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.game.GameTemplateSeeder;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.PublishedPortProbe;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimMcpTest;
import be.elevenways.hohenheim.test.PlacedActionClicks;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.text.InOrder;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.common.operation.PlacementSurface;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRunModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepRunModel;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.common.task.record.StepStatus;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import be.elevenways.zenit.test.support.TestAccessContexts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The console line is one placed operation: both instance panels place it with the line asked in its dialog (the
 * console tab posts to the same invoke), the admin click, the API and a schedule step each send the line and record it
 * once, a blank line is refused by the form, a product-generated instance is refused on every surface, and a game
 * package's action is a line sent and recorded by the same writer, by tool too (game_command), whose app read names
 * the package's actions and the figures its server told.
 *
 * AIDEV-NOTE: daemon-free, over {@link FakeNativeDaemons}' recorded console stdin; the surfaces are driven through the
 * pipeline exactly as the invoke route, {@code InstanceApi} and the schedule runner build their request.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class PlacedConsoleCommandTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String HOST = "placed-console-host";

    /** A package for a server without RCON: asked by its console, with a quick command taking one input. */
    private static final String CONSOLE_PACKAGE = """
        {
          "v": 1,
          "name": "Arena",
          "asks": {"console": {"protocol": "hohenheim:console"}},
          "facts": {
            "map": {"type": "hohenheim:text", "label": "Map", "ask": "console", "send": "status",
                    "pattern": "map: ([a-z0-9_]+)"}
          },
          "actions": {
            "change_map": {"label": "Change map", "send": "changelevel {text}", "inputs": {"text": {"label": "Map"}}}
          },
          "commands": ["change_map"]
        }
        """;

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
    void theConsoleLineIsOnePlacedOperationOnEverySurface() {
        Db.run(datasource, () -> {
            // 1. Both instance panels place the operation and ask its line.
            PanelAction<Row> onAdmin = PlacedActionClicks.placed(InstanceParts.admin(),
                "console_command_instance");
            PanelAction<Row> onManage = PlacedActionClicks.placed(InstanceParts.manage(),
                "console_command_instance");
            assertThat(onAdmin.operation()).as("step 1: the admin places the console operation")
                .isEqualTo(InstanceOperations.CONSOLE_COMMAND);
            assertThat(onManage.operation()).as("step 1: and so does /manage")
                .isEqualTo(InstanceOperations.CONSOLE_COMMAND);
            assertThat(onAdmin.asksInput()).as("step 1: the line is asked in the action's form").isTrue();

            // 2. A running authored instance: the admin click and the API each send their line once and record it.
            int instanceId = instanceRecord("placed-console");
            // The console takes each line and prints nothing after it, so a typed line's reader is answered at once.
            for (String line : List.of("say admin", "say api", "say scheduled",
                    "rcon-password rcon-secret-placed-console-0042", "kick Woutie_", "changelevel cp_dustbowl")) {
                FakeNativeDaemons.answerOnConsole(instanceId, line, "");
            }
            new InstanceService().deploy(instanceId);
            Row row = Models.get(InstanceModel.class).findById(instanceId);
            send(CmsPlacementSurface.ADMIN_ACTION, row, "say admin");
            send(ZenitPlacementSurface.HTTP_API, row, "say api");
            FakeNativeDaemons.ScriptedStream stream =
                FakeNativeDaemons.CONSOLE_STREAMS.get(FakeNativeDaemons.handleOf(instanceId));
            assertThat(stream).as("step 2: the console session is open").isNotNull();
            Poll.until("step 2: both lines reached stdin", WAIT, () -> stream.stdinWrites().size() >= 2);
            InOrder.assertThat(String.join("", stream.stdinWrites())).as("step 2: each line once, in order")
                .contains("say admin", "say api");
            assertThat(consoleRows(instanceId)).as("step 2: one activity row per line").isEqualTo(2);

            // 3. A schedule step sends its stored line through the same operation, recorded the same way.
            UUID runAs = ApiSupport.user("placed-console-runner@test", "Console Runner");
            RecordGrants.grant(GrantSubjectType.USER, runAs, InstanceModel.MODEL_ID, instanceId,
                HohenheimCapabilities.MANAGE, true);
            int schedule = schedule(instanceId, runAs);
            step(schedule, Map.of(InstanceOperations.COMMAND.getName(), "say scheduled"));
            Row run = new RecordSchedules(datasource).runNow(schedule);
            Row stepRun = Models.get(RecordScheduleStepRunModel.class).findForRun(run.get(RecordScheduleRunModel.ID))
                .get(0);
            assertThat(stepRun.get(RecordScheduleStepRunModel.STATUS)).as("step 3: the scheduled line ran")
                .isEqualTo(StepStatus.OK.storageKey());
            Poll.until("step 3: the scheduled line reached stdin", WAIT, () -> stream.stdinWrites().size() >= 3);
            assertThat(consoleRows(instanceId)).as("step 3: and was recorded once").isEqualTo(3);

            // 4. A blank line is refused by the form before anything is sent or recorded.
            assertThat(catchThrowable(() -> send(CmsPlacementSurface.ADMIN_ACTION, row, "")))
                .as("step 4: the form refuses a blank line").isInstanceOf(Violations.class);
            assertThat(stream.stdinWrites()).as("step 4: nothing more reached stdin").hasSize(3);
            assertThat(consoleRows(instanceId)).as("step 4: nor the activity log").isEqualTo(3);

            // 5. A product-generated instance is refused on every surface: no offer, no invoke, nothing recorded.
            int generatedId = generatedInstanceRecord("placed-console-generated");
            Row generated = Models.get(InstanceModel.class).findById(generatedId);
            assertThat(OperationPipeline.offer(InstanceOperations.CONSOLE_COMMAND, TestAccessContexts.allAllowed(),
                    generated))
                .as("step 5: the admin offers nothing on a generated instance")
                .isNotInstanceOf(OperationPipeline.Offer.Available.class);
            for (PlacementSurface surface : List.of(CmsPlacementSurface.ADMIN_ACTION, ZenitPlacementSurface.HTTP_API,
                    ZenitPlacementSurface.SCHEDULE_STEP)) {
                assertThat(catchThrowable(() -> send(surface, generated, "say generated")))
                    .as("step 5: %s refuses a generated instance", surface.id()).isInstanceOf(DomainRefusal.class);
            }
            assertThat(consoleRows(generatedId)).as("step 5: and nothing was recorded on it").isZero();

            // 6. Its activity line names the command it sent, and a secret the app holds never reaches it.
            List<RecordedChanges.Recorded> lines = RecordedChanges.withFact(Models.get(InstanceModel.class),
                instanceId, HohenheimActivityAction.CONSOLE_COMMAND);
            assertThat(RecordedChanges.heading(lines.getFirst().actionId(), "en"))
                .as("step 6: the activity line names the command").contains("console command say admin to");
            new InstanceVariables().setValue(instanceId, null, "RCON_PASSWORD", VariableKind.SECRET.token(),
                "rcon-secret-placed-console-0042");
            send(CmsPlacementSurface.ADMIN_ACTION, row, "rcon-password rcon-secret-placed-console-0042");
            List<RecordedChanges.Recorded> after = RecordedChanges.withFact(Models.get(InstanceModel.class),
                instanceId, HohenheimActivityAction.CONSOLE_COMMAND);
            String secretLine = RecordedChanges.heading(after.getLast().actionId(), "en");
            assertThat(secretLine).as("step 6: the line it sent is named").contains("rcon-password");
            assertThat(List.of(secretLine,
                    String.valueOf(after.getLast().fact(HohenheimActivityAction.CONSOLE_COMMAND))))
                .as("step 6: and the secret never reaches the activity log")
                .noneSatisfy(text -> assertThat(text).contains("rcon-secret-placed-console-0042"));

            // 7. A game action is a line its app's package declares, sent through the same writer: Kick sends its
            //    line with the player filled in and records it as a console line; a player that is not one word is
            //    refused before anything is sent.
            Row packaged = Models.get(InstanceModel.class).findById(instanceId);
            Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(packaged));
            settings.put(GamePackages.SETTING, GameTemplateSeeder.MINECRAFT_PACKAGE);
            packaged.set(InstanceModel.SETTINGS, settings);
            Models.get(InstanceModel.class).save(packaged);
            int sent = stream.stdinWrites().size();
            act(packaged, "kick", "Woutie_");
            Poll.until("step 7: the kick reached stdin", WAIT, () -> stream.stdinWrites().size() > sent);
            assertThat(String.join("", stream.stdinWrites().subList(sent, stream.stdinWrites().size())))
                .as("step 7: the action's line, the player filled in").startsWith("kick Woutie_");
            List<RecordedChanges.Recorded> kicked = RecordedChanges.withFact(Models.get(InstanceModel.class),
                instanceId, HohenheimActivityAction.CONSOLE_COMMAND);
            assertThat(RecordedChanges.heading(kicked.getLast().actionId(), "en"))
                .as("step 7: its activity line names the line Kick sent").contains("console command kick Woutie_ to");
            assertThat(catchThrowable(() -> act(packaged, "kick", "Woutie_ op skerit")))
                .as("step 7: a player that is not one word is refused").isInstanceOf(Violations.class);
            assertThat(stream.stdinWrites()).as("step 7: and nothing more reached stdin").hasSize(sent + 1);

            // 8. A package for a server without RCON: its quick command sends its line with the one input filled in,
            //    and its console way of asking types its line into the console and reads the answer from what the
            //    console says next, by the fact's pattern.
            settings.put(GamePackages.SETTING, CONSOLE_PACKAGE);
            packaged.set(InstanceModel.SETTINGS, settings);
            Models.get(InstanceModel.class).save(packaged);
            int beforeCommand = stream.stdinWrites().size();
            OperationPipeline.invoke(OperationRequest.of(InstanceOperations.GAME_ACTION,
                    CmsPlacementSurface.ADMIN_ACTION)
                .caller(TestAccessContexts.allAllowed())
                .subjects(List.of(packaged))
                .form(Map.of(InstanceOperations.GAME_ACTION_NAME.getName(), "change_map",
                    InstanceOperations.GAME_ACTION_TEXT.getName(), "cp_dustbowl")));
            Poll.until("step 8: the command reached stdin", WAIT, () -> stream.stdinWrites().size() > beforeCommand);
            assertThat(String.join("", stream.stdinWrites().subList(beforeCommand, stream.stdinWrites().size())))
                .as("step 8: Change map's line, its map filled in").startsWith("changelevel cp_dustbowl");
            int beforeAsk = stream.stdinWrites().size();
            // The fake server answers once the line arrives, as a real console does.
            Thread answering = Thread.ofVirtual().start(() -> {
                Poll.until("step 8: the console was asked", WAIT, () -> stream.stdinWrites().size() > beforeAsk);
                stream.push("hostname: Arena | map: cp_dustbowl | players: 9\n");
            });
            InstanceFigures.Figure asked = InstanceFigures.read(new InstanceFigures.Target(instanceId,
                GamePackages.parse(CONSOLE_PACKAGE), Map.of(), PublishedPortProbe.local(), InstanceStatus.RUNNING,
                null), null);
            try {
                answering.join(WAIT);
            } catch (InterruptedException interrupted) {
                throw new IllegalStateException(interrupted);
            }
            assertThat(String.join("", stream.stdinWrites().subList(beforeAsk, stream.stdinWrites().size())))
                .as("step 8: the console was sent the fact's line").startsWith("status");
            assertThat(asked.facts()).as("step 8: and the map read from its answer").containsEntry("map", "cp_dustbowl");
            //    The round's time limit cuts a console ask as it cuts a port's: an asking whose time is spent
            //    reaching the console sends no line and answers nothing.
            int beforeSpent = stream.stdinWrites().size();
            assertThat(GameAsks.CONSOLE.ask(new GameAsk.Asking(instanceId, PublishedPortProbe.local(), null, Map.of(),
                Map.of(), List.of("status"), List.of(), Duration.ZERO))).as("step 8: a spent round asks nothing")
                .isNull();
            assertThat(stream.stdinWrites()).as("step 8: and no line reached the console").hasSize(beforeSpent);

            // 9. By tool: an assistant of the operator sends Change map with its map through game_command, the same
            //    operation, its line recorded as a console line, and is answered what the console printed in the moment
            //    after it, as someone else's text; an action the package does not declare is refused in its own words
            //    and sends nothing.
            URI endpoint = URI.create("http://127.0.0.1:" + APP.port() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
            McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession tools = HohenheimMcpTest.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = HohenheimMcpTest.code(InstanceModel.MODEL_ID, instanceId, TenantConduits.operator());
            int beforeTool = stream.stdinWrites().size();
            int rowsBeforeTool = consoleRows(instanceId);
            FakeNativeDaemons.answerOnConsole(instanceId, "changelevel ctf_2fort", "Changing map to ctf_2fort\n");
            McpHttpSession.Answer sentByTool = tools.call("game_command", Map.of("code", code, "action", "change_map",
                "text", "ctf_2fort", "request", UUID.randomUUID().toString()));
            assertThat(sentByTool.error()).as("step 9: " + sentByTool.text()).isFalse();
            assertThat(sentByTool.text()).as("step 9: a package without RCON types it, and says what it printed")
                .contains("sent: typed into the app's console; what it printed")
                .contains("Changing map to ctf_2fort");
            assertThat(String.join("", stream.stdinWrites().subList(beforeTool, stream.stdinWrites().size())))
                .as("step 9: Change map's line, its map filled in").startsWith("changelevel ctf_2fort");
            assertThat(consoleRows(instanceId)).as("step 9: recorded once, as a console line")
                .isEqualTo(rowsBeforeTool + 1);
            McpHttpSession.Answer unknown = tools.call("game_command", Map.of("code", code, "action", "kick",
                "player", "Woutie_", "request", UUID.randomUUID().toString()));
            assertThat(unknown.error()).as("step 9: an action the package lacks is refused").isTrue();
            assertThat(unknown.text()).as("step 9: in its own words, naming the actions it does declare")
                .contains("kick is not an action of this app's game package; its actions are").contains("change_map");
            assertThat(stream.stdinWrites()).as("step 9: and nothing more reached stdin").hasSize(beforeTool + 1);

            // 10. A read of the app lists the package's actions with what each asks, and the figures the console
            //     told in the one round the hub asked; a second read at once asks the console nothing more.
            int beforeRead = stream.stdinWrites().size();
            Thread answeringRead = Thread.ofVirtual().start(() -> {
                Poll.until("step 10: the console was asked", WAIT, () -> stream.stdinWrites().size() > beforeRead);
                stream.push("hostname: Arena | map: ctf_2fort | players: 9\n");
            });
            McpHttpSession.Answer read = tools.call("read", Map.of("codes", List.of(code)));
            try {
                answeringRead.join(WAIT);
            } catch (InterruptedException interrupted) {
                throw new IllegalStateException(interrupted);
            }
            assertThat(read.error()).as("step 10: " + read.text()).isFalse();
            assertThat(read.text()).as("step 10: the actions with what they ask, and the figures told")
                .contains("game_action: change_map (text): Change map").contains("game_state: answering")
                .contains("map: ctf_2fort");
            int afterRead = stream.stdinWrites().size();
            assertThat(tools.call("read", Map.of("codes", List.of(code))).text())
                .as("step 10: read again, the held figure").contains("map: ctf_2fort");
            assertThat(stream.stdinWrites()).as("step 10: and the console was asked no second time")
                .hasSize(afterRead);

            // 11. A game app whose server reads as silent says why, fact by fact: here its package asks on a port
            //     named game that it publishes on no host port, so nothing was ever asked (R4: silent, no reason).
            Row unpublished = Models.get(InstanceModel.class).findById(instanceId);
            Map<String, Object> shownSettings = new LinkedHashMap<>(InstanceModel.settingsOf(unpublished));
            shownSettings.put(GamePackages.SETTING, GameTemplateSeeder.MINECRAFT_PACKAGE);
            shownSettings.remove(PublishedPort.FIELD);
            unpublished.set(InstanceModel.SETTINGS, shownSettings);
            Models.get(InstanceModel.class).save(unpublished);
            InstanceFigures.shutdown();
            String silent = tools.call("read", Map.of("codes", List.of(code))).text();
            assertThat(silent).as("step 11: silent, and why").contains("game_state: silent")
                .contains("players: not asked: ").contains("asks on the published port named game, and this app"
                    + " publishes no such port on a host port");
        });
    }

    /** The request every surface builds: the caller, the one instance and the line as the form's value. */
    private static void send(PlacementSurface surface, Row instance, String line) {
        OperationPipeline.invoke(OperationRequest.of(InstanceOperations.CONSOLE_COMMAND, surface)
            .caller(TestAccessContexts.allAllowed())
            .subjects(List.of(instance))
            .form(Map.of(InstanceOperations.COMMAND.getName(), line)));
    }

    /** A game action the way the Play tab's player menu posts it: the action's name and the player. */
    private static void act(Row instance, String action, String player) {
        OperationPipeline.invoke(OperationRequest.of(InstanceOperations.GAME_ACTION, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TestAccessContexts.allAllowed())
            .subjects(List.of(instance))
            .form(Map.of(InstanceOperations.GAME_ACTION_NAME.getName(), action,
                InstanceOperations.GAME_ACTION_PLAYER.getName(), player)));
    }

    private static int consoleRows(int instanceId) {
        return RecordedChanges.withFact(Models.get(InstanceModel.class), instanceId,
            HohenheimActivityAction.CONSOLE_COMMAND).size();
    }

    private static int instanceRecord(String name) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image")));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** An instance a product tier generated: only the generated-row lane may stamp that attribution. */
    private static int generatedInstanceRecord(String name) {
        int[] id = new int[1];
        try {
            GeneratedRows.as(new GeneratedRows.Attribution("test:product", InstanceModel.MODEL_ID.toString(), null),
                () -> id[0] = instanceRecord(name));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return id[0];
    }

    private static int schedule(int instanceId, UUID runAs) {
        Model schedules = Models.get(RecordScheduleModel.class);
        Row schedule = schedules.createEmptyRow();
        schedule.set(RecordScheduleModel.MODEL, InstanceModel.MODEL_ID.toString());
        schedule.set(RecordScheduleModel.RECORD_ID, String.valueOf(instanceId));
        schedule.set(RecordScheduleModel.NAME, "scheduled console line");
        schedule.set(RecordScheduleModel.CRON, "0 4 * * *");
        schedule.set(RecordScheduleModel.ENABLED, true);
        schedule.set(RecordScheduleModel.NEXT_FIRE_AT, Now.instant().plusSeconds(86_400));
        schedule.set(RecordScheduleModel.RUN_AS, runAs);
        schedules.save(schedule);
        return schedule.get(RecordScheduleModel.ID);
    }

    private static void step(int scheduleId, Map<String, Object> input) {
        Model steps = Models.get(RecordScheduleStepModel.class);
        Row step = steps.createEmptyRow();
        step.set(RecordScheduleStepModel.SCHEDULE_ID, scheduleId);
        step.set(RecordScheduleStepModel.POSITION, 1);
        step.set(RecordScheduleStepModel.ACTION, InstanceOperations.CONSOLE_COMMAND.id().toString());
        step.set(RecordScheduleStepModel.INPUT, input);
        step.set(RecordScheduleStepModel.FAILURE_POLICY, StepFailurePolicy.ABORT.storageKey());
        step.set(RecordScheduleStepModel.RETRY_LIMIT, 3);
        steps.save(step);
    }
}
