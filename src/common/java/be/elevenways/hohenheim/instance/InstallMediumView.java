package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One ISO volume in an Incus host's managed pool, as the Install media tab lists it.
 *
 * @param bytes its size as the daemon states it, null when it states none
 * @author Jelle De Loecker
 * @since 0.1.0
 */
@HawkeyeClass
public record InstallMediumView(
    @NonNull String name,
    @NonNull String description,
    @Nullable Long bytes
) {
}
