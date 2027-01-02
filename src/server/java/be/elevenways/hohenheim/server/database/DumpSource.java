package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * The plain dump a restore loads, opened as a stream as often as the restore reads it, its exact length known before
 * the load: a plain file ({@link #file}), a dump held in memory ({@link #held}), or a sealed artifact, never decrypted
 * onto a disk ({@link Sealed}).
 *
 * AIDEV-NOTE: the read-side twin of {@link DumpForm}. A sealed source exists only once {@link Sealed#verified} read its
 * whole artifact: GCM tag, the end of its compressed stream and the plain length the engine's client is handed (the
 * exec pipe has no half-close, so the load needs it up front). Every {@link #open} after that decrypts and inflates the
 * artifact again as it streams, into the header checks and then into the engine's stdin: a restore stages the
 * artifact alone, never its plaintext (measured 2026-12-06: a 130 MB sealed mongo dump staged 961 MB of plain dump on
 * restore).
 *
 * AIDEV-NOTE: {@link #open} yields EXACTLY {@link #size} bytes or throws ({@link ExactLengthInput}): a source that
 * ends early or runs on, or fails while it is read (a sealed one at its tag), throws on the read that would have
 * ended it, before its last bytes are handed on. A PostgreSQL load commits only from the trailer after the dump's last
 * byte, so such a load commits nothing; a Redis restore never puts such an RDB in place.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public sealed interface DumpSource {

    /** @return a plain dump file as it lies now, its length taken now */
    static @NonNull DumpSource file(@NonNull Path file) throws IOException {
        return new File(file, Files.size(file));
    }

    /** @return a dump held in memory, never written to a disk */
    static @NonNull DumpSource held(byte @NonNull [] dump) {
        return new Held(dump.clone());
    }
    /**
     * A dump a {@link DumpForm} wrote ({@link DatabaseService#dumpToFile}): sealed by its name's suffix, then verified
     * whole now under {@code keys} without a byte of it on a disk, else a plain file as it lies.
     *
     * @throws RestoreFailure when a sealed one fails its tag or its compressed end
     */
    static @NonNull DumpSource written(@NonNull Path dump, @NonNull BackupKeys keys) throws IOException {
        return dump.getFileName().toString().endsWith(DatabaseBackups.ENCRYPTED_SUFFIX)
            ? Sealed.verified(dump, keys, null, OutputStream.nullOutputStream())
            : file(dump);
    }


    /** @return the exact number of plain bytes every {@link #open} yields */
    long size();

    /**
     * @return the plain dump from its first byte, exactly {@link #size} bytes; the caller closes it
     * @throws RestoreFailure from a read, when the dump fails, ends early or runs on before its last byte is handed on
     */
    default @NonNull InputStream open() throws IOException {
        return new ExactLengthInput(this.openUnchecked(), this.size(), this.describe(), this instanceof Sealed);
    }

    /** @return the dump's bytes as they lie, with nothing checked; only {@link #open} reads them */
    @NonNull InputStream openUnchecked() throws IOException;

    /** @return what the dump is, as a refusal names it */
    @NonNull String describe();

    /** A plain dump file, of the length it had when it was named. */
    record File(@NonNull Path path, long size) implements DumpSource {

        @Override
        public @NonNull InputStream openUnchecked() throws IOException {
            return Files.newInputStream(this.path);
        }

        @Override
        public @NonNull String describe() {
            return this.path.toString();
        }
    }

    /** A dump in memory. */
    record Held(byte @NonNull [] dump) implements DumpSource {

        @Override
        public long size() {
            return this.dump.length;
        }

        @Override
        public @NonNull InputStream openUnchecked() {
            return new ByteArrayInputStream(this.dump);
        }

        @Override
        public @NonNull String describe() {
            return "a dump of " + this.dump.length + " bytes in memory";
        }
    }

    /**
     * A sealed artifact, verified whole: each open decrypts it again, inflated when it is the compressed form.
     *
     * @param artifact the staged, owner-only artifact
     * @param deflated whether it is {@link DatabaseBackups#MAGIC_DEFLATED}, else {@link DatabaseBackups#MAGIC_PLAIN}
     * @param keys     the keys it was sealed under: the field keyring's for a stored backup, a move's own for a dump
     *                 a move carries
     * @param size     the plain bytes the verifying read counted
     */
    record Sealed(@NonNull Path artifact, boolean deflated, @NonNull BackupKeys keys, long size)
            implements DumpSource {

        /**
         * A restore's first pass over an artifact: one read decrypts it to its GCM tag and inflates it to the end of
         * its compressed stream (an artifact written before compression is only decrypted: its magic says which),
         * counting its plain bytes and handing them to {@code plain}, which keeps none of them on a disk.
         *
         * @param sha256 the artifact's recorded checksum, the rest of it read too when the decryption failed so a
         *               changed artifact is named as changed; null for none
         * @param plain  sees every plain byte once (a load's scan, {@link ManagedDatabase.Engine#loadScan})
         * @return the artifact, verified
         * @throws RestoreFailure naming the checksum, the tag or the compressed stream that did not hold
         * @throws IOException    naming a header that is not this cipher's or a key {@code keys} does not hold
         */
        public static @NonNull Sealed verified(@NonNull Path artifact, @NonNull BackupKeys keys,
                                               @Nullable String sha256, @NonNull OutputStream plain)
                throws IOException {
            Read read = read(Files.newInputStream(artifact), artifact.toString(), keys, sha256, plain);
            return new Sealed(artifact, read.deflated(), keys, read.plainBytes());
        }

        /**
         * What one read of a sealed dump from its first byte to its last found.
         *
         * @param deflated   whether it is the compressed form
         * @param sha256     the checksum of its bytes as they came
         * @param plainBytes how many plain bytes it held
         */
        public record Read(boolean deflated, @NonNull String sha256, long plainBytes) {
        }

        /**
         * {@link #verified} of a sealed dump as it comes, kept nowhere.
         *
         * @param stored the artifact from its first byte; closed here
         * @param source what it is, as a refusal names it
         */
        public static @NonNull Read read(@NonNull InputStream stored, @NonNull String source, @NonNull BackupKeys keys,
                                         @Nullable String sha256, @NonNull OutputStream plain) throws IOException {
            MessageDigest digest = SecureTokens.sha256();
            long plainBytes = 0;
            boolean deflated;
            IOException unreadable = null;
            try (PushbackInputStream read = new PushbackInputStream(new DigestInputStream(new BufferedInputStream(stored,
                    64 * 1024), digest), DatabaseBackups.MAGIC_PLAIN.length)) {
                byte[] magic = read.readNBytes(DatabaseBackups.MAGIC_PLAIN.length);
                // Anything but HDB1 must be the compressed form: a foreign magic is refused by the cipher, naming it.
                deflated = !Arrays.equals(magic, DatabaseBackups.MAGIC_PLAIN);
                read.unread(magic);
                InputStream decrypted = null;
                try {
                    decrypted = plaintextOf(read, deflated, source, keys);
                    plainBytes = decrypted.transferTo(plain);
                } catch (IOException refused) {
                    if (sha256 == null && refused instanceof BackupCipher.NoKey) {
                        // No record to judge it by either: nothing more of it is read.
                        throw refused;
                    }
                    unreadable = refused;
                }
                // The rest of a refused artifact is still hashed, so a changed one is named as changed.
                read.transferTo(OutputStream.nullOutputStream());
                if (decrypted != null) {
                    try {
                        decrypted.close();
                    } catch (IOException closing) {
                        unreadable = unreadable == null ? closing : unreadable;
                    }
                }
            }
            String found = SecureTokens.hex(digest.digest());
            if (sha256 != null && !sha256.equals(found)) {
                throw RestoreFailure.failedCheck(new IOException("The stored dump " + source + " does not match its"
                    + " recorded checksum (recorded sha256 " + sha256 + ", found " + found + "); it is refused whole"));
            }
            if (unreadable instanceof RestoreFailure failure) {
                throw failure;
            }
            if (unreadable != null) {
                throw RestoreFailure.failedCheck(unreadable);
            }
            return new Read(deflated, found, plainBytes);
        }

        @Override
        public @NonNull InputStream openUnchecked() throws IOException {
            return plaintextOf(Files.newInputStream(this.artifact), this.deflated, this.describe(), this.keys);
        }
        @Override
        public @NonNull String describe() {
            return this.artifact.toString();
        }

        /**
         * The plaintext of an artifact's bytes as they stream in, verified only once it was read to its end.
         *
         * @param in the artifact from its first byte, closed with the stream returned
         */
        private static @NonNull InputStream plaintextOf(@NonNull InputStream in, boolean deflated,
                                                        @NonNull String source, @NonNull BackupKeys keys)
                throws IOException {
            InputStream buffered = new BufferedInputStream(in, 64 * 1024);
            try {
                return deflated
                    ? BackupCipher.decryptingInflated(DatabaseBackups.MAGIC_DEFLATED, buffered, source, keys)
                    : BackupCipher.decrypting(DatabaseBackups.MAGIC_PLAIN, buffered, source, keys);
            } catch (IOException | RuntimeException refused) {
                buffered.close();
                throw refused;
            }
        }
    }
}
