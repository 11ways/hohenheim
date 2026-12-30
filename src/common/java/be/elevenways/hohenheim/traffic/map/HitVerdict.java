package be.elevenways.hohenheim.traffic.map;

import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.zenit.common.orm.field.StorageKeyed;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE vocabulary of what this installation judged a request to be, as a live hit carries it
 * ({@link be.elevenways.zenit.traffic.common.HitFacts#verdict}); a request nothing was judged of carries none.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum HitVerdict implements StorageKeyed {

    /** A call from one of our own servers. */
    OWN("own"),
    /** A request a signal judged an attack, and what it was answered. */
    ATTACK("attack"),
    /** The attack that crossed the threshold: its address is banned from here on. */
    BANNED("banned"),
    /** A request of an address already banned, stopped at the door. */
    DOOR("door");

    private final @NonNull String key;

    HitVerdict(@NonNull String key) {
        this.key = key;
    }

    @Override
    public @NonNull String storageKey() {
        return this.key;
    }

    /** @return the verdict a hit's key names, null for one this build does not know, which is then drawn as nothing */
    static @Nullable HitVerdict of(@NonNull String key) {
        return BlastCollection.first(values(), verdict -> verdict.key.equals(key));
    }
}
