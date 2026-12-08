package be.elevenways.hohenheim.network;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The one quiet line under a public record's name that answers differently on a local network (board FO162 screen
 * 3): "On the local network of Kumulus it answers 10.47.0.2.", the network linked to its page.
 *
 * @param network the network's name in words, "the local network of Kumulus"
 * @param href    its page, empty for a reader who does not open it
 * @param answers what follows the link, "it answers 10.47.0.2."
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record InsideAnswerCell(@NonNull Microcopy network, @NonNull String href, @NonNull Microcopy answers) {
}
