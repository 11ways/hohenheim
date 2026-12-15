package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.hohenheim.model.SpeedWeeklyModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.time.OfficeZone;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A server's weekly measurement: off for every server until an operator switches it on, at a weekday and time of the
 * office clock, and run within the hour after that time, once.
 *
 * AIDEV-NOTE: the simplest true rule: a server is due while the office clock stands in the hour after its time, that
 * time came after the operator set it (a time set or changed first runs at its NEXT occurrence, never in the hour it
 * was set), and its machine has no weekly run (started, refused or skipped) since that time. A run that could not
 * start is recorded with its reason, so it counts and is not tried again every minute of the hour. A minute task
 * asks (MeasureServersWeekly); an hour this controller was down through passes unrun, as any hour of the office clock
 * would.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedWeekly {

    private SpeedWeekly() {
    }

    /** @return "Sunday at 03:00" in the reader's language */
    public static @NonNull Microcopy words(@NonNull Row weekly) {
        return HohenheimMicrocopy.SPEED.of("speed_weekly_when").withArg("day", DayOfWeek.of(weekdayOf(weekly)))
            .withArg("time", timeOf(weekly));
    }

    /** @return the server's weekly row, or null while its weekly run is off */
    public static @Nullable Row of(@NonNull Row server) {
        return Models.get(SpeedWeeklyModel.class).find().noCache()
            .where(SpeedWeeklyModel.HOST_ID.eq(server.get(HostModel.ID))).first();
    }

    /** @return per server id its weekly row, one query for any number of servers */
    public static @NonNull Map<Object, Row> of(@NonNull Collection<Object> serverIds) {
        Map<Object, Row> rows = new HashMap<>();
        if (serverIds.isEmpty()) {
            return rows;
        }
        List<Integer> ids = new ArrayList<>();
        for (Object id : serverIds) {
            if (id instanceof Number number) {
                ids.add(number.intValue());
            }
        }
        for (Row row : Models.get(SpeedWeeklyModel.class).find().noCache().where(SpeedWeeklyModel.HOST_ID.in(ids))
                .all()) {
            Object hostId = row.get(SpeedWeeklyModel.HOST_ID);
            rows.put(hostId instanceof Number number ? number.intValue() : hostId, row);
        }
        return rows;
    }

    /** @return the weekly time of a row */
    public static @NonNull LocalTime timeOf(@NonNull Row weekly) {
        Integer minute = weekly.get(SpeedWeeklyModel.MINUTE);
        return LocalTime.of(weekly.get(SpeedWeeklyModel.HOUR), minute == null ? 0 : minute);
    }

    private static int weekdayOf(@NonNull Row weekly) {
        return weekly.get(SpeedWeeklyModel.WEEKDAY);
    }

    /** @return when this week's run begins, by the office clock */
    static @NonNull ZonedDateTime slotOf(@NonNull Row weekly, @NonNull ZonedDateTime now) {
        LocalTime time = timeOf(weekly);
        return now.with(TemporalAdjusters.previousOrSame(DayOfWeek.of(weekdayOf(weekly)))).truncatedTo(ChronoUnit.DAYS)
            .withHour(time.getHour()).withMinute(time.getMinute());
    }

    /** @return when the next weekly run begins: the first time after now that also comes after it was set */
    public static @NonNull Instant nextOf(@NonNull Row weekly) {
        ZonedDateTime now = Now.instant().atZone(OfficeZone.office());
        ZonedDateTime slot = slotOf(weekly, now);
        Instant setAt = weekly.get(SpeedWeeklyModel.SET_AT);
        while (!slot.isAfter(now) || (setAt != null && !slot.toInstant().isAfter(setAt))) {
            slot = slot.plusWeeks(1);
        }
        return slot.toInstant();
    }

    /**
     * Starts every weekly run that is due, one after the other on this thread, or records why one did not start. A
     * machine with several server records is measured once in an hour they share; the others' slot is recorded as
     * skipped with why, once.
     *
     * AIDEV-NOTE: the weekly rows read through the model's query cache (SpeedWeeklyModel, ten minutes) only NOMINATE:
     * a row that reads due there is read again, uncached, and judged on that before anything starts, so a time
     * cleared or moved in another process never lets a run start after its clear. An idle minute so costs the
     * settle step's one indexed read, plus one read of these rows once per cache life; a time set in another process
     * is nominated at most one cache life late, inside its hour. Writes through the model in this process drop the
     * cache at once.
     *
     * @return how many were started or recorded
     */
    public static int runDue() {
        List<Row> nominees = Models.get(SpeedWeeklyModel.class).find().all();
        if (nominees.isEmpty()) {
            return 0;
        }
        int acted = 0;
        ZonedDateTime now = Now.instant().atZone(OfficeZone.office());
        for (Row nominee : nominees) {
            if (!due(nominee, now)) {
                continue;
            }
            Row weekly = Models.get(SpeedWeeklyModel.class).find().noCache()
                .where(SpeedWeeklyModel.ID.eq(nominee.get(SpeedWeeklyModel.ID))).first();
            if (weekly == null || !due(weekly, now)) {
                // Cleared or moved since the nominating read: what is stored now decides.
                continue;
            }
            ZonedDateTime slot = slotOf(weekly, now);
            Row server = Models.get(HostModel.class).findById(weekly.get(SpeedWeeklyModel.HOST_ID));
            if (server == null) {
                // Its server is gone (the table removes it with it where the database keeps its references).
                Models.get(SpeedWeeklyModel.class).find().where(SpeedWeeklyModel.ID.eq(weekly.get(SpeedWeeklyModel.ID)))
                    .delete();
                continue;
            }
            Integer hostId = ((Number) Objects.requireNonNull(server.get(HostModel.ID))).intValue();
            String machine = SpeedRuns.machineOf(server);
            if (ranSince(machine, slot.toInstant(), hostId)) {
                continue;
            }
            acted++;
            if (ranSince(machine, slot.toInstant(), null)) {
                SpeedRuns.skipped(server, SpeedRuns.Skip.SECOND_RECORD);
                continue;
            }
            int runId;
            try {
                runId = SpeedRuns.open(server, SpeedRuns.Trigger.WEEKLY, null, true, hostId);
            } catch (SpeedProgram.Refused refused) {
                SpeedRuns.Skip skip = SpeedRuns.skipOf(refused);
                SpeedRuns.skipped(server, skip == null ? SpeedRuns.Skip.ALREADY_MEASURING : skip);
                continue;
            } catch (RuntimeException failed) {
                // Nothing could be written, so nothing records it: the next minute asks again.
                Blast.log("SPEED: the weekly measurement of", SpeedProgram.nameOf(server), "could not open -", failed);
                continue;
            }
            try {
                SpeedRuns.measure(server, runId, true, SpeedRuns.Listener.NONE);
            } catch (RuntimeException failed) {
                Blast.log("SPEED: the weekly measurement of", SpeedProgram.nameOf(server), "failed -", failed);
            }
        }
        return acted;
    }

    /** @return whether the office clock stands in the hour after the row's time, and that time came after it was set */
    private static boolean due(@NonNull Row weekly, @NonNull ZonedDateTime now) {
        ZonedDateTime slot = slotOf(weekly, now);
        Instant setAt = weekly.get(SpeedWeeklyModel.SET_AT);
        return !now.isBefore(slot) && now.isBefore(slot.plusHours(1))
            && (setAt == null || slot.toInstant().isAfter(setAt));
    }

    /** @return whether the machine has a weekly run (started, refused or skipped) since then: by this record, or any */
    private static boolean ranSince(@NonNull String machine, @NonNull Instant since, @Nullable Integer hostId) {
        var query = Models.get(SpeedRunModel.class).find().noCache().where(SpeedRunModel.MACHINE.eq(machine))
            .and(SpeedRunModel.TRIGGER.eq(SpeedRuns.Trigger.WEEKLY.key())).and(SpeedRunModel.STARTED_AT.gte(since));
        if (hostId != null) {
            query = query.and(SpeedRunModel.HOST_ID.eq(hostId));
        }
        return query.only(SpeedRunModel.MACHINE).first() != null;
    }
}
