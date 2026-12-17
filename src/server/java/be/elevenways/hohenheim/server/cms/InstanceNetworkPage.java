package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.instance.AppConnectionsView;
import be.elevenways.hohenheim.instance.AppNetworkView;
import be.elevenways.hohenheim.instance.CertificateHandOverOperations;
import be.elevenways.hohenheim.instance.HandedCertificateView;
import be.elevenways.hohenheim.model.CertificateHandOverModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.AppReach;
import be.elevenways.hohenheim.server.instance.CertificateHandOvers;
import be.elevenways.hohenheim.server.instance.GuestAddresses;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.PortReach;
import be.elevenways.hohenheim.server.runtime.GuestAddressSupport;
import be.elevenways.plumage.chart.ChartPoint;
import be.elevenways.plumage.chart.ChartSeries;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.data.DataBucket;
import be.elevenways.zenit.common.data.DataSeries;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StorageKeyed;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.MalformedQuery;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.common.TrafficMeasure;
import be.elevenways.zenit.traffic.common.TrafficWindow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * An app's Network tab: what it received and sent over a span per step, and what its sites answered visitors, read
 * through the read an assistant's {@code app_network_read} makes (AppNetworkReads).
 *
 * AIDEV-NOTE: the chart plots the bytes themselves and says they are sizes (pl-chart's valueKind), so every tick and
 * reading words them as the reader reads a size. A step is named as the traffic engine names it for the reader, a span
 * as the traffic screens name it (TrafficReads.periodLabel).
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceNetworkPage implements RecordTab.Rendered<Row> {

    private static final ParameterDefinition<String> PERIOD = ParameterDefinition.builder(String.class)
        .name(TrafficReads.PERIOD.getName()).stringResolver(value -> value).build();

    @Override public @NonNull Identifier id() { return HohenheimIds.id("instance_network"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE.of("network_tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.NETWORK; }
    @Override public @NonNull Icon icon() { return Icon.of("network-wired"); }

    /** Where the app's driver reads its counters, for whoever manages the app: the read's own gate. */
    @Override
    public boolean visibleFor(@NonNull Row app, @NonNull AccessContext access) {
        return AppNetworkReads.counts(app) && HohenheimAccess.reachesRecord(access, InstanceModel.MODEL_ID,
            app.get(InstanceModel.ID), HohenheimCapabilities.MANAGE);
    }

    /** The tab's Hand it a certificate; one instance, so the invoke route binds the action this page drew. */
    private static final PanelAction<Row> HAND_OVER = PanelAction.<Row, CertificateHandOverOperations.HandedOver>places(
            CertificateHandOverOperations.HAND_OVER, ActionPlacement.ROW,
            (request, handed) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.APP_NETWORK.of(
                handed != null && handed.ordering() ? "certificate_handed_ordering"
                    : handed != null && handed.nextDeploy() ? "certificate_handed_next_deploy"
                    : handed != null && handed.written() ? "certificate_handed_written" : "certificate_handed_later")))
        .confirmation(handOverDialog(null))
        .dynamicConfirmation(app -> handOverDialog(Microcopy.literal(InstanceModel.nameOf(app))))
        .build();

    /** Each handed certificate's Take back, drawn per line with its folder as the item. */
    private static final PanelAction<Row> TAKE_BACK = PanelAction.<Row, Integer>places(
            CertificateHandOverOperations.TAKE_BACK, ActionPlacement.ROW,
            (request, removed) -> CmsActionResult.refreshWithToast(
                HohenheimMicrocopy.APP_NETWORK.of("certificate_taken_back")))
        .perItem(CertificateHandOverOperations.FOLDER.getName())
        .build();

    /** The tab's Allow something to reach it, of an app its server publishes (board FO154 screen 4). */
    private static final PanelAction<Row> ALLOW = allowAction(AppReach.ALLOW);

    /** The same, of a workload on the local network, whose list says what reaches it. */
    private static final PanelAction<Row> ALLOW_LISTED = allowAction(AppReach.ALLOW_LISTED);

    /** Each port rule's Remove, drawn per line with the entry's name as the item. */
    private static final PanelAction<Row> REMOVE_REACH = PanelAction.<Row, String>places(AppReach.REMOVE,
            ActionPlacement.ROW, (request, removed) -> CmsActionResult.refreshWithToast(
                HohenheimMicrocopy.OWN_NETWORK.of("reach_removed")))
        .perItem(AppReach.NAME.getName())
        .build();

    /** The "Only what is listed here" switch, drawn as the press turning it the other way. */
    private static final PanelAction<Row> ONLY_LISTED = PanelAction.<Row, Boolean>places(AppReach.ONLY_LISTED,
            ActionPlacement.ROW, (request, on) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.OWN_NETWORK
                .of(Boolean.TRUE.equals(on) ? "reach_only_listed_on" : "reach_only_listed_off")))
        .perItem(AppReach.ON.getName())
        .build();

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(HAND_OVER, TAKE_BACK, ALLOW, ALLOW_LISTED, REMOVE_REACH, ONLY_LISTED);
    }

    /** @return an Allow dialog titled by the board's words, the app's name under the title */
    private static <I> @NonNull PanelAction<Row> allowAction(@NonNull Operation<Row, I, String> operation) {
        return PanelAction.<Row, String>places(operation, ActionPlacement.ROW,
                (request, allowed) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.OWN_NETWORK
                    .of("reach_allowed")))
            .inputValues((app, request) -> Map.of(AppReach.WHO.getName(), AppReach.LOCAL))
            .confirmation(allowDialog(null))
            .dynamicConfirmation(app -> allowDialog(Microcopy.literal(InstanceModel.nameOf(app))))
            .build();
    }

    private static @NonNull ConfirmationSpec allowDialog(@Nullable Microcopy app) {
        ConfirmationSpec.Builder dialog = ConfirmationSpec.builder()
            .title(HohenheimMicrocopy.OWN_NETWORK.of("reach_allow"))
            .confirmLabel(HohenheimMicrocopy.OWN_NETWORK.of("reach_allow_confirm"))
            .style(ActionStyle.DEFAULT);
        return app == null ? dialog.build() : dialog.body(app).build();
    }

    /** @return the hand-over dialog, the app's name alone as its subtitle (none before the app is known) */
    private static @NonNull ConfirmationSpec handOverDialog(@Nullable Microcopy app) {
        ConfirmationSpec.Builder dialog = ConfirmationSpec.builder()
            .title(HohenheimMicrocopy.APP_NETWORK.of("certificate_hand_over"))
            .confirmLabel(HohenheimMicrocopy.APP_NETWORK.of("certificate_hand_over_confirm"))
            .style(ActionStyle.DEFAULT);
        return app == null ? dialog.build() : dialog.body(app).build();
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row app) {
        Conduit conduit = request.conduit();
        Endpoint.declareQueryOn(conduit, MalformedQuery.ABSENT, List.of(PERIOD));
        TrafficWindow window = TrafficReads.windowOf(conduit.getParameter(PERIOD));
        AccessContext access = AccessContext.of(conduit);
        AppNetworkReads.Read read = AppNetworkReads.read(app, new AppNetworkReads.ReadInput(window.storageKey(), null,
            TrafficReads.Top.DESTINATIONS.token()), access);
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(conduit, HohenheimMicrocopy.APP_NETWORK, app.get(InstanceModel.NAME)));
        vars.put("head", recordHead(conduit));
        vars.put("view", view(conduit, read, window));
        vars.put("destinations", AppDestinationsCard.view(read.destinations()));
        vars.put("connections", connections(request, app));
        String pageUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.INSTANCES, app.get(InstanceModel.ID),
            this.slug()).toUrl();
        vars.put("handOver", CmsSupport.tabAction(request, HAND_OVER, HohenheimSlugs.INSTANCES, app, this.slug(),
            pageUrl));
        vars.put("certificates", handedCertificates(request, app, pageUrl));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_NETWORK, vars);
    }

    /** @return the certificates handed to the app as its Network tab lists them; empty for a reader not offered them */
    private @NonNull List<HandedCertificateView> handedCertificates(@NonNull PanelRequest request, @NonNull Row app,
                                                                    @NonNull String pageUrl) {
        List<HandedCertificateView> lines = new ArrayList<>();
        if (!HohenheimAccess.isAdmin(request.access())) {
            return lines;
        }
        Conduit conduit = request.conduit();
        for (Row handOver : CertificateHandOvers.of(app.get(InstanceModel.ID))) {
            String folder = String.valueOf((Object) handOver.get(CertificateHandOverModel.FOLDER));
            Integer certificate = handOver.get(CertificateHandOverModel.CERTIFICATE_ID);
            Microcopy failure = CertificateHandOvers.failure(handOver);
            Microcopy ordering = CertificateHandOvers.ordering(handOver);
            lines.add(new HandedCertificateView(String.valueOf((Object) handOver.get(CertificateHandOverModel.NAME)),
                certificate == null ? null
                    : CmsRoutes.open(request.panelSlug(), HohenheimSlugs.CERTIFICATES, certificate),
                folder, CertificateHandOvers.renewal(handOver).sentence().asString(conduit),
                failure == null ? null : failure.asString(conduit),
                ordering == null ? null : ordering.asString(conduit),
                CmsSupport.tabAction(request, TAKE_BACK, HohenheimSlugs.INSTANCES, app, this.slug(), folder, pageUrl)));
        }
        return lines;
    }

    /**
     * The tab's "Connected to" and "Who may reach it": every kind of link and every network of one's own, read through
     * the one seam (WorkloadLinks.seenFrom), with how the app leaves between them; a connection whose kind names the
     * row ending it offers that row's own delete, worded as the board says it (Leave, Remove). Then the app's port
     * rules (PortReach), each with its Remove; a workload on the local network says its address there first.
     */
    static @NonNull AppConnectionsView connections(@NonNull PanelRequest request, @NonNull Row app) {
        List<WorkloadLinks.Seen> seen = WorkloadLinks.seenFrom(app.get(InstanceModel.ID));
        String pageUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.INSTANCES,
            app.get(InstanceModel.ID), HohenheimSlugs.Tab.NETWORK).toUrl();
        Map<String, List<Row>> removable = new LinkedHashMap<>();
        for (WorkloadLinks.Seen each : seen) {
            WorkloadLinks.Removal removal = each.removal();
            if (removal != null) {
                removable.computeIfAbsent(removal.resourceSlug(), slug -> new ArrayList<>()).add(removal.row());
            }
        }
        Map<String, Function<Row, @Nullable InvokeActionState>> offers = new HashMap<>();
        removable.forEach((slug, rows) -> offers.put(slug, CmsSupport.deleteOffers(request, slug, rows, pageUrl)));
        List<AppConnectionsView.Line> connected = new ArrayList<>();
        List<AppConnectionsView.Line> reaching = new ArrayList<>();
        for (WorkloadLinks.Seen each : seen) {
            String href = each.model() == null || each.recordId() == null ? null
                : AdminRecordLinks.detailUrl(each.model(), String.valueOf(each.recordId()));
            WorkloadLinks.Removal removal = each.removal();
            InvokeActionState offered = removal == null ? null
                : offers.get(removal.resourceSlug()).apply(removal.row());
            InvokeActionState remove = offered == null ? null : CmsSupport.relabelled(offered, removal.label());
            AppConnectionsView.Line line = new AppConnectionsView.Line(each.key(), each.text(),
                href == null ? "" : href, each.port(), each.reachedAt(), remove);
            switch (each.direction()) {
                case CONNECTED_TO -> connected.add(line);
                case REACHES_IT -> reaching.add(line);
            }
        }
        boolean listed = AppReach.listed(app);
        String address = listed ? localAddress(app) : null;
        if (listed) {
            connected.addFirst(new AppConnectionsView.Line("local_network", address == null
                ? HohenheimMicrocopy.OWN_NETWORK.of("net_connected_local_unknown")
                : HohenheimMicrocopy.OWN_NETWORK.of("net_connected_local").withArg("address", address), "", null,
                null, null));
        }
        boolean linked = !reaching.isEmpty();
        boolean runs = false;
        for (PortReach.Line rule : PortReach.linesOf(app, AppReach.serverName(app), address)) {
            runs |= rule.run();
            reaching.add(new AppConnectionsView.Line(rule.key(), rule.who(), "", rule.port(), rule.reachedAt(),
                CmsSupport.tabAction(request, REMOVE_REACH, HohenheimSlugs.INSTANCES, app, HohenheimSlugs.Tab.NETWORK,
                    rule.name(), pageUrl)));
        }
        boolean onlyListed = ListedPort.onlyListed(InstanceModel.settingsOf(app));
        return new AppConnectionsView(connected, connected.isEmpty()
                ? HohenheimMicrocopy.OWN_NETWORK.of("net_connected_none_hidden")
                    .withArg("server", AppReach.serverName(app))
                : OwnNetworks.wayOutOf(app), reaching,
            CmsSupport.tabAction(request, listed ? ALLOW_LISTED : ALLOW, HohenheimSlugs.INSTANCES, app,
                HohenheimSlugs.Tab.NETWORK, pageUrl),
            listed ? new AppConnectionsView.ListSwitch(onlyListed, CmsSupport.tabAction(request, ONLY_LISTED,
                HohenheimSlugs.INSTANCES, app, HohenheimSlugs.Tab.NETWORK, String.valueOf(!onlyListed), pageUrl))
                : null,
            runs, !linked && !listed && !reaching.isEmpty(), AppReach.caution(app));
    }

    /** @return the workload's first address on the local network, read from its server now; null when none is read */
    private static @Nullable String localAddress(@NonNull Row app) {
        for (GuestAddressSupport.GuestInterface nic : GuestAddresses.of(app).interfaces()) {
            if (!nic.primary()) {
                continue;
            }
            for (String address : nic.addresses()) {
                if (address.indexOf(':') < 0) {
                    int slash = address.indexOf('/');
                    return slash < 0 ? address : address.substring(0, slash);
                }
            }
        }
        return null;
    }

    private static @NonNull AppNetworkView view(@NonNull Conduit conduit, AppNetworkReads.@NonNull Read read,
                                                @NonNull TrafficWindow chosen) {
        List<AppNetworkView.Span> spans = new ArrayList<>();
        for (TrafficWindow window : TrafficWindow.values()) {
            spans.add(new AppNetworkView.Span(window.storageKey(),
                TrafficReads.periodLabel(window),
                "?" + PERIOD.getName() + "=" + window.storageKey(), window == chosen));
        }
        List<ChartSeries> chart = new ArrayList<>();
        for (DataSeries series : read.steps().series()) {
            TrafficMeasure measure = Objects.requireNonNull(StorageKeyed.findOrNull(
                Arrays.asList(TrafficMeasure.values()), series.key()), "the bytes measure draws its two measures");
            List<ChartPoint> points = new ArrayList<>(series.buckets().size());
            for (DataBucket bucket : series.buckets()) {
                points.add(new ChartPoint(bucket.label(), bucket.value()));
            }
            chart.add(new ChartSeries(series.key(), measure.label(), points));
        }
        List<AppNetworkView.Site> sites = new ArrayList<>();
        for (AppNetworkReads.SiteTraffic site : read.sites()) {
            sites.add(new AppNetworkView.Site(String.valueOf(site.siteId()), site.name(),
                HohenheimMicrocopy.APP_NETWORK.of("app_network_requests").withArg("count", site.requests()),
                size(site.bytesSent())));
        }
        return new AppNetworkView(spans,
            HohenheimMicrocopy.APP_NETWORK.of("app_network_range").withArg("from", read.query().from())
                .withArg("until", read.query().to()),
            size(read.totals().exactBytesReceived()).asString(conduit),
            size(read.totals().exactBytesSent()).asString(conduit),
            size(read.toVisitors()).asString(conduit), chart, chartLead(read.query().granularity()),
            read.counted(), sites, read.totals().coverage().warning(), read.sitesWarning(),
            read.totals().coverage().periodsComplete());
    }

    /** @return a size in the reader's words */
    static @NonNull Microcopy size(@Nullable Long bytes) {
        if (bytes == null) return HohenheimMicrocopy.HOHENHEIM.of("measurement_unknown");
        return HohenheimMicrocopy.APP_NETWORK.of("app_network_size").withArg("bytes", bytes);
    }

    /** @return how the chart counts at its step */
    private static @NonNull Microcopy chartLead(@NonNull TrafficGranularity step) {
        return HohenheimMicrocopy.APP_NETWORK.of(switch (step) {
            case MINUTE -> "app_network_chart_lead_minute";
            case HOUR -> "app_network_chart_lead_hour";
            case DAY -> "app_network_chart_lead_day";
        });
    }
}
