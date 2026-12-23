package be.elevenways.hohenheim.server.game;

import be.elevenways.protoblast.common.text.BoundedRegex;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * THE one place a game package's patterns meet a server's answer: an author's pattern over text a server sent, both
 * bounded, so neither a catastrophic pattern nor a flood of output can hang the asking thread.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GamePatterns {

    /** The most of one answer a pattern reads; the rest of a longer answer is never looked at. */
    static final int MAX_TEXT = 64 * 1024;

    /** The character reads one answer's matching may cost, every find of it together. */
    static final long STEP_BUDGET = 1_000_000L;

    private GamePatterns() {
    }

    /**
     * What the pattern finds in the text, each find's groups: the first group, then the second, or the whole find
     * for a pattern without groups.
     *
     * @param every whether every find counts, else the first only
     * @return the finds in order; empty when there is none or the pattern ran past its bounds
     */
    public static @NonNull List<List<String>> find(@NonNull Pattern pattern, @NonNull String text, boolean every) {
        String read = text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text;
        try {
            return BoundedRegex.match(pattern, read, new BoundedRegex.Budget(STEP_BUDGET),
                matcher -> finds(matcher, every));
        } catch (BoundedRegex.BudgetExceeded pathological) {
            return List.of();
        }
    }

    private static @NonNull List<List<String>> finds(@NonNull Matcher matcher, boolean every) {
        List<List<String>> finds = new ArrayList<>();
        while (matcher.find()) {
            List<String> groups = new ArrayList<>();
            if (matcher.groupCount() == 0) {
                groups.add(matcher.group());
            }
            for (int group = 1; group <= matcher.groupCount(); group++) {
                groups.add(matcher.group(group));
            }
            finds.add(groups);
            if (!every) {
                break;
            }
        }
        return finds;
    }

    /** @return whether the pattern finds anything in the text within its bounds */
    public static boolean finds(@NonNull Pattern pattern, @NonNull String text) {
        return !find(pattern, text, false).isEmpty();
    }
}
