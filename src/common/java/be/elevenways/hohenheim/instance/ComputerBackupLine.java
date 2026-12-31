package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One connection of a computer that backs up here, as its place's page says it.
 *
 * @param when    when it began
 * @param arrived what came of it: how much arrived and from where, or why it was turned away
 * @param took    how long it took, null for one that was turned away
 * @param said    what the computer told of it, null while it told nothing
 * @param served  whether it was answered
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ComputerBackupLine(@NonNull Microcopy when, @NonNull Microcopy arrived, @Nullable Microcopy took,
                                 @Nullable Microcopy said, boolean served) {
}
