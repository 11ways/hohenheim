package be.elevenways.hohenheim.server.auth;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * "Manage subdomains": what a holder of {@link HohenheimCapabilities#MANAGE} on a domain does with the names under it.
 *
 * AIDEV-NOTE: it gives names UNDER the domain and nothing on the domain: not its top name (nor what hangs off it, as
 * _dmarc or _acme-challenge), not a wildcard, not a name below one handed to other name servers, not the zone's own
 * settings, keys, sharing or removal. A name somebody else's address or record holds stays theirs; the refusal is the
 * one every name gets, so asking tells nobody what stands there. Which record is the holder's own is the grant
 * {@link HohenheimCapabilities#MADE} its create plants, which counts only while they still hold the domain.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SubdomainAuthority {

    private SubdomainAuthority() {
    }

    /** @return whether the person manages the subdomains of the zone */
    public static boolean holds(@NonNull AccessContext access, @Nullable Object zoneId) {
        return zoneId != null && access.actsAsPerson()
            && access.hasCapability(DnsZoneModel.MODEL_ID, zoneId, HohenheimCapabilities.MANAGE);
    }

    /** @return the hosted zone nearest above a name, null for a name in no hosted zone */
    private static @Nullable Row zoneOf(@NonNull String host) {
        List<String> origins = DnsNames.candidateOrigins(host);
        Row nearest = null;
        int rank = Integer.MAX_VALUE;
        for (Row zone : Models.get(DnsZoneModel.class).find().all()) {
            String origin = zone.get(DnsZoneModel.ORIGIN);
            int at = origin == null || origin.isBlank() ? -1 : origins.indexOf(DnsNames.canonicalName(origin));
            if (at >= 0 && at < rank) {
                nearest = zone;
                rank = at;
            }
        }
        return nearest;
    }

    /**
     * @return whether a name of a hosted domain, relative to it, is one of its subdomains: neither the top name nor
     *         what hangs off it, no wildcard, and no name with an underscore below a plain label (a mail signing key)
     */
    private static boolean isSubdomain(@NonNull String owner) {
        String host = DnsNames.attributeHost(owner);
        return !host.isEmpty() && !host.equals(DnsNames.APEX) && !host.contains("*") && !host.contains("_");
    }

    /**
     * Whether the person may take a name that is not theirs yet, for a new record or for an address of theirs: a
     * subdomain of a domain of theirs that no address and no record of somebody else holds.
     *
     * AIDEV-NOTE: an address asks about the records too: once it stands, the name's records answer to it
     * ({@link HostnameAuthority#canManageOwnerName}), so a name with somebody else's record would hand that record over.
     *
     * @param zoneId the domain the record is written in, which must be the nearest hosted one above its name; null for
     *               an address, which names none
     */
    static boolean mayClaim(HostnameAuthority.@NonNull Snapshot snapshot, @NonNull AccessContext access,
                            @NonNull String fqdn, @Nullable Object zoneId) {
        String host = DnsNames.attributeHost(fqdn);
        Row zone = host.isEmpty() ? null : zoneOf(host);
        if (zone == null || zoneId != null && !zoneId.equals(zone.get(DnsZoneModel.ID))
                || !holds(access, zone.get(DnsZoneModel.ID))) {
            return false;
        }
        String origin = DnsNames.canonicalName(Objects.requireNonNull(zone.get(DnsZoneModel.ORIGIN)));
        String own = DnsNames.relative(origin, fqdn);
        if (own == null || !isSubdomain(own) || heldByAnother(snapshot, access, host)) {
            return false;
        }
        String hostOwner = Objects.requireNonNull(DnsNames.relative(origin, host));
        Set<String> cuts = new HashSet<>();
        for (String level : DnsNames.candidateOrigins(host)) {
            if (level.equals(origin)) {
                break;
            }
            for (Row row : snapshot.exactRowsAt(level)) {
                Integer site = row.get(SiteDomainModel.SITE_ID);
                if (site == null || !HohenheimAccess.canManageSite(access, site)) {
                    return false;
                }
            }
            cuts.add(DnsNames.relative(origin, level));
        }
        for (Row record : Models.get(DnsRecordModel.class).find()
                .where(DnsRecordModel.ZONE_ID.eq(zone.get(DnsZoneModel.ID))).all()) {
            String name = DnsNames.canonicalName(String.valueOf((Object) record.get(DnsRecordModel.NAME)));
            boolean handedOn = DnsRecordModel.TYPE_NS.equals(record.get(DnsRecordModel.TYPE)) && cuts.contains(name);
            // Its own name, or the host it hangs off: held by whoever made what stands there.
            boolean held = own.equals(name) || hostOwner.equals(name);
            if (handedOn || held && !isTheirs(snapshot, access, record, DnsNames.absolute(origin, name))) {
                return false;
            }
        }
        return true;
    }

    /** @return whether an address the person does not manage answers the host today */
    private static boolean heldByAnother(HostnameAuthority.@NonNull Snapshot snapshot, @NonNull AccessContext access,
                                         @NonNull String host) {
        return !snapshot.deciding(host).isEmpty() && !HostnameAuthority.canManage(snapshot, access, host);
    }

    private static boolean isTheirs(HostnameAuthority.@NonNull Snapshot snapshot, @NonNull AccessContext access,
                                    @NonNull Row record, @NonNull String fqdn) {
        return made(snapshot, access, record, fqdn) || HostnameAuthority.canManageOwnerName(snapshot, access, fqdn)
            || access.hasCapability(DnsRecordModel.MODEL_ID, record.get(DnsRecordModel.ID), HohenheimCapabilities.EDIT);
    }

    /**
     * @param fqdn the stored record's full name
     * @return whether the person made the stored record as a subdomain of a domain whose subdomains they still manage,
     *         and it still is one that nobody else's address has taken since
     */
    static boolean made(HostnameAuthority.@NonNull Snapshot snapshot, @NonNull AccessContext access,
                        @NonNull Row record, @NonNull String fqdn) {
        String name = record.get(DnsRecordModel.NAME);
        return record.get(DnsRecordModel.ID) != null && name != null && isSubdomain(name)
            && access.hasCapability(DnsRecordModel.MODEL_ID, record.get(DnsRecordModel.ID), HohenheimCapabilities.MADE)
            && holds(access, record.get(DnsRecordModel.ZONE_ID))
            && !heldByAnother(snapshot, access, DnsNames.attributeHost(fqdn));
    }

    /** Remembers whose a new record is, in its create's own transaction, when only this right let them make it. */
    static void remember(@NonNull AccessContext access, @NonNull Row record) {
        UUID person = access.accountId();
        // AIDEV-TODO: a person a master speaks for has no account here, so what they made on a linked server's domain
        // is changed again only through an address of theirs or by an administrator.
        if (person != null && holds(access, record.get(DnsRecordModel.ZONE_ID))) {
            RecordGrants.grant(GrantSubjectType.USER, person, DnsRecordModel.MODEL_ID, record.get(DnsRecordModel.ID),
                HohenheimCapabilities.MADE, true);
        }
    }
}
