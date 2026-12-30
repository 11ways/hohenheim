package be.elevenways.hohenheim;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * To whom alone a kept server is shown, as its row of the Servers list says it ("Only you").
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SeenByCell(@NonNull Microcopy label) {
}
