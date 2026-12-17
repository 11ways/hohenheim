package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.backup.borg.BorgAddress;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgKeys;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.KeptMachines;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.security.SshKeyPair;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.test.support.PrivateNetworkBootFixture;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.opentest4j.TestAbortedException;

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
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The live Borg classes' one machine (design BG0 module 2): a throwaway Incus virtual machine on the test server
 * standing in for the controller's own server, its volume root on Btrfs and a storage area on XFS, the REAL helper
 * installed there; a repository's server on its daemon and a storage attached to it by tool; a Docker app with a kept
 * folder on each area and one not kept, its files of their own owners, modes, times and ACLs with a hard and a
 * symbolic link; and a second app shaped as Gobelijn's (its kept folder on Btrfs, the one on XFS not kept).
 *
 * AIDEV-NOTE: made once per class by its first method ({@link #world}) and removed by its tearDown ({@link #release}),
 * also when a step failed; what the host still lists of the machine is printed. The machine is a copy of a kept one
 * prepared once per {@link #RECIPE} (KeptMachines): Debian, Docker, the app's image and the Borg image with the
 * repository server's programs. Without it (2026-12-17) making the machine cost 267 to 435 s of a run's 600 s. Every
 * fact is printed when it is known, so a run the budget ends still shows them.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class BorgLiveMachine {

    static final String SERVER = HostModel.LOCAL_HOST_NAME;
    static final String ROOT = "/srv/hoh-volumes";
    static final String XFS = "/srv/hoh-xfs";

    /**
     * Run inside a folder: every entry's path, type, owner and mode, time to the nanosecond, a file's link count and
     * size, a link's target; then each file's SHA-256; then each entry's ACLs, numeric, without the blank line after
     * the last. A directory's own size and link count are the filesystem's, never the folder's, and are left out.
     */
    static final String LISTING = "find . \\( -type l -printf '%p l %U:%G %T@ %l\\n' \\)"
        + " -o \\( -type d -printf '%p d %U:%G %m %T@\\n' \\) -o \\( -type f -printf '%p f %U:%G %m %T@ %n %s\\n' \\)"
        + " | LC_ALL=C sort; echo ==; find . -type f -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum; echo ==;"
        + " find . ! -type l -print0 | LC_ALL=C sort -z | xargs -0 -r getfacl -p -n | sed '$d'";

    private static LiveIncusHost daystrom;
    /** The kept machine every class's machine is copied from. */
    private static final KeptMachines.Recipe RECIPE = new KeptMachines.Recipe("bg2c", "btrfs-progs xfsprogs sudo acl"
        + " attr curl ca-certificates docker.io docker-cli nftables", List.of("alpine:3.21"),
        BorgServer.preparedImage(), BorgLiveMachine::prepare);

    private static @Nullable String vm;

    /** The world once whole; null before, and after a setup that failed ({@link #setupFailed}). */
    private static @Nullable World world;
    private static @Nullable Throwable setupFailed;

    // What the setup changed or made, each undone by release when it got that far.
    private static @Nullable Runnable controller;
    private static HostFixtures.@Nullable LocalHostState local;
    private static @Nullable Boolean nftables;
    private static @Nullable String savedRoot;
    private static @Nullable PrivateNetworkBootFixture networks;
    private static @Nullable BorgServer repositoryServer;
    private static @Nullable String storageName;
    private static final List<Integer> APPS = new CopyOnWriteArrayList<>();
    private static final List<String> FACTS = new CopyOnWriteArrayList<>();

    private BorgLiveMachine() {
    }

    /**
     * What a class works on.
     *
     * @param app      the app with a kept folder on Btrfs ({@code data}), one on XFS ({@code logs}) and one not kept
     * @param gobelijn the app shaped as Gobelijn's: its kept folder on Btrfs, its folder on XFS not kept; 0 when the
     *                 class did not ask for it
     */
    record World(@NonNull BorgServer repositories, @NonNull String path, @NonNull String passphrase,
                 int app, @NonNull String data, @NonNull String logs, int gobelijn) {
    }

    /**
     * Makes the machine the first time it is asked, against the database of the calling thread; a setup that failed
     * fails every later method with its cause, never a second machine.
     *
     * @param gobelijn whether Gobelijn's shape is made too
     */
    static synchronized @NonNull World world(@NonNull URI endpoint, @NonNull SqlDatasource datasource,
                                             boolean gobelijn) throws Exception {
        if (setupFailed != null) {
            throw new IllegalStateException("the live machine could not be made", setupFailed);
        }
        if (world == null) {
            try {
                world = made(endpoint, datasource, gobelijn);
            } catch (TestAbortedException absent) {
                // No live host here: every method is skipped the same way.
                throw absent;
            } catch (Exception | Error failed) {
                setupFailed = failed;
                throw failed;
            }
        }
        return world;
    }

    private static @NonNull World made(@NonNull URI endpoint, @NonNull SqlDatasource datasource,
                                       boolean withGobelijn) throws Exception {
        long began = System.nanoTime();
        daystrom = LiveIncusHost.requirePrimary();
        System.out.println("BG2 LIVE the test server: " + daystrom.hostCommand("cat", "/etc/hostname").trim() + "; "
            + daystrom.hostCommand("df", "-h", "/", "/var/lib/incus/storage-pools/default").trim());
        fact("left by runs cut off, removed: " + KeptMachines.sweep(daystrom, RECIPE));
        vm = "bg2c-" + UUID.randomUUID().toString().substring(0, 8);
        HostShell shell = daystrom.guestShell(vm);
        fact(KeptMachines.launch(daystrom, vm, RECIPE, "1GiB", "6GiB", "b", "x"));
        fact("machine up in " + millisSince(began) + " ms");
        // The volume root on Btrfs, a storage area on XFS with project quotas.
        in("set -e; for n in b x; do eval d_$n=$(lsblk -dnr -o NAME,SERIAL | awk -v s=incus_$n '$2 == s { print $1 }');"
            + " done; mkfs.btrfs -q -f /dev/$d_b; mkdir -p " + ROOT + " " + XFS + "; mount /dev/$d_b " + ROOT + ";"
            + " mkfs.xfs -q -f /dev/$d_x; mount -o prjquota /dev/$d_x " + XFS, 120);
        controller = daystrom.controllerIn(vm, shell);
        nftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        savedRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, ROOT);
        local = HostFixtures.captureLocal();
        // The repository's server (its image built by Hohenheim's builder on the machine's daemon) comes up while the
        // real installer's helper goes onto the machine: neither needs the other.
        Racers.Running<BorgServer> serving = background(datasource, "the repository's server",
            () -> BorgServer.start(
            new HostService().clientFor(SERVER), SERVER, "bg2c-sshd-" + UUID.randomUUID().toString().substring(0, 8),
            null));
        try {
            daystrom.installHelper(vm, "--volume-root " + ROOT + " --area " + XFS);
            fact("helper in " + millisSince(began) + " ms");
        } finally {
            Racers.Outcome<BorgServer> served = serving.await(Duration.ofMinutes(8));
            if (served.failure() != null) {
                throw new IllegalStateException("the repository's server did not start", served.failure());
            }
            repositoryServer = served.value();
        }
        BorgServer repositories = Objects.requireNonNull(repositoryServer);
        fact("helper and repository's server in " + millisSince(began) + " ms");
        networks = new PrivateNetworkBootFixture();
        PrivateNetworkBootFixture.declare(StorageKinds.PRIVATE_NETWORKS, true);
        String tag = McpCalls.letters();
        String path = BorgServer.ALLOWED + "/live-" + tag;
        String passphrase = "live-passphrase-" + tag;

        Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
        HostFixtures.setVolumeRootKind(HostModel.localHostId(), HostFixtures.btrfs());
        HostFixtures.makeLocalPlaceable(2048);
        StorageAreas.register(server, "bg2xfs", XFS, shell);
        SshKeyPair testKey = SshKeyPair.generate("bg2c-test");
        repositories.authorize(testKey.publicKey().fileLine());
        repositories.authorize(BorgKeys.pendingPublicKey().fileLine());
        String[] offered = repositories.exec("cat", "/etc/ssh/ssh_host_ed25519_key.pub").strip().split(" ");
        String hostKey = offered[0] + " " + offered[1];
        String address = repositories.address("root", path);
        BorgHelper.Outcome initialised = BorgHelper.run(SERVER, BorgAddress.parse(address),
            InetAddress.getByName(repositories.host()), new BorgHelper.Secrets(testKey.privateKey(), hostKey,
                passphrase, null), List.of("init", "--encryption", "repokey", BorgHelper.REPOSITORY),
            Duration.ofMinutes(5));
        if (initialised.exitCode() != 0) {
            throw new IllegalStateException("setup: the repository was not made: " + initialised.errors());
        }
        fact("repository made in " + millisSince(began) + " ms");
        repositories.exec("sh", "-c", "umask 077; printf '%s\\n' \"$1\" > /tmp/bg2-key", "key", testKey.privateKey());
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser()
            .get(UserModel.ID), "Test Admin");
        storageName = "bg2c live " + tag;
        McpHttpSession.Answer attached = admin.call("backup_target_set", Map.of("name", storageName, "kind", "borg",
            "private_addresses_allowed", true, "settings", Map.of("address", address, "host_key", hostKey,
                "passphrase", passphrase)));
        if (attached.error()) {
            throw new IllegalStateException("setup: not attached: " + attached.text());
        }
        fact("repository attached in " + millisSince(began) + " ms");
        int storageId = Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
            .where(BackupTargetModel.NAME.eq(storageName)).first()).get(BackupTargetModel.ID);

        InstanceService service = new InstanceService();
        int app = app("bg2c-app-" + tag, storageId);
        APPS.add(app);
        String data = InstanceVolumes.declareOnHost(app, "data", "/data", null, false, null, null, null, null)
            .get(InstanceVolumeModel.HOST_PATH);
        String logs = InstanceVolumes.declareOnHost(app, "logs", "/logs", null, false, null, null, null, "bg2xfs")
            .get(InstanceVolumeModel.HOST_PATH);
        String cache = InstanceVolumes.declareOnHost(app, "cache", "/cache", null, false, null, null, null, null,
            false).get(InstanceVolumeModel.HOST_PATH);
        service.deploy(app);
        fact("app deployed in " + millisSince(began) + " ms");
        in("set -e; cd " + data + "; echo one > notes.txt; chown 1234:1234 notes.txt; chmod 0640 notes.txt;"
            + " setfacl -m u:2345:r notes.txt; ln notes.txt hard.txt; ln -s notes.txt link; chown -h 1234:1234 link;"
            + " head -c 20000000 /dev/urandom > blob.bin; touch -d '2021-03-04 05:06:07.123456789' blob.bin;"
            + " mkdir deep; echo deep > deep/x; chmod 0750 deep; setfacl -m u:2345:rx -m d:u:2345:rx deep;"
            + " touch -d '2019-05-06 07:08:09.5' deep; touch -h -d '2020-01-02 03:04:05.25' link;"
            + " cd " + logs + "; echo started > app.log; chown 4321:4321 app.log; setfacl -m g:3456:r app.log;"
            + " echo scratch > " + cache + "/scratch", 120);
        fact("areas: data on " + in("findmnt -n -o FSTYPE --target " + data, 30) + ", logs on "
            + in("findmnt -n -o FSTYPE --target " + logs, 30));
        int gobelijn = 0;
        if (withGobelijn) {
            gobelijn = app("bg2c-gob-" + tag, storageId);
            APPS.add(gobelijn);
            String gobelijnData = InstanceVolumes.declareOnHost(gobelijn, "data", "/data", null, false, null, null,
                null, null).get(InstanceVolumeModel.HOST_PATH);
            String gobelijnScratch = InstanceVolumes.declareOnHost(gobelijn, "scratch", "/scratch", null, false, null,
                null, null, "bg2xfs", false).get(InstanceVolumeModel.HOST_PATH);
            service.deploy(gobelijn);
            fact("Gobelijn's app deployed in " + millisSince(began) + " ms");
            in("set -e; echo gob > " + gobelijnData + "/g.txt; head -c 20000000 /dev/urandom > " + gobelijnScratch
                + "/big.bin", 120);
            fact("Gobelijn's shape: data on " + in("findmnt -n -o FSTYPE --target " + gobelijnData, 30)
                + ", scratch (not kept) on " + in("findmnt -n -o FSTYPE --target " + gobelijnScratch, 30));
        }
        fact("machine made in " + millisSince(began) + " ms");
        return new World(repositories, path, passphrase, app, data, logs, gobelijn);
    }

    /**
     * What the kept machine is given beyond its packages and images: Hohenheim's Borg image built there by Hohenheim's
     * builder, with the repository server's programs ({@link BorgServer#prepare}).
     */
    private static void prepare(@NonNull String guest) throws Exception {
        Runnable put = daystrom.controllerIn(guest, daystrom.guestShell(guest));
        try {
            BorgServer.prepare(new HostService().clientFor(SERVER), SERVER);
        } finally {
            put.run();
        }
    }

    /** Removes everything the machine's setup made and puts back what it changed, as far as it got; never throws. */
    static synchronized void release(@NonNull SqlDatasource datasource) {
        try {
            Db.run(datasource, () -> {
                InstanceService service = new InstanceService();
                for (int app : APPS) {
                    try {
                        service.destroy(app);
                    } catch (RuntimeException left) {
                        System.out.println("BG2 LIVE CLEANUP: " + left.getMessage());
                    }
                }
                if (storageName != null) {
                    Row storage = Models.get(BackupTargetModel.class).find()
                        .where(BackupTargetModel.NAME.eq(storageName)).first();
                    if (storage != null) {
                        Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.TARGET_ID.eq(
                            storage.get(BackupTargetModel.ID))).delete();
                    }
                    Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(storageName))
                        .delete();
                }
                if (repositoryServer != null) {
                    try {
                        repositoryServer.close();
                    } catch (Exception left) {
                        System.out.println("BG2 LIVE CLEANUP: " + left.getMessage());
                    }
                }
                if (networks != null) {
                    networks.close();
                }
                if (local != null) {
                    local.restore();
                }
            });
        } catch (RuntimeException left) {
            System.out.println("BG2 LIVE CLEANUP: " + left.getMessage());
        } finally {
            if (controller != null) {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, nftables);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedRoot);
                controller.run();
            }
            System.out.println("BG2 LIVE FACTS: " + String.join("; ", FACTS));
            if (vm != null) {
                System.out.println("BG2 LIVE LEFT " + vm + ": " + KeptMachines.remove(daystrom, vm, "b", "x"));
            }
            world = null;
            setupFailed = null;
            controller = null;
            local = null;
            networks = null;
            repositoryServer = null;
            storageName = null;
            vm = null;
            APPS.clear();
            FACTS.clear();
        }
    }

    /** Keeps a fact for the end of the run and prints it now, so a run the budget ends still shows it. */
    static void fact(@NonNull String fact) {
        FACTS.add(fact);
        System.out.println("BG2 LIVE FACT: " + fact);
    }

    /** Work a method does on the machine. */
    interface Steps {
        void run() throws Exception;
    }

    /** Runs a method's steps against the test's database, an assumption that skips passing unchanged. */
    static void inDatabase(@NonNull SqlDatasource datasource, @NonNull Steps steps) {
        Db.run(datasource, () -> {
            try {
                steps.run();
            } catch (RuntimeException failed) {
                throw failed;
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        });
    }

    /** @return work on a thread of its own, as the test's operator, against the test's database */
    static <T> Racers.@NonNull Running<T> background(@NonNull SqlDatasource datasource, @NonNull String what,
                                                    @NonNull Callable<T> body) {
        List<T> made = new ArrayList<>(1);
        Runnable work = ExecutionContext.wrap(() -> Db.run(datasource, () -> {
            try {
                made.add(body.call());
            } catch (Exception failed) {
                throw failed instanceof RuntimeException runtime ? runtime : new IllegalStateException(failed);
            }
        }));
        Racers racers = Racers.named(what);
        return racers.start(what, () -> {
            try {
                work.run();
                return made.getFirst();
            } finally {
                racers.close();
            }
        });
    }

    /**
     * @return what a plain Borg client, given only the repository's address and passphrase (a fresh home, no cache,
     *         no key file), extracts of an archive: each kept folder's {@link #LISTING}, and whether the folder not
     *         kept is in it
     */
    static @NonNull String plainExtract(@NonNull World made, @NonNull String archive) throws Exception {
        return plain(made, "rm -rf /tmp/bg2-out; mkdir -p /tmp/bg2-out; cd /tmp/bg2-out;"
            + " /usr/local/bin/borg extract --numeric-ids \"$2\"; (cd data/data && " + LISTING + "); echo --;"
            + " (cd data/logs && " + LISTING + "); echo --; [ -e data/cache ] && echo cache-present || echo no-cache;"
            + " cd /; rm -rf /tmp/bg2-out", archive);
    }

    /**
     * @return what a script printed that a plain Borg client runs on the repository's server, given only the address
     *         and the passphrase: {@code $2} is the archive's whole address
     */
    static @NonNull String plain(@NonNull World made, @NonNull String script, @NonNull String archive)
            throws Exception {
        return made.repositories().exec("sh", "-c", "set -e; rm -rf /tmp/bg2-home; mkdir -p /tmp/bg2-home;"
            + " export HOME=/tmp/bg2-home BORG_BASE_DIR=/tmp/bg2-home BORG_PASSPHRASE=\"$1\" BORG_RSH='ssh -i"
            + " /tmp/bg2-key -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR'; "
            + script + "; rm -rf /tmp/bg2-home", "plain", made.passphrase(), "ssh://root@127.0.0.1:22" + made.path()
            + "::" + archive).strip();
    }

    /** @return what {@link #plainExtract} must print: each kept folder's {@link #LISTING} on the machine */
    static @NonNull String onTheMachine(@NonNull World made) {
        return in("cd " + made.data() + " && " + LISTING, 120) + "\n--\n" + in("cd " + made.logs() + " && "
            + LISTING, 60) + "\n--\nno-cache";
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

    static @NonNull Row row(int backupId) {
        return Objects.requireNonNull(Models.get(InstanceBackupModel.class).find().noCache()
            .where(InstanceBackupModel.ID.eq(backupId)).first(), "backup " + backupId);
    }

    /** @return what a backup row's summary says of the app held still, what Borg read, added and how many files */
    static @NonNull String facts(@NonNull Row backup) {
        Map<String, Object> summary = RawValues.map(backup.get(InstanceBackupModel.SUMMARY));
        return backup.get(InstanceBackupModel.REMOTE_KEY) + " " + backup.get(InstanceBackupModel.STATUS) + " held "
            + summary.get(InstanceBackupModel.SUMMARY_SNAPSHOT) + " copied "
            + summary.get(InstanceBackupModel.SUMMARY_COPIED) + " stopped_ms "
            + summary.get(InstanceBackupModel.SUMMARY_STOPPED_MS) + " added "
            + summary.get(InstanceBackupModel.SUMMARY_ADDED_BYTES) + " files "
            + summary.get(InstanceBackupModel.SUMMARY_FILES) + " data " + backup.get(InstanceBackupModel.SIZE_BYTES)
            + " took " + Duration.between((Instant) backup.get(InstanceBackupModel.STARTED_AT),
            (Instant) backup.get(InstanceBackupModel.FINISHED_AT)).toMillis() + " ms";
    }

    /** @return every held copy left on the machine's two areas: {@code <folder>@<label>} */
    static @NonNull String heldCopies() {
        return in("find " + ROOT + " " + XFS + " -maxdepth 3 -name '*@borg-*' 2>/dev/null || true", 60);
    }

    /** @return the milliseconds since a {@link System#nanoTime} reading, what the cost lines print */
    static long millisSince(long nanos) {
        return (System.nanoTime() - nanos) / 1_000_000L;
    }

    /** @return what a script printed in the machine as root, trimmed; failing the test with its words otherwise */
    static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return daystrom.guestRun(Objects.requireNonNull(vm, "the live machine"), script, timeoutSeconds);
    }
}
