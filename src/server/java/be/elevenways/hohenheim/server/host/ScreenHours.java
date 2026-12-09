package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * THE hours shape of a server's own screen: weekdays with a from and an until by the office clock, which both a row
 * of what the screen shows and an hour of another brightness take (board FO166).
 *
 * AIDEV-NOTE: hours that end before they begin run past midnight and belong to the day they begin on: Monday 19:00
 * until 07:00 holds from Monday 19:00 to Tuesday 07:00, never Monday 00:00 to 07:00. A from equal to its until is
 * refused (it names no hours). Days off and holidays are not drawn: the hours go by weekday only.
 *
 * @param days  the weekdays the hours begin on, at least one
 * @param from  when they begin, in whole minutes
 * @param until when they end, in whole minutes
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record ScreenHours(@NonNull Set<DayOfWeek> days, @NonNull LocalTime from, @NonNull LocalTime until) {

    /** The tool's word for hours that are none: what shows always. */
    public static final String ALWAYS = "always";

    private static final List<String> NAMES = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun");

    public ScreenHours {
        if (days.isEmpty()) {
            throw new IllegalArgumentException("hours begin on at least one weekday");
        }
        if (from.equals(until)) {
            throw new IllegalArgumentException("hours from " + from + " until " + from + " name no hours");
        }
        days = Set.copyOf(EnumSet.copyOf(days));
        from = from.withSecond(0).withNano(0);
        until = until.withSecond(0).withNano(0);
    }

    /** @return whether these hours run past midnight into the next day */
    public boolean overnight() {
        return this.until.isBefore(this.from);
    }

    /** @return whether these hours hold at that office time */
    public boolean holds(@NonNull LocalDateTime at) {
        LocalTime time = at.toLocalTime();
        if (!this.overnight()) {
            return this.days.contains(at.getDayOfWeek()) && !time.isBefore(this.from) && time.isBefore(this.until);
        }
        return this.days.contains(at.getDayOfWeek()) && !time.isBefore(this.from)
            || this.days.contains(at.getDayOfWeek().minus(1)) && time.isBefore(this.until);
    }

    /** @return the office times these hours begin or end on that day, in order */
    public @NonNull List<LocalDateTime> edgesOn(@NonNull LocalDate day) {
        List<LocalDateTime> edges = new ArrayList<>();
        if (this.days.contains(day.getDayOfWeek())) {
            edges.add(day.atTime(this.from));
            edges.add(this.overnight() ? day.plusDays(1).atTime(this.until) : day.atTime(this.until));
        }
        return edges;
    }

    /** @return the days as stored: their ISO numbers, Monday 1, ascending ("12345") */
    public @NonNull String daysSpelled() {
        StringBuilder spelled = new StringBuilder();
        for (DayOfWeek day : EnumSet.copyOf(this.days)) {
            spelled.append(day.getValue());
        }
        return spelled.toString();
    }

    /** @return the days a stored spelling names, null for one that names none or a day that is no weekday */
    public static @Nullable Set<DayOfWeek> daysOf(@Nullable String spelled) {
        if (spelled == null || spelled.isEmpty()) {
            return null;
        }
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        for (char each : spelled.toCharArray()) {
            if (each < '1' || each > '7') {
                return null;
            }
            days.add(DayOfWeek.of(each - '0'));
        }
        return days;
    }

    /** @return the hours in a tool's words: {@code mon-fri 08:00-09:30} */
    public @NonNull String spelled() {
        List<String> runs = new ArrayList<>();
        for (int[] run : this.runs()) {
            runs.add(run[0] == run[1] ? NAMES.get(run[0] - 1) : NAMES.get(run[0] - 1) + "-" + NAMES.get(run[1] - 1));
        }
        return String.join(",", runs) + " " + this.from + "-" + this.until;
    }

    /**
     * @return the hours a tool's text names, {@code mon-fri 08:00-09:30}, {@code daily 19:00-07:00} or
     *         {@code sat,sun 10:00-12:00}; null for {@link #ALWAYS}
     * @throws IllegalArgumentException naming what it does not read
     */
    public static @Nullable ScreenHours parse(@NonNull String text) {
        String given = text.strip().toLowerCase(Locale.ROOT);
        if (ALWAYS.equals(given)) {
            return null;
        }
        String[] parts = given.split("\\s+");
        if (parts.length != 2) {
            throw new IllegalArgumentException("hours are '<days> <from>-<until>' or 'always': " + text);
        }
        String[] times = parts[1].split("-");
        if (times.length != 2) {
            throw new IllegalArgumentException("hours are '<days> <from>-<until>': " + text);
        }
        try {
            return new ScreenHours(daysNamed(parts[0]), LocalTime.parse(times[0]), LocalTime.parse(times[1]));
        } catch (DateTimeParseException unread) {
            throw new IllegalArgumentException("a time is HH:MM: " + text, unread);
        }
    }

    private static @NonNull Set<DayOfWeek> daysNamed(@NonNull String named) {
        switch (named) {
            case "daily" -> {
                return EnumSet.allOf(DayOfWeek.class);
            }
            case "weekdays" -> {
                return EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY);
            }
            case "weekend" -> {
                return EnumSet.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
            }
            default -> {
                Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
                for (String run : named.split(",")) {
                    String[] ends = run.split("-");
                    int first = NAMES.indexOf(ends[0]);
                    int last = ends.length == 2 ? NAMES.indexOf(ends[1]) : first;
                    if (ends.length > 2 || first < 0 || last < first) {
                        throw new IllegalArgumentException("days are daily, weekdays, weekend or mon-fri, sat,sun: "
                            + named);
                    }
                    days.addAll(EnumSet.range(DayOfWeek.of(first + 1), DayOfWeek.of(last + 1)));
                }
                return days;
            }
        }
    }

    /** @return the hours in words: "Every day, 17:00 to 19:00", "Monday to Friday, 11:00 to 14:00" */
    public @NonNull Microcopy words() {
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_hours").withArg("days", this.daysWords())
            .withArg("from", this.from).withArg("until", this.until);
    }

    /** @return the days in words: every day, a run of three or more as "Monday to Friday", else each named */
    public @NonNull Microcopy daysWords() {
        if (this.days.size() == 7) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_days_every");
        }
        List<Microcopy> parts = new ArrayList<>();
        for (int[] run : this.runs()) {
            if (run[1] - run[0] >= 2) {
                parts.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_days_run")
                    .withArg("first", DayOfWeek.of(run[0])).withArg("last", DayOfWeek.of(run[1])));
            } else {
                for (int day = run[0]; day <= run[1]; day++) {
                    parts.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_days_one").withArg("day", DayOfWeek.of(day)));
                }
            }
        }
        return Microcopy.list(parts);
    }

    /** @return the days as runs of consecutive ISO numbers, each {first, last} */
    private @NonNull List<int[]> runs() {
        List<int[]> runs = new ArrayList<>();
        for (DayOfWeek day : EnumSet.copyOf(this.days)) {
            int[] last = runs.isEmpty() ? null : runs.getLast();
            if (last != null && last[1] == day.getValue() - 1) {
                last[1] = day.getValue();
            } else {
                runs.add(new int[] {day.getValue(), day.getValue()});
            }
        }
        return runs;
    }
}
