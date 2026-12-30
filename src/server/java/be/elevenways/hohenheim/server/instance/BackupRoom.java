package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The room an app's backups needed beside the room there was, kept on each backup, and the day the two meet at the
 * pace the last ones show: a backup that will not fit is said days before the night it is refused.
 *
 * AIDEV-NOTE: judged on what is LEFT once a backup has its room (free minus needed), never on the app's size alone:
 * the app's growth, its neighbours' and the storage's kept backups all eat the same room, and only their sum tells.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class BackupRoom {

    /** The drive of the work folder, where a guest's export and a container's own volumes lie before they are sent. */
    public static final String WORK = "work";

    /** The storage the backup goes to, where it can tell its room. */
    public static final String STORAGE = "storage";

    private static final String NEEDED = "needed";
    private static final String FREE = "free";

    /** How far back backups are compared: longer ago says nothing of today's pace. */
    public static final Duration SPAN = Duration.ofDays(14);

    /** The least time between two backups whose difference is a pace: two on one evening are none. */
    private static final Duration LEAST_SPAN = Duration.ofHours(18);

    /** How many days ahead it is said. */
    static final long DAYS_AHEAD = 7;

    private BackupRoom() {}

    /**
     * An app whose backups will stop fitting.
     *
     * @param where  {@link #WORK} or {@link #STORAGE}
     * @param days   the whole days until then at the pace of its last backups, 0 for within a day
     * @param needed what its newest backup needed there
     * @param free   what was free there then
     */
    public record Outgrowing(@NonNull String where, long days, long needed, long free) {}

    /** Adds what a backup needs in one place and what is free there; a room that could not be read adds nothing. */
    static void note(@NonNull Map<String, Object> room, @NonNull String where, long needed, @Nullable Long free) {
        if (free != null) {
            Map<String, Object> figures = new LinkedHashMap<>();
            figures.put(NEEDED, needed);
            figures.put(FREE, free);
            room.put(where, figures);
        }
    }

    /**
     * @param completed one app's completed backups within {@link #SPAN}, newest first
     * @return where they stop fitting first within {@link #DAYS_AHEAD} days; null when nowhere, or when fewer than
     *         two to the newest one's storage say
     */
    public static @Nullable Outgrowing outgrowing(@NonNull List<Row> completed) {
        Outgrowing soonest = null;
        for (String where : List.of(WORK, STORAGE)) {
            Outgrowing found = outgrowing(completed, where);
            if (found != null && (soonest == null || found.days() < soonest.days())) {
                soonest = found;
            }
        }
        return soonest;
    }

    private static @Nullable Outgrowing outgrowing(@NonNull List<Row> completed, @NonNull String where) {
        if (completed.isEmpty()) {
            return null;
        }
        Row newest = completed.getFirst();
        Map<String, Object> now = figures(newest, where);
        Instant at = newest.get(InstanceBackupModel.STARTED_AT);
        if (now == null || at == null) {
            return null;
        }
        Integer storage = newest.get(InstanceBackupModel.TARGET_ID);
        Map<String, Object> before = null;
        Duration span = null;
        for (Row backup : completed) {
            Map<String, Object> then = figures(backup, where);
            Instant started = backup.get(InstanceBackupModel.STARTED_AT);
            if (then != null && started != null && storage != null
                    && storage.equals(backup.get(InstanceBackupModel.TARGET_ID))) {
                before = then;
                span = Duration.between(started, at);
            }
        }
        if (before == null || span.compareTo(LEAST_SPAN) < 0) {
            return null;
        }
        long left = left(now);
        long eaten = left(before) - left;
        if (eaten <= 0) {
            return null;
        }
        // Whole days: said a day early rather than a day late.
        long days = left <= 0 ? 0 : (long) ((double) left / eaten * span.toMillis() / Duration.ofDays(1).toMillis());
        return days > DAYS_AHEAD ? null : new Outgrowing(where, days, number(now, NEEDED), number(now, FREE));
    }

    /** @return the figures one backup kept of one place, null when it kept none */
    private static @Nullable Map<String, Object> figures(@NonNull Row backup, @NonNull String where) {
        Map<String, Object> summary = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY));
        Map<String, Object> figures = RawValues.map(RawValues.map(summary.get(InstanceBackupModel.SUMMARY_ROOM))
            .get(where));
        return figures.get(NEEDED) instanceof Number && figures.get(FREE) instanceof Number ? figures : null;
    }

    private static long left(@NonNull Map<String, Object> figures) {
        return number(figures, FREE) - number(figures, NEEDED);
    }

    private static long number(@NonNull Map<String, Object> figures, @NonNull String name) {
        return ((Number) figures.get(name)).longValue();
    }
}
