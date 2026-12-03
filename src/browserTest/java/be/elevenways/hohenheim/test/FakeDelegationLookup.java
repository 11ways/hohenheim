package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.dns.DelegationLookup;
import be.elevenways.protoblast.common.time.Now;
import org.xbill.DNS.Name;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A delegation lookup that answers from maps: every zone's parent is the servers it names, a glue address is queried
 * on one port (a loopback nameserver's), and a nameserver without glue resolves as the map says.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class FakeDelegationLookup implements DelegationLookup {

    /** The parent servers of every zone asked about. */
    public List<InetSocketAddress> parents = List.of();

    /** The addresses a nameserver without glue resolves to, by its name without the trailing dot. */
    public final Map<String, List<InetSocketAddress>> addresses = new HashMap<>();

    private final int port;

    /** @param port the port a glue address is queried on */
    public FakeDelegationLookup(int port) {
        this.port = port;
    }

    @Override
    public List<InetSocketAddress> parentNameservers(Name zone, Now.Deadline within) {
        return this.parents;
    }

    @Override
    public List<InetSocketAddress> addressesOf(Name nameserver, Now.Deadline within) {
        return this.addresses.getOrDefault(nameserver.toString(true), List.of());
    }

    @Override
    public int nameserverPort() {
        return this.port;
    }
}
