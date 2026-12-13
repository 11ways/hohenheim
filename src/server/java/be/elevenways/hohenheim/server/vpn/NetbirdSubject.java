package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static be.elevenways.hohenheim.server.vpn.NetbirdField.Use.GIVEN;
import static be.elevenways.hohenheim.server.vpn.NetbirdField.Use.OPTIONAL;
import static be.elevenways.hohenheim.server.vpn.NetbirdField.Use.REQUIRED;

/**
 * THE vocabulary of what Hohenheim's tools reach in the VPN: each kind of thing NetBird's API (0.83) keeps, its path,
 * what may be done to it there, the members its requests take, and the facts a list names.
 *
 * AIDEV-NOTE: every path, member, required flag and shape here is NetBird's OpenAPI document's
 * (shared/management/http/api/openapi.yml at v0.83.2), never a guess; a member it marks required is REQUIRED. A setup
 * key is never made by a tool: NetBird answers a new key's secret once, and Hohenheim never answers a made key, so it
 * is made in the VPN's own panel. A peer is only ever joined by its own client, never made here; the DNS settings are
 * one object without an id. A new member of the vocabulary is one declaration below: the tools, their arguments and
 * their operations all read {@link #all()}.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class NetbirdSubject {

    private static final Map<String, NetbirdSubject> ALL = new LinkedHashMap<>();

    /** A port range of a policy rule. */
    private static final NetbirdShape PORT_RANGES = NetbirdShape.objects("start", NetbirdShape.WHOLE,
        "end", NetbirdShape.WHOLE);

    /** A resource a group holds or a rule applies to: its id and its type. */
    private static final NetbirdShape RESOURCE = NetbirdShape.object("id", NetbirdShape.TEXT,
        "type", NetbirdShape.choice("host", "subnet", "domain", "peer"));

    /** A policy's rules as PolicyRuleUpdate declares them. */
    private static final NetbirdShape RULES = NetbirdShape.objects(
        "id", NetbirdShape.TEXT,
        "name", NetbirdShape.TEXT,
        "description", NetbirdShape.TEXT,
        "enabled", NetbirdShape.FLAG,
        "action", NetbirdShape.choice("accept", "drop"),
        "bidirectional", NetbirdShape.FLAG,
        "protocol", NetbirdShape.choice("all", "tcp", "udp", "icmp", "netbird-ssh"),
        "ports", NetbirdShape.TEXTS,
        "port_ranges", PORT_RANGES,
        "authorized_groups", NetbirdShape.USERS_BY_GROUP,
        "sources", NetbirdShape.IDS,
        "sourceResource", RESOURCE,
        "destinations", NetbirdShape.IDS,
        "destinationResource", RESOURCE);

    /** A nameserver group's servers as Nameserver declares them. */
    private static final NetbirdShape NAMESERVERS = NetbirdShape.objects("ip", NetbirdShape.TEXT,
        "ns_type", NetbirdShape.choice("udp"), "port", NetbirdShape.WHOLE);

    public static final NetbirdSubject PEER = new NetbirdSubject("peer", "/peers", false, false, true, false,
        List.of("name", "ip", "connected", "hostname", "os", "dns_label", "groups"), Set.of(),
        new NetbirdField("name", NetbirdShape.TEXT, REQUIRED),
        new NetbirdField("ssh_enabled", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("login_expiration_enabled", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("inactivity_expiration_enabled", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("approval_required", NetbirdShape.FLAG, OPTIONAL),
        new NetbirdField("ip", NetbirdShape.TEXT, GIVEN),
        new NetbirdField("ipv6", NetbirdShape.TEXT, GIVEN));

    public static final NetbirdSubject GROUP = new NetbirdSubject("group", "/groups", false, true, true, false,
        List.of("name", "peers_count", "resources_count", "issued"), Set.of(),
        new NetbirdField("name", NetbirdShape.TEXT, REQUIRED),
        new NetbirdField("peers", NetbirdShape.IDS, OPTIONAL),
        new NetbirdField("resources", RESOURCE.listed(), OPTIONAL));

    public static final NetbirdSubject POLICY = new NetbirdSubject("policy", "/policies", false, true, true, false,
        List.of("name", "enabled", "description"), Set.of(),
        new NetbirdField("name", NetbirdShape.TEXT, REQUIRED),
        new NetbirdField("description", NetbirdShape.TEXT, OPTIONAL),
        new NetbirdField("enabled", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("source_posture_checks", NetbirdShape.TEXTS, OPTIONAL),
        new NetbirdField("rules", RULES, REQUIRED));

    public static final NetbirdSubject ROUTE = new NetbirdSubject("route", "/routes", false, true, true, false,
        List.of("network_id", "network", "domains", "enabled", "description"), Set.of(),
        new NetbirdField("description", NetbirdShape.TEXT, REQUIRED),
        new NetbirdField("network_id", "route_name", NetbirdShape.TEXT, REQUIRED),
        new NetbirdField("enabled", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("peer", NetbirdShape.TEXT, OPTIONAL),
        new NetbirdField("peer_groups", NetbirdShape.IDS, OPTIONAL),
        new NetbirdField("network", NetbirdShape.TEXT, OPTIONAL),
        new NetbirdField("domains", NetbirdShape.TEXTS, OPTIONAL),
        new NetbirdField("metric", NetbirdShape.WHOLE, REQUIRED),
        new NetbirdField("masquerade", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("groups", NetbirdShape.IDS, REQUIRED),
        new NetbirdField("keep_route", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("access_control_groups", NetbirdShape.IDS, OPTIONAL),
        new NetbirdField("skip_auto_apply", NetbirdShape.FLAG, OPTIONAL));

    public static final NetbirdSubject NETWORK = new NetbirdSubject("network", "/networks", false, true, true, false,
        List.of("name", "description", "routing_peers_count"), Set.of(),
        new NetbirdField("name", NetbirdShape.TEXT, REQUIRED),
        new NetbirdField("description", NetbirdShape.TEXT, OPTIONAL));

    public static final NetbirdSubject NETWORK_RESOURCE = new NetbirdSubject("network_resource", "/resources", true,
        true, true, false, List.of("name", "address", "type", "enabled", "groups"), Set.of(),
        new NetbirdField("name", NetbirdShape.TEXT, REQUIRED),
        new NetbirdField("description", NetbirdShape.TEXT, OPTIONAL),
        new NetbirdField("address", NetbirdShape.TEXT, REQUIRED),
        new NetbirdField("enabled", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("groups", NetbirdShape.IDS, REQUIRED));

    public static final NetbirdSubject NETWORK_ROUTER = new NetbirdSubject("network_router", "/routers", true, true,
        true, false, List.of("peer", "peer_groups", "metric", "masquerade", "enabled"), Set.of(),
        new NetbirdField("peer", NetbirdShape.TEXT, OPTIONAL),
        new NetbirdField("peer_groups", NetbirdShape.IDS, OPTIONAL),
        new NetbirdField("metric", NetbirdShape.WHOLE, REQUIRED),
        new NetbirdField("masquerade", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("enabled", NetbirdShape.FLAG, REQUIRED));

    public static final NetbirdSubject SETUP_KEY = new NetbirdSubject("setup_key", "/setup-keys", false, false, true,
        false, List.of("name", "type", "state", "valid", "revoked", "used_times", "usage_limit", "expires",
            "auto_groups"), Set.of("key"),
        new NetbirdField("revoked", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("auto_groups", NetbirdShape.IDS, REQUIRED));

    public static final NetbirdSubject NAMESERVER_GROUP = new NetbirdSubject("nameserver_group", "/dns/nameservers",
        false, true, true, false, List.of("name", "primary", "domains", "enabled", "nameservers"), Set.of(),
        new NetbirdField("name", NetbirdShape.TEXT, REQUIRED),
        new NetbirdField("description", NetbirdShape.TEXT, REQUIRED),
        new NetbirdField("nameservers", NAMESERVERS, REQUIRED),
        new NetbirdField("enabled", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("groups", NetbirdShape.IDS, REQUIRED),
        new NetbirdField("primary", NetbirdShape.FLAG, REQUIRED),
        new NetbirdField("domains", NetbirdShape.TEXTS, REQUIRED),
        new NetbirdField("search_domains_enabled", NetbirdShape.FLAG, REQUIRED));

    public static final NetbirdSubject DNS_SETTINGS = new NetbirdSubject("dns_settings", "/dns/settings", false,
        false, false, true, List.of("disabled_management_groups"), Set.of(),
        new NetbirdField("disabled_management_groups", "dns_unmanaged_groups", NetbirdShape.IDS,
            REQUIRED));

    private final String token;
    private final String path;
    private final boolean nested;
    private final boolean creates;
    private final boolean deletes;
    private final boolean single;
    private final List<String> listFacts;
    private final Set<String> hidden;
    private final List<NetbirdField> fields;

    /**
     * @param path      the collection's path under {@code /api}, under {@code /networks/{id}} for a nested one
     * @param nested    whether it lives in one network
     * @param creates   whether a tool may make one
     * @param deletes   whether a tool may delete one
     * @param single    whether it is one object without an id
     * @param listFacts the members a list names beside each id
     * @param hidden    the members no answer ever names
     */
    private NetbirdSubject(@NonNull String token, @NonNull String path, boolean nested, boolean creates,
                           boolean deletes, boolean single, @NonNull List<String> listFacts,
                           @NonNull Set<String> hidden, @NonNull NetbirdField @NonNull ... fields) {
        this.token = token;
        this.path = path;
        this.nested = nested;
        this.creates = creates;
        this.deletes = deletes;
        this.single = single;
        this.listFacts = List.copyOf(listFacts);
        this.hidden = Set.copyOf(hidden);
        this.fields = List.of(fields);
        if (ALL.putIfAbsent(token, this) != null) {
            throw new IllegalStateException("The VPN subject '" + token + "' is declared twice");
        }
    }

    /** @return every subject, in declaration order */
    public static @NonNull List<NetbirdSubject> all() {
        return List.copyOf(ALL.values());
    }

    /** @return the subject of this token, null for none */
    public static @Nullable NetbirdSubject find(@Nullable String token) {
        return token == null ? null : ALL.get(token);
    }

    /** @return the value of a tool's {@code about} naming it */
    public @NonNull String token() {
        return this.token;
    }

    /** @return its name in an answer's words */
    public @NonNull Microcopy noun() {
        return HohenheimMicrocopy.VPN.of("vpn_subject_" + this.token);
    }

    public boolean nested() {
        return this.nested;
    }

    public boolean creates() {
        return this.creates;
    }

    public boolean deletes() {
        return this.deletes;
    }

    /** @return whether it is one object without an id (the DNS settings) */
    public boolean single() {
        return this.single;
    }

    /** @return the members its requests take */
    public @NonNull List<NetbirdField> fields() {
        return this.fields;
    }

    /**
     * @param network the network it lives in, for a nested subject
     * @param id      the one asked, null for the collection
     * @return its path under {@code /api}; a nested one without a network is every network's (routers only)
     */
    public @NonNull String path(@Nullable String network, @Nullable String id) {
        String base = this.nested && network != null ? "/networks/" + network + this.path
            : this.nested ? "/networks" + this.path : this.path;
        return id == null ? base : base + "/" + id;
    }

    boolean collection(@NonNull String candidate) {
        return this.nested ? candidate.startsWith("/networks/") && candidate.endsWith(this.path)
            : candidate.equals(this.path);
    }

    /** @return whether its list can be read without naming a network (every network's routers at once) */
    public boolean listsAcrossNetworks() {
        return this == NETWORK_ROUTER;
    }

    /**
     * @param given the members a call gave, by name
     * @return the body a create sends
     * @throws IllegalArgumentException naming the arguments of the required members not given, comma-separated
     */
    public @NonNull Map<String, Object> createBody(@NonNull Map<String, Object> given) {
        List<String> missing = new ArrayList<>();
        Map<String, Object> body = new LinkedHashMap<>();
        for (NetbirdField field : this.fields) {
            Object value = given.get(field.name());
            if (value != null) {
                body.put(field.name(), value);
            } else if (field.use() == REQUIRED) {
                missing.add(field.argument());
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(String.join(", ", missing));
        }
        return body;
    }

    /**
     * @param current the object as NetBird answered it
     * @param given   the members a call gave, by name
     * @return the body a change sends: every member as it stands, the given ones replaced
     */
    public @NonNull Map<String, Object> changeBody(@NonNull Map<?, ?> current, @NonNull Map<String, Object> given) {
        if (this == POLICY && !given.containsKey("rules")) NetbirdApi.requireCompletePolicy(current);
        Map<String, Object> body = new LinkedHashMap<>();
        for (NetbirdField field : this.fields) {
            Object value = given.containsKey(field.name()) ? given.get(field.name())
                : field.use() == GIVEN ? null : field.shape().requestFrom(current.get(field.name()));
            if (value != null) body.put(field.name(), value);
        }
        return body;
    }

    /** @return the lines a list answers: per object its id, then its list facts */
    public @NonNull List<String> listLines(@NonNull List<?> list) {
        List<String> lines = new ArrayList<>();
        for (Object item : list) {
            Map<?, ?> map = (Map<?, ?>) item;
            List<String> facts = new ArrayList<>();
            for (String fact : this.listFacts) {
                Object value = map.get(fact);
                if (value != null) facts.add(fact + "=" + text(value));
            }
            lines.add(map.get("id") + ": " + String.join("; ", facts));
        }
        return lines;
    }

    /** @return the lines a read answers: every member NetBird answered but the hidden ones, one per line */
    public @NonNull List<String> readLines(@NonNull Map<?, ?> answered) {
        List<String> lines = new ArrayList<>();
        answered.forEach((name, value) -> {
            if (!this.hidden.contains(String.valueOf(name)) && value != null) {
                lines.add(name + ": " + text(value));
            }
        });
        return lines;
    }

    /** @return the object without its hidden members, as a change's answer reads it */
    public @NonNull Map<String, Object> shown(@NonNull Map<?, ?> answered) {
        Map<String, Object> shown = new LinkedHashMap<>();
        answered.forEach((name, value) -> {
            if (!this.hidden.contains(String.valueOf(name))) shown.put(String.valueOf(name), value);
        });
        return Collections.unmodifiableMap(shown);
    }

    /** @return a value as an answer line writes it: a referenced object by its name or id */
    private static @NonNull String text(@NonNull Object value) {
        if (value instanceof List<?> list) {
            List<String> items = new ArrayList<>();
            for (Object item : list) items.add(item == null ? "" : text(item));
            return "[" + String.join(", ", items) + "]";
        }
        if (value instanceof Map<?, ?> map) {
            Object named = map.get("name") != null ? map.get("name") : map.get("id");
            if (named != null && map.containsKey("id") && !Objects.equals(named, map.get("id"))) {
                return named + " (" + map.get("id") + ")";
            }
            if (named != null) return String.valueOf(named);
            List<String> members = new ArrayList<>();
            map.forEach((name, member) -> members.add(name + "=" + (member == null ? "" : text(member))));
            return "{" + String.join(", ", members) + "}";
        }
        return String.valueOf(value);
    }

    @Override
    public @NonNull String toString() {
        return this.token;
    }
}
