package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Locale;

/**
 * THE reasons a target cannot be asked at all, each with the short words a screen says it in: no outage and no mark,
 * but never silence either.
 *
 * AIDEV-NOTE: a server without an address of a family asks nothing over it; that is no reason here, it is the normal
 * shape of a round (CheckAnswer.NOT_ASKED). A reason is what a person must change: a target its outbound guard
 * refuses (a name resolving to a private or loopback address) is asked by no server until it points somewhere public
 * or its host declares that network.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum CheckUnasked {

    /** The outbound guard refuses it: it resolves to no public address. */
    NOT_PUBLIC,

    /** The server that asks it has no ping program ({@link ServerPrograms#PING}): its installer brings one. */
    PING_MISSING;

    /** @return the token it is sent by */
    public @NonNull String token() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    /** @return the short words of a list's cell and a page's sentence */
    public @NonNull Microcopy shortWords() {
        return switch (this) {
            case NOT_PUBLIC -> HohenheimMicrocopy.OUTSIDE_CHECK.of("unasked_not_public");
            case PING_MISSING -> HohenheimMicrocopy.OUTSIDE_CHECK.of("unasked_ping_missing");
        };
    }

    /** @return the reason a token names, null for none or one this build does not know */
    public static @Nullable CheckUnasked forToken(@Nullable Object token) {
        for (CheckUnasked reason : values()) {
            if (reason.token().equals(token)) {
                return reason;
            }
        }
        return null;
    }
}
