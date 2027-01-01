package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimWidgets;
import be.elevenways.hohenheim.app.TenantUsageCard;
import be.elevenways.hohenheim.app.UsageLine;
import be.elevenways.hohenheim.server.backup.computers.ComputerCare;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelDashboard;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.LinkActionState;
import be.elevenways.zenit.cms.common.resource.ActivitySources;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import be.elevenways.zenit.common.orm.history.ActionModel;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.ColumnSplit;
import be.elevenways.zenit.widget.common.builtin.RecordsWidget;
import be.elevenways.zenit.widget.common.builtin.SectionWidget;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The /manage landing: what of THIS principal's needs attention, their apps with the one verdict
 * each, and how much of the capped budgets they hold.
 *
 * AIDEV-NOTE: the attention items are the tenant's own apps' verdicts ({@link AppHealth} through
 * {@link AppDirectory}, the delegated words, which name no host), never {@code AttentionCollector.collect()}: that
 * collector is operator inventory by content (host names, "removed host #N", admin-route links). This band once
 * asked only the placement gate, so it read "All clear" while the tenant's app page said "Visitors get an error page".
 *
 * AIDEV-NOTE: the Recent band reads zenit-cms's viewable activity source ({@link ActivitySources#VIEWABLE}), never the
 * operator's audit log, which /manage never shows (ManageHistoryHiddenTest): only the entries about records this
 * reader may see, its own acts worded "You", no detail or origin.
 *
 * @author Jelle De Loecker
 * @since 0.2.0
 */
public final class ManageDashboard extends PanelDashboard {

    @Override public @NonNull Identifier id() { return HohenheimIds.id("manage_dashboard"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.MANAGE.of("dashboard"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.DASHBOARD; }
    @Override public @NonNull Icon icon() { return Icon.LAYOUT_DASH; }
    @Override public int navOrder() { return 1; }

    @Override
    public @Nullable Microcopy description() {
        return CmsSupport.navHint(HohenheimMicrocopy.MANAGE_DASHBOARD);
    }

    /** The sidebar row reads "Overview"; the page is headed by the panel's own title. */
    @Override
    public @NonNull Microcopy heading() {
        return ManagePanel.TITLE;
    }

    /** Put something online, for a tenant who may start something from the catalog. */
    @Override
    public @NonNull List<LinkActionState> headerLinks(@NonNull PanelRequest request) {
        return AdminDashboard.putOnlineLinks(request, InstanceTemplateParts.offersTenantCatalog(request.access()));
    }

    @Override
    public @NonNull WidgetTree widgets(@NonNull AccessContext accessContext) {
        Panel manage = PanelRegistry.getBySlug(HohenheimSlugs.MANAGE);
        List<AppDirectory.Listed> apps = new ArrayList<>();
        // A tenant's own site that turns visitors away is no app, yet his band says so as its page leads with it.
        List<AppDirectory.Listed> attended = new ArrayList<>();
        if (manage != null) {
            apps.addAll(AppDirectory.read(manage, accessContext));
            // His apps on linked servers, as his Apps list holds them.
            apps.addAll(AppParts.heldApps(accessContext));
            apps.sort(AppParts.BY_NAME);
            attended.addAll(apps);
            attended.addAll(AppDirectory.websites(manage, accessContext));
        }
        List<WidgetInstance> widgets = new ArrayList<>();
        widgets.add(AdminDashboard.section(new WidgetInstance(HohenheimWidgets.ATTENTION.id(), Map.of())
            .withData(attention(attended, accessContext))));
        List<WidgetInstance> lead = new ArrayList<>(2);
        lead.add(new WidgetInstance(HohenheimWidgets.APPS.id(), Map.of()).withData(AdminDashboard.appsBand(
            HohenheimMicrocopy.MANAGE_DASHBOARD.of("apps"), apps, HohenheimSlugs.MANAGE, accessContext)));
        lead.add(recent());
        List<WidgetInstance> lower = new ArrayList<>(2);
        lower.add(new WidgetInstance(SectionWidget.ID, Map.of(), new WidgetTree(lead)));
        List<UsageLine> usage = TenantUsage.of(accessContext);
        if (!usage.isEmpty()) {
            lower.add(new WidgetInstance(HohenheimWidgets.TENANT_USAGE.id(), Map.of())
                .withData(new TenantUsageCard(CmsSupport.operatorWords(HohenheimMicrocopy.TENANT_USAGE, "lead"),
                    CmsSupport.operatorWords(HohenheimMicrocopy.TENANT_USAGE, "need_more"), usage)));
        }
        widgets.add(AdminDashboard.section(AdminDashboard.columns(lower, ColumnSplit.LEAD)));
        return new WidgetTree(widgets);
    }

    /** What happened lately to what this reader may see, one row per action, the newest first. */
    private static @NonNull WidgetInstance recent() {
        return new WidgetInstance(RecordsWidget.ID, Map.of(
            "title", HohenheimWidgetCopy.localized(HohenheimMicrocopy.MANAGE_DASHBOARD.of("recent")),
            "source", RecordSourceRegistry.INSTANCE.requireById(ActivitySources.VIEWABLE).idToken(),
            "rules", ActivitySources.recent(),
            "sort", ActionModel.CREATED_AT.getName(),
            "descending", true,
            "limit", 6));
    }

    /**
     * Each app whose verdict is not fine, worded as its record page leads with it and titled by its name (the band
     * lists many apps; a bare "Visitors get an error page" named none), linked to that page.
     */
    private static @NonNull List<AttentionItem> attention(@NonNull List<AppDirectory.Listed> apps,
                                                          @NonNull AccessContext access) {
        List<AttentionItem> items = attention(apps);
        ComputerAttention.places(items, HohenheimSlugs.MANAGE, place -> ComputerCare.isTold(access, place));
        return items;
    }

    static @NonNull List<AttentionItem> attention(@NonNull List<? extends AppDirectory.Listed> apps) {
        List<AttentionItem> items = new ArrayList<>();
        for (AppDirectory.Listed app : apps) {
            RecordHealth health = app.cells().health();
            AttentionSeverity severity = AttentionSeverity.ofTone(health.tone());
            RouteTarget target = AppParts.targetOf(app, HohenheimSlugs.MANAGE);
            if (severity == null || target == null) {
                continue;
            }
            items.add(new AttentionItem(severity, severity == AttentionSeverity.ERROR ? "circle-xmark"
                    : "triangle-exclamation", AppHealth.titleOf(health, app.cells().name()), health.detail(),
                target,
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_app").withArg("name", app.cells().name())));
        }
        return items;
    }
}
