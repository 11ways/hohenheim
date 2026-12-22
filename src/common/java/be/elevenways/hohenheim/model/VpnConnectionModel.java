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

import java.util.List;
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
     * Whether what a network asks of the VPN is written to it, ticked "Reachable over the VPN" or reaching something
     * over it: off, neither writes anything.
     *
     * AIDEV-NOTE: off by default, as SEND_PRIVATE_NAMES: what is made in the VPN for them (a group, a setup key, a
     * network with its routing peer and range, a nameserver group, access to what was chosen) is written only once an
     * operator switched this on.
     */
    public static final BooleanField OPEN_NETWORKS = SCHEMA.addField(BooleanField.builder("open_networks")
        .defaultValue(false)
        .label(HohenheimMicrocopy.VPN.of("vpn_open_networks"))
        .help(HohenheimMicrocopy.VPN.of("vpn_open_networks_help"))
        .build());

    /**
     * The server that routes its local network into the VPN as a NetBird device of its own; null while none does.
     *
     * AIDEV-NOTE: off by default, as the other switches: only while an operator chose a server is the NetBird client
     * installed there and anything written to the VPN for it (VpnLanRoute). One server at most per installation.
     */
    public static final IntegerField LAN_SERVER = SCHEMA.addField(IntegerField.builder().name("lan_server_id")
        .label(HohenheimMicrocopy.VPN.of("vpn_lan_server"))
        .help(HohenheimMicrocopy.VPN.of("vpn_lan_server_help"))
        .build());

    /** The ranges that server routes, comma-separated; null routes its own local network as its routes say. */
    public static final StringField LAN_RANGES = SCHEMA.addField(StringField.builder().name("lan_ranges")
        .label(HohenheimMicrocopy.VPN.of("vpn_lan_ranges"))
        .help(HohenheimMicrocopy.VPN.of("vpn_lan_ranges_help"))
        .build());

    /** The VPN's groups whose devices may reach those ranges, by name, comma-separated; null for none yet. */
    public static final StringField LAN_GROUPS = SCHEMA.addField(StringField.builder().name("lan_groups")
        .label(HohenheimMicrocopy.VPN.of("vpn_lan_groups"))
        .help(HohenheimMicrocopy.VPN.of("vpn_lan_groups_help"))
        .build());

    /**
     * The server whose own side Hohenheim worked on for the route (the client installed or an enrollment tried there),
     * set before that work begins; null once its down succeeded, or while none was touched.
     */
    public static final IntegerField LAN_HOST = SCHEMA.addField(IntegerField.builder().name("lan_host_id").build());

    /** The servers left that still owe their down (the client and forwarding taken off), by id, comma-separated. */
    public static final StringField LAN_LEFT = SCHEMA.addField(StringField.builder().name("lan_left").build());

    /** The id NetBird gave the routing server's device, once it was seen in Hohenheim's group. */
    public static final StringField LAN_PEER = SCHEMA.addField(StringField.builder().name("lan_peer").build());

    /** The ranges the routing server's forwarding is scoped to, comma-separated, as its helper last took them. */
    public static final StringField LAN_SCOPED = SCHEMA.addField(StringField.builder().name("lan_scoped").build());

    /** The id of the group Hohenheim made for the routing server's device. */
    public static final StringField LAN_GROUP = SCHEMA.addField(StringField.builder().name("lan_group").build());

    /** The id of the setup key Hohenheim made for the enrollment under way; null once that enrollment is done. */
    public static final StringField LAN_SETUP_KEY = SCHEMA.addField(StringField.builder().name("lan_setup_key")
        .build());

    /** The id of the VPN network Hohenheim made for the ranges. */
    public static final StringField LAN_NETWORK = SCHEMA.addField(StringField.builder().name("lan_network").build());

    /** The id of that network's router: the group above, masquerading. */
    public static final StringField LAN_ROUTER = SCHEMA.addField(StringField.builder().name("lan_router").build());

    /** The ids of that network's resources, one per range, comma-separated. */
    public static final StringField LAN_RESOURCES = SCHEMA.addField(StringField.builder().name("lan_resources")
        .build());

    /** The ids of the access policies Hohenheim made from the groups to each resource, comma-separated. */
    public static final StringField LAN_POLICIES = SCHEMA.addField(StringField.builder().name("lan_policies")
        .build());

    /** Why the routing server's last round did not finish, as a VpnLanRoute.Trouble token; null when it did. */
    public static final StringField LAN_TROUBLE = SCHEMA.addField(StringField.builder().name("lan_trouble").build());

    /** What that trouble's words name (a group, a server); never text a server or the VPN said, which is logged. */
    public static final StringField LAN_TROUBLE_DETAIL = SCHEMA.addField(StringField.builder()
        .name("lan_trouble_detail").build());

    /** When that trouble was last met. */
    public static final DateTimeField LAN_TROUBLE_AT = SCHEMA.addField(DateTimeField.builder().name("lan_trouble_at")
        .build());

    /** How many rounds in a row met trouble; the next tries after Backoff's wait for that many. */
    public static final IntegerField LAN_FAILURES = SCHEMA.addField(IntegerField.builder().name("lan_failures")
        .build());

    /** Why the last down of a server left did not finish, as a VpnLanRoute.Trouble token; null when it did. */
    public static final StringField LAN_LEFT_TROUBLE = SCHEMA.addField(StringField.builder().name("lan_left_trouble")
        .build());

    /** When that was last met. */
    public static final DateTimeField LAN_LEFT_TROUBLE_AT = SCHEMA.addField(DateTimeField.builder()
        .name("lan_left_trouble_at").build());

    /** The name the VPN gives the routing server's device, read beside its id; an older build's device keeps its own. */
    public static final StringField LAN_PEER_NAME = SCHEMA.addField(StringField.builder().name("lan_peer_name")
        .build());

    /**
     * The name of the network Hohenheim keeps in the VPN for the routed local network: the operator's, or the one the
     * VPN holds once it was changed there by hand (adopted, never written back); null for one made of the server's.
     */
    public static final StringField LAN_NAME = SCHEMA.addField(StringField.builder().name("lan_name")
        .label(HohenheimMicrocopy.VPN.of("vpn_lan_name"))
        .help(HohenheimMicrocopy.VPN.of("vpn_lan_name_help"))
        .build());

    /**
     * Whether the VPN's devices are sent to Hohenheim for the names of the sites served on a local network the VPN
     * reaches (board FO162 screen 4): off, nothing is written to the VPN for them.
     *
     * AIDEV-NOTE: off by default and on every connection stored before it existed, as SEND_PRIVATE_NAMES: the rule it
     * writes changes DNS on every device of the VPN, so it is written only once an operator switched this on.
     */
    public static final BooleanField SEND_SITE_NAMES = SCHEMA.addField(BooleanField.builder("send_site_names")
        .defaultValue(false)
        .label(HohenheimMicrocopy.VPN.of("vpn_send_site_names"))
        .help(HohenheimMicrocopy.VPN.of("vpn_send_site_names_help"))
        .build());

    /** The id NetBird gave the nameserver group Hohenheim made for the sites' names: what finds it, never its name. */
    public static final StringField SITE_NAMESERVER_GROUP = SCHEMA.addField(StringField.builder()
        .name("site_nameserver_group").build());

    /** @return the columns holding an id of what Hohenheim made in the VPN for the routing server */
    public static @NonNull List<StringField> lanMade() {
        return List.of(LAN_GROUP, LAN_SETUP_KEY, LAN_NETWORK, LAN_ROUTER, LAN_RESOURCES, LAN_POLICIES);
    }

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
        .except(ANSWERED_AT, DEVICES, REFUSED_SINCE, UNANSWERED_SINCE, NAMESERVER_GROUP, LAN_HOST, LAN_LEFT, LAN_PEER,
            LAN_SCOPED, LAN_GROUP, LAN_SETUP_KEY, LAN_NETWORK, LAN_ROUTER, LAN_RESOURCES, LAN_POLICIES, LAN_TROUBLE,
            LAN_TROUBLE_DETAIL, LAN_TROUBLE_AT, LAN_FAILURES, LAN_LEFT_TROUBLE, LAN_LEFT_TROUBLE_AT, LAN_PEER_NAME,
            SITE_NAMESERVER_GROUP));
}
