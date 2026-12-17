package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgKeys;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.test.support.PrivateNetworkBootFixture;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An app's folders restored from a Borg repository on real kernel code (design BG0 module 3, live): one throwaway Incus
 * virtual machine on the test server, its volume root on Btrfs and a storage area on XFS, the real helper installed
 * there; a Docker app with a kept folder on each and one not kept. Its backup restored as a new app and in place, each
 * first stopped in the middle of its fetch, then whole: every entry's type, owner and group by number, mode, time, size,
 * link count, link target, content and ACL compared with what the folders held when backed up, a sparse file's
 * blocks, how long each took and how long the app stood still.
 *
 * AIDEV-NOTE: the machine is named {@code bg3-<random>} and deleted at the end, also when a step fails; what the host
 * still lists of it is printed. "Stopped in the middle" is the restoring thread interrupted as a stopping server
 * interrupts it (BorgBackupLiveTest's shape), then the boot's settle run: the machine and its folders are what is
 * read.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgRestoreLiveTest extends HohenheimHttpTestBase {

    private static final String SERVER = HostModel.LOCAL_HOST_NAME;
    private static final String ROOT = "/srv/hoh-volumes";
    private static final String XFS = "/srv/hoh-xfs";

    /** Each entry below the folder: path, type, owner, mode, time, size, links, then its target, hash and ACL. */
    private static final String ENTRIES = "find . -mindepth 1 | LC_ALL=C sort | while read -r f; do"
        + " printf '%s|%s|' \"$f\" \"$(stat -c '%F|%u:%g|%a|%Y|%s|%h' \"$f\")\";"
        + " if [ -L \"$f\" ]; then printf '%s' \"$(readlink \"$f\")\";"
        + " elif [ -f \"$f\" ]; then printf '%s' \"$(sha256sum < \"$f\" | cut -c1-16)\"; fi;"
        + " printf '|%s\\n' \"$(getfacl -cp \"$f\" 2>/dev/null | tr '\\n' ',')\"; done";

    private static LiveIncusHost daystrom;
    private static String vm;
    private static final List<String> FACTS = new CopyOnWriteArrayList<>();

    @Test
    void aBackupComesBackAsANewAppAndInPlaceWholeThroughStops() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        System.out.println("BG3 LIVE the test server: " + daystrom.hostCommand("cat", "/etc/hostname").trim() + "; "
            + daystrom.hostCommand("df", "-h", "/").trim());
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        vm = "bg3-" + UUID.randomUUID().toString().substring(0, 8);
        HostShell shell = daystrom.guestShell(vm);
        daystrom.launchMachine(vm, "6GiB", "btrfs-progs xfsprogs sudo acl attr curl ca-certificates docker.io"
            + " docker-cli nftables", "b", "x");
        in("(docker pull -q alpine:3.21 >/dev/null 2>&1 &)", 30);
        in("set -e; for n in b x; do eval d_$n=$(lsblk -dnr -o NAME,SERIAL | awk -v s=incus_$n '$2 == s { print $1 }');"
            + " done; mkfs.btrfs -q -f /dev/$d_b; mkdir -p " + ROOT + " " + XFS + "; mount /dev/$d_b " + ROOT + ";"
            + " mkfs.xfs -q -f /dev/$d_x; mount -o prjquota /dev/$d_x " + XFS, 120);
        daystrom.installHelper(vm, "--volume-root " + ROOT + " --area " + XFS);
        Runnable controller = daystrom.controllerIn(vm, shell);
        Boolean nftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        String savedRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, ROOT);
        try {
            Db.run(APP.database(), () -> {
                HostFixtures.LocalHostState local = HostFixtures.captureLocal();
                try {
                    journey(shell, endpoint);
                } catch (Exception failed) {
                    throw new IllegalStateException(failed);
                } finally {
                    local.restore();
                }
            });
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, nftables);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedRoot);
            controller.run();
            System.out.println("BG3 LIVE FACTS: " + String.join("; ", FACTS));
        }
    }

    private static void journey(@NonNull HostShell shell, @NonNull URI endpoint) throws Exception {
        Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
        HostFixtures.setVolumeRootKind(HostModel.localHostId(), HostFixtures.btrfs());
        HostFixtures.makeLocalPlaceable(2048);
        StorageAreas.register(server, "bg3xfs", XFS, shell);
        BorgServer repositories = BorgServer.start(new HostService().clientFor(SERVER), SERVER,
            "bg3-sshd-" + UUID.randomUUID().toString().substring(0, 8), null);
        repositories.authorize(BorgKeys.pendingPublicKey().fileLine());
        String[] offered = repositories.exec("cat", "/etc/ssh/ssh_host_ed25519_key.pub").strip().split(" ");
        String tag = McpCalls.letters();
        String name = "bg3 live " + tag;
        List<Integer> apps = new ArrayList<>();
        InstanceService service = new InstanceService();
        try (PrivateNetworkBootFixture ignored = new PrivateNetworkBootFixture()) {
            PrivateNetworkBootFixture.declare(StorageKinds.PRIVATE_NETWORKS, true);
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser()
                .get(UserModel.ID), "Test Admin");
            McpHttpSession.Answer attached = admin.call("backup_target_set", Map.of("name", name, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", repositories.address("root",
                    BorgServer.ALLOWED + "/live-" + tag), "host_key", offered[0] + " " + offered[1],
                    "passphrase", "live-passphrase-" + tag)));
            assertThat(attached.error()).as("setup: created and attached, " + attached.text()).isFalse();
            int storageId = Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
                .where(BackupTargetModel.NAME.eq(name)).first()).get(BackupTargetModel.ID);

            // 1. An app with a kept folder on Btrfs (owners, modes, times, a hard and a symbolic link, an ACL, a
            //    sparse file and 40 MB of random bytes), one on the XFS area and one not kept; backed up.
            int app = app("bg3-app-" + tag, storageId);
            apps.add(app);
            String data = InstanceVolumes.declareOnHost(app, "data", "/data", null, false, null, null, null, null)
                .get(InstanceVolumeModel.HOST_PATH);
            String logs = InstanceVolumes.declareOnHost(app, "logs", "/logs", null, false, null, null, null, "bg3xfs")
                .get(InstanceVolumeModel.HOST_PATH);
            InstanceVolumes.declareOnHost(app, "cache", "/cache", null, false, null, null, null, null, false);
            service.deploy(app);
            in("set -e; cd " + data + "; echo one > notes.txt; chown 1234:5678 notes.txt; chmod 0640 notes.txt;"
                + " setfacl -m u:4321:r notes.txt; touch -d '2020-01-02 03:04:05' notes.txt; ln notes.txt hard.txt;"
                + " ln -s notes.txt soft.txt; mkdir sub; echo deep > sub/deep.txt; chmod 0700 sub;"
                + " dd if=/dev/zero of=sparse.bin bs=1 count=0 seek=67108864 2>/dev/null;"
                + " printf end | dd of=sparse.bin bs=1 seek=1000 conv=notrunc 2>/dev/null;"
                + " head -c 40000000 /dev/urandom > blob.bin; cd " + logs + "; echo started > app.log;"
                + " chown 4321:4321 app.log; setfacl -m g:777:rw app.log", 120);
            String backedUp = listing(data) + "\n--\n" + listing(logs);
            InstanceBackups backups = new InstanceBackups();
            int first = backups.backupNow(app);
            in("set -e; echo two > " + data + "/notes.txt; echo since > " + data + "/since.txt; echo since > "
                + logs + "/app.log", 30);
            String since = listing(data) + "\n--\n" + listing(logs);
            FACTS.add("areas: data on " + in("findmnt -n -o FSTYPE --target " + data, 30) + ", logs on "
                + in("findmnt -n -o FSTYPE --target " + logs, 30));

            // 2. As a new app, Hohenheim stopped while it fetches: no app made, nothing left of its folders.
            String stoppedName = "bg3-stopped-" + tag;
            Outcome stoppedNew = stopWhileFetching("as a new app", () -> backups.restoreToNew(first, stoppedName,
                null).instanceId());
            InstanceBackups.recoverInterrupted();
            Row made = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(stoppedName))
                .first();
            FACTS.add("new app stopped after " + stoppedNew.millis + " ms: " + stoppedNew.failure);
            assertThat(List.of(String.valueOf(made), leftBeside(), helpers()))
                .as("step 2: THE ASSERTION, no app made, nothing beside, no helper").isEqualTo(List.of("null", "",
                    ""));

            // 3. As a new app, whole: every entry as backed up, the folder not kept empty.
            long started = System.nanoTime();
            int restored = backups.restoreToNew(first, "bg3-new-" + tag, null).instanceId();
            apps.add(restored);
            FACTS.add("new app in " + (System.nanoTime() - started) / 1_000_000 + " ms");
            assertThat(listing(hostPath(restored, "data")) + "\n--\n" + listing(hostPath(restored, "logs")))
                .as("step 3: THE ASSERTION, every entry as backed up").isEqualTo(backedUp);
            assertThat(List.of(in("ls -A " + hostPath(restored, "cache"), 30), sparseBlocks(hostPath(restored,
                "data")) < 2048)).as("step 3: not kept, empty; the sparse file still sparse").isEqualTo(List.of("",
                    true));

            // 4. In place, Hohenheim stopped while it fetches: the app as it was and running, nothing beside.
            Outcome stoppedHere = stopWhileFetching("in place", () -> backups.restoreInPlace(first, () -> { })
                .before());
            InstanceBackups.recoverInterrupted();
            FACTS.add("in place stopped after " + stoppedHere.millis + " ms: " + stoppedHere.failure);
            assertThat(List.of(listing(data) + "\n--\n" + listing(logs), running(app), leftBeside(), helpers()))
                .as("step 4: THE ASSERTION, as it was, running, nothing beside, no helper")
                .isEqualTo(List.of(since, true, "", ""));

            // 5. In place, whole: every entry as backed up, the app running again; how long it stood still.
            started = System.nanoTime();
            backups.restoreInPlace(first, () -> { });
            FACTS.add("in place in " + (System.nanoTime() - started) / 1_000_000 + " ms, the app stood still "
                + stoodStill(app) + " ms");
            assertThat(List.of(listing(data) + "\n--\n" + listing(logs), running(app), leftBeside(),
                    sparseBlocks(data) < 2048))
                .as("step 5: THE ASSERTION, every entry as backed up, running, nothing beside, still sparse")
                .isEqualTo(List.of(backedUp, true, "", true));
        } finally {
            for (int each : apps) {
                try {
                    service.destroy(each);
                } catch (RuntimeException left) {
                    System.out.println("BG3 LIVE CLEANUP: " + left.getMessage());
                }
            }
            Row storage = Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).first();
            if (storage != null) {
                Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.TARGET_ID.eq(
                    storage.get(BackupTargetModel.ID))).delete();
            }
            Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).delete();
            repositories.close();
        }
    }

    /** How a restore stopped in the middle ended: its failure and when. */
    private record Outcome(long millis, @NonNull String failure) {
    }

    /**
     * Runs a restore on a thread of its own and interrupts it, as a stopping server does, once a helper fetches a
     * folder for it.
     */
    private static @NonNull Outcome stopWhileFetching(@NonNull String what, @NonNull Callable<Integer> restore)
            throws Exception {
        Runnable work = ExecutionContext.wrap(() -> Db.run(APP.database(), () -> {
            try {
                restore.call();
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        }));
        Racers racers = Racers.named(what);
        long started = System.nanoTime();
        Racers.Running<Integer> running = racers.start(what, () -> {
            try {
                work.run();
                return 0;
            } finally {
                racers.close();
            }
        });
        Poll.until("a helper fetches " + what, Duration.ofMinutes(3), () -> !helpers().isEmpty());
        running.thread().interrupt();
        Racers.Outcome<Integer> ended = running.await(Duration.ofMinutes(2));
        assertThat(ended.failure()).as(what + ": stopped, it did not finish").isNotNull();
        return new Outcome((System.nanoTime() - started) / 1_000_000, String.valueOf(ended.failure()));
    }

    /** @return a Docker app of the controller's own server backing up to the storage, stopping at once when asked */
    private static int app(@NonNull String name, int storageId) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag", "3.21",
            "memory_limit_mb", 64, "command", "/bin/sh -c \"trap 'exit 0' TERM; while true; do sleep 1; done\"")));
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
        row.set(InstanceModel.BACKUP_TARGET_ID, storageId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** @return the host path of an app's declared folder */
    private static @NonNull String hostPath(int app, @NonNull String folder) {
        return Objects.requireNonNull(Models.get(InstanceVolumeModel.class).find().noCache()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(app)).where(InstanceVolumeModel.NAME.eq(folder)).first(),
            folder + " of " + app).get(InstanceVolumeModel.HOST_PATH);
    }

    private static @NonNull String listing(@NonNull String folder) {
        return in("cd " + folder + " && " + ENTRIES, 120);
    }

    private static long sparseBlocks(@NonNull String folder) {
        return Long.parseLong(in("stat -c %b " + folder + "/sparse.bin", 30));
    }

    /** @return whether the app's container runs */
    private static boolean running(int app) {
        return "true".equals(in("docker inspect -f '{{.State.Running}}' "
            + new InstanceService().resolve(app).spec().handle(), 30));
    }

    /** @return the milliseconds between the app's container's last stop and its start after it */
    private static long stoodStill(int app) {
        String[] times = in("docker inspect -f '{{.State.FinishedAt}} {{.State.StartedAt}}' "
            + new InstanceService().resolve(app).spec().handle(), 30).split(" ");
        return Duration.between(Instant.parse(times[0]), Instant.parse(times[1])).toMillis();
    }

    /** @return every folder fetched beside or copy left on the machine's two areas */
    private static @NonNull String leftBeside() {
        return in("find " + ROOT + " " + XFS + " -maxdepth 4 \\( -name '*@unpack*' -o -name '*@unpacked*' \\)"
            + " 2>/dev/null || true", 60);
    }

    /** @return the restore helpers running or left on the machine */
    private static @NonNull String helpers() {
        return in("docker ps -aq --filter label=" + BorgHelper.RESTORE_LABEL, 30);
    }

    @AfterAll
    static void tearDown() {
        if (vm != null) {
            System.out.println("BG3 LIVE LEFT " + vm + ": " + daystrom.removeGuest(vm, vm + "-b", vm + "-x"));
        }
    }

    /** @return what a script printed in the machine as root, trimmed; failing the test with its words otherwise */
    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return daystrom.guestRun(vm, script, timeoutSeconds);
    }
}
