package be.elevenways.hohenheim.server.util;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Counts the bytes written through it into a stream it does not own.
 *
 * AIDEV-NOTE: close flushes and leaves the stream it wraps open: a payload written into one entry of an archive must
 * never close the archive behind it.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class CountingOutputStream extends FilterOutputStream {

    private long count;

    public CountingOutputStream(@NonNull OutputStream out) {
        super(out);
    }

    @Override
    public void write(int b) throws IOException {
        this.out.write(b);
        this.count++;
    }

    @Override
    public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
        this.out.write(bytes, offset, length);
        this.count += length;
    }

    @Override
    public void close() throws IOException {
        this.out.flush();
    }

    /** @return the bytes written through it so far */
    public long count() {
        return this.count;
    }
}
