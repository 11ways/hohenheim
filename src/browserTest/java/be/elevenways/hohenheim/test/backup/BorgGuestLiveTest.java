package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.borg.BorgKeys;
import be.elevenways.hohenheim.server.backup.borg.BorgRestores;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.IncusStores;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.RestoreCapacity;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.test.support.PrivateNetworkBootFixture;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A system container held whole and sent to a Borg repository on real kernel code (design BG8 wave 1, its container
 * half): a small Debian container on the test server's btrfs pool, its helper on the Docker record of the same
 * machine and the repository's server beside it there; a helper killed half way leaves no {@code borg-bk} snapshot, a
 * backup then holds the guest's own files, and the next one after one changed file adds only that change; restored
 * as a new guest, then in place (wave 2b) with its MAC kept, and a fill killed half way leaves it running as it was.
 * A small Debian virtual machine with a TPM and a data disk (wave 3a) is sent while it runs, as a power cut: its
 * disk images in fixed blocks, its firmware variables and TPM state with them; the next backup adds only the blocks
 * its guest wrote. Restored as a new machine it boots with its file, its data disk and its TPM's seed; in place
 * (wave 3b) it runs again as backed up with its MAC kept, and a fill killed half way leaves it running as it was.
 * A Windows Server machine from the prepared template, with a TPM, is sent while it runs and restored as a new
 * machine by another Hohenheim, then in place after a change: each time it boots to Windows with its marker file, a
 * key its TPM holds and its firmware variables file. That proof outlasts one run's wall, so it runs as phases over a
 * world kept standing between runs (its state file under build/), each phase its own test, the last removing it.
 *
 * AIDEV-NOTE: the Incus and the Docker record are two records of the ONE machine, each enrolled through the product's
 * own ceremony under a name of its own (as CertificateHandOverLiveTest); the repository's server publishes its port on
 * the machine's own address, which both this controller (the storage's test) and the helper dial.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus and Docker host; runs only when asked for by class
class BorgGuestLiveTest extends HohenheimHttpTestBase {

    /** Unique per live class: the authorized_keys sweep is keyed on these names. */
    private static final String INCUS_HOST = "bg8-live-incus";
    private static final String DOCKER_HOST = "bg8-live-docker";

    /** Random bytes in the guest: Borg reads them for some seconds, long enough to be killed half way. */
    private static final int BLOB_BYTES = 300_000_000;

    /** The trust clients controller identities are pinned from: the whole runs', the kept Windows world's, another's. */
    private static final String CLASS_CLIENT = "hohenheim-bg8-live";
    private static final String WORLD_CLIENT = "hohenheim-bg8-win";
    private static final String STRANGER_CLIENT = "hohenheim-bg8-win-new";

    /** The kept Windows world's state: written as phase 1 makes it, read by every later phase. */
    private static final Path WORLD = Path.of("build", "bg8-windows-world.dry");

    /** Its members: the repository's server and repository, the machine, its archive and what it held. */
    private static final String TAG = "tag";
    private static final String CONTAINER = "container";
    private static final String ADDRESS = "address";
    private static final String PATH = "path";
    private static final String PASSPHRASE = "passphrase";
    private static final String MACHINE = "machine";
    private static final String ARCHIVE = "archive";
    private static final String FACTS = "facts";
    private static final String FIRMWARE = "firmware";
    private static final String CHANGED = "changed";
    private static final String IDENTITY = "identity";
    private static final String SNAPSHOTS = "snapshots";

    /** The snapshot phase 3 gives the kept machine, which an in-place restore keeps. */
    private static final String KEPT_SNAPSHOT = "bg8-kept";

    @Test
    void aContainerIsSentWholeThenOnlyItsChangeAndAKilledRunLeavesNoSnapshot() throws Exception {
        live(this::containerSteps, Run.WHOLE);
    }

    @Test
    void aRunningMachineIsSentAsAPowerCutThenOnlyTheBlocksItWrote() throws Exception {
        live(this::machineSteps, Run.WHOLE);
    }

    /** Phase 1a of the kept Windows world: made with a marker and a key its TPM holds, and left running. */
    @Test
    void aRunningWindowsMachineIsMade() throws Exception {
        assertThat(WORLD).as("setup: no kept Windows world stands; aKeptWindowsWorldIsTornDown removes one")
            .doesNotExist();
        live(this::windowsMade, new Run(WORLD_CLIENT, false, true, true, null));
    }

    /** Phase 1b: the kept machine sent while it runs, and left standing. */
    @Test
    void aRunningWindowsMachineIsSentAndKept() throws Exception {
        live(this::windowsSent, new Run(WORLD_CLIENT, true, true, true,
            world(FACTS, "aRunningWindowsMachineIsMade")));
    }

    /** Phase 2: another Hohenheim restores the kept world's backup as a new machine, then removes it. */
    @Test
    void aKeptWindowsBackupComesBackAsNewOnAnotherHohenheim() throws Exception {
        live(this::windowsAsNew, new Run(STRANGER_CLIENT, false, false, true,
            world(ARCHIVE, "aRunningWindowsMachineIsSentAndKept")));
    }

    /** Phase 3: the kept machine starts again holding what it held, and is changed. */
    @Test
    void theKeptWindowsMachineStartsAgainAndIsChanged() throws Exception {
        live(this::windowsChanged, new Run(WORLD_CLIENT, true, true, true,
            world(ARCHIVE, "aRunningWindowsMachineIsSentAndKept")));
    }

    /** Phase 4: the changed machine comes back in place from its backup; then the whole world is removed. */
    @Test
    void theKeptWindowsMachineComesBackInPlace() throws Exception {
        live(this::windowsInPlace, new Run(WORLD_CLIENT, true, false, false,
            world(CHANGED, "theKeptWindowsMachineStartsAgainAndIsChanged")));
    }

    /** Removes a kept Windows world whatever phase left it, the state file last. */
    @Test
    void aKeptWindowsWorldIsTornDown() throws Exception {
        LiveIncusHost remote = LiveIncusHost.requirePrimary();
        AtomicReference<String> fingerprint = new AtomicReference<>();
        AtomicReference<String> caches = new AtomicReference<>();
        try {
            Map<String, Object> world = Files.exists(WORLD) ? readWorld() : Map.of();
            BorgLiveMachine.inDatabase(APP.database(), () -> {
                // Its enrollment's sweep of the world's prefix removes its guests, ACLs and bridge.
                fingerprint.set(remote.enrollDaemonTrustThroughProduct(INCUS_HOST, WORLD_CLIENT));
                caches.set(ControllerScope.scoped("borg-cache-"));
                DockerClient here = new HostService().clientFor(HostModel.LOCAL_HOST_NAME);
                if (world.get(CONTAINER) instanceof String container) {
                    try {
                        here.removeContainer(container, true);
                    } catch (IOException refused) {
                        assertThat(started(here, container) || present(here, container))
                            .as("teardown: the repository's server " + container + " is gone, " + refused).isFalse();
                    }
                    System.out.println("=== teardown: the repository's server " + container + " is gone");
                }
                removeCaches(here, caches.get());
            });
            System.out.println("=== teardown: on the test server -> " + remote.hostCommand("sh", "-c",
                HostShell.quote((world.get(TAG) instanceof String tag ? "rm -rf " + venvOf(tag) + "; " : "")
                    + "docker volume ls -q | grep '^" + caches.get() + "' | xargs -r docker volume rm"
                    + "; docker image rm " + BorgImage.reference() + " 2>&1 || true")));
            System.out.println("=== teardown: shared objects -> " + remote.releaseControllerSharedObjects());
            // Only once all it names is gone: a teardown cut before this finds it again.
            Files.deleteIfExists(WORLD);
        } finally {
            System.out.println("=== teardown: shared objects -> " + remote.releaseControllerSharedObjects());
            if (fingerprint.get() != null) {
                remote.removeTrustEntry(fingerprint.get());
            }
        }
    }

    /** @return whether a container of that name exists on the Docker host, running or not */
    private static boolean present(@NonNull DockerClient docker, @NonNull String name) {
        try {
            docker.inspectContainer(name);
            return true;
        } catch (IOException absent) {
            return false;
        }
    }

    /**
     * How one live run meets the kept Windows world: a proof longer than one run's wall, in phases that each fit one.
     *
     * @param client           the trust client its controller identity is pinned from: the world's, or another's
     * @param findsWorld       whether its enrollment finds the world standing: no sweep of its prefix before or at exit
     * @param leavesGuests     whether its controller's guests, shared objects and Borg caches stay for a later phase
     * @param leavesRepository whether the repository's server and Borg's image on the test server stay
     * @param world            the kept world's state as an earlier phase wrote it; null for a run that makes its own
     */
    private record Run(@NonNull String client, boolean findsWorld, boolean leavesGuests, boolean leavesRepository,
                       @Nullable Map<String, Object> world) {

        /** A run whole in itself: its repository on the test server, everything removed. */
        static final Run WHOLE = new Run(CLASS_CLIENT, false, false, false, null);

        /** @return whether the repository's server runs on this controller's Docker: a Windows disk's archive does not
         *          fit the test server's root disk */
        boolean here() {
            return !CLASS_CLIENT.equals(this.client);
        }
    }

    /** One live run: both records enrolled on the test server, a repository attached, the steps, then its cleanup. */
    private void live(@NonNull Steps steps, @NonNull Run run) throws Exception {
        LiveIncusHost remote = LiveIncusHost.requirePrimary();
        if (run.findsWorld()) {
            remote.findingWorld();
        }
        long began = System.nanoTime();
        String tag = run.world() != null ? String.valueOf(run.world().get(TAG)) : McpCalls.letters();
        AtomicReference<String> fingerprint = new AtomicReference<>();
        try {
            BorgLiveMachine.inDatabase(APP.database(), () -> {
                fingerprint.set(remote.enrollThroughProduct(INCUS_HOST, run.client()));
                remote.enrollDockerThroughProduct(DOCKER_HOST);
                onRepository(remote, tag, began, steps, run);
            });
        } finally {
            System.out.println("=== cleanup: shared objects -> " + (run.leavesGuests() ? remote.leaveWorld()
                : remote.releaseControllerSharedObjects()));
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
            try {
                System.out.println("=== cleanup: Borg's image -> " + (run.leavesRepository() ? "kept"
                    : remote.hostCommand("sh", "-c", HostShell.quote("docker image rm " + BorgImage.reference()
                        + " 2>&1 || true"))));
                if (run.world() != null && !run.leavesGuests() && !run.leavesRepository()) {
                    remote.hostCommand("rm", "-rf", venvOf(tag));
                    Files.deleteIfExists(WORLD);
                    System.out.println("=== cleanup: the kept Windows world is gone, its state file too");
                }
            } catch (IOException left) {
                System.out.println("=== cleanup: on the test server -> " + left.getMessage());
            }
            if (fingerprint.get() != null) {
                try {
                    remote.removeTrustEntry(fingerprint.get());
                } catch (IOException ignored) {
                    // nothing enrolled, nothing to remove
                }
            }
        }
    }

    /** The steps of one live run, given its repository. */
    @FunctionalInterface
    private interface Steps {
        void run(@NonNull Repo repo) throws Exception;
    }

    /**
     * A live run's repository on the test server and what its steps work with.
     *
     * @param made every app a step made, removed with its data after the steps, the last first
     */
    private record Repo(@NonNull LiveIncusHost remote, @NonNull String tag, long began, @NonNull Row incus,
                        @NonNull DockerClient docker, @NonNull BorgServer repositories, @NonNull String path,
                        @NonNull String passphrase, int storageId, @NonNull InstanceService service,
                        @NonNull InstanceBackups backups, @NonNull List<Integer> made, @NonNull Run run) {
    }

    private void onRepository(@NonNull LiveIncusHost remote, @NonNull String tag, long began, @NonNull Steps steps,
                              @NonNull Run run)
            throws Exception {
        Row incus = Objects.requireNonNull(Models.get(HostModel.class).findByName(INCUS_HOST));
        Row dockerServer = Objects.requireNonNull(Models.get(HostModel.class).findByName(DOCKER_HOST));
        assertThat(ServerMachines.sameMachine(incus, dockerServer)).as("setup: one machine, two records").isTrue();
        DockerClient docker = new HostService().clientFor(DOCKER_HOST);
        String machine = remote.trustTarget().substring(remote.trustTarget().indexOf('@') + 1);
        InstanceService service = new InstanceService();
        InstanceBackups backups = new InstanceBackups();
        BorgServer repositories = null;
        String storageName = "bg8 live " + tag;
        List<Integer> made = new ArrayList<>();
        // The repository's server answers on the machine's private address: this boot permits private networks.
        PrivateNetworkBootFixture networks = new PrivateNetworkBootFixture();
        PrivateNetworkBootFixture.declare(StorageKinds.PRIVATE_NETWORKS, true);
        // Every helper's network and the Borg image's build sandbox are enforced in their host's kernel: the test
        // server's own as root over ssh, this controller's in a private netns (its nft would ask sudo for a password).
        PrivateNetns netns = PrivateNetns.installEnforcingOnController();
        LiveLane.require(LiveLane.Need.NETNS, netns != null, "no private netns: a helper here would run unprotected");
        Boolean nftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        try {
            DockerClient serving = run.here() ? new HostService().clientFor(HostModel.LOCAL_HOST_NAME) : docker;
            Map<String, Object> world = run.world();
            String path = world != null ? String.valueOf(world.get(PATH)) : BorgServer.ALLOWED + "/bg8-" + tag;
            String passphrase = world != null ? String.valueOf(world.get(PASSPHRASE)) : "bg8-live-" + tag;
            if (world != null) {
                repositories = BorgServer.attach(serving, String.valueOf(world.get(CONTAINER)),
                    String.valueOf(world.get(ADDRESS)));
            } else {
                repositories = BorgServer.start(serving, run.here() ? HostModel.LOCAL_HOST_NAME : DOCKER_HOST,
                    "bg8-sshd-" + tag, run.here() ? addressTowards(machine) : machine);
                if (run.leavesRepository()) {
                    // Written as soon as it runs: a teardown removes a server a cut run left only by this name.
                    remember(Map.of(TAG, tag, CONTAINER, repositories.container(), ADDRESS, repositories.host(),
                        PATH, path, PASSPHRASE, passphrase));
                }
                borg(repositories, passphrase, "init --encryption repokey \"$2\"", path);
            }
            repositories.authorize(BorgKeys.pendingPublicKey().fileLine());
            String[] offered = repositories.exec("cat", "/etc/ssh/ssh_host_ed25519_key.pub").strip().split(" ");
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, URI.create(baseUrl() + "/zn/mcp/"
                + HohenheimMcpModule.SERVER_NAME), TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            McpHttpSession.Answer attached = admin.call("backup_target_set", Map.of("name", storageName, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", repositories.address("root", path),
                    "host_key", offered[0] + " " + offered[1], "passphrase", passphrase)));
            assertThat(attached.error()).as("setup: attached, " + attached.text()).isFalse();
            int storageId = Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
                .where(BackupTargetModel.NAME.eq(storageName)).first()).get(BackupTargetModel.ID);
            System.out.println("BG8 LIVE repository attached in " + millisSince(began) + " ms");

            Repo repo = new Repo(remote, tag, began, incus, docker, repositories, path, passphrase, storageId, service,
                backups, made, run);
            steps.run(repo);
        } finally {
            // Its rows go first: one a failed step left sending would refuse the guest's delete.
            Row storage = Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(storageName))
                .first();
            if (storage != null) {
                Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.TARGET_ID.eq(
                    storage.get(BackupTargetModel.ID))).delete();
            }
            for (int at = made.size() - 1; at >= 0; at--) {
                try {
                    service.destroyWithData(made.get(at));
                } catch (RuntimeException left) {
                    System.out.println("=== cleanup: app " + made.get(at) + " -> " + left.getMessage());
                }
            }
            // A kept guest still names its storage, which therefore stays; this run's database goes with the class.
            if (storage != null && !run.leavesGuests()) {
                Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(storageName)).delete();
            }
            // The repository's cache its helpers kept, on the test server's Docker and on this controller's.
            if (!run.leavesGuests()) {
                removeCaches(docker, ControllerScope.scoped("borg-cache-" + dockerServer.get(HostModel.ID) + "-"));
                removeCaches(new HostService().clientFor(HostModel.LOCAL_HOST_NAME),
                    ControllerScope.scoped("borg-cache-" + HostModel.localHostId() + "-"));
            }
            try {
                if (repositories != null && !run.leavesRepository()) {
                    repositories.close();
                }
            } finally {
                try {
                    networks.close();
                } finally {
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, nftables);
                    PrivateNetns.uninstall(netns);
                }
            }
        }
    }

    /** The container half (waves 1 and 2). */
    private void containerSteps(@NonNull Repo repo) throws Exception {
        LiveIncusHost remote = repo.remote();
        String tag = repo.tag();
        long began = repo.began();
        Row incus = repo.incus();
        DockerClient docker = repo.docker();
        BorgServer repositories = repo.repositories();
        String path = repo.path();
        String passphrase = repo.passphrase();
        InstanceService service = repo.service();
        InstanceBackups backups = repo.backups();
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "bg8-live-" + tag);
        row.set(InstanceModel.KIND, "hohenheim:system_container");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "debian/13", "memory_limit_mb", 256)));
        row.set(InstanceModel.HOST_ID, incus.get(HostModel.ID));
        row.set(InstanceModel.BACKUP_TARGET_ID, repo.storageId());
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        repo.made().add(id);
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
        service.deploy(id);
        remote.exec(handle, "echo one > /root/one.txt && head -c " + BLOB_BYTES
            + " /dev/urandom > /root/blob.bin && sync");
        // What a restore must keep, written on the machine into the guest's own folder (its image has no ACL or
        // capability tools): a set-group-id file of a group no helper is in, a set-group-id folder, an ACL and a
        // file capability, each under owners the guest never gave.
        InstanceService.Resolved resolved = service.resolve(id);
        String root = IncusStores.instanceFolder(INCUS_HOST, ((NativeSnapshotSupport) resolved.runtime())
            .guestFacts(resolved.spec()).pool(), handle, false) + "/rootfs";
        remote.hostCommand("sh", "-c", HostShell.quote("set -e; cd " + HostShell.quote(root) + "/root"
            + " && mkdir bg8 && echo sgid > bg8/sgid && chown 1234:4321 bg8/sgid && chmod 2755 bg8/sgid"
            + " && mkdir bg8/shared && chown 1234:4321 bg8/shared && chmod 2775 bg8/shared"
            + " && echo acl > bg8/acl.txt && chown 1001:1002 bg8/acl.txt && chmod 0640 bg8/acl.txt"
            + " && setfacl -m u:2345:r bg8/acl.txt && cp /bin/true bg8/cap.bin && chown 1001:1002 bg8/cap.bin"
            + " && setcap cap_net_bind_service+ep bg8/cap.bin && sync"));
        assertThat(BorgBackups.serverOf(row)).as("setup: its helper runs on the machine's one Docker")
            .isEqualTo(DOCKER_HOST);
        System.out.println("BG8 LIVE guest " + handle + " deployed in " + millisSince(began) + " ms");

        // 1. Its helper killed half way: the backup fails, and no borg-bk snapshot of the guest is left.
        Racers.Running<Integer> killed = BorgLiveMachine.background(APP.database(), "the backup killed",
            () -> backups.backupNow(id));
        AtomicReference<String> helper = new AtomicReference<>();
        // Started, not only made: a helper is made before its secrets go in, and a stop then is a no-op.
        Poll.until("step 1: its helper sends", Duration.ofMinutes(4), () -> {
            helper.set(sendingHelper(id));
            return helper.get() != null && started(docker, helper.get());
        });
        docker.stopContainer(helper.get(), 0);
        Racers.Outcome<Integer> outcome = killed.await(Duration.ofMinutes(3));
        Row failed = latest(id);
        System.out.println("BG8 LIVE STEP 1 (" + millisSince(began) + " ms): " + outcome.failure() + "; "
            + BorgLiveMachine.facts(failed) + "; snapshots " + snapshots(remote, handle));
        assertThat(outcome.failure()).as("step 1: killed").isNotNull();
        assertThat((String) failed.get(InstanceBackupModel.STATUS)).as("step 1: failed").isEqualTo("failed");
        assertThat(snapshots(remote, handle)).as("step 1: THE ASSERTION, no borg-bk snapshot left")
            .doesNotContain(NativeSnapshotSupport.BACKUP_HOLD_PREFIX);

        // 2. Sent whole: COMPLETE, the guest's own file in its archive, no snapshot left.
        Row first = BorgLiveMachine.row(backups.backupNow(id));
        String firstArchive = first.get(InstanceBackupModel.REMOTE_KEY);
        System.out.println("BG8 LIVE STEP 2 (" + millisSince(began) + " ms): " + BorgLiveMachine.facts(first));
        assertThat((String) first.get(InstanceBackupModel.STATUS)).as("step 2: complete").isEqualTo("complete");
        assertThat(borg(repositories, passphrase, "extract --stdout \"$2::$3\" guest/rootfs/root/one.txt", path,
            firstArchive)).as("step 2: THE ASSERTION, its own file").isEqualTo("one");
        assertThat(snapshots(remote, handle)).as("step 2: no snapshot left").doesNotContain(
            NativeSnapshotSupport.BACKUP_HOLD_PREFIX);

        // 3. One file changed: the next backup adds only that change, and holds the file as it is now.
        remote.exec(handle, "echo two > /root/one.txt && sync");
        Row second = BorgLiveMachine.row(backups.backupNow(id));
        System.out.println("BG8 LIVE STEP 3 (" + millisSince(began) + " ms): " + BorgLiveMachine.facts(second));
        assertThat((String) second.get(InstanceBackupModel.STATUS)).as("step 3: complete").isEqualTo("complete");
        assertThat(added(first)).as("step 3: the first added the blob").isGreaterThan(BLOB_BYTES / 2);
        assertThat(added(second)).as("step 3: THE ASSERTION, only the change").isLessThan(5_000_000L);
        assertThat(borg(repositories, passphrase, "extract --stdout \"$2::$3\" guest/rootfs/root/one.txt", path,
            second.get(InstanceBackupModel.REMOTE_KEY))).as("step 3: as it is now").isEqualTo("two");
        assertThat(snapshots(remote, handle)).as("step 3: no snapshot left").doesNotContain(
            NativeSnapshotSupport.BACKUP_HOLD_PREFIX);

        // 4. The newer backup restored as a NEW guest on the same server: it starts, holding the file as it was,
        //    and every owner, mode, set-id bit, ACL and file capability is the source's.
        long restoring = System.nanoTime();
        InstanceBackups.Restored restored = backups.restoreToNew(second.get(InstanceBackupModel.ID),
            "bg8-live-" + tag + "-new", incus.get(HostModel.ID));
        int copy = restored.instanceId();
        repo.made().add(copy);
        System.out.println("BG8 LIVE STEP 4 (" + millisSince(began) + " ms): restored as new in "
            + millisSince(restoring) + " ms, not restored " + restored.notRestored());
        String copyHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, copy);
        String copyRoot = IncusStores.instanceFolder(INCUS_HOST, ((NativeSnapshotSupport) resolved.runtime())
            .guestFacts(resolved.spec()).pool(), copyHandle, false) + "/rootfs";
        assertThat(List.of(String.valueOf((Object) Objects.requireNonNull(Models.get(InstanceModel.class)
                .find().noCache().where(InstanceModel.ID.eq(copy)).first()).get(InstanceModel.STATUS)),
                remote.exec(copyHandle, "cat /root/one.txt").strip()))
            .as("step 4: it starts, holding the file as it was backed up").containsExactly(
                InstanceModel.STATUS_RUNNING, "two");
        String kept = "cd %s/root && stat -c '%%a %%u %%g %%n' bg8/* && getfacl -n -p -R bg8 && getcap -r bg8";
        String source = remote.hostCommand("sh", "-c", HostShell.quote(String.format(kept,
            HostShell.quote(root))));
        String copied = remote.hostCommand("sh", "-c", HostShell.quote(String.format(kept,
            HostShell.quote(copyRoot))));
        System.out.println("BG8 LIVE STEP 4 source:\n" + source + "\nrestored:\n" + copied);
        assertThat(copied).as("step 4: THE ASSERTION, owners, modes, set-id bits, ACL and capability as the source's")
            .isEqualTo(source).contains("2755 1234 4321 bg8/sgid", "2775 1234 4321 bg8/shared",
                "user:2345:r--", "cap_net_bind_service=ep");
        // The copy goes before the guest is restored in place: the test server's pool holds a stand-in beside it.
        service.destroyWithData(copy);
        repo.made().remove(Integer.valueOf(copy));

        // 5. A file changed, then the same backup IN PLACE: a stand-in filled beside the running guest and swapped
        //    in, the file as backed up, the same MAC, running; how long it took and how long the guest stood still.
        //    The file is changed in place to other content of its size, its modification time put back to the
        //    backup's: Incus's refresh (rsync's quick check) would keep it, so only a swap that brings every file in
        //    gives the backup's content back (helper 72: the container's subvolume, no refresh line in the run).
        remote.hostCommand("sh", "-c", HostShell.quote("cd " + HostShell.quote(root + "/root") + " && cp -p one.txt"
            + " /tmp/bg8-ref-" + tag + " && printf 'TWO\\n' > one.txt && touch -r /tmp/bg8-ref-" + tag + " one.txt"
            + " && rm -f /tmp/bg8-ref-" + tag + " && sync"));
        assertThat(remote.exec(handle, "cat /root/one.txt").strip()).as("step 5: changed in place").isEqualTo("TWO");
        // The MAC as the running guest's own interface has it: its definition may name it under another key.
        String mac = remote.exec(handle, "cat /sys/class/net/eth0/address").strip();
        String marker = "/tmp/bg8-watch-" + tag;
        Racers.Running<String> watch = BorgLiveMachine.background(APP.database(), "the guest watched",
            () -> remote.hostCommand(900, "sh", "-c", HostShell.quote("while [ ! -e " + marker + " ]; do"
                + " echo \"$(date +%s%3N) $(incus list " + handle + " -c s -f csv)\"; sleep 0.2; done; rm -f "
                + marker)));
        long placing = System.nanoTime();
        InstanceBackups.InPlace inPlace = backups.restoreInPlace(second.get(InstanceBackupModel.ID), () -> { });
        long placed = millisSince(placing);
        remote.hostCommand("touch", marker);
        String watched = Objects.requireNonNull(watch.await(Duration.ofMinutes(1)).value(), "the guest's watch");
        System.out.println("BG8 LIVE STEP 5 (" + millisSince(began) + " ms): in place in " + placed + " ms, the"
            + " guest stood still " + stoodStill(watched) + "; not restored " + inPlace.notRestored());
        assertThat(List.of(remote.exec(handle, "cat /root/one.txt").strip(),
                remote.exec(handle, "cat /sys/class/net/eth0/address").strip(), guestStatus(id),
                remote.hostCommand("incus", "list", handle + "-", "-c", "n", "-f", "csv"),
                inPlace.notRestored().contains(InstanceBackups.REFRESH_UNCOMPARED)))
            .as("step 5: THE ASSERTION, the backup's content, the same MAC, running, no stand-in, by its subvolume")
            .containsExactly("two", mac, InstanceModel.STATUS_RUNNING, "", false);

        // 6. A fill killed half way (its helper running, then stopped): refused, the guest as it was and running,
        //    no stand-in and no helper left.
        remote.exec(handle, "echo four > /root/one.txt && sync");
        Racers.Running<InstanceBackups.InPlace> cut = BorgLiveMachine.background(APP.database(),
            "the fill killed", () -> backups.restoreInPlace(second.get(InstanceBackupModel.ID), () -> { }));
        AtomicReference<String> filler = new AtomicReference<>();
        Poll.until("step 6: its filler runs", Duration.ofMinutes(4), () -> {
            filler.set(fillingHelper(docker));
            return filler.get() != null && started(docker, filler.get());
        });
        docker.stopContainer(filler.get(), 0);
        Racers.Outcome<InstanceBackups.InPlace> stopped = cut.await(Duration.ofMinutes(3));
        System.out.println("BG8 LIVE STEP 6 (" + millisSince(began) + " ms): " + stopped.failure());
        assertThat(List.of(stopped.failure() != null, remote.exec(handle, "cat /root/one.txt").strip(),
                guestStatus(id), remote.hostCommand("incus", "list", handle + "-", "-c", "n", "-f", "csv"),
                String.valueOf(fillingHelper(docker))))
            .as("step 6: THE ASSERTION, refused, as it was and running, no stand-in, no helper")
            .containsExactly(true, "four", InstanceModel.STATUS_RUNNING, "", "null");

        // 7. Its blob removed and its root disk given a size below what the backup holds (helper 73): the restore in
        //    place is refused once its stand-in is filled, before the guest stops, in words naming the figures; the
        //    guest as it was and running, no stand-in. Its size is taken off again.
        remote.exec(handle, "rm -f /root/blob.bin && sync");
        String folder = root.substring(0, root.length() - "/rootfs".length());
        long own = Long.parseLong(remote.hostCommand("sh", "-c", HostShell.quote("btrfs filesystem sync "
            + HostShell.quote(folder) + " >/dev/null && btrfs qgroup show -re --raw -f -- " + HostShell.quote(folder)
            + " | awk '$1 ~ /^0\\/[0-9]+$/ {print $2}'")).strip());
        long limit = own + BLOB_BYTES / 3;
        remote.hostCommand("sh", "-c", HostShell.quote("incus config device override " + handle + " root size="
            + limit + "B 2>/dev/null || incus config device set " + handle + " root size=" + limit + "B"));
        Throwable over = catchThrowable(() -> backups.restoreInPlace(second.get(InstanceBackupModel.ID), () -> { }));
        remote.hostCommand("incus", "config", "device", "unset", handle, "root", "size");
        String overReason = over instanceof Violations told ? String.valueOf(told.all().getFirst().message().args()
            .asMap().get("reason")) : String.valueOf(over);
        System.out.println("BG8 LIVE STEP 7 (" + millisSince(began) + " ms): own " + own + ", limit " + limit + ": "
            + overReason);
        assertThat(List.of(over instanceof Violations told ? told.all().getFirst().message().key() : "-",
                overReason.contains("more than its root disk size of"), remote.exec(handle,
                    "test -e /root/blob.bin && echo held || echo gone").strip(), guestStatus(id),
                remote.hostCommand("incus", "list", handle + "-", "-c", "n", "-f", "csv")))
            .as("step 7: THE ASSERTION, over its root size: refused before it stops, as it was and running")
            .containsExactly("instance_restore_undone", true, "gone", InstanceModel.STATUS_RUNNING, "");
        System.out.println("BG8 COST aContainerIsSentWholeThenOnlyItsChangeAndAKilledRunLeavesNoSnapshot: "
            + millisSince(began) + " ms");
    }

    /** The data disk the live machine is given, its volume named after it. */
    private static final String DATA_DISK = "data";

    /** The guest's 1 GiB data disk as a device path, found by its size: its name is the guest kernel's. */
    private static final String DATA_DEVICE = "$(lsblk -bdnpo NAME,SIZE | awk '$2 == 1073741824 { print $1 }')";

    /** What the guest's data disk is given before the backup, as its first bytes. */
    private static final String DISK_MARK = "bg8-disk-kept";

    /** The MAC of the guest's one network interface, as the guest reads it. */
    private static final String GUEST_MAC =
        "cat /sys/class/net/$(ls /sys/class/net | grep -v '^lo$' | head -n 1)/address";

    /**
     * A key the guest's TPM derives from its endorsement seed, as {@code RESPONSE-CODE SHA256}: TPM2_CreatePrimary in
     * the endorsement hierarchy with a keyed-hash template, written raw to /dev/tpmrm0 (the image has no TPM tools),
     * its response hashed past the header and handle.
     *
     * AIDEV-NOTE: measured on Daystrom 2026-12-19 in a Debian 13 VM: response code 0, the same hash twice and after a
     * restart. The same seed derives the same key, so an equal hash in a restored machine means its TPM state came
     * back; a fresh TPM has a new seed. The octal bytes are dash's printf form, the backslashes doubled for Java.
     */
    private static final String ENDORSEMENT_KEY = "exec 3<>/dev/tpmrm0; printf '"
        + "\\200\\002\\000\\000\\000\\071\\000\\000\\001\\061\\100\\000\\000\\013\\000\\000\\000\\011\\100\\000\\000"
        + "\\011\\000\\000\\000\\000\\000\\000\\004\\000\\000\\000\\000\\000\\020\\000\\010\\000\\013\\000\\004\\000"
        + "\\162\\000\\000\\000\\005\\000\\013\\000\\000\\000\\000\\000\\000\\000\\000' >&3; cat <&3 > /tmp/bg8-ek;"
        + " exec 3>&-; echo \"$(head -c 10 /tmp/bg8-ek | tail -c 4 | od -An -tx1 | tr -d ' \\n')"
        + " $(tail -c +15 /tmp/bg8-ek | sha256sum | cut -d' ' -f1)\"";

    /**
     * The virtual machine half (waves 3a and 3b): a Debian VM with a TPM and a 1 GB data disk, sent while it runs, as
     * a power cut; the next backup adds only the blocks its guest wrote; restored as new, then in place.
     */
    private void machineSteps(@NonNull Repo repo) throws Exception {
        LiveIncusHost remote = repo.remote();
        long began = repo.began();
        InstanceService service = repo.service();
        InstanceBackups backups = repo.backups();
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "bg8-live-vm-" + repo.tag());
        row.set(InstanceModel.KIND, "hohenheim:vm");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "debian/13", "memory_limit_mb", 512,
            "cpu_limit", 1.0, "tpm", true)));
        row.set(InstanceModel.HOST_ID, repo.incus().get(HostModel.ID));
        row.set(InstanceModel.BACKUP_TARGET_ID, repo.storageId());
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        repo.made().add(id);
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
        String volume = handle + "-" + DATA_DISK;
        new InstanceDevices(service).attachDisk(id, DATA_DISK, 1);
        assertThat(service.deploy(id).running()).as("setup: the machine runs").isTrue();
        Poll.until("setup: its guest agent answers", Duration.ofMinutes(3), () -> answers(remote, handle));
        String endorsement = remote.exec(handle, ENDORSEMENT_KEY);
        assertThat(endorsement).as("setup: its TPM derives a key").startsWith("00000000 ").hasSize(73);
        System.out.println("BG8 LIVE machine " + handle + " deployed in " + millisSince(began) + " ms, its TPM's key "
            + endorsement);

        // 1. Its helper killed half way: the backup fails, and no borg-bk snapshot of it or its disk is left.
        Racers.Running<Integer> killed = BorgLiveMachine.background(APP.database(), "the machine's backup killed",
            () -> backups.backupNow(id));
        AtomicReference<String> helper = new AtomicReference<>();
        Poll.until("step 1: its helper sends", Duration.ofMinutes(4), () -> {
            helper.set(sendingHelper(id));
            return helper.get() != null && started(repo.docker(), helper.get());
        });
        repo.docker().stopContainer(helper.get(), 0);
        Racers.Outcome<Integer> outcome = killed.await(Duration.ofMinutes(3));
        System.out.println("BG8 LIVE VM STEP 1 (" + millisSince(began) + " ms): " + outcome.failure() + "; "
            + BorgLiveMachine.facts(latest(id)));
        assertThat(outcome.failure()).as("step 1: killed").isNotNull();
        assertThat(snapshots(remote, handle) + volumeSnapshots(remote, volume))
            .as("step 1: THE ASSERTION, no borg-bk snapshot left").doesNotContain(
                NativeSnapshotSupport.BACKUP_HOLD_PREFIX);

        // 2. Sent while it runs: it never stopped nor booted again; its image, firmware variables, TPM state and
        //    data disk are in the archive, cut in fixed blocks.
        String boot = remote.exec(handle, "cat /proc/sys/kernel/random/boot_id").strip();
        long sending = System.nanoTime();
        Row first = BorgLiveMachine.row(backups.backupNow(id));
        long firstMs = millisSince(sending);
        String firstArchive = first.get(InstanceBackupModel.REMOTE_KEY);
        System.out.println("BG8 LIVE VM STEP 2 (" + millisSince(began) + " ms): sent in " + firstMs + " ms, added "
            + added(first) + " bytes; " + BorgLiveMachine.facts(first));
        assertThat(List.of(String.valueOf((Object) first.get(InstanceBackupModel.STATUS)), guestStatus(id),
                remote.exec(handle, "cat /proc/sys/kernel/random/boot_id").strip()))
            .as("step 2: complete, and the machine ran on through it").containsExactly("complete",
                InstanceModel.STATUS_RUNNING, boot);
        List<String> listed = borg(repo.repositories(), repo.passphrase(), "list --short \"$2::$3\"", repo.path(),
            firstArchive).lines().toList();
        assertThat(listed).as("step 2: THE ASSERTION, its image, firmware variables, TPM state and data disk")
            .contains("guest/root.img", "guest/qemu.nvram", "guest/tpm.hohtpm/tpm2-00.permall", "disks/1/root.img")
            .anyMatch(path -> path.startsWith("guest/OVMF_VARS"));
        assertThat(borg(repo.repositories(), repo.passphrase(), "info --json \"$2::$3\" | tr -d ' \\n'",
            repo.path(), firstArchive)).as("step 2: fixed blocks").contains("\"chunker_params\":[\"fixed\",65536");
        assertThat(snapshots(remote, handle) + volumeSnapshots(remote, volume)).as("step 2: no snapshot left")
            .doesNotContain(NativeSnapshotSupport.BACKUP_HOLD_PREFIX);

        // 3. A megabyte written inside, a file and the data disk's first bytes with it: the next backup adds far less
        //    than the first.
        remote.exec(handle, "head -c 1048576 /dev/urandom > /root/bg8.bin && echo kept > /root/bg8-marker"
            + " && printf " + DISK_MARK + " | dd of=" + DATA_DEVICE + " conv=notrunc status=none && sync");
        long again = System.nanoTime();
        Row second = BorgLiveMachine.row(backups.backupNow(id));
        long secondMs = millisSince(again);
        System.out.println("BG8 LIVE VM STEP 3 (" + millisSince(began) + " ms): first added " + added(first)
            + " bytes in " + firstMs + " ms, second added " + added(second) + " bytes in " + secondMs + " ms");
        assertThat((String) second.get(InstanceBackupModel.STATUS)).as("step 3: complete").isEqualTo("complete");
        assertThat(added(second)).as("step 3: THE ASSERTION, far less than the first").isLessThan(added(first) / 4);
        assertThat(snapshots(remote, handle) + volumeSnapshots(remote, volume)).as("step 3: no snapshot left")
            .doesNotContain(NativeSnapshotSupport.BACKUP_HOLD_PREFIX);

        // 4. The newer backup restored as a NEW machine on the same server: it boots (its agent answers) holding the
        //    file and the data disk as backed up, and its TPM derives the source's key: its TPM state came back.
        long restoring = System.nanoTime();
        InstanceBackups.Restored restored = backups.restoreToNew(second.get(InstanceBackupModel.ID),
            "bg8-live-vm-" + repo.tag() + "-new", repo.incus().get(HostModel.ID));
        long restoredMs = millisSince(restoring);
        int copy = restored.instanceId();
        repo.made().add(copy);
        String copyHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, copy);
        Poll.until("step 4: the new machine's agent answers", Duration.ofMinutes(3), () -> answers(remote, copyHandle));
        System.out.println("BG8 LIVE VM STEP 4 (" + millisSince(began) + " ms): restored as new in " + restoredMs
            + " ms, its agent answered " + millisSince(restoring) + " ms after the restore began; not restored "
            + restored.notRestored());
        assertThat(List.of(guestStatus(copy), remote.exec(copyHandle, "cat /root/bg8-marker"),
                remote.exec(copyHandle, "head -c " + DISK_MARK.length() + " " + DATA_DEVICE),
                remote.exec(copyHandle, ENDORSEMENT_KEY)))
            .as("step 4: THE ASSERTION, it boots holding its file and data disk as backed up, its TPM's seed the same")
            .containsExactly(InstanceModel.STATUS_RUNNING, "kept", DISK_MARK, endorsement);
        // The copy goes before the machine is restored in place: the test server's pool holds a stand-in beside it.
        service.destroyWithData(copy);
        repo.made().remove(Integer.valueOf(copy));

        // 5. Its file and data disk changed, then the same backup IN PLACE: a stand-in machine filled beside the
        //    running one and swapped in; the file and disk as backed up, the same MAC inside, the same TPM seed,
        //    running, no stand-in or stand-in volume left; how long it took and how long the machine stood still.
        remote.exec(handle, "echo changed > /root/bg8-marker && printf bg8-disk-gone | dd of=" + DATA_DEVICE
            + " conv=notrunc status=none && sync");
        String mac = remote.exec(handle, GUEST_MAC);
        String marker = "/tmp/bg8-watch-vm-" + repo.tag();
        Racers.Running<String> watch = BorgLiveMachine.background(APP.database(), "the machine watched",
            () -> remote.hostCommand(900, "sh", "-c", HostShell.quote("while [ ! -e " + marker + " ]; do"
                + " echo \"$(date +%s%3N) $(incus list " + handle + " -c s -f csv)\"; sleep 0.2; done; rm -f "
                + marker)));
        long placing = System.nanoTime();
        InstanceBackups.InPlace inPlace = backups.restoreInPlace(second.get(InstanceBackupModel.ID), () -> { });
        long placed = millisSince(placing);
        Poll.until("step 5: its agent answers again", Duration.ofMinutes(3), () -> answers(remote, handle));
        long answered = millisSince(placing);
        remote.hostCommand("touch", marker);
        String watched = Objects.requireNonNull(watch.await(Duration.ofMinutes(1)).value(), "the machine's watch");
        System.out.println("BG8 LIVE VM STEP 5 (" + millisSince(began) + " ms): in place in " + placed + " ms, its"
            + " agent answered " + answered + " ms after the restore began, the machine stood still "
            + stoodStill(watched) + "; not restored " + inPlace.notRestored());
        assertThat(List.of(remote.exec(handle, "cat /root/bg8-marker"),
                remote.exec(handle, "head -c " + DISK_MARK.length() + " " + DATA_DEVICE),
                remote.exec(handle, GUEST_MAC),
                remote.exec(handle, ENDORSEMENT_KEY), guestStatus(id), standInLeft(remote, handle)))
            .as("step 5: THE ASSERTION, file and disk as backed up, the same MAC and TPM, running, no stand-in")
            .containsExactly("kept", DISK_MARK, mac, endorsement, InstanceModel.STATUS_RUNNING, List.of());

        // 6. A fill killed half way (its helper running, then stopped): refused, the machine as it was and running,
        //    no stand-in, no stand-in volume and no helper left.
        remote.exec(handle, "echo after > /root/bg8-marker && sync");
        Racers.Running<InstanceBackups.InPlace> cut = BorgLiveMachine.background(APP.database(),
            "the machine's fill killed", () -> backups.restoreInPlace(second.get(InstanceBackupModel.ID), () -> { }));
        AtomicReference<String> filler = new AtomicReference<>();
        Poll.until("step 6: its filler runs", Duration.ofMinutes(4), () -> {
            filler.set(fillingHelper(repo.docker()));
            return filler.get() != null && started(repo.docker(), filler.get());
        });
        repo.docker().stopContainer(filler.get(), 0);
        Racers.Outcome<InstanceBackups.InPlace> stopped = cut.await(Duration.ofMinutes(3));
        System.out.println("BG8 LIVE VM STEP 6 (" + millisSince(began) + " ms): " + stopped.failure());
        assertThat(List.of(stopped.failure() != null, remote.exec(handle, "cat /root/bg8-marker"), guestStatus(id),
                standInLeft(remote, handle), String.valueOf(fillingHelper(repo.docker()))))
            .as("step 6: THE ASSERTION, refused, as it was and running, no stand-in or its volume, no helper")
            .containsExactly(true, "after", InstanceModel.STATUS_RUNNING, List.of(), "null");
        System.out.println("BG8 COST aRunningMachineIsSentAsAPowerCutThenOnlyTheBlocksItWrote: " + millisSince(began)
            + " ms");
    }

    /** The prepared Windows Server 2025 Core image of the test server (docs/prepare-windows-template.md). */
    private static final String WINDOWS_IMAGE = "win2025-core";

    /** Its Administrator's password, as the template's answer file sets it (docs/windows-template). */
    private static final String WINDOWS_PASSWORD = "Hohenheim!Tpl1";

    /**
     * A WinRM client run on the test server with a PowerShell script on its input: the guest has no Incus agent and
     * answers WinRM on the test server's bridge only. Its error output is printed only for a failed script.
     */
    private static final String WINRM_CLIENT = "import sys, winrm\n"
        + "s = winrm.Session('http://' + sys.argv[1] + ':5985/wsman', auth=('Administrator', sys.argv[2]),"
        + " transport='ntlm', read_timeout_sec=40, operation_timeout_sec=30)\n"
        + "r = s.run_ps(sys.stdin.read())\n"
        + "sys.stdout.write(r.std_out.decode(errors='replace'))\n"
        + "sys.stderr.write(r.std_err.decode(errors='replace') if r.status_code else '')\n"
        + "sys.exit(r.status_code)\n";

    /** A marker file and a key the guest's TPM holds (not exportable), made before the backup. */
    private static final String WINDOWS_SEALED = "Set-Content -Path C:\\bg8-marker.txt -Value 'bg8-kept'\n"
        + "$null = New-SelfSignedCertificate -Subject 'CN=bg8-tpm-key' -Provider 'Microsoft Platform Crypto Provider'"
        + " -KeyExportPolicy NonExportable -CertStoreLocation Cert:\\LocalMachine\\My -KeyAlgorithm RSA"
        + " -KeyLength 2048 -KeyUsage DigitalSignature\n'made'";

    /**
     * What the guest holds, as {@code NAME=VALUE} lines: the marker, the TPM key's provider and the SHA256 of its
     * PKCS1 signature of one text, the endorsement key's hash, Get-Tpm's facts, Secure Boot and the boot time.
     *
     * AIDEV-NOTE: measured by hand on Daystrom 2026-12-19: a PKCS1 v1.5 signature is deterministic, so the same key
     * signs to the same hash, also after a restore; a fresh TPM holds neither the key nor the endorsement key.
     */
    private static final String WINDOWS_FACTS = "$c = Get-ChildItem Cert:\\LocalMachine\\My"
        + " | Where-Object Subject -eq 'CN=bg8-tpm-key' | Select-Object -First 1\n"
        + "$k = [System.Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPrivateKey($c)\n"
        + "$s = $k.SignData([Text.Encoding]::UTF8.GetBytes('bg8-sealed'),"
        + " [Security.Cryptography.HashAlgorithmName]::SHA256, [Security.Cryptography.RSASignaturePadding]::Pkcs1)\n"
        + "$t = Get-Tpm\n"
        + "$sb = try { [string](Confirm-SecureBootUEFI) } catch { 'unsupported' }\n"
        + "'marker=' + (Get-Content C:\\bg8-marker.txt)\n"
        + "'provider=' + $k.Key.Provider.Provider\n"
        + "'signature=' + ([BitConverter]::ToString([Security.Cryptography.SHA256]::Create().ComputeHash($s))"
        + " -replace '-','')\n"
        + "'ek=' + (Get-TpmEndorsementKeyInfo -HashAlgorithm Sha256).PublicKeyHash\n"
        + "'tpm=' + $t.TpmPresent + ',' + $t.TpmReady + ',' + ($t.ManufacturerIdTxt -replace '[^!-~]', '')\n"
        + "'secureboot=' + $sb\n"
        + "'booted=' + (Get-CimInstance Win32_OperatingSystem).LastBootUpTime.ToString('o')";

    /** The kept machine changed: its marker gone, a file added, the key its TPM holds deleted. */
    private static final String WINDOWS_CHANGE = "Remove-Item C:\\bg8-marker.txt\n"
        + "Set-Content -Path C:\\bg8-added.txt -Value 'bg8-added'\n"
        // A certificate's -DeleteKey is the Cert: provider's dynamic parameter: it binds only with a path given, never
        // to an object piped in (Windows PowerShell 5.1, run 300).
        + "Get-ChildItem Cert:\\LocalMachine\\My | Where-Object Subject -eq 'CN=bg8-tpm-key'"
        + " | ForEach-Object { Remove-Item -Path $_.PSPath -DeleteKey }\n"
        + "'changed'";

    /** What {@link #WINDOWS_CHANGE} changes, as {@code NAME=VALUE} lines. */
    private static final String WINDOWS_CHANGED = "'marker=' + (Test-Path C:\\bg8-marker.txt)\n"
        + "'added=' + (Test-Path C:\\bg8-added.txt)\n"
        + "'keys=' + @(Get-ChildItem Cert:\\LocalMachine\\My | Where-Object Subject -eq 'CN=bg8-tpm-key').Count";

    /**
     * Who the guest is, as {@code NAME=VALUE} lines: the MAC address of its network adapter, its SMBIOS uuid and
     * Windows' machine GUID.
     */
    private static final String WINDOWS_IDENTITY = "'mac=' + (Get-CimInstance Win32_NetworkAdapterConfiguration"
        + " -Filter 'IPEnabled = True' | Select-Object -First 1).MACAddress\n"
        + "'smbios=' + (Get-CimInstance Win32_ComputerSystemProduct).UUID\n"
        + "'machineguid=' + (Get-ItemProperty HKLM:\\SOFTWARE\\Microsoft\\Cryptography).MachineGuid";

    /**
     * Phase 1a: a Windows machine with a TPM from the prepared template, holding a marker file and a key its TPM holds;
     * left running, its state file naming each thing as soon as it is established.
     *
     * AIDEV-NOTE: measured on Daystrom 2026-12-19: the template's 24 GiB image (7.9 GB written) asked 30.9 GB of the
     * pool's 20 GB while a restore counted the image's declared size; it now counts what the image writes (the
     * manifest's written bytes), so a refusal here is a failure. Secure Boot reads off there: no Microsoft-keys firmware.
     * The whole proof is longer than one run's wall (run 311: deploy and first boot 253 s, backup 212 s, restore and
     * boot about 200 s more), hence the phases, the deploy and the backup in two.
     */
    private void windowsMade(@NonNull Repo repo) throws Exception {
        LiveIncusHost remote = repo.remote();
        long began = repo.began();
        assertThat(remote.query("/1.0/images/aliases/" + WINDOWS_IMAGE)).as("setup: the prepared Windows image")
            .contains("target");
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "bg8-live-win-" + repo.tag());
        row.set(InstanceModel.KIND, "hohenheim:vm");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", WINDOWS_IMAGE, "image_origin",
            "prepared", "secure_boot", true, "guest_agent", false, "memory_limit_mb", 2048, "cpu_limit", 2.0,
            "tpm", true)));
        row.set(InstanceModel.HOST_ID, repo.incus().get(HostModel.ID));
        row.set(InstanceModel.BACKUP_TARGET_ID, repo.storageId());
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
        assertThat(repo.service().deploy(id).running()).as("setup: the machine runs").isTrue();
        long deployed = System.nanoTime();
        Row made = Objects.requireNonNull(Models.get(InstanceModel.class).findById(id));
        Map<String, Object> machine = new LinkedHashMap<>();
        machine.put("id", id);
        machine.put("handle", handle);
        machine.put("name", made.get(InstanceModel.NAME));
        machine.put("kind", made.get(InstanceModel.KIND));
        machine.put("settings", new LinkedHashMap<>(RawValues.map((Object) made.get(InstanceModel.SETTINGS))));
        machine.put("image_fingerprint", made.get(InstanceModel.IMAGE_FINGERPRINT));
        remember(Map.of(MACHINE, machine));
        String venv = venv(remote, repo.tag());
        String ip = windowsAnswering(remote, venv, handle, Duration.ofMinutes(6));
        System.out.println("BG8 LIVE WIN " + handle + " deployed in " + millisSince(began) + " ms, WinRM at " + ip
            + " answered " + millisSince(deployed) + " ms after it started; " + room(remote));
        assertThat(powershell(remote, venv, ip, WINDOWS_SEALED)).as("setup: marker and TPM key made")
            .isEqualTo("made");
        Map<String, String> source = windowsFacts(remote, venv, ip);
        String firmware = firmwareFile(remote, handle);
        Map<String, String> identity = identity(remote, venv, ip, handle);
        System.out.println("BG8 LIVE WIN source " + source + ", firmware variables " + firmware + ", identity "
            + identity);
        assertThat(List.of(source.get("marker"), source.get("provider"), source.get("tpm")))
            .as("setup: its marker, a key in its TPM, its TPM ready").containsExactly("bg8-kept",
                "Microsoft Platform Crypto Provider", "True,True,IBM");
        assertThat(identity).as("setup: who it is, every fact read").containsOnlyKeys("mac", "smbios", "machineguid",
            "hwaddr", "uuid").doesNotContainValue("");
        remember(Map.of(FACTS, source, FIRMWARE, firmware, IDENTITY, identity));
        System.out.println("BG8 COST aRunningWindowsMachineIsMade: " + millisSince(began) + " ms");
    }

    /** Phase 1b: the kept machine, running as phase 1a left it, sent while it runs; left running. */
    private void windowsSent(@NonNull Repo repo) throws Exception {
        Map<String, Object> world = Objects.requireNonNull(repo.run().world());
        LiveIncusHost remote = repo.remote();
        long began = repo.began();
        String venv = venv(remote, repo.tag());
        String handle = keptHandle(world);
        int id = keptMachine(repo, world, InstanceModel.STATUS_RUNNING);
        String ip = windowsAnswering(remote, venv, handle, Duration.ofMinutes(2));
        String booted = strings(world.get(FACTS)).get("booted");
        Map<String, String> source = windowsFacts(remote, venv, ip);
        assertThat(List.of(source.remove("booted"), source)).as("setup: as phase 1a left it, not booted since")
            .containsExactly(booted, keptFacts(world));

        // 1. Sent while it runs: complete, and Windows ran on through it without a boot.
        long sending = System.nanoTime();
        Row sent = BorgLiveMachine.row(repo.backups().backupNow(id));
        System.out.println("BG8 LIVE WIN STEP 1 (" + millisSince(began) + " ms): sent in " + millisSince(sending)
            + " ms, added " + added(sent) + " bytes; " + BorgLiveMachine.facts(sent) + "; " + room(remote));
        assertThat(List.of(String.valueOf((Object) sent.get(InstanceBackupModel.STATUS)), guestStatus(id),
                windowsFacts(remote, venv, ip).get("booted")))
            .as("step 1: complete, and the machine ran on through it").containsExactly("complete",
                InstanceModel.STATUS_RUNNING, booted);
        // Written as soon as it is complete: the later phases restore it.
        remember(Map.of(ARCHIVE, sent.get(InstanceBackupModel.REMOTE_KEY)));
        // 1a. Its manifest says what a sparse restore of its image writes, below its declared size; the restore's
        //     room is judged on that.
        BorgRestores.Opened opened = BorgRestores.open(sent);
        BackupManifest.GuestEntry held = Objects.requireNonNull(opened.manifest().guest());
        System.out.println("BG8 LIVE WIN STEP 1a: root.img declared " + held.rootBytes() + " bytes, writes "
            + held.written() + "; Borg lists " + opened.guestBytes() + " bytes under guest/; the restore needs "
            + RestoreCapacity.withHeadroom(opened.restoreBytes()) + " bytes where it needed "
            + RestoreCapacity.withHeadroom(opened.guestBytes()));
        assertThat(Objects.requireNonNull(held.written(), "the manifest's written bytes").get("root"))
            .as("step 1a: what its image writes, below its declared size").isPositive()
            .isLessThan(Objects.requireNonNull(held.rootBytes()));
        System.out.println("BG8 COST aRunningWindowsMachineIsSentAndKept: " + millisSince(began) + " ms");
    }

    /**
     * Phase 2: another Hohenheim, its repository attached, finds the kept archive by its first read and restores it as
     * a new machine, the kept one stopped (the test server holds one 2 GiB Windows guest at a time): it boots to
     * Windows holding its marker, its TPM's key signs as before, its endorsement key and firmware variables file are
     * the source's. The new machine goes with the run.
     */
    private void windowsAsNew(@NonNull Repo repo) throws Exception {
        Map<String, Object> world = Objects.requireNonNull(repo.run().world());
        LiveIncusHost remote = repo.remote();
        long began = repo.began();
        String venv = venv(remote, repo.tag());
        String handle = keptHandle(world);
        System.out.println("BG8 LIVE WIN AS NEW: the kept machine stopped -> " + stopKept(remote, handle) + "; "
            + room(remote));

        // 1. This Hohenheim never made the backup: its first read of the repository finds it, of no app here.
        Row found = foundArchive(repo, world);
        assertThat((Object) found.get(InstanceBackupModel.INSTANCE_ID)).as("step 1: found, of no app here").isNull();

        // 2. Restored as a NEW machine: it boots to Windows holding what the source held, its firmware variables file.
        long written = Long.parseLong(remote.hostCommand("sh", "-c", HostShell.quote("du -B1 /var/lib/incus/"
            + "virtual-machines/" + handle + "/root.img | cut -f1")).strip());
        assertThat(free(remote, PrivilegedHelper.INCUS_POOLS + "/default"))
            .as("setup: the pool holds the copy and keeps 3 GB free").isGreaterThan(written + 3_000_000_000L);
        long restoring = System.nanoTime();
        InstanceBackups.Restored restored = repo.backups().restoreToNew(found.get(InstanceBackupModel.ID),
            "bg8-live-win-" + repo.tag() + "-new", repo.incus().get(HostModel.ID));
        long restoredMs = millisSince(restoring);
        int copy = restored.instanceId();
        repo.made().add(copy);
        String copyHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, copy);
        // A found archive cannot say which databases its app used: the new machine waits stopped for a person's
        // deploy (RestoreWaits, RB2), which this step gives it.
        System.out.println("BG8 LIVE WIN AS NEW: restored in " + restoredMs + " ms, waiting "
            + remote.hostCommand("incus", "list", copyHandle, "-c", "ns", "-f", "csv").strip());
        assertThat(repo.service().deploy(copy, DeployTrigger.MANUAL).running())
            .as("step 2: the waiting copy deployed by a person, running").isTrue();
        String copyIp = windowsAnswering(remote, venv, copyHandle, Duration.ofMinutes(4));
        long answeredMs = millisSince(restoring);
        Map<String, String> back = windowsFacts(remote, venv, copyIp);
        String copyFirmware = firmwareFile(remote, copyHandle);
        System.out.println("BG8 LIVE WIN AS NEW STEP 2 (" + millisSince(began) + " ms): restored in " + restoredMs
            + " ms (" + written + " bytes written in the source's image), WinRM answered " + answeredMs + " ms after"
            + " the restore began; " + back + ", firmware variables " + copyFirmware + "; not restored "
            + restored.notRestored() + "; " + room(remote));
        back.remove("booted");
        assertThat(List.of(guestStatus(copy), back, copyFirmware))
            .as("step 2: THE ASSERTION, it boots holding its marker, its TPM's key and endorsement key, its"
                + " firmware variables file").containsExactly(InstanceModel.STATUS_RUNNING, keptFacts(world),
                String.valueOf(world.get(FIRMWARE)));
        System.out.println("BG8 COST aKeptWindowsBackupComesBackAsNewOnAnotherHohenheim: " + millisSince(began)
            + " ms");
    }

    /**
     * Phase 3: the kept machine's own Hohenheim stops it, it gets a snapshot, and it starts again holding what it held
     * (a stop and start keeps its TPM's key and firmware variables); then its marker is removed, a file added and its
     * TPM's key deleted.
     */
    private void windowsChanged(@NonNull Repo repo) throws Exception {
        Map<String, Object> world = Objects.requireNonNull(repo.run().world());
        LiveIncusHost remote = repo.remote();
        long began = repo.began();
        String venv = venv(remote, repo.tag());
        String handle = keptHandle(world);
        assertThat(stopKept(remote, handle)).as("setup: the kept machine stopped").contains(",STOPPED");
        // Stopped, it gets a snapshot of its own (made once, a phase run again finds it): an in-place restore keeps it.
        remote.hostCommand("sh", "-c", HostShell.quote("incus query /1.0/instances/" + handle + "/snapshots/"
            + KEPT_SNAPSHOT + " >/dev/null 2>&1 || incus snapshot create " + handle + " " + KEPT_SNAPSHOT));
        String snapshots = snapshots(remote, handle);
        assertThat(snapshots).as("setup: its snapshot").contains("/snapshots/" + KEPT_SNAPSHOT);
        remember(Map.of(SNAPSHOTS, snapshots));
        int id = keptMachine(repo, world, InstanceModel.STATUS_STOPPED);

        // 1. Started again: Windows holding its marker, its TPM's key and endorsement key, its firmware variables file.
        long starting = System.nanoTime();
        repo.service().start(id, DeployTrigger.SYSTEM);
        String ip = windowsAnswering(remote, venv, handle, Duration.ofMinutes(4));
        Map<String, String> facts = windowsFacts(remote, venv, ip);
        System.out.println("BG8 LIVE WIN CHANGED STEP 1 (" + millisSince(began) + " ms): WinRM answered "
            + millisSince(starting) + " ms after the start; " + facts);
        facts.remove("booted");
        assertThat(List.of(guestStatus(id), facts, firmwareFile(remote, handle)))
            .as("step 1: started again, it holds what it held").containsExactly(InstanceModel.STATUS_RUNNING,
                keptFacts(world), String.valueOf(world.get(FIRMWARE)));

        // 2. Changed: its marker gone, a file added, its TPM's key deleted.
        assertThat(powershell(remote, venv, ip, WINDOWS_CHANGE)).as("step 2: changed").isEqualTo("changed");
        assertThat(facts(remote, venv, ip, WINDOWS_CHANGED)).as("step 2: what the change left")
            .isEqualTo(Map.of("marker", "False", "added", "True", "keys", "0"));
        remember(Map.of(CHANGED, true));
        System.out.println("BG8 COST theKeptWindowsMachineStartsAgainAndIsChanged: " + millisSince(began) + " ms");
    }

    /**
     * Phase 4: the changed machine's own Hohenheim finds its archive as its app's and restores it IN PLACE: it boots
     * to Windows with its marker back, the added file gone, its TPM's deleted key back and signing as before, its
     * endorsement key and firmware variables file the same, the same MAC address, SMBIOS uuid and machine GUID, its
     * snapshot kept, no stand-in left. The machine goes with the run, the whole world with it.
     */
    private void windowsInPlace(@NonNull Repo repo) throws Exception {
        Map<String, Object> world = Objects.requireNonNull(repo.run().world());
        LiveIncusHost remote = repo.remote();
        long began = repo.began();
        String venv = venv(remote, repo.tag());
        String handle = keptHandle(world);
        int id = keptMachine(repo, world, InstanceModel.STATUS_RUNNING);
        repo.made().add(id);
        String ip = windowsAnswering(remote, venv, handle, Duration.ofMinutes(2));
        assertThat(facts(remote, venv, ip, WINDOWS_CHANGED)).as("setup: as phase 3 changed it")
            .isEqualTo(Map.of("marker", "False", "added", "True", "keys", "0"));

        // 1. Its own archive: this Hohenheim's read of the repository finds it as its app's.
        Row found = foundArchive(repo, world);
        assertThat((Object) found.get(InstanceBackupModel.INSTANCE_ID)).as("step 1: found as the kept machine's")
            .isEqualTo(id);

        // 2. Restored IN PLACE: what it held at the backup, its TPM's key back, its firmware variables file the same,
        //    who it is the same, its snapshot kept; how long it took and how long the machine stood still.
        System.out.println("BG8 LIVE WIN IN PLACE: before the restore " + room(remote));
        String marker = "/tmp/bg8-watch-win-" + repo.tag();
        Racers.Running<String> watch = BorgLiveMachine.background(APP.database(), "the Windows machine watched",
            () -> remote.hostCommand(900, "sh", "-c", HostShell.quote("while [ ! -e " + marker + " ]; do"
                + " echo \"$(date +%s%3N) $(incus list " + handle + " -c s -f csv)\"; sleep 0.2; done; rm -f "
                + marker)));
        long restoring = System.nanoTime();
        InstanceBackups.InPlace inPlace;
        long restoredMs;
        String back;
        long answeredMs;
        try {
            inPlace = repo.backups().restoreInPlace(found.get(InstanceBackupModel.ID), () -> { });
            restoredMs = millisSince(restoring);
            back = windowsAnswering(remote, venv, handle, Duration.ofMinutes(4));
            answeredMs = millisSince(restoring);
        } finally {
            remote.hostCommand("touch", marker);
        }
        String watched = Objects.requireNonNull(watch.await(Duration.ofMinutes(1)).value(), "the machine's watch");
        Row before = BorgLiveMachine.row(inPlace.before());
        Map<String, String> facts = windowsFacts(remote, venv, back);
        Map<String, String> changes = facts(remote, venv, back, WINDOWS_CHANGED);
        Map<String, String> identity = identity(remote, venv, back, handle);
        String snapshots = snapshots(remote, handle);
        String firmware = firmwareFile(remote, handle);
        System.out.println("BG8 LIVE WIN IN PLACE STEP 2 (" + millisSince(began) + " ms): restored in " + restoredMs
            + " ms (" + inPlace + "), WinRM answered " + answeredMs + " ms after the restore began at "
            + Now.instant() + ", the machine stood still " + stoodStill(watched) + "; the backup taken first "
            + BorgLiveMachine.facts(before) + " started " + before.get(InstanceBackupModel.STARTED_AT) + " finished "
            + before.get(InstanceBackupModel.FINISHED_AT) + "; " + facts + ", " + changes + ", firmware variables "
            + firmware + ", identity " + identity + " (was " + world.get(IDENTITY) + "), snapshots " + snapshots
            + "; " + room(remote));
        facts.remove("booted");
        assertThat(List.of(guestStatus(id), facts, changes, firmware, identity, snapshots, standInLeft(remote, handle)))
            .as("step 2: THE ASSERTION, in place it boots as backed up: its marker, no added file, its TPM's key"
                + " back and its endorsement key, its firmware variables file, who it is, its snapshot, no stand-in")
            .containsExactly(InstanceModel.STATUS_RUNNING, keptFacts(world), Map.of("marker", "True", "added",
                "False", "keys", "1"), String.valueOf(world.get(FIRMWARE)), strings(world.get(IDENTITY)),
                String.valueOf(world.get(SNAPSHOTS)), List.of());
        System.out.println("BG8 COST theKeptWindowsMachineComesBackInPlace: " + millisSince(began) + " ms");
    }

    /**
     * The kept machine's record again, as its Hohenheim's database held it (each run's database is its own): its
     * name, kind, settings and image on this run's records of its server and storage.
     *
     * AIDEV-NOTE: every run's database is migrated and seeded alike, so the first app saved gets the id phase 1's got:
     * the handle naming the kept guest and the code its archive's name carries. Asserted, not assumed.
     */
    private static int keptMachine(@NonNull Repo repo, @NonNull Map<String, Object> world, @NonNull String status) {
        Map<String, Object> kept = RawValues.map(world.get(MACHINE));
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, String.valueOf(kept.get("name")));
        row.set(InstanceModel.KIND, String.valueOf(kept.get("kind")));
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(RawValues.map(kept.get("settings"))));
        row.set(InstanceModel.HOST_ID, repo.incus().get(HostModel.ID));
        row.set(InstanceModel.BACKUP_TARGET_ID, repo.storageId());
        row.set(InstanceModel.STATUS, status);
        if (kept.get("image_fingerprint") instanceof String fingerprint) {
            row.set(InstanceModel.IMAGE_FINGERPRINT, fingerprint);
        }
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        assertThat(ControllerScope.handle(ControllerScope.KIND_INSTANCE, id))
            .as("setup: the kept machine's record under the handle it had").isEqualTo(keptHandle(world));
        return id;
    }

    /** @return the kept archive's row, as this run's read of its repository finds it */
    private static @NonNull Row foundArchive(@NonNull Repo repo, @NonNull Map<String, Object> world)
            throws IOException {
        BorgBackups.read(Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
            .where(BackupTargetModel.ID.eq(repo.storageId())).first()));
        Row found = Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.REMOTE_KEY.eq(
            String.valueOf(world.get(ARCHIVE)))).first();
        assertThat(found).as("the kept archive, found by the read of its repository").isNotNull();
        return Objects.requireNonNull(found);
    }

    /** @return the kept machine's guest */
    private static @NonNull String keptHandle(@NonNull Map<String, Object> world) {
        return String.valueOf(RawValues.map(world.get(MACHINE)).get("handle"));
    }

    /** @return what the kept machine held at its backup, its boot time left out */
    private static @NonNull Map<String, String> keptFacts(@NonNull Map<String, Object> world) {
        Map<String, String> facts = strings(world.get(FACTS));
        facts.remove("booted");
        return facts;
    }

    /** @return a map the state file holds, its values as text */
    private static @NonNull Map<String, String> strings(@Nullable Object held) {
        Map<String, String> strings = new LinkedHashMap<>();
        RawValues.map(held).forEach((name, value) -> strings.put(name, String.valueOf(value)));
        return strings;
    }

    /** @return the kept world's state, holding {@code member}; fails naming the phase to run first when it does not */
    private static @NonNull Map<String, Object> world(@NonNull String member, @NonNull String phase)
            throws IOException {
        Map<String, Object> world = Files.exists(WORLD) ? readWorld() : Map.of();
        assertThat(world).as("setup: a kept Windows world holding its " + member + " (" + WORLD.toAbsolutePath()
            + "); run " + phase + " first").containsKey(member);
        return world;
    }

    private static @NonNull Map<String, Object> readWorld() throws IOException {
        return new LinkedHashMap<>(RawValues.map(new Dry().parse(Files.readString(WORLD))));
    }

    /** Adds members to the kept world's state file, made when absent. */
    private static void remember(@NonNull Map<String, Object> members) throws IOException {
        Map<String, Object> world = Files.exists(WORLD) ? readWorld() : new LinkedHashMap<>();
        world.putAll(members);
        Files.createDirectories(WORLD.toAbsolutePath().getParent());
        Files.writeString(WORLD, new Dry().stringify(world));
    }

    /** @return the folder of the WinRM client a world with this tag uses on the test server */
    private static @NonNull String venvOf(@NonNull String tag) {
        return "/var/tmp/bg8-winrm-" + tag;
    }

    /** @return the WinRM client's folder on the test server, made there when it is not yet whole */
    private static @NonNull String venv(@NonNull LiveIncusHost remote, @NonNull String tag) throws IOException {
        String venv = venvOf(tag);
        remote.hostCommand(300, "sh", "-c", HostShell.quote("test -e " + venv + "/bg8-ready || { python3 -m venv "
            + venv + " && " + venv + "/bin/pip install -q pywinrm && touch " + venv + "/bg8-ready; }"));
        return venv;
    }

    /** @return the Windows guest's address once its WinRM runs a script */
    private static @NonNull String windowsAnswering(@NonNull LiveIncusHost remote, @NonNull String venv,
                                                    @NonNull String handle, @NonNull Duration within) {
        AtomicReference<String> answering = new AtomicReference<>();
        Poll.until("the Windows guest " + handle + " answers WinRM", within, () -> {
            try {
                Matcher address = Pattern.compile("([0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+)").matcher(remote.hostCommand(
                    "incus", "list", handle, "-c", "4", "-f", "csv"));
                if (address.find() && powershell(remote, venv, address.group(1), "'ready'").equals("ready")) {
                    answering.set(address.group(1));
                }
            } catch (IOException | RuntimeException notYet) {
                // no address, no WinRM or no logon yet
            }
            return answering.get() != null;
        });
        return answering.get();
    }

    /** @return what a PowerShell script run in the guest over WinRM printed; a failed script throws */
    private static @NonNull String powershell(@NonNull LiveIncusHost remote, @NonNull String venv, @NonNull String ip,
                                             @NonNull String script) throws IOException {
        String encoded = Base64.getEncoder().encodeToString(("$ErrorActionPreference = 'Stop'\n"
            + "$ProgressPreference = 'SilentlyContinue'\n" + script).getBytes(StandardCharsets.UTF_8));
        return remote.hostCommand(120, "sh", "-c", HostShell.quote("printf %s " + encoded + " | base64 -d | " + venv
            + "/bin/python -c " + HostShell.quote(WINRM_CLIENT) + " " + ip + " " + HostShell.quote(WINDOWS_PASSWORD)));
    }

    /** @return {@link #WINDOWS_FACTS} as read in the guest, by name */
    private static @NonNull Map<String, String> windowsFacts(@NonNull LiveIncusHost remote, @NonNull String venv,
                                                             @NonNull String ip) throws IOException {
        return facts(remote, venv, ip, WINDOWS_FACTS);
    }

    /** @return the {@code NAME=VALUE} lines a script printed in the guest, by name */
    private static @NonNull Map<String, String> facts(@NonNull LiveIncusHost remote, @NonNull String venv,
                                                      @NonNull String ip, @NonNull String script) throws IOException {
        Map<String, String> facts = new LinkedHashMap<>();
        for (String line : powershell(remote, venv, ip, script).lines().toList()) {
            int at = line.indexOf('=');
            if (at > 0) {
                facts.put(line.substring(0, at), line.substring(at + 1).strip());
            }
        }
        return facts;
    }

    /** @return the machine's firmware variables file as {@code NAME SIZE}: the file its qemu.nvram names */
    private static @NonNull String firmwareFile(@NonNull LiveIncusHost remote, @NonNull String handle)
            throws IOException {
        return remote.hostCommand("sh", "-c", HostShell.quote("cd /var/lib/incus/virtual-machines/" + handle
            + " && stat -c '%n %s' \"$(readlink qemu.nvram)\""));
    }

    /** @return the bytes free in the test server's file system holding the path */
    private static long free(@NonNull LiveIncusHost remote, @NonNull String path) throws IOException {
        List<String> lines = remote.hostCommand("df", "-B1", "--output=avail", path).lines().toList();
        return Long.parseLong(lines.get(lines.size() - 1).strip());
    }

    /** @return the room left on the test server's pool and root disk */
    private static @NonNull String room(@NonNull LiveIncusHost remote) throws IOException {
        return "pool free " + free(remote, PrivilegedHelper.INCUS_POOLS + "/default") + " bytes, root free "
            + free(remote, "/") + " bytes";
    }

    /** @return this controller's own address as the test server reaches it: the source of its route there */
    private static @NonNull String addressTowards(@NonNull String machine) throws IOException {
        try (DatagramSocket probe = new DatagramSocket()) {
            probe.connect(InetAddress.getByName(machine), 22);
            return probe.getLocalAddress().getHostAddress();
        }
    }

    /** @return every instance and storage volume of the test server named for the guest's stand-in */
    private static @NonNull List<String> standInLeft(@NonNull LiveIncusHost remote, @NonNull String handle)
            throws IOException {
        String standIn = handle + NativeSnapshotSupport.STAND_IN_SUFFIX;
        return remote.hostCommand("sh", "-c", HostShell.quote("incus list -c n -f csv; incus storage volume list"
            + " default -f csv -c n")).lines().filter(line -> line.contains(standIn)).toList();
    }

    /** @return whether the machine's guest agent runs a command */
    private static boolean answers(@NonNull LiveIncusHost remote, @NonNull String handle) {
        try {
            remote.exec(handle, "true");
            return true;
        } catch (IOException | RuntimeException notYet) {
            return false;
        }
    }

    /** @return a custom volume's snapshots as its daemon lists them */
    private static @NonNull String volumeSnapshots(@NonNull LiveIncusHost remote, @NonNull String volume)
            throws IOException {
        return remote.hostCommand("incus", "query", "/1.0/storage-pools/default/volumes/custom/" + volume
            + "/snapshots");
    }

    /** @return the helper sending the guest's backup now, null before one was named */
    private static @Nullable String sendingHelper(int guest) {
        Row sending = Models.get(InstanceBackupModel.class).find().noCache()
            .where(InstanceBackupModel.INSTANCE_ID.eq(guest))
            .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_UPLOADING)).first();
        Object helper = sending == null ? null : RawValues.map(RawValues.map(sending.get(
            InstanceBackupModel.SUMMARY)).get(InstanceBackupModel.SUMMARY_RUN)).get("helper");
        return helper instanceof String handle ? handle : null;
    }

    /** @return the helper filling a guest on that Docker now, made or running, null for none or an unread list */
    private static @Nullable String fillingHelper(@NonNull DockerClient docker) {
        try {
            for (Object entry : docker.listContainers(true)) {
                if (entry instanceof Map<?, ?> summary && summary.get("Labels") instanceof Map<?, ?> labels
                        && labels.get(ContainerHardening.FILLS_GUEST) != null && summary.get("Id") instanceof String id) {
                    return id;
                }
            }
        } catch (IOException unread) {
            return null;
        }
        return null;
    }

    /** @return the guest's status as stored now */
    private static @NonNull String guestStatus(int guest) {
        return Objects.requireNonNull(Models.get(InstanceModel.class).find().noCache()
            .where(InstanceModel.ID.eq(guest)).first()).get(InstanceModel.STATUS);
    }

    /**
     * @return every time the guest was not RUNNING in a watch's lines ({@code MILLIS STATUS}), from the first sample
     *         not running to the next running one, and their sum
     */
    private static @NonNull String stoodStill(@NonNull String watched) {
        List<Long> each = new ArrayList<>();
        Long still = null;
        for (String line : watched.split("\n")) {
            String[] parts = line.strip().split(" ", 2);
            if (parts.length != 2 || !parts[0].matches("[0-9]+")) {
                continue;
            }
            long at = Long.parseLong(parts[0]);
            boolean running = "RUNNING".equals(parts[1].strip());
            if (still == null && !running) {
                still = at;
            } else if (still != null && running) {
                each.add(at - still);
                still = null;
            }
        }
        return each + " ms, " + each.stream().mapToLong(Long::longValue).sum() + " ms in all"
            + (still != null ? ", and not running at the end" : "");
    }

    /** Removes the Borg cache volumes named with a prefix on one server's Docker (BorgHelper's caches). */
    private static void removeCaches(@NonNull DockerClient docker, @NonNull String prefix) {
        try {
            for (Object volume : docker.listVolumes()) {
                if (volume instanceof Map<?, ?> listed && listed.get("Name") instanceof String name
                        && name.startsWith(prefix)) {
                    docker.removeVolume(name, false);
                    System.out.println("=== cleanup: Borg's cache " + name + " removed");
                }
            }
        } catch (IOException left) {
            System.out.println("=== cleanup: Borg's caches " + prefix + "* -> " + left.getMessage());
        }
    }

    /** @return whether the container runs now; made and not started yet, ended or absent are no */
    private static boolean started(@NonNull DockerClient docker, @NonNull String name) {
        try {
            return docker.inspectContainer(name).get("State") instanceof Map<?, ?> state
                && "running".equals(String.valueOf(state.get("Status")));
        } catch (IOException unread) {
            return false;
        }
    }

    /** @return the guest's newest backup row */
    private static @NonNull Row latest(int guest) {
        List<Row> rows = Models.get(InstanceBackupModel.class).find().noCache()
            .where(InstanceBackupModel.INSTANCE_ID.eq(guest)).all();
        return rows.stream().max((one, other) -> Integer.compare(one.get(InstanceBackupModel.ID),
            other.get(InstanceBackupModel.ID))).orElseThrow();
    }

    /** @return the bytes a backup added to the repository, as its row says */
    private static long added(@NonNull Row backup) {
        Object added = RawValues.map(backup.get(InstanceBackupModel.SUMMARY)).get(
            InstanceBackupModel.SUMMARY_ADDED_BYTES);
        assertThat(added).as("what " + backup.get(InstanceBackupModel.REMOTE_KEY) + " added").isInstanceOf(
            Number.class);
        return ((Number) added).longValue();
    }

    /** @return the guest's snapshots as its daemon lists them */
    private static @NonNull String snapshots(@NonNull LiveIncusHost remote, @NonNull String handle)
            throws IOException {
        return remote.hostCommand("incus", "query", "/1.0/instances/" + handle + "/snapshots");
    }

    /**
     * @return who the Windows guest is: {@link #WINDOWS_IDENTITY} as read in it, and the MAC address and uuid its
     *         daemon gives it
     *
     * AIDEV-NOTE: the MAC address is read where the product keeps it (IncusDefinitions.heldMacAddress): pinned on the
     * eth0 device, else the daemon's minted volatile key. An in-place restore pins it and leaves the volatile key
     * empty (run 315: hwaddr blank, Windows still saw the same address).
     */
    private static @NonNull Map<String, String> identity(@NonNull LiveIncusHost remote, @NonNull String venv,
                                                         @NonNull String ip, @NonNull String handle)
            throws IOException {
        Map<String, String> identity = facts(remote, venv, ip, WINDOWS_IDENTITY);
        identity.put("hwaddr", remote.hostCommand("sh", "-c", HostShell.quote("incus config device get " + handle
            + " eth0 hwaddr 2>/dev/null | grep . || incus config get " + handle + " volatile.eth0.hwaddr"))
            .strip().toLowerCase(Locale.ROOT));
        identity.put("uuid", remote.hostCommand("incus", "config", "get", handle, "volatile.uuid").strip());
        return identity;
    }

    /** @return the kept machine's guest stopped, as its daemon lists it after ({@code NAME,STATUS}) */
    private static @NonNull String stopKept(@NonNull LiveIncusHost remote, @NonNull String handle) throws IOException {
        return remote.hostCommand(180, "sh", "-c", HostShell.quote("incus stop --timeout 90 " + handle
            + " 2>&1 || incus stop --force " + handle + " 2>&1 || true; incus list " + handle + " -c ns -f csv"));
    }

    /**
     * @return what a plain Borg ran on the repository's server's own folder printed, {@code $2} and on the values
     *         given
     */
    private static @NonNull String borg(@NonNull BorgServer repositories, @NonNull String passphrase,
                                        @NonNull String arguments, @NonNull String... values) throws IOException {
        List<String> command = new ArrayList<>(List.of("sh", "-c", "set -e; export HOME=/tmp/bg8-home"
            + " BORG_BASE_DIR=/tmp/bg8-home BORG_PASSPHRASE=\"$1\"; mkdir -p /tmp/bg8-home; /usr/local/bin/borg "
            + arguments, "plain", passphrase));
        command.addAll(List.of(values));
        return repositories.exec(command.toArray(String[]::new)).strip();
    }
}
