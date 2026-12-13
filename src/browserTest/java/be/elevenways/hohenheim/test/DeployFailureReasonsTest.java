package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.server.http.RateLimitMiddleware;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A Docker container app whose deploy fails, followed through the real MCP endpoint as an administrator's key: a
 * container create the hardening policy refuses, an image the daemon will not pull and a failure nobody planned for
 * each end a run that says why in words, never "did not finish because of an error" and never the failure's own
 * text; its logs say it has no container yet and which run failed; its history records the failure without the
 * policy's text.
 *
 * AIDEV-NOTE: the fake daemon's runtime face throws what the real driver throws, made by the real code: the
 * hardening policy's own refusal of a spec it forbids, and the real client's typed refusal of a pull the daemon
 * answers 404. What only a real host proves is which of a real daemon's answers reach those types.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class DeployFailureReasonsTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "mcp-failed-";

    /** The words of a run that failed with no reason kept, which none of these runs may read. */
    private static final String BARE_FAILURE = "did not finish because of an error";

    @Test
    void aFailedDeployOfAContainerSaysWhyInItsRunItsLogsAndItsHistory() throws Exception {
        RateLimitMiddleware.limiter().clear();
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            FakeDockerDaemon daemon = apps.daemon();
            daemon.installContainerKind();
            daemon.keepConsoleLogs();
            HostFixtures.makeLocalPlaceable(16L * 1024);
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            int appId = FixtureRows.record(InstanceModel.class, cleanUp, row -> {
                row.set(InstanceModel.NAME, PREFIX + McpCalls.letters());
                row.set(InstanceModel.KIND, "hohenheim:docker_container");
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "does-not-exist", "tag",
                    "nope")));
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            });
            String appCode = McpCalls.code(InstanceModel.MODEL_ID, appId, TenantConduits.operator());

            // 1. Never deployed: its logs say it has no container yet, not that they cannot be read.
            McpHttpSession.Answer none = admin.call("logs", Map.of("code", appCode));
            assertThat(none.error()).as("step 1: " + none.text()).isTrue();
            assertThat(none.text()).as("step 1: no container yet").contains("has no container yet")
                .doesNotContain("cannot be read right now");

            // 2. The hardening policy refuses the container create: the run says so in words, and so do its logs and
            //    its history; the policy's own text reaches none of them.
            Map<String, Object> escaping = new LinkedHashMap<>(Map.of("Image", "does-not-exist:nope",
                "HostConfig", new LinkedHashMap<>(Map.of("Privileged", true))));
            Throwable hardening = catchThrowable(
                () -> ContainerHardening.applyTo(escaping, ContainerHardening.SERVICE));
            assertThat(hardening).as("step 2: the real policy refuses it")
                .isInstanceOf(ContainerHardening.Refused.class);
            daemon.failNextCreate((Exception) hardening);
            String refusedRun = deployRun(admin, appCode, "step 2");
            String refused = McpCalls.followed(admin, refusedRun, "step 2").text();
            assertThat(refused).as("step 2: the run says why")
                .contains("status: " + OperationRunStatus.REFUSED.storageKey())
                .contains("container safety rules").doesNotContain(BARE_FAILURE).doesNotContain("REFUSED to create")
                .doesNotContain("Privileged");
            assertThat((String) Models.get(InstanceModel.class).findById(appId).get(InstanceModel.STATUS))
                .as("step 2: the app reads error").isEqualTo(InstanceModel.STATUS_ERROR);
            McpHttpSession.Answer logs = admin.call("logs", Map.of("code", appCode));
            assertThat(logs.text()).as("step 2: its logs name the failed deploy's run")
                .contains("has no container yet").contains(refusedRun);
            McpHttpSession.Answer history = admin.call("history", Map.of("code", appCode));
            assertThat(history.error()).as("step 2: " + history.text()).isFalse();
            assertThat(history.text()).as("step 2: its history records the failed deploy, never the policy's text")
                .contains("to Error").doesNotContain("REFUSED to create").doesNotContain("Privileged");
            McpHttpSession.Answer read = admin.call("read", Map.of("codes", List.of(appCode)));
            assertThat(read.text()).as("step 2: its read says why it is in error, never the bare word (F52)")
                .contains("status: " + InstanceModel.STATUS_ERROR + ": It never got to run.");

            // 3. The daemon will not pull the image: the run says the image cannot be had, not what the daemon said.
            daemon.refusePull("does-not-exist:nope", "pull access denied for does-not-exist, repository does not"
                + " exist or may require 'docker login'");
            Throwable pull = catchThrowable(() -> new DockerClient(daemon).ensureImage("does-not-exist:nope", null));
            assertThat(pull).as("step 3: the real client's refusal")
                .isInstanceOf(DockerClient.ImageUnavailableException.class);
            daemon.failNextCreate((Exception) pull);
            String pullRun = deployRun(admin, appCode, "step 3");
            assertThat(McpCalls.followed(admin, pullRun, "step 3").text()).as("step 3: the run says why")
                .contains("status: " + OperationRunStatus.REFUSED.storageKey())
                .contains("could not be found or pulled").doesNotContain(BARE_FAILURE)
                .doesNotContain("pull access denied").doesNotContain("HTTP 404");

            // 4. A failure nobody planned for: the run says it is unknown and names itself as where the log has it.
            daemon.failNextCreate(new IllegalStateException("token=hunter2 nobody planned for this"));
            String unknownRun = deployRun(admin, appCode, "step 4");
            assertThat(McpCalls.followed(admin, unknownRun, "step 4").text()).as("step 4: the run says why")
                .contains("status: " + OperationRunStatus.ABANDONED.storageKey())
                .contains("does not recognise the reason").contains("under " + unknownRun)
                .doesNotContain(BARE_FAILURE).doesNotContain("hunter2");

            // 4b. A recognised timeout is still no answer from the daemon.
            daemon.failNextCreate(new SocketTimeoutException("token=hunter2"));
            String timeout = deployRun(admin, appCode, "step 4b");
            assertThat(McpCalls.followed(admin, timeout, "step 4b").text())
                .contains("status: " + OperationRunStatus.ABANDONED.storageKey())
                .contains(MicrocopyText.say(ZenitRefusalReason.OUTCOME_UNKNOWN.message()))
                .doesNotContain("hunter2");

            // The remaining apps exercise redeploys in a fresh budget window for the same administrator.
            RateLimitMiddleware.limiter().clear();

            // 5. A run that printed why it failed keeps that output past its redeploy (F52): with no container left,
            //    the logs answer the replaced run's last lines in words instead of only refusing.
            int crashingId = FixtureRows.record(InstanceModel.class, cleanUp, row -> {
                row.set(InstanceModel.NAME, PREFIX + "crashing-" + McpCalls.letters());
                row.set(InstanceModel.KIND, "hohenheim:docker_container");
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/app", "tag", "v1")));
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            });
            String crashingCode = McpCalls.code(InstanceModel.MODEL_ID, crashingId, TenantConduits.operator());
            String handle = FakeDockerDaemon.handleOf(crashingId);
            McpCalls.followed(admin, deployRun(admin, crashingCode, "step 5"), "step 5");
            daemon.print(handle, "booting\nfatal: MONGO_URL is not set\n");
            McpCalls.followed(admin, deployRun(admin, crashingCode, "step 5"), "step 5");
            daemon.removeOutside(handle);
            McpHttpSession.Answer kept = admin.call("logs", Map.of("code", crashingCode));
            assertThat(kept.error()).as("step 5: " + kept.text()).isFalse();
            assertThat(kept.text()).as("step 5: the replaced run's output, said as such")
                .contains("the newest output kept from an earlier run").contains("fatal: MONGO_URL is not set");

            // 6. A deploy that fails before it replaces the container (an image the daemon will not pull, which the
            //    real driver asks for before it removes anything) leaves the container it had running on its former
            //    image: the app reads running, as its daemon says, and the failed deploy is its run's outcome.
            //    Its console streams, as a real daemon's does: a fake that keeps logs only refuses the console a
            //    deploy opens, which ends that deploy before its start.
            daemon.streamConsoles();
            int servingId = FixtureRows.record(InstanceModel.class, cleanUp, row -> {
                row.set(InstanceModel.NAME, PREFIX + "serving-" + McpCalls.letters());
                row.set(InstanceModel.KIND, "hohenheim:docker_container");
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/app", "tag", "v1")));
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            });
            String servingCode = McpCalls.code(InstanceModel.MODEL_ID, servingId, TenantConduits.operator());
            String serving = FakeDockerDaemon.handleOf(servingId);
            String deployed = McpCalls.followed(admin, deployRun(admin, servingCode, "step 6"), "step 6").text();
            assertThat(daemon.isRunning(serving)).as("step 6: the app runs after " + deployed).isTrue();
            daemon.failNextCreate((Exception) pull);
            String keptRun = deployRun(admin, servingCode, "step 6");
            String keptText = McpCalls.followed(admin, keptRun, "step 6").text();
            assertThat(keptText).as("step 6: the run says why")
                .contains("could not be found or pulled").doesNotContain(BARE_FAILURE);
            assertThat(List.of(daemon.isRunning(serving),
                    (String) Models.get(InstanceModel.class).findById(servingId).get(InstanceModel.STATUS)))
                .as("step 6: THE ASSERTION, its container runs on and the app reads running, never error; " + keptText)
                .containsExactly(true, InstanceModel.STATUS_RUNNING);
            assertThat(admin.call("read", Map.of("codes", List.of(servingCode))).text())
                .as("step 6: its read says it runs").contains("status: " + InstanceModel.STATUS_RUNNING)
                .doesNotContain("status: " + InstanceModel.STATUS_ERROR);

            // 7. (W3b review 10) Such a failed deploy gives back exactly the port claims it changed: the app serves
            //    host port 47811, its declaration moves it to 47812, and the deploy that would publish it fails before
            //    it replaces the container; 47811, which the running container serves, stays held, and 47812, which
            //    the attempt claimed for a container it never made, is released.
            int portedId = FixtureRows.record(InstanceModel.class, cleanUp, row -> {
                row.set(InstanceModel.NAME, PREFIX + "ported-" + McpCalls.letters());
                row.set(InstanceModel.KIND, "hohenheim:docker_container");
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/app", "tag", "v1",
                    "container_port", 80, "host_port", 47811)));
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            });
            cleanUp.push(() -> PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, portedId));
            String portedCode = McpCalls.code(InstanceModel.MODEL_ID, portedId, TenantConduits.operator());
            String portedRun = McpCalls.followed(admin, deployRun(admin, portedCode, "step 7"), "step 7").text();
            assertThat(claims(portedId)).as("step 7: the deploy claims its port; " + portedRun)
                .containsExactly("47811 " + PortAllocationModel.STATUS_HELD);
            Row ported = Objects.requireNonNull(Models.get(InstanceModel.class).findById(portedId));
            Map<String, Object> moved = new LinkedHashMap<>(Map.of("image", "fake/app", "tag", "v1",
                "container_port", 80, "host_port", 47812));
            ported.set(InstanceModel.SETTINGS, moved);
            Models.get(InstanceModel.class).save(ported);
            daemon.failNextCreate((Exception) pull);
            String movedRun = McpCalls.followed(admin, deployRun(admin, portedCode, "step 7"), "step 7").text();
            assertThat(List.of(claims(portedId), (String) Models.get(InstanceModel.class).findById(portedId)
                    .get(InstanceModel.STATUS)))
                .as("step 7: THE ASSERTION, the served claim held, the attempt's own released; " + movedRun)
                .containsExactly(List.of("47811 " + PortAllocationModel.STATUS_HELD), InstanceModel.STATUS_RUNNING);

            // 8. (W3b review 11) A container its daemon restarts in a loop is no workload that runs on: it reads
            //    running between its exits (Docker's State.Running beside State.Restarting), so a deploy that fails
            //    before it replaces it leaves the app in error, never running.
            daemon.reportRestarting(serving);
            daemon.failNextCreate((Exception) pull);
            String loopRun = McpCalls.followed(admin, deployRun(admin, servingCode, "step 8"), "step 8").text();
            assertThat((String) Models.get(InstanceModel.class).findById(servingId).get(InstanceModel.STATUS))
                .as("step 8: THE ASSERTION, a restarting container's failed deploy reads error; " + loopRun)
                .isEqualTo(InstanceModel.STATUS_ERROR);
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            local.restore();
        }
    }


    /** @return each of the app's port claims as its port and status, by port */
    private static List<String> claims(int appId) {
        return PortLedger.claimsOf(InstanceModel.MODEL_ID, appId).stream()
            .sorted(Comparator.comparing((Row claim) -> (Integer) claim.get(PortAllocationModel.PORT)))
            .map(claim -> claim.get(PortAllocationModel.PORT) + " " + claim.get(PortAllocationModel.STATUS))
            .toList();
    }
    /** @return the code of the run the deploy tool started on the app */
    private static String deployRun(McpHttpSession admin, String appCode, String step) {
        McpHttpSession.Answer started = admin.call("deploy", Map.of("code", appCode));
        assertThat(started.error()).as(step + ": " + started.text()).isFalse();
        return McpCalls.codeIn(started.text(), "RUN");
    }
}
