package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * THE one shell program that brings a running member's routes level with its cards ({@link NetworkCard#routes}): run
 * inside a guest that keeps no routes by a daemon of its own (ifupdown), and in a Docker app's network namespace.
 *
 * AIDEV-NOTE: every route written carries {@link #PROTOCOL}, and only a route carrying it is ever taken away, so a
 * route of the operator's own stays. busybox's {@code ip route show proto} lists every route whatever the protocol,
 * while its {@code ip route del ... proto} does match on it (measured on Daystrom 2026-12-22, Alpine 3.22): the delete
 * is what tells them apart, and its failure on any other route is no failure.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class CardRoutes {

    /** The route protocol a route of Hohenheim's carries: a number no routing daemon of a distribution uses. */
    static final int PROTOCOL = 72;

    private CardRoutes() {
    }

    /**
     * @param cards every card whose routes the member holds, each range on one card alone ({@link
     *              NetworkCard#routedOnce})
     * @param named whether each route names its card by {@link NetworkCard#guestName}, one that is not there yet left
     *              out; else the kernel finds the card by the address the route leads through
     * @return shell lines exiting non-zero, printing why, when a wanted route could not be written
     */
    static @NonNull String script(@NonNull List<NetworkCard> cards, boolean named) {
        StringBuilder wanted = new StringBuilder(" ");
        StringBuilder writes = new StringBuilder();
        for (NetworkCard card : cards) {
            for (NetworkCard.Route route : card.routes()) {
                wanted.append(route.range()).append(' ').append(shown(route.range())).append(' ');
                if (named) {
                    writes.append("[ ! -e /sys/class/net/").append(card.guestName()).append(" ] || ");
                }
                writes.append(replace(card, route, named)).append(" || exit 1\n");
            }
        }
        // Written before anything is taken away: a write that fails leaves the member every range it had.
        return writes + "for r in $(ip route show proto " + PROTOCOL + " 2>/dev/null | cut -d' ' -f1); do\n"
            + "  case '" + wanted + "' in *\" $r \"*) ;; *) ip route del \"$r\" proto " + PROTOCOL
            + " 2>/dev/null || true ;; esac\ndone\n";
    }

    /** @return the command writing one route, as the script runs it and as an ifupdown stanza keeps it */
    static @NonNull String replace(@NonNull NetworkCard card, NetworkCard.@NonNull Route route, boolean named) {
        return "ip route replace " + route.range() + " via " + route.via()
            + (named ? " dev " + card.guestName() : "") + " proto " + PROTOCOL;
    }

    /** @return a range as {@code ip route show} prints it: one address without its length */
    private static @NonNull String shown(@NonNull String range) {
        return range.endsWith("/32") ? range.substring(0, range.length() - 3) : range;
    }
}
