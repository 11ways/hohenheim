package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * One measurement of a machine's speed (board FO178): who or what asked, when, how it ended, and the program's result
 * file itself; or a result file an operator added for a computer without Hohenheim.
 *
 * AIDEV-NOTE: a run belongs to a MACHINE (ServerMachines.keyOf), never to one server record, so both records of one
 * machine show the same runs; a hand-added computer's runs carry its name instead. Scores are never stored: they are
 * derived from the summary's raw values and the shipped reference when read (SpeedResults), so a later frozen reference
 * re-reads old runs. The row holds, from before the program starts, what finds and judges the run later without any
 * setting (its machine, tested folder and result path), and its process as soon as the program says it. Who follows
 * a running run is its FOLLOWER token, whose lease (SpeedRuns.RUN_KEYS) says whether that follower still lives. A new
 * table (M027).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class SpeedRunModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("speed_run");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The machine measured (ServerMachines.keyOf); null for a computer added by hand. */
    public static final StringField MACHINE = SCHEMA.addField(StringField.builder().name("machine").nullable(true)
        .build());

    /** The name an operator gave a computer whose result file was added by hand; null for a machine of a server. */
    public static final StringField COMPUTER = SCHEMA.addField(StringField.builder().name("computer").nullable(true)
        .build());

    /** What asked: a {@code SpeedTrigger} key. */
    public static final StringField TRIGGER = SCHEMA.addField(StringField.builder().name("trigger").required()
        .build());

    /** The person who asked, as named when they asked; null for the weekly run. */
    public static final StringField ASKED_BY = SCHEMA.addField(StringField.builder().name("asked_by").nullable(true)
        .build());

    /** Whether the disk part was left out on purpose ("Measure without the disk part"). */
    public static final BooleanField WITHOUT_DISK = SCHEMA.addField(BooleanField.builder("without_disk")
        .defaultValue(false).build());

    /** The server record whose weekly time asked for it; null for any other trigger. */
    public static final IntegerField HOST_ID = SCHEMA.addField(IntegerField.builder().name("host_id").nullable(true)
        .build());

    /**
     * Who follows it: a random token naming the follower's lease (SpeedRuns.RUN_KEYS) and carried in its result path,
     * written before the row; null for a row that never ran (a skip, an added file).
     */
    public static final StringField FOLLOWER = SCHEMA.addField(StringField.builder().name("follower").nullable(true)
        .build());

    public static final DateTimeField STARTED_AT = SCHEMA.addField(DateTimeField.builder().name("started_at")
        .build());

    /** When Hohenheim saw it end; null while it runs, and for a run whose end it never saw. */
    public static final DateTimeField ENDED_AT = SCHEMA.addField(DateTimeField.builder().name("ended_at")
        .nullable(true).build());

    /** How it ended: a {@code SpeedOutcome} key. */
    public static final StringField OUTCOME = SCHEMA.addField(StringField.builder().name("outcome").required()
        .build());

    /** Why: the program's failure key, Hohenheim's own reason for not knowing, or why a weekly run was skipped. */
    public static final StringField REASON = SCHEMA.addField(StringField.builder().name("reason").nullable(true)
        .build());

    /** The tested folder as the machine resolved it, kept before the program starts; null when it never started. */
    public static final StringField FOLDER = SCHEMA.addField(StringField.builder().name("folder").nullable(true)
        .build());

    /**
     * The run's result file on the machine, kept before the program starts: its command line holds this path, which
     * is what proves a process on the machine is this run's (SpeedProgram.ours); null when it never started.
     */
    public static final StringField RESULT_PATH = SCHEMA.addField(StringField.builder().name("result_path")
        .nullable(true).build());

    /** The program's process on its machine, kept the moment the program says it. */
    public static final LongField PID = SCHEMA.addField(LongField.builder().name("pid").nullable(true).build());

    /** While it runs: its families' state as its progress lines said it (SpeedRuns.Progress). */
    public static final TextField PROGRESS = SCHEMA.addField(TextField.builder().name("progress").nullable(true)
        .build());

    /** Why the machine could not run the program: a SPEED key and its arguments; null otherwise. */
    public static final TextField REFUSAL = SCHEMA.addField(TextField.builder().name("refusal").nullable(true)
        .build());

    /** The SHA-256 of the program's download it measured with; null for a file added by hand. */
    public static final StringField ARCHIVE = SCHEMA.addField(StringField.builder().name("archive").nullable(true)
        .build());

    /**
     * What the tab, the chart, the list and the read lines need of the result, written once when the run ends
     * (SpeedSummary); null when it holds no result.
     */
    public static final TextField SUMMARY = SCHEMA.addField(TextField.builder().name("summary").nullable(true)
        .build());

    /** The program's result file itself, read only for one run's detail or the machine's facts; null when none. */
    public static final TextField RESULT = SCHEMA.addField(TextField.builder().name("result").nullable(true).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** A run is the record of an operator's or the weekly run's act, which the server's history already names. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("speed measurement", "speed measurements", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("snelheidsmeting", "snelheidsmetingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "SpeedRun"; }
    @Override public String getTableName() { return "speed_runs"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
