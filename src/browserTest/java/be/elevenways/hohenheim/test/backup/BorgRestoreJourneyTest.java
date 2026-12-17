package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgKeys;
import be.elevenways.hohenheim.server.backup.borg.BorgRestores;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A backup in a Borg repository restored (design BG0 module 3), against the real {@code borg serve} of
 * BorgRepositoryJourneyTest's server, every fetch a real helper of Hohenheim's Borg image: an older backup as a new
 * app, its files as its archive lists them; in place with the fetch killed half way and the app found as it was, then
 * one folder alone and all of them; hostile manifests refused before anything is made; and a world that knows only
 * the repository's address and passphrase finding every backup and restoring it.
 *
 * AIDEV-NOTE: the folders here lie on FakeHostVolumes' real paths, whose copies are Java file copies (no owners,
 * links followed): owners, modes, times, links and sparse files are compared between Borg's own list of the archive
 * and the folder a restore wrote, never through such a copy. A real filesystem's copies are BorgRestoreLiveTest's.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: needs the Docker socket and internet for the image build; runs via `zenit-dev test --all`
class BorgRestoreJourneyTest extends HohenheimHttpTestBase {

    private static final String SERVER = be.elevenways.hohenheim.model.HostModel.LOCAL_HOST_NAME;

    private static final Duration WAIT = Duration.ofMinutes(3);

    /** What the app's kept folder holds before its first backup: owners, modes, times, links and a sparse file. */
    private static final String RICH = "cd /data && printf one > notes.txt && chown 1234:5678 notes.txt"
        + " && chmod 0640 notes.txt && touch -d '2020-01-02 03:04:05' notes.txt && mkdir -p sub && printf deep"
        + " > sub/deep.txt && chmod 0700 sub && ln notes.txt hard.txt && ln -s notes.txt soft.txt"
        + " && dd if=/dev/zero of=sparse.bin bs=1 count=0 seek=8388608 2>/dev/null && printf end >> sparse.bin";

    @AfterAll
    static void stopTheServer() throws IOException {
        BorgRepositoryJourneyTest.stopTheServer();
    }

    /**
     * An older backup as a new app: its folders as the archive lists them (owners by number, modes, times, links, a
     * sparse file's size), the folder not kept made empty, the app it came from untouched.
     */
    @Test
    void anOlderBackupComesBackAsANewAppWithItsFilesAsTheyWere() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "restore");
        InstanceBackups backups = new InstanceBackups();
        try {
            int app = world.app();
            inApp(app, RICH);
            // 1. Two backups, the folder changed between them.
            int first = backups.backupNow(app);
            inApp(app, "printf two > /data/notes.txt && rm /data/sub/deep.txt");
            backups.backupNow(app);
            String archive = remoteKey(first);
            String listed = archiveListing(world, archive);
            System.out.println("BG3 STEP 1: " + archive + "\n" + listed);

            // 2. The older one as a new app: every entry as Borg lists it, the bytes of the first backup.
            long started = System.nanoTime();
            InstanceBackups.Restored restored = backups.restoreToNew(first, "bg3-new-" + world.tag(), null);
            world.apps().add(restored.instanceId());
            System.out.println("BG3 STEP 2: new app in " + (System.nanoTime() - started) / 1_000_000 + " ms");
            assertThat(folderListing(restored.instanceId(), "data")).as("step 2: THE ASSERTION, as the archive lists it")
                .isEqualTo(listed);
            assertThat(inApp(restored.instanceId(), "cat /data/notes.txt && cat /data/sub/deep.txt"))
                .as("step 2: the older bytes").isEqualTo("onedeep");
            assertThat(inApp(restored.instanceId(), "ls -A /cache")).as("step 2: not kept, made empty").isEmpty();
            assertThat(inApp(app, "cat /data/notes.txt")).as("step 2: the source untouched").isEqualTo("two");
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /**
     * In place: a fetch killed half way leaves the app as it was, running, nothing beside its folders; one folder
     * alone comes back with the other untouched; then every folder.
     */
    @Test
    void inPlaceAKilledFetchLeavesTheAppAsItWasThenOneFolderAndAllComeBack() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "inplace");
        InstanceBackups backups = new InstanceBackups();
        try {
            int app = world.app();
            inApp(app, "head -c 67108864 /dev/urandom > /data/big.bin && printf old > /logs/app.log");
            int first = backups.backupNow(app);
            inApp(app, "printf new > /data/notes.txt && printf new > /logs/app.log");

            // 1. A fetch killed half way: refused, the app as it was and running, nothing left beside its folders.
            CompletableFuture<Integer> killed = BorgRepositoryJourneyTest.inBackground(() ->
                backups.restoreInPlace(first, () -> { }).before());
            String helper = Retry.of(Backoff.fixed(Duration.ofMillis(100)), 1800).run(() -> fetching(app));
            new HostService().clientFor(SERVER).stopContainer(helper, 0);
            Throwable failed = catchThrowable(killed::join);
            System.out.println("BG3 STEP 1: " + failed);
            assertThat(failed).as("step 1: killed").isNotNull();
            assertThat(inApp(app, "cat /data/notes.txt /logs/app.log")).as("step 1: THE ASSERTION, as it was")
                .isEqualTo("newnew");
            assertThat(BorgRepositoryJourneyTest.heldCopies(world.root())).as("step 1: nothing beside").isEmpty();
            Row stood = Objects.requireNonNull(Models.get(InstanceModel.class).findById(app));
            assertThat((Object) stood.get(InstanceModel.RESTORE_SETTLED)).as("step 1: no restore recorded").isNull();

            // 2. One folder alone: logs back, data as it is.
            long started = System.nanoTime();
            backups.restoreInPlace(first, "logs", () -> { });
            System.out.println("BG3 STEP 2: one folder in " + (System.nanoTime() - started) / 1_000_000 + " ms");
            assertThat(inApp(app, "cat /data/notes.txt /logs/app.log")).as("step 2: logs alone").isEqualTo("newold");

            // 3. A folder it keeps none of by that name is refused in words naming the ones it keeps.
            Throwable unknown = catchThrowable(() -> backups.restoreInPlace(first, "nothing", () -> { }));
            assertThat(String.valueOf(unknown)).as("step 3: refused").contains("nothing");

            // 4. Every folder, its bytes as the backup held them, nothing left beside.
            String before = inApp(app, "sha256sum /data/big.bin | cut -c1-64");
            backups.restoreInPlace(first, () -> { });
            assertThat(inApp(app, "cat /data/notes.txt /logs/app.log")).as("step 4: all back").isEqualTo("oneold");
            assertThat(inApp(app, "sha256sum /data/big.bin | cut -c1-64")).as("step 4: the bytes").isEqualTo(before);
            assertThat(BorgRepositoryJourneyTest.heldCopies(world.root())).as("step 4: nothing beside").isEmpty();
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /**
     * Archives no row made: a hostile manifest (a name upwards, an absolute one, a name twice) is refused before
     * anything is made and a size that lies is Borg's own; then a world knowing only the repository's address and
     * passphrase lists every backup and restores it as a new app.
     */
    @Test
    void foundArchivesAreCheckedAndAFreshWorldRestoresFromAddressAndPassphrase() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "found");
        InstanceBackups backups = new InstanceBackups();
        AccessContext operator = TenantConduits.operator();
        BorgServer repositories = BorgRepositoryJourneyTest.server();
        try {
            int app = world.app();
            int made = backups.backupNow(app);
            String real = BorgRepositoryJourneyTest.borg(world.path(), world.passphrase(), "extract", "--stdout",
                BorgHelper.ARCHIVE_PREFIX + remoteKey(made), BackupManifest.BORG_MANIFEST_PATH).output();
            Map<String, Object> manifest = RawValues.map(new Dry().parse(real));

            // 1. Hostile manifests, each in an archive of Hohenheim's name form no row made: refused in words.
            Map<String, String> hostile = new LinkedHashMap<>();
            hostile.put("upwards", hostileManifest(manifest, "..", 1));
            hostile.put("absolute", hostileManifest(manifest, "/etc", 1));
            hostile.put("twice", twice(manifest));
            hostile.put("lies", hostileManifest(manifest, "data", 1));
            int serial = 990000;
            Map<String, String> names = new LinkedHashMap<>();
            for (Map.Entry<String, String> each : hostile.entrySet()) {
                String name = "hohenheim-" + ControllerIdentity.token() + "-AP" + (++serial)
                    + "-20261201T000000Z-" + serial;
                names.put(each.getKey(), name);
                plant(repositories, world, name, each.getValue());
            }
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(world.name())));
            for (String kind : List.of("upwards", "absolute", "twice")) {
                Row found = row(names.get(kind));
                Throwable refused = catchThrowable(() -> backups.restoreToNew(found.get(InstanceBackupModel.ID),
                    "bg3-hostile-" + kind + "-" + world.tag(), null));
                System.out.println("BG3 STEP 1 " + kind + ": " + refused);
                assertThat(refused).as("step 1: " + kind + " refused").isNotNull();
                assertThat(Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq("bg3-hostile-" + kind
                    + "-" + world.tag())).first()).as("step 1: " + kind + ", nothing made").isNull();
            }
            BorgRestores.Opened lies = BorgRestores.open(row(names.get("lies")));
            assertThat(lies.manifest().hostVolumes().getFirst().payload().size())
                .as("step 1: THE ASSERTION, a size that lies is Borg's own").isEqualTo(lies.bytes().get("data"))
                .isGreaterThan(2_000_000L);

            // 2. A fresh world: the app, its rows and the storage gone; only the address and passphrase given.
            String folder = inApp(app, "cat /data/notes.txt");
            new InstanceService().destroy(app, be.elevenways.hohenheim.server.instance.UnfinishedDestroys.Policy
                .REQUESTED);
            world.apps().remove((Integer) app);
            int storage = world.storageId();
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.TARGET_ID.eq(storage)).delete();
            Models.get(BackupTargetModel.class).find().where(BackupTargetModel.ID.eq(storage)).delete();
            repositories.authorize(BorgKeys.pendingPublicKey().fileLine());
            String fresh = world.name() + " again";
            assertThat(world.admin().call("backup_target_set", Map.of("name", fresh, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", repositories.address("root",
                    world.path()), "host_key", repositories.hostKey(), "passphrase", world.passphrase()))).error())
                .as("step 2: attached by address and passphrase").isFalse();
            int again = Objects.requireNonNull(BorgRepositoryJourneyTest.named(fresh)).get(BackupTargetModel.ID);
            List<Row> listed = Retry.of(Backoff.fixed(Duration.ofMillis(500)), 240).run(() -> {
                List<Row> rows = Models.get(InstanceBackupModel.class).find().noCache()
                    .where(InstanceBackupModel.TARGET_ID.eq(again)).all();
                if (rows.size() < 1 + hostile.size()) {
                    throw new IOException("read " + rows.size() + " backups so far");
                }
                return rows;
            });
            assertThat(listed).as("step 2: every archive a row, found").allMatch(each -> Boolean.TRUE.equals(
                RawValues.map(each.get(InstanceBackupModel.SUMMARY)).get(InstanceBackupModel.SUMMARY_FOUND)));
            Row ours = row(remoteKey(made));
            long started = System.nanoTime();
            InstanceBackups.Restored back = backups.restoreToNew(ours.get(InstanceBackupModel.ID),
                "bg3-fresh-" + world.tag(), null);
            world.apps().add(back.instanceId());
            System.out.println("BG3 STEP 2: fresh restore in " + (System.nanoTime() - started) / 1_000_000 + " ms");
            assertThat(inApp(back.instanceId(), "cat /data/notes.txt")).as("step 2: THE ASSERTION, restored")
                .isEqualTo(folder);
        } catch (Violations told) {
            throw new AssertionError(TenantConduits.operator().text(StoredRefusalWords.wordsOf(told)), told);
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /** @return what the command printed in the app's container, which must exit 0 */
    private static @NonNull String inApp(int app, @NonNull String script) throws IOException {
        String handle = new InstanceService().resolve(app).spec().handle();
        DockerClient.ExecResult result = new HostService().clientFor(SERVER).exec(handle,
            List.of("sh", "-c", script));
        if (result.exitCode() != 0) {
            throw new IOException(script + " exited " + result.exitCode() + ": " + result.output());
        }
        return result.stdout().strip();
    }

    /** @return each entry of a folder of the app: path, owner and group by number, mode, mtime, type, link target */
    private static @NonNull String folderListing(int app, @NonNull String folder) throws IOException {
        return sorted(inApp(app, "cd /" + folder + " && find . -mindepth 1 | while read -r f; do printf '%s %s\\n'"
            + " \"$(stat -c '%n %u %g %a %Y %F' \"$f\")\" \"$(readlink \"$f\" || true)\"; done"));
    }

    /** @return the lines, each stripped, in order */
    private static @NonNull String sorted(@NonNull String lines) {
        List<String> each = new ArrayList<>();
        for (String line : lines.split("\n")) {
            each.add(line.strip());
        }
        each.sort(null);
        return String.join("\n", each);
    }

    /** @return the same, as Borg lists the folder {@code data} in the archive */
    private static @NonNull String archiveListing(BorgRepositoryJourneyTest.@NonNull Attached world,
                                                  @NonNull String archive) throws IOException {
        String listed = BorgRepositoryJourneyTest.borg(world.path(), world.passphrase(), "list", "--format",
            "{path}\t{uid}\t{gid}\t{mode}\t{mtime:%s}\t{type}\t{source}{NL}", BorgHelper.ARCHIVE_PREFIX + archive,
            "data/data").output();
        List<String> lines = new ArrayList<>();
        for (String line : listed.split("\n")) {
            String[] parts = line.split("\t", -1);
            if (parts.length < 7 || parts[0].equals("data/data")) {
                continue;
            }
            String type = switch (parts[5]) {
                case "d" -> "directory";
                case "l" -> "symbolic link";
                default -> "regular file";
            };
            lines.add("./" + parts[0].substring("data/data/".length()) + " " + parts[1] + " " + parts[2] + " "
                + modeBits(parts[3]) + " " + parts[4] + " " + type + " " + ("l".equals(parts[5]) ? parts[6] : ""));
        }
        return sorted(String.join("\n", lines));
    }

    /** @return the permission bits of {@code ls}'s mode text ({@code -rw-r-----}) in octal digits */
    private static String modeBits(@NonNull String mode) {
        int bits = 0;
        for (int at = 1; at < 10; at++) {
            bits = bits * 2 + (mode.charAt(at) == '-' ? 0 : 1);
        }
        return Integer.toOctalString(bits);
    }

    /** @return the helper fetching a folder of the app now, once one runs */
    private static @NonNull String fetching(int app) throws IOException {
        for (Object entry : new HostService().clientFor(SERVER).listContainers(false)) {
            if (entry instanceof Map<?, ?> summary && summary.get("Labels") instanceof Map<?, ?> labels
                    && String.valueOf(app).equals(labels.get(BorgHelper.RESTORE_LABEL))
                    && summary.get("Names") instanceof List<?> named && !named.isEmpty()) {
                return String.valueOf(named.getFirst()).replaceFirst("^/", "");
            }
        }
        throw new IOException("no helper fetches a folder of app " + app + " yet");
    }

    /** @return the manifest with its one kept folder renamed and its size said as {@code size} */
    private static @NonNull String hostileManifest(@NonNull Map<String, Object> manifest, @NonNull String name,
                                                   long size) {
        Map<String, Object> copy = new LinkedHashMap<>(manifest);
        List<Object> volumes = new ArrayList<>();
        for (Object each : RawValues.list(manifest.get("host_volumes"))) {
            Map<String, Object> volume = new LinkedHashMap<>(RawValues.map(each));
            if ("data".equals(volume.get("name"))) {
                volume.put("name", name);
                volume.put("file", name);
                volume.put("size", size);
            }
            volumes.add(volume);
        }
        copy.put("host_volumes", volumes);
        return new Dry().toJson(copy);
    }

    /** @return the manifest naming its first kept folder twice */
    private static @NonNull String twice(@NonNull Map<String, Object> manifest) {
        Map<String, Object> copy = new LinkedHashMap<>(manifest);
        List<Object> volumes = new ArrayList<>(RawValues.list(manifest.get("host_volumes")));
        volumes.add(volumes.getFirst());
        copy.put("host_volumes", volumes);
        return new Dry().toJson(copy);
    }

    /** Makes an archive of that name on the repository's own server: the manifest given and a small data folder. */
    private static void plant(@NonNull BorgServer repositories, BorgRepositoryJourneyTest.@NonNull Attached world,
                              @NonNull String name, @NonNull String manifest) throws IOException {
        repositories.exec("sh", "-c", "set -e; rm -rf /tmp/bg3 && mkdir -p /tmp/bg3/hohenheim /tmp/bg3/data/data"
            + " /tmp/bg3/data/logs && printf '%s' \"$1\" > /tmp/bg3/hohenheim/manifest.json"
            + " && head -c 2097152 /dev/urandom > /tmp/bg3/data/data/big.bin && printf x > /tmp/bg3/data/logs/app.log"
            + " && cd /tmp/bg3 && BORG_PASSPHRASE=\"$2\" BORG_UNKNOWN_UNENCRYPTED_REPO_ACCESS_IS_OK=yes"
            + " /usr/local/bin/borg create \"$3::$4\" hohenheim data", "plant", manifest, world.passphrase(),
            world.path(), name);
    }

    private static @NonNull String remoteKey(int backupId) {
        return String.valueOf((Object) Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(backupId))
            .get(InstanceBackupModel.REMOTE_KEY));
    }

    private static @NonNull Row row(@NonNull String archive) {
        return Objects.requireNonNull(Models.get(InstanceBackupModel.class).find().noCache()
            .where(InstanceBackupModel.REMOTE_KEY.eq(archive)).first(), "a row of " + archive);
    }
}
