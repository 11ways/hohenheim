package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What a server's own screen's page should show now, as its live part answers it: the page compares it with what it
 * drew and draws again, or lets the browser open an outside address itself.
 *
 * AIDEV-NOTE: a screen whose programme takes turns (several rows, or rows with hours; board FO166) never leaves its
 * page and never opens an outside address itself: it draws Hohenheim's own picture of each turn in place and loads
 * itself again when the turn ends, so the clock alone moves it on. An outside address of a turn is opened over it by
 * the screen's unit in a browser of its own (ServerScreenPages#OPENS_HEADER), out of this page's reach and it out of
 * the outside page's.
 *
 * @param drawn  what the page draws now, a key compared as a whole
 * @param opens  the outside address the browser opens instead of the page, null for none; never followed while the
 *               screen takes turns
 * @param itself the server itself as its picture draws it in place (ScreenShows.inPlace), null for any other picture
 * @param turns  whether the screen takes turns
 * @param waitMs how long until the turn ends, in milliseconds and at least a second; null where it does not end by
 *               the clock
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ScreenGlassState(String drawn, @Nullable String opens, @Nullable ServerGlassView itself, boolean turns,
                               @Nullable Integer waitMs) {
}
