package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * Something a person watches that is no site of this cluster: a web address, a port, a name, a machine that answers
 * a ping, or a job that reports in by itself (CheckKinds names the kinds).
 *
 * AIDEV-NOTE: what is asked of it and what counts as an answer are its own columns, read by its kind; how it is doing
 * is never here but in its outage rows (site_outages, watched_thing_id) and the asks traffic store, so a report or a
 * round never rewrites this shared record. A report-in thing keeps only a keyed digest of its token
 * ({@link #REPORT_DIGEST}); the header value a page behind a log-in is asked with is encrypted and never leaves this
 * server (a master keeps the record without it).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class WatchedThingModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("watched_thing");
    /** The watched thing model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<WatchedThingModel> REF = ModelRef.of(WatchedThingModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows, so it asks them while their server is silent. */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a watched thing is named by in an assistant's tools: "W12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "W"));

    public static final UuidField ID = SCHEMA.addField(UuidField.builder("id").build());

    /** The name the list and the alerts show instead of its address; an identifier, never localized. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.WATCHED_THING.of("thing_name")).help(HohenheimMicrocopy.WATCHED_THING.of("thing_name_help"))
        .build());

    /** Which kind of ask it is: a member of CheckKinds, by its token. */
    public static final StringField KIND = SCHEMA.addField(StringField.builder().name("kind")
        .label(HohenheimMicrocopy.WATCHED_THING.of("thing_what")).help(HohenheimMicrocopy.WATCHED_THING.of("thing_kind_help"))
        .build());

    /** What is asked: a web address for a web check, a host name or address for the others; none for a report. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address")
        .label(HohenheimMicrocopy.WATCHED_THING.of("thing_address"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("thing_address_help")).build());

    /** The TCP port a port check connects to. */
    public static final IntegerField PORT = SCHEMA.addField(IntegerField.builder().name("port")
        .label(HohenheimMicrocopy.WATCHED_THING.of("thing_port"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("thing_port_help")).build());

    /** The only status a web check counts as an answer; none: any status below 500. A code, typed, never stepped. */
    public static final IntegerField EXPECTED_STATUS = SCHEMA.addField(IntegerField.builder().name("expected_status")
        .label(HohenheimMicrocopy.WATCHED_THING.of("expected_status"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("expected_status_help")).withoutSteppers().build());

    /** A word that must be on the page a web check reads; none: any page. */
    public static final StringField WORD = SCHEMA.addField(StringField.builder().name("word")
        .label(HohenheimMicrocopy.WATCHED_THING.of("thing_must_contain")).help(HohenheimMicrocopy.WATCHED_THING.of("thing_word_help"))
        .build());

    /** The method a web check asks with: GET, HEAD or POST; none is GET. */
    public static final StringField METHOD = SCHEMA.addField(StringField.builder().name("method")
        .label(HohenheimMicrocopy.WATCHED_THING.of("thing_method"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("thing_method_help")).build());

    /** The name of the one request header a web check sends, a log-in token's usually. */
    public static final StringField HEADER_NAME = SCHEMA.addField(StringField.builder().name("header_name")
        .label(HohenheimMicrocopy.WATCHED_THING.of("header_name"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("header_name_help")).build());

    /** That header's value, kept as a secret. */
    public static final StringField HEADER_VALUE = SCHEMA.addField(StringField.builder().name("header_value")
        .secret().encrypted().label(HohenheimMicrocopy.WATCHED_THING.of("header_value"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("header_value_help")).build());

    /** The answer time above which an answer counts as slow, in milliseconds; none is 500. */
    public static final IntegerField SLOW_MILLIS = SCHEMA.addField(IntegerField.builder().name("slow_millis")
        .label(HohenheimMicrocopy.WATCHED_THING.of("slow_millis"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("slow_millis_help")).build());

    /** The address a name check expects the name to point to; none: any address. */
    public static final StringField EXPECTED_ADDRESS = SCHEMA.addField(StringField.builder().name("expected_address")
        .label(HohenheimMicrocopy.WATCHED_THING.of("expected_address"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("expected_address_help")).build());

    /** How often a report-in thing reports, in minutes: 5, 15, 60, 1440 or 10080. */
    public static final IntegerField RHYTHM_MINUTES = SCHEMA.addField(IntegerField.builder().name("rhythm_minutes")
        .label(HohenheimMicrocopy.WATCHED_THING.of("thing_reports_in"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("rhythm_minutes_help")).build());

    /** The one server that asks it, by its name as the servers' list says it; none: every server that can. */
    public static final StringField ASKED_FROM = SCHEMA.addField(StringField.builder().name("asked_from")
        .label(HohenheimMicrocopy.WATCHED_THING.of("asked_from"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("asked_from_help")).build());

    /** The keyed digest of a report-in thing's token; looked up by every candidate key's digest. */
    public static final StringField REPORT_DIGEST = SCHEMA.addField(
        StringField.builder().name("report_digest").secret().filterable(false).build());

    /** Whether it is asked at all. */
    public static final BooleanField ENABLED = SCHEMA.addField(BooleanField.builder("enabled").defaultValue(true)
        .label(HohenheimMicrocopy.WATCHED_THING.of("thing_enabled"))
        .help(HohenheimMicrocopy.WATCHED_THING.of("thing_enabled_help")).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** A change of what is asked is recorded; how it answers is not a change of it. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(REPORT_DIGEST));

    static {
        SCHEMA.setDisplayFields(NAME, ADDRESS);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("watched thing", "watched things", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("bewaakt ding", "bewaakte dingen", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public UuidField getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "WatchedThing"; }
    @Override public String getTableName() { return "watched_things"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // A report's token lookup, never served from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
