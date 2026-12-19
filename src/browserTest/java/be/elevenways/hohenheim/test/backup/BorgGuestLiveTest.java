package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.borg.BorgKeys;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.IncusStores;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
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
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A system container held whole and sent to a Borg repository on real kernel code (design BG8 wave 1, its container
 * half): a small Debian container on the test server's btrfs pool, its helper on the Docker record of the same
 * machine and the repository's server beside it there; a helper killed half way leaves no {@code borg-bk} snapshot, a
 * backup then holds the guest's own files, and the next one after one changed file adds only that change; restored
 * as a new guest, then in place (wave 2b) with its MAC kept, and a fill killed half way leaves it running as it was.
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
        LiveIncusHost remote = LiveIncusHost.requirePrimary();
        long began = System.nanoTime();
        String tag = McpCalls.letters();
        AtomicReference<String> fingerprint = new AtomicReference<>();
        try {
            BorgLiveMachine.inDatabase(APP.database(), () -> {
                fingerprint.set(remote.enrollThroughProduct(INCUS_HOST, "hohenheim-bg8-live"));
                remote.enrollDockerThroughProduct(DOCKER_HOST);
                steps(remote, tag, began);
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

    private void steps(@NonNull LiveIncusHost remote, @NonNull String tag, long began) throws Exception {
        Row incus = Objects.requireNonNull(Models.get(HostModel.class).findByName(INCUS_HOST));
        Row dockerServer = Objects.requireNonNull(Models.get(HostModel.class).findByName(DOCKER_HOST));
        assertThat(ServerMachines.sameMachine(incus, dockerServer)).as("setup: one machine, two records").isTrue();
        DockerClient docker = new HostService().clientFor(DOCKER_HOST);
        String machine = remote.trustTarget().substring(remote.trustTarget().indexOf('@') + 1);
        InstanceService service = new InstanceService();
        InstanceBackups backups = new InstanceBackups();
        BorgServer repositories = null;
        String storageName = "bg8 live " + tag;
        Integer guest = null;
        Integer copy = null;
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
            repositories = BorgServer.start(docker, DOCKER_HOST, "bg8-sshd-" + tag, machine);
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

            Row row = Models.get(InstanceModel.class).createEmptyRow();
            row.set(InstanceModel.NAME, "bg8-live-" + tag);
            row.set(InstanceModel.KIND, "hohenheim:system_container");
            row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "debian/13", "memory_limit_mb", 256)));
            row.set(InstanceModel.HOST_ID, incus.get(HostModel.ID));
            row.set(InstanceModel.BACKUP_TARGET_ID, storageId);
            Models.get(InstanceModel.class).save(row);
            int id = row.get(InstanceModel.ID);
            guest = id;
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
            copy = restored.instanceId();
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
            copy = null;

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
        } finally {
            // Its rows go first: one a failed step left sending would refuse the guest's delete.
            Row storage = Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(storageName))
                .first();
            if (storage != null) {
                Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.TARGET_ID.eq(
                    storage.get(BackupTargetModel.ID))).delete();
            }
            if (copy != null) {
                try {
                    service.destroyWithData(copy);
                } catch (RuntimeException left) {
                    System.out.println("=== cleanup: restored guest " + copy + " -> " + left.getMessage());
                }
            }
            if (guest != null) {
                try {
                    service.destroyWithData(guest);
                } catch (RuntimeException left) {
                    System.out.println("=== cleanup: guest " + guest + " -> " + left.getMessage());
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
