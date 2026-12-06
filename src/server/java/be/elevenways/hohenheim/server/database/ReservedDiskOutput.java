package be.elevenways.hohenheim.server.database;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.LongSupplier;

/**
 * A dump's file write that stops before its disk drops under the reserve kept free
 * ({@link DatabaseBackups#DUMP_FREE_RESERVE_BYTES}): the free space is read again every {@link #CHECK_EVERY_BYTES}.
 *
 * AIDEV-NOTE: the size check before a dump can only estimate from the previous dump, and a database that grew since
 * would still fill the disk the engines live on; this is the exact half. A refusal before the first byte says nothing
 * was written; one after it says the partial file was deleted, which its caller does (a staged file never committed),
 * as it does for an over-cap dump. Both name the folder whose disk was measured.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ReservedDiskOutput extends FilterOutputStream {

    /** How many bytes may be written between two reads of the disk's free space. */
    public static final long CHECK_EVERY_BYTES = 64L * 1024 * 1024;

    private final @NonNull LongSupplier freeBytes;
    private final @NonNull String name;
    private final @NonNull String folder;
    private final long reserve;
    private long sinceCheck;
    private boolean written;

    /**
     * @param freeBytes what the disk has free right now, read before the first byte and every
     *                  {@link #CHECK_EVERY_BYTES} after
     * @param name      what is dumped, for the refusal
     * @param folder    the folder written in, whose disk the refusal names
     * @param reserve   the bytes that must stay free
     * @throws DumpOverCap when the disk has no room even for the first chunk
     */
    public ReservedDiskOutput(@NonNull OutputStream out, @NonNull LongSupplier freeBytes, @NonNull String name,
                              @NonNull String folder, long reserve) throws IOException {
        super(out);
        this.freeBytes = freeBytes;
        this.name = name;
        this.folder = folder;
        this.reserve = reserve;
        requireRoom(CHECK_EVERY_BYTES);
    }

    /** A write to {@code file}, watching the disk it lives on. */
    static @NonNull ReservedDiskOutput onDiskOf(@NonNull OutputStream out, @NonNull Path file, @NonNull String name,
                                                long reserve) throws IOException {
        Path folder = file.toAbsolutePath().getParent();
        FileStore disk = Files.getFileStore(folder);
        return new ReservedDiskOutput(out, () -> {
            try {
                return disk.getUsableSpace();
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }, name, folder.toString(), reserve);
    }

    @Override
    public void write(int b) throws IOException {
        counted(1);
        this.out.write(b);
    }

    @Override
    public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
        counted(length);
        this.out.write(bytes, offset, length);
    }

    /**
     * Judges a write that would pass the bytes the last read of the free space covered before it lands.
     *
     * AIDEV-NOTE: a read covers the reserve and the next {@link #CHECK_EVERY_BYTES}; a write larger than that is judged
     * on its own length, so no single write lands past the reserve, and the bytes it leaves of the window carry over.
     */
    private void counted(int length) throws IOException {
        if (this.sinceCheck + length > CHECK_EVERY_BYTES) {
            requireRoom(Math.max(length, CHECK_EVERY_BYTES));
            this.sinceCheck = 0;
        }
        this.sinceCheck += length;
        this.written = true;
    }

    /** Room for the reserve and the next {@code bytes}, so the disk never drops under the reserve between two reads. */
    private void requireRoom(long bytes) throws IOException {
        long free = this.freeBytes.getAsLong();
        long needed = this.reserve + bytes;
        if (free < needed) {
            throw this.written ? DumpOverCap.ranShort(this.name, this.folder, free, needed)
                : DumpOverCap.noRoom(this.name, this.folder, free, needed);
        }
    }
}
