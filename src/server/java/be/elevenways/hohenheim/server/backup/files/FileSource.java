package be.elevenways.hohenheim.server.backup.files;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;

/**
 * The files a {@link FileSets} backup reads: a static address's own files, whatever storage they stand in, or a folder
 * of an app on its server.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public interface FileSource {

    /**
     * One file as a listing finds it, or a folder whose owner and mode its restore needs.
     *
     * @param path   its path below the folder, {@code /} between the segments and none before the first; a folder's
     *               ends in one, and the folder that is read itself is {@code ./}
     * @param access who owns it and its mode, {@code uid:gid:mode} (the mode octal); null where a storage keeps none
     */
    record Found(@NonNull String path, long size, @NonNull Instant modified, @Nullable String access) {

        public Found(@NonNull String path, long size, @NonNull Instant modified) {
            this(path, size, modified, null);
        }

        /** @return whether it is a folder, which holds no bytes of its own */
        public boolean folder() {
            return this.path.endsWith("/");
        }
    }

    /** The bytes of one file, asked again when a storage must be sent them anew. */
    @FunctionalInterface
    interface Bytes {

        /** @return the file's bytes from their start, null when no file is there any more; the caller closes it */
        @Nullable InputStream open() throws IOException;
    }

    /** Takes the files of {@link #read}, one after the other. */
    @FunctionalInterface
    interface Taker {

        void take(@NonNull Found file, @NonNull Bytes bytes) throws IOException;
    }

    /**
     * @return every file there now
     * @throws IOException when the folder could not be read whole: never a part of it
     */
    @NonNull List<Found> list() throws IOException;

    /** @return the file's bytes, null when no file is there any more */
    @Nullable InputStream open(@NonNull String path) throws IOException;

    /**
     * Hands the files wanted to the taker, in an order of its own; one that went meanwhile may be left out.
     *
     * @param wanted files of the last {@link #list}, none of them a folder
     */
    default void read(@NonNull List<Found> wanted, @NonNull Taker taker) throws IOException {
        for (Found file : wanted) {
            taker.take(file, () -> this.open(file.path()));
        }
    }

    /** @return whether a file can be read twice at the price of reading it, so its digest may be asked before it is sent */
    default boolean rereads() {
        return true;
    }
}
