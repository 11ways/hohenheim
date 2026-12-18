package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.task.ObserveInstanceDisk;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.hohenheim.test.InstanceRowCleanup;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The DECLARATION half of the volume mechanism: where a volume's host path comes from, what
 * a host that cannot deliver one refuses, and what a name is allowed to be.
 *
 * Hermetic: nothing here reaches a filesystem. Every case either derives a path (a pure
 * function) or refuses BEFORE the host is asked -- which is the point of each one, since a
 * refusal that arrives after the deploy already ran is not a refusal.
 */
class InstanceVolumesTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;
    private static String savedDataPath;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        savedDataPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, "/srv/hoh-test");
        Db.run(datasource, HostFixtures::admitLocal);
    }

    @AfterAll
    static void tearDown() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, savedDataPath);
    }

    /**
     * A volume's host path is derived from the OWNER and the name, and the derivation is
     * what keeps it inside the root the container hardening rule checks.
     */
    @Test
    void theHostPathIsDerivedFromTheOwnerAndRefusesAnyNameThatIsNotOne() {
        Db.run(datasource, () -> {
            assertThat(VolumeBackends.volumeRoot())
                .as("step 1: the volume root follows the configured data path")
                .isEqualTo("/srv/hoh-test/volumes");
            assertThat(InstanceVolumes.hostPathFor(7, "home"))
                .as("step 2: a volume lives under <root>/<owner>/<name>")
                .isEqualTo("/srv/hoh-test/volumes/7/home");
            assertThat(InstanceVolumes.rootFor(7))
                .as("step 2: and the owner's whole tree is one directory")
                .isEqualTo("/srv/hoh-test/volumes/7");
            // 2b. A relative data path (the setting's default is the relative "data") still yields an absolute root,
            //     resolved against the working directory: Docker refuses a relative bind source ("mount path must be
            //     absolute"), which is how a deploy on the test environment's "data" failed.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, "data");
            assertThat(VolumeBackends.volumeRoot())
                .as("step 2b: a relative data path gives an absolute root under the working directory")
                .isEqualTo(Path.of("").toAbsolutePath().resolve("data/volumes").toString());
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, "/srv/hoh-test");

            // 2c. An explicit volume root is a place on a host, where nothing could resolve a relative one: refused
            //     in words, and the root in force is unchanged.
            assertThatThrownBy(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, "vols"))
                .as("step 2c: a relative volume root is refused")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(HohenheimSettings.Storage.VOLUME_ROOT_ABSOLUTE.getName());
            assertThat(VolumeBackends.volumeRoot())
                .as("step 2c: the root in force is unchanged").isEqualTo("/srv/hoh-test/volumes");

            // 3. THE containment guarantee. A name is a single path segment; anything that
            //    could climb out of the root is refused HERE, because the hardening rule
            //    downstream can only see the finished path and a symlink would beat it.
            for (String name : new String[] {"..", ".", "", "  ", "a/b", "../etc",
                    "a\\b", "-rf"}) {
                assertThatThrownBy(() -> InstanceVolumes.hostPathFor(7, name))
                    .as("step 3: volume name '" + name + "' is refused")
                    .isInstanceOf(Violations.class)
                    .hasMessageContaining("volume_name_invalid");
            }
        });
    }

    /**
     * An owner with no declared volumes asks the host NOTHING, and one WITH them is refused
     * by name on a host whose backend cannot deliver.
     *
     * AIDEV-NOTE: the empty-declaration fast path is load-bearing, not an optimization. It
     * is what lets an ordinary application deploy on a host with no quota-capable
     * filesystem at all -- the refusal is about the volumes, never about the deploy.
     */
    @Test
    void aHostThatCannotDeliverRefusesByNameAndAnOwnerWithoutVolumesNeverAsks() {
        Db.run(datasource, () -> {
            String local = HostModel.nameOf(HostModel.localHostId());
            setBackend(VolumeBackend.NONE);
            // A REAL owner: instance_volumes.instance_id is an enforced foreign key, so a
            // declaration can only ever be made for an instance that exists.
            int owner = ownerRecord();

            // 1. Nothing declared: no host contact, no refusal, an empty mount set.
            assertThat(InstanceVolumes.mountsFor(owner, local))
                .as("step 1: an owner with no volumes mounts nothing and asks nothing")
                .isEqualTo(Map.of());
            assertThat(InstanceVolumes.snapshotAll(owner, local, "predeploy"))
                .as("step 1: and has nothing to snapshot, on any backend").isEmpty();
            assertThat(InstanceVolumes.hasExclusive(owner))
                .as("step 1: and declares no exclusive volume").isFalse();

            // 2. Declared on a backend that cannot create one: refused BY NAME. A degrading
            //    mkdir here would hand the workload a directory with no quota and no
            //    snapshot, which looks identical until it fills the host's disk.
            InstanceVolumes.declare(owner, "data", "/var/lib/app", 1024L, false);
            assertThatThrownBy(() -> InstanceVolumes.mountsFor(owner, local))
                .as("step 2: a NONE backend refuses to deliver a declared volume")
                .isInstanceOf(Violations.class)
                .hasMessageContaining("volume_backend_unimplemented");

            // 3. And the pre-deploy snapshot refuses SEPARATELY, naming the host: quota
            //    and snapshot are two capabilities and therefore two refusals, and a
            //    backend can lose them independently (a filesystem that caps but does not
            //    snapshot, or one this build simply has no operations for).
            setBackend(HostFixtures.xfs());
            assertThatThrownBy(() -> InstanceVolumes.snapshotAll(owner, local, "predeploy"))
                .as("step 3: a quota-capable backend that cannot snapshot refuses the"
                    + " pre-deploy copy by name")
                .isInstanceOf(Violations.class)
                .hasMessageContaining("volume_no_snapshot_support");

            // 4. An unknown host is its own refusal, never a silent skip.
            assertThatThrownBy(() -> InstanceVolumes.mountsFor(owner, "no-such-host"))
                .as("step 4: an uninventoried host refuses by name")
                .isInstanceOf(Violations.class)
                .hasMessageContaining("volume_host_unknown");

            // 5. The declaration itself is stored with its evidence and its exclusivity.
            Row stored = InstanceVolumes.declaredFor(owner).get(0);
            assertThat(stored.get(InstanceVolumeModel.HOST_PATH))
                .as("step 5: the row records the directory a reclaim would remove")
                .isEqualTo("/srv/hoh-test/volumes/" + owner + "/data");
            InstanceVolumes.declare(owner, "data", "/var/lib/app", 1024L, true);
            assertThat(InstanceVolumes.hasExclusive(owner))
                .as("step 5: re-declaring updates in place and the exclusivity is visible")
                .isTrue();
            assertThat(InstanceVolumes.declaredFor(owner))
                .as("step 5: without minting a second row").hasSize(1);

            setBackend(VolumeBackend.NONE);
            Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.eq(owner)).delete();
            InstanceRowCleanup.delete(owner);
        });
    }

    /**
     * A declaration creates its directory first, so a host that cannot deliver a volume refuses it by name; on one
     * that can, a declaration edit is a partial, versioned operation that keeps the volume's name.
     */
    @Test
    void aDeclarationEditIsPartialVersionedAndKeepsItsName() throws Exception {
        Db.run(datasource, () -> {
            Row unplaced = Models.get(InstanceModel.class).createEmptyRow();
            unplaced.set(InstanceModel.NAME, "volume-no-backend-owner");
            unplaced.set(InstanceModel.KIND, "hohenheim:application");
            unplaced.set(InstanceModel.SETTINGS, Map.of());
            unplaced.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
            unplaced.set(InstanceModel.HOST_ID, HostModel.localHostId());
            Models.get(InstanceModel.class).save(unplaced);
            int unplacedId = unplaced.get(InstanceModel.ID);

            // 0. A host whose volume backend cannot deliver a volume refuses the declaration by name, and no row is
            //    written that no deploy could mount.
            setBackend(VolumeBackend.NONE);
            assertThatThrownBy(() -> OperationPipeline.invoke(OperationRequest.of(VolumeOperations.CREATE,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).form(Map.of("instance_id",
                unplacedId, "name", "nowhere", "container_path", "/nowhere"))))
                .as("step 0: refused").isInstanceOf(Violations.class)
                .satisfies(error -> assertThat(((Violations) error).all().get(0).message().key())
                    .isEqualTo("volume_backend_unimplemented"));
            assertThat(InstanceVolumes.declaredFor(unplacedId)).as("step 0: nothing declared").isEmpty();
            InstanceRowCleanup.delete(unplacedId);
        });
        FakeHostVolumes storage = FakeHostVolumes.install();
        try {
            declarationEdits(storage);
        } finally {
            FakeHostVolumes.uninstall();
        }
    }

    private void declarationEdits(FakeHostVolumes storage) {
        Db.run(datasource, () -> {
            Row owner = Models.get(InstanceModel.class).createEmptyRow();
            owner.set(InstanceModel.NAME, "volume-edit-owner");
            owner.set(InstanceModel.KIND, "hohenheim:application");
            owner.set(InstanceModel.SETTINGS, Map.of());
            owner.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
            owner.set(InstanceModel.HOST_ID, HostModel.localHostId());
            Models.get(InstanceModel.class).save(owner);
            int ownerId = owner.get(InstanceModel.ID);
            var operator = TenantConduits.operator();
            var volumes = Models.get(InstanceVolumeModel.class);

            // 1. Create through the operation: the form coerces the MB quota into bytes.
            var created = OperationPipeline.invoke(OperationRequest.of(VolumeOperations.CREATE,
                CmsPlacementSurface.ADMIN_ACTION).caller(operator).form(Map.of("instance_id", ownerId, "name",
                "journey", "container_path", "/journey", "size_limit_mb", 64, "exclusive", false)));
            Row row = volumes.findById(created.value());
            assertThat(row.get(InstanceVolumeModel.QUOTA_BYTES)).as("step 1: the MB quota is stored as bytes")
                .isEqualTo(64L * 1024L * 1024L);
            int reviewed = row.get(InstanceVolumeModel.VERSION);
            String key = String.valueOf(created.value());

            // 2. A usage observation is bookkeeping, not a declaration edit: the version stays.
            volumes.find().where(InstanceVolumeModel.ID.eq(created.value()))
                .assign(InstanceVolumeModel.USED_BYTES, 17L)
                .assign(InstanceVolumeModel.OBSERVED_AT, Now.instant()).updateAll();
            assertThat(volumes.findById(created.value()).get(InstanceVolumeModel.VERSION))
                .as("step 2: bookkeeping leaves the declaration version alone").isEqualTo(reviewed);

            // 3. A partial update changes the quota and keeps the mount path and the usage.
            OperationPipeline.invoke(OperationRequest.of(VolumeOperations.UPDATE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(operator).subjectKeys(List.of(key)).expectedVersion(reviewed)
                .patch(Map.of("size_limit_mb", 128)));
            Row changed = volumes.findById(created.value());
            assertThat(changed.get(InstanceVolumeModel.QUOTA_BYTES)).as("step 3: the quota edit lands")
                .isEqualTo(128L * 1024L * 1024L);
            assertThat(changed.get(InstanceVolumeModel.CONTAINER_PATH)).as("step 3: the mount path is kept")
                .isEqualTo("/journey");
            assertThat(changed.get(InstanceVolumeModel.USED_BYTES)).as("step 3: the usage is kept").isEqualTo(17L);
            String journeyPath = InstanceVolumes.hostPathFor(ownerId, "journey");
            assertThat(FakeHostVolumes.SEEN).as("step 3: its folder took the new limit at once")
                .contains("quota " + journeyPath + " " + 128L * 1024L * 1024L);

            // 4. The earlier review is stale now, and its refusal keeps the newer quota.
            assertThatThrownBy(() -> OperationPipeline.invoke(OperationRequest.of(VolumeOperations.UPDATE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(operator).subjectKeys(List.of(key))
                .expectedVersion(reviewed).patch(Map.of("size_limit_mb", 256))))
                .as("step 4: a stale edit is refused").isInstanceOf(DomainRefusal.class)
                .satisfies(error -> assertThat(((DomainRefusal) error).reason()).isEqualTo(ZenitRefusalReason.STALE));
            assertThat(volumes.findById(created.value()).get(InstanceVolumeModel.QUOTA_BYTES))
                .as("step 4: the winning edit stays").isEqualTo(128L * 1024L * 1024L);
            assertThat(FakeHostVolumes.SEEN).as("step 4: THE ASSERTION, the stale limit never reached its folder")
                .doesNotContain("quota " + journeyPath + " " + 256L * 1024L * 1024L);

            // 5. A fresh review still cannot rename the volume: the name is its directory.
            assertThatThrownBy(() -> OperationPipeline.invoke(OperationRequest.of(VolumeOperations.UPDATE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(operator).subjectKeys(List.of(key))
                .expectedVersion(changed.get(InstanceVolumeModel.VERSION)).patch(Map.of("name", "renamed"))))
                .as("step 5: the volume name is immutable").isInstanceOf(Violations.class);

            // 5b. (R10 N2) A limit below what its folder holds now, by its backend's own accounting, is refused in
            //     words naming that size before anything is set: the folder would stop writing at once. The stored
            //     limit and the folder's stay. Red on e78d9259: it was taken, and the folder could no longer write.
            Path journeyFolder = storage.directoryOf(HostModel.nameOf(HostModel.localHostId()), journeyPath);
            try {
                Files.write(journeyFolder.resolve("world.dat"), new byte[2 * 1024 * 1024]);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            Row current = volumes.findById(created.value());
            Throwable below = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                    VolumeOperations.UPDATE, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
                .subjectKeys(List.of(key)).expectedVersion(current.get(InstanceVolumeModel.VERSION))
                .patch(Map.of("size_limit_mb", 1))));
            assertThat(below).as("step 5b: THE ASSERTION, refused").isInstanceOf(Violations.class);
            var refusal = ((Violations) below).all().getFirst().message();
            assertThat(List.of(refusal.key(), String.valueOf(refusal.args().get("used")),
                    String.valueOf(refusal.args().get("limit"))))
                .as("step 5b: naming the size the folder holds and the limit asked")
                .containsExactly("volume_limit_below_used", String.valueOf(2L * 1024 * 1024),
                    String.valueOf(1024L * 1024));
            assertThat(volumes.findById(created.value()).get(InstanceVolumeModel.QUOTA_BYTES))
                .as("step 5b: the stored limit stays").isEqualTo(128L * 1024L * 1024L);
            assertThat(FakeHostVolumes.SEEN).as("step 5b: and its folder never took the lower one")
                .doesNotContain("quota " + journeyPath + " " + 1024L * 1024L);

            // 5c. (R12 B2) On a fresh volume root its storage counts nothing yet: the lower limit switches the
            //     folder's accounting on through the limit's own verb, keeping the limit it holds, and is judged on
            //     the count. Red on eb5e8894: an uncounted folder took the limit, which locked a running world.
            FakeHostVolumes.accounting = FakeHostVolumes.Accounting.OFF;
            FakeHostVolumes.SEEN.clear();
            Throwable uncounted = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                    VolumeOperations.UPDATE, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
                .subjectKeys(List.of(key)).expectedVersion(current.get(InstanceVolumeModel.VERSION))
                .patch(Map.of("size_limit_mb", 1))));
            assertThat(uncounted).as("step 5c: THE ASSERTION, refused once counted").isInstanceOf(Violations.class);
            var counted = ((Violations) uncounted).all().getFirst().message();
            assertThat(List.of(counted.key(), String.valueOf(counted.args().get("used"))))
                .as("step 5c: naming the size it was counted at")
                .containsExactly("volume_limit_below_used", String.valueOf(2L * 1024 * 1024));
            assertThat(FakeHostVolumes.SEEN).as("step 5c: its accounting was switched on keeping the limit it holds")
                .contains("quota " + journeyPath + " " + 128L * 1024L * 1024L)
                .doesNotContain("quota " + journeyPath + " " + 1024L * 1024L);

            // 5d. Storage that cannot count it yet refuses in words, never takes the limit.
            FakeHostVolumes.accounting = FakeHostVolumes.Accounting.OFF_NEVER_COUNTS;
            Throwable unknown = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                    VolumeOperations.UPDATE, CmsPlacementSurface.ADMIN_ACTION).caller(operator)
                .subjectKeys(List.of(key)).expectedVersion(current.get(InstanceVolumeModel.VERSION))
                .patch(Map.of("size_limit_mb", 1))));
            FakeHostVolumes.accounting = FakeHostVolumes.Accounting.ON;
            assertThat(unknown).as("step 5d: refused").isInstanceOf(Violations.class);
            assertThat(MicrocopyText.say(((Violations) unknown).all().getFirst().message()))
                .as("step 5d: THE ASSERTION, saying its use is not known yet and nothing changed")
                .contains("journey").contains("not known yet").contains("Nothing was changed");
            assertThat(volumes.findById(created.value()).get(InstanceVolumeModel.QUOTA_BYTES))
                .as("step 5d: the stored limit stays").isEqualTo(128L * 1024L * 1024L);

            int changesBeforeMeasures = RecordedChanges.of(volumes, created.value()).size();
            assertThat(changesBeforeMeasures).as("step 5e: the volume's history records (its creation, its edits)")
                .isPositive();

            // 5e. (R10 Q7) The disk sweep records what the folder holds by its backend's own accounting, so its read
            //     says its use against its limit instead of "not measured yet", and never measures a disk itself.
            //     Red on eb5e8894: nothing measured a folder, its read kept step 2's stored 17 bytes.
            ObserveInstanceDisk.sweep();
            Row measured = volumes.findById(created.value());
            assertThat(List.of(String.valueOf((Object) measured.get(InstanceVolumeModel.USED_BYTES)),
                    measured.get(InstanceVolumeModel.OBSERVED_AT) != null))
                .as("step 5e: THE ASSERTION, its use stored as its storage counts it")
                .containsExactly(String.valueOf(2L * 1024 * 1024), true);
            assertThat(MicrocopyText.say(InstanceVolumes.useWords(measured))).as("step 5e: its read says it")
                .doesNotContain("not measured");

            // 5f. (R13 N3) A delete through Hohenheim measures the app's folders again at its end (FileVerbs: delete,
            //     unpack, pack), so a read never keeps the use of what it removed until the next sweep. Red on
            //     fee07841a: the read kept a 2.4 GB archive's size after its delete for the rest of the rehearsal.
            try {
                Files.delete(journeyFolder.resolve("world.dat"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            FileRoot.app(ownerId).measureAgain();
            assertThat((Long) volumes.findById(created.value()).get(InstanceVolumeModel.USED_BYTES))
                .as("step 5f: THE ASSERTION, its use measured again").isZero();

            // 5g. (2026-12-18) A measure is no change a person reads: neither the sweep (5e) nor the measure after a
            //     delete (5f) records a history line, though both changed the stored use. Red before: every sweep
            //     wrote "System changed <folder>" on the app's history, one line per folder every ten minutes.
            assertThat(RecordedChanges.of(volumes, created.value())).as("step 5g: THE ASSERTION, no change recorded")
                .hasSize(changesBeforeMeasures);

            // 6. A volume declared overwritten in place (no copy-on-write) on a btrfs host: its folder is made so
            //    before its first file, and its read and row say it.
            setBackend(HostFixtures.btrfs());
            String local = HostModel.nameOf(HostModel.localHostId());
            var database = OperationPipeline.invoke(OperationRequest.of(VolumeOperations.CREATE,
                CmsPlacementSurface.ADMIN_ACTION).caller(operator).form(Map.of("instance_id", ownerId, "name",
                "pgdata", "container_path", "/var/lib/postgresql/data", "in_place", true)));
            Row inPlace = volumes.findById(database.value());
            assertThat((Boolean) inPlace.get(InstanceVolumeModel.IN_PLACE)).as("step 6: the mark is stored").isTrue();
            assertThat(FakeHostVolumes.madeInPlaceEmpty(local, InstanceVolumes.hostPathFor(ownerId, "pgdata")))
                .as("step 6: THE ASSERTION, the host made its folder overwritten in place while it held nothing")
                .isTrue();
            assertThat(FakeHostVolumes.madeInPlaceEmpty(local, InstanceVolumes.hostPathFor(ownerId, "journey")))
                .as("step 6: a volume not declared so is copied on write").isFalse();

            // 7. Its mark cannot change on the volume: the words say to make a new volume and copy. Another edit of
            //    it keeps the mark.
            String inPlaceKey = String.valueOf(database.value());
            Throwable fixed = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(VolumeOperations.UPDATE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(operator).subjectKeys(List.of(inPlaceKey))
                .expectedVersion(inPlace.get(InstanceVolumeModel.VERSION)).patch(Map.of("in_place", false))));
            assertThat(MicrocopyText.say(((Violations) fixed).all().getFirst().message()))
                .as("step 7: refused in words saying what to do").contains("pgdata")
                .contains("Make a new volume").contains("copy the files");
            OperationPipeline.invoke(OperationRequest.of(VolumeOperations.UPDATE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(operator).subjectKeys(List.of(inPlaceKey))
                .expectedVersion(inPlace.get(InstanceVolumeModel.VERSION)).patch(Map.of("size_limit_mb", 32)));
            assertThat((Boolean) volumes.findById(database.value()).get(InstanceVolumeModel.IN_PLACE))
                .as("step 7: a size edit keeps the mark").isTrue();

            // 8. On a host whose volume root is ZFS, which copies every write, it is refused by name before any folder
            //    is made, never silently made copy-on-write.
            setBackend(HostFixtures.zfs());
            Throwable zfs = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(VolumeOperations.CREATE,
                CmsPlacementSurface.ADMIN_ACTION).caller(operator).form(Map.of("instance_id", ownerId, "name",
                "zfsdata", "container_path", "/zfsdata", "in_place", true))));
            assertThat(((Violations) zfs).all().getFirst().message().key())
                .as("step 8: refused by name").isEqualTo("volume_in_place_unsupported");
            assertThat(MicrocopyText.say(((Violations) zfs).all().getFirst().message()))
                .as("step 8: naming the host and why").contains(local).contains("copies every write");
            assertThat(InstanceVolumes.declaredPaths(ownerId)).as("step 8: nothing declared")
                .doesNotContainKey("zfsdata");
            assertThat(FakeHostVolumes.IN_PLACE).as("step 8: and nothing made").doesNotContainKey(local + ":"
                + InstanceVolumes.hostPathFor(ownerId, "zfsdata"));

            // 9. A crash between making a folder and marking it left it copy-on-write: its next materialise asks the
            //    host again, and the EMPTY folder gets its mark then.
            setBackend(HostFixtures.btrfs());
            String pgdata = InstanceVolumes.hostPathFor(ownerId, "pgdata");
            FakeHostVolumes.IN_PLACE.remove(local + ":" + pgdata);
            InstanceVolumes.materializeAll(ownerId, local, null);
            assertThat(FakeHostVolumes.madeInPlaceEmpty(local, pgdata))
                .as("step 9: THE ASSERTION, the empty folder is marked at the next materialise").isTrue();

            // 10. One that already holds files without the mark cannot get it: refused in words naming the volume and
            //     what to do, its files left as they are.
            writeFile(storage.directoryOf(local, pgdata).resolve("PG_VERSION"));
            FakeHostVolumes.IN_PLACE.remove(local + ":" + pgdata);
            Throwable lost = catchThrowable(() -> InstanceVolumes.materializeAll(ownerId, local, null));
            assertThat(((Violations) lost).all().getFirst().message().key())
                .as("step 10: refused by name").isEqualTo("volume_in_place_lost");
            assertThat(MicrocopyText.say(((Violations) lost).all().getFirst().message()))
                .as("step 10: naming the volume and what to do").contains("pgdata")
                .contains("make a new volume and copy its files into it");
            assertThat(storage.directoryOf(local, pgdata).resolve("PG_VERSION"))
                .as("step 10: its files kept").exists();
            volumes.find().where(InstanceVolumeModel.ID.eq(database.value())).delete();

            // 11. A KIND's statement is a preference: a database engine's folder on ZFS is made the backend's way, never
            //     refused, and said to copy on write; on btrfs it is marked before the engine's first file.
            int engineId = engineInstance();
            String engineData = InstanceVolumes.hostPathFor(engineId, DatabaseContainerKind.DATA_FOLDER);
            setBackend(HostFixtures.zfs());
            assertThat(InstanceVolumes.materializeAll(engineId, local, null).made())
                .as("step 11: made on ZFS, not refused").containsKey(DatabaseContainerKind.DATA_FOLDER);
            assertThat(FakeHostVolumes.IN_PLACE).as("step 11: and not marked there")
                .doesNotContainKey(local + ":" + engineData);
            assertThat(MicrocopyText.say(Objects.requireNonNull(InstanceVolumes.inPlaceWords(false,
                    new DatabaseContainerKind().volumesOverwrittenInPlace(), HostFixtures.zfs()))))
                .as("step 11: its read says the host's storage always copies on write")
                .contains("always copies on write");
            storage.forHost(Models.get(HostModel.class).findById(HostModel.localHostId())).destroy(engineData);
            setBackend(HostFixtures.btrfs());
            InstanceVolumes.materializeAll(engineId, local, null);
            assertThat(FakeHostVolumes.madeInPlaceEmpty(local, engineData))
                .as("step 11: THE ASSERTION, on btrfs the engine's folder is marked while it holds nothing").isTrue();
            assertThat((Boolean) InstanceVolumes.declaredFor(engineId).getFirst().get(InstanceVolumeModel.IN_PLACE))
                .as("step 11: the preference is the kind's, never written as the declaration's own mark").isFalse();
            // (R18B P7) A read's in_place states the folder as it is written, agreeing with its folder line: the
            //     kind's preference on btrfs makes it true while the stored mark stays false.
            assertThat(InstanceVolumes.overwrittenInPlace(InstanceVolumes.declaredFor(engineId).getFirst(),
                    new DatabaseContainerKind().volumesOverwrittenInPlace(),
                    Models.get(HostModel.class).findById(HostModel.localHostId())))
                .as("step 11: THE ASSERTION, in_place reads true beside \"Overwritten in place\"").isTrue();
            volumes.find().where(InstanceVolumeModel.INSTANCE_ID.eq(engineId)).delete();

            // 12. (I1a) A folder whose declaration names an owner is made given to it (its group the user's own when
            //     none is named), is not given again while it stands, and is given again when a deploy's materialise
            //     makes it anew: the folder itself only, never what it holds.
            OperationPipeline.invoke(OperationRequest.of(VolumeOperations.CREATE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(operator).form(Map.of("instance_id", ownerId, "name", "media", "container_path", "/media",
                    "owner_uid", 911)));
            String media = InstanceVolumes.hostPathFor(ownerId, "media");
            String given = "own " + media + " 911:911";
            assertThat(FakeHostVolumes.SEEN.stream().filter(given::equals).count())
                .as("step 12: made given to its user, its group the user's own").isEqualTo(1L);
            InstanceVolumes.materializeAll(ownerId, local, null);
            assertThat(FakeHostVolumes.SEEN.stream().filter(given::equals).count())
                .as("step 12: a folder standing is not given again").isEqualTo(1L);
            storage.forHost(Models.get(HostModel.class).findById(HostModel.localHostId())).destroy(media);
            assertThat(InstanceVolumes.materializeAll(ownerId, local, null).made()).as("step 12: made anew")
                .containsKey("media");
            assertThat(FakeHostVolumes.SEEN.stream().filter(given::equals).count())
                .as("step 12: THE ASSERTION, given again as it is made anew").isEqualTo(2L);
            setBackend(VolumeBackend.NONE);

            volumes.find().where(InstanceVolumeModel.INSTANCE_ID.eq(ownerId)).delete();
            InstanceRowCleanup.delete(ownerId);
        });
    }

    /** A bare instance row that owns the volume declarations; nothing is deployed. */
    private static int ownerRecord() {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "volume-owner");
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static void setBackend(VolumeBackend backend) {
        HostFixtures.setVolumeRootKind(HostModel.localHostId(), backend);
    }

    private static void writeFile(Path file) {
        try {
            Files.writeString(file, "17\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @return a shared database engine's instance, as its tier plants it: its data a declared folder */
    private static int engineInstance() {
        Row engine = Models.get(DatabaseEngineModel.class).createEmptyRow();
        engine.set(DatabaseEngineModel.NAME, "volume-engine");
        engine.set(DatabaseEngineModel.ENGINE, ManagedDatabase.Engine.POSTGRES.token());
        engine.set(DatabaseEngineModel.ROOT_USER, "root");
        engine.set(DatabaseEngineModel.ROOT_PASSWORD, "volume-engine-root-1");
        engine.set(DatabaseEngineModel.HOST_ID, HostModel.localHostId());
        engine.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseEngineModel.class).save(engine);
        EngineHandles.plantEngine(engine.get(DatabaseEngineModel.ID), "volume-engine", "postgres",
            InstanceModel.STATUS_STOPPED);
        return DatabaseInstances.ownedBy(EngineHost.ofEngine(engine)).get(InstanceModel.ID);
    }
}
