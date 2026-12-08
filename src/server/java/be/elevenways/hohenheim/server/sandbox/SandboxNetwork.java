package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.instance.GuestNetworkMode;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A network a sandbox is put on: a member of {@link SandboxNetworks}, stored on the sandbox by its token.
 *
 * AIDEV-NOTE: the seam of named networks: an operator's network of an app is a member answering its own code, looked
 * up by SandboxNetworks.get; this build registers only the two fixed ones.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface SandboxNetwork {

    /** @return the token a sandbox row stores and the API names */
    @NonNull String token();

    /**
     * @return the network mode a computer's system container is made with to be on this network, its isolation the
     *         daemon's own (IncusNetworkPolicy); null when no system container can be put on it
     */
    @Nullable GuestNetworkMode guestMode();
}
