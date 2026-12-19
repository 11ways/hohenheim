package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.hohenheim.instance.InstanceKindRegistry;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.MachineFirmware;
import be.elevenways.hohenheim.server.instance.StaticSiteKind;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.server.runtime.WorkloadLane;
import be.elevenways.hohenheim.server.stack.StackServiceKind;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.test.support.TestAccessContexts;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static be.elevenways.hohenheim.test.MicrocopyText.say;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A machine's record page speaks of a machine and an app's of an app, each read from the kind's and its driver's
 * declared facts: the start verb (Deploy wherever deploying means deploying code), the Network card instead of web
 * addresses, only the tabs the driver has lanes for (Metrics on Incus too), the devices in the strip, the resize notice
 * and shell refusal worded for what runs, and only the kind changes the driver can perform, offered and written; a
 * machine that asks for Secure Boot says whether it runs with it, as its server's helper establishes it.
 */
class MachineRecordPageJourneyTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "machine-page-";

    @Test
    void aVirtualMachineReadsAsAMachineAndADockerAppAsAnApp() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            Row host = incusHost(cleanup);
            Row vm = instance(cleanup, PREFIX + "vm", "hohenheim:vm", host.get(HostModel.ID),
                Map.of("image", "alpine/3.22", "image_origin", "catalog"));
            Row app = instance(cleanup, PREFIX + "app", "hohenheim:docker_container", HostModel.localHostId(),
                Map.of("image", "alpine", "command", "sleep 60"));
            String vmPage = "/admin/instances/" + vm.get(InstanceModel.ID);
            String appPage = "/admin/instances/" + app.get(InstanceModel.ID);

            // 1. Every product kind's declared driver is the class its runtimeFor builds, on each runtime it supports,
            //    so the lanes the page reads can never disagree with the driver.
            // AIDEV-NOTE: the PRODUCT's kinds by name, never "every registered kind": the suite's fake kinds
            // (FakeNativeDaemons, FakeDeviceDaemon, prefix hohenheim:fake_) register into the one global kind registry
            // for the life of the shared JVM and declare drivers of their own, so which kinds are registered depends
            // on the classes that ran before this one. The release-managed kinds (application, static site) own no
            // container (their runtimeFor refuses by name): their lanes are their serving release's, checked here.
            List<Identifier> productKinds = List.of(ReleaseKind.ID, DatabaseContainerKind.ID,
                DockerContainerKind.ID, StackServiceKind.ID, SystemContainerKind.ID, VmKind.ID, WorkspaceKind.ID);
            assertThat(InstanceKindRegistry.registry().ids().stream()
                .filter(id -> !id.toString().startsWith("hohenheim:fake_")).toList())
                .as("step 1: every product kind is registered")
                .containsAll(productKinds)
                .contains(ApplicationKind.ID, StaticSiteKind.ID);
            for (Identifier id : productKinds) {
                InstanceKindHandler kind = InstanceKinds.getHandler(id.toString());
                assertThat(kind).as("step 1: %s has its handler", id).isNotNull();
                for (String runtime : kind.supportedRuntimes()) {
                    String serverName = HostModel.RUNTIME_INCUS.equals(runtime)
                        ? host.get(HostModel.NAME) : HostModel.LOCAL_HOST_NAME;
                    assertThat(kind.runtimeFor(serverName).getClass())
                        .as("step 1: %s on %s builds its declared driver", id, runtime)
                        .isEqualTo(kind.driverOn(runtime));
                }
            }

            // 2. The machine and the app run from an image are started; a workspace is started, and deployed once it
            //    names a repository, because then deploying it builds and ships that code.
            assertThat(say(startAction().labelFor(vm))).as("step 2: a machine's start verb").isEqualTo("Start");
            assertThat(say(startAction().labelFor(app))).as("step 2: an image app's start verb").isEqualTo("Start");
            Row box = workspace(cleanup, PREFIX + "box", Map.of());
            assertThat(say(startAction().labelFor(box))).as("step 2: a bare workspace is started").isEqualTo("Start");
            Row coded = workspace(cleanup, PREFIX + "coded",
                Map.of("repository_url", "https://example.invalid/app.git"));
            assertThat(say(startAction().labelFor(coded))).as("step 2: a workspace with code is deployed")
                .isEqualTo("Deploy");
            assertThat(adminGet("/admin/instances/" + coded.get(InstanceModel.ID) + "/page/overview").body())
                .as("step 2: and it has the Deployments tab that Deploy fills")
                .contains("/admin/instances/" + coded.get(InstanceModel.ID) + "/page/deployments");

            // 2b. A running machine keeps Start in sight, dead: it already runs, so Restart and Stop are its power
            //     verbs. Stopped, Start is offered again and Stop stays in sight, dead. A running app run from an image
            //     is started the same way; a workspace with code keeps Deploy, which ships its code again.
            assertThat(List.of(hidden(InstanceOperations.DEPLOY.id(), vm), say(disabled(InstanceOperations.DEPLOY.id(),
                    vm)))).as("step 2b: a running VM's Start is in sight, saying it runs")
                .containsExactly(false, "It is running already");
            assertThat(hidden(InstanceOperations.RESTART.id(), vm)).as("step 2b: it offers Restart")
                .isFalse();
            assertThat(List.of(hidden(InstanceOperations.STOP.id(), vm), String.valueOf(disabled(
                    InstanceOperations.STOP.id(), vm)))).as("step 2b: and Stop").containsExactly(false, "null");
            Row stoppedVm = Models.get(InstanceModel.class).findById(vm.get(InstanceModel.ID));
            stoppedVm.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
            assertThat(String.valueOf(disabled(InstanceOperations.DEPLOY.id(), stoppedVm)))
                .as("step 2b: a stopped VM's Start says no longer that it runs").doesNotContain("start_running");
            assertThat(List.of(hidden(InstanceOperations.STOP.id(), stoppedVm),
                    say(disabled(InstanceOperations.STOP.id(), stoppedVm))))
                .as("step 2b: and keeps Stop in sight, dead").containsExactly(false, "It is not running");
            assertThat(say(disabled(InstanceOperations.DEPLOY.id(), app)))
                .as("step 2b: a running image app's Start is dead too").isEqualTo("It is running already");
            assertThat(List.of(hidden(InstanceOperations.DEPLOY.id(), coded),
                    String.valueOf(disabled(InstanceOperations.DEPLOY.id(), coded)).contains("start_running")))
                .as("step 2b: a workspace with code always offers Deploy, never dead for running")
                .containsExactly(false, false);
            assertThat(say(disabled(InstanceOperations.DEPLOY.id(), box)))
                .as("step 2b: a running bare workspace is started, so its Start is dead too")
                .isEqualTo("It is running already");

            // 3. The machine's overview has a Network card, never the web-address card's promise.
            String vmOverview = adminGet(vmPage + "/page/overview").body();
            assertThat(vmOverview).as("step 3: no web address is asked of a machine")
                .doesNotContain("No address yet. Add one so visitors can reach it.")
                .contains("Network").contains("Hidden behind its host")
                .as("step 3: an unreachable host is said in words")
                .contains("Its host did not answer, so its addresses are unknown right now")
                .as("step 3: its live gauges wait for the reading the overview itself opens")
                .contains("Waiting for its first live reading.");

            // 4. Its strip carries Devices, Metrics (the Incus driver reads live stats) and Files (the whole guest,
            //    through the daemon's sftp); Provisioning too, since the Incus driver writes config files into its
            //    guest (3784c29ed), so its Add file is one the driver performs.
            assertThat(InstanceKinds.offers(vm, WorkloadLane.LIVE_STATS)).as("step 4: Incus has a live-stats lane")
                .isTrue();
            assertThat(InstanceKinds.offers(vm, WorkloadLane.FILES)).as("step 4: and a file lane").isTrue();
            assertThat(InstanceKinds.offers(vm, WorkloadLane.CONFIG_FILES)).as("step 4: and a config-file lane")
                .isTrue();
            assertThat(vmOverview).as("step 4: the devices tab is in the strip")
                .contains(vmPage + "/page/devices")
                .contains(vmPage + "/page/stats")
                .contains(vmPage + "/page/files")
                .contains(vmPage + "/page/provisioning");
            assertThat(adminGet(vmPage + "/page/stats").statusCode()).as("step 4: the Metrics tab renders")
                .isEqualTo(200);

            // 5. Its configuration's limits section words the resize as Incus applies it (one wording for every
            //    runtime since the form's sections), and offers no other kind.
            String vmEdit = adminGet(vmPage).body();
            assertThat(vmEdit).as("step 5: the limits section says an Incus host resizes in place")
                .contains("on an Incus host it changes in place")
                .doesNotContain("It keeps its published ports")
                .as("step 5: no kind card offers a website kind")
                .doesNotContain("Build from a repository");
            assertThat(InstanceKinds.kindChangesOf(vm)).as("step 5: a running VM can only stay a VM")
                .containsExactly("hohenheim:vm");
            Row rekinded = Models.get(InstanceModel.class).findById(vm.get(InstanceModel.ID));
            rekinded.set(InstanceModel.KIND, "hohenheim:system_container");
            assertThatThrownBy(() -> Models.get(InstanceModel.class).save(rekinded))
                .as("step 5: the write refuses the change the form does not offer")
                .isInstanceOf(Violations.class);

            // 6. Its shell refusal does not speak of a container's root.
            assertThat(adminGet(vmPage + "/page/shell").body()).as("step 6: no container words on a VM")
                .doesNotContain("root inside the container is root on the host");

            // 7. The Docker app keeps the website and container shape; its Devices tab is an administrator's, who may
            //    give it a device of its server (board FO157).
            String appOverview = adminGet(appPage + "/page/overview").body();
            assertThat(appOverview).as("step 7: an app asks for its address")
                .contains("No address yet. Add one so visitors can reach it.")
                .contains(appPage + "/page/files").contains(appPage + "/page/stats")
                .contains(appPage + "/page/provisioning")
                .contains(appPage + "/page/devices");
            assertThat(InstanceKinds.offers(app, WorkloadLane.FILES)).as("step 7: the Docker driver browses files")
                .isTrue();
            // The limits section words a resize for every runtime at once (the per-runtime notices went with the
            // form's sections): on Docker a restart, briefly down; never a host-picked port that may change.
            assertThat(adminGet(appPage).body()).as("step 7: its resize restarts the app on a Docker host")
                .contains("On a Docker host the app restarts and is briefly down")
                .doesNotContain("published port may change")
                .as("step 7: its kind cards offer only what this record can become")
                .contains("data-value=\"hohenheim:docker_container\"")
                .doesNotContain("data-value=\"hohenheim:vm\"")
                .doesNotContain("data-value=\"hohenheim:system_container\"");
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    @Test
    void aFinishedMachineRunOpensTheScreenOnlyWhenItsDriveHoldsInstallMedia() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            Row host = incusHost(cleanup);
            Row vm = instance(cleanup, PREFIX + "iso", "hohenheim:vm", host.get(HostModel.ID),
                Map.of("image_origin", "install_media"));
            int vmId = vm.get(InstanceModel.ID);
            String vmPage = "/admin/instances/" + vmId + "/page/";
            String runPage = "/admin/" + HohenheimSlugs.PUT_ONLINE + "/run/" + finishedMachineRun(cleanup, vmId);

            // 1. A machine put online without install media: its finished run leads on to its overview.
            assertThat(adminGet(runPage).body()).as("step 1: onward to the overview")
                .contains(vmPage + "overview")
                .doesNotContain(vmPage + HohenheimSlugs.Tab.FRAMEBUFFER);

            // 2. With install media in its drive, the same finished run leads on to its screen, where the installer
            //    waits: the tab the put-online placement declares, read from the record once the run ended.
            var devices = Models.get(InstanceDeviceModel.class);
            Row cdrom = devices.createEmptyRow();
            cdrom.set(InstanceDeviceModel.INSTANCE_ID, vmId);
            cdrom.set(InstanceDeviceModel.TYPE, InstanceDeviceModel.TYPE_CDROM);
            cdrom.set(InstanceDeviceModel.NAME, "cdrom");
            cdrom.set(InstanceDeviceModel.SOURCE_MEDIA, "debian.iso");
            devices.save(cdrom);
            cleanup.add(() -> HardDeletes.row(devices, cdrom));
            assertThat(adminGet(runPage).body()).as("step 2: onward to the screen")
                .contains(vmPage + HohenheimSlugs.Tab.FRAMEBUFFER);
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    /**
     * Each way a server's helper answers for a machine's firmware variables, what the machine's read then says, and
     * the part of it its page shows that holds no apostrophe (the page escapes one).
     */
    static Stream<Arguments> firmware() {
        return Stream.of(
            Arguments.of("microsoft keys", true, 0, "firmware OVMF_VARS.4MB.ms.fd",
                "On: this machine's firmware variables carry Microsoft's keys.", "firmware variables carry Microsoft"),
            Arguments.of("no microsoft keys", true, 0, "firmware OVMF_VARS.4m.fd",
                "Asked for, but this server's firmware has no Microsoft keys, so the machine runs without Secure Boot.",
                "firmware has no Microsoft keys, so the machine runs without Secure Boot."),
            Arguments.of("never started", true, 0, "firmware none", NOT_ESTABLISHED, NOT_ESTABLISHED),
            Arguments.of("unknown name", true, 0, "firmware nvram.bin", NOT_ESTABLISHED, NOT_ESTABLISHED),
            Arguments.of("helper refused", true, 77, "hohenheim-helper: refused: 'x' is no machine name",
                NOT_ESTABLISHED, NOT_ESTABLISHED),
            Arguments.of("not asked", false, 0, "firmware OVMF_VARS.4MB.ms.fd", null, null));
    }

    private static final String NOT_ESTABLISHED = "Asked for, but whether it is on could not be established: the server"
        + " did not answer, the machine has not started yet, or its firmware file has a name Hohenheim does not know.";

    @ParameterizedTest(name = "{0}")
    @MethodSource("firmware")
    void aMachineSaysWhetherItsSecureBootTookEffect(String row, boolean asked, int exit, String said,
                                                    @Nullable String words, @Nullable String shown)
            throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        try {
            Row host = incusHost(cleanup);
            Row vm = instance(cleanup, PREFIX + "firmware", "hohenheim:vm", host.get(HostModel.ID),
                Map.of("image", "alpine/3.22", "image_origin", "catalog", "secure_boot", asked));
            int vmId = vm.get(InstanceModel.ID);
            List<String> asks = new CopyOnWriteArrayList<>();
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID),
                host.get(HostModel.ID)) ? (script, timeout) -> {
                    if (script.contains(PrivilegedHelper.Verb.MACHINE_FIRMWARE.token())) {
                        asks.add(script);
                        return new HostShell.Result(exit, said + "\n");
                    }
                    return real.of(server).run(script, timeout);
                } : real.of(server));
            cleanup.add(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            McpHttpSession admin = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                HohenheimMcpModule.SERVER_NAME)), URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = McpCalls.code(InstanceModel.MODEL_ID, vmId, TenantConduits.operator());

            // 1. Its read says Secure Boot in the words of what its server's helper established, asking the helper
            //    once for that machine; a machine that does not ask for it says nothing new and asks nothing.
            String read = admin.call("read", Map.of("codes", List.of(code))).text();
            if (words == null) {
                assertThat(read).as("step 1: no line").doesNotContain(MachineFirmware.SECURE_BOOT_LINE + ":");
                assertThat(asks).as("step 1: the helper is not asked").isEmpty();
            } else {
                assertThat(read).as("step 1: its line").contains(MachineFirmware.SECURE_BOOT_LINE + ": " + words);
                assertThat(asks).as("step 1: the helper asked once, for this machine").singleElement().asString()
                    .contains(PrivilegedHelper.Verb.MACHINE_FIRMWARE.token() + " "
                        + HostShell.quote(ControllerScope.handle(ControllerScope.KIND_INSTANCE, vmId)));
            }

            // 2. Its overview's Details card says the same, a plain line.
            String overview = adminGet("/admin/instances/" + vmId + "/page/overview").body();
            if (words == null) {
                assertThat(asks).as("step 2: the page asks nothing either").isEmpty();
            } else {
                assertThat(overview).as("step 2: the same words").contains(shown);
                // AIDEV-NOTE: one page load binds its widget surface more than once (CmsDashboardSurfaces.bindRecord;
                // GuestAddresses is read thrice too), so this counts that it asked again, not how often.
                assertThat(asks.size()).as("step 2: its page asked the helper again").isGreaterThan(1);
            }
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    /** @return the id of a put-online machine run over the record that has ended, as a succeeded wizard leaves it */
    private static long finishedMachineRun(List<Runnable> cleanup, int instanceId) {
        OperationRunModel runs = Models.get(OperationRunModel.class);
        Row run = runs.createEmptyRow();
        run.set(OperationRunModel.OPERATION, PutOnline.PUT_MACHINE_ONLINE.id().toString());
        run.set(OperationRunModel.INVOCATION_ID, UUID.randomUUID());
        run.set(OperationRunModel.SUBJECT_TYPE, InstanceOperations.INSTANCE.id().toString());
        run.set(OperationRunModel.SUBJECT_KEY, String.valueOf(instanceId));
        run.set(OperationRunModel.STATUS, OperationRunStatus.SUCCEEDED.storageKey());
        run.set(OperationRunModel.PROGRESS, 1.0);
        run.set(OperationRunModel.STARTED_AT, Now.instant());
        run.set(OperationRunModel.ENDED_AT, Now.instant());
        runs.save(run);
        cleanup.add(() -> HardDeletes.row(runs, run));
        return run.get(OperationRunModel.ID);
    }

    private static PanelAction<Row> startAction() {
        return action(InstanceOperations.DEPLOY.id());
    }

    private static PanelAction<Row> action(Identifier id) {
        for (PanelAction<Row> action : InstanceActions.placedOperator()) {
            if (action.id().equals(id)) {
                return action;
            }
        }
        throw new AssertionError("no action " + id);
    }

    /** @return whether the placed operation's state hides it on this one row */
    private static boolean hidden(Identifier id, Row row) {
        return action(id).hiddenOn(List.of(row), TestAccessContexts.anonymous()).test(row);
    }

    private static @Nullable Microcopy disabled(Identifier id, Row row) {
        return action(id).disabledFor(row, TestAccessContexts.anonymous());
    }

    private static Row incusHost(List<Runnable> cleanup) {
        var servers = Models.get(HostModel.class);
        Row host = servers.createEmptyRow();
        host.set(HostModel.NAME, PREFIX + "host");
        host.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        host.set(HostModel.MODE, HostModel.MODE_LOCAL);
        host.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        host.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        servers.save(host);
        HostFixtures.acknowledgePosture(host);
        cleanup.add(() -> HardDeletes.row(servers, host));
        return host;
    }

    private static Row instance(List<Runnable> cleanup, String name, String kind, int serverId,
                                Map<String, Object> settings) {
        return instance(cleanup, name, kind, serverId, settings, null);
    }

    /** A workspace on the local Docker host, on a runtime image of its own (a workspace requires one). */
    private static Row workspace(List<Runnable> cleanup, String name, Map<String, Object> settings) {
        var images = Models.get(RuntimeImageModel.class);
        Row image = images.createEmptyRow();
        image.set(RuntimeImageModel.NAME, name + "-image");
        image.set(RuntimeImageModel.DOCKER_IMAGE, "alpine");
        image.set(RuntimeImageModel.ENABLED, true);
        images.save(image);
        cleanup.add(() -> HardDeletes.row(images, image));
        return instance(cleanup, name, "hohenheim:workspace", HostModel.localHostId(), settings,
            image.get(RuntimeImageModel.ID));
    }

    private static Row instance(List<Runnable> cleanup, String name, String kind, int serverId,
                                Map<String, Object> settings, Integer runtimeImageId) {
        var instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
        row.set(InstanceModel.HOST_ID, serverId);
        row.set(InstanceModel.RUNTIME_IMAGE_ID, runtimeImageId);
        instances.save(row);
        cleanup.add(() -> HardDeletes.row(instances, row));
        return row;
    }
}
