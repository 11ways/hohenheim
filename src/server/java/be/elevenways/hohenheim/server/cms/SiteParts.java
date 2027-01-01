package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimRoles.Role;
import be.elevenways.hohenheim.server.upstream.UpstreamKindHandler;
import be.elevenways.hohenheim.server.upstream.UpstreamKindHandlers;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.upstream.UpstreamKindHandler;
import be.elevenways.hohenheim.server.upstream.UpstreamKindHandlers;
import be.elevenways.hohenheim.server.upstream.kinds.StreamUpstreamKind;
import be.elevenways.hohenheim.site.SiteHostnamesCell;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.hohenheim.site.SiteTls;
import be.elevenways.hohenheim.site.SiteUpstreamCell;
import be.elevenways.hohenheim.upstream.UpstreamKinds;
import be.elevenways.hohenheim.upstream.UpstreamKindInfo;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.ports.StreamPort;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.NavGroup;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.DeleteConfirmation;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RelatedPage;
import be.elevenways.zenit.cms.common.resource.ResourceArchive;
import be.elevenways.zenit.cms.common.resource.ResourceAuthority;
import be.elevenways.zenit.cms.common.resource.ResourceFieldBinding;
import be.elevenways.zenit.cms.common.resource.RecordLead;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceHealth;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.SortSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.edit.FieldAccess;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.orm.RecordRef;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * The proxied sites' shared parts, and the admin site resource and its /manage twin built from them:
 * type-discriminated settings, relation picks to auth providers and access lists, the Domains child list, the
 * placed site operations, and the write verbs as domain operations ({@link SiteWrites}).
 *
 * AIDEV-NOTE: the /manage twin is a NARROWING, never a gate of its own: its rows are the sites the caller manages
 * ({@link TenantScopes#SITES}), its form edits three metadata columns and the settings the site's kind gives its
 * manager, it creates and deletes nothing and keeps no trash or history; the operations' authorizers and the model's
 * write hooks judge every writer alike.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class SiteParts {

    /**
     * The node role under which both panels register the site entries: one fact for the panels and the health fixes.
     */
    static final Role ROLE = Role.PROXY;

    /** Virtual column names (renderer cells). */
    static final String HOSTNAMES_COLUMN = "hostnames";
    static final String UPSTREAM_COLUMN = "upstream";
    static final String TLS_COLUMN = "tls";

    /** @return whether this node's panels register the site entries ({@link #ROLE}) */
    static boolean registered() {
        return HohenheimRoles.anyEnabled(ROLE);
    }

    /** The Addresses tab's slug, which the domain entries name as their parent tab. */
    public static final String DOMAINS_TAB = HohenheimSlugs.DOMAINS;

    /**
     * The Addresses tab, in the overview card's word: the framework's child list over the panel's domain entry (its
     * /manage twin there), narrowed to the site, without the app column every row would repeat; whether each name
     * points here and what HTTPS gives it are the address list's own columns, and a domain row's own action requests
     * a certificate.
     *
     * AIDEV-NOTE: the rows, their edit and remove, the add link with its parent preset, the scope and a trashed site's
     * read-only state are the child list's own; what a hostless site's empty tab tells the reader is the domain list's
     * own empty description (DomainParts). A linked server's site opens this tab too: it lists that server's kept
     * addresses of that site (the address list's held records, DomainParts.HELD), drawn as that list draws them, and
     * offers no add, edit or remove.
     */
    public static final ChildList<Row> DOMAINS = ChildList.<Row>sections(DOMAINS_TAB,
            HohenheimMicrocopy.APP_OVERVIEW.of("addresses"), HohenheimSlugs.DOMAINS)
        .hide(HohenheimSlugs.DOMAINS, DomainParts.APP_COLUMN)
        // A stream is reached on its own port, never at an address: it has no Addresses tab.
        .visibleWhen((site, access) -> reachOf(site).asksAddress())
        .servingHeld();

    /**
     * The Protection tab, in the overview card's word: first the whole app's protection (the site's own access list,
     * {@link AppOverview#protectionBand}), then the framework's child list over the panel's protected-path entry (its
     * /manage twin there) under the site, headed as the paths that carry their own. Protect a path is the record
     * heading's action only; the section never offers it again.
     * A TLS passthrough site terminates nothing here, so it has no paths to protect and no tab.
     *
     * AIDEV-NOTE: a site guarded as a whole used to read "No protected paths yet" here, as if unguarded: the band says
     * what guards every address before the list says which paths differ.
     *
     * @param paths the protected-path entry of the panel the tab is in
     */
    private static @NonNull ChildList<Row> protectedPaths(@NonNull PanelResource<Row> paths) {
        return ChildList.<Row>of(paths)
            .label(HohenheimMicrocopy.APP_OVERVIEW.of("protection"))
            .visibleWhen((site, access) -> servesHttp(site))
            .widgets(AppOverview::protectionBand)
            .heading(HohenheimSlugs.PROTECTED_PATHS,
                (site, access) -> HohenheimMicrocopy.APP_OVERVIEW.of("paths_own_protection"));
    }

    /**
     * The Redirects tab: the framework's child list over the panel's redirect entry (its /manage twin there), under
     * the site. Like protection, only a site that answers HTTP itself has one. A linked server's site opens it too: it
     * lists the redirects that server keeps of it, offering no add, edit or remove.
     *
     * @param redirects the redirect entry of the panel the tab is in
     */
    private static @NonNull ChildList<Row> redirects(@NonNull PanelResource<Row> redirects) {
        return ChildList.<Row>of(redirects)
            .label(HohenheimMicrocopy.SITE_REDIRECT.of("plural"))
            .visibleWhen((site, access) -> servesHttp(site))
            .servingHeld();
    }

    /** In the command palette the site of an app opens that app, so it is not named again where the app itself stands. */
    private static final BiFunction<List<Row>, AccessContext, Function<Row, @Nullable RecordRef>> SERVED_APP =
        (rows, access) -> row -> {
            Integer app = row.get(SiteModel.INSTANCE_ID);
            return app == null ? null : RecordRef.of(InstanceModel.MODEL_ID, app);
        };

    private SiteParts() {
    }

    /** @return the operator's site resource: every site, the full form, the trash and the history */
    public static @NonNull PanelResource<Row> admin() {
        return entry(HohenheimIds.id("site"))
            // Reached through the Apps list, whose toolbar links this list (HohenheimPanel's sidebar note); its pages
            // mark Apps in the sidebar.
            .showInNav(false)
            .standsUnder(HohenheimSlugs.APPS)
            .health(AppHealth.sites(false))
            .list(adminList())
            .form(ResourceForm.<Row>of(SiteWrites.ADMIN_FORM)
                .landingTab(RecordOverview.SLUG)
                .tabLabel(HohenheimMicrocopy.APP_OVERVIEW.of("configuration"))
                .lead(SiteParts::lead)
                // The instance pick shows only for the instance kind (SiteWrites.ADMIN_FORM's showWhen); switching a
                // site away from that kind clears its link instead of leaving it unreachable. A site whose reach no
                // sign-in can gate (a stream) is offered no auth provider pick: its save refuses one.
                .bindings(List.of(ResourceFieldBinding.of(SiteModel.AUTH_PROVIDER_ID.getName(),
                    FieldAccess.customRecordAware((access, record) -> record instanceof Row site
                        && !reachOf(site).gatedBySignIn() ? FieldAccess.Decision.HIDDEN
                        : FieldAccess.Decision.EDITABLE)
                        .readableWhere(access -> signInGated()))))
                // The create stages both without a form entry; a revision restore must still own them.
                .restorableOutsideForm(Set.of(SiteModel.SLUG.getName(), SiteModel.STATUS.getName()))
                .createDefaults((access, panel) -> SiteParts.createDefaults(access))
                .createdRecordUrl(SiteParts::createdRecordUrl)
                .build())
            .writes(ResourceMutations.rows()
                .create(SiteWrites.CREATE)
                .update(SiteWrites.UPDATE, SiteOperationHandlers::revisionOf)
                .delete(SiteWrites.DELETE)
                .build())
            .deleteConfirmation(DeleteConfirmation.<Row>of(deleteBody(null))
                .forRow((site, request) -> deleteBody(site)))
            // The Trash restores and purges through core's archive operations (installation administration).
            .archive(ResourceArchive.of(SiteWrites.RESTORE, SiteWrites.RESTORE_MANY, SiteWrites.PURGE,
                SiteWrites.PURGE_MANY, ResourceAuthority.<Row>builder().delete(HohenheimPanel.ACCESS, null).build()))
            .actions(SiteActions.operator())
            .tabs(ResourceTabs.<Row>of(List.of(AppOverview.siteTab(), DOMAINS, InstanceFilesPage.onSites(),
                    SiteBackupParts.tab(), protectedPaths(ProtectedPathParts.admin()), redirects(SiteRedirectParts.admin()),
                    new SiteTrafficPage(), new SiteAccessLogPage(), new SiteDevSessionsPage(),
                    // Operators only, as on an app: the manage twin never lists it.
                    InstanceMigratePage.onSites()))
                .withHistory().historyInStrip().withContributions())
            .relatedPages(
                // The hostname catalog itself: nav-hidden, so without this entry the only way to the cross-site
                // domain list was a hand-typed URL.
                RelatedPage.toPeer(HohenheimSlugs.DOMAINS),
                RelatedPage.toPeer(HohenheimSlugs.AUTH_PROVIDERS),
                RelatedPage.toPeer(HohenheimSlugs.PREVIEWS))
            .build();
    }

    /**
     * @return the /manage twin: the sites the caller manages, their three metadata columns and their manager's
     *         settings, the switches; no create, delete, clone, rollback, trash or history
     */
    public static @NonNull PanelResource<Row> manage() {
        // Reached from the Apps list's toolbar on the main address (ManagePanel's sidebar note); its pages mark Apps in
        // the sidebar there. Through a project's address it is a row of the rail beside Apps (board FO137): a site of
        // its own is an address, never an app, so the project's people reach theirs, with their actions, from the
        // menu. The operator tabs a delegate needs plus the CONTRIBUTED ones (the generic access matrix, so a manage
        // holder can delegate from /manage).
        return ManageTwin.reached(entry(ManageTwin.id("site")), TenantScopes.SITES,
                ResourceTabs.<Row>of(List.of(AppOverview.siteTab(), DOMAINS, InstanceFilesPage.onSites(),
                    protectedPaths(ProtectedPathParts.manage()), redirects(SiteRedirectParts.manage()),
                    new SiteTrafficPage(), new SiteAccessLogPage())).withContributions())
            .standsUnder(HohenheimSlugs.APPS)
            .shownOnlyAtDoors()
            // Beside Apps, before People, in the rail through a project's address.
            .navGroup(NavGroup.DEFAULT)
            .navOrder(21)
            // The rail row's nav-only probe: a person of the project managing no site is shown no empty row.
            .hasInScopeRecords(HohenheimAccess::managesAnySite)
            // The tenant's words, where the toolbar, the heading and the command palette read them: never the
            // operator's "served from this host".
            .description(HohenheimMicrocopy.MANAGE_APP.of("website_apps_hint"))
            // One of the tenant's apps, as the Apps list words it: what the landing's Recent rows name its kind.
            .recordLabel(HohenheimMicrocopy.APP_LIST.of("singular"))
            .health(AppHealth.sites(true))
            .list(ResourceList.rows(TableSpec.<Row>builder()
                    .column(ColumnSpec.fromField(SiteModel.NAME).build())
                    .column(ColumnSpec.fromField(SiteModel.ENABLED).build())
                    .build())
                .paletteAbout(SERVED_APP)
                .chrome(ListChrome.MINIMAL)
                .facets().ruleFilters()
                .search(SiteModel.NAME, SiteModel.SLUG, SiteModel.DESCRIPTION)
                .build())
            .form(ResourceForm.<Row>of(SiteWrites.MANAGE_FORM)
                .landingTab(RecordOverview.SLUG)
                .tabLabel(HohenheimMicrocopy.APP_OVERVIEW.of("configuration"))
                .lead(SiteParts::lead)
                .bindings(List.of(
                    ResourceFieldBinding.of(SiteModel.NAME.getName(), FieldAccess.ALWAYS_EDITABLE),
                    ResourceFieldBinding.of(SiteModel.ENABLED.getName(), FieldAccess.ALWAYS_EDITABLE),
                    ResourceFieldBinding.of(SiteModel.DESCRIPTION.getName(), FieldAccess.ALWAYS_EDITABLE),
                    // The kind is the operator's; shown so the settings drawn are the site's own kind's, which are
                    // only those its manager changes (SiteWrites.MANAGE_FORM): a kind giving none draws no box.
                    ResourceFieldBinding.of(SiteModel.UPSTREAM_KIND.getName(), FieldAccess.alwaysReadonly())))
                .build())
            .writes(ResourceMutations.rows()
                .update(SiteWrites.MANAGE_UPDATE, SiteOperationHandlers::revisionOf)
                .build())
            .actions(SiteActions.delegated())
            .build();
    }

    /** The identity, nav placement and plain row reads both twins share. */
    private static PanelResource.@NonNull Builder<Row> entry(@NonNull Identifier id) {
        return PanelResource.builder(id, HohenheimSlugs.SITES, SiteOperations.SITE)
            .label(HohenheimMicrocopy.SITE.of("plural"))
            .recordLabel(HohenheimMicrocopy.SITE.of("singular"))
            .description(HohenheimMicrocopy.SITE.of("nav_hint"))
            .icon(Icon.of("globe"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .navOrder(20)
            .reads(ResourceReads.rows());
    }

    /**
     * The one list an operator lives in: hundreds of sites, a real rule vocabulary, and saved views are how they are
     * reached.
     *
     * AIDEV-NOTE: STATUS is deliberately absent: SiteModel.STATUS declares exactly ONE member, so its column rendered
     * the same pill on every row. The hostname/upstream/TLS cells each cost one small query per rendered row
     * (page-capped); the upstream kind filter stays DECLARED without a visible column, so it renders labeled in the
     * filter strip instead of duplicating the badge the upstream cell already draws.
     */
    private static @NonNull ResourceList<Row> adminList() {
        HeldRecords<Row> held = HELD;
        TableSpec<Row> table = TableSpec.<Row>builder()
            // The slug names this site in every generated path, container name and log line, so it reads under the
            // name instead of costing a column of its own.
            .column(ColumnSpec.fromField(SiteModel.NAME).filterable().subtext("slug").build())
            .column(ResourceHealth.column())
            .column(ColumnSpec.fromField(SiteModel.SLUG).hidden().build())
            .column(ColumnSpec.virtual(HOSTNAMES_COLUMN, HohenheimMicrocopy.SITE.of("hostnames"))
                .renderer(HohenheimTemplateIds.CELL_SITE_HOSTNAMES).build())
            .column(ColumnSpec.virtual(UPSTREAM_COLUMN, HohenheimMicrocopy.SITE.of("upstream"))
                .renderer(HohenheimTemplateIds.CELL_SITE_UPSTREAM).build())
            .column(ColumnSpec.virtual(TLS_COLUMN, HohenheimMicrocopy.SITE.of("tls"))
                .renderer(HohenheimTemplateIds.CELL_STATE_LINE).build())
            // Enabled reads as ROW STATE (a disabled site renders muted, the strip keeps the tri-state filter)
            // instead of costing a column; the picker still offers it.
            .column(ColumnSpec.fromField(SiteModel.ENABLED).filterable().hidden().build())
            // Off the default view: most sites gate nothing, so a column of blanks would push the actions column
            // into horizontal scroll at laptop widths. The column picker (and the advanced filter) still offer it.
            .column(ColumnSpec.fromField(SiteModel.ACCESS_LIST_ID)
                .relation(RelationPick.of(SiteModel.ACCESS_LIST_ID, AccessListModel.MODEL_ID).build())
                .hidden().build())
            .column(ColumnSpec.fromField(SiteModel.UPSTREAM_KIND).filterable().hidden().build())
            .column(ColumnSpec.fromField(SiteModel.CREATED_AT).filterable().hidden().build())
            .filter(FilterSpec.leaf(SiteModel.NAME, CoreTypes.CONTAINS)
                .label(FieldLabels.labelFor(SiteModel.NAME)).build())
            .filter(FilterSpec.leaf(SiteModel.UPSTREAM_KIND, CoreTypes.EQUALS)
                .label(FieldLabels.labelFor(SiteModel.UPSTREAM_KIND)).build())
            .filter(FilterSpec.leaf(SiteModel.ENABLED, CoreTypes.IS_TRUE, CoreTypes.IS_FALSE)
                .label(FieldLabels.labelFor(SiteModel.ENABLED)).build())
            .filter(FilterSpec.leaf(SiteModel.CREATED_AT, CoreTypes.BETWEEN, CoreTypes.GTE, CoreTypes.LTE)
                .label(FieldLabels.labelFor(SiteModel.CREATED_AT)).build())
            .filter(FilterSpec.globalLeaf(ResourceList.ARCHIVED_FILTER,
                CmsMicrocopy.COPY.of("trashed", "filter"),
                ResourceList.ARCHIVED_FILTER, CoreTypes.IS_TRUE, CoreTypes.IS_FALSE).build())
            .defaultSort(SortSpec.desc(SiteModel.CREATED_AT.getName()))
            .rowClasses(row -> Boolean.TRUE.equals(row.get(SiteModel.ENABLED)) ? "" : "hh-site-disabled")
            .build();
        return ResourceList.rows(table)
            .paletteAbout(SERVED_APP)
            // The notice about a silent server stands over the rows it speaks of (board FO119).
            .chrome(ListChrome.DEFAULT.withNoticeOverRows(true))
            // The legacy row resource's filter tiers: facet counts, and the query and advanced builder.
            .facets().ruleFilters()
            // An operator looks a site up by what they call it, by what the paths call it, or by their note on it.
            .search(SiteModel.NAME, SiteModel.SLUG, SiteModel.DESCRIPTION)
            // A deleted site lands in the Trash, from where it is restored (the model's save, so every site write
            // hook runs and the quota re-books the slot) or deleted for good.
            .trash()
            // The board's last column (FO119), and its filter order: Serves, Enabled, Server.
            .held(held, null, SiteModel.ENABLED.getName())
            .notice(held::notice)
            .toolNote(access -> held.counted(access, Models.get(SiteModel.class).find().count()))
            .computed(Objects.requireNonNull(table.column(HOSTNAMES_COLUMN)), (row, request) -> addressCellOf(row))
            .computed(Objects.requireNonNull(table.column(UPSTREAM_COLUMN)), (row, request) -> upstreamCellOf(row))
            // A site answering on no address (a stream) has no HTTPS state: its cell stays blank.
            .computed(Objects.requireNonNull(table.column(TLS_COLUMN)), (row, request) -> reachOf(row).asksAddress()
                ? StateLineCell.of(tlsOf(row), null) : null)
            .build();
    }

    /**
     * The operator's Sites list's declaration of every linked server's sites: their shared records as this server
     * keeps them, drawn by this list's own cells from those records, the same server's kept addresses and apps, and
     * the TLS line and verdict it told (SiteStates); a silent server's say when it last answered.
     *
     * AIDEV-NOTE: a held site's row opens this entry's own page (its overview and its Addresses tab, the parts that
     * serve a held record), where its switch runs on its server; the list offers no action on it. Since board FO137 a
     * site is no app, so this list is where a linked server's sites are reached. No cell reads this process under its
     * id, which names another server's site.
     */
    private static final HeldRecords<Row> HELD = ClusterLists.declareRows(HohenheimIds.id("site"),
            access -> List.copyOf(ClusterLists.rows(Models.get(SiteModel.class), SiteModel.MODEL_ID)),
            "held_band_sites", "list_site_count")
        .cells(SiteParts::heldCell)
        .health(SiteParts::heldHealth)
        .opens(ClusterLists.opensOn(HohenheimSlugs.SITES))
        .build();

    /** @return a held site's cell, from its kept record and what its server told; null where nothing is known */
    private static @Nullable Object heldCell(@NonNull Row row, @NonNull ColumnSpec column) {
        KeptRow site = (KeptRow) row;
        HeldRecords.Holder server = Objects.requireNonNull(ClusterLists.holderOf(site), "a held site's server");
        if (!site.readable()) {
            return SiteModel.NAME.getName().equals(column.name()) ? site.title()
                : TLS_COLUMN.equals(column.name()) ? ClusterLists.unreadableLine(server) : null;
        }
        return switch (column.name()) {
            case HOSTNAMES_COLUMN -> addressCellOf(site, reachOf(site).asksAddress() ? keptDomainsOf(site) : List.of());
            case UPSTREAM_COLUMN -> upstreamCellOf(site, keptInstanceTitle(site), null);
            case TLS_COLUMN -> !reachOf(site).asksAddress() ? null : server.silent()
                ? ClusterLists.lastSeen(server, CmsSupport.currentReader()) : toldTls(site, server);
            default -> column.source() == null ? null : site.get(column.source().getName());
        };
    }

    /**
     * @return a held site's verdict as its server told it; a silent one's is its page's one saying so
     *         ({@link AppOverview#silentBand}), an unreadable one says so, an untold one none
     */
    private static @Nullable RecordHealth heldHealth(@NonNull Row row) {
        KeptRow site = (KeptRow) row;
        HeldRecords.Holder server = Objects.requireNonNull(ClusterLists.holderOf(site), "a held site's server");
        if (server.silent()) {
            return AppOverview.silentBand(server);
        }
        Map<String, @Nullable Map<?, ?>> told = ClusterLists.told(SiteStates.SITE_KIND);
        if (!site.readable() || (told.containsKey(site.listKey()) && told.get(site.listKey()) == null)) {
            return ClusterLists.unreadable(server);
        }
        try {
            Map<?, ?> state = told.get(site.listKey());
            return state == null ? null : ToldFacts.healthOf(state.get("health"));
        } catch (ToldFacts.Unreadable unreadable) {
            return ClusterLists.unreadable(server);
        }
    }

    /** @return the TLS line a held site's server told, the unreadable line for one this build cannot read */
    private static @Nullable StateLineCell toldTls(@NonNull KeptRow site, HeldRecords.@NonNull Holder server) {
        Map<String, @Nullable Map<?, ?>> told = ClusterLists.told(SiteStates.SITE_KIND);
        if (!told.containsKey(site.listKey())) {
            return null;
        }
        try {
            Map<?, ?> state = told.get(site.listKey());
            if (state == null) {
                throw new ToldFacts.Unreadable("site state");
            }
            return ToldFacts.lineOf(state.get("tls"));
        } catch (ToldFacts.Unreadable unreadable) {
            return ClusterLists.unreadableLine(server);
        }
    }

    /** @return a held site's names as its server keeps them, in stored order */
    static @NonNull List<Row> keptDomainsOf(@NonNull KeptRow site) {
        List<Row> domains = new ArrayList<>(ClusterLists.grouped(Models.get(SiteDomainModel.class),
            SiteDomainModel.MODEL_ID, SiteDomainModel.SITE_ID.getName())
            .getOrDefault(ClusterLists.sibling(site, site.get(SiteModel.ID)), List.of()));
        domains.sort(Comparator.comparing(domain -> (Integer) domain.get(SiteDomainModel.ID),
            Comparator.nullsLast(Comparator.naturalOrder())));
        return domains;
    }

    /** @return the name of the app a held site serves, as its server keeps it; null for none kept */
    private static @Nullable String keptInstanceTitle(@NonNull KeptRow site) {
        Object instanceId = site.get(SiteModel.INSTANCE_ID);
        KeptRow instance = instanceId == null ? null : ClusterLists.byKey(Models.get(InstanceModel.class),
            InstanceModel.MODEL_ID).get(ClusterLists.sibling(site, instanceId));
        return instance == null || !instance.readable() ? null
            : Models.get(InstanceModel.class).getDisplayTitle(instance);
    }

    /**
     * Prefill from the instance page's Expose action ({@code ?upstream_kind=hohenheim:instance&instance_id=N});
     * render-time only, the submit still runs full coercion and the upstream-instance narrowing. A malformed prefill
     * reads as absent: the bare form renders.
     */
    /** The line under a site's heading: what it serves; none on the create form. */
    private static @Nullable RecordLead lead(@NonNull Row site, @NonNull AccessContext access) {
        return site.get(SiteModel.ID) == null ? null
            : new RecordLead(AppOverview.siteLead(site, access.conduit()), null);
    }

    private static @NonNull Map<String, Object> createDefaults(@NonNull AccessContext access) {
        Map<String, Object> values = new LinkedHashMap<>(SiteWrites.ADMIN_FORM.defaultValues());
        Conduit conduit = access.conduit();
        String kind = CmsSupport.prefill(conduit, HohenheimParams.UPSTREAM_KIND_PREFILL);
        if (kind != null && UpstreamKinds.registry().get(Identifier.tryParse(kind)) != null) {
            values.put(SiteModel.UPSTREAM_KIND.getName(), kind);
        }
        Integer instanceId = CmsSupport.prefill(conduit, HohenheimParams.INSTANCE_ID_PREFILL);
        if (instanceId != null) {
            values.put(SiteModel.INSTANCE_ID.getName(), instanceId);
        }
        return Map.copyOf(values);
    }

    /**
     * Where a surface links a site: its front door, the overview, never the bare record URL (for an operator who may
     * edit, that URL is the edit form; see {@link InstanceParts#recordRoute}).
     */
    static @NonNull RouteTarget recordRoute(@NonNull String panel, @NonNull Object siteId) {
        return CmsRoutes.subpage(panel, HohenheimSlugs.SITES, siteId, RecordOverview.SLUG);
    }

    /**
     * A brand-new site lands on its Domains tab: a filled first hostname still leads to where the second one, the
     * certificate and the TLS switches live, and a blank one means the site has nothing to answer on yet.
     */
    private static @NonNull RouteTarget createdRecordUrl(@NonNull Row site, @NonNull PanelRequest request) {
        return CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.SITES, site.get(SiteModel.ID), DOMAINS_TAB);
    }

    /**
     * The delete dialog NAMING what stops answering, the whole consequence of a site delete: its hostnames, the app it
     * exposes when it exposes one, or a stream's ports ({@link #siteBody}). The record-less fallback can only say the
     * generic part.
     *
     * @param site the site, null for the record-less fallback
     */
    private static @NonNull ConfirmationSpec deleteBody(@Nullable Row site) {
        return DeleteConfirmation.body(site == null ? HohenheimMicrocopy.SITE.of("delete_confirm")
            : siteBody(site, "delete_confirm_no_hostnames", "delete_confirm_hostnames", "delete_confirm_exposing",
                "delete_confirm_ports"));
    }

    /**
     * THE body rule of the site dialogs (delete, switch off, switch on), read from the site's reach: a site reached on
     * its own ports ({@link PutOnlineReach#PORTS}, a stream) has no hostnames and no previews, so {@code ports} names
     * the ports it forwards; any other gets {@code none} when no hostname is bound, {@code exposing} naming the app
     * when the site exposes one ({@link #exposedAppOf}), else {@code hostnames}. Each carries the site's name, so no
     * dialog claims an app a redirect never had or hostnames a stream never had.
     *
     * AIDEV-NOTE: separate bodies, never one with an empty list: microcopy args echo verbatim, so an empty hostname or
     * port list would render a dangling colon (a stream whose settings name no port gets {@code none}). Each list
     * body carries its {@code count}, so one hostname or port reads in the singular.
     *
     * @param exposing the app-naming body, null when the dialog words every kind alike
     */
    static @NonNull Microcopy siteBody(@NonNull Row site, @NonNull String none, @NonNull String hostnames,
                                       @Nullable String exposing, @NonNull String ports) {
        String name = String.valueOf((Object) site.get(SiteModel.NAME));
        return switch (reachOf(site)) {
            case PORTS -> {
                List<String> forwarded = portsOf(site);
                yield forwarded.isEmpty() ? HohenheimMicrocopy.SITE.of(none).withArg("name", name)
                    : HohenheimMicrocopy.SITE.of(ports).withArg("name", name)
                        .withArg("ports", DeleteImpact.join(forwarded)).withArg("count", forwarded.size());
            }
            case WEBSITE, NONE -> {
                // A linked server's site names the addresses and the app its server keeps of it, never this server's
                // of a site of that number.
                KeptRow held = site instanceof KeptRow kept ? kept : null;
                List<String> bound = held == null ? DeleteImpact.hostnamesOfSite(site.get(SiteModel.ID))
                    : keptDomainsOf(held).stream()
                        .map(domain -> String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME))).toList();
                if (bound.isEmpty()) {
                    yield HohenheimMicrocopy.SITE.of(none).withArg("name", name);
                }
                String app = exposing == null ? null : held != null ? keptInstanceTitle(held) : exposedAppOf(site);
                Microcopy body = HohenheimMicrocopy.SITE.of(app == null ? hostnames : exposing).withArg("name", name)
                    .withArg("hostnames", DeleteImpact.join(bound)).withArg("count", bound.size());
                yield app == null ? body : body.withArg("app", app);
            }
        };
    }

    /** @return the public ports a site listens on itself ({@code port/protocol}), its kind's fact; empty for a website */
    private static @NonNull List<String> portsOf(@NonNull Row site) {
        UpstreamKindInfo info = kindOf(site);
        return info == null ? List.of() : info.proxyPorts(RawValues.map(site.get(SiteModel.SETTINGS))).stream()
            .map(port -> port.hostPort() + "/" + port.protocol()).toList();
    }

    /**
     * @return the name of the app this site exposes, null when its kind exposes none (the kind's
     *         {@code requiresInstance} fact: a redirect, a static root, an address), the kind is unknown, or its app is
     *         deleted (trashed included) or no longer resolves, so a dialog never claims an app that is not there
     */
    static @Nullable String exposedAppOf(@NonNull Row site) {
        UpstreamKindHandler kind = UpstreamKindHandlers.getHandler((String) site.get(SiteModel.UPSTREAM_KIND));
        if (kind == null || !kind.requiresInstance()) {
            return null;
        }
        return DeleteImpact.liveInstanceNameOf(site.get(SiteModel.INSTANCE_ID));
    }

    /**
     * The named refusal when this site serves the hostname this request arrived on: switching it off or deleting it
     * from inside the panel removes the only route back to the surface that could put it back.
     *
     * AIDEV-NOTE: a request that reached the backend directly (an ssh forward to its port arrives at a hostname no
     * site domain covers) is refused nothing, which is exactly the recovery path this refusal must not close.
     *
     * @param key the refusal's microcopy key, one per verb
     */
    static @Nullable Microcopy panelLockoutReason(@NonNull String key, @NonNull Row site,
                                                  @Nullable AccessContext accessContext) {
        String host = DeleteImpact.adminHostnameOfSite(site.get(SiteModel.ID),
            accessContext == null ? null : accessContext.conduit());
        if (host == null) {
            return null;
        }
        return HohenheimMicrocopy.SITE.of(key).withArg("host", host);
    }

    /**
     * Writing a row under a site (a domain, a protected path) demands {@code manage} on that site, and so does a create
     * under it (its tab's add link, the create form, the submit); a create from the list itself is offered only while
     * the caller manages any site to put the row under.
     *
     * AIDEV-NOTE: reachesRecord, never canManageSite: this runs once per RENDERED ROW, and the per-record walk would
     * be a grant-store round trip per row on a page whose own scope criteria already asked the same question
     * set-wise. The write pipeline's {@code TenantWrites} freeze stays the gate; this decides the affordance, so a
     * view-only delegate is never shown a control that can only refuse. The list's create asks MANAGE, never the
     * list's own read scope: a tenant who only views an app reads its addresses and is offered no Add address.
     *
     * @param siteId the child model's site column
     */
    static @NonNull ResourceAuthority<Row> childAuthority(@NonNull IntegerField siteId) {
        return ResourceAuthority.<Row>builder()
            .write(null, (row, access) -> HohenheimAccess.reachesRecord(access, SiteModel.MODEL_ID, row.get(siteId),
                HohenheimCapabilities.MANAGE))
            .create(null, HohenheimAccess::managesAnySite)
            .createUnder((site, access) -> site instanceof Integer id
                && HohenheimAccess.reachesRecord(access, SiteModel.MODEL_ID, id, HohenheimCapabilities.MANAGE))
            .build();
    }

    static @NonNull List<Row> domainsOf(@NonNull Row site) {
        return Models.get(SiteDomainModel.class).findBySiteId(site.get(SiteModel.ID));
    }

    /** The list's address cell: a site's hostnames, or every public port a site reached on its own ports forwards. */
    static @NonNull SiteHostnamesCell addressCellOf(@NonNull Row site) {
        return addressCellOf(site, reachOf(site).asksAddress() ? domainsOf(site) : List.of());
    }

    /** {@link #addressCellOf(Row)} over the site's hostnames already read. */
    static @NonNull SiteHostnamesCell addressCellOf(@NonNull Row site, @NonNull List<Row> domains) {
        return switch (reachOf(site)) {
            case PORTS -> {
                // One row names every port, never "25 +4": a mail server's ports are the app's address.
                List<StreamPort> ports = StreamUpstreamKind.portsOf(RawValues.map(site.get(SiteModel.SETTINGS)));
                yield new SiteHostnamesCell(ports.isEmpty() ? null : StreamUpstreamKind.labels(ports), 0);
            }
            case WEBSITE, NONE -> hostnamesCellOf(domains);
        };
    }

    /** The first of these names plus how many more there are. */
    static @NonNull SiteHostnamesCell hostnamesCellOf(@NonNull List<Row> domains) {
        if (domains.isEmpty()) {
            return new SiteHostnamesCell(null, 0);
        }
        return new SiteHostnamesCell(String.valueOf((Object) domains.get(0).get(SiteDomainModel.HOSTNAME)),
            domains.size() - 1);
    }

    /**
     * Whether HTTPS works for the site's names: read from the certificates that cover them, never from force_ssl, so a
     * name forced without a working certificate is the one red state.
     */
    static @NonNull SiteTls tlsOf(@NonNull Row site) {
        return tlsOf(domainsOf(site), tlsPassthrough(site), AppHealth.workingNames());
    }

    /**
     * {@link #tlsOf(Row)} over names already read, so a list of apps reads its domains and the working
     * certificates once.
     *
     * @param passthrough whether these names belong to a TLS passthrough site, which terminates nothing here
     */
    static @NonNull SiteTls tlsOf(@NonNull List<Row> domains, boolean passthrough, @NonNull Set<String> working) {
        if (domains.isEmpty()) {
            return SiteTls.NONE;
        }
        if (passthrough) {
            return SiteTls.NOT_USED;
        }
        // The one red state is the health verdict's own rule, so this cell and the site's health can never disagree.
        if (AppHealth.forcedWithoutCertificate(domains, working, false) != null) {
            return SiteTls.BROKEN;
        }
        int exact = 0;
        int covered = 0;
        for (Row domain : domains) {
            if (!AppHealth.exact(domain)) {
                continue;
            }
            exact++;
            if (CertificateCoverage.covers(working, domain.get(SiteDomainModel.HOSTNAME))) {
                covered++;
            }
        }
        if (exact == 0) {
            return SiteTls.PATTERNS;
        }
        return covered == exact ? SiteTls.WORKS : covered > 0 ? SiteTls.PARTIAL : SiteTls.MISSING;
    }

    /** What the site's upstream is, in the words its list cell, its overview and the Apps list use. */
    static @NonNull Microcopy upstreamLabel(@NonNull Row site) {
        UpstreamKindHandler handler = UpstreamKindHandlers.getHandler(
            String.valueOf((Object) site.get(SiteModel.UPSTREAM_KIND)));
        return handler != null ? handler.getLabel() : HohenheimMicrocopy.SITE.of("upstream");
    }

    static @NonNull SiteUpstreamCell upstreamCellOf(@NonNull Row site) {
        String instanceName = null;
        String instanceUrl = null;
        Integer instanceId = site.get(SiteModel.INSTANCE_ID);
        if (instanceId != null) {
            Row instance = Models.get(InstanceModel.class).findById(instanceId);
            if (instance != null) {
                instanceName = Models.get(InstanceModel.class).getDisplayTitle(instance);
                instanceUrl = InstanceParts.recordRoute(HohenheimSlugs.ADMIN, instance, null).toUrl();
            }
        }
        return upstreamCellOf(site, instanceName, instanceUrl);
    }

    /**
     * {@link #upstreamCellOf(Row)} with the app it serves already named: a linked server's site names the app its
     * server keeps, linked nowhere here.
     *
     * @param instanceName the name of the app the site serves, null for none
     * @param instanceUrl  where that app opens, null where it opens nothing
     */
    static @NonNull SiteUpstreamCell upstreamCellOf(@NonNull Row site, @Nullable String instanceName,
                                                    @Nullable String instanceUrl) {
        String kindKey = String.valueOf((Object) site.get(SiteModel.UPSTREAM_KIND));
        UpstreamKindHandler handler = UpstreamKindHandlers.getHandler(kindKey);
        Microcopy label = upstreamLabel(site);
        String icon = handler != null && handler.getIcon() != null ? handler.getIcon().name() : null;
        String color = handler != null ? BadgeColor.tokenOf(handler.color()) : null;

        String summary = null;
        if (handler != null && instanceName == null) {
            Map<String, Object> settings = RawValues.map(site.get(SiteModel.SETTINGS));
            summary = handler.upstreamSummary(settings);
        }
        return new SiteUpstreamCell(kindKey, label, icon, color, summary, instanceName, instanceUrl);
    }

    static boolean tlsPassthrough(@Nullable Row site) {
        return site != null && SiteModel.UPSTREAM_TLS_PASSTHROUGH.equals(site.get(SiteModel.UPSTREAM_KIND));
    }

    /** @return how a site is reached, its kind's fact; a website for a kind this build does not know */
    static @NonNull PutOnlineReach reachOf(@Nullable Row site) {
        UpstreamKindInfo info = kindOf(site);
        return info == null ? PutOnlineReach.WEBSITE : info.putOnlineReach();
    }

    /**
     * The sites whose reach a sign-in can gate ({@link #reachOf} as criteria): those of a missing, unknown or gated
     * kind, so every site but those of a registered kind whose reach no sign-in gates.
     *
     * @return null when every registered kind is gated by sign-in
     */
    private static @Nullable Criteria signInGated() {
        List<String> ungated = new ArrayList<>();
        for (UpstreamKindInfo info : UpstreamKinds.registry()) {
            Identifier id = UpstreamKinds.registry().idOf(info);
            if (id != null && !info.putOnlineReach().gatedBySignIn()) {
                ungated.add(id.toString());
            }
        }
        return ungated.isEmpty() ? null : SiteModel.UPSTREAM_KIND.notIn(ungated);
    }

    /** @return a site's kind, null for a kind this build does not know */
    private static @Nullable UpstreamKindInfo kindOf(@Nullable Row site) {
        Identifier kind = site == null ? null : Identifier.tryParse(String.valueOf((Object) site.get(
            SiteModel.UPSTREAM_KIND)));
        return kind == null ? null : UpstreamKinds.registry().get(kind);
    }

    /**
     * Whether the proxy decodes HTTP for a site, so it has paths to protect: a TLS passthrough site is handed on by
     * name and a stream on a port of its own, both unread.
     */
    static boolean servesHttp(@Nullable Row site) {
        return switch (reachOf(site)) {
            case WEBSITE -> !tlsPassthrough(site);
            case PORTS, NONE -> false;
        };
    }
}
