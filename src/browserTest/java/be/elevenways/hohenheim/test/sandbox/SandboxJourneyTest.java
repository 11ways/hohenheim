package be.elevenways.hohenheim.test.sandbox;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimChannels;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.SandboxAccessModel;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.cms.TrafficActivityHandler;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.instance.SystemVariables;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceCopies;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceTemplateCapture;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.GuestGroup;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.WorkloadNetworks;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.sandbox.SandboxApi;
import be.elevenways.hohenheim.server.sandbox.SandboxBudget;
import be.elevenways.hohenheim.server.sandbox.SandboxDoor;
import be.elevenways.hohenheim.server.sandbox.SandboxFolders;
import be.elevenways.hohenheim.server.sandbox.SandboxKeys;
import be.elevenways.hohenheim.server.sandbox.SandboxTiers;
import be.elevenways.hohenheim.server.sandbox.Sandboxes;
import be.elevenways.hohenheim.server.security.WorkloadNetwork;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.task.SweepSandboxes;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.DestinationKernel;
import be.elevenways.hohenheim.test.FreePorts;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeContainerFiles;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.instance.ForwardingKindHandler;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.auth.CapabilityScopes;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.KeyedPrincipal;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.channel.Channel;
import be.elevenways.zenit.common.channel.KeyedChannel;
import be.elevenways.zenit.common.channel.SessionClock;
import be.elevenways.zenit.common.channel.SyncedRefs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.registry.Registries;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.EndpointRoute;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduleKind;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.http.Doors;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.FakeChannelLink;
import org.assertj.core.api.SoftAssertions;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An app's sandboxes through its own sandbox key, on a fake daemon: tasks made within their budget and their server's
 * room, a command, its time and its output limit, a file in and out, one use at a time, its request slots, the idle
 * sweep, a kill that cannot start, a removal its server refuses, the key's reach, the app's delete and trash, a
 * restart's orphan, the allowance as the operator's word, Hohenheim's own variable names as nobody else's, the sandbox
 * door an app of this server calls them through, and the computer tier's budget, record and every refusal before its
 * server is asked.
 * AIDEV-NOTE: hermetic, so what a real kernel does (no network, the memory kill, the pid limit, the folder size) is
 * proven live on a real daemon (Daystrom, 2026-12-07), never here; here the daemon answers what
 * the test scripts, and the create body is what is asserted of the confinement.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SandboxJourneyTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "sandbox-journey-";
    private static final String DIGEST = "sha256:" + "ab12".repeat(16);
    private static final String PINNED = "fake/sandbox:1@" + DIGEST;
    private static final String MAIN_URL = "https://sandbox-journey.example";

    private static int appA;
    private static int appB;
    private static String keyA;
    private static String keyB;
    private static String adminKey;
    private static String savedImages;
    private static Integer savedOutputKb;
    private static Integer savedFileKb;
    private static String savedMainUrl;

    @BeforeAll
    static void seed() {
        HostFixtures.admitLocal();
        savedImages = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES);
        savedOutputKb = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.OUTPUT_KB);
        savedFileKb = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.FILE_KB);
        savedMainUrl = ServerSettings.VALUES.getValue(ServerSettings.Network.MAIN_URL);
        ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, MAIN_URL);
        // An unpinned line is never offered: only the digest-pinned one is.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES,
            "fake/unpinned:latest\n" + PINNED);
        // A sandbox is charged its memory plus its 64 MB folder: room for two of 48 MB, or one unasked of 64 MB.
        // Made beside a daemon with no default bridge, so their grant hands them the main URL whatever the host's own
        // Docker has: an address read off the real daemon would be held, and step 1 of the task journey would read it.
        FakeDockerDaemon bridgeless = new FakeDockerDaemon();
        bridgeless.install();
        try {
            appA = app("a", 2, 224, 2, 224);
            appB = app("b", 1, 128, 1, 128);
        } finally {
            FakeDockerDaemon.restore();
            bridgeless.close();
        }
        UUID adminId = Models.get(UserModel.class).find()
            .where(UserModel.EMAIL.eq("test@hohenheim.local")).first().get(UserModel.ID);
        adminKey = ApiKeyService.create(adminId, PREFIX + "admin", List.of("hohenheim.*"), null).plaintext();
    }

    @AfterAll
    static void cleanUp() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES, savedImages);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.OUTPUT_KB, savedOutputKb);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.FILE_KB, savedFileKb);
        ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, savedMainUrl);
        for (int app : List.of(appA, appB)) {
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> SandboxKeys.withdrawFrom(app));
            HardDeletes.byId(Models.get(InstanceModel.class), app);
        }
    }

    /** Journey: the key, the budget, commands, files, one use at a time, the sweep, the key's reach, the end. */
    @Test
    void anAppRunsItsOwnSandboxesWithinItsBudgetAndNothingElse() throws Exception {
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        daemon.keepsRunningWhenNamed(ControllerScope.kindPrefix(ControllerScope.KIND_SANDBOX));
        try {
            // 1. The sweep hands each app with a budget its key, as a file secret only its release reads.
            new SweepSandboxes().executor(null);
            keyA = keyOf(appA);
            keyB = keyOf(appB);
            assertThat(keyA).as("step 1: app A has a key").isNotBlank();
            assertThat(keyB).as("step 1: app B has another").isNotBlank().isNotEqualTo(keyA);
            assertThat(addressOf(appA)).as("step 1: and Hohenheim's address beside it, the main URL")
                .isEqualTo(MAIN_URL);
            assertThat(new SweepSandboxes().schedules()).as("step 1: the sweep runs at every start too")
                .extracting(ScheduleDeclaration::kind).contains(ScheduleKind.BOOT_AND_CRON);

            // 2. A's budget, the installation's pinned images narrowed by nothing: the unpinned line is not offered.
            HttpResponse<String> listed = call(keyA, "GET", "/api/v1/sandboxes", null);
            assertThat(listed.statusCode()).as("step 2: listed (%s)", listed.body()).isEqualTo(200);
            assertThat(json(listed).get("budget")).as("step 2: its budget, a sandbox charged its memory and folder; "
                    + "tasks alone, so no computer, running memory or disk")
                .isEqualTo(Map.ofEntries(Map.entry("sandboxes", 2), Map.entry("memory_mb", 224),
                    Map.entry("charged_mb", 0), Map.entry("work_mb", 64), Map.entry("images", List.of(PINNED)),
                    Map.entry("tiers", List.of("task")), Map.entry("networks", List.of("none")),
                    Map.entry("computers", 0), Map.entry("computer_images", List.of()),
                    Map.entry("running_memory_mb", 0), Map.entry("disk_gb", 0),
                    Map.entry("folder_mb", 0), Map.entry("folder_largest_mb", 0), Map.entry("folder_used_mb", 0)));

            // 3. Made within the budget, by name and tag, confined as the hardening stamps it.
            HttpResponse<String> first = create(keyA, "fake/sandbox:1", 48);
            assertThat(first.statusCode()).as("step 3: made (%s)", first.body()).isEqualTo(201);
            int sandboxA = ((Number) json(first).get("id")).intValue();
            String handle = Sandboxes.handleOf(sandboxA);
            assertThat(json(first)).as("step 3: what the app reads")
                .containsEntry("image", PINNED).containsEntry("state", "ready").containsEntry("memory_mb", 48)
                .containsEntry("work_path", "/work");
            assertThat(daemon.isRunning(handle)).as("step 3: its container runs").isTrue();
            Map<String, Object> body = daemon.createBodyOf(handle);
            Map<?, ?> host = (Map<?, ?>) body.get("HostConfig");
            assertThat(body).as("step 3: as the sandbox user, in /work, kept alive by its keeper")
                .containsEntry("User", "1000:1000").containsEntry("WorkingDir", "/work")
                .containsEntry("Image", PINNED)
                .containsEntry("Entrypoint", Sandboxes.KEEPER);
            assertThat(body).as("step 3: no environment of the app at all").doesNotContainKey("Env");
            assertThat(host.get("NetworkMode")).as("step 3: no network").isEqualTo("none");
            assertThat(host.get("ReadonlyRootfs")).as("step 3: a read-only root").isEqualTo(true);
            assertThat(host.get("Privileged")).as("step 3: never privileged").isNotEqualTo(true);
            assertThat(host.get("CapDrop")).as("step 3: no capability").isEqualTo(List.of("ALL"));
            assertThat(host.get("CapAdd")).as("step 3: none added").isIn(null, List.of());
            assertThat(((Number) host.get("Memory")).longValue()).as("step 3: its memory plus its folder, which the "
                + "kernel charges to it").isEqualTo((48L + 64L) << 20);
            assertThat(host.get("MemorySwap")).as("step 3: and no swap past it").isEqualTo(host.get("Memory"));
            assertThat(((Number) host.get("PidsLimit")).intValue()).as("step 3: the process limit").isEqualTo(64);
            assertThat(host.get("Mounts")).as("step 3: its working folder alone, no volume or socket of the app")
                .isEqualTo(List.of(Map.of("Type", "volume", "Source", Sandboxes.workVolumeOf(sandboxA),
                    "Target", "/work", "ReadOnly", false)));
            assertThat(String.valueOf(host.get("Tmpfs"))).as("step 3: a small /tmp nothing runs from")
                .contains("/tmp").contains("noexec").contains("size=16m");
            assertThat(host.get("Binds")).as("step 3: no host folder").isIn(null, List.of());
            assertThat(daemon.hasVolume(Sandboxes.workVolumeOf(sandboxA))).as("step 3: its folder exists").isTrue();
            assertThat(daemon.volumeOptionsOf(Sandboxes.workVolumeOf(sandboxA)).get("o"))
                .as("step 3: a folder in memory of its size, its user's alone, where nothing claims more than its owner, "
                    + "and what the app put there runs")
                .isEqualTo("size=" + (64L << 20) + ",uid=1000,gid=1000,mode=0700,nosuid,nodev");

            // 4. Refused before anything is made: an image not on the list, a memory past the installation's, one that
            //    wraps to a fitting int, a fraction, a memory whose charge with its folder is past what is left of the
            //    budget, and a third sandbox past its count.
            assertCode(create(keyA, "fake/unpinned:latest", null), 422, "sandbox_image_not_allowed", "step 4");
            assertCode(create(keyA, "fake/sandbox:1", 4096), 422, "sandbox_input_refused", "step 4");
            assertCode(create(keyA, "fake/sandbox:1", 4_294_967_344L), 422, "sandbox_input_refused",
                "step 4: a memory that wraps to 48 as an int");
            assertCode(call(keyA, "POST", "/api/v1/sandboxes", "{\"image\": \"fake/sandbox:1\", \"memory_mb\": 48.5}"),
                422, "sandbox_input_refused", "step 4: a fraction");
            assertCode(create(keyA, "fake/sandbox:1", 64), 409, "sandbox_budget_reached", "step 4");

            // 4a. Within the budget but past its server's room: refused as unavailable in the app's own words, how much
            //     it asked and nothing of the server, and nothing is booked.
            int local = HostModel.localHostId();
            int reserve = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB);
            HostFixtures.LocalHostState before = HostFixtures.captureLocal();
            HostFixtures.makeLocalPlaceable(InstanceCapacity.bookedMbOn(local) + 50 + reserve);
            HttpResponse<String> noRoom;
            try {
                noRoom = create(keyA, "fake/sandbox:1", 48);
            } finally {
                before.restore();
            }
            assertCode(noRoom, 503, "sandbox_unavailable", "step 4a");
            assertThat(String.valueOf(json(noRoom).get("message"))).as("step 4a: the app's words")
                .isEqualTo("There is no room for a sandbox of 112 MB right now; try again later.")
                .doesNotContain(String.valueOf(HostModel.nameOf(local)));
            assertThat(Sandboxes.of(appA)).as("step 4a: nothing booked").hasSize(1);

            // 4b. An image that declares a VOLUME is refused: the daemon would give it a volume on the host's disk.
            daemon.declaresVolumes(PINNED, "/data");
            daemon.declaresVolumes("fake/sandbox@" + DIGEST, "/data");
            HttpResponse<String> withVolume = create(keyA, "fake/sandbox:1", 48);
            daemon.declaresVolumes(PINNED);
            daemon.declaresVolumes("fake/sandbox@" + DIGEST);
            assertCode(withVolume, 422, "sandbox_image_not_allowed", "step 4b");
            assertThat(Sandboxes.of(appA)).as("step 4b: nothing kept of it").hasSize(1);
            HttpResponse<String> second = create(keyA, "fake/sandbox:1", 48);
            assertThat(second.statusCode()).as("step 4: the second fits (%s)", second.body()).isEqualTo(201);
            int secondA = ((Number) json(second).get("id")).intValue();
            assertCode(create(keyA, "fake/sandbox:1", 16), 409, "sandbox_budget_reached", "step 4");

            // 5. A command: its words as given, its exit code and its two outputs; a shell line is no command.
            List<String> exits = List.of("python3", "-c", "import sys; print('out'); sys.exit(3)");
            daemon.answerCommand(handle, exits, 3, "out\n", "err\n");
            HttpResponse<String> ran = exec(keyA, sandboxA, "{\"command\": [\"python3\", \"-c\", "
                + "\"import sys; print('out'); sys.exit(3)\"]}");
            assertThat(ran.statusCode()).as("step 5: ran (%s)", ran.body()).isEqualTo(200);
            assertThat(json(ran)).as("step 5: its end").containsEntry("exit_code", 3).containsEntry("stdout", "out\n")
                .containsEntry("stderr", "err\n").containsEntry("timed_out", false).containsEntry("truncated", false)
                .containsEntry("memory_killed", false).containsEntry("destroyed", false);
            List<FakeDockerDaemon.Exec> onA = daemon.execsOn(handle);
            assertThat(onA.get(onA.size() - 2).command()).as("step 5: exactly those words").isEqualTo(exits);
            assertThat(onA.getLast().command()).as("step 5: then whatever it left running is killed")
                .isEqualTo(Sandboxes.KILL_ALL);
            assertCode(exec(keyA, sandboxA, "{\"command\": \"ls -la /\"}"), 422, "sandbox_input_refused", "step 5");
            assertCode(exec(keyA, sandboxA, "{\"command\": [\"ls\"], \"timeout_seconds\": 100000}"), 422,
                "sandbox_input_refused", "step 5");
            assertCode(exec(keyA, sandboxA, "{\"command\": [\"ls\"], \"nested\": " + "[".repeat(300) + "]".repeat(300)
                + "}"), 422, "sandbox_input_refused", "step 5: a body nested past the parser's bound");

            // 6. Past its time: the stream is cut, every process of the sandbox user is killed, the sandbox stays.
            daemon.hangCommand(List.of("sleep", "100"));
            HttpResponse<String> late = exec(keyA, sandboxA, "{\"command\": [\"sleep\", \"100\"], "
                + "\"timeout_seconds\": 1}");
            assertThat(json(late)).as("step 6: timed out (%s)", late.body()).containsEntry("timed_out", true)
                .containsEntry("exit_code", -1);
            assertThat(daemon.execsOn(handle).getLast().command()).as("step 6: then everything of its user killed")
                .isEqualTo(Sandboxes.KILL_ALL);
            assertThat(call(keyA, "GET", "/api/v1/sandboxes/" + sandboxA, null).statusCode())
                .as("step 6: the sandbox stays").isEqualTo(200);

            // 7. Output past the limit is cut and counted; the memory limit's kill is said as such, once.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.OUTPUT_KB, 1);
            daemon.answerCommand(handle, List.of("cat", "big"), 0, "x".repeat(3000), "");
            HttpResponse<String> big = exec(keyA, sandboxA, "{\"command\": [\"cat\", \"big\"]}");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.OUTPUT_KB, savedOutputKb);
            assertThat(json(big)).as("step 7: truncated (%s)", big.body()).containsEntry("truncated", true)
                .containsEntry("stdout_bytes", 3000).containsEntry("stdout", "x".repeat(1024));
            daemon.answerCommand(handle, List.of("python3", "hog.py"), 137, "", "Killed\n");
            daemon.answerCommand(handle, Sandboxes.MEMORY_EVENTS, 0,
                "low 0\nhigh 0\nmax 9\noom 1\noom_kill 1\n", "");
            assertThat(json(exec(keyA, sandboxA, "{\"command\": [\"python3\", \"hog.py\"]}")))
                .as("step 7: killed by its memory limit").containsEntry("exit_code", 137)
                .containsEntry("memory_killed", true);
            assertThat(json(exec(keyA, sandboxA, "{\"command\": [\"python3\", \"hog.py\"]}")))
                .as("step 7: a 137 with no new kill is not").containsEntry("memory_killed", false);

            // 8. Streamed: the output as events while it runs, then its end.
            daemon.answerCommand(handle, List.of("echo", "hi"), 0, "hi\n", "");
            HttpResponse<String> streamed = exec(keyA, sandboxA, "{\"command\": [\"echo\", \"hi\"], \"stream\": true}");
            assertThat(streamed.headers().firstValue("Content-Type").orElse("")).as("step 8: an event stream")
                .startsWith("text/event-stream");
            assertThat(streamed.body()).as("step 8: its output, then its end")
                .contains("event: stdout").contains("{\"text\":\"hi\\n\"}").contains("event: exit")
                .contains("\"exit_code\":0");

            // 9. One use at a time: a command while another runs is refused.
            AtomicReference<HttpResponse<String>> during = new AtomicReference<>();
            daemon.duringNextExec(() -> {
                try {
                    during.set(exec(keyA, sandboxA, "{\"command\": [\"true\"]}"));
                } catch (Exception failed) {
                    throw new IllegalStateException(failed);
                }
            });
            exec(keyA, sandboxA, "{\"command\": [\"echo\", \"hi\"]}");
            assertCode(during.get(), 409, "sandbox_busy", "step 9");

            // 9a. An app's requests at once are bounded: with all its slots held, the next is refused before its body
            //     is read, and a slot let go admits the next.
            Leases leases = Leases.of(Models.get(SandboxModel.class).getResolvedDatasource());
            List<Lease> slots = new ArrayList<>();
            for (int slot = 0; slot < SandboxApi.IN_FLIGHT_PER_APP; slot++) {
                slots.add(Objects.requireNonNull(leases.tryAcquire(SandboxApi.slotKey(appA, slot)), "step 9a: slot"));
            }
            HttpResponse<String> crowded = exec(keyA, sandboxA, "{\"command\": [\"echo\", \"hi\"]}");
            slots.forEach(Lease::close);
            assertCode(crowded, 429, "sandbox_in_flight", "step 9a");
            assertThat(exec(keyA, sandboxA, "{\"command\": [\"echo\", \"hi\"]}").statusCode())
                .as("step 9a: a slot let go admits the next").isEqualTo(200);

            // 10. A file in and out of /work, owned by the sandbox user; a path outside it, a missing file and one past
            //     the file limit either way are refused.
            assertThat(put(keyA, sandboxA, "in.txt", "hello").statusCode()).as("step 10: put").isEqualTo(200);
            assertThat(daemon.filesOf(handle).text("/work/in.txt")).as("step 10: in the folder").isEqualTo("hello");
            assertThat(daemon.filesOf(handle).ownerOf("/work/in.txt")).as("step 10: as its user")
                .isEqualTo("1000:1000");
            HttpResponse<String> got = call(keyA, "GET", filesPath(sandboxA, "in.txt"), null);
            assertThat(got.statusCode()).as("step 10: got (%s)", got.body()).isEqualTo(200);
            assertThat(got.body()).as("step 10: its bytes").isEqualTo("hello");
            for (String outside : List.of("../etc/passwd", "/etc/passwd", "a//b", "./in.txt")) {
                assertCode(put(keyA, sandboxA, outside, "x"), 422, "sandbox_path_refused", "step 10: " + outside);
                assertCode(call(keyA, "GET", filesPath(sandboxA, outside), null), 422, "sandbox_path_refused",
                    "step 10: " + outside);
            }
            assertCode(call(keyA, "GET", filesPath(sandboxA, "nope.txt"), null), 404, "sandbox_file_missing",
                "step 10");
            assertThat(put(keyA, sandboxA, "big.txt", "y".repeat(2048)).statusCode()).as("step 10: a 2 KB file")
                .isEqualTo(200);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.FILE_KB, 1);
            HttpResponse<String> tooLargeIn = put(keyA, sandboxA, "big2.txt", "y".repeat(2048));
            HttpResponse<String> tooLargeOut = call(keyA, "GET", filesPath(sandboxA, "big.txt"), null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.FILE_KB, savedFileKb);
            assertCode(tooLargeIn, 413, "sandbox_file_too_large", "step 10: in");
            assertCode(tooLargeOut, 413, "sandbox_file_too_large", "step 10: out");
            assertThat(daemon.filesOf(handle).exists("/work/big2.txt")).as("step 10: nothing of it written").isFalse();

            // 10a. Only a regular file of /work is read or written: a link (into /proc or out of /work) and a folder
            //      are refused by the script in the sandbox, as its user, never followed; nothing is put over either.
            daemon.filesOf(handle).symlink("/work/proc-link", "/proc/1/environ")
                .symlink("/work/out-link", "/etc/passwd").directory("/work/dir");
            for (String notAFile : List.of("proc-link", "out-link", "dir")) {
                assertCode(call(keyA, "GET", filesPath(sandboxA, notAFile), null), 422, "sandbox_path_refused",
                    "step 10a: get " + notAFile);
                assertCode(put(keyA, sandboxA, notAFile, "x"), 422, "sandbox_path_refused", "step 10a: put " + notAFile);
            }
            assertThat(daemon.filesOf(handle).kindOf("/work/dir")).as("step 10a: the folder stays a folder")
                .isEqualTo(FakeContainerFiles.Kind.DIRECTORY);
            assertThat(daemon.filesOf(handle).linkOf("/work/out-link")).as("step 10a: the link stays as it was")
                .isEqualTo("/etc/passwd");

            // 11. Unused past the idle time: the sweep destroys it, its container and its folder.
            Row second2 = Models.get(SandboxModel.class).findById(secondA);
            second2.set(SandboxModel.LAST_USED_AT, Now.instant().minusSeconds(3600));
            Models.get(SandboxModel.class).save(second2);
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, Sandboxes::sweep);
            assertThat(Models.get(SandboxModel.class).findById(secondA)).as("step 11: its row is gone").isNull();
            assertThat(daemon.exists(Sandboxes.handleOf(secondA))).as("step 11: its container").isFalse();
            assertThat(daemon.hasVolume(Sandboxes.workVolumeOf(secondA))).as("step 11: its folder").isFalse();
            assertThat(daemon.exists(handle)).as("step 11: the one in use stays").isTrue();

            // 11a. A command whose leftovers fill the process limit: the kill after it may not start (the daemon's
            //      exit 128, as Daystrom and darkshire answered it). Once is tried again, and the sandbox stands; every
            //      try is refused, so the sandbox is destroyed and the answer says so.
            daemon.duringNextExec(() -> daemon.refuseNextExec(128,
                "OCI runtime exec failed: unable to start container process: Resource temporarily unavailable"));
            assertThat(json(exec(keyA, sandboxA, "{\"command\": [\"sh\", \"crowd.sh\"]}")))
                .as("step 11a: the second try ended its processes").containsEntry("destroyed", false);
            assertThat(call(keyA, "GET", "/api/v1/sandboxes/" + sandboxA, null).statusCode())
                .as("step 11a: the sandbox stands").isEqualTo(200);
            HttpResponse<String> filled = create(keyA, "fake/sandbox:1", 16);
            assertThat(filled.statusCode()).as("step 11a: made (%s)", filled.body()).isEqualTo(201);
            int bomb = ((Number) json(filled).get("id")).intValue();
            daemon.answerCommand(Sandboxes.handleOf(bomb), Sandboxes.KILL_ALL, 128, "",
                "OCI runtime exec failed: unable to start container process: Resource temporarily unavailable");
            assertThat(json(exec(keyA, bomb, "{\"command\": [\"sh\", \"bomb.sh\"]}")))
                .as("step 11a: its end, and the sandbox gone").containsEntry("destroyed", true);
            assertThat(daemon.execsOn(Sandboxes.handleOf(bomb))).as("step 11a: after three tries of the kill")
                .filteredOn(exec -> exec.command().equals(Sandboxes.KILL_ALL)).hasSize(3);
            assertThat(Models.get(SandboxModel.class).findById(bomb)).as("step 11a: its row").isNull();
            assertThat(daemon.exists(Sandboxes.handleOf(bomb))).as("step 11a: its container").isFalse();

            // 11b. A sandbox whose server refuses its removal stays, being removed and refused to every use, until a
            //      sweep finds its server answering.
            HttpResponse<String> kept = create(keyA, "fake/sandbox:1", 16);
            assertThat(kept.statusCode()).as("step 11b: made (%s)", kept.body()).isEqualTo(201);
            int keptId = ((Number) json(kept).get("id")).intValue();
            daemon.refuseRemovalOf(Sandboxes.handleOf(keptId));
            HttpResponse<String> unremoved = call(keyA, "DELETE", "/api/v1/sandboxes/" + keptId, null);
            assertThat(json(unremoved)).as("step 11b: answered as being removed (%s)", unremoved.body())
                .containsEntry("status", SandboxModel.STATE_REMOVING);
            assertThat(Models.get(SandboxModel.class).findById(keptId).get(SandboxModel.STATE))
                .as("step 11b: its row stays, being removed").isEqualTo(SandboxModel.STATE_REMOVING);
            assertCode(exec(keyA, keptId, "{\"command\": [\"echo\", \"hi\"]}"), 410, "sandbox_gone", "step 11b");
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, Sandboxes::sweep);
            assertThat(Models.get(SandboxModel.class).findById(keptId)).as("step 11b: still refused, it stays")
                .isNotNull();
            daemon.allowRemovalOf(Sandboxes.handleOf(keptId));
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, Sandboxes::sweep);
            assertThat(Models.get(SandboxModel.class).findById(keptId)).as("step 11b: then the sweep removes it")
                .isNull();
            assertThat(daemon.exists(Sandboxes.handleOf(keptId))).as("step 11b: its container").isFalse();

            // 11c. A memory kill that stops the container itself: the command ends 137 and the daemon refuses the
            //      events read as it refuses any exec in a stopped container (409, not running), so the kill is read
            //      from the stopped container's own state (OOMKilled) before the destroy that follows removes it. A
            //      container stopped for another reason is no kill.
            for (boolean killedForMemory : List.of(true, false)) {
                HttpResponse<String> made = create(keyA, "fake/sandbox:1", 16);
                assertThat(made.statusCode()).as("step 11c: made (%s)", made.body()).isEqualTo(201);
                int hog = ((Number) json(made).get("id")).intValue();
                String hogHandle = Sandboxes.handleOf(hog);
                daemon.answerCommand(hogHandle, List.of("python3", "hog.py"), 137, "", "Killed\n");
                daemon.duringNextExec(() -> {
                    daemon.stopOutside(hogHandle);
                    if (killedForMemory) {
                        daemon.reportWorkloadDead(hogHandle);
                    }
                });
                assertThat(json(exec(keyA, hog, "{\"command\": [\"python3\", \"hog.py\"]}")))
                    .as("step 11c: THE ASSERTION -- stopped %s, the answer says so and the sandbox is gone",
                        killedForMemory ? "by its memory limit" : "otherwise")
                    .containsEntry("exit_code", 137).containsEntry("memory_killed", killedForMemory)
                    .containsEntry("destroyed", true);
                assertThat(daemon.execsOn(hogHandle)).extracting(FakeDockerDaemon.Exec::command)
                    .as("step 11c: the command alone ran, the events read and the kill refused as not running")
                    .containsExactly(List.of("python3", "hog.py"));
                assertThat(daemon.exists(hogHandle)).as("step 11c: its container").isFalse();
            }

            // 12. A's key reaches only A's sandboxes: B's answers as one that does not exist, an account's key is
            //     refused here, every other API route asked with B's real ids refuses A's key at its door (401 or 403)
            //     or answers it as no key, /mcp, /admin and /manage answer it exactly as no key, and no live channel
            //     hears it beyond what an anonymous visitor hears (both channel gateways admit it: the machines' one
            //     takes a principal that stands alone).
            HttpResponse<String> ofB = create(keyB, "fake/sandbox:1", null);
            assertThat(ofB.statusCode()).as("step 12: B made one (%s)", ofB.body()).isEqualTo(201);
            int sandboxB = ((Number) json(ofB).get("id")).intValue();
            for (String[] route : List.of(new String[] {"GET", "/api/v1/sandboxes/" + sandboxB},
                    new String[] {"DELETE", "/api/v1/sandboxes/" + sandboxB},
                    new String[] {"POST", "/api/v1/sandboxes/" + sandboxB + "/exec"},
                    new String[] {"GET", filesPath(sandboxB, "in.txt")})) {
                assertCode(call(keyA, route[0], route[1], "{\"command\": [\"id\"]}"), 404, "sandbox_not_found",
                    "step 12: " + route[0] + " " + route[1]);
            }
            assertThat(daemon.exists(Sandboxes.handleOf(sandboxB))).as("step 12: B's is untouched").isTrue();
            assertCode(call(adminKey, "GET", "/api/v1/sandboxes", null), 401, "sandbox_key_refused", "step 12");
            List<String> reached = new ArrayList<>();
            List<String> open = new ArrayList<>();
            int asked = 0;
            for (Endpoint<?> endpoint : Registries.ENDPOINTS) {
                for (EndpointRoute route : endpoint.getRoutes()) {
                    String path = "/" + route.toPattern().replaceAll("^/+", "")
                        .replaceAll("\\{[^}]*}", String.valueOf(appB));
                    if (!path.startsWith("/api/") || path.startsWith("/api/v1/sandboxes")
                            || path.startsWith("/api/v1/sandbox-folders")) {
                        continue;
                    }
                    String method = route.getMethod() == null ? "GET" : route.getMethod().name();
                    if (!endpoint.isLoginRequired() && !endpoint.requiresAuthorization()
                            && !endpoint.isSelfAuthenticating()) {
                        // Open to anyone by its declaration: a key reaches nothing there an anonymous call does not.
                        open.add(method + " " + path);
                        continue;
                    }
                    HttpResponse<String> answer = call(keyA, method, path, "{}");
                    asked++;
                    int status = answer.statusCode();
                    if (status >= 500 || status != 401 && status != 403
                            && status != anonymous(method, path).statusCode()) {
                        reached.add(method + " " + path + " -> " + status);
                    }
                }
            }
            assertThat(asked).as("step 12: every guarded API route was asked (open: %s)", open).isGreaterThan(50);
            assertThat(reached).as("step 12: none of them took A's sandbox key").isEmpty();
            for (String[] door : List.of(new String[] {"POST", "/mcp"}, new String[] {"GET", "/mcp"},
                    new String[] {"GET", "/admin"}, new String[] {"GET", "/manage"})) {
                assertThat(call(keyA, door[0], door[1], null).statusCode())
                    .as("step 12: %s %s answers A's key exactly as no key", door[0], door[1])
                    .isEqualTo(anonymous(door[0], door[1]).statusCode());
            }
            Principal keyed = ApiKeyService.presented(keyA);
            assertThat(keyed).as("step 12: A's key is the app's own principal").isInstanceOf(KeyedPrincipal.class);
            List<String> heard = new ArrayList<>();
            for (Field field : HohenheimChannels.class.getFields()) {
                Object declared = field.get(null);
                Channel<?, ?> channel = declared instanceof KeyedChannel<?> keyedChannel ? keyedChannel.channel()
                    : declared instanceof Channel<?, ?> plain ? plain : null;
                if (channel != null && channel.refusalOf(keyed) == null) {
                    heard.add(field.getName());
                }
            }
            assertThat(heard).as("step 12: the one channel open to anyone is the traffic feed")
                .containsExactly("TRAFFIC_LIVE");
            var traffic = new FakeChannelLink<>(HohenheimChannels.TRAFFIC_LIVE, PREFIX + "traffic").principal(keyed);
            for (ActivityAsk ask : List.of(ActivityAsk.every(), ActivityAsk.site(PREFIX + "b"))) {
                assertThat(catchThrowable(() -> new TrafficActivityHandler(traffic).onOpen(ask.spelled())))
                    .as("step 12: the traffic feed refuses A's key its %s ask", ask.kind())
                    .isInstanceOf(DomainRefusal.class);
            }
            List<String> heardByKey = new ArrayList<>();
            List<String> heardByAnyone = new ArrayList<>();
            for (Channel<?, ?> channel : Registries.CHANNELS) {
                if (channel.refusalOf(keyed) == null) {
                    heardByKey.add(channel.getId().toString());
                }
                if (channel.refusalOf(null) == null) {
                    heardByAnyone.add(channel.getId().toString());
                }
            }
            assertThat(heardByKey).as("step 12: every channel of the gateways, the session clock and the synced refs "
                    + "among them, hears A's key only as it hears anyone")
                .containsExactlyInAnyOrderElementsOf(heardByAnyone)
                .contains(SessionClock.CHANNEL.getId().toString(), SyncedRefs.CHANNEL.getId().toString());

            // 13. A deleted through the delete operation the panel's row action, the API's DELETE and the assistant's
            //     tool all place (InstanceParts, InstanceApi, HohenheimTools): its sandboxes go first, then its key is
            //     refused and revoked.
            OperationPipeline.invoke(OperationRequest.of(InstanceOperations.DELETE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjectKeys(List.of(String.valueOf(appA)))
                .invocation(Uuids.v7())).run();
            assertThat(Sandboxes.of(appA)).as("step 13: A holds no sandbox").isEmpty();
            assertThat(daemon.exists(handle)).as("step 13: its container is gone").isFalse();
            assertThat(daemon.hasVolume(Sandboxes.workVolumeOf(sandboxA))).as("step 13: and its folder").isFalse();
            assertThat(call(keyA, "GET", "/api/v1/sandboxes", null).statusCode()).as("step 13: its key is refused")
                .isEqualTo(401);
            assertThat(ApiKeyService.presented(keyA)).as("step 13: and revoked").isNull();
            assertThat(daemon.exists(Sandboxes.handleOf(sandboxB))).as("step 13: B's stays").isTrue();

            // 14. After a restart: a sandbox container and folder no row names are removed, a row whose container
            //     went is destroyed, the boot run's own sweep.
            int orphan = 990_000 + sandboxB;
            daemon.seedContainer(Sandboxes.handleOf(orphan), OwnerLabels.of(SandboxModel.MODEL_ID, orphan));
            daemon.seedVolume(Sandboxes.workVolumeOf(orphan), OwnerLabels.of(SandboxModel.MODEL_ID, orphan));
            daemon.removeOutside(Sandboxes.handleOf(sandboxB));
            new SweepSandboxes().executor(null);
            assertThat(daemon.exists(Sandboxes.handleOf(orphan))).as("step 14: the orphan container").isFalse();
            assertThat(daemon.hasVolume(Sandboxes.workVolumeOf(orphan))).as("step 14: its folder").isFalse();
            assertThat(Models.get(SandboxModel.class).findById(sandboxB)).as("step 14: B's row without a container")
                .isNull();

            // 15. B trashed by the trash write itself, as the database lane trashes its engine and the purges do: its
            //     key is refused the moment the trash is written, and its sandbox and its key go with it once the
            //     trash committed.
            HttpResponse<String> lastOfB = create(keyB, "fake/sandbox:1", null);
            assertThat(lastOfB.statusCode()).as("step 15: B made one (%s)", lastOfB.body()).isEqualTo(201);
            int lastB = ((Number) json(lastOfB).get("id")).intValue();
            InstanceModel.SOFT_DELETE.trash(Models.get(InstanceModel.class).findById(appB));
            assertThat(call(keyB, "GET", "/api/v1/sandboxes", null).statusCode()).as("step 15: B's key is refused")
                .isEqualTo(401);
            assertThat(Models.get(SandboxModel.class).findById(lastB)).as("step 15: its sandbox's row is gone").isNull();
            assertThat(daemon.exists(Sandboxes.handleOf(lastB))).as("step 15: and its container").isFalse();
            assertThat(ApiKeyService.presented(keyB)).as("step 15: its key is revoked").isNull();
            assertThat(List.of(String.valueOf(keyOf(appB)), String.valueOf(addressOf(appB))))
                .as("step 15: and the trashed app keeps neither its key's file nor the address")
                .containsExactly("null", "null");
        } finally {
            FakeDockerDaemon.restore();
            daemon.close();
        }
    }

    /**
     * Journey: the sandbox allowance is the operator's word alone, whoever else writes the app; the operator's grant
     * hands the app its key and Hohenheim's address the moment it is written, and taking it back takes both.
     */
    @Test
    void theAllowanceIsTheOperatorsWordAndItsGrantHandsTheKeyAtOnce() throws Exception {
        // The local daemon the address is read from (SandboxDoor): one without a default bridge, so the main URL.
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        Model instances = Models.get(InstanceModel.class);
        UUID tenantId = ApiSupport.user(PREFIX + "tenant@hohenheim.local", "Sandbox Tenant");
        UserPrincipal tenant = new UserPrincipal(tenantId, "Sandbox Tenant");
        int asking = app("asking", 2, 128, 0, 0);
        RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, asking,
            HohenheimCapabilities.CONFIG, true);
        String tenantKey = ApiKeyService.create(tenantId, PREFIX + "tenant",
            List.of(CapabilityScopes.format(InstanceModel.MODEL_ID, HohenheimCapabilities.CONFIG)), null).plaintext();
        try {
            // 1. The declaration alone grants nothing: no key and no address, after its write and after a sweep.
            new SweepSandboxes().executor(null);
            assertThat(keyOf(asking)).as("step 1: no key").isNull();
            assertThat(addressOf(asking)).as("step 1: no address").isNull();

            // 1a. An app with no key due that still holds a row Hohenheim wrote (one a failed withdraw left behind) has
            //     it taken by the next reconcile, which its activity records.
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> new InstanceVariables()
                .handSystemValue(asking, SandboxKeys.ADDRESS_VARIABLE, VariableKind.PLAIN, "https://stale.example",
                    VariableDelivery.ENVIRONMENT));
            assertThat(addressOf(asking)).as("step 1a: a stale address").isEqualTo("https://stale.example");
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> SandboxKeys.reconcile());
            assertThat(addressOf(asking)).as("step 1a: taken by the reconcile").isNull();
            assertThat(RecordedChanges.withFact(instances, asking, HohenheimActivityAction.VARIABLE_DELETED).stream()
                    .map(recorded -> recorded.fact(HohenheimActivityAction.VARIABLE_DELETED)
                        .get(HohenheimActivityAction.VARIABLE_KEY)).toList())
                .as("step 1a: and the app's activity says which").containsExactly(SandboxKeys.ADDRESS_VARIABLE);

            // 2. The app's CONFIG holder, signed in or through its own API key, is refused either field on an update,
            //    and the app still has no budget.
            for (Principal writer : List.of(tenant, Objects.requireNonNull(ApiKeyService.presented(tenantKey)))) {
                for (var field : ApplicationKind.OPERATOR_SETTINGS) {
                    Throwable raised = catchThrowable(() -> TenantConduits.as(writer, () -> {
                        Row row = instances.findById(asking);
                        row.set(InstanceModel.SETTINGS, settingsWith(row, field.getName(), 4096));
                        instances.save(row);
                    }));
                    assertThat(raised).as("step 2: %s writing %s", writer.kind(), field.getName())
                        .isInstanceOf(Violations.class);
                }
            }
            assertThat(SandboxBudget.of(instances.findById(asking)).any()).as("step 2: still no budget").isFalse();

            // 3. A tenant's create carrying one allowance is refused naming that field and no other, and so is one
            //    naming an owner app (a computer's link, Hohenheim's alone); nothing is written (one row each).
            SoftAssertions creates = new SoftAssertions();
            List<Map.Entry<String, Object>> carried = new ArrayList<>();
            for (var field : ApplicationKind.OPERATOR_SETTINGS) {
                carried.add(Map.entry("settings." + field.getName(), field instanceof StringField ? "internet" : 2));
            }
            carried.add(Map.entry(InstanceModel.OWNER_APP_ID.getName(), asking));
            for (Map.Entry<String, Object> carries : carried) {
                String name = PREFIX + "self-granted";
                try {
                    Throwable selfGranted = catchThrowable(() -> TenantConduits.as(tenant, () -> {
                        Row row = instances.createEmptyRow();
                        row.set(InstanceModel.NAME, name);
                        row.set(InstanceModel.KIND, ApplicationKind.ID.toString());
                        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
                        Map<String, Object> settings = new LinkedHashMap<>(Map.of("image", "fake/app", "tag", "v1",
                            "container_port", 8080));
                        if (carries.getKey().startsWith("settings.")) {
                            settings.put(carries.getKey().substring("settings.".length()), carries.getValue());
                        } else {
                            row.set(InstanceModel.OWNER_APP_ID, (Integer) carries.getValue());
                        }
                        row.set(InstanceModel.SETTINGS, settings);
                        instances.save(row);
                    }));
                    creates.assertThat(selfGranted).as("step 3, %s: refused", carries.getKey())
                        .isInstanceOf(Violations.class);
                    if (selfGranted instanceof Violations refused) {
                        String code = carries.getKey().startsWith("settings.") ? "sandbox_allowance_operator"
                            : "tenant_field_frozen";
                        creates.assertThat(refused.all().stream().filter(violation -> code.equals(String.valueOf(
                                violation.message().key()))).map(Violation::fieldName).toList())
                            .as("step 3, %s: naming it and no other", carries.getKey())
                            .containsExactly(carries.getKey());
                    }
                    creates.assertThat(instances.find().where(InstanceModel.NAME.eq(name)).count())
                        .as("step 3, %s: nothing written", carries.getKey()).isZero();
                } catch (RuntimeException failed) {
                    creates.fail("step 3, " + carries.getKey() + ": could not be asked: " + failed);
                }
            }
            creates.assertAll();

            // 4. The operator's grant: the key and the address are the app's the moment it is written, and work.
            Row granted = instances.findById(asking);
            granted.set(InstanceModel.SETTINGS, settingsWith(granted, ApplicationKind.SANDBOXES_ALLOWED.getName(), 1));
            granted.set(InstanceModel.SETTINGS,
                settingsWith(granted, ApplicationKind.SANDBOX_MEMORY_ALLOWED_MB.getName(), 128));
            instances.save(granted);
            String key = keyOf(asking);
            assertThat(key).as("step 4: its key at once").isNotBlank();
            assertThat(addressOf(asking)).as("step 4: and the address").isEqualTo(MAIN_URL);
            assertThat(call(key, "GET", "/api/v1/sandboxes", null).statusCode()).as("step 4: the key works")
                .isEqualTo(200);

            // 4a. A make the key admitted that runs only after the key was withdrawn (what the app's delete does first,
            //     while that make waited for the app's lease) is refused as the key is, and leaves no sandbox; the next
            //     reconcile hands the still granted app a new key.
            Row admitted = Objects.requireNonNull(SandboxKeys.appOf(ApiKeyService.presented(key)), "step 4a: admitted");
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> SandboxKeys.withdrawFrom(asking));
            Throwable late = catchThrowable(() -> ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES,
                () -> Sandboxes.create(admitted, PINNED, null)));
            assertThat(late).as("step 4a: refused").isInstanceOf(DomainRefusal.class);
            assertThat(((DomainRefusal) late).reason().code()).as("step 4a: as the key is")
                .isEqualTo("sandbox_key_refused");
            assertThat(Sandboxes.of(asking)).as("step 4a: no sandbox row").isEmpty();
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> SandboxKeys.reconcile());
            key = keyOf(asking);
            assertThat(call(key, "GET", "/api/v1/sandboxes", null).statusCode()).as("step 4a: a new key works")
                .isEqualTo(200);

            // 5. Taken back: the key is refused and both files are gone the moment it is written.
            Row withdrawn = instances.findById(asking);
            withdrawn.set(InstanceModel.SETTINGS,
                settingsWith(withdrawn, ApplicationKind.SANDBOXES_ALLOWED.getName(), 0));
            instances.save(withdrawn);
            assertThat(call(key, "GET", "/api/v1/sandboxes", null).statusCode()).as("step 5: the key is refused")
                .isEqualTo(401);
            assertThat(keyOf(asking)).as("step 5: its key's file is gone").isNull();
            assertThat(addressOf(asking)).as("step 5: and the address").isNull();

            // 6. The two names Hohenheim hands out are nobody else's for a NEW variable: the app's CONFIG holder
            //    setting either is refused by name and nothing is written; so is an app's environment carrying one,
            //    whoever writes it. Any other name, the same in lower case or another of the prefix, is an ordinary
            //    name.
            for (String reserved : SystemVariables.NAMES) {
                Throwable named = catchThrowable(() -> TenantConduits.as(tenant, () -> new InstanceVariables()
                    .setValue(asking, null, reserved, VariableKind.PLAIN.token(), "https://elsewhere.example")));
                assertThat(named).as("step 6: %s refused", reserved).isInstanceOf(Violations.class);
                assertThat(((Violations) named).all()).as("step 6: %s by name", reserved)
                    .anySatisfy(violation -> assertThat(violation.message().key()).isEqualTo("variable_key_reserved"));
                assertThat(ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
                    () -> new InstanceVariables().heldValue(asking, reserved))).as("step 6: %s not written", reserved)
                    .isNull();
            }
            for (String ordinary : List.of("hohenheim_url", "HOHENHEIM_LATER")) {
                TenantConduits.as(tenant, () -> new InstanceVariables()
                    .setValue(asking, null, ordinary, VariableKind.PLAIN.token(), "an-ordinary-value"));
                assertThat(ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
                    () -> new InstanceVariables().heldValue(asking, ordinary))).as("step 6: %s is ordinary", ordinary)
                    .isEqualTo("an-ordinary-value");
                TenantConduits.as(tenant, () -> new InstanceVariables().unset(asking, ordinary));
            }
            Throwable inEnvironment = catchThrowable(() -> {
                Row row = instances.createEmptyRow();
                row.set(InstanceModel.NAME, PREFIX + "reserved-env");
                row.set(InstanceModel.KIND, ApplicationKind.ID.toString());
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
                row.set(InstanceModel.SETTINGS, Map.of("image", "fake/app", "tag", "v1", "container_port", 8080,
                    InstanceKindFields.ENVIRONMENT_VARIABLES,
                    Map.of(SandboxKeys.ADDRESS_VARIABLE, "https://elsewhere.example")));
                instances.save(row);
            });
            assertThat(inEnvironment).as("step 6: an environment carrying one").isInstanceOf(Violations.class);
            assertThat(((Violations) inEnvironment).all()).as("step 6: by name").anySatisfy(violation -> {
                assertThat(violation.fieldName()).isEqualTo(InstanceKindFields.ENVIRONMENT_VARIABLES);
                assertThat(violation.message().key()).isEqualTo("variable_key_reserved");
            });
            assertThat(instances.find().where(InstanceModel.NAME.eq(PREFIX + "reserved-env")).count())
                .as("step 6: nothing written").isZero();

            // 7. A create naming another app as its owner, the column a release's file secrets are staged from
            //    (ApplicationReleases.linkOwnerOf), is refused: by the tenant, and by anybody outside the owner's own
            //    scope, so no workload is ever handed another app's key.
            int foreign = app("foreign", 1, 128, 1, 128);
            try {
                assertThat(keyOf(foreign)).as("step 7: the other app holds a key").isNotBlank();
                for (Principal writer : new Principal[] {tenant, null}) {
                    Throwable claimed = catchThrowable(() -> {
                        Runnable create = () -> {
                            Row row = instances.createEmptyRow();
                            row.set(InstanceModel.NAME, PREFIX + "claims-foreign");
                            row.set(InstanceModel.KIND, ApplicationKind.ID.toString());
                            row.set(InstanceModel.HOST_ID, HostModel.localHostId());
                            row.set(InstanceModel.SETTINGS, Map.of("image", "fake/app", "tag", "v1",
                                "container_port", 8080));
                            row.set(InstanceModel.GENERATED_FOR_MODEL, InstanceModel.MODEL_ID.toString());
                            row.set(InstanceModel.GENERATED_FOR_ID, foreign);
                            instances.save(row);
                        };
                        if (writer == null) {
                            create.run();
                        } else {
                            TenantConduits.as(writer, create);
                        }
                    });
                    assertThat(claimed).as("step 7: refused (%s)", writer == null ? "unscoped" : "tenant")
                        .isInstanceOf(Violations.class);
                    if (writer == null) {
                        // A tenant's create is refused earlier, by its validation (an image is a capability it lacks
                        // here); the unscoped writer passes that and meets the attribution guard itself.
                        assertThat(((Violations) claimed).all()).as("step 7: by the attribution guard")
                            .anySatisfy(violation -> assertThat(violation.message().key())
                                .isEqualTo("instance_generated_attribution"));
                    }
                    assertThat(instances.find().where(InstanceModel.NAME.eq(PREFIX + "claims-foreign")).count())
                        .as("step 7: nothing written").isZero();
                }
            } finally {
                ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES,
                    () -> SandboxKeys.withdrawFrom(foreign));
                HardDeletes.byId(instances, foreign);
            }

            // 8. Granted again, the key and the address are rows Hohenheim wrote: no door lets the operator or the
            //    tenant change or remove either, each refusal saying why in words, and every read shows them by name
            //    without the address's value.
            Row regranted = instances.findById(asking);
            regranted.set(InstanceModel.SETTINGS,
                settingsWith(regranted, ApplicationKind.SANDBOXES_ALLOWED.getName(), 1));
            instances.save(regranted);
            String handed = keyOf(asking);
            assertThat(handed).as("step 8: its key again").isNotBlank();
            assertThat(addressOf(asking)).as("step 8: and the address").isEqualTo(MAIN_URL);
            Model variables = Models.get(InstanceVariableModel.class);
            Object addressRow = variables.find().where(InstanceVariableModel.INSTANCE_ID.eq(asking))
                .where(InstanceVariableModel.KEY.eq(SandboxKeys.ADDRESS_VARIABLE)).first()
                .get(InstanceVariableModel.ID);
            Map<String, Runnable> doors = new LinkedHashMap<>();
            doors.put("the operator's set", () -> new InstanceVariables().setValue(asking, null,
                SandboxKeys.ADDRESS_VARIABLE, VariableKind.PLAIN.token(), "https://elsewhere.example"));
            doors.put("the tenant's plain set", () -> TenantConduits.as(tenant, () -> new InstanceVariables()
                .setPlainValue(asking, SandboxKeys.ADDRESS_VARIABLE, "https://elsewhere.example")));
            doors.put("the tenant's unset", () -> TenantConduits.as(tenant,
                () -> new InstanceVariables().unset(asking, SandboxKeys.KEY_VARIABLE)));
            doors.put("the operator's generate", () -> new InstanceVariables()
                .generateSecret(asking, SandboxKeys.KEY_VARIABLE));
            doors.put("the row's own save", () -> {
                Row row = variables.findById(addressRow);
                row.set(InstanceVariableModel.PLAIN_VALUE, "https://elsewhere.example");
                variables.save(row);
            });
            doors.put("the row's own delete", () -> variables.delete(addressRow));
            doors.forEach((door, write) -> {
                Throwable refused = catchThrowable(write::run);
                assertThat(refused).as("step 8: %s refused", door).isInstanceOf(Violations.class);
                assertThat(((Violations) refused).all()).as("step 8: %s, saying why", door).anySatisfy(violation -> {
                    assertThat(violation.message().key()).isEqualTo("variable_system_owned");
                    assertThat(MicrocopyText.say(violation.message())).contains("is set by Hohenheim itself");
                });
            });
            McpHttpSession admin = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                    HohenheimMcpModule.SERVER_NAME)),
                URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String appCode = McpCalls.code(InstanceModel.MODEL_ID, asking, TenantConduits.operator());
            McpHttpSession.Answer overAddress = admin.call("variable_set", Map.of("owner", appCode, "set",
                List.of(Map.of("key", SandboxKeys.ADDRESS_VARIABLE, "value", "https://elsewhere.example"))));
            assertThat(overAddress.error()).as("step 8: the assistant's set refused: " + overAddress.text()).isTrue();
            assertThat(overAddress.text()).as("step 8: saying why").contains("is set by Hohenheim itself");
            assertThat(List.of(keyOf(asking), addressOf(asking))).as("step 8: both are as Hohenheim wrote them")
                .containsExactly(handed, MAIN_URL);
            McpHttpSession.Answer listed = admin.call("list", Map.of("kind", "variable", "of", appCode));
            assertThat(listed.error()).as("step 8: the assistant's list " + listed.text()).isFalse();
            assertThat(listed.text()).as("step 8: names the address without its value")
                .contains(SandboxKeys.ADDRESS_VARIABLE).doesNotContain(MAIN_URL);
            HttpResponse<String> read = call(adminKey, "GET", "/api/v1/instances/" + asking + "/variables", null);
            assertThat(read.statusCode()).as("step 8: the API's list (%s)", read.body()).isEqualTo(200);
            assertThat(read.body()).as("step 8: says Hohenheim wrote them, without the address's value")
                .contains("\"system_owned\":true").contains(SandboxKeys.ADDRESS_VARIABLE).doesNotContain(MAIN_URL);
        } finally {
            RecordGrants.revoke(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, asking,
                HohenheimCapabilities.CONFIG);
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> SandboxKeys.withdrawFrom(asking));
            HardDeletes.byId(instances, asking);
            FakeDockerDaemon.restore();
            daemon.close();
        }
    }

    /**
     * Journey: an app of this server calls its sandboxes through the sandbox door, which serves them alone, to the
     * networks of this server's apps that hold sandboxes alone, and listens only while such an app exists; a deploy
     * changes nothing by itself, and an app granted before the door gets the door's address by the sweep, live from
     * its next deploy. No network is opened to the door while its listener does not hold the address, the door's port
     * is never one Hohenheim serves, its address never flaps, a stale read never publishes over a newer one, a
     * withdrawal closes it at once and a pass reads it once whatever the number of networks.
     */
    @Test
    void anAppOfThisServerCallsItsSandboxesThroughADoorServingThemAlone() throws Exception {
        FakeApps lane = FakeApps.install(APP.database());
        FakeDockerDaemon daemon = lane.daemon();
        Integer savedPort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.DOOR_PORT);
        int port = freeDoorPort();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.DOOR_PORT, port);
        Model instances = Models.get(InstanceModel.class);
        int caller = app("door-caller", 1, 128, 0, 0);
        int other = app("door-other", 1, 128, 0, 0);
        String doorUrl = "http://127.0.0.1:" + port;
        String doorRule = "ip saddr 127.0.0.1/32 ip daddr 127.0.0.1 tcp dport " + port + " accept";
        WorkloadNetworkPolicy local = WorkloadNetworkPolicy.forHost(HostModel.nameOf(HostModel.localHostId()));
        Map<Integer, Map<String, Object>> allowedBefore = new LinkedHashMap<>();
        try {
            // 0. No app of this server holds sandboxes: the class's own apps have their allowance taken (the end gives
            //    it back), so no sweep below grants them.
            for (int held : List.of(appA, appB)) {
                Row row = instances.findById(held);
                if (row != null && SandboxBudget.of(row).any()) {
                    allowedBefore.put(held, new LinkedHashMap<>(InstanceModel.settingsOf(row)));
                    grant(held, 0);
                }
            }
            assertThat(Models.get(SandboxAccessModel.class).find().noCache().count())
                .as("step 0: no app holds sandboxes").isZero();

            // 1. A deploy changes nothing by itself: the caller deployed, its release on a network of its own, and
            //    after the sweep nothing listens, its network carries no door accept and it holds no address.
            ApplicationReleases.converge(caller, Map.of());
            String callerNet = releaseNetwork(daemon, caller);
            daemon.seedNetwork(PREFIX + "other-net", OwnerLabels.of(InstanceModel.MODEL_ID, other), "127.0.0.2/32",
                "127.0.0.2");
            new SweepSandboxes().executor(null);
            WorkloadNetwork callerNetwork = WorkloadNetwork.fromInspect(new DockerClient().inspectNetwork(callerNet));
            List<String> closed = local.inputRules(callerNetwork, Egress.OPEN);
            assertThat(Doors.listening(SandboxDoor.KIND)).as("step 1: the door listens nowhere").isEmpty();
            assertThat(closed).as("step 1: the caller's network carries no door accept").doesNotContain(doorRule);
            assertThat(addressOf(caller)).as("step 1: and the caller holds no address").isNull();
            assertThat(ApplicationReleases.configPending(instances.findById(caller)))
                .as("step 1: its changes are live").isFalse();

            // 2. Granted on an installation whose daemon has no default bridge (one before the door): its key and the
            //    main URL, and still nothing listens.
            grant(caller, 1);
            String key = keyOf(caller);
            assertThat(key).as("step 2: its key").isNotBlank();
            assertThat(addressOf(caller)).as("step 2: the main URL").isEqualTo(MAIN_URL);
            assertThat(Doors.listening(SandboxDoor.KIND)).as("step 2: nothing listens without the bridge").isEmpty();
            ApplicationReleases.converge(caller, Map.of());
            callerNet = releaseNetwork(daemon, caller);
            callerNetwork = WorkloadNetwork.fromInspect(new DockerClient().inspectNetwork(callerNet));

            // 3. The daemon's default bridge (the door's address): the sweep hands the app the door's address, which
            //    is a change not live until its next deploy; the door listens on the bridge gateway at the door port,
            //    and the caller's network carries exactly one accept more, towards it, right after the reply leg; the
            //    other app's network, without sandboxes, none.
            daemon.seedNetwork("bridge", Map.of(), "127.0.0.0/8", "127.0.0.1");
            new SweepSandboxes().executor(null);
            assertThat(addressOf(caller)).as("step 3: THE ASSERTION, the door's address").isEqualTo(doorUrl);
            assertThat(ApplicationReleases.configPending(instances.findById(caller)))
                .as("step 3: its changes are not live").isTrue();
            assertThat(Doors.listening(SandboxDoor.KIND)).as("step 3: the door listens on its address alone")
                .extracting(listening -> String.valueOf(listening.bound()))
                .containsExactly(String.valueOf(new InetSocketAddress("127.0.0.1", port)));
            List<String> opened = new ArrayList<>(closed);
            opened.add(1, doorRule);
            assertThat(local.inputRules(callerNetwork, Egress.OPEN))
                .as("step 3: THE ASSERTION, exactly one accept more, towards the door").containsExactlyElementsOf(opened);
            WorkloadNetwork otherNetwork = WorkloadNetwork.fromInspect(new DockerClient().inspectNetwork(PREFIX
                + "other-net"));
            assertThat(String.join("\n", local.inputRules(otherNetwork, Egress.OPEN)))
                .as("step 3: the other app's network reaches no door").doesNotContain("dport " + port + " ");
            ApplicationReleases.converge(caller, Map.of());
            assertThat(ApplicationReleases.configPending(instances.findById(caller)))
                .as("step 3: live from its next deploy").isFalse();
            releaseNetwork(daemon, caller);
            new SweepSandboxes().executor(null);

            // 4. Through the door from the caller's network: its sandboxes answer, whatever Host is sent and whatever
            //    a forwarded-for header claims; a call without a key is the route's own refusal. The panel, sign-in, a
            //    static file and a path nothing serves answer the door's plain 404, naming nothing.
            for (String host : List.of("127.0.0.1:" + port, "sandbox-journey.example", "evil.example")) {
                assertThat(statusOf(atDoor("127.0.0.1", port, host, "/api/v1/sandboxes", key)))
                    .as("step 4: THE ASSERTION, listed through the door with Host %s", host).isEqualTo(200);
            }
            assertThat(statusOf(atDoor("127.0.0.1", port, "x", "/api/v1/sandboxes", null)))
                .as("step 4: without its key, the route's own refusal").isEqualTo(401);
            for (String path : List.of("/admin", "/login", "/cms.js", "/api/v1/instances", "/nothing-here")) {
                String answer = atDoor("127.0.0.1", port, "sandbox-journey.example", path, key);
                assertThat(statusOf(answer)).as("step 4: %s at the door", path).isEqualTo(404);
                assertThat(answer.substring(answer.indexOf("\r\n\r\n") + 4))
                    .as("step 4: %s answers the plain 404", path).isEqualTo("Not Found");
            }
            assertThat(call(key, "GET", "/api/v1/sandboxes", null).statusCode())
                .as("step 4: the main port still serves the same route").isEqualTo(200);

            // 5. From the other app's network (no sandboxes), the caller's own key is not enough: 404.
            assertThat(statusOf(atDoor("127.0.0.2", port, "127.0.0.1:" + port, "/api/v1/sandboxes", key)))
                .as("step 5: THE ASSERTION, a peer outside the door's networks is not answered").isEqualTo(404);

            // 6. A reconcile that read earlier never publishes over one that read later: an older read of no app
            //    leaves the door listening.
            callerNetwork = WorkloadNetwork.fromInspect(new DockerClient().inspectNetwork(releaseNetwork(daemon,
                caller)));
            long earlier = SandboxDoor.ticket();
            SandboxDoor.reconcile();
            SandboxDoor.reconcile(earlier, List.of());
            assertThat(Doors.listening(SandboxDoor.KIND)).as("step 6: THE ASSERTION, the stale read is dropped")
                .extracting(Doors.Listening::listens).containsExactly(true);

            // 7. One pass over the host's networks reads which of them reach the door, and the host's public ports,
            //    once: the door's own read (its rows, their apps, their releases) costs as much for three networks as
            //    for one.
            List<WorkloadNetwork> networks = List.of(callerNetwork, otherNetwork, callerNetwork);
            assertThat(doorStatements(networks)).as("step 7: THE ASSERTION, the door's read of three networks")
                .isEqualTo(doorStatements(networks.subList(0, 1))).isGreaterThan(1);
            assertThat(passStatements(local, networks)).as("step 7: THE ASSERTION, a pass's rules for three networks")
                .isEqualTo(passStatements(local, networks.subList(0, 1)));

            // 8. The door's port is never one Hohenheim serves itself: each such port is refused by its rule, read
            //    from its own setting, and the door keeps its port.
            Map<String, Integer> own = new LinkedHashMap<>();
            for (SettingDefinition<Integer> setting : List.of(ServerSettings.Network.PORT,
                    HohenheimSettings.Proxy.HTTP_PORT, HohenheimSettings.Proxy.HTTPS_PORT, HohenheimSettings.Dns.PORT,
                    HohenheimSettings.Networks.INSIDE_DNS_PORT, HohenheimSettings.Sftp.PORT)) {
                own.put(setting.getPath(), Zenit.SETTINGS_VALUES.getValue(setting));
            }
            int firstPublished = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Instances.PUBLIC_PORT_FIRST);
            own.put("the published window's first port", firstPublished);
            own.put("the published window's last port", firstPublished
                + Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Instances.PUBLIC_PORT_COUNT) - 1);
            own.forEach((what, taken) -> assertThat(catchThrowable(() -> Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Sandboxes.DOOR_PORT, taken)))
                .as("step 8: %s (%s) is refused", what, taken).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("hohenheim_sandboxes_door_port_free"));
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.DOOR_PORT))
                .as("step 8: the door keeps its port").isEqualTo(port);

            // 9. A port another program holds: the door cannot listen there and says so, and no network is opened
            //    towards it; back on its own port, the accept returns.
            try (ServerSocket held = new ServerSocket(freeDoorPort(), 1, InetAddress.getByName("127.0.0.1"))) {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.DOOR_PORT, held.getLocalPort());
                new SweepSandboxes().executor(null);
                assertThat(Doors.listening(SandboxDoor.KIND)).as("step 9: it does not listen")
                    .extracting(Doors.Listening::listens).containsExactly(false);
                assertThat(doorAttention()).as("step 9: and says why")
                    .containsExactly("The sandbox door cannot listen on 127.0.0.1:" + held.getLocalPort());
                assertThat(local.inputRules(callerNetwork, Egress.OPEN))
                    .as("step 9: THE ASSERTION, no accept while nothing of the door listens there")
                    .containsExactlyElementsOf(closed);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.DOOR_PORT, port);
            }
            new SweepSandboxes().executor(null);
            assertThat(local.inputRules(callerNetwork, Egress.OPEN)).as("step 9: listening again, the accept is back")
                .containsExactlyElementsOf(opened);
            assertThat(addressOf(caller)).as("step 9: and the door's address").isEqualTo(doorUrl);

            // 10. The daemon's default bridge goes: the door listens nowhere and says it has no address, no network
            //     reaches it, and the caller keeps the door's address it holds, never the main URL meanwhile; the
            //     bridge back, the door listens there again and nothing of the app changed.
            new DockerClient().removeNetwork("bridge");
            new SweepSandboxes().executor(null);
            assertThat(Doors.listening(SandboxDoor.KIND)).as("step 10: it listens nowhere").isEmpty();
            assertThat(doorAttention()).as("step 10: and says so").containsExactly("The sandbox door has no address");
            assertThat(local.inputRules(callerNetwork, Egress.OPEN)).as("step 10: no accept")
                .containsExactlyElementsOf(closed);
            assertThat(addressOf(caller)).as("step 10: THE ASSERTION, the caller keeps the door's address")
                .isEqualTo(doorUrl);
            daemon.seedNetwork("bridge", Map.of(), "127.0.0.0/8", "127.0.0.1");
            new SweepSandboxes().executor(null);
            assertThat(Doors.listening(SandboxDoor.KIND)).as("step 10: listening again")
                .extracting(Doors.Listening::listens).containsExactly(true);
            assertThat(doorAttention()).as("step 10: with nothing to say").isEmpty();
            assertThat(ApplicationReleases.configPending(instances.findById(caller)))
                .as("step 10: and nothing of the app changed").isFalse();

            // 11. Withdrawn, as its delete or move does it: the door stops listening at once, nothing answers on its
            //     address, the accept goes and so does the address.
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> SandboxKeys.withdrawFrom(caller));
            assertThat(Doors.listening(SandboxDoor.KIND)).as("step 11: THE ASSERTION, the door listens nowhere")
                .isEmpty();
            assertThat(catchThrowable(() -> atDoor("127.0.0.1", port, "x", "/api/v1/sandboxes", key)))
                .as("step 11: nothing answers on its address").isInstanceOf(IOException.class);
            assertThat(local.inputRules(callerNetwork, Egress.OPEN)).as("step 11: and the accept is gone")
                .containsExactlyElementsOf(closed);
            assertThat(addressOf(caller)).as("step 11: and the address").isNull();

            // 12. Taken back, so no app holds sandboxes: a pass answers every network with one read of the rows.
            grant(caller, 0);
            assertThat(Doors.listening(SandboxDoor.KIND)).as("step 12: the door listens nowhere").isEmpty();
            assertThat(doorStatements(networks)).as("step 12: THE ASSERTION, one statement for three networks")
                .isEqualTo(1);
            assertThat(passStatements(local, networks)).as("step 12: a pass's rules, flat")
                .isEqualTo(passStatements(local, networks.subList(0, 1)));
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.DOOR_PORT, savedPort);
            for (int app : List.of(caller, other)) {
                ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> SandboxKeys.withdrawFrom(app));
                ApplicationReleases.destroyFor(app);
                HardDeletes.byId(instances, app);
            }
            // The class's apps get their allowance back on a daemon without a door, as they had it.
            if (daemon.gatewayOf("bridge") != null) {
                new DockerClient().removeNetwork("bridge");
            }
            allowedBefore.forEach((held, settings) -> {
                Row row = instances.findById(held);
                row.set(InstanceModel.SETTINGS, settings);
                instances.save(row);
            });
            lane.close();
        }
    }

    /**
     * Journey: an app the operator allowed computers reads its budget and its computers, a computer's record is no
     * tenant's, keeps its confinement and its owner link, neither it nor its owner moves, every refusal of the computer
     * contract is said before any server is asked (rows of one table, each reported on its own), a computer is made,
     * stopped and started against a fake Incus whose start fails after its guest runs, and the sweep settles,
     * removes and keeps computers by their app.
     *
     * AIDEV-NOTE: hermetic: the system container kind runs on a fake runtime (FakeGuests) and the machine's kernel is
     * a fake (DestinationKernel); a command, a file and the network inside a real guest are proven live
     * (ComputerLiveTest, Daystrom). Its world is made and removed inside the journey, because the door journey asserts
     * no app of the class holds sandboxes.
     */
    @Test
    void anAppReadsItsComputersBudgetAndEveryComputerRefusalBeforeItsServerIsAsked() throws Exception {
        InstanceModel instances = Models.get(InstanceModel.class);
        String savedComputerImages = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.COMPUTER_IMAGES);
        Integer savedMaxAge = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.COMPUTER_MAX_AGE_DAYS);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.COMPUTER_IMAGES, "images:debian/13");
        List<Integer> servers = new ArrayList<>();
        List<Integer> apps = new ArrayList<>();
        List<Integer> computers = new ArrayList<>();
        UUID tenantId = ApiSupport.user(PREFIX + "computer-tenant@hohenheim.local", "Computer Tenant");
        FakeGuests guests = new FakeGuests();
        // The machine's volume storage for the app's folders (step 5b on), a directory per server.
        FakeHostVolumes.install();
        try {
            // The app's machine runs Docker and Incus (one ssh target), the other app's runs Docker alone.
            int docker = remoteServer("cc-docker", HostModel.RUNTIME_DOCKER, "cc-machine");
            int incus = remoteServer("cc-incus", HostModel.RUNTIME_INCUS, "cc-machine");
            int dockerOnly = remoteServer("cc-lonely", HostModel.RUNTIME_DOCKER, "cc-lonely-machine");
            servers.addAll(List.of(docker, incus, dockerOnly));
            int appC = computerApp("c", docker);
            int appD = computerApp("d", dockerOnly);
            apps.addAll(List.of(appC, appD));
            String keyC = keyOf(appC);
            String keyD = keyOf(appD);

            // 1. The operator's grant alone hands the key; the budget names both tiers, the internet, the computer
            //    allowances (exist, run and disk) and the images a computer may run.
            assertThat(List.of(String.valueOf(keyC), String.valueOf(keyD))).as("step 1: both apps hold a key")
                .doesNotContain("null");
            HttpResponse<String> listed = call(keyC, "GET", "/api/v1/sandboxes", null);
            assertThat(listed.statusCode()).as("step 1: listed (%s)", listed.body()).isEqualTo(200);
            assertThat(json(listed).get("budget")).as("step 1: the budget")
                .isEqualTo(Map.ofEntries(Map.entry("sandboxes", 1), Map.entry("memory_mb", 128),
                    Map.entry("charged_mb", 0), Map.entry("work_mb", 64), Map.entry("images", List.of(PINNED)),
                    Map.entry("tiers", List.of("task", "computer")), Map.entry("networks", List.of("none", "internet")),
                    Map.entry("computers", 3), Map.entry("computer_images", List.of("images:debian/13")),
                    Map.entry("running_memory_mb", 512), Map.entry("disk_gb", 6), Map.entry("folder_mb", 600),
                    Map.entry("folder_largest_mb", 512), Map.entry("folder_used_mb", 0)));

            // 1a. One image line rule for every list: the setting refuses a computer image line holding a no-break or
            //     other Unicode space, past 255 characters or of another remote, and keeps the list it had; the task
            //     list, which has no setting rule, is read by the same rule and skips such a line (one row each).
            Map<String, String> refusedLines = new LinkedHashMap<>();
            refusedLines.put("a no-break space", "images:debian/13 x");
            refusedLines.put("a thin space", "images:debian/13 x");
            refusedLines.put("past 255 characters", "images:" + "d".repeat(249));
            refusedLines.put("another remote", "ubuntu:24.04");
            SoftAssertions lines = new SoftAssertions();
            for (Map.Entry<String, String> line : refusedLines.entrySet()) {
                Throwable refused = catchThrowable(() -> Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Sandboxes.COMPUTER_IMAGES, "images:debian/13\n" + line.getValue()));
                lines.assertThat(refused).as("step 1a, %s: refused", line.getKey())
                    .isInstanceOf(IllegalArgumentException.class);
                lines.assertThat(SandboxBudget.installationComputerImages())
                    .as("step 1a, %s: the list it had", line.getKey()).isEqualTo(List.of("images:debian/13"));
            }
            String savedTaskImages = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES);
            List<String> taskImages = SandboxBudget.installationImages();
            try {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES,
                    savedTaskImages + "\n" + PINNED.replace("@", " @"));
                lines.assertThat(SandboxBudget.installationImages())
                    .as("step 1a, a pinned task image holding a no-break space: skipped").isEqualTo(taskImages);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES, savedTaskImages);
            }
            lines.assertAll();

            // From here the system container kind runs on the fake Incus, the machine's kernel on a fake one: a
            //    computer's state is read from its guest.
            InstanceKinds.replace(new FakeComputerKind(guests));
            WorkloadNetworkPolicy.overrideForTest(new DestinationKernel().policy());

            // 2. A stopped computer reads as the contract says: its tier, network, disk and no folders, charged nothing
            //    of the server's sandbox ledger, its commands in root's home.
            int computer = ownedRecord(appC, incus, "c-computer", 2);
            computers.add(computer);
            Row stopped = seedComputer(appC, incus, computer, SandboxModel.STATE_STOPPED, 256, 2);
            int stoppedId = stopped.get(SandboxModel.ID);
            HttpResponse<String> read = call(keyC, "GET", "/api/v1/sandboxes/" + stoppedId, null);
            assertThat(json(read)).as("step 2: what the app reads (%s)", read.body())
                .containsEntry("tier", "computer").containsEntry("network", "internet").containsEntry("disk_gb", 2)
                .containsEntry("folders", List.of()).containsEntry("state", "stopped").containsEntry("charged_mb", 0)
                .containsEntry("work_path", "/root").containsEntry("memory_mb", 256);
            assertThat(Sandboxes.chargedMb(stopped)).as("step 2: the server's sandbox ledger charges it nothing")
                .isZero();

            // 3. Its system container is no tenant's, the owner app's CONFIG holder included: the uniform 404.
            RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, appC,
                HohenheimCapabilities.CONFIG, true);
            String tenantKey = ApiKeyService.create(tenantId, PREFIX + "computer-tenant",
                List.of(CapabilityScopes.format(InstanceModel.MODEL_ID, HohenheimCapabilities.CONFIG)), null)
                .plaintext();
            assertThat(call(tenantKey, "GET", "/api/v1/instances/" + computer, null).statusCode())
                .as("step 3: the owner's tenant cannot read it").isEqualTo(404);
            assertThat(call(tenantKey, "GET", "/api/v1/instances/" + appC, null).statusCode())
                .as("step 3: while it reads the app it holds").isEqualTo(200);

            // 4. Its record keeps its confinement and its owner link, whoever saves it, the operator too: dropping its
            //    own user numbers (an unowned system container may), taking it off the isolation rules, giving it to
            //    another app, clearing its owner and creating a record that names an owner are each refused in their
            //    words, and nothing is written (one row each).
            List<OwnerWrite> writes = List.of(
                new OwnerWrite("its own user numbers dropped", "computer_confinement_kept",
                    row -> row.set(InstanceModel.SETTINGS, settingsWith(row, "isolated_ids", false))),
                new OwnerWrite("its network off the isolation rules", "computer_confinement_kept",
                    row -> row.set(InstanceModel.SETTINGS, settingsWith(row, "network_mode", "local_network"))),
                new OwnerWrite("given to another app", "computer_owner_kept",
                    row -> row.set(InstanceModel.OWNER_APP_ID, appD)),
                new OwnerWrite("its owner cleared", "computer_owner_kept",
                    row -> row.set(InstanceModel.OWNER_APP_ID, null)));
            SoftAssertions kept = new SoftAssertions();
            for (OwnerWrite write : writes) {
                try {
                    Row loosened = instances.findById(computer);
                    write.change().accept(loosened);
                    Throwable refused = catchThrowable(() -> instances.save(loosened));
                    kept.assertThat(refused).as("step 4, %s: refused", write.name()).isInstanceOf(Violations.class);
                    if (refused instanceof Violations violations) {
                        kept.assertThat(violations.all().stream().map(violation -> String.valueOf(
                                violation.message().key())).toList()).as("step 4, %s: in its words", write.name())
                            .contains(write.code());
                    }
                    Row stored = instances.findById(computer);
                    kept.assertThat(List.of(stored.get(InstanceModel.OWNER_APP_ID), InstanceModel.settingsOf(stored)
                            .get("isolated_ids"), String.valueOf(InstanceModel.settingsOf(stored).get("network_mode"))))
                        .as("step 4, %s: nothing written", write.name()).isEqualTo(List.of(appC, true, "hidden"));
                } catch (RuntimeException failed) {
                    kept.fail("step 4, " + write.name() + ": could not be asked: " + failed);
                }
            }
            try {
                Throwable claimed = catchThrowable(() -> {
                    Row row = instances.createEmptyRow();
                    row.set(InstanceModel.NAME, PREFIX + "c-claimed");
                    row.set(InstanceModel.KIND, SystemContainerKind.ID.toString());
                    row.set(InstanceModel.HOST_ID, incus);
                    row.set(InstanceModel.OWNER_APP_ID, appC);
                    row.set(InstanceModel.SETTINGS, confinedSettings(1));
                    instances.save(row);
                });
                kept.assertThat(claimed instanceof Violations violations ? violations.all().stream()
                        .map(violation -> violation.fieldName() + " " + violation.message().key()).toList() : claimed)
                    .as("step 4, a record created naming an owner: refused on its owner")
                    .isEqualTo(List.of("owner_app_id computer_owner_kept"));
                kept.assertThat(instances.find().withTrashed().where(InstanceModel.NAME.eq(PREFIX + "c-claimed"))
                    .count()).as("step 4, a record created naming an owner: nothing written").isZero();
            } catch (RuntimeException failed) {
                kept.fail("step 4, a record created naming an owner: could not be asked: " + failed);
            }
            kept.assertAll();

            // 5. A computer never moves and its owner does not while it owns one: the one rule, asked by a move
            //    between servers and between hosts alike, names it in the same words.
            Throwable unmoved = catchThrowable(() -> Computers.refuseMove(appC));
            assertThat(unmoved).as("step 5: the owner's move is refused").isInstanceOf(Violations.class);
            assertThat(MicrocopyText.say(((Violations) unmoved).all().getFirst().message()))
                .as("step 5: naming it").contains(PREFIX + "c-computer");
            assertThat(String.valueOf(Objects.requireNonNull(InstanceMigrations.machineBoundRefusal(
                    instances.findById(appC))).key()))
                .as("step 5: the host migration of the owner, in the same words").isEqualTo("app_move_has_computers");
            Throwable carried = catchThrowable(() -> Computers.refuseMove(computer));
            assertThat(carried).as("step 5: the computer's own move is refused").isInstanceOf(Violations.class);
            assertThat(MicrocopyText.say(((Violations) carried).all().getFirst().message()))
                .as("step 5: naming it and its app").contains(PREFIX + "c-computer").contains(PREFIX + "c");
            assertThat(String.valueOf(Objects.requireNonNull(InstanceMigrations.machineBoundRefusal(
                    instances.findById(computer))).key()))
                .as("step 5: the host migration of the computer, in the same words")
                .isEqualTo("computer_stays_with_app");
            assertThat(Computers.namesOwnedBy(List.of(appC, appD))).as("step 5: what the delete names, in one read")
                .isEqualTo(Map.of(appC, List.of(PREFIX + "c-computer")));

            // 5a. Nor does it leave its app as a new record: a copy, a restore of its backup as a new guest and a
            //     template taken from it are each refused by the one rule, naming it and its app, and nothing is
            //     made (one row each). A restore in place and a snapshot restore keep the same record, its owner
            //     link and confinement with it (ComputerLiveTest proves the snapshot restore on a real guest).
            Row backup = Models.get(InstanceBackupModel.class).createEmptyRow();
            backup.set(InstanceBackupModel.INSTANCE_ID, computer);
            backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
            backup.set(InstanceBackupModel.REMOTE_KEY, "computers/" + computer + ".tar.age");
            Models.get(InstanceBackupModel.class).save(backup);
            int backupId = backup.get(InstanceBackupModel.ID);
            Supplier<Long> systemContainers = () -> instances.find().withTrashed()
                .where(InstanceModel.KIND.eq(SystemContainerKind.ID.toString())).count();
            long recordsBefore = systemContainers.get();
            Map<String, ThrowingCallable> copies = new LinkedHashMap<>();
            copies.put("a copy", () -> new InstanceCopies().copy(computer, null));
            copies.put("a restore of its backup as a new guest",
                () -> new InstanceBackups().restoreToNew(backupId, null, null));
            copies.put("a template taken from it", () -> new InstanceTemplateCapture().capture(computer));
            SoftAssertions uncopied = new SoftAssertions();
            try {
                for (Map.Entry<String, ThrowingCallable> copy : copies.entrySet()) {
                    Throwable refused = catchThrowable(copy.getValue());
                    uncopied.assertThat(refused instanceof Violations violations ? violations.all().stream()
                            .map(violation -> violation.message().key() + ": " + MicrocopyText.say(violation.message()))
                            .toList() : refused)
                        .as("step 5a, %s: refused naming it and its app", copy.getKey())
                        .isEqualTo(List.of("computer_not_copied: " + MicrocopyText.say(
                            Objects.requireNonNull(Computers.copyRefusal(instances.findById(computer))))));
                    uncopied.assertThat(refused instanceof Violations violations
                            ? MicrocopyText.say(violations.all().getFirst().message()) : "")
                        .as("step 5a, %s: its words name it and its app", copy.getKey())
                        .contains(PREFIX + "c-computer").contains(PREFIX + "c:");
                    uncopied.assertThat(systemContainers.get())
                        .as("step 5a, %s: nothing made", copy.getKey()).isEqualTo(recordsBefore);
                }
            } finally {
                HardDeletes.byId(Models.get(InstanceBackupModel.class), backupId);
            }
            uncopied.assertAll();

            // 5b. The app's own folders: a machine whose storage keeps no size limit makes none for it; given one, a
            //     folder within the allowance is made on the Incus of the app's own machine, owned by the app, and
            //     read by it alone; the budget answers the allowance and what its folders hold of it. An operator's
            //     folder beside it has no owner; nobody but the sandbox side writes one, and the use rule keeps an
            //     owned folder to its owner's computers, an operator's write included.
            assertCode(call(keyC, "POST", "/api/v1/sandbox-folders", "{\"name\": \"notes\", \"quota_mb\": 64}"),
                422, "sandbox_folder_quota_unenforced", "step 5b, a machine keeping no size limit");
            HostFixtures.giveVolumeQuota(incus);
            HttpResponse<String> notesMade = call(keyC, "POST", "/api/v1/sandbox-folders",
                "{\"name\": \"" + PREFIX + "notes\", \"quota_mb\": 256}");
            assertThat(notesMade.statusCode()).as("step 5b: made (%s)", notesMade.body()).isEqualTo(201);
            String notesCode = String.valueOf(json(notesMade).get("id"));
            Map<String, Object> notesRead = new LinkedHashMap<>(json(notesMade));
            notesRead.remove("used_bytes");
            assertThat(notesRead).as("step 5b: what the app reads of it")
                .isEqualTo(Map.of("id", notesCode, "name", PREFIX + "notes", "quota_mb", 256, "used_by", List.of()));
            Row notes = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(incus,
                SharedFolders.ownedName(appC, PREFIX + "notes")), "step 5b: the folder, stored with its owner's part");
            assertThat(List.of(notesCode.startsWith("SF"), notes.get(SharedFolderModel.OWNER_APP_ID),
                    notes.get(SharedFolderModel.QUOTA_BYTES)))
                .as("step 5b: its code, owned by the app, its size limit").isEqualTo(List.of(true, appC, 256L << 20));
            assertThat(call(keyC, "POST", "/api/v1/sandbox-folders", "{\"name\": \"" + PREFIX + "notes-2\", "
                + "\"quota_mb\": 64}").statusCode()).as("step 5b: a second one").isEqualTo(201);
            String notes2Code = RecordCodes.codeUnjudged(SharedFolderModel.MODEL_ID, String.valueOf((Object) Objects
                .requireNonNull(Models.get(SharedFolderModel.class).findNamed(incus,
                    SharedFolders.ownedName(appC, PREFIX + "notes-2")))
                .get(SharedFolderModel.ID)));
            assertThat(((List<?>) json(call(keyC, "GET", "/api/v1/sandbox-folders", null)).get("folders")).size())
                .as("step 5b: the app lists both").isEqualTo(2);
            assertThat(json(call(keyD, "GET", "/api/v1/sandbox-folders", null)).get("folders"))
                .as("step 5b: another app lists none of them").isEqualTo(List.of());
            // 5b'. (review of 2026-12-08) An app's folder names are its own: another app on the same machine makes a
            //      folder of the same name beside it, each stored with its owner's part; only an app's own name again
            //      is taken (row "folder: a name the app holds"), and an operator may not name a folder in an app's shape.
            int appE = computerApp("e", docker);
            apps.add(appE);
            HttpResponse<String> sameName = call(keyOf(appE), "POST", "/api/v1/sandbox-folders",
                "{\"name\": \"" + PREFIX + "notes\", \"quota_mb\": 16}");
            assertThat(sameName.statusCode()).as("step 5b': another app makes the same name (%s)", sameName.body())
                .isEqualTo(201);
            Row others = Models.get(SharedFolderModel.class).findNamed(incus,
                SharedFolders.ownedName(appE, PREFIX + "notes"));
            assertThat(List.of(json(sameName).get("name"), others == null ? "none" : others.get(
                    SharedFolderModel.OWNER_APP_ID)))
                .as("step 5b': THE ASSERTION, read by its own name, stored as its own").isEqualTo(List.of(PREFIX
                    + "notes", appE));
            assertThat(SandboxFolders.removeAllOf(appE)).as("step 5b': and gone with its app").isTrue();
            Throwable shaped = catchThrowable(() -> {
                Row row = Models.get(SharedFolderModel.class).createEmptyRow();
                row.set(SharedFolderModel.SERVER_ID, incus);
                row.set(SharedFolderModel.NAME, SharedFolders.ownedName(appC, "mine"));
                Models.get(SharedFolderModel.class).save(row);
            });
            assertThat(shaped instanceof Violations violations ? violations.all().getFirst().message().key()
                : shaped).as("step 5b': an operator's folder named in an app's shape").isEqualTo(
                    "shared_folder_name_reserved");
            assertThat(((Map<?, ?>) json(call(keyC, "GET", "/api/v1/sandboxes", null)).get("budget"))
                .get("folder_used_mb")).as("step 5b: what its folders hold of the allowance").isEqualTo(320);
            Row films = Models.get(SharedFolderModel.class).createEmptyRow();
            films.set(SharedFolderModel.SERVER_ID, incus);
            films.set(SharedFolderModel.NAME, PREFIX + "films");
            Models.get(SharedFolderModel.class).save(films);
            String filmsCode = RecordCodes.codeUnjudged(SharedFolderModel.MODEL_ID,
                String.valueOf((Object) films.get(SharedFolderModel.ID)));
            assertThat((Object) films.get(SharedFolderModel.OWNER_APP_ID)).as("step 5b: an operator's folder")
                .isNull();
            Throwable claimedFolder = catchThrowable(() -> {
                Row row = Models.get(SharedFolderModel.class).createEmptyRow();
                row.set(SharedFolderModel.SERVER_ID, incus);
                row.set(SharedFolderModel.NAME, PREFIX + "claimed");
                row.set(SharedFolderModel.OWNER_APP_ID, appC);
                Models.get(SharedFolderModel.class).save(row);
            });
            assertThat(claimedFolder instanceof Violations violations ? violations.all().getFirst().message().key()
                : claimedFolder).as("step 5b: an owner written outside the sandbox side")
                .isEqualTo("shared_folder_owner_kept");
            Row moved = Models.get(SharedFolderModel.class).findById(notes.get(SharedFolderModel.ID));
            moved.set(SharedFolderModel.OWNER_APP_ID, appD);
            Throwable reowned = catchThrowable(() -> Models.get(SharedFolderModel.class).save(moved));
            assertThat(reowned instanceof Violations violations ? violations.all().getFirst().message().key()
                : reowned).as("step 5b: given to another app").isEqualTo("shared_folder_fixed");
            int strayComputer = ownedRecord(appD, incus, "d-stray", 1);
            Throwable elsewhere = catchThrowable(() -> {
                Row use = Models.get(SharedFolderUseModel.class).createEmptyRow();
                use.set(SharedFolderUseModel.FOLDER_ID, notes.get(SharedFolderModel.ID));
                use.set(SharedFolderUseModel.INSTANCE_ID, strayComputer);
                use.set(SharedFolderUseModel.CONTAINER_PATH, "/srv/notes");
                use.set(SharedFolderUseModel.WRITES, true);
                Models.get(SharedFolderUseModel.class).save(use);
            });
            HardDeletes.byId(instances, strayComputer);
            assertThat(elsewhere instanceof Violations violations ? violations.all().getFirst().message().key()
                : elsewhere).as("step 5b: an owned folder given to another app's computer on its machine")
                .isEqualTo("shared_folder_use_not_owners");

            // 6. Every refusal of the contract, each row on its own, seeded and asked inside its own assertion, before
            //    any server is asked: the stopped computer stays stopped and no start reaches the fake Incus.
            Row task = seedTask(appC);
            int taskId = task.get(SandboxModel.ID);
            String make = "\"tier\": \"computer\", \"image\": \"debian/13\"";
            List<Extra> none = List.of();
            Extra running = new Extra(SandboxModel.STATE_READY, 512, 1);
            List<ComputerRefusal> rows = List.of(
                new ComputerRefusal("vm is declared and allowed to no app", "C", none, "POST", "",
                    "{\"tier\": \"vm\", \"image\": \"debian/13\", \"memory_mb\": 512, \"disk_gb\": 2}", 403,
                    "sandbox_tier_not_allowed"),
                new ComputerRefusal("a tier no build knows", "C", none, "POST", "",
                    "{\"tier\": \"mainframe\"}", 422, "sandbox_input_refused"),
                new ComputerRefusal("a tier that is no text", "C", none, "POST", "", "{\"tier\": 7}", 422,
                    "sandbox_input_refused"),
                new ComputerRefusal("a network no app may name", "C", none, "POST", "",
                    "{" + make + ", \"memory_mb\": 256, \"disk_gb\": 1, \"network\": \"lan\"}", 403,
                    "sandbox_network_not_allowed"),
                new ComputerRefusal("no network: a system container has no egress-none", "C", none, "POST", "",
                    "{" + make + ", \"memory_mb\": 256, \"disk_gb\": 1, \"network\": \"none\"}", 403,
                    "sandbox_network_not_allowed"),
                new ComputerRefusal("folders on a task", "C", none, "POST", "",
                    "{\"image\": \"fake/sandbox:1\", \"memory_mb\": 48, \"folders\": [{\"folder\": \"" + notesCode
                        + "\", \"path\": \"/data\"}]}", 422, "sandbox_input_refused"),
                new ComputerRefusal("folder: no quota", "C", none, "POST", "/api/v1/sandbox-folders",
                    "{\"name\": \"x\"}", 422, "sandbox_input_refused"),
                new ComputerRefusal("folder: a name of digits alone", "C", none, "POST", "/api/v1/sandbox-folders",
                    "{\"name\": \"1234\", \"quota_mb\": 1}", 422, "sandbox_input_refused"),
                new ComputerRefusal("folder: a name the app holds", "C", none, "POST", "/api/v1/sandbox-folders",
                    "{\"name\": \"" + PREFIX + "notes\", \"quota_mb\": 1}", 422, "sandbox_input_refused"),
                new ComputerRefusal("folder: past the largest, within the total", "C", none, "POST",
                    "/api/v1/sandbox-folders", "{\"name\": \"x\", \"quota_mb\": 513}", 409,
                    "sandbox_folder_budget_reached"),
                new ComputerRefusal("folder: past the total, within the largest", "C", none, "POST",
                    "/api/v1/sandbox-folders", "{\"name\": \"x\", \"quota_mb\": 281}", 409,
                    "sandbox_folder_budget_reached"),
                new ComputerRefusal("folder: an app whose machine runs no Incus", "D", none, "POST",
                    "/api/v1/sandbox-folders", "{\"name\": \"x\", \"quota_mb\": 1}", 422, "sandbox_no_incus_here"),
                new ComputerRefusal("folder: its server's folder is no app's to remove", "C", none, "DELETE",
                    "/api/v1/sandbox-folders/" + filmsCode, null, 404, "sandbox_folder_not_found"),
                new ComputerRefusal("folder: another app's folder is not found", "D", none, "DELETE",
                    "/api/v1/sandbox-folders/" + notesCode, null, 404, "sandbox_folder_not_found"),
                new ComputerRefusal("attach: its server's folder is not found", "C", none, "PUT",
                    "/" + stoppedId + "/folders", "{\"folders\": [{\"folder\": \"" + filmsCode + "\", \"path\": "
                        + "\"/srv/films\"}]}", 404, "sandbox_folder_not_found"),
                new ComputerRefusal("attach: on a make, another's folder costs no computer", "C", none, "POST", "",
                    "{" + make + ", \"memory_mb\": 128, \"disk_gb\": 1, \"folders\": [{\"folder\": \"" + filmsCode
                        + "\", \"path\": \"/srv/films\"}]}", 404, "sandbox_folder_not_found"),
                new ComputerRefusal("attach: a path of its system", "C", none, "PUT", "/" + stoppedId + "/folders",
                    "{\"folders\": [{\"folder\": \"" + notesCode + "\", \"path\": \"/etc\"}]}", 422,
                    "sandbox_input_refused"),
                new ComputerRefusal("attach: inside the kernel's tree", "C", none, "PUT", "/" + stoppedId + "/folders",
                    "{\"folders\": [{\"folder\": \"" + notesCode + "\", \"path\": \"/proc/notes\"}]}", 422,
                    "sandbox_input_refused"),
                new ComputerRefusal("attach: a relative path", "C", none, "PUT", "/" + stoppedId + "/folders",
                    "{\"folders\": [{\"folder\": \"" + notesCode + "\", \"path\": \"srv/notes\"}]}", 422,
                    "sandbox_input_refused"),
                new ComputerRefusal("attach: a path climbing out", "C", none, "PUT", "/" + stoppedId + "/folders",
                    "{\"folders\": [{\"folder\": \"" + notesCode + "\", \"path\": \"/srv/../etc\"}]}", 422,
                    "sandbox_input_refused"),
                new ComputerRefusal("attach: two folders one inside the other", "C", none, "PUT",
                    "/" + stoppedId + "/folders", "{\"folders\": [{\"folder\": \"" + notesCode + "\", \"path\": "
                        + "\"/srv/a\"}, {\"folder\": \"" + notes2Code + "\", \"path\": \"/srv/a/b\"}]}", 422,
                    "sandbox_input_refused"),
                new ComputerRefusal("attach: one folder twice", "C", none, "PUT", "/" + stoppedId + "/folders",
                    "{\"folders\": [{\"folder\": \"" + notesCode + "\", \"path\": \"/srv/a\"}, {\"folder\": \""
                        + notesCode + "\", \"path\": \"/srv/b\"}]}", 422, "sandbox_input_refused"),
                new ComputerRefusal("attach: folders of the wrong shape", "C", none, "PUT",
                    "/" + stoppedId + "/folders", "{\"folders\": \"" + notesCode + "\"}", 422,
                    "sandbox_input_refused"),
                new ComputerRefusal("attach: a task takes none", "C", none, "PUT", "/" + taskId + "/folders",
                    "{\"folders\": []}", 422, "sandbox_input_refused"),
                new ComputerRefusal("a disk on a task", "C", none, "POST", "",
                    "{\"image\": \"fake/sandbox:1\", \"memory_mb\": 48, \"disk_gb\": 1}", 422,
                    "sandbox_input_refused"),
                new ComputerRefusal("a computer without its disk", "C", none, "POST", "",
                    "{" + make + ", \"memory_mb\": 256}", 422, "sandbox_input_refused"),
                new ComputerRefusal("a computer below its least memory", "C", none, "POST", "",
                    "{" + make + ", \"memory_mb\": 64, \"disk_gb\": 1}", 422, "sandbox_input_refused"),
                new ComputerRefusal("an image off the computer list", "C", none, "POST", "",
                    "{\"tier\": \"computer\", \"image\": \"debian/12\", \"memory_mb\": 256, \"disk_gb\": 1}", 422,
                    "sandbox_image_not_allowed"),
                new ComputerRefusal("an app whose machine runs no Incus", "D", none, "POST", "",
                    "{" + make + ", \"memory_mb\": 256, \"disk_gb\": 1}", 422, "sandbox_no_incus_here"),
                new ComputerRefusal("exist: past its count, stopped ones counted", "C",
                    List.of(new Extra(SandboxModel.STATE_STOPPED, 128, 1), new Extra(SandboxModel.STATE_STOPPED, 128,
                        1)), "POST", "", "{" + make + ", \"memory_mb\": 128, \"disk_gb\": 1}", 409,
                    "sandbox_budget_reached"),
                new ComputerRefusal("exist: a record no row names counts", "C",
                    List.of(new Extra(null, 0, 1), new Extra(null, 0, 1)), "POST", "",
                    "{" + make + ", \"memory_mb\": 128, \"disk_gb\": 1}", 409, "sandbox_budget_reached"),
                new ComputerRefusal("disk: past its total, within the largest", "C",
                    List.of(new Extra(SandboxModel.STATE_STOPPED, 128, 3)), "POST", "",
                    "{" + make + ", \"memory_mb\": 128, \"disk_gb\": 3}", 409, "sandbox_disk_budget_reached"),
                new ComputerRefusal("disk: past the largest, within its total", "C", none, "POST", "",
                    "{" + make + ", \"memory_mb\": 128, \"disk_gb\": 4}", 409, "sandbox_disk_budget_reached"),
                new ComputerRefusal("run: a make past its running memory", "C", none, "POST", "",
                    "{" + make + ", \"memory_mb\": 1024, \"disk_gb\": 1}", 503, "sandbox_unavailable"),
                new ComputerRefusal("run: a start past its running memory", "C", List.of(running), "POST",
                    "/" + stoppedId + "/start", null, 503, "sandbox_unavailable"),
                new ComputerRefusal("run: a guest an operator started holds its memory", "C",
                    List.of(new Extra(SandboxModel.STATE_STOPPED, 512, 1, true)), "POST", "/" + stoppedId + "/start",
                    null, 503, "sandbox_unavailable"),
                new ComputerRefusal("run: a command that would start it past its running memory", "C",
                    List.of(running), "POST", "/" + stoppedId + "/exec", "{\"command\": [\"true\"]}", 503,
                    "sandbox_unavailable"),
                new ComputerRefusal("a command told not to start a stopped computer", "C", none, "POST",
                    "/" + stoppedId + "/exec", "{\"command\": [\"true\"], \"start\": false}", 409, "sandbox_stopped"),
                new ComputerRefusal("a file told not to start a stopped computer", "C", none, "GET",
                    "/" + stoppedId + "/files?path=notes.txt&start=false", null, 409, "sandbox_stopped"),
                new ComputerRefusal("a user that is no user number", "C", none, "POST", "/" + stoppedId + "/exec",
                    "{\"command\": [\"true\"], \"user\": -1}", 422, "sandbox_input_refused"),
                new ComputerRefusal("a cwd that is no absolute path", "C", none, "POST", "/" + stoppedId + "/exec",
                    "{\"command\": [\"true\"], \"cwd\": \"srv\"}", 422, "sandbox_input_refused"),
                new ComputerRefusal("a task is never started", "C", none, "POST", "/" + taskId + "/start", null,
                    422, "sandbox_tier_keeps_nothing"),
                new ComputerRefusal("a task is never stopped", "C", none, "POST", "/" + taskId + "/stop", null,
                    422, "sandbox_tier_keeps_nothing"),
                new ComputerRefusal("a task takes no user", "C", none, "POST", "/" + taskId + "/exec",
                    "{\"command\": [\"true\"], \"user\": 0}", 422, "sandbox_input_refused"));
            SoftAssertions table = new SoftAssertions();
            for (int index = 0; index < rows.size(); index++) {
                ComputerRefusal row = rows.get(index);
                List<Integer> extras = new ArrayList<>();
                try {
                    for (int extra = 0; extra < row.extras().size(); extra++) {
                        Extra seeded = row.extras().get(extra);
                        int record = ownedRecord(appC, incus, "c-extra-" + index + "-" + extra, seeded.diskGb());
                        extras.add(record);
                        if (seeded.guestRunning()) {
                            instances.find().where(InstanceModel.ID.eq(record))
                                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
                        }
                        if (seeded.state() != null) {
                            seedComputer(appC, incus, record, seeded.state(), seeded.memoryMb(), seeded.diskGb());
                        }
                    }
                    HttpResponse<String> answer = call("C".equals(row.app()) ? keyC : keyD, row.method(),
                        row.path().startsWith("/api/") ? row.path() : "/api/v1/sandboxes" + row.path(),
                        row.body() == null ? "{}" : row.body());
                    table.assertThat(answer.statusCode()).as("step 6, %s: status (%s)", row.name(), answer.body())
                        .isEqualTo(row.status());
                    table.assertThat(ApiSupport.codeOf(answer.body())).as("step 6, %s: code", row.name())
                        .isEqualTo(row.code());
                    table.assertThat(Models.get(SandboxModel.class).findById(stoppedId).get(SandboxModel.STATE))
                        .as("step 6, %s: the stopped computer stayed stopped", row.name())
                        .isEqualTo(SandboxModel.STATE_STOPPED);
                    table.assertThat(guests.starts.get()).as("step 6, %s: no start reached its server", row.name())
                        .isZero();
                } catch (Exception failed) {
                    table.fail("step 6, " + row.name() + ": could not be seeded or asked: " + failed);
                } finally {
                    Models.get(SandboxModel.class).find().where(SandboxModel.COMPUTER_ID.in(extras.isEmpty()
                        ? List.of(-1) : extras)).all().forEach(extra -> Models.get(SandboxModel.class).delete(extra));
                    extras.forEach(extra -> HardDeletes.byId(instances, extra));
                }
            }
            table.assertThat(Computers.namesOwnedBy(List.of(appC, appD)))
                .as("step 6: no refusal made a computer").isEqualTo(Map.of(appC, List.of(PREFIX + "c-computer")));
            table.assertThat(Models.get(SandboxModel.class).find().noCache()
                    .where(SandboxModel.INSTANCE_ID.in(List.of(appC, appD))).count())
                .as("step 6: nor booked a row").isEqualTo(2L);
            table.assertThat(List.of(Models.get(SharedFolderModel.class).findOwnedBy(List.of(appC, appD)).size(),
                    Models.get(SharedFolderUseModel.class).findOf(notes.get(SharedFolderModel.ID)).size()))
                .as("step 6: nor made a folder or a use").isEqualTo(List.of(2, 0));
            table.assertAll();

            // 6b. A stopped computer takes its app's folder: the change is its whole list, read back, effective at its
            //     start; the folder names it as its user and cannot be removed while it is attached; the app's move
            //     names both its computers and its folders, and what its delete names is read once.
            HttpResponse<String> attached = call(keyC, "PUT", "/api/v1/sandboxes/" + stoppedId + "/folders",
                "{\"folders\": [{\"folder\": \"" + notesCode + "\", \"path\": \"/srv/notes\", \"writes\": true}]}");
            assertThat(attached.statusCode()).as("step 6b: attached (%s)", attached.body()).isEqualTo(200);
            assertThat(json(attached)).as("step 6b: read back, stopped, so nothing waits")
                .containsEntry("folders", List.of(Map.of("folder", notesCode, "path", "/srv/notes", "writes", true)))
                .doesNotContainKey("folders_effective");
            assertThat(((List<?>) json(call(keyC, "GET", "/api/v1/sandbox-folders", null)).get("folders")).stream()
                    .map(folder -> (Map<?, ?>) folder).filter(folder -> notesCode.equals(folder.get("id")))
                    .map(folder -> folder.get("used_by")).toList())
                .as("step 6b: the folder names its user").isEqualTo(List.of(List.of(stoppedId)));
            assertCode(call(keyC, "DELETE", "/api/v1/sandbox-folders/" + notesCode, null), 409,
                "sandbox_folder_in_use", "step 6b, while attached");
            assertThat(String.valueOf(Objects.requireNonNull(Computers.moveRefusal(instances.findById(appC))).key()))
                .as("step 6b: the move names its computers and folders")
                .isEqualTo("app_move_has_computers_and_folders");
            assertThat(SandboxFolders.namesOwnedBy(List.of(appC, appD)))
                .as("step 6b: what the delete names to the operator, in one read: the stored names")
                .isEqualTo(Map.of(appC, List.of(SharedFolders.ownedName(appC, PREFIX + "notes"),
                    SharedFolders.ownedName(appC, PREFIX + "notes-2"))));
            // A swap of two folders' paths is judged as the whole list it leaves, so it is no nesting.
            HttpResponse<String> both = call(keyC, "PUT", "/api/v1/sandboxes/" + stoppedId + "/folders",
                "{\"folders\": [{\"folder\": \"" + notesCode + "\", \"path\": \"/srv/notes\"}, {\"folder\": \""
                    + notes2Code + "\", \"path\": \"/srv/notes-2\"}]}");
            assertThat(both.statusCode()).as("step 6b: both attached (%s)", both.body()).isEqualTo(200);
            HttpResponse<String> swapped = call(keyC, "PUT", "/api/v1/sandboxes/" + stoppedId + "/folders",
                "{\"folders\": [{\"folder\": \"" + notesCode + "\", \"path\": \"/srv/notes-2\"}, {\"folder\": \""
                    + notes2Code + "\", \"path\": \"/srv/notes\"}]}");
            assertThat(List.of(swapped.statusCode(), json(swapped).get("folders")))
                .as("step 6b: the two paths swapped (%s)", swapped.body())
                .isEqualTo(List.of(200, List.of(Map.of("folder", notesCode, "path", "/srv/notes-2", "writes", false),
                    Map.of("folder", notes2Code, "path", "/srv/notes", "writes", false))));
            HttpResponse<String> detached = call(keyC, "PUT", "/api/v1/sandboxes/" + stoppedId + "/folders",
                "{\"folders\": []}");
            assertThat(List.of(json(detached).get("folders"), Models.get(SharedFolderUseModel.class)
                    .findOfApp(computer).size()))
                .as("step 6b: an empty list takes them off a stopped computer at once").isEqualTo(List.of(List.of(), 0));
            HttpResponse<String> removed = call(keyC, "DELETE", "/api/v1/sandbox-folders/" + notes2Code, null);
            assertThat(List.of(removed.statusCode(), Models.get(SharedFolderModel.class).findOwnedBy(List.of(appC))
                    .size())).as("step 6b: a folder no computer has is removed").isEqualTo(List.of(200, 1));

            // 6a. A file past the file limit is read and refused before a stopped computer is started for it.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.FILE_KB, 1);
            HttpResponse<String> tooLarge;
            try {
                tooLarge = put(keyC, stoppedId, "big.txt", "y".repeat(2048));
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.FILE_KB, savedFileKb);
            }
            assertCode(tooLarge, 413, "sandbox_file_too_large", "step 6a");
            assertThat(List.of(Models.get(SandboxModel.class).findById(stoppedId).get(SandboxModel.STATE),
                    guests.starts.get()))
                .as("step 6a: it stayed stopped, no start asked").isEqualTo(List.of(SandboxModel.STATE_STOPPED, 0));

            // 7. A make: its record and row are written, owned, on the isolation rules, and its guest runs.
            HttpResponse<String> made = call(keyC, "POST", "/api/v1/sandboxes",
                "{" + make + ", \"memory_mb\": 256, \"disk_gb\": 1, \"folders\": [{\"folder\": \"" + notesCode
                    + "\", \"path\": \"/srv/notes\", \"writes\": true}]}");
            assertThat(made.statusCode()).as("step 7: made (%s)", made.body()).isEqualTo(201);
            int madeId = ((Number) json(made).get("id")).intValue();
            Row madeRow = Models.get(SandboxModel.class).findById(madeId);
            int madeComputer = madeRow.get(SandboxModel.COMPUTER_ID);
            computers.add(madeComputer);
            Row madeRecord = instances.findById(madeComputer);
            assertThat(List.of(madeRow.get(SandboxModel.STATE), madeRecord.get(InstanceModel.OWNER_APP_ID),
                    InstanceModel.settingsOf(madeRecord).get("network_mode"), guests.states()))
                .as("step 7: ready, its app's, hidden behind the isolation rules, its one guest running")
                .isEqualTo(List.of(SandboxModel.STATE_READY, appC, "hidden", List.of(ContainerState.RUNNING)));
            assertThat(List.of(json(made).get("folders"), InstanceVolumes.workloadMounts(madeComputer)
                    .get(SharedFolders.hostPathOf(notes)), List.copyOf(guests.groups.values())))
                .as("step 7: its folder written with its record, so its first start mounts it and gives the guest the"
                    + " folder's group under the name its code gives it")
                .isEqualTo(List.of(List.of(Map.of("folder", notesCode, "path", "/srv/notes", "writes", true)),
                    "/srv/notes", List.of(List.of(new GuestGroup(notes.get(SharedFolderModel.GROUP_ID),
                        "hohenheim-" + notesCode.toLowerCase(Locale.ROOT))))));

            // 7a. Stopped, its guest stops; then a start its server answers with a failure after the guest ran: the
            //     row says what runs (ready, read from the guest), never a guess.
            assertThat(call(keyC, "POST", "/api/v1/sandboxes/" + madeId + "/stop", "{}").statusCode())
                .as("step 7a: stopped").isEqualTo(200);
            assertThat(guests.states()).as("step 7a: its guest stopped").isEqualTo(List.of(ContainerState.STOPPED));
            guests.failAfterRunning = true;
            HttpResponse<String> failed = call(keyC, "POST", "/api/v1/sandboxes/" + madeId + "/start", "{}");
            assertCode(failed, 503, "sandbox_unavailable", "step 7a");
            assertThat(List.of(Models.get(SandboxModel.class).findById(madeId).get(SandboxModel.STATE),
                    guests.states()))
                .as("step 7a: ready, as its running guest is").isEqualTo(List.of(SandboxModel.STATE_READY,
                    List.of(ContainerState.RUNNING)));

            // 7b. So it holds its memory: a second computer past the running memory is refused for room, nothing made.
            int startsBefore = guests.starts.get();
            HttpResponse<String> crowded = call(keyC, "POST", "/api/v1/sandboxes",
                "{" + make + ", \"memory_mb\": 512, \"disk_gb\": 1}");
            assertCode(crowded, 503, "sandbox_unavailable", "step 7b");
            assertThat(List.of(Computers.namesOwnedBy(List.of(appC)).get(appC).size(), guests.starts.get()))
                .as("step 7b: no record made, no start asked").isEqualTo(List.of(2, startsBefore));
            guests.failAfterRunning = false;

            // 7e. A running computer's folders change for its next start, and the answer says so.
            HttpResponse<String> changed = call(keyC, "PUT", "/api/v1/sandboxes/" + madeId + "/folders",
                "{\"folders\": [{\"folder\": \"" + notesCode + "\", \"path\": \"/mnt/notes\"}]}");
            assertThat(json(changed)).as("step 7e: changed (%s)", changed.body())
                .containsEntry("folders_effective", "next_start")
                .containsEntry("folders", List.of(Map.of("folder", notesCode, "path", "/mnt/notes", "writes", false)));

            // 7c. Its guest is the one truth, read under its use lease, whoever started or stopped it: a read after
            //     the operator stopped it through its record says stopped; started by the operator while its row
            //     says stopped, the app's stop stops its guest; a read after the operator's start says ready; stopped
            //     by the operator while its row says ready, a file told not to start it is refused as stopped.
            InstanceService operator = new InstanceService();
            operator.stop(madeComputer);
            HttpResponse<String> afterStop = call(keyC, "GET", "/api/v1/sandboxes/" + madeId, null);
            assertThat(List.of(json(afterStop).get("state"), guests.states()))
                .as("step 7c: a read after the operator's stop (%s)", afterStop.body())
                .isEqualTo(List.of(SandboxModel.STATE_STOPPED, List.of(ContainerState.STOPPED)));
            operator.start(madeComputer, DeployTrigger.MANUAL);
            assertThat(call(keyC, "POST", "/api/v1/sandboxes/" + madeId + "/stop", "{}").statusCode())
                .as("step 7c: the app stops what the operator started").isEqualTo(200);
            assertThat(List.of(Models.get(SandboxModel.class).findById(madeId).get(SandboxModel.STATE),
                    guests.states()))
                .as("step 7c: its guest stopped")
                .isEqualTo(List.of(SandboxModel.STATE_STOPPED, List.of(ContainerState.STOPPED)));
            operator.start(madeComputer, DeployTrigger.MANUAL);
            HttpResponse<String> afterStart = call(keyC, "GET", "/api/v1/sandboxes/" + madeId, null);
            assertThat(json(afterStart).get("state")).as("step 7c: a read after the operator's start (%s)",
                afterStart.body()).isEqualTo(SandboxModel.STATE_READY);
            operator.stop(madeComputer);
            assertCode(call(keyC, "GET", "/api/v1/sandboxes/" + madeId + "/files?path=notes.txt&start=false", null),
                409, "sandbox_stopped", "step 7c, a file after the operator's stop");

            // 7d. The idle sweep stops a guest that runs and is idle whatever its row says: started by the operator
            //     while its row says stopped, both its last use and its start past the idle time.
            operator.start(madeComputer, DeployTrigger.MANUAL);
            Instant idleAgo = Now.instant().minus(Duration.ofDays(2));
            Models.get(SandboxModel.class).find().where(SandboxModel.ID.eq(madeId))
                .assign(SandboxModel.LAST_USED_AT, idleAgo).updateAll();
            instances.find().where(InstanceModel.ID.eq(madeComputer)).assign(InstanceModel.STARTED_AT, idleAgo)
                .updateAll();
            List<Row> idleRows = Models.get(SandboxModel.class).find().noCache()
                .where(SandboxModel.TIER.eq(SandboxTiers.COMPUTER.token())).all();
            ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
                () -> SandboxTiers.COMPUTER.sweep(idleRows));
            assertThat(List.of(Models.get(SandboxModel.class).findById(madeId).get(SandboxModel.STATE),
                    guests.states()))
                .as("step 7d: its idle guest stopped by the sweep")
                .isEqualTo(List.of(SandboxModel.STATE_STOPPED, List.of(ContainerState.STOPPED)));
            operator.start(madeComputer, DeployTrigger.MANUAL);

            // 8. The sweep, by each computer's app: a start that never ended is settled from its guest (the
            //    operator's start of 7d left it running); a record no row names is removed once past the start grace,
            //    never before; past the installation's age a computer of a live app holding a computer budget is
            //    removed, one of a trashed app or of an app without a computer budget is kept.
            int appT = computerApp("t", docker);
            int appW = app("w", 1, 128, 1, 128);
            apps.addAll(List.of(appT, appW));
            Instant longAgo = Now.instant().minus(Duration.ofDays(2));
            Map<String, Integer> aged = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> owner : Map.of("c-aged", appC, "t-aged", appT, "w-aged", appW)
                    .entrySet()) {
                int record = ownedRecord(owner.getValue(), incus, owner.getKey(), 1);
                computers.add(record);
                Row row = seedComputer(owner.getValue(), incus, record, SandboxModel.STATE_STOPPED, 128, 1);
                Models.get(SandboxModel.class).find().where(SandboxModel.ID.eq(row.get(SandboxModel.ID)))
                    .assign(SandboxModel.CREATED_AT, longAgo).updateAll();
                aged.put(owner.getKey(), row.get(SandboxModel.ID));
            }
            instances.find().where(InstanceModel.ID.eq(appT)).assign(InstanceModel.DELETED_AT, Now.instant())
                .updateAll();
            int orphan = ownedRecord(appC, incus, "c-orphan", 1);
            int fresh = ownedRecord(appC, incus, "c-fresh", 1);
            computers.addAll(List.of(orphan, fresh));
            Instant pastGrace = Now.instant().minus(Duration.ofMinutes(11));
            instances.find().where(InstanceModel.ID.eq(orphan)).assign(InstanceModel.CREATED_AT, pastGrace)
                .updateAll();
            Models.get(SandboxModel.class).find().where(SandboxModel.ID.eq(madeId))
                .assign(SandboxModel.STATE, SandboxModel.STATE_STARTING).assign(SandboxModel.LAST_USED_AT, pastGrace)
                .updateAll();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.COMPUTER_MAX_AGE_DAYS, 1);
            List<Row> computerRows = Models.get(SandboxModel.class).find().noCache()
                .where(SandboxModel.TIER.eq(SandboxTiers.COMPUTER.token())).all();
            ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
                () -> SandboxTiers.COMPUTER.sweep(computerRows));
            SoftAssertions swept = new SoftAssertions();
            swept.assertThat(Models.get(SandboxModel.class).findById(madeId).get(SandboxModel.STATE))
                .as("step 8: the start that never ended, settled from its running guest")
                .isEqualTo(SandboxModel.STATE_READY);
            swept.assertThat(instances.find().where(InstanceModel.ID.in(List.of(orphan, fresh))).all().stream()
                    .map(record -> String.valueOf((Object) record.get(InstanceModel.NAME))).toList())
                .as("step 8: the record no row names past the grace removed, the fresh one kept")
                .isEqualTo(List.of(PREFIX + "c-fresh"));
            for (Map.Entry<String, Integer> row : aged.entrySet()) {
                swept.assertThat(Models.get(SandboxModel.class).findById(row.getValue()) != null)
                    .as("step 8: %s kept", row.getKey()).isEqualTo(!"c-aged".equals(row.getKey()));
            }
            swept.assertThat(Models.get(SandboxModel.class).findById(stoppedId).get(SandboxModel.STATE))
                .as("step 8: a young stopped computer stays as it was").isEqualTo(SandboxModel.STATE_STOPPED);
            swept.assertAll();

            // 9. The app's delete: its computers go, their uses with them, then its folders, which nothing holds.
            assertThat(Computers.removeAllOf(appC)).as("step 9: its computers removed").isTrue();
            assertThat(Models.get(SharedFolderUseModel.class).findOf(notes.get(SharedFolderModel.ID)))
                .as("step 9: their uses with them").isEmpty();
            assertThat(SandboxFolders.removeAllOf(appC)).as("step 9: then its folders").isTrue();
            assertThat(Models.get(SharedFolderModel.class).findOwnedBy(List.of(appC))).as("step 9: none left")
                .isEmpty();
        } finally {
            HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.INSTANCE_ID.in(
                computers.isEmpty() ? List.of(-1) : computers));
            List<String> folderNames = new ArrayList<>(List.of(PREFIX + "films"));
            for (int app : apps) {
                folderNames.add(SharedFolders.ownedName(app, PREFIX + "notes"));
                folderNames.add(SharedFolders.ownedName(app, PREFIX + "notes-2"));
            }
            HardDeletes.where(Models.get(SharedFolderModel.class), SharedFolderModel.NAME.in(folderNames));
            FakeHostVolumes.uninstall();
            InstanceKinds.replace(new SystemContainerKind());
            WorkloadNetworkPolicy.overrideForTest(null);
            for (int app : apps) {
                Models.get(SandboxModel.class).find().where(SandboxModel.INSTANCE_ID.eq(app)).all()
                    .forEach(row -> Models.get(SandboxModel.class).delete(row));
                ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> SandboxKeys.withdrawFrom(app));
            }
            for (int computer : computers) {
                HardDeletes.byId(instances, computer);
            }
            for (int app : apps) {
                HardDeletes.byId(instances, app);
            }
            for (int server : servers) {
                HostFixtures.remove(server);
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.COMPUTER_IMAGES, savedComputerImages);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.COMPUTER_MAX_AGE_DAYS, savedMaxAge);
        }
    }

    /** One refusal of the computer contract: what is sent, by which app, beside which other computers of it. */
    private record ComputerRefusal(String name, String app, List<Extra> extras, String method, String path, String body,
                                   int status, String code) {
    }

    /**
     * Another computer of the app a refusal row is read beside, its record and (unless its state is null) its row,
     * booked for that row alone; {@code guestRunning} marks its record running, as an operator's start leaves it.
     */
    private record Extra(String state, int memoryMb, int diskGb, boolean guestRunning) {
        Extra(String state, int memoryMb, int diskGb) {
            this(state, memoryMb, diskGb, false);
        }
    }

    /** One write of a computer's record that its confinement or owner link refuses. */
    private record OwnerWrite(String name, String code, Consumer<Row> change) {
    }

    /**
     * The Incus of the journey: each guest's state by handle, the starts asked, a start that fails once run, and the
     * folders' groups each guest was last given.
     */
    private static final class FakeGuests implements InstanceRuntime {
        private final Map<String, ContainerState> guests = new ConcurrentHashMap<>();
        final Map<String, List<GuestGroup>> groups = new ConcurrentHashMap<>();
        final AtomicInteger starts = new AtomicInteger();
        volatile boolean failAfterRunning;

        @Override public String create(InstanceSpec spec) {
            this.guests.putIfAbsent(spec.handle(), ContainerState.STOPPED);
            return spec.handle();
        }

        @Override public void start(String handle) throws IOException {
            this.starts.incrementAndGet();
            this.guests.put(handle, ContainerState.RUNNING);
            if (this.failAfterRunning) {
                throw new IOException("scripted: the start answered a failure after its guest ran");
            }
        }

        @Override public void stop(String handle, int graceSeconds) {
            this.guests.put(handle, ContainerState.STOPPED);
        }

        @Override public void destroy(String handle) {
            this.guests.remove(handle);
        }

        @Override public InstanceStatus status(String handle) {
            return new InstanceStatus(this.guests.getOrDefault(handle, ContainerState.ABSENT), (Integer) null);
        }

        @Override public void settleGuestGroups(String handle, List<GuestGroup> given) {
            this.groups.put(handle, List.copyOf(given));
        }

        /** @return every guest's state, in no order but for one guest */
        List<ContainerState> states() {
            return List.copyOf(this.guests.values());
        }
    }

    /** The system container kind on {@link FakeGuests}: nothing prepared on its host, placed as an operator's. */
    private static final class FakeComputerKind extends ForwardingKindHandler {
        private final FakeGuests guests;

        FakeComputerKind(FakeGuests guests) {
            super(new SystemContainerKind());
            this.guests = guests;
        }

        @Override public InstanceRuntime runtimeFor(String serverName) {
            return this.guests;
        }

        @Override public boolean tenantAuthored() {
            return false;
        }

        @Override public Map<String, String> prepareForDeploy(int instanceId, String serverName,
                                                             Map<String, Object> settings) {
            return Map.of();
        }

        @Override public boolean prepareImage(int instanceId, String serverName, Map<String, Object> settings,
                                              Consumer<Microcopy> said) {
            return false;
        }
    }

    /** @return a server row on the named machine (its ssh target), never asked anything by this journey */
    private static int remoteServer(String name, String runtime, String machine) {
        Row row = Models.get(HostModel.class).createEmptyRow();
        row.set(HostModel.NAME, PREFIX + name);
        row.set(HostModel.MODE, HostModel.MODE_SSH);
        row.set(HostModel.RUNTIME, runtime);
        row.set(HostModel.SSH_TARGET, "root@" + PREFIX + machine + ".test");
        Models.get(HostModel.class).save(row);
        return row.get(HostModel.ID);
    }

    /**
     * @return an app on the server, allowed a task and three computers (512 MB running, 6 GB of disk, 3 at most) and
     *         600 MB of its own folders, 512 the largest
     */
    private static int computerApp(String name, int serverId) {
        int appId = app(name, 1, 128, 1, 128);
        Row row = Models.get(InstanceModel.class).findById(appId);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(row));
        settings.put(ApplicationKind.COMPUTERS_ALLOWED.getName(), 3);
        settings.put(ApplicationKind.COMPUTER_MEMORY_ALLOWED_MB.getName(), 512);
        settings.put(ApplicationKind.COMPUTER_DISK_ALLOWED_GB.getName(), 6);
        settings.put(ApplicationKind.COMPUTER_DISK_LARGEST_GB.getName(), 3);
        settings.put(ApplicationKind.SANDBOX_NETWORKS_ALLOWED.getName(), "internet");
        settings.put(ApplicationKind.FOLDER_ALLOWED_MB.getName(), 600);
        settings.put(ApplicationKind.FOLDER_LARGEST_MB.getName(), 512);
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, serverId);
        Models.get(InstanceModel.class).save(row);
        return appId;
    }

    /**
     * @return a confined system container record the app owns, as a make leaves it
     *
     * AIDEV-NOTE: the owner link is Computers' alone to write, so the world sets it with a hook-free update after the
     * record's own (judged) save; a make writes both in one save (step 7 proves that one).
     */
    private static int ownedRecord(int appId, int incusId, String name, int diskGb) {
        InstanceModel instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + name);
        row.set(InstanceModel.KIND, SystemContainerKind.ID.toString());
        row.set(InstanceModel.HOST_ID, incusId);
        row.set(InstanceModel.SETTINGS, confinedSettings(diskGb));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        instances.save(row);
        int id = row.get(InstanceModel.ID);
        instances.find().where(InstanceModel.ID.eq(id)).assign(InstanceModel.OWNER_APP_ID, appId).updateAll();
        Row owned = instances.findById(id);
        assertThat(catchThrowable(() -> Computers.requireConfined(owned, owned)))
            .as("the world's computer record is confined as a make leaves it").isNull();
        return id;
    }

    /** @return the settings of a confined computer of the given root disk */
    private static Map<String, Object> confinedSettings(int diskGb) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "debian/13");
        settings.put("privileged", false);
        settings.put("nesting", false);
        settings.put("isolated_ids", true);
        settings.put("network_mode", "hidden");
        settings.put(SystemContainerKind.ROOT_DISK_GB.getName(), diskGb);
        settings.put(InstanceKindFields.PROCESS_LIMIT, 1024);
        return settings;
    }

    /** @return a computer's sandbox row as a make books it, in the state given */
    private static Row seedComputer(int appId, int incusId, Integer computerId, String state, int memoryMb, int diskGb) {
        Row row = new Row();
        row.set(SandboxModel.INSTANCE_ID, appId);
        row.set(SandboxModel.SERVER_ID, incusId);
        row.set(SandboxModel.TIER, "computer");
        row.set(SandboxModel.RUNTIME, Computers.RUNTIME);
        row.set(SandboxModel.IMAGE, "images:debian/13");
        row.set(SandboxModel.MEMORY_MB, memoryMb);
        row.set(SandboxModel.CPU_PERCENT, 100);
        row.set(SandboxModel.PIDS, 1024);
        row.set(SandboxModel.WORK_MB, 0);
        row.set(SandboxModel.DISK_GB, diskGb);
        row.set(SandboxModel.NETWORK, "internet");
        row.set(SandboxModel.COMPUTER_ID, computerId);
        row.set(SandboxModel.STATE, state);
        row.set(SandboxModel.MEMORY_KILLS, 0);
        row.set(SandboxModel.LAST_USED_AT, Now.instant());
        return Models.get(SandboxModel.class).save(row);
    }

    /** @return a ready task's sandbox row, never run: what start, stop and a user are refused on */
    private static Row seedTask(int appId) {
        Row row = new Row();
        row.set(SandboxModel.INSTANCE_ID, appId);
        row.set(SandboxModel.SERVER_ID, HostModel.localHostId());
        row.set(SandboxModel.TIER, "task");
        row.set(SandboxModel.RUNTIME, "container");
        row.set(SandboxModel.IMAGE, PINNED);
        row.set(SandboxModel.MEMORY_MB, 48);
        row.set(SandboxModel.CPU_PERCENT, 100);
        row.set(SandboxModel.PIDS, 64);
        row.set(SandboxModel.WORK_MB, 64);
        row.set(SandboxModel.NETWORK, "none");
        row.set(SandboxModel.STATE, SandboxModel.STATE_READY);
        row.set(SandboxModel.MEMORY_KILLS, 0);
        row.set(SandboxModel.LAST_USED_AT, Now.instant());
        return Models.get(SandboxModel.class).save(row);
    }

    /** Sets the app's operator allowance, in the operator's own write. */
    private static void grant(int appId, int sandboxes) {
        Row row = Models.get(InstanceModel.class).findById(appId);
        row.set(InstanceModel.SETTINGS, settingsWith(row, ApplicationKind.SANDBOXES_ALLOWED.getName(), sandboxes));
        row.set(InstanceModel.SETTINGS, settingsWith(row, ApplicationKind.SANDBOX_MEMORY_ALLOWED_MB.getName(),
            sandboxes == 0 ? 0 : 128));
        Models.get(InstanceModel.class).save(row);
    }

    /**
     * Places the app's serving release's own network on the daemon, labelled as the release's, on 127.0.0.1/32: the
     * address this test's own connections come from.
     *
     * @return its name
     */
    private static String releaseNetwork(FakeDockerDaemon daemon, int appId) {
        int release = Objects.requireNonNull(ApplicationReleases.ownedServing(appId), "its release").get(InstanceModel.ID);
        String name = WorkloadNetworks.networkName(ControllerScope.handle(ControllerScope.KIND_INSTANCE, release));
        daemon.seedNetwork(name, OwnerLabels.of(InstanceModel.MODEL_ID, release), "127.0.0.1/32", "127.0.0.1");
        return name;
    }

    /** One raw request to the door from {@code from}, so the peer and the Host header are the test's to choose. */
    private static String atDoor(String from, int port, String host, String path, String key) throws IOException {
        try (Socket socket = new Socket()) {
            socket.bind(new InetSocketAddress(from, 0));
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(10_000);
            String request = "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nX-Forwarded-For: 127.0.0.2\r\n"
                + (key == null ? "" : "Authorization: Bearer " + key + "\r\n") + "Connection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static int statusOf(String answer) {
        return Integer.parseInt(answer.substring(answer.indexOf(' ') + 1, answer.indexOf(' ') + 4));
    }

    /** @return a free port the door may take: none of the published window, which the door's rule refuses */
    private static int freeDoorPort() throws IOException {
        int first = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Instances.PUBLIC_PORT_FIRST);
        int count = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Instances.PUBLIC_PORT_COUNT);
        while (true) {
            int port = FreePorts.tcpAndUdp();
            if (port < first || port >= first + count) {
                return port;
            }
        }
    }

    /** @return the attention titles the sandbox door raises now, in English */
    private static List<String> doorAttention() {
        List<AttentionItem> items = new ArrayList<>();
        AttentionCollector.sandboxDoor(items);
        return items.stream().map(item -> MicrocopyText.say(item.title())).toList();
    }

    /** @return the statements one read of the door runs to answer every network */
    private static int doorStatements(List<WorkloadNetwork> networks) {
        Function<WorkloadNetwork, InetSocketAddress> pass = SandboxDoor.reachPass();
        return statements(() -> networks.forEach(pass::apply));
    }

    /** @return the statements one pass of the policy runs to write the input rules of every network */
    private static int passStatements(WorkloadNetworkPolicy policy, List<WorkloadNetwork> networks) {
        WorkloadNetworkPolicy pass = policy.pass();
        return statements(() -> networks.forEach(network -> pass.inputRules(network, Egress.OPEN)));
    }

    private static int statements(Runnable work) {
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(SandboxAccessModel.class)
            .getResolvedDatasource());
        try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
            return probe.statementsOf(work).executed().size();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> settingsWith(Row app, String name, Object value) {
        Map<String, Object> settings = new LinkedHashMap<>((Map<String, Object>) app.get(InstanceModel.SETTINGS));
        settings.put(name, value);
        return settings;
    }

    private static int app(String name, int asked, int askedMemory, int allowed, int allowedMemory) {
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, PREFIX + name);
        app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        app.set(InstanceModel.HOST_ID, HostModel.localHostId());
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "fake/app");
        settings.put("tag", "v1");
        settings.put("container_port", 8080);
        settings.put(ApplicationKind.SANDBOXES.getName(), asked);
        settings.put(ApplicationKind.SANDBOX_MEMORY_MB.getName(), askedMemory);
        settings.put(ApplicationKind.SANDBOXES_ALLOWED.getName(), allowed);
        settings.put(ApplicationKind.SANDBOX_MEMORY_ALLOWED_MB.getName(), allowedMemory);
        app.set(InstanceModel.SETTINGS, settings);
        app.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        Models.get(InstanceModel.class).save(app);
        return app.get(InstanceModel.ID);
    }

    private static String keyOf(int appId) {
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
            () -> new InstanceVariables().heldValue(appId, SandboxKeys.KEY_VARIABLE));
    }

    private static String addressOf(int appId) {
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
            () -> new InstanceVariables().heldValue(appId, SandboxKeys.ADDRESS_VARIABLE));
    }

    private HttpResponse<String> create(String key, String image, Number memoryMb) throws Exception {
        return call(key, "POST", "/api/v1/sandboxes", "{\"image\": \"" + image + "\""
            + (memoryMb == null ? "" : ", \"memory_mb\": " + memoryMb) + "}");
    }

    private HttpResponse<String> exec(String key, int sandboxId, String body) throws Exception {
        return call(key, "POST", "/api/v1/sandboxes/" + sandboxId + "/exec", body);
    }

    private HttpResponse<String> put(String key, int sandboxId, String path, String content) throws Exception {
        return sendRequest(requestTo(filesPath(sandboxId, path))
            .header("Authorization", "Bearer " + key)
            .header("Content-Type", "application/octet-stream")
            .POST(HttpRequest.BodyPublishers.ofString(content)));
    }

    private HttpResponse<String> anonymous(String method, String path) throws Exception {
        return sendRequest(requestTo(path).header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.noBody()));
    }

    private static String filesPath(int sandboxId, String path) {
        return "/api/v1/sandboxes/" + sandboxId + "/files?path=" + URLEncoder.encode(path, StandardCharsets.UTF_8);
    }

    private HttpResponse<String> call(String key, String method, String path, String body) throws Exception {
        HttpRequest.BodyPublisher sent = body == null || "GET".equals(method) || "DELETE".equals(method)
            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        return sendRequest(requestTo(path)
            .header("Authorization", "Bearer " + key)
            .header("Content-Type", "application/json")
            .method(method, sent));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(HttpResponse<String> answer) {
        return (Map<String, Object>) Zenit.DRY.parseJsonTree(answer.body());
    }

    private static void assertCode(HttpResponse<String> answer, int status, String code, String step) {
        assertThat(answer.statusCode()).as("%s: status (%s)", step, answer.body()).isEqualTo(status);
        assertThat(ApiSupport.codeOf(answer.body())).as("%s: code", step).isEqualTo(code);
    }
}
