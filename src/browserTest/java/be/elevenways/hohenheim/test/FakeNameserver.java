package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.dns.AxfrResponder;
import be.elevenways.hohenheim.server.dns.DnsResponder;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.DClass;
import org.xbill.DNS.NSRecord;
import org.xbill.DNS.Name;
import org.xbill.DNS.Record;
import org.xbill.DNS.SOARecord;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A detached nameserver on a loopback address whose zone content can be swapped between steps: a parent delegating a
 * child zone, or a zone's own server answering its names authoritatively.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class FakeNameserver {

    private final DnsZoneStore store = DnsZoneStore.createDetached();
    private final DnsServer server;
    private final String host;

    private FakeNameserver(String host, int port) throws Exception {
        this.host = host;
        this.server = new DnsServer(new DnsResponder(this.store),
            new AxfrResponder(this.store, (zone, requested) -> null));
        this.server.start(host, port);
    }

    /** @return a server on 127.0.0.1, on a free port, serving nothing yet */
    public static FakeNameserver started() throws Exception {
        return new FakeNameserver("127.0.0.1", 0);
    }

    /** @return a server on another loopback address and the given port, as a zone's second nameserver is */
    public static FakeNameserver startedOn(String host, int port) throws Exception {
        return new FakeNameserver(host, port);
    }

    /** A server answering {@code origin} authoritatively at the given serial. */
    public static FakeNameserver serving(String origin, long serial) throws Exception {
        FakeNameserver fake = started();
        fake.serve(origin, serial);
        return fake;
    }

    /** A parent-zone server delegating {@code child} to the given NS names (value = glue A, or null). */
    public static FakeNameserver parent(String parentOrigin, String child, Map<String, String> delegation)
            throws Exception {
        FakeNameserver fake = started();
        fake.delegate(parentOrigin, child, delegation);
        return fake;
    }

    public void serve(String origin, long serial) throws Exception {
        this.serveAddresses(origin, serial, Map.of("www." + origin, "198.51.100.20"));
    }

    /** Serves {@code origin} at the serial with one A record per name, the name its full spelling. */
    public void serveAddresses(String origin, long serial, Map<String, String> addresses) throws Exception {
        Name originName = Name.fromString(origin + ".");
        List<Record> records = new ArrayList<>();
        records.add(new SOARecord(originName, DClass.IN, 3600,
            Name.fromString("ns1." + origin + "."), Name.fromString("hostmaster." + origin + "."),
            serial, 7200, 3600, 1209600, 300));
        records.add(new NSRecord(originName, DClass.IN, 3600, Name.fromString("ns1." + origin + ".")));
        for (Map.Entry<String, String> address : addresses.entrySet()) {
            records.add(new ARecord(Name.fromString(address.getKey() + "."), DClass.IN, 3600,
                InetAddress.getByName(address.getValue())));
        }
        this.store.injectPrimarySnapshot(DnsZoneStore.snapshotFromTransfer(9100, origin, records));
    }

    public void delegate(String parentOrigin, String child, Map<String, String> delegation) throws Exception {
        Name parentName = Name.fromString(parentOrigin + ".");
        Name childName = Name.fromString(child + ".");
        List<Record> records = new ArrayList<>();
        records.add(new SOARecord(parentName, DClass.IN, 3600,
            Name.fromString("a.parent.test."), Name.fromString("hostmaster.parent.test."),
            1, 7200, 3600, 1209600, 300));
        records.add(new NSRecord(parentName, DClass.IN, 3600, Name.fromString("a.parent.test.")));
        for (Map.Entry<String, String> entry : delegation.entrySet()) {
            Name ns = Name.fromString(entry.getKey() + ".");
            records.add(new NSRecord(childName, DClass.IN, 3600, ns));
            if (entry.getValue() != null) {
                records.add(new ARecord(ns, DClass.IN, 3600, InetAddress.getByName(entry.getValue())));
            }
        }
        this.store.injectPrimarySnapshot(DnsZoneStore.snapshotFromTransfer(9200, parentOrigin, records));
    }

    public int port() {
        return this.server.getUdpPort();
    }

    public InetSocketAddress address() {
        return new InetSocketAddress(this.host, port());
    }

    public void stop() {
        this.server.stop();
    }
}
