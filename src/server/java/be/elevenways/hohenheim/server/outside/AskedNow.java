package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.tls.CertificateExpiry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What one ask of a target, made now from every server that may ask it, saw: the watch form's "Asked just now" and
 * the answer of watch_set's ask_now, in the same sentence.
 *
 * AIDEV-NOTE: it judges nothing and keeps nothing (CheckRounds.askNow): an asker that answered is named with the
 * fastest time and the certificate it served, an asker that failed with its first reason, and where nobody asked,
 * why. "Asked just now" is spelled once (asked_now_label) and leads what was seen (asked_now); a target no server
 * may ask says why alone. A thing that reports in is never asked: its sentence says what its rhythm expects instead.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AskedNow {

    private AskedNow() {
    }

    /** @return what one ask of {@code target} now, asked from every server that may ask it, saw, in one sentence */
    public static @Nullable Microcopy ask(@NonNull CheckTarget target) {
        if (CheckKinds.REPORTS_IN.token().equals(target.kind())) {
            Integer rhythm = target.rhythmMinutes();
            return rhythm == null ? null : HohenheimMicrocopy.OUTSIDE_CHECK.of("report_in_expected")
                .withArg("grace", ReportsInCheck.grace(rhythm));
        }
        return words(target, CheckRounds.askNow(target));
    }

    /** @return what the sightings of one ask of {@code target} say, in the order a reader takes them */
    static @NonNull Microcopy words(@NonNull CheckTarget target, @NonNull List<CheckRule.Sighting> sightings) {
        List<String> answered = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        CheckAnswer.Answered fastest = null;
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
                fastest = fastest == null || answer.micros() < fastest.micros() ? answer : fastest;
            } else if (failure != null) {
                failed.add(sighting.asker());
                firstFailure = firstFailure == null ? failure : firstFailure;
            }
        }
        List<Microcopy> words = new ArrayList<>();
        if (fastest != null) {
            Duration time = Duration.ofNanos(fastest.micros() * 1000);
            words.add(target.word() == null
                ? HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_answers").withArg("askers",
                    SiteOutages.askersOf(answered)).withArg("time", time)
                : HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_answers_word").withArg("askers",
                    SiteOutages.askersOf(answered)).withArg("time", time).withArg("word", target.word()));
            if (fastest.certificateEnds() != null) {
                words.add(HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_certificate")
                    .withArg("expiry", CertificateExpiry.inSentence(fastest.certificateEnds())));
            }
        }
        if (firstFailure != null) {
            words.add(HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_failed").withArg("count", failed.size())
                .withArg("askers", SiteOutages.askersOf(failed))
                .withArg("reason", firstFailure.reason().reason(firstFailure.detail(), target.owner())));
        }
        if (words.isEmpty() && why != null) {
            return why.shortWords();
        }
        if (words.isEmpty()) {
            words.add(HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_nobody"));
        }
        Microcopy said = words.getFirst();
        for (Microcopy then : words.subList(1, words.size())) {
            said = HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_lines").withArg("first", said).withArg("then", then);
        }
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now")
            .withArg("label", HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_label")).withArg("said", said);
    }
}
