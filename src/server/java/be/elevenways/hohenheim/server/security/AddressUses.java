package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.security.AddressUse;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.DeliveryNetworks;
import be.elevenways.spamservice.client.Reputation;
import be.elevenways.spamservice.client.SpamserviceClient;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Who comes through an address: this server's own list of delivery networks first ({@link #NETWORKS}), then what the
 * spam service's published lists say of relay and VPN exits.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
interface AddressUses {

    /** @return what is known in memory of an address without a prefix, null for nothing */
    @Nullable AddressUse known(@NonNull String address);

    /** @return {@link #known}, else what the spam service says; may take seconds. Null when it cannot be said now */
    @Nullable AddressUse ask(@NonNull String address);

    /**
     * @return whether there is somebody to ask, so a null answer means only that nothing was said now; true as well
     *         while the chosen spam service is not reached yet, as right after this server's own start
     */
    default boolean isConnected() {
        return false;
    }

    /** How long the spam service is left alone after a question it did not answer. */
    Duration UNANSWERED = Duration.ofMinutes(1);

    /** Nothing is known of any address. */
    AddressUses UNKNOWN = new AddressUses() {
        @Override
        public @Nullable AddressUse known(@NonNull String address) {
            return null;
        }

        @Override
        public @Nullable AddressUse ask(@NonNull String address) {
            return null;
        }
    };

    /**
     * The delivery networks' servers, known from the first moment on; fetched anew where the firewall enforces bans
     * ({@link BanService#refreshDeliveryNetworks}).
     */
    DeliveryNetworks NETWORKS = new DeliveryNetworks(() -> DataDirectory.resolve("delivery-networks.txt"));

    /** The lists of this installation. */
    AddressUses PUBLISHED = new AddressUses() {

        /** Until when nobody is asked about, after a question without an answer: every ban waits for this one. */
        private final AtomicLong pausedUntil = new AtomicLong();

        @Override
        public boolean isConnected() {
            return SpamserviceConnection.get().client() != null || SpamserviceConnection.isChosen();
        }

        @Override
        public @Nullable AddressUse known(@NonNull String address) {
            return NETWORKS.holds(IpLiterals.parse(address)) ? AddressUse.DELIVERY_NETWORK : null;
        }

        @Override
        public @Nullable AddressUse ask(@NonNull String address) {
            AddressUse known = this.known(address);
            SpamserviceClient client = known == null && Now.millis() >= this.pausedUntil.get()
                ? SpamserviceConnection.get().client() : null;
            Reputation reputation = client == null ? null : client.reputation(address);
            if (client != null && reputation == null) {
                this.pausedUntil.set(Now.millis() + UNANSWERED.toMillis());
            }
            Boolean exit = reputation == null ? null : reputation.sharedExit();
            if (exit == null) {
                return known;
            }
            return exit ? AddressUse.SHARED_EXIT : AddressUse.ONE_VISITOR;
        }
    };
}
