package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.server.network.OwnNetworkMachine;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.runtime.GuestCardOutcome;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * A server's networks for a test whose subject is not the machine: nothing is written, and it uses the blocks a step
 * says.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class StillNetworkMachine implements OwnNetworks.Applier {

    /** What the machine is on itself. */
    public volatile List<NetworkSubnets.Used> used = List.of();

    /** Why it writes no network now, null while it does. */
    public volatile @Nullable String refusal;

    @Override
    public void apply(@NonNull OwnNetworkState state, @NonNull OwnNetworkMachine machine) throws IOException {
        String refused = this.refusal;
        if (refused != null) {
            throw new IOException(refused);
        }
    }

    @Override
    public void remove(int networkId, @NonNull OwnNetworkMachine machine) {
    }

    @Override
    public @NonNull List<NetworkSubnets.Used> used(@NonNull OwnNetworkMachine machine) {
        return this.used;
    }

    @Override
    public @NonNull GuestCardOutcome changeCard(int instanceId, @Nullable NetworkCard was, @Nullable NetworkCard now,
                                                @NonNull List<NetworkCard> after) {
        return GuestCardOutcome.NONE;
    }
}
