package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.model.InstanceLinkModel;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.model.GameDomainModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Cold migration over the VOLUME transport (the Docker tier's shape): the declared
 * volumes' data moves with the record, destination debris is removed before the restore
 * ever merges over it, source volumes do not survive the move, the game-pair and
 * publication locks refuse BY NAME on the surface and at submit, and a killed controller
 * settles both crash windows without split ownership -- volumes included.
 *
 * AIDEV-NOTE: pre-fix (2026-08-12) every step here was refused migrate_unsupported:
 * migration demanded NativeSnapshotSupport on both ends, which only Incus implements,
 * so no Docker workload could move at all. The fake volume kind mirrors the Docker
 * driver's load-bearing semantics -- create reuses an existing volume, destroy keeps
 * volumes, restore MERGES, removeVolumesForRestore refuses a foreign volume -- because
 * those are exactly the behaviours the transport must compensate for.
 */
class InstanceVolumeMigrationTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        FakeNativeDaemons.register();
    }

    /** A volume-kind instance with two declared logical volumes. */
    private static int volumeInstance(String name, int serverId) {
        return volumeInstance(name, serverId, "fake/image");
    }

    /** A volume-kind instance of that image with two declared logical volumes. */
    private static int volumeInstance(String name, int serverId, String image) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeNativeDaemons.FakeVolumeSnapshotKind.ID.toString());
        row.set(InstanceModel.SETTINGS, Map.of("image", image,
            "volumes", Map.of("data", "/var/data", "world", "/srv/world")));
        row.set(InstanceModel.HOST_ID, serverId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static InstanceMigrations migrations() {
        return new InstanceMigrations(new InstanceService(), step -> {},
            (serverId, bytes) -> {});
    }

    private static FakeNativeDaemons.FakeVolume volumeOn(int serverId, int instanceId,
                                                         String logical) {
        return FakeNativeDaemons.volumesOf(serverId)
            .get(FakeNativeDaemons.volumeNameOf(instanceId, logical));
    }

    /** @return each declared folder of the instance by name, with the area its row names */
    private static Map<String, Integer> areasOf(int instanceId) {
        Map<String, Integer> areas = new HashMap<>();
        for (Row folder : InstanceVolumes.declaredFor(instanceId)) {
            areas.put(folder.get(InstanceVolumeModel.NAME), folder.get(InstanceVolumeModel.AREA_ID));
        }
        return areas;
    }

    @Test
    void coldVolumeMigrationMovesDataOwnershipAndTheChargeInOneDirection() {
        Db.run(datasource, () -> {
            int src = HostFixtures.admittedIncusHost("vmig-src");
            int dst = HostFixtures.admittedIncusHost("vmig-dst");
            InstanceService service = new InstanceService();
            // The image keeps a volume at /var/cache beside the declared ones: the app's data as they are (SF2e).
            FakeNativeDaemons.IMAGE_VOLUMES.put("fake/kept-image", List.of("/var/cache"));
            int id = volumeInstance("vol-mover", src, "fake/kept-image");
            String handle = FakeNativeDaemons.handleOf(id);
            String cache = DockerInstanceRuntime.keptImageLogical("/var/cache");

            // 1. Deploy on the source and give ALL THREE volumes distinguishable state.
            assertThat(service.deploy(id).state())
                .as("step 1: the workload deploys and runs on the source host")
                .isEqualTo(ContainerState.RUNNING);
            volumeOn(src, id, "data").data.put("marker", "v1");
            volumeOn(src, id, "world").data.put("level", "overworld");
            volumeOn(src, id, cache).data.put("warm", "cache-v1");
            assertThat(InstanceCapacity.bookedMbOn(src))
                .as("step 1: the source carries the workload's 128 MB charge")
                .isEqualTo(128);

            // 2. ATTACK SETUP: containerless volume DEBRIS on the destination -- an
            //    earlier attempt's leftover that the container-claim pre-flight cannot
            //    see. Docker create() silently REUSES an existing volume and a tar
            //    restore MERGES, so without the transport's pre-restore removal the
            //    stale key below survives into the "successfully" migrated workload.
            FakeNativeDaemons.FakeVolume stale = new FakeNativeDaemons.FakeVolume();
            stale.ownerModel = InstanceModel.MODEL_ID;
            stale.ownerId = String.valueOf(id);
            stale.data.put("stale", "from-a-previous-attempt");
            FakeNativeDaemons.volumesOf(dst)
                .put(FakeNativeDaemons.volumeNameOf(id, "data"), stale);

            // 3. Migrate: one call moves record, volume data and the memory charge. The destination's image of the
            //    same tag is another build (pulled at another time): the record pins what its copy there runs, at
            //    the handoff. Red before 2026-12-09: the destination's create pinned it fenced to a host the record
            //    was not on yet, and the move failed fenced-out after its import.
            assertThat((Object) Models.get(InstanceModel.class).findById(id).get(InstanceModel.IMAGE_FINGERPRINT))
                .as("step 3: the source's build is pinned").isEqualTo("fake-fingerprint");
            FakeNativeDaemons.IMAGE_BUILDS.put(HostModel.nameOf(dst), "newer");
            try {
                migrations().migrateTo(id, dst);
            } finally {
                FakeNativeDaemons.IMAGE_BUILDS.remove(HostModel.nameOf(dst));
            }
            Row row = Models.get(InstanceModel.class).findById(id);
            assertThat((Object) row.get(InstanceModel.HOST_ID))
                .as("step 3: the record names the DESTINATION host").isEqualTo(dst);
            assertThat((Object) row.get(InstanceModel.MIGRATE_TARGET_ID))
                .as("step 3: the migration window is closed").isNull();
            assertThat((String) row.get(InstanceModel.STATUS))
                .as("step 3: a workload that was running is running again")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            assertThat((Object) row.get(InstanceModel.IMAGE_FINGERPRINT))
                .as("step 3: THE ASSERTION, the record pins the build its copy runs there")
                .isEqualTo("fake-fingerprint-newer");

            // 4. Exactly one daemon holds the workload AND its volumes.
            assertThat(FakeNativeDaemons.daemonOf(src).containsKey(handle))
                .as("step 4: the source daemon holds no container under the handle")
                .isFalse();
            assertThat(volumeOn(src, id, "data"))
                .as("step 4: the source daemon holds NO leftover data volume -- tenant"
                    + " data left behind is debris a later move back would merge over")
                .isNull();
            assertThat(volumeOn(src, id, "world"))
                .as("step 4: nor the world volume").isNull();
            assertThat(FakeNativeDaemons.daemonOf(dst).get(handle).running)
                .as("step 4: the destination container runs").isTrue();
            assertThat(volumeOn(dst, id, "data").data)
                .as("step 4: the data volume arrived intact AND carries none of the"
                    + " stale debris -- a merge over the leftover is the lie shaped"
                    + " like a success")
                .containsEntry("marker", "v1")
                .doesNotContainKey("stale");
            assertThat(volumeOn(dst, id, "world").data)
                .as("step 4: the second volume arrived too")
                .containsEntry("level", "overworld");
            assertThat(volumeOn(dst, id, cache).data)
                .as("step 4: THE ASSERTION, the volume its image keeps arrived with its data (SF2e)")
                .containsEntry("warm", "cache-v1");
            assertThat(volumeOn(src, id, cache))
                .as("step 4: THE ASSERTION, and the source's went only as the move's cleanup of its volumes")
                .isNull();

            // 5. The memory charge moved with the record.
            assertThat(InstanceCapacity.bookedMbOn(src))
                .as("step 5: the source got its charge back").isEqualTo(0);
            assertThat(InstanceCapacity.bookedMbOn(dst))
                .as("step 5: the destination carries it now").isEqualTo(128);

            // 6. A move back to a server whose daemon reports no image identity clears the pin: the record never names
            //    a build the copy it runs does not have.
            FakeNativeDaemons.IMAGE_UNREPORTED.add(HostModel.nameOf(src));
            try {
                migrations().migrateTo(id, src);
            } finally {
                FakeNativeDaemons.IMAGE_UNREPORTED.remove(HostModel.nameOf(src));
            }
            Row back = Models.get(InstanceModel.class).findById(id);
            assertThat((Object) back.get(InstanceModel.HOST_ID))
                .as("step 6: the record names the source host again").isEqualTo(src);
            assertThat((Object) back.get(InstanceModel.IMAGE_FINGERPRINT))
                .as("step 6: THE ASSERTION, no build is pinned where none is reported").isNull();

            // 7. The moved workload is operable on its new host.
            service.stop(id);
            assertThat(FakeNativeDaemons.daemonOf(src).get(handle).running)
                .as("step 7: a post-move stop lands on the source daemon again")
                .isFalse();
            service.destroy(id);
            assertThat(InstanceCapacity.bookedMbOn(src))
                .as("step 7: destroy hands the charge back").isEqualTo(0);
        });
    }

    @Test
    void thePairAndPublicationLocksRefuseByNameAndReachTheSurvey() {
        Db.run(datasource, () -> {
            int src = HostFixtures.admittedIncusHost("vref-src");
            int dst = HostFixtures.admittedIncusHost("vref-dst");
            InstanceService service = new InstanceService();
            int backend = volumeInstance("vol-backend", src);
            int proxy = volumeInstance("vol-proxy", src);
            String backendHandle = FakeNativeDaemons.handleOf(backend);
            service.deploy(backend);
            volumeOn(src, backend, "data").data.put("marker", "precious");

            // 1. Baseline: an unpaired volume-kind workload IS eligible -- the exact
            //    product claim that was false pre-fix (everything Docker-shaped was
            //    refused migrate_unsupported).
            InstanceMigrations.Destination baseline = destinationFor(backend, dst);
            assertThat(baseline.eligible())
                .withFailMessage("step 1: a plain volume-kind workload must be an"
                    + " ELIGIBLE migration source; refusal was '%s'", baseline.refusal())
                .isTrue();

            // 2. A game-domain mapping makes the pair a unit: the SURVEY names the
            //    refusal beside every destination.
            Row mapping = Models.get(GameDomainModel.class).createEmptyRow();
            mapping.set(GameDomainModel.SITE_DOMAIN_ID, 999999);
            mapping.set(GameDomainModel.BACKEND_INSTANCE_ID, backend);
            mapping.set(GameDomainModel.PROXY_INSTANCE_ID, proxy);
            mapping.set(GameDomainModel.ENABLED, true);
            Models.get(GameDomainModel.class).save(mapping);
            InstanceMigrations.Destination paired = destinationFor(backend, dst);
            assertThat(paired.eligible())
                .as("step 2: a paired backend is ineligible on the survey").isFalse();
            assertThat(paired.refusal().key())
                .as("step 2: and the survey names the PAIR as the reason")
                .isEqualTo("migrate_game_paired");
            InstanceMigrations.Destination pairedProxy = destinationFor(proxy, dst);
            assertThat(pairedProxy.refusal().key())
                .as("step 2: the PROXY side of the pair is locked by the same name")
                .isEqualTo("migrate_game_paired");

            // 3. Submit refuses the same way, and the workload is untouched: moving
            //    the backend alone would break the host-local link network the create
            //    path itself refuses cross-host.
            assertRefusal(() -> migrations().migrateTo(backend, dst),
                "migrate_game_paired",
                "step 3: migrating a paired backend refuses BY NAME");
            assertThat(FakeNativeDaemons.daemonOf(src).get(backendHandle).running)
                .as("step 3: the refused workload was never stopped").isTrue();
            assertThat(FakeNativeDaemons.daemonOf(dst).containsKey(backendHandle))
                .as("step 3: nothing landed on the destination").isFalse();
            assertThat(volumeOn(src, backend, "data").data)
                .as("step 3: and the source data was never captured out from under it")
                .containsEntry("marker", "precious");

            // 4. Severing the mapping is the operator's explicit unlock: the same
            //    move now succeeds -- the refusal was about the PAIR, not the kind. An app link of the two rides a
            //    link network of one server just the same, so it locks both sides by its own name, on the survey and
            //    at submit, until it is removed too.
            Models.get(GameDomainModel.class).find()
                .where(GameDomainModel.ID.eq(mapping.get(GameDomainModel.ID)))
                .delete();
            Row link = Models.get(InstanceLinkModel.class).createEmptyRow();
            link.set(InstanceLinkModel.INSTANCE_ID, proxy);
            link.set(InstanceLinkModel.TARGET_INSTANCE_ID, backend);
            link.set(InstanceLinkModel.PORTS, "25565/tcp");
            Models.get(InstanceLinkModel.class).save(link);
            assertThat(destinationFor(backend, dst).refusal().key())
                .as("step 4: the survey names the app link beside the destination").isEqualTo("migrate_app_linked");
            assertThat(destinationFor(proxy, dst).refusal().key())
                .as("step 4: the reaching side is locked by the same name").isEqualTo("migrate_app_linked");
            assertRefusal(() -> migrations().migrateTo(backend, dst), "migrate_app_linked",
                "step 4: moving a linked app alone is refused by name");
            assertThat((Object) Models.get(InstanceModel.class).findById(backend).get(InstanceModel.HOST_ID))
                .as("step 4: the refused app stays where it was").isEqualTo(src);
            Models.get(InstanceLinkModel.class).delete(link);
            migrations().migrateTo(backend, dst);
            assertThat((Object) Models.get(InstanceModel.class).findById(backend)
                    .get(InstanceModel.HOST_ID))
                .as("step 4: the unpaired backend moved").isEqualTo(dst);
            assertThat(volumeOn(dst, backend, "data").data)
                .as("step 4: with its data").containsEntry("marker", "precious");

            // 5. A held publication refuses by name on the survey AND at submit: the
            //    published host port is a host-scoped claim DNS may point at.
            Row published = Models.get(InstanceModel.class).findById(proxy);
            published.set(InstanceModel.SETTINGS, Map.of("image", "fake/image",
                "volumes", Map.of("data", "/var/data", "world", "/srv/world"),
                "container_port", 25577));
            Models.get(InstanceModel.class).save(published);
            InstanceMigrations.Destination portHeld = destinationFor(proxy, dst);
            assertThat(portHeld.eligible())
                .as("step 5: a publishing workload is ineligible on the survey")
                .isFalse();
            assertThat(portHeld.refusal().key())
                .as("step 5: named as the publication, not a generic no")
                .isEqualTo("migrate_publication_present");
            assertRefusal(() -> migrations().migrateTo(proxy, dst),
                "migrate_publication_present",
                "step 5: submit refuses the publication by the same name");

            service.destroy(backend);
            service.destroy(proxy);
        });
    }

    @Test
    void sourceVolumesSurviveAnUnverifiedImportUntilRecoveryCanSettleIt() {
        Db.run(datasource, () -> {
            int src = HostFixtures.admittedIncusHost("uncertain-src");
            int dst = HostFixtures.admittedIncusHost("uncertain-dst");
            InstanceService service = new InstanceService();
            int id = volumeInstance("vol-uncertain", src);
            String handle = FakeNativeDaemons.handleOf(id);
            service.deploy(id);
            volumeOn(src, id, "data").data.put("marker", "original");

            // 1. The target accepts the restore but cannot be inspected, even by the in-process settle.
            InstanceMigrations interrupted = new InstanceMigrations(service, step -> {
                if ("imported".equals(step)) {
                    var copy = FakeNativeDaemons.daemonOf(dst).get(handle);
                    copy.statusUnavailable = true;
                    copy.claimUnavailable = true;
                }
            }, (server, bytes) -> {});
            assertRefusal(() -> interrupted.migrateTo(id, dst), "instance_migrate_failed", "step 1: unknown");
            assertThat(FakeNativeDaemons.daemonOf(src)).containsKey(handle);
            assertThat(volumeOn(src, id, "data").data).containsEntry("marker", "original");
            assertThat((String) Models.get(InstanceModel.class).findById(id).get(InstanceModel.STATUS))
                .isEqualTo(InstanceModel.STATUS_MIGRATING);

            // 2. Ownership answers again. Recovery rolls back only the target and closes the window.
            FakeNativeDaemons.daemonOf(dst).get(handle).claimUnavailable = false;
            InstanceMigrations.recoverInterrupted();
            assertThat(volumeOn(dst, id, "data")).isNull();
            assertThat(volumeOn(src, id, "data").data).containsEntry("marker", "original");
            Row recovered = Models.get(InstanceModel.class).findById(id);
            assertThat((Integer) recovered.get(InstanceModel.HOST_ID)).isEqualTo(src);
            assertThat((String) recovered.get(InstanceModel.STATUS)).isEqualTo(InstanceModel.STATUS_STOPPED);
            service.destroy(id);
        });
    }

    @Test
    void killedControllerSettlesBothVolumeCrashWindowsWithoutSplitOwnership() {
        Db.run(datasource, () -> {
            int src = HostFixtures.admittedIncusHost("vcrash-src");
            int dst = HostFixtures.admittedIncusHost("vcrash-dst");
            InstanceService service = new InstanceService();
            int id = volumeInstance("vol-crasher", src);
            String handle = FakeNativeDaemons.handleOf(id);
            service.deploy(id);
            volumeOn(src, id, "data").data.put("marker", "precious");

            // 1. Controller dies right after the destination restore: BOTH daemons
            //    hold the container and the volumes.
            assertThat(catchThrowable(
                    () -> KilledController.migrationsCrashingAt("imported").migrateTo(id, dst)))
                .as("step 1: the simulated kill escapes the failure net")
                .isInstanceOf(KilledController.Killed.class);
            assertThat(FakeNativeDaemons.daemonOf(src).containsKey(handle))
                .as("step 1: source container present").isTrue();
            assertThat(FakeNativeDaemons.daemonOf(dst).containsKey(handle))
                .as("step 1: destination container present -- the split to kill").isTrue();
            assertThat(volumeOn(dst, id, "data"))
                .as("step 1: destination volumes present too").isNotNull();

            // 2. Boot recovery ROLLS BACK (the record's host still holds the data):
            //    the destination copy is removed WHOLE -- container AND volumes, or the
            //    next attempt's restore merges over the leftovers.
            InstanceMigrations.recoverInterrupted();
            Row row = Models.get(InstanceModel.class).findById(id);
            assertThat((Object) row.get(InstanceModel.HOST_ID))
                .as("step 2: rollback keeps the record on the source").isEqualTo(src);
            assertThat((String) row.get(InstanceModel.STATUS))
                .as("step 2: settled STOPPED, never auto-started")
                .isEqualTo(InstanceModel.STATUS_STOPPED);
            assertThat(FakeNativeDaemons.daemonOf(dst).containsKey(handle))
                .as("step 2: the destination container is gone").isFalse();
            assertThat(volumeOn(dst, id, "data"))
                .as("step 2: and its volumes went with it -- a rollback that keeps the"
                    + " volumes leaves merge bait for the next attempt")
                .isNull();
            assertThat(volumeOn(src, id, "data").data)
                .as("step 2: the surviving copy keeps the data")
                .containsEntry("marker", "precious");

            // 3. Second window: killed AFTER the source copy (container + volumes) is
            //    removed -- the destination holds the only copy.
            assertThat(catchThrowable(
                    () -> KilledController.migrationsCrashingAt("source_removed").migrateTo(id, dst)))
                .as("step 3: killed after source removal")
                .isInstanceOf(KilledController.Killed.class);
            assertThat(FakeNativeDaemons.daemonOf(src).containsKey(handle))
                .as("step 3: source container already gone").isFalse();
            assertThat(volumeOn(src, id, "data"))
                .as("step 3: source volumes already gone").isNull();

            // 4. Recovery completes FORWARD: rolling back would aim the record at a
            //    host holding nothing and delete the only copy.
            FakeNativeDaemons.daemonOf(dst).get(handle).statusUnavailable = true;
            InstanceMigrations.recoverInterrupted();
            assertThat((String) Models.get(InstanceModel.class).findById(id).get(InstanceModel.STATUS))
                .as("step 4: forward recovery also waits for positive presence")
                .isEqualTo(InstanceModel.STATUS_MIGRATING);
            FakeNativeDaemons.daemonOf(dst).get(handle).statusUnavailable = false;
            InstanceMigrations.recoverInterrupted();
            row = Models.get(InstanceModel.class).findById(id);
            assertThat((Object) row.get(InstanceModel.HOST_ID))
                .as("step 4: the handoff completed onto the destination").isEqualTo(dst);
            assertThat(volumeOn(dst, id, "data").data)
                .as("step 4: data intact on the completed side")
                .containsEntry("marker", "precious");

            // 5. The settled record deploys normally on its new host.
            service.deploy(id);
            assertThat(FakeNativeDaemons.daemonOf(dst).get(handle).running)
                .as("step 5: operable on the destination").isTrue();
            assertThat(volumeOn(dst, id, "data").data)
                .as("step 5: and the redeploy did not mint fresh empty volumes over"
                    + " the restored ones (Docker create reuses an existing volume)")
                .containsEntry("marker", "precious");
            service.destroy(id);
        });
    }

    /**
     * A record's host-directory volumes move with it through the host's volume storage, and a move interrupted after
     * the source's workload was removed but before what lay beside it was, completed at boot, leaves nothing of the
     * record on the source: neither its named volumes nor its host directories.
     */
    @Test
    void hostVolumesMoveWithTheRecordAndAnInterruptedMoveLeavesNoSourceRemnants() throws Exception {
        FakeHostVolumes storage = FakeHostVolumes.install();
        try {
            Db.run(datasource, () -> {
                int src = HostFixtures.admittedIncusHost("hvmig-src");
                int dst = HostFixtures.admittedIncusHost("hvmig-dst");
                InstanceService service = new InstanceService();
                int id = volumeInstance("hv-mover", src);
                String handle = FakeNativeDaemons.handleOf(id);
                service.deploy(id);
                volumeOn(src, id, "data").data.put("marker", "named");
                InstanceVolumes.declare(id, "home", "/home/dev", null, false);
                // A folder on an area the destination has by that name (written otherwise), one on an area it lacks.
                int srcRusty = HostFixtures.plantArea(src, "Rusty", "/srv/hvmig-src-rusty", HostFixtures.xfs());
                int dstRusty = HostFixtures.plantArea(dst, "rusty", "/srv/hvmig-dst-rusty", HostFixtures.xfs());
                HostFixtures.plantArea(src, "Scratch", "/srv/hvmig-src-scratch", HostFixtures.xfs());
                InstanceVolumes.declareOnHost(id, "cache", "/cache", null, false, null, null, null, "Rusty", false);
                InstanceVolumes.declareOnHost(id, "scratch", "/scratch", null, false, null, null, null, "Scratch",
                    false);
                InstanceVolumes.mountsFor(id, "hvmig-src", null);

                // 0. Before the move, where each folder lands there is said by name: on the area of its own area's
                //    name, else on the destination's first area, saying it has none of that name.
                assertThat(InstanceVolumes.landingWords(id, dst).stream().map(words -> words.resolve(
                        LocaleChain.ofTags("en"), Zenit.getMessageResolver())).toList())
                    .as("step 0: each folder's landing, by name").hasSize(3)
                    .anySatisfy(said -> assertThat(said).startsWith("home on the "))
                    .anySatisfy(said -> assertThat(said).isEqualTo("cache on the rusty area (/srv/hvmig-dst-rusty)"))
                    .anySatisfy(said -> assertThat(said).startsWith("scratch on the ")
                        .endsWith(", as hvmig-dst has no area named Scratch"));
                String home = InstanceVolumes.hostPathFor(id, "home");
                Path sourceHome = storage.directoryOf("hvmig-src", home);
                Path targetHome = storage.directoryOf("hvmig-dst", home);
                try {
                    Files.writeString(sourceHome.resolve("notes.txt"), "kept in home");
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }

                // 1. Killed right after the source's workload was removed: the source still holds what lay beside it.
                assertThat(catchThrowable(
                        () -> KilledController.migrationsCrashingAt("source_destroyed").migrateTo(id, dst)))
                    .as("step 1: killed after the source container's removal").isInstanceOf(KilledController.Killed.class);
                assertThat(FakeNativeDaemons.daemonOf(src).containsKey(handle))
                    .as("step 1: the source container is gone").isFalse();
                assertThat(targetHome.resolve("notes.txt"))
                    .as("step 1: the home directory's contents landed on the destination's volume storage")
                    .hasContent("kept in home");

                // 2. Boot recovery completes FORWARD and takes what the source still held beside the workload.
                InstanceMigrations.recoverInterrupted();
                assertThat((Object) Models.get(InstanceModel.class).findById(id).get(InstanceModel.HOST_ID))
                    .as("step 2: the handoff completed onto the destination").isEqualTo(dst);
                assertThat(volumeOn(src, id, "data"))
                    .as("step 2: the source's named volume went with the completion").isNull();
                assertThat(Files.exists(sourceHome))
                    .as("step 2: and so did the source's home directory").isFalse();
                assertThat(Files.exists(sourceHome.getParent()))
                    .as("step 2: and the instance's own folder it left empty").isFalse();
                assertThat(InstanceVolumes.declaredFor(id))
                    .as("step 2: the record keeps its declarations").hasSize(3);
                assertThat(areasOf(id)).as("step 2: THE ASSERTION, each folder's row names the area it landed on there,"
                        + " by its area's name or the first").containsEntry("cache", dstRusty)
                    .containsEntry("scratch", Models.get(StorageAreaModel.class).firstOf(dst).get(StorageAreaModel.ID));

                // 3. An uninterrupted move back carries the home again and leaves the destination's copy behind none.
                migrations().migrateTo(id, src);
                assertThat(sourceHome.resolve("notes.txt"))
                    .as("step 3: the home came back to the first host").hasContent("kept in home");
                assertThat(Files.exists(targetHome))
                    .as("step 3: the host it left keeps no copy").isFalse();
                assertThat(Files.exists(targetHome.getParent()))
                    .as("step 3: nor the instance's empty folder").isFalse();
                assertThat(areasOf(id)).as("step 3: back on the area of that name; scratch stays on the first")
                    .containsEntry("cache", srcRusty)
                    .containsEntry("scratch", Models.get(StorageAreaModel.class).firstOf(src).get(StorageAreaModel.ID));

                // 4. Delete with data removes the home and the per-instance folder it leaves empty.
                service.destroyWithData(id);
                assertThat(Files.exists(sourceHome))
                    .as("step 4: delete with data removed the home directory").isFalse();
                assertThat(Files.exists(sourceHome.getParent()))
                    .as("step 4: and the per-instance folder it left empty").isFalse();
            });
        } finally {
            FakeHostVolumes.uninstall();
        }
    }

    @Test
    void aForeignDestinationVolumeRefusesTheMoveAndTheSourceRecovers() {
        Db.run(datasource, () -> {
            int src = HostFixtures.admittedIncusHost("vfor-src");
            int dst = HostFixtures.admittedIncusHost("vfor-dst");
            InstanceService service = new InstanceService();
            int id = volumeInstance("vol-collide", src);
            String handle = FakeNativeDaemons.handleOf(id);
            service.deploy(id);
            volumeOn(src, id, "data").data.put("marker", "ours");

            // 1. A FOREIGN same-named volume waits on the destination: a name
            //    collision, not debris -- removing or merging over it would destroy a
            //    stranger's data.
            FakeNativeDaemons.FakeVolume stranger = new FakeNativeDaemons.FakeVolume();
            stranger.ownerModel = InstanceModel.MODEL_ID;
            stranger.ownerId = "999999999";
            stranger.data.put("theirs", "untouchable");
            FakeNativeDaemons.volumesOf(dst)
                .put(FakeNativeDaemons.volumeNameOf(id, "data"), stranger);

            // 2. The migration FAILS LOUDLY at the import step and settles back.
            assertRefusal(() -> migrations().migrateTo(id, dst),
                "instance_migrate_failed",
                "step 2: a foreign destination volume refuses the move");

            // 3. The stranger's volume was never touched, and the workload came home:
            //    rolled back onto the source and restarted (it was running).
            assertThat(FakeNativeDaemons.volumesOf(dst)
                    .get(FakeNativeDaemons.volumeNameOf(id, "data")).data)
                .as("step 3: the foreign volume's data is untouched")
                .containsEntry("theirs", "untouchable");
            Row row = Models.get(InstanceModel.class).findById(id);
            assertThat((Object) row.get(InstanceModel.HOST_ID))
                .as("step 3: the record still names the source").isEqualTo(src);
            assertThat((Object) row.get(InstanceModel.MIGRATE_TARGET_ID))
                .as("step 3: the window is closed").isNull();
            assertThat(FakeNativeDaemons.daemonOf(src).get(handle))
                .as("step 3: the source still holds the workload").isNotNull();
            assertThat(volumeOn(src, id, "data").data)
                .as("step 3: with its data").containsEntry("marker", "ours");

            FakeNativeDaemons.volumesOf(dst)
                .remove(FakeNativeDaemons.volumeNameOf(id, "data"));
            service.destroy(id);
        });
    }

    /**
     * An app's databases move with it, so every reason one cannot is asked before anything stops: on the survey (where
     * a destination with several shared database servers stays eligible, its form names one) and at submit, the app
     * left running on its source with nothing made on the destination. The copy itself runs against real engines in
     * AppMoveWithDatabasesLiveTest.
     */
    @Test
    void theDatabasesMoveWithTheAppAndEveryReasonTheyCannotRefusesBeforeAnythingStops() {
        Db.run(datasource, () -> {
            int src = HostFixtures.admittedIncusHost("dbmv-src");
            int dst = HostFixtures.admittedIncusHost("dbmv-dst");
            InstanceService service = new InstanceService();
            int app = volumeInstance("dbmv-app", src);
            int other = volumeInstance("dbmv-other", src);
            String handle = FakeNativeDaemons.handleOf(app);
            service.deploy(app);
            Runnable untouched = () -> {
                assertThat(FakeNativeDaemons.daemonOf(src).get(handle).running)
                    .as("the refused app was never stopped").isTrue();
                assertThat(FakeNativeDaemons.daemonOf(dst).containsKey(handle))
                    .as("and nothing landed on the destination").isFalse();
                assertThat(Models.get(DatabaseModel.class).find().where(DatabaseModel.MOVE_SERVER_ID.eq(dst)).count())
                    .as("and no database was stamped as moving there").isZero();
            };

            // 1. A dedicated database another app also uses cannot go with one of them: named, with the other app.
            int own = database("dbmv-own", DatabaseModel.ENGINE_POSTGRES, src, null, "owndb", "ownuser");
            Row ownLink = link(app, own);
            Row otherLink = link(other, own);
            assertThat(destinationFor(app, dst).refusal().key())
                .as("step 1: the survey names the shared use").isEqualTo("migrate_database_attached");
            assertRefusal(() -> migrations().migrateTo(app, dst), "migrate_database_attached",
                "step 1: and the move refuses it");
            untouched.run();

            // 2. Used by this app alone, a dedicated database needs room for its own engine on the destination: the
            //    create gate's verdict, named with the database: here that an Incus host runs no database container.
            Models.get(InstanceDatabaseModel.class).delete(otherLink);
            assertRefusal(() -> migrations().migrateTo(app, dst), "migrate_database_room",
                "step 2: a dedicated database the destination cannot host refuses the move");
            untouched.run();
            Models.get(InstanceDatabaseModel.class).delete(ownLink);

            // 3. A Redis that keeps nothing has nothing to carry: refused, never started empty on the new host.
            int cache = database("dbmv-cache", DatabaseModel.ENGINE_REDIS, src, null, "0", "default");
            Row cacheRow = Models.get(DatabaseModel.class).findById(cache);
            cacheRow.set(DatabaseModel.EPHEMERAL, true);
            Models.get(DatabaseModel.class).save(cacheRow);
            Row cacheLink = link(app, cache);
            assertRefusal(() -> migrations().migrateTo(app, dst), "migrate_database_ephemeral",
                "step 3: an ephemeral Redis refuses the move by name");
            untouched.run();
            Models.get(InstanceDatabaseModel.class).delete(cacheLink);

            // 4. A shared database lands on the destination's shared server of its kind; with none there, the move
            //    says to create one, on the survey and at submit.
            int oldServer = engine("dbmv-pg-src", src);
            int shared = database("dbmv-shared", DatabaseModel.ENGINE_POSTGRES, src, oldServer, "appdb", "appuser");
            Row sharedLink = link(app, shared);
            InstanceMigrations.Destination none = destinationFor(app, dst);
            assertThat(none.refusal().key())
                .as("step 4: the survey says the destination has no shared postgres server")
                .isEqualTo("migrate_database_no_server");
            assertRefusal(() -> migrations().migrateTo(app, dst), "migrate_database_no_server",
                "step 4: and the move refuses the same way");
            untouched.run();

            // 5. With two there, the survey offers the destination (its form names one) and a move naming none, or a
            //    server elsewhere, is refused.
            int first = engine("dbmv-pg-a", dst);
            int second = engine("dbmv-pg-b", dst);
            InstanceMigrations.Destination two = destinationFor(app, dst);
            assertThat(two.eligible())
                .withFailMessage("step 5: two shared servers leave the destination eligible; refusal was '%s'",
                    two.refusal())
                .isTrue();
            assertRefusal(() -> migrations().migrateTo(app, dst), "migrate_database_server_choice",
                "step 5: a move naming none of the two is refused");
            assertRefusal(() -> migrations().migrateTo(app, dst, oldServer), "migrate_database_server_elsewhere",
                "step 5: and so is one naming the server it now lives on");
            untouched.run();

            // 6. The named server already holding the database's name, then its user, refuses the move naming which.
            int holder = database("dbmv-holder", DatabaseModel.ENGINE_POSTGRES, dst, first, "appdb", "otheruser");
            assertRefusal(() -> migrations().migrateTo(app, dst, first), "database_logical_name_taken",
                "step 6: the name taken on the named server refuses the move");
            Row holderRow = Models.get(DatabaseModel.class).findById(holder);
            holderRow.set(DatabaseModel.DB_NAME, "otherdb");
            holderRow.set(DatabaseModel.DB_USER, "appuser");
            Models.get(DatabaseModel.class).save(holderRow);
            assertRefusal(() -> migrations().migrateTo(app, dst, first), "database_logical_user_taken",
                "step 6: and so does its user");
            untouched.run();

            // 7. A database that is not active is not moved either.
            Row sharedRow = Models.get(DatabaseModel.class).findById(shared);
            sharedRow.set(DatabaseModel.STATUS, DatabaseModel.STATUS_FAILED);
            Models.get(DatabaseModel.class).save(sharedRow);
            assertRefusal(() -> migrations().migrateTo(app, dst, second), "migrate_database_not_active",
                "step 7: a failed database refuses the move");
            untouched.run();

            // 8. A named shared database server of a kind none of the app's moving shared databases is (a MySQL
            //    server for its postgres database) is refused naming it and why, never passed over in silence.
            Row mysqlServer = Models.get(DatabaseEngineModel.class).findById(engine("dbmv-my", dst));
            mysqlServer.set(DatabaseEngineModel.ENGINE, DatabaseModel.ENGINE_MYSQL);
            Models.get(DatabaseEngineModel.class).save(mysqlServer);
            assertRefusal(() -> migrations().migrateTo(app, dst, mysqlServer.get(DatabaseEngineModel.ID)),
                "migrate_database_server_kind", "step 8: a named server of another kind refuses the move");
            untouched.run();

            Models.get(InstanceDatabaseModel.class).delete(sharedLink);
            service.destroy(app);
            service.destroy(other);
        });
    }

    /** A database record of this engine on this server, shared on {@code engineId} when given. */
    private static int database(String name, String engine, int serverId, Integer engineId, String dbName,
                                String user) {
        Row row = Models.get(DatabaseModel.class).createEmptyRow();
        row.set(DatabaseModel.NAME, name);
        row.set(DatabaseModel.ENGINE, engine);
        row.set(DatabaseModel.DB_NAME, dbName);
        row.set(DatabaseModel.DB_USER, user);
        row.set(DatabaseModel.DB_PASSWORD, "dbmv-pw");
        row.set(DatabaseModel.HOST_ID, serverId);
        if (engineId != null) {
            row.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_SHARED);
            row.set(DatabaseModel.ENGINE_ID, engineId);
        }
        row.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseModel.class).save(row);
        return row.get(DatabaseModel.ID);
    }

    /** A shared postgres database server on this server, its row only. */
    private static int engine(String name, int serverId) {
        Row row = Models.get(DatabaseEngineModel.class).createEmptyRow();
        row.set(DatabaseEngineModel.NAME, name);
        row.set(DatabaseEngineModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
        row.set(DatabaseEngineModel.IMAGE, "postgres:16");
        row.set(DatabaseEngineModel.HOST_ID, serverId);
        row.set(DatabaseEngineModel.ROOT_USER, "root");
        row.set(DatabaseEngineModel.ROOT_PASSWORD, "dbmv-root-pw");
        row.set(DatabaseEngineModel.MEMORY_LIMIT_MB, 1024);
        row.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseEngineModel.class).save(row);
        return row.get(DatabaseEngineModel.ID);
    }

    private static Row link(int instanceId, int databaseId) {
        Row row = Models.get(InstanceDatabaseModel.class).createEmptyRow();
        row.set(InstanceDatabaseModel.INSTANCE_ID, instanceId);
        row.set(InstanceDatabaseModel.DATABASE_ID, databaseId);
        Models.get(InstanceDatabaseModel.class).save(row);
        return row;
    }
    /** The survey row for one destination host, which must exist in the survey. */
    private static InstanceMigrations.Destination destinationFor(int instanceId,
                                                                 int serverId) {
        return migrations().destinationsFor(instanceId).stream()
            .filter(destination -> destination.serverId() == serverId)
            .findFirst()
            .orElseThrow(() -> new AssertionError(
                "host " + serverId + " missing from the survey"));
    }

    private static void assertRefusal(Runnable action, String key, String description) {
        assertThat(catchThrowable(action::run))
            .as(description + " -- as a Violations refusal, never a raw failure")
            .isInstanceOfSatisfying(Violations.class, violations ->
                assertThat(violations.all())
                    .as(description + " -- named '" + key + "', never a generic no")
                    .anySatisfy(violation ->
                        assertThat(violation.message().key())
                            .as(description + " -- the refusal key")
                            .isEqualTo(key)));
    }
}
