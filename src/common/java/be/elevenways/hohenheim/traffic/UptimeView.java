package be.elevenways.hohenheim.traffic;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.plumage.chart.MarkState;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * An address's Uptime tab as its partial draws it: who asks it since when, the last hour per asking server, the
 * figures, the months, the answer-time graph and the closed outages.
 *
 * @param asked     the sentence under the tabs: who asks it, since when
 * @param askers    one row of marks per asking server
 * @param scaleFrom the time under the first mark of those rows
 * @param scaleTo   the time under the last
 * @param figures   the answer time now, the shares and the slow share
 * @param months    the twelve short month names, in the reader's words
 * @param years     the months table, the newest year first; empty when nothing was counted
 * @param graph     the answer time, through the Traffic screen's own switch and chart
 * @param outages   the closed outages of the last year, the newest first
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record UptimeView(@NonNull Microcopy asked, @NonNull List<Asker> askers, @NonNull Microcopy scaleFrom,
                         @NonNull Microcopy scaleTo, @NonNull List<TrafficView.Figure> figures,
                         @NonNull List<String> months, @NonNull List<Year> years, @Nullable TrafficView graph,
                         @NonNull List<Outage> outages) {

    /**
     * One asking server's last hour.
     *
     * @param reading what its marks say to a reader who cannot see them
     */
    @HawkeyeClass
    public record Asker(@NonNull String name, @NonNull List<MarkState> marks, @NonNull String reading) {
    }

    /**
     * One year of the months table.
     *
     * @param months twelve cells, January first
     */
    @HawkeyeClass
    public record Year(int year, @NonNull List<Share> months, @NonNull Share whole) {
    }

    /**
     * One share of the months table.
     *
     * @param value the share, null for a month nothing was counted in
     * @param calm  whether it is a whole 100%, drawn quiet
     */
    @HawkeyeClass
    public record Share(@Nullable Microcopy value, boolean calm) {
    }

    /**
     * One closed outage.
     *
     * @param what what happened, in words
     */
    @HawkeyeClass
    public record Outage(@NonNull Microcopy from, @NonNull Microcopy until, @NonNull Microcopy lasted,
                         @NonNull Microcopy what) {
    }
}
