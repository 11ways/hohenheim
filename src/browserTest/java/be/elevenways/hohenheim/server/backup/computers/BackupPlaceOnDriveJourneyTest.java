package be.elevenways.hohenheim.server.backup.computers;

import be.elevenways.hohenheim.instance.ComputerBackupsView;
import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.backup.borg.BorgPlaceServe;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.host.JoinedVolumeKind;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolType;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Where the backups of a computer stand when their server keeps them on a pool of drives as they are: whole on one
 * drive, chosen by its room, and judged by that drive alone. What the drives' own file systems do is
 * JoinedPoolLiveTest's.
 */
class BackupPlaceOnDriveJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final long GB = 1_000_000_000L;
    private static final String POOL = "attic";
    private static final List<String> DRIVES = List.of("0a1b2c3d-0000-4000-8000-000000000001",
        "0a1b2c3d-0000-4000-8000-000000000002", "0a1b2c3d-0000-4000-8000-000000000003");

    private final List<Integer> members = new ArrayList<>();

    @Test
    void aPlaceStandsWholeOnTheDriveWithTheMostRoomAndGoesByThatDriveAlone() throws Exception {
        HostFixtures.admitLocal();
        FakeHostVolumes.install();
        Row server = HohenheimSftp.localServer();
        int areaId = this.pool(server);
        try {
            // 1. The server names the pool's area; what it keeps is the mount point, so a new name of the area changes
            //    nothing. The drive with the most room is the one a new place goes to.
            server.set(HostModel.TAKES_BACKUPS, true);
            server.set(HostModel.BACKUPS_AREA, "/srv/pool/" + POOL);
            Models.get(HostModel.class).save(server);
            this.free(0, 400 * GB);
            this.free(1, 700 * GB);
            this.free(2, 500 * GB);
            StorageAreas.rename(server, "/srv/pool/" + POOL, "Old films");
            ComputerBackups.Spot spot = ComputerBackups.spotOn(server);
            assertThat(spot.area().root()).as("step 1").isEqualTo(places(1));
            assertThat(spot.free()).as("step 1: its room").isEqualTo(700 * GB);

            // 2. The place stands there whole, with its own folder on that drive's file system.
            int thinkpad = this.place("ThinkPad", 300);
            assertThat(folderOf(thinkpad)).as("step 2").isEqualTo(places(1) + "/" + thinkpad + "/backups");
            assertThat(this.admitted(thinkpad).folder()).as("step 2: where Borg is let in").isEqualTo(folderOf(thinkpad));

            // 3. What it may still grow by is spoken for, so the next goes to the drive with the most room after that.
            int mac = this.place("MacBook", 100);
            assertThat(folderOf(mac)).as("step 3").startsWith(places(2) + "/");

            // 4. No drive has the asked room beside what the pool keeps free: refused with the most there is, and
            //    nothing is made.
            assertThatThrownBy(() -> ComputerBackups.roomFor(server, 390_000)).as("step 4")
                .isInstanceOfSatisfying(Violations.class, refused -> assertThat(said(refused.all().getFirst().message()))
                    .contains("no drive of the Old films area", "390 GB", "383.9 GB at most"));

            // 5. The pool is in use by them, named, so neither the area nor its pool goes.
            assertThatThrownBy(() -> StorageAreas.requireUnused(server, "/srv/pool/" + POOL, true)).as("step 5")
                .isInstanceOfSatisfying(Violations.class, refused -> assertThat(said(refused.all().getFirst().message()))
                    .contains("ThinkPad", "MacBook"));

            // 6. The drive of one away: that one is refused in words, the other goes on. Known since when, it says so,
            //    and so does its page, before anything of silence.
            FakeHostVolumes.UNMOUNTED.add(places(1));
            assertThat(this.refusal(thinkpad)).as("step 6").contains("does not answer now", "Nothing was changed");
            assertThat(this.admitted(mac).folder()).as("step 6: another drive").isEqualTo(folderOf(mac));
            this.awaySince(1, Instant.parse("2026-12-30T20:04:00Z"));
            assertThat(this.refusal(thinkpad)).as("step 6: since when").contains("is away since");
            assertThat(said(this.page(thinkpad).silent())).as("step 6: its page")
                .isEqualTo("The drive with these backups is away");
            new InstanceService().stop(thinkpad);
            new InstanceService().deploy(thinkpad);
            assertThat(this.refusal(thinkpad)).as("step 6: opened again, it is judged at each connection")
                .contains("is away since");

            // 7. Another disk mounted at its place is not its drive.
            FakeHostVolumes.UNMOUNTED.remove(places(1));
            this.awaySince(1, null);
            FakeHostVolumes.FILE_SYSTEMS.put(places(1), "0a1b2c3d-0000-4000-8000-00000000000f");
            assertThat(this.refusal(thinkpad)).as("step 7").contains("does not answer now");
            FakeHostVolumes.FILE_SYSTEMS.remove(places(1));
            assertThat(this.admitted(thinkpad).folder()).as("step 7: back").isEqualTo(folderOf(thinkpad));

            // 8. Films filled its drive down to what the pool keeps free: no backup, while one before that is let in for
            //    what is left.
            this.free(1, JoinedVolumeKind.KEPT_FREE_BYTES + 20 * GB);
            assertThat(this.admitted(thinkpad).limitMb()).as("step 8: no more than is left").isEqualTo(20_000);
            this.free(1, JoinedVolumeKind.KEPT_FREE_BYTES);
            assertThat(this.refusal(thinkpad)).as("step 8").contains("too full");

            // 9. Its page says that there is no second copy.
            assertThat(this.page(mac).safe()).extracting(BackupPlaceOnDriveJourneyTest::said).as("step 9")
                .contains("No second copy: these drives are not mirrored. If this drive breaks, these backups are gone.");
        } finally {
            // As each is put away: a drive a failed step left away would hide what failed.
            FakeHostVolumes.UNMOUNTED.clear();
            FakeHostVolumes.FILE_SYSTEMS.clear();
            for (Row app : Models.get(InstanceModel.class).find()
                    .where(InstanceModel.KIND.eq(ComputerBackupsKind.ID.toString())).all()) {
                InstanceVolumes.destroyAll(app.get(InstanceModel.ID), HostModel.LOCAL_HOST_NAME);
                Models.get(InstanceModel.class).delete(app);
            }
            FakeHostVolumes.uninstall();
            server.set(HostModel.TAKES_BACKUPS, false);
            server.set(HostModel.BACKUPS_AREA, null);
            Models.get(HostModel.class).save(server);
            Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(areaId)).delete();
            Models.get(DiskPoolMemberModel.class).find().where(DiskPoolMemberModel.ID.in(this.members)).delete();
            Models.get(DiskPoolModel.class).find().where(DiskPoolModel.NAME.eq(POOL)).delete();
        }
    }

    /** @return the id of the area of a pool of three drives as they are */
    private int pool(@NonNull Row server) {
        Row pool = Models.get(DiskPoolModel.class).createEmptyRow();
        pool.set(DiskPoolModel.SERVER_ID, server.get(HostModel.ID));
        pool.set(DiskPoolModel.NAME, POOL);
        pool.set(DiskPoolModel.MOUNT_POINT, DiskPools.mountOf(POOL));
        pool.set(DiskPoolModel.TYPE, JoinedPoolType.ID.toString());
        pool.set(DiskPoolModel.STATE, DiskPools.State.READY.token());
        pool.set(DiskPoolModel.BUILT_BYTES, 0L);
        pool.set(DiskPoolModel.PART_MIB, 0L);
        pool.set(DiskPoolModel.JOURNAL_MIB, 0L);
        Models.get(DiskPoolModel.class).save(pool);
        for (String drive : DRIVES) {
            Row member = Models.get(DiskPoolMemberModel.class).createEmptyRow();
            member.set(DiskPoolMemberModel.POOL_ID, pool.get(DiskPoolModel.ID));
            member.set(DiskPoolMemberModel.NUMBER, this.members.size() + 1);
            member.set(DiskPoolMemberModel.SERIAL, "attic-" + this.members.size());
            member.set(DiskPoolMemberModel.PARTITION, 0);
            member.set(DiskPoolMemberModel.FS_UUID, drive);
            member.set(DiskPoolMemberModel.STATE, DiskPoolMemberModel.STATE_IN);
            Models.get(DiskPoolMemberModel.class).save(member);
            this.members.add(member.get(DiskPoolMemberModel.ID));
        }
        Row area = Models.get(StorageAreaModel.class).createEmptyRow();
        area.set(StorageAreaModel.HOST_ID, server.get(HostModel.ID));
        area.set(StorageAreaModel.NAME, "Attic");
        area.set(StorageAreaModel.ROOT, DiskPools.mountOf(POOL));
        area.set(StorageAreaModel.VOLUME_ROOT, false);
        area.set(StorageAreaModel.KIND, JoinedVolumeKind.ID.toString());
        Models.get(StorageAreaModel.class).save(area);
        return area.get(StorageAreaModel.ID);
    }

    private static @NonNull String places(int drive) {
        return "/srv/pool/." + POOL + "/" + DRIVES.get(drive) + "/.hohenheim-places";
    }

    private void free(int drive, long bytes) {
        FakeHostVolumes.FREE_UNDER.put(DiskPools.memberMountOf(POOL, DRIVES.get(drive)), bytes);
    }

    private void awaySince(int drive, Instant since) {
        Models.get(DiskPoolMemberModel.class).find().where(DiskPoolMemberModel.ID.eq(this.members.get(drive)))
            .assign(DiskPoolMemberModel.AWAY_SINCE, since).updateAll();
    }

    private int place(@NonNull String name, int limitGb) {
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, name);
        app.set(InstanceModel.KIND, ComputerBackupsKind.ID.toString());
        app.set(InstanceModel.SETTINGS, Map.of(ComputerBackupsKind.SIZE_LIMIT_GB.getName(), limitGb));
        Models.get(InstanceModel.class).save(app);
        int id = app.get(InstanceModel.ID);
        new InstanceService().deploy(id);
        return id;
    }

    private static @NonNull String folderOf(int place) {
        return InstanceVolumes.hostPathOf(InstanceVolumes.declaredFor(place).getFirst(), HostModel.LOCAL_HOST_NAME);
    }

    private BorgPlaceServe.@NonNull Place admitted(int place) {
        BorgPlaceServe.Admission admission = ComputerBackups.admit(place, false);
        assertThat(admission).isInstanceOf(BorgPlaceServe.Admission.Admitted.class);
        return ((BorgPlaceServe.Admission.Admitted) admission).place();
    }

    private @NonNull String refusal(int place) {
        BorgPlaceServe.Admission admission = ComputerBackups.admit(place, false);
        assertThat(admission).isInstanceOf(BorgPlaceServe.Admission.Refused.class);
        return said(((BorgPlaceServe.Admission.Refused) admission).words());
    }

    private @NonNull ComputerBackupsView page(int place) {
        return ComputerBackups.view(Models.get(InstanceModel.class).findById(place), null, () -> null, null, "", null, false,
            BackupPlaceOnDriveJourneyTest::said,
            ComputerBackups.Presses.NONE);
    }

    private static @NonNull String said(@NonNull Microcopy words) {
        return words.resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }
}
