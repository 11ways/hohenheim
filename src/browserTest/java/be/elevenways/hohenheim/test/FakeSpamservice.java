package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.SpamserviceInstallationModel;
import be.elevenways.hohenheim.model.SpamserviceUse;
import be.elevenways.hohenheim.server.security.ReputationLookups;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.SpamserviceTransport;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A spam service AT AN ADDRESS in this process (board FO138): its management API answers the one key it accepts
 * ({@link #KEY}) and refuses any other with 401, ensures clients, and holds its word dictionary, its clients, their
 * keys, its samples and reputation in memory, a client, key and sample named by its id or by the code it gives.
 *
 * AIDEV-NOTE: Hohenheim reaches it through its one connection ({@link SpamserviceConnection}) as an operator's choice
 * of "one at an address" stores it; only the dial is this process's plain transport (the connection's
 * {@link SpamserviceConnection#DIALER} seam), because the production guard keeps an address given in the panel off
 * this host. {@link #close()} forgets the choice and puts the dial back.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class FakeSpamservice implements AutoCloseable {

    /** The one key this spam service accepts. */
    public static final String KEY = "fake-spam-service-key";

    /** Every dial Hohenheim made, with the guard it rode, newest last. */
    public static final List<String> GUARDS = new CopyOnWriteArrayList<>();

    private final HttpServer server;
    private volatile String managementApi = "v1";
    private volatile List<Map<String, Object>> refusedFeeds = List.of();
    private final Map<String, Map<String, Object>> words = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> clients = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> keys = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> samples = new ConcurrentHashMap<>();
    /** The external ids Hohenheim ensured a client for, with the key it gave each. */
    private final Map<String, String> ensured = new ConcurrentHashMap<>();
    /** The name Hohenheim last gave each of those clients, by external id. */
    private final Map<String, String> names = new ConcurrentHashMap<>();
    /** Everything it was sent, in order: each request's method, address, headers and body. */
    private final List<String> received = new CopyOnWriteArrayList<>();
    /** Per sample, the score a rescore gives it. */
    private final Map<String, Integer> rescores = new ConcurrentHashMap<>();
    /** Every report this Hohenheim took back, in order. */
    private final List<TakenBack> takenBack = new CopyOnWriteArrayList<>();
    /** The addresses other servers took their reports back about, each with when they said so, in that order. */
    private final List<TakenBack> takenBackElsewhere = new CopyOnWriteArrayList<>();
    /** What other servers still report of an address, by address; a count below zero answers 503 about it. */
    private final Map<String, Reported> reported = new ConcurrentHashMap<>();
    /** Every address whose reputation was asked, in order. */
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private volatile CountDownLatch answersReputationAfter = new CountDownLatch(0);
    private volatile boolean knowsWithdrawals = true;
    private volatile boolean knowsVerdicts = true;
    /** How often it refused to take back one verdict alone. */
    private final AtomicInteger verdictsRefused = new AtomicInteger();
    /** How often it answered that it knows no withdrawals. */
    private final AtomicInteger withdrawalsUnknown = new AtomicInteger();
    /** The keys it accepts: {@link #KEY}, and an own app's it stands in for. */
    private final Set<String> accepted = ConcurrentHashMap.newKeySet();
    /** The addresses it answers for besides its own: an own app's loopback address. */
    private final Set<String> standsInFor = ConcurrentHashMap.newKeySet();
    private SpamserviceConnection.@Nullable Dialer dialer;
    private boolean chosen;

    /** So many events of one type. */
    private record Reported(String type, int count) {
    }

    /**
     * Reports taken back.
     *
     * @param verdict the one verdict they were of, null for everything reported of the address
     * @param at      up to when, or when another server said so
     */
    public record TakenBack(String ip, @Nullable String verdict, long at) {
    }

    private FakeSpamservice(Map<String, HttpHandler> own) throws IOException {
        this.accepted.add(KEY);
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Map<String, HttpHandler> handlers = new LinkedHashMap<>();
        handlers.put("/v1/manage/status", exchange -> answer(exchange, 200, Map.of("status", "ready",
            "service", "spamservice", "management_api", this.managementApi, "checks", Map.of("database", true),
            "refused_feeds", this.refusedFeeds)));
        handlers.put("/v1/clients/ensure", exchange -> {
            String body = body(exchange);
            this.ensured.put(String.valueOf(field(body, "external_id")), String.valueOf(field(body, "key")));
            this.names.put(String.valueOf(field(body, "external_id")), String.valueOf(field(body, "name")));
            this.accepted.add(String.valueOf(field(body, "key")));
            answer(exchange, 200, Map.of("client_id", UUID.randomUUID().toString(),
                "external_id", String.valueOf(field(body, "external_id")), "created", true, "key_added", true));
        });
        handlers.put("/v1/reputation", exchange -> {
            String ip = String.valueOf(field(body(exchange), "ip"));
            this.asked.add(ip);
            held(this.answersReputationAfter);
            Reported of = this.reported.getOrDefault(ip, new Reported("proxy.probe", 0));
            answer(exchange, of.count() < 0 ? 503 : 200, of.count() <= 0
                ? Map.of("ip", "", "score", 0) : Map.of("ip", "", "events", Map.of("window_days", 7, "categories",
                    Map.of(of.type().substring(0, of.type().indexOf('.')), Map.of("count", of.count(), "last_at", 0,
                        "types", Map.of(of.type(), of.count()))))));
        });
        handlers.put("/v1/withdrawals", exchange -> {
            if (!this.knowsWithdrawals) {
                this.withdrawalsUnknown.incrementAndGet();
                answer(exchange, 404, Map.of("error", Map.of("code", "not_found", "message", "No such page")));
            } else if ("GET".equals(exchange.getRequestMethod())) {
                long since = Long.parseLong(query(exchange).getOrDefault("since", "0"));
                answer(exchange, 200, Map.of("withdrawals", this.takenBackElsewhere.stream()
                    .filter(told -> told.at() >= since).map(told -> told.verdict() == null
                        ? Map.of("ip", told.ip(), "at", told.at())
                        : Map.of("ip", told.ip(), "at", told.at(), "verdict", told.verdict())).toList()));
            } else {
                String body = body(exchange);
                String verdict = field(body, "verdict");
                if (verdict != null && !this.knowsVerdicts) {
                    // The service from before verdicts looks for the moment beside the address, and finds none.
                    this.verdictsRefused.incrementAndGet();
                    answer(exchange, 400, Map.of("error", Map.of("code", "invalid_request", "message",
                        "ip (a literal address) and up_to are required")));
                    return;
                }
                this.takenBack.add(new TakenBack(String.valueOf(field(body, "ip")), verdict,
                    Long.parseLong(field(body, "up_to"))));
                answer(exchange, 200, Map.of("withdrawn", true));
            }
        });
        handlers.put("/v1/events", exchange -> answer(exchange, 200, Map.of("accepted", 1)));
        // Its own settings, one per group the settings page words, read as the spam service's settings API answers.
        handlers.put("/v1/manage/settings", exchange -> answer(exchange, 200, Map.of("revision", "r1",
            "settings", List.of(setting("scoring.spam_threshold", "Spam threshold", 50)))));
        handlers.put("/v1/manage/spam-words", this::words);
        handlers.put("/v1/manage/clients", this::clients);
        handlers.put("/v1/manage/keys", this::keys);
        handlers.put("/v1/manage/samples", this::samples);
        handlers.put("/v1/manage/reputation", exchange -> {
            String ip = query(exchange).getOrDefault("ip", "");
            answer(exchange, 200, Map.of("ip", ip, "subnet", ip + "/24", "datasets", Map.of("tor_exit", false),
                "events", Map.of("categories", Map.of("auth_failure", Map.of("count", 3))),
                "positive", Map.of("categories", Map.of())));
        });
        handlers.putAll(own);
        handlers.forEach((path, handler) -> this.server.createContext(path, exchange -> {
            byte[] sent = exchange.getRequestBody().readAllBytes();
            this.received.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                + exchange.getRequestHeaders().entrySet() + " " + new String(sent, StandardCharsets.UTF_8));
            exchange.setStreams(new ByteArrayInputStream(sent), null);
            String given = exchange.getRequestHeaders().getFirst("Authorization");
            if (given == null || !given.startsWith("Bearer ") || !this.accepted.contains(given.substring(7))) {
                answer(exchange, 401, Map.of("error", Map.of("code", "unauthorized", "message", "Unknown key")));
                return;
            }
            handler.handle(exchange);
        }));
        this.server.start();
    }

    private static void held(CountDownLatch gate) throws IOException {
        try {
            gate.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
            throw new InterruptedIOException("the fake spam service was stopped while it held its answer");
        }
    }

    /**
     * @return the spam service answering, chosen as the one at its address with its key and connected, its own
     *         handlers answering the paths they name instead of the fake's
     */
    public static FakeSpamservice start(Map<String, HttpHandler> own) throws IOException {
        FakeSpamservice fake = serving(own);
        try {
            fake.choose();
        } catch (RuntimeException failed) {
            fake.close();
            throw failed;
        }
        return fake;
    }

    /** @return the spam service answering at its address, which no Hohenheim has chosen yet; its dial installed */
    public static FakeSpamservice serving(Map<String, HttpHandler> own) throws IOException {
        FakeSpamservice fake = new FakeSpamservice(own);
        fake.dialer = SpamserviceConnection.DIALER.installed();
        SpamserviceConnection.DIALER.install((guard, method, url, headers, body, timeoutMs) -> {
            GUARDS.add(url + " " + guard);
            String reached = url;
            for (String address : fake.standsInFor) {
                if (url.startsWith(address + "/")) {
                    reached = fake.address() + url.substring(address.length());
                }
            }
            return SpamserviceTransport.PLAIN.exchange(method, reached, headers, body, timeoutMs);
        });
        return fake;
    }

    /** @return the address it answers at */
    public String address() {
        return "http://127.0.0.1:" + this.server.getAddress().getPort();
    }

    /** Makes it speak an older management API ("v0"), or the current one again. */
    /** Says from now on that the source of this database refuses it. */
    public void isRefused(String feed, int status) {
        this.refusedFeeds = List.of(Map.of("name", feed, "status", status, "since", "2026-12-31T21:31:00Z"));
    }

    public void speaks(String managementApi) {
        this.managementApi = managementApi;
    }

    /** @return the external ids Hohenheim ensured a client for, each with the key it gave */
    public Map<String, String> ensured() {
        return this.ensured;
    }

    /**
     * Answers as the spam service an own app runs: a dial to {@code address} reaches this one, which accepts
     * {@code key}, as the app's container would on its loopback port.
     */
    public void standsInFor(String address, String key) {
        this.standsInFor.add(address);
        this.accepted.add(key);
    }

    /** @return every report this Hohenheim took back, in order */
    public List<TakenBack> takenBack() {
        return this.takenBack;
    }

    /** Has it know withdrawals, or answer 404 as one from before them does. */
    public void knowsWithdrawals(boolean knows) {
        this.knowsWithdrawals = knows;
    }

    /** Has it take back one verdict alone, or refuse that as one from before verdicts does. */
    public void knowsVerdicts(boolean knows) {
        this.knowsVerdicts = knows;
    }

    /** @return how often it refused to take back one verdict alone */
    public int verdictsRefused() {
        return this.verdictsRefused.get();
    }

    /** @return how often it answered that it knows no withdrawals */
    public int withdrawalsUnknown() {
        return this.withdrawalsUnknown.get();
    }

    /** Says another server took its reports about an address back; {@code left} probes are still reported by others. */
    public void takenBackElsewhere(String ip, int left) {
        this.takenBackElsewhere.add(new TakenBack(ip, null, Now.millis()));
        this.reports(ip, left);
    }

    /** Says another server took one verdict about an address back; nothing is said of what is still reported. */
    public void takenBackElsewhere(String ip, String verdict) {
        this.takenBackElsewhere.add(new TakenBack(ip, verdict, Now.millis()));
    }

    /** Has it answer that others report so many probes of an address; 503 for a number below zero. */
    public void reports(String ip, int probes) {
        this.reports(ip, "proxy.probe", probes);
    }

    /** Has it answer that so many events of a type were reported of an address, by whichever of its clients. */
    public void reports(String ip, String type, int count) {
        this.reported.put(ip, new Reported(type, count));
    }

    /** @return every address whose reputation was asked, in order */
    public List<String> asked() {
        return this.asked;
    }

    /** Holds every answer about a reputation back until the gate opens, as a slow spam service does. */
    public void answersReputationAfter(CountDownLatch gate) {
        this.answersReputationAfter = gate;
    }

    /** Stops answering for good: every later dial finds nothing at the address. */
    public void stopAnswering() {
        this.server.stop(0);
    }

    /** Refuses every key from now on with 401, as a spam service whose key was revoked does. */
    public void refusesEveryKey() {
        this.accepted.clear();
    }

    /** Stores it as the spam service this Hohenheim uses, as a Save of "one at an address" does, and connects. */
    public void choose() {
        SpamserviceInstallationModel installations = Models.get(SpamserviceInstallationModel.class);
        Row row = installations.installation();
        if (row == null) {
            row = installations.createEmptyRow();
            row.set(SpamserviceInstallationModel.ID, SpamserviceInstallationModel.SINGLETON_ID);
        }
        row.set(SpamserviceInstallationModel.USE, SpamserviceUse.ADDRESS.token());
        row.set(SpamserviceInstallationModel.ADDRESS, address());
        row.set(SpamserviceInstallationModel.KEY, KEY);
        row.set(SpamserviceInstallationModel.KEY_SET_AT, Now.instant());
        installations.save(row);
        this.chosen = true;
        SpamserviceConnection.get().reconnect().join();
        if (SpamserviceConnection.get().client() == null) {
            throw new IllegalStateException("The fake spam service was not connected: "
                + SpamserviceConnection.get().snapshot().lastFailure());
        }
        ReputationLookups.forget();
    }

    /** @return the names its clients made by Hohenheim have by now, by external id */
    public Map<String, String> names() {
        return this.names;
    }

    /** @return everything it was sent, whole: each request's method, address, headers and body */
    public List<String> received() {
        return this.received;
    }

    /** @return the dictionary as the service holds it: per entry id, its word, score, language and leet */
    public Map<String, Map<String, Object>> words() {
        return this.words;
    }

    /** @return the clients as the service holds them, per id: their code and settings */
    public Map<String, Map<String, Object>> clients() {
        return this.clients;
    }

    /** @return the keys as the service holds them, per id: their code, client, name and whether they are active */
    public Map<String, Map<String, Object>> keys() {
        return this.keys;
    }

    /** @return the samples as the service holds them, per id: their code, verdict, score and confirmation */
    public Map<String, Map<String, Object>> samples() {
        return this.samples;
    }

    /**
     * Adds an unconfirmed sample the service checked, scoring {@code score} now and {@code rescored} once scored again.
     *
     * @return its code
     */
    public String sample(String ip, int score, int rescored) {
        String id = UUID.randomUUID().toString();
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("id", id);
        sample.put("code", "SPS" + (this.samples.size() + 1));
        sample.put("client_id", null);
        sample.put("ip", ip);
        sample.put("spam", score > 50);
        sample.put("score", score);
        sample.put("confirmed", false);
        sample.put("flags", "");
        sample.put("languages", "eng");
        sample.put("created_at", null);
        sample.put("updated_at", null);
        this.samples.put(id, sample);
        this.rescores.put(id, rescored);
        return String.valueOf(sample.get("code"));
    }

    /** Forgets the choice (none is set again), lets go of the connection, puts the dial back and stops. */
    @Override
    public void close() {
        try {
            if (this.chosen) {
                forget();
            }
        } finally {
            SpamserviceConnection.DIALER.restoreInstalled(this.dialer);
            this.server.stop(0);
        }
    }

    /** Sets no spam service on this Hohenheim, as "Stop using it" does, and lets go of the connection. */
    public static void forget() {
        Row row = Models.get(SpamserviceInstallationModel.class).installation();
        if (row != null) {
            row.set(SpamserviceInstallationModel.USE, null);
            row.set(SpamserviceInstallationModel.ADDRESS, null);
            row.set(SpamserviceInstallationModel.KEY, null);
            row.set(SpamserviceInstallationModel.KEY_SET_AT, null);
            row.set(SpamserviceInstallationModel.INSTANCE_ID, null);
            Models.get(SpamserviceInstallationModel.class).save(row);
        }
        SpamserviceConnection.get().reconnect().join();
    }

    /** The dictionary's list (its q a word match), create, read, change and delete. */
    private void words(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String id = path.length() > "/v1/manage/spam-words/".length() ? path.substring(path.lastIndexOf('/') + 1)
            : null;
        String method = exchange.getRequestMethod();
        if (id == null && "GET".equals(method)) {
            String q = query(exchange).getOrDefault("q", "");
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> entry : this.words.values()) {
                if (String.valueOf(entry.get("word")).contains(q)) items.add(entry);
            }
            answer(exchange, 200, Map.of("items", items, "page", 1, "page_size", 100, "total", items.size()));
        } else if (id == null && "POST".equals(method)) {
            String created = UUID.randomUUID().toString();
            this.words.put(created, entry(created, body(exchange)));
            answer(exchange, 201, Map.of("id", created));
        } else if ("PATCH".equals(method) && this.words.containsKey(id)) {
            this.words.put(id, entry(id, body(exchange)));
            answer(exchange, 200, this.words.get(id));
        } else if ("DELETE".equals(method) && this.words.remove(id) != null) {
            answer(exchange, 200, Map.of());
        } else if ("GET".equals(method) && this.words.containsKey(id)) {
            answer(exchange, 200, this.words.get(id));
        } else {
            answer(exchange, 404, Map.of("error", Map.of("code", "not_found", "message", "No such word")));
        }
    }

    /**
     * A client's create, read by id or code, and change; its keys' create under it, by its id or code; the clients'
     * and a client's keys' lists, one page of every record.
     */
    private void clients(HttpExchange exchange) throws IOException {
        List<String> path = segments(exchange, "/v1/manage/clients");
        String method = exchange.getRequestMethod();
        if (path.isEmpty() && "GET".equals(method)) {
            page(exchange, List.copyOf(this.clients.values()));
            return;
        }
        if (path.isEmpty() && "POST".equals(method)) {
            String id = UUID.randomUUID().toString();
            Map<String, Object> client = new LinkedHashMap<>();
            client.put("id", id);
            client.put("code", "SPC" + (this.clients.size() + 1));
            client.put("external_id", null);
            client.put("provisioned_by_client_id", null);
            client.put("created_at", null);
            client.put("updated_at", null);
            settings(client, body(exchange), 1);
            this.clients.put(id, client);
            answer(exchange, 201, client);
            return;
        }
        Map<String, Object> client = path.isEmpty() ? null : named(this.clients, path.getFirst());
        if (client == null) {
            answer(exchange, 404, Map.of("error", Map.of("code", "client_not_found", "message", "No such client")));
        } else if (path.size() == 2 && "keys".equals(path.get(1)) && "GET".equals(method)) {
            page(exchange, this.keys.values().stream().filter(key -> client.get("id").equals(key.get("client_id")))
                .toList());
        } else if (path.size() == 1 && "GET".equals(method)) {
            answer(exchange, 200, client);
        } else if (path.size() == 1 && "PUT".equals(method)) {
            settings(client, body(exchange), Integer.parseInt(String.valueOf(client.get("revision")).substring(1)) + 1);
            answer(exchange, 200, client);
        } else if (path.size() == 1 && "DELETE".equals(method)) {
            // As the service's own ManagementService.deleteClient: one that made clients of its own stays.
            boolean owns = this.clients.values().stream()
                .anyMatch(each -> client.get("id").equals(each.get("provisioned_by_client_id")));
            if (owns) {
                answer(exchange, 409, Map.of("error", Map.of("code", "client_owns_provisioned_clients", "message",
                    "A provisioner with owned clients cannot be deleted")));
                return;
            }
            this.clients.remove(String.valueOf(client.get("id")));
            answer(exchange, 200, client);
        } else if (path.size() == 2 && "keys".equals(path.get(1)) && "POST".equals(method)) {
            String body = body(exchange);
            String given = field(body, "key");
            String id = UUID.randomUUID().toString();
            Map<String, Object> key = new LinkedHashMap<>();
            key.put("id", id);
            key.put("code", "SPK" + (this.keys.size() + 1));
            key.put("client_id", client.get("id"));
            key.put("name", field(body, "name"));
            key.put("active", true);
            key.put("last_used", null);
            key.put("created_at", null);
            this.keys.put(id, key);
            Map<String, Object> created = new LinkedHashMap<>(key);
            created.put("key", given != null ? given : "spamkey_" + UUID.randomUUID().toString().replace("-", ""));
            created.put("generated", given == null);
            answer(exchange, 201, created);
        } else {
            answer(exchange, 405, Map.of("error", Map.of("code", "method_not_allowed", "message", method)));
        }
    }

    /** A key's read by id or code, its rename and turning on or off, and its revoke. */
    private void keys(HttpExchange exchange) throws IOException {
        List<String> path = segments(exchange, "/v1/manage/keys");
        Map<String, Object> key = path.size() == 1 ? named(this.keys, path.getFirst()) : null;
        String method = exchange.getRequestMethod();
        if (key == null) {
            answer(exchange, 404, Map.of("error", Map.of("code", "key_not_found", "message", "No such key")));
            return;
        }
        if ("PATCH".equals(method)) {
            String body = body(exchange);
            String name = field(body, "name");
            String active = field(body, "active");
            if (name != null) key.put("name", name);
            if (active != null) key.put("active", Boolean.parseBoolean(active));
        } else if ("DELETE".equals(method)) {
            key.put("active", false);
        }
        answer(exchange, 200, key);
    }

    /** A sample's read by id or code, its verdicts and its rescore, which a confirmed sample refuses; their list. */
    private void samples(HttpExchange exchange) throws IOException {
        List<String> path = segments(exchange, "/v1/manage/samples");
        if (path.isEmpty() && "GET".equals(exchange.getRequestMethod())) {
            String owner = query(exchange).get("client_id");
            page(exchange, this.samples.values().stream().filter(sample -> owner == null || owner.isEmpty()
                || owner.equals(sample.get("client_id"))).toList());
            return;
        }
        Map<String, Object> sample = path.isEmpty() ? null : named(this.samples, path.getFirst());
        if (sample == null) {
            answer(exchange, 404, Map.of("error", Map.of("code", "sample_not_found", "message", "No such sample")));
            return;
        }
        String action = path.size() == 2 ? path.get(1) : "";
        if ("rescore".equals(action) && Boolean.TRUE.equals(sample.get("confirmed"))) {
            answer(exchange, 409, Map.of("error", Map.of("code", "sample_frozen",
                "message", "Confirmed samples cannot be rescored")));
            return;
        }
        switch (action) {
            case "mark-spam" -> {
                sample.put("spam", true);
                sample.put("confirmed", true);
            }
            case "mark-ham" -> {
                sample.put("spam", false);
                sample.put("confirmed", true);
            }
            case "rescore" -> sample.put("score", this.rescores.get(String.valueOf(sample.get("id"))));
            default -> { }
        }
        Map<String, Object> detail = new LinkedHashMap<>(sample);
        detail.put("useragent", null);
        detail.put("heuristic_score", sample.get("score"));
        detail.put("threshold", 50);
        detail.put("confirmed_origin", null);
        detail.put("location", Map.of());
        detail.put("asn", Map.of());
        detail.put("properties", List.of());
        detail.put("breakdown", List.of());
        answer(exchange, 200, detail);
    }

    /** Answers every record as the one page of a list. */
    private static void page(HttpExchange exchange, List<Map<String, Object>> records) throws IOException {
        answer(exchange, 200, Map.of("items", records, "page", 1, "page_size", Math.max(1, records.size()),
            "total", records.size()));
    }

    /** Writes a client write's settings over the client, at its next revision. */
    private static void settings(Map<String, Object> client, String body, int revision) {
        client.put("name", field(body, "name"));
        for (String flag : List.of("enabled", "trusted", "provisioner", "manager", "decision_stage", "remember_checks")) {
            client.put(flag, Boolean.parseBoolean(field(body, flag)));
        }
        client.put("allowed_languages", field(body, "allowed_languages"));
        client.put("spam_threshold", Integer.valueOf(field(body, "spam_threshold")));
        for (String rate : List.of("check_limit", "decide_limit", "teach_limit")) {
            client.put(rate, Integer.valueOf(field(body, rate)));
        }
        String limit = field(body, "reputation_limit");
        client.put("reputation_limit", limit == null ? null : Integer.valueOf(limit));
        client.put("notes", field(body, "notes"));
        client.put("revision", "r" + revision);
    }

    /** @return the record an id or a code names, null for none */
    private static Map<String, Object> named(Map<String, Map<String, Object>> records, String idOrCode) {
        Map<String, Object> byId = records.get(idOrCode);
        if (byId != null) return byId;
        for (Map<String, Object> record : records.values()) {
            if (idOrCode.equals(record.get("code"))) return record;
        }
        return null;
    }

    /** @return the decoded path segments after {@code base} */
    private static List<String> segments(HttpExchange exchange, String base) {
        String rest = exchange.getRequestURI().getPath().substring(base.length());
        List<String> segments = new ArrayList<>();
        for (String segment : rest.split("/")) {
            if (!segment.isEmpty()) segments.add(URLDecoder.decode(segment, StandardCharsets.UTF_8));
        }
        return segments;
    }

    /** @return a dictionary entry of the fields a word write sent */
    private static Map<String, Object> entry(String id, String body) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", id);
        entry.put("word", field(body, "word"));
        entry.put("score", Integer.valueOf(field(body, "score")));
        String language = field(body, "language");
        if (language != null) entry.put("language", language);
        entry.put("leet", Boolean.parseBoolean(field(body, "leet")));
        return entry;
    }

    /** @return one whole-number setting of its own, configured at its default, as its settings API lists it */
    private static Map<String, Object> setting(String path, String label, int value) {
        Map<String, Object> setting = new LinkedHashMap<>();
        setting.put("path", path);
        setting.put("label", label);
        setting.put("type", "integer");
        setting.put("secret", false);
        setting.put("multiline", false);
        setting.put("filesystem_path", false);
        setting.put("restart_required", false);
        setting.put("configured", false);
        setting.put("readonly", false);
        setting.put("value", value);
        setting.put("has_secret", false);
        setting.put("default_value", value);
        return setting;
    }

    /** @return the value of a flat JSON body's member, unquoted; null for a missing or null one */
    private static String field(String body, String name) {
        Matcher matcher = Pattern.compile("\"" + name + "\"\\s*:\\s*(\"((?:[^\"\\\\]|\\\\.)*)\"|[^,}\\s]+)")
            .matcher(body);
        if (!matcher.find()) return null;
        if (matcher.group(2) != null) return matcher.group(2);
        return "null".equals(matcher.group(1)) ? null : matcher.group(1);
    }

    private static String body(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> query = new HashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) return query;
        for (String pair : raw.split("&")) {
            int at = pair.indexOf('=');
            if (at > 0) {
                query.put(pair.substring(0, at), URLDecoder.decode(pair.substring(at + 1), StandardCharsets.UTF_8));
            }
        }
        return query;
    }

    private static void answer(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
        exchange.close();
    }
}
