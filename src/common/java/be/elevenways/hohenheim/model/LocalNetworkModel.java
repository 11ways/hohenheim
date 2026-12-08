package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The local network of one server, the one its {@code lan_parent} joins: whether Hohenheim answers names on it, where
 * other names are asked, and the range, address and way out last read from its server.
 *
 * AIDEV-NOTE: never made or removed by hand: one row stands while its server has a {@code lan_parent}
 * (LocalNetworks keeps them), and goes with its server. It is no network of one's own: no bridge, no addresses handed
 * out, no way out enforced, so OwnNetworks never reads it. The read columns are the host's last answer, kept so the
 * page shows while the host is silent; they are no one's change and keep no history.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class LocalNetworkModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("local_network");
    /** The local network model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<LocalNetworkModel> REF = ModelRef.of(LocalNetworkModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code a local network is named by in an assistant's tools: "LN1". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "LN"));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The server whose local network it is, one row per server. */
    public static final IntegerField SERVER_ID = SCHEMA.addField(IntegerField.builder().name("server_id").required()
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_server"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(HostModel.MODEL_ID))).build());

    /** Whether Hohenheim answers names on this network; off on every row until its operator switches it on. */
    public static final BooleanField NAMES_ON = SCHEMA.addField(BooleanField.builder("names_on").defaultValue(false)
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_names_on"))
        .help(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_names_on_help")).build());

    /** The name servers every other name is asked at, in order, as addresses separated by commas. */
    public static final StringField RESOLVERS = SCHEMA.addField(StringField.builder().name("resolvers")
        .nullable(true).label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_resolvers"))
        .help(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_resolvers_help")).placeholder("10.47.0.1, 1.1.1.1").build());

    /** The block the server reaches directly through its {@code lan_parent}, {@code 10.47.0.0/16}, as last read. */
    public static final StringField RANGE = SCHEMA.addField(StringField.builder().name("range_read").nullable(true)
        .visibleIn(EditView.DETAIL).filterable(false).build());

    /** The server's own address on it, as last read. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address_read")
        .nullable(true).visibleIn(EditView.DETAIL).filterable(false).build());

    /** The default gateway the server leaves the network by, as last read; null when it leaves by another device. */
    public static final StringField GATEWAY = SCHEMA.addField(StringField.builder().name("gateway_read")
        .nullable(true).visibleIn(EditView.DETAIL).filterable(false).build());

    /** When the host last answered the read. */
    public static final DateTimeField READ_AT = SCHEMA.addField(DateTimeField.builder().name("read_at")
        .nullable(true).filterable(false).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** A switch or a changed list of name servers is filed on its server; the host's reads are no one's change. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(RANGE, ADDRESS, GATEWAY, READ_AT).filedOn(HostModel.class, row -> row.get(SERVER_ID)));

    static {
        AssistantNoun.declare(MODEL_ID, LocalNetworkModel.class, "local_network");
        SCHEMA.setDisplayFields(SERVER_ID);
    }

    /** @return the local network of that server, null for none */
    public @Nullable Row findOfServer(int serverId) {
        return find().noCache().where(SERVER_ID.eq(serverId)).first();
    }

    /** @return the name servers a row asks, in order; empty for none */
    public static @NonNull List<String> resolversOf(@NonNull Row network) {
        return listOf(network.get(RESOLVERS));
    }

    /** @return the addresses of a comma or space separated list, in order, blanks left out */
    public static @NonNull List<String> listOf(@Nullable String value) {
        List<String> parts = new ArrayList<>();
        if (value != null) {
            for (String part : value.split("[,\\s]+")) {
                if (!part.isBlank()) {
                    parts.add(part.trim());
                }
            }
        }
        return List.copyOf(parts);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("local network", "local networks", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("lokaal netwerk", "lokale netwerken", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "LocalNetwork"; }
    @Override public String getTableName() { return "local_networks"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // What the listener follows: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
