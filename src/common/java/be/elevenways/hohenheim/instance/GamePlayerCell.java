package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A Players tab row's menu cell, as {@code hohenheim:cms/cell/game-player-menu} draws it.
 *
 * @param player the player the row names
 * @param menu   what the row's list offers for them, null where the viewer may send none or the list offers none
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record GamePlayerCell(@NonNull String player, @Nullable GamePlayerMenu menu) {
}
