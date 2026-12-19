package be.elevenways.hohenheim.backup;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What an app's Backups tab says around its backups when they go to a Borg repository (board FO144 4a, 4c): where
 * they go and what it keeps, what the next backup removes, that the repository does not answer, and what the list
 * under it is.
 *
 * @param before      the words before the storage's name ("Backups go to")
 * @param storage     the storage's name
 * @param storageHref the storage's page, empty for a reader who may not open it
 * @param after       the words after it (", which keeps 7 daily, 4 weekly and 6 monthly.")
 * @param removes     what the next backup removes, null when it removes nothing
 * @param stops       that the app stands stopped while its Docker volumes are sent and how to avoid it, null when
 *                    its backups stop it for none
 * @param silent      the alert's title while the repository does not answer, null while it answers
 * @param silentBody  the alert's words before the link to the storage's page, null while it answers
 * @param retry       when a schedule backs the app up next ("Hohenheim tries again at ..."), null while it answers or
 *                    no switched-on schedule of the app has a next run established
 * @param silentAfter the alert's words after that link, null while it answers
 * @param footer      what the list is and when it was read, null before the repository was read whole
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@HawkeyeClass
public record BorgBackupsLead(@NonNull Microcopy before, @NonNull String storage, @NonNull String storageHref,
                              @NonNull Microcopy after, @Nullable Microcopy removes, @Nullable Microcopy stops,
                              @Nullable Microcopy silent,
                              @Nullable Microcopy silentBody, @Nullable Microcopy retry,
                              @Nullable Microcopy silentAfter, @Nullable Microcopy footer) {
}
