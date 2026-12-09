package be.elevenways.hohenheim.server.host;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * THE programme of a machine's own screen (board FO166): the rows of what it shows, each always or at set hours and
 * each staying its own minutes, and its brightness, a usual one with hours of another; and the ONE pure answer of
 * what shows at a moment ({@link #turnAt}) and how bright ({@link #brightnessAt}), which the Screen tab's sentence and
 * day strips, the screen's own page, its unit's ask and the minute's task all read.
 *
 * AIDEV-NOTE: rows whose hours hold come before the rows that show always; several that apply at once take turns in
 * list order, each for its minutes, the position derived from the clock alone (the minute since the epoch, modulo the
 * minutes of the rows that apply), so no "current row" is stored and a restart of Hohenheim or of the machine lands
 * on the same row. A row alone shows the whole time. No row applying is the console. Brightness hours come before the
 * usual brightness, and where two overlap the one added last counts; no brightness at all means Hohenheim never writes
 * the backlight.
 *
 * AIDEV-NOTE: an entry this build cannot read (bad hours, a kind it does not know) is KEPT as it was stored
 * ({@link Row#unread}), listed, skipped when deciding what shows, and written back unchanged by every later save, so
 * a newer build's rows survive an older build's edits. Its document lives in the server's capabilities beside the old
 * single choice (ServerScreens#PROGRAMME_KEY), never in that choice's column, which an older build reads.
 *
 * @param rows            the rows in list order
 * @param brightness      the usual brightness in percent (1 to 100), null where none was set
 * @param brightnessHours the hours of another brightness, in the order they were added
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record ScreenProgramme(@NonNull List<Row> rows, @Nullable Integer brightness,
                              @NonNull List<Brightness> brightnessHours) {

    /** How long a row stays where none was said. */
    public static final int DEFAULT_MINUTES = 10;

    /** The programme of a screen nobody chose for: its console, its backlight left alone. */
    public static final ScreenProgramme NONE = new ScreenProgramme(List.of(), null, List.of());

    /** How far ahead the next change of what applies is looked for: past a week every edge has come once. */
    private static final int DAYS_AHEAD = 8;

    public ScreenProgramme {
        rows = List.copyOf(rows);
        brightnessHours = List.copyOf(brightnessHours);
        if (brightness != null && (brightness < 1 || brightness > 100)) {
            throw new IllegalArgumentException("a brightness is 1 to 100 percent: " + brightness);
        }
    }

    /**
     * One row of what the screen shows.
     *
     * @param shows   the choice as ServerScreens spells it ({@code itself:light dark}, {@code nothing}); empty for an
     *                entry that cannot be read
     * @param hours   its hours, null for a row that shows always
     * @param minutes how long it stays while others apply too, at least 1
     * @param unread  the entry as it was stored where this build cannot read it, kept and written back unchanged; null
     *                for a row that can be read
     */
    public record Row(@NonNull String shows, @Nullable ScreenHours hours, int minutes, @Nullable Object unread) {

        public Row {
            if (unread == null && minutes < 1) {
                throw new IllegalArgumentException("a row stays at least one minute: " + minutes);
            }
        }

        public Row(@NonNull String shows, @Nullable ScreenHours hours, int minutes) {
            this(shows, hours, minutes, null);
        }

        /** @return a row that cannot be read, kept as it was stored */
        public static @NonNull Row unreadable(@NonNull Object stored) {
            return new Row("", null, DEFAULT_MINUTES, stored);
        }

        /** @return whether this build can read the row: only such a row shows */
        public boolean readable() {
            return this.unread == null;
        }
    }

    /**
     * Hours with another brightness.
     *
     * @param percent the brightness, 1 to 100; 0 for an entry that cannot be read
     * @param hours   its hours; null only for an entry that cannot be read
     * @param unread  the entry as it was stored where this build cannot read it; null for one that can be read
     */
    public record Brightness(int percent, @Nullable ScreenHours hours, @Nullable Object unread) {

        public Brightness {
            if (unread == null && (percent < 1 || percent > 100 || hours == null)) {
                throw new IllegalArgumentException("a brightness is 1 to 100 percent at hours: " + percent);
            }
        }

        public Brightness(int percent, @NonNull ScreenHours hours) {
            this(percent, hours, null);
        }

        /** @return whether this build can read the hours: only such hours are applied */
        public boolean readable() {
            return this.unread == null;
        }
    }

    /**
     * What shows at a moment.
     *
     * @param row   the row on the screen, its index in the list; -1 for none (the console)
     * @param until when that ends, null for never by the clock alone
     * @param next  the row shown after it, -1 for none (the console)
     */
    public record Turn(int row, @Nullable Instant until, int next) {
    }

    /**
     * A stretch of one day with one answer.
     *
     * @param from  its start, the day's start included
     * @param until its end, null for the end of the day
     * @param rows  the rows that apply in it, taking turns; empty for the console
     */
    public record Stretch(@NonNull LocalTime from, @Nullable LocalTime until, @NonNull List<Integer> rows) {
    }

    /**
     * A stretch of one day with one brightness.
     *
     * @param percent the brightness in it, null where none is set (the backlight left as it is)
     */
    public record Lit(@NonNull LocalTime from, @Nullable LocalTime until, @Nullable Integer percent) {
    }

    // -- the pure answers -----------------------------------------------------------------------------------------

    /** @return the rows that apply at that office time: those whose hours hold, else those that show always */
    public @NonNull List<Integer> applicable(@NonNull LocalDateTime at) {
        List<Integer> timed = new ArrayList<>();
        List<Integer> always = new ArrayList<>();
        for (int index = 0; index < this.rows.size(); index++) {
            Row row = this.rows.get(index);
            if (!row.readable()) {
                continue;
            }
            if (row.hours() == null) {
                always.add(index);
            } else if (row.hours().holds(at)) {
                timed.add(index);
            }
        }
        return timed.isEmpty() ? always : timed;
    }

    /** @return whether what the screen shows can change by the clock alone: a row with hours, or several rows */
    public boolean turns() {
        List<Row> readable = this.readableRows();
        return readable.size() > 1 || readable.stream().anyMatch(row -> row.hours() != null);
    }

    /** @return the rows this build can read, in list order */
    public @NonNull List<Row> readableRows() {
        return this.rows.stream().filter(Row::readable).toList();
    }

    /** @return what shows at that moment, the office clock in that zone */
    public @NonNull Turn turnAt(@NonNull Instant at, @NonNull ZoneId zone) {
        Instant minute = at.truncatedTo(ChronoUnit.MINUTES);
        List<Integer> applying = this.applicable(LocalDateTime.ofInstant(minute, zone));
        Instant change = this.nextChange(minute, applying, zone);
        int next = change == null ? -1 : this.rowAt(change, zone);
        if (applying.size() <= 1) {
            return new Turn(applying.isEmpty() ? -1 : applying.getFirst(), change, next);
        }
        int turn = this.turnOf(minute, applying);
        long into = this.minutesInto(minute, applying, turn);
        Instant turnEnds = minute.plus(Duration.ofMinutes(this.rows.get(applying.get(turn)).minutes() - into));
        if (change != null && !change.isAfter(turnEnds)) {
            return new Turn(applying.get(turn), change, next);
        }
        return new Turn(applying.get(turn), turnEnds, applying.get((turn + 1) % applying.size()));
    }

    /** @return the row on the screen at that moment, -1 for none */
    private int rowAt(@NonNull Instant at, @NonNull ZoneId zone) {
        Instant minute = at.truncatedTo(ChronoUnit.MINUTES);
        List<Integer> applying = this.applicable(LocalDateTime.ofInstant(minute, zone));
        return applying.isEmpty() ? -1 : applying.get(this.turnOf(minute, applying));
    }

    /** @return the place in the rows that apply whose turn holds that minute: the minute since the epoch, in turn */
    private int turnOf(@NonNull Instant minute, @NonNull List<Integer> applying) {
        long position = this.position(minute, applying);
        int turn = 0;
        while (position >= this.rows.get(applying.get(turn)).minutes()) {
            position -= this.rows.get(applying.get(turn)).minutes();
            turn++;
        }
        return turn;
    }

    /** @return how many minutes of its turn the row at that place has shown by that minute */
    private long minutesInto(@NonNull Instant minute, @NonNull List<Integer> applying, int turn) {
        long position = this.position(minute, applying);
        for (int before = 0; before < turn; before++) {
            position -= this.rows.get(applying.get(before)).minutes();
        }
        return position;
    }

    private long position(@NonNull Instant minute, @NonNull List<Integer> applying) {
        long cycle = 0;
        for (int index : applying) {
            cycle += this.rows.get(index).minutes();
        }
        return Math.floorMod(minute.getEpochSecond() / 60, cycle);
    }

    /**
     * @return the first moment after that one when the rows that apply are others, null for never
     *
     * AIDEV-NOTE: judged on INSTANTS, never on the atZone of a local time: an edge in the hour a change of the office
     * zone's offset repeats is two moments (both are asked, so none lies in the past), an edge in the hour it skips is
     * the moment of the change (02:30 on the spring Sunday is 03:00), and the change itself is a candidate, since the
     * local time jumps back over hours there.
     */
    private @Nullable Instant nextChange(@NonNull Instant at, @NonNull List<Integer> applying, @NonNull ZoneId zone) {
        ZoneRules rules = zone.getRules();
        LocalDate today = LocalDate.ofInstant(at, zone);
        TreeSet<Instant> candidates = new TreeSet<>();
        for (Row row : this.rows) {
            if (row.readable() && row.hours() != null) {
                for (int day = -1; day <= DAYS_AHEAD; day++) {
                    for (LocalDateTime edge : row.hours().edgesOn(today.plusDays(day))) {
                        candidates.addAll(instantsOf(edge, rules));
                    }
                }
            }
        }
        if (!candidates.isEmpty()) {
            Instant horizon = at.plus(Duration.ofDays(DAYS_AHEAD));
            for (ZoneOffsetTransition shift = rules.nextTransition(at); shift != null
                    && shift.getInstant().isBefore(horizon); shift = rules.nextTransition(shift.getInstant())) {
                candidates.add(shift.getInstant());
            }
        }
        for (Instant candidate : candidates.tailSet(at, false)) {
            if (!this.applicable(LocalDateTime.ofInstant(candidate, zone)).equals(applying)) {
                return candidate;
            }
        }
        return null;
    }

    /** @return the moments a local time names: one, two in a repeated hour, the change itself in a skipped one */
    private static @NonNull List<Instant> instantsOf(@NonNull LocalDateTime local, @NonNull ZoneRules rules) {
        List<ZoneOffset> offsets = rules.getValidOffsets(local);
        if (offsets.isEmpty()) {
            return List.of(rules.getTransition(local).getInstant());
        }
        return offsets.stream().map(offset -> local.toInstant(offset)).toList();
    }

    /** @return the stretches of that office day, each with the rows that apply in it */
    public @NonNull List<Stretch> day(@NonNull LocalDate day) {
        List<Stretch> stretches = new ArrayList<>();
        List<LocalTime> starts = this.startsOn(day, this.readableRows().stream().map(Row::hours).toList());
        for (int index = 0; index < starts.size(); index++) {
            LocalTime from = starts.get(index);
            List<Integer> applying = this.applicable(day.atTime(from));
            if (!stretches.isEmpty() && stretches.getLast().rows().equals(applying)) {
                Stretch last = stretches.removeLast();
                from = last.from();
            }
            stretches.add(new Stretch(from, index + 1 < starts.size() ? starts.get(index + 1) : null, applying));
        }
        return stretches;
    }

    /** @return the stretches of that office day, each with its brightness */
    public @NonNull List<Lit> brightnessDay(@NonNull LocalDate day) {
        List<Lit> stretches = new ArrayList<>();
        List<LocalTime> starts = this.startsOn(day, this.brightnessHours.stream().filter(Brightness::readable)
            .map(Brightness::hours).toList());
        for (int index = 0; index < starts.size(); index++) {
            LocalTime from = starts.get(index);
            Integer percent = this.brightnessAt(day.atTime(from));
            if (!stretches.isEmpty() && Objects.equals(stretches.getLast().percent(), percent)) {
                from = stretches.removeLast().from();
            }
            stretches.add(new Lit(from, index + 1 < starts.size() ? starts.get(index + 1) : null, percent));
        }
        return stretches;
    }

    /** @return midnight and every edge of those hours that falls inside that day, in order */
    private @NonNull List<LocalTime> startsOn(@NonNull LocalDate day, @NonNull List<@Nullable ScreenHours> hours) {
        TreeSet<LocalTime> starts = new TreeSet<>();
        starts.add(LocalTime.MIDNIGHT);
        for (ScreenHours each : hours) {
            if (each == null) {
                continue;
            }
            for (LocalDate begun : List.of(day.minusDays(1), day)) {
                for (LocalDateTime edge : each.edgesOn(begun)) {
                    if (edge.toLocalDate().equals(day)) {
                        starts.add(edge.toLocalTime());
                    }
                }
            }
        }
        return List.copyOf(starts);
    }

    /** @return the brightness at that office time: of the hours added last that hold, else the usual one; null for none */
    public @Nullable Integer brightnessAt(@NonNull LocalDateTime at) {
        for (Brightness hours : this.brightnessHours.reversed()) {
            if (hours.readable() && Objects.requireNonNull(hours.hours()).holds(at)) {
                return hours.percent();
            }
        }
        return this.brightness;
    }

    /** @return whether an operator set any brightness: without one Hohenheim never writes the backlight */
    public boolean brightnessSet() {
        return this.brightness != null || !this.brightnessHours.isEmpty();
    }

    // -- changes --------------------------------------------------------------------------------------------------

    /** @return the programme with that row added at the end, or put in place of the row at that index */
    public @NonNull ScreenProgramme withRow(@Nullable Integer index, @NonNull Row row) {
        List<Row> changed = new ArrayList<>(this.rows);
        if (index == null) {
            changed.add(row);
        } else {
            changed.set(index, row);
        }
        return new ScreenProgramme(changed, this.brightness, this.brightnessHours);
    }

    /** @return the programme without the row at that index */
    public @NonNull ScreenProgramme withoutRow(int index) {
        List<Row> changed = new ArrayList<>(this.rows);
        changed.remove(index);
        return new ScreenProgramme(changed, this.brightness, this.brightnessHours);
    }

    /** @return the programme with this usual brightness, null for none */
    public @NonNull ScreenProgramme withBrightness(@Nullable Integer percent) {
        return new ScreenProgramme(this.rows, percent, this.brightnessHours);
    }

    /** @return the programme with those hours added last, or put in place of the hours at that index */
    public @NonNull ScreenProgramme withBrightnessHours(@Nullable Integer index, @NonNull Brightness hours) {
        List<Brightness> changed = new ArrayList<>(this.brightnessHours);
        if (index == null) {
            changed.add(hours);
        } else {
            changed.set(index, hours);
        }
        return new ScreenProgramme(this.rows, this.brightness, changed);
    }

    /** @return the programme without the brightness hours at that index */
    public @NonNull ScreenProgramme withoutBrightnessHours(int index) {
        List<Brightness> changed = new ArrayList<>(this.brightnessHours);
        changed.remove(index);
        return new ScreenProgramme(this.rows, this.brightness, changed);
    }

    /** @return the programme showing that one thing always, its rows before it gone, its brightness kept */
    public @NonNull ScreenProgramme showingAlways(@Nullable String shows) {
        return new ScreenProgramme(shows == null ? List.of() : List.of(new Row(shows, null, DEFAULT_MINUTES)),
            this.brightness, this.brightnessHours);
    }

    // -- storage --------------------------------------------------------------------------------------------------

    /**
     * @return the old single choice an older build reads for this programme: the first row that shows always, else
     *         null (the console), never a row of hours (an older build would show it all day): an older build then
     *         shows what the list shows outside its hours
     */
    public @Nullable String singleChoice() {
        for (Row row : this.readableRows()) {
            if (row.hours() == null) {
                return row.shows();
            }
        }
        return null;
    }

    /**
     * @param spelled the old single choice stored beside it, which a later read compares the column with
     * @return the programme's document: every row and hour as stored, those this build cannot read unchanged
     */
    public @NonNull Map<String, Object> document(@Nullable String spelled) {
        Map<String, Object> document = new LinkedHashMap<>();
        List<Object> rows = new ArrayList<>();
        for (Row row : this.rows) {
            if (!row.readable()) {
                rows.add(row.unread());
                continue;
            }
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("shows", row.shows());
            putHours(stored, row.hours());
            stored.put("minutes", row.minutes());
            rows.add(stored);
        }
        document.put("rows", rows);
        document.put("brightness", this.brightness);
        List<Object> hours = new ArrayList<>();
        for (Brightness each : this.brightnessHours) {
            if (!each.readable()) {
                hours.add(each.unread());
                continue;
            }
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("percent", each.percent());
            putHours(stored, each.hours());
            hours.add(stored);
        }
        document.put("brightness_hours", hours);
        document.put("spelled", spelled);
        return document;
    }

    private static void putHours(@NonNull Map<String, Object> stored, @Nullable ScreenHours hours) {
        if (hours != null) {
            stored.put("days", hours.daysSpelled());
            stored.put("from", hours.from().toString());
            stored.put("until", hours.until().toString());
        }
    }

    /** @return the programme of an old single choice alone: none for none, else the list of one row always */
    public static @NonNull ScreenProgramme ofChoice(@Nullable String spelled) {
        return spelled == null || spelled.isBlank() ? NONE
            : new ScreenProgramme(List.of(new Row(spelled, null, DEFAULT_MINUTES)), null, List.of());
    }

    /** @return the old single choice a document was written beside, null for the console */
    public static @Nullable String spelledIn(@NonNull Map<?, ?> document) {
        return document.get("spelled") instanceof String spelled && !spelled.isBlank() ? spelled : null;
    }

    /** @return the programme a document holds; an entry this build cannot read is kept as it was (fail closed) */
    public static @NonNull ScreenProgramme read(@NonNull Map<?, ?> document) {
        List<Row> rows = new ArrayList<>();
        if (document.get("rows") instanceof List<?> listed) {
            for (Object each : listed) {
                Row row = each instanceof Map<?, ?> stored ? rowOf(stored) : null;
                rows.add(row == null ? Row.unreadable(Objects.requireNonNullElse(each, "")) : row);
            }
        }
        List<Brightness> hours = new ArrayList<>();
        if (document.get("brightness_hours") instanceof List<?> listed) {
            for (Object each : listed) {
                Integer percent = each instanceof Map<?, ?> entry ? whole(entry.get("percent")) : null;
                ScreenHours held = each instanceof Map<?, ?> entry ? hoursOf(entry) : null;
                hours.add(percent != null && percent >= 1 && percent <= 100 && held != null
                    ? new Brightness(percent, held) : new Brightness(0, null, Objects.requireNonNullElse(each, "")));
            }
        }
        Integer brightness = whole(document.get("brightness"));
        return new ScreenProgramme(rows, brightness != null && brightness >= 1 && brightness <= 100 ? brightness
            : null, hours);
    }

    /** @return the row an entry holds, null where it names no choice, no minutes or hours this build reads */
    private static @Nullable Row rowOf(@NonNull Map<?, ?> stored) {
        Integer minutes = whole(stored.get("minutes"));
        ScreenHours hours = hoursOf(stored);
        if (!(stored.get("shows") instanceof String shows) || shows.isBlank() || minutes == null || minutes < 1
                || hours == null && stored.get("days") != null) {
            return null;
        }
        return new Row(shows, hours, minutes);
    }

    private static @Nullable ScreenHours hoursOf(@NonNull Map<?, ?> stored) {
        Set<DayOfWeek> days = ScreenHours.daysOf(stored.get("days") instanceof String spelled ? spelled : null);
        try {
            return days == null || !(stored.get("from") instanceof String from)
                || !(stored.get("until") instanceof String until) ? null
                : new ScreenHours(days, LocalTime.parse(from), LocalTime.parse(until));
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static @Nullable Integer whole(@Nullable Object value) {
        return value instanceof Number number && number.doubleValue() == Math.rint(number.doubleValue())
            ? number.intValue() : null;
    }
}
