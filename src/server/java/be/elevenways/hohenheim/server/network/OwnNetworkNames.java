package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.net.IpLiterals;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The names added by hand to a network of one's own (board FO162 screen 2, "More names"): judged on their write, kept
 * as address rows of the inside zone beside its apps' names, so the network's own name service answers them.
 *
 * AIDEV-NOTE: a name is a bare label only and becomes {@code <label>.<network label>.<ending>}: it rides the bridge's
 * existing forward of the network's part of the ending to the inside listener, so adding one changes nothing in the
 * bridge's name service and restarts nothing. Not this wave: a whole name of one's own outside the ending, which would
 * need a forward line for exactly that name in OwnNetworkState.dnsmasqLines (a changed raw.dnsmasq restarts the
 * bridge's dnsmasq) and an answer from the inside listener outside its zone; such a name is refused in words here.
 *
 * AIDEV-NOTE: an app that keeps its own way out (a card Hohenheim writes /etc/hosts lines into, hostNames) does not ask
 * the bridge and so does not get these names; only the apps asking the network's name service do.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class OwnNetworkNames {

    private static final String DOOMED = "hohenheim.network-name.doomed";

    private OwnNetworkNames() {
    }

    /** Installs the judge and the hooks keeping the zone; called by OwnNetworks.install. */
    static void install() {
        NetworkNameModel.SCHEMA.addBeforeValidateHook(OwnNetworkNames::beforeWrite);
        NetworkNameModel.SCHEMA.addAfterSaveHook(OwnNetworkNames::afterSave);
        NetworkNameModel.SCHEMA.addBeforeRemoveHook(OwnNetworkNames::beforeRemove);
        NetworkNameModel.SCHEMA.addAfterRemoveHook(OwnNetworkNames::afterRemove);
    }

    /** @return the labels added to the network, which its apps' names may not take */
    static @NonNull Set<String> labelsOf(int networkId) {
        Set<String> labels = new HashSet<>();
        for (Row row : Models.get(NetworkNameModel.class).findOfNetworks(List.of(networkId))) {
            labels.add(row.get(NetworkNameModel.NAME));
        }
        return labels;
    }

    /**
     * Keeps the network's added names as address rows of the inside zone, each {@code <label>.<network label>} there.
     *
     * @param zoneId the inside zone of the ending in force
     */
    static void publish(@NonNull OwnNetworkState state, int zoneId) {
        Map<String, String> wanted = new LinkedHashMap<>();
        for (Row row : Models.get(NetworkNameModel.class).findOfNetworks(List.of(state.networkId()))) {
            wanted.put(row.get(NetworkNameModel.NAME) + "." + state.label(), row.get(NetworkNameModel.ADDRESS));
        }
        GeneratedDnsRecords.keepAddresses(attributionOf(state.networkId()), zoneId, wanted,
            ownedRows(state.networkId()), "the added names of network " + state.name());
    }

    /** Takes a removed network's added names out of the inside zone; its rows go with it (CASCADE). */
    static void remove(int networkId) {
        GeneratedDnsRecords.removeAll(ownedRows(networkId));
    }

    private static @NonNull List<Row> ownedRows(int networkId) {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_NETWORK_NAME))
            .where(DnsRecordModel.GENERATED_FOR_MODEL.eq(NetworkModel.MODEL_ID.toString()))
            .where(DnsRecordModel.GENERATED_FOR_ID.eq(networkId))
            .all();
    }

    private static GeneratedDnsRecords.@NonNull Attribution attributionOf(int networkId) {
        return new GeneratedDnsRecords.Attribution(GeneratedDnsRecords.SOURCE_NETWORK_NAME,
            NetworkModel.MODEL_ID.toString(), networkId);
    }

    /** @return the whole name an added label answers on a network of one's own: {@code <label>.<network>.<ending>} */
    static @NonNull String wholeOf(@Nullable String typed, @NonNull String networkLabel) {
        return labelOf(typed) + "." + networkLabel + "." + OwnNetworks.ending();
    }

    /** @return a label as typed, as the judge keeps it */
    private static @NonNull String labelOf(@Nullable String typed) {
        return Objects.requireNonNullElse(typed, "").strip().toLowerCase(Locale.ROOT);
    }

    /**
     * The words of an added name on a network of one's own that lost a race to the network's unique index.
     *
     * @return the check's refusal, null for a duplicate of another index
     */
    public static @Nullable Violations lostRace(@NonNull DuplicateKeyException lost, @NonNull Row network,
                                                @Nullable Object typed) {
        return AddedNames.lostRace(lost, false, wholeOf(typed == null ? null : String.valueOf(typed),
            network.get(NetworkModel.LABEL)));
    }

    /**
     * Judges a name added to a network of one's own: its network fixed, a bare label no app, the way in or another
     * added name has in the inside zone, and an IPv4 address a machine answers at; a row of a local network is
     * LocalNetworks' to judge.
     */
    private static void beforeWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        Row stored = StoredRows.of(Models.get(NetworkNameModel.class), row);
        Integer networkId = row.afterWrite(NetworkNameModel.NETWORK_ID, stored);
        if (networkId == null) {
            return;
        }
        Row network = Models.get(NetworkModel.class).findById(networkId);
        if (network == null || row.afterWrite(NetworkNameModel.LOCAL_NETWORK_ID, stored) != null
                || stored != null && row.changes(NetworkNameModel.NETWORK_ID, stored)) {
            throw Violations.ofField(NetworkNameModel.NETWORK_ID.getName(), networkId,
                HohenheimMicrocopy.VIOLATIONS.of("added_name_no_network"));
        }
        String label = labelOf(row.afterWrite(NetworkNameModel.NAME, stored));
        String domain = network.get(NetworkModel.LABEL) + "." + OwnNetworks.ending();
        if (label.contains(".")) {
            throw Violations.ofField(NetworkNameModel.NAME.getName(), label,
                HohenheimMicrocopy.VIOLATIONS.of("added_name_whole").withArg("name", label)
                    .withArg("domain", domain));
        }
        if (!LocalNetworks.LABEL.matcher(label).matches()) {
            throw Violations.ofField(NetworkNameModel.NAME.getName(), label,
                HohenheimMicrocopy.VIOLATIONS.of("added_name_invalid").withArg("name", label));
        }
        row.set(NetworkNameModel.NAME, label);
        String address = Objects.requireNonNullElse(row.afterWrite(NetworkNameModel.ADDRESS, stored), "").strip();
        if (!IpLiterals.isIpv4(address)) {
            throw Violations.ofField(NetworkNameModel.ADDRESS.getName(), address,
                HohenheimMicrocopy.VIOLATIONS.of("added_name_address_invalid").withArg("address", address));
        }
        byte[] parsed = Objects.requireNonNull(IpRanges.parseLiteral(address));
        // A name may point outside its network; never at no machine: the unspecified address, a broadcast to all, a
        // loopback, a multicast group or a link-local address.
        if (IpRanges.format(parsed).equals("0.0.0.0") || IpRanges.matchesAny(IpRanges.LIMITED_BROADCAST, parsed)
                || IpRanges.matchesAny(IpRanges.LOOPBACK, parsed) || IpRanges.matchesAny(IpRanges.MULTICAST, parsed)
                || IpRanges.matchesAny(IpRanges.LINK_LOCAL_V4, parsed)) {
            throw Violations.ofField(NetworkNameModel.ADDRESS.getName(), address,
                HohenheimMicrocopy.VIOLATIONS.of("added_name_address_no_machine").withArg("address", address));
        }
        row.set(NetworkNameModel.ADDRESS, IpRanges.format(parsed));
        Set<String> apps = new HashSet<>();
        for (Row member : Models.get(NetworkMemberModel.class).findOf(networkId)) {
            apps.add(member.get(NetworkMemberModel.LABEL));
        }
        String whole = wholeOf(label, network.get(NetworkModel.LABEL));
        if (apps.contains(label) || PrivateNames.WAY_IN.equals(label)) {
            throw Violations.ofField(NetworkNameModel.NAME.getName(), label,
                HohenheimMicrocopy.VIOLATIONS.of("added_name_is_app").withArg("name", whole));
        }
        AddedNames.requireFree(row, whole);
    }

    private static void afterSave(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        Integer networkId = row == null ? null : row.get(NetworkNameModel.NETWORK_ID);
        Row network = networkId == null ? null : Models.get(NetworkModel.class).findById(networkId);
        if (network != null) {
            OwnNetworks.publishNames(network);
        }
    }

    private static void beforeRemove(@NonNull RemoveFromDatasource context) {
        Set<Integer> networks = new LinkedHashSet<>();
        context.eachDoomedRow(row -> {
            if (row.get(NetworkNameModel.NETWORK_ID) instanceof Integer networkId) {
                networks.add(networkId);
            }
        });
        if (!networks.isEmpty()) {
            context.setAttribute(DOOMED, List.copyOf(networks));
        }
    }

    private static void afterRemove(@NonNull RemoveFromDatasource context) {
        if (!(context.getAttribute(DOOMED) instanceof List<?> networks)) {
            return;
        }
        for (Object each : networks) {
            Row network = each instanceof Integer id ? Models.get(NetworkModel.class).findById(id) : null;
            if (network != null) {
                OwnNetworks.publishNames(network);
            }
        }
    }
}
