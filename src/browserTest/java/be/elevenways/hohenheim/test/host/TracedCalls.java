package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.server.docker.DockerStreamConnection;
import be.elevenways.hohenheim.server.docker.DockerStreamTransport;
import be.elevenways.hohenheim.server.docker.DockerTransport;
import be.elevenways.hohenheim.server.docker.ProcessDockerTransport;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.protoblast.server.process.RunningProcess;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What a controller standing in a guest ({@link LiveIncusHost#controllerIn}) asked of it while a trace ran: each Docker
 * API call (a stream by its opening), script run through the shell's {@code run} and nft call, with when it began and
 * how long it took, so a live test can say where the time between two of the daemon's events went.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class TracedCalls {

    private static volatile @Nullable List<String> calls;
    private static volatile long began;

    private TracedCalls() {
    }

    /** Starts recording, forgetting what an earlier trace recorded. */
    public static void start() {
        began = System.nanoTime();
        calls = new CopyOnWriteArrayList<>();
    }

    /** @return every call recorded since {@link #start}, as {@code <began ms> +<took ms> <kind> <what>}; stops */
    public static @NonNull List<String> stop() {
        List<String> recorded = calls;
        calls = null;
        return recorded == null ? List.of() : List.copyOf(recorded);
    }

    /** A call that may throw. */
    private interface Call<T> {
        T call() throws IOException;
    }

    private static <T> T traced(@NonNull String kind, @NonNull String what, @NonNull Call<T> call)
            throws IOException {
        List<String> recording = calls;
        if (recording == null) {
            return call.call();
        }
        long at = System.nanoTime();
        try {
            return call.call();
        } finally {
            recording.add((at - began) / 1_000_000L + " +" + (System.nanoTime() - at) / 1_000_000L + " " + kind
                + " " + what);
        }
    }

    /** @return the shell, its scripts recorded while a trace runs */
    static @NonNull HostShell shell(@NonNull HostShell shell) {
        return new HostShell() {
            @Override
            public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                try {
                    return traced("shell", head(script), () -> shell.run(script, timeoutSeconds));
                } catch (IOException impossible) {
                    throw new IllegalStateException(impossible);
                }
            }

            @Override
            public @NonNull Result runReading(@NonNull String script, @NonNull OutputStream sink, long maxBytes,
                                              long timeoutSeconds) {
                return shell.runReading(script, sink, maxBytes, timeoutSeconds);
            }

            @Override
            public @NonNull Result runFeeding(@NonNull String script, @NonNull InputStream source,
                                              long timeoutSeconds) {
                return shell.runFeeding(script, source, timeoutSeconds);
            }

            @Override
            public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
                return shell.runGiving(script, input, timeoutSeconds);
            }

            @Override
            public @Nullable RunningProcess start(@NonNull String script, @NonNull Duration timeout) {
                return shell.start(script, timeout);
            }

            @Override
            public @Nullable RunningProcess startFollowed(@NonNull String script, @NonNull Duration timeout,
                                                          @NonNull Duration stopGrace) {
                return shell.startFollowed(script, timeout, stopGrace);
            }

            @Override
            public boolean elevated() {
                return shell.elevated();
            }

            @Override
            public @NonNull String sudo() {
                return shell.sudo();
            }

            @Override
            public @NonNull String machine() {
                return shell.machine();
            }
        };
    }

    /** @return the nft runner, its calls recorded while a trace runs */
    static @NonNull NftRunner nft(@NonNull NftRunner nft) {
        return (args, stdin) -> {
            try {
                return traced("nft", head(String.join(" ", args)), () -> nft.run(args, stdin));
            } catch (IOException impossible) {
                throw new IllegalStateException(impossible);
            }
        };
    }

    /** @return the Docker transport, its calls (by their request line) recorded while a trace runs */
    static @NonNull DockerTransport docker(@NonNull ProcessDockerTransport transport) {
        return new Docker(transport);
    }

    /** A Docker transport that records its calls, streaming as the one it wraps. */
    private static final class Docker implements DockerTransport, DockerStreamTransport {

        private final ProcessDockerTransport transport;

        Docker(@NonNull ProcessDockerTransport transport) {
            this.transport = transport;
        }

        @Override
        public byte[] roundTrip(byte[] request, long timeoutMs) throws IOException {
            return traced("docker", line(request), () -> this.transport.roundTrip(request, timeoutMs));
        }

        @Override
        public byte[] roundTrip(byte[] request, long timeoutMs, long maxResponseBytes) throws IOException {
            return traced("docker", line(request), () -> this.transport.roundTrip(request, timeoutMs,
                maxResponseBytes));
        }

        @Override
        public @NonNull DockerStreamConnection openStream(byte @NonNull [] request, long connectTimeoutMs)
                throws IOException {
            return traced("docker stream", line(request), () -> this.transport.openStream(request,
                connectTimeoutMs));
        }

        /** @return the request's first line */
        private static @NonNull String line(byte[] request) {
            String text = new String(request, 0, Math.min(request.length, 300), StandardCharsets.UTF_8);
            int end = text.indexOf('\r');
            return end < 0 ? text : text.substring(0, end);
        }
    }

    /** @return a script's first 140 characters on one line */
    private static @NonNull String head(@NonNull String script) {
        String line = script.replace('\n', ' ');
        return line.length() > 140 ? line.substring(0, 140) : line;
    }
}
