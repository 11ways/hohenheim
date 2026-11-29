package be.elevenways.hohenheim.server.util;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;

/**
 * A tree of files read entry by entry, whatever holds it: an archive being unpacked, a folder being packed.
 *
 * AIDEV-NOTE: the reader never decides what is safe; the archive service judges every entry (its path, its link, its
 * kind, the bytes it holds) before a driver writes one, so a driver writes what it is given and nothing else.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ArchiveTree {

    private ArchiveTree() {
    }

    /**
     * One entry of a tree.
     *
     * @param path       relative, {@code /} between its names, never empty, never with a {@code .} or {@code ..} part
     *                   once the service judged it
     * @param kind       what the entry is; a HARDLINK or OTHER entry never reaches a driver
     * @param size       a file's bytes, 0 for anything else
     * @param mode       the permission bits (low 12 bits as the archive states them)
     * @param modified   epoch seconds, 0 when the archive names none
     * @param linkTarget a link's target as stored, empty for anything else
     */
    public record Entry(@NonNull String path, Tar.@NonNull Kind kind, long size, int mode, long modified,
                        @NonNull String linkTarget) {
    }

    /** A tree read entry by entry; the body of a FILE entry is read before the next entry is asked. */
    public interface Reader extends Closeable {

        /** @return the next entry, null at the end */
        @Nullable Entry next() throws IOException;

        /** @return the current FILE entry's bytes */
        @NonNull InputStream body();
    }

    /** @return the entries of a tar stream, the stream closed with the reader */
    public static @NonNull Reader ofTar(@NonNull InputStream tar) {
        Tar.Reader reader = new Tar.Reader(tar);
        return new Reader() {
            @Override
            public @Nullable Entry next() throws IOException {
                Tar.Entry entry = reader.next();
                return entry == null ? null : new Entry(entry.name(), entry.kind(),
                    entry.kind() == Tar.Kind.FILE ? entry.size() : 0, entry.mode(), entry.modified(),
                    entry.linkName());
            }

            @Override
            public @NonNull InputStream body() {
                return reader.body();
            }

            @Override
            public void close() throws IOException {
                tar.close();
            }
        };
    }
}
