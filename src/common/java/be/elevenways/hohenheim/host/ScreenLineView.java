package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One line of a server's Screen tab (board FO166 screen 1): a row of what its screen shows, or hours with another
 * brightness, every word already in the reader's language.
 *
 * @param shows  what it shows ("Lambik itself"), or the brightness ("40%")
 * @param quiet  the quiet words beside it ("Standard, dark", "status.example.be"); empty for none
 * @param when   "Always", "Monday to Friday, 08:00 to 09:30"
 * @param stays  "10 minutes", or "The whole time" where it shows alone in its hours; empty for brightness hours
 * @param now    whether it is on the screen now
 * @param change its Change, null where the viewer may not
 * @param remove its Remove, null where the viewer may not
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ScreenLineView(String shows, String quiet, String when, String stays, boolean now,
                             @Nullable InvokeActionState change, @Nullable InvokeActionState remove) {
}
