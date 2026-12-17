package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.model.KeepRule;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which backups a Borg storage's keep rule removes (design BG0 section 5): one row per case, each with its numbers,
 * the zone its days, weeks and months are counted in, the backups by when they were made, and exactly what goes.
 *
 * AIDEV-NOTE: the rows with a zone are the reason the rule is Hohenheim's own: the same four backups lose different
 * ones counted in UTC or in Brussels, and the night the clocks go back holds two hours named 02:30.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class KeepRuleTest {

    private static final ZoneId BRUSSELS = ZoneId.of("Europe/Brussels");
    private static final ZoneId UTC = ZoneId.of("UTC");

    static Stream<Arguments> rows() {
        return Stream.of(
            row("seven daily of ten nights: the three oldest go", 7, 0, 0, BRUSSELS,
                List.of("2026-12-01T03:00:00Z", "2026-12-02T03:00:00Z", "2026-12-03T03:00:00Z",
                    "2026-12-04T03:00:00Z", "2026-12-05T03:00:00Z", "2026-12-06T03:00:00Z", "2026-12-07T03:00:00Z",
                    "2026-12-08T03:00:00Z", "2026-12-09T03:00:00Z", "2026-12-10T03:00:00Z"),
                List.of("2026-12-01T03:00:00Z", "2026-12-02T03:00:00Z", "2026-12-03T03:00:00Z")),
            row("two the same day, one daily: the newest of the day stays", 1, 0, 0, BRUSSELS,
                List.of("2026-12-17T03:00:00Z", "2026-12-17T14:00:00Z"), List.of("2026-12-17T03:00:00Z")),
            row("all three zero keeps everything", 0, 0, 0, BRUSSELS,
                List.of("2026-12-01T03:00:00Z", "2026-12-02T03:00:00Z"), List.of()),
            row("the one and only backup is never removed", 0, 0, 1, BRUSSELS,
                List.of("2026-01-01T03:00:00Z"), List.of()),
            row("a rule that ran out of backups keeps the oldest", 5, 0, 0, BRUSSELS,
                List.of("2026-12-16T03:00:00Z", "2026-12-17T01:00:00Z", "2026-12-17T03:00:00Z"),
                List.of("2026-12-17T01:00:00Z")),
            row("two weeks across the turn of the ISO year: Thursday and Friday share week 53", 0, 2, 0, BRUSSELS,
                List.of("2026-12-31T12:00:00Z", "2027-01-01T12:00:00Z", "2027-01-04T12:00:00Z"),
                List.of("2026-12-31T12:00:00Z")),
            row("three monthly of daily backups over four months", 0, 0, 3, BRUSSELS,
                List.of("2026-09-30T03:00:00Z", "2026-10-15T03:00:00Z", "2026-10-31T03:00:00Z",
                    "2026-11-01T03:00:00Z", "2026-11-30T03:00:00Z", "2026-12-17T03:00:00Z"),
                List.of("2026-09-30T03:00:00Z", "2026-10-15T03:00:00Z", "2026-11-01T03:00:00Z")),
            row("one daily and one weekly: the week the daily took counts for nothing", 1, 1, 0, BRUSSELS,
                List.of("2026-12-06T12:00:00Z", "2026-12-07T12:00:00Z", "2026-12-08T12:00:00Z",
                    "2026-12-09T12:00:00Z", "2026-12-13T12:00:00Z"),
                List.of("2026-12-07T12:00:00Z", "2026-12-08T12:00:00Z", "2026-12-09T12:00:00Z")),
            row("around midnight, counted in UTC", 2, 0, 0, UTC,
                List.of("2026-12-01T22:30:00Z", "2026-12-01T23:30:00Z", "2026-12-02T00:30:00Z",
                    "2026-12-02T10:00:00Z"),
                List.of("2026-12-01T22:30:00Z", "2026-12-02T00:30:00Z")),
            row("the same backups counted in Brussels lose others", 2, 0, 0, BRUSSELS,
                List.of("2026-12-01T22:30:00Z", "2026-12-01T23:30:00Z", "2026-12-02T00:30:00Z",
                    "2026-12-02T10:00:00Z"),
                List.of("2026-12-01T23:30:00Z", "2026-12-02T00:30:00Z")),
            row("the night the clocks go back: both 02:30s are of 25 October", 2, 0, 0, BRUSSELS,
                List.of("2026-10-24T23:30:00Z", "2026-10-25T00:30:00Z", "2026-10-25T01:30:00Z",
                    "2026-10-25T22:30:00Z", "2026-10-25T23:30:00Z"),
                List.of("2026-10-24T23:30:00Z", "2026-10-25T00:30:00Z", "2026-10-25T01:30:00Z")),
            row("the night the clocks go forward: 01:30 and 03:30 are one day", 1, 0, 0, BRUSSELS,
                List.of("2026-03-29T00:30:00Z", "2026-03-29T01:30:00Z"), List.of("2026-03-29T00:30:00Z")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    void theRuleRemovesExactlyThese(String name, int daily, int weekly, int monthly, ZoneId zone,
                                    List<String> made, List<String> removed) {
        List<KeepRule.Made<String>> backups = new ArrayList<>();
        for (String at : made) {
            backups.add(new KeepRule.Made<>(at, Instant.parse(at)));
        }
        assertThat(KeepRule.removed(backups, new KeepRule.Numbers(daily, weekly, monthly), zone))
            .as(name).containsExactlyElementsOf(removed);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    void whatTheNextBackupRemovesIsTheSameCalculation(String name, int daily, int weekly, int monthly, ZoneId zone,
                                                     List<String> made, List<String> removed) {
        List<KeepRule.Made<String>> before = new ArrayList<>();
        for (String at : made.subList(0, made.size() - 1)) {
            before.add(new KeepRule.Made<>(at, Instant.parse(at)));
        }
        Instant next = Instant.parse(made.getLast());
        // The newest backup, not made yet, judged as made: the sentence before it and the removal after it agree.
        assertThat(KeepRule.removedAfterNext(before, next, new KeepRule.Numbers(daily, weekly, monthly), zone))
            .as(name).containsExactlyElementsOf(removed);
    }

    private static Arguments row(String name, int daily, int weekly, int monthly, ZoneId zone, List<String> made,
                                 List<String> removed) {
        return Arguments.of(name, daily, weekly, monthly, zone, made, removed);
    }
}
