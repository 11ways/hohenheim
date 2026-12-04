package be.elevenways.hohenheim;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.plumage.chart.MarkState;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.resource.TextedCell;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * One cell of what the checks from outside say of an address in a list: its recent marks, or its words (the answer
 * time, what is wrong since when, the share of 30 days).
 *
 * @param marks   the recent marks, oldest first; null for a cell of words
 * @param reading what the marks say to a reader who cannot see them, in that reader's words; null for words
 * @param words   the cell's words; null for marks
 * @param failing whether the words say something is wrong, which the cell draws in the destructive colour
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record OutsideCell(@Nullable List<MarkState> marks, @Nullable String reading, @Nullable Microcopy words,
                          boolean failing) implements TextedCell {

    /** @return a cell of recent marks */
    public static @NonNull OutsideCell marks(@NonNull List<MarkState> marks, @NonNull String reading) {
        return new OutsideCell(List.copyOf(marks), reading, null, false);
    }

    /** @return a cell of words */
    public static @NonNull OutsideCell words(@NonNull Microcopy words, boolean failing) {
        return new OutsideCell(null, null, words, failing);
    }

    @Override
    public @NonNull Object text() {
        return this.words != null ? this.words : this.reading == null ? "" : this.reading;
    }
}
