package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * One install, repair or skipped night of a machine's own updates (SystemUpdates).
 *
 * AIDEV-NOTE: written before the machine is asked to start, under the number it starts under, so an answer lost on the
 * way never starts a second one and its outcome is read afterwards, whoever still runs here then.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class SystemUpdateRunModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("system_update_run");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The machine, by its key (ServerMachines). */
    public static final StringField MACHINE = SCHEMA.addField(StringField.builder().name("machine").required().build());

    /** The number the machine knows it by, 32 hexadecimal digits. */
    public static final StringField TOKEN = SCHEMA.addField(StringField.builder().name("token").required().build());

    /** Who set it off: person or nightly (SystemUpdates.Trigger). */
    public static final StringField TRIGGER = SCHEMA.addField(StringField.builder().name("trigger").required().build());

    /** What it is: security, all, package, mend or database (SystemUpdates.Choice). */
    public static final StringField CHOICE = SCHEMA.addField(StringField.builder().name("choice").required().build());

    /** The packages asked for, one per line. */
    public static final TextField PACKAGES = SCHEMA.addField(TextField.builder().name("packages").nullable(true).build());

    /** The person who pressed it, as named then. */
    public static final StringField ASKED_BY = SCHEMA.addField(StringField.builder().name("asked_by").nullable(true).build());

    /** The operation run whose press started it, null for a night and for a press that keeps no run here. */
    public static final LongField OPERATION_RUN = SCHEMA.addField(LongField.builder().name("operation_run_id")
        .nullable(true).build());

    /** When it was asked for. */
    public static final DateTimeField STARTED_AT = SCHEMA.addField(DateTimeField.builder().name("started_at").required().build());

    /** When its end was read, null while it runs or is not known yet. */
    public static final DateTimeField ENDED_AT = SCHEMA.addField(DateTimeField.builder().name("ended_at").nullable(true).build());

    /** What came of it (SystemOutcome). */
    public static final StringField OUTCOME = SCHEMA.addField(StringField.builder().name("outcome").required().build());

    /** What the machine said beside its end, in the helper's words. */
    public static final TextField REASON = SCHEMA.addField(TextField.builder().name("reason").nullable(true).build());

    /** Its story as the machine wrote it, one line per step. */
    public static final TextField STORY = SCHEMA.addField(TextField.builder().name("story").nullable(true).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** What a person does here is the server's operation, recorded there. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("update of the operating system", "updates of the operating system",
            Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("update van het besturingssysteem", "updates van het besturingssysteem",
            Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    /** A page hears its own machine alone (SystemTab). */
    @Override public @NonNull List<Field<?, ?>> getChangeKeyFields() { return List.of(MACHINE); }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "SystemUpdateRun"; }
    @Override public String getTableName() { return "system_update_runs"; }
    @Override public Schema getSchema() { return SCHEMA; }
}
