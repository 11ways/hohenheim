package be.elevenways.hohenheim.server.database;

import be.elevenways.protoblast.server.io.BulkInputStream;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.InputStream;

/**
 * A dump's bytes, exactly as many as its load was told: {@link DumpSource#open}.
 *
 * AIDEV-NOTE: the read that reaches the told length first reads the source once more and requires its end, so a
 * sealed source checks its GCM tag (and a compressed one its end) BEFORE its last bytes are handed on, and a source
 * running past its length is refused there; one that ends early is refused at its end. A consumer that takes exactly
 * the told length (a Redis restore's {@code head -c}) therefore never takes the last byte of a dump that did not hold.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ExactLengthInput extends BulkInputStream {

    private final @NonNull InputStream in;
    private final long size;
    private final @NonNull String source;
    private final boolean sealed;
    private long count;
    private boolean ended;

    ExactLengthInput(@NonNull InputStream in, long size, @NonNull String source, boolean sealed) {
        this.in = in;
        this.size = size;
        this.source = source;
        this.sealed = sealed;
    }

    @Override
    public int read(byte @NonNull [] bytes, int offset, int length) throws IOException {
        if (this.ended) {
            return -1;
        }
        if (length == 0) {
            return 0;
        }
        int read = this.underlying(bytes, offset, length);
        if (read < 0) {
            if (this.count != this.size) {
                throw RestoreFailure.changed(this.source, this.size, this.count, false);
            }
            this.ended = true;
            return -1;
        }
        this.count += read;
        if (this.count > this.size) {
            throw RestoreFailure.changed(this.source, this.size, this.count, true);
        }
        if (this.count == this.size) {
            // The end, required before these last bytes go on.
            if (this.underlying(new byte[1], 0, 1) >= 0) {
                throw RestoreFailure.changed(this.source, this.size, this.count, true);
            }
            this.ended = true;
        }
        return read;
    }

    /** One read of the source, a failure of which is the dump's, said in its words. */
    private int underlying(byte @NonNull [] bytes, int offset, int length) throws IOException {
        try {
            int read;
            do {
                read = this.in.read(bytes, offset, length);
            } while (read == 0);
            return read;
        } catch (RestoreFailure failed) {
            throw failed;
        } catch (IOException failed) {
            throw RestoreFailure.stoppedLoading(this.source, this.sealed, failed);
        } catch (RuntimeException failed) {
            throw RestoreFailure.stoppedLoading(this.source, this.sealed, new IOException(failed.getMessage(), failed));
        }
    }

    @Override
    public void close() throws IOException {
        this.in.close();
    }
}
