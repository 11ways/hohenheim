package be.elevenways.hohenheim.server.outside;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * THE ONE RULE of a round: what every asking server saw of one target, judged into one verdict.
 *
 * AIDEV-NOTE: the servers that ask a target are those that asked it from outside; its own server's ask of itself
 * counts only where nobody else asked (a single server, a thing only its owner asks) and otherwise only says whether
 * it answers there ("On Gobelijn itself Jellyfin answers"). An answer always counts: it proves the asker saw out. A
 * failure counts only when ANOTHER target the asker asked from outside over the same family answered in that round:
 * a server that got nothing back from anything cannot tell its own blindness from an outage, so an asker with a single
 * target never makes an outage of its own blindness. Every counting asker failing over a family is that family
 * failing; every family the target was asked over failing is nothing answering; askers that disagree over any family
 * make the round UNDECIDED, which ends no run of failures and no run of answers. An asker that asked two targets or
 * more over a family and heard nothing is blind over it ({@link #blind}): itself the finding.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CheckRule {

    /** The family key of a kind asked over none, and of a server's ask of itself. */
    public static final String ANY = "any";

    /** What a round says of a target. */
    public enum State {
        /** Every counting asker got an answer over every family it asked. */
        ANSWERS,
        /** One family got no answer from any counting asker, another answered. */
        FAMILY_FAILS,
        /** No family answered any counting asker. */
        NOTHING_ANSWERS,
        /** The counting askers disagree: the round counts for neither. */
        UNDECIDED,
        /** Nobody could ask it this round: no reading at all. */
        UNASKED;

        /** @return whether visitors on some family get nothing */
        public boolean fails() {
            return this == FAMILY_FAILS || this == NOTHING_ANSWERS;
        }
    }

    /**
     * What one asking server saw in a round.
     *
     * @param asker     its name
     * @param selfAsked the keys of its own addresses it asked at its own listener
     * @param answers   per target key, per family token (or {@link #ANY}), what came back
     */
    public record Sighting(@NonNull String asker, @NonNull Set<String> selfAsked,
                           @NonNull Map<String, Map<String, CheckAnswer>> answers) {
    }

    /**
     * The round's verdict of one target.
     *
     * @param family    the failing family while only it fails, else null
     * @param reason    why it failed, the reason most counting askers gave; null while it answers
     * @param detail    that reason's detail (the addresses a name pointed to, a status)
     * @param askers    the counting askers, by name, in the order they were heard
     * @param fastest   the fastest answer any asker got, null for none
     * @param itself    whether its own server got an answer asking itself
     * @param perAsker  per asker, the status its own round of this target is counted under
     */
    public record Verdict(@NonNull String key, @NonNull State state, @Nullable CheckFamily family,
                          @Nullable CheckFailure reason, @Nullable String detail, @NonNull List<String> askers,
                          CheckAnswer.@Nullable Answered fastest, boolean itself,
                          @NonNull Map<String, Integer> perAsker) {

        /** @return the status the round of the target is counted under, null for a round not counted */
        public @Nullable Integer counted() {
            return switch (this.state) {
                case ANSWERS -> this.fastest == null ? CheckFailure.ANSWERED
                    : CheckFailure.countedAnswer(this.fastest.status());
                case FAMILY_FAILS, NOTHING_ANSWERS -> this.reason == null ? null : this.reason.status(this.family);
                case UNDECIDED -> this.fastest == null ? null : CheckFailure.countedAnswer(this.fastest.status());
                case UNASKED -> null;
            };
        }
    }

    private CheckRule() {
    }

    /**
     * Per asker, per family token, how many targets it asked from outside over the family and how many answered:
     * read once per round, so judging every target costs no second pass over the sightings.
     *
     * @return the tallies, by asker name
     */
    public static @NonNull Map<String, Map<String, int[]>> tallies(@NonNull List<Sighting> sightings) {
        Map<String, Map<String, int[]>> tallies = new HashMap<>();
        for (Sighting sighting : sightings) {
            tallies.put(sighting.asker(), tally(sighting));
        }
        return tallies;
    }

    /**
     * @return per asker, the family tokens it is blind over: it asked at least two targets over the family from
     *         outside and none answered
     */
    public static @NonNull Map<String, Set<String>> blind(@NonNull Map<String, Map<String, int[]>> tallies) {
        Map<String, Set<String>> blind = new HashMap<>();
        tallies.forEach((asker, families) -> families.forEach((family, counts) -> {
            if (counts[0] >= 2 && counts[1] == 0) {
                blind.computeIfAbsent(asker, any -> new LinkedHashSet<>()).add(family);
            }
        }));
        return blind;
    }

    /** @return per family token, how many targets the asker asked from outside over it and how many answered */
    private static @NonNull Map<String, int[]> tally(@NonNull Sighting sighting) {
        Map<String, int[]> asked = new HashMap<>();
        for (Map.Entry<String, Map<String, CheckAnswer>> target : sighting.answers().entrySet()) {
            if (sighting.selfAsked().contains(target.getKey())) {
                continue;
            }
            for (Map.Entry<String, CheckAnswer> family : target.getValue().entrySet()) {
                if (family.getValue() instanceof CheckAnswer.NotAsked) {
                    continue;
                }
                int[] counts = asked.computeIfAbsent(family.getKey(), any -> new int[2]);
                counts[0]++;
                if (family.getValue() instanceof CheckAnswer.Answered) {
                    counts[1]++;
                }
            }
        }
        return asked;
    }

    /**
     * @param tallies the round's {@link #tallies}
     * @return the verdict of one target over every sighting of the round
     */
    public static @NonNull Verdict judge(@NonNull String key, @NonNull List<Sighting> sightings,
                                         @NonNull Map<String, Map<String, int[]>> tallies) {
        List<Sighting> outside = new ArrayList<>();
        List<Sighting> selves = new ArrayList<>();
        for (Sighting sighting : sightings) {
            if (!sighting.answers().containsKey(key)) {
                continue;
            }
            (sighting.selfAsked().contains(key) ? selves : outside).add(sighting);
        }
        boolean itself = false;
        for (Sighting self : selves) {
            itself |= self.answers().get(key).values().stream().anyMatch(CheckAnswer.Answered.class::isInstance);
        }
        boolean fromOutside = !outside.isEmpty();
        List<Sighting> counting = fromOutside ? outside : selves;
        Map<String, Integer> perAsker = new LinkedHashMap<>();
        CheckAnswer.Answered fastest = null;
        Map<String, List<CheckAnswer>> byFamily = new LinkedHashMap<>();
        List<String> askers = new ArrayList<>();
        for (Sighting sighting : sightings) {
            Map<String, CheckAnswer> seen = sighting.answers().get(key);
            if (seen == null) {
                continue;
            }
            Integer own = ownStatus(seen);
            if (own != null) {
                perAsker.put(sighting.asker(), own);
            }
            for (CheckAnswer answer : seen.values()) {
                if (answer instanceof CheckAnswer.Answered answered
                        && (fastest == null || answered.micros() < fastest.micros())) {
                    fastest = answered;
                }
            }
        }
        for (Sighting sighting : counting) {
            Map<String, int[]> tally = tallies.getOrDefault(sighting.asker(), Map.of());
            boolean heard = false;
            for (Map.Entry<String, CheckAnswer> family : sighting.answers().get(key).entrySet()) {
                CheckAnswer answer = family.getValue();
                if (answer instanceof CheckAnswer.NotAsked
                        || (fromOutside && answer instanceof CheckAnswer.Failed && !sawOut(tally, family.getKey()))) {
                    continue;
                }
                byFamily.computeIfAbsent(family.getKey(), any -> new ArrayList<>()).add(answer);
                heard = true;
            }
            if (heard) {
                askers.add(sighting.asker());
            }
        }
        if (byFamily.isEmpty()) {
            return new Verdict(key, State.UNASKED, null, null, null, askers, fastest, itself, perAsker);
        }
        List<String> failing = new ArrayList<>();
        Map<CheckFailure, Integer> reasons = new LinkedHashMap<>();
        Map<CheckFailure, String> details = new HashMap<>();
        boolean disagree = false;
        for (Map.Entry<String, List<CheckAnswer>> family : byFamily.entrySet()) {
            int failed = 0;
            for (CheckAnswer answer : family.getValue()) {
                if (answer instanceof CheckAnswer.Failed failure) {
                    failed++;
                    reasons.merge(failure.reason(), 1, Integer::sum);
                    details.putIfAbsent(failure.reason(), failure.detail());
                }
            }
            if (failed == family.getValue().size()) {
                failing.add(family.getKey());
            } else if (failed > 0) {
                disagree = true;
            }
        }
        if (disagree) {
            return new Verdict(key, State.UNDECIDED, null, null, null, askers, fastest, itself, perAsker);
        }
        if (failing.isEmpty()) {
            return new Verdict(key, State.ANSWERS, null, null, null, askers, fastest, itself, perAsker);
        }
        CheckFailure reason = null;
        for (Map.Entry<CheckFailure, Integer> each : reasons.entrySet()) {
            if (reason == null || each.getValue() > reasons.get(reason)) {
                reason = each.getKey();
            }
        }
        boolean all = failing.size() == byFamily.size();
        CheckFamily family = all || failing.size() != 1 ? null : CheckFamily.forToken(failing.getFirst());
        return new Verdict(key, all ? State.NOTHING_ANSWERS : State.FAMILY_FAILS, family, reason,
            details.get(reason), askers, all ? null : fastest, itself, perAsker);
    }

    /**
     * @param tally the asker's tally of the round
     * @return whether another target than the failing one answered the asker over the family: its failure counts
     */
    private static boolean sawOut(@NonNull Map<String, int[]> tally, @NonNull String family) {
        int[] counts = tally.get(family);
        return counts != null && counts[1] > 0;
    }

    /** @return the status one asker's own round of the target counts under: its worst family; null for no ask */
    private static @Nullable Integer ownStatus(@NonNull Map<String, CheckAnswer> seen) {
        Integer status = null;
        CheckAnswer.Answered fastest = null;
        for (Map.Entry<String, CheckAnswer> family : seen.entrySet()) {
            switch (family.getValue()) {
                case CheckAnswer.Failed failed -> status = failed.reason().status(CheckFamily.forToken(family.getKey()));
                case CheckAnswer.Answered answered -> {
                    if (fastest == null || answered.micros() < fastest.micros()) {
                        fastest = answered;
                    }
                }
                case CheckAnswer.NotAsked notAsked -> {
                }
            }
        }
        return status != null ? status : fastest == null ? null : CheckFailure.countedAnswer(fastest.status());
    }
}
