package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.network.LocalNetworkPageView;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.network.GuestNameServers;
import be.elevenways.hohenheim.server.network.LocalNetworkListener;
import be.elevenways.hohenheim.server.network.LocalNetworkNames;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.RecordSwitch;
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
 * A server's local network's one page (board FO162 screen 1): its range, the server's address and the way out, the
 * apps on it with their addresses, then the names: the switch, where other names are asked with its Change, the names
 * that answer differently here with the Add a name dialog and each added name's Remove.
 *
 * AIDEV-NOTE: the names are the ONE read the listener answers from (LocalNetworkNames), read again for the page;
 * the facts are the server's last answer kept on the row, so the page shows while the server is silent.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LocalNetworkPage implements RecordTab.Rendered<Row> {

    /** The page's Answer names here and its Change; one instance, so the invoke route binds the action drawn. */
    private static final PanelAction<Row> ANSWER = LocalNetworkParts.answerAction();

    /** The page's Add a name; one instance for the same reason. */
    private static final PanelAction<Row> ADD = LocalNetworkParts.addNameAction();

    /** Each app's Set it to, drawn per row with the app as its item; one instance for the same reason. */
    private static final PanelAction<Row> SET_NAME_SERVER = LocalNetworkParts.setNameServerAction();

    @Override public @NonNull Identifier id() { return HohenheimIds.id("local_network_page"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_singular"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SUMMARY; }
    @Override public @NonNull Icon icon() { return Icon.of("network-wired"); }
    @Override public @Nullable Microcopy heading(@NonNull String recordTitle) {
        return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_singular");
    }
    @Override public @Nullable Microcopy lead() { return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_lead"); }

    @Override
    public boolean visibleFor(@NonNull Row network, @NonNull AccessContext access) {
        return HohenheimAccess.isAdmin(access);
    }

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(ANSWER, ADD, SET_NAME_SERVER);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row record) {
        // Names off, nothing reads the network by the clock: its page reads it when the stored read is old.
        Row network = LocalNetworks.readOnDemand(record, LocalNetworks.READ_STANDS);
        AccessContext access = request.access();
        int id = network.get(LocalNetworkModel.ID);
        String pageUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.LOCAL_NETWORKS, id, this.slug())
            .toUrl();
        String server = LocalNetworkParts.serverNameOf(network);
        boolean offered = LocalNetworkParts.offersSwitch(network);
        boolean on = Boolean.TRUE.equals(network.get(LocalNetworkModel.NAMES_ON));
        String address = network.get(LocalNetworkModel.ADDRESS);
        String gateway = network.get(LocalNetworkModel.GATEWAY);
        LocalNetworkNames.Read read = LocalNetworkNames.read(network, true);

        // Opening the page reads where each guest asks for names when its stored read is old (an operator's own act).
        List<Row> appRows = new ArrayList<>();
        read.apps().forEach(app -> appRows.add(app.row()));
        Map<Integer, GuestNameServers.Reading> asked = GuestNameServers.readAll(network, appRows);
        List<LocalNetworkPageView.App> apps = new ArrayList<>();
        for (LocalNetworkNames.App app : read.apps()) {
            String appId = String.valueOf((Object) app.row().get(InstanceModel.ID));
            String href = AdminRecordLinks.detailUrl(InstanceModel.MODEL_ID, appId);
            GuestNameServers.Reading reading = asked.get((Integer) app.row().get(InstanceModel.ID));
            InvokeActionState set = offered && GuestNameServers.offersSet(reading, network)
                ? CmsSupport.tabAction(request, SET_NAME_SERVER, HohenheimSlugs.LOCAL_NETWORKS, network, this.slug(),
                    appId, pageUrl) : null;
            apps.add(new LocalNetworkPageView.App(appId, app.name(), href == null ? "" : href, app.address(),
                app.address() != null ? null : HohenheimMicrocopy.INSTANCE_OVERVIEW.of(
                    Objects.requireNonNullElse(app.missing(), "network_no_address")),
                GuestNameServers.wordsOf(reading, network, server),
                set == null ? null : CmsSupport.relabelled(set, HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_set")
                    .withArg("server", server))));
        }

        List<Row> added = Models.get(NetworkNameModel.class).findOfLocalNetworks(List.of(id));
        Function<Row, @Nullable InvokeActionState> removes = CmsSupport.deleteOffers(request,
            HohenheimSlugs.NETWORK_NAMES, added, pageUrl);
        Map<Integer, Row> addedById = new HashMap<>();
        added.forEach(row -> addedById.put(row.get(NetworkNameModel.ID), row));
        Microcopy removeLabel = HohenheimMicrocopy.LOCAL_NETWORK.of("ln_remove_name");
        List<LocalNetworkPageView.Name> names = new ArrayList<>();
        for (LocalNetworkNames.Answered name : read.names()) {
            names.add(switch (name) {
                case LocalNetworkNames.SiteName site -> new LocalNetworkPageView.Name("site:" + site.name(),
                    site.name(), site.address(), HohenheimMicrocopy.LOCAL_NETWORK.of("ln_because_site"), site.site(),
                    Objects.requireNonNullElse(AdminRecordLinks.detailUrl(SiteModel.MODEL_ID,
                        String.valueOf(site.siteId())), ""),
                    site.worldGets() == null
                        ? HohenheimMicrocopy.LOCAL_NETWORK.of("ln_because_site_on").withArg("server", server)
                        : HohenheimMicrocopy.LOCAL_NETWORK.of("ln_because_site_on_world").withArg("server", server)
                            .withArg("world", site.worldGets()), null);
                case LocalNetworkNames.AppName app -> new LocalNetworkPageView.Name("app:" + app.appId(),
                    app.name(), app.address(), HohenheimMicrocopy.LOCAL_NETWORK.of("ln_because_app"), app.app(),
                    Objects.requireNonNullElse(AdminRecordLinks.detailUrl(InstanceModel.MODEL_ID,
                        String.valueOf(app.appId())), ""),
                    HohenheimMicrocopy.LOCAL_NETWORK.of("ln_because_app_on"), null);
                case LocalNetworkNames.AddedName hand -> {
                    InvokeActionState remove = addedById.get(hand.rowId()) instanceof Row row ? removes.apply(row)
                        : null;
                    yield new LocalNetworkPageView.Name("added:" + hand.rowId(), hand.name(), hand.address(),
                        HohenheimMicrocopy.LOCAL_NETWORK.of(hand.at() == null ? "ln_because_added"
                                : "ln_because_added_on")
                            .withArg("at", Objects.requireNonNullElse(hand.at(), Instant.EPOCH)),
                        null, "", null, remove == null ? null : CmsSupport.relabelled(remove, removeLabel));
                }
            });
        }

        InvokeActionState answer = offered
            ? CmsSupport.tabAction(request, ANSWER, HohenheimSlugs.LOCAL_NETWORKS, network, this.slug(), pageUrl)
            : null;
        LocalNetworkPageView view = new LocalNetworkPageView(
            OwnNetworks.spanOf(network.get(LocalNetworkModel.RANGE)),
            access.text(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_server_at").withArg("server", server)),
            Objects.requireNonNullElse(address, ""),
            gateway == null ? null
                : HohenheimMicrocopy.LOCAL_NETWORK.of("ln_way_out_router").withArg("gateway", gateway),
            unreadWords(network, server), apps, on,
            on && offered ? RecordSwitch.of(request.panel(), CmsSupport.rowEntry(request.panel(),
                HohenheimSlugs.LOCAL_NETWORKS), network, LocalNetworkModel.NAMES_ON.getName(),
                HohenheimMicrocopy.LOCAL_NETWORK.of("ln_names_on"), false, access) : null,
            !on && answer != null ? CmsSupport.relabelled(answer, HohenheimMicrocopy.LOCAL_NETWORK.of("ln_turn_on"))
                : null,
            on && answer != null ? CmsSupport.relabelled(answer, HohenheimMicrocopy.LOCAL_NETWORK.of("ln_change"))
                : null,
            on ? HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answers_at").withArg("server", server)
                .withArg("address", Objects.requireNonNullElse(address, ""))
                : HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answers_not").withArg("server", server),
            on ? asksWords(network) : null,
            offered ? null : HohenheimMicrocopy.LOCAL_NETWORK.of("ln_not_offered").withArg("server", server),
            on ? LocalNetworkListener.failureOf(id) : null,
            CmsSupport.tabAction(request, ADD, HohenheimSlugs.LOCAL_NETWORKS, network, this.slug(), pageUrl),
            names,
            read.patternsLeftOut() ? HohenheimMicrocopy.LOCAL_NETWORK.of("ln_patterns_left_out") : null);

        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(request.conduit(), HohenheimMicrocopy.LOCAL_NETWORK, server));
        vars.put("head", recordHead(request.conduit()));
        vars.put("view", view);
        return new RenderTemplateResult(HohenheimTemplateIds.LOCAL_NETWORK_PAGE, vars);
    }

    /** @return where every other name is asked, in order, after who is answered; one line */
    private static @NonNull Microcopy asksWords(@NonNull Row network) {
        List<Microcopy> servers = new ArrayList<>();
        for (String resolver : LocalNetworkModel.resolversOf(network)) {
            servers.add(Microcopy.literal(resolver));
        }
        return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_asks_at")
            .withArg("servers", Microcopy.list(servers, ListStyle.UNITS));
    }

    /** @return why the facts are missing or old, null while they are fresh */
    private static @Nullable Microcopy unreadWords(@NonNull Row network, @NonNull String server) {
        Microcopy failed = LocalNetworks.readFailureOf(network.get(LocalNetworkModel.ID));
        if (failed != null) {
            return failed;
        }
        Instant read = network.get(LocalNetworkModel.READ_AT);
        if (read == null) {
            return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_never_read").withArg("server", server);
        }
        // A read answered is written only when a fact changed: its age says nothing, a failed read says it instead.
        return null;
    }
}
