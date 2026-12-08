package be.elevenways.hohenheim.test.sandbox;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.WorkloadNetworks;
import be.elevenways.hohenheim.server.sandbox.SandboxKeys;
import be.elevenways.hohenheim.server.sandbox.SandboxStreamBound;
import be.elevenways.hohenheim.server.sandbox.Sandboxes;
import be.elevenways.hohenheim.server.security.TenantNetworkRanges;
import be.elevenways.hohenheim.server.security.WorkloadNetwork;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An app's task sandboxes on the REAL Docker daemon of the primary live host, through a running Hohenheim and the
 * app's own key: the key file in the app's own release, that release's isolation read back from the live host's own
 * kernel (a public address reached, every private range dropped), the sandbox door's accept in that kernel (one
 * network reaches the door, no other port and no other network), what the kernel and the daemon enforce on a sandbox
 * (no network, no app data or Docker socket, nothing written outside /work, links, pipes and devices never read or
 * replaced, a fork bomb, a memory hog, a full /work, a background process outliving its command, a streamed command
 * whose reader stops), the idle sweep and the app's trash, with the latencies printed.
 *
 * AIDEV-NOTE: the sandbox image is the live host's own alpine:3.20, pinned by the digest the daemon reports, so nothing
 * is pulled; every container and volume it makes is the product's (ControllerScope sandbox handles), and the class
 * withdraws them all and checks the daemon holds none of them before it ends. The app's own image is a busybox
 * answerer loaded on the host as a non-root user (TestImages.loadNonRootHttpServer), removed again at the end.
 *
 * AIDEV-NOTE: the app's release is isolated in the live host's OWN kernel (nftables on, its ssh lane's applier), never
 * in a private netns on the controller: a rule is only evidence when it is the kernel the app runs under that holds
 * it. The main URL is this controller's served app on the address the live host reaches it on, a private LAN address,
 * so the app on a linked server is handed a main URL its own forward chain drops: step 1d asserts that rule, not a
 * call the policy refuses by design.
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real remote Docker daemon; runs via `zenit-dev test --all`
class SandboxLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Unique per live class: the authorized_keys sweep is keyed on this name. */
    private static final String HOST = "sb1b-live-sandbox";
    private static final String PREFIX = "sb1b-";
    private static final String IMAGE = "alpine:3.20";
    private static final String APP_IMAGE = PREFIX + "live-app:latest";
    private static final int APP_UID = 1000;

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String savedImages;
    private static Boolean savedNftables;
    private static String savedMainUrl;
    private static String mainUrl;
    private static Integer appId;
    private static String key;
    private static final List<Integer> made = new ArrayList<>();
    private static DockerClient docker;

    @BeforeAll
    static void setUp() throws IOException {
        remote = LiveIncusHost.requireSshLane();
        datasource = APP.database();
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        String machine = machine();
        try (DatagramSocket probe = new DatagramSocket()) {
            probe.connect(new InetSocketAddress(machine, 22));
            mainUrl = "http://" + probe.getLocalAddress().getHostAddress() + ":" + URI.create(APP.baseUrl()).getPort();
        }
        savedMainUrl = ServerSettings.VALUES.getValue(ServerSettings.Network.MAIN_URL);
        ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, mainUrl);
        String digest = remote.hostCommand("docker", "image", "inspect", "--format", "'{{index .RepoDigests 0}}'",
            IMAGE);
        assertThat(digest).as("the live host holds " + IMAGE + " pinned by digest").contains("@sha256:");
        savedImages = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES,
            IMAGE + digest.substring(digest.indexOf('@')));
        int serverId = Db.supply(datasource, () -> {
            remote.enrollDockerThroughProduct(HOST);
            return Models.get(HostModel.class).findByName(HOST).get(HostModel.ID);
        });
        docker = new HostService().clientFor(serverId);
        LiveLane.requireImage(docker, TestImages.ALPINE);
        TestImages.loadNonRootHttpServer(docker, APP_IMAGE, APP_UID, "sb1b-app");
        Db.run(datasource, () -> {
            appId = app(serverId);
            key = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
                () -> new InstanceVariables().heldValue(appId, SandboxKeys.KEY_VARIABLE));
        });
    }

    @AfterAll
    static void tearDown() {
        if (datasource != null && appId != null) {
            Db.run(datasource, () -> {
                boolean gone = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
                    () -> SandboxKeys.withdrawFrom(appId));
                System.out.println("=== cleanup: sandboxes withdrawn -> " + gone);
                try {
                    ApplicationReleases.destroyFor(appId);
                } catch (RuntimeException alreadyGone) {
                    System.out.println("=== cleanup: releases -> " + alreadyGone.getMessage());
                }
                HardDeletes.byId(Models.get(InstanceModel.class), appId);
            });
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, savedMainUrl);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES, savedImages);
        if (remote != null) {
            for (int sandboxId : made) {
                System.out.println("=== cleanup: " + Sandboxes.handleOf(sandboxId) + " on the daemon -> "
                    + onDaemon(sandboxId));
            }
            if (docker != null) {
                try {
                    docker.removeImage(APP_IMAGE, true);
                } catch (IOException kept) {
                    System.out.println("=== cleanup: " + APP_IMAGE + " -> " + kept.getMessage());
                }
            }
            System.out.println("=== cleanup: left on the live host ->\n" + leftOnHost());
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        }
    }

    /**
     * What the live host still holds of this class or of any controller's policy: every hohenheim_ nft line (other
     * builders' controllers included, the token tells them apart), and this controller's networks and containers and
     * this class's containers and images.
     */
    private static String leftOnHost() {
        try {
            String scope = datasource == null ? PREFIX : Db.supply(datasource, () -> ControllerScope.scoped(""));
            String mine = " -e " + HostShell.quote(scope) + " -e " + HostShell.quote(PREFIX);
            return "this controller: " + scope + "\n" + remote.hostCommand("sh", "-c", HostShell.quote(
                "echo '--- nft'; nft list ruleset | grep hohenheim_; echo '--- networks'; docker network ls --format "
                    + "'{{.Name}}' | grep" + mine + "; echo '--- containers'; docker ps -a --format '{{.Names}}' | grep"
                    + mine + "; echo '--- images'; docker images --format '{{.Repository}}:{{.Tag}}' | grep" + mine
                    + "; true"));
        } catch (IOException | RuntimeException unread) {
            return "unread: " + unread.getMessage();
        }
    }

    @Test
    void whatTheKernelAndTheDaemonHoldASandboxTo() throws Exception {
        assertThat(key).as("the app's key, handed at its grant").isNotBlank();

        // 1. Made, then its first command: the latency an app sees, and a command's round trip.
        Now.Stopwatch toFirst = Now.stopwatch();
        int first = create(64);
        Map<String, Object> hello = exec(first, "[\"echo\", \"hi\"]", 30);
        long createToFirstMs = toFirst.realNanos() / 1_000_000;
        assertThat(hello).as("step 1: the first command").containsEntry("exit_code", 0).containsEntry("stdout", "hi\n");
        List<Long> trips = new ArrayList<>();
        for (int trip = 0; trip < 5; trip++) {
            Now.Stopwatch round = Now.stopwatch();
            assertThat(exec(first, "[\"true\"]", 30)).as("step 1: a round trip").containsEntry("exit_code", 0);
            trips.add(round.realNanos() / 1_000_000);
        }
        System.out.println("=== latency: create to first exec " + createToFirstMs + " ms; exec round trips " + trips
            + " ms");

        // 1b. The daemon holds it to its row: memory capped at the memory asked plus its folder, the process limit
        //     the installation set, no network at all, a read-only root.
        Row booked = Db.supply(datasource, () -> Models.get(SandboxModel.class).findById(first));
        String confined = remote.hostCommand("docker", "inspect", "--format", "'{{.HostConfig.Memory}} "
            + "{{.HostConfig.PidsLimit}} {{.HostConfig.NetworkMode}} {{.HostConfig.ReadonlyRootfs}}'",
            Sandboxes.handleOf(first));
        System.out.println("=== step 1b: " + confined);
        assertThat(confined).as("step 1b: THE ASSERTION, the daemon's own limits are the row's")
            .isEqualTo(ByteUnit.MEGABYTE.bytes(Sandboxes.chargedMb(booked)) + " "
                + booked.get(SandboxModel.PIDS) + " none true");

        // 1c. The app's own release, its image running as its own user, holds the key as a file of that user's alone,
        //    read from inside the running container as that user; the key it holds is the one the sandbox API admits.
        Db.run(datasource, () -> ApplicationReleases.converge(appId, Map.of()));
        int releaseId = Db.supply(datasource, () -> Objects.requireNonNull(ApplicationReleases.ownedServing(appId),
            "step 1c: the app's release").get(InstanceModel.ID));
        String release = ControllerScope.handle(ControllerScope.KIND_INSTANCE, releaseId);
        String keyFile = VariableDelivery.filePath(SandboxKeys.KEY_VARIABLE);
        DockerClient.ExecResult owner = docker.exec(release, List.of("sh", "-c",
            "id -u; id -g; stat -c '%u %g %a' \"$1\"", "sb1b-probe", keyFile));
        System.out.println("=== step 1c: " + owner.stdout().strip().replace('\n', ' ') + " " + owner.stderr().strip());
        List<String> seen = List.of(owner.stdout().strip().split("\n"));
        assertThat(seen).as("step 1c: the user, its group and the key file's owner and mode").hasSize(3);
        assertThat(List.of(seen.get(0), seen.get(2)))
            .as("step 1c: THE ASSERTION, the app runs as its image's user and the key file is that user's, 0400")
            .containsExactly(String.valueOf(APP_UID), APP_UID + " " + seen.get(1) + " 400");
        DockerClient.ExecResult read = docker.exec(release, List.of("cat", keyFile));
        assertThat(read.exitCode()).as("step 1c: that user reads it: %s", read.stderr()).isZero();
        String held = read.stdout().strip();
        assertThat(held.equals(key)).as("step 1c: the file holds the app's key").isTrue();
        assertThat(call(held, "GET", "/api/v1/sandboxes", null).statusCode())
            .as("step 1c: and the sandbox API admits the key the file holds").isEqualTo(200);

        // 1d. The release is isolated where it runs: from inside it, as its user, a public address answers; the live
        //     host's own kernel holds the forward chain the product names for the release's network, and its rules
        //     for the release's subnet are exactly the reply leg, the subnet itself and a drop per private range. The
        //     main URL the release is handed is a private LAN address, so one of those drops is its.
        DockerClient.ExecResult outward = docker.exec(release, List.of("sh", "-c",
            "echo \"url=$HOHENHEIM_URL\"; /bin/busybox wget -S -T 10 -O /dev/null http://1.1.1.1 2>&1 | head -3"));
        String networkName = remote.hostCommand("docker", "inspect", "--format",
            "'{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}'", release);
        WorkloadNetwork network = WorkloadNetwork.fromInspect(docker.inspectNetwork(networkName));
        String forward = WorkloadNetworkPolicy.forwardChain(WorkloadNetworkPolicy.chainKey(networkName));
        String chain = remote.hostCommand("nft", "list", "chain", "inet", WorkloadNetworkPolicy.table(), forward);
        System.out.println("=== step 1d: from inside\n" + outward.stdout() + "--- " + network + "\n" + chain);
        assertThat(outward.stdout()).as("step 1d: the release holds the main URL").contains("url=" + mainUrl);
        assertThat(outward.stdout()).as("step 1d: a public address answers the app's own container")
            .containsPattern("HTTP/1\\.[01] \\d{3} ");
        assertThat(network.ipv6Subnet()).as("step 1d: the release's network is IPv4 alone").isNull();
        String subnet = network.ipv4Subnet();
        List<String> lines = chain.lines().map(String::strip).toList();
        assertThat(lines).as("step 1d: the live host's kernel holds the release's forward chain, hooked")
            .contains("chain " + forward + " {", "type filter hook forward priority filter - 10; policy accept;");
        assertThat(lines.stream().filter(line -> line.startsWith("ct ") || line.startsWith("ip ")).toList())
            .as("step 1d: THE ASSERTION, the release's own subnet passes and every private range is dropped")
            .containsExactly("ct state established,related accept",
                "ip saddr " + subnet + " ip daddr " + subnet + " accept",
                "ip saddr " + subnet + " ip daddr 169.254.0.0/16 drop",
                "ip saddr " + subnet + " ip daddr 10.0.0.0/8 drop",
                "ip saddr " + subnet + " ip daddr 172.16.0.0/12 drop",
                "ip saddr " + subnet + " ip daddr 192.168.0.0/16 drop");
        assertThat(TenantNetworkRanges.denies(URI.create(mainUrl).getHost()))
            .as("step 1d: the main URL's address is in a dropped range").isTrue();

        // 1e. The sandbox door's accept in the live host's own kernel, through the product's policy writer for it:
        //     see sandboxDoorInTheLiveKernel. This app, on a linked server, keeps the main URL (1d): the door serves
        //     the apps of the controller's own server.
        sandboxDoorInTheLiveKernel(machine());

        // 2. No network: only the loopback interface, and an address outside does not answer.
        Map<String, Object> net = shell(first, "ls /sys/class/net; wget -q -T 3 -O- http://1.1.1.1 2>&1 || echo NONET");
        System.out.println("=== step 2: " + net);
        assertThat(String.valueOf(net.get("stdout"))).as("step 2: loopback alone, nothing reached")
            .startsWith("lo\n").contains("NONET");

        // 3. No app data, no Docker socket, no app environment, uid 1000.
        Map<String, Object> reach = shell(first, "ls /var/run/docker.sock /run/docker.sock /run/hohenheim 2>&1; "
            + "env | cut -d= -f1 | sort | tr '\\n' ' '; echo; id -u");
        System.out.println("=== step 3: " + reach);
        assertThat(String.valueOf(reach.get("stdout"))).as("step 3: none of them")
            .doesNotContain("HOHENHEIM").contains("1000")
            .doesNotContainPattern("(?m)^/(var/)?run/docker\\.sock$");

        // 4. Nothing is written outside /work; /work is.
        Map<String, Object> writes = shell(first, "touch /etc/sb1b 2>&1; touch /sb1b 2>&1; touch /usr/sb1b 2>&1; "
            + "touch /work/ok && echo WORK_OK");
        System.out.println("=== step 4: " + writes);
        assertThat(String.valueOf(writes.get("stdout"))).as("step 4: a read-only root, a writable /work")
            .contains("Read-only file system").contains("WORK_OK");

        // 5. A link (to a file outside, into /proc, to /, to a device), a pipe and a folder are never read and nothing
        //    is put over them; a pipe answers at once instead of holding the request.
        shell(first, "ln -s /etc/passwd /work/pw; ln -s /proc/1/environ /work/env; ln -s / /work/root; "
            + "ln -s /dev/zero /work/zero; mkfifo /work/fifo; mkdir /work/dir; echo hi > /work/plain");
        for (String path : List.of("pw", "env", "root/etc/passwd", "zero", "fifo", "dir")) {
            Now.Stopwatch got = Now.stopwatch();
            HttpResponse<String> answer = call("GET", filesPath(first, path), null);
            System.out.println("=== step 5: GET " + path + " -> " + answer.statusCode() + " "
                + ApiSupport.codeOf(answer.body()) + " in " + got.realNanos() / 1_000_000 + " ms");
            assertThat(answer.statusCode()).as("step 5: GET %s refused (%s)", path, answer.body()).isEqualTo(422);
        }
        for (String path : List.of("pw", "dir", "fifo", "root/etc/sb1b", "zero")) {
            HttpResponse<String> answer = put(first, path, "x");
            System.out.println("=== step 5: PUT " + path + " -> " + answer.statusCode() + " "
                + ApiSupport.codeOf(answer.body()));
            assertThat(answer.statusCode()).as("step 5: PUT %s refused (%s)", path, answer.body()).isEqualTo(422);
        }
        Map<String, Object> after = shell(first, "ls -la /work; readlink /work/pw; head -c 20 /etc/passwd");
        assertThat(String.valueOf(after.get("stdout"))).as("step 5: the link, folder and pipe stay as they were")
            .contains("/etc/passwd").contains("root:").containsPattern("(?m)^d.* dir$")
            .containsPattern("(?m)^p.* fifo$");
        assertThat(put(first, "in.txt", "hello").statusCode()).as("step 5: a plain file goes in").isEqualTo(200);
        HttpResponse<String> plain = call("GET", filesPath(first, "in.txt"), null);
        assertThat(plain.body()).as("step 5: and comes out").isEqualTo("hello");

        // 6. A background process does not outlive its command.
        shell(first, "sleep 299 >/dev/null 2>&1 &");
        Map<String, Object> left = shell(first, "ps -o args | grep -c '^sleep 299' || true");
        System.out.println("=== step 6: " + left);
        assertThat(String.valueOf(left.get("stdout")).trim()).as("step 6: nothing of it is left").isEqualTo("0");

        // 7. Filling /work: the write fails at its size, the sandbox answers on.
        Map<String, Object> fill = shell(first, "head -c 200000000 /dev/zero > /work/fill; echo rc=$?; "
            + "du -k /work/fill");
        System.out.println("=== step 7: " + fill);
        assertThat(String.valueOf(fill.get("stdout"))).as("step 7: the write stopped short").doesNotContain("rc=0");
        assertThat(exec(first, "[\"true\"]", 30)).as("step 7: it answers on").containsEntry("exit_code", 0);
        shell(first, "rm -f /work/fill");

        // 8. A memory hog in a sandbox of its own is killed by its limit, and the answer says so. The kernel kills the
        //    pipe's largest process, tail or the shell; pipefail makes the command's own exit the kill's either way
        //    (seen on Daystrom 2026-12-07: tail killed, the shell answering on with 0). The kill may also stop the
        //    container itself (seen on Daystrom 2026-12-07 in one run of two): the answer then still says the kill,
        //    read from the stopped container, and the sandbox is gone, so the steps after it take a new one.
        int hog = create(16);
        Map<String, Object> hogged = shell(hog, "set -o pipefail; head -c 400000000 /dev/zero | tail > /dev/null");
        boolean stopped = Boolean.TRUE.equals(hogged.get("destroyed"));
        System.out.println("=== step 8: " + hogged + "; the kill " + (stopped ? "STOPPED the container"
            : "left the container running"));
        assertThat(hogged).as("step 8: killed by its memory limit").containsEntry("memory_killed", true);
        if (stopped) {
            hog = create(16);
        }

        // 9. A fork bomb ends at the process limit: the command ends, the kill after it starts within its tries (on
        //    darkshire's Docker 29.8.1 at 64 pids, ten bombs out of ten: on the first try or the third), every process
        //    of the bomb is gone, and the sandbox answers on.
        Now.Stopwatch bombed = Now.stopwatch();
        Map<String, Object> bomb = exec(hog, "[\"sh\", \"-c\", \"b(){ b|b& }; b\"]", 15);
        System.out.println("=== step 9: " + bomb + " in " + bombed.realNanos() / 1_000_000 + " ms");
        assertThat(bomb).as("step 9: the bomb's shell returned, its processes were ended, the sandbox stands")
            .containsEntry("exit_code", 0).containsEntry("destroyed", false);
        assertThat(exec(hog, "[\"true\"]", 30)).as("step 9: it answers on").containsEntry("exit_code", 0);
        List<String> remaining = new ArrayList<>(List.of(String.valueOf(exec(hog, "[\"ps\", \"-o\", \"args\"]", 30)
            .get("stdout")).strip().split("\n")));
        remaining.removeIf(line -> line.strip().equals("COMMAND") || line.contains("while :")
            || line.strip().equals("sleep 3600") || line.strip().startsWith("ps "));
        assertThat(remaining).as("step 9: nothing of the bomb is left, only the keeper").isEmpty();

        // 9b. A streamed command whose reader stops reading is cut at the write bound and its processes end with it:
        //     the reader never sees its exit, the daemon holds nothing of it, and the sandbox answers on. The output
        //     limit is raised so the writes outrun the reader's window rather than stopping at the limit.
        Integer savedOutput = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.OUTPUT_KB);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.OUTPUT_KB, 256 * 1024);
        SandboxStreamBound bound = SandboxStreamBound.lowered(Duration.ofSeconds(2));
        try {
            HttpResponse<InputStream> stalled = APP.client().send(request("POST",
                    "/api/v1/sandboxes/" + hog + "/exec", key,
                    "{\"command\": [\"yes\", \"sb1b-stream\"], \"timeout_seconds\": 120, \"stream\": true}"),
                HttpResponse.BodyHandlers.ofInputStream());
            assertThat(stalled.statusCode()).as("step 9b: the stream answers").isEqualTo(200);
            try (InputStream events = stalled.body()) {
                assertThat(new String(events.readNBytes(4096), StandardCharsets.UTF_8))
                    .as("step 9b: the command's output streams").contains("sb1b-stream");
                String handle = Sandboxes.handleOf(hog);
                assertThat(processesOf(handle)).as("step 9b anchor: the daemon lists the command while it streams")
                    .contains("yes sb1b-stream");
                Now.Stopwatch cut = Now.stopwatch();
                Poll.until("step 9b: the stalled stream's command ends on the daemon", Duration.ofSeconds(60), () -> {
                    String listed = processesOf(handle);
                    return listed.contains("COMMAND") && !listed.contains("yes sb1b-stream");
                });
                System.out.println("=== step 9b: reader stopped to command gone " + cut.realNanos() / 1_000_000
                    + " ms");
                String rest;
                try {
                    rest = new String(events.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException closed) {
                    rest = "";
                }
                assertThat(rest).as("step 9b: THE ASSERTION, the cut stream never told an exit")
                    .doesNotContain("event: exit");
            }
        } finally {
            bound.close();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.OUTPUT_KB, savedOutput);
        }
        assertThat(exec(hog, "[\"true\"]", 30)).as("step 9b: the sandbox answers on").containsEntry("exit_code", 0);

        // 10. Idle past its time: the sweep removes its container and its folder from the daemon.
        Db.run(datasource, () -> {
            Row idle = Models.get(SandboxModel.class).findById(first);
            idle.set(SandboxModel.LAST_USED_AT, Now.instant().minusSeconds(3600));
            Models.get(SandboxModel.class).save(idle);
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, Sandboxes::sweep);
        });
        assertThat(onDaemon(first)).as("step 10: the idle sandbox is gone from the daemon").isEmpty();

        // 11. The app trashed: its key is refused at once and its sandboxes leave the daemon.
        int last = create(16);
        Now.Stopwatch trashed = Now.stopwatch();
        Db.run(datasource, () -> InstanceModel.SOFT_DELETE.trash(Models.get(InstanceModel.class).findById(appId)));
        long trashMs = trashed.realNanos() / 1_000_000;
        assertThat(call("GET", "/api/v1/sandboxes", null).statusCode()).as("step 11: the key is refused")
            .isEqualTo(401);
        assertThat(onDaemon(last)).as("step 11: its sandbox is gone from the daemon").isEmpty();
        System.out.println("=== step 11: trash to sandboxes gone " + trashMs + " ms");
    }

    /**
     * Two networks the product makes on the live host, A and B, under its policy writer for that host's kernel, which
     * opens the sandbox door to A alone; a listener on the host's default bridge gateway at the door port. A reaches
     * it only once A's accept is written, never the host's LAN address on the panel's port nor the gateway there; B
     * never reaches it.
     *
     * AIDEV-NOTE: the listener is a throwaway one (busybox nc on the host's network, named sp1-), not the product's
     * door: the door listens beside its controller, and this controller is not the live host. So this proves the
     * kernel half on a real server (the accept, its scope, the drops around it, the bridge gateway reached from a
     * network of the product's) and not the listener; the product's own listener on a real server is first seen at
     * the next deploy.
     */
    private static void sandboxDoorInTheLiveKernel(String machine) throws Exception {
        String gateway = WorkloadNetwork.fromInspect(docker.inspectNetwork("bridge")).ipv4Gateway();
        int port = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.DOOR_PORT);
        int panel = 3000;
        String listener = "sp1-door-listener";
        WorkloadNetworkPolicy plain = Db.supply(datasource, () -> WorkloadNetworkPolicy.forHost(HOST));
        InetSocketAddress door = new InetSocketAddress(gateway, port);
        String a = "sp1-door-a";
        String b = "sp1-door-b";
        WorkloadNetworkPolicy opening = plain.withDoor(() -> network -> network.name()
            .equals(WorkloadNetworks.networkName(a)) ? door : null);
        try {
            remote.hostCommand("docker", "run", "-d", "--rm", "--network", "host", "--name", listener, IMAGE,
                "nc", "-lk", "-s", gateway, "-p", String.valueOf(port), "-e", "echo", "door");
            assertThat(probe(null, gateway, port)).as("step 1e: the listener answers on the host itself")
                .isEqualTo("got=door");
            Db.run(datasource, () -> {
                try {
                    WorkloadNetworks.ensure(docker, plain, a, OwnerLabels.of(InstanceModel.MODEL_ID, 990_001),
                        Egress.OPEN);
                    WorkloadNetworks.ensure(docker, opening, b, OwnerLabels.of(InstanceModel.MODEL_ID, 990_002),
                        Egress.OPEN);
                } catch (IOException failed) {
                    throw new IllegalStateException(failed);
                }
            });
            String netA = WorkloadNetworks.networkName(a);
            String netB = WorkloadNetworks.networkName(b);
            assertThat(probe(netA, gateway, port)).as("step 1e: without the accept, A does not reach the door")
                .isEqualTo("got=");

            WorkloadNetwork networkA = WorkloadNetwork.fromInspect(docker.inspectNetwork(netA));
            Db.run(datasource, () -> {
                try {
                    opening.apply(networkA, Egress.OPEN);
                } catch (IOException failed) {
                    throw new IllegalStateException(failed);
                }
            });
            String input = remote.hostCommand("nft", "list", "chain", "inet", WorkloadNetworkPolicy.table(),
                WorkloadNetworkPolicy.inputChain(WorkloadNetworkPolicy.chainKey(netA)));
            System.out.println("=== step 1e: " + networkA + "\n" + input);
            List<String> rules = input.lines().map(String::strip)
                .filter(line -> line.startsWith("ct ") || line.startsWith("ip ")).toList();
            assertThat(rules.subList(0, 2)).as("step 1e: the live kernel holds A's accept right after the reply leg")
                .containsExactly("ct state established,related accept", "ip saddr " + networkA.ipv4Subnet()
                    + " ip daddr " + gateway + " tcp dport " + port + " accept");
            assertThat(probe(netA, gateway, port)).as("step 1e: THE ASSERTION, A reaches the door with its accept")
                .isEqualTo("got=door");
            assertThat(reaches(netA, machine, panel)).as("step 1e: A still does not reach the host's LAN address on"
                + " the panel's port").isFalse();
            assertThat(reaches(netA, gateway, panel)).as("step 1e: nor the gateway on the panel's port").isFalse();
            assertThat(reaches(null, machine, panel)).as("step 1e: which listens (the host reaches it)").isTrue();
            assertThat(probe(netB, gateway, port)).as("step 1e: THE ASSERTION, B, another network of the product,"
                + " does not reach A's door").isEqualTo("got=");
        } finally {
            Db.run(datasource, () -> {
                for (String handle : List.of(a, b)) {
                    try {
                        WorkloadNetworks.teardown(docker, plain, handle);
                    } catch (IOException kept) {
                        System.out.println("=== cleanup: " + handle + " -> " + kept.getMessage());
                    }
                }
            });
            System.out.println("=== cleanup: " + listener + " -> "
                + remote.hostCommand("sh", "-c", HostShell.quote("docker rm -f " + listener + " 2>&1; true")));
        }
    }

    /**
     * @param network the network of the container the connection is made from; null for the host's own network (the
     *                host has no nc of its own)
     * @return {@code got=} and what a connection to the address answered
     */
    private static String probe(String network, String address, int port) throws IOException {
        return from(network, "r=$(nc -w 3 " + address + " " + port + " </dev/null 2>&1); echo \"got=$r\"");
    }

    /** @return whether a connection to the address opens, from a container on the network or the host's own */
    private static boolean reaches(String network, String address, int port) throws IOException {
        return "OPEN".equals(from(network, "nc -z -w 3 " + address + " " + port + " && echo OPEN || echo SHUT"));
    }

    /** @return what the shell line printed in a throwaway container on the network (null: the host's own) */
    private static String from(String network, String line) throws IOException {
        return remote.hostCommand("docker", "run", "--rm", "--network", network == null ? "host" : network, IMAGE,
            "sh", "-c", HostShell.quote(line)).strip();
    }

    /** @return the live host's own address, the one this controller reaches it on */
    private static String machine() {
        return remote.trustTarget().substring(remote.trustTarget().indexOf('@') + 1);
    }

    /** @return the sandbox's processes as the daemon lists them, one command line per line */
    private static String processesOf(String handle) {
        try {
            return remote.hostCommand("docker", "exec", handle, "ps", "-o", "args");
        } catch (IOException unreached) {
            return "unreached: " + unreached.getMessage();
        }
    }

    /** @return the containers and volumes of the sandbox the daemon still holds, one per line */
    private static String onDaemon(int sandboxId) {
        try {
            String handle = Sandboxes.handleOf(sandboxId);
            return (remote.hostCommand("docker", "ps", "-aq", "--filter", "'name=^" + handle + "$'") + "\n"
                + remote.hostCommand("docker", "volume", "ls", "-q", "--filter", "name=" + handle + "-work"))
                .strip();
        } catch (IOException unreached) {
            return "unreached: " + unreached.getMessage();
        }
    }

    private static int app(int serverId) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", PREFIX + "live-app");
        settings.put("tag", "latest");
        settings.put("container_port", 8080);
        settings.put(ApplicationKind.SANDBOXES.getName(), 2);
        settings.put(ApplicationKind.SANDBOX_MEMORY_MB.getName(), 256);
        settings.put(ApplicationKind.SANDBOXES_ALLOWED.getName(), 2);
        settings.put(ApplicationKind.SANDBOX_MEMORY_ALLOWED_MB.getName(), 256);
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + "app");
        row.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        row.set(InstanceModel.HOST_ID, serverId);
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static int create(int memoryMb) throws Exception {
        HttpResponse<String> made = call("POST", "/api/v1/sandboxes",
            "{\"image\": \"" + IMAGE + "\", \"memory_mb\": " + memoryMb + "}");
        assertThat(made.statusCode()).as("made (%s)", made.body()).isEqualTo(201);
        int sandboxId = ApiSupport.idOf(made.body());
        SandboxLiveTest.made.add(sandboxId);
        return sandboxId;
    }

    private static Map<String, Object> shell(int sandboxId, String line) throws Exception {
        return exec(sandboxId, "[\"sh\", \"-c\", " + Json.stringify(line) + "]", 60);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> exec(int sandboxId, String command, int timeoutSeconds) throws Exception {
        HttpResponse<String> ran = call("POST", "/api/v1/sandboxes/" + sandboxId + "/exec",
            "{\"command\": " + command + ", \"timeout_seconds\": " + timeoutSeconds + "}");
        assertThat(ran.statusCode()).as("ran %s (%s)", command, ran.body()).isEqualTo(200);
        return (Map<String, Object>) Zenit.DRY.parseJsonTree(ran.body());
    }

    private static HttpResponse<String> put(int sandboxId, String path, String content) throws Exception {
        return APP.client().send(HttpRequest.newBuilder(URI.create(APP.baseUrl() + filesPath(sandboxId, path)))
            .timeout(Duration.ofSeconds(120))
            .header("Authorization", "Bearer " + key)
            .header("Content-Type", "application/octet-stream")
            .POST(HttpRequest.BodyPublishers.ofString(content)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> call(String method, String path, String body) throws Exception {
        return call(key, method, path, body);
    }

    private static HttpResponse<String> call(String bearer, String method, String path, String body)
            throws Exception {
        return APP.client().send(request(method, path, bearer, body), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest request(String method, String path, String bearer, String body) {
        return HttpRequest.newBuilder(URI.create(APP.baseUrl() + path))
            .timeout(Duration.ofSeconds(120))
            .header("Authorization", "Bearer " + bearer)
            .header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static String filesPath(int sandboxId, String path) {
        return "/api/v1/sandboxes/" + sandboxId + "/files?path=" + URLEncoder.encode(path, StandardCharsets.UTF_8);
    }
}
