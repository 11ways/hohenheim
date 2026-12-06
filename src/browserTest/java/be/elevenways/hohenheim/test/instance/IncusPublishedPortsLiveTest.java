package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.incus.IncusEndpoint;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
 * A VM's published port against the REAL remote Incus daemon: a TCP connection from this controller to the host port
 * reaches a listener inside the guest through the NAT proxy and the isolation ACL, and destroy removes the proxy and
 * frees the claim.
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

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        Db.run(datasource, () -> {
            enrolledFingerprint = remote.enrollThroughProduct(HOST, "hohenheim-live-ports");
        });
    }

    @AfterAll
    static void tearDown() {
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

    @Test
    void aHostPortReachesTheGuestThroughTheAclAndDestroyFreesIt() {
        Db.run(datasource, () -> {
            int hostId = Models.get(HostModel.class).findByName(HOST).get(HostModel.ID);
            InstanceService service = new InstanceService();
            int id = vmRecord(hostId);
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
                Poll.until("VM agent up", Duration.ofMillis(600_000), POLL_INTERVAL,
                    () -> execQuietly(handle, "echo up").contains("up"));
                exec(handle, "setsid sh -c 'while true; do echo hohport-ok | nc -l -p 7777; done'"
                    + " >/dev/null 2>&1 </dev/null &");
                exec(handle, "setsid sh -c 'while true; do echo hohrun-ok | nc -l -p 61005; done'"
                    + " >/dev/null 2>&1 </dev/null &");
                String daemonHost = IncusEndpoint.parse(remote.url()).host();
                Poll.until("a line through host port " + hostPort, Duration.ofMillis(120_000), POLL_INTERVAL,
                    () -> "hohport-ok".equals(lineFrom(daemonHost, hostPort)));
                Poll.until("a line through port 61005 of the run", Duration.ofMillis(60_000), POLL_INTERVAL,
                    () -> "hohrun-ok".equals(lineFrom(daemonHost, 61005)));
                List<String> watched = List.of(String.valueOf(hostPort), "61000-61009");
                assertThat(dnatPorts(watched)).as("step 2: the host holds a DNAT rule for the port and one for the run"
                    + " (Incus writes a run kept on its numbers as one range rule)").isEqualTo(watched);

                // 3. Destroy removes the workload, its proxies with it, and frees both claims.
                service.destroy(id);
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, id)).as("step 3: the claims are freed")
                    .noneMatch(claim -> !PortLedger.isReleasing(claim));
                assertThat(dnatPorts(watched)).as("step 3: no DNAT rule for the port or the run is left").isEmpty();
                assertThat(lineFrom(daemonHost, hostPort)).as("step 3: nothing answers on it").isNull();
            } finally {
                remote.forceDelete(handle);
            }
        });
    }

    private static int vmRecord(int hostId) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "alpine/3.22/cloud");
        settings.put("memory_limit_mb", 512);
        // AIDEV-NOTE: the run lies above Linux's ephemeral range (32768-60999): the port probe tries to bind it on the
        // controller, where any outgoing connection may hold a port of a run inside that range for a moment.
        settings.put("published_ports", Map.of("test", "7777/tcp", "run", "61000-61009/tcp"));
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "ports-live-vm");
        row.set(InstanceModel.KIND, "hohenheim:vm");
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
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
