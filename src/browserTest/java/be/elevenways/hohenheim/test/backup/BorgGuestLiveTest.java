package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static org.assertj.core.api.Assertions.assertThat;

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
 * machine: it boots to Windows with its marker file, a key its TPM holds and its firmware variables file.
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

    @Test
    void aContainerIsSentWholeThenOnlyItsChangeAndAKilledRunLeavesNoSnapshot() throws Exception {
        live(this::containerSteps);
    }

    @Test
    void aRunningMachineIsSentAsAPowerCutThenOnlyTheBlocksItWrote() throws Exception {
        live(this::machineSteps);
    }

    @Test
    void aRunningWindowsMachineComesBackAsNewWithItsTpmKey() throws Exception {
        live(this::windowsSteps, true);
    }

    /** One live run, its repository on the test server. */
    private void live(@NonNull Steps steps) throws Exception {
        live(steps, false);
    }

    /**
     * One live run: both records enrolled on the test server, a repository attached, the steps, all removed.
     *
     * @param here whether the repository's server runs on this controller's Docker (a Windows disk's archive does not
     *             fit the test server's root disk), else on the test server's
     */
    private void live(@NonNull Steps steps, boolean here) throws Exception {
        LiveIncusHost remote = LiveIncusHost.requirePrimary();
        long began = System.nanoTime();
        String tag = McpCalls.letters();
        AtomicReference<String> fingerprint = new AtomicReference<>();
        try {
            BorgLiveMachine.inDatabase(APP.database(), () -> {
                fingerprint.set(remote.enrollThroughProduct(INCUS_HOST, "hohenheim-bg8-live"));
                remote.enrollDockerThroughProduct(DOCKER_HOST);
                onRepository(remote, tag, began, steps, here);
            });
        } finally {
            System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
            try {
                System.out.println("=== cleanup: Borg's image -> " + remote.hostCommand("sh", "-c",
                    HostShell.quote("docker image rm " + BorgImage.reference() + " 2>&1 || true")));
            } catch (IOException left) {
                System.out.println("=== cleanup: Borg's image -> " + left.getMessage());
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
                        @NonNull InstanceBackups backups, @NonNull List<Integer> made) {
    }

    private void onRepository(@NonNull LiveIncusHost remote, @NonNull String tag, long began, @NonNull Steps steps,
                              boolean here)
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
            repositories = here
                ? BorgServer.start(new HostService().clientFor(HostModel.LOCAL_HOST_NAME), HostModel.LOCAL_HOST_NAME,
                    "bg8-sshd-" + tag, addressTowards(machine))
                : BorgServer.start(docker, DOCKER_HOST, "bg8-sshd-" + tag, machine);
            String path = BorgServer.ALLOWED + "/bg8-" + tag;
            String passphrase = "bg8-live-" + tag;
            borg(repositories, passphrase, "init --encryption repokey \"$2\"", path);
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
                backups, made);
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
            if (storage != null) {
                Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(storageName)).delete();
            }
            // The repository's cache its helpers kept, on the test server's Docker and on this controller's.
            removeCaches(docker, dockerServer.get(HostModel.ID));
            removeCaches(new HostService().clientFor(HostModel.LOCAL_HOST_NAME), HostModel.localHostId());
            try {
                if (repositories != null) {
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
        remote.exec(handle, "echo three > /root/one.txt && sync");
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
                remote.hostCommand("incus", "list", handle + "-", "-c", "n", "-f", "csv")))
            .as("step 5: THE ASSERTION, the file as backed up, the same MAC, running, no stand-in")
            .containsExactly("two", mac, InstanceModel.STATUS_RUNNING, "");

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

    /**
     * A Windows machine with a TPM, sent while it runs and restored as a new machine with its source stopped (the
     * test server holds one 2 GiB Windows guest at a time): it boots to Windows holding its file, its TPM's key that
     * signs as before and its endorsement key, and its firmware variables file as the source's.
     *
     * AIDEV-NOTE: measured on Daystrom 2026-12-19: the template's 24 GiB image (7.9 GB written) asked 30.9 GB of the
     * pool's 20 GB while a restore counted the image's declared size; it now counts what the image writes (the
     * manifest's written bytes), so a refusal here is a failure. Secure Boot reads off there: no Microsoft-keys firmware.
     */
    private void windowsSteps(@NonNull Repo repo) throws Exception {
        LiveIncusHost remote = repo.remote();
        long began = repo.began();
        InstanceService service = repo.service();
        InstanceBackups backups = repo.backups();
        assertThat(remote.query("/1.0/images/aliases/" + WINDOWS_IMAGE)).as("setup: the prepared Windows image")
            .contains("target");
        String venv = "/var/tmp/bg8-winrm-" + repo.tag();
        try {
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
            repo.made().add(id);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            assertThat(service.deploy(id).running()).as("setup: the machine runs").isTrue();
            long deployed = System.nanoTime();
            remote.hostCommand(300, "sh", "-c", HostShell.quote("python3 -m venv " + venv + " && " + venv
                + "/bin/pip install -q pywinrm"));
            String ip = windowsAnswering(remote, venv, handle, Duration.ofMinutes(6));
            System.out.println("BG8 LIVE WIN " + handle + " deployed in " + millisSince(began) + " ms, WinRM at " + ip
                + " answered " + millisSince(deployed) + " ms after it started; " + room(remote));
            assertThat(powershell(remote, venv, ip, WINDOWS_SEALED)).as("setup: marker and TPM key made")
                .isEqualTo("made");
            Map<String, String> source = windowsFacts(remote, venv, ip);
            String firmware = firmwareFile(remote, handle);
            System.out.println("BG8 LIVE WIN source " + source + ", firmware variables " + firmware);
            assertThat(List.of(source.get("marker"), source.get("provider"), source.get("tpm")))
                .as("setup: its marker, a key in its TPM, its TPM ready").containsExactly("bg8-kept",
                    "Microsoft Platform Crypto Provider", "True,True,IBM");

            // 1. Sent while it runs: complete, and Windows ran on through it without a boot.
            long sending = System.nanoTime();
            Row sent = BorgLiveMachine.row(backups.backupNow(id));
            System.out.println("BG8 LIVE WIN STEP 1 (" + millisSince(began) + " ms): sent in " + millisSince(sending)
                + " ms, added " + added(sent) + " bytes; " + BorgLiveMachine.facts(sent) + "; " + room(remote));
            assertThat(List.of(String.valueOf((Object) sent.get(InstanceBackupModel.STATUS)), guestStatus(id),
                    windowsFacts(remote, venv, ip).get("booted")))
                .as("step 1: complete, and the machine ran on through it").containsExactly("complete",
                    InstanceModel.STATUS_RUNNING, source.get("booted"));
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

            // 2. The source stopped, the backup restored as a NEW machine: it boots to Windows holding its marker, its
            //    TPM's key signs as before and its endorsement key is the source's; the same firmware variables file.
            long written = Long.parseLong(remote.hostCommand("sh", "-c", HostShell.quote("du -B1 /var/lib/incus/"
                + "virtual-machines/" + handle + "/root.img | cut -f1")));
            assertThat(free(remote, PrivilegedHelper.INCUS_POOLS + "/default"))
                .as("setup: the pool holds the copy and keeps 3 GB free").isGreaterThan(written + 3_000_000_000L);
            long stopping = System.nanoTime();
            service.stop(id);
            long restoring = System.nanoTime();
            InstanceBackups.Restored restored = backups.restoreToNew(sent.get(InstanceBackupModel.ID),
                "bg8-live-win-" + repo.tag() + "-new", repo.incus().get(HostModel.ID));
            long restoredMs = millisSince(restoring);
            int copy = restored.instanceId();
            repo.made().add(copy);
            String copyHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, copy);
            String copyIp = windowsAnswering(remote, venv, copyHandle, Duration.ofMinutes(4));
            Map<String, String> back = windowsFacts(remote, venv, copyIp);
            System.out.println("BG8 LIVE WIN STEP 2 (" + millisSince(began) + " ms): source stopped in "
                + (restoring - stopping) / 1_000_000 + " ms, restored as new in " + restoredMs + " ms (" + written
                + " bytes written in the source's image), WinRM answered " + millisSince(restoring) + " ms after the"
                + " restore began; " + back + ", firmware variables " + firmwareFile(remote, copyHandle)
                + "; not restored " + restored.notRestored() + "; " + room(remote));
            Map<String, String> expected = new LinkedHashMap<>(source);
            expected.remove("booted");
            back.remove("booted");
            assertThat(List.of(guestStatus(copy), back, firmwareFile(remote, copyHandle)))
                .as("step 2: THE ASSERTION, it boots holding its marker, its TPM's key and endorsement key, its"
                    + " firmware variables file").containsExactly(InstanceModel.STATUS_RUNNING, expected, firmware);
            System.out.println("BG8 COST aRunningWindowsMachineComesBackAsNewWithItsTpmKey: " + millisSince(began)
                + " ms");
        } finally {
            try {
                remote.hostCommand("rm", "-rf", venv);
            } catch (IOException left) {
                System.out.println("=== cleanup: " + venv + " -> " + left.getMessage());
            }
        }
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
        Map<String, String> facts = new LinkedHashMap<>();
        for (String line : powershell(remote, venv, ip, WINDOWS_FACTS).lines().toList()) {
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

    /** Removes the Borg cache volumes this controller's helpers kept on one server's Docker (BorgHelper's caches). */
    private static void removeCaches(@NonNull DockerClient docker, int serverId) {
        String prefix = ControllerScope.scoped("borg-cache-" + serverId + "-");
        try {
            for (Object volume : docker.listVolumes()) {
                if (volume instanceof Map<?, ?> listed && listed.get("Name") instanceof String name
                        && name.startsWith(prefix)) {
                    docker.removeVolume(name, false);
                    System.out.println("=== cleanup: Borg's cache " + name + " removed");
                }
            }
        } catch (IOException left) {
            System.out.println("=== cleanup: Borg's caches on server " + serverId + " -> " + left.getMessage());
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
