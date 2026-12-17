package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.hohenheim.server.security.VpnClientAccepts;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.TaskBatch;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

import static be.elevenways.hohenheim.server.vpn.NetbirdApi.body;
import static be.elevenways.hohenheim.server.vpn.NetbirdApi.madeId;

/**
 * THE one home of a server that routes its local network into the VPN as a NetBird device of its own: the client
 * installed on it through its helper (the {@code netbird} program of {@link ServerPrograms}, then the helper's
 * {@code vpn-route} arm, which scopes the forwarding it turns on to the ranges), and in the VPN a group for it, a
 * one-off setup key enrolling it, a network with a resource per range and the group as its masquerading router, and an
 * access policy per resource from the groups named; switched off or moved to another server, exactly those are deleted
 * by the ids NetBird gave them and the client is taken off every server an enrollment was tried on.
 *
 * AIDEV-NOTE: it runs on the office gateway, so every step fails safe. Nothing is installed or asked of the VPN while
 * the route is off and nothing is held. A server is recorded as touched (lan_host_id) before its client is installed,
 * so a server an enrollment was ever tried on is taken down when it is no longer chosen, and one that cannot be reached
 * then never blocks: its down is owed (lan_left), retried every round and said in words until it succeeds. The VPN's
 * write lock is held only around exchanges with the VPN, never across the server's apt or ssh, which run under a lock
 * of that server's own. A round that met trouble is not tried again before Backoff's wait for the failures in a row;
 * a new setup key is made only after the last one is deleted. The design of 2026-12-05 kept the server's own client
 * out of Hohenheim; the cutover brief VR1 (2026-12-06) brought it in, for the server replacing kumulus.
 *
 * AIDEV-NOTE: an enrolled device is known by the id NetBird gave it (lan_peer), found as the device in Hohenheim's own
 * group once the client came up; a round enrolls again only when that device is gone from the VPN, never because of a
 * name. The setup key is one-off, never ephemeral: a routing peer that is off for a restart must not be deleted.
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

    /** NetBird's own address range, its devices' VPN addresses: the helper's {@code NETBIRD_RANGE}. */
    public static final String NETBIRD_RANGE = "100.64.0.0/10";

    /**
     * Blocks a route may not lead to: this network, loopback, link-local, NetBird's own range and everything from
     * multicast up.
     */
    public static final List<String> REFUSED_BLOCKS = List.of("0.0.0.0/8", "127.0.0.0/8", "169.254.0.0/16",
        NETBIRD_RANGE, "224.0.0.0/3");

    /** NetBird's group of every device, which may never be given a route: choosing it gives the route to all. */
    public static final String ALL_GROUP = "All";

    /** How long the helper may take to enroll the client, to rescope it, and to remove it. */
    private static final long UP_SECONDS = 180;
    private static final long RANGES_SECONDS = 60;
    private static final long DOWN_SECONDS = 720;

    /** How long a setup key Hohenheim makes stays usable: one enrollment, within a day. */
    private static final int KEY_SECONDS = 86_400;

    /** The wait after a round that met trouble, by the failures in a row. */
    static final Backoff RETRY = Backoff.exponential(Duration.ofMinutes(1), 2, Duration.ofHours(1));

    /** One lock per server for the work done on it; the helper's own flock guards the machine itself too. */
    private static final Map<Integer, Object> SERVER_LOCKS = new ConcurrentHashMap<>();

    private VpnLanRoute() {
    }

    /**
     * The routing server's choice as given to a save; every part null keeps what is stored.
     *
     * @param route  whether a server routes at all; false switches the route off and forgets the server
     * @param server the server's name; with the route on, the one that routes (a name given alone switches it on)
     * @param ranges the ranges, comma or space separated (or, empty, its own network)
     * @param groups the VPN's groups that may reach them, by name, comma separated (or, empty, none)
     * @param name   the name of the network Hohenheim keeps for it in the VPN (or, empty, one made of the server's)
     */
    public record Choice(@Nullable Boolean route, @Nullable String server, @Nullable String ranges,
                         @Nullable String groups, @Nullable String name) {

        public Choice(@Nullable Boolean route, @Nullable String server, @Nullable String ranges,
                      @Nullable String groups) {
            this(route, server, ranges, groups, null);
        }

        /** @return whether this choice switches the route off */
        public boolean off() {
            return Boolean.FALSE.equals(this.route);
        }
    }

    /** A choice judged: the values to store, each column given only when the choice set it. */
    public static final class Chosen {

        private final Map<StringField, String> texts = new LinkedHashMap<>();
        private boolean serverGiven;
        private @Nullable Integer server;

        /** @return whether it gives the network a name (or takes the operator's away) */
        boolean namesNetwork() {
            return this.texts.containsKey(VpnConnectionModel.LAN_NAME);
        }

        /** @return whether the stored row changed */
        boolean applyTo(@NonNull Row row) {
            boolean changed = false;
            if (this.serverGiven && !Objects.equals(row.get(VpnConnectionModel.LAN_SERVER), this.server)) {
                row.set(VpnConnectionModel.LAN_SERVER, this.server);
                // Another server routes another network (or none does): the name of the one it leaves goes with it.
                if (!this.namesNetwork()) {
                    row.set(VpnConnectionModel.LAN_NAME, null);
                }
                changed = true;
            }
            for (Map.Entry<StringField, String> text : this.texts.entrySet()) {
                if (!Objects.equals(row.get(text.getKey()), text.getValue())) {
                    row.set(text.getKey(), text.getValue());
                    changed = true;
                }
            }
            if (changed) {
                // A changed choice is tried at once, and an old trouble is no longer this choice's.
                row.set(VpnConnectionModel.LAN_TROUBLE, null);
                row.set(VpnConnectionModel.LAN_TROUBLE_DETAIL, null);
                row.set(VpnConnectionModel.LAN_TROUBLE_AT, null);
                row.set(VpnConnectionModel.LAN_FAILURES, null);
            }
            return changed;
        }
    }

    /**
     * Why a round of the routing server, or a down of a server left, did not finish, each with the words its line says
     * it in, and for a refusal of the server's helper the phrase of the helper that says it (PrivilegedHelperDriftTest
     * binds every phrase to the helper's text). What the server or the VPN said is logged, never shown.
     */
    public enum Trouble {

        /** The server chosen is gone from Hohenheim. */
        SERVER_GONE(null),
        /** Its helper does not do the vpn-route verb yet. */
        HELPER_OLDER(null),
        /** It has no helper. */
        HELPER_MISSING(null),
        /** It could not be reached, or its shell did not answer. */
        SERVER_SILENT(null),
        /** NetBird's repository key could not be fetched. */
        KEY_UNFETCHED("NetBird's key could not be fetched"),
        /** The key NetBird's repository served is not the pinned key alone. */
        KEY_NOT_PINNED("is not NetBird's pinned key alone"),
        /** The client could not be installed. */
        INSTALL_FAILED(null),
        /** A NetBird client is on the server that Hohenheim did not install. */
        CLIENT_NOT_OURS("was not installed by Hohenheim"),
        /** Another vpn-route was at work on the server. */
        HOST_BUSY("another vpn-route works on this machine now"),
        /** The client did not come up with the setup key. */
        NOT_UP("the NetBird client did not come up"),
        /** The forwarding could not be scoped to the ranges. */
        NOT_SCOPED("the forwarding of the VPN route could not be scoped"),
        /** The client could not be removed. */
        NOT_REMOVED("the NetBird client could not be removed"),
        /** The helper refused in other words. */
        HOST_REFUSED(null),
        /** Its local network could not be read. */
        LOCAL_NETWORK_UNREAD(null),
        /** The client came up but its device is not in Hohenheim's group in the VPN. */
        NOT_JOINED(null),
        /** The VPN refused or did not answer. */
        VPN_REFUSED(null),
        /** A group named is not in the VPN. */
        GROUP_UNKNOWN(null),
        /** Another network of the VPN's account holds a resource of the name Hohenheim gives one (NetBird's are unique). */
        NAME_TAKEN(null);

        private final @Nullable String said;

        Trouble(@Nullable String said) {
            this.said = said;
        }

        /** @return the token stored for it */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return the phrase of the helper that says it, null when no helper phrase does */
        public @Nullable String said() {
            return this.said;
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

        /** @return the trouble a failed call through the helper says, {@code otherwise} when no phrase matches */
        static @NonNull Trouble of(HostShell.@NonNull Result result, @NonNull Trouble otherwise) {
            for (Trouble trouble : values()) {
                if (trouble.said != null && result.text().contains(trouble.said)) {
                    return trouble;
                }
            }
            // ssh answers 255 when it reached nothing; a helper refusal is 77 and a usage 64.
            return result.exitCode() == 255 || result.text().isBlank() ? SERVER_SILENT : otherwise;
        }

        /** @return its words, for the server named and the detail it was met with (a group's name) */
        @NonNull Microcopy words(@NonNull String server, @NonNull String detail) {
            return HohenheimMicrocopy.VPN.of("vpn_lan_trouble_" + this.token()).withArg("server", server)
                .withArg("detail", detail).withArg("needed", PrivilegedHelper.Verb.VPN_ROUTE.since());
        }
    }

    /** A round that met trouble; its detail names what the words need, its cause what to log. */
    private static final class Met extends RuntimeException {

        private final Trouble trouble;
        private final String detail;

        Met(@NonNull Trouble trouble, @NonNull String detail, @NonNull String logged) {
            super(trouble + ": " + logged, null, false, false);
            this.trouble = trouble;
            this.detail = detail;
        }
    }

    // -- the choice --------------------------------------------------------------------------------------------------

    /** @return the servers a choice offers, by name */
    public static @NonNull List<FieldOption<String>> serverOptions() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            String name = server.get(HostModel.NAME);
            options.add(FieldOption.of(name, Microcopy.literal(ServerPrograms.nameOf(server))));
        }
        return options;
    }

    /**
     * Judges a choice before anything is stored: the server known, each range an IPv4 block no route may refuse, each
     * group one the VPN holds and never its group of every device.
     *
     * @param stored the server stored now, null for none
     * @param api    the VPN, asked for its groups when groups are named; null while it refuses (only off is judged)
     * @throws Violations naming the field and what is wrong with it
     * @throws NetbirdApi.Refused when the VPN did not answer the groups asked of it
     */
    static @NonNull Chosen judge(@NonNull Choice choice, @Nullable Integer stored, @Nullable NetbirdApi api) {
        Chosen chosen = new Chosen();
        if (choice.off()) {
            chosen.serverGiven = true;
            chosen.server = null;
            return chosen;
        }
        String name = choice.server() == null ? null : choice.server().strip();
        boolean on = Boolean.TRUE.equals(choice.route()) || (name != null && !name.isEmpty());
        if (on) {
            if (name == null || name.isEmpty()) {
                if (stored == null) {
                    throw Violations.ofField("lan_server", null, HohenheimMicrocopy.VPN.of("vpn_lan_server_required"));
                }
            } else {
                Row server = Models.get(HostModel.class).findByName(name);
                if (server == null) {
                    throw Violations.ofField("lan_server", name,
                        HohenheimMicrocopy.VPN.of("vpn_lan_server_unknown").withArg("server", name));
                }
                chosen.serverGiven = true;
                chosen.server = server.get(HostModel.ID);
            }
        }
        if (choice.ranges() != null || chosen.serverGiven) {
            chosen.texts.put(VpnConnectionModel.LAN_RANGES, joined(rangesGiven(choice.ranges())));
        }
        if (choice.groups() != null || chosen.serverGiven) {
            List<String> groups = words(choice.groups(), ",");
            for (String group : groups) {
                if (ALL_GROUP.equals(group)) {
                    throw Violations.ofField("lan_groups", choice.groups(),
                        HohenheimMicrocopy.VPN.of("vpn_lan_group_all"));
                }
            }
            if (!groups.isEmpty()) {
                Map<String, Map<?, ?>> known = NetbirdApi.byId(Objects.requireNonNull(api).getList("/groups"));
                for (String group : groups) {
                    String id = groupId(known, group);
                    if (id == null) {
                        throw Violations.ofField("lan_groups", choice.groups(),
                            HohenheimMicrocopy.VPN.of("vpn_lan_group_unknown").withArg("group", group));
                    }
                    if (ALL_GROUP.equals(known.get(id).get("name"))) {
                        throw Violations.ofField("lan_groups", choice.groups(),
                            HohenheimMicrocopy.VPN.of("vpn_lan_group_all"));
                    }
                }
            }
            chosen.texts.put(VpnConnectionModel.LAN_GROUPS, joined(groups));
        }
        if (choice.name() != null) {
            String given = choice.name().strip();
            if (given.length() > NAME_LENGTH) {
                throw Violations.ofField("lan_name", given, HohenheimMicrocopy.VPN.of("vpn_lan_name_long")
                    .withArg("most", NAME_LENGTH));
            }
            chosen.texts.put(VpnConnectionModel.LAN_NAME, given.isEmpty() ? null : given);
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
            for (String refused : REFUSED_BLOCKS) {
                if (overlaps(block, refused)) {
                    throw Violations.ofField("lan_ranges", text,
                        HohenheimMicrocopy.VPN.of("vpn_lan_range_refused").withArg("range", word)
                            .withArg("block", refused));
                }
            }
            if (!ranges.contains(block)) {
                ranges.add(block);
            }
        }
        return ranges;
    }

    /** @return whether two IPv4 blocks share an address */
    static boolean overlaps(@NonNull String one, @NonNull String other) {
        long[] a = block(one);
        long[] b = block(other);
        long prefix = Math.min(a[1], b[1]);
        long mask = prefix == 0 ? 0 : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
        return (a[0] & mask) == (b[0] & mask);
    }

    /** @return an IPv4 block as its address and prefix */
    private static long[] block(@NonNull String cidr) {
        IpRanges.Range range = Objects.requireNonNull(AccessRuleModel.parseNetwork(cidr), cidr);
        long address = 0;
        for (byte part : range.network()) {
            address = (address << 8) | (part & 0xFF);
        }
        return new long[] {address, range.prefixLength()};
    }

    // -- what the rest of Hohenheim reads -----------------------------------------------------------------------------

    /** @return whether the stored connection has this server route its local network into the VPN */
    public static boolean routes(@NonNull Row server) {
        Row connection = VpnConnections.stored();
        return connection != null
            && Objects.equals(connection.get(VpnConnectionModel.LAN_SERVER), server.get(HostModel.ID));
    }

    /**
     * @return whether the route stands for a server's local network: its server chosen and enrolled as a device of the
     *     VPN, and the server's own address there inside a range its forwarding is scoped to
     */
    public static boolean reaches(@NonNull Row localNetwork) {
        Integer server = localNetwork.get(LocalNetworkModel.SERVER_ID);
        return server != null && reachesThrough(localNetwork, Set.of(server));
    }

    /**
     * @param records every record of one machine (ServerMachines#recordsOf)
     * @return whether the route stands for the machine's local network through any record of it: that record chosen
     *     and enrolled as a device of the VPN, and the machine's own address on the network inside a range its
     *     forwarding is scoped to; a route still joining or left fails closed
     */
    public static boolean reachesMachine(@NonNull Row localNetwork, @NonNull List<Row> records) {
        Set<Integer> servers = new LinkedHashSet<>();
        records.forEach(record -> servers.add(record.get(HostModel.ID)));
        return reachesThrough(localNetwork, servers);
    }

    private static boolean reachesThrough(@NonNull Row localNetwork, @NonNull Set<Integer> servers) {
        Row connection = VpnConnections.stored();
        String own = localNetwork.get(LocalNetworkModel.ADDRESS);
        byte[] address = own == null ? null : IpRanges.parseLiteral(own);
        Integer chosen = connection == null ? null : connection.get(VpnConnectionModel.LAN_SERVER);
        if (connection == null || chosen == null || address == null || !servers.contains(chosen)
                || !chosen.equals(connection.get(VpnConnectionModel.LAN_HOST))
                || connection.get(VpnConnectionModel.LAN_PEER) == null) {
            return false;
        }
        for (String scoped : words(connection.get(VpnConnectionModel.LAN_SCOPED), ",")) {
            IpRanges.Range range = NetworkSubnets.rangeOf(scoped);
            if (range != null && range.matches(address)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Where the VPN's devices arrive on a machine whose client routes its local network: the interface the helper
     * enrolled the client on and the VPN's block, read from that interface's own address, as the helper's
     * {@code vpn-route read} says them (since {@link PrivilegedHelper#VPN_READ_SINCE}).
     *
     * AIDEV-NOTE: never a constant: the block is the client's own address and prefix as NetBird gave it. It fails
     * closed: a helper that does not answer (older, or the client not up), an interface name or a block outside
     * NetBird's own range ({@link #NETBIRD_RANGE}, so never wider than /10) answers null, and nothing is let in.
     *
     * @return the interface and the block as its network, null where none is read
     */
    public static WorkloadNetworkPolicy.@Nullable Through through(@NonNull HostShell shell) {
        HostShell.Result read = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.VPN_READ_SINCE,
            PrivilegedHelper.Verb.VPN_ROUTE, "read"), RANGES_SECONDS);
        return read.ok() ? throughOf(read.text()) : null;
    }

    /**
     * The lines the VPN client Hohenheim runs on a machine puts above every other owner's forward and input chains
     * there ({@link VpnClientAccepts}): known only where the stored route's client was installed on a record of that
     * machine and is enrolled as a device of the VPN, for the interface its helper names ({@link #through}).
     *
     * @param machine the machine's key (ServerMachines#keyOf)
     * @param shell   a shell of that machine
     * @return the client's lines, null where no client of Hohenheim's runs there or its helper names no interface
     */
    public static @Nullable VpnClientAccepts clientAccepts(@NonNull String machine, @NonNull HostShell shell) {
        Row connection = VpnConnections.stored();
        Integer host = connection == null ? null : connection.get(VpnConnectionModel.LAN_HOST);
        if (host == null || connection.get(VpnConnectionModel.LAN_PEER) == null) {
            return null;
        }
        Row record = Models.get(HostModel.class).findById(host);
        if (record == null || !machine.equals(ServerMachines.keyOf(record))) {
            return null;
        }
        WorkloadNetworkPolicy.Through through = through(shell);
        return through == null ? null : new VpnClientAccepts(through.iface());
    }

    /** @return what a helper's {@code vpn-route read} printed, judged as {@link #through} says; else null */
    static WorkloadNetworkPolicy.@Nullable Through throughOf(@NonNull String text) {
        IpRanges.Range netbird = Objects.requireNonNull(NetworkSubnets.rangeOf(NETBIRD_RANGE));
        for (String line : text.split("\n")) {
            String[] words = line.trim().split("\\s+");
            if (words.length != 3 || !"through".equals(words[0]) || !words[1].matches("[A-Za-z0-9_.-]{1,15}")) {
                continue;
            }
            IpRanges.Range block = NetworkSubnets.rangeOf(words[2]);
            if (block == null || block.network().length != 4 || block.prefixLength() < netbird.prefixLength()
                    || !netbird.matches(block.network())) {
                return null;
            }
            byte[] network = block.network().clone();
            for (int bit = block.prefixLength(); bit < 32; bit++) {
                network[bit / 8] &= (byte) ~(0x80 >>> (bit % 8));
            }
            return new WorkloadNetworkPolicy.Through(words[1], IpRanges.format(network) + "/" + block.prefixLength());
        }
        return null;
    }

    /**
     * @return the name a server's client is enrolled with in the VPN, from the name the server is shown by (the install's
     *     own for its own machine), so two installs of one account never enroll two devices of one name
     */
    public static @NonNull String peerNameOf(@NonNull Row server) {
        String slug = SlugText.slugify(ServerPrograms.nameOf(server));
        String name = "hohenheim-" + (slug.isEmpty() ? String.valueOf((Object) server.get(HostModel.ID)) : slug);
        name = name.length() > 63 ? name.substring(0, 63) : name;
        while (name.endsWith("-")) {
            name = name.substring(0, name.length() - 1);
        }
        return name;
    }

    /**
     * @return the VPN page's lines on the route: off, on with its device or still joining, who may reach it, waiting
     *     for a token, the last trouble with when it is tried again, and every server left still owing its down
     */
    public static @NonNull List<Microcopy> pageLines() {
        List<Microcopy> lines = new ArrayList<>();
        Row connection = VpnConnections.stored();
        if (connection == null) {
            return lines;
        }
        Integer chosen = connection.get(VpnConnectionModel.LAN_SERVER);
        Integer host = connection.get(VpnConnectionModel.LAN_HOST);
        List<Integer> left = serverIds(connection.get(VpnConnectionModel.LAN_LEFT));
        boolean refused = connection.get(VpnConnectionModel.REFUSED_SINCE) != null;
        if (chosen == null) {
            if (holdsAny(connection)) {
                lines.add(HohenheimMicrocopy.VPN.of(refused ? "vpn_lan_objects_waiting_line" : "vpn_lan_leaving_line"));
            } else if (host == null && left.isEmpty()) {
                lines.add(HohenheimMicrocopy.VPN.of("vpn_lan_off"));
            }
        } else {
            List<String> ranges = words(connection.get(VpnConnectionModel.LAN_RANGES), ",");
            Microcopy routed = ranges.isEmpty() ? HohenheimMicrocopy.VPN.of("vpn_lan_own_network")
                : Microcopy.list(ranges.stream().map(Microcopy::literal).toList(), ListStyle.CONJUNCTION);
            Row server = Models.get(HostModel.class).findById(chosen);
            boolean on = Objects.equals(host, chosen) && connection.get(VpnConnectionModel.LAN_PEER) != null;
            // The device is named as the VPN names it: one an older build enrolled keeps the name it was given.
            String device = Objects.requireNonNullElse(connection.get(VpnConnectionModel.LAN_PEER_NAME),
                Objects.requireNonNullElse(connection.get(VpnConnectionModel.LAN_PEER), ""));
            lines.add(on && server != null
                ? HohenheimMicrocopy.VPN.of("vpn_lan_on_line").withArg("server", serverName(chosen))
                    .withArg("ranges", routed).withArg("peer", device)
                : HohenheimMicrocopy.VPN.of("vpn_lan_pending_line").withArg("server", serverName(chosen))
                    .withArg("ranges", routed));
            List<String> groups = words(connection.get(VpnConnectionModel.LAN_GROUPS), ",");
            lines.add(groups.isEmpty() ? HohenheimMicrocopy.VPN.of("vpn_lan_groups_none")
                : HohenheimMicrocopy.VPN.of("vpn_lan_groups_line").withArg("count", groups.size())
                    .withArg("groups", Microcopy.list(groups.stream().map(Microcopy::literal).toList(),
                        ListStyle.CONJUNCTION)));
            if (refused) {
                lines.add(HohenheimMicrocopy.VPN.of("vpn_lan_token_refused_line"));
            }
            Trouble trouble = Trouble.ofToken(connection.get(VpnConnectionModel.LAN_TROUBLE));
            Instant at = connection.get(VpnConnectionModel.LAN_TROUBLE_AT);
            if (trouble != null && at != null) {
                lines.add(HohenheimMicrocopy.VPN.of("vpn_lan_trouble_line").withArg("at", at)
                    .withArg("next", retryAt(connection))
                    .withArg("words", trouble.words(serverName(chosen),
                        Objects.requireNonNullElse(connection.get(VpnConnectionModel.LAN_TROUBLE_DETAIL), ""))));
            }
        }
        Trouble leftTrouble = Trouble.ofToken(connection.get(VpnConnectionModel.LAN_LEFT_TROUBLE));
        for (Integer server : left) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_lan_left_line").withArg("server", serverName(server))
                .withArg("words", leftTrouble == null ? HohenheimMicrocopy.VPN.of("vpn_lan_left_untried")
                    : leftTrouble.words(serverName(server), "")));
        }
        return lines;
    }

    // -- rounds ---------------------------------------------------------------------------------------------------------

    /**
     * Keeps the route as the connection says: a server no longer chosen owes its down, what was made in the VPN for
     * another (or for none) is deleted while the VPN accepts the token, every down owed is tried, and the chosen server
     * is enrolled with its objects in the VPN unless its last trouble's wait is not over. Called by the round outside
     * the VPN's write lock, which it takes around each exchange with the VPN alone.
     */
    static void keep(@NonNull TaskBatch batch) {
        Row connection = VpnConnections.stored();
        if (connection == null) {
            return;
        }
        Integer chosen = connection.get(VpnConnectionModel.LAN_SERVER);
        Integer host = connection.get(VpnConnectionModel.LAN_HOST);
        if (host != null && !host.equals(chosen)) {
            leave(connection, host);
        }
        boolean answers = connection.get(VpnConnectionModel.REFUSED_SINCE) == null;
        if (answers && holdsAny(connection) && (chosen == null || !chosen.equals(connection.get(
                VpnConnectionModel.LAN_HOST)))) {
            try {
                vpn(connection, api -> {
                    closeObjects(api, connection);
                    return null;
                });
                batch.succeeded();
            } catch (Violations unanswered) {
                Blast.log("VPN: the route's objects were not deleted -", unanswered.getMessage());
                batch.failed(HohenheimMicrocopy.VPN.of("vpn_lan_cleanup_failed"));
                answers = false;
            }
        }
        keepLeft(connection, batch);
        if (chosen == null || !answers || waiting(connection)) {
            return;
        }
        try {
            keepUp(connection, chosen);
            met(connection, null, "");
            batch.succeeded();
        } catch (Met met) {
            Blast.log("VPN: the routing server was not kept -", met.getMessage());
            met(connection, met.trouble, met.detail);
            batch.failed(met.trouble.words(serverName(chosen), met.detail));
        } catch (Violations unanswered) {
            Blast.log("VPN: the routing server was not kept -", unanswered.getMessage());
            met(connection, Trouble.VPN_REFUSED, "");
            batch.failed(Trouble.VPN_REFUSED.words(serverName(chosen), ""));
        }
    }

    /** Moves a server no longer chosen to those owing their down; its device's id goes with it. */
    private static void leave(@NonNull Row connection, int host) {
        List<Integer> left = serverIds(connection.get(VpnConnectionModel.LAN_LEFT));
        if (!left.contains(host)) {
            left.add(host);
        }
        VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_LEFT, joinedIds(left));
        VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_HOST, null);
        VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_PEER, null);
        VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_PEER_NAME, null);
        VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_SCOPED, null);
    }

    /** Tries the down of every server left; one that succeeds is forgotten, one gone from Hohenheim is let go. */
    private static void keepLeft(@NonNull Row connection, @NonNull TaskBatch batch) {
        List<Integer> left = serverIds(connection.get(VpnConnectionModel.LAN_LEFT));
        if (left.isEmpty()) {
            return;
        }
        List<Integer> owing = new ArrayList<>();
        Trouble last = null;
        for (Integer id : left) {
            Row server = Models.get(HostModel.class).findById(id);
            if (server == null) {
                Blast.log("VPN: server", id, "left the route and is gone from Hohenheim; its down is let go");
                continue;
            }
            try {
                down(server);
                batch.succeeded();
            } catch (Met met) {
                Blast.log("VPN: the route's down on", ServerPrograms.nameOf(server), "did not finish -",
                    met.getMessage());
                owing.add(id);
                last = met.trouble;
                batch.failed(met.trouble.words(serverName(id), met.detail));
            }
        }
        VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_LEFT, joinedIds(owing));
        String token = last == null ? null : last.token();
        if (!Objects.equals(connection.get(VpnConnectionModel.LAN_LEFT_TROUBLE), token)) {
            VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_LEFT_TROUBLE, token);
            VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_LEFT_TROUBLE_AT,
                last == null ? null : Now.instant());
        }
    }

    /** Takes the client and its forwarding off a server; a helper without the verb holds nothing of it. */
    private static void down(@NonNull Row server) {
        HostShell shell = HostShell.forHost(server);
        HostShell.Result result = onServer(server, () -> shell.run(PrivilegedHelper.throughHelper(shell,
            PrivilegedHelper.Verb.VPN_ROUTE, "down"), DOWN_SECONDS));
        if (result.ok() || result.text().contains(PrivilegedHelper.TOO_OLD)
                || result.text().contains(PrivilegedHelper.MISSING)) {
            return;
        }
        throw new Met(Trouble.of(result, Trouble.HOST_REFUSED), "", result.text().trim());
    }

    /**
     * Deletes every object Hohenheim made for the routing server, by its id, each id forgotten once it is gone: the
     * policies, the network (its resources and router with it), the setup key, every device in Hohenheim's own group,
     * then the group.
     */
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
            if (api.getGone("/groups/" + group) instanceof Map<?, ?> standing) {
                // Every device in Hohenheim's own group is a routing server's: only its key put devices there.
                for (String peer : peersIn(standing)) {
                    api.deleteGone("/peers/" + peer);
                }
            }
            api.deleteGone("/groups/" + group);
        }
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_GROUP, null);
    }

    /**
     * Keeps the chosen server routing: when its device is not in the VPN, its helper is asked, the server recorded as
     * touched, the client installed, the objects kept, the last key deleted and a new one made, and the client
     * enrolled; when it is, the objects are kept and the forwarding rescoped where the ranges changed.
     */
    private static void keepUp(@NonNull Row connection, int chosen) {
        Row server = Models.get(HostModel.class).findById(chosen);
        if (server == null) {
            throw new Met(Trouble.SERVER_GONE, "", String.valueOf(chosen));
        }
        HostShell shell = HostShell.forHost(server);
        boolean enrolled = vpn(connection, api -> enrolled(api, connection, chosen));
        List<String> ranges;
        if (enrolled) {
            ranges = words(connection.get(VpnConnectionModel.LAN_RANGES), ",");
            if (ranges.isEmpty()) {
                ranges = words(connection.get(VpnConnectionModel.LAN_SCOPED), ",");
            }
            if (ranges.isEmpty()) {
                ranges = onServer(server, () -> ownNetwork(shell));
            }
        } else {
            List<String> asked = onServer(server, () -> {
                // Asked before anything is written: a server whose helper cannot enroll it gets nothing at all.
                requireHelper(shell);
                // A slow helper check may have spanned a route cancellation and even a change of VPN.
                synchronized (VpnNameserverGroup.WRITES) {
                    requireChoice(connection);
                    VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_HOST, chosen);
                }
                install(shell);
                List<String> given = words(connection.get(VpnConnectionModel.LAN_RANGES), ",");
                return given.isEmpty() ? ownNetwork(shell) : given;
            });
            ranges = asked;
        }
        List<String> kept = ranges;
        String secret = vpn(connection, api -> {
            keepObjects(api, connection, server, kept);
            return enrolled ? null : newKey(api, connection, server);
        });
        if (secret != null) {
            onServer(server, () -> {
                up(shell, VpnWayIns.management(connection), peerNameOf(server), kept, secret);
                return null;
            });
            VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_SCOPED, joined(kept));
            if (!vpn(connection, api -> enrolled(api, connection, chosen))) {
                throw new Met(Trouble.NOT_JOINED, "", "no device came into Hohenheim's group");
            }
        } else if (!joined(kept).equals(connection.get(VpnConnectionModel.LAN_SCOPED))) {
            onServer(server, () -> {
                rescope(shell, kept);
                return null;
            });
            VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_SCOPED, joined(kept));
        }
    }

    /**
     * @return whether the chosen server's device is in the VPN: by the id kept, or, while an enrollment's key is out,
     *     as the device its key put in Hohenheim's group (then kept by its id, and the key deleted); the name the VPN
     *     gives the device is kept beside its id
     */
    private static boolean enrolled(@NonNull NetbirdApi api, @NonNull Row connection, int chosen) {
        if (!Objects.equals(connection.get(VpnConnectionModel.LAN_HOST), chosen)) {
            return false;
        }
        String peer = connection.get(VpnConnectionModel.LAN_PEER);
        if (NetbirdApi.isId(peer)) {
            if (api.getGone("/peers/" + peer) instanceof Map<?, ?> device) {
                keepPeerName(connection, device);
                return true;
            }
            VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_PEER, null);
            VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_PEER_NAME, null);
        }
        String group = connection.get(VpnConnectionModel.LAN_GROUP);
        if (!NetbirdApi.isId(group) || !(api.getGone("/groups/" + group) instanceof Map<?, ?> standing)) {
            return false;
        }
        List<String> peers = peersIn(standing);
        if (peers.isEmpty()) {
            return false;
        }
        VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_PEER, peers.getFirst());
        if (standing.get("peers") instanceof List<?> listed) {
            for (Object each : listed) {
                if (each instanceof Map<?, ?> device && peers.getFirst().equals(device.get("id"))) {
                    keepPeerName(connection, device);
                }
            }
        }
        String key = connection.get(VpnConnectionModel.LAN_SETUP_KEY);
        if (NetbirdApi.isId(key)) {
            api.deleteGone("/setup-keys/" + key);
            VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_SETUP_KEY, null);
        }
        return true;
    }

    /** Keeps the name the VPN gives the routing server's device, as a device or its minimum answers it. */
    private static void keepPeerName(@NonNull Row connection, @NonNull Map<?, ?> device) {
        if (device.get("name") instanceof String name && !name.isBlank()) {
            VpnConnections.keepAlways(connection, VpnConnectionModel.LAN_PEER_NAME, name);
        }
    }

    /** The longest name of the network an operator gives; NetBird's own limit is wider. */
    private static final int NAME_LENGTH = 100;

    /** @return the name of the network Hohenheim keeps for the server's local network: the one stored, else made */
    static @NonNull String networkName(@NonNull Row connection, @NonNull Row server) {
        String named = connection.get(VpnConnectionModel.LAN_NAME);
        return named != null ? named : "Hohenheim " + ServerPrograms.nameOf(server) + " local network";
    }

    /**
     * Gives the network Hohenheim keeps in the VPN the name an operator gave at once, where it stands; one not made
     * yet takes it when it is made.
     *
     * @throws NetbirdApi.Refused when the VPN did not take it
     */
    static void rename(@NonNull NetbirdApi api, @NonNull Row connection, @NonNull Row server) {
        String network = connection.get(VpnConnectionModel.LAN_NETWORK);
        if (!NetbirdApi.isId(network) || !(api.getGone("/networks/" + network) instanceof Map<?, ?> standing)) {
            return;
        }
        String named = networkName(connection, server);
        if (!named.equals(standing.get("name"))) {
            api.put("/networks/" + network, body("name", named, "description",
                Objects.requireNonNullElse(standing.get("description"), "")));
        }
    }

    /**
     * Makes what is missing of the chosen server's objects in the VPN, and deletes what no longer reads so; every
     * stored id a list read left out is first confirmed gone by its own id, before anything is written.
     *
     * AIDEV-NOTE: the network's name is the VPN's once it stands: one changed there by hand is adopted and named
     * everything made after it, never written back; an operator's name reaches it through {@link #rename}.
     */
    private static void keepObjects(@NonNull NetbirdApi api, @NonNull Row connection, @NonNull Row server,
                                    @NonNull List<String> ranges) {
        String named = networkName(connection, server);
        VpnWayIns.Lists lists = VpnWayIns.Lists.read(api);
        String group = connection.get(VpnConnectionModel.LAN_GROUP);
        String network = connection.get(VpnConnectionModel.LAN_NETWORK);
        String router = connection.get(VpnConnectionModel.LAN_ROUTER);
        Map<String, Map<?, ?>> policies = NetbirdApi.byId(lists.policies());
        api.confirmOmission("/groups", group, lists.groups().keySet());
        api.confirmOmission("/networks", network, lists.networks().keySet());
        List<String> policyIds = words(connection.get(VpnConnectionModel.LAN_POLICIES), ",");
        api.confirmOmissions("/policies", policyIds, policies.keySet());
        for (String id : policyIds) {
            Map<?, ?> policy = policies.get(id);
            if (policy != null) NetbirdApi.requireCompletePolicy(policy);
        }
        Map<?, ?> standing = network == null ? null : lists.networks().get(network);
        if (standing != null && standing.get("name") instanceof String given && !given.isBlank()
                && !given.equals(named)) {
            VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_NAME, given);
            named = given;
        }
        Map<String, Map<?, ?>> held = Map.of();
        if (standing != null) {
            // A network confirmed gone took its resources and router with it; one that stands has both confirmed.
            held = NetbirdApi.byId(api.getNetworkResources(network));
            api.confirmOmissions("/networks/" + network + "/resources",
                words(connection.get(VpnConnectionModel.LAN_RESOURCES), ","), held.keySet());
            api.confirmOmission("/networks/" + network + "/routers", router,
                Set.copyOf(NetbirdApi.ids(standing.get("routers"))));
        }
        List<String> sources = new ArrayList<>();
        for (String name : words(connection.get(VpnConnectionModel.LAN_GROUPS), ",")) {
            String id = groupId(lists.groups(), name);
            if (id == null) {
                throw new Met(Trouble.GROUP_UNKNOWN, name, name);
            }
            sources.add(id);
        }
        boolean newGroup = false;
        if (group == null || !lists.groups().containsKey(group)) {
            // A group deleted by hand is made again with the device already enrolled, or its router would route none.
            String peer = connection.get(VpnConnectionModel.LAN_PEER);
            group = madeId(api.post("/groups", body("name", named + " router", "peers",
                NetbirdApi.isId(peer) ? List.of(peer) : List.of())));
            VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_GROUP, group);
            newGroup = true;
        }
        if (standing == null) {
            network = madeId(api.post("/networks", body("name", named, "description",
                "Kept by Hohenheim: the local network of " + ServerPrograms.nameOf(server)
                    + " through its own NetBird client")));
            VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_NETWORK, network);
            standing = Map.of();
        }
        List<String> resources = keepResources(api, connection, server, network, held, ranges);
        List<String> routers = NetbirdApi.ids(standing.get("routers"));
        if (newGroup || !routers.contains(router)) {
            if (router != null && routers.contains(router)) {
                api.deleteGone("/networks/" + network + "/routers/" + router);
            }
            router = madeId(api.post("/networks/" + network + "/routers", body("peer_groups", List.of(group),
                "metric", 9999, "masquerade", true, "enabled", true)));
            VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_ROUTER, router);
        }
        keepPolicies(api, policies, policyIds, connection, named, resources, sources);
    }

    /**
     * Makes the one-off setup key of an enrollment, once the last one Hohenheim made is deleted.
     *
     * @return the key itself, which travels to the helper's stdin alone
     */
    private static @NonNull String newKey(@NonNull NetbirdApi api, @NonNull Row connection, @NonNull Row server) {
        String last = connection.get(VpnConnectionModel.LAN_SETUP_KEY);
        if (NetbirdApi.isId(last)) {
            api.deleteGone("/setup-keys/" + last);
            VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_SETUP_KEY, null);
        }
        Map<?, ?> made = api.post("/setup-keys", body("name", networkName(connection, server) + " router",
            "type", "one-off", "expires_in", KEY_SECONDS,
            "auto_groups", List.of(connection.get(VpnConnectionModel.LAN_GROUP)), "usage_limit", 1,
            "ephemeral", false));
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_SETUP_KEY, madeId(made));
        return NetbirdApi.setupSecret(made);
    }

    /**
     * Keeps one resource per range in the network, each by the id stored, and deletes one whose range is no longer
     * asked; each id is stored as soon as it is made, so a round failing half-way never leaves one unknown.
     *
     * @return the ids of the resources, in the order of the ranges
     * @throws Met {@link Trouble#NAME_TAKEN} when another network of the account holds the name a resource is given
     */
    private static @NonNull List<String> keepResources(@NonNull NetbirdApi api, @NonNull Row connection,
                                                       @NonNull Row server, @NonNull String network,
                                                       @NonNull Map<String, Map<?, ?>> held,
                                                       @NonNull List<String> ranges) {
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
                String name = resourceNameOf(range, server);
                try {
                    id = madeId(api.post("/networks/" + network + "/resources", body("name", name, "description",
                        "Kept by Hohenheim", "address", range, "enabled", true, "groups", List.of())));
                } catch (NetbirdApi.Refused refused) {
                    if (NetbirdApi.resourceNameTaken(refused)) {
                        throw new Met(Trouble.NAME_TAKEN, name, refused.detail());
                    }
                    throw refused;
                }
                byRange.put(range, id);
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_RESOURCES,
                    joined(List.copyOf(byRange.values())));
            }
            ids.add(id);
        }
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_RESOURCES, joined(ids));
        return ids;
    }

    /**
     * @return the name a resource of the routing server is made with: NetBird wants it unique across every network of
     *     the account, so it names the install's server beside the range; a resource is kept by its id and judged by
     *     its address, never by this name, so one made under an older name stays as it is
     */
    static @NonNull String resourceNameOf(@NonNull String range, @NonNull Row server) {
        return range + " via " + ServerPrograms.nameOf(server);
    }

    /**
     * Keeps one access policy per resource from the groups named; any of Hohenheim's that no longer reads so is deleted
     * and all are made again, and with no group named none stands.
     *
     * @param standing the policies the VPN holds, by id; each of Hohenheim's they leave out is confirmed gone
     */
    private static void keepPolicies(@NonNull NetbirdApi api, @NonNull Map<String, Map<?, ?>> standing,
                                     @NonNull List<String> ours, @NonNull Row connection, @NonNull String named,
                                     @NonNull List<String> resources, @NonNull List<String> sources) {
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
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_POLICIES, null);
        List<String> made = new ArrayList<>();
        if (!sources.isEmpty()) {
            for (String resource : resources) {
                Map<String, Object> rule = body("name", named, "enabled", true, "action", "accept",
                    "bidirectional", false, "protocol", "all", "sources", sources,
                    "destinationResource", body("id", resource, "type", "subnet"));
                made.add(madeId(api.post("/policies", body("name", named, "description", "Kept by Hohenheim",
                    "enabled", true, "rules", List.of(rule)))));
                // Stored as each is made, so a round failing half-way never leaves one of Hohenheim's unknown.
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_POLICIES, joined(made));
            }
        }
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

    /** @return the server's own local network as its routes say */
    private static @NonNull List<String> ownNetwork(@NonNull HostShell shell) {
        try {
            List<String> own = NetworkSubnets.localNetworks(shell, null);
            if (own.isEmpty()) {
                throw new Met(Trouble.LOCAL_NETWORK_UNREAD, "", "no block is reached directly by its default route");
            }
            return own;
        } catch (IOException unread) {
            throw new Met(Trouble.LOCAL_NETWORK_UNREAD, "", String.valueOf(unread.getMessage()));
        }
    }

    /** Refuses a server whose helper does not do the vpn-route verb, asking its shell once. */
    private static void requireHelper(@NonNull HostShell shell) {
        HostShell.Result asked = shell.run(PrivilegedHelper.probe(PrivilegedHelper.Verb.VPN_ROUTE));
        PrivilegedHelper.Probed probed = PrivilegedHelper.Probed.of(asked.text());
        if (probed == null) {
            throw new Met(Trouble.SERVER_SILENT, "", asked.text().trim());
        }
        switch (probed) {
            case ANSWERS -> {
            }
            case OLDER -> throw new Met(Trouble.HELPER_OLDER, "", "helper older than the verb");
            case MISSING -> throw new Met(Trouble.HELPER_MISSING, "", "no helper");
        }
    }

    /** Installs the client through the helper's programs-install arm; one already there is left as it is. */
    private static void install(@NonNull HostShell shell) {
        ServerProgramInstall.Done done = ServerProgramInstall.run(shell, List.of(ServerPrograms.NETBIRD.command()));
        if (done.refused() != null) {
            throw new Met(Trouble.SERVER_SILENT, "", done.refused());
        }
        for (ServerProgramInstall.Outcome outcome : done.outcomes()) {
            if (outcome.said() == ServerProgramInstall.Said.FAILED) {
                HostShell.Result said = new HostShell.Result(1, outcome.line());
                throw new Met(Trouble.of(said, Trouble.INSTALL_FAILED), "", outcome.line());
            }
        }
    }

    /** Enrolls the client with the setup key, which travels on the helper's stdin alone, scoped to the ranges. */
    private static void up(@NonNull HostShell shell, @NonNull String management, @NonNull String peerName,
                           @NonNull List<String> ranges, @NonNull String secret) {
        HostShell.Result result = shell.runGiving(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.VPN_ROUTE,
            "up", management, peerName, String.join(",", ranges)), secret + "\n", UP_SECONDS);
        if (!result.ok()) {
            throw new Met(Trouble.of(result, Trouble.HOST_REFUSED), "", result.text().trim());
        }
    }

    /** Scopes the forwarding of a route that is up to ranges that changed. */
    private static void rescope(@NonNull HostShell shell, @NonNull List<String> ranges) {
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.VPN_ROUTE,
            "ranges", String.join(",", ranges)), RANGES_SECONDS);
        if (!result.ok()) {
            throw new Met(Trouble.of(result, Trouble.HOST_REFUSED), "", result.text().trim());
        }
    }

    // -- helpers --------------------------------------------------------------------------------------------------------

    /** @return what one exchange with the VPN answered, under the VPN's write lock */
    private static <R> R vpn(@NonNull Row connection, @NonNull Function<NetbirdApi, R> exchange) {
        synchronized (VpnNameserverGroup.WRITES) {
            requireChoice(connection);
            return VpnConnections.call(connection, exchange);
        }
    }

    private static void requireChoice(@NonNull Row connection) {
        if (!sameChoice(connection, VpnConnections.stored())) {
            throw Violations.ofForm(HohenheimMicrocopy.VPN.of("vpn_connection_changed"));
        }
    }

    private static boolean sameChoice(@NonNull Row asked, @Nullable Row current) {
        return current != null && VpnConnections.sameConnection(asked, current)
            && Objects.equals(asked.get(VpnConnectionModel.LAN_SERVER), current.get(VpnConnectionModel.LAN_SERVER));
    }

    /** @return what work on one server answered, under that server's lock */
    private static <R> R onServer(@NonNull Row server, @NonNull Supplier<R> work) {
        synchronized (SERVER_LOCKS.computeIfAbsent(server.get(HostModel.ID), id -> new Object())) {
            return work.get();
        }
    }

    /** @return whether the last trouble's wait is not over yet */
    private static boolean waiting(@NonNull Row connection) {
        Instant next = retryAt(connection);
        return next != null && Now.instant().isBefore(next);
    }

    /** @return when the route is tried again after its last trouble, null while it met none */
    private static @Nullable Instant retryAt(@NonNull Row connection) {
        Integer failures = connection.get(VpnConnectionModel.LAN_FAILURES);
        Instant at = connection.get(VpnConnectionModel.LAN_TROUBLE_AT);
        if (failures == null || failures < 1 || at == null) {
            return null;
        }
        return at.plus(RETRY.delayAfter(failures));
    }

    /** Writes the trouble a round met, counting it, or that it met none. */
    private static void met(@NonNull Row asked, @Nullable Trouble trouble, @NonNull String detail) {
        Row connection = Objects.requireNonNullElse(VpnConnections.stored(), asked);
        if (!sameChoice(asked, connection)) {
            return;
        }
        if (trouble == null) {
            if (connection.get(VpnConnectionModel.LAN_TROUBLE) != null
                    || connection.get(VpnConnectionModel.LAN_FAILURES) != null) {
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_TROUBLE, null);
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_TROUBLE_DETAIL, null);
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_TROUBLE_AT, null);
                VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_FAILURES, null);
            }
            return;
        }
        Integer failures = connection.get(VpnConnectionModel.LAN_FAILURES);
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_TROUBLE, trouble.token());
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_TROUBLE_DETAIL, detail.isEmpty() ? null : detail);
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_TROUBLE_AT, Now.instant());
        VpnConnections.keepColumn(connection, VpnConnectionModel.LAN_FAILURES, failures == null ? 1 : failures + 1);
    }

    private static boolean holdsAny(@NonNull Row connection) {
        for (StringField made : VpnConnectionModel.lanMade()) {
            if (connection.get(made) != null) {
                return true;
            }
        }
        return false;
    }

    /** @return the ids of the devices of a group, as NetBird lists its peers */
    private static @NonNull List<String> peersIn(@NonNull Map<?, ?> group) {
        List<String> ids = new ArrayList<>();
        if (group.get("peers") instanceof List<?> peers) {
            for (Object each : peers) {
                if (each instanceof Map<?, ?> peer && peer.get("id") instanceof String id && NetbirdApi.isId(id)) {
                    ids.add(id);
                }
            }
        }
        return ids;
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

    private static @NonNull List<Integer> serverIds(@Nullable String text) {
        List<Integer> ids = new ArrayList<>();
        for (String word : words(text, ",")) {
            try {
                ids.add(Integer.parseInt(word));
            } catch (NumberFormatException unreadable) {
                Blast.log("VPN: an unreadable server id among those left -", word);
            }
        }
        return ids;
    }

    private static @Nullable String joinedIds(@NonNull List<Integer> ids) {
        return ids.isEmpty() ? null : String.join(",", ids.stream().map(String::valueOf).toList());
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
