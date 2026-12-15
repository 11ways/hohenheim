package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.constateur.Failure;
import be.elevenways.constateur.Family;
import be.elevenways.constateur.ResultFile;
import be.elevenways.constateur.words.BenchWords;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Hohenheim's own words around the measuring program: what a figure of the Speed tab says first, why a hand-added
 * file is refused, and its own outcomes and reasons. The program's vocabularies are worded by constateur-words
 * ({@link BenchWords}), which every consumer of a result file shares.
 *
 * AIDEV-NOTE: the keys are DERIVED from the members, so a member the program adds has no words until both catalogs
 * carry its key, which SpeedJourneyTest's catalog row fails on ({@link #everyKey} for these, BenchWords.everyKey for
 * the program's words in constateur-words' own catalogs).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedWords {

    /** What a figure's first sentence says (board FO178 screen 1), per family. */
    public enum FigureSentence {
        /** "1.4 times the reference", "Just under the reference". */
        AGAINST_REFERENCE,
        /** "12 cores": the threads it ran on. */
        CORES,
        /** What the number stands for: "What a database feels when it saves". */
        ABOUT
    }

    private SpeedWords() {
    }

    /** @return what a family's figure says first */
    public static @NonNull FigureSentence sentenceOf(@NonNull Family family) {
        return switch (family) {
            case ONE_CORE, MEMORY -> FigureSentence.AGAINST_REFERENCE;
            case ALL_CORES -> FigureSentence.CORES;
            case DISK, SAFE_WRITES -> FigureSentence.ABOUT;
        };
    }

    /** @return why a file is no result this Hohenheim reads: "Not a whole file: it was cut off or is no JSON" */
    public static @NonNull Microcopy unreadable(ResultFile.Unreadable.@NonNull Why why) {
        return HohenheimMicrocopy.SPEED.of("speed_unreadable_" + BenchWords.token(why.key()));
    }

    /** @return why a run ended without numbers: the program's failure, or Hohenheim's own reason for not knowing */
    public static @Nullable Microcopy failureOf(@Nullable String key) {
        if (key == null) {
            return null;
        }
        for (SpeedRuns.OwnReason own : SpeedRuns.OwnReason.values()) {
            if (own.key().equals(key)) {
                return own.words();
            }
        }
        Failure failure = BenchWords.member(Failure.class, key, null);
        return failure == null ? BenchWords.notKnown() : BenchWords.failure(failure);
    }

    /** @return every key of Hohenheim's own Speed words, for the catalog's drift row; the program's have their own */
    public static @NonNull Map<String, Microcopy> everyKey() {
        Map<String, Microcopy> words = new LinkedHashMap<>();
        for (ResultFile.Unreadable.Why member : ResultFile.Unreadable.Why.values()) {
            words.put("Unreadable." + member, unreadable(member));
        }
        for (SpeedOutcome member : SpeedOutcome.values()) words.put("SpeedOutcome." + member, member.words());
        for (SpeedRuns.Skip member : SpeedRuns.Skip.values()) words.put("Skip." + member, member.words());
        for (SpeedRuns.OwnReason member : SpeedRuns.OwnReason.values()) {
            words.put("OwnReason." + member, member.words());
        }
        return words;
    }
}
