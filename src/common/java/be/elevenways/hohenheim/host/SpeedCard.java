package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.plumage.chart.ChartMarker;
import be.elevenways.plumage.chart.ChartSeries;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A server's Speed tab (board FO178 screens 1 and 3) as its one live part, every word already in the reader's
 * language.
 *
 * @param title      "How fast Merlina is"
 * @param lead       when it was last measured and how that run went, and when the weekly run comes next
 * @param measure    "Measure now", opening the dialog that states the cost and holds the "without the disk part"
 *                   choice (screen 3); null for a reader who may not, and while a run goes
 * @param changeWhen "Change when": the weekly time set; null for a reader who may not
 * @param clearWhen  switches the weekly run off; null while it is off
 * @param running    the run going now, null when none
 * @param refusal    why the newest run did not measure: "cannot be measured here" for a fact about the machine, or
 *                   this attempt's own words; null otherwise
 * @param figures    the five numbers, always five
 * @param scale      what 100 means, or that the scale is still provisional
 * @param leftOut    the disk part of the newest run not measured, in the program's own numbers; null otherwise
 * @param changed    the newest drop by more than the usual variation, with what the machine said changed; null for none
 * @param pickLabel  the number picker's name
 * @param charts     one per number, the picker's links; the tab draws the picked one only
 * @param chosen     the family drawn when the address picks none
 * @param runs       the runs, newest first
 * @param columns    the run list's number columns
 * @param factsTitle "What Merlina said about itself at the last run"
 * @param facts      what the machine said about itself, in the board's seven lines
 * @param told       on a master, a managed server's tab drawn from what that server last told because it did not
 *                   answer now, or why its build cannot answer; null for a tab read now where its machine lives
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SpeedCard(String title, String lead, @Nullable InvokeActionState measure,
                        @Nullable InvokeActionState changeWhen, @Nullable InvokeActionState clearWhen,
                        @Nullable Running running, @Nullable Alert refusal, List<Figure> figures, String scale,
                        @Nullable Alert leftOut, @Nullable Alert changed, String pickLabel, List<Chart> charts,
                        String chosen, List<RunLine> runs, List<String> columns, String factsTitle,
                        List<FactLine> facts, @Nullable Alert told) {

    /**
     * One of the five numbers.
     *
     * @param family    the program's family key
     * @param label     "Safe writes"
     * @param number    "71", or empty when not measured
     * @param sentence  what it is, how far apart its passes were, its earlier level and its date when it is older
     * @param sparkline the last runs' numbers it is not left out of, oldest first
     * @param low       whether it dropped by more than its usual variation: the warning tone
     */
    @HawkeyeClass
    public record Figure(String family, String label, String number, String sentence, List<Double> sparkline,
                         boolean low) {
    }

    /**
     * The run going now (board FO178 screen 3).
     *
     * @param title   "Measuring Merlina"
     * @param lead    "Started at 16:42 by Jelle. About 1 minute left."
     * @param percent how far, 0 to 100; null while the program has not said
     * @param steps   the five families, each done with its number, measuring with its pass, or waiting
     * @param stop    "Stop measuring"; null for a reader who may not
     * @param note    "A stopped run keeps nothing and removes its file."
     */
    @HawkeyeClass
    public record Running(String title, String lead, @Nullable Integer percent, List<Step> steps,
                          @Nullable InvokeActionState stop, String note) {
    }

    /**
     * @param label the family
     * @param value its number, "Pass 2 of 5", why it was left out, or "Waiting"
     * @param state the family's state key (SpeedRuns.FamilyState): waiting, running, measured or left-out
     */
    @HawkeyeClass
    public record Step(String label, String value, String state) {
    }

    /**
     * @param title       the alert's title
     * @param description its words
     * @param action      what can be done about it, null for none
     */
    @HawkeyeClass
    public record Alert(String title, String description, @Nullable PageFormState action) {
    }

    /**
     * One number over the last six months: a point per run that measured it, a run that disturbed it set aside and
     * left out of the line, a marker where the machine's facts changed.
     *
     * @param family  the program's family key
     * @param label   the number's name, the picker's word
     * @param url     the tab with this number picked
     * @param title   "Safe writes, the last six months"
     * @param series  its one series
     * @param markers   where what the machine said about itself changed
     * @param tickEvery every how many runs a bottom label is printed, so about one per month of the six shows
     */
    @HawkeyeClass
    public record Chart(String family, String label, String url, String title, List<ChartSeries> series,
                        List<ChartMarker> markers, int tickEvery) {
    }

    /**
     * One run.
     *
     * @param when    "Sunday 13 December, 03:00"
     * @param state   its outcome or verdict, "Clean", "Disturbed"
     * @param variant the badge's variant
     * @param note    who asked, what disturbed it and what changed since the run before, or why it ended or was
     *                skipped
     * @param numbers the five numbers, empty where not measured, quiet where disturbed (left out of the line)
     */
    @HawkeyeClass
    public record RunLine(String when, String state, BadgeVariant variant, String note, List<Cell> numbers) {
    }

    /**
     * @param text  the number, or empty
     * @param quiet whether it is drawn quiet
     */
    @HawkeyeClass
    public record Cell(String text, boolean quiet) {
    }

    /**
     * @param label   "Processor"
     * @param value   what the machine said, "not known" where it could not
     * @param details the values one step below it, each on its own line ("mds: Not affected"), never one run-on line
     */
    @HawkeyeClass
    public record FactLine(String label, String value, List<String> details) {
    }
}
