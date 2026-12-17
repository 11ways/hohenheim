package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.backup.BackupRun;
import be.elevenways.hohenheim.server.backup.borg.BorgAddress;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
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
import be.elevenways.protoblast.common.i18n.Microcopy;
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
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SshKeyPair;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.test.support.PrivateNetworkBootFixture;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An app's folders backed up to a Borg repository on real kernel code (design BG0 module 2, live): one throwaway Incus
 * virtual machine on the test server standing in for the controller's own server, its volume root on Btrfs and a
 * storage area on XFS, the REAL helper installed there; a Docker app with a kept folder on each and one not kept, its
 * helpers and the repository's server on the machine's own daemon behind its real network policy. Two backups with
 * one file changed between them, each archive's content, owners and modes compared by a plain Borg client given only
 * the address and the passphrase; how long the app stood still and what the second backup sent; Hohenheim stopped in
 * the middle of a run and its run followed again to COMPLETE; the repository's server cut off half way (FAILED in
 * words, no copy left, the next backup whole).
 *
 * AIDEV-NOTE: the machine and its volumes are named {@code bg2-<random>} and deleted at the end, also when a step
 * fails; what the host still lists of them is printed. "Hohenheim stopped" is the sending thread interrupted as a
 * stopping server interrupts it, then the boot settle run on a row a former process wrote: the helper is a container
 * on the machine and goes on meanwhile, which is what is proved. The cut is the repository server's container paused:
 * its connection stands open and silent, as a cable pulled half way leaves it.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgBackupLiveTest extends HohenheimHttpTestBase {

    private static final String SERVER = HostModel.LOCAL_HOST_NAME;
    private static final String ROOT = "/srv/hoh-volumes";
    private static final String XFS = "/srv/hoh-xfs";

    /** A folder's owner and mode, then each file's path, owner, mode and content hash, run inside the folder. */
    private static final String LISTING = "stat -c '. %u:%g %a' . && find . -mindepth 1 -type f | sort | while read -r f;"
        + " do printf '%s %s ' \"$f\" \"$(stat -c '%u:%g %a' \"$f\")\"; sha256sum < \"$f\" | cut -d' ' -f1; done";

    private static LiveIncusHost daystrom;
    private static String vm;
    private static final List<String> FACTS = new CopyOnWriteArrayList<>();

    @Test
    void anAppsFoldersGoToARepositoryAndComeBackWholeThroughStopsAndCuts() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        System.out.println("BG2 LIVE the test server: " + daystrom.hostCommand("cat", "/etc/hostname").trim() + "; "
            + daystrom.hostCommand("df", "-h", "/", "/var/lib/incus/storage-pools/default").trim());
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        vm = "bg2-" + UUID.randomUUID().toString().substring(0, 8);
        HostShell shell = daystrom.guestShell(vm);
        daystrom.launchMachine(vm, "6GiB", "btrfs-progs xfsprogs sudo acl attr curl ca-certificates docker.io"
            + " docker-cli nftables", "b", "x");
        in("(docker pull -q alpine:3.21 >/dev/null 2>&1 &)", 30);
        // 1. The volume root on Btrfs, a storage area on XFS with project quotas; the real installer's helper over both.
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
            System.out.println("BG2 LIVE FACTS: " + String.join("; ", FACTS));
        }
    }

    private static void journey(@NonNull HostShell shell, @NonNull URI endpoint) throws Exception {
        Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
        HostFixtures.setVolumeRootKind(HostModel.localHostId(), HostFixtures.btrfs());
        HostFixtures.makeLocalPlaceable(2048);
        StorageAreas.register(server, "bg2xfs", XFS, shell);
        BorgServer repositories = BorgServer.start(new HostService().clientFor(SERVER), SERVER,
            "bg2-sshd-" + UUID.randomUUID().toString().substring(0, 8), null);
        SshKeyPair testKey = SshKeyPair.generate("bg2-test");
        repositories.authorize(testKey.publicKey().fileLine());
        repositories.authorize(BorgKeys.pendingPublicKey().fileLine());
        String[] offered = repositories.exec("cat", "/etc/ssh/ssh_host_ed25519_key.pub").strip().split(" ");
        String hostKey = offered[0] + " " + offered[1];
        String tag = McpCalls.letters();
        String path = BorgServer.ALLOWED + "/live-" + tag;
        String passphrase = "live-passphrase-" + tag;
        String address = repositories.address("root", path);
        BorgHelper.Outcome initialised = BorgHelper.run(SERVER, BorgAddress.parse(address),
            InetAddress.getByName(repositories.host()), new BorgHelper.Secrets(testKey.privateKey(), hostKey,
                passphrase, null), List.of("init", "--encryption", "repokey", BorgHelper.REPOSITORY),
            Duration.ofMinutes(5));
        assertThat(initialised.exitCode()).as("setup: the repository " + initialised.errors()).isZero();
        repositories.exec("sh", "-c", "umask 077; printf '%s\\n' \"$1\" > /tmp/bg2-key", "key", testKey.privateKey());
        String name = "bg2 live " + tag;
        List<Integer> apps = new ArrayList<>();
        InstanceService service = new InstanceService();
        try (PrivateNetworkBootFixture ignored = new PrivateNetworkBootFixture()) {
            PrivateNetworkBootFixture.declare(StorageKinds.PRIVATE_NETWORKS, true);
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser()
                .get(UserModel.ID), "Test Admin");
            McpHttpSession.Answer attached = admin.call("backup_target_set", Map.of("name", name, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", address, "host_key", hostKey,
                    "passphrase", passphrase)));
            assertThat(attached.error()).as("setup: attached, " + attached.text()).isFalse();
            int storageId = Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
                .where(BackupTargetModel.NAME.eq(name)).first()).get(BackupTargetModel.ID);

            // 2. An app with a kept folder on Btrfs, a kept folder on the XFS area and a folder not kept, each with
            //    files of their own owners and modes.
            int app = app("bg2-app-" + tag, storageId);
            apps.add(app);
            String data = InstanceVolumes.declareOnHost(app, "data", "/data", null, false, null, null, null, null)
                .get(InstanceVolumeModel.HOST_PATH);
            String logs = InstanceVolumes.declareOnHost(app, "logs", "/logs", null, false, null, null, null, "bg2xfs")
                .get(InstanceVolumeModel.HOST_PATH);
            String cache = InstanceVolumes.declareOnHost(app, "cache", "/cache", null, false, null, null, null, null,
                false).get(InstanceVolumeModel.HOST_PATH);
            service.deploy(app);
            in("set -e; echo one > " + data + "/notes.txt; chown 1234:1234 " + data + "/notes.txt; chmod 0640 " + data
                + "/notes.txt; head -c 50000000 /dev/urandom > " + data + "/blob.bin; mkdir " + data + "/deep;"
                + " echo deep > " + data + "/deep/x; chmod 0700 " + data + "/deep; echo started > " + logs
                + "/app.log; chown 4321:4321 " + logs + "/app.log; echo scratch > " + cache + "/scratch", 120);
            FACTS.add("areas: data on " + in("findmnt -n -o FSTYPE --target " + data, 30) + ", logs on "
                + in("findmnt -n -o FSTYPE --target " + logs, 30));
            InstanceBackups backups = new InstanceBackups();

            // 3. The first backup: COMPLETE; a plain Borg client with the address and the passphrase alone holds
            //    both kept folders as they are, and not the one not kept.
            Row first = row(backups.backupNow(app));
            assertThat((String) first.get(InstanceBackupModel.STATUS)).as("step 3").isEqualTo("complete");
            FACTS.add("first backup " + facts(first));
            String firstArchive = first.get(InstanceBackupModel.REMOTE_KEY);
            String plain = plainExtract(repositories, path, passphrase, firstArchive);
            assertThat(plain).as("step 3: THE ASSERTION, the kept folders as they are on the machine")
                .isEqualTo(in("cd " + data + " && " + LISTING, 120) + "\n--\n" + in("cd " + logs + " && " + LISTING,
                    60) + "\n--\nno-cache");

            // 4. One file changed: the second backup sends only that; the archive holds the change.
            in("echo two > " + data + "/notes.txt", 30);
            Row second = row(backups.backupNow(app));
            FACTS.add("second backup " + facts(second));
            assertThat(plainExtract(repositories, path, passphrase, second.get(InstanceBackupModel.REMOTE_KEY)))
                .as("step 4: THE ASSERTION, as the folders are now")
                .isEqualTo(in("cd " + data + " && " + LISTING, 120) + "\n--\n" + in("cd " + logs + " && " + LISTING,
                    60) + "\n--\nno-cache");
            long secondAdded = ((Number) RawValues.map(second.get(InstanceBackupModel.SUMMARY))
                .get(InstanceBackupModel.SUMMARY_ADDED_BYTES)).longValue();
            assertThat(secondAdded).as("step 4: far less than the 50 MB the folders hold").isLessThan(5_000_000L);
            assertThat(heldCopies()).as("step 4: no copy left").isEmpty();

            // 5. Hohenheim stops in the middle of a run: the sending thread interrupted as a stopping server
            //    interrupts it; the row stays sending, its helper goes on, and the next process's boot settle
            //    follows it to COMPLETE and removes the copies.
            in("head -c 400000000 /dev/urandom > " + data + "/stop.bin", 120);
            Watching stopping = new Watching();
            Racers.Running<Integer> sending = background("the run Hohenheim stops", backups, app, stopping);
            Poll.until("step 5: Borg sends", Duration.ofMinutes(3), () -> stopping.progressed.get() > 0);
            sending.thread().interrupt();
            Racers.Outcome<Integer> let = sending.await(Duration.ofMinutes(2));
            Row left = Objects.requireNonNull(Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(app)).where(InstanceBackupModel.STATUS.eq("uploading"))
                .first(), "step 5: the row stays sending");
            int leftId = left.get(InstanceBackupModel.ID);
            String helper = String.valueOf(RawValues.map(RawValues.map(left.get(InstanceBackupModel.SUMMARY))
                .get(InstanceBackupModel.SUMMARY_RUN)).get("helper"));
            FACTS.add("stopped run: " + let.failure() + "; helper there " + BorgHelper.exists(SERVER, helper));
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(leftId))
                .assign(InstanceBackupModel.UPDATED_AT, Instant.parse("2026-01-01T00:00:00Z")).updateAll();
            long following = System.nanoTime();
            InstanceBackups.recoverInterrupted();
            Poll.until("step 5: followed again to its end", Duration.ofMinutes(5), () -> !"uploading".equals(
                Models.get(InstanceBackupModel.class).find().noCache().where(InstanceBackupModel.ID.eq(leftId))
                    .first().get(InstanceBackupModel.STATUS)));
            Row followed = row(leftId);
            FACTS.add("followed again in " + (System.nanoTime() - following) / 1_000_000L + " ms: " + facts(followed));
            assertThat((String) followed.get(InstanceBackupModel.STATUS)).as("step 5: THE ASSERTION, complete")
                .isEqualTo("complete");
            assertThat(heldCopies()).as("step 5: no copy left").isEmpty();
            assertThat(in("docker ps -aq --filter name=" + helper, 30)).as("step 5: no helper left").isEmpty();

            // 6. The repository's server cut off half way: FAILED in words once ssh's keepalives give up, no copy
            //    left; with the server back the next backup is whole.
            in("head -c 400000000 /dev/urandom > " + data + "/cut.bin", 120);
            String sshd = repositories.container();
            Watching cutting = new Watching();
            AtomicInteger cutAt = new AtomicInteger();
            long[] cutNanos = new long[1];
            cutting.onFirstProgress = () -> {
                cutNanos[0] = System.nanoTime();
                in("docker pause " + sshd, 30);
                cutAt.set(1);
            };
            Racers.Outcome<Integer> cut = background("the run cut off", backups, app, cutting)
                .await(Duration.ofMinutes(4));
            long failedAfter = (System.nanoTime() - cutNanos[0]) / 1_000_000L;
            in("docker unpause " + sshd, 30);
            Row cutRow = Objects.requireNonNull(Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(app)).orderBy(InstanceBackupModel.ID,
                    be.elevenways.zenit.common.orm.query.SortOrder.DESC).first());
            String told = TenantConduits.operator().text(Objects.requireNonNull(StoredRefusalWords.read(
                cutRow.get(InstanceBackupModel.ERROR))));
            FACTS.add("cut after first progress, failed " + failedAfter + " ms later: " + told);
            assertThat(cutAt.get()).as("step 6: cut while it sent").isEqualTo(1);
            assertThat(cut.failure()).as("step 6: failed").isInstanceOf(Violations.class);
            assertThat((String) cutRow.get(InstanceBackupModel.STATUS)).as("step 6: THE ASSERTION, failed")
                .isEqualTo("failed");
            assertThat(told).as("step 6: no secret in its words").doesNotContain(passphrase);
            assertThat(heldCopies()).as("step 6: no copy left").isEmpty();
            in("rm -f " + data + "/stop.bin " + data + "/cut.bin", 30);
            Row after = row(backups.backupNow(app));
            FACTS.add("after the cut " + facts(after));
            assertThat(plainExtract(repositories, path, passphrase, after.get(InstanceBackupModel.REMOTE_KEY)))
                .as("step 6: THE ASSERTION, the next backup whole")
                .isEqualTo(in("cd " + data + " && " + LISTING, 120) + "\n--\n" + in("cd " + logs + " && " + LISTING,
                    60) + "\n--\nno-cache");
            assertThat(BorgBackups.isBorg(Models.get(BackupTargetModel.class).findById(storageId))).isTrue();
        } finally {
            for (int app : apps) {
                try {
                    service.destroy(app);
                } catch (RuntimeException left) {
                    System.out.println("BG2 LIVE CLEANUP: " + left.getMessage());
                }
            }
            Row made = Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).first();
            if (made != null) {
                Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.TARGET_ID.eq(
                    made.get(BackupTargetModel.ID))).delete();
            }
            Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).delete();
            repositories.close();
        }
    }

    /** A backup's run as this class reads it: how far Borg read, and one hook at its first progress line. */
    private static final class Watching implements BackupRun {

        final AtomicInteger progressed = new AtomicInteger();
        final List<String> lines = new CopyOnWriteArrayList<>();
        volatile @Nullable Runnable onFirstProgress;

        @Override
        public void stepDone(@NonNull Microcopy detail) {
            this.lines.add("done: " + TenantConduits.operator().text(detail));
        }

        @Override
        public void stepSkipped() {
            this.lines.add("skipped");
        }

        @Override
        public void stepUndone(@NonNull Microcopy why) {
            this.lines.add("undone: " + TenantConduits.operator().text(why));
        }

        @Override
        public void progress(@NonNull Microcopy line) {
            this.progressed.incrementAndGet();
            Runnable hook = this.onFirstProgress;
            this.onFirstProgress = null;
            if (hook != null) {
                hook.run();
            }
        }

        @Override
        public void outcome(@NonNull Microcopy outcome) {
            this.lines.add("outcome: " + TenantConduits.operator().text(outcome));
        }

        @Override
        public void onStop(@NonNull Runnable listener) {
        }

        @Override
        public boolean stopAsked() {
            return false;
        }

        @Override
        public void following(int backupId) {
        }
    }

    /** @return a backup of the app sending on a thread of its own, as the test's operator */
    private static Racers.@NonNull Running<Integer> background(@NonNull String what, @NonNull InstanceBackups backups,
                                                               int app, @NonNull BackupRun run) {
        SqlDatasource datasource = APP.database();
        int[] made = new int[1];
        Runnable work = ExecutionContext.wrap(() -> Db.run(datasource, () -> made[0] = backups.backupNow(app, run)));
        Racers racers = Racers.named(what);
        return racers.start(what, () -> {
            try {
                work.run();
                return made[0];
            } finally {
                racers.close();
            }
        });
    }

    /**
     * @return what a plain Borg client, given only the repository's address and passphrase (a fresh home, no cache,
     *         no key file), extracts of an archive: each kept folder's listing, and whether the folder not kept is
     *         in it
     */
    private static @NonNull String plainExtract(@NonNull BorgServer repositories, @NonNull String path,
                                                @NonNull String passphrase, @NonNull String archive) throws Exception {
        return repositories.exec("sh", "-c", "set -e; rm -rf /tmp/bg2-out /tmp/bg2-home; mkdir -p /tmp/bg2-out"
            + " /tmp/bg2-home; cd /tmp/bg2-out; HOME=/tmp/bg2-home BORG_BASE_DIR=/tmp/bg2-home"
            + " BORG_PASSPHRASE=\"$1\" BORG_RSH='ssh -i /tmp/bg2-key -o StrictHostKeyChecking=no"
            + " -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR' /usr/local/bin/borg extract --numeric-ids \"$2\";"
            + " (cd data/data && " + LISTING + "); echo --; (cd data/logs && " + LISTING + "); echo --;"
            + " [ -e data/cache ] && echo cache-present || echo no-cache; rm -rf /tmp/bg2-out /tmp/bg2-home",
            "plain", passphrase, "ssh://root@127.0.0.1:22" + path + "::" + archive).strip();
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

    private static @NonNull Row row(int backupId) {
        return Objects.requireNonNull(Models.get(InstanceBackupModel.class).find().noCache()
            .where(InstanceBackupModel.ID.eq(backupId)).first(), "backup " + backupId);
    }

    /** @return what a backup row's summary says of the app held still, what Borg read, added and how many files */
    private static @NonNull String facts(@NonNull Row backup) {
        Map<String, Object> summary = RawValues.map(backup.get(InstanceBackupModel.SUMMARY));
        return backup.get(InstanceBackupModel.REMOTE_KEY) + " " + backup.get(InstanceBackupModel.STATUS) + " held "
            + summary.get(InstanceBackupModel.SUMMARY_SNAPSHOT) + " stopped_ms "
            + summary.get(InstanceBackupModel.SUMMARY_STOPPED_MS) + " added "
            + summary.get(InstanceBackupModel.SUMMARY_ADDED_BYTES) + " files "
            + summary.get(InstanceBackupModel.SUMMARY_FILES) + " data " + backup.get(InstanceBackupModel.SIZE_BYTES)
            + " took " + Duration.between((Instant) backup.get(InstanceBackupModel.STARTED_AT),
            (Instant) backup.get(InstanceBackupModel.FINISHED_AT)).toMillis() + " ms";
    }

    /** @return every held copy left on the machine's two areas: {@code <folder>@<label>} */
    private static @NonNull String heldCopies() {
        return in("find " + ROOT + " " + XFS + " -maxdepth 3 -name '*@borg-*' 2>/dev/null || true", 60);
    }

    @AfterAll
    static void tearDown() {
        if (vm != null) {
            System.out.println("BG2 LIVE LEFT " + vm + ": " + daystrom.removeGuest(vm, vm + "-b", vm + "-x"));
        }
    }

    /** @return what a script printed in the machine as root, trimmed; failing the test with its words otherwise */
    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return daystrom.guestRun(vm, script, timeoutSeconds);
    }
}
