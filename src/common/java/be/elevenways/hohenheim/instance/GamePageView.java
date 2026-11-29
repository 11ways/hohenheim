package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A template's game package as its Game page tab reads it to an operator: how it asks, the facts it tells, the
 * actions it takes and the cards it shows, and the document itself (its export is the template's own action).
 *
 * @param lead     the package's name and how many apps draw their page from it
 * @param buildsOn what the package builds on, in words; null for a package building on none
 * @param text     the document as its author wrote it
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record GamePageView(@NonNull Microcopy lead, @Nullable Microcopy buildsOn, @NonNull String text,
                           @NonNull List<Line> asks, @NonNull List<Line> facts,
                           @NonNull List<ActionLine> actions, @NonNull List<Line> cards) {

    /**
     * A two-column line: a name and what it says.
     *
     * @param name the entry's words (an ask's protocol, a fact's label, a card's title)
     * @param says what it does, in words
     * @param mark whether a package building on another adds or changes it ("Added"), null for its parent's own
     */
    @HawkeyeClass
    public record Line(@NonNull Microcopy name, @NonNull Microcopy says, @Nullable Microcopy mark) {
    }

    /**
     * An action's line.
     *
     * @param label   the author's words for it
     * @param sends   the line it sends, holes and all
     * @param asksFor the inputs it asks, in words
     * @param right   the right a sender needs
     * @param mark    whether a package building on another adds or changes it, null for its parent's own
     */
    @HawkeyeClass
    public record ActionLine(@NonNull String label, @NonNull String sends, @NonNull Microcopy asksFor,
                             @NonNull Microcopy right, @Nullable Microcopy mark) {
    }
}
