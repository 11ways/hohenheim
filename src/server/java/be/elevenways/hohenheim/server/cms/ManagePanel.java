package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteRedirectModel;
import be.elevenways.hohenheim.server.HohenheimRoles.Role;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.KeptFromAssistants;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.project.ProjectPeople;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.auth.AuthEndpoints;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.server.page.CmsRecordSources;
import be.elevenways.zenit.common.data.RecordCreateProvider;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import be.elevenways.zenit.common.edit.FieldAccess;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.security.PermissionComputation;
import be.elevenways.zenit.common.security.Permissions;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.zenit.cms.common.panel.Labels;
import be.elevenways.zenit.cms.common.panel.PanelLink;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Delegated operator panel at /manage: only the sites (and their domains) the
 * principal holds a manage grant on, no installation-wide peers.
 */
public final class ManagePanel extends Panel {

    /** Aliased from the common constant so the two faces can never spell it differently. */
    public static final Permission ACCESS = HohenheimSources.MANAGE_ACCESS;

    private static volatile boolean sourceRegistered = false;
    /** A shared folder's fields only whoever manages its server reads: where it lives, its group, its owning app. */
    private static final Set<String> FOLDER_SERVER_FACTS = Set.of(SharedFolderModel.AREA_ID.getName(),
        SharedFolderModel.GROUP_ID.getName(), SharedFolderModel.OWNER_APP_ID.getName());


    /** The panel's title, "Your services": the shell names it and the landing is headed by it. */
    static final Microcopy TITLE = HohenheimMicrocopy.MANAGE.of("title");

    public ManagePanel() {
        super(HohenheimIds.id(HohenheimSlugs.MANAGE), HohenheimSlugs.MANAGE, TITLE, ACCESS);
    }

    /** The one eligibility computation, held so a JVM that boots twice installs the same instance. */
    private static final PermissionComputation ELIGIBILITY = ManagePanel::eligible;

    /**
     * Installs the panel's eligibility as the computation of the computed {@link HohenheimSources#MANAGE_ACCESS}:
     * an explicit decision of the checker wins either way, and an abstain asks {@link #eligible}, on every lane
     * (request, detached, websocket) alike. Installed by {@code HohenheimHostWiring} at the MODULES stage.
     *
     * AIDEV-NOTE: this replaced a private PermissionChecker wrapper that widened only the request face, so a
     * detached context (a hop, a channel) answered false for a tenant the request lane admitted. The
     * computation never runs inside decide(), so an operator's explicit global DENY stays visible to the capability
     * walk's gate row (CapabilityWalkTest step 3).
     */
    public static void installEligibility() {
        Permissions.compute(HohenheimSources.MANAGE_ACCESS, ELIGIBILITY);
    }

    /**
     * Whether a principal with no explicit decision is eligible for /manage: it holds a walk-confirmed grant on at
     * least one record of a model this panel projects. It asks no conduit.
     *
     * AIDEV-NOTE: every model this panel projects belongs in this disjunction: keying it on sites alone locked a pure
     * instance tenant out of the panel built for them, and databases, git providers, projects, access lists and
     * storages joined for the same reason (a customer whose one record is a storage of their own was refused the panel
     * holding it). Each record-capability term asks reachesAny, never "ids.isEmpty()": an id set cannot express
     * every-record authority, which 403'd a hohenheim.sites.manage_all holder. The walk consults the checker's
     * decide() only, never this computation, so there is no recursion.
     */
    static boolean eligible(@NonNull AccessContext ctx) {
        return HohenheimAccess.managesAnySite(ctx)
            || HohenheimAccess.reachesAny(ctx, InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW)
            || HohenheimAccess.reachesAny(ctx, DatabaseModel.MODEL_ID, HohenheimCapabilities.VIEW)
            || HohenheimAccess.reachesAny(ctx, GitProviderModel.MODEL_ID, HohenheimCapabilities.MANAGE)
            || HohenheimAccess.reachesAny(ctx, AccessListModel.MODEL_ID, HohenheimCapabilities.MANAGE)
            || HohenheimAccess.reachesAny(ctx, BackupTargetModel.MODEL_ID, HohenheimCapabilities.MANAGE)
            || !Projects.visibleTo(ctx).isEmpty()
            // A person a shared folder is shared with: its page, where he reads how he opens it (FO183 screen 2).
            || HohenheimAccess.reachesAny(ctx, SharedFolderModel.MODEL_ID, HohenheimCapabilities.FILES_READ)
            // A person invited into a project and holding nothing yet: his Invitations, where he joins.
            || !ProjectPeople.invitationsHeldBy(ctx).isEmpty();
    }

    /**
     * AIDEV-NOTE: the sidebar is the admin's shape cut to what a tenant holds: Overview, Apps,
     * Databases, Domains and Team in one unlabelled block. Domains and Team are clusters like the admin's; every other
     * entry is showInNav(false) and keeps a declared way in (Sites, Instances, Templates, Previews and Git connections
     * from the Apps list's toolbar; the rest from the record that owns them). Each twin says which through
     * {@link ManageTwin} (listed with its nav probe, or reached). ManagePanelJourneyTest pins the rows.
     *
     * AIDEV-NOTE: every tier's projection is gated on the SAME role its admin surface is
     * gated on ({@link HohenheimPanel#addIf}, one home). Until 2026-08-29 this list carried
     * no role predicate at all, so a proxy-only node answered /manage/instances and
     * /manage/databases with empty lists and the overview offered "Your instances" -- pages
     * the admin panel had (correctly) dropped. A peer this method omits has
     * no ROUTE either (peersBySlug), exactly like the admin panel.
     */
    @Override
    public @NonNull List<PanelEntry> buildEntries() {
        return declareEntries();
    }

    /**
     * The entry declaration behind {@link #buildEntries}, callable without a panel instance:
     * a Panel self-registers in its constructor, so a test that wants to see what THIS role
     * set declares asks here rather than constructing a second /manage panel.
     */
    public static @NonNull List<PanelEntry> declareEntries() {
        List<PanelEntry> peers = new ArrayList<>();
        // The dashboard FIRST: the panel-index rule redirects /manage to the first
        // accessible dashboard entry, so the landing is a real page (what needs
        // attention, then the principal's instances), never a contentless card grid.
        peers.add(new ManageDashboard());
        HohenheimPanel.addIf(peers, SiteParts.manage(), SiteParts.ROLE);
        HohenheimPanel.addIf(peers, DomainParts.manage(), Role.PROXY);
        HohenheimPanel.addIf(peers, ManageDnsRecordParts.manage(), Role.DNS);
        HohenheimPanel.addIf(peers, CertificateParts.manage(), Role.PROXY);
        // The instance tier's tenant projection. Every one of these is scoped by a
        // walk-confirmed record capability, and the two schedule peers plus the
        // from-template page are nav-hidden: they are reached THROUGH an instance
        // (or a template) whose own scope already decided the principal may be here.
        HohenheimPanel.addIf(peers, InstanceParts.manage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, InstanceScheduleParts.manage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, InstanceScheduleStepParts.manage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, InstanceAttachmentParts.devicesManage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, VolumeParts.manage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, BuildHookParts.manage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, InstanceVariableParts.manage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, GameListParts.manageMain(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, GameListParts.manageSide(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, InstanceSnapshotParts.manage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, InstanceBackupParts.manage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, InstanceTemplateParts.manage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, new InstanceFromTemplatePage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, new PutOnlinePage(), Role.INSTANCES);
        // The managed-database tier's tenant projection: allocate, read credentials
        // (its own capability, its own tab), back up and destroy your OWN databases.
        HohenheimPanel.addIf(peers, DatabaseParts.manage(), Role.DATABASES);
        HohenheimPanel.addIfAll(peers, InstanceAttachmentParts.databasesManage(),
            InstanceAttachmentParts.databasesServedRoles());
        // The project tier's tenant projection: which projects the principal is in, and, for a project's Managers,
        // its People with the roles they hold, which they add, change and remove (ProjectMembershipParts); at a
        // project's address that People is its Managers' rail entry. Projects span every product tier, so they are
        // not gated on any single role.
        peers.add(ProjectParts.manage());
        peers.add(ProjectMembershipParts.manage());
        peers.add(ProjectInvitationParts.manage());
        // Preview deployments of granted sites: view, create for a chosen ref,
        // destroy. Scoped by the site's manage grant like domains are.
        HohenheimPanel.addIf(peers, PreviewParts.manage(), Role.PROXY);
        // The tenant's OWN forge installations: register one, test it, use it on the
        // tenant's own sites. Shared operator providers are usable but never listed
        // here -- see GitProviderParts.manage().
        HohenheimPanel.addIf(peers, GitProviderParts.manage(), Role.PROXY);
        // The tenant's OWN storages: where its sites keep their files and its backups go (board FO128 screen 6),
        // listed with the ones everyone may use by StorageListParts.manage, which their records stand under.
        HohenheimPanel.addIf(peers, BackupTargetParts.manage(), Role.INSTANCES);
        HohenheimPanel.addIf(peers, StorageListParts.manage(), Role.INSTANCES);
        // The shared folders shared with the person: each one's page, how he opens it from his computers.
        HohenheimPanel.addIf(peers, SharedFolderParts.manage(), SharedFolderParts.ROLE);
        HohenheimPanel.addIf(peers, AccessListParts.manage(), Role.PROXY);
        HohenheimPanel.addIf(peers, AccessRuleParts.manage(), Role.PROXY);
        HohenheimPanel.addIf(peers, ProtectedPathParts.manage(), Role.PROXY);
        HohenheimPanel.addIf(peers, SiteRedirectParts.manage(), Role.PROXY);
        // The tenant's apps: its sites and instances read as one list (AppDirectory). Declared last, because its
        // toolbar names the sibling entries this node registered.
        HohenheimPanel.addIf(peers, AppParts.manage(HohenheimPanel.present(peers, HohenheimSlugs.SITES,
                HohenheimSlugs.INSTANCES, HohenheimSlugs.INSTANCE_TEMPLATES, HohenheimSlugs.PREVIEWS,
                    HohenheimSlugs.GIT_PROVIDERS, HohenheimSlugs.BACKUP_TARGETS),
            HohenheimPanel.present(peers, AppDirectory.sourceEntrySlugs()),
            HohenheimPanel.present(peers, HohenheimSlugs.PUT_ONLINE).isEmpty() ? null : HohenheimSlugs.PUT_ONLINE),
            Role.PROXY, Role.INSTANCES);
        // Through a project's address the rail ends on the person's own account, which lives at the main address.
        peers.add(PanelLink.builder(HohenheimIds.id("manage_my_account"), "my-account",
                HohenheimMicrocopy.PROJECT.of("project_my_account"), AuthEndpoints.GET_ACCOUNT.bind())
            .icon(Icon.of("user"))
            .navOrder(90)
            .shownOnlyAtDoors()
            .build());
        HohenheimPanel.addCluster(peers, HohenheimPanel.cluster("tenant_domains", HohenheimSlugs.Cluster.DOMAIN_NAMES,
            "globe", 50), HohenheimSlugs.DOMAINS, HohenheimSlugs.DNS_RECORDS, HohenheimSlugs.CERTIFICATES,
                HohenheimSlugs.ACCESS_LISTS);
        HohenheimPanel.addCluster(peers, HohenheimPanel.cluster("team", HohenheimSlugs.Cluster.TEAM, "users", 60),
            HohenheimSlugs.PROJECTS,
            HohenheimSlugs.PROJECT_MEMBERS);
        // The host is operator inventory: no twin here may filter, sort, search or read by it.
        HostFields.requireWithheld(peers);
        PanelRecordWrites.requireNoOwnDeletion(peers);
        return peers;
    }

    /**
     * THE SiteModel default source, serving the admin pickers AND the /manage
     * tenant surface through one per-principal scope (admins unconstrained,
     * tenants their granted sites, everyone else nothing). Registered
     * server-side (not in HohenheimSources) because the scope reads zenit-auth
     * record grants, which common code cannot see.
     * AIDEV-NOTE: the browser registry legitimately lacks this source, and
     * that is SAFE only because the framework treats the browser registry as
     * a subset: widget-config revival tolerates browser-unresolvable tokens
     * and client re-renders reach /zn/records/{token} by TOKEN (zenit-widget
     * RecordsFunctions/ChartFunctions). Naming this token in a widget config
     * used to kill soft navigation onto /admin/dashboard (revival rejected
     * 'hohenheim.site' against the browser registry) -- pinned by
     * NavigationTest.softNavDashboardKeepsStatTitlesIconsAndAttentionEntries
     * and zenit-cms's ServerOnlySourceSoftNavBrowserTest. The trade-off of
     * staying server-only: client-side source pickers and rule vocabularies
     * cannot offer it.
     * AIDEV-NOTE: this replaced the separate "hohenheim.manage_site" source --
     * two sources with identical semantics over one model were a shadowing
     * hazard.
     */
    public static synchronized void registerSiteSource() {
        if (sourceRegistered) {
            return;
        }
        sourceRegistered = true;
        declareSources();
    }

    /**
     * The registration body {@link #registerSiteSource} runs exactly once at boot,
     * callable again so a test can replay it against a fresh registry.
     *
     * AIDEV-NOTE: every declaration here is an override(), never a register(). zenit-cms
     * derives a default source for every model a RowResource exposes whose schema has a
     * display field -- and the display-field CONVENTION means a plain "name" column is
     * enough, so all of these models derive one. Replacement is complete and never a
     * merge, so an explicit source that changes the derived gate is REFUSED at boot
     * unless it says the change is deliberate; every source below narrows the derived
     * admin gate to a walk-confirmed manage scope, which IS that deliberate change.
     *
     * AIDEV-NOTE: no scope is SPELLED here. Each source applies its model's
     * {@link TenantScopes} declaration, the same one the Manage* resource's accessFunction
     * reads, so a picker and the /manage list cannot drift apart again (they had: the
     * instance source offered generated rows and the domain source the domains of
     * soft-deleted sites, both of which the lists hid).
     */
    static void declareSources() {
        // The SiteModel default source. zenit-cms derives one from SiteModel.NAME through
        // both the admin site entry and its delegated twin (SiteParts); this server-side
        // declaration replaces it deliberately, because its scope reads zenit-auth grants
        // unavailable to the common/browser registration lane.
        // Its status and whether it is switched on are projected: what an assistant's list and read say of a site.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(SiteModel.REF)
            .project(SiteModel.NAME, SiteModel.STATUS, SiteModel.ENABLED)
            .search(SiteModel.NAME, SiteModel.SLUG)
            .scopedBy(TenantScopes.SITES)
            .build());

        // The domain source, for the SAME reason and by the same verb -- plus one that is
        // specific to this model: site_domain is exposed by TWO resources (the admin
        // DomainParts.admin() and the delegated DomainParts.manage()), so zenit-cms derives
        // a default source from BOTH panels and which one wins is decided by panel walk
        // ORDER. That is a shadowing hazard exactly like the deleted "hohenheim.manage_site"
        // one: it decides whether the token is admin-gated-unscoped or manage-gated-scoped
        // at boot. This explicit registration makes the answer boot-order-independent.
        // AIDEV-NOTE: scoped by the domain's PARENT SITE, never by a grant on the domain
        // row -- SiteDomainModel deliberately has NO grant surface of its own:
        // a second authority over a
        // child row is a second authority that can disagree with the first.
        // AIDEV-NOTE: the base now carries the live-site filter the /manage list always
        // applied: a domain of a soft-deleted site is no longer offered by a picker either.
        // AIDEV-NOTE: the model's REFERENCE policy is the MANAGED scope, while the /manage Addresses list reads the
        // wider read scope (TenantScopes.DOMAINS): a tenant who may view an app reads its addresses there, and a
        // picker never offers one the tenant could not attach -- the access-list two-scope shape.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(SiteDomainModel.REF)
            .search(SiteDomainModel.HOSTNAME)
            // An address is made through a site: a pick naming a host name no address has says so, for a game
            // address as for any other (found 2026-11-30: "Nothing here is named r4-game..." and nothing more).
            .noneNamed(HohenheimMicrocopy.HOHENHEIM.of("address_none_named"))
            .scopedBy(TenantScopes.MANAGED_DOMAINS)
            .referencePolicy()
            .build());

        // Access lists: the model's REFERENCE policy. The pickers (a site's list, a protected
        // path's list) offer shared rows plus the principal's managed ones -- the git-provider
        // policy verbatim -- while the /manage list keeps its OWNED scope
        // (TenantScopes.MANAGED_ACCESS_LISTS): a picker reads the reference policy ahead of any
        // panel resource's source, so the tenant list is never widened to offer a shared row.
        // An explicit override for the same two-panel shadowing reason as site_domain
        // (the admin access-list entry and its /manage twin, AccessListParts, both expose the model).
        // It keeps the facet the derived default had: inline create through the admin entry, offered to whoever holds
        // admin access (an operator in a protected path's pick; never a tenant). Without it every pick over lists read
        // "No results found" on an installation that had none yet.
        Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN),
            "the admin panel is registered before its sources");
        RecordSourceRegistry.INSTANCE.override(adminCreatable(RecordSource.of(AccessListModel.REF)
            .search(AccessListModel.NAME)
            .scopedBy(TenantScopes.USABLE_ACCESS_LISTS)
            .referencePolicy(), admin, HohenheimSlugs.ACCESS_LISTS)
            .build());

        // Protected paths: child rows scoped by their parent SITE, like domains.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(ProtectedPathModel.REF)
            .search(ProtectedPathModel.PATH)
            .scopedBy(TenantScopes.PROTECTED_PATHS)
            .build());

        // Shared folders, exposed by the admin entry and its /manage twin (SharedFolderParts): one explicit source for
        // the same two-panel shadowing reason as the domains. It is also what an assistant lists and reads (list
        // kind=shared_folder_app lists the apps using each): whoever manages their server reads every one with its
        // server's facts; a person a folder is shared with (FO183 screen 4) reads that one, its name, server and size
        // limit, so he learns its code, the second half of his SFTP sign-in, and its read tells him how he opens it
        // (the kind's code read too: RoleGatedKindReads).
        // AIDEV-NOTE: an explicit source replaces the derived one WHOLE: what a read names (the owner app among them)
        // is exactly what this projects; it replaced HohenheimMcpModule's own list of the kind.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(SharedFolderModel.REF)
            .project(SharedFolderModel.NAME, SharedFolderModel.SERVER_ID, SharedFolderModel.AREA_ID,
                SharedFolderModel.QUOTA_BYTES, SharedFolderModel.GROUP_ID, SharedFolderModel.OWNER_APP_ID)
            .fieldAccess(field -> FOLDER_SERVER_FACTS.contains(field)
                ? FieldAccess.requirePermission(HohenheimPanel.ACCESS) : null)
            .search(SharedFolderModel.NAME)
            .scopedBy(TenantScopes.SHARED_FOLDERS)
            .build());

        // Site redirects: child rows scoped by their parent SITE, like protected paths.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(SiteRedirectModel.REF)
            .search(SiteRedirectModel.FROM_PATH)
            .scopedBy(TenantScopes.REDIRECTS)
            .build());

        // Access rules: child rows scoped by their parent LIST, like protected paths by their site. zenit-cms would
        // derive the model's source from the admin entry (AccessRuleParts), admin-gated; the API's tenant writes and
        // the pickers read through the parent list's manage scope instead, so this explicit source replaces it.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(AccessRuleModel.REF)
            .search(AccessRuleModel.SEARCH_TEXT)
            .scopedBy(TenantScopes.ACCESS_RULES)
            .build());

        // DNS records: this one scopes child rows by their parent zone, so a tenant reaches
        // names inside a zone it cannot otherwise enumerate -- a deliberate narrowing of the
        // admin-gated default zenit-cms derives from DnsRecordModel.NAME.
        // The create half serves the list pages' quick-add bar. It is ADMIN-gated on top
        // of the source's own read scope, because its form carries zone_id: adding "into
        // an arbitrary zone" is an operator act, while a tenant's create lane is
        // ManageDnsRecordParts' form, which resolves the zone from the name it typed.
        // The write pipeline (TenantWrites) stays the gate either way -- this only decides
        // which surface is OFFERED.
        //
        // AIDEV-NOTE: the provider is the FRAMEWORK's own resource-backed one
        // (CmsRecordSources.createProviderFor), which is what zenit-cms derives for every
        // creatable entry whose source it registers itself. An explicit source
        // replaces the derived default WHOLE -- facets never merge -- so the create half
        // has to be declared here or the bar simply never appears. It used to be a
        // hand-written copy of that provider; nothing about the reduction or the
        // persistence path was ever hohenheim-specific.
        var dnsRecords = RecordSource.of(DnsRecordModel.REF)
            .search(DnsRecordModel.NAME, DnsRecordModel.VALUE)
            .scopedBy(TenantScopes.DNS_RECORDS)
            .notForAssistants(KeptFromAssistants.DNS_RECORD);
        RecordSourceRegistry.INSTANCE.override(adminCreatable(dnsRecords, admin, HohenheimSlugs.DNS_RECORDS).build());

        // Certificates: this REPLACES the common ADMIN_ACCESS-gated registration (which the
        // browser registry keeps, legitimately -- the scope below reads zenit-auth record
        // grants that common code cannot see). The base criteria is the SAME method the
        // common registration uses, never a second copy of the ACME-account exclusion.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(CertificateModel.REF)
            .search(CertificateModel.NICE_NAME)
            .scopedBy(TenantScopes.CERTIFICATES)
            .build());

        // Instances: the SAME two-panel shadowing hazard as sites and domains, now that
        // InstanceParts.manage() exposes the model beside InstanceParts.admin() --
        // which of the two derived defaults wins (admin-gated-unscoped versus
        // manage-gated-scoped) would otherwise be decided by panel walk ORDER at boot.
        // AIDEV-NOTE: kind IS projected because the site form's dependent instance
        // pick (HohenheimPickRules.UpstreamInstanceRules) narrows on it -- the
        // projection is the rule vocabulary, so dropping it silently 400s the picker.
        // AIDEV-NOTE: the base excludes GENERATED instances like the /manage list always
        // did (TenantScopes.INSTANCES): a product-tier-owned row is managed through its
        // owning record, and a picker offering it was a tenant read the list refused. Its scope
        // is INSTANCE_READERS, never the live-only INSTANCES: the archived lane keeps trashed rows
        // out of every pick and search, while a stored reference still names its trashed instance.
        // The status is projected as well: what an assistant's list and read say of an app. Its archived lane is
        // offered, never read unasked: list kind=app show=archived names the apps in the Trash (InstanceParts.admin),
        // for an operator the generated rows their owners left there too (TenantScopes.INSTANCE_READERS).
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(InstanceModel.REF)
            .project(InstanceModel.NAME, InstanceModel.KIND, InstanceModel.STATUS)
            .search(InstanceModel.NAME)
            .scopedBy(TenantScopes.INSTANCE_READERS)
            .offeringArchived()
            .build());

        // Deploys and builds, named by their codes in an assistant's read: scoped by the record they are for.
        DeployReads.declareSources();

        // Templates: exposed by TWO entries (InstanceTemplateParts.admin and .manage),
        // so a derived default would be boot-order-decided --
        // the same shadowing hazard as instances above. The scope is THE catalog policy:
        // operators browse everything, everyone else only APPROVED templates. The
        // instance form's dependent template pick narrows on the projected kind.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(InstanceTemplateModel.REF)
            .project(InstanceTemplateModel.NAME, InstanceTemplateModel.KIND)
            .search(InstanceTemplateModel.NAME)
            .scopedBy(TenantScopes.INSTANCE_TEMPLATES)
            .build());

        // Record schedules: this declaration carries the SAME scope the delegated resource
        // enforces, so a picker and the resource can never disagree -- a deliberate
        // narrowing of the default derived from RecordScheduleModel.NAME.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(RecordScheduleModel.REF)
            .search(RecordScheduleModel.NAME)
            .scopedBy(TenantScopes.INSTANCE_SCHEDULES)
            .build());

        // Projects: the SAME two-derived-defaults hazard, now that ManageProjectResource
        // exposes the model beside the admin ProjectResource -- and the widest of the two
        // would name every tenant's projects to whoever a picker rendered for. The scope
        // is THE visibility policy, so a picker and the resource can never disagree.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(ProjectModel.REF)
            .search(ProjectModel.NAME)
            .scopedBy(TenantScopes.PROJECTS)
            .build());

        // Managed databases: the common registration (HohenheimSources) is ADMIN_ACCESS
        // with no accessCriteria, which the browser registry legitimately keeps. Here the
        // model is exposed by a SECOND resource (DatabaseParts#manage beside the admin
        // DatabaseParts#admin), so without this the widest of the two derived defaults
        // decides -- and it would name every tenant's database to whoever a picker
        // rendered for, starting with the site-database attachment picker. override, not
        // register: the manage panel deliberately serves a WIDER audience than the
        // databases panel's own permission, scoped to what each principal was granted.
        // Each offered database names its engine and stored state, and one whose setup failed wears the warning
        // glyph, so an attach picker never offers a failed database as if it worked (stored facts: no per-row read).
        // The id is projected so a picker's rules (the attach form's "not attached yet") can narrow on it. The name is
        // not: a database is named by its title, the name it is shown by (DatabaseModel.SHOWN_NAMES), never its stored,
        // owner-prefixed one; beside it a list or read says its project and the apps using it (DatabaseParts.readLines).
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(DatabaseModel.REF)
            .project(DatabaseModel.ID)
            .search(DatabaseModel.NAME)
            .scopedBy(TenantScopes.DATABASES)
            .subtitle((row, chain) -> databaseFacts(row).resolve(chain == null ? LocaleChain.empty() : chain,
                MessageResolvers.getDefault()))
            .icon(row -> DatabaseModel.STATUS_ACTIVE.equals(row.get(DatabaseModel.STATUS))
                || DatabaseModel.STATUS_PROVISIONING.equals(row.get(DatabaseModel.STATUS))
                ? "database" : "triangle-exclamation")
            .build());
        RecordReadLines.registerListed(DatabaseModel.MODEL_ID, ManagePanel.class, DATABASE_FACTS);

        // Instance devices: same two-derived-defaults hazard again, and the widest one
        // would list every tenant's disk names and sizes to whoever a picker rendered for.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(InstanceDeviceModel.REF)
            .search(InstanceDeviceModel.NAME)
            .scopedBy(TenantScopes.INSTANCE_DEVICES)
            .build());

        // Instance volumes: the same hazard; the widest default would list every tenant's host directories.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(InstanceVolumeModel.REF)
            .search(InstanceVolumeModel.NAME)
            .scopedBy(TenantScopes.INSTANCE_VOLUMES)
            .build());

        // Preview deployments: the same two-derived-defaults hazard (the admin
        // PreviewDeploymentResource and the delegated ManagePreviewDeploymentResource
        // both derive), and the widest one would name every tenant's branch names and
        // preview hostnames to whoever a picker rendered for.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(PreviewDeploymentModel.REF)
            .search(PreviewDeploymentModel.HOSTNAME, PreviewDeploymentModel.GIT_REF)
            .scopedBy(TenantScopes.PREVIEWS)
            .build());

        // Git providers: the SAME two-derived-defaults hazard (the admin
        // GitProviderParts.admin() and the delegated GitProviderParts.manage() both derive one
        // from the model's display field), and the widest of the two would name every
        // tenant's forge installation -- host included -- to whoever a picker rendered
        // for. The scope IS the visibility policy (shared rows plus the ones the
        // principal manages), so the site form's provider picker and this source can
        // never disagree. It is the model's REFERENCE policy, as access lists' is: the
        // /manage list keeps its owned scope (TenantScopes.MANAGED_GIT_PROVIDERS).
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(GitProviderModel.REF)
            .search(GitProviderModel.NAME)
            .scopedBy(TenantScopes.USABLE_GIT_PROVIDERS)
            .referencePolicy()
            .build());

        // Storages: the SAME two-derived-defaults hazard (BackupTargetParts.admin and .manage both derive one from the
        // model's display field), and the widest would name every tenant's storage, host and bucket included, to
        // whoever a picker rendered for. The pickers offer what a tenant may USE (their own and the ones everyone may
        // use); the /manage records keep their owned scope (TenantScopes.MANAGED_STORAGES).
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(BackupTargetModel.REF)
            .search(BackupTargetModel.NAME)
            // Each storage's line under its name in a pick is its kind (board FO144 screen 6).
            .subtitle(BackupTargetParts::kindLine)
            .scopedBy(TenantScopes.USABLE_STORAGES)
            .referencePolicy()
            .build());

        // Instance-database attachments: the row names both a workload and a credential
        // store, so this source must carry the parent instance's visibility scope instead
        // of the admin gate zenit-cms derives.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(InstanceDatabaseModel.REF)
            .title()
            .scopedBy(TenantScopes.INSTANCE_DATABASES)
            .build());

        // Database servers: the model's REFERENCE policy, what a caller may name or list one by: an operator every
        // one, a project's person those his project lets him make databases on (TenantScopes.DATABASE_SERVERS), each
        // by name and kind and, beside it, the project of his it is the default of. The operator's own picks name the
        // engines panel's source explicitly (RelationPick.of(field, model)), so they keep its host rules.
        // AIDEV-NOTE: until 2026-11-29 the kind was read by operators alone (RoleGatedKindReads), so a project's
        // person could name no server by tool, not even one his New database form offered.
        RecordSourceRegistry.INSTANCE.override(RecordSource.of(DatabaseEngineModel.REF)
            .id(HohenheimIds.id("usable_database_engine"))
            .project(DatabaseEngineModel.NAME, DatabaseEngineModel.ENGINE)
            .search(DatabaseEngineModel.NAME)
            .scopedBy(TenantScopes.DATABASE_SERVERS)
            .referencePolicy()
            .build());
        RecordReadLines.registerListed(DatabaseEngineModel.MODEL_ID, ManagePanel.class, SERVER_DEFAULTS);
    }

    /** The one reader of a database server's defaults, held so a replayed declaration registers the same one. */
    private static final RecordReadLines.Reader SERVER_DEFAULTS = DatabaseCreateChoices::defaultsSaid;

    /** The one reader of a database's project and apps, held so a replayed declaration registers the same one. */
    private static final RecordReadLines.Reader DATABASE_FACTS = DatabaseParts::readLines;

    /**
     * Inline create through an admin entry's own create form, offered only to whoever holds the admin panel's access:
     * the explicit sources here serve both panels, and the admin entry's create endpoint refuses everyone else.
     *
     * @return the builder, creatable when the entry offers an inline create
     */
    private static <M extends Model> RecordSource.@NonNull Builder<M> adminCreatable(
            RecordSource.@NonNull Builder<M> builder, @NonNull Panel admin, @NonNull String entrySlug) {
        PanelEntry entry = admin.entryBySlug(entrySlug);
        RecordCreateProvider create = entry != null ? CmsRecordSources.createProviderFor(admin, entry) : null;
        if (create != null) {
            builder.creatable(create, HohenheimSources.ADMIN_ACCESS);
        }
        return builder;
    }

    /** @return a database's engine and stored state as a picker row's second line ("PostgreSQL, setup failed") */
    private static @NonNull Microcopy databaseFacts(@NonNull Row database) {
        Object engine = database.get(DatabaseModel.ENGINE);
        Object status = database.get(DatabaseModel.STATUS);
        return HohenheimMicrocopy.INSTANCE_DATABASE.of("picker_facts")
            .withArg("engine", engine == null ? Microcopy.literal("") : CmsSupport.enumValueLabel(DatabaseModel.ENGINE,
                engine))
            .withArg("status", status == null ? Microcopy.literal("")
                : Labels.inSentence(CmsSupport.enumValueLabel(DatabaseModel.STATUS, status)));
    }
}
