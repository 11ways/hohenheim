package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * Two machines beside each other under the speed view's list (board FO178 screen 2, "Merlina beside Kumulus"), every
 * word already in the reader's language.
 *
 * @param title       "Two machines beside each other"
 * @param firstLabel  the first pick's label
 * @param secondLabel the second pick's label
 * @param compare     the button that shows them
 * @param options     every machine a pick offers
 * @param first       the first machine's key as the address picks it, or null
 * @param second      the second's, or null
 * @param heading     "Merlina beside Kumulus", null until two machines are picked
 * @param lead        "What differs, besides the numbers", or why the two cannot be put beside each other
 * @param lines       what differs, then what cannot be compared and why, then what is the same in one line
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SpeedPair(String title, String firstLabel, String secondLabel, String compare, List<Option> options,
                        @Nullable String first, @Nullable String second, @Nullable String heading,
                        @Nullable String lead, List<Line> lines) {

    /**
     * A machine a pick offers.
     *
     * @param key   its key among the rows
     * @param label its name
     */
    @HawkeyeClass
    public record Option(String key, String label) {
    }

    /**
     * One line of the panel.
     *
     * @param kind    {@code differs}, {@code same} or {@code apart}
     * @param label   "Processor", "The same", "Not compared"
     * @param value   the first machine's value, "Intel Core i7-8700, 6 cores", or the line's whole words
     * @param other   the second machine's value of a fact that differs, null for any other line
     * @param between the quiet word between the two values, "against", null without {@code other}
     */
    @HawkeyeClass
    public record Line(String kind, String label, String value, @Nullable String other, @Nullable String between) {

        /** @return the line's words as one text: "Intel Core i7-8700 against AMD Ryzen 9 5950X" */
        public String said() {
            return this.other == null ? this.value : this.value + " " + this.between + " " + this.other;
        }
    }
}
