package be.elevenways.hohenheim.server.security;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * THE one home of the rules the VPN client Hohenheim runs on a machine (NetBird, VpnLanRoute) puts above the rules of
 * every other owner's filter chain on the forward and input hooks, as the kernel lists them with their counts left out.
 *
 * AIDEV-NOTE: NetBird's client (0.84.1, client/firewall/nftables/chains_linux.go acceptExternalChainsRules) inserts
 * them at the HEAD of every filter chain of any other table hooked on forward or input, at its start and again about
 * half a second after any table or chain is made on the machine (its netlink monitor), Hohenheim's own writes of its
 * chains included. Measured with the client's own code at that version in a throwaway network namespace on Daystrom
 * (kernel 7.1.5, nft 1.1.6, 2026-12-17): the listing right after a write is exact, two seconds later these lines lead
 * it again; a chain of the output hook gets none; the client's stop takes them away. No setting of the client keeps it
 * out of one table: only its own table, firewalld's and iptables' tables are left alone, and switching its firewall
 * off (--disable-firewall) drops its own ACLs and the routing it does for the local network with them. So they are
 * known, positively: exactly these lines, for the interface the machine's own client is enrolled on, and only as the
 * first lines of a chain, never between or below Hohenheim's rules.
 *
 * @param iface the interface the client's VPN devices arrive on, {@code wt0}
 */
public record VpnClientAccepts(@NonNull String iface) {

    /** @return the lines the client may put above the rules of a chain on {@code hook}, none for another hook */
    public @NonNull List<String> lines(@NonNull String hook) {
        String in = "iifname \"" + this.iface + "\" counter accept";
        return switch (hook) {
            case "forward" -> List.of("oifname \"" + this.iface + "\" ct state established,related counter accept",
                in);
            case "input" -> List.of(in);
            default -> List.of();
        };
    }

    /**
     * @param listed a chain's rules as the kernel lists them ({@link NftChains#uncounted}), null for one absent
     * @return the rules below the client's lines that lead the chain, each line counted once; the listing itself where
     *         none leads it
     */
    public @Nullable List<String> below(@Nullable List<String> listed, @NonNull String hook) {
        if (listed == null) {
            return null;
        }
        List<String> known = lines(hook);
        Set<String> seen = new HashSet<>();
        int first = 0;
        while (first < listed.size() && known.contains(listed.get(first)) && seen.add(listed.get(first))) {
            first++;
        }
        return first == 0 ? listed : List.copyOf(listed.subList(first, listed.size()));
    }
}
