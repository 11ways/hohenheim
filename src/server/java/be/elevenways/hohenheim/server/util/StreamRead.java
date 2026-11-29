package be.elevenways.hohenheim.server.util;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.InputStream;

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
}
