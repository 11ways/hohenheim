package be.elevenways.hohenheim.server.cluster;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

/**
 * What a move between servers sends: its exact size, known before a byte leaves, its sha256 for the landing order,
 * and its bytes.
 *
 * AIDEV-NOTE: an app's is the archive staged on this server's disk ({@link Staged}), read as it always was: sent
 * once, then read once more for its sha256 after it was sent, nothing measured in its stopped window. An address's is
 * never written here ({@link Measured}): it is packed twice from where its files are stored (MovedAddress.outgoing),
 * once into a measure and once into the transfer, and {@link Measured#sendTo} refuses bytes other than the measured
 * ones before the other server is told to land them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
sealed interface OutgoingArchive {

    /** @return how many bytes are sent, as the transfer's open declares */
    long size();

    /** @return their sha256 in lowercase hex, as the landing order names it */
    @NonNull String sha256() throws IOException;

    /** Writes the bytes into {@code out}, which stays open. */
    void sendTo(@NonNull OutputStream out) throws IOException;

    /** @return the archive staged at {@code archive} */
    static @NonNull Staged staged(@NonNull Path archive) throws IOException {
        return new Staged(archive, Files.size(archive));
    }

    /**
     * @param changed what a change of the bytes between the measure and the send is said in, its maker's words
     * @return the bytes {@code bytes} writes, measured by writing them once into nothing
     * @throws Changed in {@code changed} when the bytes changed as they were measured (a file changed size)
     */
    static @NonNull Measured measured(@NonNull Bytes bytes, @NonNull Microcopy changed) throws IOException {
        Measure measure = new Measure(OutputStream.nullOutputStream(), Long.MAX_VALUE);
        try {
            bytes.writeTo(measure, false);
        } catch (Changed found) {
            throw new Changed(found, changed);
        }
        return new Measured(measure.count, measure.sha256(), bytes, changed);
    }

    /** An app's archive, staged here at {@code archive} and {@code size} bytes long. */
    record Staged(@NonNull Path archive, long size) implements OutgoingArchive {

        /** @return the archive's sha256, read from the staged file */
        @Override
        public @NonNull String sha256() throws IOException {
            return SecureTokens.sha256Hex(this.archive);
        }

        @Override
        public void sendTo(@NonNull OutputStream out) throws IOException {
            Files.copy(this.archive, out);
        }
    }

    /**
     * An archive written twice, never stored here: measured once, written again as it is sent.
     *
     * @param changed what a change between the measure and the send is said in
     */
    record Measured(long size, @NonNull String sha256, @NonNull Bytes bytes, @NonNull Microcopy changed)
            implements OutgoingArchive {

        /**
         * Writes the bytes into {@code out} once more, the one write that leaves, held to the measure as they pass:
         * none past its size, and the same sha256 at their end.
         *
         * @throws Changed in {@link #changed} when they are not the measured bytes; what reached {@code out} is then
         *                 no archive
         */
        @Override
        public void sendTo(@NonNull OutputStream out) throws IOException {
            Measure measure = new Measure(out, this.size);
            try {
                this.bytes.writeTo(measure, true);
                if (measure.count != this.size || !measure.sha256().equals(this.sha256)) {
                    throw new Changed("The archive sent holds " + measure.count + " bytes other than the " + this.size
                        + " measured");
                }
            } catch (Changed found) {
                throw new Changed(found, this.changed);
            }
        }
    }

    /** What writes the bytes, as often as it is asked. */
    @FunctionalInterface
    interface Bytes {

        /** @param leaving whether this write leaves this server, the one write that may (BackupCipher.Repeatable) */
        void writeTo(@NonNull OutputStream out, boolean leaving) throws IOException;
    }

    /**
     * The bytes written are not the ones listed or measured: a file changed between the move's last look at it and
     * its send, in size or in content.
     */
    final class Changed extends IOException {

        private final transient @Nullable Microcopy words;

        /** A change found where no words are known: the measured archive says it in its maker's ({@link #words}). */
        Changed(@NonNull String message) {
            super(message);
            this.words = null;
        }

        private Changed(@NonNull Changed found, @NonNull Microcopy words) {
            super(found.getMessage(), found);
            this.words = words;
        }

        /** @return what the archive's maker says of the change; null until the measured archive named them */
        @Nullable Microcopy words() {
            return this.words;
        }
    }

    /** Counts and digests what passes on to its stream, refusing a byte past its limit before it passes. */
    final class Measure extends OutputStream {

        private final @NonNull OutputStream out;
        private final long limit;
        private final @NonNull MessageDigest digest = SecureTokens.sha256();
        private long count;

        private Measure(@NonNull OutputStream out, long limit) {
            this.out = out;
            this.limit = limit;
        }

        @Override
        public void write(int value) throws IOException {
            this.write(new byte[] {(byte) value}, 0, 1);
        }

        @Override
        public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
            if (length > this.limit - this.count) {
                throw new Changed("The archive sent grew past the " + this.limit + " bytes measured");
            }
            this.digest.update(bytes, offset, length);
            this.out.write(bytes, offset, length);
            this.count += length;
        }

        @Override
        public void flush() throws IOException {
            this.out.flush();
        }

        @Override
        public void close() {
            // A writer that closes its own stream (a zip, a cipher) ends nothing here: the send ends the transfer.
        }

        private @NonNull String sha256() {
            return SecureTokens.hex(this.digest.digest());
        }
    }
}
