package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramSocket;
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
 * The VPN's way in on a REAL NetBird and the REAL Docker and Incus daemons of one machine: a ticked network on a
 * connection that opens networks gets its group, setup key, network with the way in as routing peer, range resource
 * and nameserver group, and its way in joins the VPN; a device the operator lets reach it reaches an app there by its
 * name; unticked, the reach and every object are gone.
 *
 * AIDEV-NOTE: the test NetBird is a netbird-server in the Incus container b1b-nbsrv at 198.51.100.10 (a documentation
 * block, so the way in's open egress, which refuses private ranges, reaches it), its API published on the machine at
 * port 18081 and relayed here over TLS under {@link #API_HOST}; the device is a plain NetBird client container. Both
 * are this test's fixtures on Daystrom, made beside it and removed after the wave (b1b- prefix).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real NetBird, Incus and Docker host; runs only when asked for by class
class VpnWayInLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String INCUS = "live-b1b-incus";
    private static final String DOCKER = "live-b1b-docker";
    private static final String NETWORK = "b1b-lab";
    private static final String API_HOST = "vpn.b1b.test";
    private static final int API_PORT = 18081;
    private static final String MANAGEMENT = "http://198.51.100.10:8081";
    private static final String DEVICE = "b1b-device";
    private static final String DEVICE_GROUP = "b1b-devices";
    private static final int INSIDE_PORT = 15355;
    private static final Duration STEP = Duration.ofSeconds(3);
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String enrolledFingerprint;
    private static DnsServer inside;
    private static HttpsServer relay;
    private static OutboundTlsStub route;
    private static String machine;
    private static final List<Integer> made = new ArrayList<>();
    private static final List<String> vpnMade = new ArrayList<>();
    private static String savedBind;
    private static Integer savedPort;
    private static Boolean savedNftables;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        Db.run(datasource, () -> {
            enrolledFingerprint = remote.enrollThroughProduct(INCUS, "hohenheim-live-b1b");
            remote.enrol(DOCKER);
            remote.enrollSshLaneThroughProduct(DOCKER);
            Row docker = Models.get(HostModel.class).findByName(DOCKER);
            docker.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
            docker.set(HostModel.MODE, HostModel.MODE_SSH);
            docker.set(HostModel.INCUS_URL, null);
            Models.get(HostModel.class).save(docker);
            remote.admitThroughProduct(DOCKER);
            String target = Models.get(HostModel.class).findByName(DOCKER).get(HostModel.SSH_TARGET);
            String host = target.substring(target.indexOf('@') + 1);
            machine = host.lastIndexOf(':') > 0 ? host.substring(0, host.lastIndexOf(':')) : host;
        });
        String bind;
        try (DatagramSocket probe = new DatagramSocket()) {
            probe.connect(new InetSocketAddress(machine, 53));
            bind = probe.getLocalAddress().getHostAddress();
        }
        savedBind = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_BIND);
        savedPort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_PORT);
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_BIND, bind);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, INSIDE_PORT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        inside = DnsServer.startInsideIfConfigured();
        relay = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        route = OutboundFixture.routeTls(API_HOST, relay.getAddress().getPort());
        relay.setHttpsConfigurator(new HttpsConfigurator(route.serverContext()));
        relay.createContext("/api/", VpnWayInLiveTest::forward);
        relay.start();
        VpnWayIns.overrideManagementForTest(MANAGEMENT);
    }

    @AfterAll
    static void tearDown() {
        if (datasource != null) {
            Db.run(datasource, () -> {
                quietly("the device", () -> host("docker rm -f " + DEVICE + " >/dev/null 2>&1; true"));
                if (VpnConnections.stored() != null) {
                    quietly("the VPN's objects", () -> VpnConnections.call(api -> {
                        // The device's key holds the device group, so it goes first.
                        for (Object key : api.getList("/setup-keys")) {
                            if (key instanceof Map<?, ?> one && "b1b device".equals(one.get("name"))) {
                                api.delete("/setup-keys/" + one.get("id"));
                            }
                        }
                        for (String path : vpnMade) {
                            try {
                                api.delete(path);
                            } catch (RuntimeException gone) {
                                System.out.println("=== cleanup: " + path + " -> " + gone.getMessage());
                            }
                        }
                        for (Object peer : api.getList("/peers")) {
                            String name = peer instanceof Map<?, ?> one ? String.valueOf(one.get("name")) : "";
                            if (name.startsWith("b1b-") || name.startsWith("way-in-b1b")) {
                                api.delete("/peers/" + ((Map<?, ?>) peer).get("id"));
                            }
                        }
                        return null;
                    }));
                }
                for (Row network : Models.get(NetworkModel.class).find().all()) {
                    quietly("network " + network.get(NetworkModel.NAME), () -> {
                        network.set(NetworkModel.VPN, false);
                        Models.get(NetworkModel.class).save(network);
                        VpnWayIns.awaitIdle(Duration.ofMinutes(1));
                    });
                }
                quietly("the connection", () -> {
                    if (VpnConnections.stored() != null) {
                        VpnConnections.save("https://" + API_HOST, null, null, false);
                    }
                });
                for (Integer app : made) {
                    quietly("app " + app, () -> new InstanceService().destroy(app));
                }
                for (Row network : Models.get(NetworkModel.class).find().all()) {
                    for (Row member : Models.get(NetworkMemberModel.class).findOf(network.get(NetworkModel.ID))) {
                        OwnNetworks.deleteForInstance(member.get(NetworkMemberModel.INSTANCE_ID));
                    }
                    Models.get(NetworkModel.class).delete(network);
                }
                Row connection = Models.get(VpnConnectionModel.class).findById(VpnConnectionModel.SINGLETON_ID);
                if (connection != null) Models.get(VpnConnectionModel.class).delete(connection);
            });
        }
        VpnWayIns.overrideManagementForTest(null);
        if (relay != null) relay.stop(0);
        if (route != null) route.close();
        if (inside != null) inside.stop();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_BIND, savedBind);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, savedPort);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        if (remote != null) {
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
    }

    @Test
    void aDeviceReachesAnAppThroughTheWayInUntilTheNetworkIsUnticked() {
        Db.run(datasource, () -> {
            int incus = Models.get(HostModel.class).findByName(INCUS).get(HostModel.ID);
            int docker = Models.get(HostModel.class).findByName(DOCKER).get(HostModel.ID);
            Row network = Models.get(NetworkModel.class).createEmptyRow();
            network.set(NetworkModel.SERVER_ID, incus);
            network.set(NetworkModel.NAME, NETWORK);
            Models.get(NetworkModel.class).save(network);
            int networkId = network.get(NetworkModel.ID);
            int web = app("b1b-web", docker, Map.of("image", "alpine", "tag", "3.22", "command",
                "sh -c \"while true; do echo b1b-reached | nc -l -p 8080; done\""));
            Row member = Models.get(NetworkMemberModel.class).createEmptyRow();
            member.set(NetworkMemberModel.NETWORK_ID, networkId);
            member.set(NetworkMemberModel.INSTANCE_ID, web);
            member.set(NetworkMemberModel.TAKES_WAY_OUT, true);
            Models.get(NetworkMemberModel.class).save(member);
            new InstanceService().deploy(web);
            OwnNetworkState state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(networkId));
            OwnNetworkState.Member webMember = state.members().stream().filter(one -> one.instanceId() == web)
                .findFirst().orElseThrow();
            String webName = state.nameOf(webMember);
            String webAddress = webMember.address();

            // 1. Connected with networks opened, the tick makes the network's objects in the VPN and its way in,
            //    which joins the VPN in its own group from its key.
            String pat = host("cat /root/b1b-nb/pat.txt");
            VpnConnections.save("https://" + API_HOST, Secret.of(pat), null, true);
            tick(networkId, true);
            assertThat(VpnWayIns.awaitIdle(Duration.ofMinutes(5))).as("step 1: the round settled").isTrue();
            Row ticked = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
            Map<String, String> ids = new LinkedHashMap<>();
            NetworkModel.vpnMade().forEach(field -> ids.put(field.getName(), ticked.get(field)));
            System.out.println("=== step 1: made in the VPN -> " + ids);
            assertThat(ids.values()).as("step 1: every object made and kept").doesNotContainNull();
            Integer wayIn = VpnWayIns.wayInOf(networkId);
            assertThat(wayIn).as("step 1: the way in").isNotNull();
            String group = ids.get("vpn_group");
            Poll.until("the way in joins the VPN", Duration.ofMinutes(3), STEP, () -> peersIn(group, true) == 1);

            // 2. The operator lets a device group reach the network's range; the device reaches the app by its name
            //    through the way in, and the page's reach reads that group and that device.
            String devices = String.valueOf(VpnConnections.call(api -> api.post("/groups",
                body("name", DEVICE_GROUP))).get("id"));
            vpnMade.add("/groups/" + devices);
            Map<?, ?> policy = VpnConnections.call(api -> api.post("/policies", body("name", "b1b device to lab",
                "enabled", true, "rules", List.of(body("name", "b1b device to lab", "enabled", true, "action", "accept",
                    "bidirectional", false, "protocol", "all", "sources", List.of(devices),
                    "destinationResource", body("id", ids.get("vpn_resource"), "type", "subnet"))))));
            vpnMade.addFirst("/policies/" + policy.get("id"));
            System.out.println("=== step 2: device -> " + host("K=$(curl -s -X POST -H \"Authorization: Token $(cat"
                + " /root/b1b-nb/pat.txt)\" -H 'Content-Type: application/json' http://" + machine + ":" + API_PORT
                + "/api/setup-keys -d '{\"name\":\"b1b device\",\"type\":\"one-off\",\"expires_in\":3600,"
                + "\"auto_groups\":[\"" + devices + "\"],\"usage_limit\":1,\"ephemeral\":false}' | python3 -c 'import"
                + " json,sys;print(json.load(sys.stdin)[\"key\"])') && docker run -d --name " + DEVICE
                + " --cap-add NET_ADMIN --cap-add SYS_RESOURCE --device /dev/net/tun -e NB_SETUP_KEY=\"$K\""
                + " -e NB_MANAGEMENT_URL=" + MANAGEMENT + " -e NB_HOSTNAME=" + DEVICE
                + " netbirdio/netbird:0.84.1 >/dev/null && echo started"));
            try {
                Poll.until("the device reaches " + webAddress, Duration.ofMinutes(3), STEP,
                    () -> deviceAsks(webAddress).contains("b1b-reached"));
                System.out.println("=== step 2: " + webAddress + " answered the device: b1b-reached");
                Poll.until("the device reaches " + webName, Duration.ofMinutes(2), STEP,
                    () -> deviceAsks(webName).contains("b1b-reached"));
            } catch (AssertionError unreached) {
                System.out.println("=== step 2 diagnosis: " + host("docker exec " + DEVICE + " sh -c "
                    + HostShell.quote("netbird status -d 2>&1 | head -60; ip route show table all 2>&1 | grep -v"
                    + " local | head -20; nslookup " + webName + " 2>&1 | tail -4") + "; docker ps --format"
                    + " '{{.Names}} {{.Status}}' | grep -i instance; true"));
                throw unreached;
            }
            System.out.println("=== step 2: " + webName + " answered the device: b1b-reached");
            VpnWayIns.keepAll();
            VpnWayIns.Reach reach = Objects.requireNonNull(VpnWayIns.reachOf(networkId), "step 2: its reach");
            assertThat(reach.groups()).as("step 2: by the device group").containsExactly(DEVICE_GROUP);
            assertThat(reach.devices()).as("step 2: one device, the way in left out").isEqualTo(1);

            // 3. Unticked, the reach is gone and so is every object made for it, in the VPN and on the machine.
            tick(networkId, false);
            assertThat(VpnWayIns.awaitIdle(Duration.ofMinutes(2))).as("step 3: the round settled").isTrue();
            Row unticked = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
            assertThat(NetworkModel.vpnMade().stream().map(field -> (Object) unticked.get(field)).toList())
                .as("step 3: no id kept").containsOnlyNulls();
            assertThat(VpnWayIns.wayInOf(networkId)).as("step 3: no way in").isNull();
            Poll.until("the device no longer reaches " + webName, Duration.ofMinutes(2), STEP,
                () -> !deviceAsks(webName).contains("b1b-reached"));
            List<String> left = VpnConnections.call(api -> {
                List<String> found = new ArrayList<>();
                found.addAll(idsIn(api.getList("/groups"), ids.get("vpn_group")));
                found.addAll(idsIn(api.getList("/setup-keys"), ids.get("vpn_setup_key")));
                found.addAll(idsIn(api.getList("/networks"), ids.get("vpn_network")));
                found.addAll(idsIn(api.getList("/dns/nameservers"), ids.get("vpn_nameserver_group")));
                for (Object peer : api.getList("/peers")) {
                    if (peer instanceof Map<?, ?> one && String.valueOf(one.get("name")).startsWith("way-in-")) {
                        found.add("peer " + one.get("name"));
                    }
                }
                return found;
            });
            System.out.println("=== step 3: left in the VPN of what was made -> " + left);
            assertThat(left).as("step 3: every object gone from the VPN").isEmpty();
            String containers = host("docker ps -a --format '{{.Names}}'");
            assertThat(containers).as("step 3: the way in is gone from the machine")
                .doesNotContain(ControllerScope.handle(ControllerScope.KIND_INSTANCE, wayIn));
            System.out.println("=== step 3: way-in container " + ControllerScope.handle(ControllerScope.KIND_INSTANCE,
                wayIn) + " gone; the device's ask of " + webName + " now answers \""
                + deviceAsks(webName).strip() + "\"");
        });
    }

    private static void tick(int networkId, boolean on) {
        Row row = Objects.requireNonNull(Models.get(NetworkModel.class).findById(networkId));
        row.set(NetworkModel.VPN, on);
        Models.get(NetworkModel.class).save(row);
    }

    private static int app(String name, int server, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, DockerContainerKind.ID.toString());
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        row.set(InstanceModel.HOST_ID, server);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        made.add(id);
        return id;
    }

    /** @return how many connected peers a group holds, as the VPN says */
    private static int peersIn(String group, boolean connected) {
        return VpnConnections.call(api -> {
            int count = 0;
            for (Object peer : api.getList("/peers")) {
                if (peer instanceof Map<?, ?> one && one.get("groups") instanceof List<?> groups
                        && groups.stream().anyMatch(each -> each instanceof Map<?, ?> g && group.equals(g.get("id")))
                        && (!connected || Boolean.TRUE.equals(one.get("connected")))) {
                    count++;
                }
            }
            return count;
        });
    }

    private static List<String> idsIn(List<?> objects, String id) {
        return objects.stream().filter(each -> each instanceof Map<?, ?> one && id.equals(one.get("id"))
            && !Boolean.TRUE.equals(one.get("revoked"))).map(each -> id).toList();
    }

    /** @return what the app's port answers the device by its name, empty when nothing answers */
    private static String deviceAsks(String name) {
        try {
            return remote.hostCommand("docker exec " + DEVICE + " sh -c " + HostShell.quote("nc -w 3 " + name
                + " 8080 </dev/null 2>/dev/null; true"));
        } catch (IOException notYet) {
            return "";
        }
    }

    private static Map<String, Object> body(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int at = 0; at + 1 < pairs.length; at += 2) map.put((String) pairs[at], pairs[at + 1]);
        return map;
    }

    /** Passes one API exchange on to the test NetBird's published port, as it came. */
    private static void forward(HttpExchange exchange) throws IOException {
        byte[] sent = exchange.getRequestBody().readAllBytes();
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://" + machine + ":" + API_PORT
                + exchange.getRequestURI())).timeout(Duration.ofSeconds(20))
            .method(exchange.getRequestMethod(), sent.length == 0 ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(sent));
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
