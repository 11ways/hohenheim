package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * The two IP families an address is asked over, each on its own, so a dead family is never hidden by a live one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum CheckFamily {

    IPV4("ipv4", 4),
    IPV6("ipv6", 6);

    private final @NonNull String token;
    private final int digit;

    CheckFamily(@NonNull String token, int digit) {
        this.token = token;
        this.digit = digit;
    }

    /** @return the token it is stored and sent by */
    public @NonNull String token() {
        return this.token;
    }

    /** @return the last digit of a failure's counted status over this family */
    int digit() {
        return this.digit;
    }

    /** @return whether {@code address} is of this family */
    public boolean admits(@NonNull InetAddress address) {
        return switch (this) {
            case IPV4 -> address instanceof Inet4Address;
            case IPV6 -> address instanceof Inet6Address;
        };
    }

    /** @return its name, as a person reads it ("IPv6") */
    public @NonNull Microcopy label() {
        return switch (this) {
            case IPV4 -> HohenheimMicrocopy.OUTSIDE_CHECK.of("family_ipv4");
            case IPV6 -> HohenheimMicrocopy.OUTSIDE_CHECK.of("family_ipv6");
        };
    }

    /** @return the family a token names, null for none */
    public static @Nullable CheckFamily forToken(@Nullable String token) {
        for (CheckFamily family : values()) {
            if (family.token.equals(token)) {
                return family;
            }
        }
        return null;
    }
}
