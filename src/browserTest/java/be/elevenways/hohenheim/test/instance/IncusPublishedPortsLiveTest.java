package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.incus.IncusEndpoint;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceResize;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.network.PortReach;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An Incus machine's published ports against the REAL remote Incus daemon, a VM's and a system container's: a TCP
 * connection from this controller to the host port reaches a listener inside the guest through the NAT proxy and the
 * isolation ACL, a port naming who may reach it refuses this controller until its sources take it in, a running
 * system container takes a changed port list at once, and destroy removes the proxies and the reach chain and frees
 * the claims.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class IncusPublishedPortsLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    // Unique across live classes: the product's authorized_keys comment is hohenheim-<name>.
    private static final String HOST = "live-incus-ports";

    private static final Duration POLL_INTERVAL = Duration.ofMillis(2000);

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String enrolledFingerprint;
    private static Boolean savedNftables;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        // Who may reach a port is the server's own nft chain (PortReach), written through its ssh lane.
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        Db.run(datasource, () -> {
            enrolledFingerprint = remote.enrollThroughProduct(HOST, "hohenheim-live-ports");
        });
    }

    @AfterAll
    static void tearDown() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        if (remote == null) {
            return;
        }
        System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
        System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        if (enrolledFingerprint != null) {
            try {
                remote.removeTrustEntry(enrolledFingerprint);
            } catch (IOException ignored) {
                // nothing enrolled, nothing to remove
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "hohenheim:vm, alpine/3.22/cloud, ports-live-vm",
        "hohenheim:system_container, alpine/3.22, ports-live-lxc"})
    void aHostPortReachesTheGuestThroughTheAclAndDestroyFreesIt(String kind, String image, String name) {
        Db.run(datasource, () -> {
            int hostId = Models.get(HostModel.class).findByName(HOST).get(HostModel.ID);
            InstanceService service = new InstanceService();
            int id = record(hostId, kind, image, name);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            try {
                // 1. Deploy claims the port and the run of ports, the run as ONE claim, and lands a NAT proxy for
                //    each to the guest's pinned address.
                service.deploy(id);
                List<Row> claims = PortLedger.claimsOf(InstanceModel.MODEL_ID, id);
                assertThat(claims).as("step 1: one claim for the port, one for the run").hasSize(2);
                Row single = claims.stream().filter(claim -> claim.get(PortAllocationModel.LAST_PORT) == null)
                    .findFirst().orElseThrow();
                assertThat(claims).as("step 1: the run is one claim of its two ends")
                    .anySatisfy(claim -> assertThat(PortLedger.portsText(claim)).isEqualTo("61000-61009"));
                int hostPort = single.get(PortAllocationModel.PORT);
                String devices = query("/1.0/instances/" + handle);
                assertThat(devices).as("step 1: the proxy listens on every host address at the claimed port")
                    .contains("tcp:0.0.0.0:" + hostPort).contains("\"nat\": \"true\"")
                    .contains("tcp:0.0.0.0:61000-61009");

                // 2. A listener in the guest, reached from this controller through the host port: NAT, Docker's
                //    forward chain and the isolation ACL (whose egress rejects private ranges) all let it through. A
                //    listener on a port in the middle of the run is reached on that same number.
                Poll.until("guest up", Duration.ofMillis(600_000), POLL_INTERVAL,
                    () -> execQuietly(handle, "echo up").contains("up"));
                listen(handle, "hohport-ok", 7777);
                listen(handle, "hohrun-ok", 61005);
                String daemonHost = IncusEndpoint.parse(remote.url()).host();
                Poll.until("a line through host port " + hostPort, Duration.ofMillis(120_000), POLL_INTERVAL,
                    () -> "hohport-ok".equals(lineFrom(daemonHost, hostPort)));
                Poll.until("a line through port 61005 of the run", Duration.ofMillis(60_000), POLL_INTERVAL,
                    () -> "hohrun-ok".equals(lineFrom(daemonHost, 61005)));
                List<String> watched = new ArrayList<>(List.of(String.valueOf(hostPort), "61000-61009"));
                assertThat(dnatPorts(watched)).as("step 2: the host holds a DNAT rule for the port and one for the run"
                    + " (Incus writes a run kept on its numbers as one range rule)").isEqualTo(watched);

                // 2b. Who may reach the port, applied in place without a restart: one foreign address alone and this
                //     controller is refused at the port while the run, open to anyone, still answers; the server's
                //     local network, which this controller is on, lets it in again.
                String reach = WorkloadNetworkPolicy.reachChain(PortReach.keyOf(id));
                reachFrom(service, id, kind, "7777/tcp from 198.51.100.7");
                assertThat(hostCommand("nft", "list", "ruleset")).as("step 2b: the app's reach chain")
                    .contains("chain " + reach).contains("tcp dport " + hostPort + " ip saddr 198.51.100.7 accept");
                Poll.until("this controller refused at host port " + hostPort, Duration.ofMillis(30_000),
                    POLL_INTERVAL, () -> lineFrom(daemonHost, hostPort) == null);
                assertThat(lineFrom(daemonHost, 61005)).as("step 2b: the run still answers").isEqualTo("hohrun-ok");
                reachFrom(service, id, kind, "7777/tcp from local");
                Poll.until("the local network reaches host port " + hostPort, Duration.ofMillis(30_000),
                    POLL_INTERVAL, () -> "hohport-ok".equals(lineFrom(daemonHost, hostPort)));

                // 3. A running system container takes a changed port list at once (a VM is made anew by its deploy,
                //    IncusPublishedPortsTest): the run removed and a port added, saved and applied, leave the guest
                //    running (the listener started in step 2 still answers), the new port reached, the run's rule
                //    gone and its claim parked.
                if (kind.equals("hohenheim:system_container")) {
                    Row row = Models.get(InstanceModel.class).findById(id);
                    Map<String, Object> before = InstanceModel.settingsOf(row);
                    Map<String, Object> after = new LinkedHashMap<>(before);
                    // The kept port names its claimed number, as put-online writes it; the added one is open.
                    after.put("published_ports", Map.of("test", hostPort + ":7777/tcp from local", "extra",
                        "7778/tcp"));
                    assertThat(InstanceResize.applyOf(before, after, InstanceModel.STATUS_RUNNING,
                            InstanceKinds.getHandler(kind)))
                        .as("step 3: the save asks for its ports").isEqualTo(InstanceResize.Apply.PORTS);
                    row.set(InstanceModel.SETTINGS, after);
                    Models.get(InstanceModel.class).save(row);
                    service.applyPublications(id);
                    listen(handle, "hohextra-ok", 7778);
                    Row extra = PortLedger.claimsOf(InstanceModel.MODEL_ID, id).stream()
                        .filter(claim -> !PortLedger.isReleasing(claim)
                            && !Integer.valueOf(hostPort).equals(claim.get(PortAllocationModel.PORT)))
                        .findFirst().orElseThrow();
                    int extraPort = extra.get(PortAllocationModel.PORT);
                    assertThat(lineFrom(daemonHost, hostPort)).as("step 3: the guest was not restarted")
                        .isEqualTo("hohport-ok");
                    Poll.until("a line through the added host port " + extraPort, Duration.ofMillis(60_000),
                        POLL_INTERVAL, () -> "hohextra-ok".equals(lineFrom(daemonHost, extraPort)));
                    assertThat(dnatPorts(watched)).as("step 3: the port's rule stays, the run's is gone")
                        .containsExactly(String.valueOf(hostPort));
                    assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, id))
                        .as("step 3: the run's claim is no longer held")
                        .noneMatch(claim -> claim.get(PortAllocationModel.LAST_PORT) != null
                            && !PortLedger.isReleasing(claim));
                    watched.add(String.valueOf(extraPort));
                }

                // 4. Destroy removes the workload, its proxies and its reach chain with it, and frees every claim.
                service.destroy(id);
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, id)).as("step 4: the claims are freed")
                    .noneMatch(claim -> !PortLedger.isReleasing(claim));
                assertThat(dnatPorts(watched)).as("step 4: no DNAT rule for any port or the run is left").isEmpty();
                assertThat(hostCommand("nft", "list", "ruleset")).as("step 4: its reach chain is gone")
                    .doesNotContain("chain " + reach);
                assertThat(lineFrom(daemonHost, hostPort)).as("step 4: nothing answers on it").isNull();
            } finally {
                remote.forceDelete(handle);
            }
        });
    }

    private static int record(int hostId, String kind, String image, String name) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", image);
        settings.put("memory_limit_mb", 512);
        // AIDEV-NOTE: the run lies above Linux's ephemeral range (32768-60999): the port probe tries to bind it on the
        // controller, where any outgoing connection may hold a port of a run inside that range for a moment.
        settings.put("published_ports", Map.of("test", "7777/tcp", "run", "61000-61009/tcp"));
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** Saves {@code test}'s spelling and applies it as the panel's save does: in place, its sources alone moved. */
    private static void reachFrom(InstanceService service, int id, String kind, String spelled) {
        Row row = Models.get(InstanceModel.class).findById(id);
        Map<String, Object> before = InstanceModel.settingsOf(row);
        Map<String, Object> after = new LinkedHashMap<>(before);
        Map<String, Object> ports = new LinkedHashMap<>(RawValues.map(before.get("published_ports")));
        ports.put("test", spelled);
        after.put("published_ports", ports);
        assertThat(InstanceResize.applyOf(before, after, InstanceModel.STATUS_RUNNING, InstanceKinds.getHandler(kind)))
            .as("only who may reach it moved").isEqualTo(InstanceResize.Apply.REACH);
        row.set(InstanceModel.SETTINGS, after);
        Models.get(InstanceModel.class).save(row);
        service.applyReach(id);
    }

    /**
     * Start a listener in the guest answering {@code reply} on {@code port}, detached by the guest's own init.
     *
     * AIDEV-NOTE: start-stop-daemon, not setsid: measured on daystrom 2026-12-06, a setsid'd shell started through
     * {@code incus exec} in a system container is gone when the exec ends, while the daemon's background start stays.
     */
    private static void listen(String handle, String reply, int port) {
        exec(handle, "start-stop-daemon -S -b -x /bin/sh -- -c 'while true; do echo " + reply + " | nc -l -p " + port
            + "; done'");
    }

    /** The first line a TCP connection to {@code host:port} reads, or null when none arrives. */
    private static String lineFrom(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 3000);
            socket.setSoTimeout(3000);
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                .readLine();
        } catch (IOException unanswered) {
            return null;
        }
    }

    private static String exec(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String execQuietly(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException notReady) {
            return "";
        }
    }

    /** @return those of {@code ports} (a port or a run) the host's nftables ruleset holds a TCP DNAT rule for */
    private static List<String> dnatPorts(List<String> ports) {
        // AIDEV-NOTE: argv only: the ssh transport joins its arguments into one remote line, so a quoted sh -c
        // pipeline loses its quoting; the ruleset is read whole and searched here.
        String ruleset = hostCommand("nft", "list", "ruleset");
        List<String> held = new ArrayList<>();
        for (String port : ports) {
            if (ruleset.contains("tcp dport " + port + " dnat ")) {
                held.add(port);
            }
        }
        return held;
    }


    private static String hostCommand(String... command) {
        try {
            return remote.hostCommand(command);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String query(String path) {
        try {
            return remote.query(path);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
