package be.elevenways.hohenheim.server.security;

import be.elevenways.protoblast.common.Blast;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The kernel's half of {@link CountryGate}: the sets of countries' networks and the chains that read them, in the ban
 * table of {@link NftService}.
 *
 * AIDEV-NOTE: a country is up to a hundred thousand networks, too many for one ruleset (the privileged helper takes
 * 1 MiB and reads it character by character, the kernel's socket takes some 20,000 at once). So a new list is loaded
 * by parts into the sets of the other {@link Generation}, which no rule reads, and one transaction then turns the rules
 * to it: there is no moment with half a list. Measured on 2026-12-30 with nftables 1.1.7: 100,000 networks in 20
 * calls, the slowest 2.5 s, beside 1.2 to 3.3 s a call in the helper, so a call holds half of that now; reading a chain never prints a set.
 *
 * AIDEV-NOTE: only the packet that opens a connection is dropped. For TCP that is told by its flags and not by
 * connection tracking, which calls the next packet of a connection from before it was loaded a new one. A packet of
 * anything else is asked of the tracking, which knows our own questions: hooked after it (-200), before a published
 * port is rewritten (-100).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class CountryChains {

    static final String CHAIN_REFUSED = "country_refused";
    static final String CHAIN_SSH = "country_ssh";

    /** The refused countries at a network card, for the guests on the office's own network ({@link NftService}). */
    static final String CHAIN_CARD = "country_card_";

    /** Who a refused country's lists let in, and who SSH's does: fewer ({@link CountryGate}). */
    static final String SET_ADMITTED = "country_admitted";
    static final String SET_ADMITTED_TO_SSH = "country_admitted_sshd";

    private static final int AFTER_TRACKING = -150;
    private static final int NETWORKS_PER_CALL = 2_000;

    /** The two homes a list may have, one in use at a time. */
    private enum Generation {
        A, B;

        @NonNull String set(@NonNull String of, boolean v6) {
            return "country_" + of + (this == A ? "_a" : "_b") + family(v6);
        }
    }

    /**
     * Who is let in whatever the lists say.
     *
     * @param ssh     at the ports of SSH
     * @param refused everywhere, out of a refused country
     */
    record Admitted(@NonNull List<String> ssh, @NonNull List<String> refused) {
    }

    private final NftService nft;
    private Generation inUse = Generation.A;
    private boolean read;

    CountryChains(@NonNull NftService nft) {
        this.nft = nft;
    }

    private static @NonNull String family(boolean v6) {
        return v6 ? "_v6" : "_v4";
    }

    /**
     * Puts both lists in force in place of the ones before.
     *
     * @param ssh      who may reach the ports of SSH, null to leave them open to everybody
     * @param refused  who may open nothing at all
     * @param dns      the ports this server answers DNS at, open to the refused countries too; empty where it does not
     * @param admitted who is let in whatever the lists say
     * @return whether the kernel took it all; when not, what was in force stays
     */
    synchronized boolean apply(@Nullable List<String> ssh, @NonNull List<Integer> ports, @NonNull List<String> refused,
                               @NonNull List<Integer> dns, @NonNull Admitted admitted) {
        if (!this.nft.isEnabled()) {
            return true;
        }
        if (ssh == null && refused.isEmpty() && this.isBare()) {
            return true;
        }
        this.findInUse();
        Generation before = this.inUse;
        Generation next = before == Generation.A ? Generation.B : Generation.A;
        if (!this.load(next, "ssh", ssh == null ? List.of() : ssh) || !this.load(next, "refused", refused)) {
            this.empty(next);
            return false;
        }
        StringBuilder turn = new StringBuilder(this.admittedLines(admitted));
        this.chain(turn, CHAIN_REFUSED, "prerouting priority " + AFTER_TRACKING,
            refused.isEmpty() ? List.of() : refusedRules(next, dns, true));
        this.chain(turn, CHAIN_SSH, "input priority -10", ssh == null ? List.of() : sshRules(next, ports));
        if (!this.nft.apply(turn.toString())) {
            this.empty(next);
            return false;
        }
        this.inUse = next;
        boolean turned = true;
        for (String card : this.nft.cards()) {
            // On its own: a kernel without that hook refuses it, which leaves the chain before routing in force.
            StringBuilder own = new StringBuilder();
            this.chain(own, CHAIN_CARD + card, "ingress device " + card + " priority -500",
                refused.isEmpty() ? List.of() : refusedRules(next, dns, false));
            turned &= this.nft.apply(own.toString());
        }
        if (turned) {
            this.empty(before);   // else a card's chain of before may still read it
        }
        return true;
    }

    /** Replaces who is always let in, in one transaction. */
    synchronized boolean admit(@NonNull Admitted admitted) {
        return !this.nft.isEnabled() || this.isBare() || this.nft.apply(this.admittedLines(admitted));
    }

    /** @return the packets the refused countries' chains dropped, null when they are gone or cannot be read */
    @Nullable Map<String, Long> refusedPackets() {
        List<String> chains = new ArrayList<>(List.of(CHAIN_REFUSED));
        this.nft.cards().forEach(card -> chains.add(CHAIN_CARD + card));
        return this.nft.packetsOf(chains);
    }

    /** @return the packets SSH's chain dropped, null when it is gone or cannot be read */
    @Nullable Map<String, Long> sshPackets() {
        return this.nft.packetsOf(List.of(CHAIN_SSH));
    }

    /** @return whether the kernel holds none of these chains, so nothing has to be taken away */
    private boolean isBare() {
        try {
            return this.nft.chainLines(CHAIN_SSH) == null;
        } catch (IOException unreadable) {
            return false;
        }
    }

    /** An earlier process may have left either generation in use. */
    private void findInUse() {
        if (this.read) {
            return;
        }
        try {
            for (String chain : List.of(CHAIN_SSH, CHAIN_REFUSED)) {
                List<String> lines = this.nft.chainLines(chain);
                if (lines != null && lines.stream().anyMatch(line -> line.contains("_b_v"))) {
                    this.inUse = Generation.B;
                }
            }
            this.read = true;
        } catch (IOException unreadable) {
            Blast.log("NFT: which list of countries is in use could not be read -", unreadable.getMessage());
        }
    }

    private boolean load(@NonNull Generation into, @NonNull String of, @NonNull List<String> networks) {
        StringBuilder sets = new StringBuilder("add table inet ").append(NftService.table()).append('\n');
        for (boolean v6 : new boolean[] {false, true}) {
            emptySet(sets, into.set(of, v6), v6);
        }
        if (!this.nft.apply(sets.toString())) {
            return false;
        }
        for (boolean v6 : new boolean[] {false, true}) {
            List<String> own = networks.stream().filter(network -> network.indexOf(':') >= 0 == v6).toList();
            for (int from = 0; from < own.size(); from += NETWORKS_PER_CALL) {
                StringBuilder part = new StringBuilder();
                NftService.appendElements(part, into.set(of, v6),
                    own.subList(from, Math.min(own.size(), from + NETWORKS_PER_CALL)));
                if (!this.nft.apply(part.toString())) {
                    return false;
                }
            }
        }
        return true;
    }

    private void empty(@NonNull Generation generation) {
        StringBuilder sets = new StringBuilder("add table inet ").append(NftService.table()).append('\n');
        for (String of : List.of("ssh", "refused")) {
            emptySet(sets, generation.set(of, false), false);
            emptySet(sets, generation.set(of, true), true);
        }
        this.nft.apply(sets.toString());
    }

    private static void emptySet(@NonNull StringBuilder lines, @NonNull String set, boolean v6) {
        lines.append("add set inet ").append(NftService.table()).append(' ').append(set).append(" { type ")
            .append(v6 ? "ipv6_addr" : "ipv4_addr").append(" ; flags interval ; }\nflush set inet ")
            .append(NftService.table()).append(' ').append(set).append('\n');
    }

    private @NonNull String admittedLines(@NonNull Admitted admitted) {
        StringBuilder lines = new StringBuilder();
        admittedSet(lines, SET_ADMITTED, admitted.refused());
        admittedSet(lines, SET_ADMITTED_TO_SSH, admitted.ssh());
        return lines.toString();
    }

    private static void admittedSet(@NonNull StringBuilder lines, @NonNull String name,
                                    @NonNull List<String> admitted) {
        for (boolean v6 : new boolean[] {false, true}) {
            String set = name + family(v6);
            emptySet(lines, set, v6);
            NftService.appendElements(lines, set,
                admitted.stream().filter(network -> network.indexOf(':') >= 0 == v6).toList());
        }
    }

    private void chain(@NonNull StringBuilder lines, @NonNull String chain, @NonNull String hook,
                       @NonNull List<String> rules) {
        String named = " inet " + NftService.table() + ' ' + chain;
        lines.append("add chain").append(named).append(" { type filter hook ").append(hook)
            .append(" ; policy accept ; }\nflush chain").append(named).append('\n');
        rules.forEach(rule -> lines.append("add rule").append(named).append(' ').append(rule).append('\n'));
    }

    private static @NonNull List<String> admitting(@NonNull String set) {
        return List.of("ip saddr @" + set + "_v4 accept", "ip6 saddr @" + set + "_v6 accept");
    }

    /** @param tracked whether the hook stands after connection tracking; a card's does not, so it judges TCP alone */
    private static @NonNull List<String> refusedRules(@NonNull Generation of, @NonNull List<Integer> dns,
                                                      boolean tracked) {
        String v4 = "ip saddr @" + of.set("refused", false);
        String v6 = "ip6 saddr @" + of.set("refused", true);
        List<String> rules = new ArrayList<>(admitting(SET_ADMITTED));
        if (!dns.isEmpty()) {
            // Closed, the names this server answers for would be unfindable there, for sites on other servers too.
            rules.add("udp dport " + NftService.portSetLiteral(dns) + " accept");
            rules.add("tcp dport " + NftService.portSetLiteral(dns) + " accept");
        }
        rules.add("tcp flags ack accept");
        rules.add(v4 + " tcp flags syn counter drop");
        rules.add(v6 + " tcp flags syn counter drop");
        if (tracked) {
            rules.add("meta l4proto tcp accept");
            rules.add(v4 + " ct state new counter drop");
            rules.add(v6 + " ct state new counter drop");
        }
        return rules;
    }

    private static @NonNull List<String> sshRules(@NonNull Generation of, @NonNull List<Integer> ports) {
        List<String> rules = new ArrayList<>(admitting(SET_ADMITTED_TO_SSH));
        rules.add("ip saddr @" + of.set("ssh", false) + " accept");
        rules.add("ip6 saddr @" + of.set("ssh", true) + " accept");
        rules.add("tcp flags ack accept");
        rules.add("tcp dport " + NftService.portSetLiteral(ports, List.of(NftService.SSH_PORT))
            + " tcp flags syn counter drop");
        return rules;
    }
}
