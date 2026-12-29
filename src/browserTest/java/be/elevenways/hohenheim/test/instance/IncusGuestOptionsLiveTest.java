package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.cms.InstanceParts;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.server.panel.PartsWrites;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Proxmox container's settings carried over to a system container on the REAL remote Incus daemon: on the local
 * network with a fixed MAC, Docker running inside, given more memory and cores while it runs without a restart, and
 * restarted by Hohenheim when nesting or its MAC address change, a FUSE filesystem mounting in it with no setting;
 * and a guest's swap, start order and a VM's TPM.
 *
 * AIDEV-NOTE: the LAN half needs the host's uplink to pass a second MAC (see IncusLanGuestLiveTest); the guest's
 * DHCP lease is what apt and Docker Hub are reached through, so a guest without one skips by name. The MAC is a
 * locally administered one ({@code 02:} first octet), never a real vendor's address on the LAN.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class IncusGuestOptionsLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    // Unique across live classes: the product's authorized_keys comment is hohenheim-<name>.
    private static final String HOST = "live-incus-guest-options";

    /** The daemon host's uplink, read from the host: physical, unmanaged, up. */
    private static String uplink;

    private static final String FIRST_MAC = "02:70:78:61:00:01";
    private static final String SECOND_MAC = "02:70:78:61:00:02";

    private static final Duration POLL_INTERVAL = Duration.ofMillis(2000);
    private static final Pattern PID = Pattern.compile("\"pid\":\\s*(\\d+)");

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
        uplink = remote.uplink();
        datasource = APP.database();
        Db.run(datasource, () -> {
            remote.enrollThroughProduct(HOST, "hohenheim-live-guest-options");
        });
    }

    @AfterAll
    static void tearDown() {
        if (remote == null) {
            return;
        }
        System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
        System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        System.out.println("=== cleanup: trust -> " + remote.releaseTrustEntries());
    }

    @Test
    void aProxmoxContainersSettingsRunOnIncusAndChangeWhileItRuns() {
        Db.run(datasource, () -> {
            Row host = Models.get(HostModel.class).findByName(HOST);
            host.set(HostModel.LAN_PARENT, uplink);
            Models.get(HostModel.class).save(host);
            HostPreflight.runAndStore(HOST);
            InstanceService service = new InstanceService();
            int id = containerRecord(host.get(HostModel.ID));
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            try {
                // 1. Created on the local network with a fixed MAC and nesting on: the daemon holds exactly the keys
                //    Hohenheim manages for them, and eth0 is a macvlan NIC on the parent carrying that address.
                service.deploy(id);
                assertThat(host("incus", "config", "get", handle, "security.nesting")).as("step 1: nesting")
                    .isEqualTo("true");
                assertThat(host("incus", "config", "get", handle, "limits.memory")).as("step 1: memory")
                    .isEqualTo("512MiB");
                assertThat(host("incus", "config", "get", handle, "limits.cpu")).as("step 1: cores").isEqualTo("1");
                assertThat(host("incus", "config", "device", "get", handle, "eth0", "nictype"))
                    .as("step 1: macvlan").isEqualTo("macvlan");
                assertThat(host("incus", "config", "device", "get", handle, "eth0", "parent"))
                    .as("step 1: on the uplink").isEqualTo(uplink);
                assertThat(host("incus", "config", "device", "get", handle, "eth0", "hwaddr"))
                    .as("step 1: the fixed address").isEqualTo(FIRST_MAC);
                Poll.until("eth0 up in " + handle, Duration.ofSeconds(60), POLL_INTERVAL,
                    () -> execQuietly(handle, "ip -br link show eth0").contains(FIRST_MAC));
                boolean leased = poll(handle, "ip -4 -o addr show eth0", "inet 10.47.", Duration.ofSeconds(90));
                LiveLane.require(LiveLane.Need.INCUS_HOST, leased, "the LAN guest (MAC " + FIRST_MAC + " on "
                    + uplink + ") took no DHCP lease within 90s, so it cannot reach apt or Docker Hub");

                // 2. /dev/fuse is there already, and Docker installed inside runs a container; a FUSE filesystem
                //    mounts and serves a file with no setting (the Proxmox FUSE feature is every guest's here).
                assertThat(exec(handle, "ls -l /dev/fuse")).as("step 2: /dev/fuse").contains("10, 229");
                String installed = remote.hostCommand(300, "incus", "exec", handle, "--", "sh", "-c",
                    "'DEBIAN_FRONTEND=noninteractive apt-get update -qq && DEBIAN_FRONTEND=noninteractive"
                        + " apt-get install -y -qq docker.io fuse-overlayfs >/dev/null 2>&1; echo apt=$?'");
                assertThat(installed).as("step 2: docker and fuse-overlayfs installed").contains("apt=0");
                String hello = remote.hostCommand(180, "incus", "exec", handle, "--", "docker", "run", "--rm",
                    "hello-world");
                System.out.println("=== docker run hello-world in " + handle + ":\n" + hello);
                assertThat(hello).as("step 2: a container ran inside").contains("Hello from Docker!");
                assertThat(fuseRead(handle, "nested")).as("step 2: a FUSE mount read through, nesting on")
                    .contains("fuse.fuse-overlayfs").contains("through-fuse-nested");

                // 3. More memory and cores while it runs, saved as the form saves: applied in place, the same
                //    process (its pid) and the same Docker daemon inside, the new ceilings in its cgroup.
                String pid = pidOf(handle);
                String dockerd = exec(handle, "pidof dockerd");
                save(id, Map.of("memory_limit_mb", 768, "cpu_limit", 2.0));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(60))).as("step 3: applied").isTrue();
                assertThat(host("incus", "config", "get", handle, "limits.memory")).as("step 3: memory")
                    .isEqualTo("768MiB");
                assertThat(host("incus", "config", "get", handle, "limits.cpu")).as("step 3: cores").isEqualTo("2");
                assertThat(exec(handle, "cat /sys/fs/cgroup/memory.max")).as("step 3: the guest's cgroup")
                    .isEqualTo(String.valueOf(768L * 1024 * 1024));
                assertThat(exec(handle, "nproc")).as("step 3: two cores inside").isEqualTo("2");
                assertThat(pidOf(handle)).as("step 3: not restarted").isEqualTo(pid);
                assertThat(exec(handle, "pidof dockerd")).as("step 3: Docker kept running").isEqualTo(dockerd);

                // 4. Nesting off and another MAC on the running guest: Hohenheim restarts it, and it comes back with
                //    neither key nor the old address, its eth0 up with the new one.
                save(id, Map.of("nesting", false, GuestMacAddress.SETTING, SECOND_MAC));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(120))).as("step 4: applied")
                    .isTrue();
                assertThat(host("incus", "config", "get", handle, "security.nesting")).as("step 4: nesting off")
                    .isEmpty();
                assertThat(host("incus", "config", "device", "get", handle, "eth0", "hwaddr"))
                    .as("step 4: the new address").isEqualTo(SECOND_MAC);
                assertThat(pidOf(handle)).as("step 4: restarted").isNotEqualTo(pid);
                assertThat(fuseRead(handle, "plain")).as("step 4: a FUSE mount read through, nesting off")
                    .contains("fuse.fuse-overlayfs").contains("through-fuse-plain");
                assertThat(String.valueOf((Object) Models.get(InstanceModel.class).findById(id)
                    .get(InstanceModel.STATUS))).as("step 4: running again").isEqualTo(InstanceModel.STATUS_RUNNING);
                Poll.until("eth0 up with " + SECOND_MAC, Duration.ofSeconds(60), POLL_INTERVAL,
                    () -> execQuietly(handle, "ip -br link show eth0").matches("(?s).*UP.*" + SECOND_MAC + ".*"));

                // 5. The address cleared: the guest keeps the address it has, pinned on eth0 because it is read back
                //    before every rewrite, and a converge after keeps it too.
                save(id, Map.of(GuestMacAddress.SETTING, ""));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(120))).as("step 5: applied")
                    .isTrue();
                assertThat(host("incus", "config", "device", "get", handle, "eth0", "hwaddr"))
                    .as("step 5: the address kept").isEqualTo(SECOND_MAC);
                service.deploy(id);
                assertThat(host("incus", "config", "device", "get", handle, "eth0", "hwaddr"))
                    .as("step 5: a converge keeps it").isEqualTo(SECOND_MAC);
                System.out.println("=== " + handle + " kept " + SECOND_MAC + " with the setting cleared");

                // 6. Destroy removes the guest.
                service.destroy(id);
                assertThat(remote.query("/1.0/instances")).as("step 6: the guest is gone").doesNotContain(handle);
            } catch (IOException e) {
                throw new RuntimeException(e);
            } finally {
                remote.forceDelete(handle);
            }
        });
    }

    /**
     * A Proxmox guest's swap, start order and TPM on the real daemon: the swap reaches the container's cgroup and
     * changes in place, a server whose app has an order leaves its guests' start to Hohenheim, which brings back a
     * guest its server stopped whatever its crash policy, and a VM's TPM is a TPM 2.0 inside the guest that a save
     * takes away by a restart.
     */
    @Test
    void aProxmoxGuestsSwapStartOrderAndTpmHoldOnIncus() {
        Db.run(datasource, () -> {
            Row host = Models.get(HostModel.class).findByName(HOST);
            HostPreflight.runAndStore(HOST);
            InstanceService service = new InstanceService();
            Map<String, Object> boxSettings = new LinkedHashMap<>(Map.of("image", "alpine/3.22",
                "memory_limit_mb", 128, InstanceKindFields.SWAP_LIMIT_MB, 64, StartOrder.ORDER, 1, StartOrder.WAIT, 5));
            int box = record("start-order-live", "hohenheim:system_container", host.get(HostModel.ID), boxSettings);
            String boxHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, box);
            int vm = -1;
            String vmHandle = null;
            try {
                // 1. Created with 64 MB of swap and a start order: the daemon holds the swap beside the memory, the
                //    guest's cgroup may swap exactly that, and the daemon leaves the guest's start to Hohenheim.
                service.deploy(box);
                assertThat(host("incus", "config", "get", boxHandle, "limits.memory.swap")).as("step 1: the swap")
                    .isEqualTo("64MiB");
                assertThat(exec(boxHandle, "cat /sys/fs/cgroup/memory.swap.max")).as("step 1: in its cgroup")
                    .isEqualTo(String.valueOf(64L * 1024 * 1024));
                assertThat(host("incus", "config", "get", boxHandle, "boot.autostart"))
                    .as("step 1: the daemon leaves its start to Hohenheim").isEqualTo("false");
                assertThat(exec(boxHandle, "cat /proc/1/limits")).as("step 1: a crash inside leaves no core file")
                    .containsPattern("Max core file size\\s+0\\s+0\\s");

                // 2. No swap at all, saved as the form saves it while it runs: applied in place, the same process.
                String pid = pidOf(boxHandle);
                save(box, Map.of(InstanceKindFields.SWAP_LIMIT_MB, 0));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(60))).as("step 2: applied").isTrue();
                assertThat(host("incus", "config", "get", boxHandle, "limits.memory.swap")).as("step 2: none")
                    .isEqualTo("false");
                assertThat(exec(boxHandle, "cat /sys/fs/cgroup/memory.swap.max")).as("step 2: in its cgroup")
                    .isEqualTo("0");
                assertThat(pidOf(boxHandle)).as("step 2: not restarted").isEqualTo(pid);

                // 3. Its server went down with it running (the daemon's own record of that, as a clean host shutdown
                //    leaves it with boot.autostart false: stopped, last_state RUNNING). Crash policy none, and still
                //    the sweep brings it back, as the daemon would have.
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(box))
                    .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_NONE).updateAll();
                host("incus", "stop", "--force", boxHandle);
                host("incus", "config", "set", boxHandle, "volatile.last_state.power=RUNNING");
                assertThat(new InstanceStatusReconciler().reconcile(box).verdict())
                    .as("step 3: due in its server's start order, corrected at its turn")
                    .isEqualTo(InstanceStatusReconciler.Verdict.DUE);
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(120))).as("step 3: started")
                    .isTrue();
                assertThat(String.valueOf((Object) Models.get(InstanceModel.class).findById(box)
                    .get(InstanceModel.STATUS))).as("step 3: running again").isEqualTo(InstanceModel.STATUS_RUNNING);
                assertThat(remote.query("/1.0/instances/" + boxHandle + "/state")).as("step 3: on the daemon too")
                    .contains("\"Running\"");

                // 4. Its order saved away, the last on the server: the daemon starts its guests itself again.
                save(box, Collections.singletonMap(StartOrder.ORDER, null));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(60))).as("step 4: applied").isTrue();
                assertThat(host("incus", "config", "get", boxHandle, "boot.autostart"))
                    .as("step 4: the daemon's own start").isEmpty();

                // 5. A VM with a TPM: the daemon holds the device, and the guest sees a TPM 2.0.
                vm = record("tpm-live", "hohenheim:vm", host.get(HostModel.ID), new LinkedHashMap<>(Map.of(
                    "image", "debian/12", "memory_limit_mb", 512, "cpu_limit", 1.0, "tpm", true)));
                vmHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, vm);
                service.deploy(vm);
                assertThat(host("incus", "config", "device", "get", vmHandle, "hohtpm", "type"))
                    .as("step 5: the TPM device").isEqualTo("tpm");
                String guest = vmHandle;
                Poll.until("the guest agent of " + guest, Duration.ofSeconds(120), POLL_INTERVAL,
                    () -> execOk(guest));
                assertThat(exec(vmHandle, "cat /sys/class/tpm/tpm0/tpm_version_major")).as("step 5: a TPM 2.0")
                    .isEqualTo("2");
                System.out.println("=== " + vmHandle + " /dev: " + exec(vmHandle, "ls -l /dev/tpm0 /dev/tpmrm0"));

                // 6. The TPM turned off while it runs: Hohenheim restarts it, and it comes back without the device.
                save(vm, Map.of("tpm", false));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(180))).as("step 6: applied")
                    .isTrue();
                assertThat(host("incus", "config", "device", "list", vmHandle)).as("step 6: no TPM device")
                    .doesNotContain("hohtpm");
                assertThat(String.valueOf((Object) Models.get(InstanceModel.class).findById(vm)
                    .get(InstanceModel.STATUS))).as("step 6: running again").isEqualTo(InstanceModel.STATUS_RUNNING);
                String beforeStart = pidOf(vmHandle);
                assertThat(Long.parseLong(beforeStart)).as("step 6: the daemon identifies a VM process").isPositive();
                Row runningVm = Models.get(InstanceModel.class).findById(vm);
                assertThat(OperationPipeline.invoke(OperationRequest.of(InstanceOperations.START,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                    .subjects(List.of(runningVm))).value())
                    .as("step 6: confirmed VM power is already on")
                    .isEqualTo(new InstanceOperations.PowerResult(InstanceModel.STATUS_RUNNING, null, true));
                assertThat(pidOf(vmHandle)).as("step 6: the same VM keeps running").isEqualTo(beforeStart);

                // 6b. A VM still running beside a failed operation, as on nightstrom. The real Incus
                //     definition must identify its owner and power without treating power as readiness.
                InstanceModel.withStoppage(Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(vm))
                        .assign(InstanceModel.STATUS, InstanceModel.STATUS_ERROR),
                        HohenheimActivityAction.WORKLOAD_NEVER_READY, null).bypassBehaviours().updateAll();
                assertThat(new InstanceStatusReconciler().reconcile(vm).verdict())
                    .as("step 6b: observed only").isEqualTo(InstanceStatusReconciler.Verdict.OBSERVED);
                Row observed = Models.get(InstanceModel.class).findById(vm);
                assertThat(InstanceStatusReconciler.runningAfterError(observed)).as("step 6b: VM running").isTrue();
                assertThat(InstanceModel.stoppageCauseOf(observed)).as("step 6b: readiness still failed")
                    .isEqualTo(HohenheimActivityAction.WORKLOAD_NEVER_READY);
                // A person's Start is never refused for Hohenheim's doubt: it runs and the record reads running.
                assertThat(OperationPipeline.invoke(OperationRequest.of(InstanceOperations.START,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                    .subjects(List.of(observed))).value().status())
                    .as("step 6b: the start ran").isEqualTo(InstanceModel.STATUS_RUNNING);
                assertThat((String) Models.get(InstanceModel.class).findById(vm).get(InstanceModel.STATUS))
                    .as("step 6b: the error record reads running").isEqualTo(InstanceModel.STATUS_RUNNING);

                // 7. Destroy removes both.
                service.destroy(box);
                service.destroy(vm);
                assertThat(remote.query("/1.0/instances")).as("step 7: both are gone").doesNotContain(boxHandle)
                    .doesNotContain(vmHandle);
            } catch (IOException e) {
                throw new RuntimeException(e);
            } finally {
                remote.forceDelete(boxHandle);
                if (vmHandle != null) {
                    remote.forceDelete(vmHandle);
                }
            }
        });
    }

    /** @return the id of a new record of {@code kind} on the host */
    private static int record(String name, String kind, int hostId, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** @return whether a command runs inside {@code handle} yet (a VM's agent answers) */
    private static boolean execOk(String handle) {
        try {
            remote.exec(handle, "true");
            return true;
        } catch (IOException notReady) {
            return false;
        }
    }

    private static int containerRecord(int hostId) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "debian/12");
        settings.put("memory_limit_mb", 512);
        settings.put("cpu_limit", 1.0);
        settings.put("nesting", true);
        settings.put(GuestNetworkMode.SETTING, GuestNetworkMode.LOCAL_NETWORK.token());
        settings.put(GuestMacAddress.SETTING, FIRST_MAC);
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "guest-options-live");
        row.set(InstanceModel.KIND, "hohenheim:system_container");
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** The settings saved as the admin form saves them, in one transaction the apply waits for. */
    private static void save(int id, Map<String, Object> changed) {
        Row stored = Models.get(InstanceModel.class).findById(id);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(stored));
        settings.putAll(changed);
        Models.get(InstanceModel.class).getResolvedDatasource().withTransaction(transaction ->
            PartsWrites.updateRow(InstanceParts.admin(), stored, Map.of(InstanceModel.SETTINGS.getName(), settings),
                AccessContext.anonymous()));
    }

    /** @return the pid of the container's init as the daemon reports it */
    private static String pidOf(String handle) throws IOException {
        Matcher matcher = PID.matcher(remote.query("/1.0/instances/" + handle + "/state"));
        assertThat(matcher.find()).as("the daemon reports a pid for " + handle).isTrue();
        return matcher.group(1);
    }

    /** @return whether {@code command} inside printed {@code expected} within {@code budget} */
    private static boolean poll(String handle, String command, String expected, Duration budget) {
        try {
            Poll.until(expected + " from " + command, budget, POLL_INTERVAL,
                () -> execQuietly(handle, command).contains(expected));
            return true;
        } catch (AssertionError none) {
            System.out.println("=== " + command + " in " + handle + ": " + execQuietly(handle, command));
            return false;
        }
    }

    private static String host(String... command) throws IOException {
        return remote.hostCommand(command);
    }

    private static String exec(String handle, String command) throws IOException {
        return remote.exec(handle, command);
    }

    /**
     * Mount a fuse-overlayfs over a folder holding one file inside {@code handle}, read the file through it, unmount.
     *
     * @return the mount's line in the guest's mount table and the file's content, as the guest printed them
     */
    private static String fuseRead(String handle, String tag) throws IOException {
        String dir = "/root/fuse-" + tag;
        return exec(handle, "mkdir -p " + dir + "/l " + dir + "/u " + dir + "/w " + dir + "/m"
            + " && echo through-fuse-" + tag + " > " + dir + "/l/f.txt"
            + " && fuse-overlayfs -o lowerdir=" + dir + "/l,upperdir=" + dir + "/u,workdir=" + dir + "/w " + dir
            + "/m 2>/dev/null && grep \" " + dir + "/m \" /proc/self/mounts && cat " + dir + "/m/f.txt"
            + " && fusermount3 -u " + dir + "/m");
    }

    private static String execQuietly(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException notReady) {
            return "";
        }
    }
}
