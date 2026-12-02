package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.instance.NamedVolumeSettings;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.FreePorts;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Retry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Public port publishing against a REAL daemon, asserting KERNEL facts: the safe
 * default binds loopback only (and a non-loopback connect FAILS), a declared public
 * port is genuinely reachable from a non-loopback address, UDP works through the
 * pre-allocation strategy (record-after cannot see UDP at all), the pre-allocated
 * number survives stop/redeploy, and a fixed-port conflict is refused by the ledger
 * with the second container never created.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class PublicPortLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final Path SOCKET = Path.of(DockerClient.DEFAULT_SOCKET);

    /** HTTP attempts: every 400 ms, 20 at most, again after any I/O failure or a blank answer. */
    private static final Retry HTTP_ATTEMPTS = Retry.of(Backoff.fixed(Duration.ofMillis(400)), 20)
        .judgedBy(failure -> failure instanceof IOException ? Retry.Verdict.AGAIN : Retry.Verdict.FINAL);

    /** Datagram exchanges: every 300 ms, 20 at most, again only after an unanswered one. */
    private static final Retry UDP_EXCHANGES = Retry.of(Backoff.fixed(Duration.ofMillis(300)), 20)
        .judgedBy(failure -> failure instanceof SocketTimeoutException
            ? Retry.Verdict.AGAIN : Retry.Verdict.FINAL);

    private static SqlDatasource datasource;
    private static PrivateNetns netns;

    @BeforeAll
    static void setUp() throws Exception {
        // ONE database per test class: the controller identity (and therefore every
        // daemon resource name) resolves through the CURRENT datasource, and a Db scope
        // is thread-local -- so a second, unregistered database would hand any
        // thread-hopping work a different controller's token than the records came from.
        datasource = APP.database();
        netns = PrivateNetns.installEnforcing();
    }

    @AfterAll
    static void tearDown() {
        PrivateNetns.uninstall(netns);
        netns = null;
    }

    @Test
    void loopbackDefaultHoldsAndPublicMustBeDeclared() throws Exception {
        DockerClient docker = requireDaemon("nginx:alpine");
        InetAddress outside = nonLoopbackAddress();

        Db.run(datasource, () -> {
            HostFixtures.admitLocal();
            InstanceService service = new InstanceService();

            // ---- the safe default: NOTHING declared beyond a container port --------
            Map<String, Object> defaults = new LinkedHashMap<>();
            defaults.put("image", "nginx");
            defaults.put("tag", "alpine");
            defaults.put("container_port", 80);
            int quietId = instanceRecord("port-default", defaults);
            String quietHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, quietId);

            // ---- the declared public workload --------------------------------------
            Map<String, Object> declared = new LinkedHashMap<>();
            declared.put("image", "nginx");
            declared.put("tag", "alpine");
            declared.put("container_port", 80);
            declared.put("port_exposure", "public");
            int publicId = instanceRecord("port-public", declared);
            String publicHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, publicId);

            try {
                // 1. SAFE DEFAULT: deploy publishes on 127.0.0.1 -- asserted off the
                //    DAEMON's own inspect, never off the spec we sent.
                InstanceStatus quiet = service.deploy(quietId);
                assertThat(quiet.publishedPort())
                    .as("step 1: the default publication exists").isNotNull();
                assertThat(quiet.publishedBind())
                    .as("step 1: the DAEMON reports a loopback bind for the undeclared"
                        + " workload")
                    .isEqualTo("127.0.0.1");
                assertThat(hostBinding(docker, quietHandle, "80/tcp"))
                    .as("step 1: the raw inspect binding is 127.0.0.1")
                    .startsWith("127.0.0.1:");
                Row quietClaim = onlyClaimOf(quietId);
                assertThat((String) quietClaim.get(PortAllocationModel.HOST_IP))
                    .as("step 1: the ledger row records the loopback bind")
                    .isEqualTo("127.0.0.1");
                assertThat(PortLedger.isPreallocated(quietClaim))
                    .as("step 1: the default rides record-after, not pre-allocation")
                    .isFalse();

                // 2. Loopback answers; the SAME port on a non-loopback address REFUSES.
                assertThat(httpGet(InetAddress.getLoopbackAddress(), quiet.publishedPort()))
                    .as("step 2: the workload answers over loopback")
                    .contains("nginx");
                Throwable refused = catchThrowable(
                    () -> connectOnce(outside, quiet.publishedPort()));
                assertThat(refused)
                    .as("step 2: connecting to the loopback-bound port from a"
                        + " non-loopback address (" + outside.getHostAddress() + ") FAILS")
                    .isInstanceOf(IOException.class);

                // 3. DECLARED PUBLIC: the claim is PRE-ALLOCATED (mode-stamped,
                //    whole-host bind, inside the configured window) and the daemon
                //    bound exactly it on 0.0.0.0.
                InstanceStatus exposed = service.deploy(publicId);
                Row publicClaim = onlyClaimOf(publicId);
                assertThat(PortLedger.isPreallocated(publicClaim))
                    .as("step 3: the public claim carries the pre-allocation mode")
                    .isTrue();
                assertThat((String) publicClaim.get(PortAllocationModel.HOST_IP))
                    .as("step 3: the public claim is the whole-host bind")
                    .isEqualTo("");
                int claimedPort = publicClaim.get(PortAllocationModel.PORT);
                assertThat(claimedPort)
                    .as("step 3: the number came from the pre-allocation window")
                    .isBetween(30000, 31999);
                assertThat(exposed.publishedPort())
                    .as("step 3: the daemon bound the CLAIMED number")
                    .isEqualTo(claimedPort);
                assertThat(exposed.publishedBind())
                    .as("step 3: the daemon reports the public bind")
                    .isEqualTo("0.0.0.0");

                // 4. The declared public port is GENUINELY reachable from outside
                //    loopback, answering the workload's response.
                assertThat(httpGet(outside, claimedPort))
                    .as("step 4: the public port answers on " + outside.getHostAddress())
                    .contains("nginx");

                // 5. STOP keeps the reservation (the stable number is the point);
                //    REDEPLOY binds the SAME number again and it answers again.
                service.stop(publicId);
                Row kept = onlyClaimOf(publicId);
                assertThat(kept.get(PortAllocationModel.PORT).equals(claimedPort)
                        && !PortLedger.isReleasing(kept))
                    .as("step 5: the pre-allocated claim survives the stop, held")
                    .isTrue();
                InstanceStatus again = service.deploy(publicId);
                assertThat(again.publishedPort())
                    .as("step 5: redeploy binds the SAME pre-allocated number")
                    .isEqualTo(claimedPort);
                assertThat(httpGet(outside, claimedPort))
                    .as("step 5: and it answers again")
                    .contains("nginx");

                // 6. DESTROY releases the reservation with the workload.
                service.destroy(publicId);
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, publicId))
                    .as("step 6: destroy releases the pre-allocated claim")
                    .isEmpty();
            } catch (IOException e) {
                throw new RuntimeException(e);
            } finally {
                quietDestroy(service, quietId);
                quietDestroy(service, publicId);
                quietRemoveVolume(docker, quietHandle);
                quietRemoveVolume(docker, publicHandle);
            }
        });
    }

    @Test
    void udpReachesTheWorkloadThroughPreallocation() throws Exception {
        DockerClient docker = requireDaemon(TestImages.ALPINE);
        InetAddress outside = nonLoopbackAddress();

        Db.run(datasource, () -> {
            HostFixtures.admitLocal();
            InstanceService service = new InstanceService();
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("image", TestImages.ALPINE);
            settings.put("command", "sh /udp-pong.sh");
            settings.put("container_port", 5000);
            settings.put("port_protocol", "udp");
            settings.put("port_exposure", "public");
            int id = instanceRecord("port-udp", settings);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            // The responder script rides the config-file staging lane (create -> stage
            // -> start), because the settings command is whitespace-split and cannot
            // carry a shell one-liner itself.
            Row script = Models.get(InstanceFileModel.class).createEmptyRow();
            script.set(InstanceFileModel.INSTANCE_ID, id);
            script.set(InstanceFileModel.CONTAINER_PATH, "/udp-pong.sh");
            script.set(InstanceFileModel.CONTENT,
                "while true; do echo PONG | nc -u -l -p 5000 -w 1; done\n");
            script.set(InstanceFileModel.MODE, "0755");
            Models.get(InstanceFileModel.class).save(script);

            try {
                // 1. Deploy: the UDP claim is pre-allocated and HELD in the ledger.
                InstanceStatus status = service.deploy(id);
                Row claim = onlyClaimOf(id);
                assertThat((String) claim.get(PortAllocationModel.PROTOCOL))
                    .as("step 1: the ledger holds a UDP claim").isEqualTo("udp");
                assertThat(PortLedger.isPreallocated(claim))
                    .as("step 1: acquired through the PRE-ALLOCATION strategy --"
                        + " record-after cannot see UDP at all")
                    .isTrue();
                int port = claim.get(PortAllocationModel.PORT);
                assertThat(status.publishedPort())
                    .as("step 1: the daemon bound the claimed UDP port")
                    .isEqualTo(port);

                // 2. The daemon's OWN inspect shows the udp key bound 0.0.0.0.
                assertThat(hostBinding(docker, handle, "5000/udp"))
                    .as("step 2: the raw inspect binding is 0.0.0.0:" + port + "/udp")
                    .isEqualTo("0.0.0.0:" + port);

                // 3. A datagram from a NON-LOOPBACK address reaches the workload and
                //    its answer comes back -- reachability, not bookkeeping.
                assertThat(udpExchange(outside, port, "ping"))
                    .as("step 3: the UDP workload answered from outside loopback")
                    .isEqualTo("PONG");
            } catch (IOException e) {
                throw new RuntimeException(e);
            } finally {
                quietDestroy(service, id);
                quietRemoveVolume(docker, handle);
            }
        });
    }

    @Test
    void fixedPortConflictIsRefusedByTheLedgerBeforeAnyContainer() throws Exception {
        DockerClient docker = requireDaemon("nginx:alpine");
        int fixedPort = FreePorts.tcpAndUdp();

        Db.run(datasource, () -> {
            HostFixtures.admitLocal();
            int localId = HostModel.localHostId();
            InstanceService service = new InstanceService();
            Map<String, Object> first = new LinkedHashMap<>();
            first.put("image", "nginx");
            first.put("tag", "alpine");
            first.put("container_port", 80);
            first.put("port_exposure", "public");
            first.put("host_port", fixedPort);
            int winnerId = instanceRecord("port-fixed-winner", first);
            Map<String, Object> second = new LinkedHashMap<>(first);
            int loserId = instanceRecord("port-fixed-loser", second);
            String loserHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, loserId);

            try {
                // 1. The first deploy claims and binds the declared fixed port.
                InstanceStatus won = service.deploy(winnerId);
                assertThat(won.publishedPort())
                    .as("step 1: the winner bound the declared fixed port")
                    .isEqualTo(fixedPort);

                // 2. The second deploy is REFUSED with the NAMED holder; the ledger
                //    still carries exactly ONE row for the tuple (rows, not logs).
                Throwable refused = catchThrowable(() -> service.deploy(loserId));
                assertThat(refused)
                    .as("step 2: the rival deploy is refused")
                    .isInstanceOf(Violations.class);
                assertThat(String.valueOf(((Violations) refused).all().get(0)
                        .message().args().asMap().get("holder")))
                    .as("step 2: the refusal names the holding instance")
                    .contains("port-fixed-winner");
                List<Row> rows = Models.get(PortAllocationModel.class).find()
                    .where(PortAllocationModel.HOST_ID.eq(localId))
                    .and(PortAllocationModel.PORT.eq(fixedPort))
                    .all();
                assertThat(rows)
                    .as("step 2: exactly one ledger row holds the contested port")
                    .hasSize(1);
                assertThat((Integer) rows.get(0).get(PortAllocationModel.OWNER_ID))
                    .isEqualTo(winnerId);

                // 3. The loser's container was NEVER created: the claim precedes create,
                //    so the refusal leaves no daemon state behind.
                Throwable inspect = catchThrowable(() -> docker.inspectContainer(loserHandle));
                assertThat(inspect)
                    .as("step 3: the refused deploy created no container")
                    .isInstanceOf(DockerClient.ApiException.class);
                assertThat(((DockerClient.ApiException) inspect).isNotFound())
                    .as("step 3: the daemon answers 404 for the loser's handle")
                    .isTrue();
            } finally {
                quietDestroy(service, winnerId);
                quietDestroy(service, loserId);
                quietRemoveVolume(docker, ControllerScope.handle(ControllerScope.KIND_INSTANCE, winnerId));
                quietRemoveVolume(docker, loserHandle);
            }
        });
    }

    /**
     * (R16 B1) A container whose configuration leaves the host port to the daemon ({@code "HostPort":""}, as an older
     * build created every record-after workload once) and whose named volumes are not moved: a reboot's reconcile, a
     * crash's automatic restart and a power restart each make it again on the port it was recorded on, from the image
     * it ran, and it answers there.
     */
    @Test
    void aContainerMadeWithoutAHostPortComesBackOnItsRecordedPort() throws Exception {
        DockerClient docker = requireDaemon("nginx:alpine");

        Db.run(datasource, () -> {
            HostFixtures.admitLocal();
            InstanceService service = new InstanceService();
            Map<String, Object> plain = new LinkedHashMap<>();
            plain.put("image", "nginx");
            plain.put("tag", "alpine");
            plain.put("container_port", 80);
            Map<String, Object> unmoved = new LinkedHashMap<>(plain);
            unmoved.put(NamedVolumeSettings.KEY, Map.of("html", "/usr/share/nginx/html"));
            int appId = instanceRecord("port-left-to-daemon", plain);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, appId);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART).updateAll();
            // A stop outside Hohenheim is seen by whichever comes first: the console watch's crash restart or the
            // reconcile's; both bring it up through the same start. The flap window is narrowed: these are no loop.
            Map<String, IoStep> starts = new LinkedHashMap<>();
            starts.put("reboot reconcile", () -> {
                docker.stopContainer(handle, 10);
                new InstanceStatusReconciler().reconcile(appId);
            });
            starts.put("crash restart", () -> {
                docker.stopContainer(handle, 0);
                new InstanceStatusReconciler().reconcile(appId);
            });
            starts.put("power restart", () -> service.restart(appId, DeployTrigger.MANUAL));
            InstanceConsoles.overrideTimingsForTest(null, 1L);
            try {
                for (Map.Entry<String, IoStep> start : starts.entrySet()) {
                    String step = "step " + start.getKey();
                    // 1. Made as the older build made it: its first create asks for no host port, and the port the
                    //    daemon picked is recorded as its claim. Then its named volume is what the record keeps.
                    saveSettings(appId, plain);
                    PortLedger.releaseOwnerObserved(InstanceModel.MODEL_ID, appId);
                    service.deploy(appId);
                    assertThat(createdHostPort(docker, handle, "80/tcp"))
                        .as(step + ": the container leaves its host port to the daemon").isEmpty();
                    int recorded = onlyClaimOf(appId).get(PortAllocationModel.PORT);
                    String image = String.valueOf(docker.inspectContainer(handle).get("Image"));
                    saveSettings(appId, unmoved);

                    // 2. Started again by each path, it is made again on its recorded port, from that image.
                    start.getValue().run();
                    BACK.run(() -> {
                        if (!InstanceModel.STATUS_RUNNING.equals(Models.get(InstanceModel.class).findById(appId)
                                .get(InstanceModel.STATUS))
                                || !String.valueOf(recorded).equals(createdHostPort(docker, handle, "80/tcp"))) {
                            throw new IOException("not made again on its port yet");
                        }
                        return hostBinding(docker, handle, "80/tcp");
                    });
                    assertThat(List.of(createdHostPort(docker, handle, "80/tcp"),
                            hostBinding(docker, handle, "80/tcp"),
                            String.valueOf(docker.inspectContainer(handle).get("Image"))))
                        .as(step + ": THE ASSERTION, made again on its recorded port from the image it ran")
                        .containsExactly(String.valueOf(recorded), "127.0.0.1:" + recorded, image);
                    assertThat(httpGet(InetAddress.getLoopbackAddress(), recorded))
                        .as(step + ": it answers on its recorded port").contains("nginx");
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                InstanceConsoles.overrideTimingsForTest(null, null);
                quietDestroy(service, appId);
                try {
                    docker.removeVolume(handle + "-vol-html", true);
                } catch (IOException | RuntimeException ignored) {
                    // already gone with the container
                }
            }
        });
    }

    /** A step of a start path that talks to the daemon. */
    @FunctionalInterface
    private interface IoStep {
        void run() throws Exception;
    }

    /** Waits for an automatic restart: every 500 ms, 40 at most. */
    private static final Retry BACK = Retry.of(Backoff.fixed(Duration.ofMillis(500)), 40)
        .judgedBy(failure -> failure instanceof IOException ? Retry.Verdict.AGAIN : Retry.Verdict.FINAL);

    private static void saveSettings(int instanceId, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        Models.get(InstanceModel.class).save(row);
    }

    /** The host port the container's own configuration asks for ({@code HostConfig.PortBindings}), as written. */
    private static String createdHostPort(DockerClient docker, String handle, String portKey) throws IOException {
        Object bindings = docker.inspectContainer(handle).get("HostConfig") instanceof Map<?, ?> hostConfig
            && hostConfig.get("PortBindings") instanceof Map<?, ?> byPort ? byPort.get(portKey) : null;
        if (bindings instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> binding) {
            return String.valueOf(binding.get("HostPort"));
        }
        throw new IOException("Container " + handle + " was created with no " + portKey + " binding");
    }

    // -- fixtures and probes ---------------------------------------------------

    private static int instanceRecord(String name, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static Row onlyClaimOf(int instanceId) {
        List<Row> claims = PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId);
        assertThat(claims)
            .as("instance #" + instanceId + " holds exactly one port claim")
            .hasSize(1);
        return claims.get(0);
    }

    /** The daemon's own "HostIp:HostPort" for one inspect port key, or a loud failure. */
    private static String hostBinding(DockerClient docker, String handle, String portKey)
            throws IOException {
        Map<String, Object> inspect = docker.inspectContainer(handle);
        Object ports = inspect.get("NetworkSettings") instanceof Map<?, ?> ns
            ? ns.get("Ports") : null;
        Object bindings = ports instanceof Map<?, ?> map ? map.get(portKey) : null;
        if (bindings instanceof List<?> list && !list.isEmpty()
                && list.get(0) instanceof Map<?, ?> binding) {
            return binding.get("HostIp") + ":" + binding.get("HostPort");
        }
        throw new IOException("Container " + handle + " publishes no " + portKey
            + " binding; ports = " + ports);
    }

    /**
     * The machine's PRIMARY non-loopback IPv4 -- the "outside" vantage point, resolved
     * from the default route (a connectionless UDP "connect" performs route selection
     * without sending a packet). Interface-enumeration order was the old pick and is
     * not stable under a parallel suite: Docker bridge interfaces come and go, and a
     * transient bridge gateway chosen as the vantage point blackholes every probe.
     * Falls back to enumeration on hosts with no default route.
     */
    private static InetAddress nonLoopbackAddress() throws IOException {
        try (DatagramSocket probe = new DatagramSocket()) {
            probe.connect(InetAddress.getByName("192.0.2.1"), 53);
            InetAddress routed = probe.getLocalAddress();
            if (routed instanceof Inet4Address && !routed.isLoopbackAddress()
                    && !routed.isAnyLocalAddress()) {
                return routed;
            }
        } catch (IOException ignored) {
            // no default route: fall through to enumeration
        }
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        while (interfaces.hasMoreElements()) {
            NetworkInterface candidate = interfaces.nextElement();
            if (!candidate.isUp() || candidate.isLoopback()) {
                continue;
            }
            Enumeration<InetAddress> addresses = candidate.getInetAddresses();
            while (addresses.hasMoreElements()) {
                InetAddress address = addresses.nextElement();
                if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                    return address;
                }
            }
        }
        throw new IOException("This machine has no non-loopback IPv4 address to test with");
    }

    /** One TCP connect attempt with a short timeout; throws when nothing listens. */
    private static void connectOnce(InetAddress address, int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 1_500);
        }
    }

    /**
     * Minimal HTTP GET as a bounded poll: retried on connect/read failures AND on a
     * BLANK body -- the daemon-side proxy accepts as soon as the port is published and
     * drops the relayed connection while the workload is still starting, which reads
     * as a clean empty response, not an IOException. Still fails loudly after the
     * deadline (throws the last error, or returns the empty body for the assertion).
     */
    private static String httpGet(InetAddress address, int port) throws IOException {
        try {
            return HTTP_ATTEMPTS.run(() -> {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(address, port), 1_500);
                    socket.setSoTimeout(3_000);
                    socket.getOutputStream().write(
                        ("GET / HTTP/1.0\r\nHost: test\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    String body = new String(socket.getInputStream().readAllBytes(),
                        StandardCharsets.UTF_8);
                    if (body.isBlank()) {
                        throw new BlankAnswer(body);
                    }
                    return body;
                }
            });
        } catch (BlankAnswer blank) {
            return blank.body;
        } catch (IOException last) {
            // Name the vantage point: a bare "Connect timed out" hides WHICH address
            // never answered, and that is the first diagnostic question.
            throw new IOException("no HTTP answer from " + address.getHostAddress() + ":"
                + port + " within the poll deadline", last);
        }
    }

    /** A relayed connection that closed without a word: retried like any I/O failure. */
    private static final class BlankAnswer extends IOException {

        private final String body;

        BlankAnswer(String body) {
            super("the relayed connection answered a blank body");
            this.body = body;
        }
    }

    /** Send one datagram and await the reply, retried (the responder loops per second). */
    private static String udpExchange(InetAddress address, int port, String payload)
            throws IOException {
        return UDP_EXCHANGES.run(() -> {
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setSoTimeout(1_500);
                byte[] request = (payload + "\n").getBytes(StandardCharsets.UTF_8);
                socket.send(new DatagramPacket(request, request.length, address, port));
                byte[] buffer = new byte[512];
                DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
                socket.receive(reply);
                return new String(reply.getData(), 0, reply.getLength(),
                    StandardCharsets.UTF_8).trim();
            }
        });
    }

    private static DockerClient requireDaemon(String image) {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, image);
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: the instance tier refuses to deploy unprotected");
        return docker;
    }

    private static void quietDestroy(InstanceService service, int instanceId) {
        try {
            service.destroy(instanceId);
        } catch (RuntimeException ignored) {
            // best-effort cleanup; the assertions above are the test
        }
    }

    private static void quietRemoveVolume(DockerClient docker, String handle) {
        try {
            docker.removeVolume(handle + "-vol-data", true);
        } catch (IOException | RuntimeException ignored) {
            // these instances declare no volumes; remove is pure belt-and-braces
        }
    }
}
