package be.elevenways.hohenheim.test.sandbox;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimChannels;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.cms.TrafficActivityHandler;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.instance.SystemVariables;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.sandbox.SandboxApi;
import be.elevenways.hohenheim.server.sandbox.SandboxBudget;
import be.elevenways.hohenheim.server.sandbox.SandboxKeys;
import be.elevenways.hohenheim.server.sandbox.Sandboxes;
import be.elevenways.hohenheim.server.task.SweepSandboxes;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeContainerFiles;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.traffic.ActivityAsk;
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
import be.elevenways.zenit.common.orm.field.IntegerField;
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
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduleKind;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.FakeChannelLink;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An app's task sandboxes through its own sandbox key, on a fake daemon: made within its budget and its server's room,
 * a command, its time and its output limit, a file in and out, one use at a time, its request slots, the idle sweep, a
 * kill that cannot start, a removal its server refuses, the key's reach, the app's delete and trash, a restart's
 * orphan, the allowance as the operator's word, and Hohenheim's own variable names as nobody else's.
 *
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
        appA = app("a", 2, 224, 2, 224);
        appB = app("b", 1, 128, 1, 128);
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
            assertThat(json(listed).get("budget")).as("step 2: its budget, a sandbox charged its memory and folder")
                .isEqualTo(Map.of("sandboxes", 2, "memory_mb", 224, "charged_mb", 0, "work_mb", 64,
                    "images", List.of(PINNED)));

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
                    if (!path.startsWith("/api/") || path.startsWith("/api/v1/sandboxes")) {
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
                for (IntegerField field : ApplicationKind.OPERATOR_SETTINGS) {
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

            // 3. A tenant's create carrying an allowance is refused by name, and nothing is written.
            Throwable selfGranted = catchThrowable(() -> TenantConduits.as(tenant, () -> {
                Row row = instances.createEmptyRow();
                row.set(InstanceModel.NAME, PREFIX + "self-granted");
                row.set(InstanceModel.KIND, ApplicationKind.ID.toString());
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
                row.set(InstanceModel.SETTINGS, Map.of("image", "fake/app", "tag", "v1", "container_port", 8080,
                    ApplicationKind.SANDBOXES_ALLOWED.getName(), 2,
                    ApplicationKind.SANDBOX_MEMORY_ALLOWED_MB.getName(), 4096));
                instances.save(row);
            }));
            assertThat(selfGranted).as("step 3: refused").isInstanceOf(Violations.class);
            assertThat(((Violations) selfGranted).all()).as("step 3: by name").anySatisfy(violation -> {
                assertThat(violation.fieldName())
                    .isEqualTo("settings." + ApplicationKind.SANDBOXES_ALLOWED.getName());
                assertThat(violation.message().key()).isEqualTo("sandbox_allowance_operator");
            });
            assertThat(instances.find().where(InstanceModel.NAME.eq(PREFIX + "self-granted")).count())
                .as("step 3: nothing written").isZero();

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
