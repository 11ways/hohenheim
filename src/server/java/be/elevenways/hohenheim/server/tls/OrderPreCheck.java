package be.elevenways.hohenheim.server.tls;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.dns.AuthoritativeAddresses;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * THE HTTP-01 pre-check of a certificate order: whether a name's own nameservers let an order for it be placed, asked
 * the same way for an order a person places and one Hohenheim places by itself.
 *
 * AIDEV-NOTE: a pre-check, never authority (Let's Encrypt's validation decides); it only keeps an order that cannot
 * work from reaching the CA. The two placements differ in what they need: a person's order is refused only where this
 * host KNOWS the name cannot reach it (it declares a public address, so a held address behind a CDN or a floating
 * address keeps its orders), while an order nobody asked for by name (a new address's automatic certificate, a
 * background retry of an order that never issued) is placed only where the nameservers say the name points HERE.
 * Rehearsal R17 (2026-12-03): on a host declaring nothing, a mistyped hostname placed a production order at once and
 * its certificate kept retrying the CA.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class OrderPreCheck {

    /** Who places an order: what the pre-check needs of where its names point. */
    public enum Placement {

        /** A person ordered these names: refused where this host knows they cannot reach it. */
        ASKED,

        /** Hohenheim orders by itself: placed only where the names' nameservers say they point here. */
        AUTOMATIC;

        /** @return whether an order needs the nameservers' word that the name points here */
        boolean needsPointsHere() {
            return switch (this) {
                case ASKED -> false;
                case AUTOMATIC -> true;
            };
        }
    }

    private OrderPreCheck() {
    }

    /**
     * Judges an HTTP-01 order's names.
     *
     * AIDEV-NOTE: a private name is refused before anything is asked: it answers only inside, so no nameserver of the
     * world is asked whether it resolves, and only a DNS-01 proof in its real zone can prove it.
     *
     * @return why an HTTP-01 order for the first refused name is not placed, null when every name passes
     */
    public static @Nullable Microcopy refusal(@NonNull List<String> hostnames, @NonNull Placement placement) {
        for (String hostname : hostnames) {
            if (PrivateNames.isPrivate(hostname)) {
                return copy("private_name_needs_dns").withArg("hostname", hostname);
            }
        }
        for (String hostname : hostnames) {
            Microcopy refused = refusal(hostname, HostnameReach.atSource(hostname), placement);
            if (refused != null) return refused;
        }
        return null;
    }

    /**
     * THE rule of the pre-check, over what the name's nameservers answered.
     *
     * @return why an order for the name is not placed, null when it may be
     */
    public static @Nullable Microcopy refusal(@NonNull String hostname, HostnameReach.@NonNull AtSource source,
                                              @NonNull Placement placement) {
        HostnameReach.Reach reach = source.reach();
        boolean strict = placement.needsPointsHere();
        if (reach == null) {
            if (!strict && !source.declared()) return null;
            AuthoritativeAddresses.Asked asked = Objects.requireNonNull(source.asked(), "an unsettled answer was asked");
            // No zone found with levels unanswered: nobody could be asked in time, which says nothing of the name.
            return copy(asked.zone() == null ? "nameservers_not_asked" : "nameservers_unsettled")
                .withArg("hostname", hostname).withArg("answers", asked.said());
        }
        return switch (reach.verdict()) {
            case POINTS_HERE -> null;
            // Each nameserver is named with its own answer, never the addresses merged (rehearsal R17B N2); a name
            // its zone's servers all say does not exist is one line naming the zone, never one per server (N3).
            case POINTS_ELSEWHERE -> strict || reach.declared() ? copy("does_not_point_here")
                .withArg("hostname", hostname).withArg("answers", source.asked() == null
                    ? String.join(", ", reach.addresses()) : source.asked().said()) : null;
            case UNRESOLVED -> !strict && !reach.declared() ? null
                : source.asked() != null && source.asked().absent() ? copy("does_not_exist")
                    .withArg("hostname", hostname).withArg("zone", source.asked().zone())
                : copy("does_not_resolve").withArg("hostname", hostname)
                    .withArg("answers", source.asked() == null ? "-" : source.asked().said());
            // atSource asks the nameservers and waits, so CHECKING and NOT_CHECKED never come from it; like UNKNOWN
            // they leave this host unable to tell.
            case UNKNOWN, CHECKING, NOT_CHECKED -> strict ? copy("cannot_tell_reach").withArg("hostname", hostname)
                : null;
        };
    }

    private static @NonNull Microcopy copy(@NonNull String key) {
        return HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of(key);
    }
}
