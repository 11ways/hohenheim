package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * The last judged state of each thing a server's alerts watch (its disk's fill, whether it answers, each storage pool
 * and drive), one row per server and subject: what an alert compares with, so a state alerts once when it is entered
 * and once when it clears.
 *
 * AIDEV-NOTE: its own table, never a part of the server's capabilities: a row moves only by a conditional write that
 * still finds the state its writer read (HostAlerts), so of two heartbeats that read the same old state only the one
 * whose write won alerts. A reading that judged nothing (a tool not installed, a drive asleep) moves no row. The
 * server's removal takes its rows with it (HostModel's remove hook).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class HostAlertLatchModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("server_alert_latch");
    /** The latch model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<HostAlertLatchModel> REF = ModelRef.of(HostAlertLatchModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The watched server. */
    public static final IntegerField SERVER_ID = SCHEMA.addField(IntegerField.builder().name("server_id").build());

    /** What is watched on it ("disk", "reach", or a storage device's key); unique per server. */
    public static final StringField SUBJECT = SCHEMA.addField(StringField.builder().name("subject")
        .build());

    /** The token of the state it was last judged in. */
    public static final StringField JUDGED = SCHEMA.addField(StringField.builder().name("judged")
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("alert latch", "alert latches", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("meldingsgrendel", "meldingsgrendels", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "HostAlertLatch"; }

    @Override
    public String getTableName() { return "server_alert_latches"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** The alerts' own bookkeeping, rewritten by heartbeats: never recorded, and never a change of the server. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
