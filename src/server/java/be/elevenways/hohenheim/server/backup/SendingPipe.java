package be.elevenways.hohenheim.server.backup;

import be.elevenways.protoblast.server.io.BulkInputStream;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.Objects;

/**
 * What one thread writes handed to another that reads it, through a bounded buffer: how an archive written into a
 * stream meets a storage that takes one.
 *
 * AIDEV-NOTE: never java.io's pipe. That one watches the THREAD that wrote last and calls the pipe broken once it
 * ended, and an archive's folders are each written by the thread of a process of their own; and its reader takes the
 * writer's close for the end, so an archive that failed part way would be stored as a whole one. Here the end is
 * {@link #finish} alone, and a writer that failed makes the reader fail.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SendingPipe {

    private final byte @NonNull [] buffer;
    private int from;
    private int held;
    private boolean finished;
    private boolean readerGone;
    private @Nullable Throwable failure;

    public SendingPipe(int capacity) {
        this.buffer = new byte[capacity];
    }

    /** The reader ended before it read everything: why is the reader's to say. */
    static final class ReaderGone extends IOException {

        ReaderGone() {
            super("What reads the archive ended before all of it was written");
        }
    }

    /** @return the writing end; closing it ends nothing */
    public @NonNull OutputStream sink() {
        return new OutputStream() {
            @Override
            public void write(int one) throws IOException {
                this.write(new byte[] {(byte) one}, 0, 1);
            }

            @Override
            public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
                SendingPipe.this.put(bytes, offset, length);
            }
        };
    }

    /** @return the reading end, which ends only once {@link #finish} was called */
    public @NonNull InputStream source() {
        return new BulkInputStream() {
            @Override
            public int read(byte @NonNull [] target, int offset, int length) throws IOException {
                return SendingPipe.this.take(target, offset, length);
            }
        };
    }

    /** Everything was written: the reader finds its end after what the buffer still holds. */
    public synchronized void finish() {
        this.finished = true;
        this.notifyAll();
    }

    /** The writer failed: the reader's next read fails, whatever the buffer still holds. */
    public synchronized void fail(@NonNull Throwable why) {
        this.failure = Objects.requireNonNull(why, "why");
        this.notifyAll();
    }

    /** The reader ended, however it did: a writer waiting for room, or writing later, is refused. */
    public synchronized void readerEnded() {
        this.readerGone = true;
        this.notifyAll();
    }

    private synchronized void put(byte @NonNull [] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        int done = 0;
        while (done < length) {
            while (this.held == this.buffer.length && !this.readerGone) {
                this.await();
            }
            if (this.readerGone) {
                throw new ReaderGone();
            }
            int at = (this.from + this.held) % this.buffer.length;
            int room = Math.min(this.buffer.length - this.held, this.buffer.length - at);
            int some = Math.min(room, length - done);
            System.arraycopy(bytes, offset + done, this.buffer, at, some);
            this.held += some;
            done += some;
            this.notifyAll();
        }
    }

    private synchronized int take(byte @NonNull [] target, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, target.length);
        if (length == 0) {
            return 0;
        }
        while (this.held == 0 && !this.finished && this.failure == null) {
            this.await();
        }
        if (this.failure != null) {
            throw new IOException("The archive could not be written to its end", this.failure);
        }
        if (this.held == 0) {
            return -1;
        }
        int some = Math.min(length, Math.min(this.held, this.buffer.length - this.from));
        System.arraycopy(this.buffer, this.from, target, offset, some);
        this.from = (this.from + some) % this.buffer.length;
        this.held -= some;
        this.notifyAll();
        return some;
    }

    private void await() throws InterruptedIOException {
        try {
            this.wait();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while an archive was handed over");
        }
    }
}
