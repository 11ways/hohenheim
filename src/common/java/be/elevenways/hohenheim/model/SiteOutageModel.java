package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * What the outage watch remembers between its sweeps (SiteOutages): one OPEN row per thing it watches and saw
 * answering, and one CLOSED row per outage that was told, kept a year as the history of outages.
 *
 * AIDEV-NOTE: its own table, never columns on the site: a whole-row site save would write stale values back over them
 * (a second alert), and a tenant's site save would be refused for writing columns frozen for tenants. No open row
 * means the thing was never seen answering, which never alerts. An open row holds {@link #OPEN_KEY} (unique, so a
 * second sweeper's first reading inserts nothing twice: "site:12" for the inside reading of a site, "address:" plus
 * the address for an own address asked from outside, "thing:" plus the id for a watched thing); a told outage that
 * ends is CLOSED ({@link #ENDED_AT} set, its open key null) and a fresh open row takes its place. A site's hard
 * delete takes its rows with it (SiteModel's remove cascade); a watched thing's delete takes its own.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SiteOutageModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("site_outage");
    /** The site outage model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SiteOutageModel> REF = ModelRef.of(SiteOutageModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The watched site; null for a watched thing. */
    public static final IntegerField SITE_ID = SCHEMA.addField(IntegerField.builder().name("site_id").build());

    /** The key of the open row, unique among open rows; null once the row is closed. */
    public static final StringField OPEN_KEY = SCHEMA.addField(StringField.builder().name("open_key").build());

    /** The watched thing this row is about, which an assistant lists its outages by (of=W12); null for a site's. */
    public static final UuidField WATCHED_THING_ID = SCHEMA.addField(UuidField.builder("watched_thing_id")
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(WatchedThingModel.MODEL_ID)))
        .build());

    /** The own address asked from outside ("films.example.be", a path after it); null for the inside reading. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address").build());

    /** The one family that fails (CheckFamily token) while only it does; null while every family fails or none. */
    public static final StringField FAMILY = SCHEMA.addField(StringField.builder().name("family").build());

    /** Why it is not answered (CheckFailure token), from its first failing round on; null for the inside reading. */
    public static final StringField REASON = SCHEMA.addField(StringField.builder().name("reason").build());

    /** The addresses the name pointed to, or the status answered, when it was told. */
    public static final StringField DETAIL = SCHEMA.addField(StringField.builder().name("detail").build());

    /** The servers that asked, by name, comma-separated, when it was told. */
    public static final StringField ASKED_BY = SCHEMA.addField(StringField.builder().name("asked_by").build());

    /** When a told outage ended: the row is history from then on. */
    public static final DateTimeField ENDED_AT = SCHEMA.addField(DateTimeField.builder().name("ended_at").build());

    /** When the one reminder of a long outage went out; the second once-only latch. */
    public static final DateTimeField REMINDED_AT = SCHEMA.addField(
        DateTimeField.builder().name("reminded_at").build());

    /** When a report-in thing last reported in. */
    public static final DateTimeField REPORTED_AT = SCHEMA.addField(
        DateTimeField.builder().name("reported_at").build());

    /**
     * When the watch first read the site's app answering.
     *
     * AIDEV-NOTE: inside an alerted outage it moves to the first answer after {@link #DOWN_SINCE}, and back to that
     * value when the next reading is down again: "two sweeps in a row" is an answer at or after it.
     */
    public static final DateTimeField UP_SEEN_AT = SCHEMA.addField(DateTimeField.builder().name("up_seen_at").build());

    /** When the watch first read the app down after it had answered; null while it answers. */
    public static final DateTimeField DOWN_SINCE = SCHEMA.addField(DateTimeField.builder().name("down_since").build());

    /** When the current outage's "stopped answering" alert went out; null while none did, the once-only latch. */
    public static final DateTimeField DOWN_ALERTED_AT = SCHEMA.addField(
        DateTimeField.builder().name("down_alerted_at").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    public static final BelongsTo<SiteModel> SITE = SCHEMA.addRelation(
        BelongsTo.to(SiteModel.class)
            .name("site")
            .localKey(SITE_ID)
            .remoteKey(SiteModel.ID)
            .build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("site outage", "site outages", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("site-onderbreking", "site-onderbrekingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SiteOutage"; }

    @Override
    public String getTableName() { return "site_outages"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** The watch's own bookkeeping, rewritten by its sweeps: never recorded, and never a change of the site. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
