package be.elevenways.hohenheim.server.backup;

import be.elevenways.protoblast.server.io.BulkInputStream;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.modes.GCMBlockCipher;
import org.bouncycastle.crypto.modes.GCMModeCipher;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Whole-file AES-256-GCM under the field-encryption keyring, the one cipher every artifact stored on a backup target
 * goes through: four magic bytes naming the format, the key id (2-byte length + UTF-8), a 12-byte IV, then the
 * ciphertext. Magic and key id ride as GCM additional data, so a header swap is an authentication failure.
 *
 * AIDEV-NOTE: BOTH directions stream through BouncyCastle's GCM ({@link #gcm}), never the JDK Cipher. The JDK's
 * AES/GCM decrypt holds back ALL ciphertext until doFinal, so an artifact larger than the heap could be written and
 * never read back; its encrypt counts its input in an int and throws "SunJCE provider only supports input size up to
 * 2147483647 bytes" past 2 GiB (GaloisCounterMode.GCMEncrypt.checkDataLength), which failed every nightly dump of a
 * database over 2 GiB from 2026-11-08 on. BouncyCastle releases output as it goes and checks the tag at the end; the
 * restore. The format is standard AES-256-GCM with a 128-bit tag, byte-identical to what the JDK cipher wrote, so
 * every artifact written before still opens. One key and IV cover at most {@link #MAX_PLAINTEXT_BYTES}: a larger
 * plaintext is refused before a byte is written, never cut into an artifact that cannot be read back.
 *
 * AIDEV-NOTE: {@link #encryptDeflatedTo} compresses the plaintext (zlib) in the same pass, BEFORE the cipher:
 * ciphertext does not compress, so a compression after encryption saves nothing. The plaintext is written straight into
 * it by its producer (a database's dump tool), so neither a plain copy nor a second file ever lands on a disk: a dump
 * needs room for its compressed artifact alone (Feeny 2026-12-06: a mongo dump past 27 GB plain filled its staging disk
 * before its compressed copy was begun). The magic is the caller's statement of which of the forms an artifact is
 * ({@link #readMagic}); {@link #decryptingInflated} reads it back the same way, as a stream.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class BackupCipher {

    /**
     * The most plaintext one AES-GCM key and IV may cover (NIST SP 800-38D: 2^39 - 256 bits), the 2^32 - 2 counter
     * blocks BouncyCastle's GCM counts down before it refuses with "Attempt to process too many blocks".
     */
    public static final long MAX_PLAINTEXT_BYTES = ((1L << 32) - 2) * 16;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int GCM_TAG_BITS = 128;
    private static final int IV_BYTES = 12;
    private static final int CHUNK_BYTES = 64 * 1024;

    private BackupCipher() {
    }

    /** What a caller writes as the plaintext of one artifact, onto a stream that encrypts it as it goes. */
    @FunctionalInterface
    public interface Plaintext {

        /** Writes the whole plaintext; closing {@code plain} is allowed and finishes nothing. */
        void writeTo(@NonNull OutputStream plain) throws IOException;
    }

    /**
     * Encrypts a plaintext written straight into the cipher under the keyring's active key, stamped with
     * {@code magic}, so no plaintext copy ever lands on a disk.
     *
     * @throws IOException what the writing threw, or naming {@link #MAX_PLAINTEXT_BYTES} once the plaintext passes it;
     *                     {@code outFile} is removed whenever the encryption does not finish
     */
    public static void encryptWriting(byte @NonNull [] magic, @NonNull Path outFile, @NonNull EncryptionKeyring keyring,
                                      @NonNull Plaintext plaintext) throws IOException {
        encryptStream(magic, outFile.toString(), outFile, BackupKeys.of(keyring), plaintext);
    }

    /** {@link #encryptWriting(byte[], Path, EncryptionKeyring, Plaintext)} under {@code keys}. */
    public static void encryptWriting(byte @NonNull [] magic, @NonNull Path outFile, @NonNull BackupKeys keys,
                                      @NonNull Plaintext plaintext) throws IOException {
        encryptStream(magic, outFile.toString(), outFile, keys, plaintext);
    }

    /**
     * An artifact's encryption under one IV chosen once, so the same plaintext written twice gives the same bytes: a
     * sender learns an artifact's exact size and sha256 by writing it into a measure ({@link #measure}), then writes
     * it again as it sends ({@link #leave}), with no copy on a disk.
     *
     * AIDEV-NOTE: GCM under one key and IV is broken once two DIFFERENT ciphertexts of it are seen, so only ONE write of
     * a repeatable encryption may ever leave this server: {@link #leave} refuses a second, and every other write goes
     * into a measure and is dropped there. Its keys must be the artifact's alone (a move's are its ticket's), never
     * another artifact's.
     */
    public static final class Repeatable {

        private final byte @NonNull [] magic;
        private final @NonNull BackupKeys keys;
        private final byte @NonNull [] iv;
        private final AtomicBoolean left = new AtomicBoolean();

        private Repeatable(byte @NonNull [] magic, @NonNull BackupKeys keys) {
            this.magic = magic.clone();
            this.keys = keys;
            this.iv = freshIv();
        }

        /**
         * Writes the artifact of {@code plaintext} into a measure that keeps none of it, {@code out} left open: the
         * same bytes for the same plaintext, every time.
         *
         * @param source what the plaintext is, named by a refusal
         * @throws IOException what the writing threw, or naming {@link #MAX_PLAINTEXT_BYTES} once the plaintext
         *                     passes it
         */
        public void measure(@NonNull OutputStream out, @NonNull String source, @NonNull Plaintext plaintext)
                throws IOException {
            writeEncrypted(this.magic, out, source, this.keys, this.iv, plaintext);
        }

        /**
         * Writes the artifact of {@code plaintext} onto {@code out}, which leaves this server and stays open; the one
         * write that may, even when it fails part way.
         *
         * @param source what the plaintext is, named by a refusal
         * @throws IllegalStateException when this encryption already left once
         * @throws IOException           what the writing threw, or naming {@link #MAX_PLAINTEXT_BYTES} once the
         *                               plaintext passes it
         */
        public void leave(@NonNull OutputStream out, @NonNull String source, @NonNull Plaintext plaintext)
                throws IOException {
            if (!this.left.compareAndSet(false, true)) {
                throw new IllegalStateException("The encryption of " + source + " already left once: a second"
                    + " ciphertext under its key and IV would break GCM");
            }
            writeEncrypted(this.magic, out, source, this.keys, this.iv, plaintext);
        }
    }

    /** @return an encryption under {@code keys} that writes the same artifact of the same plaintext each time */
    public static @NonNull Repeatable repeatable(byte @NonNull [] magic, @NonNull BackupKeys keys) {
        return new Repeatable(magic, keys);
    }

    /**
     * The compressed and encrypted artifact of a plaintext written straight into it, onto an open stream: the header,
     * the zlib stream of everything {@code plaintext} writes through the cipher, then the tag; {@code out} stays open.
     * {@link #MAX_PLAINTEXT_BYTES} holds on the compressed bytes.
     *
     * @param source what the plaintext is, named by a refusal
     * @throws IOException what the writing threw, or naming {@link #MAX_PLAINTEXT_BYTES} once the compressed bytes pass
     *                     it; what reached {@code out} is then no artifact, and the caller discards it
     */
    public static void encryptDeflatedTo(byte @NonNull [] magic, @NonNull OutputStream out, @NonNull String source,
                                         @NonNull BackupKeys keys, @NonNull Plaintext plaintext)
            throws IOException {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try {
            writeEncrypted(magic, out, source, keys, freshIv(), sink -> {
                DeflaterOutputStream deflating = new DeflaterOutputStream(sink, deflater, CHUNK_BYTES);
                plaintext.writeTo(new KeptOpen(deflating));
                deflating.finish();
            });
        } finally {
            deflater.end();
        }
    }

    /** The one encryption of every form: the header, then everything the plaintext writes through the cipher. */
    private static void encryptStream(byte @NonNull [] magic, @NonNull String source, @NonNull Path outFile,
                                      @NonNull BackupKeys keyring, @NonNull Plaintext plaintext) throws IOException {
        OutputStream out = Files.newOutputStream(outFile,
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        // Removed only once this call has opened it: an outFile it never reached stays as it was.
        boolean written = false;
        try {
            try (out) {
                writeEncrypted(magic, out, source, keyring, freshIv(), plaintext);
            }
            written = true;
        } finally {
            if (!written) {
                Files.deleteIfExists(outFile);
            }
        }
    }

    /** @return a random IV, one per artifact */
    private static byte @NonNull [] freshIv() {
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        return iv;
    }

    /** The header, then everything the plaintext writes through the cipher, then the tag, onto an open stream. */
    private static void writeEncrypted(byte @NonNull [] magic, @NonNull OutputStream out, @NonNull String source,
                                       @NonNull BackupKeys keyring, byte @NonNull [] iv, @NonNull Plaintext plaintext)
            throws IOException {
        String keyId = keyring.activeKeyId();
        byte[] keyIdBytes = keyId.getBytes(StandardCharsets.UTF_8);
        GCMModeCipher cipher = gcm(true, magic, keyring.activeKey().getEncoded(), iv, keyIdBytes);
        out.write(magic);
        out.write((keyIdBytes.length >> 8) & 0xFF);
        out.write(keyIdBytes.length & 0xFF);
        out.write(keyIdBytes);
        out.write(iv);
        // The source may have grown since it was measured: the limit holds on what is actually written.
        plaintext.writeTo(new CipherSink(cipher, out, source, MAX_PLAINTEXT_BYTES));
        try {
            finish(cipher, out);
        } catch (InvalidCipherTextException impossible) {
            throw new IOException("Backup encryption failed", impossible);
        }
    }

    /**
     * Reads an artifact's stamped magic without decrypting anything.
     *
     * @return the first {@code length} bytes of an artifact, the magic its writer stamped; fewer when it is shorter
     */
    public static byte @NonNull [] readMagic(@NonNull Path artifact, int length) throws IOException {
        try (InputStream in = Files.newInputStream(artifact)) {
            return in.readNBytes(length);
        }
    }

    /**
     * Decrypt {@code encrypted} into {@code plainOut}, verifying the GCM tag over the whole ciphertext.
     *
     * @throws IOException naming the corruption (wrong magic, truncated header, unknown key, failed tag, longer than
     *                     any artifact can be); the plaintext file is removed before it is thrown
     */
    public static void decrypt(byte @NonNull [] magic, @NonNull Path encrypted, @NonNull Path plainOut,
                               @NonNull EncryptionKeyring keyring) throws IOException {
        decrypt(magic, encrypted, plainOut, BackupKeys.of(keyring));
    }

    /** {@link #decrypt(byte[], Path, Path, EncryptionKeyring)} under {@code keys}. */
    public static void decrypt(byte @NonNull [] magic, @NonNull Path encrypted, @NonNull Path plainOut,
                               @NonNull BackupKeys keys) throws IOException {
        boolean verified = false;
        try (InputStream in = Files.newInputStream(encrypted)) {
            GCMModeCipher cipher = opened(magic, in, keys);
            try (OutputStream out = Files.newOutputStream(plainOut,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                stream(cipher, in, out, encrypted, MAX_PLAINTEXT_BYTES + GCM_TAG_BITS / 8);
                try {
                    finish(cipher, out);
                } catch (InvalidCipherTextException tampered) {
                    throw tampered(tampered);
                }
            }
            verified = true;
        } finally {
            if (!verified) {
                Files.deleteIfExists(plainOut);
            }
        }
    }

    /**
     * The plaintext of an artifact read as it streams in: for a CHECK that keeps nothing of it (an in-place restore's
     * first look at its backup), or for a load of an artifact a whole read of this stream already verified (a database
     * restore's second pass, {@code DumpSource.Sealed}).
     *
     * AIDEV-NOTE: the tag is verified when the stream reaches its end, which throws there; a reader that stops before
     * the end has verified nothing, so a check drains it. Its bytes are released BEFORE the tag at the end is
     * verified, so nothing may act on them until one whole read verified the artifact.
     *
     * @param source what the artifact is, named by a refusal
     * @throws IOException naming the corruption of the header now, and of the tag at the end of the stream
     */
    public static @NonNull InputStream decrypting(byte @NonNull [] magic, @NonNull InputStream encrypted,
                                                 @NonNull String source, @NonNull EncryptionKeyring keyring)
            throws IOException {
        return decrypting(magic, encrypted, source, BackupKeys.of(keyring));
    }

    /** {@link #decrypting(byte[], InputStream, String, EncryptionKeyring)} under {@code keys}. */
    public static @NonNull InputStream decrypting(byte @NonNull [] magic, @NonNull InputStream encrypted,
                                                 @NonNull String source, @NonNull BackupKeys keys)
            throws IOException {
        return new Decrypting(opened(magic, encrypted, keys), encrypted, source,
            MAX_PLAINTEXT_BYTES + GCM_TAG_BITS / 8);
    }

    /**
     * {@link #decrypting} of an artifact {@link #encryptDeflatedTo} wrote, inflated as it streams; the same rule holds
     * for its bytes.
     *
     * @throws IOException as {@link #decrypting} does, and at the end of the stream when the compressed content ends
     *                     before the ciphertext does or the ciphertext before it
     */
    public static @NonNull InputStream decryptingInflated(byte @NonNull [] magic, @NonNull InputStream encrypted,
                                                         @NonNull String source, @NonNull BackupKeys keys)
            throws IOException {
        return new Inflating(decrypting(magic, encrypted, source, keys));
    }

    /**
     * Reads an artifact's header and opens its cipher, for decryption.
     *
     * @throws IOException naming a wrong magic, a truncated header or a key this keyring does not hold
     */
    private static @NonNull GCMModeCipher opened(byte @NonNull [] magic, @NonNull InputStream in,
                                                 @NonNull BackupKeys keyring) throws IOException {
        byte[] found = in.readNBytes(magic.length);
        if (found.length != magic.length || !MessageDigest.isEqual(found, magic)) {
            throw new IOException("Backup artifact does not start with the "
                + new String(magic, StandardCharsets.US_ASCII) + " magic; not this kind of hohenheim backup"
                + " or truncated at byte zero");
        }
        byte[] lengthBytes = in.readNBytes(2);
        if (lengthBytes.length != 2) {
            throw new IOException("Backup artifact header is truncated");
        }
        int keyIdLength = ((lengthBytes[0] & 0xFF) << 8) | (lengthBytes[1] & 0xFF);
        byte[] keyIdBytes = in.readNBytes(keyIdLength);
        byte[] iv = in.readNBytes(IV_BYTES);
        if (keyIdBytes.length != keyIdLength || iv.length != IV_BYTES) {
            throw new IOException("Backup artifact header is truncated");
        }
        String keyId = new String(keyIdBytes, StandardCharsets.UTF_8);
        if (!keyring.containsKey(keyId)) {
            throw new IOException("Backup artifact was encrypted under key '" + keyId
                + "', which this controller's keyring does not contain; restore needs"
                + " the keyring the backup was written under");
        }
        return gcm(false, magic, keyring.keyById(keyId).getEncoded(), iv, keyIdBytes);
    }

    /** @return the refusal of an artifact whose ciphertext does not match its tag */
    private static @NonNull IOException tampered(@NonNull InvalidCipherTextException tampered) {
        return new IOException("Backup artifact fails authentication: the ciphertext"
            + " does not match its GCM tag. The backup is corrupt or tampered with"
            + " and is refused whole -- nothing was restored from it", tampered);
    }

    /** The plaintext side of a decryption read as a stream: {@link #decrypting}. */
    private static final class Decrypting extends BulkInputStream {

        private final @NonNull GCMModeCipher cipher;
        private final @NonNull InputStream in;
        private final @NonNull String source;
        private final long maxInputBytes;
        private final byte[] read = new byte[CHUNK_BYTES];
        private byte[] plain = new byte[0];
        private int position;
        private int limit;
        private long total;
        private boolean ended;

        Decrypting(@NonNull GCMModeCipher cipher, @NonNull InputStream in, @NonNull String source,
                   long maxInputBytes) {
            this.cipher = cipher;
            this.in = in;
            this.source = source;
            this.maxInputBytes = maxInputBytes;
        }

        @Override
        public int read(byte @NonNull [] bytes, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            while (this.position >= this.limit) {
                if (this.ended) {
                    return -1;
                }
                this.fill();
            }
            int count = Math.min(length, this.limit - this.position);
            System.arraycopy(this.plain, this.position, bytes, offset, count);
            this.position += count;
            return count;
        }

        /** Decrypts the next chunk, or verifies the tag at the end of the ciphertext. */
        private void fill() throws IOException {
            int count = this.in.read(this.read);
            this.position = 0;
            if (count < 0) {
                this.ended = true;
                this.plain = new byte[this.cipher.getOutputSize(0)];
                try {
                    this.limit = this.cipher.doFinal(this.plain, 0);
                } catch (InvalidCipherTextException failed) {
                    throw tampered(failed);
                }
                return;
            }
            this.total += count;
            if (this.total > this.maxInputBytes) {
                throw tooLarge(this.source, this.total, this.maxInputBytes);
            }
            int needed = this.cipher.getUpdateOutputSize(count);
            if (this.plain.length < needed) {
                this.plain = new byte[needed];
            }
            this.limit = this.cipher.processBytes(this.read, 0, count, this.plain, 0);
        }

        @Override
        public void close() throws IOException {
            this.in.close();
        }
    }

    /**
     * The inflated side of {@link #decryptingInflated}: its end is the compressed stream's, and only once the
     * ciphertext ended there too (its tag verified) with nothing between them.
     */
    private static final class Inflating extends BulkInputStream {

        private final @NonNull InputStream decrypted;
        private final @NonNull Inflater inflater = new Inflater();
        private final @NonNull InflaterInputStream inflating;
        private boolean ended;

        Inflating(@NonNull InputStream decrypted) {
            this.decrypted = decrypted;
            this.inflating = new InflaterInputStream(decrypted, this.inflater, CHUNK_BYTES);
        }

        @Override
        public int read(byte @NonNull [] bytes, int offset, int length) throws IOException {
            if (this.ended) {
                return -1;
            }
            int count;
            try {
                count = this.inflating.read(bytes, offset, length);
            } catch (EOFException cut) {
                throw new IOException("Backup artifact's compressed content is cut short before its end;"
                    + " it is refused whole", cut);
            }
            if (count < 0) {
                // The compressed stream ended: the ciphertext must end here too, which verifies its tag.
                if (this.inflater.getRemaining() > 0 || this.decrypted.read() >= 0) {
                    throw new IOException("Backup artifact holds data after its compressed content;"
                        + " it is refused whole");
                }
                this.ended = true;
            }
            return count;
        }

        @Override
        public void close() throws IOException {
            try {
                this.decrypted.close();
            } finally {
                this.inflater.end();
            }
        }
    }

    /** The one GCM construction of both directions: magic, then key id, as the additional data. */
    private static @NonNull GCMModeCipher gcm(boolean forEncryption, byte @NonNull [] magic, byte @NonNull [] key,
                                              byte @NonNull [] iv, byte @NonNull [] keyIdBytes) {
        GCMModeCipher cipher = GCMBlockCipher.newInstance(AESEngine.newInstance());
        cipher.init(forEncryption, new AEADParameters(new KeyParameter(key), GCM_TAG_BITS, iv));
        cipher.processAADBytes(magic, 0, magic.length);
        cipher.processAADBytes(keyIdBytes, 0, keyIdBytes.length);
        return cipher;
    }

    /**
     * Feeds all of {@code in} through {@code cipher} into {@code out}, a chunk at a time.
     *
     * @throws IOException naming {@code source} once more than {@code maxInputBytes} were read, before the chunk
     *                     that crosses the limit reaches the cipher
     */
    private static void stream(@NonNull GCMModeCipher cipher, @NonNull InputStream in, @NonNull OutputStream out,
                               @NonNull Path source, long maxInputBytes) throws IOException {
        pump(in, new CipherSink(cipher, out, source.toString(), maxInputBytes));
    }

    /** Copies all of {@code in} into {@code out}, a chunk at a time. */
    private static void pump(@NonNull InputStream in, @NonNull OutputStream out) throws IOException {
        byte[] buffer = new byte[CHUNK_BYTES];
        int read;
        while ((read = in.read(buffer)) >= 0) {
            out.write(buffer, 0, read);
        }
    }

    /**
     * The plaintext side of the cipher: what is written goes through it into {@code out}, refused once more than its
     * limit was written; closing it finishes nothing, so a writer that closes its own stream (a zip) leaves the tag
     * to the encryption.
     */
    private static final class CipherSink extends OutputStream {

        private final @NonNull GCMModeCipher cipher;
        private final @NonNull OutputStream out;
        private final @NonNull String source;
        private final long maxInputBytes;
        private byte[] chunk;
        private long total;

        CipherSink(@NonNull GCMModeCipher cipher, @NonNull OutputStream out, @NonNull String source,
                   long maxInputBytes) {
            this.cipher = cipher;
            this.out = out;
            this.source = source;
            this.maxInputBytes = maxInputBytes;
            this.chunk = new byte[cipher.getUpdateOutputSize(CHUNK_BYTES)];
        }

        @Override
        public void write(int value) throws IOException {
            this.write(new byte[] {(byte) value}, 0, 1);
        }

        @Override
        public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
            this.total += length;
            if (this.total > this.maxInputBytes) {
                throw tooLarge(this.source, this.total, this.maxInputBytes);
            }
            int needed = this.cipher.getUpdateOutputSize(length);
            if (this.chunk.length < needed) {
                this.chunk = new byte[needed];
            }
            int produced = this.cipher.processBytes(bytes, offset, length, this.chunk, 0);
            this.out.write(this.chunk, 0, produced);
        }

        @Override
        public void flush() throws IOException {
            this.out.flush();
        }

        @Override
        public void close() {
            // The encryption writes the tag and closes the file.
        }
    }

    /** A writer's view of a stream it may close without ending it: the compression is finished by its owner. */
    private static final class KeptOpen extends OutputStream {

        private final @NonNull OutputStream out;

        KeptOpen(@NonNull OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int value) throws IOException {
            this.out.write(value);
        }

        @Override
        public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
            this.out.write(bytes, offset, length);
        }

        @Override
        public void flush() throws IOException {
            this.out.flush();
        }

        @Override
        public void close() throws IOException {
            this.out.flush();
        }
    }

    /** Writes what the cipher still holds: the tag when encrypting, the last plaintext once the tag held. */
    private static void finish(@NonNull GCMModeCipher cipher, @NonNull OutputStream out)
            throws IOException, InvalidCipherTextException {
        byte[] tail = new byte[cipher.getOutputSize(0)];
        int produced = cipher.doFinal(tail, 0);
        out.write(tail, 0, produced);
    }

    private static @NonNull IOException tooLarge(@NonNull String source, long bytes, long limit) {
        return new IOException("Backup input " + source + " is at least " + bytes + " bytes, over the " + limit
            + "-byte limit of one AES-GCM key and IV (" + MAX_PLAINTEXT_BYTES
            + " bytes of plaintext, plus the tag in an artifact); refused, and nothing of it is kept");
    }
}
