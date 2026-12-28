package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.spamservice.client.Reputation;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * Immutable category-local weighted reputation calculation shared by enforcement and diagnostics.
 *
 * @param programs what of {@code net} only a program sets off
 */
public record ReputationScore(@NonNull List<CategoryScore> categories,
                              long grossNegative,
                              long appliedPositiveCredit,
                              long net,
                              long programs) {

    public ReputationScore {
        categories = List.copyOf(categories);
    }

    /**
     * One category's normalized inputs and net contribution.
     *
     * @param events   how many negative events were reported
     * @param negative what they weigh together ({@link Reported#weight()})
     */
    public record CategoryScore(@NonNull String category, long events, long negative, long positive,
                                int positiveWeight, long appliedCredit, long net) {
    }

    /**
     * The negative events reported in one category.
     *
     * @param types how many of each event type, empty from a service that does not tell them apart
     */
    public record Reported(long count, @NonNull Map<String, Long> types) {

        public Reported {
            types = Map.copyOf(types);
        }

        /**
         * AIDEV-NOTE: this score bans from the sites, and a server that banned an address from its SSH said nothing of
         * those ({@link BanScope}); {@link ReputationScore#bannedOverSsh} reads that verdict.
         */
        @NonNull Reported withoutSshVerdicts() {
            Long verdicts = this.types.get(BanScope.SSH_ATTACKER_BANNED);
            if (verdicts == null) {
                return this;
            }
            Map<String, Long> others = new LinkedHashMap<>(this.types);
            others.remove(BanScope.SSH_ATTACKER_BANNED);
            return new Reported(Math.max(0, this.count - verdicts), others);
        }

        /** @return what they weigh together: one each, but for the types {@link ThreatScorer#reportedWeightOf} weighs more */
        long weight(int threshold) {
            long weight = this.count;
            for (Map.Entry<String, Long> type : this.types.entrySet()) {
                weight = saturatingAdd(weight, saturatingMultiply(Math.min(type.getValue(), this.count),
                    ThreatScorer.reportedWeightOf(type.getKey(), threshold) - 1));
            }
            return weight;
        }

        /** @return what those weigh together that only a program sets off, 0 where the service tells no types apart */
        long programs(int threshold) {
            long weight = 0;
            for (Map.Entry<String, Long> type : this.types.entrySet()) {
                if (ThreatScorer.onlyAProgram(type.getKey())) {
                    weight = saturatingAdd(weight, saturatingMultiply(Math.min(type.getValue(), this.count),
                        ThreatScorer.reportedWeightOf(type.getKey(), threshold)));
                }
            }
            return weight;
        }
    }

    /** Immutable normalized policy settings captured once for one evaluation. */
    public record Settings(@NonNull Set<String> categories, int threshold,
                           int positiveWeight, boolean enabled) {

        public Settings {
            categories = Collections.unmodifiableSet(new LinkedHashSet<>(categories));
            threshold = Math.max(1, threshold);
            positiveWeight = Math.max(0, positiveWeight);
            enabled = enabled && !categories.isEmpty();
        }

        public static @NonNull Settings of(@Nullable String categories,
                                           @Nullable Integer threshold,
                                           @Nullable Integer positiveWeight,
                                           boolean available) {
            return new Settings(parseCategories(categories),
                threshold != null ? threshold : 25,
                positiveWeight != null ? positiveWeight : 10,
                available);
        }
    }

    public static @NonNull ReputationScore calculate(@NonNull Reputation reputation,
                                                      @NonNull Settings settings) {
        Map<String, Reported> negative = new LinkedHashMap<>();
        reputation.events().forEach((category, events) -> negative.put(category, events == null
            ? new Reported(0, Map.of()) : new Reported(events.count(), events.types()).withoutSshVerdicts()));
        Map<String, Long> positive = new LinkedHashMap<>();
        reputation.positive().forEach((category, events) ->
            positive.put(category, events != null ? events.count() : 0));
        return weigh(negative, positive, settings);
    }

    /** @return whether a server banned the address from its SSH, which refuses it SSH here and nothing else */
    static boolean bannedOverSsh(@NonNull Reputation reputation) {
        return reputation.events().values().stream().anyMatch(events -> events != null
            && events.types().getOrDefault(BanScope.SSH_ATTACKER_BANNED, 0L) > 0);
    }

    public static @NonNull ReputationScore weigh(@NonNull Map<String, Reported> negative,
                                                 @NonNull Map<String, Long> positive,
                                                 @NonNull Settings settings) {
        Map<String, Long> normalizedEvents = normalizeCounts(perCategory(negative, Reported::count));
        Map<String, Long> normalizedNegative = normalizeCounts(perCategory(negative,
            reported -> reported.weight(settings.threshold())));
        Map<String, Long> normalizedPrograms = normalizeCounts(perCategory(negative,
            reported -> reported.programs(settings.threshold())));
        Map<String, Long> normalizedPositive = normalizeCounts(positive);
        List<CategoryScore> categoryScores = new ArrayList<>();
        long grossNegative = 0;
        long appliedPositiveCredit = 0;
        long net = 0;
        long programs = 0;

        for (String category : settings.categories()) {
            long negativeCount = normalizedNegative.getOrDefault(category, 0L);
            long positiveCount = normalizedPositive.getOrDefault(category, 0L);
            long availableCredit = saturatingMultiply(positiveCount, settings.positiveWeight());
            long contribution = availableCredit >= negativeCount ? 0 : negativeCount - availableCredit;
            long appliedCredit = negativeCount - contribution;
            categoryScores.add(new CategoryScore(category, normalizedEvents.getOrDefault(category, 0L),
                negativeCount, positiveCount,
                settings.positiveWeight(), appliedCredit, contribution));
            grossNegative = saturatingAdd(grossNegative, negativeCount);
            appliedPositiveCredit = saturatingAdd(appliedPositiveCredit, appliedCredit);
            net = saturatingAdd(net, contribution);
            programs = saturatingAdd(programs,
                Math.min(contribution, normalizedPrograms.getOrDefault(category, 0L)));
        }

        return new ReputationScore(categoryScores, grossNegative, appliedPositiveCredit, net, programs);
    }

    public boolean reaches(@NonNull Settings settings) {
        return this.net >= settings.threshold();
    }

    /** @return who may be behind it: a program where what only a program does reaches the threshold by itself */
    BanLadder.@NonNull Suspect suspect(@NonNull Settings settings) {
        return this.programs >= settings.threshold() ? BanLadder.Suspect.PROGRAM : BanLadder.Suspect.PERHAPS_A_PERSON;
    }

    public static @NonNull Set<String> parseCategories(@Nullable String setting) {
        Set<String> parsed = new LinkedHashSet<>();
        if (setting != null) {
            for (String part : setting.split(",")) {
                String category = part.trim().toLowerCase(Locale.ROOT);
                if (!category.isEmpty()) {
                    parsed.add(category);
                }
            }
        }
        return parsed;
    }

    private static @NonNull Map<String, Long> perCategory(@NonNull Map<String, Reported> reported,
                                                          @NonNull ToLongFunction<Reported> read) {
        Map<String, Long> counts = new LinkedHashMap<>();
        reported.forEach((category, events) -> counts.put(category, read.applyAsLong(events)));
        return counts;
    }

    private static @NonNull Map<String, Long> normalizeCounts(@NonNull Map<String, Long> counts) {
        Map<String, Long> normalized = new LinkedHashMap<>();
        counts.forEach((rawCategory, rawCount) -> {
            if (rawCategory == null) {
                return;
            }
            String category = rawCategory.trim().toLowerCase(Locale.ROOT);
            if (category.isEmpty()) {
                return;
            }
            long count = rawCount != null ? Math.max(0, rawCount) : 0;
            normalized.merge(category, count, ReputationScore::saturatingAdd);
        });
        return normalized;
    }

    private static long saturatingMultiply(long value, int multiplier) {
        if (value <= 0 || multiplier <= 0) {
            return 0;
        }
        return value > Long.MAX_VALUE / multiplier ? Long.MAX_VALUE : value * multiplier;
    }

    private static long saturatingAdd(long left, long right) {
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }
}
