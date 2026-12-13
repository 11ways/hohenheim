package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceLogModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.IncusPreflight;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.zenit.test.support.HistoryTestSupport;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.test.MicrocopyText.say;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Cold migration and host drain as daemon-free journeys over an in-memory native
 * runtime: the move carries the data and the snapshots, refusals leave the workload
 * untouched, drain reports honestly, and a killed controller settles WITHOUT split
 * ownership in both crash windows (rollback and forward completion).
 */
class InstanceMigrationTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;
    private static int alphaId;
    private static int betaId;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        // ONE database per test class: the controller identity (and therefore every
        // daemon resource name) resolves through the CURRENT datasource, and a Db scope
        // is thread-local -- so a second, unregistered database would hand any
        // thread-hopping work a different controller's token than the records came from.
        FakeNativeDaemons.register();
        Db.run(datasource, () -> {
            // AIDEV-NOTE: the stored preflight report of these hosts is not decoration.
            // Since kernel-truth verification became an admission requirement, a
            // tenant-accepting host with no proven lane is refused at placement by name
            // (`host_kernel_lane_unproven`) -- which is what an ADMITTED record with no
            // preflight at all always was in production: impossible, because
            // `requireAdmittable` demands `preflight_ok`. HostFixtures.admittedIncusHost goes
            // through the real store funnel rather than hand-writing the capabilities shape.
            alphaId = HostFixtures.admittedIncusHost("mig-alpha");
            betaId = HostFixtures.admittedIncusHost("mig-beta");
        });
    }

    private static int instanceRecord(String name, int serverId, String kind) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
        row.set(InstanceModel.HOST_ID, serverId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** Daemon-free migrations: the capacity probe (a live-daemon question) is stubbed. */
    private static InstanceMigrations migrations() {
        return new InstanceMigrations(new InstanceService(), step -> {},
            (serverId, bytes) -> {});
    }

    private static Map<String, FakeNativeDaemons.FakeWorkload> daemonOf(int serverId) {
        return FakeNativeDaemons.daemonOf(serverId);
    }

    private static String handleOf(int instanceId) {
        return FakeNativeDaemons.handleOf(instanceId);
    }

    /** Every workload on this daemon whose handle belongs to THIS test's records. */
    private static List<String> ownHandlesOn(int serverId, List<Integer> ids) {
        List<String> present = new ArrayList<>();
        for (int id : ids) {
            if (daemonOf(serverId).containsKey(handleOf(id))) {
                present.add(handleOf(id));
            }
        }
        return present;
    }

    @Test
    void coldMigrationMovesDataSnapshotsAndOwnershipInOneDirection() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceMigrations migrations = migrations();
            int id = instanceRecord("mover", alphaId, FakeNativeDaemons.FakeNativeKind.ID.toString());
            String handle = handleOf(id);

            // 1. Deploy on alpha and give the workload distinguishable state.
            assertThat(service.deploy(id).state())
                .as("step 1: the workload deploys and runs on the source host")
                .isEqualTo(ContainerState.RUNNING);
            FakeNativeDaemons.FakeWorkload source = daemonOf(alphaId).get(handle);
            source.data.put("marker", "v1");
            source.snapshots.add("nightly-1");

            // 2. Migrate to beta: one call moves data, snapshots and the record.
            migrations.migrateTo(id, betaId);
            Row row = Models.get(InstanceModel.class).findById(id);
            assertThat((Object) row.get(InstanceModel.HOST_ID))
                .as("step 2: the record names the DESTINATION host")
                .isEqualTo(betaId);
            assertThat((Object) row.get(InstanceModel.MIGRATE_TARGET_ID))
                .as("step 2: the migration window is closed")
                .isNull();
            assertThat((String) row.get(InstanceModel.STATUS))
                .as("step 2: a workload that was running is running again")
                .isEqualTo(InstanceModel.STATUS_RUNNING);

            // 3. Exactly ONE daemon holds the workload, and it is the destination.
            assertThat(daemonOf(alphaId).containsKey(handle))
                .as("step 3: the source daemon holds NOTHING under the handle"
                    + " (a move that leaves the source copy is the silent-success shape)")
                .isFalse();
            FakeNativeDaemons.FakeWorkload moved = daemonOf(betaId).get(handle);
            assertThat(moved).as("step 3: the destination daemon holds it").isNotNull();
            assertThat(moved.running).as("step 3: and it runs").isTrue();
            assertThat(moved.data.get("marker"))
                .as("step 3: with the data written on the source intact")
                .isEqualTo("v1");
            assertThat(moved.snapshots)
                .as("step 3: and the pool-resident snapshots carried along")
                .containsExactly("nightly-1");

            // 4. The moved workload is fully operable on its new host.
            service.stop(id);
            assertThat(daemonOf(betaId).get(handle).running)
                .as("step 4: a post-move stop lands on the destination daemon")
                .isFalse();

            // 5. (S1) Moved back while stopped: the container it ran in on beta goes, and its last output is kept
            //    where the Console tab and a log read find it, as a redeploy keeps the run it replaces. Red before
            //    S1: a move to another host lost it.
            FakeNativeDaemons.TAILS.put(handle, "[mover] saved the world\n[mover] stopping\n");
            try {
                migrations.migrateTo(id, alphaId);
            } finally {
                FakeNativeDaemons.TAILS.remove(handle);
            }
            assertThat(daemonOf(betaId).containsKey(handle)).as("step 5: beta no longer holds it").isFalse();
            List<Row> kept = Models.get(InstanceLogModel.class).findByInstanceId(id, 1);
            assertThat(kept).as("step 5: THE ASSERTION, one episode kept its last output").hasSize(1);
            assertThat((String) kept.getFirst().get(InstanceLogModel.LOG_TEXT))
                .as("step 5: the lines it printed last").contains("[mover] saved the world")
                .contains("[mover] stopping");

            service.destroy(id);
            assertThat(daemonOf(alphaId).containsKey(handle))
                .as("step 5: a post-move destroy removes the moved workload")
                .isFalse();
        });
    }

    @Test
    void coldMigrationCarriesDataDisksAndExtraNicsToTheDestination() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceMigrations migrations = migrations();
            InstanceDevices devices = new InstanceDevices(service);
            int id = instanceRecord("disk-mover", alphaId, FakeNativeDaemons.FakeNativeKind.ID.toString());
            String handle = handleOf(id);
            String volume = handle + "-data";

            // 1. A running workload on alpha with a 2 GB data disk holding a marker and an extra NIC; the
            //    destination holds no extra-NIC bridge of this controller yet.
            service.deploy(id);
            devices.attachDisk(id, "data", 2);
            devices.attachNic(id, "lan2");
            FakeNativeDaemons.volumesOf(alphaId).get(volume).data.put("marker", "on-disk");
            FakeNativeDaemons.EXTRA_BRIDGES.remove(HostModel.nameOf(betaId));
            assertThat(migrations.destinationsFor(id))
                .as("step 1: the survey offers the destination: disks and NICs travel")
                .anySatisfy(destination -> {
                    assertThat(destination.serverId()).isEqualTo(betaId);
                    assertThat(destination.refusal()).isNull();
                });

            // 1b. A failure right after the import rolls back: the destination's copy AND its landed disk volume go,
            //     the source keeps its workload and its disk, and a later attempt is not blocked by debris.
            InstanceMigrations crashing = new InstanceMigrations(service, step -> {
                if ("imported".equals(step)) {
                    throw new IllegalStateException("simulated failure after the import");
                }
            }, (serverId, bytes) -> {});
            assertThat(catchThrowable(() -> crashing.migrateTo(id, betaId)))
                .as("step 1b: the failure surfaces").isInstanceOf(IllegalStateException.class);
            assertThat(daemonOf(betaId).containsKey(handle)).as("step 1b: no destination copy").isFalse();
            assertThat(FakeNativeDaemons.volumesOf(betaId)).as("step 1b: no destination disk volume")
                .doesNotContainKey(volume);
            assertThat(FakeNativeDaemons.volumesOf(alphaId).get(volume).data)
                .as("step 1b: the source disk is untouched").containsEntry("marker", "on-disk");
            assertThat((Object) Models.get(InstanceModel.class).findById(id).get(InstanceModel.HOST_ID))
                .as("step 1b: the record stays on the source").isEqualTo(alphaId);

            // 2. The migration carries both: the disk's contents land on the destination's own volume, the NIC rides
            //    the bridge the import ensured, and the record keeps its device rows.
            migrations.migrateTo(id, betaId);
            Row row = Models.get(InstanceModel.class).findById(id);
            assertThat((Object) row.get(InstanceModel.HOST_ID))
                .as("step 2: the record names the destination host")
                .isEqualTo(betaId);
            assertThat((String) row.get(InstanceModel.STATUS))
                .as("step 2: the running workload runs again")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            FakeNativeDaemons.FakeVolume landed = FakeNativeDaemons.volumesOf(betaId).get(volume);
            assertThat(landed).as("step 2: the destination holds the disk's volume").isNotNull();
            assertThat(landed.data).as("step 2: with the contents written on the source")
                .containsEntry("marker", "on-disk");
            assertThat(landed.sizeGb).as("step 2: at its declared size").isEqualTo(2);
            FakeNativeDaemons.FakeWorkload moved = daemonOf(betaId).get(handle);
            assertThat(moved.disks).as("step 2: the moved workload's disk points at it")
                .containsEntry("data", volume);
            assertThat(moved.nics).as("step 2: the extra NIC travelled").containsExactly("lan2");
            assertThat(FakeNativeDaemons.EXTRA_BRIDGES)
                .as("step 2: the destination now holds the bridge the NIC rides")
                .contains(HostModel.nameOf(betaId));
            assertThat(devices.rowsFor(id)).extracting(device -> (String) device.get(InstanceDeviceModel.NAME))
                .as("step 2: the record keeps its device rows")
                .containsExactlyInAnyOrder("data", "lan2");

            // 3. Nothing stays behind on the source: no workload and no disk volume.
            assertThat(daemonOf(alphaId).containsKey(handle)).as("step 3: no source workload").isFalse();
            assertThat(FakeNativeDaemons.volumesOf(alphaId))
                .as("step 3: the source's disk volume went with it (tenant data left behind is the leak)")
                .doesNotContainKey(volume);

            // 4. Destroying the moved workload removes the destination's volume.
            service.destroy(id);
            assertThat(FakeNativeDaemons.volumesOf(betaId)).as("step 4: destroy removes the moved disk")
                .doesNotContainKey(volume);
        });
    }

    @Test
    void refusalsAreNamedAndLeaveTheWorkloadUntouched() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceMigrations migrations = migrations();
            int id = instanceRecord("refusals", alphaId, FakeNativeDaemons.FakeNativeKind.ID.toString());
            String handle = handleOf(id);
            service.deploy(id);

            // 1. Same host: named refusal, nothing moved.
            assertRefusal(() -> migrations.migrateTo(id, alphaId), "migrate_same_host",
                "step 1: migrating onto the current host refuses");

            // 2. Install media in the drive: the ISO is a volume of THIS host only, so the move is refused BY NAME,
            //    naming the medium, and the workload keeps running exactly where it was.
            Row device = Models.get(InstanceDeviceModel.class).createEmptyRow();
            device.set(InstanceDeviceModel.INSTANCE_ID, id);
            device.set(InstanceDeviceModel.TYPE, InstanceDeviceModel.TYPE_CDROM);
            device.set(InstanceDeviceModel.NAME, "cdrom");
            device.set(InstanceDeviceModel.SOURCE_MEDIA, "debian-13.iso");
            Models.get(InstanceDeviceModel.class).save(device);
            assertRefusal(() -> migrations.migrateTo(id, betaId), "migrate_install_media_present",
                "step 2: a workload with an ISO in its drive is unmovable, by name");
            assertThat(catchThrowable(() -> migrations.migrateTo(id, betaId)))
                .as("step 2: the refusal names the medium in the drive")
                .isInstanceOfSatisfying(Violations.class, violations ->
                    assertThat(violations.all()).anySatisfy(violation ->
                        assertThat(violation.message().args().asMap()).containsEntry("media", "debian-13.iso")));
            assertThat(daemonOf(alphaId).get(handle).running)
                .as("step 2: the refused workload was never stopped")
                .isTrue();
            assertThat(daemonOf(betaId).containsKey(handle))
                .as("step 2: and nothing landed on the destination")
                .isFalse();
            Models.get(InstanceDeviceModel.class).find()
                .where(InstanceDeviceModel.ID.eq(device.get(InstanceDeviceModel.ID)))
                .delete();

            // 3. A driver without whole-instance export/import refuses by name.
            int volumeKind = instanceRecord("no-native", alphaId,
                FakeNativeDaemons.FakeVolumeKind.ID.toString());
            assertRefusal(() -> migrations.migrateTo(volumeKind, betaId),
                "migrate_unsupported",
                "step 3: a non-native driver cannot migrate");

            // 4. A FOREIGN same-named workload on the destination is the handle-
            //    collision hazard: refused, never converged over or deleted.
            FakeNativeDaemons.FakeWorkload stranger = new FakeNativeDaemons.FakeWorkload();
            stranger.ownerModel = InstanceModel.MODEL_ID;
            stranger.ownerId = "999999999";
            stranger.data.put("theirs", "untouchable");
            daemonOf(betaId).put(handle, stranger);
            assertRefusal(() -> migrations.migrateTo(id, betaId),
                "migrate_destination_occupied",
                "step 4: a foreign workload under our handle refuses the migration");
            assertThat(daemonOf(betaId).get(handle).data.get("theirs"))
                .as("step 4: the stranger's data was never touched")
                .isEqualTo("untouchable");
            daemonOf(betaId).remove(handle);

            // 5. A PORT PUBLICATION is a host-scoped reservation (DNS may point at it):
            //    refused by name, before anything is exported, imported or stopped. The
            //    port is added to the STORED settings after the deploy, because the
            //    refusal is about the spec the migration resolves, not about deploying.
            Row published = Models.get(InstanceModel.class).findById(id);
            published.set(InstanceModel.SETTINGS,
                Map.of("image", "fake/image", "container_port", 25577));
            Models.get(InstanceModel.class).save(published);
            FakeNativeDaemons.FakeWorkload before = daemonOf(alphaId).get(handle);
            before.data.put("marker", "still-here");
            before.snapshots.add("nightly-1");
            assertRefusal(() -> migrations.migrateTo(id, betaId), "migrate_publication_present",
                "step 5: a workload holding a host port is unmovable, by name");
            assertThat(daemonOf(alphaId).get(handle).running)
                .as("step 5: nothing was STOPPED -- the source workload still runs")
                .isTrue();
            assertThat(daemonOf(alphaId).get(handle).data)
                .as("step 5: and nothing was EXPORTED out from under it")
                .containsEntry("marker", "still-here");
            assertThat(daemonOf(alphaId).get(handle).snapshots)
                .as("step 5: snapshots included")
                .containsExactly("nightly-1");
            assertThat(daemonOf(betaId).containsKey(handle))
                .as("step 5: nothing was IMPORTED on the destination")
                .isFalse();
            Row afterRefusal = Models.get(InstanceModel.class).findById(id);
            assertThat((Object) afterRefusal.get(InstanceModel.MIGRATE_TARGET_ID))
                .as("step 5: the migration window never opened")
                .isNull();
            assertThat((Object) afterRefusal.get(InstanceModel.HOST_ID))
                .as("step 5: and the record still names the SOURCE host")
                .isEqualTo(alphaId);
            afterRefusal.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
            Models.get(InstanceModel.class).save(afterRefusal);

            // 6. While MIGRATING, deploy and stop refuse (the protected-status gate).
            Row row = Models.get(InstanceModel.class).findById(id);
            row.set(InstanceModel.STATUS, InstanceModel.STATUS_MIGRATING);
            row.set(InstanceModel.MIGRATE_TARGET_ID, betaId);
            Models.get(InstanceModel.class).save(row);
            assertRefusal(() -> service.deploy(id), "instance_busy",
                "step 6: deploy refuses mid-migration");
            assertRefusal(() -> service.stop(id), "instance_busy",
                "step 6: stop refuses mid-migration");
            row.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
            row.set(InstanceModel.MIGRATE_TARGET_ID, null);
            Models.get(InstanceModel.class).save(row);
            service.destroy(id);
            service.destroy(volumeKind);
        });
    }

    @Test
    void anAcceptedImportStillNeedsPresenceAndOwnershipBeforeSourceRemoval() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int id = instanceRecord("uncertain", alphaId, FakeNativeDaemons.FakeNativeKind.ID.toString());
            String handle = handleOf(id);
            service.deploy(id);
            var source = daemonOf(alphaId).get(handle);
            source.data.put("marker", "original");

            // 1. Ownership alone is not presence. The source survives and a known-owned import rolls back.
            InstanceMigrations unseen = new InstanceMigrations(service, step -> {
                if ("imported".equals(step)) {
                    daemonOf(betaId).get(handle).statusUnavailable = true;
                }
            }, (server, bytes) -> {});
            assertRefusal(() -> unseen.migrateTo(id, betaId), "instance_migrate_failed", "step 1: no status");
            assertThat(daemonOf(alphaId).get(handle)).isSameAs(source);
            assertThat(source.running).isTrue();
            assertThat(daemonOf(betaId)).doesNotContainKey(handle);

            // 2. Presence alone is not ownership. Even rollback leaves the foreign workload alone.
            InstanceMigrations overtaken = new InstanceMigrations(service, step -> {
                if ("imported".equals(step)) {
                    daemonOf(betaId).get(handle).ownerId = "999999999";
                }
            }, (server, bytes) -> {});
            assertRefusal(() -> overtaken.migrateTo(id, betaId), "instance_migrate_failed", "step 2: foreign");
            assertThat(daemonOf(betaId).get(handle).ownerId).isEqualTo("999999999");
            assertThat(daemonOf(alphaId).get(handle).data).containsEntry("marker", "original");
            assertThat((Integer) Models.get(InstanceModel.class).findById(id).get(InstanceModel.HOST_ID))
                .isEqualTo(alphaId);
            daemonOf(betaId).remove(handle);

            // 3. A changed source owner after export blocks both teardown and forward recovery.
            String owner = source.ownerId;
            InstanceMigrations displaced = new InstanceMigrations(service, step -> {
                if ("imported".equals(step)) source.ownerId = "999999999";
            }, (server, bytes) -> {});
            assertRefusal(() -> displaced.migrateTo(id, betaId), "instance_migrate_failed", "step 3: source changed");
            InstanceMigrations.recoverInterrupted();
            assertThat(daemonOf(alphaId).get(handle)).isSameAs(source);
            assertThat(source.running).isFalse();
            assertThat(daemonOf(betaId).get(handle).data).containsEntry("marker", "original");
            Row stuck = Models.get(InstanceModel.class).findById(id);
            assertThat((Integer) stuck.get(InstanceModel.HOST_ID)).isEqualTo(alphaId);
            assertThat((String) stuck.get(InstanceModel.STATUS)).isEqualTo(InstanceModel.STATUS_MIGRATING);
            source.ownerId = owner;
            source.statusUnavailable = true;
            InstanceMigrations.recoverInterrupted();
            assertThat(daemonOf(betaId)).containsKey(handle);
            source.statusUnavailable = false;
            InstanceMigrations.recoverInterrupted();
            assertThat(daemonOf(betaId)).doesNotContainKey(handle);
            service.destroy(id);
        });
    }

    @Test
    void killedControllerSettlesBothCrashWindowsWithoutSplitOwnership() {
        Db.run(datasource, () -> {
            int id = instanceRecord("crasher", alphaId, FakeNativeDaemons.FakeNativeKind.ID.toString());
            String handle = handleOf(id);
            new InstanceService().deploy(id);
            daemonOf(alphaId).get(handle).data.put("marker", "precious");

            // 1. Controller dies right after the destination import: both daemons
            //    hold a copy, the record still points at the source.
            Throwable killed = catchThrowable(
                () -> KilledController.migrationsCrashingAt("imported").migrateTo(id, betaId));
            assertThat(killed)
                .as("step 1: the simulated kill escapes the migration's failure net")
                .isInstanceOf(KilledController.Killed.class);
            Row row = Models.get(InstanceModel.class).findById(id);
            assertThat((String) row.get(InstanceModel.STATUS))
                .as("step 1: the record is left mid-migration, exactly like a dead"
                    + " controller leaves it")
                .isEqualTo(InstanceModel.STATUS_MIGRATING);
            assertThat(daemonOf(alphaId).containsKey(handle))
                .as("step 1: source copy present").isTrue();
            assertThat(daemonOf(betaId).containsKey(handle))
                .as("step 1: destination copy present -- the split migration must never leave")
                .isTrue();

            // 2. Boot recovery settles it: the record's host still holds the data,
            //    so the settle ROLLS BACK -- destination copy removed, one owner.
            InstanceMigrations.recoverInterrupted();
            row = Models.get(InstanceModel.class).findById(id);
            assertThat((Object) row.get(InstanceModel.HOST_ID))
                .as("step 2: rollback keeps the record on the source host")
                .isEqualTo(alphaId);
            assertThat((String) row.get(InstanceModel.STATUS))
                .as("step 2: settled STOPPED, never auto-started")
                .isEqualTo(InstanceModel.STATUS_STOPPED);
            assertThat((Object) row.get(InstanceModel.MIGRATE_TARGET_ID))
                .as("step 2: the migration window is closed").isNull();
            assertThat(daemonOf(betaId).containsKey(handle))
                .as("step 2: the destination copy is GONE -- exactly one daemon holds"
                    + " the workload")
                .isFalse();
            assertThat(daemonOf(alphaId).get(handle).data.get("marker"))
                .as("step 2: with the data intact on the surviving copy")
                .isEqualTo("precious");

            // 3. Second window: the controller dies AFTER the source copy is removed
            //    but BEFORE the handoff -- the record points at a host holding nothing.
            Throwable killedLate = catchThrowable(
                () -> KilledController.migrationsCrashingAt("source_removed").migrateTo(id, betaId));
            assertThat(killedLate).isInstanceOf(KilledController.Killed.class);
            assertThat(daemonOf(alphaId).containsKey(handle))
                .as("step 3: source copy already gone").isFalse();
            assertThat(daemonOf(betaId).containsKey(handle))
                .as("step 3: destination holds the only copy").isTrue();

            // 4. Recovery must complete FORWARD here: rolling back would point the
            //    record at a host with nothing and delete the only copy.
            InstanceMigrations.recoverInterrupted();
            row = Models.get(InstanceModel.class).findById(id);
            assertThat((Object) row.get(InstanceModel.HOST_ID))
                .as("step 4: the handoff is completed onto the destination")
                .isEqualTo(betaId);
            assertThat((String) row.get(InstanceModel.STATUS))
                .as("step 4: settled STOPPED").isEqualTo(InstanceModel.STATUS_STOPPED);
            assertThat((Object) row.get(InstanceModel.MIGRATE_TARGET_ID))
                .as("step 4: window closed").isNull();
            assertThat(daemonOf(betaId).get(handle).data.get("marker"))
                .as("step 4: data intact on the completed side")
                .isEqualTo("precious");

            // 5. The settled record deploys normally on its new host.
            new InstanceService().deploy(id);
            assertThat(daemonOf(betaId).get(handle).running)
                .as("step 5: the settled record is operable on the destination")
                .isTrue();
            new InstanceService().destroy(id);
        });
    }

    @Test
    void drainMovesEverythingMovableAndReportsTheRestByName() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceMigrations migrations = migrations();
            int gammaId = HostFixtures.admittedIncusHost("mig-gamma");
            int movable1 = instanceRecord("drain-a", gammaId, FakeNativeDaemons.FakeNativeKind.ID.toString());
            int movable2 = instanceRecord("drain-b", gammaId, FakeNativeDaemons.FakeNativeKind.ID.toString());
            int held = instanceRecord("drain-held", gammaId, FakeNativeDaemons.FakeNativeKind.ID.toString());
            List<Integer> ids = List.of(movable1, movable2, held);
            service.deploy(movable1);
            service.deploy(movable2);
            service.deploy(held);
            // Install media in its drive is the one device that does not travel (the ISO is a volume of this host).
            Row device = Models.get(InstanceDeviceModel.class).createEmptyRow();
            device.set(InstanceDeviceModel.INSTANCE_ID, held);
            device.set(InstanceDeviceModel.TYPE, InstanceDeviceModel.TYPE_CDROM);
            device.set(InstanceDeviceModel.NAME, "cdrom");
            device.set(InstanceDeviceModel.SOURCE_MEDIA, "debian-13.iso");
            Models.get(InstanceDeviceModel.class).save(device);

            // 1. Drain refuses on a host that is not cordoned -- deliberate two-step.
            assertRefusal(() -> migrations.drain(gammaId), "drain_requires_cordon",
                "step 1: drain demands the cordon first");

            // 2. Cordon, then drain: the movable pair moves, the one with install media is
            //    refused BY NAME and left running; the report says INCOMPLETE.
            Row gamma = Models.get(HostModel.class).findById(gammaId);
            gamma.set(HostModel.ADMISSION, HostModel.ADMISSION_CORDONED);
            Models.get(HostModel.class).save(gamma);
            InstanceMigrations.DrainReport report = migrations.drain(gammaId);
            assertThat(report.moved()).as("step 2: both movable workloads moved")
                .hasSize(2);
            assertThat(report.refused())
                .as("step 2: the unmovable one is reported, not skipped")
                .hasSize(1);
            assertThat(report.refused().get(0).name()).isEqualTo("drain-held");
            assertThat(report.refused().get(0).detail())
                .as("step 2: the refusal carries its NAMED reason")
                .contains("debian-13.iso");
            assertThat(report.complete())
                .as("step 2: a drain that left a workload behind says so")
                .isFalse();
            assertThat(daemonOf(gammaId).get(handleOf(held)).running)
                .as("step 2: the refused workload keeps running untouched -- drain is"
                    + " never authority to stop a tenant's workload")
                .isTrue();
            assertThat(ownHandlesOn(gammaId, ids))
                .as("step 2: only the refused workload remains on the source")
                .containsExactly(handleOf(held));
            for (int id : List.of(movable1, movable2)) {
                Row row = Models.get(InstanceModel.class).findById(id);
                assertThat((String) row.get(InstanceModel.STATUS))
                    .as("step 2: a moved workload is RUNNING on its new host")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);
                assertThat(daemonOf((int) row.get(InstanceModel.HOST_ID))
                        .get(handleOf(id)).running).isTrue();
                assertThat((Object) row.get(InstanceModel.HOST_ID))
                    .as("step 2: and its record no longer names the drained host")
                    .isNotEqualTo(gammaId);
            }

            // 2b. The drain is ACCOUNTABLE, and that cannot ride on the plain change capture:
            //     every write a migration makes is a fenced updateAll.
            //     So each MOVED workload carries its own fact naming both hosts, and the
            //     host carries one for the drain -- an INCOMPLETE drain included.
            assertThat(HistoryTestSupport.recordsOptional())
                .as("step 2b: optional history must be recording or this proves nothing")
                .isTrue();
            String gammaName = HostModel.nameOf(gammaId);
            for (int id : List.of(movable1, movable2)) {
                List<RecordedChanges.Recorded> moves = RecordedChanges.withFact(Models.get(InstanceModel.class), id,
                    HohenheimActivityAction.MIGRATED);
                assertThat(moves)
                    .as("step 2b: the move of instance %s is recorded on its own record", id)
                    .isNotEmpty();
                assertThat(moves.get(moves.size() - 1).fact(HohenheimActivityAction.MIGRATED))
                    .as("step 2b: the record must name where the workload came FROM")
                    .containsEntry(HohenheimActivityAction.FROM_KEY, gammaName);
            }
            List<RecordedChanges.Recorded> drains = RecordedChanges.withFact(Models.get(HostModel.class), gammaId,
                HohenheimActivityAction.DRAINED);
            assertThat(drains)
                .as("step 2b: the drain itself is recorded on the host record").isNotEmpty();
            Map<String, Object> drain = drains.get(drains.size() - 1).fact(HohenheimActivityAction.DRAINED);
            assertThat(((Number) drain.get(HohenheimActivityAction.REFUSED_KEY)).intValue())
                .as("step 2b: an incomplete drain must SAY it left something behind").isEqualTo(1);
            assertThat(drain.get(HohenheimActivityAction.COMPLETE_KEY))
                .as("step 2b: and that it is incomplete").isEqualTo(false);

            // 3. Detach the device and drain again: the host ends holding NONE.
            Models.get(InstanceDeviceModel.class).find()
                .where(InstanceDeviceModel.ID.eq(device.get(InstanceDeviceModel.ID)))
                .delete();
            InstanceMigrations.DrainReport second = migrations.drain(gammaId);
            assertThat(second.moved()).hasSize(1);
            assertThat(second.complete())
                .as("step 3: the drained host holds no live instances")
                .isTrue();
            assertThat(ownHandlesOn(gammaId, ids))
                .as("step 3: and its daemon holds none of this test's workloads")
                .isEmpty();

            for (int id : ids) {
                new InstanceService().destroy(id);
            }
        });
    }

    /**
     * The HOST MEMORY LEDGER across a real migration: the charge follows the record on
     * every settle, a destination with no room refuses before anything moves, and a
     * neighbour's booking is never collateral damage.
     *
     * AIDEV-NOTE: this journey exists because the capacity ledger's own test asserted the
     * migration case by SAVING a new server_id -- a shape no production migration takes.
     * The handoff is a fenced updateAll and fires no write hooks, so the hook-based
     * coverage reported a capability nothing implemented: the source kept its charge
     * forever (a drained host read as fully booked and placement then refused it
     * no_placement_capacity, i.e. draining removed a host from the pool permanently) and
     * the destination booked nothing. Drive InstanceMigrations here, never a save().
     */
    @Test
    void aMigrationMovesTheHostMemoryChargeOnEverySettleAndRefusesAFullDestination() {
        Db.run(datasource, () -> {
            // Its OWN pair of hosts: a neighbouring test's live instance would move the
            // very numbers this journey asserts.
            int src = HostFixtures.admittedIncusHost("cap-src");
            int dst = HostFixtures.admittedIncusHost("cap-dst");
            InstanceService service = new InstanceService();
            InstanceMigrations migrations = migrations();

            // 1. A neighbour already lives on the destination, and the workload to move
            //    is booked on the source. Both are the fake kind's 128 MB footprint.
            int neighbour = instanceRecord("cap-neighbour", dst,
                FakeNativeDaemons.FakeNativeKind.ID.toString());
            int mover = instanceRecord("cap-mover", src,
                FakeNativeDaemons.FakeNativeKind.ID.toString());
            assertThat(InstanceCapacity.bookedMbOn(src))
                .as("step 1: the source carries the workload it holds").isEqualTo(128);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 1: the destination carries only its neighbour").isEqualTo(128);

            // 2. The completed migration moves the CHARGE with the record. A source that
            //    kept it would read as fully booked forever.
            service.deploy(mover);
            migrations.migrateTo(mover, dst);
            assertThat((Object) Models.get(InstanceModel.class).findById(mover)
                    .get(InstanceModel.HOST_ID))
                .as("step 2: the record moved").isEqualTo(dst);
            assertThat(InstanceCapacity.bookedMbOn(src))
                .as("step 2: the SOURCE got its 128 MB back -- a drained host that keeps"
                    + " its charge is refused no_placement_capacity forever")
                .isEqualTo(0);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 2: and the destination now carries both workloads")
                .isEqualTo(256);

            // 3. The moved charge is REAL, not a number: destroying the migrated workload
            //    releases exactly its own booking. Releasing against a bucket that never
            //    booked it is what clamps the bucket to zero and wipes every other live
            //    workload's charge on the host -- the neighbour proves it did not.
            service.destroy(mover);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 3: the neighbour's booking survived the migrated workload's"
                    + " destroy, and exactly 128 MB came back")
                .isEqualTo(128);

            // 4. The crash windows settle the ledger too, and while a window is OPEN the
            //    workload is charged on BOTH hosts -- deliberate: its data exists on both,
            //    and booked-twice refuses one placement too many while booked-nowhere
            //    hands the same megabytes out twice.
            int crasher = instanceRecord("cap-crasher", src,
                FakeNativeDaemons.FakeNativeKind.ID.toString());
            service.deploy(crasher);
            assertThat(catchThrowable(
                    () -> KilledController.migrationsCrashingAt("imported").migrateTo(crasher, dst)))
                .as("step 4: the simulated kill leaves the record mid-migration")
                .isInstanceOf(KilledController.Killed.class);
            assertThat(InstanceCapacity.bookedMbOn(src))
                .as("step 4: the source still holds its charge inside the window")
                .isEqualTo(128);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 4: and the destination is booked for the whole window")
                .isEqualTo(256);

            // 5. This settle ROLLS BACK (the source still holds the data), so the window's
            //    destination booking goes back and the source keeps its own.
            InstanceMigrations.recoverInterrupted();
            assertThat((Object) Models.get(InstanceModel.class).findById(crasher)
                    .get(InstanceModel.HOST_ID))
                .as("step 5: the rollback kept the record on the source").isEqualTo(src);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 5: so the destination's window booking was handed back")
                .isEqualTo(128);
            assertThat(InstanceCapacity.bookedMbOn(src))
                .as("step 5: and the source never lost the charge it still holds")
                .isEqualTo(128);

            // 6. The other window settles FORWARD (only the destination holds the data),
            //    and the ledger follows the record there instead.
            assertThat(catchThrowable(
                    () -> KilledController.migrationsCrashingAt("source_removed").migrateTo(crasher, dst)))
                .as("step 6: killed after the source copy was removed")
                .isInstanceOf(KilledController.Killed.class);
            InstanceMigrations.recoverInterrupted();
            assertThat((Object) Models.get(InstanceModel.class).findById(crasher)
                    .get(InstanceModel.HOST_ID))
                .as("step 6: the handoff completed onto the destination").isEqualTo(dst);
            assertThat(InstanceCapacity.bookedMbOn(src))
                .as("step 6: the source released on the completed handoff").isEqualTo(0);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 6: and the destination carries it").isEqualTo(256);
            service.destroy(crasher);

            // 7. A destination with no room REFUSES BY NAME, before a single daemon call:
            //    migrateTo names its own host, so this reservation is the only thing
            //    between an operator's typo and an overbooked machine.
            Integer previousReserve = Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB);
            Double previousRatio = Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Capacity.MEMORY_OVERCOMMIT_RATIO);
            int last = instanceRecord("cap-last", src,
                FakeNativeDaemons.FakeNativeKind.ID.toString());
            service.deploy(last);
            try {
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB, 0);
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Capacity.MEMORY_OVERCOMMIT_RATIO, 1.0);
                // 200 MB of budget, 128 of it already spent by the neighbour.
                HostPreflight.store(HostModel.nameOf(dst), new HostPreflight.Report(
                    List.of(new HostPreflight.Check("daemon",
                            HostPreflight.STATUS_PASS, true, "fake daemon"),
                        new HostPreflight.Check(IncusPreflight.KERNEL_LANE_CHECK,
                            HostPreflight.STATUS_PASS, true, "fake kernel-truth lane")),
                    Map.of("mem_total", 200L * 1024 * 1024), true, Now.instant(), null));
                assertThat(InstanceCapacity.budgetMbOf(
                        Models.get(HostModel.class).findById(dst)))
                    .as("step 7: the destination's budget is the shrunken reading")
                    .isEqualTo(200L);
                assertRefusal(() -> migrations.migrateTo(last, dst), "host_capacity_reached",
                    "step 7: a migration onto a host without the memory refuses BY NAME,"
                        + " not with a 500 and not silently");
                assertThat((Object) Models.get(InstanceModel.class).findById(last)
                        .get(InstanceModel.HOST_ID))
                    .as("step 7: and the workload never left the source").isEqualTo(src);
                assertThat((String) Models.get(InstanceModel.class).findById(last)
                        .get(InstanceModel.STATUS))
                    .as("step 7: the migration window never even opened")
                    .isNotEqualTo(InstanceModel.STATUS_MIGRATING);
                assertThat(daemonOf(dst).containsKey(handleOf(last)))
                    .as("step 7: nothing was stopped, exported or imported")
                    .isFalse();
                assertThat(InstanceCapacity.bookedMbOn(dst))
                    .as("step 7: and the refused reservation spent nothing")
                    .isEqualTo(128);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB, previousReserve);
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Capacity.MEMORY_OVERCOMMIT_RATIO, previousRatio);
            }

            service.destroy(last);
            service.destroy(neighbour);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 7: every booking this journey took was handed back")
                .isEqualTo(0);
            assertThat(InstanceCapacity.bookedMbOn(src))
                .as("step 7: on both hosts").isEqualTo(0);
        });
    }

    /**
     * The migration-window AMOUNT contract: what the window reserved on the destination
     * is exactly what every settle releases, and the writes that could move the row's
     * booked amount inside the window are refused. A window is minutes long and the
     * rebook hook runs on ANY save of a live row, so before this pair of fixes a plain
     * CMS footprint edit mid-window made the settle release a number the window never
     * reserved -- and Quotas.release's floor clamp then ZEROED the destination bucket,
     * wiping every other workload's charge on that host.
     */
    @Test
    void theWindowAmountIsSettledExactlyAndMidWindowFootprintEditsRefuse() {
        Db.run(datasource, () -> {
            int src = HostFixtures.admittedIncusHost("win-src");
            int dst = HostFixtures.admittedIncusHost("win-dst");
            InstanceService service = new InstanceService();

            // 1. A neighbour lives on the destination (its 128 MB booking is the canary
            //    this whole journey protects) and the workload to move sits on the source.
            int neighbour = instanceRecord("win-neighbour", dst,
                FakeNativeDaemons.FakeNativeKind.ID.toString());
            int mover = instanceRecord("win-mover", src,
                FakeNativeDaemons.FakeNativeKind.ID.toString());
            service.deploy(mover);
            assertThat(catchThrowable(
                    () -> KilledController.migrationsCrashingAt("imported").migrateTo(mover, dst)))
                .as("step 1: the simulated kill leaves an OPEN migration window")
                .isInstanceOf(KilledController.Killed.class);
            Row row = Models.get(InstanceModel.class).findById(mover);
            assertThat((String) row.get(InstanceModel.STATUS))
                .as("step 1: mid-window").isEqualTo(InstanceModel.STATUS_MIGRATING);
            assertThat((Integer) row.get(InstanceModel.MIGRATE_RESERVED_MB))
                .as("step 1: the window's reserved amount is STAMPED by the same fenced"
                    + " statement that opened it -- the settle releases this, never a"
                    + " recompute")
                .isEqualTo(128);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 1: the destination carries neighbour + window").isEqualTo(256);

            // 2. ATTACK: the plain CMS-form footprint edit mid-window. Pre-fix this
            //    landed (rebook has no service funnel in front of it), restamped
            //    CAPACITY_MB to 512 and shifted the source bucket -- after which the
            //    rollback settle released 512 against a destination that received 128,
            //    clamping the bucket to 0 and wiping the neighbour's charge.
            Row edited = Models.get(InstanceModel.class).findById(mover);
            edited.set(InstanceModel.SETTINGS,
                Map.of("image", "fake/image", "memory_limit_mb", 512));
            assertRefusal(() -> Models.get(InstanceModel.class).save(edited),
                "instance_busy",
                "step 2: a footprint edit mid-window is REFUSED at the hook level -- the"
                    + " one lane requireOperable cannot guard");
            assertThat(InstanceCapacity.bookedMbOn(src))
                .as("step 2: the refused edit moved nothing on the source").isEqualTo(128);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 2: nor on the destination").isEqualTo(256);
            assertThat((Integer) Models.get(InstanceModel.class).findById(mover)
                    .get(InstanceModel.CAPACITY_MB))
                .as("step 2: and the stamp is untouched").isEqualTo(128);

            // 3. POSITIVE ANCHOR: an amount-neutral edit (a rename) still lands, so the
            //    refusal is about the LEDGER, not a frozen record.
            Row renamed = Models.get(InstanceModel.class).findById(mover);
            renamed.set(InstanceModel.NAME, "win-mover-renamed");
            Models.get(InstanceModel.class).save(renamed);
            assertThat((String) Models.get(InstanceModel.class).findById(mover)
                    .get(InstanceModel.NAME))
                .as("step 3: a rename mid-window is not the hook's business")
                .isEqualTo("win-mover-renamed");

            // 4. Even a stamp that DID drift (hook-free write; the shape a cross-upgrade
            //    kind-footprint change leaves) cannot corrupt the ROLLBACK settle: the
            //    release is the WINDOW's stored 128, so the neighbour survives.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(mover))
                .assign(InstanceModel.CAPACITY_MB, 512).updateAll();
            InstanceMigrations.recoverInterrupted();
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 4: the rollback released EXACTLY the window's 128 -- releasing"
                    + " the drifted stamp instead clamps the bucket to 0 and wipes the"
                    + " neighbour")
                .isEqualTo(128);
            assertThat((Object) Models.get(InstanceModel.class).findById(mover)
                    .get(InstanceModel.MIGRATE_RESERVED_MB))
                .as("step 4: the settled window cleared its stamp").isNull();
            // Undo the simulated drift: stamp and source bucket agree again.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(mover))
                .assign(InstanceModel.CAPACITY_MB, 128).updateAll();

            // 5. The FORWARD settle re-stamps CAPACITY_MB from the window, because from
            //    the handoff on that is what the destination bucket holds for the row.
            assertThat(catchThrowable(
                    () -> KilledController.migrationsCrashingAt("source_removed").migrateTo(mover, dst)))
                .as("step 5: killed after the source copy was removed")
                .isInstanceOf(KilledController.Killed.class);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(mover))
                .assign(InstanceModel.CAPACITY_MB, 512).updateAll();
            InstanceMigrations.recoverInterrupted();
            row = Models.get(InstanceModel.class).findById(mover);
            assertThat((Object) row.get(InstanceModel.HOST_ID))
                .as("step 5: the handoff completed onto the destination").isEqualTo(dst);
            assertThat((Integer) row.get(InstanceModel.CAPACITY_MB))
                .as("step 5: CAPACITY_MB is re-stamped to the WINDOW amount, not left at"
                    + " the drifted number a later release would over-release")
                .isEqualTo(128);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 5: the destination carries neighbour + the handed-over charge")
                .isEqualTo(256);

            // 6. The destroy of the migrated workload hands back exactly its stamp: the
            //    neighbour's booking survives to the end.
            service.destroy(mover);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 6: exactly 128 came back; the neighbour still holds its own")
                .isEqualTo(128);

            // 7. The HOSTLESS variant: a row with NO host was never booked anywhere, so
            //    its handoff must release NOTHING against the implicit local daemon. A
            //    sentinel ON the local host row proves it: pre-fix the handoff released
            //    the hostless row's derived 128 against the local bucket and erased the
            //    sentinel's charge.
            int localId = HostModel.localHostId();
            // The implicit local row defaults to the docker runtime; the fake kind
            // requires incus, and resolve() refuses a runtime mismatch before the
            // ledger question this step exists to ask.
            Row localRow = Models.get(HostModel.class).findById(localId);
            localRow.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
            Models.get(HostModel.class).save(localRow);
            int sentinel = instanceRecord("win-sentinel", localId,
                FakeNativeDaemons.FakeNativeKind.ID.toString());
            assertThat(InstanceCapacity.bookedMbOn(localId))
                .as("step 7: the sentinel holds the local bucket's only charge")
                .isEqualTo(128);
            Row hostless = Models.get(InstanceModel.class).createEmptyRow();
            hostless.set(InstanceModel.NAME, "win-hostless");
            hostless.set(InstanceModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
            hostless.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
            hostless.set(InstanceModel.HOST_ID, null);
            Models.get(InstanceModel.class).save(hostless);
            int hostlessId = hostless.get(InstanceModel.ID);
            assertThat(InstanceCapacity.bookedMbOn(localId))
                .as("step 7: creating the hostless row booked nothing").isEqualTo(128);
            // Plant its workload on the local fake daemon directly (a deploy would drag
            // host admission into a journey that is about the LEDGER).
            FakeNativeDaemons.FakeWorkload planted = new FakeNativeDaemons.FakeWorkload();
            planted.ownerModel = InstanceModel.MODEL_ID;
            planted.ownerId = String.valueOf(hostlessId);
            daemonOf(localId).put(handleOf(hostlessId), planted);
            migrations().migrateTo(hostlessId, dst);
            assertThat(InstanceCapacity.bookedMbOn(localId))
                .as("step 7: the handoff released NOTHING against the local bucket -- the"
                    + " sentinel's charge survives (an unbooked release wiped it pre-fix)")
                .isEqualTo(128);
            Row landed = Models.get(InstanceModel.class).findById(hostlessId);
            assertThat((Object) landed.get(InstanceModel.HOST_ID))
                .as("step 7: the record moved").isEqualTo(dst);
            assertThat((Integer) landed.get(InstanceModel.CAPACITY_MB))
                .as("step 7: and carries the window's stamp, so its future release is"
                    + " exactly what the destination received")
                .isEqualTo(128);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 7: neighbour + the arrived workload").isEqualTo(256);

            // 8. Every booking this journey took goes home.
            service.destroy(hostlessId);
            service.destroy(neighbour);
            HardDeletes.byId(Models.get(InstanceModel.class), sentinel);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 8: the destination ends empty").isEqualTo(0);
            assertThat(InstanceCapacity.bookedMbOn(localId))
                .as("step 8: the local bucket too").isEqualTo(0);
        });
    }

    private static void assertRefusal(Runnable action, String key, String description) {
        assertThat(catchThrowable(action::run))
            .as(description)
            .isInstanceOfSatisfying(Violations.class, violations ->
                assertThat(violations.all()).anySatisfy(violation ->
                    assertThat(violation.message().key()).isEqualTo(key)));
    }

    /**
     * A move decides the guest's storage pool where it lands, in the one place a restore decides it too
     * (InstancePlacement.poolOnArrival): onto a server holding the pool it is kept; onto one whose Incus lacks it the
     * guest is imported naming no pool, so on that server's default, its setting is cleared in the handoff itself, and
     * the move says which pool it was and which it is now.
     */
    @Test
    void aMoveOntoAServerWithoutItsPoolLandsOnThatServersDefaultPool() throws Exception {
        try (FakeIncusSocket lacking = FakeIncusSocket.start(); FakeIncusSocket holding = FakeIncusSocket.start()) {
            lacking.daemon.secondPoolHeld = false;
            Db.run(datasource, () -> {
                InstanceService service = new InstanceService();
                int lackingId = incusServerAt("mig-pool-lacking", lacking.url());
                int holdingId = incusServerAt("mig-pool-holding", holding.url());
                Row row = Models.get(InstanceModel.class).createEmptyRow();
                row.set(InstanceModel.NAME, "pool-mover");
                row.set(InstanceModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
                row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image",
                    GuestStoragePool.SETTING, FakeIncusTransport.SECOND_POOL));
                row.set(InstanceModel.HOST_ID, alphaId);
                Models.get(InstanceModel.class).save(row);
                int id = row.get(InstanceModel.ID);
                try {
                    service.deploy(id);

                    // 1. Onto a server holding the pool: kept, and nothing said.
                    assertThat(migrations().migrateTo(id, holdingId, null)).as("step 1: nothing to say").isEmpty();
                    assertThat(GuestStoragePool.declaredIn(InstanceModel.settingsOf(
                            Models.get(InstanceModel.class).findById(id))))
                        .as("step 1: the pool is kept").isEqualTo(FakeIncusTransport.SECOND_POOL);
                    assertThat(daemonOf(holdingId).get(handleOf(id)).storagePool)
                        .as("step 1: imported onto the pool it names").isEqualTo(FakeIncusTransport.SECOND_POOL);

                    // 2. Onto a server whose Incus lacks it: imported naming no pool, the setting cleared with the
                    //    handoff, and the move says which pool it was and which it is now.
                    List<Microcopy> said = migrations().migrateTo(id, lackingId, null);
                    assertThat(said).as("step 2: the move says the pool changed, and only that").hasSize(1);
                    Microcopy told = said.getFirst();
                    assertThat(told.key()).as("step 2: in its own words").isEqualTo("storage_pool_on_arrival");
                    assertThat(say(told)).as("step 2: naming the pool it was and the one it is now")
                        .contains(FakeIncusTransport.SECOND_POOL).contains("default-pool");
                    Row moved = Models.get(InstanceModel.class).findById(id);
                    assertThat((Object) moved.get(InstanceModel.HOST_ID)).as("step 2: on the new server")
                        .isEqualTo(lackingId);
                    assertThat(InstanceModel.settingsOf(moved)).as("step 2: its setting is cleared")
                        .doesNotContainKey(GuestStoragePool.SETTING);
                    assertThat(daemonOf(lackingId).get(handleOf(id)).storagePool)
                        .as("step 2: imported naming no pool, so on the daemon's default").isNull();
                } finally {
                    service.destroy(id);
                    // The destroy trashes the record, and a server keeping an app in its trash refuses its delete
                    // (server_keeps_trash, 81ad6a76d): the record goes for good first.
                    HardDeletes.byId(Models.get(InstanceModel.class), id);
                    Models.get(HostModel.class).delete(lackingId);
                    Models.get(HostModel.class).delete(holdingId);
                }
            });
        }
    }

    /** @return an admitted Incus server whose daemon answers at {@code url} */
    private static int incusServerAt(String name, String url) {
        int id = HostFixtures.admittedIncusHost(name);
        Row server = Models.get(HostModel.class).findById(id);
        server.set(HostModel.MODE, HostModel.MODE_LOCAL);
        server.set(HostModel.INCUS_URL, url);
        Models.get(HostModel.class).save(server);
        return id;
    }

}
