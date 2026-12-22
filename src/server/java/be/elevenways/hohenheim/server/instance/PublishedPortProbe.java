package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.common.net.Turns;
import be.elevenways.protoblast.server.io.StreamTurns;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.Secret;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * THE one way the controller asks whether a workload's published port answers: from the
 * machine the port is published ON.
 *
 * AIDEV-NOTE: a publication binds the WORKLOAD host's loopback, so on a remote host the
 * controller's own 127.0.0.1 is a different machine. The readiness probe connected there
 * and the release probe had a host-aware lane only for HTTP; a remote workload's port
 * readiness therefore either timed out against an empty controller port or, worse, passed
 * against whatever the controller itself happened to listen on. Both probes now take the
 * lane {@link #forHost} picks: a direct socket for the local host, the host's own shell
 * (the pinned ssh lane) for every other one.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public interface PublishedPortProbe {

    /** How long an HTTP probe waits for the port's answer, on every lane. */
    Duration HTTP_WAIT = Duration.ofSeconds(5);

    /** @return whether a TCP connect to the port on the workload host's loopback succeeds */
    boolean accepts(int port);

    /** How long an open connection must stay open to count as a listener's ({@link #serves}). */
    Duration LISTENER_WAIT = Duration.ofMillis(500);

    /**
     * Whether something listens behind the port: a connection opens and is not closed at once.
     *
     * AIDEV-NOTE: {@link #accepts} alone is no evidence for a published Docker port: Docker's own port proxy takes every
     * connection and closes it within milliseconds when nothing listens in the container (measured 2026-12-22).
     */
    boolean serves(int port);

    /**
     * One HTTP GET of {@code path} on the port.
     *
     * @return the status code, or 0 when the port took the request and answered nothing in time
     * @throws IOException when the probe could not be sent at all (refused, reset, or a lane that could not run it)
     */
    int httpStatus(int port, @NonNull String path) throws IOException, InterruptedException;

    /**
     * One request and its answer over TCP with the port on the workload host's loopback, bounded by {@code wait} and
     * {@code maxBytes}: a status probe's round trip, one turn of {@link #converse}.
     *
     * @param complete whether the bytes read so far are the whole answer, which ends the read early
     * @return the bytes the port answered, empty when nothing connected or answered
     */
    default byte @NonNull [] exchange(int port, byte @NonNull [] request, @NonNull Predicate<byte[]> complete,
                                      int maxBytes, @NonNull Duration wait) {
        return this.converse(port, wait, turns -> turns.take(request, complete, maxBytes, wait));
    }

    /**
     * One TCP connection with the port on the workload host's loopback, held open while {@code talk} takes its turns
     * (a request, then its whole answer, then the next request), and closed after it, at the latest once {@code wait}
     * passed.
     *
     * @param talk what is said on the connection; one that never opened answers every turn empty at once
     * @return what {@code talk} made of the answers
     */
    <T> T converse(int port, @NonNull Duration wait, @NonNull Function<Turns, T> talk);

    /**
     * One HTTP GET of {@code path} on the port with its body, bounded by {@code wait} and {@code maxBytes}: a server's
     * own web interface asked as every health check asks an app, on the workload host's loopback.
     *
     * @param bearer the token sent as {@code Authorization: Bearer}, null for none; it never reaches a process's argv
     * @return the status and body, null when nothing answered, the body ran past {@code maxBytes} or the lane could not
     *         ask at all
     */
    @Nullable HttpAnswer get(int port, @NonNull String path, @Nullable Secret bearer, int maxBytes,
                             @NonNull Duration wait);

    /**
     * One HTTP answer.
     *
     * @param status the status code
     * @param body   the body as it arrived
     */
    record HttpAnswer(int status, byte @NonNull [] body) {
    }

    /**
     * The lane for the host a workload runs on; null and the local host probe directly.
     *
     * AIDEV-NOTE: a server id whose row is gone gets {@link #unreachable()}, never the local host: the controller's
     * own loopback port of that number belongs to another workload, whose answer would pass for this one's.
     */
    static @NonNull PublishedPortProbe forHost(@Nullable Integer serverId) {
        if (serverId == null || serverId == HostModel.localHostId()) {
            return local();
        }
        Row server = Models.get(HostModel.class).findById(serverId);
        return server == null ? unreachable() : over(HostShell.forHost(server));
    }

    /** A lane on which nothing answers, for a host the controller cannot reach at all. */
    static @NonNull PublishedPortProbe unreachable() {
        return Unreachable.INSTANCE;
    }

    /** The controller's own loopback. */
    static @NonNull PublishedPortProbe local() {
        return new Local();
    }

    /** The loopback of the machine {@code shell} runs on. */
    static @NonNull PublishedPortProbe over(@NonNull HostShell shell) {
        return new Shell(shell);
    }

    /** The target URL of an HTTP probe; a path without its leading slash gets one. */
    static @NonNull URI targetOf(int port, @NonNull String path) {
        return URI.create("http://127.0.0.1:" + port + (path.startsWith("/") ? path : "/" + path));
    }

    /** No host to ask: nothing connects, nothing answers. */
    final class Unreachable implements PublishedPortProbe {

        static final Unreachable INSTANCE = new Unreachable();

        private Unreachable() {
        }

        @Override
        public boolean accepts(int port) {
            return false;
        }

        @Override
        public boolean serves(int port) {
            return false;
        }

        @Override
        public int httpStatus(int port, @NonNull String path) {
            return 0;
        }

        @Override
        public <T> T converse(int port, @NonNull Duration wait, @NonNull Function<Turns, T> talk) {
            return talk.apply(Turns.NONE);
        }

        @Override
        public @Nullable HttpAnswer get(int port, @NonNull String path, @Nullable Secret bearer, int maxBytes,
                                        @NonNull Duration wait) {
            return null;
        }
    }

    /** Direct socket and HTTP client on this machine. */
    final class Local implements PublishedPortProbe {

        private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

        @Override
        public boolean accepts(int port) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                return true;
            } catch (IOException refused) {
                return false;
            }
        }

        @Override
        public boolean serves(int port) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                socket.setSoTimeout((int) LISTENER_WAIT.toMillis());
                try {
                    return socket.getInputStream().read() >= 0;
                } catch (SocketTimeoutException quiet) {
                    return true;
                }
            } catch (IOException refused) {
                return false;
            }
        }

        /**
         * AIDEV-NOTE: the wait bounds the whole answer, its body too, and headers are an answer whatever becomes of the
         * body, both as on the shell lane. The request's own timeout ends at the headers (Java 25, measured 2026-12-22:
         * a body that stalled held a probe of 5 seconds for 12.6 and then read as "could not be sent"), so one stuck
         * app held the sweep that watches every app.
         */
        @Override
        public int httpStatus(int port, @NonNull String path)
                throws IOException, InterruptedException {
            AtomicInteger status = new AtomicInteger();
            CompletableFuture<HttpResponse<Void>> answer = this.client.sendAsync(
                HttpRequest.newBuilder(targetOf(port, path)).timeout(HTTP_WAIT).GET().build(), headers -> {
                    status.set(headers.statusCode());
                    return HttpResponse.BodySubscribers.discarding();
                });
            try {
                return answer.get(HTTP_WAIT.toMillis(), TimeUnit.MILLISECONDS).statusCode();
            } catch (TimeoutException unfinished) {
                return status.get();
            } catch (ExecutionException failed) {
                if (status.get() > 0 || failed.getCause() instanceof HttpTimeoutException) {
                    return status.get();
                }
                throw failed.getCause() instanceof IOException unsent ? unsent : new IOException(failed.getCause());
            } finally {
                answer.cancel(true);
            }
        }

        @Override
        public <T> T converse(int port, @NonNull Duration wait, @NonNull Function<Turns, T> talk) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), (int) Math.max(1L,
                    Math.min(Integer.MAX_VALUE, wait.toMillis())));
                return talk.apply(StreamTurns.over(socket));
            } catch (IOException unconnected) {
                // Refused or out of time: nothing answers, every turn at once.
                return talk.apply(Turns.NONE);
            }
        }

        @Override
        public @Nullable HttpAnswer get(int port, @NonNull String path, @Nullable Secret bearer, int maxBytes,
                                        @NonNull Duration wait) {
            HttpRequest.Builder request = HttpRequest.newBuilder(targetOf(port, path)).timeout(wait).GET();
            try {
                if (bearer != null) {
                    request.header("Authorization", "Bearer " + bearer.reveal());
                }
                HttpResponse<InputStream> response = this.client.send(request.build(),
                    HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = response.body()) {
                    byte[] body = in.readNBytes(maxBytes + 1);
                    return body.length > maxBytes ? null : new HttpAnswer(response.statusCode(), body);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            } catch (IOException | RuntimeException unanswered) {
                // Refused, timed out, or a token no header may carry: no answer.
                return null;
            }
        }
    }

    /**
     * The workload host's shell: a relay between bash's {@code /dev/tcp} and the shell's stdin and stdout for a
     * connection, and curl for the HTTP round-trip, both aimed at THAT host's loopback.
     */
    final class Shell implements PublishedPortProbe {

        /** curl's exits for a port that took the connection and answered nothing: 28, 52 and 56. */
        private static final Set<Integer> CURL_SILENT_EXITS = Set.of(28, 52, 56);

        private final HostShell shell;

        Shell(@NonNull HostShell shell) {
            this.shell = shell;
        }

        @Override
        public boolean accepts(int port) {
            try {
                return this.shell.run("timeout 3 bash -c "
                    + HostShell.quote("exec 3<>/dev/tcp/127.0.0.1/" + port), 10).ok();
            } catch (RuntimeException unanswerable) {
                // An unaddressable host answers nothing, which is "not open", never a crash.
                return false;
            }
        }

        @Override
        public boolean serves(int port) {
            try {
                // bash's read ends with 1 at a closed connection and with more than 128 when its time is up.
                return this.shell.run("timeout 5 bash -c " + HostShell.quote("exec 3<>/dev/tcp/127.0.0.1/" + port
                    + " || exit 2; read -r -t " + LISTENER_WAIT.toMillis() / 1000.0 + " -n 1 -u 3; [ $? -ne 1 ]"), 10).ok();
            } catch (RuntimeException unanswerable) {
                return false;
            }
        }

        @Override
        public int httpStatus(int port, @NonNull String path) throws IOException {
            HostShell.Result result;
            try {
                result = this.shell.run(
                    ServerPrograms.CURL.command() + " --silent --output /dev/null --write-out '%{http_code}:%{num_connects}'"
                        + " --connect-timeout 2 --max-time " + HTTP_WAIT.toSeconds() + " -- "
                        + HostShell.quote(targetOf(port, path).toString()), 10);
            } catch (RuntimeException unanswerable) {
                throw new IOException("the host could not run the probe: " + unanswerable.getMessage(), unanswerable);
            }
            String code = result.text().trim();
            // Headers are an answer even if the body timed out or the peer reset the connection.
            if (code.matches("[1-5][0-9]{2}(:1)?")) {
                return Integer.parseInt(code.substring(0, 3));
            }
            // A separate TCP probe cannot establish that curl itself connected.
            if ("000:1".equals(code) && CURL_SILENT_EXITS.contains(result.exitCode())) {
                return 0;
            }
            throw new IOException("the host could not run the probe (exit " + result.exitCode() + ")");
        }

        /**
         * AIDEV-NOTE: a relay, so each turn's answer is read as it arrives and the next request goes only after it
         * (rehearsal R5: Minecraft's RCON answers nothing to a sign-in and a command in one write). Its stdin carries
         * the requests, never the script: a request may carry a secret (an RCON sign-in), and a script's text is the
         * argv of the host's shell, readable by every user in its process list. Whichever side ends first (the
         * requests, or the server hanging up) ends the other and the relay, so a later turn meets the end at once and
         * nothing stays connected on the host.
         */
        @Override
        public <T> T converse(int port, @NonNull Duration wait, @NonNull Function<Turns, T> talk) {
            // The requests' copy reads the relay's own stdin by name: a background job's stdin is /dev/null otherwise.
            String script = "exec 3<>/dev/tcp/127.0.0.1/" + port + " || exit 1; exec 4<&0; cat <&3 & reader=$!;"
                + " cat <&4 >&3 & writer=$!; wait -n; kill $reader $writer 2>/dev/null";
            RunningProcess relay = this.shell.start("bash -c " + HostShell.quote(script), wait);
            if (relay == null) {
                return talk.apply(Turns.NONE);
            }
            try (relay) {
                T said = talk.apply(StreamTurns.over(relay));
                try {
                    relay.stdin().close();
                } catch (IOException ended) {
                    // The relay ended on its own already.
                }
                return said;
            }
        }

        @Override
        public @Nullable HttpAnswer get(int port, @NonNull String path, @Nullable Secret bearer, int maxBytes,
                                        @NonNull Duration wait) {
            long seconds = Math.max(1, (wait.toMillis() + 999) / 1000);
            // The header rides stdin (curl's -H @-), never the script: a token in argv is readable by every user.
            // The status follows the body on a line of its own; a body past the cap ends curl with its own exit.
            String script = "curl --silent --max-filesize " + maxBytes + " --connect-timeout 2 --max-time " + seconds
                + " -H @- --write-out '\\n%{http_code}' -- " + HostShell.quote(targetOf(port, path).toString());
            if (bearer != null && (bearer.reveal().indexOf('\n') >= 0 || bearer.reveal().indexOf('\r') >= 0)) {
                return null;
            }
            Path fed = null;
            HostShell.Result result;
            try {
                fed = Files.createTempFile("hh-get-", ".h",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                Files.writeString(fed, bearer == null ? "" : "Authorization: Bearer " + bearer.reveal() + "\n");
                result = this.shell.runFeeding("bash -c " + HostShell.quote(script), fed, seconds + 10);
            } catch (IOException | RuntimeException unanswerable) {
                return null;
            } finally {
                if (fed != null) {
                    try {
                        Files.deleteIfExists(fed);
                    } catch (IOException kept) {
                        // The temp directory's own sweep takes it; it is readable by this user alone.
                    }
                }
            }
            String text = result.text();
            int cut = text.lastIndexOf('\n');
            String code = text.substring(cut + 1).trim();
            if (!result.ok() || cut < 0 || !code.matches("[0-9]{3}")) {
                return null;
            }
            return new HttpAnswer(Integer.parseInt(code), text.substring(0, cut).getBytes(StandardCharsets.UTF_8));
        }
    }
}
