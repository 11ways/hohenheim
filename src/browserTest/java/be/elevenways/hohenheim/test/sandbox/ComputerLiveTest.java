package be.elevenways.hohenheim.test.sandbox;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.sandbox.SandboxFolders;
import be.elevenways.hohenheim.server.sandbox.SandboxKeys;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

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
    /** What the folders journey (lane hh-cc3) names: its folder on the live host. */
    private static final String FOLDER_PREFIX = "cc3-";
    private static final String FOLDER = FOLDER_PREFIX + "shared";
    private static final String IMAGE = "debian/13";
    private static final Duration LONG_CALL = Duration.ofSeconds(300);
    /** The live host's helper-confined volume root, where its shared folders live. */
    private static final String VOLUME_ROOT = System.getProperty("hohenheim.live.volume.root",
        "/opt/hohenheim/data/volumes");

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
                System.out.println("=== cleanup: folders removed -> " + SandboxFolders.removeAllOf(appId));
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

    /**
     * Journey: one folder of the app, with a size limit, mounted by its computers at once on the real Incus: two write
     * it and see each other's writes, a user its owner adds to the folder's group in one writes too and the other's
     * root changes it, the size limit holds, a third mounts it read only and holds no group, a change of a running
     * one's folders takes at its restart, the folder cannot be removed while a computer has it and goes once they are
     * gone.
     */
    @Test
    void anAppsOwnFolderIsSharedByItsComputers() throws Exception {
        assertThat(key).as("the app's key, handed at its grant").isNotBlank();
        allowFolders();
        // 0. The Incus server's volume root is the one its helper confines folders to (the live host's own install's,
        //    btrfs on daystrom; this run's folder is cc3- named inside it), read afresh as an operator's Check again
        //    does: a folder's size limit is kept only on btrfs, ZFS or XFS with project quotas.
        String savedRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, VOLUME_ROOT);
        try {
            VolumeBackends.Detection detection = Db.supply(datasource, () -> VolumeBackends.runAndStore(INCUS_HOST));
            System.out.println("=== folders step 0: " + detection.detail());
            assertThat(detection.backend()).as("folders step 0: the volume root keeps a size limit")
                .isEqualTo(HostFixtures.btrfs());
            sharedFolderJourney();
        } finally {
            Db.run(datasource, () -> System.out.println("=== folders cleanup: computers -> "
                + Computers.removeAllOf(appId) + ", folders -> " + SandboxFolders.removeAllOf(appId)));
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedRoot);
        }
    }

    private void sharedFolderJourney() throws Exception {
        // 1. A folder of 16 MB on the Incus of the app's own machine.
        HttpResponse<String> made = call("POST", "/api/v1/sandbox-folders", "{\"name\": \"" + FOLDER
            + "\", \"quota_mb\": 16}", LONG_CALL);
        System.out.println("=== folders step 1: " + made.statusCode() + " " + made.body());
        assertThat(made.statusCode()).as("folders step 1: made (%s)", made.body()).isEqualTo(201);
        String folder = String.valueOf(json(made).get("id"));
        // The app's own name is stored with its owner's part (SharedFolders.ownedName), which the host directory follows.
        String hostPath = Db.supply(datasource, () -> SharedFolders.hostPathOf(Models.get(SharedFolderModel.class)
            .findNamed(Models.get(HostModel.class).findByName(INCUS_HOST).get(HostModel.ID),
                SharedFolders.ownedName(appId, FOLDER))));
        assertThat(hostPath).as("folders step 1: the host directory carries the owner's part")
            .endsWith("/shared/" + SharedFolders.ownedName(appId, FOLDER));
        System.out.println("=== folders step 1: on the host " + remote.hostCommand("ls", "-ldn", hostPath));

        // 2. Two computers that read and write it, made with it.
        String writes = "[{\"folder\": \"" + folder + "\", \"path\": \"/srv/shared\", \"writes\": true}]";
        int a = ((Number) make(256, 1, writes).get("id")).intValue();
        int b = ((Number) make(256, 1, writes).get("id")).intValue();
        System.out.println("=== folders step 2: A's config\n" + remote.hostCommand("incus", "config", "show",
            handleOf(a)));

        // 3. A writes, B reads and appends, A sees the append: their commands run in the folder's group.
        assertThat(shell(a, "echo a > /srv/shared/from-a", 60)).as("folders step 3: A writes")
            .containsEntry("exit_code", 0);
        assertThat(shell(b, "cat /srv/shared/from-a && echo b >> /srv/shared/from-a", 60))
            .as("folders step 3: B reads it and appends").containsEntry("exit_code", 0).containsEntry("stdout", "a\n");
        assertThat(shell(a, "cat /srv/shared/from-a", 60)).as("folders step 3: THE ASSERTION, A sees the append")
            .containsEntry("stdout", "a\nb\n");

        // 3a. A user A's owner makes there and adds to the folder's group (named from the folder's code, root its
        //     member) writes in it from a command run as that user, in its own home, and B's root changes what it
        //     wrote.
        String group = SharedFolders.guestGroupName(folder);
        Map<String, Object> added = shell(a, "getent group " + group + " && useradd -m cc3-writer && usermod -aG "
            + group + " cc3-writer && id -u cc3-writer", 60);
        System.out.println("=== folders step 3a: " + added);
        assertThat(List.of(added.get("exit_code"), added.get("stdout").toString().startsWith(group + ":x:")
                && added.get("stdout").toString().contains(":root")))
            .as("folders step 3a: the folder's group is there, root in it, and the user is added")
            .isEqualTo(List.of(0, true));
        String[] lines = added.get("stdout").toString().strip().split("\n");
        int writer = Integer.parseInt(lines[lines.length - 1].strip());
        Map<String, Object> wrote = shellAs(a, writer, "id -Gn; echo user > /srv/shared/from-user && pwd && echo $HOME",
            60);
        System.out.println("=== folders step 3a: as the user " + wrote);
        assertThat(wrote).as("folders step 3a: THE ASSERTION, the user writes through the folder's group")
            .containsEntry("exit_code", 0)
            .containsEntry("stdout", "cc3-writer " + group + "\n/home/cc3-writer\n/home/cc3-writer\n");
        assertThat(shell(b, "echo root-b >> /srv/shared/from-user && cat /srv/shared/from-user", 60))
            .as("folders step 3a: THE ASSERTION, B's root changes what that user wrote")
            .containsEntry("exit_code", 0).containsEntry("stdout", "user\nroot-b\n");

        // 4. What B made is nobody's in A, as their numbers are apart, and still A's group's to write.
        shell(b, "echo b > /srv/shared/from-b", 60);
        Map<String, Object> seen = shell(a, "stat -c '%u %g %A' /srv/shared/from-b; echo a >> /srv/shared/from-b "
            + "&& cat /srv/shared/from-b", 60);
        System.out.println("=== folders step 4: in A " + seen + "; on the host "
            + remote.hostCommand("ls", "-ln", hostPath) + remote.hostCommand("getfacl", "-n", hostPath + "/from-b"));
        assertThat(seen.get("stdout").toString()).as("folders step 4: B's file is nobody's in A")
            .startsWith("65534 ");
        assertThat(seen).as("folders step 4: THE ASSERTION, and A writes it through the folder's group")
            .containsEntry("exit_code", 0);

        // 5. A write past the size limit fails inside the computer.
        Map<String, Object> past = shell(a, "dd if=/dev/zero of=/srv/shared/big bs=1M count=32 2>&1; echo end $?; "
            + "rm -f /srv/shared/big", 120);
        System.out.println("=== folders step 5: " + past);
        assertThat(past.get("stdout").toString()).as("folders step 5: THE ASSERTION, refused past 16 MB")
            .containsIgnoringCase("quota").doesNotContain("end 0");

        // 6. A third computer mounts it read only: it reads, cannot write and holds no group of the folder.
        int c = ((Number) make(256, 1, "[{\"folder\": \"" + folder + "\", \"path\": \"/srv/shared\"}]").get("id"))
            .intValue();
        Map<String, Object> reader = shell(c, "cat /srv/shared/from-a; touch /srv/shared/from-c 2>&1; echo end $?; "
            + "getent group " + group + " || echo no group; ls -ln /srv/shared", 60);
        System.out.println("=== folders step 6: " + reader);
        assertThat(reader.get("stdout").toString()).as("folders step 6: THE ASSERTION, read, never written")
            .startsWith("a\nb\n").containsIgnoringCase("read-only").doesNotContain("end 0").contains("no group\n");

        // 7. A running computer's folders change at its next start, and the answer says so.
        HttpResponse<String> changed = call("PUT", "/api/v1/sandboxes/" + a + "/folders", "{\"folders\": [{\"folder\": \""
            + folder + "\", \"path\": \"/mnt/shared\", \"writes\": true}]}", LONG_CALL);
        assertThat(json(changed)).as("folders step 7: changed (%s)", changed.body())
            .containsEntry("folders_effective", "next_start");
        post(a, "/stop");
        post(a, "/start");
        assertThat(shell(a, "cat /mnt/shared/from-a; test -e /srv/shared/from-a || echo moved", 60))
            .as("folders step 7: THE ASSERTION, mounted at its new path after the restart")
            .containsEntry("stdout", "a\nb\nmoved\n");

        // 7a. The app's backup reads its folder from a read-only snapshot while all three computers run, the folder's
        //     name, size limit, group and uses beside its content (InstanceBackups captures it so; the whole app
        //     backup's own orchestration is ApplicationBackupRecoveryTest's, this app never being deployed).
        Path staged = Files.createTempDirectory("cc4-folder-backup");
        Row stored = Db.supply(datasource, () -> Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId))
            .getFirst());
        int folderGroup = stored.get(SharedFolderModel.GROUP_ID);
        Now.Stopwatch reading = Now.stopwatch();
        List<SharedFolders.ArchivedFolder> read = Db.supply(datasource, () -> SharedFolders.archiveOwned(
            List.of(stored), staged, 64L << 20));
        System.out.println("=== folders step 7a: read in " + reading.realNanos() / 1_000_000 + " ms: " + read
            + "; snapshots left " + snapshotsLeft(hostPath));
        SharedFolders.ArchivedFolder archived = read.getFirst();
        assertThat(List.of(archived.name(), archived.quotaBytes(), archived.group(), archived.uses().size()))
            .as("folders step 7a: its name, size limit, group and three uses")
            .isEqualTo(List.of(FOLDER, 16L << 20, folderGroup, 3));
        assertThat(archived.uses()).as("folders step 7a: A's use as it stands now")
            .anyMatch(use -> use.path().equals("/mnt/shared") && use.writes());
        assertThat(List.of(daemonState(handleOf(a)), daemonState(handleOf(b)), daemonState(handleOf(c)),
                snapshotsLeft(hostPath))).as("folders step 7a: THE ASSERTION, no computer stopped and no snapshot left")
            .isEqualTo(List.of("RUNNING", "RUNNING", "RUNNING", ""));
        List<BackupManifest.FolderEntry> carried = List.of(new BackupManifest.FolderEntry(archived.name(),
            archived.quotaBytes(), archived.group(), archived.uses(), new BackupManifest.PayloadEntry(
                archived.file().getFileName().toString(), "0".repeat(64), archived.size()), archived.usedBytes()));
        Map<String, Path> contents = Map.of(FOLDER, archived.file());
        System.out.println("=== folders step 7a: held " + archived.usedBytes() + " bytes as the storage counts them");

        // 7a2. (review of 2026-12-08) A folder's archive is its tenant's writing: put back through the product's own
        //      unpack into an empty folder of the area, its links lead nowhere while its members unpack (those through
        //      them fail it), nothing lands outside and no file keeps a set-user or set-group bit; into a folder that
        //      holds anything it is refused before tar reads a byte. (second review) The confined unpack is the
        //      helper's alone, a root controller's too; a declared volume's unpack keeps the set-id bits its archive
        //      holds, as the volume it was read from held them.
        String outside = "/tmp/" + FOLDER_PREFIX + "outside";
        remote.hostCommand("sh", "-c", "'rm -rf " + outside + " && mkdir " + outside + "'");
        Row incusRow = Db.supply(datasource, () -> Models.get(HostModel.class).findByName(INCUS_HOST));
        StorageAreas.Area area = Db.supply(datasource, () -> SharedFolders.areaOf(stored, incusRow));
        VolumeOperations operations = Db.supply(datasource, () -> StorageAreas.operations(incusRow, area));
        String untrusted = SharedFolders.pathOn(area, FOLDER_PREFIX + "untrusted");
        String declared = SharedFolders.pathOn(area, FOLDER_PREFIX + "declared");
        Path tar = HostFixtures.untrustedArchive(staged, outside, "../../../../../.." + outside);
        try {
            operations.create(untrusted);
            Throwable unpacked = catchThrowable(() -> operations.restore(untrusted, tar, null, true));
            String landed = remote.hostCommand("sh", "-c", "'stat -c \"%n %a\" " + untrusted + "/suid " + untrusted
                + "/sgid " + untrusted + "/sgdir; ls -A " + outside + "; echo end'");
            System.out.println("=== folders step 7a2: " + unpacked + "\n" + landed);
            assertThat(said(unpacked)).as("folders step 7a2: the members through the links fail it")
                .contains("through");
            assertThat(landed).as("folders step 7a2: THE ASSERTION, nothing outside, no file's bit, the directory's kept")
                .isEqualTo(untrusted + "/suid 755\n" + untrusted + "/sgid 755\n" + untrusted + "/sgdir 2775\nend");
            Throwable standing = catchThrowable(() -> operations.restore(untrusted, tar, null, true));
            assertThat(said(standing)).as("folders step 7a2: THE ASSERTION, refused into a folder holding any")
                .contains("is not empty");
            operations.create(declared);
            Throwable asArchived = catchThrowable(() -> operations.restore(declared, tar, null, false));
            String kept = remote.hostCommand("sh", "-c", "'stat -c \"%n %a\" " + declared + "/suid " + declared
                + "/sgid; echo end'");
            System.out.println("=== folders step 7a2, a declared volume's: " + asArchived + "\n" + kept);
            assertThat(kept).as("folders step 7a2: THE ASSERTION, a declared volume's set-id bits kept as archived")
                .isEqualTo(declared + "/suid 4755\n" + declared + "/sgid 2755\nend");
        } finally {
            operations.destroy(untrusted);
            operations.destroy(declared);
            remote.hostCommand("sh", "-c", "'rm -rf " + outside + "'");
        }

        // 7b. Put back while computers using it run: refused, naming them, nothing changed.
        Throwable running = Db.supply(datasource, () -> catchThrowable(() -> SandboxFolders.requireRestorable(
            Models.get(InstanceModel.class).findById(appId), carried)));
        System.out.println("=== folders step 7b: " + running);
        assertThat(running instanceof Violations refused ? refused.all().getFirst().message().key() : running)
            .as("folders step 7b: refused while they run").isEqualTo("backup_folder_in_use");

        // 7c. Its computers stopped and the folder changed on the host, it is put back: what was written since is
        //     gone, the content and its group are back, and A writes in it again at its next start.
        for (int sandbox : List.of(a, b, c)) {
            post(sandbox, "/stop");
        }
        remote.hostCommand("sh", "-c", "'echo changed > " + hostPath + "/from-a; touch " + hostPath + "/since'");
        Now.Stopwatch putting = Now.stopwatch();
        SandboxFolders.PutBackFolders replaced = Db.supply(datasource, () -> putBack(appId, carried,
            contents));
        System.out.println("=== folders step 7c: put back in " + putting.realNanos() / 1_000_000 + " ms: " + replaced
            + "; on the host " + remote.hostCommand("ls", "-lan", hostPath));
        assertThat(remote.hostCommand("sh", "-c", "'cat " + hostPath + "/from-a; test -e " + hostPath
                + "/since || echo none; stat -c %g " + hostPath + "'").strip())
            .as("folders step 7c: THE ASSERTION, its content and group as backed up")
            .isEqualTo("a\nb\nnone\n" + folderGroup);
        post(a, "/start");
        assertThat(shell(a, "echo again >> /mnt/shared/from-a && cat /mnt/shared/from-a", 60))
            .as("folders step 7c: A writes in it again").containsEntry("stdout", "a\nb\nagain\n");

        // 7d. Removed since (its other computers gone, A's use taken away while stopped), it is made again with its
        //     group and content, and its use attached again to A, the computer that still exists.
        post(a, "/stop");
        assertThat(call("PUT", "/api/v1/sandboxes/" + a + "/folders", "{\"folders\": []}", LONG_CALL).statusCode())
            .as("folders step 7d: A's use taken away").isEqualTo(200);
        for (int sandbox : List.of(b, c)) {
            assertThat(call("DELETE", "/api/v1/sandboxes/" + sandbox, null, LONG_CALL).body())
                .as("folders step 7d: computer removed").contains("\"destroyed\"");
        }
        assertThat(call("DELETE", "/api/v1/sandbox-folders/" + folder, null, LONG_CALL).statusCode())
            .as("folders step 7d: the folder removed").isEqualTo(200);
        SandboxFolders.PutBackFolders remade = Db.supply(datasource, () -> putBack(appId, carried,
            contents));
        System.out.println("=== folders step 7d: " + remade + "; on the host " + remote.hostCommand("ls", "-lan",
            hostPath));
        assertThat(List.of(remade.folders(), remade.usesLeft().size()))
            .as("folders step 7d: made again, B's and C's uses left as their computers are gone")
            .isEqualTo(List.of(List.of(FOLDER), 2));
        assertThat(remote.hostCommand("sh", "-c", "'stat -c %g " + hostPath + "'").strip())
            .as("folders step 7d: with its group").isEqualTo(String.valueOf(folderGroup));
        post(a, "/start");
        assertThat(shell(a, "cat /mnt/shared/from-a && echo remade >> /mnt/shared/from-a", 60))
            .as("folders step 7d: THE ASSERTION, A mounts it again with its content and writes")
            .containsEntry("exit_code", 0).containsEntry("stdout", "a\nb\n");
        String folderAgain = String.valueOf(((Map<?, ?>) ((List<?>) json(call("GET", "/api/v1/sandbox-folders", null,
            LONG_CALL)).get("folders")).getFirst()).get("id"));
        FileTrees.deleteQuietly(staged);

        // 8. Not removed while a computer has it; once they are gone it goes, its directory with it.
        HttpResponse<String> busy = call("DELETE", "/api/v1/sandbox-folders/" + folderAgain, null, LONG_CALL);
        assertThat(List.of(busy.statusCode(), String.valueOf(ApiSupport.codeOf(busy.body()))))
            .as("folders step 8: refused while attached (%s)", busy.body())
            .isEqualTo(List.of(409, "sandbox_folder_in_use"));
        for (int sandbox : List.of(a)) { // B and C went in step 7d
            assertThat(call("DELETE", "/api/v1/sandboxes/" + sandbox, null, LONG_CALL).body())
                .as("folders step 8: computer removed").contains("\"destroyed\"");
        }
        HttpResponse<String> gone = call("DELETE", "/api/v1/sandbox-folders/" + folderAgain, null, LONG_CALL);
        assertThat(gone.statusCode()).as("folders step 8: removed (%s)", gone.body()).isEqualTo(200);
        assertThat(remote.hostCommand("sh", "-c", "'test -e " + hostPath + " && echo kept || echo gone'").strip())
            .as("folders step 8: its directory with it").isEqualTo("gone");

        // 9. Nothing of this class or this controller is left on the daemon.
        String left = leftOnHost();
        System.out.println("=== folders step 9: left -> [" + left + "]");
        assertThat(left).as("folders step 9: THE ASSERTION, nothing left").isEmpty();
    }


    /**
     * @return the snapshots of the folder at that host path the live host still holds, one per line, empty for none:
     *         where every copy of a folder lands, {@code <area>/.snapshots/<parent>/<name>@<label>}
     *         (ShellVolumeOperations.snapshotPathFor)
     */
    private static String snapshotsLeft(String hostPath) throws IOException {
        String parent = PosixPaths.parentOf(hostPath);
        String tree = PosixPaths.parentOf(parent) + "/" + VolumeOperations.SNAPSHOT_DIRECTORY + "/"
            + PosixPaths.nameOf(parent);
        String listed = remote.hostCommand("sh", "-c", "'if [ -d " + tree + " ]; then ls -1A -- " + tree + "; fi'");
        return listed.lines().filter(name -> name.startsWith(PosixPaths.nameOf(hostPath) + "@"))
            .collect(Collectors.joining("\n"));
    }

    /** @return what a refusal says in English, or the throwable as it prints */
    private static String said(Throwable thrown) {
        return thrown instanceof Violations refused ? MicrocopyText.say(refused.all().getFirst().message())
            : String.valueOf(thrown);
    }

    /** @return the instances and volumes of this class or this controller the live host's Incus still holds */
    private static String leftOnHost() {
        try {
            String scope = Db.supply(datasource, () -> ControllerScope.scoped(""));
            return remote.hostCommand("sh", "-c", "'(incus list -f csv -c n; incus storage volume list default "
                + "-f csv -c n) | grep -e " + PREFIX + " -e " + FOLDER_PREFIX + " -e " + scope + " || true'").strip();
        } catch (IOException | RuntimeException unread) {
            return "unread: " + unread.getMessage();
        }
    }

    /** Allows the app three computers of 256 MB together running and 64 MB of its own folders, as an operator does. */
    private static void allowFolders() {
        Db.run(datasource, () -> {
            Row row = Models.get(InstanceModel.class).findById(appId);
            Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(row));
            settings.put(ApplicationKind.COMPUTERS_ALLOWED.getName(), 3);
            settings.put(ApplicationKind.COMPUTER_MEMORY_ALLOWED_MB.getName(), 1024);
            settings.put(ApplicationKind.FOLDER_ALLOWED_MB.getName(), 64);
            settings.put(ApplicationKind.FOLDER_LARGEST_MB.getName(), 64);
            row.set(InstanceModel.SETTINGS, settings);
            Models.get(InstanceModel.class).save(row);
        });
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
        return make(memoryMb, diskGb, "[]");
    }

    private static Map<String, Object> make(int memoryMb, int diskGb, String folders) throws Exception {
        HttpResponse<String> answer = call("POST", "/api/v1/sandboxes", "{\"tier\": \"computer\", \"image\": \""
            + IMAGE + "\", \"memory_mb\": " + memoryMb + ", \"disk_gb\": " + diskGb + ", \"folders\": " + folders
            + "}", LONG_CALL);
        assertThat(answer.statusCode()).as("made (%s)", answer.body()).isEqualTo(201);
        return json(answer);
    }

    private static Map<String, Object> post(int sandboxId, String verb) throws Exception {
        HttpResponse<String> answer = call("POST", "/api/v1/sandboxes/" + sandboxId + verb, "{}", LONG_CALL);
        assertThat(answer.statusCode()).as("%s (%s)", verb, answer.body()).isEqualTo(200);
        return json(answer);
    }

    private static Map<String, Object> shell(int sandboxId, String line, int timeoutSeconds) throws Exception {
        return shellAs(sandboxId, null, line, timeoutSeconds);
    }

    /** @return a shell line run in the computer as that user number, root for null */
    private static Map<String, Object> shellAs(int sandboxId, Integer user, String line, int timeoutSeconds)
            throws Exception {
        HttpResponse<String> ran = call("POST", "/api/v1/sandboxes/" + sandboxId + "/exec", "{\"command\": [\"sh\", "
            + "\"-c\", " + Json.stringify(line) + "], \"timeout_seconds\": " + timeoutSeconds
            + (user == null ? "" : ", \"user\": " + user) + "}", LONG_CALL);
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

    /** Puts the folders back as an in-place restore does: fetched beside first, then swapped, the copies let go. */
    private static SandboxFolders.@NonNull PutBackFolders putBack(int appId,
                                                                  @NonNull List<BackupManifest.FolderEntry> carried,
                                                                  @NonNull Map<String, Path> contents) {
        InstanceVolumes.Filler fromTars = (name, path, onArea) -> onArea.restore(path, contents.get(name), null, true);
        String stamp = "cc3-" + Now.instant().toEpochMilli();
        Map<String, String> copies = SandboxFolders.fetch(appId, carried, fromTars, stamp);
        try {
            List<SandboxFolders.Swapped> swapped = new ArrayList<>();
            SandboxFolders.PutBackFolders put = SandboxFolders.restore(appId, carried, fromTars, copies, stamp,
                swapped);
            swapped.forEach(each -> SharedFolders.dropWayBack(each.folder(), each.back()));
            return put;
        } finally {
            SandboxFolders.dropCopies(appId, copies);
        }
    }
}
