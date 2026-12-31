package be.elevenways.hohenheim.server.auth;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DnsDyndnsCredentialModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteRedirectModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DynamicDnsService;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.files.SitePicks;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceImagePolicy;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.sitetype.ProbeableUpstream;
import be.elevenways.hohenheim.server.upstream.kinds.AddressUpstreamKind;
import be.elevenways.hohenheim.server.upstream.kinds.SiteManagerSettings;
import be.elevenways.hohenheim.server.upstream.kinds.StaticUpstreamKind;
import be.elevenways.hohenheim.server.upstream.kinds.TlsPassthroughUpstreamKind;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.protoblast.common.net.AddressScope;
import be.elevenways.zenit.common.validation.UrlPolicy;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * What a DELEGATED TENANT may write, enforced on the model write pipelines rather than on
 * any resource, form or handler.
 *
 * A write is tenant-originated when a request is in flight and its principal does NOT hold
 * the installation-wide admin permission. Everything else -- background tasks, seeds, the
 * ACME publisher, CLI tools -- runs with no ambient conduit and is system work.
 *
 * AIDEV-NOTE: the resource layer is NOT an option for any of this, for the reason
 * SiteDomainRouteInvariant.installRouteInvariant spells out at length: the framework's generic
 * revision-restore endpoint, the peer API, the zone-file import and any direct model.save
 * all reach the datasource without passing a single resource method. A form that omits a
 * field is a UX affordance, never a gate -- a direct POST carries whatever it likes.
 *
 * AIDEV-NOTE: the domain rule is a WHITELIST (see {@link #DOMAIN_TENANT_WRITABLE}), not a
 * blacklist of the four fields the decision named. A blacklist silently opens every column
 * added later; the whitelist makes a new column tenant-frozen by default and forces whoever
 * adds it to decide. Sites, instances and databases follow the same shape through the one
 * {@link #refuseFrozenColumns} rule, and every remove of a row a tenant could otherwise
 * reach answers to its parent's authority through a remove hook.
 *
 * AIDEV-NOTE: enforcement here deliberately does NOT touch the read path of
 * {@code DnsRecordModel}. {@code /nic/update} (DYNDNS_UPDATE, public, token-authenticated)
 * resolves its record with a DIRECT model query by token digest and no principal at all --
 * adding a Schema.addBeforeFindHook scope to DnsRecordModel would 404 every router polling
 * in production while looking like a security improvement. That request DOES pass here on
 * the WRITE side (an anonymous conduit reads as tenant-originated) and is allowed because it
 * is bounded to VALUE on a stored DYNAMIC row inside the type allow-list. Do not "fix" the
 * read side; the tenant READ scope lives on the RecordSource (TenantScopes.DNS_RECORDS).
 *
 * @author Jelle De Loecker
 */
public final class TenantWrites {

    /**
     * The only columns a delegated tenant may set on a site domain. Everything else must
     * keep the value it already has (or, on a create, its declared default).
     */
    private static final Set<String> DOMAIN_TENANT_WRITABLE = Set.of(
        SiteDomainModel.SITE_ID.getName(),
        SiteDomainModel.HOSTNAME.getName(),
        SiteDomainModel.FORCE_SSL.getName(),
        SiteDomainModel.HSTS_ENABLED.getName(),
        SiteDomainModel.HSTS_SUBDOMAINS.getName(),
        SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT.getName());

    /**
     * Columns the write pipeline DERIVES; comparing them against the stored row would refuse
     * ordinary saves rather than protect anything. The primary key identifies the row, the
     * timestamps are behaviour-stamped, and live_route_key is written by the route invariant
     * on a later tier of this very pass.
     */
    // AIDEV-NOTE: the four *_DERIVED sets stay HAND-WRITTEN, and that is a deliberate
    // choice rather than an omission. Deriving them from a
    // `pipelineWritten()`-style schema flag would be a new zenit Field API with exactly
    // one consumer, and it would cover only the generic three members (pk plus the two
    // behaviour-stamped timestamps): live_route_key here and settings on the instance set
    // are APP pipeline facts no schema flag expresses, so the hand list would survive the
    // abstraction and nothing would have been removed. The *_TENANT_WRITABLE sets are
    // allow-lists that fail closed, and WriteAffordanceParityTest already pins them
    // against the resource surfaces. Revisit only if a fifth model joins.
    private static final Set<String> DOMAIN_DERIVED = Set.of(
        SiteDomainModel.ID.getName(),
        SiteDomainModel.CREATED_AT.getName(),
        SiteDomainModel.UPDATED_AT.getName(),
        SiteDomainModel.LIVE_ROUTE_KEY.getName(),
        SiteDomainModel.FORCE_SSL_AUTO.getName());

    /**
     * The DNS record types a delegated tenant may author. NS/CAA/DS/DNSKEY/MX are absent by
     * DECISION, not by omission: NS delegates a subtree away, CAA disables or redirects
     * issuance for the whole name, and DS/DNSKEY are the DNSSEC trust root. TLSA is allowed at
     * a service-port name only ({@link #refusesNameShape}): it pins the certificate of one
     * service of a host, never the host's whole name.
     */
    public static final Set<String> RECORD_TYPES = Set.of(
        DnsRecordModel.TYPE_A, DnsRecordModel.TYPE_AAAA, DnsRecordModel.TYPE_CNAME,
        DnsRecordModel.TYPE_TXT, DnsRecordModel.TYPE_SRV, DnsRecordModel.TYPE_TLSA);

    /**
     * The counterpart DECISION: types a tenant is refused, each with the reason, so
     * {@code RECORD_TYPES + this == DnsRecordModel.ALL_TYPES} is a checkable claim.
     *
     * AIDEV-NOTE: the allow-list above already fails closed on an unlisted type, so this
     * set changes no behaviour -- it exists so a new record type cannot be UNDECIDED. It
     * lands as a `DnsRecordTypeVocabularyTest` failure naming itself, instead of being
     * quietly unauthorable for whoever added it. NS delegates a subtree away, CAA
     * redirects or disables issuance for the whole name, MX repoints a domain's mail.
     */
    public static final Set<String> REFUSED_RECORD_TYPES = Set.of(
        DnsRecordModel.TYPE_NS, DnsRecordModel.TYPE_CAA, DnsRecordModel.TYPE_MX);

    /** The DnsRecordModel counterpart of {@link #DOMAIN_DERIVED}: pipeline-written columns. */
    private static final Set<String> RECORD_DERIVED = Set.of(
        DnsRecordModel.ID.getName(),
        DnsRecordModel.CREATED_AT.getName(),
        DnsRecordModel.UPDATED_AT.getName());

    private static volatile boolean installed;

    private TenantWrites() {
    }

    /**
     * @return the acting caller's context (a request, or work a request scheduled), or null for
     *         declared system work and for work with no identity at all
     */
    public static @Nullable AccessContext acting() {
        return ExecutionIdentity.currentCaller();
    }

    /**
     * Whether the write in flight must be judged as a delegated tenant's rather than passed as
     * an operator's or the system's.
     *
     * AIDEV-NOTE: an ANONYMOUS request reads as tenant-originated on purpose (fail closed) --
     * that is what puts /nic/update under the DNS type allow-list instead of outside it.
     * Work with NO identity reads as tenant-originated too, with a null {@link #acting()}, so
     * every gate and write invariant refuses it: only a DECLARED system identity
     * ({@link ExecutionIdentity#runAsSystem}, which boot, tasks and schedules carry) passes
     * unjudged. This replaced the 2026-08-10 reading of "no conduit" as system work.
     */
    public static boolean isTenantOriginated() {
        if (GeneratedDnsRecords.inSystemScope() || AUTHORIZED_OPERATION.isActive()) {
            return false;
        }
        return !actsAsOperator();
    }

    /**
     * Whether the work in flight acts as the operator: declared system work, or a caller holding the operator
     * panel. Work with no identity never does, and an anonymous caller never does.
     */
    public static boolean actsAsOperator() {
        return systemOrCaller(HohenheimAccess::isAdmin);
    }

    /** @return whether the work in flight is declared system work or a caller {@code admits} passes; none never is */
    public static boolean systemOrCaller(@NonNull Predicate<AccessContext> admits) {
        ExecutionIdentity identity = ExecutionIdentity.current();
        if (identity == null) {
            return false;
        }
        return switch (identity.kind()) {
            case SYSTEM -> true;
            case CALLER -> admits.test(Objects.requireNonNull(identity.callerContext()));
        };
    }

    /** The scope of {@link #inAuthorizedOperation} on this thread. */
    private static final ThreadScope AUTHORIZED_OPERATION = new ThreadScope();

    /**
     * Run the CONTINUATION of an operation whose authority was already decided at its
     * entry, so its internal steps are not re-asked as if the tenant had requested them
     * separately. A backup stops and redeploys the workload as part of capturing it: the
     * caller was checked for {@code backups} once, and making the internal stop demand
     * {@code manage} as well would mean a backups-only holder could back up a stopped
     * instance and not a running one -- an operation that does less than it claims.
     *
     * AIDEV-NOTE: this is a BYPASS primitive and the ONLY legitimate use is a nested step
     * of an operation that already ran its own capability gate on the SAME record, or a
     * consequence that gate mandates on a dependent record (DnsClaimReleases' credentials,
     * InstanceExposure's stranded sites). It is deliberately a depth counter and
     * deliberately restores in a finally: an unbalanced scope would leave the whole thread
     * authorized. Never wrap a request handler in it.
     */
    public static void inAuthorizedOperation(@NonNull Runnable body) {
        AUTHORIZED_OPERATION.run(body);
    }

    /** Install the tenant-write invariants; idempotent, called at the MODULES boot stage. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        SiteDomainModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                checkDomainWrite(row);
            }
        });
        DnsRecordModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                checkRecordWrite(row);
            }
        });
        DnsRecordModel.SCHEMA.addAfterSaveHook(context -> {
            Row row = context.getRow();
            AccessContext ctx = acting();
            if (row != null && context.isCreate() && isTenantOriginated() && ctx != null && ctx.actsAsPerson()) {
                SubdomainAuthority.remember(ctx, row);
            }
        });
        // A domain row answers to its SITE on removal exactly as on a write: the resource's
        // AccessFunction scoping which rows a tenant SEES is not a gate on a criteria delete
        // that reaches the datasource past it (the class docblock's premise).
        SiteDomainModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            context.eachDoomedRow(doomed -> requireManagedSite(doomed.get(SiteDomainModel.SITE_ID)));
        });
        SiteModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null) {
                return;
            }
            if (isTenantOriginated()) {
                checkSiteWrite(row);
            } else {
                // The baseline is a SHAPE rule over the written settings only, so an upstream an
                // older release accepted never makes the site undeletable.
                checkProxyUpstream(row);
            }
        });
        InstanceModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                checkInstanceWrite(row);
            }
        });
        InstanceVariableModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                requireVariableConfig(row.afterWrite(InstanceVariableModel.INSTANCE_ID,
                    StoredRows.of(Models.get(InstanceVariableModel.class), row)));
            }
        });
        InstanceVariableModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            context.eachDoomedRow(doomed -> requireVariableConfig(doomed.get(InstanceVariableModel.INSTANCE_ID)));
        });
        DatabaseModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                checkDatabaseWrite(row);
            }
        });
        DatabaseModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            context.eachDoomedRow(doomed -> {
                Object id = doomed.get(DatabaseModel.ID);
                if (id == null) {
                    throw HohenheimViolations.databaseNotPermitted();
                }
                HohenheimAccess.requireDatabaseCapability(
                    (Integer) id, HohenheimCapabilities.DESTROY);
            });
        });
        InstanceDatabaseModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null || !isTenantOriginated()) {
                return;
            }
            Row stored = StoredRows.of(Models.get(InstanceDatabaseModel.class), row);
            requireInstanceLinkAuthority(
                row.afterWrite(InstanceDatabaseModel.INSTANCE_ID, stored),
                row.afterWrite(InstanceDatabaseModel.DATABASE_ID, stored));
            if (stored != null) {
                // Moving a link off a side needs authority over the side being LEFT too,
                // or "re-point my link at your database" launders into a detach.
                requireInstanceLinkAuthority(stored.get(InstanceDatabaseModel.INSTANCE_ID),
                    stored.get(InstanceDatabaseModel.DATABASE_ID));
            }
        });
        InstanceDatabaseModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            context.eachDoomedRow(doomed -> requireInstanceLinkAuthority(
                doomed.get(InstanceDatabaseModel.INSTANCE_ID), doomed.get(InstanceDatabaseModel.DATABASE_ID)));
        });
        DnsRecordModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            AccessContext ctx = acting();
            HostnameAuthority.Snapshot snapshot = HostnameAuthority.Snapshot.load();
            context.eachDoomedRow(doomed -> {
                refuseForeignRecordType(doomed.get(DnsRecordModel.TYPE));
                // Removing a row is authority over the row, so it asks the SAME question a
                // write does -- minus the claim half, since a delete claims no new name. An
                // anonymous caller holds none of it: /nic/update updates, it never deletes.
                boolean authorized = ctx != null && ctx.actsAsPerson()
                    && (ctx.hasCapability(DnsRecordModel.MODEL_ID, doomed.get(DnsRecordModel.ID),
                            HohenheimCapabilities.EDIT)
                        || SubdomainAuthority.made(snapshot, ctx, doomed, fqdnOf(doomed, doomed))
                        || HostnameAuthority.canManageOwnerName(snapshot, ctx, fqdnOf(doomed, doomed)));
                if (!authorized) {
                    throw Violations.ofField(DnsRecordModel.NAME.getName(), doomed.get(DnsRecordModel.NAME),
                        HohenheimMicrocopy.VIOLATIONS.of("tenant_record_not_authorized"));
                }
            });
        });
        // The dyndns CREDENTIAL is grant-gated on EVERY lane, hostname authority included:
        // the minted token is a bearer credential that survives grant revocation and
        // hostname release (DYNDNS is declared non-delegable for exactly that reason), so
        // a tenant that merely serves the name may never arm one. A dyndns grant is
        // authority over the credential and NOTHING else -- the record itself stays under
        // the ordinary record rules above.
        DnsDyndnsCredentialModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                checkCredentialWrite(row.get(DnsDyndnsCredentialModel.RECORD_ID));
            }
        });
        DnsDyndnsCredentialModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            // AIDEV-NOTE: DnsClaimReleases deletes credentials inside
            // inAuthorizedOperation (the release is a mandated consequence of a
            // domain delete that already passed its own gate), which makes the
            // write non-tenant-originated and never reaches here.
            context.eachDoomedRow(doomed -> checkCredentialWrite(doomed.get(DnsDyndnsCredentialModel.RECORD_ID)));
        });
        AccessListModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                checkAccessListWrite(row);
            }
        });
        AccessListModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            context.eachDoomedRow(doomed -> requireAccessListAuthority(doomed.get(AccessListModel.ID)));
        });
        AccessRuleModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                checkAccessRuleWrite(row);
            }
        });
        AccessRuleModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            context.eachDoomedRow(doomed -> requireAccessListAuthority(doomed.get(AccessRuleModel.ACCESS_LIST_ID)));
        });
        ProtectedPathModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                checkProtectedPathWrite(row);
            }
        });
        ProtectedPathModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            context.eachDoomedRow(doomed -> requireManagedSite(doomed.get(ProtectedPathModel.SITE_ID)));
        });
        // A site redirect answers to its SITE alone: managing the site is what lets a tenant redirect a path of it.
        SiteRedirectModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                requireManagedSites(row, StoredRows.of(Models.get(SiteRedirectModel.class), row),
                    SiteRedirectModel.SITE_ID);
            }
        });
        SiteRedirectModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            context.eachDoomedRow(doomed -> requireManagedSite(doomed.get(SiteRedirectModel.SITE_ID)));
        });
        GitProviderModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && isTenantOriginated()) {
                checkGitProviderWrite(row);
            }
        });
        GitProviderModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!isTenantOriginated()) {
                return;
            }
            context.eachDoomedRow(doomed -> requireGitProviderAuthority(doomed.get(GitProviderModel.ID)));
        });
    }

    // --- Git providers -------------------------------------------------------------------

    /**
     * A tenant may CREATE a provider (the /manage resource grants it {@code manage} right
     * after) and may edit only one it holds {@code manage} on. SHARED stays frozen exactly
     * like {@code AccessListModel.SHARED}: publishing a credential installation-wide is the
     * operator's declaration.
     *
     * AIDEV-NOTE: this is THE gate; the twin's form-only writer, its create-only
     * GitProviderParts.refuseSharedChange and the managed-rows scope are the surface's
     * own early answers, and none of them stops a revision
     * restore, a peer write or a direct model save. A shared provider a tenant may USE
     * (the picker scope) is still not one it may edit: use is not manage.
     *
     * @throws Violations {@code tenant_git_provider_not_managed} or {@code tenant_field_frozen}
     */
    private static void checkGitProviderWrite(@NonNull Row row) {
        Row stored = StoredRows.of(Models.get(GitProviderModel.class), row);
        if (stored != null) {
            requireGitProviderAuthority(stored.get(GitProviderModel.ID));
        }
        Object baseline = stored != null ? stored.get(GitProviderModel.SHARED)
            : GitProviderModel.SHARED.getDefaultValue();
        if (row.has(GitProviderModel.SHARED.getName())
                && Boolean.TRUE.equals(row.get(GitProviderModel.SHARED)) != Boolean.TRUE.equals(baseline)) {
            throw Violations.ofField(GitProviderModel.SHARED.getName(),
                row.get(GitProviderModel.SHARED), HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
        }
    }

    /** @throws Violations when the acting tenant holds no {@code manage} on the provider */
    private static void requireGitProviderAuthority(@Nullable Object providerId) {
        AccessContext ctx = acting();
        boolean authorized = ctx != null && ctx.actsAsPerson() && providerId != null
            && ctx.hasCapability(GitProviderModel.MODEL_ID, providerId, HohenheimCapabilities.MANAGE);
        if (!authorized) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("tenant_git_provider_not_managed"));
        }
    }

    // --- Access lists and their rule trees ---------------------------------------------

    /**
     * A tenant may CREATE a list (the /manage resource grants it {@code manage} right
     * after), and may edit only a list the walk confirms {@code manage} on. SHARED stays
     * frozen: publishing a policy installation-wide is the operator's declaration, exactly
     * like {@code GitProviderModel.SHARED}.
     *
     * @throws Violations anchored on the offending field
     */
    private static void checkAccessListWrite(@NonNull Row row) {
        Row stored = StoredRows.of(Models.get(AccessListModel.class), row);
        if (stored != null) {
            requireAccessListAuthority(stored.get(AccessListModel.ID));
        }
        Object baseline = stored != null ? stored.get(AccessListModel.SHARED)
            : AccessListModel.SHARED.getDefaultValue();
        if (row.has(AccessListModel.SHARED.getName())
                && !Objects.equals(row.get(AccessListModel.SHARED), baseline)) {
            throw Violations.ofField(AccessListModel.SHARED.getName(),
                row.get(AccessListModel.SHARED),
                HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
        }
    }

    /**
     * A rule row answers to its parent LIST, like a domain row answers to its site: the
     * writer needs {@code manage} on the list the rule ends up in, and on the list it
     * leaves when a write re-homes it.
     *
     * @throws Violations anchored on the list field
     */
    private static void checkAccessRuleWrite(@NonNull Row row) {
        Row stored = StoredRows.of(Models.get(AccessRuleModel.class), row);
        requireAccessListAuthority(row.afterWrite(AccessRuleModel.ACCESS_LIST_ID, stored));
        if (stored != null && row.has(AccessRuleModel.ACCESS_LIST_ID.getName())
                && !Objects.equals(row.get(AccessRuleModel.ACCESS_LIST_ID),
                    stored.get(AccessRuleModel.ACCESS_LIST_ID))) {
            requireAccessListAuthority(stored.get(AccessRuleModel.ACCESS_LIST_ID));
        }
    }

    /**
     * A protected path answers to its SITE for authority and to its LIST for usability:
     * managing the site is what lets a tenant guard a folder of it, and the picked list
     * must be shared or one the tenant manages -- attaching a stranger's private policy
     * is refused even though it would leak nothing.
     *
     * @throws Violations anchored on the offending field
     */
    private static void checkProtectedPathWrite(@NonNull Row row) {
        Row stored = StoredRows.of(Models.get(ProtectedPathModel.class), row);
        requireManagedSites(row, stored, ProtectedPathModel.SITE_ID);
        AccessContext ctx = acting();
        Object listId = row.afterWrite(ProtectedPathModel.ACCESS_LIST_ID, stored);
        if (ctx == null || !HohenheimAccess.canUseAccessList(ctx, listId)) {
            throw Violations.ofField(ProtectedPathModel.ACCESS_LIST_ID.getName(), listId,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_access_list_not_usable"));
        }
    }

    /** @throws Violations unless the acting tenant manages the row's site, and the site it moves away from */
    private static void requireManagedSites(@NonNull Row row, @Nullable Row stored, @NonNull IntegerField siteField) {
        requireManagedSite(row.afterWrite(siteField, stored));
        if (stored != null && row.has(siteField.getName())
                && !Objects.equals(row.get(siteField), stored.get(siteField))) {
            requireManagedSite(stored.get(siteField));
        }
    }

    /** @throws Violations when the acting tenant holds no {@code manage} on the list */
    private static void requireAccessListAuthority(@Nullable Object listId) {
        AccessContext ctx = acting();
        boolean authorized = ctx != null && ctx.actsAsPerson() && listId != null
            && ctx.hasCapability(AccessListModel.MODEL_ID, listId, HohenheimCapabilities.MANAGE);
        if (!authorized) {
            throw Violations.ofField(AccessRuleModel.ACCESS_LIST_ID.getName(), listId,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_access_list_not_managed"));
        }
    }

    /** @throws Violations when the acting tenant holds no {@code manage} on the site */
    private static void requireManagedSite(@Nullable Object siteId) {
        AccessContext ctx = acting();
        if (!(siteId instanceof Integer id) || ctx == null
                || !HohenheimAccess.canManageSite(ctx, id)) {
            throw Violations.ofField(ProtectedPathModel.SITE_ID.getName(), siteId,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_site_not_managed"));
        }
    }

    // --- Site domains ----------------------------------------------------------------

    /**
     * Refuse a tenant domain write that reaches past the delegated field set.
     *
     * @throws Violations anchored on the offending field
     */
    private static void checkDomainWrite(@NonNull Row row) {
        Model model = Models.get(SiteDomainModel.class);
        Row stored = StoredRows.of(model, row);

        // The site the row will belong to must be one the tenant actually manages. The
        // resource's AccessFunction scopes what a tenant may READ; it says nothing about
        // the site_id a CREATE submits, and a MOVE to another site is the same question.
        Object siteIdValue = row.afterWrite(SiteDomainModel.SITE_ID, stored);
        AccessContext ctx = acting();
        if (!(siteIdValue instanceof Integer siteId) || ctx == null
                || !HohenheimAccess.canManageSite(ctx, siteId)) {
            throw Violations.ofField(SiteDomainModel.SITE_ID.getName(), siteIdValue,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_site_not_managed"));
        }

        // An unbounded hostname set is not a delegable claim: a tenant wildcard swallows
        // every name under it and a regex can spell anything at all.
        //
        // AIDEV-NOTE: this refusal is LOAD-BEARING for the released-claim quarantine's one
        // stated residue. HostnamePatterns.intersect decides regex-versus-concrete-hostname
        // exactly, but regex-versus-GLOB is undecidable there and answers false -- so a
        // released WILDCARD space can still be re-entered by a regex row. That residue is
        // acceptable only because BOTH sides then have to be operator-authored, which is
        // what this line guarantees. Widening the tenant match-type set reopens it.
        //
        // AIDEV-NOTE: judged on the EFFECTIVE tier, never on the match_type COLUMN. Testing
        // the column alone was a refusal that did less than it claimed: a tenant submitting
        // hostname=*.victim.test with match_type=exact passed it, the row stored exactly as
        // submitted, and SiteDispatcher then routed it in the WILDCARD tier (it reads the
        // hostname's shape) while HostnameAuthority.covers read it as the sole covering row
        // for every name under victim.test -- which requireRecordAuthority below turns into
        // permission to write DNS inside the victim's zone. Neither the conflict scan nor
        // the quarantine caught it, because a leading wildcard never matches the apex and so
        // does not intersect the apex the victim actually holds.
        Object matchType = row.afterWrite(SiteDomainModel.MATCH_TYPE, stored);
        Object hostnameValue = row.afterWrite(SiteDomainModel.HOSTNAME, stored);
        String tier = SiteDomainModel.effectiveMatchType(
            hostnameValue != null ? String.valueOf(hostnameValue) : null,
            matchType != null ? String.valueOf(matchType) : null);
        if (!SiteDomainModel.MATCH_EXACT.equals(tier)) {
            throw Violations.ofField(SiteDomainModel.MATCH_TYPE.getName(), matchType,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_match_type_exact"));
        }

        // A listener restriction makes the row DISJOINT from every other row's listener set,
        // and refuseRouteConflicts exempts disjoint sets by design -- so a tenant listener
        // walks straight past the hostname-overlap refusal.
        if (isPresent(row.afterWrite(SiteDomainModel.LISTEN_ON, stored))) {
            throw Violations.ofField(SiteDomainModel.LISTEN_ON.getName(),
                row.afterWrite(SiteDomainModel.LISTEN_ON, stored),
                HohenheimMicrocopy.VIOLATIONS.of("tenant_listen_on_frozen"));
        }

        // The SAME exemption applies to a differing path, one dimension over: two rows with
        // different paths are treated as distinct routes and never compared for hostname
        // overlap, so a tenant path carve-out on another tenant's live hostname would be
        // accepted. Freezing PATH empty for tenants is what keeps every tenant-vs-tenant
        // pair comparable. Admin-authored path carve-outs are unaffected (and are the
        // legitimate case the exemption exists for).
        if (isPresent(row.afterWrite(SiteDomainModel.PATH, stored))) {
            throw Violations.ofField(SiteDomainModel.PATH.getName(),
                row.afterWrite(SiteDomainModel.PATH, stored),
                HohenheimMicrocopy.VIOLATIONS.of("tenant_path_frozen"));
        }

        // Everything outside the delegated set keeps its stored value (its default on a
        // create). certificate_id lands here: pinning a certificate row is authority over a
        // name the tenant may not hold, and the picker failing closed is incidental, not a
        // gate.
        refuseFrozenColumns(model, row, stored, DOMAIN_TENANT_WRITABLE, DOMAIN_DERIVED);

        // A NEW claim -- a create, a changed hostname, or a row moved onto another site --
        // must not land at or under a name another owner holds (HostnameAuthority.mayClaim
        // carries the decision and why). Judged LAST, after the tier and column refusals, so
        // those keep their specific messages; and on NEW claims only, so every stored claim
        // (and every re-save of one: HSTS, force_ssl) keeps working exactly as before.
        String claimed = SiteDomainModel.canonicalHostname(
            hostnameValue != null ? String.valueOf(hostnameValue) : null, SiteDomainModel.MATCH_EXACT);
        boolean newClaim = stored == null
            || !Objects.equals(claimed, SiteDomainModel.canonicalHostname(
                stored.get(SiteDomainModel.HOSTNAME), SiteDomainModel.MATCH_EXACT))
            || !Objects.equals(siteId, stored.get(SiteDomainModel.SITE_ID));
        // A blank hostname claims nothing; the model's own validation refuses it by name.
        if (newClaim && claimed != null && !claimed.isEmpty()
                && !HostnameAuthority.mayClaim(siteId, claimed)) {
            throw Violations.ofField(SiteDomainModel.HOSTNAME.getName(), hostnameValue,
                HohenheimMicrocopy.VIOLATIONS.of(HostnameAuthority.HOSTNAME_UNAVAILABLE));
        }
    }

    /**
     * THE frozen-column rule every allow-listed model here shares: each column outside
     * {@code writable} and {@code derived} keeps its stored value (its declared default on a
     * create).
     *
     * @throws Violations {@code tenant_field_frozen} on the first offending column
     */
    private static void refuseFrozenColumns(@NonNull Model model, @NonNull Row row,
                                            @Nullable Row stored, @NonNull Set<String> writable,
                                            @NonNull Set<String> derived) {
        for (Field<?, ?> field : model.getSchema().getFields().values()) {
            String name = field.getName();
            if (writable.contains(name) || derived.contains(name) || !row.has(name)) {
                continue;
            }
            Object baseline = stored != null ? stored.get(name) : field.getDefaultValue();
            if (!Objects.equals(row.get(name), baseline)) {
                throw Violations.ofField(name, row.get(name),
                    HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
            }
        }
    }

    // --- Sites -----------------------------------------------------------------------

    /**
     * The only columns a delegated tenant may author on a site: exactly what
     * the /manage site twin offers ({@code SiteParts.manage()}: its form, its bindings, its update and the
     * enable toggle), plus the settings its manager changes ({@link SiteManagerSettings}), judged per key by
     * {@link #checkSiteWrite}. The upstream kind, every other setting (every dial target: forward_host,
     * socket, root_path, storage, ...), instance_id, slug, the access list, the auth provider, the
     * status and the quota bucket are all operator decisions -- authoring one is authoring
     * where the site's traffic goes or what it may reach.
     *
     * AIDEV-NOTE: until 2026-09-23 sites had NO allow-list here, unlike domains, instances
     * and databases, and relied on the /manage resource's fieldBindings and
     * restorableFieldsOutsideForm -- exactly the resource-layer gate this class says can
     * never be one (a revision restore or a direct model.save carries whatever it likes).
     */
    private static final Set<String> SITE_TENANT_WRITABLE = Set.of(
        SiteModel.NAME.getName(),
        SiteModel.ENABLED.getName(),
        SiteModel.DESCRIPTION.getName());

    /**
     * Columns the write pipeline DERIVES. {@code quota_bucket} is deliberately NOT one: it is
     * stamped by SiteQuota's beforeWRITE hook, after this beforeValidate judgement, so a
     * tenant row carrying anything but the stored value is forging the bucket its
     * reservation will be released against.
     */
    private static final Set<String> SITE_DERIVED = Set.of(
        SiteModel.ID.getName(),
        SiteModel.CREATED_AT.getName(),
        SiteModel.UPDATED_AT.getName());

    /**
     * Refuse a tenant site write that aims the upstream somewhere a tenant may not dial or
     * that reaches past the delegated column set.
     *
     * AIDEV-NOTE: the upstream judgement runs FIRST and only when the upstream MOVES (the kind,
     * or a setting the manager does not change, differs from the stored row): an operator may have
     * pointed a tenant's site at a LAN backend on purpose, and a tenant renaming that site or
     * changing what it shares is not re-aiming it. With those settings frozen the per-key rule
     * would refuse the same write anyway; the upstream judgement is the defence that survives a
     * later widening of the manager's settings, and it gives the precise refusal while both apply.
     *
     * AIDEV-NOTE: every UPDATE needs {@code manage} on the stored site, whatever column it changes: the operation
     * authorizers (SiteOperationHandlers.reachesSite) ask it of every request lane, and this is the home that also
     * holds for a direct save. A consequence another operation's gate already decided (an instance destroy disabling
     * the sites in front of it, InstanceExposure) runs inside {@link #inAuthorizedOperation}. The settings column
     * joins the writable set only for an update that keeps the kind, and only when every key it changes is a setting
     * the kind declares its manager changes ({@link SiteManagerSettings#firstHostKeyChanged}): a key no schema
     * declares, and a kind this build does not know, stay frozen (fail closed). A create or a re-kinding keeps the
     * whole map frozen.
     *
     * AIDEV-NOTE: {@code trusted_upstream} is deliberately NOT consulted here. It vouches
     * for the OPERATOR's upstream (TenantUpstreams.publicOnly reads it at dial time), never
     * for one a tenant authors, so a tenant move is judged at the tenant tier whatever the
     * flag says; and the flag itself is outside {@link #SITE_TENANT_WRITABLE}, so a tenant
     * setting it is refused as a frozen column.
     *
     * @throws Violations {@code tenant_proxy_upstream_private}, {@code tenant_site_not_managed} or
     *         {@code tenant_field_frozen}
     */
    private static void checkSiteWrite(@NonNull Row row) {
        Model model = Models.get(SiteModel.class);
        // Trashed included: a write to a trashed site is an UPDATE of it (deleted_at is a
        // frozen column), never a create that skips the frozen-column rule.
        Row stored = StoredRows.of(model, row);

        Object kind = row.afterWrite(SiteModel.UPSTREAM_KIND, stored);
        Object settings = row.afterWrite(SiteModel.SETTINGS, stored);
        boolean kindKept = stored != null && Objects.equals(kind, stored.get(SiteModel.UPSTREAM_KIND));
        Map<String, Object> storedSettings = stored == null ? Map.of() : RawValues.map(stored.get(SiteModel.SETTINGS));
        Map<String, Object> writtenSettings = RawValues.map(settings);
        String hostKey = SiteManagerSettings.firstHostKeyChanged(kind, storedSettings, writtenSettings);
        boolean upstreamMoves = !kindKept || hostKey != null;
        if (upstreamMoves && settings instanceof Map<?, ?> map) {
            refuseTenantUpstream(String.valueOf(kind), map);
        }

        if (stored != null) {
            requireManagedSite(stored.get(SiteModel.ID));
        }
        Set<String> writable = SITE_TENANT_WRITABLE;
        if (kindKept && !Objects.equals(storedSettings, writtenSettings)) {
            if (hostKey != null) {
                throw Violations.ofField(settingsKey(hostKey), writtenSettings.get(hostKey),
                    HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
            }
            // "Files kept in" is the manager's to change, but only to a storage the manager may use (SitePicks, the
            // picker's own offer), so a direct write never reaches another tenant's storage or an operator's mount.
            String storage = StaticUpstreamKind.STORAGE.getName();
            if (!Objects.equals(storedSettings.get(storage), writtenSettings.get(storage))) {
                String named = RawValues.trimmed(writtenSettings.get(storage));
                if (!named.isEmpty() && !SitePicks.mayUse(named, acting())) {
                    throw Violations.ofField(settingsKey(storage), named,
                        HohenheimMicrocopy.VIOLATIONS.of("site_storage_not_usable").withArg("storage", named));
                }
            }
            writable = new LinkedHashSet<>(SITE_TENANT_WRITABLE);
            writable.add(SiteModel.SETTINGS.getName());
        }
        refuseFrozenColumns(model, row, stored, writable, SITE_DERIVED);
    }

    // --- Proxy upstream (SSRF) -------------------------------------------------------

    /**
     * Every writer's baseline: the upstream must be an http(s) host with no embedded
     * credentials. It deliberately does NOT block loopback/private -- proxying to a LAN
     * box or a loopback backend is THE reverse-proxy use case an operator ships.
     */
    private static final UrlPolicy PROXY_UPSTREAM_BASE = UrlPolicy.builder()
        .schemes("http", "https").build();

    /**
     * The delegated-tenant tier: zenit's public-internet outbound guard, which refuses every
     * non-{@link AddressScope#PUBLIC} literal (loopback, RFC 1918, link-local and so the
     * cloud-metadata {@code 169.254.169.254}, CGNAT, ULA, the unspecified address, ...) AND a
     * DNS name resolving to any such address. An operator pointing a site at a LAN address
     * stays legitimate (the DNS/self-hosted-GitLab stance) and never reaches this guard.
     *
     * AIDEV-NOTE: a write-time verdict only. The name can be re-pointed after the write
     * (DNS rebinding), so the proxy's DIAL must judge the address it actually connects to as
     * well; that half lives with the forwarder, not here.
     */
    private static volatile OutboundUrlGuard tenantUpstreamGuard = OutboundUrlGuard.PUBLIC_INTERNET;

    /**
     * For tests: judge tenant upstream hostnames through {@code resolver} instead of the
     * system resolver, so a name resolving to a private address can be proven refused
     * without depending on the test host's DNS.
     *
     * @param resolver the resolver, or null to restore the system one
     */
    public static void resolveTenantUpstreamsWith(OutboundUrlGuard.@Nullable HostResolver resolver) {
        tenantUpstreamGuard = resolver == null
            ? OutboundUrlGuard.PUBLIC_INTERNET : OutboundUrlGuard.resolvingWith(resolver);
    }

    /**
     * Refuse an operator-tier proxy site whose {@code forward_host} is not a plain http(s)
     * host without credentials.
     *
     * AIDEV-NOTE: lives on the model write pipeline, not on a form or handler, for the reason
     * the class docblock states -- the revision-restore endpoint, the peer API and any direct
     * {@code model.save} reach the datasource past every form. The tenant tier is
     * {@link #refuseTenantUpstream}.
     *
     * @throws Violations {@code proxy_upstream_invalid}
     */
    private static void checkProxyUpstream(@NonNull Row row) {
        if (!row.has(SiteModel.SETTINGS.getName())) {
            return;
        }
        // Judged only when the write moves the settings, never because the row carries them (a narrow save hands
        // its hooks the whole stored record): an upstream an older release accepted keeps the site editable.
        Row stored = StoredRows.of(Models.get(SiteModel.class), row);
        if (!row.isWritten(SiteModel.SETTINGS) && !row.changes(SiteModel.SETTINGS, stored)) {
            return;
        }
        Object siteType = row.afterWrite(SiteModel.UPSTREAM_KIND, stored);
        if (!AddressUpstreamKind.ID.toString().equals(String.valueOf(siteType))) {
            return;
        }
        Object settingsValue = row.get(SiteModel.SETTINGS);
        if (!(settingsValue instanceof Map<?, ?> settings)) {
            return;
        }
        String host = trimmed(settings.get(AddressUpstreamKind.FORWARD_HOST.getName()));
        if (host.isEmpty()) {
            return;
        }
        if (PROXY_UPSTREAM_BASE.problemOf(schemeOf(settings) + "://" + host) != null) {
            throw Violations.ofField(settingsKey(AddressUpstreamKind.FORWARD_HOST.getName()),
                host, HohenheimMicrocopy.VIOLATIONS.of("proxy_upstream_invalid"));
        }
        // Each further backend is judged as the main host is: a plain host[:port], nothing else.
        String moreKey = AddressUpstreamKind.MORE_BACKENDS.getName();
        try {
            for (ProbeableUpstream.Target backend : AddressUpstreamKind.moreBackends(settings.get(moreKey),
                    schemeOf(settings))) {
                String authority = backend.host().contains(":") ? "[" + backend.host() + "]" : backend.host();
                if (PROXY_UPSTREAM_BASE.problemOf(schemeOf(settings) + "://" + authority) != null) {
                    throw Violations.ofField(settingsKey(moreKey), backend.host(),
                        HohenheimMicrocopy.VIOLATIONS.of("proxy_upstream_invalid"));
                }
            }
        } catch (IllegalArgumentException unreadable) {
            throw Violations.ofField(settingsKey(moreKey), unreadable.getMessage(),
                HohenheimMicrocopy.VIOLATIONS.of("proxy_upstream_invalid"));
        }
    }

    /**
     * Refuse a tenant-authored upstream that dials anything but a public address.
     *
     * AIDEV-NOTE: each dial target a kind's settings can spell is judged, not only
     * {@code forward_host}: the address kind's {@code socket} OVERRIDES the host entirely
     * (AddressUpstreamKind.createHandler takes socket mode first), so {@code
     * /var/run/docker.sock} walked past a host-only check; the TLS-passthrough kind dials
     * its own {@code forward_host} raw; and a static {@code root_path}/{@code fallback_file}
     * is a HOST filesystem path, which is operator authority outright. A kind this method
     * does not name dials nothing it can judge, and it stays closed anyway: every setting outside the manager's
     * ({@link SiteManagerSettings}) is frozen to a tenant by {@link #checkSiteWrite}.
     *
     * @throws Violations {@code tenant_proxy_upstream_private} or {@code tenant_field_frozen}
     */
    private static void refuseTenantUpstream(@NonNull String kind, @NonNull Map<?, ?> settings) {
        if (AddressUpstreamKind.ID.toString().equals(kind)) {
            for (String frozen : List.of(AddressUpstreamKind.SOCKET.getName(),
                    AddressUpstreamKind.MORE_BACKENDS.getName())) {
                String value = trimmed(settings.get(frozen));
                if (!value.isEmpty()) {
                    throw Violations.ofField(settingsKey(frozen), value,
                        HohenheimMicrocopy.VIOLATIONS.of("tenant_proxy_upstream_private"));
                }
            }
            refusePrivateHost(AddressUpstreamKind.FORWARD_HOST.getName(), schemeOf(settings),
                settings.get(AddressUpstreamKind.FORWARD_HOST.getName()),
                settings.get(AddressUpstreamKind.FORWARD_PORT.getName()));
        } else if (TlsPassthroughUpstreamKind.ID.toString().equals(kind)) {
            // The URL is only the guard's input shape; passthrough dials host:port raw.
            refusePrivateHost(TlsPassthroughUpstreamKind.FORWARD_HOST.getName(), "https",
                settings.get(TlsPassthroughUpstreamKind.FORWARD_HOST.getName()),
                settings.get(TlsPassthroughUpstreamKind.FORWARD_PORT.getName()));
        } else if (StaticUpstreamKind.ID.toString().equals(kind)) {
            for (String pathKey : List.of(StaticUpstreamKind.ROOT_PATH.getName(),
                    StaticUpstreamKind.FALLBACK_FILE.getName())) {
                String path = trimmed(settings.get(pathKey));
                if (!path.isEmpty()) {
                    throw Violations.ofField(settingsKey(pathKey), path,
                        HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
                }
            }
        }
    }

    /** @throws Violations {@code tenant_proxy_upstream_private} unless the host is public */
    private static void refusePrivateHost(@NonNull String key, @NonNull String scheme,
                                          @Nullable Object hostValue, @Nullable Object portValue) {
        String host = trimmed(hostValue);
        if (host.isEmpty()) {
            return;
        }
        String authority = portValue instanceof Integer port ? host + ":" + port : host;
        if (tenantUpstreamGuard.problemOf(scheme + "://" + authority) != null) {
            throw Violations.ofField(settingsKey(key), host,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_proxy_upstream_private"));
        }
    }

    /** The upstream scheme an address-kind settings map dials, defaulting like the handler. */
    private static @NonNull String schemeOf(@NonNull Map<?, ?> settings) {
        String scheme = trimmed(settings.get(AddressUpstreamKind.FORWARD_SCHEME.getName()));
        return scheme.isEmpty() ? "http" : scheme;
    }

    /** The violation field of one settings member. */
    private static @NonNull String settingsKey(@NonNull String member) {
        return SiteModel.SETTINGS.getName() + "." + member;
    }

    // --- Instances -------------------------------------------------------------------

    /**
     * The only columns a delegated tenant may author on an instance: exactly what
     * {@code InstanceParts.manage()}'s form offers. Kind, settings (image, command,
     * environment), the host pick and every lifecycle column are execution and placement
     * decisions -- authoring one is authoring what runs and where.
     */
    private static final Set<String> INSTANCE_TENANT_WRITABLE = Set.of(
        InstanceModel.NAME.getName(),
        InstanceModel.DESCRIPTION.getName(),
        InstanceModel.CRASH_POLICY.getName());

    /**
     * Columns the write pipeline DERIVES, plus the one column that has its OWN
     * capability-aware gate.
     *
     * AIDEV-NOTE: {@code settings} is not frozen as a COLUMN here. It carries the
     * image facts, and {@link be.elevenways.hohenheim.server.instance.InstanceImagePolicy}
     * is the purpose-built gate over exactly those -- including the sanctioned
     * {@code image_any} override on the record. Freezing the column outright made
     * that shipped capability unreachable and replaced a precise refusal
     * ({@code image_requires_capability}) with a blunt one, which is a gate doing
     * LESS than the one it shadowed. A tenant reaching this column at all still had
     * to pass the {@code config} check above.
     *
     * AIDEV-NOTE: what the column-level exemption used to mean, wrongly, was that the
     * OTHER settings members had no gate at all -- the image policy judges image, tag and
     * image_origin and nothing else, so a direct tenant POST could move
     * {@code settings.privileged}, which SystemContainerKind lowers straight onto an Incus
     * {@code security.privileged} container (threat-model boundary 1). The CMS form not
     * offering the field is a UX affordance, never a gate, which is this whole class's
     * premise. {@link #checkInstanceSettingsWrite} is therefore the per-KEY twin of the
     * frozen-column rule: everything outside
     * {@code InstanceImagePolicy.JUDGED_SETTINGS_KEYS} is frozen exactly like a frozen
     * column, and the image keys stay the image policy's business alone.
     */
    private static final Set<String> INSTANCE_DERIVED = Set.of(
        InstanceModel.ID.getName(),
        InstanceModel.CREATED_AT.getName(),
        InstanceModel.UPDATED_AT.getName(),
        InstanceModel.SETTINGS.getName());

    /**
     * Refuse a tenant instance UPDATE that either lacks {@code config} on the record or
     * reaches past the delegated column set.
     *
     * AIDEV-NOTE: this lives on the write pipeline for the reason the class docblock
     * states -- a form that omits a field is a UX affordance, never a gate, and a direct
     * POST carries whatever it likes. It is the enforcing half of the gate rule
     * "a console+power delegate PROVABLY cannot change config".
     *
     * AIDEV-NOTE: CREATES are deliberately out of scope here: no record exists to hold a
     * capability on, and creation authority is the INSTANCES_CREATE permission plus the
     * transactional quota, InstanceImagePolicy and InstancePlacement. The restore path
     * (InstanceBackups) also creates rather than updates, which is why it needs no
     * exemption. Internal UPDATES that belong to an already-authorized operation stamp
     * status through the fenced, hook-free updateAll; the one that does not is destroy's
     * deleted_at save, which runs inside {@link #inAuthorizedOperation}.
     *
     * @throws Violations {@code instance_not_permitted} (the SAME uniform refusal
     *         requireOperationCapability raises, so the pair is never a capability
     *         oracle) or {@code tenant_field_frozen} on the offending column
     */
    private static void checkInstanceWrite(@NonNull Row row) {
        Model model = Models.get(InstanceModel.class);
        Object idValue = row.has(InstanceModel.ID.getName())
            ? row.get(InstanceModel.ID) : null;
        // Trashed included, for the reason checkSiteWrite gives.
        Row stored = StoredRows.byId(model, idValue);
        if (stored == null) {
            // A computer's owner link is Hohenheim's to write (Computers), never a tenant's on a create.
            if (row.has(InstanceModel.OWNER_APP_ID.getName()) && row.get(InstanceModel.OWNER_APP_ID) != null) {
                throw Violations.ofField(InstanceModel.OWNER_APP_ID.getName(), row.get(InstanceModel.OWNER_APP_ID),
                    HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
            }
            refuseOperatorGuestSettings(row, null);
            return;
        }

        AccessContext ctx = acting();
        if (ctx == null || !ctx.actsAsPerson()
                || !ctx.hasCapability(InstanceModel.MODEL_ID, idValue, HohenheimCapabilities.CONFIG)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_not_permitted"));
        }

        refuseFrozenColumns(model, row, stored, INSTANCE_TENANT_WRITABLE, INSTANCE_DERIVED);

        refuseOperatorGuestSettings(row, stored);
        checkInstanceSettingsWrite(row, stored);
    }

    /**
     * A tenant may not choose an operator-only network mode (a guest on the host's local network) nor a fixed MAC
     * address (one names a guest on that network) on a create, nor a process limit only an operator gives
     * ({@link #operatorProcessLimit}), nor grant an app sandboxes (ApplicationKind
     * OPERATOR_SETTINGS); an update cannot reach any of them since every settings member outside the image keys is
     * frozen to a tenant; and no tenant imports a machine from a file on a server nor changes which file an imported
     * one names, on a create or an update: naming a server's file is host power.
     *
     * @param stored the stored record of an update, null for a create
     * @throws Violations {@code vm_network_mode_operator} on {@code settings.network_mode},
     *         {@code mac_address_operator} on {@code settings.mac_address},
     *         {@code sandbox_allowance_operator} on each sandbox allowance field it names,
     *         {@code process_limit_operator} on {@code settings.process_limit} and
     *         {@code image_origin_imported_operator} on {@code settings.image_origin}, together
     */
    private static void refuseOperatorGuestSettings(@NonNull Row row, @Nullable Row stored) {
        if (!row.has(InstanceModel.SETTINGS.getName())) {
            return;
        }
        Map<String, Object> settings = RawValues.map(row.get(InstanceModel.SETTINGS.getName()));
        Violations refused = new Violations();
        if (stored == null) {
            GuestNetworkMode mode = GuestNetworkMode.of(settings);
            if (mode.operatorOnly()) {
                refused.addAll(Violations.ofField(InstanceModel.SETTINGS.getName() + "." + GuestNetworkMode.SETTING,
                    mode.token(), HohenheimMicrocopy.VIOLATIONS.of("vm_network_mode_operator")));
            }
            if (GuestMacAddress.operatorOnly(settings)) {
                refused.addAll(Violations.ofField(InstanceModel.SETTINGS.getName() + "." + GuestMacAddress.SETTING,
                    GuestMacAddress.declaredIn(settings), HohenheimMicrocopy.VIOLATIONS.of("mac_address_operator")));
            }
            if (GuestStoragePool.operatorOnly(settings)) {
                refused.addAll(Violations.ofField(InstanceModel.SETTINGS.getName() + "." + GuestStoragePool.SETTING,
                    GuestStoragePool.declaredIn(settings), HohenheimMicrocopy.VIOLATIONS.of("storage_pool_operator")));
            }
            for (Field<?, ?> granted : ApplicationKind.grantedOperatorSettings(settings)) {
                refused.addAll(Violations.ofField(InstanceModel.SETTINGS.getName() + "." + granted.getName(),
                    settings.get(granted.getName()), HohenheimMicrocopy.VIOLATIONS.of("sandbox_allowance_operator")));
            }
            if (operatorProcessLimit(row.get(InstanceModel.KIND), settings, row.get(InstanceModel.TEMPLATE_ID))) {
                refused.addAll(Violations.ofField(InstanceModel.SETTINGS.getName() + "."
                    + InstanceKindFields.PROCESS_LIMIT, settings.get(InstanceKindFields.PROCESS_LIMIT),
                    HohenheimMicrocopy.VIOLATIONS.of("process_limit_operator")
                        .withArg("most", ContainerHardening.pidsLimit())));
            }
        }
        if (namesFile(settings)) {
            Map<String, Object> before = stored == null ? Map.of() : RawValues.map(stored.get(InstanceModel.SETTINGS));
            boolean unchanged = namesFile(before)
                && Objects.equals(settings.get(InstanceKindFields.IMAGE), before.get(InstanceKindFields.IMAGE));
            if (!unchanged) {
                refused.addAll(Violations.ofField(InstanceModel.SETTINGS.getName() + "." + ImageOrigin.SETTING,
                    settings.get(ImageOrigin.SETTING),
                    HohenheimMicrocopy.VIOLATIONS.of("image_origin_imported_operator")));
            }
        }
        if (!refused.isEmpty()) {
            throw refused;
        }
    }

    /**
     * Whether only an operator gives a new app these settings' process limit: one above the server's default for a
     * container ({@link ContainerHardening#pidsLimit()}) that is not its approved template's own.
     *
     * AIDEV-NOTE: the cap is a security one and nothing else bounds it, where the memory a tenant names is bounded by
     * its owner's quota and the shared memory by that memory. An update cannot reach it (checkInstanceSettingsWrite). A
     * template is an operator's word for every app made of it. A system container has no default to go above: a limit
     * there only ever lowers what it may hold.
     *
     * @param templateId the template the new app is made from, null for none
     */
    public static boolean operatorProcessLimit(@Nullable String kind, @NonNull Map<String, ?> settings,
                                               @Nullable Integer templateId) {
        Integer processes = RawValues.parsedInt(settings.get(InstanceKindFields.PROCESS_LIMIT));
        if (processes == null || processes <= ContainerHardening.pidsLimit()
                || SystemContainerKind.ID.toString().equals(kind)) {
            return false;
        }
        Row template = templateId == null ? null : Models.get(InstanceTemplateModel.class).findById(templateId);
        return template == null || template.get(InstanceTemplateModel.APPROVED_AT) == null
            || !processes.equals(RawValues.parsedInt(RawValues.map(template.get(InstanceTemplateModel.SETTINGS))
                .get(InstanceKindFields.PROCESS_LIMIT)));
    }

    /**
     * Whether the settings declare an origin that names a file on a server.
     *
     * AIDEV-NOTE: an unknown origin key names no file here and is refused in words by the image policy and the
     * settings freeze after this gate; {@link ImageOrigin#of} would throw on it instead.
     */
    private static boolean namesFile(@NonNull Map<String, ?> settings) {
        Object key = settings.get(ImageOrigin.SETTING);
        for (ImageOrigin origin : ImageOrigin.values()) {
            if (origin.namesFile() && origin.key().equals(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The per-KEY half of the frozen-column rule over {@code settings}: a tenant may move
     * only the members {@code InstanceImagePolicy} judges, and every other member is as
     * frozen as a frozen column.
     *
     * AIDEV-NOTE: the settings SCHEMA is per-KIND (SystemContainerKind declares
     * {@code privileged}, the Docker kinds do not), so this walks the keys actually
     * present on either side rather than a model schema -- a kind-specific escape hatch
     * must not become writable just because InstanceModel's own schema cannot name it.
     * Comparison is by value, so a form echoing an unchanged member back is not a change,
     * exactly like the column loop above.
     *
     * @throws Violations {@code tenant_field_frozen} on {@code settings.<key>}
     */
    private static void checkInstanceSettingsWrite(@NonNull Row row, @NonNull Row stored) {
        String column = InstanceModel.SETTINGS.getName();
        if (!row.has(column)) {
            return;
        }
        Map<?, ?> staged = row.get(column) instanceof Map<?, ?> map ? map : Map.of();
        Map<?, ?> current = stored.get(column) instanceof Map<?, ?> map ? map : Map.of();

        Set<Object> keys = new LinkedHashSet<>();
        keys.addAll(staged.keySet());
        keys.addAll(current.keySet());

        for (Object key : keys) {
            String name = String.valueOf(key);
            if (InstanceImagePolicy.JUDGED_SETTINGS_KEYS.contains(name)) {
                continue;
            }
            if (!Objects.equals(staged.get(key), current.get(key))) {
                throw Violations.ofField(column + "." + name, staged.get(key),
                    HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
            }
        }
    }

    // --- Managed databases -------------------------------------------------------------

    /**
     * The only columns a delegated tenant may author on a managed database: NONE. A
     * database record DESCRIBES a provisioned container, is immutable after create to a
     * tenant (the /manage twin, {@code DatabaseParts#manage}, offers no update; only the
     * operator resizes), and every column on it is either a
     * placement/execution decision or a credential the runtime must agree with.
     *
     * Why each of the load-bearing ones is frozen, so a future reader does not "helpfully"
     * open one:
     *
     * {@code server_id} is placement, and placement is operator authority
     * (InstancePlacement exists because a tenant naming a host is the thing it prevents).
     * {@code image} is the {@code image_any} threat one tier over -- DatabaseContainerKind
     * declares {@code tenantAuthored() == false} and therefore has no InstanceImagePolicy
     * equivalent to catch an attacker-chosen engine image. {@code memory_limit_mb} and
     * {@code cpu_limit} ARE the capacity booking (an engine states no reservation: its charge is
     * its cap), so writing one is writing your own host budget. {@code ephemeral} flips the data
     * directory to a tmpfs:
     * a silent total data loss on the next deploy. {@code db_user}/{@code db_password}/
     * {@code db_name} are mirrored into the RUNNING engine's secrets
     * (DatabaseInstances.writeEngineSecrets) -- rotation is a real operation
     * (DatabaseService.changePassword, the engine first), never a column write, because a raw write
     * desynchronizes the record from the engine and locks everyone out.
     */
    private static final Set<String> DATABASE_TENANT_WRITABLE = Set.of();

    /** Columns the write pipeline DERIVES; comparing them would refuse ordinary saves. */
    private static final Set<String> DATABASE_DERIVED = Set.of(
        DatabaseModel.ID.getName(),
        DatabaseModel.CREATED_AT.getName(),
        DatabaseModel.UPDATED_AT.getName());

    /** The scope of {@link #inDatabaseAllocation} on this thread. */
    private static final ThreadScope DATABASE_ALLOCATION = new ThreadScope();

    /**
     * Run the ONE funnel that may insert a managed-database row on a tenant's behalf
     * ({@code TenantDatabases.allocate}), which DERIVES every column of it: the stored
     * name, the credentials, the engine image, the placement and the limits.
     *
     * AIDEV-NOTE: a create is admitted by SCOPE rather than by a column whitelist, and
     * that is the stronger rule, not a shortcut. A whitelist would have to name the
     * columns the funnel itself writes, which are exactly the dangerous ones -- so it
     * would admit a direct POST carrying them. Outside this scope no tenant-originated
     * write reaches {@code managed_databases} at all, which also makes a column added
     * later frozen by DEFAULT, the property the domain whitelist exists for.
     */
    public static void inDatabaseAllocation(@NonNull Runnable body) {
        DATABASE_ALLOCATION.run(body);
    }

    /**
     * Refuse a tenant database write: a create outside the allocation funnel, or any
     * column change at all on a stored record.
     *
     * @throws Violations {@code tenant_database_not_allocatable} or
     *         {@code tenant_field_frozen} on the offending column
     */
    private static void checkDatabaseWrite(@NonNull Row row) {
        Model model = Models.get(DatabaseModel.class);
        Row stored = StoredRows.of(model, row);

        if (stored == null) {
            if (!DATABASE_ALLOCATION.isActive()) {
                throw Violations.ofForm(
                    HohenheimMicrocopy.VIOLATIONS.of("tenant_database_not_allocatable"));
            }
            return;
        }

        refuseFrozenColumns(model, row, stored, DATABASE_TENANT_WRITABLE, DATABASE_DERIVED);
    }

    /**
     * Attaching a database to an INSTANCE injects that database's CREDENTIALS into that
     * workload's environment, so it needs authority over BOTH records -- the same
     * two-sided rule {@code GameDomains.requireAuthority} applies, and for the same
     * reason: a one-sided check turns a link row into a way to read a credential you were
     * never granted (point your own instance at my database) or to hand your database to a
     * runtime you do not control (point my instance at your database).
     *
     * The instance side asks {@code config}, NOT {@code manage}, and that is the narrower
     * of the two rather than a weaker one. {@code CONFIG} is declared as "author what the
     * instance IS", {@code GameDomains.requireInstanceAuthority} already asks exactly it
     * for the other instance-side join, and {@code InstanceVariables} asks it for a
     * variable write with the argument that a variable write IS a config write -- an attach
     * is precisely a variable write, performed by proxy. {@code MANAGE} implies
     * {@code CONFIG}, so an owner passes either way; a config-only delegate now passes too,
     * deliberately.
     *
     * The database side asks {@code manage}, not {@code credentials}, even though the
     * attach hands out a credential. A {@code credentials} holder can already READ the
     * password (ManageDatabaseCredentialsPage) and type it anywhere; what they cannot do is
     * make the engine REACHABLE from another workload, which is exactly what the link
     * network the attach creates does. Widening exposure is a manage-level act, and
     * DatabaseModel has no {@code config} verb by deliberate declaration.
     *
     * PUBLIC because {@code InstanceAttachmentParts.requireLinkReachable} must ask the SAME question
     * BEFORE its reachability lookups: those lookups are unscoped, so run first they were
     * an existence/name/host oracle for a probing tenant (absent, wrong-host-with-name,
     * and not-yours each answered differently). One derivation, asked early for the
     * refusal order and again by the hook as the gate. Callers guard with
     * {@link #isTenantOriginated()} themselves, exactly like the hook does.
     *
     * @throws Violations {@code tenant_instance_not_managed} or the uniform database refusal
     */
    public static void requireInstanceLinkAuthority(@Nullable Object instanceIdValue,
                                                    @Nullable Object databaseIdValue) {
        AccessContext ctx = acting();
        if (!(instanceIdValue instanceof Integer instanceId) || ctx == null || !ctx.actsAsPerson()
                || !HohenheimAccess.hasInstanceCapability(ctx, instanceId,
                    HohenheimCapabilities.CONFIG)) {
            throw Violations.ofField(InstanceDatabaseModel.INSTANCE_ID.getName(), instanceIdValue,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_instance_not_managed"));
        }
        if (!(databaseIdValue instanceof Integer databaseId)
                || !HohenheimAccess.hasDatabaseCapability(ctx, databaseId,
                    HohenheimCapabilities.MANAGE)) {
            throw HohenheimViolations.databaseNotPermitted();
        }
    }

    // --- Instance variables ----------------------------------------------------------

    /**
     * Refuse a tenant write to an INSTANCE-owned variable value without {@code config}
     * on that instance.
     *
     * AIDEV-NOTE: this is the model-layer half of the same decision
     * InstanceVariables.requireVariableAuthority makes on the service. Both exist on
     * purpose: the service gate is the one that produces the refusal on the funnels, and
     * this one holds when a future surface writes the row directly -- which is precisely
     * how the /api/v1 variable lane came to be the copy that lost the check. A variable
     * substitutes into {@code command}/{@code cloud_init} at deploy, so authoring one is
     * authoring what runs, which is what {@link HohenheimCapabilities#CONFIG} means.
     *
     * AIDEV-NOTE: ENVIRONMENT-owned rows (a null instance owner) pass here. They belong to
     * a project, hold no instance capability to ask about, and are gated by
     * PaasApi.visibleEnvironment -- which is now ADMIN-ONLY, the same permission
     * EnvironmentParts.variables()'s panel demands, so both surfaces finally agree. Do not
     * "helpfully" refuse them -- that would break the shipped project env lane while
     * protecting nothing this hook can decide.
     *
     * @throws Violations {@code instance_not_permitted}, the SAME uniform refusal
     *         requireOperationCapability raises, so the pair is never a capability oracle
     */
    private static void requireVariableConfig(@Nullable Object instanceId) {
        if (instanceId == null) {
            return;
        }
        AccessContext ctx = acting();
        if (ctx == null || !ctx.actsAsPerson()
                || !ctx.hasCapability(InstanceModel.MODEL_ID, instanceId,
                    HohenheimCapabilities.CONFIG)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_not_permitted"));
        }
    }

    // --- DNS records -----------------------------------------------------------------

    /**
     * Refuse a tenant DNS write outside the type allow-list, or one that re-homes or
     * re-labels the row.
     *
     * @throws Violations anchored on the offending field
     */
    private static void checkRecordWrite(@NonNull Row row) {
        Model model = Models.get(DnsRecordModel.class);
        Row stored = StoredRows.of(model, row);

        requireRecordAuthority(row, stored);
        refuseForeignRecordType(row.afterWrite(DnsRecordModel.TYPE, stored));
        // A record being EDITED must have been allow-listed before the edit too, otherwise
        // "change the type of the NS row to A" launders it in.
        if (stored != null) {
            refuseForeignRecordType(stored.get(DnsRecordModel.TYPE));
        }
        String fqdn = fqdnOf(row, stored);
        if (refusesNameShape(row.afterWrite(DnsRecordModel.TYPE, stored), fqdn)) {
            throw Violations.ofField(DnsRecordModel.NAME.getName(), fqdn,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_tlsa_name"));
        }

        // Moving a row between zones is a takeover primitive: it carries a name a tenant may
        // hold into a zone they do not.
        if (stored != null && row.has(DnsRecordModel.ZONE_ID.getName())
                && !Objects.equals(row.get(DnsRecordModel.ZONE_ID),
                    stored.get(DnsRecordModel.ZONE_ID))) {
            throw Violations.ofField(DnsRecordModel.ZONE_ID.getName(),
                row.get(DnsRecordModel.ZONE_ID),
                HohenheimMicrocopy.VIOLATIONS.of("tenant_zone_frozen"));
        }

        // managed_by drives the zone-file import's replace scope (it replaces only rows where
        // it is NULL), so writing it is writing that import's blast radius.
        Object storedManagedBy = stored != null ? stored.get(DnsRecordModel.MANAGED_BY) : null;
        if (row.has(DnsRecordModel.MANAGED_BY.getName())
                && !Objects.equals(row.get(DnsRecordModel.MANAGED_BY), storedManagedBy)) {
            throw Violations.ofField(DnsRecordModel.MANAGED_BY.getName(),
                row.get(DnsRecordModel.MANAGED_BY),
                HohenheimMicrocopy.VIOLATIONS.of("tenant_managed_by_frozen"));
        }
    }

    /**
     * WHOSE name this is. The type allow-list says what a tenant may author; this says where.
     *
     * Two lanes, and they are a UNION of authorities rather than two policies that can
     * disagree: HOSTNAME authority (the row's FQDN is covered by a domain of a site the
     * caller manages -- the same {@link HostnameAuthority} predicate a certificate order
     * asks) and an explicit per-record GRANT ({@code edit}, or {@code dyndns} narrowed to the
     * dynamic columns). Renaming or creating additionally needs hostname authority over the
     * name being CLAIMED, or a grant would launder into a takeover of a name it never covered.
     *
     * @throws Violations naming the field that carries the claim
     */
    private static void requireRecordAuthority(@NonNull Row row, @Nullable Row stored) {
        AccessContext ctx = acting();
        if (ctx == null) {
            // Tenant-originated with no caller: work that declared no identity holds no authority.
            throw Violations.ofField(DnsRecordModel.NAME.getName(), row.get(DnsRecordModel.NAME),
                HohenheimMicrocopy.VIOLATIONS.of("tenant_record_not_authorized"));
        }

        // AIDEV-NOTE: the ANONYMOUS lane is /nic/update and nothing else. It is already
        // authorized -- by a bearer token resolved against the credential table's digest
        // before any write -- so it is not asked for a capability it structurally cannot
        // hold. It is bounded instead: a stored row holding a dyndns CREDENTIAL, and
        // VALUE the only column that may move. Without that bound the exemption would be
        // the bypass shape it looks like.
        if (!ctx.actsAsPerson()) {
            if (stored == null
                    || DynamicDnsService.credentialFor(stored.get(DnsRecordModel.ID)) == null) {
                throw Violations.ofField(DnsRecordModel.NAME.getName(), row.afterWrite(DnsRecordModel.NAME, stored),
                    HohenheimMicrocopy.VIOLATIONS.of("tenant_record_not_authorized"));
            }
            refuseChangesOutside(row, stored, Set.of(DnsRecordModel.VALUE.getName()));
            return;
        }

        Object recordId = stored != null ? stored.get(DnsRecordModel.ID) : null;
        boolean holdsEdit = recordId != null
            && ctx.hasCapability(DnsRecordModel.MODEL_ID, recordId, HohenheimCapabilities.EDIT);

        HostnameAuthority.Snapshot snapshot = HostnameAuthority.Snapshot.load();
        boolean ownsStoredName = stored != null
            && (HostnameAuthority.canManageOwnerName(snapshot, ctx, fqdnOf(stored, stored))
                || SubdomainAuthority.made(snapshot, ctx, stored, fqdnOf(stored, stored)));

        // A CREATE has no row to hold authority over, so it answers to the claim half
        // alone. (A dyndns grant is authority over the CREDENTIAL table only -- see
        // checkCredentialWrite -- never over any column of the record itself.)
        if (stored != null && !holdsEdit && !ownsStoredName) {
            throw Violations.ofField(DnsRecordModel.NAME.getName(), row.afterWrite(DnsRecordModel.NAME, stored),
                HohenheimMicrocopy.VIOLATIONS.of("tenant_record_not_authorized"));
        }

        String claimed = fqdnOf(row, stored);
        Object claimedIn = row.afterWrite(DnsRecordModel.ZONE_ID, stored);
        boolean claimsNewName = stored == null
            || !claimed.equals(fqdnOf(stored, stored));
        if (claimsNewName && !HostnameAuthority.canManageOwnerName(snapshot, ctx, claimed)
                && (claimedIn == null || !SubdomainAuthority.mayClaim(snapshot, ctx, claimed, claimedIn))) {
            throw Violations.ofField(DnsRecordModel.NAME.getName(), claimed,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_record_not_authorized"));
        }
    }

    /** @return the fully qualified name the write ends up with, or "" when its zone is gone */
    private static @NonNull String fqdnOf(@NonNull Row row, @Nullable Row stored) {
        Object zoneId = row.afterWrite(DnsRecordModel.ZONE_ID, stored);
        Object name = row.afterWrite(DnsRecordModel.NAME, stored);
        if (zoneId == null || name == null) {
            return "";
        }
        Row zone = Models.get(DnsZoneModel.class).findById(zoneId);
        String origin = zone != null ? zone.get(DnsZoneModel.ORIGIN) : null;
        return origin != null ? DnsNames.absolute(origin, String.valueOf(name)) : "";
    }

    /** Every column outside {@code writable} must keep its stored value (its default on a create). */
    private static void refuseChangesOutside(@NonNull Row row, @Nullable Row stored,
                                             @NonNull Set<String> writable) {
        Model model = Models.get(DnsRecordModel.class);
        for (Field<?, ?> field : model.getSchema().getFields().values()) {
            String name = field.getName();
            if (writable.contains(name) || RECORD_DERIVED.contains(name) || !row.has(name)) {
                continue;
            }
            Object baseline = stored != null ? stored.get(name) : field.getDefaultValue();
            if (!Objects.equals(row.get(name), baseline)) {
                throw Violations.ofField(name, row.get(name),
                    HohenheimMicrocopy.VIOLATIONS.of("tenant_record_not_authorized"));
            }
        }
    }

    /**
     * A tenant write to a dyndns credential row: only a holder of the DYNDNS grant on
     * the referenced record may arm, re-key or revoke it. Anonymous callers hold nothing
     * (/nic/update updates the ADDRESS, it never touches credentials).
     *
     * @throws Violations on any refusal
     */
    private static void checkCredentialWrite(@Nullable Object recordId) {
        AccessContext ctx = acting();
        boolean authorized = ctx != null && ctx.actsAsPerson() && recordId != null
            && ctx.hasCapability(DnsRecordModel.MODEL_ID, recordId, HohenheimCapabilities.DYNDNS);
        if (!authorized) {
            throw Violations.ofField(DnsDyndnsCredentialModel.RECORD_ID.getName(), recordId,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_record_not_authorized"));
        }
    }

    /**
     * The affordance twin of {@link #requireRecordAuthority} and the record delete hook:
     * whether Edit/Delete on this STORED record can ever succeed for this context. A
     * BOOLEAN for {@code updatableBy}/{@code deletableBy}, never a gate -- the hooks stay
     * the enforcement -- and it lives here so the offered affordance and the refusing
     * lane are one derivation. Mirrors the lanes exactly: an operator passes (the hooks
     * only run tenant-originated), a tenant needs a tenant-authorable TYPE plus either
     * the per-record {@code edit} grant or hostname authority over the stored FQDN.
     */
    public static boolean mayAuthorRecord(@NonNull AccessContext ctx, @NonNull Row stored) {
        if (HohenheimAccess.isAdmin(ctx)) {
            return true;
        }
        if (!ctx.actsAsPerson()) {
            return false;
        }
        String type = String.valueOf(stored.get(DnsRecordModel.TYPE));
        if (!RECORD_TYPES.contains(type) || refusesNameShape(type, fqdnOf(stored, stored))) {
            return false;
        }
        Object recordId = stored.get(DnsRecordModel.ID);
        if (recordId != null
                && ctx.hasCapability(DnsRecordModel.MODEL_ID, recordId, HohenheimCapabilities.EDIT)) {
            return true;
        }
        // memoized, not load(): this runs per LIST ROW through updatableBy/deletableBy,
        // and a fresh load is two full table scans. The write lanes stay fresh.
        HostnameAuthority.Snapshot snapshot = HostnameAuthority.Snapshot.memoized(ctx);
        String fqdn = fqdnOf(stored, stored);
        return HostnameAuthority.canManageOwnerName(snapshot, ctx, fqdn)
            || SubdomainAuthority.made(snapshot, ctx, stored, fqdn);
    }

    /**
     * Judge a record write's authority and type BEFORE a validation that reads the name's other rows, so a
     * tenant is told it may not write a name before it is told anything about what that name already holds.
     *
     * AIDEV-NOTE: the same {@link #checkRecordWrite} the save hook runs, over a candidate row carrying the
     * columns that decide it; the hook still runs on the save itself. Without it the duplicate and CNAME
     * checks of {@code DnsRecordEdits} answered first, and their refusals named records of another owner.
     *
     * @param stored the row being edited, null on a create
     * @throws Violations on any refusal; nothing when the write is not tenant-originated
     */
    public static void checkRecordCandidate(int zoneId, @NonNull String owner, @NonNull String type,
                                            @Nullable Row stored) {
        if (!isTenantOriginated()) {
            return;
        }
        Row candidate = Models.get(DnsRecordModel.class).createEmptyRow();
        if (stored != null) {
            candidate.set(DnsRecordModel.ID, stored.get(DnsRecordModel.ID));
        }
        candidate.set(DnsRecordModel.ZONE_ID, zoneId);
        candidate.set(DnsRecordModel.NAME, owner);
        candidate.set(DnsRecordModel.TYPE, type);
        checkRecordWrite(candidate);
    }

    /** Whether a tenant-authorable type is refused at this name: a TLSA record anywhere but a service-port name. */
    private static boolean refusesNameShape(@Nullable Object type, @NonNull String fqdn) {
        return DnsRecordModel.TYPE_TLSA.equals(type) && !DnsNames.isServicePortName(fqdn);
    }

    private static void refuseForeignRecordType(@Nullable Object type) {
        String text = type != null ? String.valueOf(type) : "";
        if (!RECORD_TYPES.contains(text)) {
            throw Violations.ofField(DnsRecordModel.TYPE.getName(), text,
                HohenheimMicrocopy.VIOLATIONS.of("tenant_record_type"));
        }
    }

    private static boolean isPresent(@Nullable Object value) {
        return value != null && !String.valueOf(value).isBlank();
    }
}
