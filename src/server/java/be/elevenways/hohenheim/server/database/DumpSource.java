package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The plain dump a restore loads, opened as a stream as often as the restore reads it, its exact length known before
 * the load: a plain file ({@link #file}), or a stored dump's sealed artifact, never decrypted onto a disk
 * ({@link Sealed}).
 *
 * AIDEV-NOTE: the read-side twin of {@link DumpForm}. A sealed source exists only once
 * {@link DatabaseBackups#openVerified} read its whole artifact: checksum, GCM tag, the end of its compressed stream and
 * the plain length the engine's client is handed (the exec pipe has no half-close, so the load needs it up front).
 * Every {@link #open} after that decrypts and inflates the artifact again as it streams, into the header checks and
 * then into the engine's stdin: a restore stages the artifact alone, never its plaintext (measured 2026-12-06: a 130 MB
 * sealed mongo dump staged 961 MB of plain dump on restore).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public sealed interface DumpSource {

    /** @return a plain dump file as it lies */
    static @NonNull DumpSource file(@NonNull Path file) {
        return new File(file);
    }

    /** @return the exact number of plain bytes every {@link #open} yields */
    long size() throws IOException;

    /** @return the plain dump from its first byte; the caller closes it */
    @NonNull InputStream open() throws IOException;

    /** @return what the dump is, as a refusal names it */
    @NonNull String describe();

    /** A plain dump file. */
    record File(@NonNull Path path) implements DumpSource {

        @Override
        public long size() throws IOException {
            return Files.size(this.path);
        }

        @Override
        public @NonNull InputStream open() throws IOException {
            return Files.newInputStream(this.path);
        }

        @Override
        public @NonNull String describe() {
            return this.path.toString();
        }
    }

    /**
     * A stored dump's artifact, verified whole: each open decrypts it again, inflated when it is the compressed form.
     *
     * @param artifact the staged, owner-only artifact
     * @param deflated whether it is {@link DatabaseBackups#MAGIC_DEFLATED}, else {@link DatabaseBackups#MAGIC_PLAIN}
     * @param size     the plain bytes the verifying read counted
     */
    record Sealed(@NonNull Path artifact, boolean deflated, @NonNull EncryptionKeyring keyring, long size)
            implements DumpSource {

        @Override
        public @NonNull InputStream open() throws IOException {
            return plaintextOf(Files.newInputStream(this.artifact), this.deflated, this.describe(), this.keyring);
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
        static @NonNull InputStream plaintextOf(@NonNull InputStream in, boolean deflated, @NonNull String source,
                                                @NonNull EncryptionKeyring keyring) throws IOException {
            InputStream buffered = new BufferedInputStream(in, 64 * 1024);
            try {
                return deflated
                    ? BackupCipher.decryptingInflated(DatabaseBackups.MAGIC_DEFLATED, buffered, source, keyring)
                    : BackupCipher.decrypting(DatabaseBackups.MAGIC_PLAIN, buffered, source, keyring);
            } catch (IOException | RuntimeException refused) {
                buffered.close();
                throw refused;
            }
        }
    }
}
