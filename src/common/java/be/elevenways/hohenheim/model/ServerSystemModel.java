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
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * What a machine last said of its operating system and its packages, one row per machine (ServerMachines.keyOf).
 *
 * AIDEV-NOTE: SAID is the helper's own words (updates-read), taken apart when read (PackageManager), so what a newer
 * build learns to read from them it reads from what is stored already.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class ServerSystemModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("server_system");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The machine, by its key. */
    public static final StringField MACHINE = SCHEMA.addField(StringField.builder().name("machine").required().build());

    /** When it first said it: the first night comes long enough after it for somebody to see what waits. */
    public static final DateTimeField FIRST_READ_AT = SCHEMA.addField(
        DateTimeField.builder().name("first_read_at").nullable(true).build());

    /** When it last said it, null while never. */
    public static final DateTimeField READ_AT = SCHEMA.addField(DateTimeField.builder().name("read_at").nullable(true).build());

    /** When it was last asked, answered or not. */
    public static final DateTimeField TRIED_AT = SCHEMA.addField(DateTimeField.builder().name("tried_at").nullable(true).build());

    /** What it said, whole. */
    public static final TextField SAID = SCHEMA.addField(TextField.builder().name("said").nullable(true).build());

    /** Why the last ask came to nothing, in its own words; null when it answered. */
    public static final TextField TROUBLE = SCHEMA.addField(TextField.builder().name("trouble").nullable(true).build());

    /** The start of the machine it was said in, by the id its kernel made then; null when it did not say it. */
    public static final StringField READ_BOOT = SCHEMA.addField(StringField.builder().name("read_boot").nullable(true).build());

    /** The start the machine was last seen in: another than READ_BOOT, and what it said is of before. */
    public static final StringField SEEN_BOOT = SCHEMA.addField(StringField.builder().name("seen_boot").nullable(true).build());

    /** The start an ordered restart ends, null while none is ordered. */
    public static final StringField RESTART_BOOT = SCHEMA.addField(StringField.builder().name("restart_boot").nullable(true).build());

    /** When it was ordered. */
    public static final DateTimeField RESTART_AT = SCHEMA.addField(DateTimeField.builder().name("restart_at").nullable(true).build());

    /** Its services that run now and that no start brings back (MachineServices.wire); null while it never said it. */
    public static final TextField SERVICES = SCHEMA.addField(TextField.builder().name("services").nullable(true).build());

    /** The units that failed when it last said it, a line each; null while it never did. */
    public static final TextField FAILED = SCHEMA.addField(TextField.builder().name("failed").nullable(true).build());

    /** The start that is of. */
    public static final StringField FAILED_BOOT = SCHEMA.addField(StringField.builder().name("failed_boot").nullable(true).build());

    /** Those of them that did not fail before that start. */
    public static final TextField FAILED_SINCE = SCHEMA.addField(TextField.builder().name("failed_since").nullable(true).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** What a person does here is the server's operation, recorded there. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("operating system", "operating systems", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("besturingssysteem", "besturingssystemen", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    /** A page hears its own machine alone (SystemTab). */
    @Override public @NonNull List<Field<?, ?>> getChangeKeyFields() { return List.of(MACHINE); }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "ServerSystem"; }
    @Override public String getTableName() { return "server_systems"; }
    @Override public Schema getSchema() { return SCHEMA; }
}
