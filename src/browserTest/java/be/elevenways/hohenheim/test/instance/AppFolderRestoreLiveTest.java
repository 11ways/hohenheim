package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.ReleaseCopies;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.InstanceRowCleanup;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An application's kept folders put back from a release's copy on real kernel code: one throwaway Incus virtual
 * machine on the test server holding a Btrfs volume root, the REAL helper installed into it by install-host.sh,
 * Hohenheim reaching it as its service account. Two folders with an owner, a mode, an ACL and a size limit, copied as a
 * release copies them, then changed in all four; a controller killed between the two folders' put back, the next
 * boot putting both back as they stood; then the restore, after which each folder's content, owner, mode, ACL and
 * limit are what the copy held, and what it held is the way back. Then (RB1) the folders as a backup captures them,
 * held at one instant and read through the helper with their ACLs; laid into a new app's folders; and put back in place
 * from that archive, unpacked beside them first: each time content, owner, mode, ACL and limit as held.
 *
 * AIDEV-NOTE: no release runs here, so no release stops or starts; that order is ExclusiveVolumeReleaseDrainTest's and
 * ApplicationBackupRecoveryTest's. A guest with a container engine standing in for the controller's own server
 * (LiveIncusHost.controllerIn) runs a container, but an application's release is gated on its health probed on the
 * controller's own loopback there, so no application starts in it. The death is a HostShell that throws at the second
 * folder's revert, past every catch of the restore, as a killed process runs none. The machine is named
 * {@code rb1-<random>} and deleted at the end, also when a step fails.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class AppFolderRestoreLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String ROOT = "/srv/hoh-volumes";

    /** The controller's death, thrown past every catch of the restore. */
    private static final class Killed extends Error {
        Killed() {
            super("the controller was killed between two folders' put back");
        }
    }

    private static LiveIncusHost daystrom;
    private static String vm;

    @Test
    void anAppsFoldersGoBackWithOwnerModeAclAndLimitOnRealBtrfs() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        System.out.println("RS2 FACT the test server: " + daystrom.hostCommand("cat", "/etc/hostname").trim() + "; "
            + daystrom.hostCommand("df", "-h", "/", "/var/lib/incus/storage-pools/default").trim());
        vm = "rb1-" + UUID.randomUUID().toString().substring(0, 8);
        daystrom.launchMachine(vm, "1GiB", "btrfs-progs acl sudo", "b");

        // 1. A Btrfs volume root and the real installer's helper over it.
        in("set -e; b=$(lsblk -dnr -o NAME,SERIAL | awk '$2 == \"incus_b\" { print $1 }'); mkfs.btrfs -q -f /dev/$b;"
            + " mkdir -p " + ROOT + "; mount /dev/$b " + ROOT, 120);
        daystrom.installHelper(vm, "--volume-root " + ROOT);

        HostShell service = daystrom.guestServiceShell(vm);
        AtomicBoolean killArmed = new AtomicBoolean();
        HostShell dying = new HostShell() {
            @Override
            public HostShell.@NonNull Result run(@NonNull String script, long timeoutSeconds) {
                if (killArmed.get() && script.contains("volume-revert") && script.contains("/logs")) {
                    killArmed.set(false);
                    throw new Killed();
                }
                return service.run(script, timeoutSeconds);
            }

            @Override
            public HostShell.@NonNull Result runReading(@NonNull String script, @NonNull OutputStream sink,
                                                        long maxBytes, long timeoutSeconds) {
                return service.runReading(script, sink, maxBytes, timeoutSeconds);
            }

            @Override
            public HostShell.@NonNull Result runFeeding(@NonNull String script, @NonNull InputStream source,
                                                        long timeoutSeconds) {
                return service.runFeeding(script, source, timeoutSeconds);
            }

            @Override
            public boolean elevated() {
                return false;
            }
        };
        HostShell.Shells before = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell.SHELLS.install(row -> row != null && vm.equals(row.get(HostModel.NAME)) ? dying : real.of(row));
        String savedVolumeRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, ROOT);
        try {
            Db.run(APP.database(), () -> journey(killArmed));
        } finally {
            HostShell.SHELLS.restoreInstalled(before);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedVolumeRoot);
        }
    }

    private static void journey(AtomicBoolean killArmed) {
        Row server = Models.get(HostModel.class).createEmptyRow();
        server.set(HostModel.NAME, vm);
        server.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        server.set(HostModel.MODE, HostModel.MODE_SSH);
        Models.get(HostModel.class).save(server);
        int serverId = server.get(HostModel.ID);
        HostFixtures.setVolumeRootKind(serverId, HostFixtures.btrfs());
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, vm + "-app");
        app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        app.set(InstanceModel.HOST_ID, serverId);
        app.set(InstanceModel.SETTINGS, Map.of("image", "fake/app", "tag", "v1", "container_port", 8080));
        Models.get(InstanceModel.class).save(app);
        int appId = app.get(InstanceModel.ID);
        Integer newAppId = null;
        try {
            // 2. Two kept folders with a size limit, made on the Btrfs root by the helper, each given an owner, a
            //    mode, an ACL and content.
            String data = InstanceVolumes.declareOnHost(appId, "data", "/data", 64L << 20, false, null, null, null,
                null, null).get(InstanceVolumeModel.HOST_PATH);
            String logs = InstanceVolumes.declareOnHost(appId, "logs", "/logs", 32L << 20, false, null, null, null,
                null, null).get(InstanceVolumeModel.HOST_PATH);
            for (String folder : List.of(data, logs)) {
                in("set -e; head -c 3000000 /dev/urandom > " + folder + "/blob; echo copied > " + folder + "/marker;"
                    + " chown -R 1234:1234 " + folder + "; chmod 0750 " + folder + "; setfacl -m u:4321:rx " + folder,
                    60);
            }
            String copied = facts(data) + " | " + facts(logs);
            System.out.println("RS2 FACT as copied: " + copied);

            // 3. The copy a release takes, recorded as it records it; then content, owner, mode and ACL of both folders
            //    change (the limit is the declared one, which a put back gives the folder again).
            List<InstanceVolumes.Held.Kept> kept = InstanceVolumes.snapshotAll(appId, vm, ReleaseCopies.LABEL);
            Integer copy = ReleaseCopies.record(appId, vm, 0, kept);
            assertThat(copy).as("step 3: recorded").isNotNull();
            for (String folder : List.of(data, logs)) {
                in("set -e; echo changed > " + folder + "/marker; head -c 1000000 /dev/urandom > " + folder + "/new;"
                    + " chown 2222:2222 " + folder + "; chmod 0700 " + folder + "; setfacl -b " + folder, 60);
            }
            String changed = facts(data) + " | " + facts(logs);
            System.out.println("RS2 FACT as changed: " + changed);
            assertThat(changed).as("step 3 anchor: every fact changed").isNotEqualTo(copied);

            // 4. The controller dies between the two folders' put back: data is back as copied, logs not yet. The
            //    next boot puts both back as they stood before the restore, as one whole.
            killArmed.set(true);
            assertThat(catchThrowable(() -> new InstanceSnapshots().restore(copy)))
                .as("step 4: the controller died").isInstanceOf(Killed.class);
            String midway = facts(data) + " | " + facts(logs);
            System.out.println("RS2 FACT at the death: " + midway + "; recorded: " + recorded(appId));
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                .assign(InstanceModel.UPDATED_AT, Instant.parse("2020-01-01T00:00:00Z")).bypassBehaviours().updateAll();
            InstanceService.recoverInterrupted();
            String settled = facts(data) + " | " + facts(logs);
            System.out.println("RS2 FACT after the boot: " + settled + "; recorded: " + recorded(appId)
                + "; snapshots: " + snapshots(appId) + "; tree: " + in("ls -1 " + ROOT + "/.snapshots/" + appId, 30)
                .replace('\n', ' '));
            assertThat(List.of(settled, recorded(appId), snapshots(appId)))
                .as("step 4: THE ASSERTION, both folders as they stood, no restore recorded, only the copy left")
                .containsExactly(changed, "null false", 1L);

            // 5. The restore: both folders hold the copy's content, owner, mode, ACL and limit again, read back by
            //    the helper's count (helper 60); what they held is its way back.
            List<String> told = OperationTold.around(() -> {
                new InstanceSnapshots().restore(copy);
                return null;
            }).told().stream().map(TenantConduits.operator()::text).toList();
            String restored = facts(data) + " | " + facts(logs);
            System.out.println("RS2 FACT restored: " + restored + "; told: " + told);
            assertThat(restored).as("step 5: THE ASSERTION, content, owner, mode, ACL and limit as copied")
                .isEqualTo(copied);
            Row wayBack = Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(appId)).where(InstanceSnapshotModel.ID.ne(copy)).first();
            String wayBackData = String.valueOf(((Map<?, ?>) ((Map<?, ?>) wayBack.get(InstanceSnapshotModel.VOLUMES))
                .get("data")).get("snapshot"));
            assertThat(List.of(in("cat " + wayBackData + "/marker", 30), recorded(appId),
                    String.join(" ", told).contains("as its copy does")))
                .as("step 5: the way back holds what stood, nothing recorded, each folder read back as its copy")
                .containsExactly("changed", "null false", true);

            // 6. The room a release's copy holds apart from its folders, counted by the sweep from its quota groups.
            ReleaseCopies.sweep(List.of(appId));
            Object room = Models.get(InstanceSnapshotModel.class).findById(copy).get(InstanceSnapshotModel.TOTAL_BYTES);
            System.out.println("RS2 FACT the copy's room: " + room + " bytes; qgroups: " + in("btrfs qgroup show"
                + " --raw " + ROOT + " | tail -n 8", 30).replace('\n', ' '));
            assertThat(room).as("step 6: counted").isNotNull();

            // 7. (RB1) A backup's capture of the kept folders: held at one instant, the only moment its app stands
            //    stopped for it, and read from that instant through the helper after, each entry's owner, mode and
            //    ACL with it (helper 61). Both timed.
            Path work = tempFolder();
            long holding = System.nanoTime();
            InstanceVolumes.Held held = InstanceVolumes.hold(appId, vm);
            long heldMs = (System.nanoTime() - holding) / 1_000_000L;
            long reading = System.nanoTime();
            List<InstanceVolumes.Archived> archived;
            try (held) {
                archived = held.archive(work, 1L << 30);
            }
            long readMs = (System.nanoTime() - reading) / 1_000_000L;
            Map<String, Path> tars = new LinkedHashMap<>();
            archived.forEach(folder -> tars.put(folder.name(), folder.file()));
            System.out.println("RB1 FACT held in " + heldMs + " ms, read in " + readMs + " ms: "
                + archived.stream().map(folder -> folder.name() + " " + folder.size() + " bytes").toList()
                + "; ACL records: " + aclRecords(tars.values()));
            assertThat(List.of(tars.keySet(), aclRecords(tars.values()) > 0))
                .as("step 7: both folders read, their ACLs with them").containsExactly(Set.of("data", "logs"), true);

            // 8. (RB1) Into a new app: its two folders made on the same root and filled from the archive, owner, mode,
            //    ACL and limit as the folders held them.
            Row copyApp = Models.get(InstanceModel.class).createEmptyRow();
            copyApp.set(InstanceModel.NAME, vm + "-new");
            copyApp.set(InstanceModel.KIND, ApplicationKind.ID.toString());
            copyApp.set(InstanceModel.HOST_ID, serverId);
            copyApp.set(InstanceModel.SETTINGS, Map.of("image", "fake/app", "tag", "v1", "container_port", 8080));
            Models.get(InstanceModel.class).save(copyApp);
            newAppId = copyApp.get(InstanceModel.ID);
            InstanceVolumes.declare(newAppId, "data", "/data", 64L << 20, false, false, null);
            InstanceVolumes.declare(newAppId, "logs", "/logs", 32L << 20, false, false, null);
            long landing = System.nanoTime();
            InstanceVolumes.restoreAll(newAppId, vm, tars, null);
            String landed = facts(InstanceVolumes.hostPathFor(newAppId, "data")) + " | "
                + facts(InstanceVolumes.hostPathFor(newAppId, "logs"));
            System.out.println("RB1 FACT into a new app in " + (System.nanoTime() - landing) / 1_000_000L + " ms: "
                + landed);
            assertThat(landed).as("step 8: THE ASSERTION, content, owner, mode, ACL and limit as held").isEqualTo(copied);

            // 8b. (2026-12-24) Into an app that runs as its own user, from the archive of one that did: what the
            //     source's user owned, the links, set-id files and ACL entries naming it among it, becomes the new
            //     app's; root's, a shared folder's group and another app's number stay as archived.
            String theirs = InstanceVolumes.hostPathFor(newAppId, "data");
            in("set -e; cd " + theirs + "; echo s > secret; chmod 0600 secret; echo r > rooted; echo g > grouped;"
                + " echo o > other; echo x > special; ln -s /etc/passwd link; setfacl -b .;"
                + " chown 200090:200090 . secret special; chown -h 200090:200090 link; chown 200090:8001 grouped;"
                + " chown 200091:200091 other;"
                + " chmod 0700 .; chmod 6750 special; setfacl -m u:200090:r rooted", 60);
            InstanceVolumes.renumberAll(newAppId, vm, List.of("data"), 200095);
            String renumbered = in("cd " + theirs + " && stat -c '%n %u:%g %a' . secret rooted grouped other special"
                + " link && getfacl -cn rooted | grep '^user:2' && stat -c %u /etc/passwd", 30).replace('\n', ' ');
            System.out.println("OWN USER FACT renumbered: " + renumbered);
            assertThat(renumbered).as("step 8b: THE ASSERTION, the source's user became the new app's, nobody else")
                .isEqualTo(". 200095:200095 700 secret 200095:200095 600 rooted 0:0 644 grouped 200095:8001 644"
                    + " other 200091:200091 644 special 200095:200095 6750 link 200095:200095 777 user:200095:r-- 0");

            // 9. (RB1) In place: both folders changed again; the archive unpacked beside them while nothing stops, as
            //    copies where their copies lie, then put back as a whole as step 5 did; nothing unpacked stays beside.
            for (String folder : List.of(data, logs)) {
                in("set -e; echo again > " + folder + "/marker; chown 3333:3333 " + folder + "; chmod 0711 " + folder
                    + "; setfacl -b " + folder, 60);
            }
            long unpacking = System.nanoTime();
            Map<String, String> unpacked = InstanceVolumes.unpackBeside(appId, vm, tars);
            long unpackMs = (System.nanoTime() - unpacking) / 1_000_000L;
            List<InstanceVolumes.Held.Kept> beside = new ArrayList<>();
            unpacked.forEach((name, path) -> beside.add(new InstanceVolumes.Held.Kept(name, "/" + name, path, 0)));
            Integer fromArchive = ReleaseCopies.record(appId, vm, 0, beside);
            long swapping = System.nanoTime();
            new InstanceSnapshots().restore(Objects.requireNonNull(fromArchive));
            long swapMs = (System.nanoTime() - swapping) / 1_000_000L;
            String back = facts(data) + " | " + facts(logs);
            System.out.println("RB1 FACT unpacked beside in " + unpackMs + " ms, put back in " + swapMs + " ms: " + back
                + "; beside: " + in("ls -1 " + ROOT + "/" + appId, 30).replace('\n', ' '));
            assertThat(List.of(back, in("ls -1 " + ROOT + "/" + appId, 30).replace('\n', ' ')))
                .as("step 9: THE ASSERTION, as held again, nothing unpacked left beside the folders")
                .containsExactly(copied, "data logs");
        } finally {
            if (newAppId != null) {
                Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(newAppId))
                    .delete();
                InstanceRowCleanup.delete(newAppId);
            }
            Models.get(InstanceSnapshotModel.class).find().where(InstanceSnapshotModel.INSTANCE_ID.eq(appId)).delete();
            Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(appId)).delete();
            InstanceRowCleanup.delete(appId);
            HardDeletes.row(Models.get(HostModel.class), Models.get(HostModel.class).findById(serverId));
        }
    }

    /** @return a fresh folder of this machine's temporary files */
    private static @NonNull Path tempFolder() {
        try {
            return Files.createTempDirectory("rb1-");
        } catch (IOException unmade) {
            throw new UncheckedIOException(unmade);
        }
    }

    /** @return how many POSIX ACL records the archives carry together */
    private static long aclRecords(@NonNull Collection<Path> archives) {
        long records = 0;
        for (Path archive : archives) {
            try {
                String text = new String(Files.readAllBytes(archive), StandardCharsets.ISO_8859_1);
                for (int at = text.indexOf("SCHILY.acl."); at >= 0; at = text.indexOf("SCHILY.acl.", at + 1)) {
                    records++;
                }
            } catch (IOException unread) {
                throw new UncheckedIOException(unread);
            }
        }
        return records;
    }

    /** @return a folder's owner, mode, ACL, marker and size limit, read as root */
    private static @NonNull String facts(@NonNull String folder) {
        return in("cd " + folder + " && stat -c '%u:%g %a' . && getfacl -cp . 2>/dev/null | sort | tr '\\n' ' '"
            + " && cat marker && btrfs qgroup show -r --raw -f . | awk '$1 ~ /^0\\// { print $4 }'", 30)
            .replace('\n', ' ');
    }

    /** @return the app's restore record as a boot reads it: whether one is recorded, and whether a put back is owed */
    private static @NonNull String recorded(int appId) {
        Row row = Models.get(InstanceModel.class).findById(appId);
        return row.get(InstanceModel.RESTORE_SETTLED) + " " + Boolean.TRUE.equals(row.get(
            InstanceModel.RESTORE_PUT_BACK));
    }

    private static long snapshots(int appId) {
        return Models.get(InstanceSnapshotModel.class).find().where(InstanceSnapshotModel.INSTANCE_ID.eq(appId))
            .count();
    }

    @AfterAll
    static void tearDown() {
        if (vm != null) {
            System.out.println("LEFT " + vm + ": " + daystrom.removeGuest(vm, vm + "-b"));
        }
    }

    /** @return what a script printed in the machine as root, trimmed; failing the test with its words otherwise */
    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return daystrom.guestRun(vm, script, timeoutSeconds);
    }
}
