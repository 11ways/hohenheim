package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * Optional driver capability (the {@link StatsStreamSupport} shape): the addresses a running guest holds, read from
 * the daemon, for a workload that is an addressable system rather than a published port.
 */
public interface GuestAddressSupport {

    /**
     * One network interface of the guest and its routable addresses (loopback and link-local left out).
     *
     * @param network the daemon network the interface is attached to (the host parent of a NIC on the local
     *                network), or empty when the daemon names none
     * @param primary whether it is the workload's main NIC, the one a guest on the local network is reached on
     */
    record GuestInterface(@NonNull String name, @NonNull String network, @NonNull List<String> addresses,
                          boolean primary) {}

    /**
     * What the daemon reports of a running guest right now.
     *
     * @param interfaces its interfaces; empty when the workload is not running
     * @param silent     whether its own system reports nothing to the daemon (a virtual machine no guest agent answers
     *                   for): its addresses are then only what its network's leases know, and whether its system came
     *                   up at all is not known
     */
    record GuestReport(@NonNull List<GuestInterface> interfaces, boolean silent) {
        public GuestReport {
            interfaces = List.copyOf(interfaces);
        }
    }

    /**
     * The guest as the daemon reports it right now.
     *
     * @param timeoutMs how long the daemon may take, so a page that asks is never held by an unreachable host
     * @throws IOException when the daemon cannot be asked
     */
    @NonNull GuestReport guestAddresses(@NonNull String handle, long timeoutMs) throws IOException;

    /**
     * The guest's main card as its definition holds it: what a frame the server's bridge passes to that card is
     * addressed to (PortReach), and how it is plugged in.
     *
     * @param hardwareAddress the address its definition pins or the daemon minted, null for none yet
     * @param nicType         how it joins its parent ({@code bridged}, {@code macvlan}), null for a managed network
     * @param parent          the host device it is plugged into, null for a managed network
     */
    record MainCard(@Nullable String hardwareAddress, @Nullable String nicType, @Nullable String parent) {}

    /**
     * @return the guest's main card, null when the definition holds none (the workload was never made)
     * @throws IOException when the daemon cannot be asked
     */
    @Nullable MainCard mainCard(@NonNull String handle) throws IOException;
}
