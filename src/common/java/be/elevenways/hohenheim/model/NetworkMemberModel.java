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
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * One app on a network of its own: its fixed address on it, the label of its name there, and ONE fact: whether it
 * takes the network's way out (the network is its only connection) or keeps its own (the network is an extra card).
 *
 * AIDEV-NOTE: the rows are the authority, as instance_links' are: the address is Hohenheim's, so the page shows it
 * before the app runs and it never changes while the row stands. The name is generated from the label, the network's
 * label and the installation's ending, never stored whole, so a changed ending renames every member at once.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class NetworkMemberModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("network_member");
    /** The network member model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<NetworkMemberModel> REF = ModelRef.of(NetworkMemberModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows, beside their network's. */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code an app's place on a network is named by in an assistant's tools: "NA3". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "NA"));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField NETWORK_ID = SCHEMA.addField(IntegerField.builder().name("network_id").required()
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_network")).build());

    public static final IntegerField INSTANCE_ID = SCHEMA.addField(IntegerField.builder().name("instance_id")
        .required().label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance")).build());

    /** Its fixed IPv4 address on the network: the lowest free one when it joins without one, never changed after. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_address"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_address_help"))
        .visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /** The first label of its name ({@code pc-1} of {@code pc-1.lab.internal}): its app's name folded by default. */
    public static final StringField LABEL = SCHEMA.addField(StringField.builder().name("label")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_member_label"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_member_label_help")).build());

    /** Whether it takes the network's way out (its only connection), else it keeps its own. */
    public static final BooleanField TAKES_WAY_OUT = SCHEMA.addField(BooleanField.builder("takes_way_out")
        .defaultValue(false).label(HohenheimMicrocopy.OWN_NETWORK.of("net_takes_way_out"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_takes_way_out_help")).build());

    /**
     * Whether a database's engine on the network is reached over the network's VPN way in too; an app always is.
     *
     * AIDEV-NOTE: off unless its operator says so (DBN1b): a database is reached by the apps on its network alone, so
     * the VPN's devices reach only its apps (OwnNetworkState.forwardRules).
     */
    public static final BooleanField REACHED_OVER_VPN = SCHEMA.addField(BooleanField.builder("reached_over_vpn")
        .defaultValue(false).label(HohenheimMicrocopy.OWN_NETWORK.of("net_reached_over_vpn"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_reached_over_vpn_help")).build());

    /**
     * Whether its operator confirmed that a database server joins with every database on it; a shared engine joins
     * only with it (OwnNetworks), whichever surface adds it.
     */
    public static final BooleanField CONFIRMED_SHARED = SCHEMA.addField(BooleanField.builder("confirmed_shared")
        .defaultValue(false).label(HohenheimMicrocopy.OWN_NETWORK.of("net_confirmed_shared"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_confirmed_shared_help")).build());

    /**
     * Whether Hohenheim names the app's card inside its system container and sets it up there (its address, and the
     * network's names); a membership made before Hohenheim did so holds false, and its card is left as it is until its
     * operator turns this on.
     *
     * AIDEV-NOTE: set by every join (OwnNetworks.beforeMemberWrite); never turned off again, since the guest's own
     * configuration then names a card Hohenheim made (DBN2b).
     */
    public static final BooleanField MANAGES_CARD = SCHEMA.addField(BooleanField.builder("manages_card")
        .defaultValue(false).label(HohenheimMicrocopy.OWN_NETWORK.of("net_manages_card"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_manages_card_help")).build());

    /** The guest's own file Hohenheim changed so it reads the card's settings ({@code /etc/network/interfaces}). */
    public static final StringField GUEST_FILE_CHANGED = SCHEMA.addField(StringField.builder()
        .name("guest_file_changed").filterable(false).build());

    /**
     * The ranges the app was last given a route to on this network, comma-separated, or gets with its next start: what
     * the network reaches over the VPN; null for none, and for an app whose connection the network is (the server's own
     * table routes it). Written by OwnNetworks.routesGiven alone, compared by VpnRoutes.
     */
    public static final StringField VPN_ROUTES = SCHEMA.addField(StringField.builder()
        .name("vpn_routes").filterable(false).build());

    /**
     * Since when the app's card waits for its next start: its running guest had no card of that name to bring up when
     * it joined; null for a card that came up. Its reads say so while it has not started since (OwnNetworks.appLines).
     */
    public static final DateTimeField CARD_WAITS_SINCE = SCHEMA.addField(DateTimeField.builder()
        .name("card_waits_since").nullable(true).filterable(false).build());

    /**
     * Whether the card is set up inside its guest by hand: a virtual machine whose agent did not answer, or a system
     * other than Linux, which Hohenheim cannot set a card up in; its read and its join say what to set (OwnNetworks).
     */
    public static final BooleanField CARD_BY_HAND = SCHEMA.addField(BooleanField.builder("card_by_hand")
        .defaultValue(false).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    public static final BelongsTo<NetworkModel> NETWORK = SCHEMA.addRelation(
        BelongsTo.to(NetworkModel.class).name("network").localKey(NETWORK_ID).remoteKey(NetworkModel.ID).build());

    public static final BelongsTo<InstanceModel> INSTANCE = SCHEMA.addRelation(
        BelongsTo.to(InstanceModel.class).name("instance").localKey(INSTANCE_ID).remoteKey(InstanceModel.ID).build());

    /** A member's change is filed on its app. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(InstanceModel.class, row -> row.get(INSTANCE_ID)));

    static {
        AssistantNoun.declare(MODEL_ID, NetworkMemberModel.class, "network_app");
        SCHEMA.setDisplayFields(LABEL);
    }

    /** @return one network's members, oldest first */
    public @NonNull List<Row> findOf(int networkId) {
        return find().noCache().where(NETWORK_ID.eq(networkId)).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return these networks' members, oldest first */
    public @NonNull List<Row> findOfNetworks(@NonNull Collection<Integer> networkIds) {
        if (networkIds.isEmpty()) {
            return List.of();
        }
        return find().noCache().where(NETWORK_ID.in(networkIds)).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return the memberships of these apps, oldest first */
    public @NonNull List<Row> findOfApps(@NonNull Collection<Integer> instanceIds) {
        if (instanceIds.isEmpty()) {
            return List.of();
        }
        return find().noCache().where(INSTANCE_ID.in(instanceIds)).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return the app's row on that network, null for none */
    public @Nullable Row findPair(int networkId, int instanceId) {
        return find().noCache().where(NETWORK_ID.eq(networkId)).and(INSTANCE_ID.eq(instanceId)).first();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app on a network", "apps on a network", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("app op een netwerk", "apps op een netwerk", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "NetworkMember"; }
    @Override public String getTableName() { return "network_members"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // What the appliers compute from: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
