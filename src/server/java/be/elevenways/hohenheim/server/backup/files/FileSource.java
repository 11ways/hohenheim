package be.elevenways.hohenheim.server.backup.files;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;

/**
 * The files a {@link FileSets} backup reads: a static address's own files, whatever storage they stand in.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public interface FileSource {

    /**
     * One file as a listing finds it.
     *
     * @param path its path below the folder, {@code /} between the segments and none before the first
     */
    record Found(@NonNull String path, long size, @NonNull Instant modified) {
    }

    /**
     * @return every file there now
     * @throws IOException when the folder could not be read whole: never a part of it
     */
    @NonNull List<Found> list() throws IOException;

    /** @return the file's bytes, null when no file is there any more */
    @Nullable InputStream open(@NonNull String path) throws IOException;
}
