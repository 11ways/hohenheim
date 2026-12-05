package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What one ask of a target, made now from every server that may ask it, saw: the watch form's "Asked just now" and
 * the answer of watch_set's ask_now, in the same sentences.
 *
 * AIDEV-NOTE: it judges nothing and keeps nothing (CheckRounds.askNow): an asker that answered is named with the
 * fastest time, an asker that failed with its first reason, and where nobody asked, why. A thing that reports in is
 * never asked: its sentence says what its rhythm expects instead.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AskedNow {

    private AskedNow() {
    }

    /** @return the sentences of one ask of {@code target} now, asked from every server that may ask it */
    public static @NonNull List<Microcopy> ask(@NonNull CheckTarget target) {
        if (CheckKinds.REPORTS_IN.token().equals(target.kind())) {
            Integer rhythm = target.rhythmMinutes();
            return rhythm == null ? List.of() : List.of(HohenheimMicrocopy.OUTSIDE_CHECK.of("report_in_expected")
                .withArg("grace", ReportsInCheck.grace(rhythm)));
        }
        return words(target, CheckRounds.askNow(target));
    }

    /** @return what the sightings of one ask of {@code target} say, in the order a reader takes them */
    static @NonNull List<Microcopy> words(@NonNull CheckTarget target,
                                          @NonNull List<CheckRule.Sighting> sightings) {
        List<String> answered = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        Long fastest = null;
        CheckAnswer.Failed firstFailure = null;
        CheckUnasked why = null;
        for (CheckRule.Sighting sighting : sightings) {
            Map<String, CheckAnswer> seen = sighting.answers().getOrDefault(target.key(), Map.of());
            CheckAnswer.Answered answer = null;
            CheckAnswer.Failed failure = null;
            for (CheckAnswer one : seen.values()) {
                switch (one) {
                    case CheckAnswer.Answered yes -> answer = answer == null || yes.micros() < answer.micros()
                        ? yes : answer;
                    case CheckAnswer.Failed no -> failure = failure == null ? no : failure;
                    case CheckAnswer.NotAsked not -> why = why == null ? not.why() : why;
                }
            }
            if (answer != null) {
                answered.add(sighting.asker());
                fastest = fastest == null || answer.micros() < fastest ? answer.micros() : fastest;
            } else if (failure != null) {
                failed.add(sighting.asker());
                firstFailure = firstFailure == null ? failure : firstFailure;
            }
        }
        List<Microcopy> words = new ArrayList<>();
        if (!answered.isEmpty()) {
            Duration time = Duration.ofNanos(fastest * 1000);
            words.add(target.word() == null
                ? HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_answers").withArg("askers",
                    SiteOutages.askersOf(answered)).withArg("time", time)
                : HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_answers_word").withArg("askers",
                    SiteOutages.askersOf(answered)).withArg("time", time).withArg("word", target.word()));
        }
        if (firstFailure != null) {
            words.add(HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_failed").withArg("count", failed.size())
                .withArg("askers", SiteOutages.askersOf(failed))
                .withArg("reason", firstFailure.reason().reason(firstFailure.detail(), target.owner())));
        }
        if (words.isEmpty()) {
            words.add(unasked(why));
        }
        return words;
    }

    /** @return why nobody asked it: the reason a server gave, else that no server could */
    private static @NonNull Microcopy unasked(@Nullable CheckUnasked why) {
        return why != null ? why.shortWords() : HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_nobody");
    }
}
