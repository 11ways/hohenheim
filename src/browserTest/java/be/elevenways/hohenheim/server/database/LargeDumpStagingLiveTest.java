package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A real MongoDB on a remote Docker host whose plain dump would not fit its staging disk's room is backed up all the
 * same, compressed and encrypted as it streams into one staged file, staged on the disk with the most room, and the
 * stored dump restores in place the very documents it was made of, streamed from its artifact into the engine with no
 * plain dump staged; a real PostgreSQL whose restore input fails part way is left as it was.
 *
 * AIDEV-NOTE: the engine runs on the live ssh lane's host (daystrom, prefix bk1-), the staging disk is the
 * controller's: a small real disk is the user-writable tmpfs under /run/user, its free space shaped with a ballast file
 * between the compressed and the plain size, measured first. The engine is ephemeral, so its data is bounded by the
 * 1 GiB tmpfs every ephemeral engine gets; the plain dump is under a gigabyte, the shape of the proof is the same.
 * Each dump's and the restore's staging peak is sampled while it runs ({@link PeakStaged}): the bytes the disk had to
 * hold at once.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real remote Docker host and the controller's own small tmpfs
class LargeDumpStagingLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Unique per live class: the authorized_keys sweep is keyed on this name. */
    private static final String HOST = "bk1-dumps";

    /** The last Mongo line without AVX, which daystrom's CPU lacks; its shell is the legacy {@code mongo}. */
    private static final String MONGO_IMAGE = "mongo:4.4";

    /** The PostgreSQL every live database test on daystrom runs. */
    private static final String PG_IMAGE = "postgres:17-alpine";

    /** The small real disk: the user's own tmpfs, found by the user's id. */
    private static Path smallDisk;

    /** Batches of a thousand orders, each about 1.2 KB of BSON a deflate makes a few times smaller. */
    private static final int BATCHES = 700;

    private static final int BATCHES_PER_CALL = 100;

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static PrivateNetns netns;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requireSshLane();
        smallDisk = Path.of("/run/user").resolve(String.valueOf(
            Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid")));
        assertThat(Files.isWritable(smallDisk)).as("the user's own tmpfs to stage on, %s", smallDisk).isTrue();
        netns = PrivateNetns.installEnforcing();
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: the instance tier refuses to deploy unprotected");
        datasource = APP.database();
        Db.run(datasource, () -> {
            HostFixtures.admitLocal();
            remote.enrol(HOST);
            remote.enrollSshLaneThroughProduct(HOST);
            Row host = Models.get(HostModel.class).findByName(HOST);
            host.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
            host.set(HostModel.MODE, HostModel.MODE_SSH);
            host.set(HostModel.INCUS_URL, null);
            Models.get(HostModel.class).save(host);
            remote.admitThroughProduct(HOST);
        });
    }

    @AfterAll
    static void tearDown() {
        PrivateNetns.uninstall(netns);
        netns = null;
        if (remote != null) {
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        }
    }

    @Test
    void aMongoWhosePlainDumpWouldNotFitItsStagingIsBackedUpCompressedOnTheDiskWithMostRoom() {
        Db.run(datasource, () -> {
            try {
                journey();
            } catch (Exception failed) {
                throw new AssertionError(failed);
            }
        });
    }

    private static void journey() throws Exception {
        long stamp = System.nanoTime();
        String name = "bk1mongo" + stamp;
        String password = "bk1-pw-" + stamp;
        Path smallStaging = smallDisk.resolve("bk1-staging-" + stamp);
        Path smallArea = smallDisk.resolve("bk1-area-" + stamp);
        String pgName = "bk2pg" + stamp;
        Path ballast = smallDisk.resolve("bk1-ballast-" + stamp);
        Path bigDisk = Files.createTempDirectory("bk1-big");
        String previousBackupPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_PATH);
        String previousVolumeRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Recording databases = new Recording();
        try (DumpTargetFixture target = DumpTargetFixture.install("bk1-dump-target-" + stamp)) {
            // 1. A real Mongo on the remote host holds 700 000 orders.
            databases.create(name, ManagedDatabase.Engine.MONGO, MONGO_IMAGE, "appuser", password, "appdb", true,
                HOST);
            int databaseId = Models.get(DatabaseModel.class).findByName(name).get(DatabaseModel.ID);
            int there = Models.get(HostModel.class).findByName(HOST).get(HostModel.ID);
            long seeding = System.nanoTime();
            for (int from = 0; from < BATCHES; from += BATCHES_PER_CALL) {
                mongo(there, databaseId, password, seed(from, from + BATCHES_PER_CALL));
            }
            assertThat(mongo(there, databaseId, password, "print(db.getSiblingDB('appdb').orders.count())"))
                .as("step 1: the orders are in").isEqualTo(String.valueOf(BATCHES * 1000L));
            System.out.println("BK1 MEASURE: seeded " + BATCHES * 1000L + " orders in " + seconds(seeding) + " s");

            // 2. The plain dump, as every dump was staged before, written to a big disk: its bytes, time and peak.
            long plainStart = System.nanoTime();
            Path plain;
            long plainPeak;
            try (PeakStaged peak = new PeakStaged(bigDisk)) {
                plain = databases.backupToFile(name, bigDisk, "plain", InstanceOperationLock.Contention.QUEUE,
                    DumpForm.PLAIN);
                plainPeak = peak.stop();
            }
            double plainSeconds = seconds(plainStart);
            long plainBytes = Files.size(plain);
            System.out.println("BK1 MEASURE: plain dump " + plainBytes + " bytes in " + plainSeconds + " s, staging peak "
                + plainPeak + " bytes");

            // 3. THE CHOICE: the configured staging root on the small disk, a storage area of this machine on a big
            //    one: the backup is staged on the area, compressed and encrypted, the only file in its directory.
            Files.createDirectories(smallStaging);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH, smallStaging.toString());
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, bigDisk.toString());
            long sealedStart = System.nanoTime();
            Row onArea;
            long sealedPeak;
            try (PeakStaged peak = new PeakStaged(bigDisk)) {
                onArea = DatabaseBackups.backUp(databases, name);
                sealedPeak = peak.stop();
            }
            double sealedSeconds = seconds(sealedStart);
            long sealedBytes = onArea.get(DatabaseDumpModel.SIZE_BYTES);
            System.out.println("BK1 MEASURE: streamed sealed dump " + sealedBytes + " bytes in " + sealedSeconds
                + " s, staged in " + databases.directories.getLast() + ", staging peak " + sealedPeak
                + " bytes; the two-file path held plain and sealed at once: " + (plainBytes + sealedBytes) + " bytes");
            assertThat((String) onArea.get(DatabaseDumpModel.STATUS)).as("step 3: complete")
                .isEqualTo(BackupStatus.COMPLETE.key());
            assertThat(databases.directories.getLast().getParent())
                .as("step 3: THE ASSERTION, staged on the area with the most room")
                .isEqualTo(DatabaseBackups.areaStagingRoot(bigDisk));
            assertThat(databases.files.getLast()).as("step 3: one sealed file, no plain dump beside it")
                .singleElement().asString().endsWith(".archive.hdb");
            assertThat(sealedBytes * 2).as("step 3: the stream is compressed well under half the plain dump")
                .isLessThan(plainBytes);
            assertThat(sealedPeak).as("step 3: THE MEASUREMENT, the staging disk never held more than the artifact")
                .isPositive().isLessThanOrEqualTo(sealedBytes);

            // 4. The small disk shaped: room past its reserve for the compressed dump, not for the plain one. The
            //    area moves onto the small disk too, so the configured root is the only staging disk.
            Files.createDirectories(smallArea);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, smallArea.toString());
            long headroom = (sealedBytes + plainBytes) / 2;
            long keep = DatabaseBackups.DUMP_FREE_RESERVE_BYTES + ReservedDiskOutput.CHECK_EVERY_BYTES + headroom;
            fill(ballast, Files.getFileStore(smallDisk).getUsableSpace() - keep);
            long shapedFree = Files.getFileStore(smallDisk).getUsableSpace();
            System.out.println("BK1 MEASURE: small disk " + smallDisk + " shaped to " + shapedFree + " bytes free ("
                + headroom + " past its reserve and one check)");
            assertThat(shapedFree - DatabaseBackups.DUMP_FREE_RESERVE_BYTES)
                .as("step 4: the plain dump would not fit past the reserve").isLessThan(plainBytes);

            // 5. A plain dump staged there is stopped while it is written, in words, and leaves nothing.
            Path plainStaging = DatabaseBackups.stagingDirectory("bk1-plain-");
            assertThat(plainStaging.getParent()).as("step 5: on the small disk")
                .isEqualTo(smallStaging.resolve(DatabaseBackups.STAGING_SUBDIRECTORY));
            Throwable stopped = catchThrowable(() -> databases.backupToFile(name, plainStaging, "plain",
                InstanceOperationLock.Contention.QUEUE, DumpForm.PLAIN));
            assertThat(stopped).as("step 5: the plain dump ran short").isInstanceOf(DumpOverCap.class)
                .hasMessageContaining("ran short").hasMessageContaining("the partial file was deleted");
            assertThat(DumpOverCap.wordsOf(stopped)).as("step 5: in its words").isNotNull()
                .satisfies(words -> assertThat(words.key()).isEqualTo("dump_ran_short"));
            try (Stream<Path> left = Files.list(plainStaging)) {
                assertThat(left.toList()).as("step 5: nothing left").isEmpty();
            }
            FileTrees.delete(plainStaging);

            // 6. THE ASSERTION: the backup of the same database on the same shaped disk is stored, staged there.
            long shapedStart = System.nanoTime();
            Row onSmall;
            long shapedPeak;
            try (PeakStaged peak = new PeakStaged(smallStaging)) {
                onSmall = DatabaseBackups.backUp(databases, name);
                shapedPeak = peak.stop();
            }
            long onSmallBytes = onSmall.get(DatabaseDumpModel.SIZE_BYTES);
            System.out.println("BK1 MEASURE: streamed sealed dump on the shaped disk " + onSmallBytes + " bytes in "
                + seconds(shapedStart) + " s, staging peak " + shapedPeak + " bytes");
            assertThat((String) onSmall.get(DatabaseDumpModel.STATUS)).as("step 6: complete")
                .isEqualTo(BackupStatus.COMPLETE.key());
            assertThat(databases.directories.getLast().getParent()).as("step 6: staged on the small disk")
                .isEqualTo(smallStaging.resolve(DatabaseBackups.STAGING_SUBDIRECTORY));
            assertThat(shapedPeak).as("step 6: its staging peak stayed under the plain dump")
                .isLessThanOrEqualTo(onSmallBytes).isLessThan(plainBytes);

            // 7. A restore reads it verified whole without a byte of plaintext on the disk: the very archive the
            //    plain dump is, streamed from the artifact, which is the only file staged.
            Path work = Files.createTempDirectory(bigDisk, "d2-fetch");
            DumpSource.Sealed fetched = DatabaseBackups.openVerified(onSmall, work);
            assertThat(fetched.size()).as("step 7: the plain archive's size").isEqualTo(plainBytes);
            try (InputStream streamed = fetched.open()) {
                assertThat(streamed.readNBytes(4)).as("step 7: a mongodump archive").isEqualTo(head(plain));
            }
            try (Stream<Path> staged = Files.list(work)) {
                assertThat(staged.map(file -> file.getFileName().toString()).toList())
                    .as("step 7: the artifact alone is staged").containsExactly("dump.hdb");
            }
            FileTrees.delete(work);

            // 8. THE RESTORE: the ballast gone and the staging back on the big disk, the orders dropped from the
            //    database, the dump made on the shaped disk restores them in place: the very documents, hashed as
            //    they were before the drop, streamed from the artifact, so the staging disk held the artifact and the
            //    pre-restore dump, never the plain archive. (In place: a new database is a persistent engine, which
            //    this test host has no quota-capable volume backend for.)
            Files.delete(ballast);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH,
                bigDisk.resolve("restore-root").toString());
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, bigDisk.toString());
            String count = "print(db.getSiblingDB('appdb').orders.count())";
            String hash = "print(db.getSiblingDB('appdb').runCommand({dbHash: 1, collections: ['orders']})"
                + ".collections.orders)";
            String sourceHash = mongo(there, databaseId, password, hash);
            mongo(there, databaseId, password, "db.getSiblingDB('appdb').orders.drop()");
            assertThat(mongo(there, databaseId, password, count)).as("step 8: the orders are gone").isEqualTo("0");
            long restoreStart = System.nanoTime();
            long restorePeak;
            Row preRestore;
            try (PeakStaged peak = new PeakStaged(bigDisk)) {
                preRestore = DatabaseRestores.restoreInPlace(databases, onSmall.get(DatabaseDumpModel.ID)).record();
                restorePeak = peak.stop();
            }
            long preRestoreBytes = preRestore.get(DatabaseDumpModel.SIZE_BYTES);
            System.out.println("BK2 MEASURE: restored in place in " + seconds(restoreStart) + " s, staging peak "
                + restorePeak + " bytes; the artifact " + onSmallBytes + " bytes, the pre-restore dump "
                + preRestoreBytes + " bytes, the plain archive " + plainBytes + " bytes");
            assertThat(restorePeak).as("step 8: THE MEASUREMENT, the staging held the two artifacts, no plain archive")
                .isPositive().isLessThanOrEqualTo(onSmallBytes + preRestoreBytes).isLessThan(plainBytes);
            assertThat(mongo(there, databaseId, password, count)).as("step 8: every order restored")
                .isEqualTo(String.valueOf(BATCHES * 1000L));
            assertThat(mongo(there, databaseId, password, hash))
                .as("step 8: THE ASSERTION, the restored orders hash as they did before the drop")
                .isNotBlank().isEqualTo(sourceHash);

            // 9. A PostgreSQL restore whose input fails part way (its verified artifact cut in half before the load
            //    reads it again) is refused naming the input, and the database is as it was: the load commits only
            //    after the dump's last byte. The intact artifact then restores.
            databases.create(pgName, ManagedDatabase.Engine.POSTGRES, PG_IMAGE, "appuser", password, "appdb", true,
                HOST);
            int pgId = Models.get(DatabaseModel.class).findByName(pgName).get(DatabaseModel.ID);
            psql(there, pgId, password, "CREATE TABLE things (n integer, note text); INSERT INTO things"
                + " SELECT g, md5(g::text) FROM generate_series(1, 20000) g");
            Row pgDump = DatabaseBackups.backUp(databases, pgName);
            psql(there, pgId, password, "INSERT INTO things VALUES (-1, 'after the dump')");
            Path pgWork = Files.createTempDirectory(bigDisk, "bk2-pg");
            DumpSource.Sealed verified = DatabaseBackups.openVerified(pgDump, pgWork);
            long whole = Files.size(verified.artifact());
            try (FileChannel artifact = FileChannel.open(verified.artifact(), StandardOpenOption.WRITE)) {
                artifact.truncate(whole / 2);
            }
            long cutStart = System.nanoTime();
            Throwable cut = catchThrowable(() -> databases.restoreFromFile(pgName, verified,
                InstanceOperationLock.Contention.QUEUE));
            System.out.println("BK2 MEASURE: a load cut at byte " + whole / 2 + " of " + whole + " refused in "
                + seconds(cutStart) + " s: " + cut);
            assertThat(cut).as("step 9: refused naming its input").isInstanceOf(IOException.class)
                .hasMessageContaining("Docker exec input failed while the command was reading it");
            assertThat(RestoreFailure.wordsOf(cut)).as("step 9: in the words of a backup that failed its check")
                .isNotNull().satisfies(words -> assertThat(words.key())
                    .isEqualTo("database_restore_backup_failed_check"));
            assertThat(seconds(cutStart)).as("step 9: at once, never after the stall watchdog").isLessThan(60.0);
            assertThat(psql(there, pgId, password, "SELECT count(*) || ' ' || min(n) FROM things"))
                .as("step 9: THE ASSERTION, the database as it was, the row after the dump included")
                .isEqualTo("20001 -1");
            FileTrees.delete(pgWork);
            DatabaseRestores.restoreInPlace(databases, pgDump.get(DatabaseDumpModel.ID));
            assertThat(psql(there, pgId, password, "SELECT count(*) || ' ' || min(n) FROM things"))
                .as("step 9: the intact artifact restores the dumped rows").isEqualTo("20000 1");
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH, previousBackupPath);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, previousVolumeRoot);
            Files.deleteIfExists(ballast);
            FileTrees.deleteQuietly(smallStaging);
            FileTrees.deleteQuietly(smallArea);
            FileTrees.deleteQuietly(bigDisk);
            for (String each : List.of(pgName, name)) {
                try {
                    databases.destroy(each, true);
                } catch (IOException | RuntimeException alreadyGone) {
                    System.out.println("=== cleanup: database " + each + " -> " + alreadyGone.getMessage());
                }
            }
        }
    }

    /** The database service, recording each dump's directory and the files in it once written. */
    private static final class Recording extends DatabaseService {

        final List<Path> directories = new ArrayList<>();
        final List<List<String>> files = new ArrayList<>();

        @Override
        public Path backupToFile(String name, Path directory, String baseName,
                                 InstanceOperationLock.@NonNull Contention contention, @NonNull DumpForm form)
                throws IOException {
            this.directories.add(directory);
            Path written = super.backupToFile(name, directory, baseName, contention, form);
            try (Stream<Path> listed = Files.list(directory)) {
                this.files.add(listed.map(file -> file.getFileName().toString()).sorted().toList());
            }
            return written;
        }
    }

    /** The most bytes a folder's tree held at once above what it held when sampling began, sampled as a dump runs. */
    private static final class PeakStaged implements AutoCloseable {

        private static final Duration EVERY = Duration.ofMillis(20);

        private final Path root;
        private final long baseline;
        private final Thread sampler;
        private volatile boolean stopped;
        private volatile long peak;

        PeakStaged(Path root) {
            this.root = root;
            this.baseline = treeBytes(root);
            this.peak = this.baseline;
            this.sampler = Thread.ofPlatform().daemon().name("bk1-peak-staged").start(() -> {
                try {
                    while (!this.stopped) {
                        this.sample();
                        Pace.sleep(EVERY, () -> this.stopped);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
        }

        private void sample() {
            this.peak = Math.max(this.peak, treeBytes(this.root));
        }

        /** @return the peak above the baseline; stopping again answers the same */
        long stop() throws InterruptedException {
            if (!this.stopped) {
                this.stopped = true;
                this.sampler.join();
                this.sample();
            }
            return this.peak - this.baseline;
        }

        @Override
        public void close() throws InterruptedException {
            this.stop();
        }

        /** The bytes of every regular file under {@code root}; a file deleted while it is walked counts nothing. */
        private static long treeBytes(Path root) {
            long[] total = {0};
            try {
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public @NonNull FileVisitResult visitFile(@NonNull Path file, @NonNull BasicFileAttributes attrs) {
                        total[0] += attrs.isRegularFile() ? attrs.size() : 0;
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public @NonNull FileVisitResult visitFileFailed(@NonNull Path file, @NonNull IOException gone) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
            return total[0];
        }
    }

    /** A legacy-shell script inserting batches {@code from} to {@code to} of a thousand orders. */
    private static String seed(int from, int to) {
        return "var words = ['invoice', 'order', 'customer', 'paid', 'bank', 'transfer', 'shipment', 'delivered',"
            + " 'warehouse', 'returned', 'refund', 'address', 'street', 'city', 'postal', 'country', 'product',"
            + " 'quantity', 'price', 'discount', 'total', 'tax', 'currency', 'euro', 'note', 'urgent', 'pending',"
            + " 'approved', 'rejected', 'review'];"
            + " var orders = db.getSiblingDB('appdb').orders;"
            + " for (var b = " + from + "; b < " + to + "; b++) { var docs = [];"
            + " for (var i = 0; i < 1000; i++) { var n = b * 1000 + i; var text = [];"
            + " for (var w = 0; w < 150; w++) { text.push(words[Math.floor(Math.random() * words.length)]); }"
            + " docs.push({ n: n, customer: 'customer-' + n + '@example.com', note: text.join(' ') }); }"
            + " orders.insertMany(docs, { ordered: false }); }";
    }

    /** Runs a script in the database's engine as its own user, by the legacy shell, and returns what it printed. */
    private static String mongo(int serverId, int databaseId, String password, String script) throws IOException {
        String handle = DatabaseInstances.handleOf(databaseId);
        assertThat(handle).as("database %s has an engine", databaseId).isNotNull();
        DockerClient.ExecResult result = new HostService().clientFor(serverId).exec(handle, List.of(
            "mongo", "--username", "appuser", "--password", password, "--authenticationDatabase", "admin",
            "--quiet", "--eval", script), List.of(), DockerClient.LONG_OP_TIMEOUT_MS);
        assertThat(result.exitCode()).withFailMessage("mongo failed: %s", result.stderr()).isZero();
        return result.stdout().trim();
    }

    /** Runs one statement in the database's PostgreSQL as its own user and returns what it printed, tuples only. */
    private static String psql(int serverId, int databaseId, String password, String sql) throws IOException {
        String handle = DatabaseInstances.handleOf(databaseId);
        assertThat(handle).as("database %s has an engine", databaseId).isNotNull();
        DockerClient.ExecResult result = new HostService().clientFor(serverId).exec(handle, List.of(
            "psql", "-U", "appuser", "-d", "appdb", "-v", "ON_ERROR_STOP=1", "-tAc", sql),
            List.of("PGPASSWORD=" + password), DockerClient.LONG_OP_TIMEOUT_MS);
        assertThat(result.exitCode()).withFailMessage("psql failed: %s", result.stderr()).isZero();
        return result.stdout().trim();
    }

    /** Writes {@code bytes} of zeros into {@code file}; a tmpfs holds every one of them. */
    private static void fill(Path file, long bytes) throws IOException {
        ByteBuffer zeros = ByteBuffer.allocate(8 << 20);
        try (FileChannel out = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            long left = bytes;
            while (left > 0) {
                zeros.clear().limit((int) Math.min(zeros.capacity(), left));
                left -= out.write(zeros);
            }
        }
    }

    private static byte[] head(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return in.readNBytes(4);
        }
    }

    private static double seconds(long startNanos) {
        return Math.round((System.nanoTime() - startNanos) / 1e8) / 10.0;
    }
}
