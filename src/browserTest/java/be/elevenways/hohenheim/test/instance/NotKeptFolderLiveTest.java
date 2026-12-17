package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.InstanceRowCleanup;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveBtrfsRoot;
import be.elevenways.hohenheim.test.host.LiveTestServer;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A folder that is not kept on a real XFS project-quota area beside a kept one on a real btrfs area (Daystrom): a
 * release's snapshot takes the kept folder's btrfs snapshot and never asks XFS for one, and a kept folder of an app
 * asked onto the XFS area is refused before anything is made there.
 *
 * AIDEV-NOTE: the volume operations run the kinds' own commands over plain ssh as root, as XfsVolumeLiveTest and
 * BtrfsVolumeLiveTest do; what is under test is which folders the product asks the filesystems for, never an enrolled
 * server. Everything this class makes on Daystrom starts with {@code v1-} or lies under a LiveBtrfsRoot; its own
 * Hohenheim is never touched.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow")
class NotKeptFolderLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The live host: {@code -Dhohenheim.live.xfs.host} or {@code .btrfs.host}, else the enrolled test server. */
    private static String host;

    private static HostShell shell;
    private static LiveBtrfsRoot btrfs;
    private static String base;
    private static String scratch;

    @BeforeAll
    static void setUp() {
        LiveTestServer.Reached live = LiveTestServer.overSsh("hohenheim.live.xfs.host", "hohenheim.live.btrfs.host");
        shell = live.shell();
        host = live.target();
        btrfs = LiveBtrfsRoot.carve(shell, host);
        HostShell.Result tools = shell.run("command -v mkfs.xfs && command -v xfs_quota && command -v xfs_io"
            + " && [ \"$(id -u)\" = 0 ]");
        LiveLane.require(LiveLane.Need.REMOTE_HOST, tools.ok(),
            host + " has no xfsprogs or is not reached as root: " + tools.text());
        base = "/var/tmp/v1-not-kept-" + UUID.randomUUID();
        scratch = base + "/scratch";
        HostShell.Result made = shell.run("mkdir -p " + HostShell.quote(scratch) + " && truncate -s 320M "
            + HostShell.quote(base + "/scratch.img") + " && mkfs.xfs -q " + HostShell.quote(base + "/scratch.img")
            + " && mount -o loop,prjquota " + HostShell.quote(base + "/scratch.img") + " " + HostShell.quote(scratch));
        LiveLane.require(LiveLane.Need.REMOTE_HOST, made.ok(), "could not mount an XFS loop file with prjquota: "
            + made.text());
    }

    /** Removes exactly what this class made: its XFS mount and folder, then its btrfs root. */
    @AfterAll
    static void tearDown() {
        if (shell != null && base != null) {
            shell.run("umount " + HostShell.quote(scratch) + " 2>/dev/null; rm -rf " + HostShell.quote(base));
        }
        if (btrfs != null) {
            btrfs.close();
        }
    }

    @Test
    void aReleaseSnapshotsTheKeptFolderOnlyAndAKeptFolderOnXfsIsRefusedBeforeItIsMade() {
        VolumeOperations.HOSTS.install(new VolumeOperations.Hosts() {
            @Override
            public @NonNull VolumeOperations forHost(@NonNull Row server) {
                return VolumeOperations.forBackend(HostFixtures.btrfs(), shell);
            }

            @Override
            public @NonNull VolumeOperations forArea(@NonNull Row server, @NonNull String root,
                                                     @NonNull VolumeBackend kind, boolean first) {
                return VolumeOperations.forBackend(kind, shell);
            }

            @Override
            public @NonNull String storageOf(@NonNull Row server) {
                return "live:" + host;
            }
        });
        try {
            Db.run(APP.database(), () -> {
                int serverId = HostFixtures.admittedDockerHost("v1-daystrom", 4096);
                int areaId = HostFixtures.plantArea(serverId, "v1 scratch", scratch, HostFixtures.xfs());
                // The server row's first area is this machine's volume root setting: the btrfs root is an area of its
                // own, named where the kept folder is made.
                int keptAreaId = HostFixtures.plantArea(serverId, "v1 kept", btrfs.root(), HostFixtures.btrfs());
                Row app = Models.get(InstanceModel.class).createEmptyRow();
                app.set(InstanceModel.NAME, "v1-not-kept");
                app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
                app.set(InstanceModel.HOST_ID, serverId);
                app.set(InstanceModel.SETTINGS, Map.of("image", "fake/app", "tag", "v1", "container_port", 8080));
                Models.get(InstanceModel.class).save(app);
                int appId = app.get(InstanceModel.ID);
                try {
                    // 1. A kept folder made on the btrfs area and one not kept made on the XFS area: real folders.
                    String data = InstanceVolumes.declareOnHost(appId, "data", "/data", null, true, null, null, null,
                        "v1 kept", null).get(InstanceVolumeModel.HOST_PATH);
                    String cache = InstanceVolumes.declareOnHost(appId, "cache", "/cache", null, false, null, null,
                        null, "v1 scratch", false).get(InstanceVolumeModel.HOST_PATH);
                    assertThat(List.of(data.startsWith(btrfs.root() + "/"), cache.startsWith(scratch + "/"),
                            shell.run("btrfs subvolume show " + HostShell.quote(data)).ok(),
                            shell.run("xfs_io -c lsproj " + HostShell.quote(cache)).text().contains("projid = ")))
                        .as("step 1: a btrfs subvolume for data, an XFS project folder for cache")
                        .containsExactly(true, true, true, true);
                    shell.run("echo kept > " + HostShell.quote(data + "/marker") + " && echo transcode > "
                        + HostShell.quote(cache + "/part"));

                    // 2. THE ASSERTION: a release's snapshot is the kept folder's real btrfs snapshot, holding its
                    //    file; the XFS area is never asked for one.
                    List<String> taken = InstanceVolumes.snapshotAll(appId, "v1-daystrom", "predeploy").stream()
                        .map(InstanceVolumes.Held.Kept::snapshotPath).toList();
                    assertThat(taken).as("step 2: one snapshot, of data").singleElement()
                        .satisfies(path -> assertThat(path).contains("/data@predeploy-"));
                    assertThat(List.of(shell.run("btrfs subvolume show " + HostShell.quote(taken.getFirst())).ok(),
                            shell.run("cat " + HostShell.quote(taken.getFirst() + "/marker")).text().trim(),
                            shell.run("test -e " + HostShell.quote(scratch + "/.snapshots")).ok(),
                            shell.run("cat " + HostShell.quote(cache + "/part")).text().trim()))
                        .as("step 2: THE ASSERTION, a real snapshot of data with its file; no copy of cache on XFS,"
                            + " cache as it was")
                        .containsExactly(true, "kept", false, "transcode");
                    InstanceVolumes.deleteSnapshots("v1-daystrom", taken);

                    // 3. A kept folder asked onto the XFS area is refused before anything is made there.
                    Throwable refused = catchThrowable(() -> InstanceVolumes.declareOnHost(appId, "keep", "/keep",
                        null, false, null, null, null, "v1 scratch", null));
                    assertThat(List.of(((Violations) refused).all().getFirst().message().key(),
                            shell.run("test -e " + HostShell.quote(scratch + "/" + appId + "/keep")).ok()))
                        .as("step 3: THE ASSERTION, refused, nothing made on XFS")
                        .containsExactly("volume_kept_needs_snapshots", false);

                    // 4. A kept folder on XFS made before this rule refuses the release's snapshot before any folder is
                    //    asked for one.
                    Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(appId))
                        .where(InstanceVolumeModel.NAME.eq("cache")).assign(InstanceVolumeModel.KEPT, true)
                        .bypassBehaviours().updateAll();
                    Throwable unsnapshottable = catchThrowable(() -> InstanceVolumes.requireInstantSnapshots(appId,
                        "v1-daystrom"));
                    assertThat(List.of(((Violations) unsnapshottable).all().getFirst().message().key(),
                            shell.run("test -e " + HostShell.quote(scratch + "/.snapshots")).ok()))
                        .as("step 4: refused in words, still nothing asked of XFS")
                        .containsExactly("volume_no_snapshot_support", false);
                } finally {
                    Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(appId))
                        .delete();
                    InstanceRowCleanup.delete(appId);
                    Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.in(List.of(areaId, keptAreaId)))
                        .delete();
                    HostFixtures.remove(serverId);
                }
            });
        } finally {
            VolumeOperations.HOSTS.uninstall();
        }
    }
}
