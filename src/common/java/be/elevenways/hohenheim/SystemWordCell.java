package be.elevenways.hohenheim;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * What a server's own system waits for, in a word beside its state in the Servers list ("Restart needed").
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SystemWordCell(@NonNull String icon, @NonNull Microcopy label) {
}
