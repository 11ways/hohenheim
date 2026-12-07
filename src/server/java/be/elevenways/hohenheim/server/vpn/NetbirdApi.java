package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.http.HttpMethod;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.server.net.FetchOutcome;
import be.elevenways.zenit.server.net.FetchRequest;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedFetcher;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * THE one way Hohenheim speaks to a NetBird management server's REST API (0.83, docs.netbird.io): JSON over the
 * management address with a personal access token, each answer the parsed JSON NetBird sent.
 *
 * AIDEV-NOTE: the token goes as {@code Authorization: Token <token>} (the API's TokenAuth scheme); a bearer header is
 * its JWT scheme, which a service user's token is not. Every exchange rides core's pinned fetcher over https only, so
 * the token never travels in clear text, an address on a private network included: the public internet, or the
 * private networks once the host boot declares {@link HohenheimSettings.Security#VPN_PRIVATE_NETWORKS}, as the DNS
 * peers and the spam service at an address do. Redirects are never followed, so the token never walks to another
 * host. A 2xx that is not NetBird's JSON is said as such, never parsed on. NetBird's document declares its error
 * statuses but no error body, so a refusal carries the {@code message} of the body when it has one and the status
 * alone otherwise.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class NetbirdApi {

    /** How long a connection and a whole exchange may take; the Settings tab says the first. */
    public static final Duration CONNECT_WITHIN = Duration.ofSeconds(5);
    private static final Duration DEADLINE = Duration.ofSeconds(20);

    /** What an id of NetBird's may hold: its ids are short letter-and-digit strings (xid). */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /**
     * NetBird's refusal of a resource name another resource of the account holds (0.84, InvalidArgument as 422), found
     * in its message whatever the case: its error writer lower-cases the text.
     */
    private static final Pattern RESOURCE_NAME_TAKEN = Pattern.compile("resource with name .+ already exists",
        Pattern.CASE_INSENSITIVE);

    /** Why NetBird did not answer what was asked, each with the words a refusal says it in. */
    public enum Failure {

        /** 401 or 403: the token is not (or no longer) accepted. */
        TOKEN_REFUSED("vpn_failure_token_refused"),
        /** 404: nothing of that id. */
        NOT_FOUND("vpn_failure_not_found"),
        /** Another 4xx: NetBird refused what was sent, in its own words. */
        REFUSED("vpn_failure_refused"),
        /** No answer, a redirect, or a 5xx. */
        NO_ANSWER("vpn_failure_no_answer"),
        /** The address is on a private network and the host boot did not declare the VPN may be reached there. */
        PRIVATE_NETWORK("vpn_failure_private_network"),
        /** A 2xx whose body is not the JSON NetBird answers there: something else listens at the address. */
        NOT_NETBIRD("vpn_failure_not_netbird");

        private final String key;

        Failure(@NonNull String key) {
            this.key = key;
        }

        /** @return the words of this failure, {@code detail} saying NetBird's own text or the transport's reason */
        public @NonNull Microcopy words(@NonNull String detail) {
            return HohenheimMicrocopy.VPN.of(this.key).withArg("detail", detail);
        }
    }

    /** An address that would carry the token over plain http. */
    public static final class InsecureAddress extends IllegalArgumentException {

        InsecureAddress(@NonNull String address) {
            super("not https: " + address);
        }
    }

    /** NetBird did not answer what was asked. */
    public static final class Refused extends RuntimeException {

        private final Failure failure;
        private final String detail;

        Refused(@NonNull Failure failure, @NonNull String detail) {
            super(failure + ": " + detail);
            this.failure = failure;
            this.detail = detail;
        }

        public @NonNull Failure failure() {
            return this.failure;
        }

        /** @return NetBird's own text, the status, or the transport's reason; never the token */
        public @NonNull String detail() {
            return this.detail;
        }

        public @NonNull Microcopy words() {
            return this.failure.words(this.detail);
        }
    }

    private final String base;
    private final String token;
    private final PinnedFetcher fetcher;

    /**
     * @param address the management server's address as an operator gave it ({@link #normalized})
     * @param token   the personal access token
     */
    public NetbirdApi(@NonNull String address, @NonNull String token) {
        this.base = normalized(address) + "/api";
        this.token = Objects.requireNonNull(token, "token cannot be null");
        this.fetcher = PinnedFetcher.builder(
                OutboundUrlGuard.optingIn(HohenheimSettings.Security.VPN_PRIVATE_NETWORKS).forSchemes("https"))
            .connectTimeout(CONNECT_WITHIN)
            .deadline(DEADLINE)
            .redirects(PinnedFetcher.Redirects.handBack())
            .userAgent("Hohenheim")
            .build();
    }

    /**
     * @return the address as stored: trimmed, without a trailing slash or the API's own {@code /api} path
     * @throws IllegalArgumentException for an address that names no host
     * @throws InsecureAddress for a plain http address, which would carry the token in clear text
     */
    public static @NonNull String normalized(@NonNull String address) {
        String trimmed = address.strip();
        while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        if (trimmed.endsWith("/api")) trimmed = trimmed.substring(0, trimmed.length() - "/api".length());
        URI uri = URI.create(trimmed);
        String scheme = uri.getScheme();
        if (uri.getHost() != null && "http".equalsIgnoreCase(scheme)) {
            throw new InsecureAddress(trimmed);
        }
        if (uri.getHost() == null || !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("not an https address: " + trimmed);
        }
        return trimmed;
    }

    /** @return whether the text can be one of NetBird's ids, which a path carries as it is */
    public static boolean isId(@Nullable String text) {
        return text != null && ID.matcher(text).matches();
    }

    /** @return the objects of a list NetBird answered, by their id; an item without an id is left out */
    public static @NonNull Map<String, Map<?, ?>> byId(@NonNull List<?> answered) {
        Map<String, Map<?, ?>> objects = new LinkedHashMap<>();
        for (Object each : answered) {
            if (each instanceof Map<?, ?> object && object.get("id") instanceof String id) {
                objects.put(id, object);
            }
        }
        return objects;
    }

    /** @return the ids of a list NetBird answered as objects or as ids; empty for none */
    public static @NonNull List<String> ids(@Nullable Object answered) {
        List<String> ids = new ArrayList<>();
        if (answered instanceof List<?> list) {
            for (Object each : list) {
                Object id = each instanceof Map<?, ?> object ? object.get("id") : each;
                if (id instanceof String text) {
                    ids.add(text);
                }
            }
        }
        return ids;
    }

    /**
     * @return the id of NetBird's group All, which every device is in
     * @throws Refused when the groups hold none
     */
    public static @NonNull String groupAll(@NonNull Map<String, Map<?, ?>> groups) {
        for (Map.Entry<String, Map<?, ?>> group : groups.entrySet()) {
            if ("All".equals(group.getValue().get("name"))) {
                return group.getKey();
            }
        }
        throw new Refused(Failure.NOT_NETBIRD, "GET /groups: no group All");
    }

    /** @return a request body of these name and value pairs, in their order */
    public static @NonNull Map<String, Object> body(@NonNull Object... pairs) {
        Map<String, Object> body = new LinkedHashMap<>();
        for (int at = 0; at + 1 < pairs.length; at += 2) {
            body.put((String) pairs[at], pairs[at + 1]);
        }
        return body;
    }

    /**
     * @return the id NetBird gave what it made
     * @throws Refused when the answer holds no id of NetBird's shape
     */
    public static @NonNull String madeId(@NonNull Map<?, ?> made) {
        if (made.get("id") instanceof String id && isId(id)) {
            return id;
        }
        throw new Refused(Failure.NOT_NETBIRD, "an answer without an id");
    }

    /**
     * Deletes what {@code path} names; one already gone is gone.
     *
     * @throws Refused for any refusal but the object being gone
     */
    public void deleteGone(@NonNull String path) {
        try {
            this.delete(path);
        } catch (Refused refused) {
            if (refused.failure() != Failure.NOT_FOUND) {
                throw refused;
            }
        }
    }

    /** @return the answer of a GET of {@code path}, null when nothing is there */
    public @Nullable Object getGone(@NonNull String path) {
        try {
            return this.get(path);
        } catch (Refused refused) {
            if (refused.failure() != Failure.NOT_FOUND) {
                throw refused;
            }
            return null;
        }
    }

    /** @return the parsed answer of a GET of {@code path} (under {@code /api}) */
    public @Nullable Object get(@NonNull String path) {
        return this.exchange(HttpMethod.GET, path, null).json();
    }

    /**
     * @return the object a POST of {@code body} to {@code path} made, as NetBird answered it
     * @throws Refused when NetBird answered no object there
     */
    public @NonNull Map<?, ?> post(@NonNull String path, @NonNull Map<String, Object> body) {
        if (this.exchange(HttpMethod.POST, path, body).json() instanceof Map<?, ?> made) return made;
        throw new Refused(Failure.NOT_NETBIRD, "POST " + path);
    }

    /** @return the parsed answer of a PUT of {@code body} to {@code path} */
    public @Nullable Object put(@NonNull String path, @NonNull Map<String, Object> body) {
        return this.exchange(HttpMethod.PUT, path, body).json();
    }

    /** Deletes what {@code path} names. */
    public void delete(@NonNull String path) {
        this.exchange(HttpMethod.DELETE, path, null);
    }

    /**
     * @return the object a GET of {@code path} answered
     * @throws Refused when NetBird answered no object there
     */
    public @NonNull Map<?, ?> getObject(@NonNull String path) {
        if (this.get(path) instanceof Map<?, ?> object) return object;
        throw new Refused(Failure.NOT_NETBIRD, "GET " + path);
    }

    /**
     * @return the list a GET of {@code path} answered
     * @throws Refused when NetBird answered no list there (null, an object, a blank answer): nothing may be judged from
     *     it
     */
    public @NonNull List<?> getList(@NonNull String path) {
        if (this.get(path) instanceof List<?> list) return list;
        throw new Refused(Failure.NOT_NETBIRD, "GET " + path);
    }

    /**
     * @return the resources of a network; JSON {@code null} is none
     * @throws Refused when NetBird answered no list and no null there
     */
    public @NonNull List<?> getNetworkResources(@NonNull String network) {
        String path = "/networks/" + network + "/resources";
        Answer answer = this.exchange(HttpMethod.GET, path, null);
        if (answer.json() instanceof List<?> list) return list;
        // AIDEV-NOTE: NetBird answers a network without resources as null, a nil Go slice (measured live 2026-12-07).
        // Only this read takes null as none: on any other list a null would read as "everything gone" and lead the
        // round to remake or delete what stands. A blank body is no JSON at all and stays refused here too.
        if (answer.json() == null && !answer.blank()) return List.of();
        throw new Refused(Failure.NOT_NETBIRD, "GET " + path);
    }

    /**
     * Confirms by its id that an object a list left out is gone, before anything is made again in its place: only
     * NetBird's 404 says so.
     *
     * @param listed the list read that left it out, said in the refusal
     * @throws Refused {@link Failure#NOT_NETBIRD} when the GET answers anything else but a refusal (that list cannot be
     *     trusted), or the refusal it answered when that is not a 404
     */
    public void requireGone(@NonNull String listed, @NonNull String path) {
        try {
            this.exchange(HttpMethod.GET, path, null);
        } catch (Refused refused) {
            if (refused.failure() == Failure.NOT_FOUND) {
                return;
            }
            throw refused;
        }
        throw new Refused(Failure.NOT_NETBIRD, "GET " + listed + " left out " + path);
    }

    /** @return whether NetBird refused a resource because another resource of the account already holds its name */
    public static boolean resourceNameTaken(@NonNull Refused refused) {
        return refused.failure() == Failure.REFUSED && RESOURCE_NAME_TAKEN.matcher(refused.detail()).find();
    }

    /** @return how many devices (peers) the VPN knows, the question a test asks */
    public int devices() {
        return this.getList("/peers").size();
    }

    /** A 2xx answer: whether its body was blank, and its JSON otherwise (null for JSON {@code null}). */
    private record Answer(boolean blank, @Nullable Object json) {
    }

    private @NonNull Answer exchange(@NonNull HttpMethod method, @NonNull String path,
                                     @Nullable Map<String, Object> body) {
        FetchRequest request = new FetchRequest(method, this.base + path, Map.of(),
            body == null ? null : Json.stringify(body).getBytes(StandardCharsets.UTF_8))
            .withHeader("Authorization", "Token " + this.token)
            .withHeader("Accept", "application/json");
        if (body != null) request = request.withHeader("Content-Type", "application/json");
        FetchOutcome.Fetched answered = switch (this.fetcher.fetch(request)) {
            case FetchOutcome.Fetched fetched -> fetched;
            case FetchOutcome.Refused refused -> throw this.refusalOf(refused);
            case FetchOutcome.Redirected redirected -> throw new Refused(Failure.NO_ANSWER,
                "HTTP " + redirected.status() + " to " + redirected.location().getHost());
            case FetchOutcome.Failed failed -> throw new Refused(Failure.NO_ANSWER, failed.reason());
        };
        String text = new String(answered.body(), StandardCharsets.UTF_8);
        int status = answered.status();
        if (status >= 200 && status < 300) {
            if (text.isBlank()) return new Answer(true, null);
            try {
                return new Answer(false, new Dry().parse(text));
            } catch (RuntimeException unreadable) {
                throw new Refused(Failure.NOT_NETBIRD, "HTTP " + status);
            }
        }
        String detail = messageOf(text, status);
        if (status == 401 || status == 403) throw new Refused(Failure.TOKEN_REFUSED, detail);
        if (status == 404) throw new Refused(Failure.NOT_FOUND, detail);
        if (status >= 400 && status < 500) throw new Refused(Failure.REFUSED, detail);
        throw new Refused(Failure.NO_ANSWER, detail);
    }

    /** @return NetBird's own message when the body carries one, else the status */
    private static @NonNull String messageOf(@NonNull String body, int status) {
        try {
            if (!body.isBlank() && new Dry().parse(body) instanceof Map<?, ?> map
                    && map.get("message") instanceof String message && !message.isBlank()) {
                return message.strip();
            }
        } catch (RuntimeException unreadable) {
            // A body that is no JSON says nothing beyond its status.
        }
        return "HTTP " + status;
    }

    /** @return the refusal of an address the guard turned away before anything was sent */
    private @NonNull Refused refusalOf(FetchOutcome.@NonNull Refused refused) {
        if (OutboundUrlGuard.RefusalKind.of(refused.problem()) == OutboundUrlGuard.RefusalKind.POLICY
                && OutboundUrlGuard.awaitsOptIn(HohenheimSettings.Security.VPN_PRIVATE_NETWORKS, this.base)) {
            return new Refused(Failure.PRIVATE_NETWORK,
                HohenheimSettings.Security.VPN_PRIVATE_NETWORKS.configurationPath());
        }
        return new Refused(Failure.NO_ANSWER, refused.reason());
    }
}
