package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.storage.s3.server.S3Mount;
import be.elevenways.zenit.storage.s3.server.S3StorageAdapter;
import be.elevenways.zenit.storage.s3.test.support.GarageServer;
import be.elevenways.zenit.storage.sftp.server.SftpStorageAdapter;
import be.elevenways.zenit.storage.sftp.server.SftpStorageKind;
import be.elevenways.zenit.storage.sftp.server.SftpStorageMount;
import be.elevenways.zenit.storage.sftp.test.support.SftpTestServer;
import be.elevenways.zenit.test.support.OutboundFixture;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An archive sent to a storage elsewhere while it is written, against a real S3 server and a real SFTP server: nothing
 * of it lies on this server, a way that breaks halfway is survived, one that fails leaves nothing under its key, and
 * what arrived opens as every file it was made of.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class BackupSendingJourneyTest {

    private static final int FILES = 24;
    private static final int FILE_BYTES = 1 << 20;

    @TempDir
    Path tmp;

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"s3", "sftp"})
    void anArchiveIsSentAsItIsWrittenAndComesBackFileByFile(String kind) throws Exception {
        boolean s3 = "s3".equals(kind);
        List<Path> folders = List.of(this.tmp.resolve("first"), this.tmp.resolve("second"));
        for (Path folder : folders) {
            fill(folder);
        }
        BackupKeys keys = BackupKeys.of(EncryptionKeyring.loadOrCreate(this.tmp.resolve("ring.keys")));
        long before = bytesUnder(this.tmp);
        try (CutWay way = new CutWay(s3 ? GarageServer.shared().port() : SftpTestServer.shared().port());
             OutboundFixture ignored = OutboundFixture.route(s3 ? GarageServer.shared().host() : SftpTestServer.HOST,
                 way.port())) {
            StorageAdapter storage = s3 ? s3() : sftp();
            String key = "controller/instance-7/" + UUID.randomUUID() + ".hib";
            AtomicInteger written = new AtomicInteger();
            AtomicLong most = new AtomicLong();
            BackupStorages.Writing writing = out -> {
                written.incrementAndGet();
                BackupArchive.write(Map.of(), streamed(folders, () -> most.accumulateAndGet(bytesUnder(this.tmp),
                    Math::max)), BackupSendingJourneyTest::manifest, out, keys, () -> false);
            };

            // 1. The way breaks after 20 MB of 48 and stays shut for a while: the archive arrives whole all the same.
            //    An S3 storage is sent the broken part alone, an SFTP one the archive anew. It is told whole before
            //    anything is under its key.
            way.cutAfter(20L << 20, Duration.ofSeconds(2));
            List<Boolean> thereBeforeTheEnd = new ArrayList<>();
            BackupStorages.Sent sent = BackupStorages.storeWriting(storage, key, 48L << 20, writing,
                whole -> thereBeforeTheEnd.add(storage.exists(key)));
            assertThat(way.cuts()).as("step 1: the way did break").isEqualTo(1);
            if (s3) {
                assertThat(written.get()).as("step 1: written once").isEqualTo(1);
            } else {
                assertThat(written.get()).as("step 1: written anew until the way was open").isGreaterThan(1);
            }
            assertThat(thereBeforeTheEnd).as("step 1: THE ASSERTION, nothing under the key while it was sent")
                .containsExactly(false);
            assertThat(sent.size()).as("step 1: the folders' bytes hardly compress").isGreaterThan(48L << 20);
            assertThat(BackupStorages.storedSha256(storage, key)).as("step 1: what lies there is what was sent")
                .isEqualTo(sent.sha256());

            // 2. No copy of it lay on this server meanwhile: not a byte beside the folders themselves.
            assertThat(most.get()).as("step 2: THE ASSERTION, sending 48 MB needed no room here").isEqualTo(before);

            // 3. Read back, opened and unpacked: every file of both folders, byte for byte.
            Path arrived = this.tmp.resolve("arrived.hib");
            BackupStorages.retrieve(storage, key, arrived);
            BackupArchive.Opened opened = BackupArchive.openVerified(arrived, this.tmp.resolve("work"), keys);
            Map<String, Path> tars = BackupArchive.extractFolders(opened, this.tmp.resolve("tars"));
            for (Path folder : folders) {
                Path restored = Files.createDirectories(this.tmp.resolve("restored").resolve(folder.getFileName()));
                tar("-C", restored.toString(), "-xf", tars.get(folder.getFileName().toString()).toString());
                assertThat(sums(restored)).as("step 3: THE ASSERTION, " + folder.getFileName() + " file by file")
                    .hasSize(FILES).isEqualTo(sums(folder));
            }

            // 4. A folder that cannot be read to its end: its own failure is told, and nothing is under the key.
            String failing = "controller/instance-7/" + UUID.randomUUID() + ".hib";
            IOException unread = new IOException("the folder went away");
            Throwable failed = catchThrowable(() -> BackupStorages.storeWriting(storage, failing, 48L << 20, out ->
                BackupArchive.write(Map.of(), List.of(new BackupArchive.Streamed(BackupArchive.FOLDER_PREFIX + "x.tar",
                    sink -> {
                        sink.write(new byte[FILE_BYTES]);
                        byte[] noise = new byte[12 << 20];
                        new Random(4).nextBytes(noise);
                        sink.write(noise);
                        throw unread;
                    })), BackupSendingJourneyTest::manifest, out, keys, () -> false), whole -> { }));
            assertThat(failed).as("step 4: the folder's own failure").isSameAs(unread);
            assertThat(BackupStorages.exists(storage, failing)).as("step 4: THE ASSERTION, never a part of a backup")
                .isFalse();

            // 5. Refused once all of it was handed over but before the storage was told the end (a Stop): the same.
            BackupArchive.Stopped stop = new BackupArchive.Stopped();
            assertThat(catchThrowable(() -> BackupStorages.storeWriting(storage, failing, 48L << 20, writing,
                whole -> {
                    throw stop;
                }))).as("step 5: stopped").isSameAs(stop);
            assertThat(BackupStorages.list(storage, "controller/")).as("step 5: the first backup alone is there")
                .containsExactly(key);
            BackupStorages.delete(storage, key);
        }
    }

    private static @NonNull StorageAdapter s3() {
        GarageServer garage = GarageServer.shared();
        return new S3StorageAdapter(S3Mount.parse(garage.mountLine("sending", garage.bucket(),
            "sending-" + UUID.randomUUID() + "/", S3Mount.Addressing.PATH, 5, 100)), OutboundUrlGuard.PUBLIC_INTERNET);
    }

    private static @NonNull StorageAdapter sftp() {
        SftpTestServer server = SftpTestServer.shared();
        return new SftpStorageAdapter(SftpStorageMount.of("sending", Map.of("host", SftpTestServer.HOST, "folder",
            server.freshFolder("sending"), "user", SftpTestServer.USER, "sign_in", SftpStorageKind.SIGN_IN_PASSWORD,
            "password", SftpTestServer.PASSWORD, "host_key", server.hostKey())), OutboundUrlGuard.PUBLIC_INTERNET);
    }

    /** Each folder as a payload the archive reads from {@code tar}, as a server's are, {@code meanwhile} run in it. */
    private static @NonNull List<BackupArchive.Streamed> streamed(@NonNull List<Path> folders,
                                                                  @NonNull Runnable meanwhile) {
        List<BackupArchive.Streamed> streamed = new ArrayList<>();
        for (Path folder : folders) {
            streamed.add(new BackupArchive.Streamed(BackupArchive.FOLDER_PREFIX + folder.getFileName() + ".tar",
                out -> {
                    Subprocess.of("tar", "-C", folder.toString(), "-cf", "-", ".").stdoutTo(out)
                        .idleTimeout(Duration.ofMinutes(1)).runChecked();
                    meanwhile.run();
                }));
        }
        return streamed;
    }

    private static @NonNull BackupManifest manifest(@NonNull Map<String, BackupArchive.Written> written) {
        List<BackupManifest.FolderEntry> entries = new ArrayList<>();
        written.forEach((entry, payload) -> {
            String file = entry.substring(BackupArchive.FOLDER_PREFIX.length());
            entries.add(new BackupManifest.FolderEntry(file.replace(".tar", ""), 1L << 30, 2_000_100, List.of(),
                new BackupManifest.PayloadEntry(file, payload.sha256(), payload.size()), 13L));
        });
        return BackupArchiveTest.withoutVolumes().withFolders(entries);
    }

    private static void fill(@NonNull Path folder) throws IOException {
        Random random = new Random(folder.getFileName().toString().hashCode());
        for (int file = 0; file < FILES; file++) {
            byte[] bytes = new byte[FILE_BYTES + file];
            random.nextBytes(bytes);
            Path at = folder.resolve("content/sha256/" + (file % 4)).resolve("file-" + file);
            Files.createDirectories(at.getParent());
            Files.write(at, bytes);
        }
    }

    private static void tar(@NonNull String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of("tar"));
        command.addAll(List.of(arguments));
        assertThat(Subprocess.of(command).timeout(Duration.ofMinutes(1)).runChecked().exitCode()).isZero();
    }

    private static @NonNull Map<String, String> sums(@NonNull Path folder) throws IOException {
        Map<String, String> sums = new TreeMap<>();
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                sums.put(folder.relativize(file).toString(), BackupArchive.sha256Of(file));
            }
        }
        return sums;
    }

    private static long bytesUnder(@NonNull Path folder) {
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(Files::isRegularFile).mapToLong(file -> file.toFile().length()).sum();
        } catch (IOException unread) {
            throw new UncheckedIOException(unread);
        }
    }

    /** The way to a storage, which breaks once after so many bytes were sent and stays shut for a while. */
    private static final class CutWay implements AutoCloseable {

        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final Map<Socket, Socket> open = new HashMap<>();
        private final int target;
        private final AtomicLong left = new AtomicLong(Long.MAX_VALUE);
        private final AtomicInteger cuts = new AtomicInteger();
        private volatile long shutFor;
        private volatile long shutUntil;

        CutWay(int target) throws IOException {
            this.target = target;
            Thread.ofPlatform().daemon().start(this::accept);
        }

        int port() {
            return this.server.getLocalPort();
        }

        int cuts() {
            return this.cuts.get();
        }

        void cutAfter(long bytes, @NonNull Duration shut) {
            this.shutFor = shut.toNanos();
            this.left.set(bytes);
        }

        private void accept() {
            while (!this.server.isClosed()) {
                try {
                    Socket caller = this.server.accept();
                    if (System.nanoTime() < this.shutUntil) {
                        caller.close();
                        continue;
                    }
                    Socket reached = new Socket(InetAddress.getLoopbackAddress(), this.target);
                    synchronized (this.open) {
                        this.open.put(caller, reached);
                    }
                    Thread.ofPlatform().daemon().start(() -> this.carry(caller, reached, true));
                    Thread.ofPlatform().daemon().start(() -> this.carry(reached, caller, false));
                } catch (IOException ended) {
                    // The next accept tells whether the way is closed.
                }
            }
        }

        private void carry(@NonNull Socket from, @NonNull Socket to, boolean counted) {
            byte[] buffer = new byte[1 << 16];
            try (from; to; InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                    if (counted && this.left.addAndGet(-read) < 0) {
                        this.left.set(Long.MAX_VALUE);
                        this.cut();
                        return;
                    }
                    out.write(buffer, 0, read);
                }
            } catch (IOException ended) {
                // One side ended: so does the other.
            }
        }

        private void cut() throws IOException {
            this.cuts.incrementAndGet();
            this.shutUntil = System.nanoTime() + this.shutFor;
            synchronized (this.open) {
                for (Map.Entry<Socket, Socket> pair : this.open.entrySet()) {
                    pair.getKey().close();
                    pair.getValue().close();
                }
                this.open.clear();
            }
        }

        @Override
        public void close() throws IOException {
            this.server.close();
            synchronized (this.open) {
                for (Map.Entry<Socket, Socket> pair : this.open.entrySet()) {
                    pair.getKey().close();
                    pair.getValue().close();
                }
            }
        }
    }
}
