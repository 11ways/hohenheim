package be.elevenways.hohenheim.model;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Which of an app's complete backups a storage keeps by its daily, weekly and monthly numbers, and so which it
 * removes: the one calculation both the sentence "the next backup removes ..." and the removal itself read.
 *
 * AIDEV-NOTE: Borg's own prune semantics, computed here instead of by {@code borg prune} (design BG0 section 5), which
 * cannot say what it would remove after a backup not made yet. Each rule walks the backups newest first and keeps the
 * newest of each period that has one (days, ISO weeks, months in the given zone), until it kept its number; a period
 * whose newest an earlier rule kept counts for nothing in a later one, and a rule that ran out of backups keeps the
 * oldest. The newest backup is always kept, and all three numbers at zero keep everything.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class KeepRule {

    private KeepRule() {
    }

    /**
     * The numbers a storage keeps of each app.
     *
     * @param daily   the newest of each of the last this many days that have a backup
     * @param weekly  the same for ISO weeks
     * @param monthly the same for months
     */
    public record Numbers(int daily, int weekly, int monthly) {

        /** @return whether nothing is ever removed: every number zero or less */
        public boolean keepsEverything() {
            return this.daily <= 0 && this.weekly <= 0 && this.monthly <= 0;
        }
    }

    /**
     * One complete backup the rule judges.
     *
     * @param key what the caller names it by (a row id, an archive name)
     * @param at  when it was made
     */
    public record Made<K>(@NonNull K key, @NonNull Instant at) {

        public Made {
            Objects.requireNonNull(key, "key cannot be null");
            Objects.requireNonNull(at, "at cannot be null");
        }
    }

    /**
     * @param complete the app's complete backups on one storage, in any order
     * @return the keys of those the rule does not keep, oldest first
     */
    public static <K> @NonNull List<K> removed(@NonNull List<Made<K>> complete, @NonNull Numbers numbers,
                                              @NonNull ZoneId zone) {
        if (numbers.keepsEverything() || complete.isEmpty()) {
            return List.of();
        }
        List<Made<K>> newestFirst = new ArrayList<>(complete);
        newestFirst.sort(Comparator.comparing((Made<K> made) -> made.at()).reversed());
        Set<Made<K>> kept = new LinkedHashSet<>();
        keep(newestFirst, kept, numbers.daily(), at -> at.atZone(zone).toLocalDate());
        keep(newestFirst, kept, numbers.weekly(), at -> {
            LocalDate day = at.atZone(zone).toLocalDate();
            return day.get(IsoFields.WEEK_BASED_YEAR) * 100 + day.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
        });
        keep(newestFirst, kept, numbers.monthly(), at -> {
            ZonedDateTime local = at.atZone(zone);
            return local.getYear() * 100 + local.getMonthValue();
        });
        // Never the last complete backup: kept whatever the numbers say, after them, so no rule counts it twice.
        kept.add(newestFirst.getFirst());
        List<K> removed = new ArrayList<>();
        for (int i = newestFirst.size() - 1; i >= 0; i--) {
            Made<K> made = newestFirst.get(i);
            if (!kept.contains(made)) {
                removed.add(made.key());
            }
        }
        return removed;
    }

    /**
     * @param next when the next backup is made, judged as complete
     * @return the keys the next backup removes once it is complete, oldest first
     */
    public static <K> @NonNull List<K> removedAfterNext(@NonNull List<Made<K>> complete, @NonNull Instant next,
                                                       @NonNull Numbers numbers, @NonNull ZoneId zone) {
        List<Made<Object>> judged = new ArrayList<>();
        for (Made<K> made : complete) {
            judged.add(new Made<>(made.key(), made.at()));
        }
        Object nextKey = new Object();
        judged.add(new Made<>(nextKey, next));
        List<K> removed = new ArrayList<>();
        for (Object key : removed(judged, numbers, zone)) {
            if (key != nextKey) {
                @SuppressWarnings("unchecked")
                K own = (K) key;
                removed.add(own);
            }
        }
        return removed;
    }

    /** One rule's walk: the newest of each period not kept yet, until it kept {@code number}, else the oldest. */
    private static <K> void keep(@NonNull List<Made<K>> newestFirst, @NonNull Set<Made<K>> kept, int number,
                                 @NonNull Function<Instant, Object> period) {
        if (number <= 0) {
            return;
        }
        Object last = null;
        int counted = 0;
        Made<K> oldest = null;
        for (Made<K> made : newestFirst) {
            oldest = made;
            Object own = period.apply(made.at());
            if (own.equals(last)) {
                continue;
            }
            last = own;
            // A period whose newest an earlier rule kept is passed, never counted.
            if (kept.add(made) && ++counted == number) {
                return;
            }
        }
        if (oldest != null && counted < number) {
            kept.add(oldest);
        }
    }
}
