package be.elevenways.hohenheim.server.util;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Reads a stream as it is handed over (a response body, an archive's one file) and returns what it found; it must not
 * keep the stream past its return, and need not read it to its end.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@FunctionalInterface
public interface StreamRead<T> {

    T read(@NonNull InputStream in) throws IOException;

    /** A read that hands its stream to a {@link StreamRead} once it proved the stream is the one wanted. */
    @FunctionalInterface
    interface Source {

        long read(@NonNull StreamRead<Long> reading) throws IOException;
    }

    /**
     * Streams what {@code source} hands over into {@code outFile}, which is only opened once the stream is handed
     * over and is removed again on any later failure; a refusal before that leaves whatever was there.
     *
     * @return the file's size in bytes
     */
    static long intoFile(@NonNull Path outFile, @NonNull Source source) throws IOException {
        boolean[] opened = {false};
        try {
            return source.read(body -> {
                opened[0] = true;
                try (OutputStream out = Files.newOutputStream(outFile, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS)) {
                    return body.transferTo(out);
                }
            });
        } catch (IOException | RuntimeException failure) {
            if (opened[0]) {
                Files.deleteIfExists(outFile);
            }
            throw failure;
        }
    }
}
