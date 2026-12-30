package be.elevenways.hohenheim.server.dns;

import be.elevenways.protoblast.common.net.IpRanges;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.InetAddress;
import java.util.List;

/**
 * Who may ask one listener and which view answers each of them, decided by the sender's address alone: the sides in
 * order, then everyone else.
 *
 * AIDEV-NOTE: ONE declared thing so that one socket can answer the world from the public zones and one network from
 * its own names (the public listener holds 0.0.0.0:53, so a network's address cannot be bound a second time). A
 * sender no side takes and no view for everyone else gets no answer at all, not even REFUSED: its datagram is dropped
 * and its connection closed before anything is read.
 *
 * @param sides        the networks answered from a view of their own, the first holding the sender deciding
 * @param everyoneElse the view every other sender is answered from, null to answer nobody else
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record DnsAudience(@NonNull List<Side> sides, @Nullable DnsView everyoneElse) {

    /**
     * One network answered from a view of its own.
     *
     * @param from the senders it takes, by their address
     */
    public record Side(IpRanges.@NonNull Range from, @NonNull DnsView view) {
    }

    public DnsAudience {
        sides = List.copyOf(sides);
    }

    /** @return everyone answered from one view, as every listener was before sides existed */
    public static @NonNull DnsAudience everyone(@NonNull DnsView view) {
        return new DnsAudience(List.of(), view);
    }

    /** @return the same audience with these sides in place of its own */
    public @NonNull DnsAudience withSides(@NonNull List<Side> taking) {
        return new DnsAudience(taking, this.everyoneElse);
    }

    /** @return the view a sender is answered from, null when it gets no answer */
    public @Nullable DnsView viewFor(@NonNull InetAddress sender) {
        byte[] address = sender.getAddress();
        for (Side side : this.sides) {
            if (side.from().matches(address)) {
                return side.view();
            }
        }
        return this.everyoneElse;
    }
}
