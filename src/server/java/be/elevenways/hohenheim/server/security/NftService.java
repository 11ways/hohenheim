package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.http.DefaultPorts;
import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Kernel-level ban enforcement via nftables: Hohenheim owns the
 * {@code inet hohenheim} table with timeout sets per scope and family. A ban
 * over everything is dropped before routing by a rule that names no port; a
 * narrower one, which a person may have earned, only on the configured TCP
 * ports (the unscoped-fail2ban-jail incident is the reason for that scoping).
 * Auto-bans get per-element timeouts so the KERNEL expires them; the bans
 * table stays the source of truth via {@link #resync}.
 *
 * All nft failures are logged loudly but NEVER thrown: dev machines without
 * sudo/nft must run fine, which is also why everything is gated on the
 * {@code security.bans.nftables_enabled}-style setting
 * ({@code security.nftables_enabled}, default false).
 *
 * AIDEV-NOTE: this class's NEVER-THROW contract is a BAN-enforcement decision and
 * must not be reused for anything a workload's isolation depends on -- a policy
 * materialized through here returns normally on a host where nothing was applied.
 * {@link WorkloadNetworkPolicy} is the throwing, read-back-verifying applier; it shares
 * the {@link NftRunner} seam and nothing else.
 *
 * AIDEV-NOTE: commands run as ROOT through {@link NftRunner.Sudo} (the privileged helper's
 * nft verbs, confined to {@code inet hohenheim_*} tables), deliberately NOT through
 * SystemUsers.execution (which exists to DROP privilege and refuses uid 0). nft only works
 * as root. On nft 0.9.x (Debian 11) {@code add table/chain/set}
 * are idempotent for identical definitions, but {@code add rule} APPENDS, so
 * setup flushes the owned chain before re-adding the rules.
 */
public class NftService {

    /** Base name of the ban table; the live name is namespaced per controller. */
    static final String TABLE_BASE = "hohenheim";

    /**
     * The ban table's real name, {@code hohenheim_<controller token>}.
     *
     * AIDEV-NOTE: namespaced because this table is FLUSHED wholesale. Two controllers
     * sharing one kernel would have each other's ban sets wiped by the other's setup().
     */
    static String table() {
        return ControllerScope.nftName(TABLE_BASE);
    }
    static final String CHAIN = "banned";
    static final String SET_V4 = "banned_v4";
    static final String SET_V6 = "banned_v6";

    /**
     * The SSH-scoped sets, programmed by the port-22 rule pair.
     *
     * AIDEV-NOTE: a SECOND set rather than more ports on the first, and that is the
     * design, not an implementation detail. {@code security.nftables_ports} exists to keep
     * the web drop rule off ports other services depend on: whoever forgot a password at SSH
     * cannot be added to it without locking every one of ITS members out of port 22 as well.
     * Which set a ban lands in is the {@code bans.scope} column, decided once at creation
     * and switched on exhaustively here -- see {@link BanScope}.
     */
    static final String SET_SSH_V4 = "banned_ssh_v4";
    static final String SET_SSH_V6 = "banned_ssh_v6";

    /**
     * The sets of the addresses refused everything, and the chain that drops them.
     *
     * AIDEV-NOTE: hooked before routing and before connection tracking (-300 is raw's priority, tracking is at -200),
     * never at {@code input}: that hook sees no packet for a container's published port or a guest's own address, which
     * are forwarded. Before tracking, a connection already open stops too and a flood of them fills no table.
     */
    static final String SET_ALL_V4 = "banned_all_v4";
    static final String SET_ALL_V6 = "banned_all_v6";
    static final String CHAIN_ALL = "banned_all";
    private static final int BEFORE_TRACKING = -300;

    /**
     * What the name of the same chain at one network card begins with.
     *
     * AIDEV-NOTE: a guest on the office's own network (GuestNetworkMode, bridged or macvlan) gets its frames from the
     * card without this host routing them, so no inet prerouting hook sees them; the card's ingress sees every one. A
     * kernel without that hook (before 5.10) refuses these chains, which leaves the one before routing in force.
     */
    static final String CHAIN_CARD = "banned_card_";
    private static final int AT_THE_CARD = -500;

    /** Every set, in the order a resync empties them. */
    private static final List<String> SETS = List.of(SET_V4, SET_V6, SET_SSH_V4, SET_SSH_V6, SET_ALL_V4, SET_ALL_V6);

    /**
     * The sets of the networks refused as a whole ({@link ListedNetworks}), and the chains that drop and count them.
     *
     * AIDEV-NOTE: apart from the bans, whose chains are flushed at every start: a rule made anew counts from nothing,
     * so these stay as they are for as long as they are right ({@link #listedChain}).
     */
    static final String SET_LISTED_V4 = "listed_v4";
    static final String SET_LISTED_V6 = "listed_v6";
    static final String CHAIN_LISTED = "listed";
    static final String CHAIN_LISTED_CARD = "listed_card_";
    private static final List<String> LISTED_RULES = List.of("ip saddr @" + SET_LISTED_V4 + " counter drop",
        "ip6 saddr @" + SET_LISTED_V6 + " counter drop");
    /**
     * The way of a blocked address into the SSH trap: {@link #ledToTrap}.
     *
     * AIDEV-NOTE: the trap's machine stands on a bridge of its own. What the chains say together: only a packet to port
     * 22 of an address in a blocked set goes there, whatever else that address sends is dropped after the turn as it
     * was before it, and the machine may do nothing but answer. The chains of a country refused whole
     * ({@link CountryChains}) and of the listed networks stand at priorities before the turn and drop as they did, so
     * nothing of theirs comes here. The list of countries let in over SSH stands at {@code input}, which a turned packet
     * never reaches: a blocked address from elsewhere is led here, one nobody blocked is dropped by that list as ever.
     */
    static final String CHAIN_TRAP_WAY = "trap_way";
    static final String CHAIN_TRAP_REST = "trap_rest";
    static final String CHAIN_TRAP_FORWARD = "trap_forward";
    static final String CHAIN_TRAP_IN = "trap_in";
    static final String CHAIN_TRAP_OUT = "trap_out";
    private static final List<String> TRAP_CHAINS = List.of(CHAIN_TRAP_WAY, CHAIN_TRAP_REST, CHAIN_TRAP_FORWARD,
        CHAIN_TRAP_IN, CHAIN_TRAP_OUT);
    private static final Pattern PACKETS = Pattern.compile("\\bcounter packets (\\d+) ");

    private final NftRunner runner;
    private final NftChains chains;
    private final BooleanSupplier enabled;
    private final Supplier<List<String>> cards;

    public NftService() {
        this(new NftRunner.Sudo(), () -> HohenheimSettings.isOn(HohenheimSettings.Security.NFTABLES_ENABLED)
            && HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED), Uplinks::names);
    }

    /** Test constructor: inject the executor and the enable gate, for a host without a network card. */
    public NftService(@NonNull NftRunner runner, @NonNull BooleanSupplier enabled) {
        this(runner, enabled, List::of);
    }

    /** @param cards the network cards of the host the runner programs */
    NftService(@NonNull NftRunner runner, @NonNull BooleanSupplier enabled, @NonNull Supplier<List<String>> cards) {
        this.runner = runner;
        this.chains = new NftChains(runner, NftService::table);
        this.enabled = enabled;
        this.cards = cards;
    }

    public boolean isEnabled() {
        return enabled.getAsBoolean();
    }

    /**
     * Idempotent boot setup: create the owned table, chains and timeout sets,
     * then flush each chain and re-add its drop rules.
     */
    public synchronized void setup(@NonNull List<Integer> ports, @NonNull List<Integer> sshPorts) {
        if (!isEnabled()) {
            return;
        }
        String portSet = portSetLiteral(ports);
        String sshPortSet = portSetLiteral(sshPorts, List.of(SSH_PORT));
        run(List.of("add", "table", "inet", table()));
        run(List.of("add", "chain", "inet", table(), CHAIN,
            "{ type filter hook input priority -10 ; policy accept ; }"));
        run(List.of("add", "set", "inet", table(), SET_V4,
            "{ type ipv4_addr ; flags timeout ; }"));
        // interval: v6 bans are /64 prefixes, and prefix elements need it.
        run(List.of("add", "set", "inet", table(), SET_V6,
            "{ type ipv6_addr ; flags interval, timeout ; }"));
        run(List.of("add", "set", "inet", table(), SET_SSH_V4,
            "{ type ipv4_addr ; flags timeout ; }"));
        run(List.of("add", "set", "inet", table(), SET_SSH_V6,
            "{ type ipv6_addr ; flags interval, timeout ; }"));
        run(List.of("add", "set", "inet", table(), SET_ALL_V4,
            "{ type ipv4_addr ; flags timeout ; }"));
        run(List.of("add", "set", "inet", table(), SET_ALL_V6,
            "{ type ipv6_addr ; flags interval, timeout ; }"));
        run(List.of("flush", "chain", "inet", table(), CHAIN));
        run(List.of("add", "rule", "inet", table(), CHAIN,
            "tcp", "dport", portSet, "ip", "saddr", "@" + SET_V4, "counter", "drop"));
        run(List.of("add", "rule", "inet", table(), CHAIN,
            "tcp", "dport", portSet, "ip6", "saddr", "@" + SET_V6, "counter", "drop"));
        run(List.of("add", "rule", "inet", table(), CHAIN,
            "tcp", "dport", sshPortSet, "ip", "saddr", "@" + SET_SSH_V4, "counter", "drop"));
        run(List.of("add", "rule", "inet", table(), CHAIN,
            "tcp", "dport", sshPortSet, "ip6", "saddr", "@" + SET_SSH_V6, "counter", "drop"));
        this.dropEverythingAt(CHAIN_ALL, "prerouting priority " + BEFORE_TRACKING);
        for (String card : this.cards.get()) {
            this.dropEverythingAt(CHAIN_CARD + card, "ingress device " + card + " priority " + AT_THE_CARD);
        }
    }

    /**
     * Leads port 22 of the blocked IPv4 addresses to the trap's machine instead of dropping it; everything else of them
     * goes on being dropped, and so do blocked IPv6 addresses whole.
     *
     * AIDEV-NOTE: one transaction, for the early chains let those packets past: with the turn or the rest missing, a
     * blocked address would reach this server's own sshd. {@link #setup} puts the plain drops back, which closes the way
     * until this runs again. A connection the address had with our own sshd before its ban is not turned, and is dropped
     * after the turn: only what goes to the machine passes there.
     *
     * @param bridge  the machine's bridge
     * @param machine its IPv4 address
     * @return whether the kernel took all of it
     */
    public synchronized boolean ledToTrap(@NonNull String bridge, @NonNull String machine) {
        if (!this.isEnabled()) {
            return false;
        }
        String ssh = " tcp dport " + SSH_PORT;
        String all = "ip saddr @" + SET_ALL_V4;
        String sshAlone = "ip saddr @" + SET_SSH_V4;
        StringBuilder lines = new StringBuilder();
        appendChain(lines, CHAIN_TRAP_WAY, "nat hook prerouting priority -110", List.of(
            all + ssh + " fib daddr type local dnat ip to " + machine + ':' + SSH_PORT,
            sshAlone + ssh + " fib daddr type local dnat ip to " + machine + ':' + SSH_PORT));
        appendChain(lines, CHAIN_TRAP_REST, "filter hook prerouting priority -90", List.of(
            all + " ip daddr " + machine + ssh + " accept", all + " counter drop"));
        appendChain(lines, CHAIN_TRAP_FORWARD, "filter hook forward priority -10", trapForwardRules(bridge, machine));
        appendChain(lines, CHAIN_TRAP_IN, "filter hook input priority -10",
            List.of("iifname " + bridge + " counter drop"));
        appendChain(lines, CHAIN_TRAP_OUT, "filter hook output priority -10",
            List.of("oifname " + bridge + " counter drop"));
        List<String> early = new ArrayList<>(List.of(CHAIN_ALL));
        this.cards.get().stream().map(card -> CHAIN_CARD + card).filter(this::holds).forEach(early::add);
        for (String chain : early) {
            String named = " inet " + table() + ' ' + chain;
            lines.append("flush chain").append(named).append('\n');
            for (String rule : List.of(all + ssh + " accept", all + " counter drop",
                    "ip6 saddr @" + SET_ALL_V6 + " counter drop")) {
                lines.append("add rule").append(named).append(' ').append(rule).append('\n');
            }
        }
        return this.run(List.of("-f", "-"), lines.toString());
    }

    private static @NonNull List<String> trapForwardRules(@NonNull String bridge, @NonNull String machine) {
        String toIt = "oifname " + bridge + " ip daddr " + machine + " tcp dport " + SSH_PORT + " ip saddr @";
        return List.of(
            "iifname " + bridge + " ip saddr " + machine + " tcp sport " + SSH_PORT + " ct state established ct direction"
                + " reply accept",
            "iifname " + bridge + " counter drop",
            toIt + SET_ALL_V4 + " accept",
            toIt + SET_SSH_V4 + " accept",
            "oifname " + bridge + " counter drop");
    }

    /** @return whether the way into the trap stands, as the kernel tells it: both halves, or it is no way */
    synchronized boolean leadsToTrap(@NonNull String machine) {
        List<String> way;
        List<String> early;
        try {
            way = this.chainLines(CHAIN_TRAP_WAY);
            early = this.chainLines(CHAIN_ALL);
        } catch (IOException unreadable) {
            return false;   // laid again, which costs nothing
        }
        return way != null && early != null && way.stream().anyMatch(line -> line.contains(machine + ':' + SSH_PORT))
            && early.stream().anyMatch(line -> line.contains("dport " + SSH_PORT + " accept"));
    }

    /**
     * Closes the way into the trap: a blocked address is dropped whole again, before the turn goes.
     *
     * @return whether the kernel took it, true where there was no way
     */
    public synchronized boolean closedToTrap() {
        if (!this.isEnabled() || TRAP_CHAINS.stream().noneMatch(this::holds)) {
            return true;
        }
        StringBuilder lines = new StringBuilder();
        List<String> early = new ArrayList<>(List.of(CHAIN_ALL));
        this.cards.get().forEach(card -> early.add(CHAIN_CARD + card));
        for (String chain : early) {
            if (!this.holds(chain)) {
                continue;
            }
            String named = " inet " + table() + ' ' + chain;
            lines.append("flush chain").append(named).append('\n');
            for (String set : List.of("ip saddr @" + SET_ALL_V4, "ip6 saddr @" + SET_ALL_V6)) {
                lines.append("add rule").append(named).append(' ').append(set).append(" counter drop\n");
            }
        }
        for (String chain : TRAP_CHAINS) {
            if (this.holds(chain)) {
                String named = " inet " + table() + ' ' + chain + '\n';
                lines.append("flush chain").append(named).append("delete chain").append(named);
            }
        }
        return this.run(List.of("-f", "-"), lines.toString());
    }

    /** @return whether the kernel holds the chain; one that cannot be read is taken for there, so what follows is refused */
    private boolean holds(@NonNull String chain) {
        try {
            return this.chains.exists(chain);
        } catch (IOException unreadable) {
            return true;
        }
    }

    /** Hooks a chain that drops every packet of the addresses refused everything, whatever it is for. */
    private void dropEverythingAt(@NonNull String chain, @NonNull String hook) {
        if (!run(List.of("add", "chain", "inet", table(), chain,
                "{ type filter hook " + hook + " ; policy accept ; }"))) {
            return;
        }
        run(List.of("flush", "chain", "inet", table(), chain));
        run(List.of("add", "rule", "inet", table(), chain, "ip", "saddr", "@" + SET_ALL_V4, "counter", "drop"));
        run(List.of("add", "rule", "inet", table(), chain, "ip6", "saddr", "@" + SET_ALL_V6, "counter", "drop"));
    }

    /**
     * Deletes the table, its sets and rules with it, where the kernel holds one, this process's or an earlier one's;
     * asks nothing about the switch.
     */
    public synchronized void takeDown() {
        // Listed through the runner itself: a host that never enforced a ban has none, which is no failure to log.
        if (this.runner.run(List.of("list", "table", "inet", table()), null).ok()) {
            run(List.of("delete", "table", "inet", table()));
        }
    }

    /** Add a banned IP element; a null ttl means permanent (no kernel timeout).
     * @return true when disabled or the kernel accepted the element
     */
    public synchronized boolean addBan(@NonNull BanScope scope, @NonNull String ip,
                                       @Nullable Long ttlSeconds) {
        if (!isEnabled()) {
            return true;
        }
        return run(List.of("add", "element", "inet", table(), setFor(scope, ip),
            elementLiteral(ip, ttlSeconds)));
    }

    /** Remove a banned IP element.
     * @return true when disabled or the kernel dropped the element; false for a missing one too
     */
    public synchronized boolean removeBan(@NonNull BanScope scope, @NonNull String ip) {
        if (!isEnabled()) {
            return true;
        }
        return run(List.of("delete", "element", "inet", table(), setFor(scope, ip), "{ " + ip + " }"));
    }

    /** One active ban for {@link #resync}: scope, ip and remaining ttl (null = permanent). */
    public record ActiveBan(@NonNull BanScope scope, @NonNull String ip, @Nullable Long ttlSeconds) {}

    /**
     * How many bans one element line and one nft call of {@link #resync} carry.
     *
     * AIDEV-NOTE: short lines on purpose: the privileged helper judges a ruleset character by character, and bash finds
     * a character of a long line slower the further it stands. One call must end well inside the runner's 10 seconds.
     */
    private static final int BANS_PER_LINE = 50;
    private static final int BANS_PER_CALL = 1_000;

    /** How many refused calls a resync takes before it stops: past them it is nft that fails, not one ban. */
    private static final int REFUSALS_PER_RESYNC = 64;

    /**
     * Full resync (used at boot): flush every set and re-add every active DB
     * ban into the set its scope names, so the database stays the source of truth
     * over kernel state. The bans go in by the thousand; a call the kernel refuses is halved until the ban it refuses
     * stands alone, so one bad ban never keeps the others out.
     *
     * @return true when disabled or the kernel took every ban
     */
    public synchronized boolean resync(@NonNull List<ActiveBan> active) {
        if (!isEnabled()) {
            return true;
        }
        boolean applied = true;
        for (String set : SETS) {
            applied &= run(List.of("flush", "set", "inet", table(), set));
        }
        if (!applied) {
            return false;   // the next sweep tries again; the proxy's own refusal reads the table meanwhile
        }
        AtomicInteger refusals = new AtomicInteger();
        for (int from = 0; from < active.size(); from += BANS_PER_CALL) {
            applied &= load(active.subList(from, Math.min(active.size(), from + BANS_PER_CALL)), refusals);
        }
        if (refusals.get() >= REFUSALS_PER_RESYNC) {
            Blast.log("NFT: resync stopped after", refusals.get(), "refused calls; the bans it had not reached yet are"
                + " in no kernel set until a later sweep");
        }
        return applied;
    }

    /** Adds these bans in one call, or in halves where the kernel refuses them together. */
    private boolean load(@NonNull List<ActiveBan> bans, @NonNull AtomicInteger refusals) {
        if (refusals.get() >= REFUSALS_PER_RESYNC) {
            return false;
        }
        if (this.run(List.of("-f", "-"), elementLines(bans))) {
            return true;
        }
        refusals.incrementAndGet();
        int half = bans.size() / 2;
        return half > 0 && this.load(bans.subList(0, half), refusals)
            & this.load(bans.subList(half, bans.size()), refusals);
    }

    /** @return the {@code add element} lines of these bans, a set's own on lines of their own */
    static @NonNull String elementLines(@NonNull List<ActiveBan> bans) {
        Map<String, List<String>> elements = new LinkedHashMap<>();
        for (ActiveBan ban : bans) {
            elements.computeIfAbsent(setFor(ban.scope(), ban.ip()), set -> new ArrayList<>())
                .add(element(ban.ip(), ban.ttlSeconds()));
        }
        StringBuilder lines = new StringBuilder();
        elements.forEach((set, members) -> {
            appendElements(lines, set, members);
        });
        return lines.toString();
    }

    /**
     * Adds the commands that hook a chain of our table, or empty the one that stands, and give it these rules.
     *
     * @param hook its type, hook and priority
     */
    static void appendChain(@NonNull StringBuilder lines, @NonNull String chain, @NonNull String hook,
                            @NonNull List<String> rules) {
        String named = " inet " + table() + ' ' + chain;
        lines.append("add chain").append(named).append(" { type ").append(hook).append(" ; policy accept ; }\nflush chain")
            .append(named).append('\n');
        rules.forEach(rule -> lines.append("add rule").append(named).append(' ').append(rule).append('\n'));
    }

    static void appendElements(@NonNull StringBuilder lines, @NonNull String set, @NonNull List<String> members) {
        for (int from = 0; from < members.size(); from += BANS_PER_LINE) {
            lines.append("add element inet ").append(table()).append(' ').append(set).append(" { ")
                .append(String.join(", ", members.subList(from, Math.min(members.size(), from + BANS_PER_LINE))))
                .append(" }\n");
        }
    }

    /**
     * Drops every packet of these networks and of no other listed ones, in place of the ones dropped before: one
     * transaction, so there is no moment without either and a refused list leaves the one before in force.
     *
     * @param networks address ranges of which no two overlap
     * @return true when disabled or the kernel took them all
     */
    public synchronized boolean dropListed(@NonNull List<String> networks) {
        if (!isEnabled()) {
            return true;
        }
        StringBuilder ruleset = new StringBuilder("add table inet ").append(table()).append('\n');
        for (String set : List.of(SET_LISTED_V4, SET_LISTED_V6)) {
            boolean v6 = set.equals(SET_LISTED_V6);
            ruleset.append("add set inet ").append(table()).append(' ').append(set).append(" { type ")
                .append(v6 ? "ipv6_addr" : "ipv4_addr").append(" ; flags interval ; }\n")
                .append("flush set inet ").append(table()).append(' ').append(set).append('\n');
            appendElements(ruleset, set, networks.stream().filter(network -> network.indexOf(':') >= 0 == v6).toList());
        }
        ruleset.append(this.listedChain(CHAIN_LISTED, "prerouting", "priority " + BEFORE_TRACKING));
        if (!this.run(List.of("-f", "-"), ruleset.toString())) {
            return false;
        }
        for (String card : this.cards.get()) {
            // On its own: a kernel without that hook refuses it, which leaves the chain before routing in force.
            String chain = this.listedChain(CHAIN_LISTED_CARD + card, "ingress",
                "device " + card + " priority " + AT_THE_CARD);
            if (!chain.isEmpty()) {
                this.run(List.of("-f", "-"), chain);
            }
        }
        return true;
    }

    /** @return the lines that make one chain drop and count the listed networks, none where the kernel has it so */
    private @NonNull String listedChain(@NonNull String chain, @NonNull String hook, @NonNull String place) {
        try {
            if (this.chains.carriesExactly(chain, hook, LISTED_RULES)) {
                return "";
            }
        } catch (IOException unreadable) {
            Blast.log("NFT: the chain", chain, "is made anew -", unreadable.getMessage());
        }
        String named = " inet " + table() + ' ' + chain;
        StringBuilder lines = new StringBuilder("add chain").append(named).append(" { type filter hook ").append(hook)
            .append(' ').append(place).append(" ; policy accept ; }\nflush chain").append(named).append('\n');
        LISTED_RULES.forEach(rule -> lines.append("add rule").append(named).append(' ').append(rule).append('\n'));
        return lines.toString();
    }

    /**
     * Lets every listed network in again: the rules stay and find nobody.
     *
     * @return true when disabled, when none was ever dropped, or when the kernel emptied both sets
     */
    public synchronized boolean admitListed() {
        try {
            if (!isEnabled() || !this.chains.exists(CHAIN_LISTED)) {
                return true;
            }
        } catch (IOException unreadable) {
            Blast.log("NFT: the listed networks could not be let in -", unreadable.getMessage());
            return false;
        }
        return this.run(List.of("-f", "-"), "flush set inet " + table() + ' ' + SET_LISTED_V4
            + "\nflush set inet " + table() + ' ' + SET_LISTED_V6 + '\n');
    }

    /**
     * How many packets of listed networks each chain in the kernel dropped since its rules were made; a packet is
     * dropped once, at its card or before routing.
     *
     * @return by the chain's name; null when it cannot be known: the rules are gone or could not be read
     */
    public synchronized @Nullable Map<String, Long> packetsOfListed() {
        List<String> named = new ArrayList<>(List.of(CHAIN_LISTED));
        this.cards.get().forEach(card -> named.add(CHAIN_LISTED_CARD + card));
        return this.packetsOf(named);
    }

    /** @return the same for the addresses banned here, at a card, before routing or at the ports a ban closes */
    synchronized @Nullable Map<String, Long> packetsOfBanned() {
        List<String> named = new ArrayList<>(List.of(CHAIN, CHAIN_ALL));
        this.cards.get().forEach(card -> named.add(CHAIN_CARD + card));
        return this.packetsOf(named);
    }

    /** @return what each of these chains counted; null when the first is gone or one could not be read */
    synchronized @Nullable Map<String, Long> packetsOf(@NonNull List<String> named) {
        Map<String, Long> packets = new LinkedHashMap<>();
        try {
            for (String chain : named) {
                List<String> lines = this.chains.read(chain);
                if (lines == null && chain.equals(named.getFirst())) {
                    return null;
                }
                for (String line : lines == null ? List.<String>of() : lines) {
                    Matcher counted = PACKETS.matcher(line);
                    if (counted.find()) {
                        packets.merge(chain, Long.parseLong(counted.group(1)), Long::sum);
                    }
                }
            }
        } catch (IOException unreadable) {
            Blast.log("NFT: the packets a rule dropped could not be counted -", unreadable.getMessage());
            return null;
        }
        return packets;
    }

    /** @return the lines of a chain in the kernel, null when it is not there */
    synchronized @Nullable List<String> chainLines(@NonNull String chain) throws IOException {
        return this.chains.read(chain);
    }

    /** @return the network cards whose own hook sees what is not routed here */
    @NonNull List<String> cards() {
        return this.cards.get();
    }

    /** @return whether the kernel took the whole ruleset, as one transaction */
    synchronized boolean apply(@NonNull String ruleset) {
        return this.run(List.of("-f", "-"), ruleset);
    }

    /** The set a ban belongs in: its scope picks the rule pair, its family the address type. */
    static @NonNull String setFor(@NonNull BanScope scope, @NonNull String ip) {
        boolean v6 = ip.indexOf(':') >= 0;
        return switch (scope) {
            case WEB -> v6 ? SET_V6 : SET_V4;
            case SSH -> v6 ? SET_SSH_V6 : SET_SSH_V4;
            case EVERYTHING -> v6 ? SET_ALL_V6 : SET_ALL_V4;
        };
    }

    static @NonNull String elementLiteral(@NonNull String ip, @Nullable Long ttlSeconds) {
        return "{ " + element(ip, ttlSeconds) + " }";
    }

    private static @NonNull String element(@NonNull String ip, @Nullable Long ttlSeconds) {
        return ttlSeconds == null ? ip : ip + " timeout " + Math.max(1, ttlSeconds) + "s";
    }

    /** The web ports a ban is scoped to by default: HTTP's and HTTPS's, as the default-port table names them. */
    static final List<Integer> WEB_PORTS = List.of(DefaultPorts.of("http"), DefaultPorts.of("https"));

    static @NonNull String portSetLiteral(@NonNull List<Integer> ports) {
        return portSetLiteral(ports, WEB_PORTS);
    }

    static @NonNull String portSetLiteral(@NonNull List<Integer> ports,
                                          @NonNull List<Integer> fallback) {
        List<Integer> effective = ports.isEmpty() ? fallback : ports;
        StringBuilder literal = new StringBuilder("{ ");
        for (int i = 0; i < effective.size(); i++) {
            if (i > 0) {
                literal.append(", ");
            }
            literal.append(effective.get(i));
        }
        return literal.append(" }").toString();
    }

    /** The default SSH port, and the fallback when the ssh port setting parses to nothing. */
    static final int SSH_PORT = 22;

    /** Parse the security.nftables_ports setting; blank or garbage falls back to 80,443. */
    public static @NonNull List<Integer> configuredPorts() {
        return parsePorts(
            Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_PORTS),
            WEB_PORTS);
    }

    /**
     * Parse the security.nftables_ssh_ports setting (blank or garbage falls back to 22), plus
     * the SFTP server's port while SFTP is on.
     *
     * AIDEV-NOTE: the SFTP port is DERIVED from hohenheim.sftp.port, never a second hand-kept
     * list: its failed logins are the same SSH event types (BanScope.SSH), so an address
     * banned for hammering either one is dropped at both.
     */
    public static @NonNull List<Integer> configuredSshPorts() {
        List<Integer> ports = new ArrayList<>(parsePorts(
            Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_SSH_PORTS),
            List.of(SSH_PORT)));
        Integer sftp = HohenheimSftp.enabledPort();
        if (sftp != null && !ports.contains(sftp)) {
            ports.add(sftp);
        }
        return List.copyOf(ports);
    }

    private static @NonNull List<Integer> parsePorts(@Nullable String raw,
                                                     @NonNull List<Integer> fallback) {
        List<Integer> ports = new ArrayList<>();
        if (raw != null) {
            for (String part : raw.split("[,\\s]+")) {
                if (part.isBlank()) {
                    continue;
                }
                try {
                    int port = Integer.parseInt(part.trim());
                    if (port > 0 && port <= 65535) {
                        ports.add(port);
                    }
                } catch (NumberFormatException ignored) {
                    // Garbage entries are skipped; the fallback below covers an all-garbage value.
                }
            }
        }
        return ports.isEmpty() ? fallback : List.copyOf(ports);
    }

    private boolean run(@NonNull List<String> nftArgs) {
        return this.run(nftArgs, null);
    }

    /** @param stdin the ruleset {@code nft -f -} reads, null for a command that is all in its arguments */
    private boolean run(@NonNull List<String> nftArgs, @Nullable String stdin) {
        try {
            NftRunner.Result result = runner.run(nftArgs, stdin);
            if (!result.ok()) {
                String said = result.stderr().trim();
                Blast.log("NFT: command failed (exit", result.exitCode() + "):",
                    String.join(" ", nftArgs), "-", said.substring(0, Math.min(said.length(), 500)));
            }
            return result.ok();
        } catch (Exception e) {
            Blast.log("NFT: command error:", String.join(" ", nftArgs), "-", e.getMessage());
            return false;
        }
    }
}
