package be.elevenways.hohenheim;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A usage list cell: how full one thing is (a host's booked memory against its budget, its disk, a volume against its
 * size limit), as a bar and in words.
 *
 * @param measured  whether a reading with a limit exists; without one there is no bar, only the words
 * @param percent   the used share as a whole percentage, 0 when there is no bar
 * @param text      the amounts in words, or why there are none
 * @param warningAt the percentage the bar turns to warning at, null for the bar's own
 * @param dangerAt  the percentage the bar turns to danger at, null for the bar's own
 * @author Jelle De Loecker
 * @since  0.9.0
 */
@HawkeyeClass
public record UsageCell(boolean measured, int percent, @NonNull Microcopy text, @Nullable Integer warningAt,
                        @Nullable Integer dangerAt) {

    /** A cell whose bar keeps its own tones. */
    public UsageCell(boolean measured, int percent, @NonNull Microcopy text) {
        this(measured, percent, text, null, null);
    }
}
