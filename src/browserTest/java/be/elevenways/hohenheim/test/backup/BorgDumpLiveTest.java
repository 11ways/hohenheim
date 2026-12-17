package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.backup.borg.BorgAddress;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgKeys;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.security.SshKeyPair;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.test.support.PrivateNetworkBootFixture;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A database's dump to a Borg repository on real kernel code (design BG0 module 5, live): one throwaway Incus virtual
 * machine on the test server standing in for the controller's own server, its volume root on Btrfs, the REAL helper
 * installed there, a PostgreSQL database and the repository's server on its own Docker. One dump, one row changed and
 * a second dump, the older one restored into a new database and compared: the times and what the second dump added.
 *
 * AIDEV-NOTE: the machine and its volume are named {@code bg5-<random>} and deleted at the end, also when a step
 * fails; what the host still lists of them is printed.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgDumpLiveTest extends HohenheimHttpTestBase {

    private static final String SERVER = HostModel.LOCAL_HOST_NAME;
    private static final String ROOT = "/srv/hoh-volumes";
    private static final String PG_IMAGE = "postgres:17-alpine";
    private static final String PASSWORD = "bg5-live-secret-4410";

    private static LiveIncusHost daystrom;
    private static String vm;
    private static final List<String> FACTS = new CopyOnWriteArrayList<>();

    @Test
    void aDumpGoesToARepositoryAndItsOlderOneRestoresOnRealKernelCode() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        System.out.println("BG5 LIVE the test server: " + daystrom.hostCommand("cat", "/etc/hostname").trim() + "; "
            + daystrom.hostCommand("df", "-h", "/", "/var/lib/incus/storage-pools/default").trim());
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        vm = "bg5-" + UUID.randomUUID().toString().substring(0, 8);
        HostShell shell = daystrom.guestShell(vm);
        daystrom.launchMachine(vm, "4GiB", "btrfs-progs sudo acl attr curl ca-certificates docker.io docker-cli"
            + " nftables", "b");
        // 1. The volume root on Btrfs and the real installer's helper over it; the database's image pulled.
        in("set -e; d=$(lsblk -dnr -o NAME,SERIAL | awk '$2 == \"incus_b\" { print $1 }'); mkfs.btrfs -q -f /dev/$d;"
            + " mkdir -p " + ROOT + "; mount /dev/$d " + ROOT + "; docker pull -q " + PG_IMAGE + " >/dev/null", 600);
        daystrom.installHelper(vm, "--volume-root " + ROOT);
        Runnable controller = daystrom.controllerIn(vm, shell);
        Boolean nftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        String savedRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, ROOT);
        try {
            Db.run(APP.database(), () -> {
                HostFixtures.LocalHostState local = HostFixtures.captureLocal();
                try {
                    journey(endpoint);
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
            System.out.println("BG5 LIVE FACTS: " + String.join("; ", FACTS));
        }
    }

    private static void journey(@NonNull URI endpoint) throws Exception {
        HostFixtures.setVolumeRootKind(HostModel.localHostId(), HostFixtures.btrfs());
        HostFixtures.makeLocalPlaceable(2048);
        DockerClient docker = new HostService().clientFor(SERVER);
        BorgServer repositories = BorgServer.start(docker, SERVER, "bg5-sshd-"
            + UUID.randomUUID().toString().substring(0, 8), null);
        SshKeyPair testKey = SshKeyPair.generate("bg5-test");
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
        String storageName = "bg5 live " + tag;
        String name = "bg5live" + tag.toLowerCase();
        String copy = name + "-older";
        DatabaseService service = new DatabaseService();
        try (PrivateNetworkBootFixture ignored = new PrivateNetworkBootFixture()) {
            PrivateNetworkBootFixture.declare(StorageKinds.PRIVATE_NETWORKS, true);
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser()
                .get(UserModel.ID), "Test Admin");
            McpHttpSession.Answer attached = admin.call("backup_target_set", Map.of("name", storageName, "kind",
                "borg", "private_addresses_allowed", true, "settings", Map.of("address", address, "host_key", hostKey,
                    "passphrase", passphrase)));
            assertThat(attached.error()).as("setup: attached, " + attached.text()).isFalse();
            int storageId = Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
                .where(BackupTargetModel.NAME.eq(storageName)).first()).get(BackupTargetModel.ID);

            // 2. A PostgreSQL database on the machine, its dumps going to the repository.
            Row database = BorgDumpJourneyTest.database(service, docker, name, PASSWORD, storageId,
                BorgDumpJourneyTest.ROWS, false);
            String before = EngineHandles.psql(docker, name, PASSWORD, "SELECT note FROM things WHERE x = 7");

            // 3. One dump, one row changed, a second dump: both COMPLETE; what the second added.
            long started = System.nanoTime();
            Row first = DatabaseBackups.backUp(service, name);
            long firstMs = (System.nanoTime() - started) / 1_000_000;
            EngineHandles.psql(docker, name, PASSWORD, "UPDATE things SET note = 'changed' WHERE x = 7");
            started = System.nanoTime();
            Row second = DatabaseBackups.backUp(service, name);
            long secondMs = (System.nanoTime() - started) / 1_000_000;
            assertThat((String) first.get(DatabaseDumpModel.STATUS)).as("step 3").isEqualTo("complete");
            assertThat((String) second.get(DatabaseDumpModel.STATUS)).as("step 3").isEqualTo("complete");
            long firstAdded = BorgDumpJourneyTest.added(first);
            long secondAdded = BorgDumpJourneyTest.added(second);
            FACTS.add("dump " + first.get(DatabaseDumpModel.SIZE_BYTES) + " bytes plain, first " + firstMs
                + " ms adding " + firstAdded + ", second " + secondMs + " ms adding " + secondAdded);
            assertThat(secondAdded).as("step 3: THE ASSERTION, a nearly equal dump adds little")
                .isLessThan(firstAdded / 3);

            // 4. The older dump restored into a new database: read back out of the repository and compared.
            started = System.nanoTime();
            DatabaseRestores.restoreToNew(service, first.get(DatabaseDumpModel.ID), copy);
            long restoreMs = (System.nanoTime() - started) / 1_000_000;
            FACTS.add("restore into a new database " + restoreMs + " ms");
            String copyPassword = Objects.requireNonNull(Models.get(DatabaseModel.class).findByName(copy))
                .get(DatabaseModel.DB_PASSWORD);
            assertThat(EngineHandles.psql(docker, copy, copyPassword, "SELECT note FROM things WHERE x = 7"))
                .as("step 4: THE ASSERTION, the older row").isEqualTo(before);
            assertThat(EngineHandles.psql(docker, copy, copyPassword, "SELECT count(*) FROM things"))
                .as("step 4: every row")
                .isEqualTo(String.valueOf(BorgDumpJourneyTest.ROWS));
            FACTS.add("archives " + repositories.exec("sh", "-c", "HOME=$(mktemp -d) BORG_BASE_DIR=$HOME"
                + " BORG_PASSPHRASE=\"$1\" /usr/local/bin/borg list --short \"$2\"", "plain", passphrase, path)
                .strip().replace('\n', ' '));
        } finally {
            for (String each : List.of(copy, name)) {
                try {
                    service.destroy(each, true);
                } catch (IOException | RuntimeException ignored) {
                    // gone already, or never made
                }
            }
            Row storage = Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(storageName))
                .first();
            if (storage != null) {
                Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.TARGET_ID.eq(
                    storage.get(BackupTargetModel.ID))).delete();
                Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(storageName)).delete();
            }
            repositories.close();
        }
    }

    @AfterAll
    static void tearDown() {
        if (vm != null) {
            System.out.println("BG5 LIVE LEFT " + vm + ": " + daystrom.removeGuest(vm, vm + "-b"));
        }
    }

    /** @return what a script printed in the machine as root, trimmed; failing the test with its words otherwise */
    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return daystrom.guestRun(vm, script, timeoutSeconds);
    }
}
