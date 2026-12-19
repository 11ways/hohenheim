package be.elevenways.hohenheim.test.instance;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.files.FileFailure;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.FileVerbs;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.docker.FakeContainerFiles;
import be.elevenways.hohenheim.test.docker.TestTars;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The file manager's OWN checks, hermetically: the per-component symlink walk, the leaf
 * refusals, the size caps, the managed-config boundary (ancestors included) and the owner
 * check on every mutating verb -- over the real {@code InstanceFiles}, the real
 * {@code DockerInstanceRuntime} and the real {@code DockerClient}, against an in-memory
 * container filesystem ({@link FakeContainerFiles}).
 *
 * AIDEV-NOTE: these checks used to be proven ONLY by InstanceFilesLiveTest, which needs a
 * Docker socket and a private netns and therefore skips on most hosts -- a skipped proof of
 * a security boundary is no proof. The live test stays the proof of what the DAEMON does;
 * this one is the proof of what WE do, and it runs everywhere. The fake reproduces the one
 * daemon behaviour the walk exists for: an intermediate symlink is resolved and the leaf
 * reported as an ordinary file.
 */
class InstanceFilesContainmentTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final int MAX_FILE_KB = 1;

    private static SqlDatasource datasource;
    private static Integer previousMaxFileKb;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        previousMaxFileKb = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Files.MAX_FILE_KB);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Files.MAX_FILE_KB, MAX_FILE_KB);
    }

    @AfterAll
    static void tearDown() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Files.MAX_FILE_KB, previousMaxFileKb);
        DockerClient.overrideLocalTransportForTest(null);
    }

    private static String keyOf(Throwable refused) {
        assertThat(refused).as("a refusal is a Violations").isInstanceOf(Violations.class);
        return ((Violations) refused).all().get(0).message().key();
    }

    @Test
    void everyContainmentManagedAndOwnershipRefusalHoldsAndWritesNothing() {
        Db.run(datasource, () -> {
            int id = instanceRecord();
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            FakeContainerFiles daemon = new FakeContainerFiles(handle,
                OwnerLabels.of(InstanceModel.MODEL_ID, id))
                .mounting("/data", "/data/sub/keys").directory("/data", "1001:1002")
                .directory("/data/sub").directory("/etc")
                .file("/data/hello.txt", "hello\n")
                .file("/etc/passwd", "root:x:0:0")
                .file("/etc/shadow", "root:SECRET-HASH")
                .symlink("/data/etcdir", "/etc")
                .symlink("/data/escape", "/etc/shadow");
            DockerClient.overrideLocalTransportForTest(() -> daemon);
            InstanceFiles files = new InstanceFiles();

            // 1. The volume lists, directories first, the symlinks AS symlinks.
            InstanceFiles.Listing listing = files.list(FileRoot.app(id), "/data");
            assertThat(listing.entries().stream().map(InstanceFiles.Entry::name).toList())
                .as("step 1: the listing is the volume's immediate children")
                .containsExactly("sub", "escape", "etcdir", "hello.txt");
            assertThat(files.readText(FileRoot.app(id), "/data/hello.txt"))
                .as("step 1: a regular file reads").isEqualTo("hello\n");

            // 2. A symlinked COMPONENT is refused by the walk -- and the daemon's own lstat of
            //    the full path reports an ordinary file, so a leaf-only check would pass it.
            assertThat(daemonSaysRegularFile(daemon, handle, "/data/etcdir/passwd"))
                .as("step 2: counterfactual -- the daemon reports the escaped leaf as a file")
                .isTrue();
            assertThat(keyOf(catchThrowable(() -> files.read(FileRoot.app(id), "/data/etcdir/passwd"))))
                .as("step 2: the component walk refuses the symlinked directory")
                .isEqualTo("files_path_refused");
            assertThat(keyOf(catchThrowable(() -> files.write(FileRoot.app(id), "/data/etcdir/passwd",
                    "x".getBytes(StandardCharsets.UTF_8)))))
                .as("step 2: and the write lane walks the same components")
                .isEqualTo("files_path_refused");
            assertThat(keyOf(catchThrowable(() -> files.read(FileRoot.app(id), "/data/escape"))))
                .as("step 2: a symlink LEAF is never followed").isEqualTo("files_not_a_file");

            // 3. The race the walk cannot close: the leaf is a file when stat-ed and a LINK
            //    when read. The archive answer is parsed, so the link is refused and not a
            //    byte of what it names comes back.
            daemon.answerArchive("/data/hello.txt",
                new TestTars().symlink("hello.txt", "/etc/shadow").build());
            Throwable raced = catchThrowable(() -> files.read(FileRoot.app(id), "/data/hello.txt"));
            assertThat(keyOf(raced)).as("step 3: a link swapped in after the walk is refused")
                .isEqualTo("files_failed");
            assertThat(raced.getMessage()).as("step 3: nothing of the target leaks")
                .doesNotContain("SECRET-HASH");

            // 4. Size caps, BEFORE the daemon is asked: an over-cap write sends nothing, and
            //    a file the stat says is over the cap is not transferred at all.
            int before = daemon.calls().size();
            assertThat(keyOf(catchThrowable(() -> files.write(FileRoot.app(id), "/data/big.bin",
                    new byte[MAX_FILE_KB * 1024 + 1]))))
                .as("step 4: an over-cap write is refused").isEqualTo("files_too_large");
            daemon.file("/data/huge.bin", new byte[MAX_FILE_KB * 1024 * 4]);
            assertThat(keyOf(catchThrowable(() -> files.read(FileRoot.app(id), "/data/huge.bin"))))
                .as("step 4: an over-cap read is refused").isEqualTo("files_too_large");
            assertThat(daemon.calls()).as("step 4: neither reached a mutating daemon call")
                .hasSize(before);

            // 5. The managed-config boundary covers the file, its ANCESTORS and mkdir.
            daemon.directory("/data/conf").file("/data/conf/app.conf", "managed");
            Row managed = Models.get(InstanceFileModel.class).createEmptyRow();
            managed.set(InstanceFileModel.INSTANCE_ID, id);
            managed.set(InstanceFileModel.CONTAINER_PATH, "/data/conf/app.conf");
            managed.set(InstanceFileModel.CONTENT, "managed");
            managed.set(InstanceFileModel.MODE, "0644");
            Models.get(InstanceFileModel.class).save(managed);
            before = daemon.calls().size();
            assertThat(keyOf(catchThrowable(() -> files.write(FileRoot.app(id), "/data/conf/app.conf",
                    "edit".getBytes(StandardCharsets.UTF_8)))))
                .as("step 5: the managed file refuses a write").isEqualTo("files_managed_config");
            assertThat(keyOf(catchThrowable(() -> files.delete(FileRoot.app(id), "/data/conf"))))
                .as("step 5: deleting its DIRECTORY would delete it too -- refused")
                .isEqualTo("files_managed_ancestor");
            assertThat(keyOf(catchThrowable(() -> files.rename(FileRoot.app(id), "/data/conf", "/data/moved"))))
                .as("step 5: renaming the directory would move it -- refused")
                .isEqualTo("files_managed_ancestor");
            assertThat(keyOf(catchThrowable(() -> files.makeDirectory(FileRoot.app(id), "/data/conf/app.conf"))))
                .as("step 5: mkdir at the managed path is refused").isEqualTo("files_managed_config");
            assertThat(daemon.calls()).as("step 5: no refused verb touched the container")
                .hasSize(before);
            assertThat(daemon.text("/data/conf/app.conf")).as("step 5: the file is intact")
                .isEqualTo("managed");
            files.write(FileRoot.app(id), "/data/conf/app.conf.bak", "sibling".getBytes(StandardCharsets.UTF_8));
            assertThat(daemon.text("/data/conf/app.conf.bak"))
                .as("step 5: a SIBLING whose name merely starts the same is not managed")
                .isEqualTo("sibling");

            // 5b. A managed FILE never blocks unpacking its FOLDER: the archive's own copy of it is left out and named,
            //     everything else of that folder unpacks, and the file in place stays (found on the fresh-install
            //     rehearsal: a world archive refused whole for its config/paper-global.yml).
            daemon.file("/data/conf.tar", new TestTars().directory("conf")
                .file("conf/app.conf", "from the archive".getBytes(StandardCharsets.UTF_8))
                .file("conf/other.conf", "other".getBytes(StandardCharsets.UTF_8)).build());
            InstanceFiles.Archived unpacked = files.extract(FileRoot.app(id), "/data/conf.tar", "/data",
                new SpoolWatch());
            assertThat(unpacked.managed()).as("step 5b: THE ASSERTION, the managed file left out by name")
                .containsExactly("conf/app.conf");
            assertThat(daemon.text("/data/conf/other.conf")).as("step 5b: the rest of its folder unpacked")
                .isEqualTo("other");
            assertThat(daemon.text("/data/conf/app.conf")).as("step 5b: the managed file as it was")
                .isEqualTo("managed");

            // 5c. A folder Hohenheim alone writes (a KDC's database), nested below a folder anyone writes: read, never
            //     changed there or through its parent: no write or delete in it, no delete of a folder above it, and no
            //     archive unpacked into the parent lands an entry at or below it, refused whole before a byte.
            daemon.directory("/data/sub/keys").file("/data/sub/keys/principal", "realm");
            TestWorkloads.declareVolumes(id, Map.of("keys", "/data/sub/keys"));
            InstanceVolumes.markManaged(Objects.requireNonNull(Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.eq(id)).where(InstanceVolumeModel.NAME.eq("keys")).first()), true);
            daemon.file("/data/keys.tar", new TestTars().directory("sub").directory("sub/keys")
                .file("sub/keys/extra", "forged".getBytes(StandardCharsets.UTF_8)).build());
            assertThat(files.readText(FileRoot.app(id), "/data/sub/keys/principal")).as("step 5c: read")
                .isEqualTo("realm");
            assertThat(List.of(
                    keyOf(catchThrowable(() -> files.write(FileRoot.app(id), "/data/sub/keys/principal",
                        "edit".getBytes(StandardCharsets.UTF_8)))),
                    keyOf(catchThrowable(() -> files.delete(FileRoot.app(id), "/data/sub/keys/principal"))),
                    keyOf(catchThrowable(() -> files.delete(FileRoot.app(id), "/data/sub"))),
                    keyOf(catchThrowable(() -> files.extract(FileRoot.app(id), "/data/keys.tar", "/data",
                        new SpoolWatch())))))
                .as("step 5c: THE ASSERTION, a write, a delete, a delete above it and an unpack above it refused")
                .containsExactly("files_managed_volume", "files_managed_volume", "files_managed_volume_inside",
                    "files_archive_managed_folder");
            assertThat(List.of(String.valueOf(daemon.text("/data/sub/keys/principal")),
                    daemon.exists("/data/sub/keys/extra")))
                .as("step 5c: its file as it was, nothing of the archive in it").containsExactly("realm", false);

            // 6. A dash-leading name is a file like any other, owned like its directory by the daemon's extraction
            //    itself: no chown follows the write that could reach what the entry points at (515867d2a).
            files.write(FileRoot.app(id), "/data/-rf", "dash".getBytes(StandardCharsets.UTF_8));
            assertThat(daemon.text("/data/-rf")).as("step 6: the dash-named file landed")
                .isEqualTo("dash");
            assertThat(daemon.ownerOf("/data/-rf")).as("step 6: owned like its directory")
                .isEqualTo(daemon.ownerOf("/data"));
            assertThat(daemon.calls()).as("step 6: and no chown ran after it")
                .noneMatch(call -> call.startsWith("exec:chown"));

            // 6b. An archive unpacks as it streams from where it lies: a .tar.gz's bytes never land in the
            //     controller's temporary folder (a 2.9 GB RAM disk on Daystrom refused a 2.8 GB world, 2026-11-29),
            //     while a .zip, named by its central directory at its end, alone is spooled there first.
            daemon.file("/data/world.tar.gz", gzipped(new TestTars().directory("world")
                .file("world/level.dat", "level".getBytes(StandardCharsets.UTF_8)).build()));
            daemon.file("/data/world.zip", zipped("zipped/region.mca", "region"));
            SpoolWatch streamed = new SpoolWatch();
            InstanceFiles.Archived world = files.extract(FileRoot.app(id), "/data/world.tar.gz", "/data", streamed);
            assertThat(world.files()).as("step 6b: the gzipped tar's file unpacked").isEqualTo(1);
            assertThat(daemon.text("/data/world/level.dat")).as("step 6b: byte for byte").isEqualTo("level");
            SpoolWatch spooled = new SpoolWatch();
            assertThat(files.extract(FileRoot.app(id), "/data/world.zip", "/data", spooled).files())
                .as("step 6b: the zip's file unpacked").isEqualTo(1);
            assertThat(spooled.largest).as("step 6b: counterfactual -- the watch sees a zip's spool").isPositive();
            assertThat(streamed.largest).as("step 6b: THE ASSERTION -- nothing of the .tar.gz was spooled")
                .isZero();

            // 6b2. A Node site's archive unpacks as it is: a link that climbs but stays inside the folder is written
            //      as the archive names it (its target comes later in the archive), a link that leaves the folder or
            //      passes another link is left out and counted, and the archive is not refused for either (the
            //      Merlina migration, 2026-12-04: every node_modules/.bin link is ../pkg/bin/x and node-gyp leaves an
            //      absolute link to python3, so no site's archive unpacked).
            daemon.symlink("/data/held", "/etc");
            daemon.file("/data/site.tar", new TestTars().directory("site").directory("site/node_modules")
                .directory("site/node_modules/.bin")
                .symlink("site/node_modules/.bin/lessc", "../less/bin/lessc")
                .file("site/node_modules/less/bin/lessc", "#!node".getBytes(StandardCharsets.UTF_8))
                .symlink("site/node_modules/pkg", "less")
                .symlink("site/build/python3", "/usr/bin/python3")
                .symlink("site/up", "../../etc")
                .symlink("site/node_modules/.bin/through", "../pkg/bin/lessc")
                .symlink("site/held", "../held/passwd").build());
            InstanceFiles.Archived site = files.extract(FileRoot.app(id), "/data/site.tar", "/data", new SpoolWatch());
            assertThat(List.of(site.files(), site.links(), site.leftOut()))
                .as("step 6b2: THE ASSERTION, one file, the two links that stay inside, the four that do not left out")
                .containsExactly(1, 2, 4);
            assertThat(Arrays.asList(daemon.linkOf("/data/site/node_modules/.bin/lessc"),
                    daemon.linkOf("/data/site/node_modules/pkg")))
                .as("step 6b2: the kept links as the archive names them").containsExactly("../less/bin/lessc", "less");
            assertThat(Stream.of("/data/site/build/python3", "/data/site/up", "/data/site/node_modules/.bin/through",
                    "/data/site/held").filter(daemon::exists).toList())
                .as("step 6b2: an absolute link, one climbing out, one through the archive's link and one through"
                    + " the folder's are not written").isEmpty();
            // What stays refused whole is WRITING through a link, in whichever order the archive names the two.
            daemon.file("/data/through.tar", new TestTars().directory("late")
                .file("late/l/x", new byte[] {1}).symlink("late/l", "..").build());
            assertThat(keyOf(catchThrowable(() -> files.extract(FileRoot.app(id), "/data/through.tar", "/data",
                    new SpoolWatch()))))
                .as("step 6b2: a path that is a folder of the archive and a link of it is refused")
                .isEqualTo("files_archive_escapes");
            assertThat(daemon.exists("/data/late")).as("step 6b2: and nothing of it was written").isFalse();
            // The folder to unpack into is missing: said of the folder, the archive was found.
            assertThat(keyOf(catchThrowable(() -> files.extract(FileRoot.app(id), "/data/site.tar", "/data/nowhere",
                    new SpoolWatch()))))
                .as("step 6b2: a missing folder to unpack into is named as that").isEqualTo("files_archive_no_folder");

            // 6c. A failure's cause is said in words an assistant can act on, never "the log names it".
            assertThat(FileFailure.of(new IOException("write /tmp/x.part: No space left on device")).words().key())
                .as("step 6c: the controller's own disk filled").isEqualTo("files_failed_controller_full");
            assertThat(FileFailure.of(new IOException("Docker archive download timed out after 600000ms")).words()
                .key()).as("step 6c: the daemon stalled").isEqualTo("files_failed_stalled");
            // 6d. (R12 B1/P9) A kill for memory of the container it ran in, a folder at its size limit and a write the
            //     app's user may not make each say their cause, never "a cause Hohenheim does not recognise". Red on
            //     eb5e8894: all three read files_failed.
            assertThat(List.of(
                    FileFailure.of(new IOException("The container 'x-files' was killed: out of memory",
                        new IOException("Tar entry truncated with 327017 bytes missing"))).words().key(),
                    FileFailure.of(new IOException("File operation failed inside 'x' (exit 1): write: Disk quota"
                        + " exceeded")).words().key(),
                    FileFailure.of(new IOException("File operation failed inside 'x' (exit 1): mkdir: can't create"
                        + " directory '/data/plugins': Permission denied")).words().key()))
                .as("step 6d: THE ASSERTION, each cause in its own words")
                .containsExactly("files_failed_out_of_memory", "files_failed_limit_reached",
                    "files_failed_not_permitted");

            // 6e. A tool's write (file_write mode) lands the file with the permission bits it names, in the same
            //     write and asking the write's own right: a script made runnable; setuid refused before anything is
            //     written; an overwrite naming no mode keeps the bits the file has, one naming three digits sets them.
            FileVerbs verbs = new FileVerbs(files);
            byte[] script = "#!/bin/sh\necho ran\n".getBytes(StandardCharsets.UTF_8);
            assertThat(verbs.write(FileRoot.app(id), "/data/run.sh", script, "0755")).as("step 6e: written").isTrue();
            assertThat(List.of(Objects.requireNonNull(daemon.text("/data/run.sh")), daemon.modeOf("/data/run.sh")))
                .as("step 6e: THE ASSERTION, its text, runnable").containsExactly("#!/bin/sh\necho ran\n", 0755);
            int beforeSetuid = daemon.calls().size();
            assertThat(keyOf(catchThrowable(() -> verbs.write(FileRoot.app(id), "/data/run.sh",
                    "#!/bin/sh\nid\n".getBytes(StandardCharsets.UTF_8), "4755"))))
                .as("step 6e: setuid refused").isEqualTo("files_mode_refused");
            assertThat(List.of(daemon.calls().size() - beforeSetuid, daemon.modeOf("/data/run.sh")))
                .as("step 6e: before anything was written").containsExactly(0, 0755);
            byte[] again = "#!/bin/sh\necho again\n".getBytes(StandardCharsets.UTF_8);
            assertThat(verbs.write(FileRoot.app(id), "/data/run.sh", again, null)).as("step 6e: overwritten").isTrue();
            assertThat(List.of(Objects.requireNonNull(daemon.text("/data/run.sh")), daemon.modeOf("/data/run.sh")))
                .as("step 6e: the new text, its mode kept").containsExactly("#!/bin/sh\necho again\n", 0755);
            assertThat(verbs.write(FileRoot.app(id), "/data/run.sh", script, "640")).as("step 6e: again").isTrue();
            assertThat(daemon.modeOf("/data/run.sh")).as("step 6e: its bits as named").isEqualTo(0640);

            // 6f. A tool's write of an uploaded file (file_write upload) streams it into the volume through a part
            //     beside the target: binary bytes land byte for byte, owned and moded as a text write lands there; a
            //     part the daemon kept short, a stream that ends early, a room read too small and a container that
            //     runs no command each leave the file there byte for byte and no part behind, each in its own words; a
            //     folder made at the target between the check and the move is refused, nothing moved into it.
            byte[] binary = new byte[300_017];
            new Random(7).nextBytes(binary);
            binary[0] = (byte) 0xFF;
            binary[1] = (byte) 0xFE;
            byte[] other = new byte[200_003];
            new Random(11).nextBytes(other);
            verbs.write(FileRoot.app(id), "/data/text.txt", "text\n".getBytes(StandardCharsets.UTF_8), null);
            assertThat(verbs.uploadStreamed(FileRoot.app(id), "/data/blob.bin",
                new ByteArrayInputStream(binary), binary.length, null)).as("step 6f: written").isTrue();
            assertThat(daemon.bytesOf("/data/blob.bin")).as("step 6f: THE ASSERTION, byte for byte").isEqualTo(binary);
            assertThat(List.of(Objects.requireNonNull(daemon.ownerOf("/data/blob.bin")), daemon.modeOf("/data/blob.bin")))
                .as("step 6f: owned and moded as the text write beside it")
                .containsExactly(Objects.requireNonNull(daemon.ownerOf("/data/text.txt")), daemon.modeOf("/data/text.txt"));
            Runnable noPart = () -> assertThat(files.list(FileRoot.app(id), "/data").entries().stream()
                .map(InstanceFiles.Entry::name).filter(name -> name.endsWith(".part")).toList())
                .as("step 6f: no part left beside it").isEmpty();
            noPart.run();
            daemon.shortenNextPut(1000);
            assertThat(keyOf(catchThrowable(() -> verbs.uploadStreamed(FileRoot.app(id), "/data/blob.bin",
                new ByteArrayInputStream(other), other.length, null))))
                .as("step 6f: a part kept short is refused in words").isEqualTo("files_write_cut_short");
            assertThat(daemon.bytesOf("/data/blob.bin")).as("step 6f: the file is as it was").isEqualTo(binary);
            noPart.run();
            assertThat(keyOf(catchThrowable(() -> verbs.uploadStreamed(FileRoot.app(id), "/data/blob.bin",
                new ByteArrayInputStream(Arrays.copyOf(other, 5000)), other.length, null))))
                .as("step 6f: a stream that ends early fails").isEqualTo("files_failed");
            assertThat(daemon.bytesOf("/data/blob.bin")).as("step 6f: the file is as it was").isEqualTo(binary);
            noPart.run();
            daemon.roomIs(other.length - 1);
            int beforeRoom = daemon.calls().size();
            assertThat(keyOf(catchThrowable(() -> verbs.uploadStreamed(FileRoot.app(id), "/data/blob.bin",
                new ByteArrayInputStream(other), other.length, null))))
                .as("step 6f: too little room is refused in words").isEqualTo("files_write_no_room");
            assertThat(List.of(daemon.calls().size() - beforeRoom, Arrays.equals(daemon.bytesOf("/data/blob.bin"),
                binary))).as("step 6f: before anything was written").containsExactly(0, true);
            daemon.roomIs(Long.MAX_VALUE / 4096);
            daemon.stopped(true);
            assertThat(keyOf(catchThrowable(() -> verbs.uploadStreamed(FileRoot.app(id), "/data/blob.bin",
                new ByteArrayInputStream(other), other.length, null))))
                .as("step 6f: no command runs: a file there is not replaced").isEqualTo("files_write_stopped_replace");
            assertThat(daemon.bytesOf("/data/blob.bin")).as("step 6f: the file is as it was").isEqualTo(binary);
            assertThat(verbs.uploadStreamed(FileRoot.app(id), "/data/new.bin", new ByteArrayInputStream(other),
                other.length, null)).as("step 6f: a new file is still written").isTrue();
            assertThat(daemon.bytesOf("/data/new.bin")).as("step 6f: byte for byte").isEqualTo(other);
            daemon.shortenNextPut(1000);
            assertThat(keyOf(catchThrowable(() -> verbs.uploadStreamed(FileRoot.app(id), "/data/short.bin",
                new ByteArrayInputStream(other), other.length, null))))
                .as("step 6f: a new file kept short is never claimed written").isEqualTo("files_write_cut_short_new");
            daemon.stopped(false);
            daemon.folderAtNextMove();
            assertThat(keyOf(catchThrowable(() -> verbs.uploadStreamed(FileRoot.app(id), "/data/late.bin",
                new ByteArrayInputStream(other), other.length, null))))
                .as("step 6f: a folder made at the target before the move is refused in words")
                .isEqualTo("files_not_a_file");
            assertThat(List.of(Objects.requireNonNull(daemon.kindOf("/data/late.bin")),
                daemon.holdsAnythingUnder("/data/late.bin")))
                .as("step 6f: THE ASSERTION, the folder stands untouched, no part inside it")
                .containsExactly(FakeContainerFiles.Kind.DIRECTORY, false);
            noPart.run();

            // 7. A same-named FOREIGN container refuses EVERY mutating verb, rename and
            //    delete included (they used to carry no owner check at all).
            Map<String, String> foreign = new LinkedHashMap<>(OwnerLabels.of(InstanceModel.MODEL_ID, id));
            foreign.put(OwnerLabels.CONTROLLER, "someoneelse");
            daemon.relabel(foreign);
            before = daemon.calls().size();
            for (String verb : List.of("rename", "delete", "mkdir", "write")) {
                Throwable refused = catchThrowable(() -> {
                    switch (verb) {
                        case "rename" -> files.rename(FileRoot.app(id), "/data/hello.txt", "/data/moved.txt");
                        case "delete" -> files.delete(FileRoot.app(id), "/data/hello.txt");
                        case "mkdir" -> files.makeDirectory(FileRoot.app(id), "/data/new");
                        default -> files.write(FileRoot.app(id), "/data/hello.txt",
                            "hijack".getBytes(StandardCharsets.UTF_8));
                    }
                });
                assertThat(keyOf(refused)).as("step 7: '" + verb + "' on a foreign container")
                    .isEqualTo("files_failed");
                // The ownership refusal names the container, so it goes to the log, never into the answer
                // (515867d2a); that it refused before anything ran is the calls' count below.
                assertThat(refused.getMessage()).as("step 7: the answer keeps the driver's words out")
                    .doesNotContain("not attributably ours").doesNotContain(handle);
            }
            assertThat(daemon.calls()).as("step 7: nothing ran inside the foreign container")
                .hasSize(before);
            assertThat(daemon.text("/data/hello.txt")).as("step 7: its file is untouched")
                .isEqualTo("hello\n");
        });
    }

    /** The daemon's own lstat of a path, asked directly -- the counterfactual oracle. */
    private static boolean daemonSaysRegularFile(FakeContainerFiles daemon, String handle,
                                                 String path) {
        try {
            return new DockerClient(daemon).statArchivePath(handle, path).isRegularFile();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static int instanceRecord() {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "alpine");
        settings.put("tag", "latest");
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "files-containment");
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        TestWorkloads.declareVolumes(id, Map.of("data", "/data"));
        return id;
    }

    /** The largest archive spool in the controller's temporary folder at any progress report of an unpack. */
    private static final class SpoolWatch implements ProgressSink {

        private long largest;

        @Override
        public void reportProgress(double fraction) {
            try (Stream<Path> spools = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
                spools.filter(path -> path.getFileName().toString().startsWith("hohenheim-archive"))
                    .forEach(path -> this.largest = Math.max(this.largest, path.toFile().length()));
            } catch (IOException unlisted) {
                throw new UncheckedIOException(unlisted);
            }
        }

        @Override
        public void reportProgress(double fraction, @Nullable String message) {
            this.reportProgress(fraction);
        }

        @Override
        public void reportProgressMessage(@NonNull String message) {
        }

        @Override
        public void reportProgressPart() {
        }

        @Override
        public void addProgressParts(int parts) {
        }
    }

    private static byte[] gzipped(byte[] tar) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(tar);
        } catch (IOException unwritten) {
            throw new UncheckedIOException(unwritten);
        }
        return bytes.toByteArray();
    }

    private static byte[] zipped(String name, String text) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(text.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException unwritten) {
            throw new UncheckedIOException(unwritten);
        }
        return bytes.toByteArray();
    }
}
