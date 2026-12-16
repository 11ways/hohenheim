package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.dns.DynamicDnsWay;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.RegistryMemberField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * A name a server keeps pointing at its own changing public address: how it reports ({@link #WAY}), where, as whom,
 * and what the last report established.
 *
 * AIDEV-NOTE: the token is typed by its operator and sent as the HTTP Basic password, so it is kept as typed and shown
 * on the record: never a Secret, never shown once, never redacted (Jelle, twice). The update address of a way that
 * carries its token in it is shown whole on the record alone; a list, the server's read and an alert show its host and
 * a shortened tail (DynamicDnsWays). The state columns ({@link #STATE})
 * are the client's own writes (DynamicDnsClient): no one's change, kept out of the history, and cleared whenever a
 * setting ({@link #SETTINGS}) changes, so a corrected token or name is reported at once.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class DynamicDnsNameModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("dynamic_dns_name");
    /** The dynamic DNS name model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<DynamicDnsNameModel> REF = ModelRef.of(DynamicDnsNameModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code a dynamic DNS name is named by in an assistant's tools: "DN1". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "DN"));

    /** A linked master keeps a stored record of these rows, the reported state included (docs/cluster.md). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The server whose address the name follows: the machine this Hohenheim runs on. */
    public static final IntegerField SERVER_ID = SCHEMA.addField(IntegerField.builder().name("server_id").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_server"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(HostModel.MODEL_ID))).build());

    /** The name kept current, as the update address knows it ({@code loeckout.be}). */
    public static final StringField HOSTNAME = SCHEMA.addField(StringField.builder().name("hostname").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_hostname"))
        .help(HohenheimMicrocopy.HELP.of("ddns_hostname")).placeholder("home.example.be").build());

    /** Which of the server's addresses the name holds: an IPv4 (A) or an IPv6 (AAAA) one. */
    public static final EnumField RECORD_TYPE = SCHEMA.addField(EnumField.builder("record_type")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_record_type"))
        .help(HohenheimMicrocopy.HELP.of("ddns_record_type"))
        .value(DnsRecordModel.TYPE_A, v -> v.displayName("A").label(HohenheimMicrocopy.DNS_RECORD_TYPE.of("a")))
        .value(DnsRecordModel.TYPE_AAAA, v -> v.displayName("AAAA")
            .label(HohenheimMicrocopy.DNS_RECORD_TYPE.of("aaaa")))
        .defaultValue(DnsRecordModel.TYPE_A)
        .build());
    /** How the name reports: a member of {@link DynamicDnsWay#REGISTRY}, dyndns2 unless another is chosen. */
    public static final EnumField WAY = SCHEMA.addField(RegistryMemberField.builder("way")
        .registry(DynamicDnsWay.REGISTRY)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_way"))
        .help(HohenheimMicrocopy.HELP.of("ddns_way"))
        .defaultValue(DynamicDnsWay.DYNDNS2.toString())
        .build());

    /** Where the server reports, over https: a dyndns2 update address, or a whole update address holding its token. */
    public static final StringField UPDATE_URL = SCHEMA.addField(StringField.builder().name("update_url").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_update_url"))
        .help(HohenheimMicrocopy.HELP.of("ddns_update_url"))
        .placeholder("https://hohenheim.example.be/nic/update").build());

    /** The HTTP Basic username a dyndns2 update address asks; Hohenheim's own ignores it. */
    public static final StringField USERNAME = SCHEMA.addField(StringField.builder().name("username").nullable(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_username"))
        .help(HohenheimMicrocopy.HELP.of("ddns_username")).build());

    /**
     * The dyndns2 update token, sent as the HTTP Basic password.
     *
     * AIDEV-NOTE: required only of a dyndns2 name; a way without one stores the empty token, since the column is NOT
     * NULL since DD1 and its migration was applied open (BaselineReconcile refuses relaxing it).
     */
    public static final StringField TOKEN = SCHEMA.addField(StringField.builder().name("token").defaultValue("")
        .validator(RequiredWhile.chosen(WAY.getName(), DynamicDnsWay.DYNDNS2.toString(),
            DynamicDnsWay.DYNDNS2.toString()))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_token"))
        .help(HohenheimMicrocopy.HELP.of("ddns_token")).build());

    /** The last answer as its way words it ({@code good}, {@code nochg}, afraid.org's line); null before any answer. */
    public static final StringField LAST_ANSWER = SCHEMA.addField(StringField.builder().name("last_answer")
        .nullable(true).visibleIn(EditView.DETAIL).filterable(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_last_answer")).build());

    /** When that answer came. */
    public static final DateTimeField ANSWERED_AT = SCHEMA.addField(DateTimeField.builder().name("answered_at")
        .nullable(true).visibleIn(EditView.DETAIL).filterable(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_answered_at")).build());

    /** The address the update address answered it holds, null when it named none: never assumed. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address").nullable(true)
        .visibleIn(EditView.DETAIL).filterable(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_address")).build());

    /** When an answer last confirmed the name ({@code good} or {@code nochg}). */
    public static final DateTimeField CONFIRMED_AT = SCHEMA.addField(DateTimeField.builder().name("confirmed_at")
        .nullable(true).visibleIn(EditView.DETAIL).filterable(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_confirmed_at")).build());

    /** Since when no report confirmed it; null while the last one did. */
    public static final DateTimeField UNCONFIRMED_SINCE = SCHEMA.addField(DateTimeField.builder()
        .name("unconfirmed_since").nullable(true).visibleIn(EditView.DETAIL).filterable(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_unconfirmed_since")).build());

    /** Why the last report has no answer (not reached, no dyndns2 answer), as the fetch said it; null after one. */
    public static final StringField FAILURE = SCHEMA.addField(StringField.builder().name("failure").nullable(true)
        .visibleIn(EditView.DETAIL).filterable(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_failure")).build());

    /** Reports in a row that confirmed nothing, which the wait before the next one grows by. */
    public static final IntegerField ATTEMPTS = SCHEMA.addField(IntegerField.builder().name("attempts")
        .defaultValue(0).visibleIn(EditView.DETAIL).filterable(false).build());

    /** When the next report is due; null for one due now, or for a name stopped until a setting changes. */
    public static final DateTimeField NEXT_AT = SCHEMA.addField(DateTimeField.builder().name("next_at")
        .nullable(true).visibleIn(EditView.DETAIL).filterable(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ddns_next_at")).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** What an operator sets: a change of any of them starts the name's reporting afresh. */
    public static final List<Field<?, ?>> SETTINGS = List.of(SERVER_ID, HOSTNAME, RECORD_TYPE, WAY, UPDATE_URL,
        USERNAME, TOKEN);

    /** What the reports wrote: the client's own state, never anyone's change. */
    public static final List<Field<?, ?>> STATE = List.of(LAST_ANSWER, ANSWERED_AT, ADDRESS, CONFIRMED_AT,
        UNCONFIRMED_SINCE, FAILURE, ATTEMPTS, NEXT_AT);

    /** A setting's change is filed on its server; the reports are no one's change. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(LAST_ANSWER, ANSWERED_AT, ADDRESS, CONFIRMED_AT, UNCONFIRMED_SINCE, FAILURE, ATTEMPTS, NEXT_AT)
        .filedOn(HostModel.class, row -> row.get(SERVER_ID)));

    static {
        AssistantNoun.declare(MODEL_ID, DynamicDnsNameModel.class, "dynamic_dns_name");
        SCHEMA.setDisplayFields(HOSTNAME);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("dynamic DNS name", "dynamic DNS names", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("dynamische DNS-naam", "dynamische DNS-namen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "DynamicDnsName"; }
    @Override public String getTableName() { return "dynamic_dns_names"; }
    @Override public Schema getSchema() { return SCHEMA; }

    // What the client judges is due: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
