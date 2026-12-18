package be.elevenways.hohenheim.backup;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Where a backup of an app is browsed, under the app's Backups tab (board FO144 4d): the trail back to its backups,
 * the backup's time, and that nothing here changes.
 *
 * @param backupsHref the app's Backups tab
 * @param backups     that tab's name
 * @param taken       the backup's time, as its row names it
 * @param lead        the line under the trail
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@HawkeyeClass
public record BackupFilesTrail(@NonNull String backupsHref, @NonNull Microcopy backups, @NonNull Microcopy taken,
                               @NonNull Microcopy lead) {
}
