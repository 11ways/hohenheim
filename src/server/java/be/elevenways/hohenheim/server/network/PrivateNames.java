package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.dns.PrivateNamesView;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsRecordCodec;
import be.elevenways.hohenheim.server.dns.DnsValueException;
import be.elevenways.hohenheim.server.dns.DnsZonePeers;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.vpn.VpnDeviceNames;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.Name;
import org.xbill.DNS.TextParseException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * THE home of where the private names live: the ending (a label under a real zone of this server, design
 * DESIGN-own-networks section 5), whether a name is one of them, and what a changed ending renames.
 *
 * AIDEV-NOTE: the ending is the label a real zone carries ({@link DnsZoneModel#PRIVATE_NAMES}, set on that zone's
 * page or by domain_set), else the host's setting {@link HohenheimSettings.Networks#NAME_ENDING} ({@code internal}
 * until a zone names one). Each server reads its own rows: a second server of a cluster that answers the same real
 * zone (as its secondary) carries the same label on its own row, so its networks and the devices' names end alike.
 * A changed ending renames everything at once, since every private name is generated, never stored as typed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PrivateNames {

    /** The label of a network's way in for the VPN; no network and no device may be named so. */
    public static final String WAY_IN = "way-in";

    /** The label under the ending that a server's local network's apps are named in: {@code <app>.local.<ending>}. */
    public static final String LOCAL = "local";

    private static final String ENDING_WAS = "hohenheim.private-names.ending-was";

    private static volatile boolean installed;

    private PrivateNames() {
    }

    /** Installs the rule of the label on the zone schema; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        DnsZoneModel.SCHEMA.addBeforeValidateHook(PrivateNames::beforeZoneWrite);
        DnsZoneModel.SCHEMA.addAfterSaveHook(PrivateNames::afterZoneWrite);
        DnsZoneModel.SCHEMA.addBeforeRemoveHook(PrivateNames::beforeZoneRemove);
        DnsZoneModel.SCHEMA.addAfterRemoveHook(PrivateNames::afterZoneRemove);
    }

    /** @return the ending every private name ends in: {@code vpn.11ways.be}, or the setting's {@code internal} */
    public static @NonNull String ending() {
        String labelled = labelledEnding();
        if (labelled != null) {
            return labelled;
        }
        String ending = DnsNames.bareDomain(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.NAME_ENDING));
        return ending.isEmpty() ? "internal" : ending;
    }

    /** @return the ending a real zone's label gives, null while none carries one: the fallback is never the VPN's */
    public static @Nullable String labelledEnding() {
        Row zone = realZone();
        return zone == null ? null : DnsZoneModel.privateEndingOf(zone);
    }

    /**
     * @return the real zone the private names live under, null while none carries a label
     *
     * AIDEV-NOTE: a disabled real zone keeps them (coordinator's ruling 2026-12-06): the ending follows the label
     * alone, so switching the zone off neither renames nor removes a private name; they still answer inside. A copy
     * of another server's zone carries that server's label (DnsPeerMirrors) and is never this server's real zone.
     */
    public static @Nullable Row realZone() {
        for (Row zone : Models.get(DnsZoneModel.class).find().where(DnsZoneModel.PRIVATE_NAMES.isNotNull())
                .and(DnsZoneModel.INSIDE_ONLY.eq(false)).all()) {
            if (!isCopy(zone)) {
                return zone;
            }
        }
        return null;
    }

    private static boolean isCopy(@NonNull Row zone) {
        return DnsZoneModel.ROLE_SECONDARY.equals(DnsZoneModel.roleOf(zone));
    }

    /** @return whether a name is a private name, answered only inside and never asked from outside */
    public static boolean isPrivate(@Nullable String name) {
        return name != null && !name.isBlank() && DnsNames.zoneContains(ending(), DnsNames.canonicalName(name));
    }

    /**
     * @return the words the zones list gives a private zone where the others give their delegation: "Private, under
     *         11ways.be", or "Private" alone while no real zone carries the label of its ending
     */
    public static @NonNull Microcopy listWords(@NonNull Row insideZone) {
        Row real = realZone();
        return real == null || !ending().equals(insideZone.get(DnsZoneModel.ORIGIN))
            ? HohenheimMicrocopy.DNS_ZONE.of("private_zone_alone")
            : HohenheimMicrocopy.DNS_ZONE.of("private_zone_under").withArg("zone",
                String.valueOf((Object) real.get(DnsZoneModel.ORIGIN)));
    }

    /**
     * @param changeHref the zone's own form, null where the reader may not change it
     * @return what the real zone's page says of the private names living under it: where (still answering while the
     *         zone is off), how many certificates a change of the label stops renewing, an outside copy answering
     *         them; null for a zone carrying no label, a copy and a private zone
     */
    public static @Nullable PrivateNamesView viewOf(@NonNull Row zone, @Nullable String changeHref) {
        String ending = DnsZoneModel.privateEndingOf(zone);
        if (ending == null || isCopy(zone) || Boolean.TRUE.equals(zone.get(DnsZoneModel.INSIDE_ONLY))) {
            return null;
        }
        Microcopy lives = HohenheimMicrocopy.DNS_ZONE.of(Boolean.FALSE.equals(zone.get(DnsZoneModel.ENABLED))
            ? "private_names_line_off" : "private_names_line").withArg("ending", ending);
        List<Microcopy> notes = new ArrayList<>();
        int certificates = certificatesUnder(ending).size();
        if (certificates > 0) {
            notes.add(HohenheimMicrocopy.DNS_ZONE.of("private_names_certificates")
                .withArg("certificates", certificates));
        }
        if (!Boolean.TRUE.equals(zone.get(DnsZoneModel.DNSSEC_ENABLED)) && copiedOutside(zone)
                && wildcardOver(zone, ending)) {
            notes.add(HohenheimMicrocopy.DNS_ZONE.of("private_names_outside_copy").withArg("ending", ending));
        }
        return new PrivateNamesView(lives, List.copyOf(notes), changeHref);
    }

    /**
     * @param records        rows of one private zone
     * @param networkAt      the page of a network by its id
     * @param vpnPage        the VPN connection's page
     * @param localNetworkAt the page of a local network by its id
     * @return each row as its whole name, its address and what made it: its network, its local network, or the VPN
     *         for a device's name; the networks and local networks read in one query each, whatever the rows
     */
    public static @NonNull List<PrivateNamesView.Name> namesOf(@NonNull List<Row> records, @NonNull String origin,
                                                               @NonNull IntFunction<String> networkAt,
                                                               @NonNull String vpnPage,
                                                               @NonNull IntFunction<String> localNetworkAt) {
        Set<Integer> networkIds = new HashSet<>();
        for (Row record : records) {
            if (madeByNetwork(record)) {
                networkIds.add(record.get(DnsRecordModel.GENERATED_FOR_ID));
            }
        }
        Map<Integer, String> networkNames = new HashMap<>();
        if (!networkIds.isEmpty()) {
            for (Row network : Models.get(NetworkModel.class).find()
                    .where(NetworkModel.ID.in(List.copyOf(networkIds))).all()) {
                networkNames.put(network.get(NetworkModel.ID), String.valueOf((Object) network.get(NetworkModel.NAME)));
            }
        }
        Map<Integer, Microcopy> localNetworks = LocalNetworks.namesOf(records);
        List<PrivateNamesView.Name> names = new ArrayList<>();
        for (Row record : records) {
            String name = Objects.requireNonNullElse(record.get(DnsRecordModel.NAME), "@");
            String whole = "@".equals(name) ? origin : name + "." + origin;
            String address = Objects.requireNonNullElse(record.get(DnsRecordModel.VALUE), "");
            Integer networkId = record.get(DnsRecordModel.GENERATED_FOR_ID);
            String network = madeByNetwork(record) ? networkNames.get(networkId) : null;
            if (network != null) {
                names.add(new PrivateNamesView.Name(whole, address, Microcopy.literal(network),
                    networkAt.apply(networkId)));
            } else if (localNetworks.get(networkId) instanceof Microcopy local
                    && GeneratedDnsRecords.SOURCE_LOCAL_NETWORK.equals(record.get(DnsRecordModel.GENERATED_BY))) {
                names.add(new PrivateNamesView.Name(whole, address, local, localNetworkAt.apply(networkId)));
            } else if (GeneratedDnsRecords.SOURCE_VPN_DEVICE.equals(record.get(DnsRecordModel.GENERATED_BY))) {
                names.add(new PrivateNamesView.Name(whole, address,
                    HohenheimMicrocopy.DNS_ZONE.of("private_zone_the_vpn"), vpnPage));
            } else {
                names.add(new PrivateNamesView.Name(whole, address, null, ""));
            }
        }
        return names;
    }

    /** @return whether a network of one's own made the row: for one of its apps, or for a name added to it */
    private static boolean madeByNetwork(@NonNull Row record) {
        Object source = record.get(DnsRecordModel.GENERATED_BY);
        return (GeneratedDnsRecords.SOURCE_OWN_NETWORK.equals(source)
                || GeneratedDnsRecords.SOURCE_NETWORK_NAME.equals(source))
            && NetworkModel.MODEL_ID.toString().equals(record.get(DnsRecordModel.GENERATED_FOR_MODEL))
            && record.get(DnsRecordModel.GENERATED_FOR_ID) != null;
    }

    /** @return whether a nameserver that is no Hohenheim keeps a copy of the zone: no rule of ours reaches it */
    private static boolean copiedOutside(@NonNull Row zone) {
        for (Integer peerId : DnsZonePeers.peerIds(zone.get(DnsZoneModel.ID))) {
            Row peer = Models.get(DnsPeerModel.class).findById(peerId);
            if (peer != null && !DnsPeerModel.isHohenheim(peer)) {
                return true;
            }
        }
        return false;
    }

    /** @return whether a wildcard of the zone covers the ending or names under it ({@code *} or {@code *.vpn}) */
    private static boolean wildcardOver(@NonNull Row zone, @NonNull String ending) {
        try {
            Name origin = Name.fromString(zone.get(DnsZoneModel.ORIGIN) + ".");
            Name under = Name.fromString(ending + ".");
            for (Row record : Models.get(DnsRecordModel.class).findEnabledByZoneId(zone.get(DnsZoneModel.ID))) {
                String name = record.get(DnsRecordModel.NAME);
                Name owner = name == null ? null : DnsRecordCodec.ownerName(origin, name);
                if (owner != null && owner.isWild() && under.subdomain(new Name(owner, 1))) {
                    return true;
                }
            }
        } catch (TextParseException | DnsValueException unreadable) {
            return false;
        }
        return false;
    }

    /** @return the certificates still renewed that hold a name under the ending */
    static @NonNull List<Row> certificatesUnder(@NonNull String ending) {
        List<Row> under = new ArrayList<>();
        for (Row certificate : Models.get(CertificateModel.class).find()
                .where(CertificateModel.AUTO_RENEW.eq(true)).all()) {
            for (String name : CertificateCoverage.namesOf(certificate)) {
                if (DnsNames.zoneContains(ending, DnsNames.canonicalName(name.replaceFirst("^\\*\\.", "")))) {
                    under.add(certificate);
                    break;
                }
            }
        }
        return under;
    }

    // -- the label's rule -------------------------------------------------------

    private static void beforeZoneWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        DnsZoneModel zones = Models.get(DnsZoneModel.class);
        Row stored = StoredRows.of(zones, row);
        String given = row.afterWrite(DnsZoneModel.PRIVATE_NAMES, stored);
        String label = given == null || given.isBlank() ? null : given.trim().toLowerCase(Locale.ROOT);
        row.set(DnsZoneModel.PRIVATE_NAMES, label);
        boolean carried = stored != null && stored.get(DnsZoneModel.PRIVATE_NAMES) != null;
        if ((label == null && !carried)
                || DnsZoneModel.ROLE_SECONDARY.equals(row.afterWrite(DnsZoneModel.ROLE, stored))) {
            // A copy carries its primary's label as the primary judged it (DnsPeerMirrors): no rule of this server's.
            return;
        }
        context.setAttribute(ENDING_WAS, ending());
        if (label == null) {
            return;
        }
        if (!label.equals(OwnNetworks.labelOf(label)) || WAY_IN.equals(label)) {
            throw Violations.ofField(DnsZoneModel.PRIVATE_NAMES.getName(), given,
                HohenheimMicrocopy.VIOLATIONS.of("private_names_label_invalid"));
        }
        if (Boolean.TRUE.equals(row.afterWrite(DnsZoneModel.INSIDE_ONLY, stored))) {
            throw Violations.ofField(DnsZoneModel.PRIVATE_NAMES.getName(), given,
                HohenheimMicrocopy.VIOLATIONS.of("private_names_inside_zone"));
        }
        Object id = row.get(DnsZoneModel.ID);
        for (Row other : zones.find().where(DnsZoneModel.PRIVATE_NAMES.isNotNull()).all()) {
            if (!Objects.equals(other.get(DnsZoneModel.ID), id) && !isCopy(other)) {
                throw Violations.ofField(DnsZoneModel.PRIVATE_NAMES.getName(), given,
                    HohenheimMicrocopy.VIOLATIONS.of("private_names_elsewhere")
                        .withArg("ending", String.valueOf(DnsZoneModel.privateEndingOf(other))));
            }
        }
        String ending = DnsZoneModel.privateEnding(label, row.afterWrite(DnsZoneModel.ORIGIN, stored));
        Row taken = zones.findByOrigin(ending);
        if (taken != null && !Boolean.TRUE.equals(taken.get(DnsZoneModel.INSIDE_ONLY))) {
            throw Violations.ofField(DnsZoneModel.PRIVATE_NAMES.getName(), given,
                HohenheimMicrocopy.VIOLATIONS.of("network_ending_public").withArg("ending", ending));
        }
    }

    private static void afterZoneWrite(@NonNull SaveToDatasource context) {
        if (context.getAttribute(ENDING_WAS) instanceof String was) {
            endingChanged(was);
        }
    }

    private static void beforeZoneRemove(@NonNull RemoveFromDatasource context) {
        context.eachDoomedRow(row -> {
            if (row.get(DnsZoneModel.PRIVATE_NAMES) != null) {
                context.setAttribute(ENDING_WAS, ending());
            }
        });
    }

    private static void afterZoneRemove(@NonNull RemoveFromDatasource context) {
        if (context.getAttribute(ENDING_WAS) instanceof String was) {
            endingChanged(was);
        }
    }

    /**
     * Renames every private name for the ending now in force: the zone of the new ending (made at once, so the zones
     * list shows it), every network's names and forwarder, the devices' names, and the VPN's rule for the ending; the
     * zone of the old ending goes, and a certificate holding an old name is no longer renewed (design section 5).
     *
     * AIDEV-NOTE: runs inside the zone write's transaction, as a network's relabel does: a machine that refuses its
     * network's new forwarder refuses the change of the ending, and nothing is half renamed. The VPN is told in the
     * same act; a VPN that does not answer is said in its log and put right by the next poll, never refusing it.
     */
    static void endingChanged(@NonNull String was) {
        String now = ending();
        if (now.equals(was)) {
            return;
        }
        OwnNetworks.insideZone(now);
        OwnNetworks.renameAll();
        VpnDeviceNames.carry();
        for (Row certificate : certificatesUnder(was)) {
            certificate.set(CertificateModel.AUTO_RENEW, false);
            Models.get(CertificateModel.class).save(certificate);
        }
        DnsZoneModel zones = Models.get(DnsZoneModel.class);
        Row old = zones.findByOrigin(was);
        if (old != null && Boolean.TRUE.equals(old.get(DnsZoneModel.INSIDE_ONLY))) {
            zones.delete(old.get(DnsZoneModel.ID));
        }
        DnsZoneStore.INSTANCE.reload();
        VpnDeviceNames.tellVpn();
    }
}
