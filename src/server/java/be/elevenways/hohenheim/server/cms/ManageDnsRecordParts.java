package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.HostnameAuthority;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsZoneSnapshot;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.resource.QuickCreateSpec;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.cms.common.schema.TableView;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Nested;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The /manage view over individual DNS records: a tenant authors names under the hostnames
 * it already serves, and never learns that a zone row exists.
 *
 * AIDEV-NOTE: the form takes an ABSOLUTE name and this resource resolves the owning zone
 * from it, because a zone picker is exactly the thing a tenant is never given
 * (zones are permanently admin-only, see HohenheimGrantPolicy). The
 * resolution is a UX affordance, NOT the gate -- TenantWrites decides authority over the
 * resulting FQDN on the model write pipeline, which a direct POST, the peer API and a
 * revision restore all pass and this method does not.
 */
public final class ManageDnsRecordParts {
    private final DnsRecordParts records = new DnsRecordParts();

    public static @NonNull PanelResource<Row> manage() {
        ManageDnsRecordParts parts = new ManageDnsRecordParts();
        return ManageTwin.listed(DnsRecordParts.entry(parts.id()), TenantScopes.DNS_RECORDS,
                ResourceTabs.<Row>none().withContributions(), parts::hasInScopeRecords)
            .navOrder(35).description(parts.description())
            .reads(ResourceReads.rows().mapCells(parts::cellValue)
                .mapValues((row, values) -> parts.valuesFromRow(row)))
            .list(ResourceList.rows(parts.tableSpec()).chrome(CmsSupport.FILTERABLE_LIST).facets().ruleFilters()
                .search(DnsRecordModel.NAME, DnsRecordModel.VALUE)
                .searchTerm(term -> { String relative = relativeTerm(term); return relative == null ? term
                        : relative; })
                .build())
            .form(ResourceForm.<Row>of(parts.formSpec()).inlineEditable(DnsRecordModel.NAME, DnsRecordModel.VALUE,
                DnsRecordModel.TTL, DnsRecordModel.ENABLED).build())
            .writes(ResourceMutations.rows().create(call -> parts.persistRow(call.values(), call.access()))
                .update(call -> {
                    parts.updateRow(call.record(), call.values(), call.merged(), call.access());
                    return null;
                })
                .delete(DnsOperations.DELETE_RECORD).build())
            .build();
    }

    /** The tenant surface carries no zone peer (zones are admin-only), so its records stand on their own. */
    public @Nullable ResourceParent<Row> parent() {
        return null;
    }

    /**
     * The delegated form's name entry: the SAME column ({@code name}) with the help this
     * surface actually implements.
     *
     * AIDEV-NOTE: help text lives on the Field (FieldAttributes.HELP), so the model's
     * {@code record_name} help -- "relative to the zone: @, www" -- is the admin form's
     * truth and a lie here, where the zone is RESOLVED from an absolute name and a relative
     * one is refused ("No hosted zone contains that name"). A form-only field variant is
     * the shape InstanceVolumeResource.QUOTA_MB and ServerResource.INCUS_TRUST_TOKEN already
     * use; it shares the column name, so coercion, valuesFromRow and the inline cell lane
     * are unchanged.
     */
    private static final StringField ABSOLUTE_NAME = StringField.builder()
        .name(DnsRecordModel.NAME.getName())
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("record_name"))
        .help(HohenheimMicrocopy.HELP.of("manage_record_name"))
        .build();

    private final FormSpec manageFormSpec = FormSpec.builder()
        .add(ABSOLUTE_NAME)
        .add(FieldFormEntryRegistry.INSTANCE.deriveEntry(DnsRecordModel.TYPE))
        .add(DnsRecordModel.VALUE)
        .add(Nested.of(DnsRecordModel.DATA).schemaFrom("type").build())
        .add(DnsRecordModel.TTL)
        .add(DnsRecordModel.ENABLED)
        .build();

    private final TableSpec<Row> manageTableSpec = TableSpec.<Row>builder()
        .column(ColumnSpec.fromField(DnsRecordModel.NAME).build())
        .column(ColumnSpec.fromField(DnsRecordModel.TYPE).build())
        .column(ColumnSpec.fromField(DnsRecordModel.VALUE).copyable().build())
        .column(ColumnSpec.fromField(DnsRecordModel.ENABLED).build())
        .build();

    public @NonNull Identifier id() { return ManageTwin.id("dns_record"); }
    public @NonNull FormSpec formSpec() { return this.manageFormSpec; }
    public @NonNull TableSpec<Row> tableSpec() { return this.manageTableSpec; }

    public @Nullable Microcopy description() {
        return CmsSupport.navHint(HohenheimMicrocopy.DNS_RECORD);
    }
    /** Admins see every record; everyone else only the names they answer for. */
    /**
     * No quick-add bar here: the admin declaration presets {@code zone_id}, which this
     * form does not carry at all -- a tenant names the record absolutely and the zone is
     * RESOLVED from it (a zone picker is the permanent non-goal this resource exists to
     * avoid). Inheriting that declaration would refuse this peer's registration outright.
     */
    public @Nullable QuickCreateSpec quickCreate() {
        return null;
    }

    /**
     * Answer the search a tenant actually types.
     *
     * AIDEV-NOTE: this list RENDERS absolute names while the column STORES relative owners,
     * so the inherited searchFields(NAME, VALUE) matched nothing for anyone who typed what
     * they were looking at. The term is rewritten to the owner relative to its hosted zone
     * before the query sees it, and ONLY when that owner is a real substring of the typed
     * text -- which is what makes the rewrite a widening: the match is a contains, so every
     * row the typed term matched still matches.
     *
     * AIDEV-NOTE: that property was CLAIMED here before and was FALSE. A term equal to a
     * hosted origin relativizes to the APEX marker "@", which is not a substring of anything
     * the operator typed: searching "example.com" rewrote to "@" and returned the apex rows
     * of EVERY visible zone while losing every genuine hit (a CNAME whose value is
     * "example.com" does not contain "@"). The longest-origin tie-break made it worse -- with
     * example.com and sub.example.com both hosted, "sub.example.com" collapsed the same way.
     * An apex owner is therefore NOT a rewrite; see {@link #relativeTerm}.
     */
    /**
     * The typed term rewritten to the owner relative to the longest hosted zone containing
     * it, or null when no rewrite applies.
     *
     * AIDEV-NOTE: null for an APEX owner is the whole point, not an oversight. The residual
     * is deliberate and narrow: an exact-origin search matches by VALUE only, because the
     * apex rows a tenant would also want are stored as "@" and the search lane carries one
     * substring, so asking for them costs every other zone's apex.
     */
    private static @Nullable String relativeTerm(@NonNull String term) {
        ZoneMatch match = hostingZone(term);
        return match == null || DnsNames.APEX.equals(match.owner()) ? null : match.owner();
    }

    /** A hosted zone paired with the owner a name resolves to inside it. */
    private record ZoneMatch(@NonNull Row zone, @NonNull String owner) {}

    /**
     * The hosted zone whose origin is the longest suffix of {@code fqdn}, and the owner the
     * name resolves to inside it.
     *
     * AIDEV-NOTE: resolved in the in-memory PRIMARY view (one findById per call, never a
     * table scan). Both callers used to read the WHOLE dns_zones table: on the search path
     * that was a full table scan per rendered list, walking zones the caller has no access
     * to in order to compute a string prefix; a later suffix-index lookup fixed the cost but
     * still matched secondary zones.
     */
    private static @Nullable ZoneMatch hostingZone(@NonNull String fqdn) {
        String name = DnsNames.canonicalName(fqdn);
        // AIDEV-NOTE: THE write-path lookup (DnsZoneStore.findPrimaryZoneFor), never the
        // dns_zones table: that table also holds SECONDARY zones, and a row written into a
        // replica publishes nothing (the next AXFR overwrites it) and is refused by the record
        // model anyway. The snapshot's row is re-read so a zone disabled or flipped to
        // secondary since the last reload fails closed -- the GameDomains.zoneFor shape.
        DnsZoneSnapshot primary = DnsZoneStore.INSTANCE.findPrimaryZoneFor(name);
        if (primary == null) {
            return null;
        }
        Row zone = Models.get(DnsZoneModel.class).findById(primary.getZoneId());
        if (zone == null || !Boolean.TRUE.equals(zone.get(DnsZoneModel.ENABLED))
                || !DnsZoneModel.ROLE_PRIMARY.equals(DnsZoneModel.roleOf(zone))) {
            return null;
        }
        String owner = DnsNames.relative(zone.get(DnsZoneModel.ORIGIN), name);
        return owner == null ? null : new ZoneMatch(zone, owner);
    }

    /** The list renders the absolute name; a tenant has no relative-to-what to read it against. */
    public @Nullable Object cellValue(@NonNull Row row, @NonNull ColumnSpec column) {
        if (DnsRecordModel.NAME.getName().equals(column.name())) {
            return absoluteName(row);
        }
        return this.records.cellValue(row, column);
    }

    public @NonNull Map<String, Object> valuesFromRow(@NonNull Row row) {
        Map<String, Object> values = new HashMap<>(DnsRowWrites.values(Models.get(DnsRecordModel.class),
            this.formSpec(), row));
        values.put(DnsRecordModel.NAME.getName(), absoluteName(row));
        return values;
    }

    /** zone_id is resolved from the name and is not a form entry; stamp it like the provider stamp. */
    public @NonNull Object persistRow(@NonNull Map<String, Object> coerced,
                                      @NonNull AccessContext accessContext) {
        return this.records.persistRow(resolveZone(coerced, new OperationInput.Values(coerced), null, accessContext),
            accessContext);
    }

    /** @param merged the stored record's values (its absolute name) with the submission over them */
    public void updateRow(@NonNull Row existing, @NonNull Map<String, Object> coerced,
                          OperationInput.@NonNull Values merged, @NonNull AccessContext accessContext) {
        this.records.updateRow(existing, resolveZone(coerced, merged, existing, accessContext), accessContext);
    }

    /**
     * Split the submitted absolute name into (zone, relative owner).
     *
     * AIDEV-NOTE: the name is read off the MERGED record, whose stored value is the row's own
     * absolute name (this resource's mapValues) -- the per-key partial-update semantic
     * DnsRecordEdits applies. A name read off the submitted map alone (the inline cell lane
     * commits exactly ONE entry) resolved an empty name and refused with "no hosted zone
     * contains this name", which is a message about a field the operator never touched.
     *
     * AIDEV-NOTE: a tenant gets ONE answer for "no hosted zone contains this name" and "a
     * hosted zone does, but the name is not yours": the write pipeline's own authority
     * refusal ({@code tenant_record_not_authorized}, on the same field). Answering the
     * first with its own sentence told a tenant which zones this installation hosts --
     * type a name, read which refusal came back. The zone-move refusal follows the same
     * rule: it is only worded as such for a name the principal could author anyway. An
     * operator on /manage keeps the precise wording; it can list every zone regardless.
     *
     * @throws Violations when no hosted zone contains the name, or when an edit would move
     *         the row into a different zone (a re-home is a takeover primitive the write
     *         pipeline refuses anyway; refusing it here keeps the row and its owner label
     *         from ever disagreeing)
     */
    private @NonNull Map<String, Object> resolveZone(@NonNull Map<String, Object> coerced,
                                                     OperationInput.@NonNull Values merged,
                                                     @Nullable Row existing,
                                                     @NonNull AccessContext accessContext) {
        Map<String, Object> values = CmsSupport.mutable(coerced);
        String fqdn = trimmed(merged.get(DnsRecordModel.NAME.getName()));

        boolean operator = HohenheimAccess.isAdmin(accessContext);
        ZoneMatch match = hostingZone(fqdn);
        if (match == null) {
            throw Violations.ofField(DnsRecordModel.NAME.getName(), fqdn,
                HohenheimMicrocopy.VIOLATIONS.of(operator ? "tenant_record_no_zone"
                    : "tenant_record_not_authorized"));
        }
        Integer zoneId = match.zone().get(DnsZoneModel.ID);
        if (existing != null && !zoneId.equals(existing.get(DnsRecordModel.ZONE_ID))) {
            boolean authorable = HostnameAuthority.canManageOwnerName(HostnameAuthority.Snapshot.load(),
                accessContext, fqdn);
            throw Violations.ofField(DnsRecordModel.NAME.getName(), fqdn,
                HohenheimMicrocopy.VIOLATIONS.of(authorable ? "tenant_zone_frozen"
                    : "tenant_record_not_authorized"));
        }

        values.put(DnsRecordModel.NAME.getName(), match.owner());
        values.put(DnsRecordModel.ZONE_ID.getName(), zoneId);
        return values;
    }

    private static @NonNull String absoluteName(@NonNull Row row) {
        String name = row.get(DnsRecordModel.NAME);
        Row zone = Models.get(DnsZoneModel.class).findById(row.get(DnsRecordModel.ZONE_ID));
        String origin = zone != null ? zone.get(DnsZoneModel.ORIGIN) : null;
        return origin != null && name != null ? DnsNames.absolute(origin, name)
            : String.valueOf(name);
    }

    /**
     * The contributed subpages only (the generic access matrix): a delegable holder must be
     * able to delegate from /manage, and the page gates itself per record via visibleFor.
     * The admin activity/revision history stays off the delegated surface, exactly like
     * {@link SiteParts#manage()}.
     */
    /**
     * NAV-ONLY; the route itself stays scoped by accessFunction.
     *
     * AIDEV-NOTE: reachesAny, never "ids.isEmpty()" -- an id set cannot express every-record
     * authority, so the set spelling hid this peer from an every-site holder (and threw once
     * the walk started saying ALL out loud).
     */
    public boolean hasInScopeRecords(@NonNull AccessContext access) {
        return HohenheimAccess.managesAnySite(access)
            || HohenheimAccess.reachesAny(access, DnsZoneModel.MODEL_ID, HohenheimCapabilities.MANAGE)
            || HohenheimAccess.reachesAny(access, DnsRecordModel.MODEL_ID, HohenheimCapabilities.VIEW);
    }
}
