package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.server.http.StreamAttachmentResult;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.CompletableFuture;

/**
 * THE download of the file manager, for every tree (ruling, "Found outside" of 2026-12-03): the bytes stream from where
 * they lie to the browser as they are read, never held in memory and never capped, a file with its size as
 * Content-Length and a backup's directory as a tar of unknown length.
 *
 * AIDEV-NOTE: the bytes are written on a thread of their own into a pipe the answer reads; a write that fails makes
 * the answer's read FAIL instead of ending, so a download cut short ends without its closing chunk (or short of its
 * Content-Length) and the browser reports it, never a part passing for the whole.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class FileDownloads {

    private static final int PIPE_BYTES = 64 * 1024;

    private static final JobRunner WRITERS = JobRunner.createProcessGlobal("file-download");

    private FileDownloads() {
    }

    /** Writes a download's bytes. */
    @FunctionalInterface
    public interface Writer {
        void writeTo(@NonNull OutputStream out) throws IOException;
    }

    /**
     * One download.
     *
     * @param name   what the browser saves it as
     * @param size   its bytes, null when not known before the end (a directory's tar)
     * @param writer writes it
     */
    public record Download(@NonNull String name, @Nullable Long size, @NonNull Writer writer) {
    }

    /** @return the answer streaming the download as it is written */
    public static @NonNull ActionResult<Object> answer(@NonNull Download download) throws IOException {
        InputStream body = stream(download.writer());
        try {
            if (download.size() != null) {
                return HandlerSupport.downloadStream("application/octet-stream", download.name(), body,
                    download.size());
            }
            @SuppressWarnings("unchecked")
            ActionResult<Object> streamed = (ActionResult<Object>) (ActionResult<?>) new StreamAttachmentResult(body,
                "application/x-tar", download.name());
            return streamed;
        } catch (RuntimeException unanswered) {
            // Nobody will read the pipe: closing it ends the writer's next write instead of leaving it blocked.
            body.close();
            throw unanswered;
        }
    }

    /**
     * @return what {@code writer} writes, read as it is written; a read past a write that failed throws that failure
     */
    static @NonNull InputStream stream(@NonNull Writer writer) throws IOException {
        PipedInputStream in = new PipedInputStream(PIPE_BYTES);
        PipedOutputStream out = new PipedOutputStream(in);
        CompletableFuture<Void> written = new CompletableFuture<>();
        Datasource datasource = Db.currentOrDefault();
        WRITERS.startBlockingThread(() -> HandlerSupport.inScope(datasource, () -> {
            // Settled BEFORE the pipe ends, so the reader finding its end finds the failure too.
            try {
                writer.writeTo(out);
                written.complete(null);
            } catch (Throwable failure) {
                written.completeExceptionally(failure);
            } finally {
                try {
                    out.close();
                } catch (IOException unclosed) {
                    // the reader's side is gone already
                }
            }
        }));
        return new FilterInputStream(in) {
            @Override
            public int read() throws IOException {
                int one = super.read();
                return one < 0 ? this.ended() : one;
            }

            @Override
            public int read(byte @NonNull [] bytes, int offset, int length) throws IOException {
                int read = super.read(bytes, offset, length);
                return read < 0 ? this.ended() : read;
            }

            private int ended() throws IOException {
                try {
                    written.join();
                } catch (RuntimeException failed) {
                    throw new IOException("the download was cut off: " + failed.getCause().getMessage(),
                        failed.getCause());
                }
                return -1;
            }
        };
    }
}
