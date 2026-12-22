package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.hohenheim.network.ServerNetworksView;
import be.elevenways.hohenheim.network.VpnReachChoices;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimRoles.Role;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.vpn.VpnReaches;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.CellMapper;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordLead;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.data.DataItem;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldGroup;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.forms.common.edit.ProviderPick;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A server's networks of one's own (board FO154): the list on its server's overview, a network's one page with its
 * apps, the make and change form, and the writes the {@code network_set} and {@code delete} tools run.
 *
 * AIDEV-NOTE: an operator surface (DESIGN-own-networks section 3: inside a network apps reach each other freely, so
 * only operators make one or add to it): the admin panel alone declares it. Every rule of a network is the model's
 * write hooks (OwnNetworks), so the form, the tool and a member's change answer to one set.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NetworkParts {

    /** The subject of a network's own operations: one network. */
    public static final SubjectType<Row> NETWORK = SubjectType.record(NetworkModel.REF);

    /**
     * What its apps reach over the VPN: chosen from what the VPN holds when the picker opens, by the form and by
     * {@code network_set}, which gives a name, a range or an id (VpnReaches judges either). A network whose NetBird app
     * runs says before the save what a changed list costs.
     */
    private static final ProviderPick REACHES = ProviderPick.of(NetworkModel.VPN_REACHES)
        .provider(new VpnReachChoices())
        .multiple(id -> {
            String named = VpnReaches.namedLast(id);
            return named == null ? null : new DataItem(id, named, null, null, null, null, null, Map.of());
        })
        .help(record -> HohenheimMicrocopy.OWN_NETWORK.of(record instanceof Row network
            && network.get(NetworkModel.ID) != null && VpnWayIns.wayInOf(network.get(NetworkModel.ID)) != null
            ? "net_vpn_reaches_help_running" : "net_vpn_reaches_help"))
        .build();

    /** A network's make and change, through the form made under its server. */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("network", NetworkModel.MODEL_ID, NETWORK,
            NetworkModel.ID, HohenheimSlugs.NETWORKS)
        .parent("server", HohenheimMicrocopy.HELP.of("network_server"), NetworkModel.SERVER_ID, HostModel.MODEL_ID)
        .settings(List.of(NetworkModel.NAME, NetworkModel.WAY_OUT, NetworkModel.RESOLVERS,
            NetworkModel.WAY_OUT_RESTARTS))
        // Said by its direction, as a member's reached_over_vpn is: the column's own name says neither.
        .setting("reachable_over_vpn", NetworkModel.VPN)
        .setting(REACHES, NetworkModel.VPN_REACHES)
        .createOnly(List.of(NetworkModel.SUBNET))
        .link("gateway_app", HohenheimMicrocopy.HELP.of("network_gateway_app"), NetworkModel.GATEWAY_INSTANCE_ID,
            InstanceModel.MODEL_ID, false)
        .build();

    /** A network's removal, refused while it has apps (OwnNetworks). */
    public static final Operation<Row, Void, Integer> DELETE = PanelRecordWrites.deletion("network", NETWORK,
        HohenheimSlugs.NETWORKS);

    private static final String APPS_COLUMN = "apps";
    private static final String WAY_OUT_COLUMN = "way_out_words";
    private static final String VPN_COLUMN = "vpn_words";
    private static final String ADDRESSES_COLUMN = "addresses";

    private NetworkParts() {
    }

    /** @return the name of the server a network is made on, or its create names, "" when there is none */
    static @NonNull String serverNameOf(@Nullable Object record, @Nullable Conduit conduit) {
        Integer serverId = record instanceof Row network ? network.get(NetworkModel.SERVER_ID)
            : CmsSupport.requestedParentId(conduit, HohenheimSlugs.HOSTS);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        return server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME));
    }

    /** @return the way out as three cards naming the server, each saying what it means; no help of its own on screen */
    private static @NonNull Select<String> wayOutCards() {
        return Select.of(NetworkModel.WAY_OUT).options(OptionSource.dynamic(NetworkParts::wayOutChoices))
            .presentation(Select.Presentation.CARDS).clearable(false).help(record -> Microcopy.literal("")).build();
    }

    private static @NonNull List<FieldOption<String>> wayOutChoices(@NonNull EditContext context) {
        String server = serverNameOf(context.record(), context.conduit());
        List<FieldOption<String>> options = new ArrayList<>();
        for (NetworkWayOut way : NetworkWayOut.values()) {
            options.add(FieldOption.of(way.token(), way.labelOn(server)).withDescription(way.descriptionOn(server)));
        }
        return options;
    }

    /** @return what names on the network end in: known once it has a name, else how they are made */
    private static @NonNull Microcopy namesHelp(@Nullable Object record) {
        if (record instanceof Row network && network.get(NetworkModel.LABEL) != null) {
            return HohenheimMicrocopy.OWN_NETWORK.of("net_names_end_in")
                .withArg("domain", OwnNetworks.stateOf(network).domain());
        }
        return HohenheimMicrocopy.OWN_NETWORK.of("net_names_end_in_made").withArg("ending", OwnNetworks.ending());
    }

    /**
     * @return the block a network made on the server the create names would take: what nothing on that machine uses,
     *         empty where the machine cannot be read now (the write judges it again)
     */
    private static @NonNull Map<String, Object> proposedBlock(@Nullable Conduit conduit) {
        Integer serverId = CmsSupport.requestedParentId(conduit, HohenheimSlugs.HOSTS);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        Map<String, Object> values = new HashMap<>();
        if (server != null && HostModel.isIncus(server)) {
            try {
                values.put(NetworkModel.SUBNET.getName(), OwnNetworks.blockFor(server, null));
            } catch (Violations unread) {
                // The machine could not be read: the field stays empty and the write says why in words.
            }
        }
        return values;
    }

    /** What a page of networks shows beside each: how many apps it has, its server's name and its gateway app's. */
    private record Read(@NonNull Map<Integer, Long> counts, @NonNull Map<Integer, String> servers,
                        @NonNull Map<Integer, String> gateways) {

        long appsOf(@NonNull Row network) {
            return this.counts.getOrDefault((Integer) network.get(NetworkModel.ID), 0L);
        }

        @Nullable String gatewayOf(@NonNull Row network) {
            return this.gateways.get((Integer) network.get(NetworkModel.GATEWAY_INSTANCE_ID));
        }

        @NonNull Microcopy wayOutOf(@NonNull Row network) {
            return OwnNetworks.wayOutWords(NetworkModel.wayOutOf(network),
                this.servers.getOrDefault((Integer) network.get(NetworkModel.SERVER_ID), ""), this.gatewayOf(network));
        }
    }

    /** @return the apps, servers and gateway apps of a page of networks, read in three queries whatever its size */
    private static @NonNull Read read(@NonNull List<Row> networks) {
        List<Integer> ids = new ArrayList<>();
        Set<Integer> serverIds = new HashSet<>();
        Set<Integer> gatewayIds = new HashSet<>();
        for (Row network : networks) {
            ids.add(network.get(NetworkModel.ID));
            serverIds.add(network.get(NetworkModel.SERVER_ID));
            Integer gateway = network.get(NetworkModel.GATEWAY_INSTANCE_ID);
            if (gateway != null) {
                gatewayIds.add(gateway);
            }
        }
        Map<Integer, Long> counts = ids.isEmpty() ? Map.of()
            : Models.get(NetworkMemberModel.class).find().countBy(NetworkMemberModel.NETWORK_ID, ids);
        Map<Integer, String> servers = new HashMap<>();
        if (!serverIds.isEmpty()) {
            for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(serverIds)).all()) {
                servers.put(server.get(HostModel.ID), String.valueOf((Object) server.get(HostModel.NAME)));
            }
        }
        Map<Integer, String> gateways = new HashMap<>();
        if (!gatewayIds.isEmpty()) {
            for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(gatewayIds)).all()) {
                gateways.put(app.get(InstanceModel.ID), InstanceModel.nameOf(app));
            }
        }
        return new Read(counts, servers, gateways);
    }

    /** @return "Reachable" for a network reachable over the VPN, nothing otherwise */
    private static @NonNull Microcopy vpnWords(@NonNull Row network) {
        return Boolean.TRUE.equals(network.get(NetworkModel.VPN))
            ? HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_reachable") : Microcopy.literal("");
    }

    /**
     * The list's computed cells of a page of networks, read once for the page: how many apps each has, its way out
     * naming its server or gateway app, whether it is reachable over the VPN, and its addresses.
     */
    static @NonNull CellMapper<Row> cells(@NonNull List<Row> networks) {
        Read read = read(networks);
        return (network, column) -> switch (column.name()) {
            case APPS_COLUMN -> read.appsOf(network);
            case WAY_OUT_COLUMN -> read.wayOutOf(network);
            case VPN_COLUMN -> vpnWords(network);
            case ADDRESSES_COLUMN -> OwnNetworks.spanOf(network.get(NetworkModel.SUBNET));
            default -> null;
        };
    }

    /**
     * A server's networks on its overview (board FO154 screen 1), each linked to its page, the gateway app linked to
     * its own; the Make a network link for an administrator.
     *
     * @return null for a server that holds no network of its own (only Incus does) or one without the role
     */
    static @Nullable ServerNetworksView serverView(@NonNull Row server, @NonNull String panelSlug,
                                                   @NonNull AccessContext access) {
        if (!registered() || !HostModel.isIncus(server)) {
            return null;
        }
        Integer serverId = server.get(HostModel.ID);
        List<Row> networks = Models.get(NetworkModel.class).find().where(NetworkModel.SERVER_ID.eq(serverId))
            .orderBy(NetworkModel.NAME, SortOrder.ASC).all();
        Read read = read(networks);
        boolean admin = HohenheimAccess.isAdmin(access);
        List<ServerNetworksView.Network> rows = new ArrayList<>();
        for (Row network : networks) {
            Integer networkId = network.get(NetworkModel.ID);
            String gateway = NetworkModel.wayOutOf(network) == NetworkWayOut.APP ? read.gatewayOf(network) : null;
            String gatewayRef = gateway == null ? null : AdminRecordLinks.detailUrl(InstanceModel.MODEL_ID,
                String.valueOf((Object) network.get(NetworkModel.GATEWAY_INSTANCE_ID)));
            rows.add(new ServerNetworksView.Network(String.valueOf(networkId),
                String.valueOf((Object) network.get(NetworkModel.NAME)),
                CmsRoutes.subpage(panelSlug, HohenheimSlugs.NETWORKS, networkId, HohenheimSlugs.Tab.SUMMARY).toUrl(),
                read.appsOf(network),
                gateway == null ? read.wayOutOf(network) : HohenheimMicrocopy.OWN_NETWORK.of("net_way_out_through"),
                gateway, gatewayRef == null ? "" : gatewayRef, vpnWords(network),
                Objects.requireNonNullElse(OwnNetworks.spanOf(network.get(NetworkModel.SUBNET)),
                    Microcopy.literal(""))));
        }
        String make = admin ? CmsRoutes.createUnder(panelSlug, HohenheimSlugs.NETWORKS, serverId).toUrl() : "";
        // Its local network first (board FO162): the network the server itself is on, never made here.
        Row lan = Models.get(LocalNetworkModel.class).findOfServer(serverId);
        ServerNetworksView.Local local = lan == null ? null : new ServerNetworksView.Local(
            CmsRoutes.subpage(panelSlug, HohenheimSlugs.LOCAL_NETWORKS, lan.get(LocalNetworkModel.ID),
                HohenheimSlugs.Tab.SUMMARY).toUrl(), HohenheimMicrocopy.LOCAL_NETWORK.of("ln_singular"),
            Objects.requireNonNullElse(OwnNetworks.spanOf(lan.get(LocalNetworkModel.RANGE)), Microcopy.literal("")),
            Boolean.TRUE.equals(lan.get(LocalNetworkModel.NAMES_ON))
                ? HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answers_names") : Microcopy.literal(""));
        return new ServerNetworksView(rows, make, HohenheimMicrocopy.OWN_NETWORK.of("net_lead")
            .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))), local);
    }

    /** The addresses card of the make form: the block read in words, the field folded under "Change". */
    private static final String ADDRESSES_GROUP = "addresses";

    /** @return the block as the make form says it, "10.10.10.1 to 10.10.10.254"; null draws the field open */
    private static @Nullable Microcopy addressesSentence(@NonNull Map<String, Object> values) {
        Object subnet = values.get(NetworkModel.SUBNET.getName());
        return subnet instanceof String block ? OwnNetworks.spanOf(block) : null;
    }

    /** @return the operator's networks, each page the network's one page (NetworkPage) and its history */
    public static @NonNull PanelResource<Row> admin() {
        RelationPick server = RelationPick.of(NetworkModel.SERVER_ID, HostModel.MODEL_ID).build();
        RelationPick gateway = RelationPick.of(NetworkModel.GATEWAY_INSTANCE_ID, InstanceModel.MODEL_ID).build();
        FormSpec form = FormSpec.builder()
            .createTitle(HohenheimMicrocopy.OWN_NETWORK.of("net_create_title"))
            .group(FieldGroup.of(ADDRESSES_GROUP, HohenheimMicrocopy.OWN_NETWORK.of("net_subnet"))
                .describe(HohenheimMicrocopy.OWN_NETWORK.of("net_subnet_chosen"))
                .summary(NetworkParts::addressesSentence))
            .add(server)
            .add(Plain.of(NetworkModel.NAME).withHelp(NetworkParts::namesHelp))
            .add(wayOutCards())
            .add(gateway)
            .add(Plain.of(NetworkModel.SUBNET).inGroup(ADDRESSES_GROUP)
                .withHelp(record -> HohenheimMicrocopy.OWN_NETWORK.of("net_subnet_change_help")))
            .add(NetworkModel.VPN)
            .add(REACHES)
            .add(NetworkModel.RESOLVERS)
            .add(NetworkModel.WAY_OUT_RESTARTS)
            .showWhen(NetworkModel.GATEWAY_INSTANCE_ID.getName(), NetworkModel.WAY_OUT.getName(),
                NetworkWayOut.APP.token())
            .showWhen(NetworkModel.RESOLVERS.getName(), NetworkModel.WAY_OUT.getName(), NetworkWayOut.APP.token())
            .showWhen(NetworkModel.WAY_OUT_RESTARTS.getName(), NetworkModel.WAY_OUT.getName(),
                NetworkWayOut.APP.token())
            .build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(NetworkModel.NAME).build())
            .column(ColumnSpec.virtual(APPS_COLUMN, HohenheimMicrocopy.OWN_NETWORK.of("net_column_apps")).build())
            .column(ColumnSpec.virtual(WAY_OUT_COLUMN, HohenheimMicrocopy.OWN_NETWORK.of("net_way_out")).build())
            .column(ColumnSpec.virtual(VPN_COLUMN, HohenheimMicrocopy.OWN_NETWORK.of("net_vpn")).build())
            .column(ColumnSpec.virtual(ADDRESSES_COLUMN, HohenheimMicrocopy.OWN_NETWORK.of("net_subnet")).build())
            .column(ColumnSpec.fromField(NetworkModel.SERVER_ID).relation(server).hidden().build())
            .build();
        ResourceList.Builder<Row> list = ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(NetworkModel.NAME)
            .emptyDescription(HohenheimMicrocopy.OWN_NETWORK.of("net_empty"));
        for (String column : List.of(APPS_COLUMN, WAY_OUT_COLUMN, VPN_COLUMN, ADDRESSES_COLUMN)) {
            list.computed(Objects.requireNonNull(table.column(column)),
                (network, request) -> cells(List.of(network)).cell(network, Objects.requireNonNull(
                    table.column(column))));
        }
        return PanelResource.builder(HohenheimIds.id("network"), HohenheimSlugs.NETWORKS, NETWORK)
            .label(HohenheimMicrocopy.OWN_NETWORK.of("net_plural"))
            .recordLabel(HohenheimMicrocopy.OWN_NETWORK.of("net_singular"))
            .description(HohenheimMicrocopy.OWN_NETWORK.of("net_nav_hint"))
            .icon(Icon.of("network-wired"))
            .navGroup(HohenheimPanel.NETWORK_GROUP)
            .navOrder(45)
            .showInNav(false)
            // A network is made from its server's overview, where its networks are listed (board FO154 screen 1).
            .parent(ResourceParent.of(HohenheimSlugs.HOSTS, NetworkModel.SERVER_ID).tab(RecordOverview.SLUG)
                .fixed())
            .reads(ResourceReads.rows().pageBatch((networks, access) -> cells(networks)))
            // A network is made from its server's overview, the server fixed there; the block proposed is one nothing
            // on that machine uses (OwnNetworks.blockFor), judged again by the write.
            .form(ResourceForm.<Row>of(form).withoutQuickCreate()
                .createLead(request -> HohenheimMicrocopy.OWN_NETWORK.of("net_create_lead"))
                .lead((network, access) -> network.get(NetworkModel.ID) == null ? null
                    : new RecordLead(HohenheimMicrocopy.OWN_NETWORK.of("net_on_server")
                        .withArg("server", serverNameOf(network, null)), null))
                .createLabel(HohenheimMicrocopy.OWN_NETWORK.of("net_make"))
                .createDefaults((access, panel) -> proposedBlock(access.conduit()))
                .inlineEditable(NetworkModel.VPN)
                .landingTab(HohenheimSlugs.Tab.SUMMARY)
                .build())
            .list(list.build())
            .writes(ResourceMutations.rows().create().update().delete().build())
            .tabs(ResourceTabs.<Row>of(List.<RecordTab<Row>>of(new NetworkPage())).withHistory().withContributions())
            .build();
    }

    /** The role whose panel holds the networks and the apps on them (HohenheimPanel registers both under it). */
    static final Role ROLE = Role.INSTANCES;

    /** @return whether this server registers the networks' resources, so a page may list them */
    static boolean registered() {
        return HohenheimRoles.anyEnabled(ROLE);
    }
}
