package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.CertCoverage;
import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.CheckTarget;
import be.elevenways.hohenheim.server.outside.CheckTargets;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.hohenheim.server.tls.AcmeService;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.tls.CertificateExpiry;
import be.elevenways.hohenheim.server.tls.HostnameReach;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.CmsTemplateIds;
import be.elevenways.zenit.cms.common.render.table.RecordLink;
import be.elevenways.zenit.cms.common.render.table.RecordLinksCell;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.QuickCreateSpec;
import be.elevenways.zenit.cms.common.resource.RecordLead;
import be.elevenways.zenit.cms.common.resource.ResourceFieldBinding;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.CellMapper;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.cms.server.panel.PartsReads;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.data.RowScope;
import be.elevenways.zenit.common.edit.FieldAccess;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The site domain entries' shared parts, and the admin domain resource and its /manage twin built from them.
 *
 * AIDEV-NOTE: a domain is a hostname row of a site, hidden from the sidebar and reached through a site's Domains tab.
 * The route claim, hostname canonicalization and tenant column freeze are the model's write hooks
 * ({@link SiteDomainRouteInvariant}, {@code TenantWrites}), so both twins write plain rows; the /manage form is a UX
 * narrowing only, never the gate.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class DomainParts {

    /** Domains of live sites; the /manage scope narrows this same base per principal. */
    public static final RowScope ROWS = RowScope.within(HohenheimIds.id("site_domain_rows"),
        DomainParts::liveSiteScope);

    /** The "Points here" column: whether the name resolves to this proxy. */
    static final String REACH_COLUMN = "points_here";

    /** The HTTPS column: what HTTPS gives the name, and the certificate behind it. */
    static final String CERTIFICATE_COLUMN = "certificate";

    /** The App column: the app the address serves, linked to its front door. */
    static final String APP_COLUMN = "app";

    /** Request memo of every site by id: the App cells of one rendered page read the sites once. */
    private static final IdentifierKey<Map<Integer, Row>> SITES_BY_ID = IdentifierKey.of("hohenheim", "domain_sites");

    /**
     * The Domains tab's quick-add entries; the site rides along as a host-supplied preset.
     *
     * AIDEV-NOTE: MATCH_TYPE is deliberately NOT here even though the admin form carries it: the /manage form has
     * no match_type entry, and a bar naming an entry a twin's form does not declare refuses that twin at boot. The
     * default (exact) is what a hostname typed into a one-line bar means anyway.
     */
    private static final QuickCreateSpec QUICK_CREATE = QuickCreateSpec
        .of(SiteDomainModel.HOSTNAME.getInputName(), SiteDomainModel.FORCE_SSL.getInputName())
        .presets(SiteDomainModel.SITE_ID.getName());

    private static final SubjectType<Row> SUBJECT = SubjectType.record(SiteDomainModel.REF);

    /** The create verb in the Domains page's words: the list's button and the form's heading ("Add address"). */
    private static final Microcopy CREATE_TITLE = HohenheimMicrocopy.SITE_DOMAIN.of("create_title");

    /** Why a TLS switch the domain's site fixes cannot change: the site passes TLS through to its app. */
    private static final Microcopy PASSTHROUGH_FIXED = HohenheimMicrocopy.HELP.of("tls_passthrough_switch");

    /**
     * Looks the address's name up again now, past the minute an answer is remembered: the row's way to see a DNS
     * change it just made.
     */
    public static final Operation<Row, Void, Void> CHECK_REACH =
            Operation.declare(HohenheimIds.id("check_address_reach"))
        .happened(OperationSentences.of("check_address_reach"))
        .label(HohenheimMicrocopy.SITE_DOMAINS.of("check_reach"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("check_address_reach_description"))
        .icon(Icon.of("rotate"))
        .one(SUBJECT)
        .verb(HohenheimVerbs.TEST)
        .gate(OperationGate.open())
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.attach(CHECK_REACH)
            .applies(domain -> checkedName(domain) != null)
            .handle(call -> {
                String name = Objects.requireNonNull(checkedName(call.subject()), "applies() admits a named address");
                HostnameReach.forget(name);
                HostnameReach.recent(name);
                return null;
            });
    }

    private DomainParts() {
    }

    /** @return the admin domain resource: every domain of a live site */
    public static @NonNull PanelResource<Row> admin() {
        return entry(HohenheimIds.id("site_domain"), HELD)
            .scope(ROWS)
            .form(form(adminFormSpec(HohenheimSlugs.ADMIN), HohenheimSlugs.ADMIN,
                AddressWrites.HttpsReader.OPERATOR))
            // The operator's create orders the new address's certificate as its HTTPS choice says, once committed.
            .writes(ResourceMutations.rows().createAround(AddressWrites::created).update().delete().build())
            // Requesting a certificate stays installation administration (an issued certificate is authority over a
            // name), so only the admin twin offers it.
            .actions(List.of(WatchedThingParts.watchAction(), CertificateOperations.requestForDomainAction(),
                checkReachAction()))
            .tabs(ResourceTabs.<Row>of(List.of(new AddressUptimePage())).withHistory().withContributions())
            .build();
    }

    /**
     * The operator's Addresses list's declaration of every linked server's addresses: their shared records as this
     * server keeps them, the app each serves named from the same server's kept sites and apps (linked nowhere here),
     * and whether each points at its proxy and what HTTPS gives it as that server told (SiteStates); and beside them
     * the things this server watches elsewhere, "Elsewhere" where an app would stand (board FO147 screen 1).
     *
     * AIDEV-NOTE: a held address opens nothing yet and offers no action (Check again, Get a certificate): no cell
     * looks its name up here or reads this server's certificates for it; a silent server's say when it last answered.
     * A site's own Addresses tab lists that site's addresses alone, so it hides the Server column (SiteParts.DOMAINS).
     * AIDEV-NOTE: a watched thing's outside cells are read for every thing at once with the things themselves
     * (watchedThings), so a page costs the same reads however many things there are; it has no page of its own, so
     * its row opens the watch form for a change (WatchedThingParts.besideActions).
     */
    static final HeldRecords<Row> HELD = ClusterLists.declareRows(HohenheimIds.id("site_domain"),
            access -> List.copyOf(ClusterLists.rows(Models.get(SiteDomainModel.class), SiteDomainModel.MODEL_ID)),
            "held_band_addresses", "list_address_count")
        .cells(DomainParts::heldCell)
        .beside(new HeldRecords.Beside<>(access -> access.hasPermission(HohenheimSources.ADMIN_ACCESS),
            DomainParts::watchedThings, row -> row.getModel() instanceof WatchedThingModel,
            row -> CheckTarget.thingKey(row.get(WatchedThingModel.ID)), DomainParts::thingCell,
            (row, request) -> null, WatchedThingModel.MODEL_ID, WatchedThingParts.besideActions()))
        .build();

    /** Request memo of the outside cells of every watched thing, read with the things themselves. */
    private static final IdentifierKey<Function<Row, OutsideCells.Cells>> THING_CELLS =
        IdentifierKey.of("hohenheim", "watched_thing_cells");

    /** @return every thing this server watches elsewhere, their outside cells read at once for the request */
    private static @NonNull List<Row> watchedThings(@NonNull AccessContext access) {
        List<Row> things = Models.get(WatchedThingModel.class).find().all();
        Function<Row, OutsideCells.Cells> cells = OutsideCells.of(things, access);
        Conduit conduit = access.conduit();
        if (conduit != null) {
            conduit.memo(THING_CELLS, () -> cells);
        }
        return things;
    }

    /** @return a watched thing's cell in the Addresses list: its name, "Elsewhere", and what the checks say */
    private static @Nullable Object thingCell(@NonNull Row thing, @NonNull ColumnSpec column) {
        if (SiteDomainModel.HOSTNAME.getName().equals(column.name())) {
            return CheckTargets.shownName(thing);
        }
        if (SiteDomainModel.PATH.getName().equals(column.name())) {
            // A thing asked from one server alone says which under its name, the title's second line, which never
            // widens the list (board FO147 screen 1: the App cell says "Elsewhere" alone, so the list stays a table).
            String askedFrom = thing.get(WatchedThingModel.ASKED_FROM);
            return askedFrom == null || askedFrom.isBlank() ? null
                : HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_from_line").withArg("server", askedFrom);
        }
        if (APP_COLUMN.equals(column.name())) {
            // No app of this install serves it: the cell says where it is, in the quiet look of a cell naming none.
            return RecordLinksCell.none(HohenheimMicrocopy.OUTSIDE_CHECK.of("elsewhere"));
        }
        if (CERTIFICATE_COLUMN.equals(column.name())) {
            // A watched https address says what its served certificate says, in an own address's words.
            Instant ends = CheckRounds.certificateEnds(CheckTarget.thingKey(thing.get(WatchedThingModel.ID)));
            Conduit current = RouteScope.currentConduit();
            return ends == null || current == null ? null
                : httpsWords(CertCoverage.ACTIVE, null, ends, AccessContext.of(current));
        }
        Conduit conduit = RouteScope.currentConduit();
        Function<Row, OutsideCells.Cells> cells = conduit == null ? null
            : conduit.memo(THING_CELLS, () -> row -> OutsideCells.Cells.NONE);
        return cells == null ? null : cells.apply(thing).of(column.name());
    }

    /** @return a held address's cell, from its kept record and what its server told; null where nothing is known */
    private static @Nullable Object heldCell(@NonNull Row row, @NonNull ColumnSpec column) {
        KeptRow domain = (KeptRow) row;
        HeldRecords.Holder server = Objects.requireNonNull(ClusterLists.holderOf(domain), "a held address's server");
        if (!domain.readable()) {
            return SiteDomainModel.HOSTNAME.getName().equals(column.name()) ? domain.title()
                : REACH_COLUMN.equals(column.name()) ? ClusterLists.unreadableLine(server) : null;
        }
        return switch (column.name()) {
            case APP_COLUMN -> heldAppCell(domain);
            case REACH_COLUMN -> server.silent() ? ClusterLists.lastSeen(server, CmsSupport.currentReader())
                : told(domain, server, "reach");
            case CERTIFICATE_COLUMN -> server.silent() ? null : told(domain, server, "https");
            default -> column.source() == null ? null : domain.get(column.source().getName());
        };
    }

    /** @return the app a held address serves, by the name its server's Apps list gives it, linked nowhere here */
    private static @Nullable RecordLinksCell heldAppCell(@NonNull KeptRow domain) {
        Object siteId = domain.get(SiteDomainModel.SITE_ID);
        KeptRow site = siteId == null ? null : ClusterLists.byKey(Models.get(SiteModel.class), SiteModel.MODEL_ID)
            .get(ClusterLists.sibling(domain, siteId));
        if (site == null || !site.readable()) {
            return null;
        }
        Object instanceId = site.get(SiteModel.INSTANCE_ID);
        KeptRow instance = instanceId == null ? null : ClusterLists.byKey(Models.get(InstanceModel.class),
            InstanceModel.MODEL_ID).get(ClusterLists.sibling(site, instanceId));
        return RecordLinksCell.of(new RecordLink(AppDirectory.nameOf(site,
            instance == null || !instance.readable() ? null : instance), null));
    }

    /** @return one state line a held address's server told, the unreadable line for one this build cannot read */
    static @Nullable StateLineCell told(@NonNull KeptRow domain, HeldRecords.@NonNull Holder server,
                                        @NonNull String fact) {
        Map<String, @Nullable Map<?, ?>> told = ClusterLists.told(SiteStates.ADDRESS_KIND);
        if (!told.containsKey(domain.listKey())) {
            return null;
        }
        try {
            Map<?, ?> state = told.get(domain.listKey());
            if (state == null) {
                throw new ToldFacts.Unreadable("address state");
            }
            return ToldFacts.lineOf(state.get(fact));
        } catch (ToldFacts.Unreadable unreadable) {
            return ClusterLists.unreadableLine(server);
        }
    }

    /** The row's "Check again": the list redraws with the fresh answer; rare beside the row's own actions. */
    private static @NonNull PanelAction<Row> checkReachAction() {
        return PanelAction.<Row, Void>places(CHECK_REACH, ActionPlacement.ROW,
                (request,
                    result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.SITE_DOMAINS.of("reach_checked")))
            .inlineInRow(false)
            .build();
    }

    /** @return the /manage twin: the addresses the caller may read, edited only under a site it manages */
    public static @NonNull PanelResource<Row> manage() {
        // A Domains cluster member, shown while the tenant may read an address.
        return ManageTwin.listed(entry(ManageTwin.id("site_domain"), null), TenantScopes.DOMAINS, ResourceTabs.none(),
                HohenheimAccess::readsAnyAddress)
            .form(form(manageFormSpec(HohenheimSlugs.MANAGE), HohenheimSlugs.MANAGE,
                AddressWrites.HttpsReader.DELEGATED))
            // Its certificate is ordered for who manages the subdomains of its domain (AddressWrites.order).
            .writes(ResourceMutations.rows().createAround(AddressWrites::created).update().delete().build())
            .actions(List.of(CertificateOperations.requestForSubdomainAction()))
            .build();
    }

    /**
     * The entry, list, reads, authority and parent both twins share; each declares its own writes.
     *
     * @param held the operator's declaration of every linked server's addresses, null on the /manage twin
     */
    private static PanelResource.@NonNull Builder<Row> entry(@NonNull Identifier id,
                                                             @Nullable HeldRecords<Row> held) {
        return PanelResource.builder(id, HohenheimSlugs.DOMAINS, SUBJECT)
            .label(HohenheimMicrocopy.SITE_DOMAIN.of("plural"))
            .recordLabel(HohenheimMicrocopy.SITE_DOMAIN.of("singular"))
            .description(HohenheimMicrocopy.SITE_DOMAIN.of("nav_hint"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .navOrder(20)
            .icon(Icon.of("at"))
            .parent(ResourceParent.of(HohenheimSlugs.SITES, SiteDomainModel.SITE_ID).tab(HohenheimSlugs.DOMAINS))
            .list(list(held))
            // The HTTPS cell of a page of addresses: their sites, the working names and the certificate rows are read
            // once for the page (its computed cell is the one-record read).
            .reads(ResourceReads.rows().pageBatch(DomainParts::pageCells))
            .authority(SiteParts.childAuthority(SiteDomainModel.SITE_ID));
    }

    /**
     * An address is read by what visitors type and what they get: the name (its path under it), the app it serves,
     * whether the name points at this proxy, and what HTTPS gives it.
     *
     * AIDEV-NOTE: "Points here" reads {@link HostnameReach#recent}, so a list render resolves each name at most once a
     * minute; a wildcard pattern is answered by a sample name under it ({@link #reachCell(Row, long)}). The HTTPS cell
     * is {@link AppHealth#httpsOf}, the one per-name rule the app overview and the app's verdict read, so the list
     * never calls a forced name without a working certificate anything but broken.
     */
    private static @NonNull ResourceList<Row> list(@Nullable HeldRecords<Row> held) {
        TableSpec.Builder<Row> columns = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(SiteDomainModel.HOSTNAME)
                .label(HohenheimMicrocopy.SITE_DOMAINS.of("address_column"))
                .filterable().copyable().subtext("path").build())
            // How the name matches stays in the picker and the filter strip: the Domains list reads addresses by
            // the name visitors type, and a pattern's "Points here" speaks for the names it catches.
            .column(ColumnSpec.fromField(SiteDomainModel.MATCH_TYPE).filterable().hidden().build())
            .column(ColumnSpec.fromField(SiteDomainModel.PATH).hidden().build())
            // The app this address serves, by name, linked to the app's front door (appCell); one line, as a watched
            // thing's "Elsewhere, asked from Kuifje" stands on the board.
            .column(ColumnSpec.virtual(APP_COLUMN, HohenheimMicrocopy.SITE_DOMAINS.of("app_column"))
                .renderer(CmsTemplateIds.CELL_RECORD_LINKS).figure().build())
            .column(ColumnSpec.virtual(REACH_COLUMN,
                    HohenheimMicrocopy.SITE_DOMAINS.of("points_here_column"))
                .renderer(HohenheimTemplateIds.CELL_STATE_WORDS).build())
            .column(ColumnSpec.virtual(CERTIFICATE_COLUMN,
                    HohenheimMicrocopy.SITE_DOMAINS.of("https_column"))
                .renderer(HohenheimTemplateIds.CELL_STATE_WORDS).build())
            // What the checks from outside say: the recent marks, the answer time and the share of 30 days.
            .column(ColumnSpec.virtual(OutsideCells.RECENT_COLUMN,
                    HohenheimMicrocopy.OUTSIDE_CHECK.of("column_recent"))
                .renderer(HohenheimTemplateIds.CELL_OUTSIDE).build())
            .column(ColumnSpec.virtual(OutsideCells.ANSWER_COLUMN,
                    HohenheimMicrocopy.OUTSIDE_CHECK.of("column_answer"))
                .renderer(HohenheimTemplateIds.CELL_OUTSIDE).alignment(ColumnSpec.Alignment.RIGHT).figure().build())
            .column(ColumnSpec.virtual(OutsideCells.SHARE_COLUMN,
                    HohenheimMicrocopy.OUTSIDE_CHECK.of("column_answered_share"))
                .renderer(HohenheimTemplateIds.CELL_OUTSIDE).alignment(ColumnSpec.Alignment.RIGHT).figure().build());
        columns.column(ColumnSpec.fromField(SiteDomainModel.FORCE_SSL).filterable().hidden().build())
            .filter(FilterSpec.leaf(SiteDomainModel.HOSTNAME, CoreTypes.CONTAINS)
                .label(FieldLabels.labelFor(SiteDomainModel.HOSTNAME)).build())
            .filter(FilterSpec.leaf(SiteDomainModel.MATCH_TYPE, CoreTypes.EQUALS)
                .label(FieldLabels.labelFor(SiteDomainModel.MATCH_TYPE)).build())
            .filter(FilterSpec.leaf(SiteDomainModel.FORCE_SSL, CoreTypes.IS_TRUE, CoreTypes.IS_FALSE)
                .label(FieldLabels.labelFor(SiteDomainModel.FORCE_SSL)).build());
        TableSpec<Row> table = columns.build();
        // A typed rule (?q=, "hostname contains ...") narrows the own rows and the things beside them alike: a list
        // that took none showed every row for any rule.
        ResourceList.Builder<Row> list = ResourceList.rows(table).ruleFilters()
            // The sentence above the rows stands alone under the tabs: Add address and Watch something elsewhere stand
            // beside the cluster's name (board FO147 screen 1).
            .chrome((held == null ? ListChrome.MINIMAL : ListChrome.MINIMAL.withNoticeOverRows(true))
                .withVerbInHeader(true).withVerbInClusterHeading(true))
            .search(SiteDomainModel.HOSTNAME, SiteDomainModel.PATH)
            // What an empty list (a new site's Domains tab above all: it routes nothing yet) tells the reader to do.
            .emptyDescription(HohenheimMicrocopy.SITE_DOMAINS.of("empty_description"))
            .computed(Objects.requireNonNull(table.column(APP_COLUMN)), DomainParts::appCell)
            .computed(Objects.requireNonNull(table.column(REACH_COLUMN)), DomainParts::reachCell)
            .computed(Objects.requireNonNull(table.column(CERTIFICATE_COLUMN)), DomainParts::certificateCell);
        for (String outside : OutsideCells.COLUMNS) {
            // The one-record read; a page reads every row's at once (pageCells).
            list.computed(Objects.requireNonNull(table.column(outside)), (domain, request) ->
                OutsideCells.of(List.of(domain), request.access()).apply(domain).of(outside));
        }
        if (held != null) {
            list.held(held)
                .notice(held::notice)
                .lead(access -> OutsideCells.lead())
                // The address a report-in thing the viewer just added calls, shown once under the rows.
                .widgetsBelow(scope -> WatchedThingParts.waitingReports(held.records(scope.accessContext()).stream()
                    .filter(held::isBeside).toList(), scope))
                .toolNote(access -> held.counted(access, Models.get(SiteDomainModel.class).find()
                    .where(liveSiteScope()).count()));
        }
        return list.build();
    }

    /**
     * The app an address serves, by name, linked to that app's front door (its overview, through the framework's
     * {@code /open}) for a reader who may open it.
     *
     * AIDEV-NOTE: the site IS the app's page here (decision J1: a site's overview and its workload's are one
     * composition), so the link opens the site the row names, never a workload the reader may not reach.
     */
    static @Nullable RecordLinksCell appCell(@NonNull Row domain, @NonNull PanelRequest request) {
        Integer siteId = domain.get(SiteDomainModel.SITE_ID);
        Row site = siteId == null ? null
            : request.conduit().memo(SITES_BY_ID, DomainParts::sitesById).get(siteId);
        if (site == null) {
            return null;
        }
        boolean opens = AppDirectory.offers(request.panel(), HohenheimSlugs.SITES, request.access())
            && HohenheimAccess.reachesRecord(request.access(), SiteModel.MODEL_ID, siteId, HohenheimCapabilities.VIEW);
        return RecordLinksCell.of(new RecordLink(appName(site, request.access()),
            opens ? CmsRoutes.open(request.panelSlug(), HohenheimSlugs.SITES, siteId).toUrl() : null));
    }

    /**
     * The app's name as this reader's Apps list says it ({@link AppDirectory#nameOf(Row, boolean)}): the workload's
     * where the reader reaches it, else the site's.
     */
    static @NonNull String appName(@NonNull Row site, @NonNull AccessContext access) {
        Integer instanceId = site.get(SiteModel.INSTANCE_ID);
        return AppDirectory.nameOf(site, instanceId != null
            && HohenheimAccess.reachesRecord(access, InstanceModel.MODEL_ID, instanceId, HohenheimCapabilities.VIEW));
    }

    /** @return every site by id, read once for a rendered page */
    private static @NonNull Map<Integer, Row> sitesById() {
        Map<Integer, Row> sites = new LinkedHashMap<>();
        for (Row site : Models.get(SiteModel.class).find().all()) {
            sites.put(site.get(SiteModel.ID), site);
        }
        return sites;
    }

    /**
     * Whether the address points at this proxy, in a word, and what it does instead.
     *
     * AIDEV-NOTE: the rows of one page share ONE wait ({@link #REACH_RENDER_BUDGET_MS}, from the first cell drawn):
     * cells are computed row after row, and a name the resolver does not answer in time reads "Checking" while its
     * lookup keeps running into the cache for the next view. Without the shared budget a page of unanswered names
     * waited one lookup timeout per row.
     */
    static @NonNull StateLineCell reachCell(@NonNull Row domain, @NonNull PanelRequest request) {
        return reachCell(domain, reachWaitMs(request));
    }

    /**
     * Whether the address points at this proxy, waiting at most {@code waitMs} for its lookup.
     *
     * AIDEV-NOTE: a wildcard pattern (a catch-all) is answered by one sample name under it
     * ({@link HostnameReach#sampleOf}): a wildcard DNS record makes every name it catches point the same way, and
     * without one each name needs its own record, which the cell says ("Per name"). A regex pattern has no name to
     * ask and reads "Per name" outright.
     */
    static @NonNull StateLineCell reachCell(@NonNull Row domain, long waitMs) {
        boolean exact = AppHealth.exact(domain);
        String checked = checkedName(domain);
        if (checked == null) {
            return StateLineCell.of(AddressReach.PER_NAME,
                HohenheimMicrocopy.SITE_DOMAINS.of("points_per_name_detail"));
        }
        HostnameReach.Reach reach = HostnameReach.recent(checked, waitMs);
        String addresses = String.join(", ", reach.addresses());
        return switch (reach.verdict()) {
            case CHECKING -> StateLineCell.of(AddressReach.CHECKING,
                HohenheimMicrocopy.SITE_DOMAINS.of("points_checking_detail"));
            case NOT_CHECKED -> StateLineCell.of(AddressReach.NOT_CHECKED,
                HohenheimMicrocopy.SITE_DOMAINS.of("points_not_checked_detail"));
            case POINTS_HERE -> StateLineCell.of(AddressReach.POINTS_HERE, exact ? null
                : HohenheimMicrocopy.SITE_DOMAINS.of("points_here_caught_detail").withArg("sample", checked));
            case POINTS_ELSEWHERE -> StateLineCell.of(AddressReach.POINTS_ELSEWHERE,
                HohenheimMicrocopy.SITE_DOMAINS.of(exact ? "points_elsewhere_detail" : "points_elsewhere_caught_detail")
                    .withArg("addresses", addresses));
            case UNRESOLVED -> exact
                ? StateLineCell.of(AddressReach.UNRESOLVED,
                    HohenheimMicrocopy.SITE_DOMAINS.of("points_unresolved_detail"))
                : StateLineCell.of(AddressReach.PER_NAME,
                    HohenheimMicrocopy.SITE_DOMAINS.of("points_unresolved_caught_detail"));
            case UNKNOWN -> StateLineCell.of(AddressReach.UNKNOWN,
                HohenheimMicrocopy.SITE_DOMAINS.of("points_unknown_detail").withArg("addresses", addresses));
        };
    }

    /**
     * The name whose lookup answers for the address: the name itself, a wildcard pattern's sample, or null for a
     * pattern no name stands for (a regex).
     */
    static @Nullable String checkedName(@NonNull Row domain) {
        String hostname = String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME));
        if (AppHealth.exact(domain)) {
            return hostname;
        }
        return SiteDomainModel.MATCH_WILDCARD.equals(SiteDomainModel.effectiveMatchType(hostname,
            domain.get(SiteDomainModel.MATCH_TYPE))) ? HostnameReach.sampleOf(hostname) : null;
    }

    /** How long the cells of one page may wait for name lookups together. */
    static final long REACH_RENDER_BUDGET_MS = 2_000;

    /** The moment this request's reach cells stop waiting for lookups, set by the first cell drawn. */
    private static final IdentifierKey<Long> REACH_DEADLINE = IdentifierKey.of("hohenheim", "reach_render_deadline");

    /** What this request's next reach cell may still wait: the rest of the page budget, at most one lookup's wait. */
    private static long reachWaitMs(@NonNull PanelRequest request) {
        long now = Now.millis();
        // An attribute-less conduit starts a fresh budget per cell, so each still gets one lookup's bound.
        long deadline = request.conduit().memo(REACH_DEADLINE, () -> now + REACH_RENDER_BUDGET_MS);
        return Math.max(0, Math.min(HostnameReach.LOOKUP_WAIT_MS, deadline - now));
    }

    /**
     * What HTTPS gives an exact name, the certificate behind it, and its expiry. A pattern has no single name to
     * check and gets no cell; a TLS passthrough site's names say HTTPS is not this proxy's to give.
     *
     * AIDEV-NOTE: the certificate's NAME and link are set only for a reader the walk lets OPEN the certificate
     * ({@code view}, the question the certificate resource's scope asks): the covering certificate is usually the
     * operator's wildcard, and printing its name to a tenant for whom it is a 404 was a leak.
     */
    static @Nullable StateLineCell certificateCell(@NonNull Row domain, @NonNull PanelRequest request) {
        boolean passthrough = SiteParts.tlsPassthrough(
            Models.get(SiteModel.class).findById(domain.get(SiteDomainModel.SITE_ID)));
        return plainHttps(domain, passthrough, AppHealth.workingNames(), CertificateCoverage.candidatesOnce(),
            request.access());
    }

    /**
     * The Addresses list's HTTPS cell in plain words (board FO147 screen 1): the answer alone and, where HTTPS does not
     * work, why; a certificate ending within the expiry alert's days is said by when it ends instead. The certificate's
     * name and link stay the Apps list's and the address's own page's: cut beside the word they said nothing whole.
     */
    private static @NonNull StateLineCell plainHttps(@NonNull Row domain, boolean passthrough,
                                                     @NonNull Set<String> working,
                                                     @NonNull Supplier<List<Row>> certificates,
                                                     @NonNull AccessContext access) {
        CertCoverage coverage = AppHealth.httpsOf(domain, passthrough, working, certificates);
        Row cert = coverage.hasCertificate()
            ? CertificateCoverage.coveringCertificate(domain.get(SiteDomainModel.HOSTNAME), certificates.get()) : null;
        return httpsWords(coverage, httpsDetail(domain, coverage, cert),
            cert == null ? null : cert.get(CertificateModel.EXPIRES_ON), access);
    }

    /**
     * @param ends when the served certificate ends, null when unknown
     * @return an HTTPS state in the list's plain words: the state's word with its reason, or, for a working one whose
     *         certificate ends within the expiry alert's days, when it ends ("Expires in 9 days")
     */
    static @NonNull StateLineCell httpsWords(@NonNull CertCoverage state, @Nullable Microcopy detail,
                                             @Nullable Instant ends, @NonNull AccessContext access) {
        if (ends != null && state == CertCoverage.ACTIVE
                && CertificateExpiry.daysLeft(ends) < AcmeService.EXPIRY_ALERT_DAYS) {
            return StateLineCell.line(state.token(), CertificateExpiry.of(ends)).withWords(access);
        }
        return StateLineCell.of(state, detail).withWords(access);
    }

    /**
     * The cells of a page of addresses read once for the page, never once per row: {@link #certificateCell} (their
     * sites, the working names and the certificate rows) and what the checks from outside say (OutsideCells). An
     * outside cell the page read found nothing for is empty, never handed to the one-record read again.
     */
    private static @NonNull CellMapper<Row> pageCells(@NonNull List<Row> domains, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        if (conduit == null) {
            return (domain, column) -> null;
        }
        Function<Row, @Nullable StateLineCell> cells = httpsCells(domains, access, null);
        Function<Row, OutsideCells.Cells> outside = OutsideCells.of(domains, access);
        return (domain, column) -> CERTIFICATE_COLUMN.equals(column.name()) ? cells.apply(domain)
            : OutsideCells.COLUMNS.contains(column.name())
            ? CellMapper.Computed.orEmpty(outside.apply(domain).of(column.name())) : null;
    }

    /**
     * The HTTPS cell of each of these addresses as the Addresses list draws it, its sites, the working names and the
     * certificate rows each read once for all of them: the list's column and the dashboard's Addresses tile, one
     * reading.
     */
    static @NonNull Function<Row, @Nullable StateLineCell> certificateCells(@NonNull List<Row> domains,
                                                                          @NonNull AccessContext access,
                                                                          @NonNull String panelSlug) {
        return httpsCells(domains, access, panelSlug);
    }

    /** @param panelSlug the panel a certificate links into; null for the Addresses list's plain cells */
    private static @NonNull Function<Row, @Nullable StateLineCell> httpsCells(@NonNull List<Row> domains,
                                                                            @NonNull AccessContext access,
                                                                            @Nullable String panelSlug) {
        Set<Integer> siteIds = new LinkedHashSet<>();
        for (Row domain : domains) {
            siteIds.add(domain.get(SiteDomainModel.SITE_ID));
        }
        Map<Integer, List<Row>> sites = KeyedRows.byAsked(Models.get(SiteModel.class).find(), SiteModel.ID, siteIds);
        Set<String> working = AppHealth.workingNames();
        Supplier<List<Row>> certificates = AppHealth.certificateRows(access);
        return domain -> {
            Integer siteId = domain.get(SiteDomainModel.SITE_ID);
            List<Row> site = siteId == null ? null : sites.get(siteId);
            boolean passthrough = SiteParts.tlsPassthrough(site == null || site.isEmpty() ? null : site.get(0));
            return panelSlug == null ? plainHttps(domain, passthrough, working, certificates, access)
                : certificateCell(domain, passthrough, working, certificates, access, panelSlug);
        };
    }

    /**
     * {@link #certificateCell(Row, PanelRequest)} over facts already read: the Apps list's HTTPS column draws its main
     * address through it, so the two lists say one name's HTTPS in the same words.
     *
     * @param passthrough  whether the name belongs to a TLS passthrough site
     * @param working      the names a working certificate covers ({@link AppHealth#workingNames()})
     * @param certificates the certificate rows, read once for the request ({@link AppHealth#certificateRows})
     * @param access       who reads it, which decides whether the certificate is named and linked
     * @param panelSlug    the panel the link points into
     */
    static @Nullable StateLineCell certificateCell(@NonNull Row domain, boolean passthrough,
                                                   @NonNull Set<String> working,
                                                   @NonNull Supplier<List<Row>> certificates,
                                                   @NonNull AccessContext access, @NonNull String panelSlug) {
        CertCoverage coverage = AppHealth.httpsOf(domain, passthrough, working, certificates);
        Row cert = coverage.hasCertificate()
            ? CertificateCoverage.coveringCertificate(domain.get(SiteDomainModel.HOSTNAME), certificates.get()) : null;
        // The cell carries the words its row draws: its hover where a list cuts it, and its column's floor (S5.7).
        StateLineCell cell = StateLineCell.of(coverage, httpsDetail(domain, coverage, cert));
        if (cert == null) {
            return cell.withWords(access);
        }
        Instant expiresOn = cert.get(CertificateModel.EXPIRES_ON);
        Integer certId = cert.get(CertificateModel.ID);
        if (HohenheimAccess.reachesRecord(access, CertificateModel.MODEL_ID, certId, HohenheimCapabilities.VIEW)) {
            // The panel this list renders under carries a certificates entry on both faces.
            cell = cell.withLink(String.valueOf((Object) cert.get(CertificateModel.NICE_NAME)),
                CmsRoutes.detail(panelSlug, HohenheimSlugs.CERTIFICATES, certId).toUrl());
        }
        return cell.withNote(expiresOn != null ? CertificateExpiry.of(expiresOn) : null).withWords(access);
    }

    /**
     * Why HTTPS does not (fully) work for one exact name, null when it works: the reason beside the badge, so a "Not
     * working" row says what is wrong and, through the row's actions, what fixes it.
     *
     * AIDEV-NOTE: a name excluded from Let's Encrypt is one another server holds the certificate for, so the row
     * offers no "Get a certificate" (the request action's own applicability); the reason says so instead of leaving
     * a red badge with nothing beside it.
     */
    static @Nullable Microcopy httpsDetail(@NonNull Row domain, @NonNull CertCoverage coverage, @Nullable Row cert) {
        boolean forced = Boolean.TRUE.equals(domain.get(SiteDomainModel.FORCE_SSL));
        boolean excluded = Boolean.TRUE.equals(domain.get(SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT));
        return switch (coverage) {
            case ACTIVE -> null;
            case NOT_USED -> HohenheimMicrocopy.SITE_DOMAINS.of("https_passthrough");
            case PATTERN -> HohenheimMicrocopy.SITE_DOMAINS.of("https_pattern");
            case PENDING -> HohenheimMicrocopy.SITE_DOMAINS.of("https_being_issued");
            case NONE -> HohenheimMicrocopy.SITE_DOMAINS.of(excluded ? "https_uncovered_excluded" : "https_uncovered");
            case ERROR -> cert != null && CertificateModel.STATUS_ERROR.equals(cert.get(CertificateModel.STATUS))
                ? HohenheimMicrocopy.SITE_DOMAINS.of("https_certificate_failing")
                // Stored as working, but the proxy cannot serve it (AppHealth.httpsOf).
                : cert != null && CertificateModel.STATUS_ACTIVE.equals(cert.get(CertificateModel.STATUS))
                ? HohenheimMicrocopy.SITE_DOMAINS.of("https_certificate_unserved")
                : !forced ? HohenheimMicrocopy.SITE_DOMAINS.of("https_uncovered")
                : HohenheimMicrocopy.SITE_DOMAINS.of(excluded ? "https_forced_excluded" : "https_forced_uncovered");
        };
    }

    /**
     * A twin's form part around its own spec: the quick-add bar with its site preset, the TLS switches as inline
     * cells, and under a TLS passthrough site those switches fixed as the save stores them, on a create, an edit and
     * an inline cell alike.
     *
     * AIDEV-NOTE: every inline write is correct on a ONE-ENTRY map by construction, because the route invariant reads
     * its inputs through {@code Row.afterWrite} rather than off the coerced map. HOSTNAME, PATH, LISTEN_ON
     * and MATCH_TYPE are excluded on purpose: those four ARE the live route claim, and a one-click cell edit would
     * quarantine a hostname the operator still believes they own; that belongs on a form, next to the refusals that
     * explain it.
     *
     * AIDEV-NOTE: the forms and inline cells only PREVIEW the passthrough switches (fixedFor), and the forms' switch
     * help says why through the same answer (fixes); SiteDomainModel's write hook decides them on every lane, and
     * both ask the one rule, SiteDomainModel.fixedTlsSwitches.
     *
     * @param panelSlug the panel the twin is placed in, whose own site entry the preview reads its site through
     * @param reader    who the created toast says what HTTPS gives the new address to
     */
    private static @NonNull ResourceForm<Row> form(@NonNull FormSpec spec, @NonNull String panelSlug,
                                                   AddressWrites.@NonNull HttpsReader reader) {
        return ResourceForm.<Row>of(spec)
            .createDefaults((access, panel) -> createDefaults(spec, access, panel))
            .bindings(List.of(switchAccess(SiteDomainModel.FORCE_SSL, panelSlug),
                switchAccess(SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT, panelSlug)))
            .quickCreate(QUICK_CREATE)
            .quickCreatePresets(DomainParts::quickCreatePresets)
            .inlineEditable(SiteDomainModel.FORCE_SSL, SiteDomainModel.HSTS_ENABLED,
                SiteDomainModel.HSTS_SUBDOMAINS, SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT)
            .lead(DomainParts::lead)
            .createdToast((address, viewer) -> AddressWrites.added(address, reader, viewer))
            .build();
    }

    /** The create form's values: the spec's defaults, with each switch its parent site fixes at the stored value. */
    private static @NonNull Map<String, Object> createDefaults(@NonNull FormSpec spec, @NonNull AccessContext access,
                                                               @NonNull Panel panel) {
        Map<String, Object> values = new LinkedHashMap<>(spec.defaultValues());
        fixedOnCreate(access, panel).forEach((field, value) -> {
            if (spec.findEntry(field.getInputName()) != null) {
                values.put(field.getInputName(), value);
            }
        });
        return Map.copyOf(values);
    }

    /** A switch read-only wherever the domain's site fixes it, on a create and on an edit or inline cell alike. */
    private static @NonNull ResourceFieldBinding switchAccess(@NonNull BooleanField field,
                                                              @NonNull String panelSlug) {
        return ResourceFieldBinding.of(field.getInputName(), FieldAccess.customRecordAware((access, record) ->
                fixes(field, access, record, panelSlug) ? FieldAccess.Decision.READONLY : FieldAccess.Decision.EDITABLE)
            .acrossRecords(access -> FieldAccess.Decision.EDITABLE)
            // Read-only or editable, never hidden: every stored domain reads it.
            .readableWhere(access -> null));
    }

    /** A switch's form entry, whose help says why wherever the domain's site fixes it, in place of the field's own. */
    private static @NonNull Plain tlsSwitch(@NonNull BooleanField field, @NonNull String panelSlug) {
        return Plain.of(field).withContextHelp(context ->
            fixes(field, context.accessContext(), context.record(), panelSlug) ? PASSTHROUGH_FIXED : null);
    }

    /** Whether the save stores {@code field} whatever is submitted: THE answer a switch's access and its help read. */
    private static boolean fixes(@NonNull BooleanField field, @NonNull AccessContext access, @Nullable Object record,
                                 @NonNull String panelSlug) {
        return fixedFor(access, record, panelSlug).containsKey(field);
    }

    /**
     * The switches the save will store whatever is submitted (SiteDomainModel.fixedTlsSwitches): a stored domain's
     * by its own site, a create's by the request's parent site.
     *
     * AIDEV-NOTE: a stored domain's site is read off the request memo the list's App cells share, so a list page asks
     * one site read for every row and cell; an edit that also moves the domain to another site shows the stored
     * site's answer, and the write hook stores the destination's.
     *
     * @param record the domain an edit form or inline cell writes, null on a create
     */
    private static @NonNull Map<BooleanField, Boolean> fixedFor(@NonNull AccessContext access,
                                                                @Nullable Object record,
                                                                @NonNull String panelSlug) {
        if (record instanceof Row domain) {
            return SiteDomainModel.fixedTlsSwitches(siteOf(domain, access));
        }
        return fixedOnCreate(access, PanelRegistry.getBySlug(panelSlug));
    }

    /** A stored domain's site, through the request's site memo when there is a request; null for none. */
    private static @Nullable Row siteOf(@NonNull Row domain, @NonNull AccessContext access) {
        Integer siteId = domain.get(SiteDomainModel.SITE_ID);
        if (siteId == null) {
            return null;
        }
        Conduit conduit = access.conduit();
        return conduit != null ? conduit.memo(SITES_BY_ID, DomainParts::sitesById).get(siteId)
            : Models.get(SiteModel.class).findById(siteId);
    }

    /** The quick-add bar's site preset: the site {@link #createSiteId} reads, none without one. */
    private static @NonNull Map<String, Object> quickCreatePresets(@NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        Integer siteId = conduit == null ? null : createSiteId(conduit);
        return siteId != null ? Map.of(SiteDomainModel.SITE_ID.getName(), siteId) : Map.of();
    }

    /**
     * The site a domain create on this request is made under: the {@code site_id} the quick-add bar presets, else the
     * create form's {@code parent}, each else the site page it renders on; null for none.
     *
     * AIDEV-NOTE: THE one read of a create's site, so the bar's preset and the switches' preview (fixedOnCreate) can
     * never name two sites: the bar used to preset {@code site_id} while the preview read only {@code parent}.
     */
    private static @Nullable Integer createSiteId(@NonNull Conduit conduit) {
        Integer preset = CmsSupport.scopedParentId(conduit, SiteDomainModel.SITE_ID.getName(), HohenheimSlugs.SITES);
        return preset != null ? preset : CmsSupport.requestedParentId(conduit, HohenheimSlugs.SITES);
    }

    /**
     * The switches a create under the request's site ({@link #createSiteId}) will be stored with
     * (SiteDomainModel.fixedTlsSwitches), empty without a request or a site.
     *
     * AIDEV-NOTE: the site is read through the panel's own site entry, in the caller's scope: a site the caller cannot
     * read previews exactly as no site does, so the form is no probe of another tenant's configuration. A create
     * without a request names no site and previews nothing; the write hook still stores the switches.
     */
    private static @NonNull Map<BooleanField, Boolean> fixedOnCreate(@NonNull AccessContext access,
                                                                     @Nullable Panel panel) {
        Conduit conduit = access.conduit();
        Integer siteId = conduit == null ? null : createSiteId(conduit);
        if (siteId == null || panel == null
                || !(panel.entryBySlug(HohenheimSlugs.SITES) instanceof PanelResource<?> sites)) {
            return Map.of();
        }
        return SiteDomainModel.fixedTlsSwitches(
            PartsReads.loadRow(panel, sites, siteId, access) instanceof Row site ? site : null);
    }

    /**
     * The line under an address's heading, in sentences (board FO147 screen 4): the app it serves, whether the name
     * points here and what HTTPS gives it, the same answers as its row in the Addresses list, HTTPS that works with how
     * long its certificate stays valid. None on the create form.
     */
    private static @Nullable RecordLead lead(@NonNull Row domain, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        if (domain.get(SiteDomainModel.ID) == null || conduit == null) {
            return null;
        }
        Row site = Models.get(SiteModel.class).findById(domain.get(SiteDomainModel.SITE_ID));
        String app = site == null ? "" : appName(site, access);
        StateLineCell reach = reachCell(domain, HostnameReach.LOOKUP_WAIT_MS);
        CertCoverage https = AppHealth.httpsOf(domain, SiteParts.tlsPassthrough(site), AppHealth.workingNames());
        LocalDate until = https.hasCertificate() ? certificateUntil(domain) : null;
        Microcopy reachSentence = reach.is(AddressReach.POINTS_HERE)
            ? HohenheimMicrocopy.SITE_DOMAINS.of("lead_points_here")
            : reach.is(AddressReach.POINTS_ELSEWHERE) ? HohenheimMicrocopy.SITE_DOMAINS.of("lead_points_elsewhere")
            : HohenheimMicrocopy.SITE_DOMAINS.of("lead_points_state").withArg("state",
                Objects.requireNonNull(reach.label(), "a reach cell says its state"));
        Microcopy httpsSentence = https == CertCoverage.ACTIVE && until != null
            ? HohenheimMicrocopy.SITE_DOMAINS.of("lead_https_until").withArg("until", until)
                .withArg("days", ChronoUnit.DAYS.between(LocalDate.ofInstant(Now.instant(), OfficeZone.office()),
                    until))
            : https == CertCoverage.ACTIVE ? HohenheimMicrocopy.SITE_DOMAINS.of("lead_https_works")
            : HohenheimMicrocopy.SITE_DOMAINS.of("lead_https_state").withArg("state", https.label());
        return new RecordLead(HohenheimMicrocopy.SITE_DOMAINS.of("address_lead").withArg("app", app)
            .withArg("reach", reachSentence).withArg("https", httpsSentence).asString(conduit), null);
    }

    /** @return the last day the certificate serving the address is valid, null when none covers it or it ended */
    private static @Nullable LocalDate certificateUntil(@NonNull Row domain) {
        Row certificate = CertificateCoverage.coveringCertificate(domain.get(SiteDomainModel.HOSTNAME));
        Instant expires = certificate == null ? null : certificate.get(CertificateModel.EXPIRES_ON);
        return expires == null || !expires.isAfter(Now.instant()) ? null
            : LocalDate.ofInstant(expires, OfficeZone.office());
    }

    /** Discovered local addresses (refreshed hourly by UpdateSystemIpAddresses); blank = all interfaces. */
    private static @NonNull List<FieldOption<String>> listenOnOptions() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (String address : UpdateSystemIpAddresses.getLocalAddresses()) {
            // An address is data, never a translation key.
            options.add(FieldOption.of(address, Microcopy.literal(address)));
        }
        return options;
    }

    /**
     * The address form, grouped as an operator reads an address: which requests it answers, what it does about HTTPS,
     * and the headers it changes. The app it serves heads the form, outside any section.
     *
     * @param panelSlug the panel the form is placed in, whose site entry the TLS switches' help reads its site through
     */
    private static @NonNull FormSpec adminFormSpec(@NonNull String panelSlug) {
        return FormSpec.builder()
            .createTitle(CREATE_TITLE)
            .add(RelationPick.of(SiteDomainModel.SITE_ID, SiteModel.MODEL_ID).build())
            .add(SiteDomainModel.HOSTNAME)
            // The select (options, labels, icons) derives from the MATCH_TYPE EnumField, the vocabulary's one home.
            .add(SiteDomainModel.MATCH_TYPE)
            .add(SiteDomainModel.PATH)
            .add(SiteDomainModel.STRIP_PATH)
            .add(Select.of(SiteDomainModel.LISTEN_ON)
                .options(OptionSource.dynamic(ctx -> listenOnOptions()))
                .build())
            .add(SiteDomainModel.SLOW_MILLIS)
            .add(AddressWrites.HTTPS)
            .add(tlsSwitch(SiteDomainModel.FORCE_SSL, panelSlug))
            .add(RelationPick.of(SiteDomainModel.CERTIFICATE_ID, CertificateModel.MODEL_ID).build())
            .add(SiteDomainModel.HSTS_ENABLED)
            .add(SiteDomainModel.HSTS_SUBDOMAINS)
            .add(tlsSwitch(SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT, panelSlug))
            .add(FieldFormEntryRegistry.INSTANCE.deriveEntry(SiteDomainModel.CUSTOM_HEADERS))
            .add(FieldFormEntryRegistry.INSTANCE.deriveEntry(SiteDomainModel.RESPONSE_HEADERS))
            .section(HohenheimFormSections.open(HohenheimFormSections.ADDRESS_REQUESTS, List.of(
                SiteDomainModel.HOSTNAME.getInputName(),
                SiteDomainModel.MATCH_TYPE.getInputName(),
                SiteDomainModel.PATH.getInputName(),
                SiteDomainModel.STRIP_PATH.getInputName(),
                SiteDomainModel.LISTEN_ON.getInputName(),
                SiteDomainModel.SLOW_MILLIS.getInputName())))
            .section(HohenheimFormSections.open(HohenheimFormSections.ADDRESS_HTTPS, List.of(
                AddressWrites.HTTPS.getInputName(),
                SiteDomainModel.FORCE_SSL.getInputName(),
                SiteDomainModel.CERTIFICATE_ID.getInputName(),
                SiteDomainModel.HSTS_ENABLED.getInputName(),
                SiteDomainModel.HSTS_SUBDOMAINS.getInputName(),
                SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT.getInputName())))
            // Headers are tuning most addresses never need: folded until an operator opens them.
            .section(HohenheimFormSections.collapsed(HohenheimFormSections.ADDRESS_HEADERS, List.of(
                SiteDomainModel.CUSTOM_HEADERS.getInputName(),
                SiteDomainModel.RESPONSE_HEADERS.getInputName())))
            .build();
    }

    /**
     * The delegated form. A UX affordance ONLY: the fields it omits are frozen by {@code TenantWrites} on the
     * SiteDomainModel write pipeline, which every writer passes and this form does not.
     *
     * @param panelSlug the panel the form is placed in, whose site entry the TLS switches' help reads its site through
     */
    private static @NonNull FormSpec manageFormSpec(@NonNull String panelSlug) {
        return FormSpec.builder()
            .createTitle(CREATE_TITLE)
            .add(RelationPick.of(SiteDomainModel.SITE_ID, SiteModel.MODEL_ID).build())
            .add(SiteDomainModel.HOSTNAME)
            .add(tlsSwitch(SiteDomainModel.FORCE_SSL, panelSlug))
            .add(SiteDomainModel.HSTS_ENABLED)
            .add(SiteDomainModel.HSTS_SUBDOMAINS)
            .add(tlsSwitch(SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT, panelSlug))
            .build();
    }

    /**
     * A soft-deleted site is invisible everywhere, and so are its hostnames.
     *
     * AIDEV-NOTE: the rows are deliberately NOT deleted with the site: they are what a site restore brings its
     * hostnames back from, and {@code DnsClaimReleases} already quarantined the names. This is a VISIBILITY answer,
     * so the same predicate 404s the detail route of an orphaned row. Spelled through the site's SoftDeleteBehaviour
     * because a relation hop runs no find hook.
     */
    private static @NonNull Criteria liveSiteScope() {
        // The rule the holder serves its addresses by too (servedWhile), so a kept address is in this named base.
        return Objects.requireNonNull(SiteDomainModel.KEPT_BY_MASTER.living(), "addresses live with their site");
    }
}
