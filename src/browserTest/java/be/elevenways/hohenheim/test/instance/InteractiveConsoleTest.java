package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.FakeChannelLink;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.instance.ConsoleKind;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimChannels;
import be.elevenways.hohenheim.server.instance.InstanceConsoleHandler;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.websocket.WebSocketSession;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The interactive console ({@code console_kind=tty}) as a DAEMON-FREE journey through the
 * real console channel handler and the real hub, against {@link FakeNativeDaemons}: the declared
 * kind reaches the driver as a pseudo-terminal, keystrokes and resize frames reach the
 * workload, output is relayed raw, and a PLAIN console keeps every one of the old
 * guarantees (read-only input, newline translation). The real-daemon half is
 * {@code InstanceConsoleLiveTest}.
 */
class InteractiveConsoleTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Bounded wait: the console output and stdin are pumped by threads of their own. */
    private static final Duration WAIT = Duration.ofSeconds(10);

    private static SqlDatasource datasource;
    private static int hostId;
    private static final String HOST = "interactive-console-host";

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
    void anInteractiveConsoleCarriesKeystrokesAndGeometryAndRelaysOutputRaw() {
        Db.run(datasource, () -> {
            // 1. The setting is the declaration: the driver gets a pseudo-terminal.
            int instanceId = instanceRecord("console-tty", ConsoleKind.TTY.token());
            new InstanceService().deploy(instanceId);
            String handle = FakeNativeDaemons.handleOf(instanceId);
            FakeNativeDaemons.FakeWorkload workload = workload(handle);
            assertThat(workload.tty)
                .as("step 1: console_kind=tty creates the workload with a pseudo-terminal")
                .isTrue();
            assertThat(workload.geometry)
                .as("step 1: nobody has sized it yet").isNull();

            // 2. A granted viewer opens the console channel: the hub attaches interactively.
            FakeChannelLink<Object, Object> link = viewer("tty-viewer", instanceId);
            InstanceConsoleHandler handler = new InstanceConsoleHandler(link);
            handler.onOpen(instanceId);
            assertThat(link.isClosed()).as("step 2: the viewer is admitted").isFalse();
            assertThat(handler.revalidate(new RevalidatingSession()))
                .as("step 2: and stays admitted at its link's revalidation").isTrue();
            FakeNativeDaemons.ScriptedStream stream = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);
            assertThat(stream).as("step 2: the hub attached to the driver's console").isNotNull();

            // 3. Terminal bytes are relayed VERBATIM: a pseudo-terminal already emits \r\n
            //    and escape sequences, and re-translating them would corrupt the TUI.
            String painted = "[2J[Hready\r\n";
            stream.push(painted);
            Poll.until("step 3: the output reached the viewer", WAIT, () -> !link.submitted().isEmpty());
            assertThat(texts(link))
                .as("step 3: raw terminal bytes, no newline translation")
                .isEqualTo(painted);

            // 4. Keystrokes reach the workload's stdin exactly as typed: no newline is
            //    appended (a terminal gets \r from the Enter key, not a line).
            handler.onMessage("ls\r");
            Poll.until("step 4: the keystrokes reached stdin", WAIT, () -> !stream.stdinWrites().isEmpty());
            assertThat(stream.stdinWrites())
                .as("step 4: keystrokes are written verbatim").containsExactly("ls\r");

            // 5. A resize control frame becomes the pseudo-terminal's geometry and is
            //    NOT typed into the workload.
            handler.onMessage("{\"type\":\"resize\",\"cols\":120,\"rows\":40}");
            assertThat(workload.geometry)
                .as("step 5: the viewer's geometry reached the driver").isEqualTo("120x40");
            assertThat(stream.stdinWrites())
                .as("step 5: the control frame never reaches stdin").containsExactly("ls\r");

            // 6. Closing the link detaches the viewer; the session itself lives on.
            handler.onClose();
            stream.push("after close\r\n");
            assertThat(texts(link))
                .as("step 6: a closed viewer receives nothing more")
                .doesNotContain("after close");
            assertThat(InstanceConsoles.peek(instanceId))
                .as("step 6: the hub keeps the workload's session").isNotNull();
        });
    }

    @Test
    void aPlainConsoleStaysReadOnlyAndTranslatesNewlines() {
        Db.run(datasource, () -> {
            // 1. No declaration is the plain default: a pipe, not a terminal.
            int instanceId = instanceRecord("console-plain", null);
            new InstanceService().deploy(instanceId);
            String handle = FakeNativeDaemons.handleOf(instanceId);
            assertThat(workload(handle).tty)
                .as("step 1: the default console is a plain pipe").isFalse();

            FakeChannelLink<Object, Object> link = viewer("plain-viewer", instanceId);
            InstanceConsoleHandler handler = new InstanceConsoleHandler(link);
            handler.onOpen(instanceId);
            FakeNativeDaemons.ScriptedStream stream = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);

            // 2. A pipe's bare \n leaves the terminal cursor mid-line: translated.
            stream.push("line one\nline two\n");
            Poll.until("step 2: the output reached the viewer", WAIT, () -> !link.submitted().isEmpty());
            assertThat(texts(link))
                .as("step 2: the plain console translates \\n to \\r\\n")
                .isEqualTo("line one\r\nline two\r\n");

            // 3. Inbound text is IGNORED: a non-TTY container never echoes, so keystrokes
            //    would be invisible typing -- commands ride the console operation.
            handler.onMessage("ls\r");
            handler.onMessage("{\"type\":\"resize\",\"cols\":120,\"rows\":40}");
            assertThat(stream.stdinWrites())
                .as("step 3: nothing typed on the channel reaches a plain console").isEmpty();
            assertThat(workload(handle).geometry)
                .as("step 3: and a plain pipe has no geometry to set").isNull();

            // 4. The form's lane still works and still appends the line ending.
            InstanceConsoles.sendCommand(instanceId, "status");
            assertThat(stream.stdinWrites())
                .as("step 4: the command form remains the plain console's input")
                .containsExactly("status\n");
            handler.onClose();
        });
    }

    /**
     * A product-generated instance's console is its product's on every surface: the generic channel is one, so it
     * refuses the viewer the console operation refuses, even while the product holds a live TTY session.
     */
    @Test
    void aGeneratedInstancesConsoleChannelIsRefused() {
        Db.run(datasource, () -> {
            // 1. A product tier lowers a TTY workload and holds its console session (GameDomains' lane).
            int[] id = new int[1];
            OwnedInstances.inScopeUnchecked("site", SiteModel.MODEL_ID, 424242, () -> {
                id[0] = instanceRecord("console-generated", ConsoleKind.TTY.token());
                new InstanceService().deploy(id[0]);
            });
            int instanceId = id[0];
            InstanceConsoles.Viewer product = InstanceConsoles.attach(instanceId);
            FakeNativeDaemons.ScriptedStream stream =
                FakeNativeDaemons.CONSOLE_STREAMS.get(FakeNativeDaemons.handleOf(instanceId));
            assertThat(stream).as("step 1: the product's session is live").isNotNull();

            // 2. A viewer holding manage on the row opens the generic channel: refused by policy, like the operation.
            InstanceConsoleHandler handler = new InstanceConsoleHandler(viewer("generated-viewer", instanceId));
            assertThatThrownBy(() -> handler.onOpen(instanceId)).as("step 2: refused by policy")
                .isInstanceOf(DomainRefusal.class).hasMessage("Not permitted");
            assertThat(handler.revalidate(new RevalidatingSession()))
                .as("step 2: and never revalidates either").isFalse();

            // 3. Nothing it types reaches the product's TTY.
            handler.onMessage("rm -rf /\r");
            assertThat(stream.stdinWrites()).as("step 3: no raw input reached the generated workload").isEmpty();
            product.close();
        });
    }

    @Test
    void anUnknownConsoleKindRefusesToDeployByName() {
        Db.run(datasource, () -> {
            // The reserved word from the old plan is NOT a member: fail closed, never plain.
            int instanceId = instanceRecord("console-unknown", "janeway");
            assertThatThrownBy(() -> new InstanceService().deploy(instanceId))
                .isInstanceOf(Violations.class)
                .hasMessageContaining("console_kind");
            assertThat(FakeNativeDaemons.DAEMONS.getOrDefault(HOST, Map.of()))
                .as("nothing was created for a declaration this build does not know")
                .doesNotContainKey(FakeNativeDaemons.handleOf(instanceId));
        });
    }

    // -----------------------------------------------------------------------

    private static FakeNativeDaemons.FakeWorkload workload(String handle) {
        FakeNativeDaemons.FakeWorkload workload = FakeNativeDaemons.DAEMONS
            .getOrDefault(HOST, Map.of()).get(handle);
        assertThat(workload).as("the fake daemon holds " + handle).isNotNull();
        return workload;
    }

    /** A user holding {@code manage} on the record, which implies {@code console}. */
    private static Principal grantedViewer(String label, int instanceId) {
        UUID userId = ApiSupport.user(label + "@hohenheim.local", "Console " + label);
        RecordGrants.grant(GrantSubjectType.USER, userId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.MANAGE, true);
        return new UserPrincipal(userId, "Console " + label);
    }

    private static int instanceRecord(String name, @Nullable String consoleKind) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("image", "fake/image"));
        if (consoleKind != null) {
            settings.put(ConsoleKind.SETTING, consoleKind);
        }
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** @return a link of the console channel, as a user holding {@code manage} on the record opens it */
    private static FakeChannelLink<Object, Object> viewer(String label, int instanceId) {
        return new FakeChannelLink<>(HohenheimChannels.INSTANCE_CONSOLE, "console-" + label)
            .principal(grantedViewer(label, instanceId));
    }

    /** @return what the handler submitted to the link, as the terminal writes it */
    private static String texts(FakeChannelLink<Object, Object> link) {
        StringBuilder written = new StringBuilder();
        for (Object frame : link.submitted()) {
            written.append(frame);
        }
        return written.toString();
    }

    /** The socket a link's revalidation is asked for; the handler reads its own link. */
    private static final class RevalidatingSession implements WebSocketSession {

        @Override
        public <T> @Nullable T getParameter(ParameterDefinition<T> parameter) {
            return null;
        }

        @Override public void sendText(String message) {}
        @Override public void sendBinary(byte[] data) {}
        @Override public void close() {}
        @Override public void close(int code, String reason) {}
        @Override public boolean isOpen() { return true; }
    }
}
