package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.server.util.CountingOutputStream;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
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
        BackupCipher.encryptWriting(MAGIC, outFile, keys, plain -> {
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
        });
        return Files.size(outFile);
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
        MessageDigest sha = DigestAlgorithm.SHA_256.digest();
        try (InputStream stored = new DigestInputStream(Files.newInputStream(archive), sha);
             InputStream plain = BackupCipher.decrypting(MAGIC, stored, archive.toString(), keys)) {
            verifyStream(plain);
            stored.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(sha.digest());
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
                        return hash(in);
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
     * {@link #create} writes now), so nothing of it lands on a disk; the restore itself still decrypts to a file.
     *
     * @return the verified manifest
     * @throws IOException naming the corruption
     */
    public static @NonNull BackupManifest verifyStream(@NonNull InputStream plain) throws IOException {
        byte[] manifestBytes = null;
        Map<String, Hashed> hashed = new LinkedHashMap<>();
        ZipInputStream zip = new ZipInputStream(plain);
        for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
            if (MANIFEST_ENTRY.equals(entry.getName())) {
                manifestBytes = zip.readAllBytes();
            } else {
                hashed.put(entry.getName(), hash(zip));
            }
        }
        plain.transferTo(OutputStream.nullOutputStream());
        if (manifestBytes == null) {
            throw new IOException("Backup archive has no " + MANIFEST_ENTRY + " entry");
        }
        BackupManifest manifest = manifestOf(manifestBytes);
        requireRecorded(manifest, hashed::get);
        return manifest;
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
            for (BackupManifest.PayloadEntry payload
                    : List.of(manifest.application().artifact(), manifest.application().image())) {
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
        for (BackupManifest.PayloadEntry payload : List.of(application.artifact(), application.image())) {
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

    /** The sha256 and the byte count of what a payload actually streams, not its header; the stream is not closed. */
    private static Hashed hash(@NonNull InputStream payload) throws IOException {
        long[] size = new long[1];
        String sha = SecureTokens.sha256Hex(new FilterInputStream(payload) {
            @Override
            public int read() throws IOException {
                int read = super.read();
                if (read >= 0) {
                    size[0]++;
                }
                return read;
            }

            @Override
            public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
                int read = super.read(buffer, offset, length);
                if (read > 0) {
                    size[0] += read;
                }
                return read;
            }

            @Override
            public void close() {
                // The payload is its caller's to close: a zip stream's entry ends where its next one begins.
            }
        });
        return new Hashed(sha, size[0]);
    }
}
