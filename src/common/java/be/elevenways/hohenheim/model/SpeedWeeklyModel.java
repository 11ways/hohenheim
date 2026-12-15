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
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * A server's weekly measurement, switched on by an operator: the weekday and hour of the office clock it runs at.
 *
 * AIDEV-NOTE: no row is "off", the state of every server after a deploy (board FO178 decision 3); a row exists only
 * while an operator keeps it on. One row per server record, gone with it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class SpeedWeeklyModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("speed_weekly");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField HOST_ID = SCHEMA.addField(IntegerField.builder().name("host_id").required()
        .build());

    /** The weekday, 1 (Monday) to 7 (Sunday), by the office clock. */
    public static final IntegerField WEEKDAY = SCHEMA.addField(IntegerField.builder().name("weekday").required()
        .build());

    /** The hour it starts, 0 to 23, by the office clock. */
    public static final IntegerField HOUR = SCHEMA.addField(IntegerField.builder().name("hour").required().build());

    /** The minute of that hour it starts, 0 to 59. */
    public static final IntegerField MINUTE = SCHEMA.addField(IntegerField.builder().name("minute").defaultValue(0)
        .build());

    /** When it was last set: a time set or changed first runs at its next occurrence after this. */
    public static final DateTimeField SET_AT = SCHEMA.addField(DateTimeField.builder().name("set_at").build());

    /** Who switched it on, as named then. */
    public static final StringField SET_BY = SCHEMA.addField(StringField.builder().name("set_by").nullable(true)
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** Switching it on or off is the server's operation, recorded there. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("weekly measurement", "weekly measurements", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("wekelijkse meting", "wekelijkse metingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "SpeedWeekly"; }
    @Override public String getTableName() { return "speed_weekly"; }
    @Override public Schema getSchema() { return SCHEMA; }
    /**
     * Ten minutes: the minute task's read of these rows only nominates (SpeedWeekly.runDue reads a due one again,
     * uncached), so the idle minute costs one read of them per ten minutes.
     */
    @Override public Long getQueryCacheDuration() { return 600_000L; }
}
