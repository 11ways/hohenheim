package be.elevenways.hohenheim;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What a server's own system waits for, in a word beside its state in the Servers list ("Restart needed").
 *
 * @param url where that server's System tab stands, null for one without
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SystemWordCell(@NonNull String icon, @NonNull Microcopy label, @Nullable String url) {
}
