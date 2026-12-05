package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Where a server's own screen is chosen (board FO157 screen 6), every word already in the reader's language.
 *
 * @param title   "Lambik's screen"
 * @param display its display: "Built-in display, 5120 x 2880"; null while its helper never read one
 * @param shows   what it shows now: "Lambik's screen shows its console"
 * @param waits   why it cannot be chosen now (no display, a helper older than its arms), in place of the form; null
 *                when it can
 * @param form    the choice, null when it cannot be chosen or the viewer may not
 * @param note    what a page is: nobody signed in, no keyboard, a video in a loop without sound
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ServerScreenCard(String title, @Nullable String display, String shows, @Nullable String waits,
                               @Nullable PageFormState form, String note) {
}
