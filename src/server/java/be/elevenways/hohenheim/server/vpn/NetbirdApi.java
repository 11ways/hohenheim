package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.http.HttpMethod;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.net.IpRanges;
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
import java.util.Set;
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
 * host. Only a NetBird ErrorResponse confirms a missing object; a proxy's generic 404 cannot authorize cleanup.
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
        /** A write may have landed even though its final answer was lost. */
        WRITE_UNKNOWN("vpn_failure_write_unknown"),
        INCOMPLETE_POLICY("vpn_failure_incomplete_policy"),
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

    /** @return the objects of a checked list NetBird answered, by their id */
    public static @NonNull Map<String, Map<?, ?>> byId(@NonNull List<?> answered) {
        Map<String, Map<?, ?>> objects = new LinkedHashMap<>();
        for (Object each : answered) {
            Map<?, ?> object = (Map<?, ?>) each;
            objects.put((String) object.get("id"), object);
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
        throw new Refused(Failure.WRITE_UNKNOWN, "POST");
    }

    /** Read the one-time secret only after saving the key's id for cleanup. */
    static @NonNull String setupSecret(@NonNull Map<?, ?> made) {
        if (made.get("key") instanceof String secret && !secret.isBlank()) return secret;
        throw new Refused(Failure.NOT_NETBIRD, "a setup key without its key");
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
            return this.getObject(path);
        } catch (Refused refused) {
            if (refused.failure() != Failure.NOT_FOUND) {
                throw refused;
            }
            return null;
        }
    }

    /**
     * @return the object a POST of {@code body} to {@code path} made, as NetBird answered it
     * @throws Refused when NetBird answered no object there
     */
    public @NonNull Map<?, ?> post(@NonNull String path, @NonNull Map<String, Object> body) {
        if (this.exchange(HttpMethod.POST, path, body).json() instanceof Map<?, ?> made && validItem(path, made)) {
            return made;
        }
        throw new Refused(Failure.WRITE_UNKNOWN, "POST " + path);
    }

    /** @return the parsed answer of a PUT of {@code body} to {@code path} */
    public @NonNull Map<?, ?> put(@NonNull String path, @NonNull Map<String, Object> body) {
        return object(path, this.exchange(HttpMethod.PUT, path, body).json(), Failure.WRITE_UNKNOWN);
    }

    /** Deletes what {@code path} names; any 2xx answer is the deletion, whatever its body says. */
    public void delete(@NonNull String path) {
        this.exchange(HttpMethod.DELETE, path, null);
    }

    /**
     * @return the object a GET of {@code path} answered
     * @throws Refused when NetBird answered no object there
     */
    public @NonNull Map<?, ?> getObject(@NonNull String path) {
        return object(path, this.exchange(HttpMethod.GET, path, null).json(), Failure.NOT_NETBIRD);
    }

    private static @NonNull Map<?, ?> object(@NonNull String path, @Nullable Object value, @NonNull Failure failure) {
        if (value instanceof Map<?, ?> map) {
            if (path.equals(NetbirdSubject.DNS_SETTINGS.path(null, null))) {
                String field = NetbirdSubject.DNS_SETTINGS.fields().getFirst().name();
                if (references(map, field)) return map;
            } else if (path.equals("/instance/version")) {
                if (map.get("management_current_version") instanceof String) return map;
            } else {
                int slash = path.lastIndexOf('/');
                String id = path.substring(slash + 1);
                if (isId(id) && id.equals(map.get("id")) && validItem(path.substring(0, slash), map)) return map;
            }
        }
        throw new Refused(failure, path);
    }

    /**
     * @return the list a GET of {@code path} answered
     * @throws Refused when NetBird answered no list there (null, an object, a blank answer): nothing may be judged from
     *     it
     */
    public @NonNull List<?> getList(@NonNull String path) {
        return checkedList(path, this.exchange(HttpMethod.GET, path, null).json());
    }

    private static @NonNull List<?> checkedList(@NonNull String path, @Nullable Object value) {
        if (!(value instanceof List<?> list)) throw new Refused(Failure.NOT_NETBIRD, "GET " + path);
        for (Object each : list) {
            if (!(each instanceof Map<?, ?> item) || !(item.get("id") instanceof String id)
                    || !isId(id) || !validItem(path, item)) {
                throw new Refused(Failure.NOT_NETBIRD, "GET " + path);
            }
        }
        return list;
    }

    /**
     * Check the members Hohenheim reads, whose absence would otherwise authorize replacement or cleanup.
     *
     * AIDEV-NOTE: only a MISSING field Hohenheim reads refuses an item; extra and unknown fields, and counts that
     * disagree with a list, are NetBird's business (the checks were first measured against FakeNetbird alone).
     */
    private static boolean validItem(@NonNull String collection, @NonNull Map<?, ?> item) {
        if (NetbirdSubject.GROUP.collection(collection)) {
            if (!(item.get("name") instanceof String) || !item.containsKey("peers")) return false;
            Object peers = item.get("peers");
            // A nil Go slice is a group without peers.
            if (peers == null) return true;
            if (!(peers instanceof List<?> members)) return false;
            return members.stream().allMatch(peer -> peer instanceof Map<?, ?> member
                && member.get("id") instanceof String id && isId(id) && member.get("name") instanceof String);
        }
        if (NetbirdSubject.PEER.collection(collection)) {
            return item.get("ip") instanceof String ip && IpRanges.parseLiteral(ip) != null
                && item.get("name") instanceof String;
        }
        if (NetbirdSubject.NETWORK.collection(collection)) {
            return references(item, "routers") && references(item, "resources");
        }
        if (NetbirdSubject.POLICY.collection(collection)) {
            return item.get("enabled") instanceof Boolean && validRules(item.get("rules"), false);
        }
        if (NetbirdSubject.SETUP_KEY.collection(collection)) {
            return item.get("revoked") instanceof Boolean;
        }
        if (NetbirdSubject.NAMESERVER_GROUP.collection(collection)) {
            return item.get("name") instanceof String && references(item, "groups")
                && item.get("nameservers") instanceof List<?> && item.containsKey("domains")
                && (item.get("domains") == null || item.get("domains") instanceof List<?> domains
                    && domains.stream().allMatch(String.class::isInstance));
        }
        if (NetbirdSubject.NETWORK_RESOURCE.collection(collection)) {
            return item.get("address") instanceof String address && !address.isBlank();
        }
        return (NetbirdSubject.ROUTE.collection(collection) || NetbirdSubject.NETWORK_ROUTER.collection(collection))
            && item.get("enabled") instanceof Boolean;
    }

    /** A cached group can be missing even from a nonempty source list, so never copy or reconcile it. */
    static void requireCompletePolicy(@NonNull Map<?, ?> policy) {
        if (!validRules(policy.get("rules"), true)) {
            throw new Refused(Failure.INCOMPLETE_POLICY, String.valueOf(policy.get("id")));
        }
    }

    private static boolean validRules(@Nullable Object value, boolean requireComplete) {
        if (!(value instanceof List<?> rules) || rules.isEmpty()) return false;
        boolean cachedGroups = false;
        for (Object each : rules) {
            if (!(each instanceof Map<?, ?> rule) || !(rule.get("enabled") instanceof Boolean)
                    || !(rule.get("action") instanceof String) || !(rule.get("protocol") instanceof String)) return false;
            Object sources = rule.get("sources");
            Object destinations = rule.get("destinations");
            if (!validSide(destinations, rule.get("destinationResource"))) return false;
            // AIDEV-NOTE: NetBird 0.84.1 toPolicyResponse skips previously cached groups only on the source
            // side, returning a nil slice when every source was already seen in either role.
            if (cachedGroups && rule.get("sourceResource") == null) {
                if (requireComplete) return false;
                if (sources == null && rule.containsKey("sources")) continue;
            }
            if (!validSide(sources, rule.get("sourceResource"))) return false;
            cachedGroups |= sources instanceof List<?> from && !from.isEmpty()
                || destinations instanceof List<?> to && !to.isEmpty();
        }
        return true;
    }

    private static boolean validSide(@Nullable Object groups, @Nullable Object resource) {
        if (resource != null) {
            return resource instanceof Map<?, ?> member && member.get("id") instanceof String id && isId(id)
                && (groups == null || groups instanceof List<?> list && list.isEmpty());
        }
        return groups instanceof List<?> list && !list.isEmpty() && list.stream().allMatch(group -> {
            Object id = group instanceof Map<?, ?> member ? member.get("id") : group;
            return id instanceof String text && isId(text);
        });
    }

    private static boolean references(@NonNull Map<?, ?> item, @NonNull String field) {
        Object value = item.get(field);
        return item.containsKey(field) && (value == null || value instanceof List<?> list
            && list.stream().allMatch(id -> id instanceof String text && isId(text)));
    }

    /**
     * @return the resources of a network; JSON {@code null} is none
     * @throws Refused when NetBird answered no list and no null there
     */
    public @NonNull List<?> getNetworkResources(@NonNull String network) {
        String path = NetbirdSubject.NETWORK_RESOURCE.path(network, null);
        Answer answer = this.exchange(HttpMethod.GET, path, null);
        // AIDEV-NOTE: NetBird answers a network without resources as null, a nil Go slice (measured live 2026-12-07).
        // Only this read takes null as none: on any other list a null would read as "everything gone" and lead the
        // round to remake or delete what stands. A blank body is no JSON at all and stays refused here too.
        if (answer.json() == null && !answer.blank()) return List.of();
        return checkedList(path, answer.json());
    }

    /** A missing list entry cannot authorize recreation until its own endpoint confirms absence. */
    void confirmOmissions(@NonNull String path, @NonNull List<String> stored, @NonNull Set<String> listed) {
        for (String id : stored) {
            confirmOmission(path, id, listed);
        }
    }

    void confirmOmission(@NonNull String path, @Nullable String id, @NonNull Set<String> listed) {
        if (isId(id) && !listed.contains(id)) requireGone(path, path + "/" + id);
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

    /** A final answer: whether its body was blank, and its JSON otherwise (null for JSON {@code null}). */
    private record Answer(boolean blank, @Nullable Object json) {
    }

    private @NonNull Answer exchange(@NonNull HttpMethod method, @NonNull String path,
                                     @Nullable Map<String, Object> body) {
        try {
            return this.request(method, path, body);
        } catch (Refused refused) {
            if (method != HttpMethod.GET && (refused.failure() == Failure.NO_ANSWER
                    || refused.failure() == Failure.NOT_NETBIRD)) {
                throw new Refused(Failure.WRITE_UNKNOWN, method + " " + path);
            }
            throw refused;
        }
    }

    private @NonNull Answer request(@NonNull HttpMethod method, @NonNull String path,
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
        if (status >= 200 && status < 300 && method == HttpMethod.DELETE) {
            // A delete's body is never read: NetBird versions answer {}, nothing or a status object.
            return new Answer(text.isBlank(), null);
        }
        // NetBird 0.83 returns 200 even for creation. Accepted and partial are not final.
        if (status == 200) {
            if (text.isBlank()) return new Answer(true, null);
            try {
                return new Answer(false, new Dry().parseJsonTree(text));
            } catch (RuntimeException unreadable) {
                throw new Refused(Failure.NOT_NETBIRD, "HTTP " + status);
            }
        }
        if (status >= 200 && status < 300) throw new Refused(Failure.NOT_NETBIRD, "HTTP " + status);
        String detail = messageOf(text, status);
        if (status == 401 || status == 403) throw new Refused(Failure.TOKEN_REFUSED, detail);
        if (status == 404) throw new Refused(Failure.NOT_FOUND, detail);
        if (status >= 400 && status < 500) throw new Refused(Failure.REFUSED, detail);
        throw new Refused(Failure.NO_ANSWER, detail);
    }

    /** @return NetBird's own message when the body carries one, else the status */
    private static @NonNull String messageOf(@NonNull String body, int status) {
        try {
            if (!body.isBlank() && new Dry().parseJsonTree(body) instanceof Map<?, ?> map
                    && (status != 404 || Integer.valueOf(status).equals(map.get("code")))
                    && map.get("message") instanceof String message && !message.isBlank()) {
                return message.strip();
            }
        } catch (RuntimeException unreadable) {
            // A body that is no JSON says nothing beyond its status.
        }
        if (status == 404) throw new Refused(Failure.NOT_NETBIRD, "HTTP 404");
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
