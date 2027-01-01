package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.protoblast.common.net.AddressScope;
import be.elevenways.protoblast.common.net.IpRangeSet;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.server.security.SecurityEvent;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * THE answer to "is this address this installation's own": this host and every local network, the server's own
 * addresses, the {@code security.never_ban} entries (literal and resolved), every linked server and the servers this
 * one cannot do without ({@link NeededServers}). Such a visitor is
 * never looked up, scored, judged or banned, and a server's sshd exempts it from its penalties.
 *
 * How much of IPv6 one entry stands for: a never-ban entry for its whole /64, since that is one home or office; a
 * server for its /64 where it says its network card holds the network, and for its one address where it does not,
 * since hosting companies put strangers' servers in one /64. Who comes from such a shared /64 is told apart by address
 * ({@link #keyOf}).
 *
 * AIDEV-NOTE: the answer is compiled into one sorted table and compiled again by the first reader that finds a source
 * changed. That reads memory only (names are resolved in the background, {@link ResolvedHostnames}), so an address put
 * on the never-ban list is protected from its next request on; a rebuild behind a listener would leave a moment in
 * which the operator's own address is still scored.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ProtectedVisitors {

    /** Where a protected address is known from, as a ban's refusal says it: of an address, of an IPv6 range around it. */
    private record Source(@NonNull Microcopy ofAddress, @NonNull Microcopy ofRange) {
    }

    private static final Source OWN = new Source(HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_own"),
        HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_own_range"));
    private static final Source NEVER_BAN = new Source(HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_never_ban"),
        HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_never_ban_range"));
    private static final Source NEVER_BAN_NAME = new Source(
        HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_never_ban_name"),
        HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_never_ban_name_range"));
    /**
     * AIDEV-NOTE: a linked server's address and one this server needs are refused in the same words: a server kept to
     * chosen people is linked too, and whoever asks for a ban may be told nothing of it.
     */
    private static final Source NEEDED = new Source(HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_needed"),
        HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_needed_range"));

    private static volatile @Nullable Table table;

    private ProtectedVisitors() {
    }

    /**
     * Whether a visitor is this installation's own, as its ban would be refused.
     *
     * @return false for anything that is no literal address, which nothing can score or ban either
     */
    public static boolean protects(@Nullable String ip) {
        byte[] address = IpLiterals.parse(ip);
        return address != null && refusal(address) != null;
    }

    /**
     * THE key of one visitor, which its score, its bans and what is known of it are kept under: an IPv4 address, or an
     * IPv6 /64, since one visitor has all of it. In a /64 where a server of ours holds no more than an address of its
     * own the others are strangers to it and to each other, so there it is the exact address.
     *
     * @return the key, null when the value is no literal address
     */
    static @Nullable String keyOf(@Nullable String ip) {
        byte[] address = IpLiterals.parse(ip);
        return address != null && address.length == 16 && current().shares(networkOf(address))
            ? IpRanges.format(address) : IpLiterals.subnetKey(ip);
    }

    /** @return the /64 an IPv6 address is in */
    private static IpRanges.@NonNull Range networkOf(byte @NonNull [] address) {
        return new IpRanges.Range(address, IpLiterals.V6_SUBNET_PREFIX);
    }

    /**
     * Whether the operator named the address as their own ({@code security.never_ban}, a literal or a resolved name),
     * an IPv6 one as its whole /64: no limit on requests counts it either (core's {@code OwnAddresses}).
     *
     * AIDEV-NOTE: narrower than {@link #protects} on purpose. This server's own addresses and the local networks are
     * never banned either, but the apps hosted here ask from them: leaving those uncounted would give every hosted app
     * endless tries at the panel's sign-in.
     */
    public static boolean named(@Nullable String ip) {
        byte[] address = IpLiterals.parse(ip);
        return address != null && current().names(address);
    }

    /**
     * Whether a request comes from one of our own servers: this one (its own addresses, itself, or an app of its own in
     * the block Hohenheim gives its apps' networks from) or a linked one. Narrower than {@link #protects}: the
     * operator's own homes are spared too, and any other private network holds people (an office, a VPN) as well as
     * machines, so an address of one says nothing of who asks.
     *
     * AIDEV-NOTE: a server kept to chosen people ({@link LinkedServerHostnames#nameless}) is none here, for whoever
     * reads: the answer goes out in one live stream to everybody. THE question for whatever draws, counts or names our
     * own servers' requests; {@link #protects} says true of such a server, so it may never decide a word or a colour.
     * AIDEV-NOTE: its apps were "Unknown country" on the world map until 2027-01-01, one request in thirty on Feeny: a
     * site's app asks another site of the same server, and its address in that block has no country.
     */
    public static boolean isOurServer(@Nullable String ip) {
        byte[] address = IpLiterals.parse(ip);
        return address != null && (current().isServer(address)
            || AddressScope.of(address).reach() == AddressScope.Reach.THIS_HOST || isOwnApp(address));
    }

    /** The block this server's apps get their networks from, beside the setting's text it was read from. */
    private record AppNetworks(@Nullable String text, @NonNull IpRangeSet block) {
    }

    private static volatile @Nullable AppNetworks appNetworks;

    private static boolean isOwnApp(byte @NonNull [] address) {
        String text = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.ADDRESS_RANGE);
        AppNetworks known = appNetworks;
        if (known == null || !Objects.equals(known.text(), text)) {
            IpRanges.Range block = text == null ? null : IpLiterals.entryRange(text);
            known = new AppNetworks(text, IpRangeSet.of(block == null ? List.of() : List.of(block)));
            appNetworks = known;
        }
        return known.block().contains(address);
    }

    /** @return why this one address is never banned; null when it may be */
    static @Nullable Microcopy refusal(byte @NonNull [] address) {
        Microcopy local = localRefusal(address);
        if (local != null) {
            return local;
        }
        Held held = current().holding(address);
        if (held == null) {
            return null;
        }
        return address.length == 4 || held.isOneAddress() ? held.source().ofAddress() : held.source().ofRange();
    }

    /** @return why the whole /64 of an IPv6 address is never banned: something in it is ours; null when it may be */
    static @Nullable Microcopy refusalOfNetwork(byte @NonNull [] address) {
        Microcopy local = localRefusal(address);
        Held held = local != null ? null : current().heldIn(networkOf(address));
        return held == null ? local : held.source().ofRange();
    }

    private static @Nullable Microcopy localRefusal(byte @NonNull [] address) {
        // Not in the table: the scope also judges an IPv6 address by the IPv4 one it carries (6to4, NAT64).
        return reachProblem(AddressScope.of(address.length == 4 ? address : networkOf(address).first()).reach());
    }

    /**
     * The refusal every address of one {@link AddressScope.Reach} earns, null for a reach that may be banned.
     *
     * AIDEV-NOTE: an exhaustive switch over the scope's REACH, no default, so a reach zenit
     * adds fails the build here instead of silently becoming bannable. The special-purpose
     * families (documentation, benchmarking, reserved, ...) stay bannable exactly as before:
     * a client presenting one is not an address the operator depends on. {@link #ranges}
     * lists the ranges of every reach this refuses, so the two cannot disagree.
     */
    private static @Nullable Microcopy reachProblem(AddressScope.@NonNull Reach reach) {
        return switch (reach) {
            case THIS_HOST -> HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_loopback");
            case LOCAL_NETWORK -> HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_private");
            case INTERNET, SPECIAL -> null;
        };
    }

    /**
     * Resolves the hostnames this guard protects where no run did within the hour, for background work that bans many
     * addresses at once; may take as long as a resolver does.
     */
    static void resolveNames() {
        NeverBanHostnames.INSTANCE.keys();
        LinkedServerHostnames.INSTANCE.keys();
        // A spam service set or moved within the hour is another host already.
        NeededServers.INSTANCE.refreshIfChanged();
        NeededServers.INSTANCE.keys();
    }

    /** @return what stands for the protections as they are now: the same object for as long as none of them changed */
    static @NonNull Object version() {
        return current();
    }

    /**
     * The same answer as address ranges, an IPv4 address alone, a never-ban IPv6 range never narrower than /64 and a
     * server's as wide as it holds. What a server's sshd exempts from its per-source penalties (SshPenalties).
     *
     * AIDEV-NOTE: built from the very sources {@link #refusal} reads, never a second list. The own addresses are
     * discovered and the hostnames resolved here where no run did within the hour
     * ({@link UpdateSystemIpAddresses#ensureDiscovered}, {@link ResolvedHostnames#keys}): a node without the firewall
     * role resolves no names, one without the proxy role too discovers no addresses, and a list missing them would
     * leave the operator's own addresses penalised. The own and resolved addresses are sorted, so an
     * interface listed in another order never rewrites sshd's file. Left out: an IPv6 address that embeds a protected
     * IPv4 one (6to4, NAT64), which the guard judges by that IPv4 address: such a client stays penalised.
     *
     * @return CIDR texts, each its network address and prefix, in a stable order without repeats
     */
    public static @NonNull List<String> ranges() {
        Set<String> ranges = new LinkedHashSet<>();
        for (AddressScope scope : AddressScope.values()) {
            if (reachProblem(scope.reach()) != null) {
                for (IpRanges.Range range : scope.ranges()) {
                    ranges.add(IpLiterals.cidr(vetoed(range)));
                }
            }
        }
        UpdateSystemIpAddresses.ensureDiscovered();
        ranges.addAll(serversIn(UpdateSystemIpAddresses.held()));
        for (String entry : sparedByHand(NeverBanHostnames.INSTANCE.keys())) {
            IpRanges.Range range = IpLiterals.entryRange(entry.trim());
            if (range != null) {
                ranges.add(IpLiterals.cidr(vetoed(range)));
            }
        }
        ranges.addAll(serversIn(LinkedServerHostnames.INSTANCE.keys()));
        ranges.addAll(serversIn(NeededServers.INSTANCE.keys()));
        return List.copyOf(ranges);
    }

    /** @return the never-ban list as addresses and networks, its names by {@code named}, the addresses they stand at */
    static @NonNull List<String> sparedByHand(@NonNull Set<String> named) {
        List<String> known = new ArrayList<>(neverBan());
        known.addAll(named.stream().sorted().toList());
        return known;
    }

    /** @return what these entries of servers spare outside the local networks, in a stable order */
    private static @NonNull List<String> serversIn(@NonNull Collection<String> entries) {
        return entries.stream().filter(ProtectedVisitors::outside).map(IpLiterals::entryRange).filter(Objects::nonNull)
            .map(range -> IpLiterals.cidr(spared(range))).distinct().sorted().toList();
    }

    /** @return whether an address, or the first of a range, is in none of the local networks; false for no address */
    public static boolean outside(@NonNull String address) {
        IpRanges.Range range = IpLiterals.entryRange(address);
        return range != null && reachProblem(AddressScope.of(range.network()).reach()) == null;
    }

    /** Why no automatic ban is made of an address another server saw somebody sign in from. */
    static final Microcopy KNOWN_ELSEWHERE = HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_known_elsewhere");

    /**
     * Why an AUTOMATIC ban of an address is refused although it is not this installation's own: it is a verified
     * crawler's ({@link VisitorFacts}), or somebody signed in from it lately ({@link KnownPeople}). Use of the panel
     * or the tools spares it every automatic ban; a sign-in at a site spares it only what a person could have done, or
     * one good password would hide a guesser.
     *
     * AIDEV-NOTE: apart from {@link #refusal}, {@link #protects} and {@link #ranges} on purpose. Those say an address
     * IS this installation's own; a known person's address is somebody else's and only gets the benefit of the doubt:
     * a person's own ban of it works, a site's limit per visitor holds for it (a limit is no penalty), it is judged
     * and counted like any other, and no server's sshd is told of it, whose list is for one's own networks. A verified
     * crawler's is somebody else's too, but scores nothing and is reported nowhere: it asks for what others link to.
     *
     * @param address as a ban stores it: an IPv4 address or an IPv6 /64; may read the database
     * @return null when nothing known spares it
     */
    static @Nullable Microcopy knownRefusal(@NonNull String address, BanLadder.@NonNull Suspect suspect) {
        if (VisitorFacts.INSTANCE.isVerifiedAgent(address)) {
            return HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_verified_agent");
        }
        KnownPeople.Days days = KnownPeople.INSTANCE.daysOf(address);
        if (days.panel() != null) {
            return HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_known_panel")
                .withArg("date", days.panel().toString());
        }
        LocalDate used = days.site() == null || days.sftp() != null && days.sftp().isAfter(days.site()) ? days.sftp()
            : days.site();
        return used == null || suspect == BanLadder.Suspect.PROGRAM ? null
            : HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_known_site").withArg("date", used.toString());
    }
    /**
     * Why no ban or pause over logins at SSH or SFTP is made of an address: only somebody the house gave an account
     * spares it those, never a sign-in at a site, where anybody may make one ({@link KnownPeople.Door}).
     *
     * @param address as {@link #knownRefusal}'s
     * @return null when nothing known spares it
     */
    static @Nullable Microcopy houseRefusal(@NonNull String address) {
        KnownPeople.Days days = KnownPeople.INSTANCE.daysOf(address);
        // Asked as of a program, the answer in which no sign-in at a site counts.
        Microcopy known = knownRefusal(address, BanLadder.Suspect.PROGRAM);
        return known != null || days.house() == null ? known
            : HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_known_sftp").withArg("date", days.house().toString());
    }

    /**
     * Whether the servers sharing a reputation hear of an event: of nothing this installation's own addresses or a
     * verified crawler set off, and of an address whose people use the panel only that somebody signed in there. What
     * spares an address every automatic ban here may not get it banned elsewhere.
     */
    public static boolean isReported(@NonNull SecurityEvent event) {
        return !protects(event.remoteIp()) && !VisitorFacts.INSTANCE.isVerifiedAgent(event.remoteIp())
            && (SecurityEventClassification.isPositive(event.type())
            || !KnownPeople.INSTANCE.usesThePanel(event.remoteIp()));
    }

    /** @return what an entry of a server spares: of IPv6 what the server holds, and never more than its /64 */
    private static IpRanges.@NonNull Range spared(IpRanges.@NonNull Range range) {
        int bits = range.network().length == 16 ? Math.max(range.prefixLength(), IpLiterals.V6_SUBNET_PREFIX)
            : range.prefixLength();
        return new IpRanges.Range(new IpRanges.Range(range.network(), bits).first(), bits);
    }

    /** @return what a never-ban entry spares: an IPv6 range at most as narrow as /64 */
    private static IpRanges.@NonNull Range vetoed(IpRanges.@NonNull Range range) {
        int bits = range.network().length == 16 ? Math.min(range.prefixLength(), IpLiterals.V6_SUBNET_PREFIX)
            : range.prefixLength();
        return new IpRanges.Range(new IpRanges.Range(range.network(), bits).first(), bits);
    }

    private static @NonNull List<String> neverBan() {
        return Objects.requireNonNullElse(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN),
            List.of());
    }

    /** @return the table of the sources as they are now */
    private static @NonNull Table current() {
        List<String> own = UpdateSystemIpAddresses.held();
        List<String> neverBan = neverBan();
        Set<String> names = NeverBanHostnames.INSTANCE.resolved();
        Set<String> linked = LinkedServerHostnames.INSTANCE.resolved();
        Set<String> kept = LinkedServerHostnames.INSTANCE.nameless();
        Set<String> needed = NeededServers.INSTANCE.resolved();
        Table compiled = table;
        if (compiled == null || !compiled.isOf(own, neverBan, names, linked, kept, needed)) {
            compiled = Table.of(own, neverBan, names, linked, kept, needed);
            table = compiled;
        }
        return compiled;
    }

    /**
     * The compiled ranges of every source but the local networks, beside the sources they were compiled from.
     *
     * @param named4   the IPv4 ranges the operator named, which are among {@code v4} too; {@code named6} the IPv6 ones
     * @param kept     what of {@code linked} only a server kept to chosen people stands for
     * @param servers4 the IPv4 addresses of this server and the linked ones but the kept, whoever else names them too;
     *                 {@code servers6} the IPv6 ones
     */
    private record Table(@NonNull List<String> own, @NonNull List<String> neverBan, @NonNull Set<String> names,
                         @NonNull Set<String> linked, @NonNull Set<String> kept, @NonNull Set<String> needed,
                         @NonNull Family v4, @NonNull Family v6,
                         @NonNull Family named4, @NonNull Family named6, @NonNull Family servers4,
                         @NonNull Family servers6) {

        static @NonNull Table of(@NonNull List<String> own, @NonNull List<String> neverBan,
                                 @NonNull Set<String> names, @NonNull Set<String> linked,
                                 @NonNull Set<String> kept, @NonNull Set<String> needed) {
            List<Held> named4 = new ArrayList<>();
            List<Held> named6 = new ArrayList<>();
            hold(NEVER_BAN, neverBan, named4, named6);
            hold(NEVER_BAN_NAME, names, named4, named6);
            List<Held> servers4 = new ArrayList<>();
            List<Held> servers6 = new ArrayList<>();
            hold(OWN, own, servers4, servers6);
            List<Held> v4 = new ArrayList<>(servers4);
            List<Held> v6 = new ArrayList<>(servers6);
            hold(NEEDED, linked.stream().filter(entry -> !kept.contains(entry)).toList(), servers4, servers6);
            v4.addAll(named4);
            v6.addAll(named6);
            hold(NEEDED, linked, v4, v6);
            hold(NEEDED, needed, v4, v6);
            return new Table(own, List.copyOf(neverBan), names, linked, kept, needed, Family.of(v4), Family.of(v6),
                Family.of(named4), Family.of(named6), Family.of(servers4), Family.of(servers6));
        }

        private static void hold(@NonNull Source source, @NonNull Collection<String> entries,
                                 @NonNull List<Held> v4, @NonNull List<Held> v6) {
            for (String raw : entries) {
                String entry = raw.trim();
                IpRanges.Range range = IpLiterals.entryRange(entry);
                if (range == null) {
                    if (source == NEVER_BAN && entry.indexOf('/') >= 0) {
                        Blast.log("SECURITY: ignoring malformed IP/CIDR entry", entry, "in security.never_ban");
                    }
                    continue;   // a hostname, whose addresses are the resolved ones
                }
                IpRanges.Range kept = source == NEVER_BAN || source == NEVER_BAN_NAME ? vetoed(range) : spared(range);
                (kept.network().length == 16 ? v6 : v4).add(new Held(kept.first(), kept.last(), source));
            }
        }

        boolean isOf(@NonNull List<String> own, @NonNull List<String> neverBan, @NonNull Set<String> names,
                     @NonNull Set<String> linked, @NonNull Set<String> kept, @NonNull Set<String> needed) {
            return this.own.equals(own) && this.neverBan.equals(neverBan) && this.names.equals(names)
                && this.linked.equals(linked) && this.kept.equals(kept) && this.needed.equals(needed);
        }

        @Nullable Held holding(byte @NonNull [] address) {
            return (address.length == 4 ? this.v4 : this.v6).holding(address);
        }

        /** @return the first protected range in an IPv6 network, or around it; null for none */
        @Nullable Held heldIn(IpRanges.@NonNull Range network) {
            return this.v6.heldIn(network.first(), network.last());
        }

        /** @return whether something in an IPv6 network is protected and the rest of it is not */
        boolean shares(IpRanges.@NonNull Range network) {
            Held held = this.heldIn(network);
            return held != null && !(held.has(network.first()) && held.has(network.last()));
        }

        boolean isServer(byte @NonNull [] address) {
            return (address.length == 4 ? this.servers4 : this.servers6).holding(address) != null;
        }

        boolean names(byte @NonNull [] address) {
            return (address.length == 4 ? this.named4 : this.named6).holding(address) != null;
        }
    }

    /** One protected range, first and last address included. */
    private record Held(byte @NonNull [] first, byte @NonNull [] last, @NonNull Source source) {

        boolean has(byte @NonNull [] address) {
            return Arrays.compareUnsigned(this.first, address) <= 0 && Arrays.compareUnsigned(address, this.last) <= 0;
        }

        boolean isOneAddress() {
            return Arrays.equals(this.first, this.last);
        }
    }

    /** The protected ranges of one address family, sorted and apart. */
    private record Family(@NonNull List<Held> held) {

        /** Ranges of one family are nested or apart, never half over each other, so the widest of each nest stays. */
        static @NonNull Family of(@NonNull List<Held> ranges) {
            List<Held> sorted = new ArrayList<>(ranges);
            sorted.sort(Comparator.comparing(Held::first, Arrays::compareUnsigned)
                .thenComparing(Comparator.comparing(Held::last, Arrays::compareUnsigned).reversed()));
            List<Held> apart = new ArrayList<>();
            for (Held range : sorted) {
                if (apart.isEmpty() || Arrays.compareUnsigned(range.first(), apart.getLast().last()) > 0) {
                    apart.add(range);
                }
            }
            return new Family(List.copyOf(apart));
        }

        @Nullable Held holding(byte @NonNull [] address) {
            return this.heldIn(address, address);
        }

        /** @return the first range that holds an address from {@code first} to {@code last}, null for none */
        @Nullable Held heldIn(byte @NonNull [] first, byte @NonNull [] last) {
            int low = 0;
            int high = this.held.size();
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (Arrays.compareUnsigned(this.held.get(middle).last(), first) < 0) {
                    low = middle + 1;
                } else {
                    high = middle;
                }
            }
            return low < this.held.size() && Arrays.compareUnsigned(this.held.get(low).first(), last) <= 0
                ? this.held.get(low) : null;
        }
    }
}
