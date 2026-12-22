package be.elevenways.hohenheim.test.docker;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.InstanceRowCleanup;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.test.network.StillNetworkMachine;
import be.elevenways.hohenheim.server.vpn.VpnWayInKind;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.docker.GatewayRole;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import java.time.Duration;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.hohenheim.server.stack.StackInstances;
import be.elevenways.hohenheim.server.stack.StackRuntime;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The container hardening baseline against a REAL daemon, asserted from the KERNEL side
 * rather than from the spec we sent.
 *
 * AIDEV-NOTE: every assertion here reads {@code /proc/1/status} and
 * {@code /sys/fs/cgroup/pids.max} INSIDE the running container, because "we put CapDrop
 * in the JSON" proves nothing about a running container -- that is exactly the theater
 * this baseline exists to remove. CapBnd is the capability BOUNDING set of pid 1: an
 * unhardened Docker container has 0xa80425fb there, a STRICT one has 0x0, and a SERVICE
 * one has 0xeb (CHOWN|DAC_OVERRIDE|FOWNER|SETGID|SETUID|KILL). Those numbers are the whole
 * test; if Docker's default set ever changes, only UNHARDENED_CAPS moves. All four
 * authorities declare SERVICE since 2026-08-03 (see {@link DockerContainerKind#HARDENING}
 * for why that is an image-shape statement and not a trust statement), so 0xeb is what
 * every running container here must show and 0xa80425fb is what none of them may.
 *
 * How to run it
 *
 * {@codezenit-dev test --class ContainerHardeningTest --no-fail-fast}
 * ONE command, and the verdict is only half of it: a {@code --class} filter disables the
 * slow-tag exclusion so this class really runs, but on a host with no daemon every method
 * ABORTS and the run is still green. The gate is the SKIP COUNT -- {@code zd_test} returns
 * it as data and the LIVE LANE REPORT names each skip and the need behind it. Eight methods
 * ran and zero skipped is the pass; anything else did not test this boundary.
 *
 * AIDEV-NOTE: the {@code -Dhohenheim.live.require=...} policy that would turn those skips
 * into FAILURES is not reachable through this lane, measured 2026-08-23. {@code zenit-dev
 * test} rejects any flag outside its own vocabulary, so a {@code -D} cannot be passed, and
 * {@code GRADLE_OPTS} is swallowed by an already-running Gradle daemon -- probed with
 * {@code GRADLE_OPTS=-Dhohenheim.live.require=docker-socket} against LiveLaneTest, whose
 * declared-need step stayed a skip instead of failing. Until zenit-dev forwards the
 * property, read the count; do not believe a green run that ran nothing.
 *
 * It runs against the LOCAL Docker socket by design -- the boundary under test is
 * {@code ContainerHardening} plus a kernel, and both are the same on any Linux, so an ssh
 * hop to a remote host would add a transport this class does not test and a host that gets
 * reinstalled. A remote daemon is a {@code DockerClient} transport concern with its own
 * live classes.
 *
 * The class stays declared non-hermetic in {@code .zenit-dev.json}: a green receipt
 * here describes a DAEMON, not a source tree, so it must never be reused across a run
 * whose host state changed. Non-hermetic means "never reuse the receipt", not "never
 * run" -- the command above is the lane, and {@code zenit-dev test --all} includes it.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class ContainerHardeningTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final Path SOCKET = Path.of(DockerClient.DEFAULT_SOCKET);
    private static final String TEST_IMAGE = TestImages.ALPINE;
    private static final String REDIS_IMAGE = "redis:7-alpine";

    /** The chown-then-drop-privileges image shape the instance tier must run out of the box. */
    private static final String POSTGRES_IMAGE = "postgres:17-alpine";

    /** CapBnd of a container created with no hardening at all -- what we must never see. */
    private static final long UNHARDENED_CAPS = 0xa80425fbL;

    /** CapBnd of {@link ContainerHardening#SERVICE}: CHOWN|DAC_OVERRIDE|FOWNER|SETGID|SETUID|KILL. */
    private static final long SERVICE_CAPS = 0xebL;

    /** A stock linuxserver.io image: s6-overlay stays root and runs syslog-ng as the image's own user. */
    private static final String STOCK_INIT_IMAGE = "lscr.io/linuxserver/syslog-ng:latest";

    /** The stock init's own line once it saw its program end. */
    private static final String PROGRAM_STOPPED = "service svc-syslog-ng successfully stopped";

    /** Log lines to read back: comfortably more than any boot here writes, so an
     * occurrence COUNT taken before a restart stays comparable after it. */
    private static final int LOG_TAIL = 500;

    /** CAP_NET_RAW (bit 13): in Docker's default set, in NO hohenheim profile. */
    private static final long NET_RAW = 1L << 13;

    /** CAP_NET_BIND_SERVICE (bit 10): in Docker's default set, declarable, in NO hohenheim profile. */
    private static final long NET_BIND_SERVICE = 1L << 10;

    /** The postgres line that means the server really came up. */
    private static final String READY_LINE = "database system is ready to accept connections";

    /** Key {@link #kernelStatusOf} files the pids cgroup cap under. */
    private static final String PIDS_MAX = "PidsMax";

    /** Key {@link #kernelStatusOf} files pid 1's core limit under, as "soft hard". */
    private static final String CORE_LIMIT = "CoreLimit";

    /**
     * Filesystem types whose mounts are never a host path, however their mount ROOT reads
     * -- Docker's masked /proc entries are tmpfs subtrees, not binds of anything on disk.
     */
    private static final Set<String> PSEUDO_FILESYSTEMS = Set.of(
        "proc", "sysfs", "tmpfs", "devpts", "mqueue", "cgroup", "cgroup2",
        "shm", "devtmpfs", "securityfs", "debugfs", "tracefs", "bpf", "fusectl",
        "configfs", "pstore", "hugetlbfs", "ramfs", "binfmt_misc", "nsfs");

    // AIDEV-NOTE: the class-wide netns override is for the paths that resolve their
    // applier through WorkloadNetworkPolicy.forHost (the site tier's deploy AND its
    // destroyFor teardown) -- without it every PRIVATE-posture step refuses on a
    // developer machine. Methods that build a runtime by hand keep their own local
    // PrivateNetns; the two coexist (the local one never touches the override).
    private static PrivateNetns classNetns;

    @BeforeAll
    static void bootRuntime() throws IOException {
        classNetns = PrivateNetns.installEnforcing();
    }

    @AfterAll
    static void tearDown() {
        PrivateNetns.uninstall(classNetns);
        classNetns = null;
    }

    /**
     * THE fifth-authority guard: all four container authorities are walked in one journey
     * and every one of them must land the baseline on a really-running container. A new
     * authority cannot skip this -- {@code DockerClient.createContainer} has no overload
     * without a profile -- but this test is what proves the four that exist do not lie.
     */
    @Test
    void everyContainerAuthorityShipsTheHardeningBaselineOnTheRunningContainer() throws IOException {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, TEST_IMAGE);
        LiveLane.requireImage(docker, REDIS_IMAGE);
        LiveLane.requireImage(docker, "nginx:alpine");
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "no private netns: the instance tier refuses to"
            + " deploy where its network policy cannot be enforced");
        int pids = ContainerHardening.pidsLimit();

        // 1. INSTANCE TIER -- declares SERVICE like the other three, because generic
        //    tenant images have the same chown-then-drop shape (see
        //    instanceTierRunsAChownThenDropPrivilegesImage for the workload proof).
        int instanceId = 999_101;
        InstanceSpec spec = new DockerContainerKind().specFor(instanceId, Map.of(
            "image", TEST_IMAGE, "command", TestImages.IDLE_UNTIL_STOPPED_LINE));
        PrivateNetns netns = new PrivateNetns();
        DockerInstanceRuntime runtime = new DockerInstanceRuntime(docker, netns.enforcingPolicy());
        String handle = runtime.create(spec);
        try {
            runtime.start(handle);
            assertKernelState(docker, handle, "step 1: instance tier", SERVICE_CAPS, pids);
        } finally {
            runtime.destroy(handle);
            netns.close();
        }

        // 2. APPLICATION RELEASE -- declares SERVICE (web-server images chown and drop
        //    privileges). Lowered onto the instance contract: the running release is a
        //    release instance, so the kernel state is asserted on the INSTANCE handle and
        //    the teardown is the verified destroyFor.
        int applicationId = application("hardening-app", Map.of(
            "image", "nginx", "tag", "alpine", "container_port", 80,
            "workdir", "/etc"));
        try {
            ApplicationReleases.Release release =
                ApplicationReleases.converge(applicationId, Map.of());
            assertThat(ApplicationReleases.ownedServing(applicationId))
                .as("step 2: the application's release went through the contract")
                .isNotNull();
            assertKernelState(docker, ControllerScope.handle(
                    ControllerScope.KIND_INSTANCE, release.instanceId()),
                "step 2: application release", SERVICE_CAPS, pids);
            DockerClient.ExecResult workingDirectory = docker.exec(ControllerScope.handle(
                ControllerScope.KIND_INSTANCE, release.instanceId()),
                List.of("readlink", "/proc/1/cwd"));
            assertThat(workingDirectory.exitCode())
                .as("step 2: the running application's cwd is observable").isZero();
            assertThat(workingDirectory.stdout().trim())
                .as("step 2: the workload starts in its declared directory without losing hardening")
                .isEqualTo("/etc");
        } finally {
            ApplicationReleases.destroyFor(applicationId);
        }

        // 3. MANAGED DATABASE -- declares SERVICE per ENGINE (the kind reads
        //    Engine.hardening(), not a tier constant); redis is the fast one to
        //    provision, and it genuinely cannot start without those capabilities.
        //    Lowered onto the instance contract, so the kernel state is asserted on the
        //    INSTANCE handle its owned engine runs under.
        DatabaseService databaseService = new DatabaseService();
        String dbName = "hardening" + System.nanoTime();
        try {
            databaseService.create(dbName, ManagedDatabase.Engine.REDIS, REDIS_IMAGE,
                "appuser", "secret123", "appdb", true);
            String engineHandle = DatabaseInstances.handleOf(
                Models.get(DatabaseModel.class).findByName(dbName).get(DatabaseModel.ID));
            assertThat(engineHandle)
                .as("step 3: the database's engine went through the contract").isNotNull();
            assertKernelState(docker, engineHandle, "step 3: managed database",
                SERVICE_CAPS, pids);
        } finally {
            try {
                databaseService.destroy(dbName, true);
            } catch (IOException ignored) {
                // best effort
            }
        }

        // 4. STACKS -- operator-authored, declares SERVICE at the tier. A
        //    service IS an owned instance, so this deploys from
        //    RECORDS through StackRuntime, exactly like the product surface does.
        StackRuntime stacks = new StackRuntime(docker, Datasources.getDefault());
        int[] stackIds = stackRecords("hhhard" + Long.toHexString(System.nanoTime()),
            Map.of("app", List.of()));
        try {
            stacks.deploy(stackIds[0], "hardening test");
            assertKernelState(docker, stackContainer(stackIds[1]),
                "step 4: stack service", SERVICE_CAPS, pids);
        } finally {
            stacks.destroy(stackIds[0], true);
        }
    }

    /**
     * Stack + service records for the hardening journeys; the returned array is
     * {@code [stackId, serviceId...]} in declaration order.
     */
    /** The application instance whose converge produces the release under test. */
    private static int application(String name, Map<String, Object> settings) {
        Row application = Models.get(InstanceModel.class).createEmptyRow();
        application.set(InstanceModel.NAME, name);
        application.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        application.set(InstanceModel.HOST_ID, HostModel.localHostId());
        application.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        Models.get(InstanceModel.class).save(application);
        return application.get(InstanceModel.ID);
    }

    private static int[] stackRecords(String stackName, Map<String, List<String>> services) {
        int[] ids = new int[services.size() + 1];
        Db.run(Datasources.getDefault(), () -> {
            StackModel stackModel = Models.get(StackModel.class);
            Row stack = stackModel.createEmptyRow();
            stack.set(StackModel.NAME, stackName);
            stack.set(StackModel.ENABLED, true);
            stack.set(StackModel.HOST_ID, HostModel.localHostId());
            stackModel.save(stack);
            ids[0] = stack.get(StackModel.ID);

            StackServiceModel serviceModel = Models.get(StackServiceModel.class);
            int index = 1;
            for (Map.Entry<String, List<String>> entry : services.entrySet()) {
                Row service = serviceModel.createEmptyRow();
                service.set(StackServiceModel.STACK_ID, ids[0]);
                service.set(StackServiceModel.NAME, entry.getKey());
                service.set(StackServiceModel.ENABLED, true);
                service.set(StackServiceModel.IMAGE, TEST_IMAGE);
                service.set(StackServiceModel.COMMAND, TestImages.IDLE_UNTIL_STOPPED);
                service.set(StackServiceModel.RESTART_POLICY, "no");
                service.set(StackServiceModel.CAPABILITIES, entry.getValue());
                serviceModel.save(service);
                ids[index++] = service.get(StackServiceModel.ID);
            }
        });
        return ids;
    }

    /** THE daemon-side container name of a stack service, through its owned instance. */
    private static String stackContainer(int serviceId) {
        Integer[] instanceId = new Integer[1];
        Db.run(Datasources.getDefault(), () -> {
            Row instance = StackInstances.owned(serviceId);
            instanceId[0] = instance == null ? null : instance.get(InstanceModel.ID);
        });
        assertThat(instanceId[0]).as("service %s owns an instance", serviceId).isNotNull();
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId[0]);
    }

    /**
     * THE workload this tier exists to run: a generic image whose root entrypoint chowns
     * its data volume and then drops to an unprivileged user, started through the real
     * instance kind. postgres:17-alpine is that shape and it is already on this machine;
     * a game-server image is the same shape.
     *
     * AIDEV-NOTE: this is the test the SERVICE widening was made for, so it must fail for
     * the RIGHT reason if the widening is reverted. Counterfactual run 2026-08-03 with
     * DockerContainerKind.HARDENING = STRICT: the container exits immediately and its own
     * log reads "chmod: /var/lib/postgresql/data: Operation not permitted" / "chmod:
     * /var/run/postgresql: Operation not permitted" / "error: failed switching to
     * 'postgres': operation not permitted". Asserting "the container is running" would
     * NOT have caught that, which is why every assertion below is either kernel state of
     * pid 1 or the container's own readiness line. The restart lap is not padding: the
     * hardening AIDEV-NOTE records that a narrower capability set boots ONCE and dies on
     * the second start, so a single-boot test would report success for a broken set.
     */
    @Test
    void instanceTierRunsAChownThenDropPrivilegesImage() throws IOException {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, POSTGRES_IMAGE);
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "no private netns: the instance tier refuses to"
            + " deploy where its network policy cannot be enforced");

        int instanceId = 999_104;
        // A named volume, as a database container's spec mounts one; the plain container kind binds folders instead.
        String volume = ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId) + "-vol-data";
        InstanceSpec spec = new DockerContainerKind().specFor(instanceId, Map.of(
            "image", "postgres", "tag", "17-alpine",
            "environment_variables", Map.of("POSTGRES_PASSWORD", "hardening-probe")))
            .withVolumes(Map.of(volume, "/var/lib/postgresql/data"));
        PrivateNetns netns = new PrivateNetns();
        DockerInstanceRuntime runtime = new DockerInstanceRuntime(docker, netns.enforcingPolicy());
        String handle = runtime.create(spec);
        try {
            // 1. It STARTS: the root entrypoint chowned a freshly created, root-owned
            //    named volume and switched user, which is exactly what STRICT forbids.
            runtime.start(handle);
            waitForLog(docker, handle, READY_LINE,
                "step 1: the chown-then-drop entrypoint completed");

            // 2. It really dropped privileges: pid 1 runs as the image's service user,
            //    not as root. A container that failed to switch would have died in 1.
            Map<String, String> kernel = kernelStatusOf(docker, handle);
            assertThat(kernel.get("Uid").split("\\s+")[0])
                .as("step 2: pid 1 dropped to the unprivileged postgres uid").isEqualTo("70");

            // 3. And it is running on the DECLARED set, not Docker's default.
            long capBnd = Long.parseLong(kernel.get("CapBnd"), 16);
            assertThat(capBnd).as("step 3: the declared SERVICE capability set")
                .isEqualTo(SERVICE_CAPS);
            assertThat(capBnd).as("step 3: never the Docker default set")
                .isNotEqualTo(UNHARDENED_CAPS);
            assertThat(capBnd & NET_RAW).as("step 3: NET_RAW is gone (no spoofing on the"
                + " shared bridge), which the Docker default grants").isEqualTo(0L);

            // 4. The floor did not move with the capability set.
            assertKernelState(docker, handle, "step 4: instance floor", SERVICE_CAPS,
                ContainerHardening.pidsLimit());

            // 5. RESTART: the narrower sets that pass step 1 die here. The log KEEPS every
            //    earlier boot's ready line (postgres logs one for its init-phase temporary
            //    server too), so the wait is for one MORE than we have -- waiting for "a"
            //    ready line would pass without the container ever coming back.
            int readyLines = logOccurrences(docker, handle, READY_LINE);
            docker.restartContainer(handle, 10);
            waitForLog(docker, handle, READY_LINE, readyLines + 1,
                "step 5: it survives a restart onto the already-chowned volume");
            // A ready line can reach Docker before the entrypoint has exec'd the service process.
            Poll.until("step 5: pid 1 completes its privilege drop after restart", Duration.ofSeconds(30), () -> {
                try {
                    return "70".equals(kernelStatusOf(docker, handle).get("Uid").split("\\s+")[0]);
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            });
            assertThat(kernelStatusOf(docker, handle).get("Uid").split("\\s+")[0])
                .as("step 5: still unprivileged after the restart").isEqualTo("70");
        } finally {
            runtime.destroy(handle);
            netns.close();
            try {
                docker.removeVolume(volume, true);
            } catch (IOException ignored) {
                // best effort: the volume only exists on a run that got past create
            }
        }
    }

    /**
     * A stock init that stays root and runs its program as another user (s6-overlay, every linuxserver.io image)
     * stops that program on SIGTERM well within its grace time, asserted from the daemon's exit code, the time the
     * stop took and the init's own log.
     *
     * AIDEV-NOTE: the negative anchor is SERVICE without KILL, measured on daystrom 2026-12-16 with this image and a
     * 30 s grace: the stop took 30.2 s and ended in a hard kill (exit 137), the init's log ending at
     * "svc-syslog-ng: stopping" with no "successfully stopped"; with KILL it took 3.3 s and exited 0.
     */
    @Test
    void aStockInitStopsItsProgramWithinItsGrace() throws IOException {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, STOCK_INIT_IMAGE);
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "no private netns: the instance tier refuses to"
            + " deploy where its network policy cannot be enforced");

        PrivateNetns netns = new PrivateNetns();
        DockerInstanceRuntime runtime = new DockerInstanceRuntime(docker, netns.enforcingPolicy());
        String handle = runtime.create(new DockerContainerKind().specFor(999_111, Map.of(
            "image", "lscr.io/linuxserver/syslog-ng", "tag", "latest",
            "environment_variables", Map.of("PUID", "911", "PGID", "911", "S6_VERBOSITY", "2"))));
        try {
            // 1. The program runs as the image's own user under a root init, on the SERVICE set, KILL among it.
            runtime.start(handle);
            waitForLog(docker, handle, "service svc-syslog-ng successfully started", "step 1: the program started");
            assertKernelState(docker, handle, "step 1: a stock init", SERVICE_CAPS, ContainerHardening.pidsLimit());
            DockerClient.ExecResult program = docker.exec(handle, List.of("sh", "-c", "for d in /proc/[0-9]*; do"
                + " [ \"$(cat \"$d/comm\" 2>/dev/null)\" = syslog-ng-main ] && awk '/^Uid:/{print $2}' \"$d/status\";"
                + " done"));
            assertThat(program.stdout().trim()).as("step 1: the program runs as uid 911, not as its root init")
                .isEqualTo("911");

            // 2. THE ASSERTION: stopped on a 30 s grace, the init signals its program, sees it end and exits by
            //    itself long before the grace would end in a hard kill.
            long began = System.nanoTime();
            runtime.stop(handle, 30);
            long tookMs = (System.nanoTime() - began) / 1_000_000;
            Map<?, ?> state = (Map<?, ?>) docker.inspectContainer(handle).get("State");
            assertThat(List.of(((Number) state.get("ExitCode")).intValue(), tookMs < 15_000))
                .as("step 2: exit 0 within 15 s of a 30 s grace (took " + tookMs + " ms)")
                .isEqualTo(List.of(0, true));
            assertThat(docker.containerLogs(handle, true, true, LOG_TAIL))
                .as("step 2: the init's own log says its program ended").contains(PROGRAM_STOPPED);
        } finally {
            runtime.destroy(handle);
            netns.close();
        }
    }

    /**
     * THE tenant-shell gate: exactly ONE host path crosses into a workspace container --
     * its own declared volume directory -- and it is read out of the container's KERNEL
     * mount table, not out of the spec we sent.
     *
     * AIDEV-NOTE: this is the assertion the product is about to depend on. Everything
     * else in this class proves what a container may NOT be created with; this proves
     * what a legitimately-created one can actually REACH, which is the question a tenant
     * with a shell in it is asking. The bind lane ({@code InstanceSpec.binds} ->
     * {@code ContainerHardening.requireVolumeRootSource}) is what WorkspaceKind deploys
     * through in production and had no live coverage at all: the daemon-side proof was a
     * container on daystrom (2026-08-23), not a test.
     *
     * AIDEV-NOTE: filesystem roots and overlay-backed host paths can also be binds; the
     * whole kernel mount set is checked, with daemon sources cross-checked against mounted destinations.
     */
    @Test
    void aWorkspaceContainerReachesItsOwnVolumeAndNoOtherHostPath() throws IOException {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, TEST_IMAGE);
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "no private netns: the instance tier refuses to"
            + " deploy where its network policy cannot be enforced");

        int instanceId = 999_107;
        int neighbourId = 999_108;
        Path volumeRoot = Files.createTempDirectory("hohenheim-volume-root");
        String savedRoot = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(
            HohenheimSettings.Storage.VOLUME_ROOT, volumeRoot.toString());
        PrivateNetns netns = new PrivateNetns();
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);
        DockerInstanceRuntime runtime = new DockerInstanceRuntime(docker,
            netns.enforcingPolicy());
        String created = null;
        try {
            // The two directories the controller owns: ours, and the neighbour instance's.
            String ourVolume = InstanceVolumes.hostPathFor(instanceId, "home");
            String neighbourVolume = InstanceVolumes.hostPathFor(neighbourId, "home");
            Files.createDirectories(Path.of(ourVolume));
            Files.createDirectories(Path.of(neighbourVolume));
            Files.writeString(Path.of(ourVolume, "marker"), "our-own-volume\n");
            Files.writeString(Path.of(neighbourVolume, "marker"), "another-tenants\n");

            // The WorkspaceKind shape: one bind of this instance's own volume directory.
            created = runtime.create(InstanceSpec.builder(handle, TEST_IMAGE,
                    ResourceLimits.none(), DockerContainerKind.HARDENING,
                    OwnerLabels.of(InstanceModel.MODEL_ID, instanceId))
                .command(TestImages.IDLE_UNTIL_STOPPED)
                .binds(Map.of(ourVolume, "/home/site"))
                .build());
            runtime.start(created);

            // 1. THE POSITIVE ANCHOR: the declared volume really is there. Without it,
            //    every containment assertion below would pass on a container that mounted
            //    nothing at all.
            DockerClient.ExecResult ours = docker.exec(created,
                List.of("cat", "/home/site/marker"));
            assertThat(ours.output().trim())
                .as("step 1: the workspace reads its own declared volume")
                .isEqualTo("our-own-volume");

            // 2. THE WHOLE host surface, from the kernel: every mount exposing a SUBTREE
            //    of a host filesystem, keyed by mount point. Docker's own three plumbing
            //    files plus our volume, and nothing else -- an extra bind fails here by
            //    name rather than needing somebody to have thought of it.
            Map<String, String> hostMounts = hostBindsOf(docker, created);
            assertThat(hostMounts.keySet())
                .as("step 2: the ONLY host paths inside a workspace container")
                .containsExactlyInAnyOrder("/home/site", "/etc/resolv.conf",
                    "/etc/hostname", "/etc/hosts");
            assertThat(hostMounts.get("/home/site"))
                .as("step 2: and the one that is not Docker plumbing is exactly the"
                    + " declared volume directory")
                .isEqualTo(ourVolume);
            String daemonRoot = String.valueOf(docker.info().get("DockerRootDir"));
            String containerId = String.valueOf(docker.inspectContainer(created).get("Id"));
            for (Map.Entry<String, String> mount : hostMounts.entrySet()) {
                if (mount.getKey().equals("/home/site")) {
                    continue;
                }
                assertThat(mount.getValue())
                    .as("step 2: %s comes from the daemon's own per-container directory",
                        mount.getKey())
                    // Kernel mount roots include the host's btrfs subvolume prefix, unlike Docker's logical path.
                    .endsWith(Path.of(daemonRoot, "containers", containerId,
                        Path.of(mount.getKey()).getFileName().toString()).toString());
            }

            // 3. The neighbour instance's volume -- a directory under the SAME volume root
            //    the hardening funnel permits binds from -- never crossed the boundary.
            assertThat(docker.exec(created, List.of("cat", neighbourVolume + "/marker"))
                    .exitCode())
                .as("step 3: another instance's volume directory is not reachable")
                .isNotEqualTo(0);
            assertThat(docker.exec(created, List.of("ls", volumeRoot.toString()))
                    .exitCode())
                .as("step 3: nor is the volume root that contains both")
                .isNotEqualTo(0);

            // 4. The Docker socket, the one bind that would be host root, is absent as a
            //    FILE and not merely refused as a spec key (step 3 of the refusal journey
            //    proves the spec half).
            assertThat(docker.exec(created,
                    List.of("test", "-e", DockerClient.DEFAULT_SOCKET)).exitCode())
                .as("step 4: no docker socket inside the container")
                .isNotEqualTo(0);

            // 5. And a container that mounts a host directory is hardened exactly like one
            //    that does not: the bind buys no capability and no privilege.
            assertKernelState(docker, created, "step 5: bind-mounting workspace",
                SERVICE_CAPS, ContainerHardening.pidsLimit());

            // 6. THE INJECTED BIND, which is what actually proved the hole on 2026-08-23:
            //    the very same spec plus ONE extra mount naming the neighbour's volume
            //    directory passed this funnel with no refusal, and only step 3's
            //    mountinfo reading caught it. It is refused at the funnel now, so a
            //    daemon never sees it -- asserted on the SPEC SHAPE the runtime emits
            //    rather than through runtime.create, whose replace path would remove the
            //    container the steps above are still asserting against.
            String injectedName = "hh-crossbind-" + System.nanoTime();
            Map<String, Object> injected = new LinkedHashMap<>();
            injected.put("Image", TEST_IMAGE);
            injected.put("Labels", OwnerLabels.of(InstanceModel.MODEL_ID, instanceId));
            injected.put("Cmd", TestImages.IDLE_UNTIL_STOPPED);
            injected.put("HostConfig", Map.of("Mounts", List.of(
                Map.of("Type", "bind", "Source", ourVolume, "Target", "/home/site"),
                Map.of("Type", "bind", "Source", neighbourVolume, "Target", "/mnt/theirs"))));
            assertThatThrownBy(() -> docker.createContainer(injectedName, injected,
                    DockerContainerKind.HARDENING))
                .as("step 6: an extra bind naming ANOTHER instance's volume directory is"
                    + " refused at the funnel, naming both instances")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("#" + instanceId)
                .hasMessageContaining("#" + neighbourId);
            assertThat(catchThrowable(() -> docker.inspectContainer(injectedName)))
                .as("step 6: STATE, not just the throw -- the daemon has no such container")
                .isInstanceOf(DockerClient.ApiException.class);
        } finally {
            if (created != null) {
                runtime.destroy(created);
            }
            netns.close();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedRoot);
            deleteTree(volumeRoot);
        }
    }

    /**
     * The refusals are a property of the FUNNEL, not of a profile: the instance tier's
     * widened profile buys a caller nothing structural. Same escapes, asserted with the
     * exact profile the instance tier now declares.
     */
    @Test
    void theInstanceProfileStillRefusesEveryStructuralEscape() throws IOException {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, TEST_IMAGE);

        ContainerHardening.Profile profile = DockerContainerKind.HARDENING;
        assertThat(profile.capabilities()).as("step 0: the instance tier declares SERVICE")
            .containsExactly("CHOWN", "DAC_OVERRIDE", "FOWNER", "SETGID", "SETUID", "KILL");

        // 1. Every key the policy owns is still refused under the widened profile.
        assertRefused(docker, profile, "hh-inst-privileged",
            Map.of("Privileged", true), "HostConfig.Privileged");
        assertRefused(docker, profile, "hh-inst-capadd",
            Map.of("CapAdd", List.of("SYS_ADMIN")), "HostConfig.CapAdd");
        assertRefused(docker, profile, "hh-inst-capdrop",
            Map.of("CapDrop", List.of()), "HostConfig.CapDrop");
        assertRefused(docker, profile, "hh-inst-secopt",
            Map.of("SecurityOpt", List.of("seccomp=unconfined")), "HostConfig.SecurityOpt");
        assertRefused(docker, profile, "hh-inst-pids",
            Map.of("PidsLimit", 0), "HostConfig.PidsLimit");
        assertRefused(docker, profile, "hh-inst-userns",
            Map.of("UsernsMode", "host"), "HostConfig.UsernsMode");
        assertRefused(docker, profile, "hh-inst-devices",
            Map.of("Devices", List.of(ContainerHardening.deviceEntry("/dev/sda"))), "HostConfig.Devices");
        assertRefused(docker, profile, "hh-inst-sysctls",
            Map.of("Sysctls", Map.of("kernel.shmmax", "1")), "HostConfig.Sysctls");
        assertRefused(docker, profile, "hh-inst-readonlypaths",
            Map.of("ReadonlyPaths", List.of()), "HostConfig.ReadonlyPaths");
        assertRefused(docker, profile, "hh-inst-maskedpaths",
            Map.of("MaskedPaths", List.of()), "HostConfig.MaskedPaths");
        assertRefused(docker, profile, "hh-inst-binds",
            Map.of("Binds", List.of("/:/host")), "HostConfig.Binds");

        // 2. Host namespaces, every one of them. Only NetworkMode is a PERMITTED key (the
        //    caller names the per-workload network with it), so it is the one that has to
        //    be caught by the VALUE check; the other four are refused by name because the
        //    key gate is an allow-list.
        assertRefused(docker, profile, "hh-inst-ns-net",
            Map.of("NetworkMode", "host"), "shares a host namespace");
        int index = 0;
        for (String key : List.of("PidMode", "IpcMode", "UTSMode", "CgroupnsMode")) {
            assertRefused(docker, profile, "hh-inst-ns" + index++,
                Map.of(key, "host"), "HostConfig." + key);
        }

        // 2b. Joining ANOTHER container's namespace, which is how a workload opts out of
        //     the per-workload network policy with a string instead of a capability.
        assertRefused(docker, profile, "hh-inst-join-net",
            Map.of("NetworkMode", "container:deadbeef"), "joins another container's namespace");
        index = 0;
        for (String key : List.of("PidMode", "IpcMode", "UTSMode", "CgroupnsMode")) {
            assertRefused(docker, profile, "hh-inst-join" + index++,
                Map.of(key, "container:deadbeef"), "HostConfig." + key);
        }

        // 2c. And the keys that used to pass this funnel verbatim because the gate named
        //     dangers instead of permissions: VolumesFrom inherits another container's
        //     mounts, Runtime picks a different OCI runtime, GroupAdd hands out the docker
        //     gid, Ulimits/OomScoreAdj/ShmSize/Tmpfs weaken host-impact bounds.
        for (Map.Entry<String, Object> smuggled : Map.<String, Object>of(
                "VolumesFrom", List.of("other"),
                "Runtime", "runc-unconfined",
                "GroupAdd", List.of("docker"),
                "Ulimits", List.of(Map.of("Name", "nproc", "Soft", 1048576, "Hard", 1048576)),
                "OomScoreAdj", -1000,
                "ShmSize", 68719476736L,
                "Tmpfs", Map.of("/scratch", "size=64g")).entrySet()) {
            assertRefused(docker, profile, "hh-inst-unlisted" + index++,
                Map.of(smuggled.getKey(), smuggled.getValue()),
                "HostConfig." + smuggled.getKey());
        }

        // 3. A host bind mount, the Docker-socket-is-root-on-the-host case.
        assertRefused(docker, profile, "hh-inst-bindmount",
            Map.of("Mounts", List.of(Map.of("Type", "bind",
                "Source", "/var/run/docker.sock", "Target", "/sock"))),
            "not an isolation boundary");

        // 4. The refusal is a property of the FUNNEL, not of the profile: the same spec
        //    is refused under STRICT, so no profile is a way around it.
        assertRefused(docker, ContainerHardening.STRICT, "hh-strict-privileged",
            Map.of("Privileged", true), "HostConfig.Privileged");

        // 5. A NON-host NetworkMode is untouched: stacks legitimately name their network.
        String allowed = "hh-escape-ok-" + System.nanoTime();
        String id = docker.createContainer(allowed, Map.of("Image", TEST_IMAGE,
            "Cmd", TestImages.IDLE_UNTIL_STOPPED, "HostConfig", Map.of("NetworkMode", "bridge")),
            profile);
        try {
            assertThat(id).as("step 5: a named network is not an escape").isNotBlank();
        } finally {
            docker.removeContainer(allowed, true);
        }
    }

    /**
     * A network's way in is given the gateway role by its network's ranges alone: none reached, the baseline and
     * nothing else; a range reached, the capability, the tunnel device and the settings beside the same baseline,
     * whatever its own settings say.
     */
    @Test
    void aWayInHoldsTheGatewayRoleOnlyWhileItsNetworkReachesARange() {
        NetworkModel networks = Models.get(NetworkModel.class);
        OwnNetworks.overrideForTest(new StillNetworkMachine());
        Row network = networks.createEmptyRow();
        network.set(NetworkModel.SERVER_ID, HostFixtures.admittedIncusHost("hhreach" + System.nanoTime()));
        network.set(NetworkModel.NAME, "hhreach" + Long.toHexString(System.nanoTime()));
        network.set(NetworkModel.SUBNET, "10.213.7.0/24");
        networks.save(network);
        int networkId = network.get(NetworkModel.ID);
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        try {
            OwnedInstances.inScopeUnchecked(VpnWayIns.SOURCE, NetworkModel.MODEL_ID, networkId, () -> {
                app.set(InstanceModel.NAME, "vpn-way-in-" + networkId);
                app.set(InstanceModel.KIND, VpnWayInKind.ID.toString());
                app.set(InstanceModel.HOST_ID, HostModel.localHostId());
                app.set(InstanceModel.SETTINGS, new LinkedHashMap<>());
                InstanceModel.saveConfiguration(app);
            });
            Map<String, Object> carrying = Map.of(VpnWayInKind.BLOCK.getName(), "10.213.7.0/24",
                VpnWayInKind.REACHES.getName(), "10.47.0.0/16");
            for (boolean reaches : new boolean[] {false, true, false}) {
                networks.find().where(NetworkModel.ID.eq(networkId)).assign(NetworkModel.VPN_REACH_RANGES,
                    reaches ? "cs1net/cs1res=10.47.0.0/16" : null).updateAll();
                InstanceSpec spec = new VpnWayInKind().specFor(app.get(InstanceModel.ID), carrying);
                Map<String, Object> body = new LinkedHashMap<>(Map.of("Image", spec.image(), "Entrypoint",
                    spec.entrypoint(), "Labels", spec.ownerLabels()));
                ContainerHardening.applyTo(body, spec.hardening(), null);
                Map<?, ?> made = (Map<?, ?>) body.get("HostConfig");
                String step = reaches ? "a range reached: " : "nothing reached: ";
                assertThat(made.get("CapDrop")).as(step + "the baseline").isEqualTo(List.of("ALL"));
                assertThat(made.get("SecurityOpt")).as(step + "the baseline").isEqualTo(List.of("no-new-privileges"));
                assertThat(made.get("CapAdd")).as(step + "the capability")
                    .isEqualTo(reaches ? List.of(GatewayRole.CAPABILITY) : null);
                assertThat(GatewayRole.heldBy(made)).as(step + "the whole role").isEqualTo(reaches);
                assertThat(made.containsKey("Devices")).as(step + "the tunnel device").isEqualTo(reaches);
                assertThat(made.containsKey("Sysctls")).as(step + "the settings").isEqualTo(reaches);
            }
        } finally {
            if (app.get(InstanceModel.ID) != null) {
                OwnedInstances.inScopeUnchecked(VpnWayIns.SOURCE, NetworkModel.MODEL_ID, networkId,
                    () -> InstanceRowCleanup.delete(app.get(InstanceModel.ID)));
            }
            HardDeletes.byId(networks, networkId);
            OwnNetworks.overrideForTest(null);
        }
    }

    @Test
    void theRoutesHelperJoinsTheNetworkOfItsOwnAppsContainerAloneWithOneCapability() {
        int app = 991;
        String own = "container:" + ControllerScope.handle(ControllerScope.KIND_INSTANCE, app);
        Map<String, Object> body = routesHelper(app, Map.of("NetworkMode", own));
        ContainerHardening.applyTo(body, ContainerHardening.NETWORK_ROUTES, null);
        Map<?, ?> made = (Map<?, ?>) body.get("HostConfig");
        assertThat(made.get("NetworkMode")).as("its app's namespace").isEqualTo(own);
        assertThat(made.get("CapDrop")).as("the baseline").isEqualTo(List.of("ALL"));
        assertThat(made.get("CapAdd")).as("NET_ADMIN alone").isEqualTo(List.of("NET_ADMIN"));
        assertThat(made.get("SecurityOpt")).as("the baseline").isEqualTo(List.of("no-new-privileges"));

        Map<String, Map<String, Object>> refused = new LinkedHashMap<>();
        refused.put("another app's container", Map.of("NetworkMode", "container:"
            + ControllerScope.handle(ControllerScope.KIND_INSTANCE, app + 1)));
        refused.put("a container by its id", Map.of("NetworkMode", "container:4f1c0b7d2e9a"));
        refused.put("the server's own network", Map.of("NetworkMode", "host"));
        refused.put("no network named", Map.of());
        refused.put("a mount beside it", Map.of("NetworkMode", own, "Mounts", List.of()));
        refused.forEach((what, host) -> assertThatThrownBy(() -> ContainerHardening.applyTo(routesHelper(app, host),
            ContainerHardening.NETWORK_ROUTES, null)).as(what).isInstanceOf(ContainerHardening.Refused.class));
        assertThatThrownBy(() -> ContainerHardening.applyTo(routesHelper(app, Map.of("NetworkMode", own)),
            ContainerHardening.STRICT, null)).as("any other profile").isInstanceOf(ContainerHardening.Refused.class);
    }

    /** A routes helper's create body for an app, its HostConfig as given. */
    private static Map<String, Object> routesHelper(int app, Map<String, Object> host) {
        return new LinkedHashMap<>(Map.of("Image", VpnWayInKind.IMAGE, "Entrypoint", List.of("/bin/sh", "-c"),
            "Cmd", List.of("true"), "Labels", OwnerLabels.of(InstanceModel.MODEL_ID, app),
            "HostConfig", new LinkedHashMap<>(host)));
    }

    /**
     * PER-SERVICE capability declaration, asserted from the KERNEL: a stack service that
     * declares one capability gets exactly that one more than its sibling, and a service
     * that reaches for an escape never reaches the daemon at all.
     *
     * AIDEV-NOTE: the sibling in the SAME stack is the negative anchor and it is
     * load-bearing. A declaration mechanism that quietly widened every service would still
     * pass a test that only looked at the declaring one, and "the whole tier got NET_RAW"
     * is precisely the failure this allow-list exists to prevent. The refusal half then
     * needs its own positive anchor, which step 1 and 2 already are: without them a policy
     * that refused EVERYTHING would look identical.
     */
    @Test
    void aStackServiceDeclaresOneCapabilityAndNeverAnEscape() throws IOException {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, TEST_IMAGE);
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "no private netns: a stack refuses to deploy"
            + " where its network policy cannot be enforced");
        int pids = ContainerHardening.pidsLimit();

        String stackName = "hhcap" + Long.toHexString(System.nanoTime());
        StackRuntime stacks = new StackRuntime(docker, Datasources.getDefault());
        // Lowercase and CAP_-prefixed on purpose: compose-shaped content spells
        // capabilities both ways and the funnel normalizes rather than refusing.
        Map<String, List<String>> declared = new LinkedHashMap<>();
        declared.put("plain", List.of());
        declared.put("raw", List.of("cap_net_raw", "net_bind_service"));
        int[] ids = stackRecords(stackName, declared);
        try {
            stacks.deploy(ids[0], "capability test");

            // 1. THE NEGATIVE ANCHOR: the undeclaring sibling is still exactly SERVICE.
            assertKernelState(docker, stackContainer(ids[1]),
                "step 1: undeclaring sibling", SERVICE_CAPS, pids);

            // 2. THE POSITIVE ANCHOR: the declaring service has SERVICE plus NET_RAW and
            //    NET_BIND_SERVICE and nothing else, read out of pid 1's bounding set inside
            //    the container.
            assertKernelState(docker, stackContainer(ids[2]),
                "step 2: declaring service", SERVICE_CAPS | NET_RAW | NET_BIND_SERVICE, pids);

            // 3. Everything the declaration may NOT move is still in place on the
            //    declaring container: drop-ALL, no-new-privileges, never privileged.
            Map<?, ?> hostConfig = hostConfigOf(docker, stackContainer(ids[2]));
            assertThat(hostConfig.get("CapDrop"))
                .as("step 3: a declaration never weakens the drop-ALL base")
                .isEqualTo(List.of("ALL"));
            assertThat(String.valueOf(hostConfig.get("SecurityOpt")))
                .as("step 3: no-new-privileges survives a declaration")
                .contains("no-new-privileges");
        } finally {
            stacks.destroy(ids[0], true);
        }

        // 4. THE REFUSAL. Every capability known as a container escape is
        //    refused BY NAME, and so is an unknown string -- an allow-list, not a
        //    deny-list, so a capability nobody thought about is refused too.
        for (String escape : List.of("SYS_ADMIN", "SYS_PTRACE", "DAC_READ_SEARCH",
                "SYS_MODULE", "NET_ADMIN", "MKNOD", "SETFCAP", "CAP_SYS_RAWIO",
                "TOTALLY_MADE_UP")) {
            String refusedStack = "hhcapno" + Long.toHexString(System.nanoTime());
            int[] refusedIds = stackRecords(refusedStack, Map.of("app", List.of(escape)));
            Throwable thrown = catchThrowable(() -> stacks.deploy(refusedIds[0], "refusal"));
            try {
                // The product lane wraps every deploy failure as IOException (it is what
                // the deployment log and the admin surface read); the CONTENT is the
                // hardening funnel's own named refusal, which is the assertion that
                // matters and the one that would notice a silently-accepted capability.
                assertThat(thrown)
                    .withFailMessage("step 4: declaring %s deployed instead of being"
                        + " refused", escape)
                    .isInstanceOf(IOException.class);
                // The words name the capability as an argument, inside the refusal every
                // deploy answers with (instance_deploy_failed), never in the diagnostics.
                Microcopy words = DeployFailure.storedWords(thrown);
                assertThat(words.key()).as("step 4: refused in a deploy's own words")
                    .isEqualTo("instance_deploy_failed");
                Microcopy reason = (Microcopy) words.args().get("reason");
                assertThat(reason.key()).as("step 4: the reason is the declared capability")
                    .isEqualTo("deploy_failed_capability");
                assertThat(String.valueOf(reason.args().get("capability")))
                    .as("step 4: the refusal names the capability")
                    .isEqualTo(ContainerHardening.normalizeCapability(escape));

                // 4b. And the daemon never got one: scoped to THIS service's own
                //     container name, never a daemon-wide count (four forks share this
                //     daemon).
                assertThat(containerExists(docker, stackContainer(refusedIds[1])))
                    .withFailMessage("step 4: a container was created for a refused"
                        + " capability declaration (%s)", escape)
                    .isFalse();
            } finally {
                // The teardown must survive a FAILING assertion: the counterfactual run
                // that proves this refusal real DOES create the container, and without
                // this it stays on the daemon for the next run to inherit (observed).
                stacks.destroy(refusedIds[0], true);
            }
        }
    }

    /**
     * An image whose program carries a FILE capability (coturn's turnserver ships with
     * {@code cap_net_bind_service+ep}) runs as a Docker container app only when the app
     * declares it, asserted from the KERNEL: it refuses to exec a binary whose effective
     * file capabilities are not all in the bounding set.
     *
     * AIDEV-NOTE: the undeclaring app is the negative anchor and the defect this row exists
     * for. NET_BIND_SERVICE used to be refused as "grants nothing" (Docker sets
     * ip_unprivileged_port_start=0), true for a bind and false for an exec: such an image
     * could not start at all. The image is synthesized with the xattr in its layer
     * ({@link TestImages#loadFileCapability}); every applet of its busybox carries it, so the
     * shell that starts pid 1 is the binary under test.
     */
    @Test
    void aFileCapabilityImageRunsOnlyWithItsDeclaredCapability() throws IOException {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, TEST_IMAGE);
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "no private netns: the instance tier refuses to"
            + " deploy where its network policy cannot be enforced");

        String tag = "hohenheim-test-filecap:" + Long.toHexString(System.nanoTime());
        TestImages.loadFileCapability(docker, tag, TestImages.IDLE_UNTIL_STOPPED_SCRIPT);
        PrivateNetns netns = new PrivateNetns();
        DockerInstanceRuntime runtime = new DockerInstanceRuntime(docker, netns.enforcingPolicy());
        String undeclared = runtime.create(new DockerContainerKind().specFor(999_109, Map.of("image", tag)));
        String declared = null;
        try {
            // 1. THE NEGATIVE ANCHOR: undeclared, the kernel refuses the exec of pid 1: the
            //    start itself answers, runc's init exits 255 at once and the container's own
            //    log says why (measured against Docker 29: State.Error stays empty).
            Throwable startFailed = catchThrowable(() -> runtime.start(undeclared));
            waitForExit(docker, undeclared);
            Map<?, ?> state = (Map<?, ?>) docker.inspectContainer(undeclared).get("State");
            assertThat(List.of(state.get("Running"), ((Number) state.get("ExitCode")).intValue()))
                .withFailMessage("step 1: a file-capability binary ran without its capability"
                    + " in the bounding set: %s (start: %s)", state, startFailed)
                .isEqualTo(List.of(Boolean.FALSE, 255));
            assertThat(BlastString.lower(docker.containerLogs(undeclared, true, true, LOG_TAIL)))
                .as("step 1: the exec was refused for the capability, not for anything else")
                .contains("exec /bin/sh: operation not permitted");

            // 2. THE POSITIVE ANCHOR: the app declaring NET_BIND_SERVICE starts, and pid 1's
            //    bounding set is SERVICE plus exactly that one.
            declared = runtime.create(new DockerContainerKind().specFor(999_110, Map.of("image", tag,
                DockerContainerKind.CAPABILITIES.getName(), List.of("NET_BIND_SERVICE"))));
            runtime.start(declared);
            assertKernelState(docker, declared, "step 2: declaring app",
                SERVICE_CAPS | NET_BIND_SERVICE, ContainerHardening.pidsLimit());
        } finally {
            runtime.destroy(undeclared);
            if (declared != null) {
                runtime.destroy(declared);
            }
            netns.close();
            try {
                docker.removeImage(tag, true);
            } catch (IOException ignored) {
                // best effort: the image only exists on a run that got past the load
            }
        }
    }

    /** Enumerates kernel-visible host mounts and cross-checks the sources of declared bind destinations. */
    private static Map<String, String> hostBindsOf(DockerClient docker, String container)
            throws IOException {
        DockerClient.ExecResult result = docker.exec(container,
            List.of("cat", "/proc/self/mountinfo"));
        assertThat(result.exitCode())
            .withFailMessage("could not read the mount table inside %s: %s",
                container, result.output())
            .isEqualTo(0);
        Map<String, String> binds = new LinkedHashMap<>();
        Set<String> mounted = new java.util.HashSet<>();
        for (String line : result.output().split("\\R")) {
            int separator = line.indexOf(" - ");
            if (separator < 0) {
                continue;
            }
            String[] head = line.substring(0, separator).trim().split("\\s+");
            String[] tail = line.substring(separator + 3).trim().split("\\s+");
            if (head.length < 5 || tail.length < 1) {
                continue;
            }
            String mountRoot = head[3];
            String mountPoint = head[4];
            String type = tail[0];
            mounted.add(mountPoint);
            if (mountPoint.equals("/") || PSEUDO_FILESYSTEMS.contains(type)) {
                continue;
            }
            binds.put(mountPoint, mountRoot);
        }
        // Overlay/btrfs host binds can expose a filesystem root; the kernel still proves the destination exists.
        Object declared = docker.inspectContainer(container).get("Mounts");
        if (declared instanceof List<?> mounts) {
            for (Object value : mounts) {
                if (!(value instanceof Map<?, ?> mount) || !"bind".equals(mount.get("Type"))) continue;
                String destination = String.valueOf(mount.get("Destination"));
                assertThat(mounted).as("the daemon's bind is actually mounted in the container").contains(destination);
                binds.put(destination, String.valueOf(mount.get("Source")));
            }
        }
        return binds;
    }

    /** Remove a directory tree; the temporary volume root this class mints is all it sees. */
    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    /** Whether ONE named container exists on the daemon right now. */
    private static boolean containerExists(DockerClient docker, String name) throws IOException {
        try {
            return docker.inspectContainer(name) != null;
        } catch (IOException absent) {
            return false;
        }
    }

    /**
     * The pids cap is EXERCISED, not merely present: a container that tries to fork far
     * past its limit is stopped by the kernel, and the failure is visible in its own log.
     */
    @Test
    void pidsLimitStopsAForkStormInsideTheContainer() throws IOException {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, TEST_IMAGE);

        Integer original = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Security.CONTAINER_PIDS_LIMIT);
        String name = "hh-forkstorm-" + System.nanoTime();
        try {
            // 1. A deliberately tiny cap, so the storm is bounded and fast.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.CONTAINER_PIDS_LIMIT, 24);
            assertThat(ContainerHardening.pidsLimit())
                .as("step 1: the setting reaches the policy").isEqualTo(24);

            // 2. Fork 200 children from a container capped at 24 processes.
            docker.createContainer(name, Map.of("Image", TEST_IMAGE, "Cmd", List.of("sh", "-c",
                "i=0; while [ $i -lt 200 ]; do sleep 30 & i=$((i+1)); done; echo NEVER_REACHED")),
                ContainerHardening.STRICT);
            docker.startContainer(name);
            waitForExit(docker, name);

            // 3. The kernel refused the forks; the container never reached its target.
            String logs = docker.containerLogs(name, true, true, 50);
            assertThat(logs).as("step 3: the fork storm is refused by the kernel")
                .contains("can't fork");
            assertThat(logs).as("step 3: the loop never completed").doesNotContain("NEVER_REACHED");

            // 4. And the cap the daemon actually holds is the configured one, beside the STRICT profile's core limit.
            Map<?, ?> hostConfig = hostConfigOf(docker, name);
            assertThat(((Number) hostConfig.get("PidsLimit")).longValue())
                .as("step 4: the daemon holds the configured cap")
                .isEqualTo(24L);
            assertNoCoreFiles(hostConfig, "step 4: STRICT profile");
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.CONTAINER_PIDS_LIMIT,
                original != null ? original : HohenheimSettings.Security.CONTAINER_PIDS_LIMIT.getDefaultValue());
            try {
                docker.removeContainer(name, true);
            } catch (IOException ignored) {
                // best effort cleanup
            }
        }
    }

    // -- helpers --------------------------------------------------------------

    /**
     * Assert the baseline from inside the RUNNING container plus the daemon's own record
     * of it.
     *
     * @param expectedCaps the capability bounding set pid 1 must have, as a bitmask
     */
    private static void assertKernelState(DockerClient docker, String container, String step,
                                          long expectedCaps, int expectedPids) throws IOException {
        Map<String, String> kernel = kernelStatusOf(docker, container);
        String pidsMax = kernel.get(PIDS_MAX);

        long capBnd = Long.parseLong(kernel.get("CapBnd"), 16);
        assertThat(capBnd).as(step + ": capability bounding set of pid 1").isEqualTo(expectedCaps);
        assertThat(capBnd).as(step + ": never the Docker default set").isNotEqualTo(UNHARDENED_CAPS);
        assertThat(kernel.get("NoNewPrivs")).as(step + ": no_new_privs is set on pid 1")
            .isEqualTo("1");
        assertThat(pidsMax).as(step + ": the pids cgroup really carries the cap")
            .isEqualTo(String.valueOf(expectedPids));
        assertThat(kernel.get(CORE_LIMIT)).as(step + ": pid 1 may write no core file, soft and hard")
            .isEqualTo("0 0");
        DockerClient.ExecResult raise = docker.exec(container, List.of("sh", "-c", "ulimit -c unlimited"));
        assertThat(raise.exitCode()).as(step + ": a process inside cannot raise its core limit back")
            .isNotZero();

        Map<?, ?> hostConfig = hostConfigOf(docker, container);
        assertThat(hostConfig.get("CapDrop")).as(step + ": the daemon dropped ALL")
            .isEqualTo(List.of("ALL"));
        assertThat(String.valueOf(hostConfig.get("SecurityOpt")))
            .as(step + ": the daemon holds no-new-privileges").contains("no-new-privileges");
        assertThat(hostConfig.get("Privileged")).as(step + ": never privileged")
            .isEqualTo(Boolean.FALSE);
        assertNoCoreFiles(hostConfig, step);
    }

    /** The daemon's own record of the stamped core limit: one entry, nothing writable. */
    private static void assertNoCoreFiles(Map<?, ?> hostConfig, String step) {
        Object ulimits = hostConfig.get("Ulimits");
        assertThat(ulimits).as(step + ": the daemon holds the stamped limits").isInstanceOf(List.class);
        assertThat((List<?>) ulimits).as(step + ": the daemon holds exactly the core limit").hasSize(1);
        Map<?, ?> core = (Map<?, ?>) ((List<?>) ulimits).get(0);
        assertThat(core.get("Name")).as(step + ": the limit is the core limit").isEqualTo("core");
        assertThat(((Number) core.get("Soft")).longValue()).as(step + ": soft core limit").isZero();
        assertThat(((Number) core.get("Hard")).longValue()).as(step + ": hard core limit").isZero();
    }

    /**
     * Read pid 1's {@code /proc/1/status}, its core limit and the pids cgroup cap from INSIDE the container, keyed by
     * status field name, with the core limit as "soft hard" under {@link #CORE_LIMIT} and the cgroup value under
     * {@link #PIDS_MAX}.
     */
    private static Map<String, String> kernelStatusOf(DockerClient docker, String container)
            throws IOException {
        DockerClient.ExecResult result = docker.exec(container, List.of("sh", "-c",
            "grep -E '^(Uid|CapBnd|NoNewPrivs):' /proc/1/status;"
                + " sed -n 's/^Max core file size  *\\([^ ]*\\)  *\\([^ ]*\\).*/" + CORE_LIMIT + ": \\1 \\2/p'"
                + " /proc/1/limits; cat /sys/fs/cgroup/pids.max"));
        assertThat(result.exitCode())
            .withFailMessage("the kernel probe failed inside %s: exit=%d stdout=%s stderr=%s",
                container, result.exitCode(), result.stdout(), result.stderr())
            .isEqualTo(0);
        Map<String, String> kernel = new LinkedHashMap<>();
        for (String line : result.output().split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.contains(":")) {
                String[] parts = trimmed.split("[:\\s]+", 2);
                kernel.put(parts[0], parts.length > 1 ? parts[1].trim() : "");
            } else {
                kernel.put(PIDS_MAX, trimmed);   // the cgroup file's single value line
            }
        }
        // The probe is `grep ...; cat ...`, so the exit code above is only cat's: a
        // /proc/1/status missing the grepped fields would still exit 0 and the caller
        // would then die on a NumberFormatException instead of a named failure.
        assertThat(kernel)
            .withFailMessage("the kernel probe inside %s answered incompletely:"
                + " stdout=%s stderr=%s", container, result.stdout(), result.stderr())
            .containsKeys("CapBnd", "NoNewPrivs", CORE_LIMIT, PIDS_MAX);
        return kernel;
    }

    private static void waitForLog(DockerClient docker, String container, String needle,
                                   String step) throws IOException {
        waitForLog(docker, container, needle, 1, step);
    }

    /** How often the container's log carries {@code needle} right now. */
    private static int logOccurrences(DockerClient docker, String container, String needle)
            throws IOException {
        return BlastString.countOccurrences(docker.containerLogs(container, true, true, LOG_TAIL), needle);
    }

    /**
     * Wait until the container's own log carries {@code needle} at least {@code times},
     * failing with the FULL log the moment the container exits -- that log is the whole
     * point on a hardening regression, and the OCCURRENCE COUNT is what makes a wait after
     * a restart mean anything (the log keeps the previous boot's lines).
     */
    private static void waitForLog(DockerClient docker, String container, String needle,
                                   int times, String step) throws IOException {
        boolean logged = Boolean.TRUE.equals(Poll.latest(step + ": \"" + needle + "\" logged " + times
            + " time(s)", Duration.ofSeconds(60), Duration.ofMillis(500), () -> {
                try {
                    String logs = docker.containerLogs(container, true, true, LOG_TAIL);
                    if (BlastString.countOccurrences(logs, needle) >= times) {
                        return true;
                    }
                    Object state = docker.inspectContainer(container).get("State");
                    if (state instanceof Map<?, ?> map && !Boolean.TRUE.equals(map.get("Running"))) {
                        throw new AssertionError(step + ": the container EXITED before logging \""
                            + needle + "\" " + times + " time(s). Its own log says:\n" + logs);
                    }
                    return false;
                } catch (IOException unreadable) {
                    throw new UncheckedIOException(unreadable);
                }
            }, Boolean::booleanValue));
        if (!logged) {
            throw new AssertionError(step + ": never logged \"" + needle + "\" " + times
                + " time(s) within 60s:\n"
                + docker.containerLogs(container, true, true, LOG_TAIL));
        }
    }

    private static void assertRefused(DockerClient docker, ContainerHardening.Profile profile,
                                      String prefix, Map<String, Object> hostConfig,
                                      String expected) throws IOException {
        String name = prefix + "-" + System.nanoTime();
        Map<String, Object> spec = Map.of("Image", TEST_IMAGE, "Cmd", TestImages.IDLE_UNTIL_STOPPED,
            "HostConfig", hostConfig);
        // AIDEV-NOTE: the create is INSIDE the try, and that is the whole point of the
        // finally below. It used to sit outside it, so the one run that matters -- a
        // weakened funnel, where createContainer SUCCEEDS and the first assertion fails --
        // left its container on the daemon with nothing to remove it. Measured while
        // falsifying this guard on 2026-08-23: `hh-inst-privileged-<nanos>` survived the
        // run. A cleanup that only runs when there is nothing to clean up is not one.
        try {
            assertThatThrownBy(() -> docker.createContainer(name, spec, profile))
                .as("the escape is refused, naming what was refused")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("REFUSED")
                .hasMessageContaining(expected);
            assertThatThrownBy(() -> docker.inspectContainer(name))
                .as("nothing reached the daemon")
                .isInstanceOf(DockerClient.ApiException.class);
        } finally {
            // A FAILING run means a container really was created; do not leave it behind
            // for the next run to trip over.
            try {
                docker.removeContainer(name, true);
            } catch (IOException ignored) {
                // the passing path has nothing to remove
            }
        }
    }

    private static Map<?, ?> hostConfigOf(DockerClient docker, String container) throws IOException {
        return (Map<?, ?>) docker.inspectContainer(container).get("HostConfig");
    }

    private static void waitForExit(DockerClient docker, String container) {
        Poll.until("container " + container + " exiting", Duration.ofSeconds(15),
            Duration.ofMillis(250), () -> {
                try {
                    return docker.inspectContainer(container).get("State") instanceof Map<?, ?> map
                        && !Boolean.TRUE.equals(map.get("Running"));
                } catch (IOException inspectFailed) {
                    throw new IllegalStateException("inspecting " + container + " failed",
                        inspectFailed);
                }
            });
    }
}
