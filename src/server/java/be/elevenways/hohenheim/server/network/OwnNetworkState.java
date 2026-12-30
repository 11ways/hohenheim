package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.hohenheim.server.security.TenantNetworkRanges;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * THE one computed state of a network of one's own, which every applier writes from: the bridge's address and the
 * corners each engine hands out itself, the Incus network's config, the host's forward and input rules, the route a
 * way out through an app takes, the names its zone holds and the card each member gets.
 *
 * AIDEV-NOTE: a member's card carries no Incus ACL (GuestNetworkMode.NETWORK carries none): inside, members reach each
 * other freely, and everything else crosses the server, where the host's chains of this ONE state hold for an Incus
 * guest and a Docker app alike (with br_netfilter, bridged frames meet the same forward hook as {@code iifname} of the
 * bridge). So there is one enforcement for both engines, never an ACL per engine that could disagree with the chains.
 *
 * AIDEV-NOTE: the block is cut as .1 the bridge (gateway and name server), .2 the way in (the VPN's routing app,
 * VpnWayIns), .10 up to three quarters the members, then an eighth for Incus's own DHCP hand-outs and the last eighth
 * Docker's ip-range: neither engine ever hands out an address a member row holds.
 *
 * @param members   every member, oldest first
 * @param forwarder where the network's forwarder sends its part of the ending ({@code address#port}), null for nowhere
 * @param wayIn     the instance id of the network's way in, null while it has none
 * @param resolvers the name servers a way out through an app asks every other name, in order
 * @param reaches   the ranges its apps reach over the VPN through its way in, as the last round kept them (VpnReaches)
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record OwnNetworkState(int networkId, @NonNull String name, @NonNull String label,
                              IpRanges.@NonNull Range block, @NonNull NetworkWayOut wayOut,
                              @Nullable Integer gatewayInstanceId, @NonNull List<Member> members,
                              @NonNull String ending, @Nullable String forwarder, @Nullable Integer wayIn,
                              @NonNull List<String> resolvers, @NonNull List<String> reaches) {

    public OwnNetworkState {
        resolvers = List.copyOf(resolvers);
        reaches = List.copyOf(reaches);
    }

    /** @return this network as it is when it reaches nothing over the VPN */
    @NonNull OwnNetworkState withoutRanges() {
        return new OwnNetworkState(this.networkId, this.name, this.label, this.block, this.wayOut,
            this.gatewayInstanceId, this.members, this.ending, this.forwarder, this.wayIn, this.resolvers, List.of());
    }

    /** The bridge's offset in its block: the gateway and name server of its members. */
    public static final int GATEWAY_OFFSET = 1;

    /** The way in's offset: the VPN's routing app (VpnWayIns). */
    public static final int WAY_IN_OFFSET = 2;

    /** The first member's offset. */
    public static final int FIRST_MEMBER_OFFSET = 10;

    /** The largest block a network may get is a /16; the smallest a /26, which leaves the members 38 addresses. */
    public static final int SMALLEST_PREFIX = 26;

    /** The route tables a way out through an app uses: this plus the network's id. */
    public static final int ROUTE_TABLE_BASE = 20000;

    /** The last route table a way out through an app may use, as the helper's arm bounds it. */
    public static final long ROUTE_TABLE_LAST = ROUTE_TABLE_BASE + (long) Integer.MAX_VALUE;

    /**
     * The lock every network's route is applied under, by root's shell and the helper alike (since helper 70 one for
     * the whole machine: placing a rule in front reads every rule of the machine, and before that one per table).
     */
    public static final String ROUTE_LOCK = "/run/hohenheim-network-route.lock";

    /**
     * A rule of this installation's ways out as {@code ip rule show} prints it, its priority taken off: one of the
     * kinds of {@link #routeRules} on any network's bridge or address; its table (group 3) is in range apart. A regular
     * expression both Java and awk read alike.
     */
    public static final String OWN_RULE =
        "^from (all iif h[0-9a-z]+|[0-9.]+ ipproto (udp|tcp) dport 53) lookup ([0-9]+)( |$)";

    /** The indent the awk programs below continue their lines with, the helper's arm's. */
    private static final String AWK_INDENT = "                ";

    /**
     * The awk program both forms of the route plan the network's rules with, given the machine's rules on its input
     * and {@code table}, {@code s1}, {@code s2}, {@code s3} (the selectors of {@link #routeRules}): per kind a line
     * {@code add <pref> - <selector>} where there is none, {@code move <pref> <old pref> <selector>} where the first
     * copy stands behind a foreign rule, {@code del <pref> - <selector>} for each later copy; or one line
     * {@code refuse <the first foreign rule>} where no priority is free in front of it, and nothing else.
     *
     * AIDEV-NOTE: "foreign" is every rule but this installation's own ways out ({@link #OWN_RULE} in the table range)
     * and those at priority 0 (the kernel's local lookup, which nothing can stand in front of). A new place is the
     * highest priority no rule holds below the first foreign one, so the network's rules gather just in front of it.
     * Among themselves the networks' rules keep whatever order they have: they select disjoint traffic (each network
     * its own bridge and its own address), so another network's rule is never a reason to move. The helper's arm holds
     * this text verbatim ({@code PrivilegedHelperDriftTest}).
     */
    public static final String ROUTE_PLACE = "function own(l, t) { if (l !~ /" + OWN_RULE + "/) return 0;\n"
        + AWK_INDENT + "t = l; sub(/.* lookup /, \"\", t); sub(/ .*/, \"\", t); return t + 0 > " + ROUTE_TABLE_BASE
        + " && t + 0 <= " + ROUTE_TABLE_LAST + " }\n"
        + AWK_INDENT + "{ line = $0; gsub(/[[:space:]]+/, \" \", line); sub(/ $/, \"\", line);"
        + " if (line !~ /^[0-9]+: /) next\n"
        + AWK_INDENT + "pref = line; sub(/:.*/, \"\", pref); sub(/^[0-9]+: /, \"\", line); n++; P[n] = pref + 0;"
        + " L[n] = line; used[pref + 0] = 1\n"
        + AWK_INDENT + "if (front == \"\" && pref + 0 > 0 && !own(line)) { front = pref + 0; first = pref \": \" line } }\n"
        + AWK_INDENT + "END { S[1] = s1; S[2] = s2; S[3] = s3; for (k = 1; k <= 3; k++) {"
        + " want = (S[k] ~ /^iif / ? \"from all \" : \"\") S[k] \" lookup \" table \" \"; kept = \"\"\n"
        + AWK_INDENT + "for (i = 1; i <= n; i++) if (index(L[i] \" \", want) == 1) { if (kept == \"\") kept = P[i];"
        + " else dels = dels \"del \" P[i] \" - \" S[k] \"\\n\" }\n"
        + AWK_INDENT + "if (kept != \"\" && (front == \"\" || kept < front)) continue;"
        + " p = (front == \"\" ? 32766 : front) - 1; while (p > 0 && (p in used)) p--\n"
        + AWK_INDENT + "if (p < 1) { print \"refuse \" first; exit } used[p] = 1;"
        + " how = kept == \"\" ? \"add \" p \" -\" : \"move \" p \" \" kept; plan = plan how \" \" S[k] \"\\n\" }\n"
        + AWK_INDENT + "printf \"%s%s\", plan, dels }";

    /**
     * The awk program that tells whether the machine's rules on its input list {@code sel} looking up {@code table} at
     * priority {@code pref}: exit 0 where they do. A rule moved in front is confirmed by it before the old one goes.
     */
    public static final String ROUTE_LISTED = "BEGIN { want = pref \": \" (sel ~ /^iif / ? \"from all \" : \"\") sel"
        + " \" lookup \" table \" \" } { line = $0; gsub(/[[:space:]]+/, \" \", line) }"
        + " index(line \" \", want) == 1 { found = 1 } END { exit !found }";

    /** A line of {@code ip rule show}, its blanks folded: its priority, then the rule. */
    private static final Pattern SHOWN_RULE = Pattern.compile("^([0-9]{1,10}): (.*)$");

    /** {@link #OWN_RULE}, compiled. */
    private static final Pattern OWN_RULE_SHAPE = Pattern.compile(OWN_RULE);

    /**
     * One app on the network.
     *
     * @param takesWayOut    whether the network is its connection
     * @param opensNothing   whether its kind opens no connection of its own (a database's engine): it sends to the
     *                       network's members alone
     * @param reachedOverVpn whether the network's way in reaches it; an app's always is, a database's only when its
     *                       member row says so
     * @param managesCard    whether Hohenheim names and sets its card up inside its guest (the member row's fact)
     */
    public record Member(int instanceId, @NonNull String address, @NonNull String label, boolean takesWayOut,
                         boolean opensNothing, boolean reachedOverVpn, boolean managesCard) {
    }

    /**
     * @param closed the members' apps whose kind opens no connection of its own (OwnNetworks.opensNothing)
     * @return the state a network's row, its members' rows and its way in declare
     */
    public static @NonNull OwnNetworkState of(@NonNull Row network, @NonNull List<Row> memberRows,
                                              @NonNull Set<Integer> closed, @NonNull String ending,
                                              @Nullable String forwarder, @Nullable Integer wayIn) {
        IpRanges.Range block = AccessRuleModel.parseNetwork(network.get(NetworkModel.SUBNET));
        if (block == null) {
            throw new IllegalStateException("network " + network.get(NetworkModel.ID) + " holds no block");
        }
        List<Member> members = new ArrayList<>();
        for (Row row : memberRows) {
            int instanceId = row.get(NetworkMemberModel.INSTANCE_ID);
            boolean opensNothing = closed.contains(instanceId);
            members.add(new Member(instanceId, row.get(NetworkMemberModel.ADDRESS),
                row.get(NetworkMemberModel.LABEL), Boolean.TRUE.equals(row.get(NetworkMemberModel.TAKES_WAY_OUT)),
                opensNothing, !opensNothing || Boolean.TRUE.equals(row.get(NetworkMemberModel.REACHED_OVER_VPN)),
                Boolean.TRUE.equals(row.get(NetworkMemberModel.MANAGES_CARD))));
        }
        return new OwnNetworkState(network.get(NetworkModel.ID), network.get(NetworkModel.NAME),
            network.get(NetworkModel.LABEL), block, NetworkModel.wayOutOf(network),
            network.get(NetworkModel.GATEWAY_INSTANCE_ID), List.copyOf(members), ending, forwarder, wayIn,
            NetworkModel.resolversOf(network), NetworkModel.vpnReachRangesOf(network));
    }

    // -- the block ------------------------------------------------------------

    /** @return the block as {@code address/prefix} */
    public @NonNull String subnet() {
        return IpLiterals.cidr(this.block);
    }

    /** @return the bridge's own address: the members' gateway and name server */
    public @NonNull String gateway() {
        return NetworkSubnets.addressAt(this.block, GATEWAY_OFFSET);
    }

    /** @return the way in's address: the VPN's devices reach the block through it */
    public @NonNull String wayInAddress() {
        return NetworkSubnets.addressAt(this.block, WAY_IN_OFFSET);
    }

    /** @return the way in's whole name: {@code way-in.lab.internal} */
    public @NonNull String wayInName() {
        return PrivateNames.WAY_IN + "." + this.domain();
    }

    /** @return the card the way in gets: beside its own way out, never a gateway */
    public @NonNull NetworkCard wayInCard() {
        return new NetworkCard(this.bridge(), this.dockerNetwork(), this.wayInAddress(), this.gateway(),
            this.block.prefixLength(), this.domain(), this.hostNames(), false, false, false);
    }

    private int size() {
        return 1 << (32 - this.block.prefixLength());
    }

    /** @return the last offset a member's address may take: the corners of both engines lie past it */
    public static int lastMemberOffset(int prefix) {
        return (1 << (32 - prefix)) * 3 / 4 - 1;
    }

    /** @return the range Incus's DHCP hands out itself, {@code first-last} */
    public @NonNull String incusRange() {
        return NetworkSubnets.addressAt(this.block, this.size() * 3 / 4) + "-"
            + NetworkSubnets.addressAt(this.block, this.size() * 7 / 8 - 1);
    }

    /** @return the block Docker hands out itself, its last eighth */
    public @NonNull String dockerRange() {
        return NetworkSubnets.addressAt(this.block, this.size() * 7 / 8) + "/" + (this.block.prefixLength() + 3);
    }

    // -- names ----------------------------------------------------------------

    /** @return the network's Linux bridge */
    public @NonNull String bridge() {
        return bridgeOf(this.networkId);
    }

    /** @return the bridge of the network with that id on this controller */
    public static @NonNull String bridgeOf(int networkId) {
        return NetworkCard.bridgeOf(networkId);
    }

    /** @return the Docker network laid over the bridge */
    public @NonNull String dockerNetwork() {
        return dockerNetworkOf(this.networkId);
    }

    /** @return the Docker network laid over the bridge of the network with that id on this controller */
    public static @NonNull String dockerNetworkOf(int networkId) {
        return NetworkCard.dockerNetworkOf(networkId);
    }

    /** @return the route table its way out through an app uses */
    public int routeTable() {
        return ROUTE_TABLE_BASE + this.networkId;
    }

    /** @return the network's part of the ending: {@code lab.internal} */
    public @NonNull String domain() {
        return this.label + "." + this.ending;
    }

    /** @return a member's whole name: {@code pc-1.lab.internal} */
    public @NonNull String nameOf(@NonNull Member member) {
        return member.label() + "." + this.domain();
    }

    /** @return each member's name relative to the ending's zone ({@code pc-1.lab}) with its address, the way in's too */
    public @NonNull Map<String, String> zoneRecords() {
        Map<String, String> records = new LinkedHashMap<>();
        for (Member member : this.members) {
            records.put(member.label() + "." + this.label, member.address());
        }
        if (this.wayIn != null) {
            records.put(PrivateNames.WAY_IN + "." + this.label, this.wayInAddress());
        }
        return records;
    }

    /** @return each member's whole name ({@code pc-1.lab.internal}) with its address, the way in's too */
    public @NonNull Map<String, String> hostNames() {
        Map<String, String> names = new LinkedHashMap<>();
        this.zoneRecords().forEach((name, address) -> names.put(name + "." + this.ending, address));
        return names;
    }

    /** @return the member the way out leads through, or null when there is none or it is not on the network */
    public @Nullable Member gatewayMember() {
        if (!this.wayOut.needsGateway() || this.gatewayInstanceId == null) {
            return null;
        }
        for (Member member : this.members) {
            if (member.instanceId() == this.gatewayInstanceId) {
                return member;
            }
        }
        return null;
    }

    /** @return the member that app is, or null when it is not on the network */
    public @Nullable Member memberOf(int instanceId) {
        for (Member member : this.members) {
            if (member.instanceId() == instanceId) {
                return member;
            }
        }
        return null;
    }

    /**
     * @return the card one member gets; the gateway's forwards the others' packets, and every card but a database's and
     *         a member's connection (whose packets the network's table routes, {@link #routeScript}) carries the ranges
     *         the network reaches over the VPN
     */
    public @NonNull NetworkCard cardOf(@NonNull Member member) {
        List<NetworkCard.Route> routes = member.opensNothing() || member.takesWayOut() ? List.of()
            : this.reaches.stream().map(range -> new NetworkCard.Route(range, this.wayInAddress())).toList();
        return new NetworkCard(this.bridge(), this.dockerNetwork(), member.address(), this.gateway(),
            this.block.prefixLength(), this.domain(), this.hostNames(), member.managesCard(), member.takesWayOut(),
            member.equals(this.gatewayMember()), routes);
    }

    // -- what the engines are told ----------------------------------------------

    /**
     * The Incus network's config: the bridge's address, NAT only for a way out through the server, no IPv6, Incus's
     * own corner for DHCP, no names of its own, none of Incus's own filter chains, and the forwarder line passing the
     * network's part of the ending to the inside listener; internet names go the network's way out, so with none they
     * are not answered.
     *
     * AIDEV-NOTE: ipv4.firewall is off because Incus's output chain for the bridge zeroes the UDP checksum of every
     * packet the server itself sends onto it that is no DNS or DHCP answer (measured on Daystrom, Incus 7.3,
     * 2026-12-16): the forwarder's questions through a gateway app then leave the tunnel without a checksum and no
     * resolver answers them. Its other rules only accept, and this network's own chains (forwardRules, inputRules)
     * are the one enforcement; its NAT (ipv4.nat) is a separate chain that stays.
     */
    public @NonNull Map<String, String> incusConfig() {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("ipv4.address", this.gateway() + "/" + this.block.prefixLength());
        config.put("ipv4.nat", String.valueOf(this.wayOut.masquerades()));
        config.put("ipv4.firewall", "false");
        config.put("ipv6.address", "none");
        config.put("ipv4.dhcp.ranges", this.incusRange());
        config.put("dns.mode", "none");
        config.put("raw.dnsmasq", String.join("\n", this.dnsmasqLines()));
        return config;
    }

    /**
     * The lines of the network's name forwarder: its part of the ending to the inside listener; every other name
     * nowhere for None, where the server asks it for Through the server, and for Through an app at the network's
     * resolvers from the bridge's own address, which the route table of the way out sends through the gateway app
     * ({@link #routeScript}), never by the server's own route; with no gateway on the network, nowhere.
     */
    public @NonNull List<String> dnsmasqLines() {
        List<String> lines = new ArrayList<>();
        if (this.forwarder != null) {
            lines.add("server=/" + this.domain() + "/" + this.forwarder);
        }
        Member gateway = this.gatewayMember();
        switch (this.wayOut) {
            case NONE -> lines.add("no-resolv");
            case SERVER -> { }
            case APP -> {
                lines.add("no-resolv");
                if (gateway != null) {
                    for (String resolver : this.resolvers) {
                        lines.add("server=" + resolver + "@" + this.gateway());
                    }
                }
            }
        }
        return lines;
    }

    // -- the host's chains ------------------------------------------------------

    /**
     * The forward-hook rules: inside the bridge everything passes; nothing new enters it from elsewhere; what leaves
     * it is dropped for None, sent to the gateway app for Through an app (the route returns it into the bridge), and
     * for Through the server let out to the internet but never to a range that is not the internet (the local
     * network, tailnets and carrier NAT included) or over IPv6. The server's own addresses are its input hook's.
     *
     * AIDEV-NOTE: a member that opens nothing (a database's engine) is closed both ways before the bridge's own accept
     * (DBN1b): what it starts goes to the other members alone, inside the bridge or out of it, whatever the way out;
     * and unless its row says it is reached over the VPN, only the members start a connection to it, so the way in
     * (the VPN's routing app, masquerading the VPN's devices) and anything else on the bridge does not. One accept per
     * member, never an anonymous set, so the chain reads back from the kernel exactly as written.
     */
    public @NonNull List<String> forwardRules() {
        String in = "iifname \"" + this.bridge() + "\"";
        String inside = in + " oifname \"" + this.bridge() + "\"";
        List<String> rules = new ArrayList<>();
        // AIDEV-NOTE: the way in's container passes packets on from its create, a moment before its own chain stands
        // (VpnWayInKind.CARRY): what it passes on by its own connection meanwhile carries a member's address and comes
        // from another bridge than this one. Before the accept of what is established, so no answer opens it.
        for (String range : this.reaches) {
            // The kernel prints a single address without its /32, and the rules are compared as printed.
            rules.add("iifname != \"" + this.bridge() + "\" ip saddr " + this.subnet() + " ip daddr "
                + (range.endsWith("/32") ? range.substring(0, range.length() - 3) : range) + " drop");
        }
        rules.add("ct state established,related accept");
        for (Member closed : this.members) {
            if (!closed.opensNothing()) {
                continue;
            }
            for (Member other : this.members) {
                if (other != closed) {
                    rules.add(inside + " ip saddr " + closed.address() + " ip daddr " + other.address() + " accept");
                }
            }
            rules.add(in + " ip saddr " + closed.address() + " drop");
            if (!closed.reachedOverVpn()) {
                for (Member other : this.members) {
                    if (other != closed) {
                        rules.add(inside + " ip saddr " + other.address() + " ip daddr " + closed.address()
                            + " accept");
                    }
                }
                rules.add(inside + " ip daddr " + closed.address() + " drop");
            }
        }
        rules.add(inside + " accept");
        rules.add("oifname \"" + this.bridge() + "\" drop");
        switch (this.wayOut) {
            case NONE, APP -> rules.add(in + " drop");
            case SERVER -> {
                for (String denied : TenantNetworkRanges.NOT_INTERNET_V4) {
                    rules.add(in + " ip daddr " + denied + " drop");
                }
                rules.add(in + " meta nfproto ipv6 drop");
            }
        }
        return List.copyOf(rules);
    }

    /**
     * The input-hook rules: from the bridge, the server answers names and addresses and nothing else; to a member that
     * opens nothing, not even that.
     */
    public @NonNull List<String> inputRules() {
        String in = "iifname \"" + this.bridge() + "\"";
        List<String> rules = new ArrayList<>();
        rules.add("ct state established,related accept");
        for (Member closed : this.members) {
            if (closed.opensNothing()) {
                rules.add(in + " ip saddr " + closed.address() + " drop");
            }
        }
        rules.addAll(List.of(in + " udp dport 53 accept", in + " tcp dport 53 accept", in + " udp dport 67 accept",
            in + " drop"));
        return List.copyOf(rules);
    }

    /**
     * The route a way out through an app takes: a default through the gateway member in a table of the network's own,
     * an unreachable default behind it, and the rule sending what arrives on the bridge there; null when everything
     * leaving is not routed to an app.
     */
    public @Nullable String routeGateway() {
        Member gateway = this.gatewayMember();
        return this.wayOut.needsGateway() && gateway != null ? gateway.address() : null;
    }

    /** @return whether the network keeps a route table: it leaves through an app, or reaches ranges over the VPN */
    public boolean routed() {
        return this.routeGateway() != null || !this.reaches.isEmpty();
    }

    /**
     * The route table's commands, as run where the shell is root and as the helper's {@code network-route} arm runs
     * them: the routes are replaced in place before the rules are touched, so the bridge never falls to the main
     * table while a gateway changes; with no gateway the rules go first, then the table. A second run leaves the same.
     *
     * AIDEV-NOTE: the rules are read once and each kind found on that read, its blanks folded: added where there is
     * none, and where an earlier apply left more, the later copies taken away by their priority, so the first one, the
     * one in force, stays where it is (2026-12-19: the owner's server held eleven where three belong, some in front of
     * NetBird's rules and some behind). A read that fails stops the script rather than reading as none: the old check
     * piped
     * {@code ip rule show} into {@code grep -q}, whose early exit killed {@code ip} with SIGPIPE about once in a
     * hundred reads, which the helper's pipefail turned into "no such rule" and a copy.
     *
     * AIDEV-NOTE: the whole of it holds the machine's route lock ({@link #ROUTE_LOCK}), as the helper's arm does: two
     * applies at once (two members starting, a save beside the sweep) otherwise both add where there is none, and both
     * delete where there are two, leaving none, so the bridge falls to the main table; and two networks placing at once
     * would each choose a priority from a list the other is changing.
     *
     * AIDEV-NOTE: every rule stands in front of every foreign one ({@link #ROUTE_PLACE}, the owner's ruling of
     * 2026-12-19): a rule written before NetBird or wg-quick wrote theirs otherwise stays behind them, and what the
     * bridge sends that their rules match (a specific route in main, their own table) skips the way out. A rule behind
     * is moved by adding it in front first, confirming it is listed there ({@link #ROUTE_LISTED}), and only then
     * deleting the old one, so the kind is never absent; with no free priority in front the whole apply refuses
     * before it changes a rule, naming that foreign rule. A foreign rule is never renumbered or deleted.
     *
     * AIDEV-NOTE: besides what arrives on the bridge, the table takes the server's own DNS questions sent from the
     * bridge's address (the forwarder's, {@link #dnsmasqLines}), so the network's other names leave through the
     * gateway app like a member's packet and fail closed with it; the block's own route in the table keeps a resolver
     * inside the network reached directly. Selected by source, protocol and port 53 alone: the forwarder's answers to
     * the members and everything else the server sends there keep the main table.
     *
     * AIDEV-NOTE: the ranges the network reaches over the VPN are for the members whose connection it is: their packets
     * come to the bridge, and the table sends a range back into it to the way in, with an unreachable route behind it
     * as the default has one, so none leaves by the server's own way while the app is stopped. A network that leaves
     * through no app holds no default there, so everything else falls through to the main table as before. A range
     * taken off goes from the table by the same run: every destination there but the ones just written is deleted.
     *
     * @param gateway the way out's address, null for a network that leaves through no app
     * @param own     the bridge's own address, the forwarder's source
     * @param block   the network's block, {@code 10.10.0.0/24}
     * @param wayIn   the way in's address, which the ranges are sent through
     * @param ranges  what the network reaches over the VPN; with none and no gateway the table is taken away
     */
    public static @NonNull String routeScript(@NonNull String bridge, int table, @Nullable String gateway,
                                              @NonNull String own, @NonNull String block, @NonNull String wayIn,
                                              @NonNull List<String> ranges) {
        String locked = "exec 9>" + ROUTE_LOCK + " && flock -w 15 9";
        if (gateway == null && ranges.isEmpty()) {
            return locked + " && { while ip rule del lookup " + table + " 2>/dev/null; do :; done; ip route flush table "
                + table + " 2>/dev/null; true; }";
        }
        List<String> rules = routeRules(bridge, own);
        String lookup = " lookup " + table;
        StringBuilder routes = new StringBuilder();
        StringBuilder kept = new StringBuilder(" ").append(block).append(' ');
        if (gateway != null) {
            routes.append(" && ip route replace default via ").append(gateway).append(" dev ").append(bridge)
                .append(" table ").append(table).append(" && ip route replace unreachable default metric 4000 table ")
                .append(table);
            kept.append("default ");
        }
        for (String range : ranges) {
            routes.append(" && ip route replace ").append(range).append(" via ").append(wayIn).append(" dev ")
                .append(bridge).append(" table ").append(table).append(" && ip route replace unreachable ")
                .append(range).append(" metric 4000 table ").append(table);
            kept.append(shownRange(range)).append(' ');
        }
        return locked + " && ip route replace " + block + " dev " + bridge + " table " + table + routes
            + " && t=\"$(ip route show table " + table + ")\" && printf '%s\\n' \"$t\" | while read -r a b rest; do"
            + " [ \"$a\" != unreachable ] || a=\"$b\"; case '" + kept + "' in *\" $a \"*) ;;"
            + " *) ip route del \"$a\" table " + table + " || exit 1;; esac; done"
            + " && r=\"$(ip rule show)\" && plan=\"$(printf '%s\\n' \"$r\" | awk -v table=" + table + " -v s1='"
            + rules.get(0) + "' -v s2='" + rules.get(1) + "' -v s3='" + rules.get(2) + "' '" + ROUTE_PLACE + "')\""
            + " && case \"$plan\" in \"refuse \"*) echo \"no priority is free in front of the rule '${plan#refuse }',"
            + " so the rules of " + bridge + " stay as they were\" >&2; exit 1;; esac"
            + " && printf '%s\\n' \"$plan\" | while read -r v p o s; do case \"$v\" in '') ;;"
            + " add) ip rule add pref \"$p\" $s" + lookup + " || exit 1;;"
            + " move) { ip rule add pref \"$p\" $s" + lookup + " && l=\"$(ip rule show)\" && printf '%s\\n' \"$l\""
            + " | awk -v table=" + table + " -v pref=\"$p\" -v sel=\"$s\" '" + ROUTE_LISTED + "'"
            + " && ip rule del pref \"$o\" $s" + lookup + "; } || exit 1;;"
            + " del) ip rule del pref \"$p\" $s" + lookup + " || exit 1;;"
            + " *) exit 1;; esac; done";
    }

    /** Whether the machine's rules, as {@code ip rule show} printed them, are the ones this network's route keeps. */
    public boolean routeHolds(@NonNull String shown) {
        return routeHolds(shown, this.bridge(), this.routeTable(), this.routed() ? this.gateway() : null);
    }

    /**
     * Whether the network's route table, as {@code ip route show table} printed it, sends exactly its ranges to the way
     * in, each with the unreachable route behind it.
     */
    public boolean rangesHold(@NonNull String shown) {
        Set<String> sent = new HashSet<>();
        Set<String> closed = new HashSet<>();
        for (String line : shown.lines().map(each -> each.replaceAll("\\s+", " ").trim()).toList()) {
            String[] words = line.split(" ");
            if (words.length > 2 && words[1].equals("via") && words[2].equals(this.wayInAddress())) {
                sent.add(words[0]);
            } else if (words.length > 1 && words[0].equals("unreachable") && !words[1].equals("default")) {
                closed.add(words[1]);
            }
        }
        Set<String> wanted = new HashSet<>();
        this.reaches.forEach(range -> wanted.add(shownRange(range)));
        return sent.equals(wanted) && closed.equals(wanted);
    }

    /** @return a range as {@code ip route show} prints it: one address without its length */
    private static @NonNull String shownRange(@NonNull String range) {
        return range.endsWith("/32") ? range.substring(0, range.length() - 3) : range;
    }

    /**
     * Whether rules as {@code ip rule show} printed them are the ones a route keeps: one of each kind, each in front of
     * every foreign rule but those at priority 0, where it leaves through an app; none of its table otherwise; read the
     * way the scripts read them ({@link #ROUTE_PLACE}).
     *
     * @param own the bridge's own address where the network keeps a route table, null where it does not
     */
    public static boolean routeHolds(@NonNull String shown, @NonNull String bridge, int table, @Nullable String own) {
        List<Matcher> lines = shown.lines().map(line -> SHOWN_RULE.matcher(line.replaceAll("\\s+", " ").trim()))
            .filter(Matcher::matches).toList();
        if (own == null) {
            String lookup = " lookup " + table + " ";
            return lines.stream().noneMatch(line -> (line.group(2) + " ").contains(lookup));
        }
        long front = lines.stream().filter(line -> Long.parseLong(line.group(1)) > 0 && !ownRule(line.group(2)))
            .mapToLong(line -> Long.parseLong(line.group(1))).min().orElse(Long.MAX_VALUE);
        for (String rule : routeRules(bridge, own)) {
            String want = shownRule(rule, table) + " ";
            List<Matcher> kept = lines.stream().filter(line -> (line.group(2) + " ").startsWith(want)).toList();
            if (kept.size() != 1 || Long.parseLong(kept.get(0).group(1)) >= front) {
                return false;
            }
        }
        return true;
    }

    /** @return whether a rule as {@code ip rule show} prints it, its priority taken off, is one of {@link #OWN_RULE} */
    private static boolean ownRule(@NonNull String rule) {
        Matcher shape = OWN_RULE_SHAPE.matcher(rule);
        if (!shape.find() || shape.group(3).length() > 10) {
            return false;
        }
        long table = Long.parseLong(shape.group(3));
        return table > ROUTE_TABLE_BASE && table <= ROUTE_TABLE_LAST;
    }

    /** @return the selectors of the route's rules, as {@code ip rule add} takes them */
    private static @NonNull List<String> routeRules(@NonNull String bridge, @NonNull String own) {
        return List.of("iif " + bridge, "from " + own + " ipproto udp dport 53", "from " + own
            + " ipproto tcp dport 53");
    }

    /** @return a rule as {@code ip rule show} prints it, without its priority ({@code from all iif ...}) */
    private static @NonNull String shownRule(@NonNull String rule, int table) {
        return (rule.startsWith("iif ") ? "from all " + rule : rule) + " lookup " + table;
    }

    /** @return the subnet's block, as a text an IPv4 member address is checked against */
    public static IpRanges.@Nullable Range blockOf(@Nullable String subnet) {
        IpRanges.Range block = AccessRuleModel.parseNetwork(subnet);
        return block != null && block.network().length == 4 ? block : null;
    }
}
