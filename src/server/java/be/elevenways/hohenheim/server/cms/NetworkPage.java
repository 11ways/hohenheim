package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.network.NetworkPageView;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.protoblast.common.i18n.Microcopy;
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
        return List.of(ADD);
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
        Map<Integer, String> names = new HashMap<>();
        if (!appIds.isEmpty()) {
            for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(appIds)).all()) {
                names.put(app.get(InstanceModel.ID), InstanceModel.nameOf(app));
            }
        }
        Function<Row, @Nullable InvokeActionState> removes = CmsSupport.deleteOffers(request,
            HohenheimSlugs.NETWORK_MEMBERS, members, pageUrl);
        Microcopy removeLabel = HohenheimMicrocopy.OWN_NETWORK.of("net_remove_app");
        List<NetworkPageView.App> apps = new ArrayList<>();
        for (Row member : members) {
            int appId = member.get(NetworkMemberModel.INSTANCE_ID);
            String href = AdminRecordLinks.detailUrl(InstanceModel.MODEL_ID, String.valueOf(appId));
            InvokeActionState remove = removes.apply(member);
            apps.add(new NetworkPageView.App(String.valueOf((Object) member.get(NetworkMemberModel.ID)),
                names.getOrDefault(appId, String.valueOf(appId)), href == null ? "" : href,
                member.get(NetworkMemberModel.LABEL) + "." + state.domain(),
                String.valueOf((Object) member.get(NetworkMemberModel.ADDRESS)),
                remove == null ? null : CmsSupport.relabelled(remove, removeLabel)));
        }

        Integer gatewayId = network.get(NetworkModel.GATEWAY_INSTANCE_ID);
        boolean vpn = Boolean.TRUE.equals(network.get(NetworkModel.VPN));
        NetworkPageView view = new NetworkPageView(
            HohenheimMicrocopy.OWN_NETWORK.of("net_on_server").withArg("server", serverName),
            OwnNetworks.wayOutWords(NetworkModel.wayOutOf(network), serverName,
                gatewayId == null ? null : names.get(gatewayId)),
            Objects.requireNonNullElse(OwnNetworks.spanOf(network.get(NetworkModel.SUBNET)), Microcopy.literal("")),
            "." + state.domain(), apps,
            CmsSupport.tabAction(request, ADD, HohenheimSlugs.NETWORKS, network, this.slug(), pageUrl),
            RecordSwitch.of(request.panel(), CmsSupport.rowEntry(request.panel(), HohenheimSlugs.NETWORKS), network,
                NetworkModel.VPN.getName(), HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_switch"), false, access),
            HohenheimMicrocopy.OWN_NETWORK.of(vpn ? "net_vpn_on" : "net_vpn_off"));

        Map<String, Object> vars = new HashMap<>();
        vars.put("title", String.valueOf((Object) network.get(NetworkModel.NAME)));
        vars.put("head", recordHead(conduit));
        vars.put("view", view);
        return new RenderTemplateResult(HohenheimTemplateIds.NETWORK_PAGE, vars);
    }
}
