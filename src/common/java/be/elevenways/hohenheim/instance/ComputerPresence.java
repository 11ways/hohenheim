package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastCollection;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * How often a computer that backs up here is on, and so after how long without a backup something is wrong.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum ComputerPresence {

    OFTEN_OFF("often_off", 7),
    USUALLY_ON("usually_on", 2);

    private final String token;
    private final int silentDays;

    ComputerPresence(@NonNull String token, int silentDays) {
        this.token = token;
        this.silentDays = silentDays;
    }

    public @NonNull String token() {
        return this.token;
    }

    /** @return after how many days without a backup its page says so */
    public int silentDays() {
        return this.silentDays;
    }

    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.COMPUTER_BACKUPS.of(this.token);
    }

    public @NonNull Microcopy help() {
        return HohenheimMicrocopy.COMPUTER_BACKUPS.of("silent_after").withArg("days", this.silentDays);
    }

    /** @return the one with this token, null for none */
    public static @Nullable ComputerPresence ofToken(@Nullable String token) {
        return BlastCollection.first(values(), each -> each.token.equals(token));
    }
}
