package be.elevenways.hohenheim.traffic.map;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What is pressed on the world map, whose sheet the page then shows: a country, a server, or nothing.
 *
 * @param country a country's code, null when none is pressed
 * @param server  a plate's key, null when none is pressed
 * @param every   whether its sheet lists everything that was stopped instead of the latest few
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record WorldMapPick(@Nullable String country, @Nullable String server, boolean every) {

    public static final WorldMapPick NONE = new WorldMapPick(null, null, false);

    public static @NonNull WorldMapPick country(@NonNull String code) {
        return new WorldMapPick(code, null, false);
    }

    public static @NonNull WorldMapPick server(@NonNull String key) {
        return new WorldMapPick(null, key, false);
    }

    public boolean isNone() {
        return this.country == null && this.server == null;
    }

    @NonNull WorldMapPick listing(boolean every) {
        return new WorldMapPick(this.country, this.server, every);
    }
}
