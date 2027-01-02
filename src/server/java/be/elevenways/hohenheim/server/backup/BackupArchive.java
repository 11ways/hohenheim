package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.server.util.CountingOutputStream;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * The instance-backup archive format: a zip ({@code manifest.dry} + one
 * {@code volumes/<name>.tar} per payload) encrypted WHOLE through {@link BackupCipher} under the
 * {@link #MAGIC} {@code HIB1} -- settings carry secret variables and volume data is tenant
 * data, so nothing of either leaves the controller in the clear. The GCM tag
 * authenticates the whole ciphertext; per-entry sha256s inside the manifest pin each
 * plaintext payload on top of it.
 *
 * AIDEV-NOTE: decryption FULLY verifies the GCM tag before anything reads the plaintext
 * zip -- a partially-decrypted stream must never feed a restore, which is why this class
 * decrypts to a staging file instead of handing out a CipherInputStream. The cipher (and
 * why it streams through BouncyCastle) lives in {@link BackupCipher}, shared with the
 * managed-database dumps; the format is unchanged, so every archive written before still opens.
 * A restore that reads twice ({@link #verifyStream(InputStream, Path)}, then a {@link Cursor}) acts on the second
 * read's bytes before its tag only into fresh folders nothing uses until {@link Cursor#judge} passed.
 */
public final class BackupArchive {

    /** The four magic bytes every archive starts with. */
    public static final byte[] MAGIC = {'H', 'I', 'B', '1'};

    public static final String MANIFEST_ENTRY = "manifest.dry";
    public static final String VOLUME_PREFIX = "volumes/";

    public static final String APPLICATION_PREFIX = "application/";

    /** Archive entry prefix of each data disk's payload ({@link BackupManifest.DiskEntry}). */
    public static final String DISK_PREFIX = "disks/";

    /** Archive entry prefix of each host volume's payload ({@link BackupManifest.HostVolumeEntry}). */
    public static final String HOST_VOLUME_PREFIX = "host-volumes/";

    /** Archive entry prefix of each owned folder's payload ({@link BackupManifest.FolderEntry}). */
    public static final String FOLDER_PREFIX = "folders/";

    /** Archive entry prefix of each file a move carries beside the app ({@link BackupManifest#movedPayloads}). */
    public static final String MOVED_PREFIX = "moved/";

    private BackupArchive() {}

    /** A decrypt-and-verify result: the manifest plus the verified plaintext zip. */
    public record Opened(@NonNull BackupManifest manifest, @NonNull Path zip) {}

    /** What writes one payload's bytes into its entry of an archive while the archive is written. */
    @FunctionalInterface
    public interface Source {

        /** Writes the whole payload into {@code out}, the archive's own stream, which it never closes. */
        void writeTo(@NonNull OutputStream out) throws IOException;
    }

    /** One payload read straight into an archive under {@code entry}, never staged in a file first. */
    public record Streamed(@NonNull String entry, @NonNull Source source) {}

    /** What a streamed payload turned out to be once written: what its manifest entry records of it. */
    public record Written(@NonNull String sha256, long size) {}

    /** Makes an archive's manifest once its streamed payloads are written, from what each was, by entry. */
    @FunctionalInterface
    public interface ManifestOf {

        @NonNull BackupManifest of(@NonNull Map<String, Written> streamed) throws IOException;
    }

    /**
     * Build and encrypt one archive. {@code volumeFiles} maps each manifest volume
     * entry's {@code file} name to its local tar; application and disk files are keyed with
     * {@link #APPLICATION_PREFIX} and {@link #DISK_PREFIX} so a volume cannot shadow them.
     *
     * @return the encrypted archive's size in bytes
     */
    public static long create(@NonNull BackupManifest manifest,
                              @NonNull Map<String, Path> volumeFiles,
                              @NonNull Path outFile,
                              @NonNull EncryptionKeyring keyring) throws IOException {
        return create(manifest, volumeFiles, outFile, BackupKeys.of(keyring));
    }

    /** {@link #create(BackupManifest, Map, Path, EncryptionKeyring)} under {@code keys}. */
    public static long create(@NonNull BackupManifest manifest,
                              @NonNull Map<String, Path> volumeFiles,
                              @NonNull Path outFile,
                              @NonNull BackupKeys keys) throws IOException {
        return create(volumeFiles, List.of(), streamed -> manifest, outFile, keys);
    }

    /**
     * Build and encrypt one archive of payloads read straight into it ({@code streamed}) and payloads staged in files
     * ({@code volumeFiles}, keyed as {@link #create(BackupManifest, Map, Path, EncryptionKeyring)} keys them), its
     * manifest made once the streamed ones are written.
     *
     * AIDEV-NOTE: the zip is written straight into the cipher ({@link BackupCipher#encryptWriting}), never a plain zip
     * on a disk; a streamed payload (a backup's folders, read from their snapshots) lands on no disk at all but inside
     * the archive, so a backup of folders needs room for the archive alone (2026-12-17: 8.3 GB of folders took 14 GB
     * of staging as tars and archive).
     *
     * AIDEV-NOTE: the manifest is the LAST entry, since it records each payload's checksum and size, known for a
     * streamed one only once it is written. Every reader of this format reads by entry name (ZipFile in
     * {@link #openVerified}, every entry hashed before the manifest is judged in {@link #verifyStream}) since the
     * format exists, so an archive written so opens on every earlier build as one with its manifest first did.
     *
     * @return the encrypted archive's size in bytes
     * @throws IOException what writing a payload threw, or naming a payload the manifest records and nothing holds
     *                     or one streamed that it does not record; {@code outFile} is removed then
     */
    public static long create(@NonNull Map<String, Path> volumeFiles, @NonNull List<Streamed> streamed,
                              @NonNull ManifestOf manifestOf, @NonNull Path outFile,
                              @NonNull BackupKeys keys) throws IOException {
        return create(volumeFiles, streamed, manifestOf, outFile, keys, () -> false);
    }

    /**
     * {@link #create(Map, List, ManifestOf, Path, BackupKeys)}, ended at its next write once {@code stop} answers
     * true (a person's Stop): it throws {@link Stopped} and {@code outFile} is removed, as on any failure.
     *
     * @throws IOException as that create, or {@link Stopped}
     */
    public static long create(@NonNull Map<String, Path> volumeFiles, @NonNull List<Streamed> streamed,
                              @NonNull ManifestOf manifestOf, @NonNull Path outFile,
                              @NonNull BackupKeys keys, @NonNull BooleanSupplier stop) throws IOException {
        BackupCipher.encryptWriting(MAGIC, outFile, keys, contents(volumeFiles, streamed, manifestOf, stop));
        return Files.size(outFile);
    }

    /**
     * {@link #create(Map, List, ManifestOf, Path, BackupKeys, BooleanSupplier)} onto an open stream instead of a file,
     * for a storage that takes the archive as it is written: no copy of it lies on this server. {@code out} stays open.
     *
     * @throws IOException as that create; what reached {@code out} is then no archive, and the caller discards it
     */
    public static void write(@NonNull Map<String, Path> volumeFiles, @NonNull List<Streamed> streamed,
                             @NonNull ManifestOf manifestOf, @NonNull OutputStream out,
                             @NonNull BackupKeys keys, @NonNull BooleanSupplier stop) throws IOException {
        BackupCipher.encryptTo(MAGIC, out, keys, contents(volumeFiles, streamed, manifestOf, stop));
    }

    /** @return what writes an archive's zip: the streamed payloads, the staged ones, then the manifest */
    private static BackupCipher.@NonNull Plaintext contents(@NonNull Map<String, Path> volumeFiles,
                                                            @NonNull List<Streamed> streamed,
                                                            @NonNull ManifestOf manifestOf,
                                                            @NonNull BooleanSupplier stop) {
        return plain -> {
            try (ZipOutputStream zip = new ZipOutputStream(stopping(plain, stop))) {
                Map<String, Written> made = new LinkedHashMap<>();
                for (Streamed payload : streamed) {
                    zip.putNextEntry(new ZipEntry(payload.entry()));
                    made.put(payload.entry(), written(zip, payload.source()));
                    zip.closeEntry();
                }
                BackupManifest manifest = manifestOf.of(made);
                Set<String> recorded = new LinkedHashSet<>();
                for (BackupManifest.VolumeEntry volume : manifest.volumes()) {
                    recorded.add(VOLUME_PREFIX + volume.file());
                    copy(zip, VOLUME_PREFIX + volume.file(), volumeFiles.get(volume.file()));
                }
                for (String entry : sidePayloads(manifest).keySet()) {
                    recorded.add(entry);
                    if (!made.containsKey(entry)) {
                        copy(zip, entry, volumeFiles.get(entry));
                    }
                }
                if (!recorded.containsAll(made.keySet())) {
                    throw new IOException("The backup archive holds the payloads " + made.keySet() + " its manifest"
                        + " does not all record: " + recorded);
                }
                zip.putNextEntry(new ZipEntry(MANIFEST_ENTRY));
                zip.write(Zenit.DRY.stringify(manifest.toMap()).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        };
    }

    /** A restore's own copy or kept file could not be written on this server: no word about the backup itself. */
    public static final class NotWritten extends IOException {

        public NotWritten(@NonNull Path where, @NonNull IOException failed) {
            super("could not write " + where + ": " + failed.getMessage(), failed);
        }
    }

    /** @return a new file at {@code where} whose every failure to open or write is a {@link NotWritten} naming it */
    private static @NonNull OutputStream writing(@NonNull Path where) throws NotWritten {
        OutputStream out;
        try {
            out = Files.newOutputStream(where, StandardOpenOption.CREATE_NEW);
        } catch (IOException failed) {
            throw new NotWritten(where, failed);
        }
        return new FilterOutputStream(new BufferedOutputStream(out, 1 << 16)) {
            @Override
            public void write(int b) throws IOException {
                try {
                    this.out.write(b);
                } catch (IOException failed) {
                    throw new NotWritten(where, failed);
                }
            }

            @Override
            public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
                try {
                    this.out.write(bytes, offset, length);
                } catch (IOException failed) {
                    throw new NotWritten(where, failed);
                }
            }

            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } catch (IOException failed) {
                    throw new NotWritten(where, failed);
                }
            }
        };
    }

    /** The archive's writing ended by a stop its caller asked ({@code create} given a stop). */
    public static final class Stopped extends IOException {

        public Stopped() {
            super("The archive's writing was stopped");
        }

        /** @return whether a failure is a stopped writing, or was caused by one (a cause chain read 16 deep) */
        public static boolean in(@NonNull Throwable failure) {
            Throwable link = failure;
            for (int depth = 0; link != null && depth < 16; depth++, link = link.getCause()) {
                if (link instanceof Stopped) {
                    return true;
                }
            }
            return false;
        }
    }

    /** @return {@code out}, every write of which throws {@link Stopped} once {@code stop} answers true */
    private static @NonNull OutputStream stopping(@NonNull OutputStream out, @NonNull BooleanSupplier stop) {
        return new FilterOutputStream(out) {
            @Override
            public void write(int b) throws IOException {
                if (stop.getAsBoolean()) {
                    throw new Stopped();
                }
                this.out.write(b);
            }

            @Override
            public void write(byte @NonNull [] b, int off, int len) throws IOException {
                if (stop.getAsBoolean()) {
                    throw new Stopped();
                }
                this.out.write(b, off, len);
            }
        };
    }

    /** Copies one staged payload into its entry; @throws IOException naming the payload when no file holds it */
    private static void copy(@NonNull ZipOutputStream zip, @NonNull String entry, @Nullable Path file)
            throws IOException {
        if (file == null) {
            throw new IOException("Backup payload " + entry + " is missing");
        }
        zip.putNextEntry(new ZipEntry(entry));
        Files.copy(file, zip);
        zip.closeEntry();
    }

    /** @return what one streamed payload was, written into its entry of {@code zip}, which stays open */
    private static @NonNull Written written(@NonNull ZipOutputStream zip, @NonNull Source source) throws IOException {
        MessageDigest sha = DigestAlgorithm.SHA_256.digest();
        CountingOutputStream counted = new CountingOutputStream(new DigestOutputStream(zip, sha));
        source.writeTo(counted);
        counted.flush();
        return new Written(HexFormat.of().formatHex(sha.digest()), counted.count());
    }

    /**
     * Reads an archive just written back whole, as a restore reads it, keeping nothing: its tag, its manifest and
     * every payload's checksum ({@link #verifyStream}).
     *
     * @return the sha256 of the archive's bytes as they lie
     * @throws IOException naming why the archive cannot be trusted
     */
    public static @NonNull String readBack(@NonNull Path archive, @NonNull BackupKeys keys) throws IOException {
        return readWhole(Files.newInputStream(archive), archive.toString(), keys).sha256();
    }

    /**
     * What one read of an archive from its first byte to its last found.
     *
     * @param sha256 the sha256 of the archive's bytes as they came
     * @param size   how many those were
     */
    public record Whole(@NonNull BackupManifest manifest, @NonNull String sha256, long size) {}

    /**
     * Reads an archive as it comes, keeping nothing of it: its tag, its manifest and every payload's checksum
     * ({@link #verifyStream}).
     *
     * @param stored the archive from its first byte; closed here
     * @throws BackupCipher.NoKey for one sealed under a key {@code keys} does not hold, before anything else is read
     * @throws IOException        naming why the archive cannot be trusted
     */
    public static @NonNull Whole readWhole(@NonNull InputStream stored, @NonNull String source,
                                           @NonNull BackupKeys keys) throws IOException {
        try (InputStream in = new BufferedInputStream(stored, 64 * 1024)) {
            Hashing read = new Hashing(in, null);
            BackupManifest manifest = checkedOnce(read, source, keys, BackupCipher.Segments.STANDARD, null).manifest();
            Hashed whole = read.hashed();
            return new Whole(manifest, whole.sha256(), whole.size());
        }
    }

    /**
     * Decrypt an archive into {@code workDir} and verify it END TO END: GCM tag over
     * the whole ciphertext, manifest parseable, every volume entry present with the
     * recorded sha256 and size. Nothing else may touch live state before this returns.
     *
     * @return the manifest plus the verified plaintext zip (caller deletes it when done)
     * @throws IOException naming the corruption; the plaintext staging file is removed
     */
    public static @NonNull Opened openVerified(@NonNull Path archive, @NonNull Path workDir,
                                               @NonNull EncryptionKeyring keyring) throws IOException {
        return openVerified(archive, workDir, BackupKeys.of(keyring));
    }

    /** {@link #openVerified(Path, Path, EncryptionKeyring)} under {@code keys}. */
    public static @NonNull Opened openVerified(@NonNull Path archive, @NonNull Path workDir,
                                               @NonNull BackupKeys keys) throws IOException {
        Files.createDirectories(workDir);
        Path plainZip = Files.createTempFile(workDir, ".backup-open", ".zip");
        boolean keep = false;
        try {
            BackupCipher.decrypt(MAGIC, archive, plainZip, keys);
            BackupManifest manifest;
            try (ZipFile zip = new ZipFile(plainZip.toFile())) {
                ZipEntry manifestEntry = zip.getEntry(MANIFEST_ENTRY);
                if (manifestEntry == null) {
                    throw new IOException("Backup archive has no " + MANIFEST_ENTRY + " entry");
                }
                try (InputStream in = zip.getInputStream(manifestEntry)) {
                    manifest = manifestOf(in.readAllBytes());
                }
                requireRecorded(manifest, name -> {
                    ZipEntry entry = zip.getEntry(name);
                    if (entry == null) {
                        return null;
                    }
                    try (InputStream in = zip.getInputStream(entry)) {
                        return hash(in, null);
                    }
                });
            }
            keep = true;
            return new Opened(manifest, plainZip);
        } finally {
            if (!keep) {
                Files.deleteIfExists(plainZip);
            }
        }
    }

    /**
     * Verifies an archive's plaintext as it streams by ({@link BackupCipher#decrypting}), keeping none of it: the
     * manifest parseable and every payload present with its recorded sha256 and size, as {@link #openVerified} does,
     * then the stream drained to its end, where its tag is verified.
     *
     * AIDEV-NOTE: the check an in-place restore makes before it changes anything (R3: the backup was staged and
     * unpacked twice, 5.35 GB on disk for a check). The zip is read entry by entry as written, each payload hashed
     * as it passes and judged once the manifest was read wherever it lies (first in an archive of before, last in one
     * {@link #create} writes now), so nothing of it lands on a disk.
     *
     * @return the verified manifest
     * @throws IOException naming the corruption
     */
    public static @NonNull BackupManifest verifyStream(@NonNull InputStream plain) throws IOException {
        return verifyStream(plain, null).manifest();
    }

    /**
     * What a stream check found: the manifest, every entry in the order the archive holds it, and the entries a
     * restore takes whole as files ({@link #keptAsFile}), by entry name.
     *
     * @param manifestSha the sha256 of the manifest's bytes, which a second read must find again
     */
    public record Checked(@NonNull BackupManifest manifest, @NonNull List<String> order, @NonNull String manifestSha,
                          @NonNull Map<String, Path> kept) {

        /** @return the names of {@code entryOf} in the order the archive holds their entries */
        public @NonNull List<String> inOrder(@NonNull Map<String, String> entryOf) {
            List<String> names = new ArrayList<>(entryOf.keySet());
            names.sort((one, other) -> Integer.compare(this.order.indexOf(entryOf.get(one)),
                this.order.indexOf(entryOf.get(other))));
            return names;
        }
    }

    /**
     * {@link #verifyStream(InputStream)}, also writing each entry {@link #keptAsFile} into {@code keepDir} as it
     * passes; those files stand only once the whole check passed, and a failed check removes them.
     *
     * AIDEV-NOTE: a kept file is named by its place in the archive, never by its entry name: the manifest naming the
     * entries strictly may come last, and no entry name is ever made a path.
     *
     * @param keepDir where kept entries are written, null to keep none
     * @throws IOException naming the corruption, or an entry the archive holds twice
     */
    public static @NonNull Checked verifyStream(@NonNull InputStream plain, @Nullable Path keepDir)
            throws IOException {
        byte[] manifestBytes = null;
        Map<String, Hashed> hashed = new LinkedHashMap<>();
        List<String> order = new ArrayList<>();
        Map<String, Path> kept = new LinkedHashMap<>();
        boolean checked = false;
        try {
            ZipInputStream zip = new ZipInputStream(plain);
            Set<String> seen = new LinkedHashSet<>();
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String name = entry.getName();
                if (!seen.add(name)) {
                    throw new IOException("Backup archive holds entry " + name + " twice; refused whole");
                }
                order.add(name);
                if (MANIFEST_ENTRY.equals(name)) {
                    manifestBytes = zip.readAllBytes();
                } else if (keepDir != null && keptAsFile(name)) {
                    try {
                        Files.createDirectories(keepDir);
                    } catch (IOException failed) {
                        throw new NotWritten(keepDir, failed);
                    }
                    Path file = keepDir.resolve("entry-" + order.size());
                    kept.put(name, file);
                    try (OutputStream out = writing(file)) {
                        hashed.put(name, hash(zip, out));
                    }
                } else {
                    hashed.put(name, hash(zip, null));
                }
            }
            plain.transferTo(OutputStream.nullOutputStream());
            if (manifestBytes == null) {
                throw new IOException("Backup archive has no " + MANIFEST_ENTRY + " entry");
            }
            BackupManifest manifest = manifestOf(manifestBytes);
            requireRecorded(manifest, hashed::get);
            checked = true;
            return new Checked(manifest, List.copyOf(order), DigestAlgorithm.SHA_256.hex(manifestBytes),
                Collections.unmodifiableMap(kept));
        } catch (ZipException | EOFException unreadable) {
            // A damaged archive mostly fails as a zip before its tag: read to its end, the tag says what happened.
            try {
                plain.transferTo(OutputStream.nullOutputStream());
            } catch (IOException tag) {
                tag.addSuppressed(unreadable);
                throw tag;
            }
            throw unreadable;
        } finally {
            if (!checked) {
                for (Path file : kept.values()) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    /** @return whether a restore takes the entry whole as a file before it lands anything: program, volumes, disks */
    private static boolean keptAsFile(@NonNull String entry) {
        return entry.startsWith(APPLICATION_PREFIX) || entry.startsWith(VOLUME_PREFIX) || entry.startsWith(DISK_PREFIX);
    }

    /** @return each kept folder's archive entry by the folder's name */
    public static @NonNull Map<String, String> hostVolumeEntries(@NonNull BackupManifest manifest) {
        Map<String, String> entries = new LinkedHashMap<>();
        for (BackupManifest.HostVolumeEntry volume : manifest.hostVolumes()) {
            entries.put(volume.declaration().name(), HOST_VOLUME_PREFIX + volume.payload().file());
        }
        return entries;
    }

    /** @return each owned folder's archive entry by the folder's name */
    public static @NonNull Map<String, String> folderEntries(@NonNull BackupManifest manifest) {
        Map<String, String> entries = new LinkedHashMap<>();
        for (BackupManifest.FolderEntry folder : manifest.folders()) {
            entries.put(folder.name(), FOLDER_PREFIX + folder.payload().file());
        }
        return entries;
    }

    /**
     * A stored archive read once and checked whole on that read, held so every later read is of the same bytes: an
     * ENCRYPTED copy this server wrote as it read ({@link #pin}), or the stored file itself held open where it lies
     * ({@link #pinInPlace}).
     *
     * @param stored opens the encrypted bytes afresh, from their first byte
     * @param sha256 the sha256 of the stored bytes, the copy's
     * @param source what the archive is, named when a read of it is cut short
     * @param held   what holds the stored bytes until the restore ends, null for a copy
     */
    public record Pinned(Cursor.@NonNull Opener stored, @NonNull Checked checked, @NonNull String sha256,
                         BackupCipher.@NonNull Segments segments, @NonNull String source,
                         @Nullable Closeable held) implements Closeable {

        /** @return a second read of the pinned bytes, for a restore to fill folders and take files from */
        public @NonNull Cursor cursor(@NonNull BackupKeys keys) throws IOException {
            return new Cursor(this.checked, () -> {
                InputStream file = this.stored.open();
                try {
                    return BackupCipher.decrypting(MAGIC, file, this.source, keys, this.segments);
                } catch (IOException | RuntimeException unopened) {
                    file.close();
                    throw unopened;
                }
            });
        }

        @Override
        public void close() {
            if (this.held != null) {
                try {
                    this.held.close();
                } catch (IOException ignored) {
                    // A read-only handle: nothing it held is left to settle.
                }
            }
        }
    }

    /**
     * Reads a stored archive once, writing its bytes to {@code copy} as they stream and checking its plaintext on the
     * way ({@link #verifyStream(InputStream, Path)}); {@code stored} stays its caller's to close.
     *
     * @param source what the archive is, named when it is cut short
     * @throws IOException naming the corruption; the copy and the kept files are its caller's to remove
     */
    public static @NonNull Pinned pin(@NonNull InputStream stored, @NonNull String source, @NonNull BackupKeys keys,
                                      @NonNull Path copy, @Nullable Path keepDir) throws IOException {
        return pin(stored, source, keys, BackupCipher.Segments.STANDARD, copy, keepDir);
    }

    /** {@link #pin(InputStream, String, BackupKeys, Path, Path)} of an archive cut at {@code segments}. */
    public static @NonNull Pinned pin(@NonNull InputStream stored, @NonNull String source, @NonNull BackupKeys keys,
                                      BackupCipher.@NonNull Segments segments, @NonNull Path copy,
                                      @Nullable Path keepDir) throws IOException {
        try (OutputStream out = writing(copy)) {
            Hashing read = new Hashing(stored, out);
            Checked checked = checkedOnce(read, source, keys, segments, keepDir);
            return new Pinned(() -> Files.newInputStream(copy), checked, read.hashed().sha256(), segments,
                copy.toString(), null);
        }
    }

    /**
     * {@link #pin}, of an archive that is already a file of this server: no copy, the file opened once and held open
     * until the pinned archive is closed, both reads made through that one handle.
     *
     * AIDEV-NOTE: the handle is what makes the second read the first one's bytes: a storage replaces a file by
     * renaming another over it (zenit's AtomicFiles) and deletes it by unlinking, and neither changes what an open
     * handle reads. Only a write INTO the file would, which nothing of this server does to a stored archive.
     *
     * @throws IOException naming the corruption; the kept files are its caller's to remove, the handle is closed
     */
    public static @NonNull Pinned pinInPlace(@NonNull Path file, @NonNull String source, @NonNull BackupKeys keys,
                                             BackupCipher.@NonNull Segments segments, @Nullable Path keepDir)
            throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
        boolean pinned = false;
        try {
            Hashing read = new Hashing(new ChannelReading(channel), null);
            Checked checked = checkedOnce(read, source, keys, segments, keepDir);
            Pinned held = new Pinned(() -> new ChannelReading(channel), checked, read.hashed().sha256(), segments,
                source, channel);
            pinned = true;
            return held;
        } finally {
            if (!pinned) {
                channel.close();
            }
        }
    }

    /** @return the check of the archive {@code read} streams, read to its last byte */
    private static @NonNull Checked checkedOnce(@NonNull Hashing read, @NonNull String source,
                                                @NonNull BackupKeys keys, BackupCipher.@NonNull Segments segments,
                                                @Nullable Path keepDir) throws IOException {
        Checked checked;
        try (InputStream plain = BackupCipher.decrypting(MAGIC, read, source, keys, segments)) {
            checked = verifyStream(plain, keepDir);
            read.transferTo(OutputStream.nullOutputStream());
        }
        return checked;
    }

    /** A file's bytes from its first one, read through a handle it shares; closing it leaves the handle open. */
    private static final class ChannelReading extends InputStream {

        private final @NonNull FileChannel channel;
        private long position;

        ChannelReading(@NonNull FileChannel channel) {
            this.channel = channel;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int read = this.read(one, 0, 1);
            return read < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            int read = this.channel.read(ByteBuffer.wrap(buffer, offset, length), this.position);
            if (read > 0) {
                this.position += read;
            }
            return read;
        }
    }

    /**
     * The second read of an archive a {@link #verifyStream(InputStream, Path)} check passed: each folder's entry handed
     * as it streams to whatever unpacks it, never written to a file here, then the whole read judged.
     *
     * AIDEV-NOTE: the bytes a sink is handed may precede their GCM tag (the first message's), so a sink writes only
     * into a fresh folder nothing mounts, runs or serves, and its caller puts nothing in place before {@link #judge}
     * passed: the tag, the manifest found again, every payload's checksum and the entries in the checked order.
     * Only entries the manifest records reach a sink. An entry asked that the read already passed starts the read
     * again from the archive's start (a forward read cannot go back); the read judged is the last one, whole.
     */
    public static final class Cursor implements Closeable {

        /** Opens a stream afresh, from its first byte. */
        @FunctionalInterface
        public interface Opener {
            @NonNull InputStream open() throws IOException;
        }

        /** Takes one entry's bytes as they stream; what it leaves unread is read past. */
        @FunctionalInterface
        public interface Sink {
            void take(@NonNull InputStream entry) throws IOException;
        }

        private final @NonNull Checked checked;
        private final @NonNull Opener opener;
        private final @NonNull Map<String, Hashed> recorded;
        private final @NonNull Map<String, Hashed> hashed = new HashMap<>();
        private final @NonNull List<String> seen = new ArrayList<>();
        private @Nullable String manifestSha;
        private @Nullable InputStream plain;
        private @Nullable ZipInputStream zip;

        /** A cursor over the archive {@code checked} describes; its first read opens at its first fill or judge. */
        public Cursor(@NonNull Checked checked, @NonNull Opener opener) throws IOException {
            this.checked = checked;
            this.opener = opener;
            this.recorded = recordedEntries(checked.manifest());
        }

        private void reopen() throws IOException {
            this.close();
            this.seen.clear();
            this.manifestSha = null;
            this.plain = this.opener.open();
            this.zip = new ZipInputStream(this.plain);
        }

        /**
         * Hands the entry's bytes to {@code sink} as the read reaches them, hashing what passes.
         *
         * @throws IOException for an entry the manifest does not record (before any byte reaches the sink), one the
         *                     read does not find, or what the read or the sink failed with
         */
        public void fill(@NonNull String entry, @NonNull Sink sink) throws IOException {
            if (!this.recorded.containsKey(entry)) {
                throw new IOException("Backup archive entry " + entry + " is not one its manifest records; nothing"
                    + " was read from it");
            }
            if (this.zip == null || this.seen.contains(entry)) {
                this.reopen();
            }
            ZipInputStream read = Objects.requireNonNull(this.zip);
            for (ZipEntry next = read.getNextEntry(); next != null; next = read.getNextEntry()) {
                String name = next.getName();
                if (this.passed(name, read)) {
                    continue;
                }
                if (!name.equals(entry)) {
                    this.hashed.put(name, hash(read, null));
                    continue;
                }
                Hashing hashing = new Hashing(read, null);
                sink.take(hashing);
                hashing.transferTo(OutputStream.nullOutputStream());
                Hashed found = hashing.hashed();
                this.hashed.put(entry, found);
                if (!found.equals(this.recorded.get(entry))) {
                    // Said at once: the folder it filled is its caller's to remove, never to put in place.
                    throw new IOException("Backup payload " + entry + " read again does not match its recorded"
                        + " checksum; nothing was put back from it");
                }
                return;
            }
            throw new IOException("Backup archive ended before its entry " + entry + "; nothing was put back");
        }

        /** @return whether the entry was read past (any but the one asked: the caller compares), recording it */
        private boolean passed(@NonNull String name, @NonNull ZipInputStream read) throws IOException {
            this.seen.add(name);
            if (MANIFEST_ENTRY.equals(name)) {
                this.manifestSha = DigestAlgorithm.SHA_256.hex(read.readAllBytes());
                return true;
            }
            return false;
        }

        /**
         * Reads the rest of the archive and judges the whole read: its tag, the manifest the check read, every
         * payload's recorded checksum and the entries in the order the check found them.
         *
         * @throws IOException naming what differs; the caller puts nothing filled in place
         */
        public void judge() throws IOException {
            if (this.zip == null) {
                this.reopen();
            }
            ZipInputStream read = Objects.requireNonNull(this.zip);
            for (ZipEntry next = read.getNextEntry(); next != null; next = read.getNextEntry()) {
                if (!this.passed(next.getName(), read)) {
                    this.hashed.put(next.getName(), hash(read, null));
                }
            }
            Objects.requireNonNull(this.plain).transferTo(OutputStream.nullOutputStream());
            if (!this.seen.equals(this.checked.order())) {
                throw new IOException("Backup archive read again holds the entries " + this.seen + ", not the "
                    + this.checked.order() + " its check read; nothing was put back");
            }
            if (!this.checked.manifestSha().equals(this.manifestSha)) {
                throw new IOException("Backup archive read again holds another manifest than its check read;"
                    + " nothing was put back");
            }
            requireRecorded(this.checked.manifest(), this.hashed::get);
        }

        /**
         * {@link #takeVolumes} from this read: each daemon volume's tar (a machine's export among them) written to
         * {@code directory} as it streams, keyed by logical volume name; a file stands judged only once
         * {@link #judge} passed.
         */
        public @NonNull Map<String, Path> volumes(@NonNull Path directory) throws IOException {
            Map<String, Path> tars = new LinkedHashMap<>();
            for (BackupManifest.VolumeEntry volume : this.checked.manifest().volumes()) {
                tars.put(volume.name(), this.written(VOLUME_PREFIX + volume.file(),
                    directory.resolve(volume.name() + ".tar")));
            }
            return tars;
        }

        /** {@link #takeDisks} from this read, as {@link #volumes} writes them. */
        public @NonNull Map<String, Path> disks(@NonNull Path directory) throws IOException {
            Map<String, Path> files = new LinkedHashMap<>();
            for (BackupManifest.DiskEntry disk : this.checked.manifest().disks()) {
                files.put(disk.device(), this.written(DISK_PREFIX + disk.payload().file(),
                    directory.resolve(disk.payload().file())));
            }
            return files;
        }

        /** @throws NotWritten when this server cannot write the file, never said as a damaged backup */
        private @NonNull Path written(@NonNull String entry, @NonNull Path file) throws IOException {
            try {
                Files.createDirectories(file.getParent());
            } catch (IOException failed) {
                throw new NotWritten(file.getParent(), failed);
            }
            this.fill(entry, payload -> {
                try (OutputStream out = writing(file)) {
                    payload.transferTo(out);
                }
            });
            return file;
        }

        @Override
        public void close() {
            InputStream open = this.zip != null ? this.zip : this.plain;
            this.plain = null;
            this.zip = null;
            if (open != null) {
                try {
                    open.close();
                } catch (IOException ignored) {
                    // A read-only stream of a local copy: nothing it held is left to settle.
                }
            }
        }
    }

    /** @return what the manifest records of each payload, by entry name; a size it does not record matches none */
    private static @NonNull Map<String, Hashed> recordedEntries(@NonNull BackupManifest manifest)
            throws IOException {
        Map<String, Hashed> recorded = new LinkedHashMap<>();
        for (BackupManifest.VolumeEntry volume : manifest.volumes()) {
            recorded.put(VOLUME_PREFIX + volume.file(), new Hashed(volume.sha256(), volume.size()));
        }
        for (Map.Entry<String, BackupManifest.PayloadEntry> payload : sidePayloads(manifest).entrySet()) {
            Long size = payload.getValue().size();
            recorded.put(payload.getKey(), new Hashed(payload.getValue().sha256(), size == null ? -1 : size));
        }
        return recorded;
    }

    /** @throws IOException naming a manifest that does not parse */
    private static @NonNull BackupManifest manifestOf(byte @NonNull [] bytes) throws IOException {
        Object parsed;
        try {
            parsed = Zenit.DRY.parse(new String(bytes, StandardCharsets.UTF_8));
        } catch (RuntimeException unparseable) {
            throw new IOException("Backup archive manifest is unparseable", unparseable);
        }
        return BackupManifest.fromMap(parsed);
    }

    /** What an archive holds under an entry name, read as it is asked; null for an entry it does not hold. */
    @FunctionalInterface
    private interface Payloads {
        @Nullable Hashed hashed(@NonNull String name) throws IOException;
    }

    /**
     * Requires every payload the manifest records to be present with its recorded sha256 and size.
     *
     * @throws IOException naming the missing or differing payload; nothing was restored from the archive
     */
    private static void requireRecorded(@NonNull BackupManifest manifest, @NonNull Payloads payloads)
            throws IOException {
        for (BackupManifest.VolumeEntry volume : manifest.volumes()) {
            Hashed hashed = payloads.hashed(VOLUME_PREFIX + volume.file());
            if (hashed == null) {
                throw new IOException("Backup archive is missing payload " + VOLUME_PREFIX + volume.file());
            }
            if (hashed.size() != volume.size() || !hashed.sha256().equals(volume.sha256())) {
                throw new IOException("Backup payload " + volume.file() + " does not match"
                    + " its recorded checksum (expected sha256 " + volume.sha256() + ", "
                    + volume.size() + " bytes; found " + hashed.sha256() + ", "
                    + hashed.size() + " bytes). The backup is corrupt and is refused"
                    + " whole -- nothing was restored from it");
            }
        }
        for (Map.Entry<String, BackupManifest.PayloadEntry> payload : sidePayloads(manifest).entrySet()) {
            Hashed hashed = payloads.hashed(payload.getKey());
            if (hashed == null) {
                throw new IOException("Backup payload " + payload.getKey() + " is missing");
            }
            if (!Long.valueOf(hashed.size()).equals(payload.getValue().size())
                    || !hashed.sha256().equals(payload.getValue().sha256())) {
                throw new IOException("Backup payload " + payload.getKey() + " does not match its"
                    + " recorded checksum; refused whole");
            }
        }
    }

    /**
     * Extract the verified archive's volume payloads into {@code directory}, one tar
     * per manifest volume entry, keyed by LOGICAL volume name.
     */
    public static @NonNull Map<String, Path> extractVolumes(@NonNull Opened opened,
                                                            @NonNull Path directory) throws IOException {
        Files.createDirectories(directory);
        Map<String, Path> tars = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(opened.zip().toFile())) {
            for (BackupManifest.VolumeEntry volume : opened.manifest().volumes()) {
                ZipEntry entry = zip.getEntry(VOLUME_PREFIX + volume.file());
                if (entry == null) {
                    throw new IOException("Backup archive is missing payload "
                        + VOLUME_PREFIX + volume.file());
                }
                Path tar = directory.resolve(volume.name() + ".tar");
                try (InputStream in = zip.getInputStream(entry);
                     OutputStream out = Files.newOutputStream(tar,
                         StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    in.transferTo(out);
                }
                tars.put(volume.name(), tar);
            }
        }
        return tars;
    }

    /**
     * The payloads beside the volume inventory, by archive entry name: the application's source and image, then
     * each data disk, then each host volume, then each owned folder, then each file a move carries beside the app.
     */
    private static Map<String, BackupManifest.PayloadEntry> sidePayloads(BackupManifest manifest)
            throws IOException {
        Map<String, BackupManifest.PayloadEntry> payloads = new LinkedHashMap<>();
        if (manifest.application() != null) {
            for (BackupManifest.PayloadEntry payload : manifest.application().payloads()) {
                payloads.put(APPLICATION_PREFIX + payload.file(), payload);
            }
        }
        for (BackupManifest.DiskEntry disk : manifest.disks()) {
            payloads.put(DISK_PREFIX + disk.payload().file(), disk.payload());
        }
        for (BackupManifest.HostVolumeEntry volume : manifest.hostVolumes()) {
            payloads.put(HOST_VOLUME_PREFIX + volume.payload().file(), volume.payload());
        }
        for (BackupManifest.FolderEntry folder : manifest.folders()) {
            payloads.put(FOLDER_PREFIX + folder.payload().file(), folder.payload());
        }
        for (BackupManifest.PayloadEntry moved : manifest.movedPayloads()) {
            payloads.put(MOVED_PREFIX + moved.file(), moved);
        }
        return payloads;
    }

    /** Extract the already authenticated source and runtime image, never volume payloads. */
    public static @NonNull Map<String, Path> extractApplication(@NonNull Opened opened,
                                                               @NonNull Path directory)
            throws IOException {
        BackupManifest.ApplicationEntry application = opened.manifest().application();
        if (application == null) {
            return Map.of();
        }
        Map<String, Path> files = new LinkedHashMap<>();
        for (BackupManifest.PayloadEntry payload : application.payloads()) {
            files.put(payload.file(), extractEntry(opened, APPLICATION_PREFIX + payload.file(),
                directory.resolve(payload.file())));
        }
        return files;
    }

    /**
     * Extract the already authenticated data disk payloads, keyed by device name.
     *
     * @return empty for a manifest without disks
     */
    public static @NonNull Map<String, Path> extractDisks(@NonNull Opened opened, @NonNull Path directory)
            throws IOException {
        Map<String, Path> files = new LinkedHashMap<>();
        for (BackupManifest.DiskEntry disk : opened.manifest().disks()) {
            files.put(disk.device(), extractEntry(opened, DISK_PREFIX + disk.payload().file(),
                directory.resolve(disk.payload().file())));
        }
        return files;
    }

    /**
     * Extract the already authenticated host volume payloads, keyed by volume name.
     *
     * @return empty for a manifest without host volumes
     */
    public static @NonNull Map<String, Path> extractHostVolumes(@NonNull Opened opened, @NonNull Path directory)
            throws IOException {
        Map<String, Path> files = new LinkedHashMap<>();
        for (BackupManifest.HostVolumeEntry volume : opened.manifest().hostVolumes()) {
            files.put(volume.declaration().name(), extractEntry(opened,
                HOST_VOLUME_PREFIX + volume.payload().file(), directory.resolve(volume.payload().file())));
        }
        return files;
    }

    /**
     * Extract the already authenticated owned folder payloads, keyed by the folder's name.
     *
     * @return empty for a manifest without folders
     */
    public static @NonNull Map<String, Path> extractFolders(@NonNull Opened opened, @NonNull Path directory)
            throws IOException {
        Map<String, Path> files = new LinkedHashMap<>();
        for (BackupManifest.FolderEntry folder : opened.manifest().folders()) {
            files.put(folder.name(), extractEntry(opened, FOLDER_PREFIX + folder.payload().file(),
                directory.resolve(folder.payload().file())));
        }
        return files;
    }

    /** Extracts one already authenticated file a move carries beside the app, by its {@code file} name. */
    public static @NonNull Path extractMoved(@NonNull Opened opened, @NonNull String file, @NonNull Path target)
            throws IOException {
        return extractEntry(opened, MOVED_PREFIX + file, target);
    }

    /** {@link #extractApplication} of the files a check kept: each moved where that writes it. */
    public static @NonNull Map<String, Path> takeApplication(@NonNull Checked checked, @NonNull Path directory)
            throws IOException {
        BackupManifest.ApplicationEntry application = checked.manifest().application();
        if (application == null) {
            return Map.of();
        }
        Map<String, Path> files = new LinkedHashMap<>();
        for (BackupManifest.PayloadEntry payload : application.payloads()) {
            files.put(payload.file(), take(checked, APPLICATION_PREFIX + payload.file(),
                directory.resolve(payload.file())));
        }
        return files;
    }

    /** {@link #extractVolumes} of the files a check kept, keyed by logical volume name. */
    public static @NonNull Map<String, Path> takeVolumes(@NonNull Checked checked, @NonNull Path directory)
            throws IOException {
        Map<String, Path> tars = new LinkedHashMap<>();
        for (BackupManifest.VolumeEntry volume : checked.manifest().volumes()) {
            tars.put(volume.name(), take(checked, VOLUME_PREFIX + volume.file(), directory.resolve(volume.name()
                + ".tar")));
        }
        return tars;
    }

    /** {@link #extractDisks} of the files a check kept, keyed by device name. */
    public static @NonNull Map<String, Path> takeDisks(@NonNull Checked checked, @NonNull Path directory)
            throws IOException {
        Map<String, Path> files = new LinkedHashMap<>();
        for (BackupManifest.DiskEntry disk : checked.manifest().disks()) {
            files.put(disk.device(), take(checked, DISK_PREFIX + disk.payload().file(),
                directory.resolve(disk.payload().file())));
        }
        return files;
    }

    private static @NonNull Path take(@NonNull Checked checked, @NonNull String entryName, @NonNull Path target)
            throws IOException {
        Path kept = checked.kept().get(entryName);
        if (kept == null) {
            throw new IOException("Backup archive payload " + entryName + " was not kept by its check");
        }
        Files.createDirectories(target.getParent());
        Files.move(kept, target);
        return target;
    }

    private static @NonNull Path extractEntry(@NonNull Opened opened, @NonNull String entryName,
                                              @NonNull Path target) throws IOException {
        Files.createDirectories(target.getParent());
        try (ZipFile zip = new ZipFile(opened.zip().toFile())) {
            ZipEntry entry = zip.getEntry(entryName);
            if (entry == null) {
                throw new IOException("Backup archive is missing payload " + entryName);
            }
            try (InputStream in = zip.getInputStream(entry)) {
                Files.copy(in, target);
            }
        }
        return target;
    }

    /** Stream a local file through SHA-256 (zenit's {@link SecureTokens#sha256Hex(Path)}). */
    public static @NonNull String sha256Of(@NonNull Path file) throws IOException {
        return SecureTokens.sha256Hex(file);
    }

    private record Hashed(@NonNull String sha256, long size) {}

    /**
     * The sha256 and the byte count of what a payload actually streams, not its header; the stream is not closed.
     *
     * @param copy where each byte read is also written, null for none
     */
    private static Hashed hash(@NonNull InputStream payload, @Nullable OutputStream copy) throws IOException {
        Hashing hashing = new Hashing(payload, copy);
        hashing.transferTo(OutputStream.nullOutputStream());
        return hashing.hashed();
    }

    /** A payload's bytes as they are read, hashed and counted; closing it leaves the payload open. */
    private static final class Hashing extends FilterInputStream {

        private final @NonNull MessageDigest sha = DigestAlgorithm.SHA_256.digest();
        private final @Nullable OutputStream copy;
        private long size;
        private @Nullable Hashed hashed;

        Hashing(@NonNull InputStream payload, @Nullable OutputStream copy) {
            super(payload);
            this.copy = copy;
        }

        @Override
        public int read() throws IOException {
            int read = super.read();
            if (read >= 0) {
                this.sha.update((byte) read);
                this.size++;
                if (this.copy != null) {
                    this.copy.write(read);
                }
            }
            return read;
        }

        @Override
        public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                this.sha.update(buffer, offset, read);
                this.size += read;
                if (this.copy != null) {
                    this.copy.write(buffer, offset, read);
                }
            }
            return read;
        }

        @Override
        public long skip(long count) throws IOException {
            // Read, never skipped past: a skipped byte would be no byte hashed.
            if (count <= 0) {
                return 0;
            }
            byte[] buffer = new byte[(int) Math.min(count, 8192)];
            int read = this.read(buffer, 0, buffer.length);
            return Math.max(read, 0);
        }

        @Override
        public boolean markSupported() {
            return false;
        }

        @Override
        public void close() {
            // The payload is its caller's to close: a zip stream's entry ends where its next one begins.
        }

        /** @return what was read so far, fixed by the first call */
        @NonNull Hashed hashed() {
            if (this.hashed == null) {
                this.hashed = new Hashed(HexFormat.of().formatHex(this.sha.digest()), this.size);
            }
            return this.hashed;
        }
    }
}
