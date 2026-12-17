package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.server.vpn.VpnLanRoute;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.host.StandInShells;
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server routing its local network into a REAL NetBird: chosen on the connection, its client is installed through
 * the helper from NetBird's own repository and enrolled, only then is forwarding turned on, scoped to the range; the
 * VPN holds a network leading to that range with it as the router and a rule from a device group, and a device of that
 * group reaches an address on the server's local network through it; taken back, the device reaches nothing there,
 * the VPN holds nothing of it, and the server no client and forwarding off as it was found. It runs against the
 * management version the live VPN runs ({@link #MANAGEMENT}), with the client version Hohenheim installs.
 *
 * AIDEV-NOTE: the fixtures are this wave's on Daystrom (vr2- prefix), made beside the test and removed after it: a
 * combined netbird-server 0.83.2 in the Docker container vr2-nbsrv serving TLS at 10.47.1.99:18443 with a certificate
 * of a test CA (/root/vr2-nb/ca.pem, trusted by the router's system store and the device's SSL_CERT_FILE, and by this
 * test's relay, which brings its API here under {@link #API_HOST}), a personal access token in /root/vr2-nb/pat.txt;
 * the Debian 13 Incus container vr2-router as the server (its eth1 on the address-less bridge vr2lan at
 * 192.168.77.1/24, forwarding off), reached by this test's shell through incus exec as root, its helper written from
 * the installer each run; vr2-lan at 192.168.77.10 answering "vr2-reached" on port 8080, which Daystrom itself has no
 * route to; and the device, a NetBird client container.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real NetBird and Incus host; runs only when asked for by class
class VpnLanRouteLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String SERVER = "live-vr2-router";
    private static final String CONTAINER = "vr2-router";
    private static final String API_HOST = "vpn.vr2.test";
    /** The test NetBird's API on the established test server's own address, port 18443. */
    private static String api;
    private static final String DEVICE = "vr2-device";
    private static final String DEVICE_GROUP = "vr2 devices";
    private static final String TARGET = "192.168.77.10";
    private static final String CA = "/root/vr2-nb/ca.pem";
    /** The management version of the live VPN (cerebro, 2026-12-07); VR1 was proven on 0.84.1 before it. */
    private static final String MANAGEMENT = "0.83.2";
    private static final Duration STEP = Duration.ofSeconds(3);
    private static HttpClient client;

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static HttpsServer relay;
    private static OutboundTlsStub route;
    private static StandInShells shells;
    private static Integer serverId;
    private static final List<String> vpnMade = new ArrayList<>();

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
        api = "https://" + HostKeys.parseTarget(remote.trustTarget()).host() + ":18443";
        datasource = APP.database();
        // The relay speaks to the test NetBird over its TLS, trusting the test CA alone.
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        trusted.setCertificateEntry("vr2-ca", CertificateFactory.getInstance("X.509").generateCertificate(
            new ByteArrayInputStream(remote.hostCommand("cat " + CA).getBytes(StandardCharsets.US_ASCII))));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, trust.getTrustManagers(), null);
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).sslContext(tls).build();
        // The router's helper is the installer's text of this tree, written as the installer writes it.
        HostShell.Result written = remote.hostCommandGiving(HostFixtures.helperFor("/srv/vr2"), 60, "incus", "exec",
            CONTAINER, "--", "sh", "-c", HostShell.quote("install -d -m 0755 /usr/local/libexec/hohenheim && cat > "
                + PrivilegedHelper.PATH + " && chmod 0755 " + PrivilegedHelper.PATH));
        assertThat(written.ok()).as("the router's helper written: " + written.text()).isTrue();
        Db.run(datasource, () -> serverId = HostFixtures.admittedDockerHost(SERVER, 4096));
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
        shells = StandInShells.install(row -> row != null && Objects.equals(row.get(HostModel.ID), serverId) ? router
            : real.of(row));
        relay = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        route = OutboundFixture.routeTls(API_HOST, relay.getAddress().getPort());
        relay.setHttpsConfigurator(new HttpsConfigurator(route.serverContext()));
        relay.createContext("/api/", VpnLanRouteLiveTest::forward);
        relay.start();
        VpnWayIns.overrideManagementForTest(api);
    }

    @AfterAll
    static void tearDown() {
        if (datasource != null) {
            Db.run(datasource, () -> {
                quietly("the device", () -> host("docker rm -f " + DEVICE + " >/dev/null 2>&1; true"));
                if (VpnConnections.stored() != null) {
                    quietly("the route", () -> {
                        VpnConnections.save("https://" + API_HOST, null, null, null,
                            new VpnLanRoute.Choice(false, null, null, null));
                        VpnWayIns.awaitIdle(Duration.ofMinutes(3));
                    });
                    quietly("the VPN's objects", () -> VpnConnections.call(api -> {
                        for (Object key : api.getList("/setup-keys")) {
                            if (key instanceof Map<?, ?> one && "vr2 device".equals(one.get("name"))) {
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
        if (shells != null) {
            shells.restore();
            shells = null;
        }
        if (relay != null) relay.stop(0);
        if (route != null) route.close();
    }

    @Test
    void aDeviceReachesTheServersLocalNetworkThroughItUntilItIsTakenBack() {
        Db.run(datasource, () -> {
            // 0. Connected, the test VPN answers the management version the live one runs.
            String pat = host("cat /root/vr2-nb/pat.txt");
            host("incus exec " + CONTAINER + " -- sh -c 'echo 0 > /proc/sys/net/ipv4/ip_forward'");
            VpnConnections.save("https://" + API_HOST, Secret.of(pat), null, null, null);
            assertThat(VpnConnections.call(api -> api.getObject("/instance/version")).get("management_current_version"))
                .as("step 0: the management's version").isEqualTo(MANAGEMENT);

            // 1. Chosen with its range and a device group, the server gets the client from NetBird's repository and
            //    joins the VPN as the router of a network leading to 192.168.77.0/24, the group's rule beside it.
            String devices = String.valueOf(VpnConnections.call(api -> api.post("/groups",
                body("name", DEVICE_GROUP))).get("id"));
            vpnMade.add("/groups/" + devices);
            VpnConnections.save("https://" + API_HOST, null, null, null,
                new VpnLanRoute.Choice(true, SERVER, "192.168.77.0/24", DEVICE_GROUP));
            assertThat(VpnWayIns.awaitIdle(Duration.ofMinutes(5))).as("step 1: the round settled").isTrue();
            Row on = stored();
            Map<String, Object> ids = new LinkedHashMap<>();
            VpnConnectionModel.lanMade().forEach(field -> ids.put(field.getName(), on.get(field)));
            System.out.println("=== step 1: made in the VPN -> " + ids + "; device " + on.get(VpnConnectionModel.LAN_PEER)
                + "; trouble -> " + on.get(VpnConnectionModel.LAN_TROUBLE));
            assertThat(on.get(VpnConnectionModel.LAN_TROUBLE)).as("step 1: no trouble").isNull();
            ids.remove(VpnConnectionModel.LAN_SETUP_KEY.getName());
            assertThat(ids.values()).as("step 1: every object made and kept").doesNotContainNull();
            assertThat(on.get(VpnConnectionModel.LAN_SETUP_KEY)).as("step 1: the used key deleted").isNull();
            assertThat((Integer) on.get(VpnConnectionModel.LAN_HOST)).as("step 1: on the router").isEqualTo(serverId);
            String scoped = host("incus exec " + CONTAINER + " -- sh -c " + HostShell.quote("netbird version;"
                + " netbird status | grep -E '^(Management|NetBird IP)'; cat /proc/sys/net/ipv4/ip_forward;"
                + " nft list table ip hohenheim_vpn_route; systemctl is-enabled hohenheim-vpn-route.service"));
            System.out.println("=== step 1: on the router -> " + scoped);
            assertThat(scoped).as("step 1: forwarding on, scoped to the range, kept across a restart")
                .contains("Management: Connected", "\n1\n", "chain forward", "policy drop;",
                    "iifname \"wt0\" ip daddr { 100.64.0.0/10, 192.168.77.0/24 } accept", "enabled");
            String prerouting = scoped.substring(scoped.indexOf("chain prerouting"));
            prerouting = prerouting.substring(0, prerouting.indexOf('}', prerouting.indexOf('}') + 1));
            assertThat(prerouting).as("step 1: the client's own accepts never reach the scope at prerouting")
                .doesNotContain("counter").contains("iifname \"wt0\" drop");
            Poll.until("the router is connected", Duration.ofMinutes(2), STEP, () -> peerConnected(
                String.valueOf((Object) on.get(VpnConnectionModel.LAN_PEER))));

            // 2. A device of the group reaches 192.168.77.10 on the router's local network, which Daystrom itself
            //    has no route to.
            String key = String.valueOf(VpnConnections.call(api -> api.post("/setup-keys", body("name", "vr2 device",
                "type", "one-off", "expires_in", 3600, "auto_groups", List.of(devices), "usage_limit", 1,
                "ephemeral", false))).get("key"));
            remoteGiving(key, "sh", "-c", HostShell.quote("read -r K && docker run -d --name " + DEVICE
                + " --cap-add NET_ADMIN --cap-add SYS_RESOURCE --device /dev/net/tun -e NB_SETUP_KEY=\"$K\""
                + " -v " + CA + ":/vr2-ca.pem:ro -e SSL_CERT_FILE=/vr2-ca.pem"
                + " -e NB_MANAGEMENT_URL=" + api + " -e NB_HOSTNAME=" + DEVICE + " netbirdio/netbird:"
                + VpnLanRoute.CLIENT_VERSION + " >/dev/null"));
            Poll.until("the device reaches " + TARGET, Duration.ofMinutes(3), STEP,
                () -> deviceAsks().contains("vr2-reached"));
            System.out.println("=== step 2: " + TARGET + ":8080 answered the device: " + deviceAsks().strip());
            assertThat(host("ping -c1 -W1 " + TARGET + " >/dev/null 2>&1 && echo reached || echo unreached"))
                .as("step 2: Daystrom itself does not reach it").isEqualTo("unreached");

            // 3. Taken back: the device reaches nothing there, the VPN holds nothing of it, and the router no client,
            //    no repository, no scope and forwarding off as it was found.
            VpnConnections.save("https://" + API_HOST, null, null, null,
                new VpnLanRoute.Choice(false, null, null, null));
            assertThat(VpnWayIns.awaitIdle(Duration.ofMinutes(3))).as("step 3: the round settled").isTrue();
            Row off = stored();
            assertThat(VpnConnectionModel.lanMade().stream().map(field -> (Object) off.get(field)).toList())
                .as("step 3: no id kept (" + off.get(VpnConnectionModel.LAN_LEFT_TROUBLE) + ")").containsOnlyNulls();
            assertThat(off.get(VpnConnectionModel.LAN_HOST)).as("step 3: touched nowhere").isNull();
            assertThat(off.get(VpnConnectionModel.LAN_LEFT)).as("step 3: no down owed").isNull();
            Poll.until("the device no longer reaches " + TARGET, Duration.ofMinutes(2), STEP,
                () -> !deviceAsks().contains("vr2-reached"));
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
                + " /etc/systemd/system/hohenheim-vpn-route.service /etc/apt/keyrings/hohenheim-netbird.asc 2>&1"
                + " | grep -c 'No such file'; nft list table ip hohenheim_vpn_route >/dev/null 2>&1 && echo table"
                + " || echo no-table; cat /proc/sys/net/ipv4/ip_forward"));
            System.out.println("=== step 3: on the router -> " + router.replace('\n', ' '));
            assertThat(router).as("step 3: no client, its state, repository, key, unit and table gone, forwarding off")
                .isEqualTo("no-client\n4\nno-table\n0");
        });
    }

    private static Row stored() {
        return Objects.requireNonNull(Models.get(VpnConnectionModel.class).findById(VpnConnectionModel.SINGLETON_ID));
    }

    private static boolean peerConnected(String id) {
        return VpnConnections.call(api -> api.getList("/peers").stream().anyMatch(peer -> peer instanceof Map<?, ?> one
            && id.equals(one.get("id")) && Boolean.TRUE.equals(one.get("connected"))));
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
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(api + exchange.getRequestURI()))
            .timeout(Duration.ofSeconds(20)).method(exchange.getRequestMethod(), sent.length == 0
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(sent));
        for (String header : List.of("Authorization", "Content-Type", "Accept")) {
            String value = exchange.getRequestHeaders().getFirst(header);
            if (value != null) request.header(header, value);
        }
        try {
            HttpResponse<byte[]> answer = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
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
