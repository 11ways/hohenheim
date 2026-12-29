package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.zenit.cms.server.panel.PartsWrites;
import be.elevenways.hohenheim.server.cms.InstanceParts;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.api.ApiConduits;
import be.elevenways.hohenheim.server.cms.CmsSupport;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceResize;
import be.elevenways.hohenheim.server.instance.InstanceResize.Apply;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.server.page.ResourceWrites;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A saved change REACHES THE LIVE WORKLOAD: a new memory or CPU limit, or new published ports, are applied to a running
 * one (made anew where its runtime stamps them at create, in place where it updates them), and a setting its kind
 * takes only by a restart (a system container's network mode, MAC address and nesting) restarts it.
 *
 * AIDEV-NOTE: the defect this pins was silent by construction. The save persisted the
 * setting and moved BOTH ledgers -- the host budget and the owner budget, through the
 * write hooks -- while {@code HostConfig.Memory} kept the old number until somebody
 * pressed Restart, so every surface said the resize had happened and only the cgroup
 * disagreed. Proven on production robbedoes 2026-09-01. The assertion that matters is
 * therefore never "the row saved": it is that the apply was ASKED FOR, which is what
 * the seam below records.
 *
 * No real daemon is contacted: the apply lane is replaced, so what is under test is the DECISION and its wiring, and
 * the Incus in-place lane runs against the fake daemon; IncusGuestOptionsLiveTest proves it on real Incus.
 */
class InstanceResizeTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String PREFIX = "resize-";
    private static final String DOCKER_KIND = "hohenheim:docker_container";
    private static final String SYSTEM_KIND = "hohenheim:system_container";
    private static final InstanceKindHandler SYSTEM_CONTAINER = new SystemContainerKind();
    private static final InstanceKindHandler VM = new VmKind();
    private static final InstanceKindHandler DOCKER = new DockerContainerKind();

    private static SqlDatasource datasource;

    private final List<String> applied = new ArrayList<>();
    private final List<Integer> instances = new ArrayList<>();

    /** Its OWN database: a neighbour's live rows would move the budget this places against. */
    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
    }

    @AfterEach
    void cleanUp() {
        InstanceResize.resetApplierForTesting();
        Db.run(datasource, () -> {
            for (Integer id : this.instances) {
                HardDeletes.byId(Models.get(InstanceModel.class), id);
            }
        });
        this.instances.clear();
        this.applied.clear();
    }

    /** One row per save: what it asks of the workload its stored status and its kind's restart-bound reading say. */
    static Stream<Arguments> saves() {
        Map<String, Object> mac = with(limits(512, null), GuestMacAddress.SETTING, "bc:24:11:00:00:01");
        return Stream.of(
            Arguments.of("unchanged ceiling", limits(512, null), limits(512, null), InstanceModel.STATUS_RUNNING,
                SYSTEM_CONTAINER, Apply.NONE),
            Arguments.of("moved memory", limits(512, null), limits(1024, null), InstanceModel.STATUS_RUNNING,
                SYSTEM_CONTAINER, Apply.CEILINGS),
            Arguments.of("moved cpu", limits(512, null), limits(512, 1.5), InstanceModel.STATUS_RUNNING,
                SYSTEM_CONTAINER, Apply.CEILINGS),
            Arguments.of("moved memory, stopped", limits(512, null), limits(1024, null),
                InstanceModel.STATUS_STOPPED, SYSTEM_CONTAINER, Apply.NONE),
            Arguments.of("nesting on", limits(512, null), with(limits(512, null), "nesting", true),
                InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER, Apply.RESTART),
            Arguments.of("MAC and memory: the restart wins", limits(512, null),
                with(limits(1024, null), GuestMacAddress.SETTING, "bc:24:11:00:00:01"),
                InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER, Apply.RESTART),
            Arguments.of("absent MAC echoed blank", limits(512, null),
                with(limits(512, null), GuestMacAddress.SETTING, ""), InstanceModel.STATUS_RUNNING,
                SYSTEM_CONTAINER, Apply.NONE),
            Arguments.of("an absent key and its default are one value", limits(512, null),
                with(with(limits(1024, null), GuestNetworkMode.SETTING, GuestNetworkMode.HIDDEN.token()),
                    "nesting", false), InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER, Apply.CEILINGS),
            Arguments.of("the same MAC in capitals and spaces", mac,
                with(limits(512, null), GuestMacAddress.SETTING, " BC:24:11:00:00:01 "),
                InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER, Apply.NONE),
            Arguments.of("the same MAC with dashes", mac,
                with(limits(512, null), GuestMacAddress.SETTING, "bc-24-11-00-00-01"),
                InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER, Apply.NONE),
            Arguments.of("nesting on, stopped", limits(512, null), with(limits(512, null), "nesting", true),
                InstanceModel.STATUS_STOPPED, SYSTEM_CONTAINER, Apply.NONE),
            Arguments.of("nesting on, a kind without restart-bound settings", limits(512, null),
                with(limits(512, null), "nesting", true), InstanceModel.STATUS_RUNNING, null, Apply.NONE),
            Arguments.of("swap given: a ceiling, in place on Incus", limits(512, null),
                with(limits(512, null), InstanceKindFields.SWAP_LIMIT_MB, 256), InstanceModel.STATUS_RUNNING,
                SYSTEM_CONTAINER, Apply.CEILINGS),
            Arguments.of("swap forbidden: a ceiling too", with(limits(512, null), InstanceKindFields.SWAP_LIMIT_MB, 256),
                with(limits(512, null), InstanceKindFields.SWAP_LIMIT_MB, 0), InstanceModel.STATUS_RUNNING,
                SYSTEM_CONTAINER, Apply.CEILINGS),
            Arguments.of("a start order and wait restart nothing", limits(512, null),
                with(with(limits(512, null), StartOrder.ORDER, 2), StartOrder.WAIT, 30), InstanceModel.STATUS_RUNNING,
                VM, Apply.NONE),
            Arguments.of("a TPM turned on restarts a running VM", limits(512, null),
                with(limits(512, null), "tpm", true), InstanceModel.STATUS_RUNNING, VM, Apply.RESTART),
            Arguments.of("a TPM turned off on a stopped VM waits for its start", with(limits(512, null), "tpm", true),
                limits(512, null), InstanceModel.STATUS_STOPPED, VM, Apply.NONE),
            Arguments.of("a port published by a running system container", limits(512, null),
                with(limits(512, null), PublishedPort.FIELD, Map.of("game", "25565/tcp")),
                InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER, Apply.PORTS),
            Arguments.of("a port and memory: one ports apply brings both", limits(512, null),
                with(limits(1024, null), PublishedPort.FIELD, Map.of("game", "25565/tcp")),
                InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER, Apply.PORTS),
            Arguments.of("a port moved to another host port", with(limits(512, null), PublishedPort.FIELD,
                    Map.of("game", "30001:25565/tcp")), with(limits(512, null), PublishedPort.FIELD,
                    Map.of("game", "30002:25565/tcp")), InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER, Apply.PORTS),
            Arguments.of("an empty port map publishes nothing more", limits(512, null),
                with(limits(512, null), PublishedPort.FIELD, Map.of()), InstanceModel.STATUS_RUNNING,
                SYSTEM_CONTAINER, Apply.NONE),
            Arguments.of("a port published by a stopped system container waits for its start", limits(512, null),
                with(limits(512, null), PublishedPort.FIELD, Map.of("game", "25565/tcp")),
                InstanceModel.STATUS_STOPPED, SYSTEM_CONTAINER, Apply.NONE),
            Arguments.of("a port and a MAC: the restart wins", limits(512, null),
                with(with(limits(512, null), PublishedPort.FIELD, Map.of("game", "25565/tcp")),
                    GuestMacAddress.SETTING, "bc:24:11:00:00:01"), InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER,
                Apply.RESTART),
            Arguments.of("a port published by a running VM", limits(512, null),
                with(limits(512, null), PublishedPort.FIELD, Map.of("game", "25565/tcp")),
                InstanceModel.STATUS_RUNNING, VM, Apply.PORTS),
            Arguments.of("a port published by a running Docker app", limits(512, null),
                with(limits(512, null), PublishedPort.FIELD, Map.of("game", "25565/tcp")),
                InstanceModel.STATUS_RUNNING, DOCKER, Apply.PORTS),
            Arguments.of("a running Docker app's one container port moved to another host port",
                with(with(limits(512, null), "container_port", 25565), "host_port", 30001),
                with(with(limits(512, null), "container_port", 25565), "host_port", 30002),
                InstanceModel.STATUS_RUNNING, DOCKER, Apply.PORTS),
            Arguments.of("a Docker app's empty port fields publish nothing more", limits(512, null),
                with(with(with(limits(512, null), "port_protocol", ""), "port_exposure", ""), "host_port", ""),
                InstanceModel.STATUS_RUNNING, DOCKER, Apply.NONE),
            Arguments.of("who may reach a running container's port, alone: in place", with(limits(512, null),
                    PublishedPort.FIELD, Map.of("game", "25565/tcp")), with(limits(512, null), PublishedPort.FIELD,
                    Map.of("game", "25565/tcp from local")), InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER,
                Apply.REACH),
            Arguments.of("who may reach a running Docker app's port, alone: in place", with(limits(512, null),
                    PublishedPort.FIELD, Map.of("game", "25565/tcp from 10.0.0.5")), with(limits(512, null),
                    PublishedPort.FIELD, Map.of("game", "25565/tcp")), InstanceModel.STATUS_RUNNING, DOCKER,
                Apply.REACH),
            Arguments.of("who may reach it and memory: one ports apply brings both", with(limits(512, null),
                    PublishedPort.FIELD, Map.of("game", "25565/tcp")), with(limits(1024, null), PublishedPort.FIELD,
                    Map.of("game", "25565/tcp from local")), InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER,
                Apply.PORTS),
            Arguments.of("who may reach it and a moved port: the ports apply", with(limits(512, null),
                    PublishedPort.FIELD, Map.of("game", "30001:25565/tcp")), with(limits(512, null),
                    PublishedPort.FIELD, Map.of("game", "30002:25565/tcp from local")), InstanceModel.STATUS_RUNNING,
                SYSTEM_CONTAINER, Apply.PORTS),
            Arguments.of("only what is listed, turned on for a running VM: in place", limits(512, null),
                with(limits(512, null), ListedPort.ONLY_LISTED, true), InstanceModel.STATUS_RUNNING, VM, Apply.REACH),
            Arguments.of("a listed port added to a running VM: in place", limits(512, null),
                with(limits(512, null), ListedPort.FIELD, Map.of("ssh", "22/tcp from local")),
                InstanceModel.STATUS_RUNNING, VM, Apply.REACH),
            Arguments.of("who may reach a stopped container's port waits for its start", with(limits(512, null),
                    PublishedPort.FIELD, Map.of("game", "25565/tcp")), with(limits(512, null), PublishedPort.FIELD,
                    Map.of("game", "25565/tcp from local")), InstanceModel.STATUS_STOPPED, SYSTEM_CONTAINER,
                Apply.NONE),
            Arguments.of("a process limit given: a ceiling, in place on Incus", limits(512, null),
                with(limits(512, null), InstanceKindFields.PROCESS_LIMIT, 1024), InstanceModel.STATUS_RUNNING,
                SYSTEM_CONTAINER, Apply.CEILINGS),
            Arguments.of("own user numbers on: the restart that maps them", limits(512, null),
                with(limits(512, null), SystemContainerKind.ISOLATED_IDS.getName(), true),
                InstanceModel.STATUS_RUNNING, SYSTEM_CONTAINER, Apply.RESTART));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("saves")
    void aSaveAsksOfTheLiveWorkloadOnlyWhatMoved(String save, Map<String, Object> before, Map<String, Object> after,
                                                 String storedStatus, InstanceKindHandler kind, Apply expected) {
        assertThat(InstanceResize.applyOf(before, after, storedStatus, kind)).as(save).isEqualTo(expected);
    }

    @Test
    void aSavedChangeReachesALiveWorkloadAndOnlyThen() throws Exception {
        InstanceResize.setApplierForTesting((apply, id) -> this.applied.add(apply + " " + id));
        Db.run(datasource, () -> {
            int dockerHost = host("docker", HostModel.RUNTIME_DOCKER);
            int incusHost = host("incus", HostModel.RUNTIME_INCUS);

            // 1. The decision itself is the table above (aSaveAsksOfTheLiveWorkloadOnlyWhatMoved).

            // 2. THE WIRING, through the real admin surface: a running workload resized on
            //    the form persists the new ceiling AND asks for it to be applied.
            int running = save(workload("running", DOCKER_KIND, dockerHost, limits(512, null),
                InstanceModel.STATUS_RUNNING));
            update(running, limits(1024, null));
            assertThat(this.applied).as("step 2: the resize asked for exactly this workload's ceilings")
                .containsExactly("CEILINGS " + running);
            assertThat(memoryOf(running))
                .as("step 2: and the new ceiling really landed on the record").isEqualTo(1024);

            // 3. FALSIFICATION: a save that moves something OTHER than the ceilings must
            //    not apply anything. Without this the test would pass on a resource that
            //    redeployed on every save, which is the opposite defect.
            this.applied.clear();
            Row renamed = Models.get(InstanceModel.class).findById(running);
            write(renamed, Map.of(InstanceModel.NAME.getName(), PREFIX + "running-renamed"));
            assertThat(this.applied).as("step 3: a rename is not a resize -- nothing was bounced").isEmpty();

            // 4. A STOPPED workload's resize persists and stays stopped: the next start
            //    reads the stored settings anyway, so bringing it up would be a resize
            //    silently becoming a deploy.
            int stopped = save(workload("stopped", DOCKER_KIND, dockerHost, limits(512, null),
                InstanceModel.STATUS_STOPPED));
            update(stopped, limits(256, null));
            assertThat(this.applied).as("step 4: a stopped workload is not started by a resize").isEmpty();
            assertThat(memoryOf(stopped))
                .as("step 4: but its new ceiling is stored for the next start").isEqualTo(256);

            // 5. A running system container stored before its network settings existed (no keys at all), saved by
            //    the form, which posts the defaults with a new ceiling: the ceilings alone are asked for. Turning
            //    nesting on and fixing a MAC asks for the restart that converges both while it is off (the restart
            //    itself is IncusGuestOptionsLiveTest step 4).
            int container = save(workload("lxc", SYSTEM_KIND, incusHost, limits(512, null),
                InstanceModel.STATUS_RUNNING));
            update(container, with(with(with(limits(768, null), GuestNetworkMode.SETTING,
                GuestNetworkMode.HIDDEN.token()), "nesting", false), GuestMacAddress.SETTING, ""));
            Map<String, Object> carried = with(with(limits(1024, null), "nesting", true),
                GuestMacAddress.SETTING, "BC:24:11:AA:00:05");
            update(container, carried);
            assertThat(this.applied).as("step 5: the defaults restart nothing; nesting and a MAC ask for a restart")
                .containsExactly("CEILINGS " + container, "RESTART " + container);

            // 6. A swap is declared beside a maximum memory or not at all, on both runtimes, and never below 0: each
            //    is refused in words at the save and nothing of it is stored; beside the memory it is a ceiling.
            this.applied.clear();
            Map<String, Object> uncapped = with(with(limits(null, null), "nesting", true), GuestMacAddress.SETTING,
                "BC:24:11:AA:00:05");
            assertThat(refusalsOf(stopped, with(limits(null, null), InstanceKindFields.SWAP_LIMIT_MB, 128)))
                .as("step 6: Docker, no maximum memory").contains("swap_without_memory_limit");
            assertThat(refusalsOf(container, with(uncapped, InstanceKindFields.SWAP_LIMIT_MB, 128)))
                .as("step 6: Incus, no maximum memory").contains("swap_without_memory_limit");
            assertThat(refusalsOf(container, with(carried, InstanceKindFields.SWAP_LIMIT_MB, -1)))
                .as("step 6: below 0, never read as none").containsExactly("swap_below_zero");
            assertThat(memoryOf(stopped)).as("step 6: nothing of the refused save stored").isEqualTo(256);
            assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(container)))
                .as("step 6: nor of the others").doesNotContainKey(InstanceKindFields.SWAP_LIMIT_MB);
            assertThat(this.applied).as("step 6: and nothing asked of the workloads").isEmpty();
            update(container, with(carried, InstanceKindFields.SWAP_LIMIT_MB, 256));
            assertThat(this.applied).as("step 6: beside the memory, a ceiling")
                .containsExactly("CEILINGS " + container);

            // 6a. A process limit is a whole number from the floor to what a kernel takes, and own user numbers never
            //     beside privileged, nesting or a folder of the guest's own: each refused in words at the save, nothing
            //     of it stored.
            this.applied.clear();
            Map<String, Object> confined = with(carried, InstanceKindFields.SWAP_LIMIT_MB, 256);
            assertThat(refusalsOf(container, with(confined, InstanceKindFields.PROCESS_LIMIT, 10)))
                .as("step 6a: a process limit below the floor").containsExactly("process_limit_too_low");
            assertThat(refusalsOf(container, with(confined, InstanceKindFields.PROCESS_LIMIT, 4_194_305)))
                .as("step 6a: one more than a kernel takes").containsExactly("process_limit_too_high");
            assertThat(refusalsOf(container, with(confined, InstanceKindFields.PROCESS_LIMIT, "many")))
                .as("step 6a: text is no process limit, never read as none").containsExactly(
                    "process_limit_not_a_number");
            assertThat(refusalsOf(container, with(confined, InstanceKindFields.PROCESS_LIMIT, 99_999_999_999L)))
                .as("step 6a: nor a number past an int").containsExactly("process_limit_not_a_number");
            Map<String, Object> isolatedOn = with(confined, SystemContainerKind.ISOLATED_IDS.getName(), true);
            assertThat(refusalsOf(container, with(isolatedOn, SystemContainerKind.PRIVILEGED_FLAG.getName(), true)))
                .as("step 6a: own user numbers beside privileged").containsExactly("isolated_ids_privileged");
            assertThat(refusalsOf(container, isolatedOn))
                .as("step 6a: own user numbers beside nesting").containsExactly("isolated_ids_nesting");
            Row folder = InstanceVolumes.declare(container, "data", "/srv/data", null, false);
            assertThat(refusalsOf(container, with(isolatedOn, "nesting", false)))
                .as("step 6a: own user numbers beside a folder of its own, in the deploy's words")
                .containsExactly("isolated_ids_own_folders");
            HardDeletes.byId(Models.get(InstanceVolumeModel.class), folder.get(InstanceVolumeModel.ID));
            assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(container)))
                .as("step 6a: nothing of any stored").doesNotContainKeys(InstanceKindFields.PROCESS_LIMIT,
                    SystemContainerKind.ISOLATED_IDS.getName());
            assertThat(this.applied).as("step 6a: and nothing asked of the workload").isEmpty();

            // 6b. A port published by the running system container asks for its ports to be applied; the same
            //     ports saved again ask nothing.
            this.applied.clear();
            Map<String, Object> published = with(with(carried, InstanceKindFields.SWAP_LIMIT_MB, 256),
                PublishedPort.FIELD, Map.of("game", "25565/tcp"));
            update(container, published);
            update(container, published);
            assertThat(this.applied).as("step 6b: one ports apply for the one change")
                .containsExactly("PORTS " + container);

            // 6c. A running Docker app's new port asks the same apply, which makes it anew; the Ports section the
            //     save is made from says first which kind restarts and which takes it in place, and a machine's
            //     ports help says it restarts.
            this.applied.clear();
            update(running, with(limits(1024, null), PublishedPort.FIELD, Map.of("game", "25565/tcp")));
            assertThat(this.applied).as("step 6c: a Docker app's port is applied too").containsExactly("PORTS "
                + running);
            String inPlace = "Changed published ports apply when you save: a running app on a Docker host restarts"
                + " and is briefly down; a running system container takes them in place and keeps running.";
            assertThat(List.of(portsNote(DOCKER), portsNote(SYSTEM_CONTAINER), portsNote(VM)))
                .as("step 6c: each kind's Ports section says what saving a port does to it while it runs")
                .containsExactly(inPlace, inPlace, "Changed published ports apply when you save: a running virtual"
                    + " machine restarts and is briefly down.");
            assertThat(MicrocopyText.say(VM.getSchema().getField(PublishedPort.FIELD)
                    .getAttribute(FieldAttributes.HELP)))
                .as("step 6c: a machine's ports help says it too")
                .endsWith(" Saving a changed port restarts a running machine.");
        });

        // 7. THE RUNTIME'S FACT: an Incus system container updates ceilings in place; a VM is not claimed (not
        //    measured) and keeps the deploy lane.
        FakeIncusTransport daemon = new FakeIncusTransport();
        IncusInstanceRuntime lxc = new IncusInstanceRuntime(new IncusClient(daemon), Egress.OPEN,
            IncusWorkloadType.CONTAINER, null, null);
        assertThat(lxc.updatesCeilingsInPlace()).as("step 7: a system container").isTrue();
        assertThat(lxc.updatesPublicationsInPlace()).as("step 7: its ports too (measured)").isTrue();
        IncusInstanceRuntime vm = new IncusInstanceRuntime(new IncusClient(daemon), Egress.OPEN,
            IncusWorkloadType.VIRTUAL_MACHINE, null, null);
        assertThat(vm.updatesCeilingsInPlace()).as("step 7: a virtual machine").isFalse();
        assertThat(vm.updatesPublicationsInPlace()).as("step 7: nor its ports").isFalse();

        //    A crash in a container leaves no core file: the daemon's limit, said when it is made. A virtual machine
        //    has a kernel of its own, and the daemon would refuse the key there.
        // 8. The in-place lane writes the ceiling keys and nothing else: nesting and the NIC stay as they are, and a
        //    fractional core count is a time quota (a percentage would only be a weight).
        InstanceSpec before = containerSpec(new ResourceLimits(512, 1.0, null, null, null, null));
        lxc.create(before);
        assertThat(configOf(daemon, before.handle())).as("step 7: no core file of a crashed program")
            .containsEntry("limits.kernel.core", "0");
        InstanceSpec plainVm = InstanceSpec.builder(PREFIX + "core-machine", "debian/12",
            new ResourceLimits(512, null, null, null, null, null), SystemContainerKind.UNPRIVILEGED,
            OwnerLabels.of(InstanceModel.MODEL_ID, 4723)).build();
        vm.create(plainVm);
        assertThat(configOf(daemon, plainVm.handle())).as("step 7: never written on a virtual machine")
            .doesNotContainKey("limits.kernel.core");
        Object nic = devicesOf(daemon, before.handle()).get("eth0");
        lxc.updateCeilings(containerSpec(new ResourceLimits(1024, 1.5, null, 256, null, null)));
        Map<String, Object> config = configOf(daemon, before.handle());
        assertThat(config).as("step 8: the new memory ceiling").containsEntry("limits.memory", "1024MiB")
            .as("step 8: a hard quota of one and a half cores").containsEntry("limits.cpu.allowance", "150ms/100ms")
            .as("step 8: the whole-core key is gone").doesNotContainKey("limits.cpu")
            .as("step 8: nesting untouched").containsEntry("security.nesting", "true")
            .as("step 8: the swap beside the memory, measured to apply at once").containsEntry("limits.memory.swap",
                "256MiB");
        lxc.updateCeilings(containerSpec(new ResourceLimits(1024, 1.5, null, 0, null, null)));
        assertThat(configOf(daemon, before.handle())).as("step 8: no swap at all is the daemon's false")
            .containsEntry("limits.memory.swap", "false");
        lxc.updateCeilings(containerSpec(new ResourceLimits(1024, 1.5, null, null, null, null)));
        assertThat(configOf(daemon, before.handle())).as("step 8: an undeclared swap leaves the key off, as before")
            .doesNotContainKey("limits.memory.swap");
        assertThat(devicesOf(daemon, before.handle()).get("eth0")).as("step 8: the NIC untouched").isEqualTo(nic);

        // 9. A process limit is a ceiling the in-place lane writes too (measured to apply at once), and an undeclared
        //    one leaves the key off again, so a guest stored before the setting is as it was.
        lxc.updateCeilings(containerSpec(new ResourceLimits(1024, 1.5, null, null, 1024, null)));
        assertThat(configOf(daemon, before.handle())).as("step 9: the process limit")
            .containsEntry("limits.processes", "1024");
        lxc.updateCeilings(containerSpec(new ResourceLimits(1024, 1.5, null, null, null, null)));
        assertThat(configOf(daemon, before.handle())).as("step 9: undeclared, the key is gone")
            .doesNotContainKey("limits.processes");

        // 10. Own user numbers are the daemon's isolated id map, written when the guest is defined and taken away by
        //     the converge of one that no longer declares them; the same key set on a guest by hand is not this
        //     driver's and stays (taking it away would renumber the guest's disk at its next start); a VM is refused
        //     a process limit in words.
        InstanceSpec isolated = containerSpec(new ResourceLimits(512, null, null, null, null, null),
            SystemContainerKind.ISOLATED);
        lxc.create(isolated);
        assertThat(configOf(daemon, isolated.handle())).as("step 10: own user numbers")
            .containsEntry("security.idmap.isolated", "true");
        InstanceSpec plain = containerSpec(new ResourceLimits(512, null, null, null, null, null),
            SystemContainerKind.UNPRIVILEGED);
        lxc.create(plain);
        assertThat(configOf(daemon, isolated.handle())).as("step 10: converged without them, the key is gone")
            .doesNotContainKey("security.idmap.isolated");
        configOf(daemon, plain.handle()).put("security.idmap.isolated", "true");
        lxc.create(plain);
        assertThat(configOf(daemon, plain.handle())).as("step 10: a key set by hand survives the converge")
            .containsEntry("security.idmap.isolated", "true");
        InstanceSpec machine = InstanceSpec.builder(PREFIX + "machine", "debian/12",
            new ResourceLimits(512, null, null, null, 1024, null), SystemContainerKind.UNPRIVILEGED,
            OwnerLabels.of(InstanceModel.MODEL_ID, 4722)).build();
        String refused = "";
        try {
            vm.create(machine);
        } catch (IOException refusal) {
            refused = refusal.getMessage();
        }
        assertThat(refused).as("step 10: a VM has no process limit of the daemon's")
            .contains("a process limit and a range of user numbers of its own are a system container's settings");
    }

    /**
     * A ceiling saved on a running container is on its daemon after the save, whichever lane wrote it: the panel's
     * writer, and the assistant's tool, whose command holds the app's claim until its receipt is written.
     */
    @Test
    void aSavedCeilingReachesTheRunningContainerThroughEveryLane() throws Exception {
        try (FakeIncusSocket socket = FakeIncusSocket.start()) {
            Db.run(datasource, () -> {
                int server = HostFixtures.admittedIncusHost(PREFIX + "daemon");
                Models.get(HostModel.class).find().where(HostModel.ID.eq(server))
                    .assign(HostModel.INCUS_URL, socket.url()).updateAll();
                int app = save(workload("ceilings", SYSTEM_KIND, server, limits(1024, 2.0),
                    InstanceModel.STATUS_RUNNING));
                InstanceService.Resolved resolved = new InstanceService().resolve(app);
                String handle = created(resolved);
                socket.daemon.instanceStatus = "Running";
                // What a daemon's own definition answer carries and the fake's does not: the status the sweep judges.
                socket.daemon.instances.get(handle).put("status", "Running");
                AccessContext operator = TenantConduits.operator();

                // 1. The panel's writer: its command holds no claim of the app, so the apply takes it at once.
                Panel panel = ApiConduits.adminPanel();
                PanelResource<Row> resource = Objects.requireNonNull(CmsSupport.declaredRowEntry(panel,
                    HohenheimSlugs.INSTANCES));
                Row drawn = Models.get(InstanceModel.class).findById(app);
                ResourceWrites.update(panel, resource, app, drawn, Map.of(InstanceModel.SETTINGS.getName(),
                    with(InstanceModel.settingsOf(drawn), InstanceKindFields.MEMORY_LIMIT_MB, 2048)), operator);
                settled();
                assertThat(configOf(socket.daemon, handle)).as("step 1: the panel's save is on the daemon")
                    .containsEntry("limits.memory", "2048MiB");

                // 2. The assistant's tool: its command still holds the app's claim when the write inside it commits.
                McpHttpSession admin = McpCalls.presetSession(
                    Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
                    URI.create("http://localhost:" + APP.port() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                    TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
                String code = McpCalls.code(InstanceModel.MODEL_ID, app, operator);
                McpHttpSession.Answer told = admin.call("app_system_container_set", Map.of("code", code,
                    InstanceKindFields.MEMORY_LIMIT_MB, 3072, InstanceKindFields.CPU_LIMIT, 3));
                assertThat(told.error()).as("step 2: saved: " + told.text()).isFalse();
                settled();
                assertThat(memoryOf(app)).as("step 2: stored").isEqualTo(3072);
                assertThat(configOf(socket.daemon, handle)).as("step 2: THE ASSERTION, and on the daemon")
                    .containsEntry("limits.memory", "3072MiB").containsEntry("limits.cpu", "3");
                assertThat(told.text()).as("step 2: and the answer says it applies now")
                    .contains("The running app gets this now, without a restart.").doesNotContain("next deploy");
                assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 2: nothing waits any more")
                    .doesNotContain("settings_not_live");

                // 3. The daemon refuses the change: the save stands, the app's page and its read say it is not on the
                //    running app and why, and the sweep leaves it until it is due, then brings it.
                socket.daemon.refusedInstanceEdits.add("Failed to write memory.max");
                assertThat(admin.call("app_system_container_set", Map.of("code", code,
                    InstanceKindFields.MEMORY_LIMIT_MB, 2048)).error()).as("step 3: saved").isFalse();
                settled();
                assertThat(configOf(socket.daemon, handle)).as("step 3: refused").containsEntry("limits.memory",
                    "3072MiB");
                assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 3: the read says so")
                    .contains("settings_not_live", "A saved change could not be brought to the running app.", "the server log has the details");
                assertThat(verdictOf(resource, app, operator)).as("step 3: and the page").isEqualTo("saved_change_waits");
                InstanceStatusReconciler sweep = new InstanceStatusReconciler();
                assertThat(sweep.reconcile(app).verdict()).as("step 3: the sweep finds it running")
                    .isEqualTo(InstanceStatusReconciler.Verdict.CONFIRMED);
                settled();
                assertThat(configOf(socket.daemon, handle)).as("step 3: not due yet").containsEntry("limits.memory",
                    "3072MiB");
                Duration before = Now.offset();
                try {
                    Now.setOffset(before.plus(Duration.ofMinutes(3)));
                    assertThat(sweep.reconcile(app).verdict()).as("step 3: and again, three minutes on")
                        .isEqualTo(InstanceStatusReconciler.Verdict.CONFIRMED);
                    settled();
                } finally {
                    Now.setOffset(before);
                }
                assertThat(configOf(socket.daemon, handle)).as("step 3: THE ASSERTION, tried again by the sweep")
                    .containsEntry("limits.memory", "2048MiB");
                assertThat(verdictOf(resource, app, operator)).as("step 3: nothing waits any more")
                    .isNotEqualTo("saved_change_waits");

                // 4. A ceiling the daemon holds that nobody saved: the same amount spelled by hand is no difference,
                //    a lower one is raised to the settings, and a higher one is said and never lowered by the sweep.
                configOf(socket.daemon, handle).put("limits.memory", "2GiB");
                sweep.reconcile(app);
                settled();
                assertThat(configOf(socket.daemon, handle)).as("step 4: 2GiB is 2048 MB").containsEntry(
                    "limits.memory", "2GiB");
                configOf(socket.daemon, handle).put("limits.memory", "1GiB");
                sweep.reconcile(app);
                settled();
                assertThat(configOf(socket.daemon, handle)).as("step 4: raised").containsEntry("limits.memory",
                    "2048MiB");
                configOf(socket.daemon, handle).put("limits.memory", "4GiB");
                sweep.reconcile(app);
                settled();
                assertThat(configOf(socket.daemon, handle)).as("step 4: never lowered unasked").containsEntry(
                    "limits.memory", "4GiB");
                assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 4: said")
                    .contains("The app runs with other limits than its settings say.");
                configOf(socket.daemon, handle).put("limits.memory", "2048MiB");
                configOf(socket.daemon, handle).put("limits.processes", "1024");
                sweep.reconcile(app);
                settled();
                assertThat(configOf(socket.daemon, handle)).as("step 4: one the settings do not name is not taken away")
                    .containsEntry("limits.processes", "1024");
                configOf(socket.daemon, handle).remove("limits.processes");
                sweep.reconcile(app);
                assertThat(verdictOf(resource, app, operator)).as("step 4: over once they agree")
                    .isNotEqualTo("saved_change_waits");

                // 5. Another operation holds the app: neither of two saves waits for it, and the last one saved is on
                //    the daemon once the app is let go.
                List<Object> edits = new CopyOnWriteArrayList<>();
                InstanceOperationLock.production().exclusive(app, InstanceOperationLock.Contention.REFUSE, () -> {
                    for (int memory : new int[] {2560, 2816}) {
                        Row held = Models.get(InstanceModel.class).findById(app);
                        ResourceWrites.update(panel, resource, app, held, Map.of(InstanceModel.SETTINGS.getName(),
                            with(InstanceModel.settingsOf(held), InstanceKindFields.MEMORY_LIMIT_MB, memory)), operator);
                        edits.add(configOf(socket.daemon, handle).get("limits.memory"));
                    }
                });
                settled();
                assertThat(edits).as("step 5: both saves returned while the app was held").containsExactly("2048MiB",
                    "2048MiB");
                assertThat(configOf(socket.daemon, handle)).as("step 5: THE ASSERTION, the last save is on the daemon")
                    .containsEntry("limits.memory", "2816MiB");
            });
        }
    }

    /** @return the key of the app's verdict headline, as its page shows it */
    private static String verdictOf(PanelResource<Row> resource, int app, AccessContext reader) {
        return Objects.requireNonNull(resource.health()).read(Models.get(InstanceModel.class).findById(app), reader)
            .headline().key();
    }

    // -- helpers --------------------------------------------------------------

    /** Waits until no apply a save handed to the background is under way or waiting. */
    private static void settled() {
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(20))).as("the applies end").isTrue();
    }

    /** Makes the workload on its daemon, answering its handle there. */
    private static String created(InstanceService.Resolved resolved) {
        try {
            return resolved.runtime().create(resolved.spec());
        } catch (IOException refused) {
            throw new UncheckedIOException(refused);
        }
    }

    private static Map<String, Object> limits(Integer memoryMb, Double cpus) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "fake/image");
        if (memoryMb != null) {
            settings.put("memory_limit_mb", memoryMb);
        }
        if (cpus != null) {
            settings.put("cpu_limit", cpus);
        }
        return settings;
    }

    private static Map<String, Object> with(Map<String, Object> settings, String key, Object value) {
        Map<String, Object> copy = new LinkedHashMap<>(settings);
        copy.put(key, value);
        return copy;
    }

    private static InstanceSpec containerSpec(ResourceLimits limits) {
        return containerSpec(limits, new ContainerHardening.Profile("fake", List.of()));
    }

    private static InstanceSpec containerSpec(ResourceLimits limits, ContainerHardening.Profile profile) {
        return InstanceSpec.builder(PREFIX + "inplace", "debian/12", limits, profile,
                OwnerLabels.of(InstanceModel.MODEL_ID, 4721))
            .nesting(true).build();
    }

    private int host(String name, String runtime) {
        Row row = Models.get(HostModel.class).createEmptyRow();
        row.set(HostModel.NAME, PREFIX + name);
        row.set(HostModel.RUNTIME, runtime);
        row.set(HostModel.MODE, HostModel.MODE_LOCAL);
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        row.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        Models.get(HostModel.class).save(row);
        HostFixtures.acknowledgePosture(row);
        HostPreflight.store(PREFIX + name, new HostPreflight.Report(
            List.of(new HostPreflight.Check("daemon", HostPreflight.STATUS_PASS, true, "ok")),
            Map.of(HostPreflight.MEM_TOTAL_FACT, 65536L * 1024 * 1024),
            true, Now.instant(), null));
        return row.get(HostModel.ID);
    }

    private Row workload(String name, String kind, int host, Map<String, Object> settings, String status) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, host);
        row.set(InstanceModel.STATUS, status);
        return row;
    }

    private int save(Row row) {
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        this.instances.add(id);
        return id;
    }

    /** @return the message keys the save of these settings onto the stored record was refused with, none when kept */
    private static List<String> refusalsOf(int instanceId, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        row.set(InstanceModel.SETTINGS, settings);
        List<String> keys = new ArrayList<>();
        try {
            Models.get(InstanceModel.class).save(row);
        } catch (Violations refused) {
            refused.all().forEach(violation -> keys.add(violation.message().key()));
        }
        return keys;
    }

    /** The save as the admin form performs it: the stored row plus the submitted settings. */
    private void update(int instanceId, Map<String, Object> settings) {
        write(Models.get(InstanceModel.class).findById(instanceId),
            Map.of(InstanceModel.SETTINGS.getName(), settings));
    }

    /** The admin entry's update, inside one transaction as the panel's write runs it, so the apply waits for it. */
    private static void write(Row existing, Map<String, Object> values) {
        Models.get(InstanceModel.class).getResolvedDatasource().withTransaction(transaction ->
            PartsWrites.updateRow(InstanceParts.admin(), existing, values, AccessContext.anonymous()));
    }

    private static Integer memoryOf(int instanceId) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        return row.get(InstanceModel.SETTINGS) instanceof Map<?, ?> settings
            && settings.get("memory_limit_mb") instanceof Number number
                ? number.intValue() : null;
    }

    /** @return the words under a kind's Ports section */
    private static String portsNote(InstanceKindHandler kind) {
        return kind.getSchema().getSections().stream()
            .filter(section -> HohenheimFormSections.PORTS.equals(section.id()))
            .map(section -> MicrocopyText.say(section.description())).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> devicesOf(FakeIncusTransport daemon, String handle) {
        return (Map<String, Object>) daemon.instances.get(handle).get("devices");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> configOf(FakeIncusTransport daemon, String handle) {
        return (Map<String, Object>) daemon.instances.get(handle).get("config");
    }
}
