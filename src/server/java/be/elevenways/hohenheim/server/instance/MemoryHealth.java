package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimSettings.Capacity;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static be.elevenways.hohenheim.HohenheimSettings.positiveOrDefault;

/**
 * What an app's kept memory figures (the apps' store, read by {@code UsageMemory}) say about the two amounts it
 * declares: use that stays above what it reserves, use that stays far below it, and use close to its maximum.
 *
 * AIDEV-NOTE: a reservation finding judges a WINDOW the kept figures cover whole ({@link Track#covering}), never one
 * moment, so a short peak says nothing; only the maximum is judged on the newest kept minute, because the kernel kills
 * at the maximum the moment use reaches it. Figures whose newest minute is older than {@link #MAX_GAP} say nothing at
 * all: a sweep that stopped reading must not leave yesterday's verdict on the dashboard. The figures are kept in files,
 * so a restart of Hohenheim costs a window only the minutes it was down; a window longer than the store keeps its
 * steps for (the Traffic keeping setting) is never covered and says nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MemoryHealth {

    /** A suggested reservation is a whole number of these steps (MB), so it reads as a value a person would pick. */
    static final int STEP_MB = 64;

    /** The longest silence a window may hold and still count as watched: a quarter of an hour of missed sweeps. */
    public static final Duration MAX_GAP = Duration.ofMinutes(15);

    /** What one app's history says; the declaring home of the memory findings. */
    public enum Finding {

        /** Use stayed above the reservation for the whole sustained window: raise it. */
        ABOVE_RESERVED(AttentionSeverity.WARNING, "app_memory_above_reserved"),

        /** The highest use over the far-below window stayed under its share of the reservation: lower it. */
        FAR_BELOW_RESERVED(AttentionSeverity.INFO, "app_memory_far_below_reserved"),

        /** The newest use reached its share of the maximum, where the kernel kills. */
        NEAR_MAXIMUM(AttentionSeverity.WARNING, "app_memory_near_maximum");

        private final AttentionSeverity severity;
        private final String key;

        Finding(@NonNull AttentionSeverity severity, @NonNull String key) {
            this.severity = severity;
            this.key = key;
        }

        /** @return how loudly the dashboard raises it */
        public @NonNull AttentionSeverity severity() {
            return this.severity;
        }

        /** @return its attention title and detail key */
        public @NonNull String key() {
            return this.key;
        }
    }

    /**
     * The thresholds the findings are judged by, the {@code capacity} settings.
     *
     * @param sustained          how long use must stay above the reservation
     * @param nearMaximumPercent the share of the maximum that warns
     * @param farBelowPercent    the share of the reservation the highest use must stay under
     * @param farBelow           how long it must stay under it
     * @param headroomPercent    what a suggestion adds to the highest use
     */
    public record Thresholds(@NonNull Duration sustained, int nearMaximumPercent, int farBelowPercent,
                             @NonNull Duration farBelow, int headroomPercent) {

        /** @return the thresholds as the settings say now */
        public static @NonNull Thresholds current() {
            return new Thresholds(
                Duration.ofMinutes(positiveOrDefault(Capacity.MEMORY_SUSTAINED_MINUTES)),
                positiveOrDefault(Capacity.MEMORY_NEAR_MAXIMUM_PERCENT),
                positiveOrDefault(Capacity.MEMORY_FAR_BELOW_PERCENT),
                Duration.ofDays(positiveOrDefault(Capacity.MEMORY_FAR_BELOW_DAYS)),
                positiveOrDefault(Capacity.MEMORY_HEADROOM_PERCENT));
        }
    }

    /**
     * One finding about one app.
     *
     * @param usedBytes   the use it is about: the highest in its window, the newest for {@link Finding#NEAR_MAXIMUM}
     * @param suggestedMb the reservation to set instead, 0 for {@link Finding#NEAR_MAXIMUM}
     */
    public record Judgement(@NonNull Finding finding, long usedBytes, long suggestedMb) {
    }

    /**
     * One kept step of an app's memory: a minute, an hour or a day of the apps' store.
     *
     * @param readings how many readings the step holds; the minute sampler reads once a minute
     */
    public record Step(@NonNull Instant start, @NonNull Instant end, long readings, double averageBytes,
                       double highestBytes) {
    }

    /** An app's kept steps of one size, oldest first. */
    public record Track(@NonNull List<Step> steps) {

        /** A track with no step: an app nothing was kept of. */
        public static final Track NONE = new Track(List.of());

        public Track {
            steps = List.copyOf(steps);
        }

        /**
         * AIDEV-NOTE: a step holds one reading for each minute it was watched (the minute sampler's pace, the store's
         * finest step), so its silence is the minutes it covers less its readings. A run of silence resets at a step
         * that holds a reading, so in hour or day steps a silence is judged within one step: two of ten minutes on
         * either side of an hour's boundary pass where minute steps would have broken the window.
         *
         * @return the steps overlapping the window ending at {@code now}, or null when they do not cover it: a run of
         *     silence longer than {@link #MAX_GAP} at its start, inside it or before {@code now}
         */
        public @Nullable List<Step> covering(@NonNull Duration window, @NonNull Instant now) {
            Instant start = now.minus(window);
            List<Step> inside = this.steps.stream()
                .filter(step -> step.end().isAfter(start) && step.start().isBefore(now)).toList();
            if (inside.isEmpty()) {
                return null;
            }
            long silent = 0;
            Instant watched = start;
            for (Step step : inside) {
                Instant from = step.start().isAfter(start) ? step.start() : start;
                Instant until = step.end().isBefore(now) ? step.end() : now;
                silent += minutesBetween(watched, from) + Math.max(0, minutesBetween(from, until) - step.readings());
                if (silent > MAX_GAP.toMinutes()) {
                    return null;
                }
                if (step.readings() > 0) {
                    silent = 0;
                }
                watched = step.end().isAfter(watched) ? step.end() : watched;
            }
            return silent + minutesBetween(watched, now) > MAX_GAP.toMinutes() ? null : inside;
        }

        /** @return the newest step that ends inside the last {@link #MAX_GAP}, null when none does */
        public @Nullable Step newest(@NonNull Instant now) {
            Instant since = now.minus(MAX_GAP);
            for (int at = this.steps.size() - 1; at >= 0; at--) {
                Step step = this.steps.get(at);
                if (step.readings() > 0 && step.end().isAfter(since) && !step.start().isAfter(now)) {
                    return step;
                }
            }
            return null;
        }

        /** @return the whole minutes from one moment to a later one, 0 when it is not later */
        private static long minutesBetween(@NonNull Instant from, @NonNull Instant to) {
            return to.isAfter(from) ? Duration.between(from, to).toMinutes() : 0;
        }
    }

    /**
     * An app's kept memory over each window a finding judges, each read in the finest steps the store spans it in;
     * one track may serve several windows.
     *
     * @param recent    holds the newest minute, for the maximum and for whether the figures still speak
     * @param sustained spans {@link Thresholds#sustained()}
     * @param farBelow  spans {@link Thresholds#farBelow()}
     */
    public record Kept(@NonNull Track recent, @NonNull Track sustained, @NonNull Track farBelow) {
    }

    private MemoryHealth() {
    }

    /**
     * @param kept       the app's kept memory, null when nothing of it was kept
     * @param reservedMb what the app reserves ({@link InstanceCapacity#reservedMbOf}, its workloads' together)
     * @param maximumMb  what it may grow to ({@link InstanceCapacity#maximumMbOf}, its workloads' together)
     * @return its findings, empty when all is well or the kept figures cannot say
     */
    public static @NonNull List<Judgement> judge(@Nullable Kept kept, long reservedMb, long maximumMb,
                                                 @NonNull Thresholds thresholds, @NonNull Instant now) {
        List<Judgement> found = new ArrayList<>();
        Step newest = kept == null ? null : kept.recent().newest(now);
        if (newest == null) {
            return found;
        }
        long reservedBytes = ByteUnit.MEGABYTE.bytes(reservedMb);
        List<Step> sustained = reservedMb > 0 ? kept.sustained().covering(thresholds.sustained(), now) : null;
        if (sustained != null && sustained.stream().allMatch(step -> step.averageBytes() > reservedBytes)) {
            long peak = peakOf(sustained);
            long suggested = suggestionOf(peak, thresholds);
            found.add(new Judgement(Finding.ABOVE_RESERVED, peak,
                maximumMb > 0 ? Math.min(suggested, maximumMb) : suggested));
        }
        List<Step> week = reservedMb > 0 ? kept.farBelow().covering(thresholds.farBelow(), now) : null;
        if (week != null) {
            long peak = peakOf(week);
            long suggested = suggestionOf(peak, thresholds);
            if (peak * 100 < reservedBytes * thresholds.farBelowPercent() && suggested < reservedMb) {
                found.add(new Judgement(Finding.FAR_BELOW_RESERVED, peak, suggested));
            }
        }
        long newestBytes = Math.round(newest.highestBytes());
        if (maximumMb > 0
                && newestBytes * 100 >= ByteUnit.MEGABYTE.bytes(maximumMb) * thresholds.nearMaximumPercent()) {
            found.add(new Judgement(Finding.NEAR_MAXIMUM, newestBytes, 0));
        }
        return found;
    }

    private static long peakOf(@NonNull List<Step> steps) {
        double peak = 0;
        for (Step step : steps) {
            peak = Math.max(peak, step.highestBytes());
        }
        return Math.round(peak);
    }

    /** @return the highest use plus the headroom, in MB, rounded up to a whole {@link #STEP_MB} */
    private static long suggestionOf(long peakBytes, @NonNull Thresholds thresholds) {
        long withHeadroom = peakBytes + peakBytes * thresholds.headroomPercent() / 100;
        long stepBytes = ByteUnit.MEGABYTE.bytes(STEP_MB);
        long steps = Math.max(1, (withHeadroom + stepBytes - 1) / stepBytes);
        return steps * STEP_MB;
    }
}
