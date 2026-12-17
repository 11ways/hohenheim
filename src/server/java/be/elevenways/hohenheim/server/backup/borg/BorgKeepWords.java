package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.KeepRule;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;

/**
 * A Borg storage's keep rule in words (board FO144 1, 3a, 4a): "7 daily, 4 weekly, 6 monthly" in a list, "7 daily,
 * 4 weekly and 6 monthly" in a sentence, "every backup" when it keeps everything. Its numbers are the rule its runs
 * keep by ({@link BorgBackups#keepOf}), never a second reading of the settings.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgKeepWords {

    private BorgKeepWords() {
    }

    /**
     * @param sentence whether the last part is joined by "and", as a sentence says it; else by a comma, as a list
     * @return the rule's words
     */
    public static @NonNull Microcopy rule(KeepRule.@NonNull Numbers keep, boolean sentence) {
        List<Microcopy> parts = new ArrayList<>();
        if (keep.daily() > 0) {
            parts.add(words("borg_keep_daily_count").withArg("count", keep.daily()));
        }
        if (keep.weekly() > 0) {
            parts.add(words("borg_keep_weekly_count").withArg("count", keep.weekly()));
        }
        if (keep.monthly() > 0) {
            parts.add(words("borg_keep_monthly_count").withArg("count", keep.monthly()));
        }
        if (parts.isEmpty()) {
            return words("borg_keep_everything");
        }
        Microcopy joined = parts.getFirst();
        for (int i = 1; i < parts.size(); i++) {
            boolean last = i == parts.size() - 1;
            joined = words(sentence && last ? "borg_keep_and" : "borg_keep_list").withArg("first", joined)
                .withArg("next", parts.get(i));
        }
        return joined;
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.BACKUP_TARGET.of(key);
    }
}
