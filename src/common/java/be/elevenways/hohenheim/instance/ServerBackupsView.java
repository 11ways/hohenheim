package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Whether a server takes the backups of other computers, and where they go (board FO304).
 *
 * @param on     whether it does now
 * @param yes    that they may, naming the server
 * @param press  turns it the other way
 * @param area   where new places go and its room, null while it takes none
 * @param change where that is changed
 * @param reach  where a computer reaches it, null while it takes none
 * @param borg   that what a computer needs there is being made ready, or could not be; null while there is nothing to say
 * @param holds  how many computers it holds and how much, null while it holds none
 * @param list   those computers
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ServerBackupsView(boolean on, @NonNull Microcopy yes, @NonNull String press, @Nullable Microcopy area,
                                @NonNull String change, @Nullable Microcopy reach, @Nullable Microcopy borg,
                                @Nullable Microcopy holds,
                                @NonNull String list) {
}
