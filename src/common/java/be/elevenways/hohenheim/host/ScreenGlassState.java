package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What a server's own screen's page should show now, as its live part answers it: the page compares it with what it
 * drew and draws again, or lets the browser open an outside address itself.
 *
 * @param drawn what the page draws now, a key compared as a whole
 * @param opens the outside address the browser opens instead of the page, null for none
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ScreenGlassState(String drawn, @Nullable String opens) {
}
