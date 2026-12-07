package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.zenit.server.io.DurableFiles;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * What a managed database's dump becomes on its disk: the engine's own dump as it came ({@link #PLAIN}, a download
 * the operator takes away), or compressed and encrypted in the same pass ({@link #sealed}: a backup a storage keeps, a
 * move's dump, a carried database's), which only a restore's {@link DumpSource.Sealed} reads again.
 *
 * AIDEV-NOTE: {@link #writeFile} is THE file write of every dump: the engine's bytes go through the form, then the cap
 * and the disk's reserve, which therefore judge the bytes that land (compressed, for a sealed dump), never the engine's;
 * a refusal or failure anywhere leaves no file, the staged one being deleted uncommitted.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public sealed interface DumpForm {

    /** The engine's dump as it came. */
    @NonNull DumpForm PLAIN = new Plain();

    /** @return the compressed, encrypted form under {@code keys} ({@link DatabaseBackups#MAGIC_DEFLATED}) */
    static @NonNull DumpForm sealed(@NonNull BackupKeys keys) {
        return new Sealed(keys);
    }

    /** @return what the form adds after the engine's dump extension in a file's name */
    @NonNull String suffix();

    /** Writes {@code dump}'s bytes into {@code file} in this form; {@code file} stays open. */
    void encode(@NonNull OutputStream file, @NonNull String handle, BackupCipher.@NonNull Plaintext dump)
        throws IOException;

    /**
     * Writes one dump into {@code target}, staged beside it and committed durably only once whole.
     *
     * @param handle what is dumped, named by a refusal
     * @param bound  what bounds the bytes written besides the disk's room
     * @throws DumpOverCap when the written bytes pass the bound, or the disk runs short of its reserve; no file stays
     */
    default void writeFile(@NonNull Path target, @NonNull String handle, ManagedDatabase.@NonNull DumpBound bound,
                           BackupCipher.@NonNull Plaintext dump) throws IOException {
        try (AtomicFiles.Staged staged = AtomicFiles.stage(target)) {
            Path partial = staged.path();
            try (OutputStream file = Files.newOutputStream(partial);
                 OutputStream room = ReservedDiskOutput.onDiskOf(file, partial, handle,
                     DatabaseBackups.DUMP_FREE_RESERVE_BYTES);
                 OutputStream capped = new Capped(room, handle, bound.bytes())) {
                this.encode(capped, handle, dump);
            }
            DurableFiles.forceFile(partial);
            staged.commit();
            DurableFiles.forceDirectory(target.getParent());
        }
    }

    /** {@link #PLAIN}. */
    record Plain() implements DumpForm {

        @Override
        public @NonNull String suffix() {
            return "";
        }

        @Override
        public void encode(@NonNull OutputStream file, @NonNull String handle, BackupCipher.@NonNull Plaintext dump)
                throws IOException {
            dump.writeTo(file);
        }
    }

    /** {@link #sealed}. */
    record Sealed(@NonNull BackupKeys keys) implements DumpForm {

        @Override
        public @NonNull String suffix() {
            return DatabaseBackups.ENCRYPTED_SUFFIX;
        }

        @Override
        public void encode(@NonNull OutputStream file, @NonNull String handle, BackupCipher.@NonNull Plaintext dump)
                throws IOException {
            BackupCipher.encryptDeflatedTo(DatabaseBackups.MAGIC_DEFLATED, file, "the dump of " + handle,
                this.keys, dump);
        }
    }

    /** The bound on the bytes written, refused at the byte that passes it. */
    final class Capped extends FilterOutputStream {

        private final @NonNull String handle;
        private final long cap;
        private long written;

        Capped(@NonNull OutputStream out, @NonNull String handle, long cap) {
            super(out);
            this.handle = handle;
            this.cap = cap;
        }

        @Override
        public void write(int b) throws IOException {
            this.counted(1);
            this.out.write(b);
        }

        @Override
        public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
            this.counted(length);
            this.out.write(bytes, offset, length);
        }

        private void counted(int length) throws IOException {
            this.written += length;
            if (this.written > this.cap) {
                throw DumpOverCap.cutOff(this.handle, this.cap, null);
            }
        }
    }
}
