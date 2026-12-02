package be.elevenways.hohenheim.model;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.function.Predicate;

/**
 * The first free numbered name: a base followed by the first number from 2 that no record holds yet.
 *
 * AIDEV-NOTE: a NUMBER on purpose, never an English "(copy)": the name is saved as a record's own name and reads the
 * same in every language. What counts as taken (a name, a slug, trashed records included) is the caller's store.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class FreeNames {

    private FreeNames() {
    }

    /** @return the base itself when free, else {@link #numbered} */
    public static @NonNull String firstFree(@NonNull String base, @NonNull String separator,
                                            @NonNull Predicate<String> taken) {
        return taken.test(base) ? numbered(base, separator, taken) : base;
    }

    /** @return the first of {@code base + separator + 2}, {@code ... + 3}, ... that is not taken */
    public static @NonNull String numbered(@NonNull String base, @NonNull String separator,
                                           @NonNull Predicate<String> taken) {
        for (int number = 2; ; number++) {
            String candidate = base + separator + number;
            if (!taken.test(candidate)) {
                return candidate;
            }
        }
    }
}
