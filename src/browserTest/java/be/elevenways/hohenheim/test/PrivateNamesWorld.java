package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.server.dns.DnsResponder;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.network.OwnNetworkMachine;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.hohenheim.server.runtime.GuestCardOutcome;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.Section;
import org.xbill.DNS.Type;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The private names' world, alike in this JVM and in a forked server: a real zone carrying the label, a network of
 * one's own with one app on it (its machine a quiet applier), and a question asked of one side of the store.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PrivateNamesWorld {

    /** A machine that takes every network and uses no block: the names are this world's subject, not the bridge. */
    private static final OwnNetworks.Applier QUIET = new OwnNetworks.Applier() {
        @Override
        public void apply(@NonNull OwnNetworkState state, @NonNull OwnNetworkMachine machine) {
        }

        @Override
        public void remove(int networkId, @NonNull OwnNetworkMachine machine) {
        }

        @Override
        public @NonNull List<NetworkSubnets.Used> used(@NonNull OwnNetworkMachine machine) {
            return List.of();
        }

        @Override
        public @NonNull GuestCardOutcome changeCard(int instanceId, @Nullable NetworkCard was,
                                                    @Nullable NetworkCard now, @NonNull List<NetworkCard> after) {
            return GuestCardOutcome.NONE;
        }
    };

    private PrivateNamesWorld() {
    }

    /** @return the id of a new enabled primary zone with this origin, its private names under {@code label} */
    public static int realZone(@NonNull String origin, @Nullable String label) {
        Row zone = Models.get(DnsZoneModel.class).createEmptyRow();
        zone.set(DnsZoneModel.ORIGIN, origin);
        zone.set(DnsZoneModel.ENABLED, true);
        zone.set(DnsZoneModel.PRIVATE_NAMES, label);
        Models.get(DnsZoneModel.class).save(zone);
        return zone.get(DnsZoneModel.ID);
    }

    /** Writes a record an operator would into a zone, answered at once. */
    public static void record(int zoneId, @NonNull String name, @NonNull String type, @NonNull String value) {
        Row row = Models.get(DnsRecordModel.class).createEmptyRow();
        row.set(DnsRecordModel.ZONE_ID, zoneId);
        row.set(DnsRecordModel.NAME, name);
        row.set(DnsRecordModel.TYPE, type);
        row.set(DnsRecordModel.VALUE, value);
        row.set(DnsRecordModel.ENABLED, true);
        Models.get(DnsRecordModel.class).save(row);
        DnsZoneStore.INSTANCE.bumpSerialAndReload(zoneId);
    }

    /** @return the id of an issued certificate holding these names, renewed by itself */
    public static int certificate(@NonNull String names) {
        Row cert = Models.get(CertificateModel.class).createEmptyRow();
        cert.set(CertificateModel.NICE_NAME, "v2-" + names);
        cert.set(CertificateModel.DOMAIN_NAMES_TEXT, names);
        cert.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
        cert.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        cert.set(CertificateModel.AUTO_RENEW, true);
        cert.set(CertificateModel.EXPIRES_ON, Now.instant().plus(Duration.ofDays(30)));
        Models.get(CertificateModel.class).save(cert);
        return cert.get(CertificateModel.ID);
    }

    /**
     * Makes a network on an Incus server of its own with one app on it, written through a quiet machine.
     *
     * @return the member's full name and address, as {@code <name> <address>}
     */
    public static @NonNull String network(@NonNull String name, @NonNull String member) {
        OwnNetworks.overrideForTest(QUIET);
        FakeNativeDaemons.register();
        int host = HostFixtures.admittedIncusHost("v2-" + name + "-host");
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, "v2-" + name + "-" + member);
        app.set(InstanceModel.KIND, FakeNativeDaemons.nativeKind().toString());
        app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image")));
        app.set(InstanceModel.HOST_ID, host);
        Models.get(InstanceModel.class).save(app);
        Row network = Models.get(NetworkModel.class).createEmptyRow();
        network.set(NetworkModel.SERVER_ID, host);
        network.set(NetworkModel.NAME, name);
        Models.get(NetworkModel.class).save(network);
        Row row = Models.get(NetworkMemberModel.class).createEmptyRow();
        row.set(NetworkMemberModel.NETWORK_ID, network.get(NetworkModel.ID));
        row.set(NetworkMemberModel.INSTANCE_ID, app.get(InstanceModel.ID));
        row.set(NetworkMemberModel.LABEL, member);
        Models.get(NetworkMemberModel.class).save(row);
        return member + "." + network.get(NetworkModel.LABEL) + "." + PrivateNames.ending() + " "
            + row.get(NetworkMemberModel.ADDRESS);
    }

    /** Takes the network of this name away with its apps and server, and its machine's applier back. */
    public static void removeNetwork(@NonNull String name) {
        Row network = Models.get(NetworkModel.class).find().where(NetworkModel.NAME.eq(name)).first();
        if (network != null) {
            int id = network.get(NetworkModel.ID);
            for (Row member : Models.get(NetworkMemberModel.class).findOf(id)) {
                Models.get(NetworkMemberModel.class).delete(member.get(NetworkMemberModel.ID));
                HardDeletes.byId(Models.get(InstanceModel.class), member.get(NetworkMemberModel.INSTANCE_ID));
            }
            Models.get(NetworkModel.class).delete(id);
        }
        Row host = Models.get(HostModel.class).findByName("v2-" + name + "-host");
        if (host != null) {
            HardDeletes.byId(Models.get(HostModel.class), host.get(HostModel.ID));
        }
        OwnNetworks.overrideForTest(null);
    }

    /** Takes every device name away, as their own generated rows are taken. */
    public static void forgetDeviceNames() {
        GeneratedDnsRecords.removeAll(Models.get(DnsRecordModel.class).find().noCache()
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_VPN_DEVICE)).all());
    }

    /** @return the names the VPN's devices hold now, sorted, as {@code name=address} */
    public static @NonNull List<String> deviceNames() {
        TreeSet<String> names = new TreeSet<>();
        for (Row row : Models.get(DnsRecordModel.class).find().noCache()
                .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_VPN_DEVICE)).all()) {
            names.add(row.get(DnsRecordModel.NAME) + "=" + row.get(DnsRecordModel.VALUE));
        }
        return new ArrayList<>(names);
    }

    /**
     * Asks one side of this server's store, as its listener would.
     *
     * @param side {@code public}, {@code inside} or {@code devices}
     * @return {@code <RCODE> <answers or ->}, the answers' data sorted and comma-joined
     */
    public static @NonNull String dig(@NonNull String name, @NonNull String type, @NonNull String side)
            throws Exception {
        DnsZoneStore store = DnsZoneStore.INSTANCE;
        store.reload();
        DnsResponder.Lookup lookup = switch (side) {
            case "public" -> store::findZoneFor;
            case "inside" -> store::findInsideZoneFor;
            case "devices" -> store::findDeviceZoneFor;
            default -> throw new IllegalArgumentException("no side " + side);
        };
        Message query = Message.newQuery(Record.newRecord(Name.fromString(name + "."), Type.value(type), DClass.IN));
        Message response = new DnsResponder(lookup).respond(query);
        return answerOf(response);
    }

    /** @return a response as {@code <RCODE> <answers or ->} */
    public static @NonNull String answerOf(@Nullable Message response) {
        if (response == null) {
            return "none -";
        }
        TreeSet<String> answers = new TreeSet<>();
        for (Record record : response.getSection(Section.ANSWER)) {
            answers.add(Type.string(record.getType()) + ":" + record.rdataToString());
        }
        return Rcode.string(response.getRcode()) + " " + (answers.isEmpty() ? "-" : String.join(",", answers));
    }
}
