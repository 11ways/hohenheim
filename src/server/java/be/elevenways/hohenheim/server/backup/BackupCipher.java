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
 * database over 2 GiB from 2026-11-08 on. BouncyCastle releases output as it goes and checks the tag at the end. The
 * format is standard AES-256-GCM with a 128-bit tag, byte-identical to what the JDK cipher wrote, so every artifact
 * written before still opens.
 *
 * AIDEV-NOTE: one key and IV cover at most {@link #MAX_PLAINTEXT_BYTES} (about 64 GiB). A plaintext past it goes on in
 * CONTINUATION messages ({@link Segments}): the first message ends there with its tag, then each next message of at
 * most {@link Segments#next} bytes is sealed whole under an IV of its own (the artifact's, its index folded in) with
 * its index and whether it is the last one as additional data, so a reordered, dropped or cut message fails
 * authentication. An artifact under the bound is the one GCM message it always was; one of exactly the bound ends in
 * an empty last continuation, so an artifact cut after a whole first message is refused (an earlier one of exactly
 * the bound, never seen, would be refused too). Until 2026-12-18 a larger plaintext was refused once it passed the
 * bound: Gobelijn's 85.7 GB Jellyfin folder failed after 35 minutes and 68.7 GB.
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
     * blocks BouncyCastle's GCM counts down before it refuses with "Attempt to process too many blocks": the first
     * message of every artifact.
     */
    public static final long MAX_PLAINTEXT_BYTES = ((1L << 32) - 2) * 16;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int GCM_TAG_BITS = 128;
    private static final int IV_BYTES = 12;
    private static final int CHUNK_BYTES = 64 * 1024;
    private static final int TAG_BYTES = GCM_TAG_BITS / 8;

    /**
     * Where an artifact's plaintext is cut into GCM messages: the first under the artifact's own IV, each continuation
     * sealed whole.
     *
     * @param first the plaintext bytes of the first message, at most {@link #MAX_PLAINTEXT_BYTES}
     * @param next  the plaintext bytes of each continuation message, held in memory while it is sealed or opened
     */
    public record Segments(long first, int next) {

        /** The cut of every artifact this server writes and reads. */
        public static final Segments STANDARD = new Segments(MAX_PLAINTEXT_BYTES, 16 * CHUNK_BYTES);

        public Segments {
            if (first < 1 || first > MAX_PLAINTEXT_BYTES || next < 1) {
                throw new IllegalArgumentException("A first message of 1 to " + MAX_PLAINTEXT_BYTES
                    + " bytes and continuations of at least 1 byte, not " + first + " and " + next);
            }
        }
    }

    private BackupCipher() {
    }

    /** The refusal of an artifact sealed under a key the keys given do not hold; nothing of it was read but that. */
    public static final class NoKey extends IOException {

        private NoKey(@NonNull String keyId) {
            super("Backup artifact was encrypted under key '" + keyId
                + "', which this controller's keyring does not contain; restore needs"
                + " the keyring the backup was written under");
        }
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
     * @throws IOException what the writing threw; {@code outFile} is removed whenever the encryption does not finish
     */
    public static void encryptWriting(byte @NonNull [] magic, @NonNull Path outFile, @NonNull EncryptionKeyring keyring,
                                      @NonNull Plaintext plaintext) throws IOException {
        encryptStream(magic, outFile, BackupKeys.of(keyring), Segments.STANDARD, plaintext);
    }

    /** {@link #encryptWriting(byte[], Path, EncryptionKeyring, Plaintext)} under {@code keys}. */
    public static void encryptWriting(byte @NonNull [] magic, @NonNull Path outFile, @NonNull BackupKeys keys,
                                      @NonNull Plaintext plaintext) throws IOException {
        encryptStream(magic, outFile, keys, Segments.STANDARD, plaintext);
    }

    /**
     * {@link #encryptWriting(byte[], Path, BackupKeys, Plaintext)} cut at {@code segments}: an artifact past the first
     * message's bound proven at a size that costs no 64 GiB.
     */
    public static void encryptWriting(byte @NonNull [] magic, @NonNull Path outFile, @NonNull BackupKeys keys,
                                      @NonNull Segments segments, @NonNull Plaintext plaintext) throws IOException {
        encryptStream(magic, outFile, keys, segments, plaintext);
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
         * @throws IOException what the writing threw
         */
        public void measure(@NonNull OutputStream out, @NonNull Plaintext plaintext) throws IOException {
            writeEncrypted(this.magic, out, this.keys, this.iv, Segments.STANDARD, plaintext);
        }

        /**
         * Writes the artifact of {@code plaintext} onto {@code out}, which leaves this server and stays open; the one
         * write that may, even when it fails part way.
         *
         * @param source what the plaintext is, named when a second write is refused
         * @throws IllegalStateException when this encryption already left once
         * @throws IOException           what the writing threw
         */
        public void leave(@NonNull OutputStream out, @NonNull String source, @NonNull Plaintext plaintext)
                throws IOException {
            if (!this.left.compareAndSet(false, true)) {
                throw new IllegalStateException("The encryption of " + source + " already left once: a second"
                    + " ciphertext under its key and IV would break GCM");
            }
            writeEncrypted(this.magic, out, this.keys, this.iv, Segments.STANDARD, plaintext);
        }
    }

    /** @return an encryption under {@code keys} that writes the same artifact of the same plaintext each time */
    public static @NonNull Repeatable repeatable(byte @NonNull [] magic, @NonNull BackupKeys keys) {
        return new Repeatable(magic, keys);
    }

    /**
     * The compressed and encrypted artifact of a plaintext written straight into it, onto an open stream: the header,
     * the zlib stream of everything {@code plaintext} writes through the cipher in its messages, each ending in its
     * tag; {@code out} stays open.
     *
     * @throws IOException what the writing threw; what reached {@code out} is then no artifact, and the caller
     *                     discards it
     */
    public static void encryptDeflatedTo(byte @NonNull [] magic, @NonNull OutputStream out,
                                         @NonNull BackupKeys keys, @NonNull Plaintext plaintext)
            throws IOException {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try {
            writeEncrypted(magic, out, keys, freshIv(), Segments.STANDARD, sink -> {
                DeflaterOutputStream deflating = new DeflaterOutputStream(sink, deflater, CHUNK_BYTES);
                plaintext.writeTo(new KeptOpen(deflating));
                deflating.finish();
            });
        } finally {
            deflater.end();
        }
    }

    /**
     * {@link #encryptWriting(byte[], Path, BackupKeys, Plaintext)} onto an open stream instead of a file: {@code out}
     * stays open.
     *
     * @throws IOException what the writing threw; what reached {@code out} is then no artifact, and the caller
     *                     discards it
     */
    public static void encryptTo(byte @NonNull [] magic, @NonNull OutputStream out, @NonNull BackupKeys keys,
                                 @NonNull Plaintext plaintext) throws IOException {
        writeEncrypted(magic, out, keys, freshIv(), Segments.STANDARD, plaintext);
    }

    /** The one encryption of every form: the header, then everything the plaintext writes through the cipher. */
    private static void encryptStream(byte @NonNull [] magic, @NonNull Path outFile,
                                      @NonNull BackupKeys keyring, @NonNull Segments segments,
                                      @NonNull Plaintext plaintext) throws IOException {
        OutputStream out = Files.newOutputStream(outFile,
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        // Removed only once this call has opened it: an outFile it never reached stays as it was.
        boolean written = false;
        try {
            try (out) {
                writeEncrypted(magic, out, keyring, freshIv(), segments, plaintext);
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

    /** The header, then everything the plaintext writes through the cipher in its messages, onto an open stream. */
    private static void writeEncrypted(byte @NonNull [] magic, @NonNull OutputStream out,
                                       @NonNull BackupKeys keyring, byte @NonNull [] iv, @NonNull Segments segments,
                                       @NonNull Plaintext plaintext) throws IOException {
        byte[] keyIdBytes = keyring.activeKeyId().getBytes(StandardCharsets.UTF_8);
        Header header = new Header(magic.clone(), keyIdBytes, keyring.activeKey().getEncoded(), iv);
        out.write(magic);
        out.write((keyIdBytes.length >> 8) & 0xFF);
        out.write(keyIdBytes.length & 0xFF);
        out.write(keyIdBytes);
        out.write(iv);
        Sealing sealing = new Sealing(header, out, segments);
        plaintext.writeTo(sealing);
        sealing.end();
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
     * Decrypt {@code encrypted} into {@code plainOut}, verifying the GCM tag of every message.
     *
     * @throws IOException naming the corruption (wrong magic, truncated header, unknown key, failed tag, a message
     *                     missing); the plaintext file is removed before it is thrown
     */
    public static void decrypt(byte @NonNull [] magic, @NonNull Path encrypted, @NonNull Path plainOut,
                               @NonNull EncryptionKeyring keyring) throws IOException {
        decrypt(magic, encrypted, plainOut, BackupKeys.of(keyring));
    }

    /** {@link #decrypt(byte[], Path, Path, EncryptionKeyring)} under {@code keys}. */
    public static void decrypt(byte @NonNull [] magic, @NonNull Path encrypted, @NonNull Path plainOut,
                               @NonNull BackupKeys keys) throws IOException {
        boolean verified = false;
        try (InputStream in = Files.newInputStream(encrypted);
             InputStream plain = new Decrypting(opened(magic, in, keys), in, encrypted.toString(), Segments.STANDARD);
             OutputStream out = Files.newOutputStream(plainOut,
                 StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            plain.transferTo(out);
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
     * AIDEV-NOTE: the first message's tag is verified at its end, each continuation's before its bytes are released;
     * a reader that stops before the end has verified nothing, so a check drains it. The first message's bytes are
     * released BEFORE its tag is verified, so nothing may act on them until one whole read verified the artifact.
     *
     * @param source what the artifact is, named when it is cut short
     * @throws IOException naming the corruption of the header now, and of a tag or a missing message as the stream
     *                     reaches it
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
        return decrypting(magic, encrypted, source, keys, Segments.STANDARD);
    }

    /**
     * {@link #decrypting(byte[], InputStream, String, BackupKeys)} of an artifact cut at {@code segments}, as
     * {@link #encryptWriting(byte[], Path, BackupKeys, Segments, Plaintext)} wrote it.
     */
    public static @NonNull InputStream decrypting(byte @NonNull [] magic, @NonNull InputStream encrypted,
                                                 @NonNull String source, @NonNull BackupKeys keys,
                                                 @NonNull Segments segments) throws IOException {
        Header header;
        try {
            header = opened(magic, encrypted, keys);
        } catch (IOException | RuntimeException unopened) {
            // Its caller gets no stream to close, so the storage's own would stay open.
            encrypted.close();
            throw unopened;
        }
        return new Decrypting(header, encrypted, source, segments);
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
     * Reads an artifact's header, for decryption.
     *
     * @throws NoKey       for a key this keyring does not hold
     * @throws IOException naming a wrong magic or a truncated header
     */
    private static @NonNull Header opened(byte @NonNull [] magic, @NonNull InputStream in,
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
            throw new NoKey(keyId);
        }
        return new Header(magic.clone(), keyIdBytes, keyring.keyById(keyId).getEncoded(), iv);
    }

    /** @return the refusal of an artifact whose ciphertext does not match its tag */
    private static @NonNull IOException tampered(@NonNull InvalidCipherTextException tampered) {
        return new IOException("Backup artifact fails authentication: the ciphertext"
            + " does not match its GCM tag. The backup is corrupt or tampered with"
            + " and is refused whole -- nothing was restored from it", tampered);
    }

    /** What every message of one artifact is sealed under: its magic and key id as additional data, its key and IV. */
    private record Header(byte @NonNull [] magic, byte @NonNull [] keyId, byte @NonNull [] key,
                          byte @NonNull [] iv) {

        /** @return the cipher of the first message, the artifact's own IV under its magic and key id */
        @NonNull GCMModeCipher first(boolean forEncryption) {
            return gcm(forEncryption, this.key, this.iv, this.magic, this.keyId);
        }

        /**
         * @return the cipher of continuation {@code index} (1 for the first after the first message): the IV with the
         *         index folded into its first eight bytes, the index and {@code last} added to the additional data
         */
        @NonNull GCMModeCipher continuation(boolean forEncryption, long index, boolean last) {
            byte[] ivOf = this.iv.clone();
            byte[] position = new byte[9];
            for (int i = 0; i < 8; i++) {
                byte indexByte = (byte) (index >>> (56 - 8 * i));
                ivOf[i] ^= indexByte;
                position[i] = indexByte;
            }
            position[8] = (byte) (last ? 1 : 0);
            return gcm(forEncryption, this.key, ivOf, this.magic, this.keyId, position);
        }
    }

    /**
     * The plaintext side of a decryption read as a stream: {@link #decrypting}. The first message streams as it is
     * read; each continuation is read whole and verified before any of it is released.
     */
    private static final class Decrypting extends BulkInputStream {

        private final @NonNull Header header;
        private final @NonNull GCMModeCipher cipher;
        private final @NonNull InputStream in;
        private final @NonNull String source;
        private final @NonNull Segments segments;
        private final byte[] read = new byte[CHUNK_BYTES];
        private byte[] window = new byte[0];
        private byte[] plain = new byte[0];
        private int position;
        private int limit;
        private long firstRead;
        private long index;
        private int peeked = -1;
        private boolean ended;

        Decrypting(@NonNull Header header, @NonNull InputStream in, @NonNull String source,
                   @NonNull Segments segments) {
            this.header = header;
            this.cipher = header.first(false);
            this.in = in;
            this.source = source;
            this.segments = segments;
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

        /** Decrypts the next chunk of the first message, verifies its tag at its end, or opens the next continuation. */
        private void fill() throws IOException {
            this.position = 0;
            if (this.index > 0) {
                this.continuation();
                return;
            }
            long left = this.segments.first() + TAG_BYTES - this.firstRead;
            int count = left == 0 ? -1 : this.in.read(this.read, 0, (int) Math.min(this.read.length, left));
            if (count < 0) {
                // The first message ends at the end of the artifact, or at its whole length: a continuation follows.
                this.ended = left > 0;
                this.index = left > 0 ? 0 : 1;
                this.plain = new byte[this.cipher.getOutputSize(0)];
                try {
                    this.limit = this.cipher.doFinal(this.plain, 0);
                } catch (InvalidCipherTextException failed) {
                    throw tampered(failed);
                }
                return;
            }
            this.firstRead += count;
            int needed = this.cipher.getUpdateOutputSize(count);
            if (this.plain.length < needed) {
                this.plain = new byte[needed];
            }
            this.limit = this.cipher.processBytes(this.read, 0, count, this.plain, 0);
        }

        /**
         * Reads continuation {@link #index} whole and opens it: the last one when the artifact ends within or right
         * after it.
         *
         * @throws IOException naming an artifact cut after a message whose next is missing, or a failed tag
         */
        private void continuation() throws IOException {
            if (this.window.length == 0) {
                this.window = new byte[this.segments.next() + TAG_BYTES];
            }
            int filled = 0;
            if (this.peeked >= 0) {
                this.window[filled++] = (byte) this.peeked;
                this.peeked = -1;
            }
            filled += this.in.readNBytes(this.window, filled, this.window.length - filled);
            if (filled == 0) {
                throw new IOException("Backup artifact " + this.source + " ends after message " + (this.index - 1)
                    + " where its next one must follow; it is cut short and refused whole -- nothing was restored"
                    + " from it");
            }
            boolean last = filled < this.window.length || (this.peeked = this.in.read()) < 0;
            GCMModeCipher opening = this.header.continuation(false, this.index, last);
            int needed = opening.getOutputSize(filled);
            if (this.plain.length < needed) {
                this.plain = new byte[needed];
            }
            try {
                int produced = opening.processBytes(this.window, 0, filled, this.plain, 0);
                this.limit = produced + opening.doFinal(this.plain, produced);
            } catch (InvalidCipherTextException failed) {
                throw tampered(failed);
            }
            this.index++;
            this.ended = last;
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

    /** The one GCM construction of every message: {@code additional}, in order, as the additional data. */
    private static @NonNull GCMModeCipher gcm(boolean forEncryption, byte @NonNull [] key, byte @NonNull [] iv,
                                              byte @NonNull [] @NonNull ... additional) {
        GCMModeCipher cipher = GCMBlockCipher.newInstance(AESEngine.newInstance());
        cipher.init(forEncryption, new AEADParameters(new KeyParameter(key), GCM_TAG_BITS, iv));
        for (byte[] data : additional) {
            cipher.processAADBytes(data, 0, data.length);
        }
        return cipher;
    }

    /**
     * The plaintext side of the encryption: the first message streams through its cipher into {@code out} up to
     * {@link Segments#first}, each continuation is gathered and sealed once the next byte proves it is not the last
     * ({@link #end} seals the last); closing it finishes nothing, so a writer that closes its own stream (a zip)
     * leaves the tag to the encryption.
     */
    private static final class Sealing extends OutputStream {

        private final @NonNull Header header;
        private final @NonNull GCMModeCipher cipher;
        private final @NonNull OutputStream out;
        private final @NonNull Segments segments;
        private byte[] chunk;
        private byte[] gathered = new byte[0];
        private int filled;
        private long firstWritten;
        private long index;

        Sealing(@NonNull Header header, @NonNull OutputStream out, @NonNull Segments segments) {
            this.header = header;
            this.cipher = header.first(true);
            this.out = out;
            this.segments = segments;
            this.chunk = new byte[this.cipher.getUpdateOutputSize(CHUNK_BYTES)];
        }

        @Override
        public void write(int value) throws IOException {
            this.write(new byte[] {(byte) value}, 0, 1);
        }

        @Override
        public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
            while (length > 0) {
                int count;
                if (this.index == 0) {
                    long room = this.segments.first() - this.firstWritten;
                    if (room == 0) {
                        this.endFirst();
                        continue;
                    }
                    count = (int) Math.min(length, room);
                    int needed = this.cipher.getUpdateOutputSize(count);
                    if (this.chunk.length < needed) {
                        this.chunk = new byte[needed];
                    }
                    this.out.write(this.chunk, 0, this.cipher.processBytes(bytes, offset, count, this.chunk, 0));
                    this.firstWritten += count;
                } else {
                    if (this.filled == this.gathered.length) {
                        this.seal(false);
                    }
                    count = Math.min(length, this.gathered.length - this.filled);
                    System.arraycopy(bytes, offset, this.gathered, this.filled, count);
                    this.filled += count;
                }
                offset += count;
                length -= count;
            }
        }

        /** Writes the first message's tag: what is written next goes into continuations. */
        private void endFirst() throws IOException {
            finishWriting(this.cipher, this.out);
            this.gathered = new byte[this.segments.next()];
            this.index = 1;
        }

        /** Seals what is gathered as continuation {@link #index}. */
        private void seal(boolean last) throws IOException {
            GCMModeCipher sealing = this.header.continuation(true, this.index, last);
            byte[] sealed = new byte[sealing.getOutputSize(this.filled)];
            int produced = sealing.processBytes(this.gathered, 0, this.filled, sealed, 0);
            try {
                produced += sealing.doFinal(sealed, produced);
            } catch (InvalidCipherTextException impossible) {
                throw new IOException("Backup encryption failed", impossible);
            }
            this.out.write(sealed, 0, produced);
            this.filled = 0;
            this.index++;
        }

        /**
         * Ends the artifact: the first message's tag when it holds all of the plaintext, else the last continuation,
         * which follows a whole first message even when nothing is left for it.
         */
        void end() throws IOException {
            if (this.index == 0 && this.firstWritten < this.segments.first()) {
                finishWriting(this.cipher, this.out);
                return;
            }
            if (this.index == 0) {
                this.endFirst();
            }
            this.seal(true);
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

    /** Writes what an encrypting cipher still holds: its tag. */
    private static void finishWriting(@NonNull GCMModeCipher cipher, @NonNull OutputStream out) throws IOException {
        byte[] tail = new byte[cipher.getOutputSize(0)];
        try {
            out.write(tail, 0, cipher.doFinal(tail, 0));
        } catch (InvalidCipherTextException impossible) {
            throw new IOException("Backup encryption failed", impossible);
        }
    }
}
