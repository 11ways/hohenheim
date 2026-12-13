package be.elevenways.hohenheim.server.traffic;

import be.elevenways.hohenheim.server.instance.MemoryHealth;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.server.LevelTotals;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficStore;
import be.elevenways.zenit.traffic.server.TrafficEvidence;
import be.elevenways.zenit.traffic.server.TrafficTotals;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;

/**
 * THE read of the apps' kept memory for the memory health checks ({@link MemoryHealth}): each window a finding judges,
 * in the finest steps the store can span it in, for every app at once.
 *
 * AIDEV-NOTE: windows needing the same step size share one read of the longest of them, so the default settings (an
 * hour, a week) cost two reads however many apps run: the minutes of the hour and the hours of the week. An app's
 * level is its workloads' memory added up (UsageCounting.AppSweep), so it is judged against what they reserve together.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class UsageMemory {

    private UsageMemory() {
    }

    /** @return each app's kept memory by app id; an app nothing was kept of is absent, never one of zero */
    public static @NonNull Map<Integer, MemoryHealth.Kept> of(@NonNull Collection<Integer> appIds,
                                                             MemoryHealth.@NonNull Thresholds thresholds,
                                                             @NonNull Instant now) {
        TrafficStore store = HohenheimTraffic.store(HohenheimTraffic.Counted.APPS);
        if (store == null || appIds.isEmpty()) {
            return Map.of();
        }
        Instant until = now.plusSeconds(1);
        TrafficGranularity sustainedSteps = stepsFor(thresholds.sustained());
        TrafficGranularity farBelowSteps = stepsFor(thresholds.farBelow());
        Map<TrafficGranularity, Duration> reads = new EnumMap<>(TrafficGranularity.class);
        reads.put(TrafficGranularity.MINUTE, MemoryHealth.MAX_GAP);
        if (sustainedSteps != null) {
            reads.merge(sustainedSteps, thresholds.sustained(), UsageMemory::longer);
        }
        if (farBelowSteps != null) {
            reads.merge(farBelowSteps, thresholds.farBelow(), UsageMemory::longer);
        }
        Map<String, Integer> bySource = new HashMap<>();
        for (Integer appId : appIds) {
            bySource.put(HohenheimTraffic.appSource(appId), appId);
        }
        ZoneId zone = OfficeZone.office();
        Map<TrafficGranularity, Map<Integer, MemoryHealth.Track>> tracks = new EnumMap<>(TrafficGranularity.class);
        reads.forEach((steps, window) -> {
            Map<Integer, MemoryHealth.Track> read = new HashMap<>();
            new TrafficEvidence().sources(store.reader().collected(
                new TrafficQuery(bySource.keySet(), until.minus(window), until, steps), false)
                .periodsBySourceReport()).forEach((source, periods) -> {
                    Integer appId = bySource.get(source);
                    MemoryHealth.Track track = trackOf(periods, steps, zone);
                    if (appId != null && !track.steps().isEmpty()) {
                        read.put(appId, track);
                    }
                });
            tracks.put(steps, read);
        });
        Map<Integer, MemoryHealth.Kept> kept = new HashMap<>();
        for (Integer appId : tracks.get(TrafficGranularity.MINUTE).keySet()) {
            kept.put(appId, new MemoryHealth.Kept(tracks.get(TrafficGranularity.MINUTE).get(appId),
                trackIn(tracks, sustainedSteps, appId), trackIn(tracks, farBelowSteps, appId)));
        }
        return kept;
    }

    /** @return the finest steps one read can span the window in, null when none can */
    private static @Nullable TrafficGranularity stepsFor(@NonNull Duration window) {
        for (TrafficGranularity steps : TrafficGranularity.values()) {
            // TrafficQuery's own bound: a range starting inside a period overlaps one more than whole periods fit.
            if (window.dividedBy(steps.unit().getDuration()) + 1 <= steps.maxPeriods()) {
                return steps;
            }
        }
        return null;
    }

    /** @return the app's memory steps of one source's periods, a period without a memory reading left out */
    private static MemoryHealth.@NonNull Track trackOf(@NonNull NavigableMap<Instant, TrafficTotals> periods,
                                                      @NonNull TrafficGranularity steps, @NonNull ZoneId zone) {
        List<MemoryHealth.Step> found = new ArrayList<>();
        periods.forEach((start, totals) -> {
            LevelTotals memory = totals.level(UsageLevel.MEMORY_USED.storageKey());
            if (memory != null) {
                found.add(new MemoryHealth.Step(start, start.atZone(zone).plus(1, steps.unit()).toInstant(),
                    memory.count(), memory.average(), memory.highest()));
            }
        });
        return new MemoryHealth.Track(found);
    }

    private static MemoryHealth.@NonNull Track trackIn(
            @NonNull Map<TrafficGranularity, Map<Integer, MemoryHealth.Track>> tracks,
            @Nullable TrafficGranularity steps, int appId) {
        return steps == null ? MemoryHealth.Track.NONE
            : tracks.get(steps).getOrDefault(appId, MemoryHealth.Track.NONE);
    }

    private static @NonNull Duration longer(@NonNull Duration one, @NonNull Duration other) {
        return one.compareTo(other) >= 0 ? one : other;
    }
}
