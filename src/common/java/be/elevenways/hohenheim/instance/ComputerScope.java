package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.common.util.BlastString;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;


/**
 * What of a computer its backups hold; its token is also what the program on that computer goes by.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum ComputerScope {

    HOME,
    WHOLE,
    FOLDERS;

    public @NonNull String token() {
        return BlastString.lower(this.name());
    }

    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.COMPUTER_BACKUPS.of("scope_" + this.token());
    }

    public @NonNull Microcopy help() {
        return HohenheimMicrocopy.COMPUTER_BACKUPS.of("scope_" + this.token() + "_help");
    }

    /** @return the one with this token, null for none */
    public static @Nullable ComputerScope ofToken(@Nullable String token) {
        return BlastCollection.first(values(), each -> each.token().equals(token));
    }
}
