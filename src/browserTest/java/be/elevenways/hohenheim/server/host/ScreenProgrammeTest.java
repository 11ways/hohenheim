package be.elevenways.hohenheim.server.host;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.Map;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The subject is the ONE answer of what a machine's own screen shows and how bright, by the office clock alone
 * (ScreenProgramme, board FO166): one row per case of the board's rules, each its own re-runnable test.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ScreenProgrammeTest {

    private static final ZoneId OFFICE = ZoneId.of("Europe/Brussels");

    private static final ScreenHours WEEKDAY_MORNING = hours("12345", "08:00", "09:30");

    private static final ScreenHours NIGHT = hours("1234567", "19:00", "07:00");

    /** Lambik as the board draws it: itself 10 and Traffic 5 always, a page on weekday mornings, off at night. */
    private static final ScreenProgramme LAMBIK = new ScreenProgramme(List.of(
        new ScreenProgramme.Row("itself:light dark", null, 10), new ScreenProgramme.Row("traffic", null, 5),
        new ScreenProgramme.Row("address:https://status.example.be", WEEKDAY_MORNING, 10),
        new ScreenProgramme.Row("nothing", NIGHT, 10)), null, List.of());

    /** Two rows with hours that overlap from 09:00 to 10:00 on weekdays, and one that shows always. */
    private static final ScreenProgramme OVERLAP = new ScreenProgramme(List.of(
        new ScreenProgramme.Row("traffic", hours("12345", "08:00", "10:00"), 3),
        new ScreenProgramme.Row("itself:light dark", hours("1234567", "09:00", "11:00"), 2),
        new ScreenProgramme.Row("nothing", null, 10)), null, List.of());

    private static final ScreenProgramme ALONE = new ScreenProgramme(List.of(
        new ScreenProgramme.Row("itself:light dark", null, 10)), null, List.of());

    /** Europe/Brussels went back an hour on Sunday 2026-10-25 at 03:00: a row from 02:50 until 04:00 that day. */
    private static final ScreenProgramme AUTUMN = new ScreenProgramme(List.of(
        new ScreenProgramme.Row("traffic", null, 10),
        new ScreenProgramme.Row("itself:light dark", hours("7", "02:50", "04:00"), 10)), null, List.of());

    /** And forward an hour on Sunday 2026-03-29 at 02:00: a row from 02:30, an hour that day does not have. */
    private static final ScreenProgramme SPRING = new ScreenProgramme(List.of(
        new ScreenProgramme.Row("traffic", null, 10),
        new ScreenProgramme.Row("itself:light dark", hours("7", "02:30", "05:00"), 10)), null, List.of());

    /** A row a newer build wrote: hours on days this build does not know (an eighth weekday), beside one it reads. */
    private static final Map<String, Object> HOLOGRAM = Map.of("shows", "hologram:3d", "minutes", 5, "days", "8",
        "from", "08:00", "until", "09:00");

    private static final ScreenProgramme UNREAD = new ScreenProgramme(List.of(
        ScreenProgramme.Row.unreadable(HOLOGRAM), new ScreenProgramme.Row("traffic", null, 10)), null, List.of());

    private static final ScreenProgramme NIGHT_OFF = new ScreenProgramme(List.of(
        new ScreenProgramme.Row("itself:light dark", null, 10), new ScreenProgramme.Row("nothing", NIGHT, 10)), null,
        List.of());

    static Stream<Arguments> turns() {
        return Stream.of(
            // case, programme, office time, row on the screen, until (office time, null for never), next
            Arguments.of("a night across midnight holds after midnight, ending at 07:00", LAMBIK, "2026-12-09T02:00",
                3, "2026-12-09T07:00", 0),
            Arguments.of("a night belongs to the day it begins on: Wednesday 19:30 runs to Thursday 07:00", LAMBIK,
                "2026-12-09T19:30", 3, "2026-12-10T07:00", 0),
            Arguments.of("a weekday-only morning takes the screen alone for its hours", LAMBIK, "2026-12-09T08:15", 2,
                "2026-12-09T09:30", 0),
            Arguments.of("on Saturday the morning's hours do not hold: the always rows take turns", LAMBIK,
                "2026-12-12T08:15", 0, "2026-12-12T08:25", 1),
            Arguments.of("the turn of the first always row, five of its ten minutes shown", LAMBIK,
                "2026-12-09T14:20", 0, "2026-12-09T14:25", 1),
            Arguments.of("the minute before a turn changes", LAMBIK, "2026-12-09T14:09", 0, "2026-12-09T14:10", 1),
            Arguments.of("the minute a turn changes: Traffic for its five minutes", LAMBIK, "2026-12-09T14:10", 1,
                "2026-12-09T14:15", 0),
            Arguments.of("two timed rows that overlap take turns, the first for its three minutes", OVERLAP,
                "2026-12-09T09:00", 0, "2026-12-09T09:03", 1),
            Arguments.of("two timed rows that overlap take turns, the second for its two", OVERLAP,
                "2026-12-09T09:04", 1, "2026-12-09T09:05", 0),
            Arguments.of("one row alone shows the whole time", ALONE, "2026-12-09T14:20", 0, null, -1),
            Arguments.of("no rows: the console, for good", ScreenProgramme.NONE, "2026-12-09T14:20", -1, null, -1),
            Arguments.of("the night across the spring change of the office zone's offset ends at 07:00 summer time",
                NIGHT_OFF, "2027-03-27T20:00", 1, "2027-03-28T07:00", 0),
            Arguments.of("autumn: asked at 02:30 in the repeated hour's second pass, the row of 02:50 begins at its"
                + " second 02:50, never in the past", AUTUMN, "2026-10-25T01:30:00Z", 0, "2026-10-25T01:50:00Z", 1),
            Arguments.of("autumn: in the first pass the row ends where the clock goes back to 02:00", AUTUMN,
                "2026-10-25T00:55:00Z", 1, "2026-10-25T01:00:00Z", 0),
            Arguments.of("spring: a row of 02:30 begins at 03:00, the hour skipped", SPRING, "2026-03-29T00:30:00Z", 0,
                "2026-03-29T01:00:00Z", 1),
            Arguments.of("a row this build cannot read is skipped: the one it reads shows alone", UNREAD,
                "2026-12-09T14:20", 1, null, -1));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("turns")
    void whatShowsIsOneAnswerOfTheRowsAndTheOfficeClock(String name, ScreenProgramme programme, String at, int row,
                                                       @Nullable String until, int next) {
        ScreenProgramme.Turn turn = programme.turnAt(instant(at), OFFICE);
        assertThat(turn.row()).as("the row on the screen").isEqualTo(row);
        assertThat(turn.until()).as("when it ends").isEqualTo(until == null ? null : instant(until));
        assertThat(turn.next()).as("what follows").isEqualTo(next);
        // A restart of Hohenheim or of the machine lands on the same row: a second answer a second later agrees.
        assertThat(programme.turnAt(instant(at).plusSeconds(1), OFFICE)).as("the clock alone decides").isEqualTo(turn);
    }

    static Stream<Arguments> brightness() {
        ScreenProgramme lit = new ScreenProgramme(List.of(), 70, List.of(
            new ScreenProgramme.Brightness(40, hours("1234567", "17:00", "19:00")),
            new ScreenProgramme.Brightness(100, hours("12345", "11:00", "14:00")),
            new ScreenProgramme.Brightness(20, hours("3", "18:00", "20:00"))));
        ScreenProgramme hoursAlone = new ScreenProgramme(List.of(), null, List.of(
            new ScreenProgramme.Brightness(40, hours("1234567", "17:00", "19:00"))));
        return Stream.of(
            Arguments.of("outside every hour: the usual brightness", lit, "2026-12-09T09:00", 70),
            Arguments.of("in the weekday midday hours", lit, "2026-12-09T12:00", 100),
            Arguments.of("where two overlap, the one added last counts", lit, "2026-12-09T18:30", 20),
            Arguments.of("before the overlap, the earlier hours", lit, "2026-12-09T17:30", 40),
            Arguments.of("no usual brightness: nothing is written outside the hours", hoursAlone, "2026-12-09T09:00",
                null),
            Arguments.of("unset altogether: the backlight is never written", ScreenProgramme.NONE,
                "2026-12-09T09:00", null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("brightness")
    void theBrightnessIsItsHoursBeforeTheUsualOne(String name, ScreenProgramme programme, String at,
                                                  @Nullable Integer percent) {
        assertThat(programme.brightnessAt(LocalDateTime.parse(at))).isEqualTo(percent);
    }

    static Stream<Arguments> stored() {
        return Stream.of(
            Arguments.of("a list with hours is one document, read back whole", LAMBIK),
            Arguments.of("a brightness alone is a document too", ALONE.withBrightness(70)),
            Arguments.of("an entry this build cannot read is written back as it was stored", UNREAD));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stored")
    void aProgrammeIsStoredWholeAndKeepsWhatItCannotRead(String name, ScreenProgramme programme) {
        Map<String, Object> document = programme.document("traffic");
        assertThat(ScreenProgramme.read(document)).as("written and read back").isEqualTo(programme);
        assertThat(ScreenProgramme.spelledIn(document)).as("the old choice it was written beside").isEqualTo("traffic");
    }

    static Stream<Arguments> rollback() {
        ScreenProgramme nightOnly = new ScreenProgramme(List.of(new ScreenProgramme.Row("nothing", NIGHT, 10)), null,
            List.of());
        ScreenProgramme morningOnly = new ScreenProgramme(List.of(new ScreenProgramme.Row("nothing", NIGHT, 10),
            new ScreenProgramme.Row("address:https://status.example.be", WEEKDAY_MORNING, 10)), null, List.of());
        ScreenProgramme alwaysNothing = new ScreenProgramme(List.of(new ScreenProgramme.Row("nothing", null, 10)),
            null, List.of());
        return Stream.of(
            // case, programme, the old single choice an older build reads (7835d9b94's chosenOn reads the column)
            Arguments.of("the first row that shows always", LAMBIK, "itself:light dark"),
            Arguments.of("no row always: the console, never a page of set hours shown all day", morningOnly, null),
            Arguments.of("only nothing at set hours: the console, never nothing all day", nightOnly, null),
            Arguments.of("nothing always: nothing", alwaysNothing, "nothing"),
            Arguments.of("no rows: the console", ScreenProgramme.NONE.withBrightness(70), null),
            Arguments.of("an entry it cannot read is passed over", UNREAD, "traffic"),
            Arguments.of("a choice from before there were rows is the list of one row of it",
                ScreenProgramme.ofChoice("itself:mochi dark"), "itself:mochi dark"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rollback")
    void theOldColumnAlwaysHoldsAChoiceAnOlderBuildShows(String name, ScreenProgramme programme,
                                                       @Nullable String old) {
        assertThat(programme.singleChoice()).isEqualTo(old);
        assertThat(ScreenProgramme.ofChoice(old).rows()).as("and reads back as the list of one row always")
            .allMatch(row -> row.hours() == null && row.shows().equals(old));
    }

    static Stream<Arguments> today() {
        LocalDate wednesday = LocalDate.of(2026, 12, 9);
        return Stream.of(
            Arguments.of("Lambik's Wednesday: off, in turn, the morning page, in turn, off", LAMBIK, wednesday,
                List.of(new ScreenProgramme.Stretch(LocalTime.of(0, 0), LocalTime.of(7, 0), List.of(3)),
                    new ScreenProgramme.Stretch(LocalTime.of(7, 0), LocalTime.of(8, 0), List.of(0, 1)),
                    new ScreenProgramme.Stretch(LocalTime.of(8, 0), LocalTime.of(9, 30), List.of(2)),
                    new ScreenProgramme.Stretch(LocalTime.of(9, 30), LocalTime.of(19, 0), List.of(0, 1)),
                    new ScreenProgramme.Stretch(LocalTime.of(19, 0), null, List.of(3)))),
            Arguments.of("no rows: the console all day", ScreenProgramme.NONE, wednesday,
                List.of(new ScreenProgramme.Stretch(LocalTime.of(0, 0), null, List.of()))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("today")
    void theDayStripReadsTheSameAnswer(String name, ScreenProgramme programme, LocalDate day,
                                       List<ScreenProgramme.Stretch> stretches) {
        assertThat(programme.day(day)).isEqualTo(stretches);
    }

    static Stream<Arguments> spelledHours() {
        return Stream.of(
            Arguments.of("mon-fri 08:00-09:30", WEEKDAY_MORNING),
            Arguments.of("mon-fri 08:00:59-09:30:01", WEEKDAY_MORNING),
            Arguments.of("daily 19:00-07:00", NIGHT),
            Arguments.of("weekdays 08:00-09:30", WEEKDAY_MORNING),
            Arguments.of("always", null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("spelledHours")
    void aToolNamesHoursInOneSpelling(String text, @Nullable ScreenHours hours) {
        assertThat(ScreenHours.parse(text)).isEqualTo(hours);
    }

    @Test
    void hoursMustStillHaveLengthAfterStorageInWholeMinutes() {
        assertThatThrownBy(() -> ScreenHours.parse("daily 08:00:01-08:00:59.999"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("name no hours");
    }

    private static Instant instant(String at) {
        return at.endsWith("Z") ? Instant.parse(at) : LocalDateTime.parse(at).atZone(OFFICE).toInstant();
    }

    private static ScreenHours hours(String days, String from, String until) {
        return new ScreenHours(EnumSet.copyOf(ScreenHours.daysOf(days)), LocalTime.parse(from), LocalTime.parse(until));
    }
}
