package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.FolderSplitModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.FolderSplits;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.VolumeDeclarationOperations;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A folder inside an app's volume that becomes a volume of its own: what refuses it before anything is made, the new
 * release that serves from it with every file written meanwhile, a refused release, a roll back and a death of Hohenheim
 * that lose none, the way to another storage area, and the two ways it ends.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class FolderSplitJourneyTest extends HohenheimHttpTestBase {

    private static final String BELOW = "content/sha256";
    private static final String FIXED_AREA = "/srv/fixed";

    @Test
    void aFolderBecomesAVolumeAndNoFileIsLostEitherWayJourney() throws Exception {
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        Integer drain = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Releases.DRAIN_SECONDS);
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        FakeHostVolumes volumes = FakeHostVolumes.install();
        int appId = 0;
        Integer fixedArea = null;
        try {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 0);
            HostFixtures.admitLocal();
            HostFixtures.setVolumeRootKind(HostModel.localHostId(), HostFixtures.btrfs());
            appId = application("split-" + McpCalls.letters(), "v1");
            int app = appId;
            String server = HostModel.nameOf(HostModel.localHostId());
            Row data = InstanceVolumes.declareOnHost(app, "data", "/data", null, false, null, null, null, null, null);
            Path dataFolder = volumes.directoryOf(server, data.get(InstanceVolumeModel.HOST_PATH));
            Path old = dataFolder.resolve(BELOW);
            write(dataFolder.resolve("app.db"), "db");
            write(old.resolve("aa/one"), "one");
            write(old.resolve("bb/two"), "two");
            write(old.resolve("bb/half.tmp"), "ha");
            ApplicationReleases.converge(app, Map.of());
            int first = serving(app);

            // 0. A backup of an app made from an image says that, not that something differs.
            assertThat(refusal(() -> new InstanceBackups().backupNow(app, null,
                new LocalDiskStorageAdapter(Files.createTempDirectory("hh-split-vault")))))
                .as("step 0: what is the matter").contains("made from an image or a repository")
                .doesNotContain("differs");

            // 1. Refused before anything is made: storage that shares no files, naming the room; a link in the folder.
            FakeHostVolumes.UNSHARED.add(data.get(InstanceVolumeModel.HOST_PATH));
            assertThat(refusal(() -> FolderSplits.split(data, BELOW, "content", null, DeployTrigger.MANUAL)))
                .as("step 1: the storage cannot share").contains("second copy of").contains("Nothing was changed");
            FakeHostVolumes.UNSHARED.clear();
            Files.createSymbolicLink(old.resolve("link"), Path.of("/etc/passwd"));
            assertThat(refusal(() -> FolderSplits.split(data, BELOW, "content", null, DeployTrigger.MANUAL)))
                .as("step 1: a link is named").contains("link is a link or a device");
            Files.delete(old.resolve("link"));
            assertThat(List.of(serving(app), InstanceVolumes.declaredFor(app).size(), FolderSplits.anyOpen(app)))
                .as("step 1: nothing was made or stopped").containsExactly(first, 1, false);

            // 2. A new release that is refused hands the app back on its folder; the split stays to go on from.
            daemon.failNextCreate(new IOException("no space for a container"));
            assertThat(catchThrowable(() -> FolderSplits.split(data, BELOW, "content", null, DeployTrigger.MANUAL)))
                .as("step 2: told").isNotNull();
            assertThat(List.of(serving(app), daemon.isRunning(FakeDockerDaemon.handleOf(first)),
                FolderSplits.anyOpen(app))).as("step 2: v1 serves again").containsExactly(first, true, true);
            assertThat(owed(app)).as("step 2: just worked on, nobody is asked yet").isEmpty();
            assertThat(FolderSplits.waiting(Now.instant().plus(Duration.ofHours(2)))).as("step 2: later somebody is")
                .anyMatch(split -> split.get(FolderSplitModel.INSTANCE_ID).equals(app));
            assertThat(refusal(() -> VolumeDeclarationOperations.destroy(data)))
                .as("step 2: neither side can be deleted meanwhile").contains("is being split off");

            // 3. Asked again by the tool: what the app writes and removes after the volume was filled is taken over
            //    while it stands stopped, and the new release has both mounts. The old folder stays.
            FakeHostVolumes.DURING_SNAPSHOT.set(() -> FakeHostVolumes.DURING_SNAPSHOT.set(() -> {
                write(old.resolve("cc/three"), "three");
                delete(old.resolve("bb/half.tmp"));
            }));
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, URI.create(baseUrl() + "/zn/mcp/"
                + HohenheimMcpModule.SERVER_NAME), TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String dataCode = McpCalls.code(InstanceVolumeModel.MODEL_ID, data.get(InstanceVolumeModel.ID),
                TenantConduits.operator());
            McpHttpSession.Answer asked = admin.call("volume_split", Map.of("code", dataCode, "folder",
                "/data/" + BELOW, "name", "content"));
            assertThat(asked.text()).as("step 3: a run").contains("RUN");
            Poll.until("step 3: the split serves", Duration.ofSeconds(20),
                () -> FolderSplits.openFor(volume(app)).get(FolderSplitModel.SERVES_SINCE) != null);
            int second = serving(app);
            Row content = volume(app);
            Path split = volumes.directoryOf(server, content.get(InstanceVolumeModel.HOST_PATH));
            assertThat(files(split)).as("step 3: every file, the vanished one not")
                .containsExactly("aa/one", "bb/two", "cc/three");
            assertThat(files(old)).as("step 3: the old folder stays").containsExactly("aa/one", "bb/two", "cc/three");
            assertThat(mounts(second)).as("step 3: both mounts").containsExactlyInAnyOrder("/data", "/data/" + BELOW);
            assertThat(InstanceVolumes.writeOnce(content)).as("step 3: its files never change").isTrue();
            assertThat(log(app)).as("step 3: stopped first, then compared")
                .contains("stopping prior release").contains("handed to volume content: 3 files, 11 bytes");
            assertThat(McpCalls.readLines(InstanceVolumeModel.MODEL_ID, content.get(InstanceVolumeModel.ID),
                TenantConduits.operator()).get("split")).as("step 3: its read").contains("the way back");

            assertThat(owed(app)).as("step 3: THE ASSERTION, the dashboard asks for a word, leading to the volume")
                .singleElement().satisfies(item -> {
                    assertThat(item.target().toUrl()).contains("/instance-volumes/" + content.get(
                        InstanceVolumeModel.ID));
                    assertThat(say(item.detail())).contains("since").contains("keep the split").contains("undo it");
                });

            // 4. The roll back gives the old folder what only the volume got, over no file there.
            drained();
            write(split.resolve("dd/four"), "four");
            write(split.resolve("aa/one"), "damaged");
            ReleaseEngine.rollback(app, DeployTrigger.MANUAL);
            drained();
            assertThat(mounts(serving(app))).as("step 4: the old mounts").containsExactly("/data");
            assertThat(files(old)).as("step 4: the new file came along")
                .containsExactly("aa/one", "bb/two", "cc/three", "dd/four");
            assertThat(Files.readString(old.resolve("aa/one"))).as("step 4: no damage did").isEqualTo("one");
            assertThat(refusal(() -> FolderSplits.keep(volume(app), false))).as("step 4: nothing to keep now")
                .contains("does not serve from volume");

            // 5. The next deploy goes to the volume again, only once every file is the same: the one changed there since
            //    is the folder's again.
            setSettings(app, "v2");
            ApplicationReleases.converge(app, Map.of());
            int third = serving(app);
            drained();
            assertThat(mounts(third)).as("step 5: both again").hasSize(2);
            assertThat(Files.readString(split.resolve("aa/one"))).as("step 5: repaired").isEqualTo("one");

            // 6. Kept: a file the app removed since is named, then goes too; the old folder is empty, the release that
            //    read it dropped, and until when the copies hold it is said.
            delete(split.resolve("dd/four"));
            assertThat(refusal(() -> FolderSplits.keep(volume(app), false))).as("step 6: named").contains("dd/four");
            assertThat(files(old)).as("step 6: untouched").hasSize(4);
            assertThat(say(FolderSplits.keep(volume(app), true))).as("step 6: kept")
                .contains("4 files of the old folder").contains("still hold the old folder until");
            assertThat(files(old)).as("step 6: emptied").isEmpty();
            assertThat(owed(app)).as("step 6: nothing is owed").isEmpty();
            assertThat(Files.isDirectory(old)).as("step 6: itself the mount point").isTrue();
            assertThat(files(split)).as("step 6: the volume whole").containsExactly("aa/one", "bb/two", "cc/three");
            assertThat(ReleaseEngine.newestRetired(app)).as("step 6: no release reads the old folder").isNull();
            assertThat(serving(app)).as("step 6: the app ran on").isEqualTo(third);

            // 7. Another folder, to another storage area: without the room there nothing is made. A death of Hohenheim
            //    while it is filled leaves the app as it was, and what a volume's page says of it; one while the app
            //    stands stopped brings the app back on its folder at the next start. Asked again it goes on, a file
            //    the copying was cut off in made whole.
            fixedArea = HostFixtures.plantArea(HostModel.localHostId(), "Fixed", FIXED_AREA, HostFixtures.xfs());
            Path films = dataFolder.resolve("films");
            write(films.resolve("a"), "a film");
            FakeHostVolumes.FREE_UNDER.put(FIXED_AREA, 1L);
            assertThat(refusal(() -> FolderSplits.split(data, "films", "films", "Fixed", DeployTrigger.MANUAL)))
                .as("step 7: no room there").contains("needs").contains("nothing was stopped or changed");
            assertThat(FolderSplits.anyOpen(app)).as("step 7: nothing made").isFalse();
            FakeHostVolumes.FREE_UNDER.remove(FIXED_AREA);
            dieAt(VolumeOperations.SplitStep.FILL);
            assertThat(catchThrowable(() -> FolderSplits.split(data, "films", "films", "Fixed", DeployTrigger.MANUAL)))
                .as("step 7: died filling").isInstanceOf(KilledController.Killed.class);
            assertThat(say(Objects.requireNonNull(FolderSplits.standing(data)))).as("step 7: said on the volume")
                .contains("was cut off");
            Path madeAt = volumes.directoryOf(server, FIXED_AREA + "/" + app + "/films");
            write(madeAt.resolve("a"), "a f");
            dieAt(VolumeOperations.SplitStep.TAKE_FIRST);
            assertThat(catchThrowable(() -> FolderSplits.split(data, "films", "films", null, DeployTrigger.MANUAL)))
                .as("step 7: died while the app stood stopped").isInstanceOf(KilledController.Killed.class);
            assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(third))).as("step 7: stopped").isFalse();
            FakeHostVolumes.DURING_SPLIT.set(null);
            ReleaseEngine.recoverInterrupted();
            assertThat(List.of(serving(app), daemon.isRunning(FakeDockerDaemon.handleOf(third)), files(films).size()))
                .as("step 7: THE ASSERTION, the app is back on its folder").containsExactly(third, true, 1);
            FolderSplits.split(data, "films", "films", null, DeployTrigger.MANUAL);
            drained();
            assertThat(Files.readString(madeAt.resolve("a"))).as("step 7: whole, on the other area")
                .isEqualTo("a film");
            assertThat(mounts(serving(app))).as("step 7: mounted from there").contains("/data/films");

            // 8. Taken back: a file the app changed there is named before anything stops, then goes when that is said;
            //    the app reads the folder with every file, the volume is gone.
            Row made = InstanceVolumes.declaredFor(app).stream().filter(v -> "films".equals(v.get(
                InstanceVolumeModel.NAME))).findFirst().orElseThrow();
            int fourth = serving(app);
            write(madeAt.resolve("b"), "b");
            write(madeAt.resolve("a"), "a film, cut anew");
            assertThat(refusal(() -> FolderSplits.undo(made, false, DeployTrigger.MANUAL)))
                .as("step 8: the changed file is named").contains("were changed in volume films since: a");
            assertThat(serving(app)).as("step 8: nothing stopped").isEqualTo(fourth);
            FolderSplits.undo(made, true, DeployTrigger.MANUAL);
            assertThat(files(films)).as("step 8: every file back").containsExactly("a", "b");
            assertThat(Files.readString(films.resolve("a"))).as("step 8: as it was").isEqualTo("a film");
            assertThat(List.of(Files.exists(madeAt), FolderSplits.anyOpen(app), mounts(serving(app)).size()))
                .as("step 8: the volume is gone").containsExactly(false, false, 2);
        } finally {
            if (appId != 0) ApplicationReleases.destroyFor(appId);
            if (fixedArea != null) {
                Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(fixedArea)).delete();
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, drain);
            FakeHostVolumes.uninstall();
            FakeDockerDaemon.restore();
            daemon.close();
            local.restore();
        }
    }

    /** Hohenheim dies at the start of that step of the next split. */
    private static void dieAt(VolumeOperations.SplitStep step) {
        FakeHostVolumes.DURING_SPLIT.set(at -> {
            if (at == step) throw new KilledController.Killed(step.name());
        });
    }

    /** Waits until the superseded release was stopped and let go of the app. */
    private static void drained() {
        assertThat(ReleaseEngine.awaitDrainsIdle(Duration.ofSeconds(20))).as("the drain ended").isTrue();
    }

    private static Row volume(int app) {
        return InstanceVolumes.declaredFor(app).stream().filter(v -> "content".equals(v.get(InstanceVolumeModel.NAME)))
            .findFirst().orElseThrow();
    }

    private static int serving(int app) {
        return Objects.requireNonNull(ApplicationReleases.ownedServing(app)).get(InstanceModel.ID);
    }

    private static List<String> mounts(int release) {
        Object mounts = ApplicationReleases.storedSettings(Objects.requireNonNull(Models.get(InstanceModel.class)
            .findById(release))).get(ApplicationReleases.VOLUME_MOUNTS);
        return ((Map<?, ?>) mounts).values().stream().map(String::valueOf).toList();
    }

    private static String refusal(ThrowingCallable act) {
        Throwable refused = catchThrowable(act);
        assertThat(refused).isInstanceOf(Violations.class);
        return say(((Violations) refused).all().getFirst().message());
    }

    private static String say(Microcopy words) {
        return MicrocopyText.say(words);
    }

    private static String log(int app) {
        return String.valueOf((Object) Models.get(ReleaseOperationModel.class).find()
            .where(ReleaseOperationModel.FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(ReleaseOperationModel.FOR_ID.eq(app)).orderBy(ReleaseOperationModel.ID, SortOrder.DESC).first()
            .get(ReleaseOperationModel.STEP_LOG));
    }

    private static TreeSet<String> files(Path folder) {
        try (Stream<Path> walk = Files.walk(folder)) {
            TreeSet<String> files = new TreeSet<>();
            walk.filter(Files::isRegularFile).forEach(file -> files.add(folder.relativize(file).toString()));
            return files;
        } catch (IOException unread) {
            throw new UncheckedIOException(unread);
        }
    }

    private static void write(Path file, String text) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private static void delete(Path file) {
        try {
            Files.delete(file);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private static int application(String name, String tag) {
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, name);
        app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        app.set(InstanceModel.HOST_ID, HostModel.localHostId());
        app.set(InstanceModel.SETTINGS, settings(tag));
        Models.get(InstanceModel.class).save(app);
        return app.get(InstanceModel.ID);
    }

    /** @return the dashboard's lines about the app's open splits */
    private static List<AttentionItem> owed(int appId) {
        String name = Models.get(InstanceModel.class).findById(appId).get(InstanceModel.NAME);
        return AttentionCollector.collect().stream().filter(item -> item.title().key().equals("folder_split_open")
            && say(item.title()).contains(name)).toList();
    }

    private static void setSettings(int appId, String tag) {
        Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(appId));
        app.set(InstanceModel.SETTINGS, settings(tag));
        Models.get(InstanceModel.class).save(app);
    }

    private static Map<String, Object> settings(String tag) {
        return new LinkedHashMap<>(Map.of("image", "fake/app", "tag", tag, "container_port", 8080));
    }
}
