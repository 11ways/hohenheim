package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * What a Players tab row shows of one of its player's facts, as {@code hohenheim:cms/cell/game-player-fact} draws it.
 *
 * @param text  the fact in the reader's words ("2h14m", "Operator")
 * @param quiet whether it reads as a quiet mark beside the row rather than a value
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record GamePlayerFact(@NonNull String text, boolean quiet) {
}
