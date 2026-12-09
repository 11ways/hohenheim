package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.plumage.component.ScheduleRow;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A server's Screen tab (board FO157 screen 6, FO166 screen 1), every word already in the reader's language.
 *
 * @param title          "Lambik's screen"
 * @param display        its display and what it shows now: "Built-in display, 3840 x 2160. It shows Lambik itself
 *                       now, for 6 more minutes, then Traffic."; null while its helper never read one
 * @param shows          what it shows now, where no display is read: "Lambik's screen shows its console"
 * @param waits          why it cannot be chosen now (no display, a helper older than its arms), in place of the list's
 *                       actions; null when it can
 * @param brightness     the usual brightness, its slider's form; null where it cannot be dimmed or the viewer may not
 * @param brightnessLead the line under it ("Hohenheim leaves the backlight as it is" where none is set), or the one
 *                       line saying the display cannot be dimmed
 * @param refused        the helper's refusal of the last write of the backlight, in a sentence; null for none
 * @param lit            the hours with another brightness, in the order they were added
 * @param addHours       "Add hours with another brightness", null where it cannot be dimmed
 * @param clear          "Leave the backlight as it is", null where no usual brightness is set or hours stand against it
 * @param today          "Today on Lambik's screen"
 * @param day            today by the office clock, the strips' day ({@code 2026-12-09})
 * @param strips         what shows and how bright through the day, two rows
 * @param rows           the rows of what the screen shows, in list order
 * @param form           the choice of one thing shown always, as before there were rows; null where the programme
 *                       takes turns (its list governs), where it cannot be chosen or the viewer may not
 * @param add            "Add something to show", null where it cannot be chosen
 * @param note           what a page is and how the rows take turns
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ServerScreenCard(String title, @Nullable String display, String shows, @Nullable String waits,
                               @Nullable PageFormState brightness, @Nullable String brightnessLead,
                               @Nullable String refused, List<ScreenLineView> lit,
                               @Nullable InvokeActionState addHours, @Nullable InvokeActionState clear, String today,
                               String day, List<ScheduleRow> strips, List<ScreenLineView> rows,
                               @Nullable PageFormState form,
                               @Nullable InvokeActionState add, String note) {
}
