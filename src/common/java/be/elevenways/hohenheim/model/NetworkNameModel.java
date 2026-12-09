package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.RecordRef;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * A name added by hand to a network, answered there with the address it names: kept as typed, a bare label growing
 * into {@code <label>.local.<ending>} on a local network and {@code <label>.<network label>.<ending>} on a network of
 * one's own when it is read, so a changed ending renames it.
 *
 * AIDEV-NOTE: two owners, exactly one of them set: the local network it answers on (LocalNetworks judges its write),
 * or a network of one's own (OwnNetworkNames judges it, a bare label and IPv4 only).
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class NetworkNameModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("network_name");
    /** The network name model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<NetworkNameModel> REF = ModelRef.of(NetworkNameModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code an added name is named by in an assistant's tools: "NN1". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "NN"));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The local network it answers on. */
    public static final IntegerField LOCAL_NETWORK_ID = SCHEMA.addField(IntegerField.builder()
        .name("local_network_id").nullable(true).label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_singular")).build());

    /** The network of one's own it answers on. */
    public static final IntegerField NETWORK_ID = SCHEMA.addField(IntegerField.builder().name("network_id")
        .nullable(true).label(HohenheimMicrocopy.OWN_NETWORK.of("net_singular")).build());

    /** The name as typed: a bare label, or a whole name taken as it is. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name").required()
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_name"))
        .help(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_name_help")).placeholder("nas").build());

    /** The IPv4 or IPv6 address it answers with. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address").required()
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_address"))
        .help(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_address_help")).placeholder("10.47.0.5").build());

    /** The account that added it, by its id; null when no account did. */
    public static final StringField CREATED_BY = SCHEMA.addField(StringField.builder().name("created_by")
        .nullable(true).filterable(false).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** An added name's change is filed on the network it answers on. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(row -> row.get(LOCAL_NETWORK_ID) instanceof Integer local
            ? new RecordRef(LocalNetworkModel.MODEL_ID, String.valueOf(local))
            : row.get(NETWORK_ID) instanceof Integer own ? new RecordRef(NetworkModel.MODEL_ID, String.valueOf(own))
            : null));

    static {
        AssistantNoun.declare(MODEL_ID, NetworkNameModel.class, "local_network_name");
        SCHEMA.setDisplayFields(NAME);
        // AIDEV-NOTE: every save is ONE write transaction, so the one taken-check across every added name
        // (AddedNames.requireFree, under its lease) and the row's write commit together; see AddedNames.
        SCHEMA.saveAtomically();
    }

    /** @return the names added to these local networks, oldest first */
    public @NonNull List<Row> findOfLocalNetworks(@NonNull Collection<Integer> localNetworkIds) {
        if (localNetworkIds.isEmpty()) {
            return List.of();
        }
        return find().noCache().where(LOCAL_NETWORK_ID.in(localNetworkIds)).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return the names added to these networks of one's own, oldest first */
    public @NonNull List<Row> findOfNetworks(@NonNull Collection<Integer> networkIds) {
        if (networkIds.isEmpty()) {
            return List.of();
        }
        return find().noCache().where(NETWORK_ID.in(networkIds)).orderBy(ID, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("added name", "added names", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("toegevoegde naam", "toegevoegde namen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "NetworkName"; }
    @Override public String getTableName() { return "network_names"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
