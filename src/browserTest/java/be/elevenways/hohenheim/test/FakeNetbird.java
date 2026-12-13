package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.OutboundTlsStub;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A NetBird management server in this process, over TLS at {@link #ADDRESS}: its REST API under {@code /api} answers the one
 * token it accepts with the objects it holds, each recorded in the shape NetBird's OpenAPI document (v0.83.2)
 * declares for that answer (a group's peers as PeerMinimum, a rule's sources as GroupMinimum, a setup key with its
 * key), refuses any other token with 401, and keeps every request it was sent.
 *
 * AIDEV-NOTE: an error answers {@code {"message": ..., "code": ...}}, as NetBird's ErrorResponse does (its message
 * lower-cased). Three answers are NetBird's own: a resource name is unique across every network of the account (a
 * second one refused 422 "resource with name ... already exists", measured live on 2026-12-07), a network without
 * resources answers its resource list as JSON {@code null}, Go's nil slice (measured the same day), and a nameserver
 * group's name is unique and at most 40 characters, on a make and a change alike (management's validateNSGroupName,
 * refused as an invalid argument, 422).
 *
 * AIDEV-NOTE: the same API also answers in plain HTTP on {@link #plainPort()}, for a forked server's TLS relay to
 * reach it: a child JVM trusts only its own outbound fixture's certificates.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class FakeNetbird implements AutoCloseable {

    /** The address an operator gives Hohenheim; the outbound fixture routes its host here. */
    public static final String HOST = "vpn.example.test";
    public static final String ADDRESS = "https://" + HOST + ":33073";

    /** The one token it accepts. */
    public static final String TOKEN = "nbp_FakeNetbirdToken0000000000000000000";

    public static final String PEER_ONE = "cs1peer0000000000001";
    public static final String PEER_TWO = "cs1peer0000000000002";
    public static final String GROUP_ALL = "cs1grp00000000000001";
    public static final String POLICY = "cs1pol00000000000001";
    public static final String NETWORK = "cs1net00000000000001";
    public static final String RESOURCE = "cs1res00000000000001";
    public static final String ROUTER = "cs1rtr00000000000001";
    public static final String SETUP_KEY = "cs1key00000000000001";
    /** The secret of the setup key: never in any answer of Hohenheim's. */
    public static final String SETUP_KEY_SECRET = "A616097E-FCF0-48FA-9354-CA4A61142761";

    private boolean closed;

    /** One request as it arrived. */
    public record Request(String method, String path, String authorization, Object body) {
    }

    private final HttpsServer server;
    private final HttpServer plain;
    private final OutboundTlsStub route;
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    /** Per collection path (under /api), its objects by id. */
    private final Map<String, Map<String, Map<String, Object>>> collections = new LinkedHashMap<>();
    private final Map<String, Object> dnsSettings = new LinkedHashMap<>();
    private final AtomicInteger made = new AtomicInteger();
    private volatile String accepted = TOKEN;
    private volatile boolean somethingElse;
    /** Per path, what a GET of it answers instead of its collection, a 200 holding no list (null: a blank 200). */
    private final Map<String, Optional<Object>> insteadOf = new ConcurrentHashMap<>();

    private final AtomicReference<Runnable> duringPeers = new AtomicReference<>();
    private record Reply(int status, Object body) {}
    private final Map<String, Reply> nextReply = new ConcurrentHashMap<>();

    /** Replace the response after the provider has processed the request, including any write. */
    void replyOnce(String method, String path, int status, Object body) {
        this.nextReply.put(method + " " + path, new Reply(status, body));
    }

    private FakeNetbird(String host) throws IOException {
        this.server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.route = OutboundFixture.routeTls(host, this.server.getAddress().getPort());
        this.server.setHttpsConfigurator(new HttpsConfigurator(this.route.serverContext()));
        this.server.createContext("/api/", this::handle);
        this.server.start();
        this.plain = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.plain.createContext("/api/", this::handle);
        this.plain.start();
        this.seed();
    }

    public static FakeNetbird start() throws IOException {
        return start(HOST);
    }

    static FakeNetbird start(String host) throws IOException {
        return new FakeNetbird(host);
    }

    /** Runs a competing save while the caller waits for the next device list. */
    void duringNextPeers(Runnable work) {
        this.duringPeers.set(work);
    }

    /** @return the loopback port the same API answers on in plain HTTP */
    public int plainPort() {
        return this.plain.getAddress().getPort();
    }

    /** Adds a device to the VPN, in the group All. */
    public void addPeer(String id, String name, String ip) {
        put("/peers", peer(id, name, ip, true, minimum(GROUP_ALL, "All")));
    }

    /** Takes a device out of the VPN. */
    public void removePeer(String id) {
        remove("/peers", id);
    }

    /** Deletes this object of a collection, as if an operator deleted it in the VPN's own panel. */
    public void remove(String collection, String id) {
        this.collections.get(collection).remove(id);
    }

    /** Holds this object in a collection, as if an operator made it in the VPN's own panel. */
    public void hold(String collection, Map<String, Object> value) {
        put(collection, value);
    }

    /** @return the objects a collection holds */
    public List<Map<String, Object>> heldIn(String collection) {
        return new ArrayList<>(this.collections.getOrDefault(collection, Map.of()).values());
    }

    /** @return every request it was sent, oldest first */
    public List<Request> requests() {
        return List.copyOf(this.requests);
    }

    /** @return the last request of this method and path */
    public Request last(String method, String path) {
        for (int at = this.requests.size() - 1; at >= 0; at--) {
            Request request = this.requests.get(at);
            if (request.method().equals(method) && request.path().equals(path)) return request;
        }
        throw new AssertionError("no " + method + " " + path + " among " + this.requests);
    }

    /** From now on it accepts this token alone. */
    public void accept(String token) {
        this.accepted = token;
    }

    /** From now on it answers every accepted request with a 200 web page, as something that is not NetBird would. */
    void answerAsSomethingElse(boolean answering) {
        this.somethingElse = answering;
    }

    /** From now on a GET of {@code path} answers 200 with this instead of its list; null answers a blank 200. */
    public void answerInstead(String path, Object answered) {
        this.insteadOf.put(path, Optional.ofNullable(answered));
    }

    /** From now on a GET of {@code path} answers its list again. */
    public void answerTruly(String path) {
        this.insteadOf.remove(path);
    }

    /** @return the object this collection holds under this id, null for none */
    public Map<String, Object> held(String collection, String id) {
        return this.collections.getOrDefault(collection, Map.of()).get(id);
    }

    @Override
    public synchronized void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.server.stop(0);
        this.plain.stop(0);
        this.route.close();
    }

    private void seed() {
        Map<String, Object> groupAll = minimum(GROUP_ALL, "All");
        put("/peers", peer(PEER_ONE, "lambik-laptop", "100.92.0.1", true, groupAll));
        put("/peers", peer(PEER_TWO, "kumulus-phone", "100.92.0.2", false, groupAll));
        Map<String, Object> group = object("id", GROUP_ALL, "name", "All", "peers_count", 2, "resources_count", 0,
            "issued", "api", "peers", List.of(object("id", PEER_ONE, "name", "lambik-laptop"),
                object("id", PEER_TWO, "name", "kumulus-phone")), "resources", List.of());
        put("/groups", group);
        put("/policies", object("id", POLICY, "name", "Default", "description", "This is a default rule",
            "enabled", true, "source_posture_checks", List.of(), "rules", List.of(object("id", POLICY,
                "name", "Default", "description", "This is a default rule", "enabled", true, "action", "accept",
                "bidirectional", true, "protocol", "all", "ports", List.of(), "sources", List.of(groupAll),
                "destinations", List.of(groupAll)))));
        put("/networks", object("id", NETWORK, "name", "Office", "description", "The office LAN",
            "routers", List.of(ROUTER), "routing_peers_count", 1, "resources", List.of(RESOURCE),
            "policies", List.of(POLICY)));
        put("/networks/" + NETWORK + "/resources", object("id", RESOURCE, "type", "subnet", "name", "Office LAN",
            "description", "", "address", "192.168.10.0/24", "enabled", true, "groups", List.of(groupAll)));
        put("/networks/" + NETWORK + "/routers", object("id", ROUTER, "peer", PEER_ONE, "metric", 9999,
            "masquerade", true, "enabled", true));
        put("/setup-keys", object("id", SETUP_KEY, "name", "Servers", "expires", "2027-01-01T00:00:00Z",
            "type", "reusable", "valid", true, "revoked", false, "used_times", 3, "last_used",
            "2026-12-01T10:00:00Z", "state", "valid", "auto_groups", List.of(GROUP_ALL),
            "updated_at", "2026-11-01T10:00:00Z", "usage_limit", 0, "ephemeral", false,
            "allow_extra_dns_labels", false, "key", SETUP_KEY_SECRET));
        this.collections.put("/routes", new LinkedHashMap<>());
        this.collections.put("/dns/nameservers", new LinkedHashMap<>());
        this.dnsSettings.put("disabled_management_groups", List.of());
    }

    private static Map<String, Object> peer(String id, String name, String ip, boolean connected,
                                            Map<String, Object> group) {
        return object("id", id, "name", name, "created_at", "2026-11-01T10:00:00Z", "ip", ip,
            "connection_ip", "203.0.113.7:51820", "connected", connected, "last_seen", "2026-12-06T10:00:00Z",
            "os", "Linux", "kernel_version", "6.12", "geoname_id", 2800866, "version", "0.36.0",
            "groups", List.of(group), "ssh_enabled", false, "user_id", "google-oauth2|1", "hostname", name,
            "ui_version", "0.36.0", "dns_label", name + ".netbird.cloud", "login_expiration_enabled", true,
            "login_expired", false, "last_login", "2026-12-01T10:00:00Z", "inactivity_expiration_enabled", false,
            "approval_required", false, "country_code", "BE", "city_name", "Gent", "serial_number", "",
            "extra_dns_labels", List.of(), "ephemeral", false, "accessible_peers_count", 1);
    }

    private static Map<String, Object> minimum(String id, String name) {
        return object("id", id, "name", name, "peers_count", 2, "resources_count", 0, "issued", "api");
    }

    private void put(String collection, Map<String, Object> value) {
        this.collections.computeIfAbsent(collection, key -> new LinkedHashMap<>())
            .put(String.valueOf(value.get("id")), value);
    }

    /** POST and PUT accept peer ids but return PeerMinimum objects. */
    private void applyRequest(String collection, Map<String, Object> stored, Map<String, Object> asked) {
        stored.putAll(asked);
        if (collection.equals("/groups")) {
            groupPeers(stored, asked.get("peers") instanceof List<?> peers ? peers : List.of());
        }
    }

    void groupPeers(Map<String, Object> stored, List<?> peers) {
        List<Object> members = new ArrayList<>();
        for (Object peer : peers) {
            Map<String, Object> device = held("/peers", String.valueOf(peer));
            members.add(object("id", peer, "name", device == null ? "" : device.get("name")));
        }
        stored.put("peers", members);
        stored.put("peers_count", members.size());
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath().substring("/api".length());
        String text = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Object body = text.isBlank() ? null : new Dry().parse(text);
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        this.requests.add(new Request(method, path, authorization, body));
        if ("GET".equals(method) && "/peers".equals(path)) {
            Runnable work = this.duringPeers.getAndSet(null);
            if (work != null) {
                work.run();
            }
        }
        if (!("Token " + this.accepted).equals(authorization)) {
            answer(exchange, 401, object("message", "token invalid", "code", 401));
            return;
        }
        if (this.somethingElse) {
            byte[] page = "<html><body>Welcome</body></html>".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html");
            exchange.sendResponseHeaders(200, page.length);
            try (var output = exchange.getResponseBody()) {
                output.write(page);
            }
            exchange.close();
            return;
        }
        Optional<Object> instead = method.equals("GET") ? this.insteadOf.get(path) : null;
        if (instead != null) {
            answer(exchange, 200, instead.orElse(null));
            return;
        }
        if (path.equals("/dns/settings")) {
            if (method.equals("PUT")) this.dnsSettings.putAll(asMap(body));
            answer(exchange, 200, this.dnsSettings);
            return;
        }
        if (path.equals("/networks/routers")) {
            answer(exchange, 200, new ArrayList<>(this.collections.get("/networks/" + NETWORK + "/routers")
                .values()));
            return;
        }
        Map<String, Map<String, Object>> collection = this.collections.get(path);
        if (collection != null) {
            if (method.equals("GET")) {
                if (collection.isEmpty() && path.startsWith("/networks/") && path.endsWith("/resources")) {
                    answerNull(exchange);
                    return;
                }
                answer(exchange, 200, new ArrayList<>(collection.values()));
            } else if (method.equals("POST")) {
                Map<String, Object> asked = asMap(body);
                if ("bad".equals(asked.get("network"))) {
                    answer(exchange, 400, object("message", "invalid Prefix", "code", 400));
                    return;
                }
                if (path.startsWith("/networks/") && path.endsWith("/resources") && resourceNamed(asked.get("name"))) {
                    answer(exchange, 422, object("message", ("resource with name " + asked.get("name")
                        + " already exists").toLowerCase(Locale.ROOT), "code", 422));
                    return;
                }
                String refusedName = path.equals("/dns/nameservers") ? nameserverRefusal(asked.get("name"), null)
                    : null;
                if (refusedName != null) {
                    answer(exchange, 422, object("message", refusedName, "code", 422));
                    return;
                }
                Map<String, Object> stored = new LinkedHashMap<>();
                String id = String.format("cs1new%014d", this.made.incrementAndGet());
                stored.put("id", id);
                applyRequest(path, stored, asked);
                if (path.equals("/setup-keys")) {
                    // NetBird shows a key once, in the answer that made it.
                    stored.put("key", "B1B" + id.toUpperCase());
                    stored.put("revoked", false);
                } else if (path.equals("/networks")) {
                    stored.put("resources", new ArrayList<>());
                    stored.put("routers", new ArrayList<>());
                    this.collections.put("/networks/" + id + "/resources", new LinkedHashMap<>());
                    this.collections.put("/networks/" + id + "/routers", new LinkedHashMap<>());
                } else if (path.startsWith("/networks/") && (path.endsWith("/resources")
                        || path.endsWith("/routers"))) {
                    listOf(path).add(id);
                }
                collection.put(id, stored);
                answer(exchange, 200, stored);
            } else {
                answer(exchange, 405, object("message", "method not allowed", "code", 405));
            }
            return;
        }
        int slash = path.lastIndexOf('/');
        Map<String, Map<String, Object>> parent = this.collections.get(path.substring(0, slash));
        String id = path.substring(slash + 1);
        Map<String, Object> held = parent == null ? null : parent.get(id);
        if (held == null) {
            answer(exchange, 404, object("message", "not found", "code", 404));
            return;
        }
        switch (method) {
            case "GET" -> answer(exchange, 200, held);
            case "PUT" -> {
                Map<String, Object> changed = new LinkedHashMap<>(held);
                applyRequest(path.substring(0, slash), changed, asMap(body));
                String refusedName = path.substring(0, slash).equals("/dns/nameservers")
                    ? nameserverRefusal(changed.get("name"), id) : null;
                if (refusedName != null) {
                    answer(exchange, 422, object("message", refusedName, "code", 422));
                    return;
                }
                parent.put(id, changed);
                answer(exchange, 200, changed);
            }
            case "DELETE" -> {
                parent.remove(id);
                String parentPath = path.substring(0, slash);
                if (parentPath.equals("/networks")) {
                    // NetBird deletes a network's resources and routers with it.
                    this.collections.remove(path + "/resources");
                    this.collections.remove(path + "/routers");
                } else if (parentPath.startsWith("/networks/")) {
                    listOf(parentPath).remove(id);
                }
                answer(exchange, 200, Map.of());
            }
            default -> answer(exchange, 405, object("message", "method not allowed", "code", 405));
        }
    }

    /** @return whether any network of the account holds a resource of this name */
    private boolean resourceNamed(Object name) {
        for (Map.Entry<String, Map<String, Map<String, Object>>> collection : this.collections.entrySet()) {
            if (collection.getKey().startsWith("/networks/") && collection.getKey().endsWith("/resources")
                    && collection.getValue().values().stream().anyMatch(one -> Objects.equals(one.get("name"), name))) {
                return true;
            }
        }
        return false;
    }

    /** @return why NetBird refuses this name for a nameserver group other than {@code self}, null when it takes it */
    private String nameserverRefusal(Object name, String self) {
        if (!(name instanceof String text) || text.isEmpty() || text.codePointCount(0, text.length()) > 40) {
            return "nameserver group name should be between 1 and 40";
        }
        for (Map<String, Object> group : this.collections.get("/dns/nameservers").values()) {
            if (text.equals(group.get("name")) && !Objects.equals(group.get("id"), self)) {
                return ("nameserver group with name " + text + " already exist").toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    /** @return the list of ids a network keeps of the resources or the routers under this collection path */
    @SuppressWarnings("unchecked")
    private List<Object> listOf(String nested) {
        String[] parts = nested.split("/");
        Map<String, Object> network = this.collections.get("/networks").get(parts[2]);
        Object ids = network.get(parts[3]);
        if (!(ids instanceof ArrayList<?>)) {
            ids = new ArrayList<>(ids instanceof List<?> list ? list : List.of());
            network.put(parts[3], ids);
        }
        return (List<Object>) ids;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object body) {
        return body instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    public static Map<String, Object> object(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int at = 0; at + 1 < pairs.length; at += 2) map.put((String) pairs[at], pairs[at + 1]);
        return map;
    }

    private void answer(HttpExchange exchange, int status, Object body) throws IOException {
        Reply reply = this.nextReply.remove(exchange.getRequestMethod() + " "
            + exchange.getRequestURI().getPath().substring("/api".length()));
        if (reply != null) {
            status = reply.status();
            body = reply.body();
        }
        byte[] bytes = body == null && reply == null ? new byte[0] : Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        }
        exchange.close();
    }

    /** Answers 200 with the JSON literal null, as NetBird does for a list it holds nothing of. */
    private static void answerNull(HttpExchange exchange) throws IOException {
        byte[] bytes = "null".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
        exchange.close();
    }
}
