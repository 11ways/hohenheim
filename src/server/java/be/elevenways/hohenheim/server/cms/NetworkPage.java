package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.network.NetworkPageView;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.VpnRoutes;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.server.vpn.VpnReaches;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.RecordSwitch;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * A network's one page (board FO154 screen 3): its facts, the apps on it with their whole names and addresses and
 * each one's Remove, the Add an app dialog, and what goes in and out.
 *
 * AIDEV-NOTE: a Remove is the member resource's own confirmed delete (CmsSupport.deleteOffers), so the removal detaches
 * the app at once through the member's write hooks (OwnNetworks.detach) as the tool's removal does.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NetworkPage implements RecordTab.Rendered<Row> {

    /** The page's Add an app; one instance, so the invoke route binds the action this page drew. */
    private static final PanelAction<Row> ADD = AddNetworkApp.action();

    /** The page's Add a name ("More names", board FO162 screen 2). */
    private static final PanelAction<Row> ADD_NAME = OwnNetworkNameParts.addAction();

    @Override public @NonNull Identifier id() { return HohenheimIds.id("network_page"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.OWN_NETWORK.of("net_singular"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SUMMARY; }
    @Override public @NonNull Icon icon() { return Icon.of("network-wired"); }

    @Override
    public boolean visibleFor(@NonNull Row network, @NonNull AccessContext access) {
        return HohenheimAccess.isAdmin(access);
    }

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(ADD, ADD_NAME);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row network) {
        Conduit conduit = request.conduit();
        AccessContext access = request.access();
        Integer networkId = network.get(NetworkModel.ID);
        String pageUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.NETWORKS, networkId, this.slug())
            .toUrl();
        OwnNetworkState state = OwnNetworks.stateOf(network);
        String serverName = NetworkParts.serverNameOf(network, null);

        List<Row> members = Models.get(NetworkMemberModel.class).findOf(networkId);
        List<Integer> appIds = new ArrayList<>();
        members.forEach(member -> appIds.add(member.get(NetworkMemberModel.INSTANCE_ID)));
        // A database's engine is said and opened as the database or database server it serves, with the databases it
        // serves: its apps, the records they serve and those databases read once for the page, however many there are.
        List<Row> rows = appIds.isEmpty() ? List.of()
            : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(appIds)).all();
        List<OwnedInstances.Known> knownRows = OwnedInstances.knownAsAll(rows);
        List<String> shown = OwnNetworks.shownNamesOf(rows);
        Map<Integer, List<Row>> served = OwnedInstances.databasesServedBy(rows);
        Map<Integer, OwnedInstances.Known> known = new HashMap<>();
        Map<Integer, String> names = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            known.put(rows.get(i).get(InstanceModel.ID), knownRows.get(i));
            names.put(rows.get(i).get(InstanceModel.ID), shown.get(i));
        }
        Function<Row, @Nullable InvokeActionState> removes = CmsSupport.deleteOffers(request,
            HohenheimSlugs.NETWORK_MEMBERS, members, pageUrl);
        Microcopy removeLabel = HohenheimMicrocopy.OWN_NETWORK.of("net_remove_app");
        Map<Integer, Microcopy> unrouted = VpnRoutes.troublesOf(networkId);
        List<NetworkPageView.App> apps = new ArrayList<>();
        for (Row member : members) {
            int appId = member.get(NetworkMemberModel.INSTANCE_ID);
            OwnedInstances.Known record = known.get(appId);
            String href = record == null || record.id() == null
                ? AdminRecordLinks.detailUrl(InstanceModel.MODEL_ID, String.valueOf(appId))
                : AdminRecordLinks.detailUrl(record.model(), String.valueOf(record.id()));
            InvokeActionState remove = removes.apply(member);
            OwnNetworkState.Member place = state.memberOf(appId);
            apps.add(new NetworkPageView.App(String.valueOf((Object) member.get(NetworkMemberModel.ID)),
                names.getOrDefault(appId, String.valueOf(appId)), href == null ? "" : href,
                member.get(NetworkMemberModel.LABEL) + "." + state.domain(),
                String.valueOf((Object) member.get(NetworkMemberModel.ADDRESS)),
                remove == null ? null : CmsSupport.relabelled(remove, removeLabel),
                place == null ? null : OwnNetworks.servedWords(place, served.getOrDefault(appId, List.of())),
                unrouted.get(appId)));
        }

        List<Row> added = Models.get(NetworkNameModel.class).findOfNetworks(List.of(networkId));
        Function<Row, @Nullable InvokeActionState> removesName = CmsSupport.deleteOffers(request,
            HohenheimSlugs.OWN_NETWORK_NAMES, added, pageUrl);
        List<NetworkPageView.Name> namesAdded = new ArrayList<>();
        for (Row name : added) {
            InvokeActionState remove = removesName.apply(name);
            namesAdded.add(new NetworkPageView.Name(String.valueOf((Object) name.get(NetworkNameModel.ID)),
                name.get(NetworkNameModel.NAME) + "." + state.domain(),
                String.valueOf((Object) name.get(NetworkNameModel.ADDRESS)),
                remove == null ? null : CmsSupport.relabelled(remove, removeLabel)));
        }

        Integer gatewayId = network.get(NetworkModel.GATEWAY_INSTANCE_ID);
        boolean vpn = Boolean.TRUE.equals(network.get(NetworkModel.VPN));
        Microcopy reaches = VpnReaches.reachedWords(network);
        VpnLines lines = vpn || reaches != null ? vpnLines(network, vpn) : VpnLines.NONE;
        NetworkPageView.WayIn wayIn = state.wayIn() == null ? null : new NetworkPageView.WayIn(
            HohenheimMicrocopy.OWN_NETWORK.of("net_way_in_app"), state.wayInName(), state.wayInAddress());
        String gatewayName = gatewayId == null ? null : names.get(gatewayId);
        NetworkPageView view = new NetworkPageView(
            OwnNetworks.wayOutWords(NetworkModel.wayOutOf(network), serverName,
                gatewayName),
            Objects.requireNonNullElse(OwnNetworks.spanOf(network.get(NetworkModel.SUBNET)), Microcopy.literal("")),
            "." + state.domain(), apps, wayIn,
            CmsSupport.tabAction(request, ADD, HohenheimSlugs.NETWORKS, network, this.slug(), pageUrl),
            RecordSwitch.of(request.panel(), CmsSupport.rowEntry(request.panel(), HohenheimSlugs.NETWORKS), network,
                NetworkModel.VPN.getName(), HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_switch"), false, access),
            HohenheimMicrocopy.OWN_NETWORK.of(vpn ? "net_vpn_on" : "net_vpn_off"),
            CmsRoutes.list(request.panelSlug(), HohenheimSlugs.VPN).toUrl(), lines.reach(), lines.names(),
            lines.more(), reaches, VpnReaches.troubleWords(network), lines.note(), lines.unanswered(),
            lines.unansweredText(), namesAdded,
            CmsSupport.tabAction(request, ADD_NAME, HohenheimSlugs.NETWORKS, network, this.slug(), pageUrl),
            OwnNetworks.otherNamesWords(NetworkModel.wayOutOf(network), state.name(), serverName, gatewayName,
                state.resolvers()));

        Map<String, Object> vars = new HashMap<>();
        vars.put("title", String.valueOf((Object) network.get(NetworkModel.NAME)));
        vars.put("head", recordHead(conduit));
        vars.put("view", view);
        return new RenderTemplateResult(HohenheimTemplateIds.NETWORK_PAGE, vars);
    }

    /**
     * What "In and out" says of a network that is ticked or reaches something, beside its switch; every part null
     * says nothing more.
     */
    private record VpnLines(@Nullable Microcopy reach, @Nullable Microcopy names, @Nullable Microcopy more,
                            @Nullable Microcopy note, @Nullable Microcopy unanswered,
                            @Nullable Microcopy unansweredText) {

        static final VpnLines NONE = new VpnLines(null, null, null, null, null, null);
    }

    /**
     * The board's words for a network that is ticked or whose apps reach something: why nothing is written while the
     * connection opens no networks; while the VPN does not answer, the alert alone; else who reaches it as the last
     * round read it.
     */
    private static @NonNull VpnLines vpnLines(@NonNull Row network, boolean ticked) {
        if (!VpnWayIns.opensNetworks()) {
            return new VpnLines(null, null, null, VpnWayIns.notOpenedWords(network), null, null);
        }
        Row connection = VpnConnections.stored();
        Instant silent = connection == null ? null : connection.get(VpnConnectionModel.UNANSWERED_SINCE);
        if (silent != null) {
            return new VpnLines(null, null, null, null,
                HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_unanswered_title").withArg("since", silent),
                HohenheimMicrocopy.OWN_NETWORK.of(ticked ? "net_vpn_unanswered_text"
                    : "net_vpn_reaches_unanswered_text")
                    .withArg("network", String.valueOf((Object) network.get(NetworkModel.NAME))));
        }
        VpnWayIns.Reach reach = VpnWayIns.reachOf(network.get(NetworkModel.ID));
        if (reach == null) {
            return VpnLines.NONE;
        }
        if (reach.groups().isEmpty()) {
            return new VpnLines(HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_reach_nobody"), null, null, null, null,
                null);
        }
        List<Microcopy> groups = reach.groups().stream().map(Microcopy::literal).toList();
        Microcopy says = HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_reach_groups").withArg("count", groups.size())
            .withArg("groups", Microcopy.list(groups, ListStyle.CONJUNCTION))
            .withArg("devices", HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_devices").withArg("count", reach.devices()));
        List<Microcopy> shown = reach.names().stream().limit(VpnWayIns.NAMES_SHOWN).map(Microcopy::literal).toList();
        int more = reach.devices() - shown.size();
        Microcopy names = shown.isEmpty() ? null : more > 0
            ? HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_names_and").withArg("names", Microcopy.list(shown,
                ListStyle.UNITS))
            : Microcopy.list(shown, ListStyle.CONJUNCTION);
        Microcopy moreWords = shown.isEmpty() || more <= 0 ? null
            : HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_more").withArg("count", more);
        return new VpnLines(says, names, moreWords, null, null, null);
    }
}
