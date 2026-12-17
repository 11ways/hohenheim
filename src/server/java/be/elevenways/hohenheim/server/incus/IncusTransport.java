package be.elevenways.hohenheim.server.incus;

import be.elevenways.hohenheim.server.util.Http11;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Carries Incus API exchanges to one daemon: single-shot REST calls plus the WEBSOCKET
 * lane Incus's own streaming endpoints (console, exec, operations) speak. This is a
 * deliberately DIFFERENT shape from {@code DockerTransport}'s byte[] roundTrip: the
 * websocket lane is part of the transport contract from day one, because Incus has no
 * attach-style raw stream to fall back on.
 */
public interface IncusTransport {

    /**
     * One REST exchange (complete request in, complete response out).
     *
     * @param pathAndQuery e.g. {@code /1.0/instances?recursion=1}
     * @param jsonBody     UTF-8 JSON request body, or null
     * @throws IOException when the daemon cannot be reached or the response is malformed;
     *                     a non-2xx STATUS is returned, never thrown -- Incus carries its
     *                     refusal in the envelope and {@code IncusClient} owns that policy
     */
    Http11.@NonNull Raw exchange(@NonNull String method, @NonNull String pathAndQuery,
                                 @Nullable String jsonBody, long timeoutMs) throws IOException;

    /**
     * {@link #exchange(String, String, String, long)} carrying extra request headers (the
     * {@code If-Match} of a conditional write).
     *
     * AIDEV-NOTE: the default FAILS CLOSED for a transport that cannot carry headers: a
     * precondition silently dropped would turn a conditional write back into the blind
     * overwrite it exists to prevent. An empty map is the plain exchange.
     */
    default Http11.@NonNull Raw exchange(@NonNull String method, @NonNull String pathAndQuery,
                                         @Nullable String jsonBody,
                                         @NonNull Map<String, String> headers,
                                         long timeoutMs) throws IOException {
        if (headers.isEmpty()) {
            return exchange(method, pathAndQuery, jsonBody, timeoutMs);
        }
        throw new IOException("Incus transport " + describe() + " cannot carry request headers "
            + headers.keySet() + "; refusing to drop them");
    }

    /**
     * One exchange whose request body STREAMS from a local file (backup import): the
     * archive never sits in controller memory. The response is the ordinary small
     * envelope.
     *
     * @param timeoutMs how long nothing may move, either way, before the exchange is ended; never a whole-exchange limit
     */
    Http11.@NonNull Raw exchangeUpload(@NonNull String method, @NonNull String pathAndQuery,
                                       @NonNull Path bodyFile, @NonNull String contentType,
                                       @Nullable Map<String, String> extraHeaders,
                                       long timeoutMs) throws IOException;

    /** A request body written straight to the connection, its length known before the first byte is sent. */
    interface UploadBody {

        /** @return the exact number of bytes {@link #writeTo} writes */
        long length();

        /** @throws IOException when the body cannot be written whole */
        void writeTo(@NonNull OutputStream out) throws IOException;

        /** @return the body of one local file */
        static @NonNull UploadBody of(@NonNull Path file) throws IOException {
            long length = Files.size(file);
            return new UploadBody() {
                @Override
                public long length() {
                    return length;
                }

                @Override
                public void writeTo(@NonNull OutputStream out) throws IOException {
                    Files.copy(file, out);
                }
            };
        }
    }

    /**
     * {@link #exchangeUpload(String, String, Path, String, Map, long)} whose body is composed while it is sent (an
     * imported machine: its metadata, then the file read off its server).
     *
     * AIDEV-NOTE: the default FAILS CLOSED, so a transport that cannot stream a composed body refuses by name.
     */
    default Http11.@NonNull Raw exchangeUpload(@NonNull String method, @NonNull String pathAndQuery,
                                               @NonNull UploadBody body, @NonNull String contentType,
                                               @Nullable Map<String, String> extraHeaders,
                                               long timeoutMs) throws IOException {
        throw new IOException("Incus transport " + describe() + " cannot stream a composed upload");
    }

    /**
     * One exchange whose response body STREAMS to a local file (backup export). A JSON
     * answer (an error envelope, or any non-2xx status) is returned IN the Raw's body
     * with nothing written to {@code destination}; a binary 2xx body lands in the file
     * and the Raw's body is empty.
     *
     * @param maxBytes  hard cap on the downloaded body
     * @param timeoutMs how long nothing may arrive before the exchange is ended; never a whole-exchange limit
     */
    Http11.@NonNull Raw exchangeDownload(@NonNull String method, @NonNull String pathAndQuery,
                                         @NonNull Path destination, long maxBytes,
                                         long timeoutMs) throws IOException;

    /**
     * Open one websocket (RFC 6455 client handshake included) to an Incus endpoint.
     *
     * @throws IOException when the daemon refuses the upgrade or cannot be reached
     */
    @NonNull IncusWebSocket openWebSocket(@NonNull String pathAndQuery, long connectTimeoutMs)
        throws IOException;

    /** Human identity of the peer for failure text, e.g. {@code https://10.0.0.9:8443}. */
    @NonNull String describe();

    /** One connection switched to another protocol: its two directions, closed together. */
    interface RawStream extends Closeable {

        @NonNull InputStream in();

        @NonNull OutputStream out();

        /** Idempotent; a blocked read unblocks with end-of-stream or an IOException. */
        @Override
        void close();
    }

    /**
     * What an upgrade request came back with: the switched stream, or the daemon's refusal (its status and
     * envelope, for {@code IncusClient} to police).
     */
    record Upgrade(@Nullable RawStream stream, Http11.@Nullable Raw refusal) {}

    /**
     * Switch one connection to {@code protocol} ({@code Upgrade: sftp}): the lane Incus's own file transfer speaks.
     *
     * AIDEV-NOTE: the default FAILS CLOSED, as {@link #exchange(String, String, String, Map, long)} does for headers:
     * a transport that cannot hand over its raw connection says so rather than pretending to speak the protocol.
     *
     * @throws IOException when the daemon cannot be reached or the switch breaks mid-answer
     */
    default @NonNull Upgrade openUpgraded(@NonNull String pathAndQuery, @NonNull String protocol,
                                          long connectTimeoutMs) throws IOException {
        throw new IOException("Incus transport " + describe() + " cannot switch a connection to " + protocol);
    }
}
