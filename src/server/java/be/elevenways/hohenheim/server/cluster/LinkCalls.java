package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.cluster.LinkFailure;
import be.elevenways.hohenheim.cluster.LinkProtocol;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.server.net.BodySink;
import be.elevenways.zenit.server.net.FetchOutcome;
import be.elevenways.zenit.server.net.FetchRequest;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedFetcher;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * THE way this server calls another Hohenheim it is linked to: one pinned fetcher, a deadline, TLS verified, no
 * redirect followed, the public internet unless the host declared private networks for linked servers.
 *
 * AIDEV-NOTE: a log line names at most the address's origin, never a key, a path or any part of an answer (a rows
 * answer carries every secret of its kind); "nothing was sent" and "sent, no answer" are told apart by FetchOutcome's
 * requestSent alone.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class LinkCalls {

    /** How long one call may take, connecting included. */
    static final Duration DEADLINE = Duration.ofSeconds(10);

    /**
     * How long one carried tool call may take: above the longest a tool answers inside its request (a command run in
     * an app, two minutes, InstanceExec), so a slow answer is no "may or may not have arrived". A tool that takes
     * longer runs in the background and answers its run's code at once.
     */
    static final Duration TOOL_DEADLINE = Duration.ofMinutes(3);

    /**
     * How long one call of a move's transfer may take: a part of the archive (at most AppMoveReceiver.PART_BYTES) on
     * a slow line. No call of a move lasts as long as its data: the landing is ordered and then followed by short asks.
     */
    static final Duration MOVE_DEADLINE = Duration.ofMinutes(30);

    /**
     * The largest answer read, the size of one page of shared rows (PeerRecords.PAGE rows, every value of each in
     * clear): 32 MiB, so a row averages 160 KiB before a page is refused. A status answer is a few hundred bytes; the
     * one fetcher holds one limit, so the largest answer sets it.
     */
    static final long MAX_ANSWER_BYTES = 32L * 1024 * 1024;

    private static volatile @Nullable PinnedFetcher fetcher;

    private static volatile @Nullable PinnedFetcher toolFetcher;

    private static volatile @Nullable PinnedFetcher moveFetcher;

    /** The deadline the one fetcher is built with: {@link #DEADLINE} unless a test set another. */
    private static volatile @NonNull Duration deadline = DEADLINE;

    private LinkCalls() {
    }

    /**
     * Test seam: builds the one fetcher with this deadline from its next call on, so a journey of silent servers waits
     * a short call instead of ten seconds per wait; null restores {@link #DEADLINE}.
     */
    static void overrideDeadlineForTest(@Nullable Duration override) {
        synchronized (LinkCalls.class) {
            deadline = override != null ? override : DEADLINE;
            fetcher = null;
        }
    }

    /** What one call came back with. */
    sealed interface Answer permits Answered, Failed {
    }

    /**
     * The other server answered.
     *
     * @param status its HTTP status
     * @param body   its JSON object, empty when it sent none or nothing readable
     */
    record Answered(int status, @NonNull Map<String, Object> body) implements Answer {
    }

    /** No usable answer: why, as the stored failure. */
    record Failed(@NonNull LinkFailure failure) implements Answer {
    }

    /** @return the status answer of the server at {@code baseUrl}, asked with the key this server presents */
    static @NonNull Answer status(@NonNull String baseUrl, @NonNull String key) {
        return call(baseUrl, ClusterEndpoints.STATUS, Map.of(), key);
    }

    /** @return the answer of the server at {@code baseUrl} to a join presenting a code, in {@code body} */
    static @NonNull Answer join(@NonNull String baseUrl, @NonNull Map<String, Object> body) {
        return call(baseUrl, ClusterEndpoints.JOIN, body, null);
    }

    /** @return the answer of the server at {@code baseUrl} to this server ending the link */
    static @NonNull Answer leave(@NonNull String baseUrl, @NonNull String key) {
        return call(baseUrl, ClusterEndpoints.LEAVE, Map.of(), key);
    }

    /**
     * @param key the key presented, null for none
     * @return the answer of the server at {@code baseUrl} to its master asking the generation of every shared kind
     */
    static @NonNull Answer generations(@NonNull String baseUrl, @Nullable String key) {
        return call(baseUrl, ClusterEndpoints.GENERATIONS, Map.of(), key);
    }

    /**
     * @param key the key presented, null for none
     * @return the answer of the server at {@code baseUrl} to its master asking one page of one shared kind's rows
     */
    static @NonNull Answer rows(@NonNull String baseUrl, @Nullable String key, @NonNull String model,
                                @Nullable String after, int limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("after", after);
        body.put("limit", limit);
        return call(baseUrl, ClusterEndpoints.ROWS, body, key);
    }

    /**
     * @param key the key presented, null for none
     * @return the answer of the master at {@code baseUrl} to this server saying it changed a shared kind
     */
    static @NonNull Answer changed(@NonNull String baseUrl, @Nullable String key) {
        return call(baseUrl, ClusterEndpoints.CHANGED, Map.of(), key);
    }

    /**
     * @param key    the key this server presents to its master
     * @param ticket the master's leave at joining, null once the master holds this server's row
     * @return the answer of the master at {@code baseUrl} to this server asking the code numbers it wants
     */
    static @NonNull Answer codes(@NonNull String baseUrl, @Nullable String key,
                                 @NonNull List<Map<String, Object>> wants, @Nullable String ticket) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("wants", wants);
        if (ticket != null) {
            body.put("ticket", ticket);
        }
        return call(baseUrl, ClusterEndpoints.CODES, body, key);
    }

    /**
     * @param key     the key this server presents to the server it manages
     * @param locales the caller's languages, in order, as an Accept-Language header names them
     * @return the answer of the server at {@code baseUrl} to its master carrying a call, in {@code body}
     */
    static @NonNull Answer carried(@NonNull String baseUrl, @NonNull String key, @NonNull Map<String, Object> body,
                                   @NonNull String locales) {
        return carried(baseUrl, key, body, locales, false);
    }

    /**
     * @param prompt whether its answer comes at once (a live view's open, message or end): it then waits
     *               {@link #DEADLINE}, never {@link #TOOL_DEADLINE}
     * @return the answer of the server at {@code baseUrl} to its master carrying a call, in {@code body}
     */
    static @NonNull Answer carried(@NonNull String baseUrl, @NonNull String key, @NonNull Map<String, Object> body,
                                   @NonNull String locales, boolean prompt) {
        FetchRequest request = request(baseUrl, ClusterEndpoints.CALL, body, key);
        return send(locales.isBlank() ? request : request.withHeader("Accept-Language", locales),
            prompt ? fetcher() : toolFetcher());
    }

    /**
     * @param key the key this server presents to its master
     * @return the answer of the master at {@code baseUrl} to this server telling a state of a run it carried here
     */
    static @NonNull Answer run(@NonNull String baseUrl, @NonNull String key, @NonNull Map<String, Object> body) {
        return call(baseUrl, ClusterEndpoints.RUN, body, key);
    }

    /**
     * @param key the key this server presents to its master
     * @return the answer of the master at {@code baseUrl} to this server telling frames of a live view it relays
     */
    static @NonNull Answer frames(@NonNull String baseUrl, @NonNull String key, @NonNull Map<String, Object> body) {
        return call(baseUrl, ClusterEndpoints.FRAMES, body, key);
    }

    /**
     * @param key the key this server presents to its master
     * @return the answer of the master at {@code baseUrl} to this server asking a step of a move it ordered
     */
    static @NonNull Answer move(@NonNull String baseUrl, @NonNull String key, @NonNull Map<String, Object> body) {
        return send(request(baseUrl, ClusterEndpoints.MOVE, body, key), toolFetcher());
    }

    /**
     * @param key the key this server presents to its master
     * @return the answer of the master at {@code baseUrl} to this server asking a Git connection be handed to it,
     *         under the order of the carried write it runs; it waits a tool call's deadline, the home's hand-over in it
     */
    static @NonNull Answer connection(@NonNull String baseUrl, @NonNull String key,
                                      @NonNull Map<String, Object> body) {
        return send(request(baseUrl, ClusterEndpoints.CONNECTION, body, key), toolFetcher());
    }

    /**
     * One call of a move's transfer, straight to the server the app moves to: the move's own credential (its ticket at
     * the open, its transfer after) where a link call carries its link key, which the other server judges before it
     * reads the body, with the same guard and TLS check as every link call.
     *
     * @return the answer of the server at {@code baseUrl}
     */
    static @NonNull Answer transfer(@NonNull String baseUrl, @NonNull Endpoint<?> endpoint,
                                    @NonNull String credential, @NonNull Map<String, Object> body) {
        PinnedFetcher current = moveFetcher;
        if (current == null) {
            synchronized (LinkCalls.class) {
                current = moveFetcher;
                if (current == null) {
                    current = built(MOVE_DEADLINE);
                    moveFetcher = current;
                }
            }
        }
        return send(request(baseUrl, endpoint, body, credential), current);
    }

    /**
     * @param key the key this server presents to the server it manages
     * @return the answer of the managed server at {@code baseUrl} to its master asking how a move of an app to it
     *         stands, settling it there
     */
    static @NonNull Answer settleMove(@NonNull String baseUrl, @NonNull String key,
                                      @NonNull Map<String, Object> body) {
        return send(request(baseUrl, ClusterEndpoints.MOVE_SETTLE, body, key), toolFetcher());
    }

    /**
     * @param key the key this server presents to the server it manages
     * @return the answer of the managed server at {@code baseUrl} to its master asking it, as a Git connection's home,
     *         to renew a holder's copy or drop a holder, or, as a holder, to renew its copies now; it waits a tool
     *         call's deadline, the home's hand-over in it
     */
    static @NonNull Answer renewal(@NonNull String baseUrl, @NonNull String key, @NonNull Map<String, Object> body) {
        return send(request(baseUrl, ClusterEndpoints.CONNECTION_RENEW, body, key), toolFetcher());
    }

    /**
     * @param key the key this server presents to the server it manages
     * @return the answer of the managed server at {@code baseUrl} to its master's round of checks from outside: what
     *         it saw, after asking every target at once; it waits a tool call's deadline, past the asks' own
     */
    static @NonNull Answer ask(@NonNull String baseUrl, @NonNull String key, @NonNull Map<String, Object> body) {
        return send(request(baseUrl, ClusterEndpoints.ASK, body, key), toolFetcher());
    }

    /**
     * @param key the key this server presents to the linked server
     * @return the answer of the linked server at {@code baseUrl} to this server asking whether a zone it is the
     *         primary of holds an ACME challenge name, or to write or remove a challenge value there; it waits a tool
     *         call's deadline, the zone's secondaries waited for in it
     */
    static @NonNull Answer challenge(@NonNull String baseUrl, @NonNull String key, @NonNull Map<String, Object> body) {
        return send(request(baseUrl, ClusterEndpoints.CHALLENGE, body, key), toolFetcher());
    }

    /**
     * @param key the key this server presents to the linked server
     * @return the answer of the linked server at {@code baseUrl} to this server handing over what was started here after
     *         an SSH sign-in ({@link SshRecordLink})
     */
    static @NonNull Answer recorded(@NonNull String baseUrl, @NonNull String key, @NonNull Map<String, Object> body) {
        return call(baseUrl, ClusterEndpoints.RECORDED, body, key);
    }

    /**
     * @param key the key this server presents to its master
     * @return the answer of the master at {@code baseUrl} to this server asking whether an SFTP login no account here
     *         matched is one of its people; it waits a status call's deadline, never a tool's
     */
    static @NonNull Answer sftp(@NonNull String baseUrl, @NonNull String key, @NonNull Map<String, Object> body) {
        return call(baseUrl, ClusterEndpoints.SFTP, body, key);
    }

    /**
     * @param key the key this server presents to the server it manages
     * @return the answer of the managed server at {@code baseUrl}, found put back to an earlier state, to its master
     *         telling how far it ever granted it code numbers; it waits a tool call's deadline, that server asking
     *         its master for fresh numbers in it
     */
    static @NonNull Answer codesGranted(@NonNull String baseUrl, @NonNull String key,
                                        @NonNull Map<String, Object> body) {
        return send(request(baseUrl, ClusterEndpoints.CODES_GRANTED, body, key), toolFetcher());
    }

    /** How long a held answer may be silent: its server says a line every five seconds at the latest. */
    private static final Duration HELD_SILENCE = Duration.ofSeconds(12);

    /** The longest line of a held answer read, far above the second of a busy server. */
    private static final int MAX_LINE = 256 * 1024;

    /** @return what the managed server's plate of the world map starts from, null when it did not say */
    static @Nullable Map<String, Object> trafficOpening(@NonNull String baseUrl, @NonNull String key) {
        return call(baseUrl, ClusterEndpoints.TRAFFIC, Map.of(TrafficWire.OP, TrafficWire.OP_OPENING), key)
            instanceof Answered answered && answered.status() == 200 ? answered.body() : null;
    }

    /**
     * Holds a managed server's answer telling its traffic second by second, until it ends, falls silent or is
     * abandoned.
     *
     * @return whether it answered that it does not know this call, or this link protocol
     */
    static boolean watchTraffic(@NonNull String baseUrl, @NonNull String key,
                                @NonNull Consumer<Map<String, Object>> second, PinnedFetcher.@NonNull Abandon abandon) {
        HeldLines lines = new HeldLines(second);
        try {
            fetcher().fetchLive(request(baseUrl, ClusterEndpoints.TRAFFIC,
                Map.of(TrafficWire.OP, TrafficWire.OP_WATCH), key), lines, new PinnedFetcher.LiveBounds(HELD_SILENCE),
                abandon);
        } catch (IOException unread) {
            Blast.log("CLUSTER:", OutboundUrlGuard.originOf(URI.create(baseUrl)), "sent what is no traffic");
        }
        return lines.status == 404 || lines.status == 409;
    }

    /** The data lines of a held answer, each handed on as it is whole. */
    private static final class HeldLines implements BodySink {

        private final @NonNull Consumer<Map<String, Object>> second;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private int status;
        /** Whether the event being read is a second. */
        private boolean named;

        HeldLines(@NonNull Consumer<Map<String, Object>> second) {
            this.second = second;
        }

        @Override
        public boolean accepts(int status, @NonNull Map<String, List<String>> headers) {
            this.status = status;
            return status == 200;
        }

        @Override
        public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
            for (int i = offset; i < offset + length; i++) {
                if (bytes[i] != '\n') {
                    this.line.write(bytes[i]);
                    if (this.line.size() > MAX_LINE) {
                        throw new IOException("a line without an end");
                    }
                    continue;
                }
                String whole = this.line.toString(StandardCharsets.UTF_8).strip();
                this.line.reset();
                if (whole.startsWith("event:")) {
                    this.named = whole.substring(6).strip().equals(ToldTraffic.SECOND);
                } else if (whole.startsWith("data:") && this.named) {
                    // A sign of life is no second, and neither is a line that is no object.
                    if (!whole.endsWith("}")) {
                        throw new IOException("a second that is no object");
                    }
                    this.second.accept(jsonOf(whole.substring(5).strip().getBytes(StandardCharsets.UTF_8)));
                }
            }
        }
    }

    private static @NonNull Answer call(@NonNull String baseUrl, @NonNull Endpoint<?> endpoint,
                                        @NonNull Map<String, Object> body, @Nullable String key) {
        return send(request(baseUrl, endpoint, body, key), fetcher());
    }

    private static @NonNull FetchRequest request(@NonNull String baseUrl, @NonNull Endpoint<?> endpoint,
                                                 @NonNull Map<String, Object> body, @Nullable String key) {
        FetchRequest request = FetchRequest.postJson(baseUrl + endpoint.toUrl(), body)
            .withHeader(LinkProtocol.HEADER, LinkProtocol.header());
        return key == null ? request : request.withHeader("Authorization", "Bearer " + key);
    }

    /**
     * AIDEV-NOTE: a called side that speaks another link protocol refuses every call but status, join and leave
     * (ClusterHandlers.serve) with 409 and its own number: read here once, for every lane, as the failure saying
     * which side to update, never as an answer of that lane.
     */
    private static @NonNull Answer send(@NonNull FetchRequest request, @NonNull PinnedFetcher through) {
        String url = request.url();
        FetchOutcome outcome = through.fetch(request);
        return switch (outcome) {
            case FetchOutcome.Fetched fetched -> answered(url, fetched.status(), jsonOf(fetched.body()));
            case FetchOutcome.Refused refused -> failed(url,
                refused.requestSent() ? LinkFailure.SILENT : LinkFailure.UNREACHABLE, refused.reason());
            case FetchOutcome.Failed failed -> failed(url,
                failed.requestSent() ? LinkFailure.SILENT : LinkFailure.UNREACHABLE, failed.reason());
            case FetchOutcome.Redirected redirected -> failed(url, LinkFailure.BAD_ANSWER,
                "redirected (HTTP " + redirected.status() + ")");
        };
    }

    private static @NonNull Answer answered(@NonNull String url, int status, @NonNull Map<String, Object> body) {
        LinkFailure other = status == 409 && LinkProtocol.REFUSAL.equals(body.get("refusal"))
            ? LinkProtocol.compared(body.get(LinkProtocol.KEY)) : null;
        return other == null ? new Answered(status, body) : failed(url, other, "it speaks another link protocol");
    }

    private static @NonNull Answer failed(@NonNull String url, @NonNull LinkFailure failure, @NonNull String reason) {
        Blast.log("CLUSTER:", OutboundUrlGuard.originOf(URI.create(url)), failure.token(), "-", reason);
        return new Failed(failure);
    }

    /** @return the answer's JSON object, empty for none or for anything that is no object */
    @SuppressWarnings("unchecked")
    private static @NonNull Map<String, Object> jsonOf(byte @NonNull [] body) {
        if (body.length == 0) {
            return Map.of();
        }
        try {
            Object parsed = Zenit.DRY.parseJsonTree(new String(body, StandardCharsets.UTF_8));
            return parsed instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        } catch (RuntimeException unreadable) {
            return Map.of();
        }
    }

    /** @return the one fetcher every linked-server call rides, built at first use from the host's declaration */
    private static @NonNull PinnedFetcher fetcher() {
        PinnedFetcher current = fetcher;
        if (current == null) {
            synchronized (LinkCalls.class) {
                current = fetcher;
                if (current == null) {
                    current = built(deadline);
                    fetcher = current;
                }
            }
        }
        return current;
    }

    /** @return the fetcher carried tool calls ride: the same declaration, waiting {@link #TOOL_DEADLINE} */
    private static @NonNull PinnedFetcher toolFetcher() {
        PinnedFetcher current = toolFetcher;
        if (current == null) {
            synchronized (LinkCalls.class) {
                current = toolFetcher;
                if (current == null) {
                    current = built(TOOL_DEADLINE);
                    toolFetcher = current;
                }
            }
        }
        return current;
    }

    /**
     * @param baseUrl a linked server's address
     * @return why this server's link calls can never reach it (a loopback address, a private one this server's
     *         operator did not allow at boot, a name that resolves nowhere), in words; null when they may
     */
    static @Nullable Microcopy neverReached(@NonNull String baseUrl) {
        OutboundUrlGuard.Verdict verdict = guard().check(baseUrl, OutboundUrlGuard.OPT_IN_CHECK_TIMEOUT);
        return verdict instanceof OutboundUrlGuard.Refused refused ? refused.message() : null;
    }

    /** @return THE guard every link call is judged by */
    private static @NonNull OutboundUrlGuard guard() {
        return OutboundUrlGuard.optingIn(HohenheimSettings.Cluster.ALLOW_PRIVATE_NETWORKS).forSchemes("https");
    }

    private static @NonNull PinnedFetcher built(@NonNull Duration deadline) {
        return PinnedFetcher.builder(guard())
            .connectTimeout(Duration.ofSeconds(5))
            .deadline(deadline)
            .maxBodyBytes(MAX_ANSWER_BYTES)
            .redirects(PinnedFetcher.Redirects.response())
            .build();
    }
}
