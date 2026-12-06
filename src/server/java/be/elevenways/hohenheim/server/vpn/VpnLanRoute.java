package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import static be.elevenways.hohenheim.server.vpn.NetbirdApi.body;
import static be.elevenways.hohenheim.server.vpn.NetbirdApi.madeId;

/**
 * THE one home of a server that routes its local network into the VPN as a NetBird device of its own: the client
 * installed on it through its helper (the {@code netbird} program of {@link ServerPrograms}, then the helper's
 * {@code vpn-route} arm), and in the VPN a group for it, a one-off setup key enrolling it, a network with a resource per
 * range and the group as its masquerading router, and an access policy per resource from the groups named; switched
 * off or moved to another server, exactly those are deleted by the ids NetBird gave them and the client is removed.
 *
 * AIDEV-NOTE: nothing is installed on a server or asked of the VPN while no server is chosen and nothing is held: the
 * choice ships off. Before anything is written for a server that must enroll, its helper is asked whether it does the
 * vpn-route verb, so a server without it is refused in words with nothing made. Rounds run on the way ins' runner and
 * under the VPN's one write lock (VpnWayIns.keepAll), after a save and every minute; a round while the VPN refuses the
 * token changes nothing. The design of 2026-12-05 kept the server's own client out of Hohenheim; the cutover brief
 * VR1 (2026-12-06) brought it in, for the server replacing kumulus, whose client routed the whole office network.
 *
 * AIDEV-NOTE: a server is enrolled only when its device is not in Hohenheim's group in the VPN (or the client is
 * enrolled on another server): the minute's round otherwise touches no server. The setup key is one-off, never
 * ephemeral: a routing peer that is off for a restart must not be deleted by the VPN.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VpnLanRoute {

    /**
     * The NetBird client version a routing server runs: the helper's {@code NETBIRD_VERSION} and the way-in app's
     * image both (PrivilegedHelperDriftTest binds the helper's).
     */
    public static final String CLIENT_VERSION = "0.84.1";

    /** NetBird's own Debian repository, the helper's {@code NETBIRD_REPOSITORY}. */
    public static final String REPOSITORY = "https://pkgs.netbird.io/debian";

    /** The fingerprint of NetBird's repository key, the helper's {@code NETBIRD_FINGERPRINT}. */
    public static final String FINGERPRINT = "EFE37DF047DF7CCDF1FC54FA83F79AD029778355";

    /** The server choice that switches the route off. */
    public static final String NONE = "none";

    /** How long the helper may take to enroll the client, and to remove it. */
    private static final long UP_SECONDS = 180;
    private static final long DOWN_SECONDS = 720;

    /** How long a setup key Hohenheim makes stays usable: one enrollment, within a day. */
    private static final int KEY_SECONDS = 86_400;

    private VpnLanRoute() {
    }

    /**
     * The routing server's choice as given to a save.
     *
     * @param server the server's name, {@link #NONE} (or blank) for none, null to keep it
     * @param ranges the ranges, comma or space separated, null to keep them (or, with a server given, its own network)
     * @param groups the VPN's groups that may reach them, by name, comma separated, null to keep them (or, with a server
     *               given, none)
     */
    public record Choice(@Nullable String server, @Nullable String ranges, @Nullable String groups) {
    }

    /** A choice judged: the values to store, each column given only when the choice set it. */
    public static final class Chosen {

        private final Map<StringField, String> texts = new LinkedHashMap<>();
        private boolean serverGiven;
        private @Nullable Integer server;

        /** @return whether the stored row changed */
        boolean applyTo(@NonNull Row row) {
            boolean changed = false;
            if (this.serverGiven && !Objects.equals(row.get(VpnConnectionModel.LAN_SERVER), this.server)) {
                row.set(VpnConnectionModel.LAN_SERVER, this.server);
                changed = true;
            }
            for (Map.Entry<StringField, String> text : this.texts.entrySet()) {
                if (!Objects.equals(row.get(text.getKey()), text.getValue())) {
                    row.set(text.getKey(), text.getValue());
                    changed = true;
                }
            }
            return changed;
        }
    }

    /** Why a round of the routing server did not finish, each with the words its line says it in. */
    public enum Trouble {

        /** The server chosen is gone from Hohenheim. */
        SERVER_GONE,
        /** Its helper does not do the vpn-route verb yet. */
        HELPER_OLDER,
        /** It has no helper. */
        HELPER_MISSING,
        /** Its shell did not answer the helper's probe. */
        SERVER_SILENT,
        /** The client could not be installed. */
        INSTALL_FAILED,
        /** The helper refused or failed vpn-route. */
        HOST_REFUSED,
        /** Its local network could not be read. */
        LOCAL_NETWORK_UNREAD,
        /** The VPN refused or did not answer. */
        VPN_REFUSED,
        /** A group named is not in the VPN. */
        GROUP_UNKNOWN;

        /** @return the token stored for it */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return the member stored as {@code token}, null for none or one no longer declared */
        static @Nullable Trouble ofToken(@Nullable String token) {
            for (Trouble trouble : values()) {
                if (trouble.token().equals(token)) {
                    return trouble;
                }
            }
            return null;
        }

        /** @return its words, for the server named and with the detail it was met with */
        @NonNull Microcopy words(@NonNull String server, @NonNull String detail) {
            return HohenheimMicrocopy.VPN.of("vpn_lan_trouble_" + this.token()).withArg("server", server)
                .withArg("detail", detail).withArg("needed", PrivilegedHelper.Verb.VPN_ROUTE.since());
        }
    }

    /** A round that met trouble. */
    private static final class Met extends RuntimeException {

        private final Trouble trouble;
        private final String detail;

        Met(@NonNull Trouble trouble, @NonNull String detail) {
            super(trouble + ": " + detail, null, false, false);
            this.trouble = trouble;
            this.detail = detail;
        }
    }

    // -- the choice --------------------------------------------------------------------------------------------------

    /** @return the servers a choice offers, by name, after the choice of none */
    public static @NonNull List<FieldOption<String>> serverOptions() {
        List<FieldOption<String>> options = new ArrayList<>();
        options.add(FieldOption.of(NONE, HohenheimMicrocopy.VPN.of("vpn_lan_server_none")));
        for (Row server : Models.get(HostModel.class).find().all()) {
            String name = server.get(HostModel.NAME);
            options.add(FieldOption.of(name, Microcopy.literal(ServerPrograms.nameOf(server))));
        }
        return options;
    }

    /**
     * Judges a choice before anything is stored: the server known, each range an IPv4 block, each group one the VPN
     * holds.
     *
     * @throws Violations naming the field and what is wrong with it
     * @throws NetbirdApi.Refused when the VPN did not answer the groups asked of it
     */
    static @NonNull Chosen judge(@NonNull Choice choice, @NonNull NetbirdApi api) {
        Chosen chosen = new Chosen();
        boolean given = choice.server() != null;
        if (given) {
            chosen.serverGiven = true;
            String name = Objects.requireNonNull(choice.server()).strip();
            if (!name.isEmpty() && !NONE.equals(name)) {
                Row server = Models.get(HostModel.class).findByName(name);
                if (server == null) {
                    throw Violations.ofField("lan_server", name,
                        HohenheimMicrocopy.VPN.of("vpn_lan_server_unknown").withArg("server", name));
                }
                chosen.server = server.get(HostModel.ID);
            }
        }
        if (given || choice.ranges() != null) {
            chosen.texts.put(VpnConnectionModel.LAN_RANGES, joined(rangesGiven(choice.ranges())));
        }
        if (given || choice.groups() != null) {
            List<String> groups = words(choice.groups(), ",");
            if (!groups.isEmpty()) {
                Map<String, Map<?, ?>> known = NetbirdApi.byId(api.getList("/groups"));
                for (String group : groups) {
                    if (groupId(known, group) == null) {
                        throw Violations.ofField("lan_groups", choice.groups(),
                            HohenheimMicrocopy.VPN.of("vpn_lan_group_unknown").withArg("group", group));
                    }
                }
            }
            chosen.texts.put(VpnConnectionModel.LAN_GROUPS, joined(groups));
        }
        return chosen;
    }

    /** @return the ranges given, each as its block; none for none given */
    private static @NonNull List<String> rangesGiven(@Nullable String text) {
        List<String> ranges = new ArrayList<>();
        for (String word : words(text, "[,\\s]+")) {
            IpRanges.Range range = AccessRuleModel.parseNetwork(word);
            if (range == null || range.network().length != 4 || range.prefixLength() < 8) {
                throw Violations.ofField("lan_ranges", text,
                    HohenheimMicrocopy.VPN.of("vpn_lan_range_invalid").withArg("range", word));
            }
            String block = IpLiterals.cidr(range);
            if (!ranges.contains(block)) {
                ranges.add(block);
            }
        }
        return ranges;
    }

    // -- what the rest of Hohenheim reads -----------------------------------------------------------------------------

    /** @return whether the stored connection has this server route its local network into the VPN */
    public static boolean routes(@NonNull Row server) {
        Row connection = VpnConnections.stored();
        return connection != null
            && Objects.equals(connection.get(VpnConnectionModel.LAN_SERVER), server.get(HostModel.ID));
    }

    /** @return the name a server's client has in the VPN */
    public static @NonNull String peerNameOf(@NonNull Row server) {
        String slug = SlugText.slugify(String.valueOf((Object) server.get(HostModel.NAME)));
        String name = "hohenheim-" + (slug.isEmpty() ? String.valueOf((Object) server.get(HostModel.ID)) : slug);
        name = name.length() > 63 ? name.substring(0, 63) : name;
        while (name.endsWith("-")) {
            name = name.substring(0, name.length() - 1);
        }
        return name;
    }

    /** @return the VPN page's lines on the routing server: off, on with its device, who may reach it, its trouble */
    public static @NonNull List<Microcopy> pageLines() {
        List<Microcopy> lines = new ArrayList<>();
        Row connection = VpnConnections.stored();
        if (connection == null) {
            return lines;
        }
        Integer chosen = connection.get(VpnConnectionModel.LAN_SERVER);
        Integer enrolled = connection.get(VpnConnectionModel.LAN_ENROLLED_ON);
        if (chosen == null) {
            if (enrolled == null && !holdsAny(connection)) {
                lines.add(HohenheimMicrocopy.VPN.of("vpn_lan_off"));
            } else {
                lines.add(HohenheimMicrocopy.VPN.of("vpn_lan_leaving_line").withArg("server", serverName(enrolled)));
            }
        } else {
            List<String> ranges = words(connection.get(VpnConnectionModel.LAN_RANGES), ",");
            Microcopy routed = ranges.isEmpty() ? HohenheimMicrocopy.VPN.of("vpn_lan_own_network")
                : Microcopy.list(ranges.stream().map(Microcopy::literal).toList(), ListStyle.CONJUNCTION);
            String peer = connection.get(VpnConnectionModel.LAN_PEER);
            lines.add(Objects.equals(enrolled, chosen) && peer != null
                ? HohenheimMicrocopy.VPN.of("vpn_lan_on_line").withArg("server", serverName(chosen))
                    .withArg("ranges", routed).withArg("peer", peer)
                : HohenheimMicrocopy.VPN.of("vpn_lan_pending_line").withArg("server", serverName(chosen))
                    .withArg("ranges", routed));
            List<String> groups = words(connection.get(VpnConnectionModel.LAN_GROUPS), ",");
            lines.add(groups.isEmpty() ? HohenheimMicrocopy.VPN.of("vpn_lan_groups_none")
                : HohenheimMicrocopy.VPN.of("vpn_lan_groups_line").withArg("count", groups.size())
                    .withArg("groups", Microcopy.list(groups.stream().map(Microcopy::literal).toList(),
                        ListStyle.CONJUNCTION)));
        }
        Trouble trouble = Trouble.ofToken(connection.get(VpnConnectionModel.LAN_TROUBLE));
        Instant at = connection.get(VpnConnectionModel.LAN_TROUBLE_AT);
        if (trouble != null && at != null) {
            Integer about = chosen != null ? chosen : enrolled;
            lines.add(HohenheimMicrocopy.VPN.of("vpn_lan_trouble_line").withArg("at", at)
                .withArg("words", trouble.words(serverName(about),
                    Objects.requireNonNullElse(connection.get(VpnConnectionModel.LAN_TROUBLE_DETAIL), ""))));
        }
        return lines;
    }

    // -- rounds ---------------------------------------------------------------------------------------------------------

    /**
     * Keeps the routing server as the connection says: enrolled with its objects in the VPN while one is chosen, taken
     * down and its objects deleted while none is (or another is). Held by the caller under VpnNameserverGroup.WRITES.
     */
    static void keep() {
        Row connection = VpnConnections.stored();
        if (connection == null || connection.get(VpnConnectionModel.REFUSED_SINCE) != null) {
            return;
        }
        Integer chosen = connection.get(VpnConnectionModel.LAN_SERVER);
        Integer enrolled = connection.get(VpnConnectionModel.LAN_ENROLLED_ON);
        if (chosen == null && enrolled == null && !holdsAny(connection)) {
            return;
        }
        try {
            if (chosen == null || (enrolled != null && !enrolled.equals(chosen))) {
                takeDown(connection);
            }
            if (chosen != null) {
                keepUp(connection, chosen);
            }
            met(connection, null, "");
        } catch (Met met) {
            Blast.log("VPN: the routing server was not kept -", met.getMessage());
            met(connection, met.trouble, met.detail);
        } catch (Violations unanswered) {
            Blast.log("VPN: the routing server was not kept -", unanswered.getMessage());
            met(connection, Trouble.VPN_REFUSED, unanswered.getMessage());
        }
    }

    /** Deletes what was made in the VPN, the policies first and the group last, then takes the client off its server. */
    private static void takeDown(@NonNull Row connection) {
        if (holdsAny(connection)) {
            VpnConnections.call(api -> {
                closeObjects(api, connection);
                return null;
            });
        }
        Integer enrolled = connection.get(VpnConnectionModel.LAN_ENROLLED_ON);
        if (enrolled == null) {
            return;
        }
        Row server = Models.get(HostModel.class).findById(enrolled);
        if (server != null) {
            HostShell shell = HostShell.forHost(server);
            HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.VPN_ROUTE,
                "down"), DOWN_SECONDS);
            if (!result.ok()) {
                throw new Met(Trouble.HOST_REFUSED, PrivilegedHelper.saidBy(result.text()));
            }
        }
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_ENROLLED_ON, null);
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_PEER, null);
    }

    /** Deletes every object Hohenheim made for the routing server, by its id, each id forgotten once it is gone. */
    private static void closeObjects(@NonNull NetbirdApi api, @NonNull Row connection) {
        for (String policy : words(connection.get(VpnConnectionModel.LAN_POLICIES), ",")) {
            if (NetbirdApi.isId(policy)) {
                api.deleteGone("/policies/" + policy);
            }
        }
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_POLICIES, null);
        String network = connection.get(VpnConnectionModel.LAN_NETWORK);
        if (NetbirdApi.isId(network)) {
            // NetBird deletes a network's resources and routers with it (measured on 0.84.1).
            api.deleteGone("/networks/" + network);
        }
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_NETWORK, null);
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_RESOURCES, null);
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_ROUTER, null);
        // The key goes before its group: NetBird refuses to delete a group a setup key still names (measured).
        String key = connection.get(VpnConnectionModel.LAN_SETUP_KEY);
        if (NetbirdApi.isId(key)) {
            api.deleteGone("/setup-keys/" + key);
        }
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_SETUP_KEY, null);
        String group = connection.get(VpnConnectionModel.LAN_GROUP);
        if (NetbirdApi.isId(group)) {
            String peer = connection.get(VpnConnectionModel.LAN_PEER);
            if (api.getGone("/groups/" + group) instanceof Map<?, ?> standing && peer != null) {
                // Only the routing server's own device goes: the peer of that group carrying the name Hohenheim gave.
                String id = peerIn(standing, peer);
                if (id != null) {
                    api.deleteGone("/peers/" + id);
                }
            }
            api.deleteGone("/groups/" + group);
        }
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_GROUP, null);
    }

    /** Makes what is missing of the chosen server's objects in the VPN, and enrolls it where its device is not there. */
    private static void keepUp(@NonNull Row connection, int chosen) {
        Row server = Models.get(HostModel.class).findById(chosen);
        if (server == null) {
            throw new Met(Trouble.SERVER_GONE, String.valueOf(chosen));
        }
        String named = "Hohenheim " + ServerPrograms.nameOf(server) + " local network";
        String peerName = peerNameOf(server);
        HostShell shell = HostShell.forHost(server);
        VpnConnections.call(api -> {
            VpnWayIns.Lists lists = VpnWayIns.Lists.read(api);
            List<String> sources = new ArrayList<>();
            for (String name : words(connection.get(VpnConnectionModel.LAN_GROUPS), ",")) {
                String id = groupId(lists.groups(), name);
                if (id == null) {
                    throw new Met(Trouble.GROUP_UNKNOWN, name);
                }
                sources.add(id);
            }
            String group = connection.get(VpnConnectionModel.LAN_GROUP);
            Map<?, ?> standingGroup = group == null ? null : lists.groups().get(group);
            boolean enroll = !Objects.equals(connection.get(VpnConnectionModel.LAN_ENROLLED_ON), chosen)
                || standingGroup == null || peerIn(standingGroup, peerName) == null;
            if (enroll) {
                // Asked before anything is written: a server whose helper cannot enroll it gets nothing in the VPN.
                requireHelper(shell);
                install(shell);
            }
            List<String> ranges = rangesOf(connection, shell);
            boolean newGroup = false;
            if (standingGroup == null) {
                group = madeId(api.post("/groups", body("name", named + " router")));
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_GROUP, group);
                newGroup = true;
            }
            String network = connection.get(VpnConnectionModel.LAN_NETWORK);
            Map<?, ?> standing = network == null ? null : lists.networks().get(network);
            if (standing == null) {
                network = madeId(api.post("/networks", body("name", named, "description",
                    "Kept by Hohenheim: the local network of " + ServerPrograms.nameOf(server)
                        + " through its own NetBird client")));
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_NETWORK, network);
                standing = Map.of();
            }
            List<String> resources = keepResources(api, connection, network, standing, ranges);
            String router = connection.get(VpnConnectionModel.LAN_ROUTER);
            List<String> routers = NetbirdApi.ids(standing.get("routers"));
            if (newGroup || !routers.contains(router)) {
                if (router != null && routers.contains(router)) {
                    api.deleteGone("/networks/" + network + "/routers/" + router);
                }
                router = madeId(api.post("/networks/" + network + "/routers", body("peer_groups", List.of(group),
                    "metric", 9999, "masquerade", true, "enabled", true)));
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_ROUTER, router);
            }
            keepPolicies(api, lists, connection, named, resources, sources);
            if (enroll) {
                String key = connection.get(VpnConnectionModel.LAN_SETUP_KEY);
                if (key != null && lists.keys().contains(key)) {
                    api.deleteGone("/setup-keys/" + key);
                }
                Map<?, ?> made = api.post("/setup-keys", body("name", named + " router", "type", "one-off",
                    "expires_in", KEY_SECONDS, "auto_groups", List.of(group), "usage_limit", 1, "ephemeral", false));
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_SETUP_KEY, madeId(made));
                if (!(made.get("key") instanceof String secret) || secret.isBlank()) {
                    throw new NetbirdApi.Refused(NetbirdApi.Failure.NOT_NETBIRD, "a setup key without its key");
                }
                up(shell, VpnWayIns.management(connection), peerName, secret);
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_ENROLLED_ON, chosen);
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_PEER, peerName);
            }
            return null;
        });
    }

    /**
     * Keeps one resource per range in the network, each by the id stored, and deletes one whose range is no longer
     * asked.
     *
     * @return the ids of the resources, in the order of the ranges
     */
    private static @NonNull List<String> keepResources(@NonNull NetbirdApi api, @NonNull Row connection,
                                                       @NonNull String network, @NonNull Map<?, ?> standing,
                                                       @NonNull List<String> ranges) {
        Map<String, Map<?, ?>> held = standing.isEmpty() ? Map.of()
            : NetbirdApi.byId(api.getList("/networks/" + network + "/resources"));
        Map<String, String> byRange = new LinkedHashMap<>();
        for (String id : words(connection.get(VpnConnectionModel.LAN_RESOURCES), ",")) {
            Map<?, ?> resource = held.get(id);
            if (resource == null) {
                continue;
            }
            String address = String.valueOf(resource.get("address"));
            if (ranges.contains(address) && !byRange.containsKey(address)) {
                byRange.put(address, id);
            } else {
                api.deleteGone("/networks/" + network + "/resources/" + id);
            }
        }
        List<String> ids = new ArrayList<>();
        for (String range : ranges) {
            String id = byRange.get(range);
            if (id == null) {
                id = madeId(api.post("/networks/" + network + "/resources", body("name", range, "description",
                    "Kept by Hohenheim", "address", range, "enabled", true, "groups", List.of())));
            }
            ids.add(id);
        }
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_RESOURCES, joined(ids));
        return ids;
    }

    /**
     * Keeps one access policy per resource from the groups named; any of Hohenheim's that no longer reads so is deleted
     * and all are made again, and with no group named none stands.
     */
    private static void keepPolicies(@NonNull NetbirdApi api, VpnWayIns.@NonNull Lists lists, @NonNull Row connection,
                                     @NonNull String named, @NonNull List<String> resources,
                                     @NonNull List<String> sources) {
        List<String> ours = words(connection.get(VpnConnectionModel.LAN_POLICIES), ",");
        Map<String, Map<?, ?>> standing = NetbirdApi.byId(lists.policies());
        Set<String> wanted = new LinkedHashSet<>(resources);
        boolean kept = !sources.isEmpty() && ours.size() == resources.size();
        for (String id : ours) {
            Map<?, ?> policy = standing.get(id);
            String leadsTo = policy == null ? null : leadsTo(policy, sources);
            kept &= leadsTo != null && wanted.remove(leadsTo);
        }
        if (kept) {
            return;
        }
        for (String id : ours) {
            api.deleteGone("/policies/" + id);
        }
        List<String> made = new ArrayList<>();
        if (!sources.isEmpty()) {
            for (String resource : resources) {
                Map<String, Object> rule = body("name", named, "enabled", true, "action", "accept",
                    "bidirectional", false, "protocol", "all", "sources", sources,
                    "destinationResource", body("id", resource, "type", "subnet"));
                made.add(madeId(api.post("/policies", body("name", named, "description", "Kept by Hohenheim",
                    "enabled", true, "rules", List.of(rule)))));
            }
        }
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_POLICIES, made.isEmpty() ? null : joined(made));
    }

    /** @return the resource a policy of one enabled rule from exactly these groups leads to, null when it is not so */
    private static @Nullable String leadsTo(@NonNull Map<?, ?> policy, @NonNull List<String> sources) {
        if (!Boolean.TRUE.equals(policy.get("enabled")) || !(policy.get("rules") instanceof List<?> rules)
                || rules.size() != 1 || !(rules.getFirst() instanceof Map<?, ?> rule)
                || !Boolean.TRUE.equals(rule.get("enabled"))
                || !Set.copyOf(NetbirdApi.ids(rule.get("sources"))).equals(Set.copyOf(sources))
                || !(rule.get("destinationResource") instanceof Map<?, ?> destination)
                || !(destination.get("id") instanceof String resource)) {
            return null;
        }
        return resource;
    }

    // -- the server -----------------------------------------------------------------------------------------------------

    /** @return the ranges stored, or the server's own local network as its routes say */
    private static @NonNull List<String> rangesOf(@NonNull Row connection, @NonNull HostShell shell) {
        List<String> stored = words(connection.get(VpnConnectionModel.LAN_RANGES), ",");
        if (!stored.isEmpty()) {
            return stored;
        }
        try {
            List<String> own = NetworkSubnets.localNetworks(shell, null);
            if (own.isEmpty()) {
                throw new Met(Trouble.LOCAL_NETWORK_UNREAD, "no block is reached directly by its default route");
            }
            return own;
        } catch (IOException unread) {
            throw new Met(Trouble.LOCAL_NETWORK_UNREAD, String.valueOf(unread.getMessage()));
        }
    }

    /** Refuses a server whose helper does not do the vpn-route verb, asking its shell once. */
    private static void requireHelper(@NonNull HostShell shell) {
        HostShell.Result asked = shell.run(PrivilegedHelper.probe(PrivilegedHelper.Verb.VPN_ROUTE));
        PrivilegedHelper.Probed probed = PrivilegedHelper.Probed.of(asked.text());
        if (probed == null) {
            throw new Met(Trouble.SERVER_SILENT, asked.text().trim());
        }
        switch (probed) {
            case ANSWERS -> {
            }
            case OLDER -> throw new Met(Trouble.HELPER_OLDER, "");
            case MISSING -> throw new Met(Trouble.HELPER_MISSING, "");
        }
    }

    /** Installs the client through the helper's programs-install arm; one already there is left as it is. */
    private static void install(@NonNull HostShell shell) {
        ServerProgramInstall.Done done = ServerProgramInstall.run(shell, List.of(ServerPrograms.NETBIRD.command()));
        if (done.refused() != null) {
            throw new Met(Trouble.INSTALL_FAILED, done.refused());
        }
        for (ServerProgramInstall.Outcome outcome : done.outcomes()) {
            if (outcome.said() == ServerProgramInstall.Said.FAILED) {
                throw new Met(Trouble.INSTALL_FAILED, outcome.line());
            }
        }
    }

    /** Enrolls the client with the setup key, which travels on the helper's stdin alone. */
    private static void up(@NonNull HostShell shell, @NonNull String management, @NonNull String peerName,
                           @NonNull String secret) {
        HostShell.Result result = shell.runGiving(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.VPN_ROUTE,
            "up", management, peerName), secret + "\n", UP_SECONDS);
        if (!result.ok()) {
            throw new Met(Trouble.HOST_REFUSED, PrivilegedHelper.saidBy(result.text()));
        }
    }

    // -- helpers --------------------------------------------------------------------------------------------------------

    /** Writes the trouble a round met, or that it met none, with its time; unchanged trouble keeps its first time. */
    private static void met(@NonNull Row asked, @Nullable Trouble trouble, @NonNull String detail) {
        Row connection = Objects.requireNonNullElse(VpnConnections.stored(), asked);
        String token = trouble == null ? null : trouble.token();
        String words = trouble == null ? null : detail;
        if (Objects.equals(connection.get(VpnConnectionModel.LAN_TROUBLE), token)
                && Objects.equals(connection.get(VpnConnectionModel.LAN_TROUBLE_DETAIL), words)) {
            return;
        }
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_TROUBLE, token);
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_TROUBLE_DETAIL, words);
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_TROUBLE_AT, trouble == null ? null
            : Now.instant());
    }

    private static boolean holdsAny(@NonNull Row connection) {
        for (StringField made : VpnConnectionModel.lanMade()) {
            if (connection.get(made) != null) {
                return true;
            }
        }
        return false;
    }

    /** @return the id of the peer of a group, as NetBird lists its peers, carrying this name; null for none */
    private static @Nullable String peerIn(@NonNull Map<?, ?> group, @NonNull String name) {
        if (group.get("peers") instanceof List<?> peers) {
            for (Object each : peers) {
                if (each instanceof Map<?, ?> peer && name.equals(peer.get("name"))
                        && peer.get("id") instanceof String id && NetbirdApi.isId(id)) {
                    return id;
                }
            }
        }
        return null;
    }

    /** @return the id of the group named so (or of that id), null for none */
    private static @Nullable String groupId(@NonNull Map<String, Map<?, ?>> groups, @NonNull String named) {
        if (groups.containsKey(named)) {
            return named;
        }
        for (Map.Entry<String, Map<?, ?>> group : groups.entrySet()) {
            if (named.equals(group.getValue().get("name"))) {
                return group.getKey();
            }
        }
        return null;
    }

    /** @return the name of a server record, its id while it is gone */
    private static @NonNull String serverName(@Nullable Integer serverId) {
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        return server != null ? ServerPrograms.nameOf(server) : String.valueOf(serverId);
    }

    private static @NonNull List<String> words(@Nullable String text, @NonNull String separator) {
        List<String> words = new ArrayList<>();
        if (text != null) {
            for (String word : text.split(separator)) {
                if (!word.isBlank() && !words.contains(word.strip())) {
                    words.add(word.strip());
                }
            }
        }
        return words;
    }

    private static @Nullable String joined(@NonNull List<String> words) {
        return words.isEmpty() ? null : String.join(",", words);
    }
}
