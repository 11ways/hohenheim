package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.bench.Comparison;
import be.elevenways.zenit.bench.Fact;
import be.elevenways.zenit.bench.ResultFile;
import be.elevenways.zenit.bench.RunResult;
import be.elevenways.zenit.bench.RunSummary;
import be.elevenways.zenit.bench.words.BenchWords;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Computers without Hohenheim, standing beside the servers by a result file an operator added by hand (board FO178
 * screen 2): read by the program's own reader, kept as a run of a computer under the name the operator gave.
 *
 * AIDEV-NOTE: the file holds no name, so the name IS the computer: a file added under a name that holds results is
 * that computer's next run only when the program establishes it comes from the same machine (its identity facts,
 * which every file must hold: a file without them is refused), and is refused in words otherwise; the same machine
 * under another name is another computer, as the operator named it. The same file twice (the same start) is refused,
 * also when both arrive at once: the add holds the computer's lease until its transaction ends. A file dated more
 * than {@link #CLOCK_AHEAD} ahead is refused (its computer's clock is wrong), so it never stays the newest for good.
 * At most {@link #MOST_COMPUTERS} computers are kept, each with its newest {@link #MOST_RUNS} runs (older ones go at
 * the add that passes the number): the side-by-side list reads them all in one query. The file is bounded by
 * {@link ResultFile#MOST_BYTES} on every road. The text is the run's result as a measured run keeps its own
 * (SpeedRunModel.RESULT), its summary compared with that computer's newest earlier file; nothing is kept as a file.
 * Only a server no other manages keeps computers: they are its master's data.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedComputers {

    /** The most a computer's name holds (its column's width). */
    public static final int NAME_LENGTH = 100;

    /** The most computers kept: an operator's own laptops and a few rented machines, with room to spare. */
    public static final int MOST_COMPUTERS = 50;

    /** The most runs kept per computer, the newest: half a year of weekly files. */
    public static final int MOST_RUNS = 26;

    /** How far ahead of this server's clock a file may say it started: a computer's clock that runs a little fast. */
    static final Duration CLOCK_AHEAD = Duration.ofMinutes(10);

    /** The input entries of an added file. */
    public static final String NAME = "name";
    public static final String FILE = "file";

    /** One lease per computer name, held by an add until its transaction ends. */
    private static final LeaseKeys KEYS = LeaseKeys.declare(HohenheimIds.id("speed_computer"),
        "hohenheim_bench_computer_");

    private SpeedComputers() {
    }

    /**
     * Adds a computer's result file under a name, or a computer's next run.
     *
     * @return whether it was that computer's next run (false: a computer new here)
     * @throws Violations on the name or the file, in words: no name, a file too large, one that is no result the
     *                    program reads, one without the facts that say which machine it is, one dated ahead of this
     *                    server's clock, one of another machine than that name's earlier results, one already added,
     *                    or a computer past the number kept
     */
    public static boolean add(@Nullable String name, @NonNull String text, @Nullable String askedBy) {
        String computer = name == null ? "" : name.strip();
        if (computer.isEmpty() || computer.length() > NAME_LENGTH) {
            throw Violations.ofField(NAME, name, HohenheimMicrocopy.SPEED.of("speed_add_name_refused")
                .withArg("most", NAME_LENGTH));
        }
        refuseTooLarge(text.length() > ResultFile.MOST_BYTES ? ResultFile.MOST_BYTES + 1L
            : text.getBytes(StandardCharsets.UTF_8).length);
        RunResult result;
        try {
            result = ResultFile.fromJson(text);
        } catch (ResultFile.Unreadable unreadable) {
            throw Violations.ofField(FILE, null, SpeedWords.unreadable(unreadable.why()));
        }
        List<Fact> missing = new ArrayList<>();
        for (Fact fact : Fact.values()) {
            if (fact.role() == Fact.Role.MACHINE && fact.required() && result.facts().get(fact.key()) == null) {
                missing.add(fact);
            }
        }
        if (!missing.isEmpty()) {
            throw Violations.ofField(FILE, null, HohenheimMicrocopy.SPEED.of("speed_add_no_identity")
                .withArg("facts", missing.stream().map(BenchWords::fact).toList()));
        }
        if (result.startedAt().isAfter(Now.instant().plus(CLOCK_AHEAD))) {
            throw Violations.ofField(FILE, null, HohenheimMicrocopy.SPEED.of("speed_add_ahead")
                .withArg("at", result.startedAt()));
        }
        SpeedRunModel model = Models.get(SpeedRunModel.class);
        if (!Leases.holdUntilTransactionEnds(model.getResolvedDatasource(), KEYS.key(computer),
                Leases.DEFAULT_WAIT_SECONDS)) {
            throw Violations.ofField(FILE, null, HohenheimMicrocopy.SPEED.of("speed_add_busy")
                .withArg("computer", computer));
        }
        Row earlier = model.find().noCache().where(SpeedRunModel.MACHINE.isNull())
            .and(SpeedRunModel.COMPUTER.eq(computer))
            .orderBy(SpeedRunModel.STARTED_AT, SortOrder.DESC).orderBy(SpeedRunModel.ID, SortOrder.DESC)
            .only(SpeedRunModel.ID, SpeedRunModel.STARTED_AT, SpeedRunModel.RESULT).first();
        RunResult before = null;
        if (earlier == null) {
            if (SpeedResults.computerNames().size() >= MOST_COMPUTERS) {
                throw Violations.ofField(NAME, name, HohenheimMicrocopy.SPEED.of("speed_add_too_many")
                    .withArg("most", MOST_COMPUTERS));
            }
        } else {
            if (model.find().noCache().where(SpeedRunModel.MACHINE.isNull()).and(SpeedRunModel.COMPUTER.eq(computer))
                    .and(SpeedRunModel.STARTED_AT.eq(result.startedAt())).count() > 0) {
                throw Violations.ofField(FILE, null, HohenheimMicrocopy.SPEED.of("speed_add_already")
                    .withArg("computer", computer));
            }
            String stored = earlier.get(SpeedRunModel.RESULT);
            try {
                before = stored == null ? null : ResultFile.fromJson(stored);
            } catch (ResultFile.Unreadable unreadable) {
                before = null;
            }
            if (before == null || Comparison.machine(result, before) != Comparison.Identity.SAME) {
                throw Violations.ofField(FILE, null, HohenheimMicrocopy.SPEED.of("speed_add_other_machine")
                    .withArg("computer", computer));
            }
        }
        Row row = model.createEmptyRow();
        row.set(SpeedRunModel.COMPUTER, computer);
        row.set(SpeedRunModel.TRIGGER, SpeedRuns.Trigger.FILE.key());
        row.set(SpeedRunModel.ASKED_BY, askedBy);
        row.set(SpeedRunModel.WITHOUT_DISK, false);
        row.set(SpeedRunModel.STARTED_AT, result.startedAt());
        row.set(SpeedRunModel.ENDED_AT, Now.instant());
        row.set(SpeedRunModel.OUTCOME, SpeedOutcome.of(result.outcome()).key());
        row.set(SpeedRunModel.RESULT, text);
        row.set(SpeedRunModel.SUMMARY, RunSummary.of(result, before == null || earlier == null ? null
            : Long.valueOf(SpeedRuns.idOf(earlier)), before).json());
        model.save(row);
        keepNewest(computer);
        return earlier != null;
    }

    /** @throws Violations when a file of that many bytes is past {@link ResultFile#MOST_BYTES} */
    public static void refuseTooLarge(long bytes) {
        if (bytes > ResultFile.MOST_BYTES) {
            throw Violations.ofField(FILE, null, HohenheimMicrocopy.SPEED.of("speed_add_too_large")
                .withArg("most", (long) ResultFile.MOST_BYTES));
        }
    }

    /** Removes a computer's runs past its newest {@link #MOST_RUNS}: two queries. */
    private static void keepNewest(@NonNull String computer) {
        SpeedRunModel model = Models.get(SpeedRunModel.class);
        Row last = model.find().noCache().where(SpeedRunModel.MACHINE.isNull()).and(SpeedRunModel.COMPUTER.eq(computer))
            .orderBy(SpeedRunModel.STARTED_AT, SortOrder.DESC).orderBy(SpeedRunModel.ID, SortOrder.DESC)
            .only(SpeedRunModel.ID, SpeedRunModel.STARTED_AT).offset(MOST_RUNS - 1).first();
        if (last != null) {
            model.find().where(SpeedRunModel.MACHINE.isNull()).and(SpeedRunModel.COMPUTER.eq(computer))
                .and(SpeedRunModel.STARTED_AT.lt(last.get(SpeedRunModel.STARTED_AT))).delete();
        }
    }

    /**
     * Removes a computer added by hand, every run of it.
     *
     * @return how many runs went; 0 for a name no computer here carries
     */
    public static int remove(@NonNull String name) {
        String computer = name.strip();
        int runs = Math.toIntExact(Models.get(SpeedRunModel.class).find().noCache()
            .where(SpeedRunModel.MACHINE.isNull()).and(SpeedRunModel.COMPUTER.eq(computer)).count());
        if (runs > 0) {
            Models.get(SpeedRunModel.class).find().where(SpeedRunModel.MACHINE.isNull())
                .and(SpeedRunModel.COMPUTER.eq(computer)).delete();
        }
        return runs;
    }
}
