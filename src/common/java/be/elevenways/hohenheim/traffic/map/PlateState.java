package be.elevenways.hohenheim.traffic.map;

import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.zenit.common.orm.field.StorageKeyed;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Whether a server of the world map tells its traffic now. Only a live one is drawn with figures; nothing is guessed of
 * any other.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum PlateState implements StorageKeyed {

    /** It tells its traffic. */
    LIVE("live"),
    /** It was asked and has not answered yet. */
    WAITING("waiting"),
    /** It does not answer, or refuses to. */
    AWAY("away"),
    /** It answers, but its version does not know this question yet. */
    OLDER("older");

    private final @NonNull String key;

    PlateState(@NonNull String key) {
        this.key = key;
    }

    @Override
    public @NonNull String storageKey() {
        return this.key;
    }

    /** @return the state of this key; {@link #AWAY} for one this build does not know, of which nothing may be drawn */
    public static @NonNull PlateState of(@NonNull String key) {
        PlateState known = BlastCollection.first(values(), state -> state.key.equals(key));
        return known == null ? AWAY : known;
    }
}
