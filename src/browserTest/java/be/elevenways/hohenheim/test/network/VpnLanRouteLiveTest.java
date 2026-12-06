package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.server.vpn.VpnLanRoute;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.OutboundTlsStub;
import be.elevenways.zenit.test.support.ServedApp;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server routing its local network into a REAL NetBird: chosen on the connection, its client is installed through
 * the helper from NetBird's own repository and enrolled, the VPN holds a network leading to its range with it as the
 * router and a rule from a device group, and a device of that group reaches an address on the server's local network
 * through it; taken back, the device reaches nothing there, the VPN holds nothing of it and the server no client.
 *
 * AIDEV-NOTE: the fixtures are this wave's on Daystrom (vr1- prefix), made beside the test and removed after it: a
 * combined netbird-server 0.84.1 in the Docker container vr1-nbsrv, its API at 10.47.1.99:18181 relayed here over TLS
 * under {@link #API_HOST}, a personal access token in /root/vr1-nb/pat.txt; the Debian 13 Incus container vr1-router
 * as the server (its eth1 on the address-less bridge vr1lan at 192.168.77.1/24), reached by this test's shell through
 * incus exec as root, its helper written from the installer each run; vr1-lan at 192.168.77.10 answering
 * "vr1-reached" on port 8080, which Daystrom itself has no route to; and the device, a NetBird client container.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real NetBird and Incus host; runs only when asked for by class
class VpnLanRouteLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String SERVER = "live-vr1-router";
    private static final String CONTAINER = "vr1-router";
    private static final String API_HOST = "vpn.vr1.test";
    private static final String API = "http://10.47.1.99:18181";
    private static final String DEVICE = "vr1-device";
    private static final String DEVICE_GROUP = "vr1 devices";
    private static final String TARGET = "192.168.77.10";
    private static final Duration STEP = Duration.ofSeconds(3);
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static HttpsServer relay;
    private static OutboundTlsStub route;
    private static HostShell.Shells shellsBefore;
    private static Integer serverId;
    private static final List<String> vpnMade = new ArrayList<>();

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        // The router's helper is the installer's text of this tree, written as the installer writes it.
        HostShell.Result written = remote.hostCommandGiving(HostFixtures.helperFor("/srv/vr1"), 60, "incus", "exec",
            CONTAINER, "--", "sh", "-c", HostShell.quote("install -d -m 0755 /usr/local/libexec/hohenheim && cat > "
                + PrivilegedHelper.PATH + " && chmod 0755 " + PrivilegedHelper.PATH));
        assertThat(written.ok()).as("the router's helper written: " + written.text()).isTrue();
        Db.run(datasource, () -> serverId = HostFixtures.admittedDockerHost(SERVER, 4096));
        shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell router = new HostShell() {
            @Override
            public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                return this.runGiving(script, "", timeoutSeconds);
            }

            @Override
            public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
                try {
                    return remote.hostCommandGiving(input, timeoutSeconds, "incus", "exec", CONTAINER, "--", "sh",
                        "-c", HostShell.quote(script));
                } catch (IOException failed) {
                    return new Result(1, String.valueOf(failed.getMessage()));
                }
            }
        };
        HostShell.SHELLS.install(row -> row != null && Objects.equals(row.get(HostModel.ID), serverId) ? router
            : real.of(row));
        relay = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        route = OutboundFixture.routeTls(API_HOST, relay.getAddress().getPort());
        relay.setHttpsConfigurator(new HttpsConfigurator(route.serverContext()));
        relay.createContext("/api/", VpnLanRouteLiveTest::forward);
        relay.start();
        VpnWayIns.overrideManagementForTest(API);
    }

    @AfterAll
    static void tearDown() {
        if (datasource != null) {
            Db.run(datasource, () -> {
                quietly("the device", () -> host("docker rm -f " + DEVICE + " >/dev/null 2>&1; true"));
                if (VpnConnections.stored() != null) {
                    quietly("the route", () -> {
                        VpnConnections.save("https://" + API_HOST, null, null, null,
                            new VpnLanRoute.Choice(VpnLanRoute.NONE, null, null));
                        VpnWayIns.awaitIdle(Duration.ofMinutes(3));
                    });
                    quietly("the VPN's objects", () -> VpnConnections.call(api -> {
                        for (Object key : api.getList("/setup-keys")) {
                            if (key instanceof Map<?, ?> one && "vr1 device".equals(one.get("name"))) {
                                api.deleteGone("/setup-keys/" + one.get("id"));
                            }
                        }
                        for (Object peer : api.getList("/peers")) {
                            if (peer instanceof Map<?, ?> one && DEVICE.equals(one.get("name"))) {
                                api.deleteGone("/peers/" + one.get("id"));
                            }
                        }
                        for (String path : vpnMade) {
                            api.deleteGone(path);
                        }
                        return null;
                    }));
                }
                Row connection = Models.get(VpnConnectionModel.class).findById(VpnConnectionModel.SINGLETON_ID);
                if (connection != null) Models.get(VpnConnectionModel.class).delete(connection);
                if (serverId != null) quietly("the server row", () -> HostFixtures.remove(serverId));
            });
        }
        VpnWayIns.overrideManagementForTest(null);
        if (shellsBefore != null) HostShell.SHELLS.restoreInstalled(shellsBefore);
        if (relay != null) relay.stop(0);
        if (route != null) route.close();
    }

    @Test
    void aDeviceReachesTheServersLocalNetworkThroughItUntilItIsTakenBack() {
        Db.run(datasource, () -> {
            // 1. Chosen with its range and a device group, the server gets the client from NetBird's repository and
            //    joins the VPN as the router of a network leading to 192.168.77.0/24, the group's rule beside it.
            String pat = host("cat /root/vr1-nb/pat.txt");
            VpnConnections.save("https://" + API_HOST, Secret.of(pat), null, null, null);
            String devices = String.valueOf(VpnConnections.call(api -> api.post("/groups",
                body("name", DEVICE_GROUP))).get("id"));
            vpnMade.add("/groups/" + devices);
            VpnConnections.save("https://" + API_HOST, null, null, null,
                new VpnLanRoute.Choice(SERVER, "192.168.77.0/24", DEVICE_GROUP));
            assertThat(VpnWayIns.awaitIdle(Duration.ofMinutes(5))).as("step 1: the round settled").isTrue();
            Row on = stored();
            Map<String, Object> ids = new LinkedHashMap<>();
            VpnConnectionModel.lanMade().forEach(field -> ids.put(field.getName(), on.get(field)));
            System.out.println("=== step 1: made in the VPN -> " + ids + "; trouble -> "
                + on.get(VpnConnectionModel.LAN_TROUBLE) + " " + on.get(VpnConnectionModel.LAN_TROUBLE_DETAIL));
            assertThat(ids.values()).as("step 1: every object made and kept").doesNotContainNull();
            assertThat((Integer) on.get(VpnConnectionModel.LAN_ENROLLED_ON)).as("step 1: enrolled").isEqualTo(serverId);
            System.out.println("=== step 1: on the router -> " + host("incus exec " + CONTAINER + " -- sh -c "
                + HostShell.quote("netbird version; netbird status | grep -E '^(Management|NetBird IP)';"
                + " cat /proc/sys/net/ipv4/ip_forward /etc/sysctl.d/90-hohenheim-vpn-route.conf")));
            Poll.until("the router is connected", Duration.ofMinutes(2), STEP, () -> peerConnected(
                String.valueOf((Object) on.get(VpnConnectionModel.LAN_PEER))));

            // 2. A device of the group reaches 192.168.77.10 on the router's local network, which Daystrom itself
            //    has no route to.
            String key = String.valueOf(VpnConnections.call(api -> api.post("/setup-keys", body("name", "vr1 device",
                "type", "one-off", "expires_in", 3600, "auto_groups", List.of(devices), "usage_limit", 1,
                "ephemeral", false))).get("key"));
            remoteGiving(key, "sh", "-c", HostShell.quote("read -r K && docker run -d --name " + DEVICE
                + " --cap-add NET_ADMIN --cap-add SYS_RESOURCE --device /dev/net/tun -e NB_SETUP_KEY=\"$K\""
                + " -e NB_MANAGEMENT_URL=" + API + " -e NB_HOSTNAME=" + DEVICE + " netbirdio/netbird:"
                + VpnLanRoute.CLIENT_VERSION + " >/dev/null"));
            Poll.until("the device reaches " + TARGET, Duration.ofMinutes(3), STEP,
                () -> deviceAsks().contains("vr1-reached"));
            System.out.println("=== step 2: " + TARGET + ":8080 answered the device: " + deviceAsks().strip());
            assertThat(host("ping -c1 -W1 " + TARGET + " >/dev/null 2>&1 && echo reached || echo unreached"))
                .as("step 2: Daystrom itself does not reach it").isEqualTo("unreached");

            // 3. Taken back: the device reaches nothing there, the VPN holds nothing of it, and the router no client,
            //    no repository and forwarding as it was found.
            VpnConnections.save("https://" + API_HOST, null, null, null,
                new VpnLanRoute.Choice(VpnLanRoute.NONE, null, null));
            assertThat(VpnWayIns.awaitIdle(Duration.ofMinutes(3))).as("step 3: the round settled").isTrue();
            Row off = stored();
            assertThat(VpnConnectionModel.lanMade().stream().map(field -> (Object) off.get(field)).toList())
                .as("step 3: no id kept (" + off.get(VpnConnectionModel.LAN_TROUBLE_DETAIL) + ")").containsOnlyNulls();
            assertThat(off.get(VpnConnectionModel.LAN_ENROLLED_ON)).as("step 3: enrolled nowhere").isNull();
            Poll.until("the device no longer reaches " + TARGET, Duration.ofMinutes(2), STEP,
                () -> !deviceAsks().contains("vr1-reached"));
            List<String> left = VpnConnections.call(api -> {
                List<String> found = new ArrayList<>();
                for (Object id : ids.values()) {
                    for (String one : String.valueOf(id).split(",")) {
                        for (String path : List.of("/groups/", "/setup-keys/", "/networks/", "/policies/")) {
                            if (api.getGone(path + one) instanceof Map<?, ?> object
                                    && !Boolean.TRUE.equals(object.get("revoked"))) {
                                found.add(path + one);
                            }
                        }
                    }
                }
                for (Object peer : api.getList("/peers")) {
                    if (peer instanceof Map<?, ?> one && String.valueOf(one.get("name")).startsWith("hohenheim-")) {
                        found.add("peer " + one.get("name"));
                    }
                }
                return found;
            });
            System.out.println("=== step 3: left in the VPN of what was made -> " + left);
            assertThat(left).as("step 3: every object gone from the VPN").isEmpty();
            String router = host("incus exec " + CONTAINER + " -- sh -c " + HostShell.quote("command -v netbird"
                + " || echo no-client; ls /var/lib/netbird /etc/apt/sources.list.d/hohenheim-netbird.sources"
                + " /etc/sysctl.d/90-hohenheim-vpn-route.conf 2>&1 | grep -c 'No such file'; ls /etc/hohenheim/vpn-route;"
                + " cat /proc/sys/net/ipv4/ip_forward"));
            System.out.println("=== step 3: on the router -> " + router.replace('\n', ' '));
            assertThat(router).as("step 3: no client, its state, repository and drop-in gone, forwarding as found")
                .isEqualTo("no-client\n3\n1");
        });
    }

    private static Row stored() {
        return Objects.requireNonNull(Models.get(VpnConnectionModel.class).findById(VpnConnectionModel.SINGLETON_ID));
    }

    private static boolean peerConnected(String name) {
        return VpnConnections.call(api -> api.getList("/peers").stream().anyMatch(peer -> peer instanceof Map<?, ?> one
            && name.equals(one.get("name")) && Boolean.TRUE.equals(one.get("connected"))));
    }

    /** @return what the target's port answers the device, empty when nothing answers */
    private static String deviceAsks() {
        try {
            return remote.hostCommand("docker exec " + DEVICE + " sh -c " + HostShell.quote("nc -w 3 " + TARGET
                + " 8080 </dev/null 2>/dev/null; true"));
        } catch (IOException notYet) {
            return "";
        }
    }

    private static void remoteGiving(String input, String... command) {
        try {
            HostShell.Result result = remote.hostCommandGiving(input + "\n", 120, command);
            assertThat(result.ok()).as("a host command: " + result.text()).isTrue();
        } catch (IOException failed) {
            throw new AssertionError("a host command", failed);
        }
    }

    private static Map<String, Object> body(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int at = 0; at + 1 < pairs.length; at += 2) map.put((String) pairs[at], pairs[at + 1]);
        return map;
    }

    /** Passes one API exchange on to the test NetBird, as it came. */
    private static void forward(HttpExchange exchange) throws IOException {
        byte[] sent = exchange.getRequestBody().readAllBytes();
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(API + exchange.getRequestURI()))
            .timeout(Duration.ofSeconds(20)).method(exchange.getRequestMethod(), sent.length == 0
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(sent));
        for (String header : List.of("Authorization", "Content-Type", "Accept")) {
            String value = exchange.getRequestHeaders().getFirst(header);
            if (value != null) request.header(header, value);
        }
        try {
            HttpResponse<byte[]> answer = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            answer.headers().firstValue("Content-Type").ifPresent(type -> exchange.getResponseHeaders()
                .set("Content-Type", type));
            byte[] body = answer.body();
            exchange.sendResponseHeaders(answer.statusCode(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            exchange.sendResponseHeaders(502, -1);
        } finally {
            exchange.close();
        }
    }

    private static String host(String command) {
        try {
            return remote.hostCommand(command);
        } catch (IOException failed) {
            throw new AssertionError(command.contains("pat.txt") ? "a host command" : command, failed);
        }
    }

    private static void quietly(String what, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException failed) {
            System.out.println("=== cleanup: " + what + " -> " + failed.getMessage());
        }
    }
}
