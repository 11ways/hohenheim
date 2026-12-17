package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What a drive's opened row offers whoever manages its server (board FO187 screens 7 and 8): "Take out of use" with
 * its dialog, "Put back in use" acting at once, or why it cannot be taken out of use.
 *
 * @param button  the button's words, null where the drive cannot be taken out of use
 * @param press   where the button's hidden form posts: server_set's {@code drives} over this drive alone
 * @param form    the id of that hidden form
 * @param title   the dialog's title, null for a button that acts at once
 * @param about   the dialog's line under its title: its bay, size and serial
 * @param says    the dialog's paragraphs, what taking it out of use changes
 * @param confirm the dialog's confirming button
 * @param cancel  the dialog's Cancel
 * @param refused why it cannot be taken out of use, in server_set's own words; null where it can
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DriveUseView(@Nullable String button, String press, String form, @Nullable String title, String about,
                           List<String> says, String confirm, String cancel, @Nullable String refused) {
}
