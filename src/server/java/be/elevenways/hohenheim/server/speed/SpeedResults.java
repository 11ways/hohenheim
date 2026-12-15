package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.bench.Disturbance;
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
 * AIDEV-NOTE: a read never parses a result file: each run's row carries its summary (SpeedSummary), and scores are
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

    /** How many parsed summaries and fact sets are kept at most; a stored one never changes once written. */
    private static final int KEPT = 512;

    /** The reference scores are read against: this build's, unless a test hands its stand-in's. */
    public interface Reference {

        ReferenceTable.@NonNull Lookup lookup();
    }

    public static final PlatformSeam<Reference> REFERENCE = PlatformSeam.withDefault(Reference.class,
        ReferenceTable::shipped);

    private static final Map<Integer, SpeedSummary> SUMMARIES = kept();

    private static final Map<Integer, Map<String, Object>> FACTS = kept();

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
                      @Nullable SpeedSummary summary) {

        /** @return this run's family summary, or null when it did not measure it */
        public SpeedSummary.@Nullable FamilySummary measured(@NonNull Family family) {
            SpeedSummary.FamilySummary found = this.summary == null ? null : this.summary.family(family);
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
    public record Shown(@NonNull Run run, SpeedSummary.@NonNull Scored scored) {
    }

    /**
     * A machine's runs.
     *
     * @param runs      its runs of the last six months, newest first
     * @param reference the reference its scores are read against, or why there is none
     */
    public record Speed(@NonNull List<Run> runs, ReferenceTable.@NonNull Lookup reference) {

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

        /** @return the family's numbers in one run */
        public SpeedSummary.@NonNull Scored scored(@NonNull Run run, @NonNull Family family) {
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
                SpeedSummary.Move move = Objects.requireNonNull(run.summary()).moved(family);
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
                    SpeedSummary.Move move = Objects.requireNonNull(run.summary()).moved(family);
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
        return new Speed(runs, REFERENCE.require().lookup());
    }

    /**
     * @return per machine its runs of the last six months, newest first, at most {@link #RUNS} each: one query
     *         whatever the number of machines, limited there to RUNS per machine asked, which never reads a result
     *         file
     *
     * AIDEV-NOTE: the query's limit is RUNS times the machines (a per-machine limit needs a window function the ORM
     * does not offer), so here a machine with more than RUNS runs in reach can take another's place; a reader of one
     * machine, the tab, uses {@link #of(String)}, whose limit is its own.
     */
    public static @NonNull Map<String, Speed> of(@NonNull Collection<String> machines) {
        ReferenceTable.Lookup reference = REFERENCE.require().lookup();
        Map<String, List<Run>> runs = new LinkedHashMap<>();
        for (String machine : machines) {
            runs.put(machine, new ArrayList<>());
        }
        if (!machines.isEmpty()) {
            for (Row row : window(SpeedRunModel.MACHINE.in(List.copyOf(runs.keySet()))).limit(RUNS * runs.size())
                    .all()) {
                List<Run> own = runs.get(String.valueOf((Object) row.get(SpeedRunModel.MACHINE)));
                if (own != null && own.size() < RUNS) {
                    own.add(runOf(row));
                }
            }
        }
        Map<String, Speed> speeds = new LinkedHashMap<>();
        runs.forEach((machine, own) -> speeds.put(machine, new Speed(own, reference)));
        return speeds;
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

    /** @return what the machine said about itself in one run: its result file read, the one read that does */
    public static @NonNull Map<String, Object> factsOf(@NonNull Run run) {
        Map<String, Object> known = FACTS.get(run.id());
        if (known != null) {
            return known;
        }
        Row row = Models.get(SpeedRunModel.class).find().noCache().where(SpeedRunModel.ID.eq(run.id()))
            .only(SpeedRunModel.RESULT).first();
        String stored = row == null ? null : row.get(SpeedRunModel.RESULT);
        if (stored == null) {
            return Map.of();
        }
        try {
            Map<String, Object> facts = Collections.unmodifiableMap(new LinkedHashMap<>(
                ResultFile.fromJson(stored).facts()));
            FACTS.put(run.id(), facts);
            return facts;
        } catch (RuntimeException unreadable) {
            Blast.log("SPEED: the stored result of run", run.id(), "does not read -", unreadable.getMessage());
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
            summaryOf(id, row.get(SpeedRunModel.SUMMARY)));
    }

    private static @Nullable SpeedSummary summaryOf(int id, @Nullable String stored) {
        if (stored == null) {
            return null;
        }
        SpeedSummary known = SUMMARIES.get(id);
        if (known != null) {
            return known;
        }
        try {
            SpeedSummary summary = SpeedSummary.parse(stored);
            if (summary != null) {
                SUMMARIES.put(id, summary);
            }
            return summary;
        } catch (RuntimeException unreadable) {
            // A stored summary this build cannot read: the run keeps its outcome, its numbers stay empty.
            Blast.log("SPEED: the stored summary of run", id, "does not read -", unreadable.getMessage());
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

    private static <V> @NonNull Map<Integer, V> kept() {
        return Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, V> eldest) {
                return this.size() > KEPT;
            }
        });
    }
}
