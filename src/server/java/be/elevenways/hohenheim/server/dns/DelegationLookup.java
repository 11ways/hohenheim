package be.elevenways.hohenheim.server.dns;

import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.xbill.DNS.Name;

import java.net.InetSocketAddress;
import java.util.List;

/**
 * How a delegation check finds the servers it must ask: the parent zone's nameservers and the addresses behind a
 * delegated NS name that came without glue. Production walks down from the root servers
 * ({@link SystemDelegationLookup}); a test points both at loopback listeners.
 */
public interface DelegationLookup {

    /** The lookup the certificate pre-check asks a name's own nameservers through; a test points it at loopback. */
    PlatformSeam<DelegationLookup> SEAM = PlatformSeam.withDefault(DelegationLookup.class,
        SystemDelegationLookup.INSTANCE);

    /**
     * @param within the time the whole question about the name has left; a step that finds it spent asks nothing more
     * @return the parent zone's authoritative nameservers for {@code zone}, or the servers of the zone holding it when
     *         it is no delegation; empty when the parent could not be found
     * @throws Exception naming what did not answer, when the walk to the parent found nothing that did
     */
    @NonNull List<InetSocketAddress> parentNameservers(@NonNull Name zone, Now.@NonNull Deadline within)
        throws Exception;

    /**
     * @param within the time the whole question has left
     * @return the addresses a delegated nameserver name resolves to, empty when it does not
     */
    @NonNull List<InetSocketAddress> addressesOf(@NonNull Name nameserver, Now.@NonNull Deadline within)
        throws Exception;

    /** @return the port a glue address is queried on */
    int nameserverPort();
}
