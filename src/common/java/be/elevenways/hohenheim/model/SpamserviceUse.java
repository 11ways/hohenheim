package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.ui.ColorHue;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Which spam service this Hohenheim uses: THE vocabulary of the one choice (board FO138), stored in
 * {@link SpamserviceInstallationModel#USE}; no row value means none is used.
 *
 * AIDEV-NOTE: both members end in the same mechanism, a spam service at an address with a key; a member only says who
 * made the address and the key ({@link #madeByHohenheim}), so no caller ever branches on it to reach the service.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public enum SpamserviceUse {

    /** Hohenheim runs one as an app of its own and holds its key itself. */
    OWN("own", "server"),

    /** One that runs somewhere else, at the address and with the key an administrator gave. */
    ADDRESS("address", "globe");

    /** The token the one choice and {@code spam_service_set} take for using none; never stored. */
    public static final String NONE = "none";

    private final String token;
    private final String icon;

    SpamserviceUse(@NonNull String token, @NonNull String icon) {
        this.token = token;
        this.icon = icon;
    }

    /** @return the stored token */
    public @NonNull String token() {
        return this.token;
    }

    /** @return the choice's name, as the settings screen and the tools say it */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.SPAMSERVICE.of("use_" + this.token);
    }

    /** @return the icon the choice wears */
    public @NonNull String icon() {
        return this.icon;
    }

    /** @return whether Hohenheim made the address and the key itself (its own app), so nobody gives or sees them */
    public boolean madeByHohenheim() {
        return switch (this) {
            case OWN -> true;
            case ADDRESS -> false;
        };
    }

    /** @return the member carrying {@code token}, null for none or an unknown one (which uses nothing) */
    public static @Nullable SpamserviceUse ofToken(@Nullable String token) {
        return StoredEnum.fromStored(values(), use -> use.token, token,
            "Spamservice use", "the Spamservice installation");
    }

    /** @return the colour the choice wears where it is drawn as a badge */
    public @NonNull ColorHue color() {
        return switch (this) {
            case OWN -> ColorHue.VIOLET;
            case ADDRESS -> ColorHue.BLUE;
        };
    }
}
