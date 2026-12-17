package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One drive of a server as its page draws it, every word already in the reader's language.
 *
 * @param bay         where it was last seen
 * @param size        its size in words
 * @param model       its model, empty when not known
 * @param serial      its serial, empty when not known
 * @param holds       what it holds
 * @param mark        the one mark of a drive that is not fine (its state, or that it went missing); null for none
 * @param variant     the mark's look, null without a mark
 * @param reason      the line of a drive that is marked or out of use, null for none
 * @param tests       its self-tests
 * @param testsLabel  what opens its own line, naming the drive
 * @param quiet       whether it recedes: the server's own disk, one holding a storage area, or one out of use
 * @param stands      whether its line stands under the row while the row is shut: a drive marked or out of use
 * @param use         what its opened row offers whoever manages the server, null for anyone else
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DriveView(String bay, String size, String model, String serial, String holds, @Nullable String mark,
                        @Nullable BadgeVariant variant, @Nullable String reason, String tests, String testsLabel,
                        boolean quiet, boolean stands, @Nullable DriveUseView use) {
}
