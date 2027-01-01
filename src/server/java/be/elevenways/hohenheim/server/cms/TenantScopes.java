package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.BuildHookModel;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteRedirectModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.HostnameAuthority;
import be.elevenways.hohenheim.server.auth.SubdomainAuthority;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.data.RowScope;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.CompositeCriteria;
import be.elevenways.zenit.common.orm.query.criteria.CompositeOperator;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.RecordCapabilityScope;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRunModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.server.http.HostPattern;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * THE delegated read scope of every model the /manage panel projects, declared once and
 * read by both the Manage* resource's accessFunction and ManagePanel's record source.
 *
 * AIDEV-NOTE: until 2026-09-23 each Manage* resource spelled its scope in its own
 * accessFunction and ManagePanel.declareSources spelled it again for the record source, and
 * the two had drifted: the instance source offered GENERATED (product-tier-owned) rows the
 * list hid, and the domain source listed the domains of soft-deleted sites the list hid. A
 * {@link RowScope} is the pair a source and a list both need -- a BASE every principal is
 * narrowed by and the per-principal ACCESS half -- read through zenit-cms's
 * {@code AccessFunction.scopedBy} and the source's {@code scopedBy}, so a surface can only
 * differ from its picker by naming a DIFFERENT scope, which is then visible here. A base the
 * admin resource shares is ITS declaration ({@code DomainParts.ROWS} and siblings),
 * narrowed here per principal.
 *
 * AIDEV-NOTE: two models deliberately carry TWO scopes, both declared here so the difference
 * is written down: access lists and git providers list only the rows a tenant MANAGES
 * ({@link #MANAGED_ACCESS_LISTS}, {@link #MANAGED_GIT_PROVIDERS}), while their pickers also
 * offer the operator's SHARED rows ({@link #USABLE_ACCESS_LISTS}, {@link #USABLE_GIT_PROVIDERS}).
 * A tenant may USE a shared row and must never open, retype or delete it. The usable scope is
 * each model's core REFERENCE policy ({@code RecordSource.Builder.referencePolicy()}, declared in
 * ManagePanel.declareSources), which every relation picker over the model reads, so the owned
 * scope never has to widen to make a shared row attachable.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class TenantScopes {

    /**
     * Live sites (the site's SoftDeleteBehaviour hides trashed rows from every find, so the
     * base needs no filter); tenants only the ones they manage.
     */
    public static final RowScope SITES = RowScope.perPrincipal(TenantScopes::siteAccess);

    /**
     * Domains of live sites a principal may READ: those of the sites it manages, and those of the sites serving an
     * app it may view (the address model's declared visibility, {@link HohenheimAccess#readableDomainScope}). The
     * /manage Addresses list.
     */
    public static final RowScope DOMAINS = DomainParts.ROWS.andPerPrincipal(HohenheimAccess::readableDomainScope);

    /**
     * Domains of live sites a principal may USE: only those of the sites it manages. The model's reference policy
     * (pickers, a game domain's address): a tenant reading an app's address never attaches it.
     */
    public static final RowScope MANAGED_DOMAINS = DomainParts.ROWS.andPerPrincipal(
        ctx -> HohenheimAccess.managedSiteScope(ctx, Models.get(SiteDomainModel.class),
            SiteDomainModel.SITE_ID::in));

    /** Protected paths of live sites; tenants only those of the sites they manage. */
    public static final RowScope PROTECTED_PATHS = ProtectedPathParts.ROWS.andPerPrincipal(
        ctx -> HohenheimAccess.managedSiteScope(ctx, Models.get(ProtectedPathModel.class),
            ProtectedPathModel.SITE_ID::in));

    /** Redirects of live sites; tenants only those of the sites they manage. */
    public static final RowScope REDIRECTS = SiteRedirectParts.ROWS.andPerPrincipal(
        ctx -> HohenheimAccess.managedSiteScope(ctx, Models.get(SiteRedirectModel.class),
            SiteRedirectModel.SITE_ID::in));

    /** DNS records; tenants only the names they answer for plus explicit view grants. */
    public static final RowScope DNS_RECORDS = RowScope.perPrincipal(TenantScopes::dnsRecordAccess);

    /**
     * DNS zones; tenants only those they reach on the record API ({@link #reachesZone}): a zone holding a record they
     * see, or a hostname of a site they manage. Their record tools name such a zone; every other stays unknown.
     */
    public static final RowScope DNS_ZONES = RowScope.perPrincipal(TenantScopes::zoneAccess);

    /**
     * Certificates minus the ACME account row; tenants only the walk-reachable ones.
     *
     * AIDEV-NOTE: the base is THE admin {@link CertificateParts#ROWS} (itself
     * {@link HohenheimSources#notTheAcmeAccountRow} and no row kept only for a move's forward), never a second
     * spelling of the exclusion (ManageCertificateResource used to carry one).
     */
    public static final RowScope CERTIFICATES = CertificateParts.ROWS.andPerPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(CertificateModel.class),
            CertificateModel.MODEL_ID, HohenheimCapabilities.VIEW, CertificateModel.ID::in));

    /**
     * Live AUTHORED instances; tenants only the ones the walk confirms {@code view} on.
     *
     * AIDEV-NOTE: GENERATED rows (database engines, stack services, releases) are managed
     * through their owning record's surface and never through a picker or the /manage
     * list -- THE {@link InstanceModel#liveAuthored} clause the instance and file APIs read too.
     */
    public static final RowScope INSTANCES = RowScope.within(HohenheimIds.id("live_authored_instances"),
        InstanceModel::liveAuthored).andPerPrincipal(TenantScopes::viewableInstances);

    /**
     * Who may READ an instance in any archived lane, the instance model source's scope: {@link #INSTANCES} without its
     * trash half, and for an operator the generated rows of the Instances list's Trash too.
     *
     * AIDEV-NOTE: on a record source the archived lane decides trash (a picker, a list and a search hop read live
     * rows only), while a stored reference reads both lanes under this scope: a backup of a trashed instance names
     * it, marked deleted, to whoever may read it, and never by a bare id.
     *
     * AIDEV-NOTE: a generated row is its owner's while it lives; one its owner left in the trash (a database's engine,
     * a stack's service) is the operator's to delete for good, so the archived lane of {@code list kind=app} names it
     * as the Instances list's Trash does (found on Feeny 2026-12-06: such rows were listed nowhere).
     */
    public static final RowScope INSTANCE_READERS = RowScope.within(HohenheimIds.id("readable_instances"),
        TenantScopes::authoredOrLeftInTheTrash).andPerPrincipal(TenantScopes::readableInstances);

    /** @return the authored instances in either lane, and the trashed rows the Instances list's Trash holds */
    private static @NonNull Criteria authoredOrLeftInTheTrash() {
        return Criteria.or(InstanceModel.authored(),
            Criteria.and(InstanceModel.SOFT_DELETE.isTrashed(), InstanceParts.listedByOperator()));
    }

    /** @return {@link #viewableInstances}, narrowed to authored rows for anyone but an operator */
    private static @Nullable Criteria readableInstances(@NonNull AccessContext ctx) {
        Criteria viewable = viewableInstances(ctx);
        if (HohenheimAccess.isAdmin(ctx)) {
            return viewable;
        }
        return viewable == null ? InstanceModel.authored() : Criteria.and(InstanceModel.authored(), viewable);
    }

    private static @Nullable Criteria viewableInstances(@NonNull AccessContext ctx) {
        return HohenheimAccess.instanceScope(ctx, HohenheimCapabilities.VIEW);
    }

    /**
     * The template catalog: operators browse everything, everyone else only APPROVED rows, and at a project's address
     * a person whose creating the project's allowance binds only the approved ones the project allows.
     */
    public static final RowScope INSTANCE_TEMPLATES = RowScope.perPrincipal(ctx -> {
        if (HohenheimAccess.isAdmin(ctx)) {
            return null;
        }
        Set<Integer> allowed = ProjectAllowances.templatesAtDoor(ctx);
        return allowed == null ? InstanceTemplateModel.APPROVED_AT.isNotNull()
            : allowed.isEmpty() ? Models.get(InstanceTemplateModel.class).matchNone()
            : Criteria.and(InstanceTemplateModel.APPROVED_AT.isNotNull(),
                InstanceTemplateModel.ID.in(new ArrayList<>(allowed)));
    });

    /** Instance schedules; tenants only those of viewable instances. */
    public static final RowScope INSTANCE_SCHEDULES = InstanceScheduleParts.ROWS.andPerPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(RecordScheduleModel.class),
            InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW, TenantScopes::recordIdIn));

    /**
     * Schedule steps, visible exactly when their PARENT schedule is: an unconstrained parent scope
     * answers unconstrained here too, anything else enumerates the visible schedule ids.
     *
     * AIDEV-NOTE: enumerated rather than a correlated subquery -- the ORM offers no EXISTS
     * composition here, the set is one tenant's schedules, and an empty set becomes matchNone
     * rather than IN () (which some backends widen).
     */
    public static final RowScope INSTANCE_SCHEDULE_STEPS = RowScope.perPrincipal(ctx -> scheduleChildAccess(ctx,
        Models.get(RecordScheduleStepModel.class), RecordScheduleStepModel.SCHEDULE_ID));

    /** Runs of instance schedules, visible exactly when their schedule is, as its steps are. */
    public static final RowScope INSTANCE_SCHEDULE_RUNS = RowScope.within(
        () -> RecordScheduleRunModel.MODEL.eq(InstanceModel.MODEL_ID.toString())).andPerPrincipal(
        ctx -> scheduleChildAccess(ctx, Models.get(RecordScheduleRunModel.class),
            RecordScheduleRunModel.SCHEDULE_ID));

    /** Projects: THE visibility policy (membership, narrowed by an API key's scopes). */
    public static final RowScope PROJECTS = RowScope.perPrincipal(Projects::visibleScope);

    /** Managed databases; tenants only the ones they hold {@code view} on. */
    public static final RowScope DATABASES = RowScope.perPrincipal(
        ctx -> HohenheimAccess.databaseScope(ctx, HohenheimCapabilities.VIEW));

    /**
     * Database servers: an operator every one, anyone else exactly those a project lets him make databases on, as the
     * New database form offers them ({@link DatabaseCreateChoices#offeredServers}); another project's stays unknown.
     */
    public static final RowScope DATABASE_SERVERS = RowScope.perPrincipal(ctx -> {
        if (HohenheimAccess.isAdmin(ctx)) {
            return null;
        }
        Set<Integer> offered = DatabaseCreateChoices.offeredServers(ctx);
        return offered.isEmpty() ? Models.get(DatabaseEngineModel.class).matchNone()
            : DatabaseEngineModel.ID.in(new ArrayList<>(offered));
    });

    /** Devices attached to an instance; tenants only those of viewable instances. */
    public static final RowScope INSTANCE_DEVICES = InstanceAttachmentParts.DEVICE_ROWS.andPerPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(InstanceDeviceModel.class),
            InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW, InstanceDeviceModel.INSTANCE_ID::in));

    /** Volumes declared on an instance; tenants only those of viewable instances, read-only. */
    public static final RowScope INSTANCE_VOLUMES = VolumeParts.ROWS.andPerPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(InstanceVolumeModel.class),
            InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW, InstanceVolumeModel.INSTANCE_ID::in));

    /**
     * Instance-owned variables; tenants only those of viewable instances. VIEW, never MANAGE or CONFIG: the list is
     * the read-only face the Provisioning tab always showed to anyone who may open the instance.
     */
    public static final RowScope INSTANCE_VARIABLES = InstanceVariableParts.ROWS.andPerPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(InstanceVariableModel.class),
            InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW, InstanceVariableModel.INSTANCE_ID::in));

    /** Instance-database attachments; tenants only those of viewable instances. */
    public static final RowScope INSTANCE_DATABASES = InstanceAttachmentParts.DATABASE_ROWS.andPerPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(InstanceDatabaseModel.class),
            InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW, InstanceDatabaseModel.INSTANCE_ID::in));

    /**
     * Build hooks; owners only those of applications they MANAGE, never VIEW: a hook is a standing delegation of the
     * application's deploy, so who may see one is who may create, regenerate and revoke it.
     */
    public static final RowScope BUILD_HOOKS = BuildHookParts.ROWS.andPerPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(BuildHookModel.class),
            InstanceModel.MODEL_ID, HohenheimCapabilities.MANAGE, BuildHookModel.INSTANCE_ID::in));

    /** Snapshots of the instances the principal holds {@code snapshots} on. */
    public static final RowScope INSTANCE_SNAPSHOTS = RowScope.perPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(InstanceSnapshotModel.class),
            InstanceModel.MODEL_ID, HohenheimCapabilities.SNAPSHOTS, InstanceSnapshotModel.INSTANCE_ID::in));

    /** Backups of the instances the principal holds {@code backups} on. */
    public static final RowScope INSTANCE_BACKUPS = RowScope.perPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(InstanceBackupModel.class),
            InstanceModel.MODEL_ID, HohenheimCapabilities.BACKUPS, InstanceBackupModel.INSTANCE_ID::in));

    /**
     * Live previews (trashed ones are hidden by the model's SoftDeleteBehaviour); tenants only
     * those of the APPLICATIONS they manage.
     */
    public static final RowScope PREVIEWS = RowScope.perPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(PreviewDeploymentModel.class),
            InstanceModel.MODEL_ID, HohenheimCapabilities.MANAGE, PreviewDeploymentModel.APPLICATION_ID::in));

    /** Deploys (release operations); tenants only those of the apps they view and the sites they manage. */
    public static final RowScope DEPLOYS = RowScope.perPrincipal(ctx -> ownedOperations(ctx,
        Models.get(ReleaseOperationModel.class), ReleaseOperationModel.FOR_MODEL, ReleaseOperationModel.FOR_ID));

    /** Builds; tenants only those of the apps they view and the sites they manage, the two owners a build has. */
    public static final RowScope BUILDS = RowScope.perPrincipal(ctx -> ownedOperations(ctx,
        Models.get(BuildOperationModel.class), BuildOperationModel.FOR_MODEL, BuildOperationModel.FOR_ID));

    /** The access lists a tenant OWNS: the /manage list. */
    public static final RowScope MANAGED_ACCESS_LISTS = RowScope.perPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(AccessListModel.class),
            AccessListModel.MODEL_ID, HohenheimCapabilities.MANAGE, AccessListModel.ID::in));

    /** The access lists a tenant may ATTACH: shared rows plus the managed ones (the pickers). */
    public static final RowScope USABLE_ACCESS_LISTS = RowScope.perPrincipal(HohenheimAccess::accessListScope);

    /** The rules of the access lists a tenant manages. */
    public static final RowScope ACCESS_RULES = RowScope.perPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(AccessRuleModel.class),
            AccessListModel.MODEL_ID, HohenheimCapabilities.MANAGE, AccessRuleModel.ACCESS_LIST_ID::in));

    /** The git providers a tenant OWNS: the /manage list. */
    public static final RowScope MANAGED_GIT_PROVIDERS = RowScope.perPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(GitProviderModel.class),
            GitProviderModel.MODEL_ID, HohenheimCapabilities.MANAGE, GitProviderModel.ID::in));

    /** The git providers a tenant may USE: shared rows plus the managed ones (the pickers). */
    public static final RowScope USABLE_GIT_PROVIDERS = RowScope.perPrincipal(HohenheimAccess::gitProviderScope);


    /** The storages a tenant OWNS: the /manage records they open, test, edit and delete. */
    public static final RowScope MANAGED_STORAGES = RowScope.perPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(BackupTargetModel.class),
            BackupTargetModel.MODEL_ID, HohenheimCapabilities.MANAGE, BackupTargetModel.ID::in));

    /** The storages a tenant may USE: the ones everyone may use plus their own (every storage picker). */
    public static final RowScope USABLE_STORAGES = RowScope.perPrincipal(HohenheimAccess::storageScope);

    /**
     * Shared folders: whoever manages their server every one (the admin permission, or an operator's files credential
     * through every folder's files), anyone else those shared with him (FO183 screen 4), to read or to write.
     */
    public static final RowScope SHARED_FOLDERS = RowScope.perPrincipal(
        ctx -> HohenheimAccess.grantScope(ctx, Models.get(SharedFolderModel.class), SharedFolderModel.MODEL_ID,
            HohenheimCapabilities.FILES_READ, SharedFolderModel.ID::in));

    private TenantScopes() {
    }

    /**
     * @return null for an unconstrained scope (the admin row, an every-site holder), an
     *         impossible criteria for principals without grants, else {@code ID IN (managed ids)}
     */
    private static @Nullable Criteria siteAccess(@NonNull AccessContext ctx) {
        return HohenheimAccess.managedSiteScope(ctx, Models.get(SiteModel.class), SiteModel.ID::in);
    }

    /** @return null when the parent schedule scope leaves this principal unconstrained, else the schedules' children */
    private static @Nullable Criteria scheduleChildAccess(@NonNull AccessContext ctx, @NonNull Model children,
                                                          @NonNull IntegerField scheduleId) {
        if (INSTANCE_SCHEDULES.accessCriteria(ctx) == null) {
            return null;
        }
        Criteria schedules = INSTANCE_SCHEDULES.criteria(ctx);
        Set<Integer> scheduleIds = new LinkedHashSet<>();
        for (Row schedule : Models.get(RecordScheduleModel.class).find().where(schedules).all()) {
            scheduleIds.add(schedule.get(RecordScheduleModel.ID));
        }
        return scheduleIds.isEmpty() ? children.matchNone() : scheduleId.in(scheduleIds);
    }

    /** Record schedules key their target polymorphically, so the id set folds to strings. */
    private static @NonNull Criteria recordIdIn(@NonNull Set<Integer> instanceIds) {
        Set<String> ids = new LinkedHashSet<>();
        for (Integer id : instanceIds) {
            ids.add(String.valueOf(id));
        }
        return RecordScheduleModel.RECORD_ID.in(ids);
    }

    /**
     * The operation records (deploys, builds) of the owners a principal reads: an app it may view, the reader of its
     * Deploys tab, or a site it manages, the reader of the site's deploy and build routes.
     *
     * @return null for an unconstrained scope, else a criteria that never widens past the two owner sets
     */
    private static @Nullable Criteria ownedOperations(@NonNull AccessContext ctx, @NonNull Model model,
                                                      @NonNull StringField forModel, @NonNull IntegerField forId) {
        Criteria apps = HohenheimAccess.grantScope(ctx, model, InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW,
            forId::in);
        Criteria sites = HohenheimAccess.managedSiteScope(ctx, model, forId::in);
        if (apps == null && sites == null) {
            return null;
        }
        Criteria ownedApps = forModel.eq(InstanceModel.MODEL_ID.toString());
        Criteria ownedSites = forModel.eq(SiteModel.MODEL_ID.toString());
        return Criteria.or(apps == null ? ownedApps : Criteria.and(ownedApps, apps),
            sites == null ? ownedSites : Criteria.and(ownedSites, sites));
    }

    /**
     * The DNS records a principal may read: the ones under a hostname it answers for, plus
     * the ones explicitly granted {@code view}.
     *
     * AIDEV-NOTE: the derived half enumerates EXACT managed hostnames only. A managed
     * WILDCARD domain confers write authority over the names it covers (HostnamePatterns
     * .covers, via HostnameAuthority) but contributes no owner label here, so such a row is
     * authored-but-unlisted until an explicit view grant. Deliberate: the read scope is a
     * criteria over stored owner labels, and widening it to "any label a wildcard could
     * cover" would need a scan of dns_records to build a query over dns_records.
     *
     * @return null for an unconstrained walk scope, else a criteria that never widens
     *         past the two sets
     */
    private static @Nullable Criteria dnsRecordAccess(@NonNull AccessContext ctx) {
        // The walk's tri-state instead of hand-written isAdmin/isAnonymous branches:
        // ALL (the admin row -- DnsRecordModel declares no type-level) is the
        // unconstrained answer, and an anonymous context already scopes to NONE here
        // AND contributes no hostname clauses below, so both prefixes were second
        // spellings of rows the walk owns. The composite itself cannot fold onto
        // grantScope: the derived-hostname half is not a grant question.
        RecordCapabilityScope granted = HohenheimAccess.capabilityScope(ctx,
            DnsRecordModel.MODEL_ID, HohenheimCapabilities.VIEW);
        if (granted.isAll()) {
            return null;
        }

        List<Criteria> reachable = new ArrayList<>(zoneScopedNameCriteria(ctx));
        Set<Integer> grantedIds = HohenheimAccess.grantedRecordIds(ctx,
            DnsRecordModel.MODEL_ID, HohenheimCapabilities.VIEW);
        if (!grantedIds.isEmpty()) {
            reachable.add(DnsRecordModel.ID.in(grantedIds));
        }
        // What they made under a domain is theirs to see while they still manage its subdomains, as it is to change.
        Set<Integer> domains = HohenheimAccess.grantedRecordIds(ctx, DnsZoneModel.MODEL_ID, HohenheimCapabilities.MANAGE);
        Set<Integer> made = domains.isEmpty() ? Set.of() : HohenheimAccess.grantedRecordIds(ctx,
            DnsRecordModel.MODEL_ID, HohenheimCapabilities.MADE);
        if (!made.isEmpty()) {
            reachable.add(Criteria.and(DnsRecordModel.ID.in(made), DnsRecordModel.ZONE_ID.in(domains)));
        }

        if (reachable.isEmpty()) {
            return Models.get(DnsRecordModel.class).matchNone();
        }
        return reachable.size() == 1 ? reachable.get(0)
            : new CompositeCriteria(CompositeOperator.OR, reachable.toArray(new Criteria[0]));
    }

    /**
     * One {@code zone_id = z AND name IN (...)} clause per zone holding a managed hostname, plus the attribute-leaf
     * rows ({@code _25._tcp.mx}, {@code _dmarc}) whose host is one of those hostnames.
     *
     * AIDEV-NOTE: the site scope is read as a TRI-STATE, not as an id set. An every-site
     * holder (hohenheim.sites.manage_all) reaches every domain row, and asking for ids there
     * throws by design -- so the domain query drops its site filter instead of being handed
     * an empty set that would have silently produced no clauses at all.
     *
     * AIDEV-NOTE: the attribute leaves are an ID list read by ONE query over the underscore
     * rows of the zones that hold a managed hostname, judged by {@link DnsNames#attributeHost},
     * the rule the write side asks. A criteria alone cannot say it: {@code _x.www.mx} ends in
     * {@code .mx} and starts with an underscore, yet answers to {@code www.mx}, which may be
     * another owner's.
     */
    private static @NonNull List<Criteria> zoneScopedNameCriteria(@NonNull AccessContext ctx) {
        List<Row> domains = managedDomains(ctx);
        if (domains.isEmpty()) {
            return List.of();
        }

        HostnameAuthority.Snapshot snapshot = HostnameAuthority.Snapshot.load();
        Set<String> hostnames = new LinkedHashSet<>();
        for (Row domain : domains) {
            String hostname = domain.get(SiteDomainModel.HOSTNAME);
            if (hostname == null || hostname.isBlank()
                    || !SiteDomainModel.MATCH_EXACT.equals(domain.get(SiteDomainModel.MATCH_TYPE))) {
                continue;
            }
            // The SAME predicate the write side uses: the most specific covering rows
            // decide the name, so an exact row of a managed site lists its names even
            // under an operator's catch-all wildcard, while a name an equally specific
            // foreign row also covers is a name two owners answer for and lists nothing.
            if (HostnameAuthority.canManageOwnerName(snapshot, ctx, hostname)) {
                hostnames.add(BlastString.lower(hostname.trim()));
            }
        }
        if (hostnames.isEmpty()) {
            return List.of();
        }

        List<Criteria> perZone = new ArrayList<>();
        Map<Integer, String> originsHolding = new HashMap<>();
        for (Row zone : Models.get(DnsZoneModel.class).find().all()) {
            String origin = zone.get(DnsZoneModel.ORIGIN);
            Integer zoneId = zone.get(DnsZoneModel.ID);
            if (origin == null || zoneId == null) {
                continue;
            }
            Set<String> owners = new LinkedHashSet<>();
            for (String hostname : hostnames) {
                String owner = DnsNames.relative(origin, hostname);
                if (owner != null) {
                    owners.add(owner);
                }
            }
            if (!owners.isEmpty()) {
                perZone.add(new CompositeCriteria(CompositeOperator.AND,
                    DnsRecordModel.ZONE_ID.eq(zoneId), DnsRecordModel.NAME.in(owners)));
                originsHolding.put(zoneId, origin);
            }
        }
        if (originsHolding.isEmpty()) {
            return perZone;
        }

        Set<Integer> leaves = new LinkedHashSet<>();
        for (Row leaf : Models.get(DnsRecordModel.class).find()
                .where(DnsRecordModel.ZONE_ID.in(originsHolding.keySet()))
                .where(DnsRecordModel.NAME.startsWith("_"))
                .all()) {
            String origin = originsHolding.get(leaf.get(DnsRecordModel.ZONE_ID));
            String name = leaf.get(DnsRecordModel.NAME);
            if (origin != null && name != null
                    && hostnames.contains(DnsNames.attributeHost(DnsNames.absolute(origin, name)))) {
                leaves.add(leaf.get(DnsRecordModel.ID));
            }
        }
        if (!leaves.isEmpty()) {
            perZone.add(DnsRecordModel.ID.in(leaves));
        }
        return perZone;
    }

    /** @return the domain rows of the sites the context manages, every one for an every-site holder */
    private static @NonNull List<Row> managedDomains(@NonNull AccessContext ctx) {
        RecordCapabilityScope sites = HohenheimAccess.capabilityScope(ctx, SiteModel.MODEL_ID,
            HohenheimCapabilities.MANAGE);
        if (sites.isNone()) {
            return List.of();
        }
        var domains = Models.get(SiteDomainModel.class).find();
        if (!sites.isAll()) {
            domains.where(SiteDomainModel.SITE_ID.in(HohenheimAccess.managedSiteIds(ctx)));
        }
        return domains.all();
    }

    /**
     * Whether the context reaches a zone on the record API: it sees a record of it ({@link #DNS_RECORDS}), or a
     * hostname of a site it manages lies inside it (a host that has no record yet). Anything else is a zone this
     * context must not learn exists.
     *
     * AIDEV-NOTE: the record API answers an unreached zone EXACTLY as an unknown one (404), the rule
     * ManageDnsRecordParts.resolveZone applies on /manage by answering "no hosted zone" and "not yours" alike.
     * A domain row the caller manages is its own knowledge (its /manage/domains list shows it), so the zone
     * holding it discloses nothing new.
     */
    public static boolean reachesZone(@NonNull AccessContext ctx, @NonNull Row zone) {
        Criteria scope = DNS_RECORDS.criteria(ctx);
        if (scope == null) {
            return true;
        }
        if (Models.get(DnsRecordModel.class).find()
                .where(DnsRecordModel.ZONE_ID.eq(zone.get(DnsZoneModel.ID)))
                .where(scope).first() != null) {
            return true;
        }
        return SubdomainAuthority.holds(ctx, zone.get(DnsZoneModel.ID)) || holdsManagedHost(zone, managedDomains(ctx));
    }

    /**
     * The zones {@link #reachesZone} answers yes for, as one criteria: one read of the records the context sees and,
     * when it manages sites, one of the zones.
     *
     * @return null for every zone
     */
    private static @Nullable Criteria zoneAccess(@NonNull AccessContext ctx) {
        Criteria scope = DNS_RECORDS.criteria(ctx);
        if (scope == null) {
            return null;
        }
        Set<Integer> reached = new LinkedHashSet<>();
        for (Row record : Models.get(DnsRecordModel.class).find().where(scope).all()) {
            reached.add(record.get(DnsRecordModel.ZONE_ID));
        }
        reached.addAll(HohenheimAccess.grantedRecordIds(ctx, DnsZoneModel.MODEL_ID, HohenheimCapabilities.MANAGE));
        List<Row> domains = managedDomains(ctx);
        if (!domains.isEmpty()) {
            for (Row zone : Models.get(DnsZoneModel.class).find().all()) {
                if (holdsManagedHost(zone, domains)) {
                    reached.add(zone.get(DnsZoneModel.ID));
                }
            }
        }
        return reached.isEmpty() ? Models.get(DnsZoneModel.class).matchNone() : DnsZoneModel.ID.in(reached);
    }

    /** @return whether a hostname of one of the domains lies inside the zone */
    private static boolean holdsManagedHost(@NonNull Row zone, @NonNull List<Row> domains) {
        String origin = zone.get(DnsZoneModel.ORIGIN);
        if (origin == null) {
            return false;
        }
        for (Row domain : domains) {
            String pattern = SiteDomainModel.canonicalHostname(domain.get(SiteDomainModel.HOSTNAME),
                domain.get(SiteDomainModel.MATCH_TYPE));
            HostPattern parsed = pattern != null ? HostPattern.tryParse(pattern) : null;
            // An exact host lies where it is named, a wildcard under the literal domain after its leading label (an
            // exact host has no base); a regex or a glob inside the domain places no host, so it reaches no zone.
            String host = parsed == null ? null
                : parsed.kind() == HostPattern.Kind.EXACT ? parsed.domain() : parsed.base();
            if (host != null && DnsNames.zoneContains(origin, host)) {
                return true;
            }
        }
        return false;
    }
}
