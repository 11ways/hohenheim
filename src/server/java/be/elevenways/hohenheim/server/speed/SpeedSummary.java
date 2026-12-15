package be.elevenways.hohenheim.server.speed;

import be.elevenways.zenit.bench.Comparison;
import be.elevenways.zenit.bench.Disturbance;
import be.elevenways.zenit.bench.DriveMark;
import be.elevenways.zenit.bench.Fact;
import be.elevenways.zenit.bench.Family;
import be.elevenways.zenit.bench.Json;
import be.elevenways.zenit.bench.LeftOutReason;
import be.elevenways.zenit.bench.ReferenceTable;
import be.elevenways.zenit.bench.RunResult;
import be.elevenways.zenit.bench.Scoring;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a run's row carries of its result, written once when the run ends: per family its raw values, spread, state and
 * why it was left out, how it moved against the run before as the program's comparison said, and the facts that
 * changed. The tab, the chart, the list and the read lines read this; the whole result file only one run's detail and
 * the machine's facts.
 *
 * AIDEV-NOTE: scores are derived when read ({@link #scored}) from the raw medians and passes and the reference this
 * build carries, through zenit-bench's own family arithmetic (Scoring.of), so a later frozen reference re-reads old
 * runs without parsing a result file. Every key read back is the program's vocabulary; a member this build does not
 * know reads as not known and is logged once. A number the result did not hold stays unknown (null), never zero.
 *
 * @param workloadSet     the workload set measured, or null when not known
 * @param durationSeconds how long the run took, or null when not known
 * @param verdict         the run's verdict (Disturbance.Judgement.State key), or null when not known
 * @param reasons         what disturbed it (Disturbance.Reason keys)
 * @param families        per family key, what it measured
 * @param before          the run it was compared with, or null for none
 * @param moves           per family key, how it moved against that run
 * @param changed         the facts that changed against that run
 * @param notKnown        the facts whose change is not known (Fact keys)
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record SpeedSummary(@Nullable Integer workloadSet, @Nullable Double durationSeconds, @Nullable String verdict,
                           @NonNull List<String> reasons, @NonNull Map<String, FamilySummary> families,
                           @Nullable Long before, @NonNull Map<String, Move> moves, @NonNull List<FactChange> changed,
                           @NonNull List<String> notKnown) {

    /**
     * One family of a run.
     *
     * @param leftOut   why it was not measured (LeftOutReason key), or null when it was
     * @param numbers   the numbers that decided it was left out (the room rule's bytes), possibly empty
     * @param state     its verdict (Disturbance.Judgement.State key), or null when not known
     * @param spread    fastest pass over slowest minus one, raw, or null
     * @param uneven    whether its passes lay too far apart
     * @param threads   the most threads one of its workloads ran on, or null when not known
     * @param marks     what the latencies said about the drive (DriveMark keys)
     * @param workloads its workloads' raw values
     */
    public record FamilySummary(@Nullable String leftOut, @NonNull Map<String, Object> numbers,
                                @Nullable String state, @Nullable Double spread, boolean uneven,
                                @Nullable Integer threads,
                                @NonNull List<String> marks, @NonNull List<Scoring.Raw> workloads) {

        /** @return whether it was measured in this run */
        public boolean measured() {
            return this.leftOut == null;
        }
    }

    /**
     * How a family moved against the run before, as Comparison.of said.
     *
     * @param notCompared why it was not compared (Comparison.NotCompared key), or null when it was
     * @param low         the least it changed by, a fraction
     * @param high        the most it changed by, a fraction
     * @param moved       whether it moved by more than its usual variation
     */
    public record Move(@Nullable String notCompared, @Nullable Double low, @Nullable Double high, boolean moved) {

        /** @return whether it was compared as a range (a side was uneven) */
        public boolean ranged() {
            return this.low != null && this.high != null && !this.low.equals(this.high);
        }
    }

    /**
     * A fact that changed against the run before.
     *
     * @param fact the Fact key
     * @param from its compared value then
     * @param to   its compared value now
     */
    public record FactChange(@NonNull String fact, @NonNull Object from, @NonNull Object to) {
    }

    /**
     * A family's numbers against a reference.
     *
     * @param score   the geometric mean of its workloads' scores, or null without a reference
     * @param slowest the slowest pass's score, or null
     * @param fastest the fastest pass's score, or null
     */
    public record Scored(@Nullable Double score, @Nullable Double slowest, @Nullable Double fastest) {
    }

    /**
     * @param result   the run's result as the program wrote it
     * @param beforeId the run that holds {@code before}
     * @param before   the newest earlier result of the same machine, or null
     * @return the summary of a result, compared with the one before it
     */
    public static @NonNull SpeedSummary of(@NonNull RunResult result, @Nullable Long beforeId,
                                           @Nullable RunResult before) {
        Map<String, FamilySummary> families = new LinkedHashMap<>();
        for (RunResult.FamilyResult family : result.families()) {
            List<Scoring.Raw> raws = new ArrayList<>();
            Integer threads = null;
            for (RunResult.WorkloadResult workload : result.workloads()) {
                if (workload.family() != family.family()) {
                    continue;
                }
                List<Double> passes = new ArrayList<>();
                for (RunResult.PassRecord pass : workload.passes()) {
                    passes.add(pass.value());
                }
                raws.add(new Scoring.Raw(workload.key(), workload.median(), passes));
                threads = threads == null ? Integer.valueOf(workload.threads()) : Math.max(threads, workload.threads());
            }
            List<String> marks = new ArrayList<>();
            for (DriveMark.Observed mark : family.marks()) {
                marks.add(mark.mark().key());
            }
            families.put(family.family().key(), new FamilySummary(
                family.leftOut() == null ? null : family.leftOut().reason().key(),
                family.leftOut() == null ? Map.of() : new LinkedHashMap<>(family.leftOut().numbers()),
                family.state().key(), family.spread(), Boolean.TRUE.equals(family.uneven()), threads, marks, raws));
        }
        List<String> reasons = new ArrayList<>();
        for (Disturbance.Reason reason : result.disturbance().reasons().keySet()) {
            reasons.add(reason.key());
        }
        Map<String, Move> moves = new LinkedHashMap<>();
        List<FactChange> changed = new ArrayList<>();
        List<String> notKnown = new ArrayList<>();
        if (before != null) {
            Comparison comparison = Comparison.of(result, before);
            for (Comparison.FamilyChange change : comparison.families()) {
                moves.put(change.family().key(), new Move(change.notCompared() == null ? null
                    : change.notCompared().key(), change.low(), change.high(), change.moved()));
            }
            for (Comparison.FactChange change : comparison.changedFacts()) {
                changed.add(new FactChange(change.fact().key(), change.from(), change.to()));
            }
            for (Fact fact : comparison.factsNotKnown()) {
                notKnown.add(fact.key());
            }
        }
        return new SpeedSummary(result.workloadSet(), result.durationSeconds(), result.disturbance().state().key(),
            reasons, families, before == null ? null : beforeId, moves, changed, notKnown);
    }

    /** @return this family's numbers against the reference, every one null where it was not measured or not known */
    public @NonNull Scored scored(@NonNull Family family, ReferenceTable.@NonNull Lookup reference) {
        FamilySummary found = this.families.get(family.key());
        ReferenceTable table = this.workloadSet == null ? null : reference.forSet(this.workloadSet).table();
        if (found == null || !found.measured() || table == null || found.workloads().isEmpty()) {
            return new Scored(null, null, null);
        }
        Scoring.Numbers numbers = Scoring.of(found.workloads(), table);
        return new Scored(numbers.score(), numbers.slowest(), numbers.fastest());
    }

    /** @return the family's summary, or null when this run did not plan it */
    public @Nullable FamilySummary family(@NonNull Family family) {
        return this.families.get(family.key());
    }

    /** @return the family's verdict in this run; not known when it was not measured or the key is unknown */
    public Disturbance.Judgement.@NonNull State state(@NonNull Family family) {
        FamilySummary found = this.families.get(family.key());
        if (found == null || !found.measured() || found.state() == null) {
            return Disturbance.Judgement.State.NOT_KNOWN;
        }
        return SpeedWords.member(Disturbance.Judgement.State.class, found.state(),
            Disturbance.Judgement.State.NOT_KNOWN);
    }

    /** @return the run's verdict; not known when the summary holds none or the key is unknown */
    public Disturbance.Judgement.@NonNull State verdictState() {
        return this.verdict == null ? Disturbance.Judgement.State.NOT_KNOWN
            : SpeedWords.member(Disturbance.Judgement.State.class, this.verdict, Disturbance.Judgement.State.NOT_KNOWN);
    }

    /** @return why a family was left out, or null when it was measured or the run did not plan it */
    public @Nullable LeftOutReason leftOut(@NonNull Family family) {
        FamilySummary found = this.families.get(family.key());
        return found == null || found.measured() ? null
            : SpeedWords.member(LeftOutReason.class, found.leftOut(), null);
    }

    /** @return how the family moved against the run before, or null when it was not compared */
    public @Nullable Move moved(@NonNull Family family) {
        Move move = this.moves.get(family.key());
        return move == null || move.notCompared() != null ? null : move;
    }

    /** @return the summary as stored */
    public @NonNull String json() {
        Map<String, Object> kept = new LinkedHashMap<>();
        kept.put("workloadSet", this.workloadSet == null ? null : (long) this.workloadSet);
        kept.put("durationSeconds", this.durationSeconds);
        kept.put("verdict", this.verdict);
        kept.put("reasons", this.reasons);
        Map<String, Object> families = new LinkedHashMap<>();
        this.families.forEach((key, family) -> {
            Map<String, Object> each = new LinkedHashMap<>();
            each.put("leftOut", family.leftOut());
            each.put("numbers", family.numbers());
            each.put("state", family.state());
            each.put("spread", family.spread());
            each.put("uneven", family.uneven());
            each.put("threads", family.threads() == null ? null : (long) family.threads());
            each.put("marks", family.marks());
            List<Object> workloads = new ArrayList<>();
            for (Scoring.Raw raw : family.workloads()) {
                Map<String, Object> workload = new LinkedHashMap<>();
                workload.put("key", raw.key());
                workload.put("median", raw.median());
                workload.put("passes", raw.passes());
                workloads.add(workload);
            }
            each.put("workloads", workloads);
            families.put(key, each);
        });
        kept.put("families", families);
        kept.put("before", this.before);
        Map<String, Object> moves = new LinkedHashMap<>();
        this.moves.forEach((key, move) -> {
            Map<String, Object> each = new LinkedHashMap<>();
            each.put("notCompared", move.notCompared());
            each.put("low", move.low());
            each.put("high", move.high());
            each.put("moved", move.moved());
            moves.put(key, each);
        });
        kept.put("moves", moves);
        List<Object> changed = new ArrayList<>();
        for (FactChange change : this.changed) {
            Map<String, Object> each = new LinkedHashMap<>();
            each.put("fact", change.fact());
            each.put("from", change.from());
            each.put("to", change.to());
            changed.add(each);
        }
        kept.put("changed", changed);
        kept.put("notKnown", this.notKnown);
        return Json.line(kept);
    }

    /**
     * @return the summary a row stores, or null for none
     * @throws IllegalArgumentException when the stored text is not one
     */
    public static @Nullable SpeedSummary parse(@Nullable String stored) {
        if (stored == null) {
            return null;
        }
        Map<?, ?> kept = map(Json.parse(stored));
        Map<String, FamilySummary> families = new LinkedHashMap<>();
        map(kept.get("families")).forEach((key, value) -> {
            Map<?, ?> each = map(value);
            List<Scoring.Raw> raws = new ArrayList<>();
            for (Object workload : list(each.get("workloads"))) {
                Map<?, ?> raw = map(workload);
                List<Double> passes = new ArrayList<>();
                for (Object pass : list(raw.get("passes"))) {
                    passes.add(positive(pass));
                }
                // A pass anything divides by that is not above zero makes the workload's passes not known.
                raws.add(new Scoring.Raw(String.valueOf(raw.get("key")), positive(raw.get("median")),
                    passes.contains(null) ? List.of() : passes));
            }
            Map<String, Object> numbers = new LinkedHashMap<>();
            map(each.get("numbers")).forEach((name, number) -> numbers.put(String.valueOf(name), number));
            families.put(String.valueOf(key), new FamilySummary(text(each.get("leftOut")), numbers,
                text(each.get("state")), number(each.get("spread")),
                Boolean.TRUE.equals(each.get("uneven")), count(each.get("threads")), texts(each.get("marks")), raws));
        });
        Map<String, Move> moves = new LinkedHashMap<>();
        map(kept.get("moves")).forEach((key, value) -> {
            Map<?, ?> each = map(value);
            moves.put(String.valueOf(key), new Move(text(each.get("notCompared")), number(each.get("low")),
                number(each.get("high")), Boolean.TRUE.equals(each.get("moved"))));
        });
        List<FactChange> changed = new ArrayList<>();
        for (Object value : list(kept.get("changed"))) {
            Map<?, ?> each = map(value);
            Object from = each.get("from");
            Object to = each.get("to");
            changed.add(new FactChange(String.valueOf(each.get("fact")), from == null ? "" : from,
                to == null ? "" : to));
        }
        Object before = kept.get("before");
        return new SpeedSummary(count(kept.get("workloadSet")), number(kept.get("durationSeconds")),
            text(kept.get("verdict")), texts(kept.get("reasons")),
            families, before instanceof Number id ? id.longValue() : null, moves, changed,
            texts(kept.get("notKnown")));
    }

    /** @return the facts that changed, those of a key this build does not know left out (and logged once) */
    public @NonNull Map<Fact, FactChange> changedFacts() {
        Map<Fact, FactChange> facts = new EnumMap<>(Fact.class);
        for (FactChange change : this.changed) {
            Fact fact = SpeedWords.member(Fact.class, change.fact(), null);
            if (fact != null) {
                facts.put(fact, change);
            }
        }
        return facts;
    }

    private static @NonNull Map<?, ?> map(@Nullable Object value) {
        return value instanceof Map<?, ?> kept ? kept : Map.of();
    }

    private static @NonNull List<?> list(@Nullable Object value) {
        return value instanceof List<?> kept ? kept : List.of();
    }

    private static @NonNull List<String> texts(@Nullable Object value) {
        List<String> texts = new ArrayList<>();
        for (Object each : list(value)) {
            texts.add(String.valueOf(each));
        }
        return texts;
    }

    private static @Nullable String text(@Nullable Object value) {
        return value instanceof String said ? said : null;
    }

    private static @Nullable Double number(@Nullable Object value) {
        return value instanceof Number said && Double.isFinite(said.doubleValue()) ? said.doubleValue() : null;
    }

    /** @return a number things divide by: above zero, else null ("not known"), as another install may tell any */
    private static @Nullable Double positive(@Nullable Object value) {
        Double number = number(value);
        return number != null && number > 0 ? number : null;
    }

    private static @Nullable Integer count(@Nullable Object value) {
        return value instanceof Number said && said.doubleValue() == Math.rint(said.doubleValue())
            && said.doubleValue() >= 0 && said.doubleValue() <= Integer.MAX_VALUE
            ? Integer.valueOf(said.intValue()) : null;
    }
}
