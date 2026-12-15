package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.bench.RunSummary;
import be.elevenways.zenit.bench.Disturbance;
import be.elevenways.zenit.bench.Fact;
import be.elevenways.zenit.bench.Family;
import be.elevenways.zenit.bench.Json;
import be.elevenways.zenit.bench.ReferenceTable;
import be.elevenways.zenit.bench.ResultFile;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What machines' runs say (board FO178 screen 1): their runs of the last six months with each one's summary, read in
 * ONE query for any number of machines, and per number the newest value the tab shows.
 *
 * AIDEV-NOTE: a read never parses a result file: each run's row carries its summary (RunSummary), and scores are
 * derived from its raw values against the reference this build carries. The whole result file is read only for the
 * machine's facts ({@link #factsOf}). The tab, its chart, its list and the read lines all reach back six months
 * ({@link #WINDOW}), so a number measured only before that reads "not measured in the last six months", which is true
 * for a machine never measured too. A family established disturbed in a run is left out of its line and of the
 * comparison (board decision 4, per family); one "not known" stays in. Localized content: none here, these are
 * measured numbers and facts.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedResults {

    /** How far back the tab, its chart, its list and the read lines reach. */
    public static final Duration WINDOW = Duration.ofDays(183);

    /** How many runs of one machine are read at most. */
    public static final int RUNS = 200;

    /** The longest key another install's run may tell (its start, outcome, trigger, reason). */
    static final int WIRE_WORD = 64;

    /** The longest text another install's run or facts may tell (a name, a folder, a fact's value). */
    static final int WIRE_TEXT = 4096;

    /** The most items a told fact's list or map holds. */
    static final int WIRE_ITEMS = 256;

    /** The largest stored document another install's run may tell (a summary, a refusal, a progress). */
    static final int WIRE_DOCUMENT = 64 * 1024;

    /**
     * How many parsed summaries and fact sets are kept at most, each under its run's id AND start (an id SQLite gives
     * again after the newest row went is never read as the gone run's): a stored one never changes once written.
     */
    private static final int KEPT = 512;

    /** The reference scores are read against: this build's, unless a test hands its stand-in's. */
    public interface Reference {

        ReferenceTable.@NonNull Lookup lookup();
    }

    public static final PlatformSeam<Reference> REFERENCE = PlatformSeam.withDefault(Reference.class,
        ReferenceTable::shipped);

    private static final Map<RunKey, RunSummary> SUMMARIES = kept();

    private static final Map<RunKey, Map<String, Object>> FACTS = kept();

    /** A stored run as the bounded caches know it: its id and its start. */
    private record RunKey(int id, @NonNull Instant startedAt) {
    }

    /**
     * One run as stored.
     *
     * @param id          its id
     * @param machine     the machine it measured
     * @param startedAt   when it started
     * @param outcome     how it ended, as Hohenheim saw it
     * @param trigger     what asked ({@code SpeedRuns.Trigger} key)
     * @param askedBy     who asked, null for the weekly run
     * @param withoutDisk whether the disk part was left out on purpose
     * @param reason      why it ended without numbers or was skipped, or null
     * @param refusal     why the machine was not measured: its kept words, or null
     * @param progress    while it runs: the program's state as its lines said it, or null
     * @param folder      the tested folder as the machine resolved it, or null when it never started
     * @param summary     what it measured, or null when it holds no result
     */
    public record Run(int id, @NonNull String machine, @NonNull Instant startedAt, @NonNull SpeedOutcome outcome,
                      @NonNull String trigger, @Nullable String askedBy, boolean withoutDisk, @Nullable String reason,
                      @Nullable Map<?, ?> refusal, @Nullable Map<?, ?> progress, @Nullable String folder,
                      @Nullable RunSummary summary) {

        /** @return this run's family summary, or null when it did not measure it */
        public RunSummary.@Nullable FamilySummary measured(@NonNull Family family) {
            RunSummary.FamilySummary found = this.summary == null ? null : this.summary.family(family);
            return found != null && found.measured() ? found : null;
        }

        /** @return whether the family is established disturbed in this run: left out of its line */
        public boolean disturbed(@NonNull Family family) {
            return this.measured(family) != null && Objects.requireNonNull(this.summary).state(family)
                == Disturbance.Judgement.State.DISTURBED;
        }
    }

    /**
     * A family's value the tab shows.
     *
     * @param run    the run that measured it
     * @param scored its numbers against the reference
     */
    public record Shown(@NonNull Run run, RunSummary.@NonNull Scored scored) {
    }

    /**
     * A machine's runs.
     *
     * @param runs           its runs of the last six months, newest first
     * @param reference      the reference its scores are read against, or why there is none
     * @param measuredBefore whether it was measured before those six months: "not measured in the last six months",
     *                       never "never measured"
     */
    public record Speed(@NonNull List<Run> runs, ReferenceTable.@NonNull Lookup reference, boolean measuredBefore) {

        public Speed(@NonNull List<Run> runs, ReferenceTable.@NonNull Lookup reference) {
            this(runs, reference, false);
        }

        /**
         * @return why no number is shown, the one word the list and the tab say it with: "Never measured" only when
         *         no run measured it at all, else "Not measured in the last six months"
         */
        public @NonNull Microcopy unmeasured() {
            return HohenheimMicrocopy.SPEED.of(this.measuredBefore ? "speed_unmeasured_window"
                : "speed_unmeasured_never");
        }

        /**
         * @return when a shown value was measured, when that is not its newest measured run's start (an older
         *         value, as the disk numbers after a run without them): the list and the tab both say that date
         */
        public @Nullable Instant ownDate(@NonNull Shown shown) {
            List<Run> measured = this.measured();
            return !measured.isEmpty() && measured.getFirst() != shown.run() ? shown.run().startedAt() : null;
        }

        /** @return the run going now, or null */
        public @Nullable Run running() {
            for (Run run : this.runs) {
                if (run.outcome() == SpeedOutcome.RUNNING) {
                    return run;
                }
            }
            return null;
        }

        /** @return the runs that hold a result, newest first */
        public @NonNull List<Run> measured() {
            List<Run> measured = new ArrayList<>();
            for (Run run : this.runs) {
                if (run.summary() != null) {
                    measured.add(run);
                }
            }
            return measured;
        }

        /**
         * @return the family's newest value that is not established disturbed; when every one is, the newest, which
         *         is then marked; null when none was measured
         */
        public @Nullable Shown shown(@NonNull Family family) {
            Run disturbed = null;
            for (Run run : this.measured()) {
                if (run.measured(family) == null) {
                    continue;
                }
                if (!run.disturbed(family)) {
                    return this.shownOf(run, family);
                }
                if (disturbed == null) {
                    disturbed = run;
                }
            }
            return disturbed == null ? null : this.shownOf(disturbed, family);
        }

        /**
         * @return the family's newest value not established disturbed, null when none in reach: what a machine's row
         *         beside the others shows (a disturbed number says nothing about the machine; "not known" stays in)
         */
        public @Nullable Shown clean(@NonNull Family family) {
            for (Run run : this.measured()) {
                if (run.measured(family) != null && !run.disturbed(family)) {
                    return this.shownOf(run, family);
                }
            }
            return null;
        }

        /** @return the family's numbers in one run */
        public RunSummary.@NonNull Scored scored(@NonNull Run run, @NonNull Family family) {
            return Objects.requireNonNull(run.summary()).scored(family, this.reference);
        }

        private @NonNull Shown shownOf(@NonNull Run run, @NonNull Family family) {
            return new Shown(run, this.scored(run, family));
        }

        /** @return the family's scores in the runs that did not disturb it, oldest first, at most {@code most} */
        public @NonNull List<Double> line(@NonNull Family family, int most) {
            List<Double> line = new ArrayList<>();
            for (Run run : this.measured()) {
                if (run.measured(family) == null || run.disturbed(family)) {
                    continue;
                }
                Double score = this.scored(run, family).score();
                if (score != null) {
                    line.addFirst(score);
                    if (line.size() == most) {
                        break;
                    }
                }
            }
            return line;
        }

        /** @return the newest run in which the family moved by more than its usual variation, or null */
        public @Nullable Run lastMove(@NonNull Family family) {
            for (Run run : this.measured()) {
                RunSummary.Move move = Objects.requireNonNull(run.summary()).moved(family);
                if (move != null && move.moved()) {
                    return run;
                }
            }
            return null;
        }

        /** @return the newest run in which a number moved by more than its usual variation, or null */
        public @Nullable Run lastMoveOfAny() {
            for (Run run : this.measured()) {
                for (Family family : Family.values()) {
                    RunSummary.Move move = Objects.requireNonNull(run.summary()).moved(family);
                    if (move != null && move.moved()) {
                        return run;
                    }
                }
            }
            return null;
        }

        /** @return the run a summary was compared with, when it is within reach */
        public @Nullable Run before(@NonNull Run run) {
            Long before = run.summary() == null ? null : run.summary().before();
            if (before == null) {
                return null;
            }
            for (Run each : this.runs) {
                if (each.id() == before) {
                    return each;
                }
            }
            return null;
        }

        /** @return the newest run that ended, skipped runs and the one going now aside, or null */
        public @Nullable Run lastEnded() {
            for (Run run : this.runs) {
                if (run.outcome() != SpeedOutcome.RUNNING && run.outcome() != SpeedOutcome.SKIPPED) {
                    return run;
                }
            }
            return null;
        }
    }

    private SpeedResults() {
    }

    /**
     * @return the runs of a machine: its own query, limited there to {@link #RUNS}, so another machine's many runs
     *         never take its place
     */
    public static @NonNull Speed of(@NonNull String machine) {
        List<Run> runs = new ArrayList<>();
        for (Row row : window(SpeedRunModel.MACHINE.eq(machine)).limit(RUNS).all()) {
            runs.add(runOf(row));
        }
        return new Speed(runs, REFERENCE.require().lookup(), !measuredBefore(List.of(machine)).isEmpty());
    }

    /**
     * @return per machine its runs of the last six months, newest first, at most {@link #RUNS} each: one query
     *         whatever the number of machines, which never reads a result file
     *
     * AIDEV-NOTE: never one row limit shared by the machines (a machine with many runs would take another's place):
     * the query reads every run of the asked machines in the six-month window, and each machine keeps its own newest
     * RUNS. The ORM offers no per-machine limit (a window function), so the rows read are what six months hold: a
     * weekly run is 26 a machine, and runs asked by hand come one at a time per machine (never two at once).
     */
    public static @NonNull Map<String, Speed> of(@NonNull Collection<String> machines) {
        ReferenceTable.Lookup reference = REFERENCE.require().lookup();
        Map<String, List<Run>> runs = new LinkedHashMap<>();
        for (String machine : machines) {
            runs.put(machine, new ArrayList<>());
        }
        if (!machines.isEmpty()) {
            for (Row row : window(SpeedRunModel.MACHINE.in(List.copyOf(runs.keySet()))).all()) {
                List<Run> own = runs.get(String.valueOf((Object) row.get(SpeedRunModel.MACHINE)));
                if (own != null && own.size() < RUNS) {
                    own.add(runOf(row));
                }
            }
        }
        Map<String, Long> before = measuredBefore(runs.keySet());
        Map<String, Speed> speeds = new LinkedHashMap<>();
        runs.forEach((machine, own) -> speeds.put(machine, new Speed(own, reference, before.containsKey(machine))));
        return speeds;
    }

    /**
     * @return of these machines, those measured before the six months, each with how many such runs: one grouped
     *         query, its rows the machines, whatever their history holds
     */
    private static @NonNull Map<String, Long> measuredBefore(@NonNull Collection<String> machines) {
        return machines.isEmpty() ? Map.of() : Models.get(SpeedRunModel.class).find().noCache()
            .where(SpeedRunModel.STARTED_AT.lt(Now.instant().minus(WINDOW))).and(SpeedRunModel.SUMMARY.isNotNull())
            .countBy(SpeedRunModel.MACHINE, machines);
    }

    /** @return the runs of the last six months the machines' condition picks, newest first, without a result file */
    private static @NonNull QueryBuilder<Row> window(@NonNull Criteria machines) {
        return Models.get(SpeedRunModel.class).find().noCache().where(machines)
            .and(SpeedRunModel.STARTED_AT.gte(Now.instant().minus(WINDOW)))
            .orderBy(SpeedRunModel.STARTED_AT, SortOrder.DESC).orderBy(SpeedRunModel.ID, SortOrder.DESC)
            .only(SpeedRunModel.MACHINE, SpeedRunModel.STARTED_AT, SpeedRunModel.OUTCOME, SpeedRunModel.TRIGGER,
                SpeedRunModel.ASKED_BY, SpeedRunModel.WITHOUT_DISK, SpeedRunModel.REASON, SpeedRunModel.REFUSAL,
                SpeedRunModel.PROGRESS, SpeedRunModel.FOLDER, SpeedRunModel.SUMMARY);
    }

    /** @return the newest run of a machine that measured something, read alone; null when none in reach */
    public static @Nullable Run lastMeasured(@NonNull String machine) {
        Row row = window(SpeedRunModel.MACHINE.eq(machine)).and(SpeedRunModel.SUMMARY.isNotNull()).first();
        return row == null ? null : runOf(row);
    }

    /**
     * @return runs another install answered, read against the reference THIS build carries, newest first, and
     *         whether that install said it measured the machine before them
     */
    public static @NonNull Speed speedOf(@NonNull List<Run> runs, boolean measuredBefore) {
        return new Speed(List.copyOf(runs), REFERENCE.require().lookup(), measuredBefore);
    }

    /**
     * @return a run as plain values, what crosses the link (SpeedHeld, SpeedStates): its stored texts as stored, its
     *         start as an ISO instant
     */
    public static @NonNull Map<String, Object> wireOf(@NonNull Run run) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", run.id());
        wire.put("machine", run.machine());
        wire.put("startedAt", run.startedAt().toString());
        wire.put("outcome", run.outcome().key());
        wire.put("trigger", run.trigger());
        wire.put("askedBy", run.askedBy());
        wire.put("withoutDisk", run.withoutDisk());
        wire.put("reason", run.reason());
        wire.put("refusal", run.refusal() == null ? null : Json.line(run.refusal()));
        wire.put("progress", run.progress() == null ? null : Json.line(run.progress()));
        wire.put("folder", run.folder());
        wire.put("summary", run.summary() == null ? null : run.summary().json());
        return wire;
    }

    /**
     * @return a run another install answered ({@link #wireOf}), its summary parsed apart from this install's own
     *         (its id names another install's row); null for values this build cannot read as a run
     *
     * AIDEV-NOTE: what another install answers or tells is untrusted data: every value is taken by its kind and range
     * where it enters (a whole id, a start no later than a day from now, a known outcome, texts of bounded length,
     * stored documents of bounded size read by the bounded JSON reader); a value that fails is "not known", never an
     * error of the page.
     */
    public static @Nullable Run runOfWire(@NonNull Map<?, ?> wire) {
        if (!(wire.get("id") instanceof Number id) || id.doubleValue() != Math.rint(id.doubleValue())
                || id.doubleValue() < 0 || id.doubleValue() > Integer.MAX_VALUE
                || !(wireText(wire.get("startedAt"), WIRE_WORD) instanceof String started)
                || !(wireText(wire.get("outcome"), WIRE_WORD) instanceof String outcome)) {
            return null;
        }
        Instant startedAt;
        try {
            startedAt = Instant.parse(started);
        } catch (RuntimeException unreadable) {
            return null;
        }
        if (startedAt.isAfter(Now.instant().plus(Duration.ofDays(1)))) {
            return null;
        }
        RunSummary summary = null;
        if (wireText(wire.get("summary"), WIRE_DOCUMENT) instanceof String stored) {
            try {
                summary = RunSummary.parse(stored);
            } catch (RuntimeException unreadable) {
                Blast.log("SPEED: a summary another install answered does not read");
            }
        }
        String trigger = wireText(wire.get("trigger"), WIRE_WORD);
        return new Run(id.intValue(), Objects.requireNonNullElse(wireText(wire.get("machine"), WIRE_TEXT), ""),
            startedAt, SpeedOutcome.ofKey(outcome), trigger == null ? "" : trigger,
            wireText(wire.get("askedBy"), WIRE_TEXT), Boolean.TRUE.equals(wire.get("withoutDisk")),
            wireText(wire.get("reason"), WIRE_WORD), map(wireText(wire.get("refusal"), WIRE_DOCUMENT)),
            wireText(wire.get("progress"), WIRE_DOCUMENT) instanceof String progress
                ? SpeedRuns.Progress.read(progress) : null,
            wireText(wire.get("folder"), WIRE_TEXT), summary);
    }

    /**
     * @return what a machine said about itself as another install told it: each fact this build knows whose value is
     *         of its kind (Fact.Kind), every other one "not known"; an unknown key is left out
     */
    public static @NonNull Map<String, Object> factsOfWire(@Nullable Object wire) {
        Map<String, Object> facts = new LinkedHashMap<>();
        if (!(wire instanceof Map<?, ?> told)) {
            return facts;
        }
        for (Fact fact : Fact.values()) {
            Object value = whole(told.get(fact.key()));
            facts.put(fact.key(), fact.holds(value) && bounded(value) ? value : null);
        }
        return facts;
    }

    // AIDEV-NOTE: the link's JSON reader answers a small whole number as an Integer, while a fact's COUNT kind takes a
    // Long only (as the program's own reader makes it): without this every count a managed server told read "not
    // known" on its master ("cores not known" on Daystrom's row while its own tab said "3 cores").
    /** @return a told whole number as the Long a count holds, any other value as told */
    private static @Nullable Object whole(@Nullable Object value) {
        return value instanceof Integer || value instanceof Short || value instanceof Byte
            ? (Object) ((Number) value).longValue() : value;
    }

    /** @return whether a told fact's texts stay within {@link #WIRE_TEXT} each and {@link #WIRE_ITEMS} items */
    private static boolean bounded(@Nullable Object value) {
        return switch (value) {
            case null -> true;
            case String text -> text.length() <= WIRE_TEXT;
            case List<?> items -> items.size() <= WIRE_ITEMS && items.stream().allMatch(SpeedResults::bounded);
            case Map<?, ?> pairs -> pairs.size() <= WIRE_ITEMS && pairs.keySet().stream().allMatch(SpeedResults::bounded)
                && pairs.values().stream().allMatch(SpeedResults::bounded);
            default -> true;
        };
    }

    /** @return a told text within its bound, null ("not known") for any other value */
    static @Nullable String wireText(@Nullable Object value, int most) {
        return value instanceof String text && text.length() <= most ? text : null;
    }

    /**
     * @return per run, what its machine said about itself: ONE read of the result files not read before, however many
     *         runs are asked
     */
    public static @NonNull Map<Integer, Map<String, Object>> factsOf(@NonNull Collection<Run> runs) {
        Map<Integer, Map<String, Object>> facts = new LinkedHashMap<>();
        Map<Integer, Run> unread = new LinkedHashMap<>();
        for (Run run : runs) {
            Map<String, Object> known = FACTS.get(new RunKey(run.id(), run.startedAt()));
            if (known != null) {
                facts.put(run.id(), known);
            } else {
                unread.put(run.id(), run);
            }
        }
        if (!unread.isEmpty()) {
            for (Row row : Models.get(SpeedRunModel.class).find().noCache()
                    .where(SpeedRunModel.ID.in(List.copyOf(unread.keySet())))
                    .only(SpeedRunModel.ID, SpeedRunModel.RESULT).all()) {
                Run run = unread.get(SpeedRuns.idOf(row));
                if (run != null) {
                    facts.put(run.id(), factsOfStored(run, row.get(SpeedRunModel.RESULT)));
                }
            }
        }
        return facts;
    }

    /**
     * @return the newest runs of every computer added by hand, by its name: ONE query, never limited to six months
     *         (a file says when its computer was measured, which may be long before it was added)
     */
    public static @NonNull Map<String, Speed> computers() {
        return computers(SpeedRunModel.COMPUTER.isNotNull());
    }

    /** @return the newest runs of one computer added by hand, by its name; one query, empty for a name none holds */
    public static @NonNull Map<String, Speed> computer(@NonNull String name) {
        return computers(SpeedRunModel.COMPUTER.eq(name));
    }

    /** @return per computer added by hand, by name, how many runs it keeps: one grouped query, its rows the names */
    public static @NonNull Map<String, Long> computerNames() {
        return Models.get(SpeedRunModel.class).find().noCache().where(SpeedRunModel.MACHINE.isNull())
            .and(SpeedRunModel.COMPUTER.isNotNull()).countBy(SpeedRunModel.COMPUTER);
    }

    private static @NonNull Map<String, Speed> computers(@NonNull Criteria which) {
        Map<String, List<Run>> runs = new LinkedHashMap<>();
        for (Row row : Models.get(SpeedRunModel.class).find().noCache().where(SpeedRunModel.MACHINE.isNull())
                .and(which)
                .orderBy(SpeedRunModel.STARTED_AT, SortOrder.DESC).orderBy(SpeedRunModel.ID, SortOrder.DESC)
                .only(SpeedRunModel.COMPUTER, SpeedRunModel.STARTED_AT, SpeedRunModel.OUTCOME, SpeedRunModel.TRIGGER,
                    SpeedRunModel.ASKED_BY, SpeedRunModel.WITHOUT_DISK, SpeedRunModel.REASON, SpeedRunModel.REFUSAL,
                    SpeedRunModel.PROGRESS, SpeedRunModel.FOLDER, SpeedRunModel.SUMMARY)
                .limit(SpeedComputers.MOST_COMPUTERS * SpeedComputers.MOST_RUNS).all()) {
            List<Run> own = runs.computeIfAbsent(String.valueOf((Object) row.get(SpeedRunModel.COMPUTER)),
                any -> new ArrayList<>());
            if (own.size() < RUNS) {
                own.add(runOf(row));
            }
        }
        ReferenceTable.Lookup reference = REFERENCE.require().lookup();
        Map<String, Speed> speeds = new LinkedHashMap<>();
        // A file says when its computer was measured, so a computer's runs are never cut at six months.
        runs.forEach((name, own) -> speeds.put(name, new Speed(own, reference, false)));
        return speeds;
    }

    /** @return what the machine said about itself in one run: its result file read, the one read that does */
    public static @NonNull Map<String, Object> factsOf(@NonNull Run run) {
        Map<String, Object> known = FACTS.get(new RunKey(run.id(), run.startedAt()));
        if (known != null) {
            return known;
        }
        Row row = Models.get(SpeedRunModel.class).find().noCache().where(SpeedRunModel.ID.eq(run.id()))
            .only(SpeedRunModel.RESULT).first();
        return factsOfStored(run, row == null ? null : row.get(SpeedRunModel.RESULT));
    }

    /** @return the facts of a stored result file, kept once read; empty for none or one that does not read */
    private static @NonNull Map<String, Object> factsOfStored(@NonNull Run run, @Nullable String stored) {
        if (stored == null) {
            return Map.of();
        }
        try {
            Map<String, Object> facts = Collections.unmodifiableMap(new LinkedHashMap<>(
                ResultFile.fromJson(stored).facts()));
            FACTS.put(new RunKey(run.id(), run.startedAt()), facts);
            return facts;
        } catch (RuntimeException unreadable) {
            Blast.log("SPEED: the stored result of run", run.id(), "does not read");
            return Map.of();
        }
    }

    private static @NonNull Run runOf(@NonNull Row row) {
        int id = SpeedRuns.idOf(row);
        return new Run(id, String.valueOf((Object) row.get(SpeedRunModel.MACHINE)),
            Objects.requireNonNull(row.get(SpeedRunModel.STARTED_AT)),
            SpeedOutcome.ofKey(row.get(SpeedRunModel.OUTCOME)), String.valueOf((Object) row.get(SpeedRunModel.TRIGGER)),
            row.get(SpeedRunModel.ASKED_BY), Boolean.TRUE.equals(row.get(SpeedRunModel.WITHOUT_DISK)),
            row.get(SpeedRunModel.REASON), map(row.get(SpeedRunModel.REFUSAL)),
            SpeedRuns.Progress.read(row.get(SpeedRunModel.PROGRESS)), row.get(SpeedRunModel.FOLDER),
            summaryOf(new RunKey(id, Objects.requireNonNull(row.get(SpeedRunModel.STARTED_AT))),
                row.get(SpeedRunModel.SUMMARY)));
    }

    private static @Nullable RunSummary summaryOf(@NonNull RunKey key, @Nullable String stored) {
        if (stored == null) {
            return null;
        }
        RunSummary known = SUMMARIES.get(key);
        if (known != null) {
            return known;
        }
        try {
            RunSummary summary = RunSummary.parse(stored);
            if (summary != null) {
                SUMMARIES.put(key, summary);
            }
            return summary;
        } catch (RuntimeException unreadable) {
            // A stored summary this build cannot read: the run keeps its outcome, its numbers stay empty.
            Blast.log("SPEED: the stored summary of run", key.id(), "does not read");
            return null;
        }
    }

    private static @Nullable Map<?, ?> map(@Nullable String stored) {
        if (stored == null) {
            return null;
        }
        try {
            return Json.parse(stored) instanceof Map<?, ?> kept ? kept : null;
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static <V> @NonNull Map<RunKey, V> kept() {
        return Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<RunKey, V> eldest) {
                return this.size() > KEPT;
            }
        });
    }
}
