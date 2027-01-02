package be.elevenways.hohenheim.traffic;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.plumage.chart.ChartSeries;
import be.elevenways.plumage.chart.ChartType;
import be.elevenways.plumage.chart.ChartValueKind;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * What a server or an app is doing, now and over a chosen span, as one part draws it (board FO158): the span choice,
 * the Processor, Memory and Network cards, each its figure now over its graph of the span, and a server's Disks.
 *
 * AIDEV-NOTE: built server-side by UsageScreens from the kept levels (UsageReads) and the last reading; the figures
 * now are the seed the element replaces with the live hub's samples while it holds its link (InstanceStats.now), so
 * a page never shows an old figure as now: a server not read lately seeds none. One part for a server and an app:
 * an app's figures are of its own cores and limit, a server's of its whole machine.
 *
 * @param subject         the live link's subject: a server's id, or an app's key (its id, a linked server's app's key)
 * @param server          whether the subject is a server, whose link is the server's channel
 * @param live            whether the element opens its live link (an app that runs, a server whose kernel is read)
 * @param choice          the span shown and the spans it steps to
 * @param now             the figures now as last read, null parts where none is known
 * @param cores           what a processor share is of: a server's cores, an app's limit; null for an app without one
 * @param processorAbsent the words drawn in place of the processor graph when the driver reads no processor, null
 *                        to draw it
 * @param processorFacts  the facts under the processor graph (temperature, the highest moment, waiting)
 * @param memoryFacts     the facts under the memory graph beside Free, which follows the figure now (swap)
 * @param memoryNote      the line under them (the disk cache inside Free, a machine's own cache), null for none
 * @param disksLead       the Disks card's sentence, null for a part without one (an app's)
 * @param disks           a server's filesystems that matter, none for an app
 * @param diskWarningAt   the percentage a disk's meter warns from, the one disk judgement's (DiskFill)
 * @param diskDangerAt    the percentage it is an error from
 * @param memoryShort     whether the memory is short now (a server's memory rule holds), its figure and Free then
 *                        drawn in the warning tone
 * @author Jelle De Loecker
 * @since  0.1.0
 */
@HawkeyeClass
public record UsageView(@NonNull String subject, boolean server, boolean live, @NonNull SpanChoice choice,
                        @NonNull Now now, @Nullable Double cores, @Nullable Microcopy processorAbsent,
                        @NonNull Graph processor, @NonNull Graph memory, @NonNull Graph network,
                        @NonNull List<Fact> processorFacts, @NonNull List<Fact> memoryFacts,
                        @Nullable Microcopy memoryNote, @Nullable Microcopy disksLead, @NonNull List<Disk> disks,
                        int diskWarningAt, int diskDangerAt, boolean memoryShort) {

    /**
     * The figures now.
     *
     * @param processor           the processor in use as a whole percentage of {@link UsageView#cores}, null
     *                            unknown
     * @param processorUnreported whether the driver reads this one no processor at all
     * @param memoryUsed          the memory in use in bytes, null unknown
     * @param memoryTotal         what it is in use of (a server's memory, an app's limit), null for none
     * @param received            bytes received a second, null unknown
     * @param sent                bytes sent a second, null unknown
     */
    @HawkeyeClass
    public record Now(@Nullable Long processor, boolean processorUnreported, @Nullable Long memoryUsed,
                      @Nullable Long memoryTotal, @Nullable Long received, @Nullable Long sent) {

        /** Nothing known now. */
        public static final Now NONE = new Now(null, false, null, null, null, null);
    }

    /**
     * One card's graph of the span.
     *
     * @param valueKind what its values are
     * @param yMax      the axis' top (100 percent, a server's memory), null to fit the values
     * @param series    its series, an app's in the colour it wears in every graph
     * @param opens     each step's label to the address that opens it one step finer, empty where none is finer
     * @param empty     the words in place of the graph while the span kept nothing of it, null while it kept some
     */
    @HawkeyeClass
    public record Graph(@NonNull String key, @NonNull Microcopy label, @NonNull ChartType type, boolean stacked,
                        @NonNull ChartValueKind valueKind, @Nullable Double yMax, @NonNull List<ChartSeries> series,
                        @NonNull Map<String, String> opens, @Nullable Microcopy empty) {
    }

    /**
     * One fact under a graph.
     *
     * @param href  where its value leads (the highest moment's step), null for nowhere
     * @param watch whether the value is the one that is wrong, drawn in the warning tone
     */
    @HawkeyeClass
    public record Fact(@NonNull String key, @NonNull Microcopy label, @NonNull Microcopy value, @Nullable String href,
                       boolean watch) {
    }

    /**
     * One filesystem that matters.
     *
     * @param name    what it holds ("System", a storage area's name), or where it is mounted
     * @param shown   its use in words ("38 GB of 118 GB")
     * @param percent how full it is, 0 to 100
     * @param added   what the span added in words, "no change" when nothing; null while the span kept one step or none
     * @param tone    the tone its use is said in past a limit ({@code warning}, {@code destructive}), null below
     * @param copies  what copies from before releases hold of it and until when, null for none
     */
    @HawkeyeClass
    public record Disk(@NonNull String key, @NonNull Microcopy name, @NonNull Microcopy shown, int percent,
                       @Nullable Microcopy added, @Nullable String tone, @Nullable Microcopy copies) {
    }
}
