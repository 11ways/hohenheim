package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.dns.DelegationLookup;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A zone whose own nameserver says where its names point, with the local host declaring a public address: what the
 * certificate pre-check asks before an order, on loopback.
 *
 * AIDEV-NOTE: an order Hohenheim places by itself needs the name's nameservers to answer this host's address
 * (OrderPreCheck), so a journey whose new address gets its certificate declares an address and points its names at it
 * here. The previous lookup and public addresses come back on close.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PointedNames implements AutoCloseable {

    private final String zone;
    private final String declared;
    private final FakeNameserver nameserver;
    private final FakeNameserver parent;
    private final DelegationLookup lookupWas;
    private final String ipv4Was;
    private final String ipv6Was;
    private long serial = 1;

    /**
     * @param zone     the zone the names are in, delegated to its one nameserver on 127.0.0.1
     * @param declared the public IPv4 address the local host declares
     */
    public PointedNames(String zone, String declared) throws Exception {
        this.zone = zone;
        this.declared = declared;
        Row local = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
        this.ipv4Was = local.get(HostModel.PUBLIC_IPV4);
        this.ipv6Was = local.get(HostModel.PUBLIC_IPV6);
        local.set(HostModel.PUBLIC_IPV4, declared);
        local.set(HostModel.PUBLIC_IPV6, null);
        Models.get(HostModel.class).save(local);
        this.nameserver = FakeNameserver.started();
        this.parent = FakeNameserver.parent(zone.substring(zone.lastIndexOf('.') + 1), zone,
            Map.of("ns1." + zone, "127.0.0.1"));
        FakeDelegationLookup lookup = new FakeDelegationLookup(this.nameserver.port());
        lookup.parents = List.of(this.parent.address());
        this.lookupWas = DelegationLookup.SEAM.installed();
        DelegationLookup.SEAM.install(lookup);
    }

    /** Serves the zone with these names pointing at this host's declared address and the others where given. */
    public void point(List<String> here, Map<String, String> elsewhere) throws Exception {
        Map<String, String> addresses = new HashMap<>(elsewhere);
        for (String name : here) addresses.put(name, this.declared);
        this.nameserver.serveAddresses(this.zone, ++this.serial, addresses);
    }

    @Override
    public void close() {
        DelegationLookup.SEAM.restoreInstalled(this.lookupWas);
        this.nameserver.stop();
        this.parent.stop();
        Row local = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
        local.set(HostModel.PUBLIC_IPV4, this.ipv4Was);
        local.set(HostModel.PUBLIC_IPV6, this.ipv6Was);
        Models.get(HostModel.class).save(local);
    }
}
