package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * A network of one's own an operator made on one server: its name, its address block, its bridge and its way out; its
 * members are {@link NetworkMemberModel} rows.
 *
 * AIDEV-NOTE: the block and the bridge are chosen once, when it is made, and never change: every member's address and
 * the bridge both engines share hang on them (OwnNetworks). The VPN tick is stored and does nothing yet; the VPN
 * connection that acts on it is a later wave (DESIGN-own-networks section 3).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class NetworkModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("network");
    /** The network model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<NetworkModel> REF = ModelRef.of(NetworkModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a network is named by in an assistant's tools: "NW3". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "NW"));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The server it was made on; its members are apps of that machine. */
    public static final IntegerField SERVER_ID = SCHEMA.addField(IntegerField.builder().name("server_id").required()
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_server")).build());

    /** What its maker typed, unique per server and never translated. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name").required()
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_name")).build());

    /**
     * The one DNS label its names end in before the installation's ending ({@code lab} of {@code pc.lab.internal}):
     * its name folded when it is made, and never changed after.
     */
    public static final StringField LABEL = SCHEMA.addField(StringField.builder().name("label")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_label")).build());

    /** Its block, {@code 10.10.10.0/24}: the lowest free one when it is made without one, and never changed after. */
    public static final StringField SUBNET = SCHEMA.addField(StringField.builder().name("subnet")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_subnet"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_subnet_help"))
        .visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /** Its way out ({@link NetworkWayOut}). */
    public static final EnumField WAY_OUT = SCHEMA.addField(NetworkWayOut.field());

    /** The member everything leaves through when the way out is through an app; null otherwise. */
    public static final IntegerField GATEWAY_INSTANCE_ID = SCHEMA.addField(IntegerField.builder()
        .name("gateway_instance_id").nullable(true).label(HohenheimMicrocopy.OWN_NETWORK.of("net_gateway")).build());

    /** Whether it is reachable over the VPN: stored, acting from the wave that brings the VPN connection. */
    public static final BooleanField VPN = SCHEMA.addField(BooleanField.builder("vpn").defaultValue(false)
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_switch"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_help"))
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());

    static {
        AssistantNoun.declare(MODEL_ID, NetworkModel.class, "network");
        SCHEMA.setDisplayFields(NAME);
    }

    /** @return the networks made on these servers, oldest first */
    public @NonNull List<Row> findOnServers(@NonNull List<Integer> serverIds) {
        if (serverIds.isEmpty()) {
            return List.of();
        }
        return find().noCache().where(SERVER_ID.in(serverIds)).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return the network named so on that server, null for none */
    public @Nullable Row findNamed(int serverId, @NonNull String name) {
        return find().noCache().where(SERVER_ID.eq(serverId)).and(NAME.eq(name)).first();
    }

    /** @return the way out a stored row declares */
    public static @NonNull NetworkWayOut wayOutOf(@NonNull Row network) {
        return NetworkWayOut.fromToken(network.get(WAY_OUT));
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("network", "networks", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("netwerk", "netwerken", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "Network"; }
    @Override public String getTableName() { return "networks"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // What the appliers compute from: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
