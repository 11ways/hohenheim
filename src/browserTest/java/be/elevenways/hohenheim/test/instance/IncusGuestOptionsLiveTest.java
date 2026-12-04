package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.cms.InstanceParts;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.cms.server.panel.PartsWrites;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Proxmox container's settings carried over to a system container on the REAL remote Incus daemon: on the local
 * network with a fixed MAC, Docker running inside, given more memory and cores while it runs without a restart, and
 * restarted by Hohenheim when nesting or its MAC address change.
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

    /** The daemon host's uplink, read on daystrom: physical, unmanaged, up. */
    private static final String PARENT = "ens18";

    private static final String FIRST_MAC = "02:70:78:61:00:01";
    private static final String SECOND_MAC = "02:70:78:61:00:02";

    private static final Duration POLL_INTERVAL = Duration.ofMillis(2000);
    private static final Pattern PID = Pattern.compile("\"pid\":\\s*(\\d+)");

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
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
            host.set(HostModel.LAN_PARENT, PARENT);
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
                    .as("step 1: on the uplink").isEqualTo(PARENT);
                assertThat(host("incus", "config", "device", "get", handle, "eth0", "hwaddr"))
                    .as("step 1: the fixed address").isEqualTo(FIRST_MAC);
                Poll.until("eth0 up in " + handle, Duration.ofSeconds(60), POLL_INTERVAL,
                    () -> execQuietly(handle, "ip -br link show eth0").contains(FIRST_MAC));
                boolean leased = poll(handle, "ip -4 -o addr show eth0", "inet 10.47.", Duration.ofSeconds(90));
                LiveLane.require(LiveLane.Need.INCUS_HOST, leased, "the LAN guest (MAC " + FIRST_MAC + " on "
                    + PARENT + ") took no DHCP lease within 90s, so it cannot reach apt or Docker Hub");

                // 2. /dev/fuse is there already, and Docker installed inside runs a container.
                assertThat(exec(handle, "ls -l /dev/fuse")).as("step 2: /dev/fuse").contains("10, 229");
                String installed = remote.hostCommand(300, "incus", "exec", handle, "--", "sh", "-c",
                    "'DEBIAN_FRONTEND=noninteractive apt-get update -qq && DEBIAN_FRONTEND=noninteractive"
                        + " apt-get install -y -qq docker.io >/dev/null 2>&1; echo apt=$?'");
                assertThat(installed).as("step 2: docker installed").contains("apt=0");
                String hello = remote.hostCommand(180, "incus", "exec", handle, "--", "docker", "run", "--rm",
                    "hello-world");
                System.out.println("=== docker run hello-world in " + handle + ":\n" + hello);
                assertThat(hello).as("step 2: a container ran inside").contains("Hello from Docker!");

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
                assertThat(String.valueOf((Object) Models.get(InstanceModel.class).findById(id)
                    .get(InstanceModel.STATUS))).as("step 4: running again").isEqualTo(InstanceModel.STATUS_RUNNING);
                Poll.until("eth0 up with " + SECOND_MAC, Duration.ofSeconds(60), POLL_INTERVAL,
                    () -> execQuietly(handle, "ip -br link show eth0").matches("(?s).*UP.*" + SECOND_MAC + ".*"));

                // 5. The address cleared: the daemon mints one at the restart, and a converge after keeps it.
                save(id, Map.of(GuestMacAddress.SETTING, ""));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(120))).as("step 5: applied")
                    .isTrue();
                String minted = host("incus", "config", "get", handle, "volatile.eth0.hwaddr");
                assertThat(minted).as("step 5: a minted address").isNotEmpty().isNotEqualTo(SECOND_MAC);
                service.deploy(id);
                assertThat(host("incus", "config", "get", handle, "volatile.eth0.hwaddr"))
                    .as("step 5: a converge keeps the minted address").isEqualTo(minted);
                System.out.println("=== " + handle + " minted " + minted + " and kept it over a converge");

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

    private static String execQuietly(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException notReady) {
            return "";
        }
    }
}
