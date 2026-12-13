package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.plumage.chart.MarkState;
import be.elevenways.protoblast.common.value.Decimal;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.protoblast.common.value.Rounding;
import be.elevenways.zenit.traffic.common.StatusClass;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficEvidence;
import be.elevenways.zenit.traffic.server.TrafficReader;
import be.elevenways.zenit.traffic.server.TrafficStore;
import be.elevenways.zenit.traffic.server.TrafficTotals;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * What the screens read of the checks from outside: the marks, answer times and shares of the asks store, always from
 * its bucketed totals, never from loaded rows.
 *
 * AIDEV-NOTE: a list reads TWO spans for all its rows at once (the last 30 minutes by minute, the last 30 days by day)
 * and a page six (its hour per asker, its day, 30 days, 400 days and one per year of its months table), so the cost
 * is a few files whatever the number of things watched. A share is floored to two decimals, so 100% is said only when
 * nothing failed; a minute nothing was counted in is a gap and counts in no share. Only the server that leads the
 * asking holds the store: a managed server reads empty figures until its panel reads them from its master (a seam).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class OutsideFigures {

    /** The marks a list row shows: one per ask of the last half hour, the newest on the right (board FO147). */
    public static final int LIST_MARKS = 30;

    /** The minutes a page's row of marks per asking server covers. */
    public static final int ASKER_MARKS = 60;

    /** The days a list row's share covers. */
    public static final int SHARE_DAYS = 30;

    /** The answer time above which an answer is slow, for a thing that names no limit of its own. */
    public static final Duration DEFAULT_SLOW = Duration.ofMillis(500);

    /** @return the slow limit a stored value names: none, zero or below is {@link #DEFAULT_SLOW} */
    public static @NonNull Duration slowLimit(@Nullable Integer millis) {
        return millis == null || millis <= 0 ? DEFAULT_SLOW : Duration.ofMillis(millis);
    }

    /** The days "since first watched" reaches back at most: the day grain's read bound. */
    static final int SINCE_DAYS = 400;

    private OutsideFigures() {
    }

    /**
     * What a list row says of one watched address or thing.
     *
     * @param marks        its asks of the last {@link #LIST_MARKS} minutes, oldest first, standing at the right end
     * @param last         the start of its newest counted minute, null when none was
     * @param answerMillis the newest counted minute's answer time, null when that minute had no answer
     * @param share        how much of the last {@link #SHARE_DAYS} days it answered, null when nothing was counted
     */
    public record Row(@NonNull List<MarkState> marks, @Nullable Instant last, @Nullable Double answerMillis,
                      @Nullable Percent share, @Nullable Microcopy marksWarning, @Nullable Microcopy shareWarning) {

        /** @return how many of its marks failed */
        public int failed() {
            return count(this.marks, MarkState.FAILED);
        }

        /** @return how many of its marks were slow */
        public int slow() {
            return count(this.marks, MarkState.SLOW);
        }

        /** @return how many of its marks were counted */
        public int counted() {
            return this.marks.size() - count(this.marks, MarkState.NONE);
        }
    }

    /**
     * One address's or thing's Uptime figures.
     *
     * @param askers       each asking server's last {@link #ASKER_MARKS} minutes, by its name, oldest first, in the
     *                     cluster's own order
     * @param from         the start of the first of those minutes
     * @param answerMillis the newest counted minute's answer time, null when it had no answer
     * @param day          the share of the last 24 hours, null when nothing was counted
     * @param month        the share of the last 30 days
     * @param since        the share since it was first counted, at most {@link #SINCE_DAYS} days back
     * @param first        the first day it was counted, null when never
     * @param slower       the share of the last 30 days' answers slower than {@code slow}
     * @param years        this year's and last year's shares per month, the newest year first; a year with nothing
     *                     counted is absent
     */
    public record Uptime(@NonNull Map<String, List<MarkState>> askers, @NonNull Instant from,
                         @Nullable Double answerMillis, @Nullable Percent day, @Nullable Percent month,
                         @Nullable Percent since, @Nullable LocalDate first, @Nullable Percent slower,
                         @NonNull Duration slow, @NonNull List<Year> years, @Nullable Microcopy warning) {
    }

    /**
     * One year of the months table.
     *
     * @param months twelve shares, January first, null for a month nothing was counted in
     * @param whole  the year's share
     */
    public record Year(int year, @NonNull List<@Nullable Percent> months, @NonNull Percent whole) {
    }

    /**
     * Reads the rows of a list in two reads, whatever their number.
     *
     * @param keys   the target keys of its rows
     * @param slowOf the slow limit of a key
     */
    public static @NonNull Map<String, Row> rows(@NonNull Collection<String> keys,
                                                 @NonNull Function<String, Duration> slowOf, @NonNull Instant now) {
        Map<String, Row> rows = new LinkedHashMap<>();
        TrafficStore store = keys.isEmpty() ? null : HohenheimTraffic.store(HohenheimTraffic.Counted.ASKS);
        if (store == null) {
            return rows;
        }
        Set<String> sources = Set.copyOf(keys);
        Instant minute = now.truncatedTo(ChronoUnit.MINUTES);
        Instant from = minute.minus(Duration.ofMinutes(LIST_MARKS));
        TrafficEvidence recent = new TrafficEvidence();
        TrafficEvidence month = new TrafficEvidence();
        var minutes = recent.sources(store.reader().collected(new TrafficQuery(sources, from, now,
            TrafficGranularity.MINUTE), false).periodsBySourceReport());
        var days = month.sources(store.reader().collected(new TrafficQuery(sources,
            now.minus(Duration.ofDays(SHARE_DAYS)), now, TrafficGranularity.DAY), false).totalsBySourceReport());
        for (String key : keys) {
            NavigableMap<Instant, TrafficTotals> counted = minutes.getOrDefault(key, new TreeMap<>());
            // The current minute stands at the right once its round was counted; until then the half hour before it.
            Instant start = counted.containsKey(minute) ? from.plus(Duration.ofMinutes(1)) : from;
            Map.Entry<Instant, TrafficTotals> newest = counted.lastEntry();
            rows.put(key, new Row(newestRight(marks(counted, start, LIST_MARKS, slowOf.apply(key))),
                newest == null ? null : newest.getKey(), newest == null ? null : answered(newest.getValue()),
                share(days.get(key)), recent.warning(), month.warning()));
        }
        return rows;
    }

    /**
     * Reads one address's or thing's Uptime figures.
     *
     * @param key    its target key; its askers' sources are {@code key@asker}
     * @param slow   its slow limit
     * @param askers the asking servers in the cluster's own order (CheckRounds.askerNames); an asker counted but no
     *               longer among them (a server unlinked within the hour) follows them, by name
     */
    public static @NonNull Uptime uptime(@NonNull String key, @NonNull Duration slow, @NonNull List<String> askers,
                                         @NonNull Instant now, @NonNull ZoneId zone) {
        Instant minute = now.truncatedTo(ChronoUnit.MINUTES);
        Instant from = minute.minus(Duration.ofMinutes(ASKER_MARKS - 1));
        TrafficStore store = HohenheimTraffic.store(HohenheimTraffic.Counted.ASKS);
        if (store == null) {
            return new Uptime(Map.of(), from, null, null, null, null, null, null, slow, List.of(), null);
        }
        TrafficReader reader = store.reader();
        // Every source of the hour, read once: the per-asker sources are not known by name before.
        TrafficEvidence evidence = new TrafficEvidence();
        var hour = evidence.sources(reader.collected(
            TrafficQuery.all(from, now, TrafficGranularity.MINUTE), false).periodsBySourceReport());
        Map<String, List<MarkState>> counted = new TreeMap<>(
            String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder()));
        String prefix = key + CheckRounds.PER_ASKER;
        for (Map.Entry<String, NavigableMap<Instant, TrafficTotals>> source : hour.entrySet()) {
            if (source.getKey().startsWith(prefix)) {
                counted.put(source.getKey().substring(prefix.length()), marks(source.getValue(), from, ASKER_MARKS,
                    slow));
            }
        }
        Map<String, List<MarkState>> ordered = new LinkedHashMap<>();
        for (String asker : askers) {
            List<MarkState> marks = counted.remove(asker);
            if (marks != null) {
                ordered.put(asker, marks);
            }
        }
        ordered.putAll(counted);
        NavigableMap<Instant, TrafficTotals> own = hour.get(key);
        Double answerMillis = own == null || own.isEmpty() ? null : answered(own.lastEntry().getValue());
        TrafficTotals day = reader.totals(TrafficQuery.of(key, now.minus(Duration.ofHours(24)), now,
            TrafficGranularity.HOUR));
        TrafficTotals month = reader.totals(TrafficQuery.of(key, now.minus(Duration.ofDays(SHARE_DAYS)), now,
            TrafficGranularity.DAY));
        NavigableMap<Instant, TrafficTotals> since = evidence.sources(reader.collected(TrafficQuery.of(key,
            now.minus(Duration.ofDays(SINCE_DAYS - 1)), now, TrafficGranularity.DAY), false).periodsBySourceReport())
            .getOrDefault(key, new TreeMap<>());
        long sinceCounted = 0;
        long sinceFailed = 0;
        for (TrafficTotals each : since.values()) {
            sinceCounted += each.requests();
            sinceFailed += failedOf(each);
        }
        long answeredMonth = month.requests() - failedOf(month);
        boolean monthKnown = evidence.accepts(month.coverage());
        Percent slower = !monthKnown || answeredMonth <= 0 ? null
            : floored(month.times().countAbove(slow), answeredMonth);
        LocalDate today = LocalDate.ofInstant(now, zone);
        List<Year> years = new ArrayList<>();
        for (int year = today.getYear(); year >= today.getYear() - 1; year--) {
            Year read = year(reader, key, year, now, zone, evidence);
            if (read != null) {
                years.add(read);
            }
        }
        return new Uptime(ordered, from, answerMillis, evidence.accepts(day.coverage()) ? share(day) : null,
            monthKnown ? share(month) : null,
            sinceCounted == 0 ? null : floored(sinceCounted - sinceFailed, sinceCounted),
            since.isEmpty() ? null : LocalDate.ofInstant(since.firstKey(), zone),
            slower, slow, years, evidence.warning());
    }

    /** @return one year of the months table from one read of its days, null when nothing was counted in it */
    private static @Nullable Year year(@NonNull TrafficReader reader, @NonNull String key, int year,
                                       @NonNull Instant now, @NonNull ZoneId zone, @NonNull TrafficEvidence evidence) {
        Instant start = LocalDate.of(year, 1, 1).atStartOfDay(zone).toInstant();
        Instant end = LocalDate.of(year + 1, 1, 1).atStartOfDay(zone).toInstant();
        if (!start.isBefore(now)) {
            return null;
        }
        var days = evidence.sources(reader.collected(TrafficQuery.of(key, start,
            end.isBefore(now) ? end : now, TrafficGranularity.DAY), false).periodsBySourceReport()).get(key);
        if (days == null || days.isEmpty()) {
            return null;
        }
        long[] counted = new long[12];
        long[] failed = new long[12];
        for (Map.Entry<Instant, TrafficTotals> day : days.entrySet()) {
            LocalDate date = LocalDate.ofInstant(day.getKey(), zone);
            if (date.getYear() == year) {
                counted[date.getMonthValue() - 1] += day.getValue().requests();
                failed[date.getMonthValue() - 1] += failedOf(day.getValue());
            }
        }
        List<Percent> months = new ArrayList<>(12);
        long all = 0;
        long allFailed = 0;
        for (int month = 0; month < 12; month++) {
            months.add(counted[month] == 0 ? null : floored(counted[month] - failed[month], counted[month]));
            all += counted[month];
            allFailed += failed[month];
        }
        return all == 0 ? null : new Year(year, months, floored(all - allFailed, all));
    }

    /**
     * @param start the first minute drawn
     * @return a mark per minute from {@code start}: a gap where nothing was counted, failed where its round failed,
     *         slow where its counted time (the fastest asker's, so slow from everywhere) was slower than {@code slow}
     */
    static @NonNull List<MarkState> marks(@NonNull NavigableMap<Instant, TrafficTotals> counted,
                                          @NonNull Instant start, int count, @NonNull Duration slow) {
        List<MarkState> marks = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            TrafficTotals at = counted.get(start.plus(Duration.ofMinutes(i)));
            marks.add(at == null || at.requests() == 0 ? MarkState.NONE
                : failedOf(at) > 0 ? MarkState.FAILED
                : at.times().countAbove(slow) > 0 ? MarkState.SLOW : MarkState.GOOD);
        }
        return marks;
    }

    /**
     * The marks as a list row draws them: a mark is one ask, so the minutes nothing was asked in stand before the
     * first, and the newest ask is the row's last mark however long ago it was (a thing asked once stands at the right
     * end, never mid-row at its minute).
     */
    static @NonNull List<MarkState> newestRight(@NonNull List<MarkState> marks) {
        List<MarkState> asked = new ArrayList<>(marks.size());
        for (MarkState mark : marks) {
            if (mark != MarkState.NONE) {
                asked.add(mark);
            }
        }
        List<MarkState> drawn = new ArrayList<>(marks.size());
        for (int i = asked.size(); i < marks.size(); i++) {
            drawn.add(MarkState.NONE);
        }
        drawn.addAll(asked);
        return drawn;
    }

    /** @return how much of what was counted answered, null when nothing was */
    private static @Nullable Percent share(@Nullable TrafficTotals totals) {
        return totals == null || totals.requests() == 0 ? null
            : floored(totals.requests() - failedOf(totals), totals.requests());
    }

    /** @return the share {@code part} of {@code whole}, floored to two decimals, its trailing zeros dropped */
    static @NonNull Percent floored(long part, long whole) {
        return Percent.of(Decimal.of(part).times(100L).dividedBy(Decimal.of(whole), 2, Rounding.DOWN)
            .stripTrailingZeros());
    }

    /** @return the answer time of a span whose asks all answered, null when one failed */
    private static @Nullable Double answered(@NonNull TrafficTotals totals) {
        return failedOf(totals) > 0 ? null : totals.medianMillis();
    }

    /**
     * @return the counted failures: every reason is counted past every web status, in the other class, and before
     *         2026-12-05 in the server error class, which holds nothing else (CheckFailure)
     */
    private static long failedOf(@NonNull TrafficTotals totals) {
        return totals.statusClasses().getOrDefault(StatusClass.SERVER_ERROR, 0L)
            + totals.statusClasses().getOrDefault(StatusClass.OTHER, 0L);
    }

    private static int count(@NonNull List<MarkState> marks, @NonNull MarkState state) {
        int count = 0;
        for (MarkState mark : marks) {
            if (mark == state) {
                count++;
            }
        }
        return count;
    }
}
