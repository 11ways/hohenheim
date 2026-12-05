package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A job or a device that reports in by itself at its route (ReportIns): its silence past its rhythm and a grace of a
 * tenth of it, at least two minutes, is the outage. Nothing is expected before its first report.
 *
 * AIDEV-NOTE: the one kind no server asks: the server that holds it reads when it last reported (ReportIns keeps it
 * on its open outage row) into the target ({@link CheckTarget#reportedAt}); any other server holds none.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ReportsInCheck implements CheckKind {

    /** The rhythms a thing may report in at, in minutes: 5 and 15 minutes, an hour, a day, a week. */
    public static final List<Integer> RHYTHMS = List.of(5, 15, 60, 1440, 10080);

    /** The rhythm a thing that reports in keeps where none was asked: every day, as the watch form opens on. */
    public static final int DEFAULT_RHYTHM = 1440;

    /** The least grace past a rhythm. */
    static final Duration LEAST_GRACE = Duration.ofMinutes(2);

    ReportsInCheck() {
    }

    @Override
    public @NonNull String token() {
        return "reports_in";
    }

    @Override
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("kind_reports_in");
    }

    @Override
    public boolean perFamily() {
        return false;
    }

    @Override
    public boolean askedByOwnerOnly() {
        return true;
    }

    @Override
    public boolean asksOut() {
        return false;
    }

    @Override
    public @NonNull CheckAnswer ask(@NonNull CheckTarget target, @Nullable CheckFamily family,
                                    @NonNull CheckAsker asker) {
        Instant last = target.reportedAt();
        Integer rhythm = target.rhythmMinutes();
        if (last == null || rhythm == null) {
            return CheckAnswer.NOT_ASKED;
        }
        Duration every = Duration.ofMinutes(rhythm);
        Duration grace = grace(rhythm);
        return Now.instant().isAfter(last.plus(every).plus(grace))
            ? new CheckAnswer.Failed(CheckFailure.NO_REPORT, null)
            : new CheckAnswer.Answered(CheckFailure.ANSWERED, 0);
    }

    /** @return how late past its rhythm a report may come before it is an outage: a tenth, at least two minutes */
    public static @NonNull Duration grace(int rhythmMinutes) {
        Duration grace = Duration.ofMinutes(rhythmMinutes).dividedBy(10);
        return grace.compareTo(LEAST_GRACE) < 0 ? LEAST_GRACE : grace;
    }

    @Override
    public @NonNull Microcopy down(@NonNull CheckTarget target, @Nullable CheckFamily family) {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("report_down_subject").withArg("name", target.name());
    }

    @Override
    public @NonNull Microcopy still(@NonNull CheckTarget target) {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("report_still_subject").withArg("name", target.name());
    }

    @Override
    public @NonNull Microcopy again(@NonNull CheckTarget target) {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("report_again_subject").withArg("name", target.name());
    }
}
