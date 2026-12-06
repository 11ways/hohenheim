package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceResize;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.network.PortReach;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A run of ports on a Docker app against the REAL remote Docker daemon of the primary live host: one ledger claim for
 * the run, the container bound on every port of it with the same numbers inside, a listener on a port in the middle
 * reached from this controller on that number, refused once the run names a foreign source alone and reached again
 * from the local network, and destroy freeing the claim and the reach chain.
 *
 * AIDEV-NOTE: Docker binds a run port by port, a docker-proxy per port and address family (measured on Daystrom,
 * 2026-12-06: 256 UDP ports, 512 helper processes, about 700 MB, 10 s to start), which is why a run holds at most
 * PublishedPort.RUN_CEILING ports; this class keeps its run at ten.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real remote Docker daemon; runs via `zenit-dev test --all`
class DockerPortRunLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Unique per live class: the authorized_keys sweep is keyed on this name. */
    private static final String HOST = "v1-live-docker-run";

    private static final int FIRST = 41100;
    private static final int LAST = 41109;
    private static final int MIDDLE = 41105;

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static Boolean savedNftables;
    private static Integer instanceId;

    @BeforeAll
    static void setUp() {
        remote = LiveIncusHost.requireSshLane();
        datasource = APP.database();
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        Db.run(datasource, () -> remote.enrollDockerThroughProduct(HOST));
    }

    @AfterAll
    static void tearDown() {
        if (datasource != null && instanceId != null) {
            Db.run(datasource, () -> {
                try {
                    new InstanceService().destroyWithData(instanceId);
                } catch (RuntimeException alreadyGone) {
                    System.out.println("=== cleanup: instance " + instanceId + " -> " + alreadyGone.getMessage());
                }
            });
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        if (remote != null) {
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        }
    }

    @Test
    void aRunIsOneClaimBoundOnEveryPortWithTheSameNumbersInside() {
        Db.run(datasource, () -> {
            Row server = Models.get(HostModel.class).findByName(HOST);
            HostShell shell = HostShell.forHost(server);
            InstanceService service = new InstanceService();
            instanceId = record(server.get(HostModel.ID));
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);

            // 1. Deploy claims the run as ONE row of its two ends, and the container is bound on all ten ports, each
            //    to the same number inside.
            service.deploy(instanceId);
            List<Row> claims = PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId);
            assertThat(claims).as("step 1: one claim").singleElement()
                .satisfies(claim -> assertThat(PortLedger.portsText(claim)).isEqualTo(FIRST + "-" + LAST));
            String bound = shell.run("docker port " + HostShell.quote(handle)).text();
            assertThat(bound.lines().filter(line -> line.contains("/tcp ->")).map(line -> line.split("/")[0]).distinct()
                    .count())
                .as("step 1: every port of the run is bound: " + bound).isEqualTo(LAST - FIRST + 1);
            assertThat(bound).as("step 1: each on its own number").contains(MIDDLE + "/tcp -> 0.0.0.0:" + MIDDLE);

            // 2. A listener on a port in the middle of the run answers this controller on that number.
            shell.run("docker exec -d " + HostShell.quote(handle) + " sh -c 'while true; do echo hohrun-ok"
                + " | nc -l -p " + MIDDLE + "; done'");
            String daemonHost = HostKeys.parseTarget(server.get(HostModel.SSH_TARGET)).host();
            Poll.until("a line through port " + MIDDLE + " of the run", Duration.ofSeconds(60), Duration.ofSeconds(2),
                () -> "hohrun-ok".equals(lineFrom(daemonHost, MIDDLE)));

            // 3. Who may reach the run, applied in place without a restart: one foreign address alone and this
            //    controller is refused on it; the server's local network, which this controller is on, lets it in.
            String reach = WorkloadNetworkPolicy.reachChain(PortReach.keyOf(instanceId));
            reachFrom(service, FIRST + "-" + LAST + "/tcp from 198.51.100.7");
            assertThat(ruleset()).as("step 3: the app's reach chain").contains("chain " + reach)
                .contains("tcp dport " + FIRST + "-" + LAST + " ip saddr 198.51.100.7 accept");
            Poll.until("this controller refused on port " + MIDDLE, Duration.ofSeconds(30), Duration.ofSeconds(2),
                () -> lineFrom(daemonHost, MIDDLE) == null);
            reachFrom(service, FIRST + "-" + LAST + "/tcp from local");
            Poll.until("the local network reaches port " + MIDDLE, Duration.ofSeconds(30), Duration.ofSeconds(2),
                () -> "hohrun-ok".equals(lineFrom(daemonHost, MIDDLE)));

            // 4. Destroy removes the container and its reach chain, and frees the claim.
            service.destroy(instanceId);
            assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId)).as("step 4: the claim is freed")
                .noneMatch(claim -> !PortLedger.isReleasing(claim));
            assertThat(lineFrom(daemonHost, MIDDLE)).as("step 4: nothing answers on it").isNull();
            assertThat(ruleset()).as("step 4: its reach chain is gone")
                .doesNotContain("chain " + reach);
        });
    }

    /** @return the server's whole nft ruleset, read over the operator's own session */
    private static String ruleset() {
        try {
            return remote.hostCommand("nft", "list", "ruleset");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** Saves the run's spelling and applies it as the panel's save does: in place, its sources alone moved. */
    private static void reachFrom(InstanceService service, String spelled) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        Map<String, Object> before = InstanceModel.settingsOf(row);
        Map<String, Object> after = new LinkedHashMap<>(before);
        after.put("published_ports", Map.of("run", spelled));
        assertThat(InstanceResize.applyOf(before, after, InstanceModel.STATUS_RUNNING,
                InstanceKinds.getHandler("hohenheim:docker_container")))
            .as("only who may reach it moved").isEqualTo(InstanceResize.Apply.REACH);
        row.set(InstanceModel.SETTINGS, after);
        Models.get(InstanceModel.class).save(row);
        service.applyReach(instanceId);
    }

    private static int record(int hostId) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "alpine");
        settings.put("tag", "3.22");
        settings.put("command", "sleep 3600");
        settings.put("memory_limit_mb", 128);
        settings.put("published_ports", Map.of("run", FIRST + "-" + LAST + "/tcp"));
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "v1-docker-run");
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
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
}
