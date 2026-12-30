package be.elevenways.hohenheim.ports;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Who a port lets in when not everyone may reach it: the local network of its server, these addresses, or both; a port
 * without one lets in anyone who reaches its server.
 *
 * AIDEV-NOTE: spelled {@code local}, an address or a CIDR block, comma-separated, each address kept in the kernel's
 * own rendering (a block's host bits cleared, a single address without its prefix), because the firewall compares the
 * rules it wrote with the kernel's listing of them word for word (NftChains).
 *
 * @param localNetwork whether the computers of the server's own local network are let in
 * @param addresses    the addresses and blocks let in, canonical, without duplicates
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record PortFrom(boolean localNetwork, @NonNull List<String> addresses) {

    /** The source naming the server's local network. */
    public static final String LOCAL = "local";

    /** The word between a port's spelling and its sources. */
    public static final String SEPARATOR = " from ";

    public PortFrom {
        addresses = List.copyOf(addresses);
        if (!localNetwork && addresses.isEmpty()) {
            throw new IllegalArgumentException("a port's sources name the local network or an address");
        }
    }

    /**
     * @param field the field a refusal is shown on
     * @param name  the port's name, for the refusal
     * @return the sources {@code text} spells
     * @throws Violations {@code port_from_invalid} naming the first source that
     *         is neither {@code local} nor an address or block, or for no source at all
     */
    public static @NonNull PortFrom parse(@NonNull String field, @NonNull String name, @NonNull String text) {
        boolean local = false;
        Set<String> addresses = new LinkedHashSet<>();
        for (String part : text.split(",")) {
            String source = part.trim();
            if (source.isEmpty()) {
                continue;
            }
            if (LOCAL.equalsIgnoreCase(source)) {
                local = true;
                continue;
            }
            String canonical = canonical(source);
            if (canonical == null) {
                throw invalid(field, name, source);
            }
            addresses.add(canonical);
        }
        if (!local && addresses.isEmpty()) {
            throw invalid(field, name, text);
        }
        return new PortFrom(local, new ArrayList<>(addresses));
    }

    /** @return the sources as stored: {@code local} first, then each address */
    public @NonNull String spec() {
        List<String> parts = new ArrayList<>();
        if (this.localNetwork) {
            parts.add(LOCAL);
        }
        parts.addAll(this.addresses);
        return String.join(",", parts);
    }

    /** @return who this lets in, in the reader's words: the local network, the address, the addresses */
    public @NonNull Microcopy who() {
        String listed = String.join(", ", this.addresses);
        if (this.addresses.isEmpty()) {
            return HohenheimMicrocopy.OWN_NETWORK.of("reach_who_local");
        }
        return HohenheimMicrocopy.OWN_NETWORK.of(this.localNetwork ? "reach_who_local_and" : "reach_who_addresses")
            .withArg("count", this.addresses.size()).withArg("addresses", listed);
    }

    /**
     * @return an address or block in the kernel's rendering: host bits cleared, a single address bare; null for text
     *         that is neither
     */
    public static @Nullable String canonical(@NonNull String source) {
        IpRanges.Range range = AccessRuleModel.parseNetwork(source);
        if (range == null) {
            return null;
        }
        byte[] network = range.network().clone();
        int prefix = range.prefixLength();
        for (int bit = prefix; bit < network.length * 8; bit++) {
            network[bit / 8] &= (byte) ~(0x80 >> (bit % 8));
        }
        String address = IpRanges.format(network);
        return prefix == network.length * 8 ? address : address + "/" + prefix;
    }

    private static @NonNull Violations invalid(@NonNull String field, @NonNull String name,
                                               @NonNull String source) {
        return Violations.ofField(field, source,
            HohenheimMicrocopy.VIOLATIONS.of("port_from_invalid").withArg("name", name).withArg("source", source));
    }
}
