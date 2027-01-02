package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.MasterReach;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The names of the VPN's devices: {@code <device>.<ending>} to each device's VPN address, read with the devices
 * through the stored connection by one poll, written as generated rows of the private zone attributed to the
 * connection (design section 5, "DEVICE NAMES"); and the one rule the VPN is told for the ending.
 *
 * AIDEV-NOTE: while the VPN is silent, refuses the token or answers anything but a list (an object, a blank 200), the
 * last names stay answered: a poll that got no list writes nothing, says so in the log, and leaves the group alone. A
 * device whose label is a network's, {@code way-in}'s, or another device's gets no name (never
 * first-wins), and the VPN's page says which and why; a network is refused a device's label the other way round. A
 * device's label is the first label of its {@code dns_label} (NetBird's own DNS-safe name), else its name folded.
 *
 * AIDEV-NOTE: each server polls through the connection it holds, so two servers holding the connection generate the
 * same names from the same VPN, each in its own private zone: no copy, no transfer, nobody waiting on another.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VpnDeviceNames {

    /** Why a device got no name. */
    public record Unnamed(@NonNull String device, @NonNull String label, @NonNull String reason) {
    }

    /** The names a poll found and the devices it could not name. */
    record Named(@NonNull Map<String, String> names, @NonNull List<Unnamed> unnamed) {
    }

    private static volatile List<Unnamed> unnamed = List.of();
    private static volatile List<String> asked = List.of();

    private VpnDeviceNames() {
    }

    /**
     * One poll: the listener on the VPN address follows the interface, the devices' names follow the VPN's list, the
     * VPN's rule for the ending follows the servers answering it, and the rule for the sites follows the sites a
     * reached local network answers ({@link VpnSiteNames#tellVpn}). Nothing is asked while no connection is set.
     */
    public static @Nullable Microcopy poll() {
        return pollRound().failure();
    }

    public record Poll(boolean published, @Nullable Microcopy failure) {
    }

    public static @NonNull Poll pollRound() {
        VpnDnsListener.follow();
        Row askedConnection = VpnConnections.stored();
        if (askedConnection == null) {
            return new Poll(false, null);
        }
        List<?> peers = devices(askedConnection);
        if (peers == null) {
            return new Poll(false, HohenheimMicrocopy.VPN.of("vpn_poll_failed"));
        }
        Named named = namesOf(peers);
        synchronized (VpnNameserverGroup.WRITES) {
            if (!VpnConnections.sameConnection(askedConnection, VpnConnections.stored())) {
                return new Poll(false, null);
            }
            publish(named.names());
            unnamed = named.unnamed();
            tell();
            VpnSiteNames.tellVpn();
            List<Microcopy> failures = new ArrayList<>();
            Microcopy bind = VpnDnsListener.startupFailure();
            if (bind != null) {
                failures.add(bind);
            }
            for (VpnNameserverGroup.Kept kept : VpnNameserverGroup.KEPT) {
                Microcopy trouble = kept.troubleLine();
                if (trouble != null) {
                    failures.add(trouble);
                }
            }
            return new Poll(true, failures.isEmpty() ? null : Microcopy.list(failures));
        }
    }

    static void forget() {
        GeneratedDnsRecords.removeAll(owned());
        asked = List.of();
        unnamed = List.of();
        VpnNameserverGroup.PRIVATE_NAMES.off();
    }

    /**
     * Tells the VPN which servers answer the ending now in force: at once on a changed label, and on every poll.
     * Only the master does (or a server no other manages); a linked server never writes the group.
     *
     * AIDEV-NOTE: nothing at all is written to the VPN unless the connection's switch is on AND a real zone carries
     * the private names' label (the people running a live VPN's rule, 2026-12-06): never for the fallback ending, so a
     * plain deploy changes DNS on no device. Off, a group Hohenheim made stays until the switch's save deletes it.
     * The switch is read under the group's lock, which that save holds while it deletes and stores.
     */
    public static void tellVpn() {
        synchronized (VpnNameserverGroup.WRITES) {
            tell();
        }
    }

    private static void tell() {
        String ending = PrivateNames.labelledEnding();
        if (!VpnConnections.sendsPrivateNames() || ending == null || MasterReach.masterDoes()) {
            asked = List.of();
            VpnNameserverGroup.PRIVATE_NAMES.off();
            return;
        }
        List<String> answering = new ArrayList<>();
        String own = VpnDnsListener.answersOn();
        if (own != null) {
            answering.add(own);
        }
        for (Row server : LinkedServers.all()) {
            String where = server.get(LinkedServerModel.VPN_DNS);
            // The rule is read by everyone on the VPN, so it holds nothing of a server kept to chosen people; one that
            // lets this server only look writes a rule of its own.
            if (where != null && LinkedServers.roleOf(server) == LinkRole.MANAGES && !ServerSight.kept(server)
                    && !MasterReach.onlyLooksAt(server) && LinkState.of(server) != LinkState.NOT_ANSWERING) {
                answering.add(where);
            }
        }
        try {
            asked = VpnConnections.call(api -> VpnNameserverGroup.keepInStep(api, ending, answering));
            VpnNameserverGroup.PRIVATE_NAMES.inStep();
        } catch (Violations refused) {
            VpnNameserverGroup.PRIVATE_NAMES.refused(refused);
        }
    }

    /** @return the VPN's list of devices, null (said in the log) when it answered none */
    private static @Nullable List<?> devices(@NonNull Row connection) {
        try {
            return VpnConnections.call(connection, api -> api.getList("/peers"));
        } catch (Violations silent) {
            Blast.log("VPN: the devices could not be read; their last names stay:", silent.getMessage());
            return null;
        }
    }

    /** @return the names a list of devices gives and the devices it cannot name */
    static @NonNull Named namesOf(@NonNull List<?> list) {
        Map<String, String> wanted = new LinkedHashMap<>();
        Map<String, String> deviceOf = new LinkedHashMap<>();
        List<Unnamed> refused = new ArrayList<>();
        Set<String> doubled = new HashSet<>();
        Set<String> networks = new HashSet<>();
        for (Row network : Models.get(NetworkModel.class).find().all()) {
            networks.add(network.get(NetworkModel.LABEL));
        }
        for (Object each : list) {
            if (!(each instanceof Map<?, ?> peer) || !(peer.get("ip") instanceof String ip)
                    || !(IpRanges.parseLiteral(ip) instanceof byte[] parsed) || parsed.length != 4) {
                continue;
            }
            String device = peer.get("name") instanceof String name ? name : ip;
            String label = labelOf(peer);
            if (label == null) {
                continue;
            }
            if (networks.contains(label) || PrivateNames.WAY_IN.equals(label)) {
                refused.add(new Unnamed(device, label, PrivateNames.WAY_IN.equals(label) ? "vpn_device_unnamed_way_in"
                    : "vpn_device_unnamed_network"));
            } else if (wanted.containsKey(label) || doubled.contains(label)) {
                doubled.add(label);
                String first = deviceOf.remove(label);
                wanted.remove(label);
                if (first != null) {
                    refused.add(new Unnamed(first, label, "vpn_device_unnamed_twice"));
                }
                refused.add(new Unnamed(device, label, "vpn_device_unnamed_twice"));
            } else {
                wanted.put(label, ip);
                deviceOf.put(label, device);
            }
        }
        return new Named(wanted, List.copyOf(refused));
    }

    private static @Nullable String labelOf(@NonNull Map<?, ?> peer) {
        if (peer.get("dns_label") instanceof String dns && !dns.isBlank()) {
            String first = dns.strip();
            int dot = first.indexOf('.');
            String label = OwnNetworks.labelOf(dot < 0 ? first : first.substring(0, dot));
            if (label != null) {
                return label;
            }
        }
        return peer.get("name") instanceof String name ? OwnNetworks.labelOf(name) : null;
    }

    /** Writes the devices' names into the private zone of the ending now in force: these, and no other. */
    static void publish(@NonNull Map<String, String> names) {
        int zoneId = OwnNetworks.insideZone(PrivateNames.ending()).get(DnsZoneModel.ID);
        GeneratedDnsRecords.keepAddresses(ATTRIBUTION, zoneId, names, owned(), "the devices' names");
    }

    /** Writes the devices' names again under the ending now in force, from the names they have: a changed ending. */
    public static void carry() {
        synchronized (VpnNameserverGroup.WRITES) {
            List<Row> rows = owned();
            if (rows.isEmpty()) return;
            Map<String, String> names = new LinkedHashMap<>();
            for (Row row : rows) {
                names.put(row.get(DnsRecordModel.NAME), row.get(DnsRecordModel.VALUE));
            }
            publish(names);
        }
    }

    /** @return whether a device of the VPN is named by this label now */
    public static boolean isDevice(@NonNull String label) {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_VPN_DEVICE))
            .where(DnsRecordModel.NAME.eq(label)).first() != null;
    }

    /**
     * @return what the VPN's page and its read say of the devices' names: their ending and where they are answered,
     *         whether the VPN is told and which servers it sends those questions to, and each device that got no name
     *         with why
     */
    public static @NonNull List<Microcopy> lines() {
        List<Microcopy> lines = new ArrayList<>();
        String ending = PrivateNames.ending();
        String own = VpnDnsListener.answersOn();
        lines.add(own == null ? HohenheimMicrocopy.VPN.of("vpn_device_names_nowhere").withArg("ending", ending)
            : HohenheimMicrocopy.VPN.of("vpn_device_names_here").withArg("ending", ending)
                .withArg("address", own));
        String labelled = PrivateNames.labelledEnding();
        if (!VpnConnections.sendsPrivateNames()) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_names_not_sent"));
        } else if (labelled == null) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_names_sent_no_label"));
        } else if (asked.isEmpty()) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_names_sent_none_told").withArg("ending", labelled));
        } else {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_device_names_asked").withArg("ending", labelled)
                .withArg("servers", String.join(", ", asked)));
        }
        Microcopy trouble = VpnNameserverGroup.PRIVATE_NAMES.troubleLine();
        if (trouble != null) {
            lines.add(trouble);
        }
        Microcopy renamed = VpnNameserverGroup.PRIVATE_NAMES.renamedLine();
        if (renamed != null) {
            lines.add(renamed);
        }
        for (Unnamed each : unnamed) {
            lines.add(HohenheimMicrocopy.VPN.of(each.reason()).withArg("device", each.device())
                .withArg("name", each.label()));
        }
        return lines;
    }

    private static final GeneratedDnsRecords.Attribution ATTRIBUTION = new GeneratedDnsRecords.Attribution(
        GeneratedDnsRecords.SOURCE_VPN_DEVICE, VpnConnectionModel.MODEL_ID.toString(), VpnConnectionModel.SINGLETON_ID);

    private static @NonNull List<Row> owned() {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_VPN_DEVICE)).all();
    }
}
