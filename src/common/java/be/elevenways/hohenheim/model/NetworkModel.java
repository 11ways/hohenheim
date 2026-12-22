package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.edit.InputType;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * A network of one's own an operator made on one server: its name, its address block, its bridge and its way out; its
 * members are {@link NetworkMemberModel} rows.
 *
 * AIDEV-NOTE: the block and the bridge are chosen once, when it is made, and never change: every member's address and
 * the bridge both engines share hang on them (OwnNetworks). The VPN tick acts only while the VPN connection opens
 * networks (VpnWayIns), and so does what it reaches over it; the ids of what that made in the VPN are kept
 * here, written by VpnWayIns and VpnReaches alone.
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
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_server"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(HostModel.MODEL_ID))).build());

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
        .name("gateway_instance_id").nullable(true).label(HohenheimMicrocopy.OWN_NETWORK.of("net_gateway"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
        .build());

    /** Whether it is reachable over the VPN; drawn as the board's checkbox, not a switch. */
    public static final BooleanField VPN = SCHEMA.addField(BooleanField.builder("vpn").defaultValue(false)
        .inputHint(InputType.CHECKBOX)
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_switch"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_help"))
        .build());

    /**
     * The name servers a way out through an app asks every name that is not the network's own, in order, as addresses
     * separated by commas; empty asks {@link #DEFAULT_RESOLVERS}.
     */
    public static final StringField RESOLVERS = SCHEMA.addField(StringField.builder().name("resolvers")
        .nullable(true).label(HohenheimMicrocopy.OWN_NETWORK.of("net_resolvers"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_resolvers_help")).placeholder("1.1.1.1, 9.9.9.9").build());

    /**
     * What a way out through an app asks when its network names none: public resolvers every VPN provider's tunnel
     * reaches, where the server's own resolver (usually the local network's router) is one no tunnel reaches.
     */
    public static final List<String> DEFAULT_RESOLVERS = List.of("1.1.1.1", "9.9.9.9");

    /** The id NetBird gave the group of the network's way in; its setup key puts the way in there. */
    public static final StringField VPN_GROUP = SCHEMA.addField(StringField.builder().name("vpn_group").build());

    /** The id NetBird gave the setup key the way in joins with. */
    public static final StringField VPN_SETUP_KEY = SCHEMA.addField(StringField.builder().name("vpn_setup_key")
        .build());

    /** The id NetBird gave the network that leads to the block. */
    public static final StringField VPN_NETWORK = SCHEMA.addField(StringField.builder().name("vpn_network").build());

    /** The id NetBird gave the block as a resource of that network. */
    public static final StringField VPN_RESOURCE = SCHEMA.addField(StringField.builder().name("vpn_resource")
        .build());

    /** The id NetBird gave the router of that network: the way in's group, masquerading. */
    public static final StringField VPN_ROUTER = SCHEMA.addField(StringField.builder().name("vpn_router").build());

    /** The id NetBird gave the nameserver group sending the network's names to its own address. */
    public static final StringField VPN_NAMESERVER_GROUP = SCHEMA.addField(StringField.builder()
        .name("vpn_nameserver_group").build());

    /**
     * What the network's apps reach over the VPN: the ids NetBird gave the resources a person chose, separated by
     * commas; null for nothing. Independent of {@link #VPN}, which lets the VPN's devices in: one app serves both.
     */
    public static final StringField VPN_REACHES = SCHEMA.addField(StringField.builder().name("vpn_reaches")
        .nullable(true).label(HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_reaches"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_reaches_help")).build());

    /**
     * The chosen resources a route leads to now, each {@code network/resource=range} as the VPN last said it, written
     * by VpnReaches alone; one that is gone, or whose range may not be reached, is not among them.
     */
    public static final StringField VPN_REACH_RANGES = SCHEMA.addField(StringField.builder().name("vpn_reach_ranges")
        .nullable(true).build());

    /** The ids NetBird gave the access policies from the way in's group to those resources, separated by commas. */
    public static final StringField VPN_REACH_POLICIES = SCHEMA.addField(StringField.builder()
        .name("vpn_reach_policies").nullable(true).build());

    /**
     * Whether Hohenheim restarts the way out through an app once it established that nothing leaves through it while
     * it runs (WayOutWatch); on by default, as the coordinator ruled: such an app already passes nothing.
     */
    public static final BooleanField WAY_OUT_RESTARTS = SCHEMA.addField(BooleanField.builder("way_out_restarts")
        .defaultValue(true).inputHint(InputType.CHECKBOX)
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_way_out_restarts"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_way_out_restarts_help"))
        .build());

    /** How many probes in a row got no answer through the way out while its app ran; null for none (WayOutWatch). */
    public static final IntegerField WAY_OUT_UNANSWERED = SCHEMA.addField(IntegerField.builder()
        .name("way_out_unanswered").build());

    /** When the first of those probes was made; null while the way out answers. */
    public static final DateTimeField WAY_OUT_UNANSWERED_SINCE = SCHEMA.addField(DateTimeField.builder()
        .name("way_out_unanswered_since").build());

    /** When Hohenheim last restarted the way out's app because nothing left through it. */
    public static final DateTimeField WAY_OUT_RESTARTED_AT = SCHEMA.addField(DateTimeField.builder()
        .name("way_out_restarted_at").build());

    /** When the owner was told that nothing leaves, once per outage; null while not told. */
    public static final DateTimeField WAY_OUT_TOLD_AT = SCHEMA.addField(DateTimeField.builder()
        .name("way_out_told_at").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** What VpnWayIns keeps of the VPN and what WayOutWatch observes are no one's change: no activity line. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(VPN_GROUP, VPN_SETUP_KEY, VPN_NETWORK, VPN_RESOURCE, VPN_ROUTER, VPN_NAMESERVER_GROUP,
            VPN_REACH_RANGES, VPN_REACH_POLICIES, WAY_OUT_UNANSWERED, WAY_OUT_UNANSWERED_SINCE,
            WAY_OUT_RESTARTED_AT, WAY_OUT_TOLD_AT));

    /**
     * @return the columns holding the one id each of what Hohenheim made in the VPN for a network, in the order they
     *         are made; {@link #VPN_REACH_POLICIES} holds several beside them
     */
    public static @NonNull List<StringField> vpnMade() {
        return List.of(VPN_GROUP, VPN_SETUP_KEY, VPN_NETWORK, VPN_RESOURCE, VPN_ROUTER, VPN_NAMESERVER_GROUP);
    }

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

    /** @return the name servers a way out through an app asks for this network, in order: its own, else the default */
    public static @NonNull List<String> resolversOf(@NonNull Row network) {
        List<String> own = LocalNetworkModel.listOf(network.get(RESOLVERS));
        return own.isEmpty() ? DEFAULT_RESOLVERS : own;
    }

    /**
     * @return what a person chose the network's apps reach over the VPN, in order; empty for nothing: ids as stored, and
     *         in a write not judged yet names too, which hold spaces, so a comma alone parts them
     */
    public static @NonNull List<String> vpnReachesOf(@NonNull Row network) {
        String chosen = network.get(VPN_REACHES);
        return chosen == null ? List.of() : Arrays.stream(chosen.split(",")).map(String::trim)
            .filter(each -> !each.isEmpty()).distinct().toList();
    }

    /**
     * @return the ranges the network's apps reach over the VPN now, each once as {@code address/prefix}: what its way
     *         in carries and its members are given a route to
     */
    public static @NonNull List<String> vpnReachRangesOf(@NonNull Row network) {
        return LocalNetworkModel.listOf(network.get(VPN_REACH_RANGES)).stream()
            .map(each -> each.substring(each.indexOf('=') + 1)).distinct().toList();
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
