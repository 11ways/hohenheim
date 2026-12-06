package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * The one connection of this installation to its VPN (NetBird; board FO154 frame 6): the management server's address,
 * the access token Hohenheim speaks to its API with, and what the last asking found.
 *
 * AIDEV-NOTE: one row at most, written only by VpnConnections (the Settings tab and vpn_connection_set alike), and
 * only after the VPN at that address answered and accepted that token, so a stored row is always a VPN that once
 * answered. The token is an encrypted secret column, never shown, never sent to a linked master. The answered and
 * refused facts are written by a test and by a change of state a call found, never by every read.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public class VpnConnectionModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("vpn_connection");

    /** The VPN connection model's reference: the noun of the VPN connection operations. */
    public static final ModelRef<VpnConnectionModel> REF = ModelRef.of(VpnConnectionModel.class, MODEL_ID);

    /** The key of the one row. */
    public static final int SINGLETON_ID = 1;

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of the connection, as it keeps a server's Git connections. */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(
        IntegerField.builder().name("id").defaultValue(SINGLETON_ID).build());

    /** The management server's address, as https://host:port; Hohenheim adds the API's own path. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address")
        .label(HohenheimMicrocopy.VPN.of("vpn_address"))
        .help(HohenheimMicrocopy.VPN.of("vpn_address_help"))
        .build());

    /** A personal access token of a NetBird service user; written, never shown, kept encrypted. */
    public static final StringField ACCESS_TOKEN = SCHEMA.addField(StringField.builder().name("access_token")
        .secret().encrypted().filterable(false)
        .label(HohenheimMicrocopy.VPN.of("vpn_token"))
        .help(HohenheimMicrocopy.VPN.of("vpn_token_help"))
        .build());

    /** When the token in force was set. */
    public static final DateTimeField TOKEN_SET_AT = SCHEMA.addField(DateTimeField.builder().name("token_set_at")
        .build());

    /** When the VPN last answered a test with the token accepted. */
    public static final DateTimeField ANSWERED_AT = SCHEMA.addField(DateTimeField.builder().name("answered_at")
        .build());

    /** How many devices the VPN knew when it last answered a test. */
    public static final IntegerField DEVICES = SCHEMA.addField(IntegerField.builder().name("devices").build());

    /** Since when the VPN refuses the token; null while it accepts it. */
    public static final DateTimeField REFUSED_SINCE = SCHEMA.addField(DateTimeField.builder().name("refused_since")
        .build());

    /** Since when the VPN does not answer; null while it answers. */
    public static final DateTimeField UNANSWERED_SINCE = SCHEMA.addField(DateTimeField.builder()
        .name("unanswered_since").build());

    /**
     * The id NetBird gave the nameserver group Hohenheim made for the ending: what finds it again, never its name, so
     * an operator's group of the same name is left alone. Null while it made none.
     */
    public static final StringField NAMESERVER_GROUP = SCHEMA.addField(StringField.builder()
        .name("nameserver_group").build());

    /**
     * Whether the VPN's devices are sent to Hohenheim for the private names: off, nothing is ever written to the VPN.
     *
     * AIDEV-NOTE: off by default and on every connection stored before it existed (the people running a live VPN's
     * rule, 2026-12-06): a plain deploy must never change DNS on devices that people work on.
     */
    public static final BooleanField SEND_PRIVATE_NAMES = SCHEMA.addField(BooleanField.builder("send_private_names")
        .defaultValue(false)
        .label(HohenheimMicrocopy.VPN.of("vpn_send_private_names"))
        .help(HohenheimMicrocopy.VPN.of("vpn_send_private_names_help"))
        .build());

    /**
     * Whether a network ticked "Reachable over the VPN" is opened to it: off, a tick writes nothing to the VPN.
     *
     * AIDEV-NOTE: off by default, as SEND_PRIVATE_NAMES: what a tick makes in the VPN (a setup key, a network with
     * its routing peer and range, a nameserver group) is written only once an operator switched this on.
     */
    public static final BooleanField OPEN_NETWORKS = SCHEMA.addField(BooleanField.builder("open_networks")
        .defaultValue(false)
        .label(HohenheimMicrocopy.VPN.of("vpn_open_networks"))
        .help(HohenheimMicrocopy.VPN.of("vpn_open_networks_help"))
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    static {
        SCHEMA.setDisplayFields(ADDRESS);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("VPN connection", "VPN connections", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("VPN-verbinding", "VPN-verbindingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "VpnConnection"; }
    @Override public String getTableName() { return "vpn_connections"; }
    @Override public Schema getSchema() { return SCHEMA; }

    /** What an exchange observed is no one's change: VpnConnections writes those columns, unrecorded. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(ANSWERED_AT, DEVICES, REFUSED_SINCE, UNANSWERED_SINCE, NAMESERVER_GROUP));
}
