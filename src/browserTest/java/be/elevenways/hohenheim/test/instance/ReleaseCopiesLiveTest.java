package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.CopiesRoom;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.ReleaseCopies;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.InstanceRowCleanup;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The sweep of the copies releases take, on real kernel code: one throwaway Incus virtual machine on the test server
 * holding a Btrfs volume root and an XFS area, the REAL helper installed into it by install-host.sh, Hohenheim reaching
 * it as its service account. Copies taken by Hohenheim's own code with and without a record, older and younger than
 * seven days, a person's snapshot under a name Hohenheim does not know, a plain folder under a copy's name and a
 * copy-named folder on the XFS area: the sweep takes exactly the old release copies, and a copy it keeps puts the
 * folder back. Then what copies share is measured, and the older ones go once a backup holds them.
 *
 * AIDEV-NOTE: no release runs here (the machine has no container engine): the copies are taken as a release takes
 * them (InstanceVolumes.snapshotAll under ReleaseCopies.LABEL) and recorded as it records them, with no operation
 * (0); a release recording its copy is ExclusiveVolumeReleaseDrainTest's. The machine and its volumes are named
 * {@code rs1-<random>} and deleted at the end, also when a step fails.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class ReleaseCopiesLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String ROOT = "/srv/hoh-volumes";
    private static final String XFS = "/srv/hoh-xfs";

    private static LiveIncusHost daystrom;
    private static String vm;

    @Test
    void theSweepTakesExactlyTheOldReleaseCopiesOnRealKernelCode() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        System.out.println("RS1 FACT the test server: " + daystrom.hostCommand("cat", "/etc/hostname").trim() + "; "
            + daystrom.hostCommand("df", "-h", "/", "/var/lib/incus/storage-pools/default").trim());
        vm = "rs1-" + UUID.randomUUID().toString().substring(0, 8);
        daystrom.launchMachine(vm, "1GiB", "btrfs-progs xfsprogs sudo", "b", "x");

        // 1. A Btrfs volume root and an XFS area with project quotas, and the real installer's helper over both.
        in("set -e; b=$(lsblk -dnr -o NAME,SERIAL | awk '$2 == \"incus_b\" { print $1 }');"
            + " x=$(lsblk -dnr -o NAME,SERIAL | awk '$2 == \"incus_x\" { print $1 }'); mkfs.btrfs -q -f /dev/$b;"
            + " mkfs.xfs -q -f /dev/$x; mkdir -p " + ROOT + " " + XFS + "; mount /dev/$b " + ROOT
            + "; mount -o prjquota /dev/$x " + XFS, 120);
        daystrom.installHelper(vm, "--volume-root " + ROOT + " --area " + XFS);

        HostShell service = daystrom.guestServiceShell(vm);
        HostShell.Shells before = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell.SHELLS.install(row -> row != null && vm.equals(row.get(HostModel.NAME)) ? service : real.of(row));
        String savedVolumeRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, ROOT);
        Duration offset = Now.offset();
        try {
            Db.run(APP.database(), ReleaseCopiesLiveTest::journey);
        } finally {
            Now.setOffset(offset);
            HostShell.SHELLS.restoreInstalled(before);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedVolumeRoot);
        }
    }

    private static void journey() {
        Duration offset = Now.offset();
        Row server = Models.get(HostModel.class).createEmptyRow();
        server.set(HostModel.NAME, vm);
        server.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        server.set(HostModel.MODE, HostModel.MODE_SSH);
        Models.get(HostModel.class).save(server);
        int serverId = server.get(HostModel.ID);
        HostFixtures.setVolumeRootKind(serverId, HostFixtures.btrfs());
        int xfsArea = HostFixtures.plantArea(serverId, "rs1 scratch", XFS, HostFixtures.xfs());
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, vm + "-app");
        app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        app.set(InstanceModel.HOST_ID, serverId);
        app.set(InstanceModel.SETTINGS, Map.of("image", "fake/app", "tag", "v1", "container_port", 8080));
        Models.get(InstanceModel.class).save(app);
        int appId = app.get(InstanceModel.ID);
        try {
            // 2. A kept folder made on the Btrfs root by the helper, one not kept on the XFS area.
            String data = InstanceVolumes.declareOnHost(appId, "data", "/data", null, false, null, null, null, null,
                null).get(InstanceVolumeModel.HOST_PATH);
            InstanceVolumes.declareOnHost(appId, "scratch", "/scratch", null, false, null, null, null, "rs1 scratch",
                false);
            String copies = ROOT + "/.snapshots/" + appId;
            in("echo v1 > " + data + "/marker", 30);

            // 3. Copies taken as a release takes them: now, one recorded (A) and one without a record (U), as a
            //    server holds them from before the record; six days later one without a record (Y); eight days later
            //    one recorded (B) after the folder changed.
            String recordedOld = recordedCopy(appId);
            String unrecordedOld = copy(appId);
            Now.setOffset(offset.plus(Duration.ofDays(6)));
            String unrecordedYoung = copy(appId);
            Now.setOffset(offset.plus(Duration.ofDays(8)));
            in("echo v2 > " + data + "/marker", 30);
            String recordedYoung = recordedCopy(appId);

            // 4. What else lies there: a person's read-only snapshot under a name Hohenheim does not know, a plain
            //    folder under an old copy's name, and an old copy's name on the XFS area beside the folder not kept.
            String oldStamp = Now.instant().minus(Duration.ofDays(10)).toString().replace(':', '-').replace('.', '-');
            in("btrfs subvolume snapshot -r " + data + " " + copies + "/data@before-upgrade >/dev/null && mkdir "
                + copies + "/data@predeploy-" + oldStamp + " && mkdir -p " + XFS + "/.snapshots/" + appId + "/scratch@"
                + "predeploy-" + oldStamp, 60);
            System.out.println("RS1 FACT before the sweep: " + in("ls -1 " + copies + "; btrfs subvolume list -o "
                + ROOT + "/.snapshots | wc -l; ls -1 " + XFS + "/.snapshots/" + appId, 30).replace('\n', ' '));
            System.out.println("RS1 FACT the places: " + in("stat -c '%a %U %n' " + ROOT + " " + ROOT + "/.snapshots "
                + copies, 30).replace('\n', ' ') + "; as the service: " + InstanceVolumes.copiesOf(appId, vm).stream()
                .map(InstanceVolumes.FolderCopies::copies).toList());

            // 5. THE ASSERTION: the sweep deletes A by its record and U by its name and place, and keeps Y (younger),
            //    B (recorded, younger), the person's snapshot and the plain folder (not understood), and never looks
            //    at the XFS area, whose folder is not kept.
            ReleaseCopies.Swept swept = ReleaseCopies.sweep(List.of(appId));
            System.out.println("RS1 FACT the sweep: " + swept);
            assertThat(swept).as("step 5: what the sweep counts").isEqualTo(new ReleaseCopies.Swept(2, 1, 2, 0, 0, 0));
            String left = in("ls -1 " + copies, 30);
            System.out.println("RS1 FACT after the sweep: " + left.replace('\n', ' ') + "; on XFS: "
                + in("ls -1 " + XFS + "/.snapshots/" + appId, 30));
            assertThat(left.lines().sorted().toList()).as("step 5: THE ASSERTION, exactly the old copies gone")
                .containsExactlyElementsOf(Stream.of("data@before-upgrade",
                    "data@predeploy-" + oldStamp, name(unrecordedYoung), name(recordedYoung)).sorted().toList());
            assertThat(List.of(gone(recordedOld), gone(unrecordedOld), in("[ -d " + XFS + "/.snapshots/" + appId
                    + "/scratch@predeploy-" + oldStamp + " ] && echo there", 30), in("cat " + data + "/marker", 30),
                    Models.get(InstanceSnapshotModel.class).find()
                        .where(InstanceSnapshotModel.INSTANCE_ID.eq(appId)).count()))
                .as("step 5: A and U gone, the XFS entry there, the folder whole, one recorded copy left")
                .containsExactly(true, true, "there", "v2", 1L);

            // 6. The way back on real Btrfs: the folder put back from the copy B kept, what was written since gone.
            in("echo after > " + data + "/marker", 30);
            InstanceVolumes.revertAll(appId, vm, Map.of("data", recordedYoung));
            assertThat(in("cat " + data + "/marker", 30)).as("step 6: the folder as B holds it").isEqualTo("v2");

            // 7. (2027-01-02) What copies share, measured by the real helper: three copies of a 20 MB file the app then
            //    wrote anew, a fourth after it. Each says next to nothing of its own, and together they hold the 20 MB.
            //    Without a backup all stay; with one that was read back the older go, the newest stays, and the area
            //    has its 20 MB again.
            in("head -c 20000000 /dev/urandom > " + data + "/store", 60);
            for (int release = 0; release < 3; release++) {
                recordedCopy(appId);
                in("echo " + release + " > " + data + "/marker", 30);
            }
            in("head -c 20000000 /dev/urandom > " + data + "/store.new && mv " + data + "/store.new " + data
                + "/store && sync", 60);
            String newest = recordedCopy(appId);
            in("sync; btrfs quota enable " + ROOT + " && btrfs quota rescan -w " + ROOT + " >/dev/null", 120);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.COPIES_ROOM_PERCENT, 1);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.COPIES_KEPT, 10);
            assertThat(ReleaseCopies.sweep(List.of(appId)).deleted()).as("step 7: no backup, so none goes").isZero();
            String held = MicrocopyText.say(Objects.requireNonNull(CopiesRoom.pageWords(appId)));
            System.out.println("RS1 FACT what they hold: " + held + "; each by itself: "
                + Models.get(InstanceSnapshotModel.class).find()
                    .where(InstanceSnapshotModel.INSTANCE_ID.eq(appId)).all().stream()
                    .map(copy -> String.valueOf((Object) copy.get(InstanceSnapshotModel.TOTAL_BYTES))).toList());
            assertThat(held).as("step 7: THE ASSERTION, the shared 20 MB is measured").contains("files of 19.1 MB");
            Row backup = Models.get(InstanceBackupModel.class).createEmptyRow();
            backup.set(InstanceBackupModel.INSTANCE_ID, appId);
            backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
            backup.set(InstanceBackupModel.STARTED_AT, Now.instant().plusSeconds(1));
            backup.set(InstanceBackupModel.REMOTE_KEY, "rs1/backup");
            backup.set(InstanceBackupModel.SHA256, "a1");
            backup.set(InstanceBackupModel.SUMMARY, Map.of(InstanceBackupModel.SUMMARY_HOST_VOLUMES, List.of("data")));
            Models.get(InstanceBackupModel.class).save(backup);
            long before = usedBytes();
            ReleaseCopies.afterBackup(appId);
            assertThat(in("ls -1 " + copies + " | grep predeploy | grep -v " + oldStamp, 30).lines().toList())
                .as("step 7: THE ASSERTION, the newest recorded one alone is left")
                .containsExactly(name(unrecordedYoung), name(newest));
            in("btrfs subvolume sync " + ROOT + " && sync", 120);
            long freed = before - usedBytes();
            System.out.println("RS1 FACT freed: " + freed);
            assertThat(freed).as("step 7: and the area has the room again").isGreaterThan(19_000_000L);
        } finally {
            Now.setOffset(offset);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.COPIES_ROOM_PERCENT, 10);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.COPIES_KEPT, 5);
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(appId)).delete();
            Models.get(InstanceSnapshotModel.class).find().where(InstanceSnapshotModel.INSTANCE_ID.eq(appId)).delete();
            Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(appId)).delete();
            InstanceRowCleanup.delete(appId);
            Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(xfsArea)).delete();
            HardDeletes.row(Models.get(HostModel.class), Models.get(HostModel.class).findById(serverId));
        }
    }

    /** @return the path of the copy of data a release takes now, recorded as a release records it */
    private static @NonNull String recordedCopy(int appId) {
        List<InstanceVolumes.Held.Kept> kept = InstanceVolumes.snapshotAll(appId, vm, ReleaseCopies.LABEL);
        assertThat(ReleaseCopies.record(appId, vm, 0, kept)).as("recorded").isNotNull();
        return kept.getFirst().snapshotPath();
    }

    /** @return the path of the copy of data a release takes now, without a record */
    private static @NonNull String copy(int appId) {
        return InstanceVolumes.snapshotAll(appId, vm, ReleaseCopies.LABEL).getFirst().snapshotPath();
    }

    /** @return the bytes of data on the Btrfs root, as the filesystem itself counts them */
    private static long usedBytes() {
        return Long.parseLong(in("btrfs filesystem df --raw " + ROOT + " | sed -n 's/^Data.*used=//p'", 30));
    }

    private static @NonNull String name(@NonNull String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    /** @return whether no subvolume is at the path any more, asked as root */
    private static boolean gone(@NonNull String path) {
        return in("[ -e " + HostShell.quote(path) + " ] && echo there || echo gone", 30).equals("gone");
    }

    @AfterAll
    static void tearDown() {
        if (vm != null) {
            System.out.println("RS1 LEFT " + vm + ": " + daystrom.removeGuest(vm, vm + "-b", vm + "-x"));
        }
    }

    /** @return what a script printed in the machine as root, trimmed; failing the test with its words otherwise */
    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return daystrom.guestRun(vm, script, timeoutSeconds);
    }
}
