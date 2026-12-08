package be.elevenways.hohenheim.test.sandbox;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.sandbox.SandboxKeys;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An app's computers on the REAL Incus daemon of the primary live host, through a running Hohenheim and the app's own
 * key: made, a command as root, a package from the internet, no private address, kept across a stop and a start, a
 * command that starts a stopped one and one told not to, a fork bomb that stays inside, another computer's root as
 * nobody in the first, the running-memory allowance refusing a start, and the removal, with the latencies printed.
 *
 * AIDEV-NOTE: the app sits on the live host's Docker daemon and its computers on the Incus daemon of the same machine
 * (two server rows, one ssh target), as OwnNetworkMachine pairs them. The image is debian/13, which the host's store
 * already holds from the images server, so nothing large is pulled. Everything this class makes carries the cc2- prefix
 * or this controller's own scope; tearDown removes it and prints what is left.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs the real Incus and Docker test host
class ComputerLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    // AIDEV-NOTE: unique per live class BY REQUIREMENT (the authorized_keys sweep is keyed on hohenheim-<name>).
    private static final String INCUS_HOST = "cc2-live-computers-incus";
    private static final String DOCKER_HOST = "cc2-live-computers-docker";
    private static final String PREFIX = "cc2-";
    private static final String IMAGE = "debian/13";
    private static final Duration LONG_CALL = Duration.ofSeconds(300);

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String enrolledFingerprint;
    private static String savedImages;
    private static Integer appId;
    private static String key;

    @BeforeAll
    static void setUp() {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        savedImages = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.COMPUTER_IMAGES);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.COMPUTER_IMAGES, "images:" + IMAGE);
        Db.run(datasource, () -> {
            enrolledFingerprint = remote.enrollThroughProduct(INCUS_HOST, "hohenheim-cc2-computers");
            remote.enrollDockerThroughProduct(DOCKER_HOST);
            appId = app(Models.get(HostModel.class).findByName(DOCKER_HOST).get(HostModel.ID));
            key = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
                () -> new InstanceVariables().heldValue(appId, SandboxKeys.KEY_VARIABLE));
        });
    }

    @AfterAll
    static void tearDown() {
        if (datasource != null && appId != null) {
            Db.run(datasource, () -> {
                System.out.println("=== cleanup: computers removed -> " + Computers.removeAllOf(appId));
                System.out.println("=== cleanup: key withdrawn -> " + ExecutionIdentity.supplyAsSystem(
                    HohenheimSystemPurposes.SANDBOXES, () -> SandboxKeys.withdrawFrom(appId)));
                HardDeletes.byId(Models.get(InstanceModel.class), appId);
            });
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.COMPUTER_IMAGES, savedImages);
        if (remote != null) {
            System.out.println("=== cleanup: left on the live host -> " + leftOnHost());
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
    void anAppsComputerKeepsItsSystemAcrossStopsAndStaysInsideItsLimits() throws Exception {
        assertThat(key).as("the app's key, handed at its grant").isNotBlank();

        // 1. Made: debian/13, 512 MB, 2 GB, on the internet, running.
        Now.Stopwatch making = Now.stopwatch();
        Map<String, Object> first = make(512, 2);
        long makeMs = making.realNanos() / 1_000_000;
        int computer = ((Number) first.get("id")).intValue();
        System.out.println("=== step 1: made in " + makeMs + " ms: " + first);
        assertThat(first).as("step 1: what the app reads").containsEntry("tier", "computer")
            .containsEntry("state", "ready").containsEntry("network", "internet").containsEntry("disk_gb", 2)
            .containsEntry("memory_mb", 512).containsEntry("work_path", "/root").containsEntry("folders", List.of());
        String handle = handleOf(computer);
        String confined = remote.hostCommand("incus", "config", "show", handle);
        System.out.println("=== step 1: its config\n" + confined);
        assertThat(confined).as("step 1: confined by the daemon itself: its memory, processes, own ids, no nesting")
            .contains("limits.memory: 512MiB").contains("limits.processes: \"1024\"")
            .contains("security.idmap.isolated: \"true\"").doesNotContain("security.privileged: \"true\"")
            .doesNotContain("security.nesting: \"true\"")
            .contains("security.acls: " + Db.supply(datasource, () -> ControllerScope.scoped("isolation")));

        // 2. A command as root, in root's home.
        Map<String, Object> whoami = shell(computer, "id -u; pwd", 60);
        assertThat(whoami).as("step 2: as root in /root").containsEntry("exit_code", 0)
            .containsEntry("stdout", "0\n/root\n").containsEntry("started", false);

        // 3. A tiny package from the internet.
        Now.Stopwatch installing = Now.stopwatch();
        Map<String, Object> installed = shell(computer, "apt-get update -qq >/dev/null 2>&1; "
            + "DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends hello >/dev/null 2>&1; "
            + "hello", 280);
        System.out.println("=== step 3: installed in " + installing.realNanos() / 1_000_000 + " ms: " + installed);
        assertThat(installed).as("step 3: installed and run").containsEntry("exit_code", 0)
            .containsEntry("stdout", "Hello, world!\n");

        // 4. Its network: the internet's names resolve and its web answers; the server itself on every address it
        //    has (ssh, the Incus API), the sandbox door, the panel's machine and port, the LAN's gateway and the
        //    bridges of other apps' networks are each blocked from inside, while the server itself reaches them.
        List<String> targets = networkTargets();
        String probes = probeScript(targets);
        String fromHost = remote.hostCommand("sh", "-c", "'" + probes + "'");
        Map<String, Object> inside = shell(computer, probes, 120);
        Map<String, Object> names = shell(computer, "getent hosts deb.debian.org >/dev/null && echo resolved; "
            + "timeout 5 bash -c \"</dev/tcp/deb.debian.org/80\" && echo reached || echo blocked", 30);
        System.out.println("=== step 4: from the host\n" + fromHost + "=== step 4: from inside\n" + inside.get("stdout")
            + "=== step 4: the internet " + names.get("stdout"));
        assertThat(names.get("stdout")).as("step 4: names resolve and the internet answers")
            .isEqualTo("resolved\nreached\n");
        assertThat(fromHost).as("step 4: the probe works: the server reaches its own ssh on its LAN")
            .contains(targets.getFirst() + " reached");
        List<String> blocked = targets.stream().map(target -> target + " blocked").toList();
        assertThat(inside.get("stdout").toString().lines().toList())
            .as("step 4: THE ASSERTION, the server, the door, the panel, the LAN and other networks are not reachable")
            .isEqualTo(blocked);

        // 5. Stopped, then started: the package is still there.
        assertThat(post(computer, "/stop").get("state")).as("step 5: stopped").isEqualTo("stopped");
        assertThat(remote.hostCommand("incus", "list", handle, "-f", "csv", "-c", "s").strip())
            .as("step 5: the daemon says so").isEqualTo("STOPPED");
        assertThat(post(computer, "/start").get("state")).as("step 5: started").isEqualTo("ready");
        assertThat(shell(computer, "hello", 60)).as("step 5: its package kept").containsEntry("exit_code", 0)
            .containsEntry("stdout", "Hello, world!\n");

        // 6. A command on a stopped computer starts it and says so.
        post(computer, "/stop");
        Now.Stopwatch waking = Now.stopwatch();
        Map<String, Object> woken = shell(computer, "hello", 120);
        System.out.println("=== step 6: started for a command in " + waking.realNanos() / 1_000_000 + " ms");
        assertThat(woken).as("step 6: started for it").containsEntry("started", true).containsEntry("exit_code", 0)
            .containsEntry("stdout", "Hello, world!\n");

        // 7. Told not to start it, a stopped computer answers 409.
        post(computer, "/stop");
        HttpResponse<String> refused = call("POST", "/api/v1/sandboxes/" + computer + "/exec",
            "{\"command\": [\"true\"], \"start\": false}", LONG_CALL);
        assertThat(refused.statusCode()).as("step 7: refused (%s)", refused.body()).isEqualTo(409);
        assertThat(ApiSupport.codeOf(refused.body())).as("step 7: as stopped").isEqualTo("sandbox_stopped");
        assertThat(post(computer, "/start").get("state")).as("step 7: started again").isEqualTo("ready");

        // 7a. Its guest is the one truth, whoever started or stopped it: stopped by the app and started by the
        //     operator through its record, the app's stop stops its guest; started by the operator, a read says
        //     ready; stopped by the operator, a file the app puts starts it and is written.
        int record = Db.supply(datasource, () -> Models.get(SandboxModel.class).findById(computer)
            .get(SandboxModel.COMPUTER_ID));
        post(computer, "/stop");
        Db.run(datasource, () -> new InstanceService().start(record, DeployTrigger.MANUAL));
        assertThat(daemonState(handle)).as("step 7a: the operator started it").isEqualTo("RUNNING");
        post(computer, "/stop");
        assertThat(daemonState(handle)).as("step 7a: THE ASSERTION, the app's stop stopped its guest")
            .isEqualTo("STOPPED");
        Db.run(datasource, () -> new InstanceService().start(record, DeployTrigger.MANUAL));
        HttpResponse<String> read = call("GET", "/api/v1/sandboxes/" + computer, null, LONG_CALL);
        assertThat(json(read).get("state")).as("step 7a: a read after the operator's start (%s)", read.body())
            .isEqualTo("ready");
        Db.run(datasource, () -> new InstanceService().stop(record));
        HttpResponse<String> put = APP.client().send(HttpRequest.newBuilder(URI.create(APP.baseUrl()
                + "/api/v1/sandboxes/" + computer + "/files?path=notes.txt"))
            .timeout(LONG_CALL)
            .header("Authorization", "Bearer " + key)
            .header("Content-Type", "application/octet-stream")
            .POST(HttpRequest.BodyPublishers.ofString("kept")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(put.statusCode()).as("step 7a: a file after the operator's stop (%s)", put.body()).isEqualTo(200);
        assertThat(json(put)).as("step 7a: it started the computer for it").containsEntry("started", true);
        assertThat(shell(computer, "cat /root/notes.txt", 60)).as("step 7a: and the file is written")
            .containsEntry("stdout", "kept");

        // 7b. A snapshot restore keeps it the same computer: its record keeps its owner link, its guest its
        //     confinement, and it answers with what the snapshot held.
        int snapshot = Db.supply(datasource, () -> new InstanceSnapshots().create(record, null));
        shell(computer, "rm /root/notes.txt", 60);
        Db.run(datasource, () -> new InstanceSnapshots().restore(snapshot));
        assertThat(Db.supply(datasource, () -> Models.get(InstanceModel.class).findById(record)
            .get(InstanceModel.OWNER_APP_ID))).as("step 7b: its owner link kept").isEqualTo(appId);
        assertThat(remote.hostCommand("incus", "config", "show", handle)).as("step 7b: its confinement kept")
            .contains("security.idmap.isolated: \"true\"").contains("limits.processes: \"1024\"")
            .contains("security.acls: " + Db.supply(datasource, () -> ControllerScope.scoped("isolation")));
        assertThat(shell(computer, "cat /root/notes.txt", 120)).as("step 7b: THE ASSERTION, the same computer")
            .containsEntry("exit_code", 0).containsEntry("stdout", "kept");

        // 8. A fork bomb stays inside: it ends with its time, the computer answers the next command, the host too.
        Map<String, Object> bomb = shell(computer, "b() { b | b & }; b", 15);
        System.out.println("=== step 8: the bomb ended: " + bomb + "; host load " + remote.hostCommand("cat",
            "/proc/loadavg"));
        assertThat(shell(computer, "echo alive", 60)).as("step 8: THE ASSERTION, a second command answers")
            .containsEntry("exit_code", 0).containsEntry("stdout", "alive\n");
        assertThat(remote.hostCommand("echo", "host-alive").strip()).as("step 8: and the host").isEqualTo("host-alive");

        // 9. A second computer: its root is nobody in the first, their ranges of user numbers apart.
        Map<String, Object> second = make(256, 1);
        int other = ((Number) second.get("id")).intValue();
        long baseFirst = Long.parseLong(remote.hostCommand("incus", "config", "get", handle, "volatile.idmap.base")
            .strip());
        long baseOther = Long.parseLong(remote.hostCommand("incus", "config", "get", handleOf(other),
            "volatile.idmap.base").strip());
        String rangeFirst = remote.hostCommand("incus", "config", "get", handle, "volatile.idmap.current");
        System.out.println("=== step 9: id bases " + baseFirst + " / " + baseOther + "; " + rangeFirst.strip());
        assertThat(Math.abs(baseFirst - baseOther)).as("step 9: THE ASSERTION, ranges of 65536 apart at least")
            .isGreaterThanOrEqualTo(65536L);
        String outsiders = shell(computer, "awk '{print $2, $3}' /proc/self/uid_map", 30).get("stdout").toString();
        assertThat(outsiders.strip()).as("step 9: the first maps root to its own base alone")
            .startsWith(String.valueOf(baseFirst));

        // 10. The running-memory allowance refuses a start that passes it: 600 MB, the second (256) runs.
        post(computer, "/stop");
        allowRunningMemory(600);
        HttpResponse<String> full = call("POST", "/api/v1/sandboxes/" + computer + "/start", "{}", LONG_CALL);
        System.out.println("=== step 10: " + full.statusCode() + " " + full.body());
        assertThat(full.statusCode()).as("step 10: refused (%s)", full.body()).isEqualTo(503);
        assertThat(ApiSupport.codeOf(full.body())).as("step 10: as unavailable").isEqualTo("sandbox_unavailable");
        assertThat(remote.hostCommand("incus", "list", handle, "-f", "csv", "-c", "s").strip())
            .as("step 10: it stays stopped").isEqualTo("STOPPED");

        // 11. Removed by the app: both go, their disks with them.
        for (int sandbox : List.of(computer, other)) {
            HttpResponse<String> removed = call("DELETE", "/api/v1/sandboxes/" + sandbox, null, LONG_CALL);
            assertThat(removed.body()).as("step 11: removed").contains("\"destroyed\"");
        }
        assertThat(Db.supply(datasource, () -> Models.get(SandboxModel.class).find().noCache()
            .where(SandboxModel.INSTANCE_ID.eq(appId)).count())).as("step 11: no row left").isZero();

        // 12. Nothing of this class or this controller is left on the daemon.
        String left = leftOnHost();
        System.out.println("=== step 12: left -> [" + left + "]");
        assertThat(left).as("step 12: THE ASSERTION, nothing cc2- or of this controller left").isEmpty();
    }

    /** @return the instances and volumes of this class or this controller the live host's Incus still holds */
    private static String leftOnHost() {
        try {
            String scope = Db.supply(datasource, () -> ControllerScope.scoped(""));
            return remote.hostCommand("sh", "-c", "'(incus list -f csv -c n; incus storage volume list default "
                + "-f csv -c n) | grep -e " + PREFIX + " -e " + scope + " || true'").strip();
        } catch (IOException | RuntimeException unread) {
            return "unread: " + unread.getMessage();
        }
    }

    /** @return the guest's state as the live host's Incus says it */
    private static String daemonState(String handle) throws IOException {
        return remote.hostCommand("incus", "list", handle, "-f", "csv", "-c", "s").strip();
    }

    /**
     * @return every address and port the computer must not reach, as {@code host:port}, the server's own ssh on its LAN
     *         first: each IPv4 address of the server (ssh and the Incus API), the LAN's gateway (web), the Docker
     *         bridge's address at the sandbox door's port and the controller's address at the panel's port
     */
    private static List<String> networkTargets() throws IOException {
        Matcher route = Pattern.compile("default via ([0-9.]+) dev (\\S+)")
            .matcher(remote.hostCommand("ip", "-4", "route", "show", "default"));
        assertThat(route.find()).as("step 4: the server's default route").isTrue();
        String gateway = route.group(1);
        String lanDevice = route.group(2);
        Map<String, String> addresses = new LinkedHashMap<>();
        Matcher address = Pattern.compile("(?m)^\\d+:\\s+(\\S+)\\s+inet\\s+([0-9.]+)/")
            .matcher(remote.hostCommand("ip", "-4", "-o", "addr", "show"));
        while (address.find()) {
            if (!address.group(2).startsWith("127.")) {
                addresses.put(address.group(1), address.group(2));
            }
        }
        List<String> targets = new ArrayList<>();
        targets.add(addresses.get(lanDevice) + ":22");
        for (String own : addresses.values()) {
            for (String port : List.of("22", "8443")) {
                if (!targets.contains(own + ":" + port)) {
                    targets.add(own + ":" + port);
                }
            }
        }
        targets.add(gateway + ":80");
        Integer door = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.DOOR_PORT);
        // The sandbox door listens on the Docker bridge: a live host without one cannot prove the door is blocked.
        assertThat(addresses).as("step 4: the server's Docker bridge, where the sandbox door listens")
            .containsKey("docker0");
        targets.add(addresses.get("docker0") + ":" + door);
        String controller = remote.hostCommand("sh", "-c", "'echo $SSH_CLIENT'").strip().split(" ")[0];
        targets.add(controller + ":" + URI.create(APP.baseUrl()).getPort());
        return targets;
    }

    /** @return a shell line printing {@code host:port reached} or {@code host:port blocked} for each target */
    private static String probeScript(List<String> targets) {
        StringBuilder script = new StringBuilder();
        for (String target : targets) {
            String[] parts = target.split(":");
            script.append("timeout 5 bash -c \"</dev/tcp/").append(parts[0]).append('/').append(parts[1])
                .append("\" 2>/dev/null && echo \"").append(target).append(" reached\" || echo \"").append(target)
                .append(" blocked\"; ");
        }
        return script.toString();
    }

    private static String handleOf(int sandboxId) {
        return Db.supply(datasource, () -> {
            Row row = Models.get(SandboxModel.class).findById(sandboxId);
            return ControllerScope.handle(ControllerScope.KIND_INSTANCE, row.get(SandboxModel.COMPUTER_ID));
        });
    }

    private static int app(int serverId) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "busybox");
        settings.put("tag", "latest");
        settings.put("container_port", 8080);
        settings.put(ApplicationKind.COMPUTERS_ALLOWED.getName(), 2);
        settings.put(ApplicationKind.COMPUTER_MEMORY_ALLOWED_MB.getName(), 1024);
        settings.put(ApplicationKind.COMPUTER_DISK_ALLOWED_GB.getName(), 4);
        settings.put(ApplicationKind.SANDBOX_NETWORKS_ALLOWED.getName(), "internet");
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + "app");
        row.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        row.set(InstanceModel.HOST_ID, serverId);
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** Sets the app's running-memory allowance, in the operator's own write. */
    private static void allowRunningMemory(int memoryMb) {
        Db.run(datasource, () -> {
            Row row = Models.get(InstanceModel.class).findById(appId);
            Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(row));
            settings.put(ApplicationKind.COMPUTER_MEMORY_ALLOWED_MB.getName(), memoryMb);
            row.set(InstanceModel.SETTINGS, settings);
            Models.get(InstanceModel.class).save(row);
        });
    }

    private static Map<String, Object> make(int memoryMb, int diskGb) throws Exception {
        HttpResponse<String> answer = call("POST", "/api/v1/sandboxes", "{\"tier\": \"computer\", \"image\": \""
            + IMAGE + "\", \"memory_mb\": " + memoryMb + ", \"disk_gb\": " + diskGb + "}", LONG_CALL);
        assertThat(answer.statusCode()).as("made (%s)", answer.body()).isEqualTo(201);
        return json(answer);
    }

    private static Map<String, Object> post(int sandboxId, String verb) throws Exception {
        HttpResponse<String> answer = call("POST", "/api/v1/sandboxes/" + sandboxId + verb, "{}", LONG_CALL);
        assertThat(answer.statusCode()).as("%s (%s)", verb, answer.body()).isEqualTo(200);
        return json(answer);
    }

    private static Map<String, Object> shell(int sandboxId, String line, int timeoutSeconds) throws Exception {
        HttpResponse<String> ran = call("POST", "/api/v1/sandboxes/" + sandboxId + "/exec", "{\"command\": [\"sh\", "
            + "\"-c\", " + Json.stringify(line) + "], \"timeout_seconds\": " + timeoutSeconds + "}", LONG_CALL);
        assertThat(ran.statusCode()).as("ran %s (%s)", line, ran.body()).isEqualTo(200);
        return json(ran);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(HttpResponse<String> answer) {
        return (Map<String, Object>) Zenit.DRY.parseJsonTree(answer.body());
    }

    private static HttpResponse<String> call(String method, String path, String body, Duration timeout)
            throws Exception {
        return APP.client().send(HttpRequest.newBuilder(URI.create(APP.baseUrl() + path))
            .timeout(timeout)
            .header("Authorization", "Bearer " + key)
            .header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
