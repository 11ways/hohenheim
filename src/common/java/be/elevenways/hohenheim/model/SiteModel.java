package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.ports.SinglePortStreamSettings;
import be.elevenways.hohenheim.upstream.UpstreamKindInfo;
import be.elevenways.hohenheim.upstream.UpstreamKinds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.RevisionableBehaviour;
import be.elevenways.zenit.common.orm.behaviour.SoftDeleteBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.ui.BadgeVariant;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

public class SiteModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("site");
    /** The site model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SiteModel> REF = ModelRef.of(SiteModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a site is named by in an assistant's tools: "S12"; its folder over SFTP from the start. */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "S").requiredAtBirth(site -> true));

    static {
        // An assistant calls a site an address (board FO137); tools and kinds named site before keep answering.
        AssistantNoun.declare(MODEL_ID, SiteModel.class, "address", "site");
    }

    /** {@link #STATUS} value for an active site. */
    public static final String STATUS_ACTIVE = "active";
    public static final String UPSTREAM_TLS_PASSTHROUGH = "hohenheim:tls_passthrough";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("name"))
        .help(HohenheimMicrocopy.HELP.of("site_name"))
        .build());
    public static final StringField SLUG = SCHEMA.addField(StringField.builder().name("slug")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("slug"))
        .build());

    // RegistryMemberField: values come from UpstreamKinds at runtime
    public static final EnumField UPSTREAM_KIND = SCHEMA.addField(
        RegistryMemberField.builder("upstream_kind")
            .registry(UpstreamKinds.REGISTRY)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("upstream_kind"))
            .help(HohenheimMicrocopy.HELP.of("upstream_kind"))
            .build());

    public static final BooleanField ENABLED = SCHEMA.addField(BooleanField.builder("enabled")
        .defaultValue(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("enabled"))
        .help(HohenheimMicrocopy.HELP.of("enabled"))
        .build());

    // Polymorphic settings: schema resolved dynamically from upstream_kind
    public static final SchemaField SETTINGS = SCHEMA.addField(
        SchemaField.builder("settings")
            .schemaFrom("upstream_kind")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("settings"))
            .build());

    /**
     * The operator's declaration that this site may reach the upstream configured in
     * {@link #SETTINGS} even when the site is tenant-owned and that upstream is loopback, LAN,
     * a unix socket or a host directory.
     *
     * AIDEV-NOTE: it vouches for the OPERATOR's value only. A tenant can neither set it nor
     * write the settings it vouches for (TenantWrites freezes every site column outside its
     * allow-list), and a tenant-authored upstream move is judged at the tenant tier whatever
     * this says. Read at dial time through TenantUpstreams.publicOnly; M011 set it on every
     * tenant-owned site stored before the tenant upstream gates existed.
     */
    public static final BooleanField TRUSTED_UPSTREAM = SCHEMA.addField(BooleanField.builder("trusted_upstream")
        .defaultValue(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("trusted_upstream"))
        .help(HohenheimMicrocopy.HELP.of("trusted_upstream"))
        .build());

    /**
     * Whether the upstream was last set by the system tier ({@code hohenheim.admin.system} or declared system work),
     * the one fact that lets an operator-owned site dial any address; never written by a form, only by
     * OperatorTrustedWrites' write hook.
     *
     * AIDEV-NOTE: reach is decided by WHO SET the target, not only by ownership at fetch time:
     * ownership changes where no write hook sees it (a revoked grant, a deleted tenant, a cascade), so a target a
     * tenant or delegate set stays unmarked and is never dialled with any-address reach after the record becomes
     * operator-owned. M011 marked every row stored before the rule.
     */
    public static final BooleanField TARGET_TRUSTED = SCHEMA.addField(BooleanField.builder("target_trusted")
        .defaultValue(false)
        .build());

    /**
     * The instance this site serves, when {@link #UPSTREAM_KIND} says so.
     *
     * AIDEV-NOTE: a REAL column and not a settings key, deliberately:
     * the instance detail page needs the reverse "exposed by" lookup, the
     * delete cascades need it, and the tenant scope ({@code HohenheimAccess.reachesRecord})
     * joins on it. A key inside the polymorphic SETTINGS map is invisible to all three.
     */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance"))
            .help(HohenheimMicrocopy.HELP.of("site_instance"))
            .build());

    public static final StringField DESCRIPTION = SCHEMA.addField(StringField.builder().name("description")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("description"))
        .help(HohenheimMicrocopy.HELP.of("site_description"))
        .build());
    public static final EnumField STATUS = SCHEMA.addField(EnumField.builder("status")
        .value(STATUS_ACTIVE, v -> v.displayName("Active")
            .label(HohenheimMicrocopy.SITE_STATUS.of(STATUS_ACTIVE))
            .icon("circle-check").color(BadgeVariant.SUCCESS))
        .build());
    public static final IntegerField ACCESS_LIST_ID = SCHEMA.addField(IntegerField.builder().name("access_list_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("access_list"))
        .help(PutOnlineReach.WEBSITE.accessListHelp())
        .build());
    public static final IntegerField AUTH_PROVIDER_ID = SCHEMA.addField(IntegerField.builder().name("auth_provider_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("auth_provider"))
        .help(HohenheimMicrocopy.HELP.of("auth_provider"))
        .build());
    // Raw spamservice client key for env injection into this site's managed
    // processes. AIDEV-NOTE: deliberately a dedicated column, NOT a key inside
    // the polymorphic SETTINGS map -- the dynamic (schemaFrom) form entry
    // rewrites that map on every admin save and would silently drop the key.
    // Kept RAW because the value must be re-injected on every child spawn
    // (spamservice stores only the hash). Tradeoff: an attacker who can read
    // the sites table can impersonate this site's reporting client --
    // acceptable, since that table already holds site env secrets.
    public static final StringField SECURITY_REPORT_TOKEN = SCHEMA.addField(
        StringField.builder().name("security_report_token").secret().encrypted().build());

    /**
     * The owner site-count bucket this record's reservation was charged to, stamped by
     * SiteQuota at the write that took it.
     *
     * AIDEV-NOTE: bookkeeping of the reservation, NEVER an ownership authority -- ownership
     * stays grant-derived (the InstanceModel.QUOTA_BUCKET note verbatim). Releasing against
     * the CHARGED bucket rather than the current derivation is what keeps the counts exact
     * when grants move a record between owners.
     */
    public static final StringField QUOTA_BUCKET = SCHEMA.addField(
        StringField.builder().name("quota_bucket").filterable(false).build());

    /**
     * When the alert that no complete backup of the site's own files came in time was told, null while none is told
     * (CheckBackupsDue).
     */
    public static final DateTimeField FILES_BACKUP_OVERDUE_AT = SCHEMA.addField(
        DateTimeField.builder().name("files_backup_overdue_at").filterable(false).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("created_at")).build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());
    public static final DateTimeField DELETED_AT = SCHEMA.addField(DateTimeField.builder().name("deleted_at").build());

    /**
     * Sites are soft-deleted: every delete path stamps {@link #DELETED_AT} (the behaviour adopts
     * that very field) and every default find, count and updateAll hides trashed rows.
     *
     * AIDEV-NOTE: a read that must see a trashed site says so ({@code withTrashed()},
     * {@code onlyTrashed()}, {@link StoredRows}); a physical removal is {@code forceDelete}. A
     * {@code Criteria.related} hop INTO sites is NOT filtered by the behaviour (relation
     * subqueries run no find hooks), so it spells {@code SOFT_DELETE.isNotTrashed()}.
     */
    public static final SoftDeleteBehaviour SOFT_DELETE = SCHEMA.addBehaviour(SoftDeleteBehaviour.create());

    /**
     * THE base of every list and count of a site's children (addresses, protected paths, redirects): a child of a
     * trashed site is not listed, and comes back with its site.
     *
     * @param site the child's relation to its site
     * @return the rows whose site is live
     */
    public static @NonNull Criteria ofLiveSite(@NonNull BelongsTo<SiteModel> site) {
        return Criteria.related(site, SOFT_DELETE.isNotTrashed());
    }

    /** The site-level login gate; the provider's delete refuses while a live site names it. */
    public static final BelongsTo<SiteAuthProviderModel> AUTH_PROVIDER = SCHEMA.addRelation(
        BelongsTo.to(SiteAuthProviderModel.class)
            .name("auth_provider")
            .localKey(AUTH_PROVIDER_ID)
            .remoteKey(SiteAuthProviderModel.ID)
            .build());

    // Sites are the proxy's central config records: keep full snapshots so
    // admins can diff and restore them from the CMS history tab.
    // The Spamservice reporting key is a credential, never a value a revision keeps or a restore puts back.
    // A revision stored before a data migration reshaped the settings reads through that migration's own conversion.
    public static final RevisionableBehaviour REVISIONABLE =
        SCHEMA.addBehaviour(RevisionableBehaviour.create(50).except(SECURITY_REPORT_TOKEN, FILES_BACKUP_OVERDUE_AT)
            .readingSnapshotsThrough(SinglePortStreamSettings::revisionFields));

    static {
        // Every site save is ONE write transaction by DECLARATION: the enable scan
        // (beforeValidate), the route-claim restamp (beforeWrite) and the row write commit
        // or fail together.
        //
        // AIDEV-NOTE: the revisionable behaviour already makes saves atomic, but the route
        // invariant (see RouteClaims) must not ride that coincidence -- removing REVISIONABLE
        // would silently reopen the scan-then-claim window.
        SCHEMA.saveAtomically();
        // AIDEV-NOTE: deleted_at is lifecycle state, declared by SOFT_DELETE (it used to be a
        // hand-rolled soft delete with an explicit addLifecycleField here). Without that
        // declaration the CMS revision-restore endpoint would replay a snapshot taken while
        // the site was live -- deleted_at = null included -- and silently bring a deleted
        // site, its routes and its certificates back.

        // The upstream-shape refusals (instance link, TLS passthrough gates) are NOT
        // registered here: see installUpstreamInvariants.

        // AIDEV-NOTE: a HARD site delete used to leave its site_domains rows behind holding
        // a non-null live_route_key. The conflict scan skips them (the site lookup returns
        // null, so they read as not-live) but the UNIQUE index on live_route_key still
        // enforces, so the next claimant got a DuplicateKeyException whose holder name
        // resolved to null: the operator was told the route is taken by "?" and the hostname
        // was permanently unclaimable with no nameable holder. Only tests hard-delete sites
        // today; that is the reason it stayed invisible, not a reason to leave it.
        SCHEMA.addBeforeRemoveHook(SiteModel::cascadeDomainRows);
        SCHEMA.addAfterSaveHook(context -> {
            Row site = context.getRow();
            if (site == null || !UPSTREAM_TLS_PASSTHROUGH.equals(
                    site.afterWrite(UPSTREAM_KIND, StoredRows.of(Models.get(SiteModel.class), site)))) return;
            Integer id = site.get(ID);
            if (id == null) return;
            SiteDomainModel domains = Models.get(SiteDomainModel.class);
            domains.find().where(SiteDomainModel.SITE_ID.eq(id))
                .assign(SiteDomainModel.FORCE_SSL, false)
                .assign(SiteDomainModel.FORCE_SSL_AUTO, false)
                .assign(SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT, true)
                .updateAll();
        });
    }

    /**
     * Remove the domain, protected-path, redirect and outage rows and the upload receipts of every site a pending
     * delete will remove.
     *
     * A remove hook fires ONCE for the whole delete with a criteria-only context whose row
     * is null, so the doomed ids come from the context's own capture of the pending delete
     * ({@link RemoveFromDatasource#doomedPrimaryKeys()}, trashed sites included). Deleting the
     * children BEFORE the parents also keeps the claim release ordered: SiteDomainModel's
     * own remove hook still sees rows whose site exists, and no child row's foreign key outlives its site.
     */
    private static void cascadeDomainRows(RemoveFromDatasource context) {
        List<Integer> doomed = new ArrayList<>();
        for (Object key : context.doomedPrimaryKeys()) {
            if (key instanceof Integer siteId) {
                doomed.add(siteId);
            }
        }
        if (!doomed.isEmpty()) {
            Models.get(SiteDomainModel.class).find()
                .where(SiteDomainModel.SITE_ID.in(doomed)).delete();
            Models.get(ProtectedPathModel.class).find()
                .where(ProtectedPathModel.SITE_ID.in(doomed)).delete();
            Models.get(SiteRedirectModel.class).find()
                .where(SiteRedirectModel.SITE_ID.in(doomed)).delete();
            Models.get(SiteOutageModel.class).find()
                .where(SiteOutageModel.SITE_ID.in(doomed)).delete();
            // A receipt alone: what the app serves by (its accepted program, its releases, its files) names no site.
            Models.get(ArtifactOperationModel.class).find()
                .where(ArtifactOperationModel.SITE_ID.in(doomed)).delete();
            // AIDEV-NOTE: database attachments used to cascade here too. They no longer
            // belong to a site at all -- the APPLICATION owns them (instance_databases), and
            // it outlives every site that exposed it, so deleting a site must not touch
            // them. Deleting the application is what deletes its links.
        }
    }

    /** Whether {@link #installUpstreamInvariants} already registered its hooks. */
    private static boolean upstreamInvariantsInstalled;

    /**
     * Register the upstream-shape refusals on every site write; idempotent.
     *
     * AIDEV-NOTE: deliberately NOT from this class's static block. Hook order is
     * registration order, and HohenheimWriteHooks calls this AFTER TenantWrites.install, so
     * a delegated tenant writing a frozen operator column (instance_id, the access list, the
     * auth provider) is answered by tenant_field_frozen -- the authority question -- instead
     * of a shape refusal that would answer first and mask it. The DatabaseEngineGuards
     * placement invariant is installed after TenantWrites for the same reason.
     */
    public static void installUpstreamInvariants() {
        if (upstreamInvariantsInstalled) {
            return;
        }
        upstreamInvariantsInstalled = true;
        SCHEMA.addBeforeValidateHook(SiteModel::refuseInstanceLinkMismatch);
        SCHEMA.addBeforeValidateHook(SiteModel::refuseHttpGatesOnPassthrough);
    }

    /**
     * THE instance-link invariant: the kind DECLARES whether it resolves to an instance
     * (UpstreamKindInfo.requiresInstance), and this is the only place that enforces it in
     * both directions -- an instance upstream without a record to serve is a site that can
     * only 502, and an instance_id on a static site is a dangling reference the "exposed by"
     * reverse lookup would render as a lie.
     *
     * @throws Violations {@code upstream_instance_required} or {@code upstream_instance_unexpected}
     */
    private static void refuseInstanceLinkMismatch(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        // A shape rule judges only a write that moves its columns (Row.isWritten, never Row.has: a narrow save
        // hands its hooks the whole stored record): a site an older release accepted in this shape stays editable
        // and deletable.
        if (row == null || !(row.isWritten(UPSTREAM_KIND) || row.isWritten(INSTANCE_ID))) return;
        Row stored = StoredRows.of(Models.get(SiteModel.class), row);
        Object kind = row.afterWrite(UPSTREAM_KIND, stored);
        if (kind == null) return;
        UpstreamKindInfo info = UpstreamKinds.registry().get(Identifier.tryParse(kind.toString()));
        if (info == null) return;
        Object instanceId = row.afterWrite(INSTANCE_ID, stored);
        if (info.requiresInstance() && instanceId == null) {
            throw Violations.ofField("instance_id", null,
                HohenheimMicrocopy.VIOLATIONS.of("upstream_instance_required"));
        }
        if (!info.requiresInstance() && instanceId != null) {
            throw Violations.ofField("instance_id", instanceId,
                HohenheimMicrocopy.VIOLATIONS.of("upstream_instance_unexpected"));
        }
    }

    /** @return whether Hohenheim's proxy decrypts a site of this upstream kind; a TLS passthrough site hands it on */
    public static boolean terminatesTls(@Nullable Object upstreamKind) {
        return !UPSTREAM_TLS_PASSTHROUGH.equals(upstreamKind);
    }

    /**
     * THE rule that a site whose proxy never decrypts carries no HTTP gate: the write hook below, the route loader
     * (TlsPassthroughRoutes) and the put-online wizard's request all ask it, so none of them words its own copy.
     *
     * @return the refusal on the gate's field, null when a site of this kind may carry the gates given
     */
    public static @Nullable Violations httpGateRefusal(@Nullable Object upstreamKind, @Nullable Object authProvider,
                                                       @Nullable Object accessList) {
        if (terminatesTls(upstreamKind)) {
            return null;
        }
        if (authProvider != null) {
            return Violations.ofField("auth_provider_id", authProvider,
                HohenheimMicrocopy.VIOLATIONS.of("tls_passthrough_no_http_auth"));
        }
        if (accessList != null) {
            return Violations.ofField("access_list_id", accessList,
                HohenheimMicrocopy.VIOLATIONS.of("tls_passthrough_no_access_list"));
        }
        return null;
    }

    /**
     * A TLS passthrough site never decrypts, so it can carry no HTTP login gate or access list ({@link
     * #httpGateRefusal}), and none of its domain rows an HTTP-only option.
     *
     * @throws Violations {@code tls_passthrough_no_http_auth}, {@code tls_passthrough_no_access_list}
     *         or a domain row's own passthrough refusal
     */
    private static void refuseHttpGatesOnPassthrough(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        // Judged only when the write moves a column the rule relates, like the rule above.
        if (row == null || !(row.isWritten(UPSTREAM_KIND) || row.isWritten(AUTH_PROVIDER_ID)
                || row.isWritten(ACCESS_LIST_ID))) return;
        Row stored = StoredRows.of(Models.get(SiteModel.class), row);
        Object kind = row.afterWrite(UPSTREAM_KIND, stored);
        if (terminatesTls(kind)) return;
        Violations refused = httpGateRefusal(kind, row.afterWrite(AUTH_PROVIDER_ID, stored),
            row.afterWrite(ACCESS_LIST_ID, stored));
        if (refused != null) {
            throw refused;
        }
        Integer id = row.has(ID.getName()) ? row.get(ID) : null;
        if (id != null) {
            for (Row domain : Models.get(SiteDomainModel.class).findBySiteId(id)) {
                SiteDomainModel.validateTlsPassthroughValues(domain, null);
            }
        }
    }



    public List<Row> findEnabled() {
        return EnabledRows.byName(this, ENABLED, NAME);
    }

    public List<Row> findActive() {
        return find()
            .orderBy(CREATED_AT, SortOrder.DESC)
            .all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("site", "sites", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("site", "sites", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "Site"; }

    @Override
    public String getTableName() { return "sites"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /**
     * Revisionable, so always recorded, values captured; the Spamservice reporting key is a credential its own
     * bookkeeping statement mints (SecurityReportEnv) and the quota stamp is the charge hook's bookkeeping, so no
     * change captures either.
     */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.required().values()
        .except(SECURITY_REPORT_TOKEN, QUOTA_BUCKET, FILES_BACKUP_OVERDUE_AT));
}
