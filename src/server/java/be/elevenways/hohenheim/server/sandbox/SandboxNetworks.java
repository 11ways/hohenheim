package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.protoblast.common.registry.KeyedRegistry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * THE registry of the networks a sandbox may be put on, by token; a token it does not hold is no network, refused as
 * one the app is not allowed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SandboxNetworks {

    private static final KeyedRegistry<String, SandboxNetwork> NETWORKS =
        KeyedRegistry.create(HohenheimIds.id("sandbox_network"));

    /**
     * No network at all: what every task sandbox is on. A system container has no egress-none of its own (its kind's
     * runtime is built per server with open egress, SystemContainerKind.runtimeFor), so no computer is put on it.
     */
    public static final SandboxNetwork NONE = register(new Fixed("none", null));

    /**
     * The internet through its server, the server, its local network and other apps blocked: an Incus guest hidden
     * behind the isolation ACL, whose egress rejects every private range (TenantNetworkRanges).
     */
    public static final SandboxNetwork INTERNET = register(new Fixed("internet", GuestNetworkMode.HIDDEN));

    private SandboxNetworks() {
    }

    private static @NonNull SandboxNetwork register(@NonNull SandboxNetwork network) {
        NETWORKS.add(network.token(), network);
        return network;
    }

    /** One of the fixed networks this build registers. */
    private record Fixed(@NonNull String token, @Nullable GuestNetworkMode guestMode) implements SandboxNetwork {
    }

    /** @return every network this build registers, in registration order */
    public static @NonNull List<SandboxNetwork> all() {
        return NETWORKS.registryEntries().stream().map(KeyedRegistry.Entry::value).toList();
    }

    /** @return the network of a token, null for none */
    public static @Nullable SandboxNetwork get(@Nullable String token) {
        return token == null ? null : NETWORKS.get(token);
    }

    /** @return a stored network token's member; null (every row made before networks) is {@link #NONE} */
    public static @Nullable SandboxNetwork of(@Nullable String stored) {
        return stored == null ? NONE : get(stored);
    }

    /**
     * The network a make puts its sandbox on.
     *
     * @param asked the make's {@code network}, null when it named none
     * @throws be.elevenways.zenit.common.refusal.DomainRefusal SANDBOX_INPUT_REFUSED for a network that is no text,
     *         SANDBOX_NETWORK_NOT_ALLOWED for one the tier cannot be put on or the budget does not grant, and for
     *         none named where the tier has no default the budget grants
     */
    public static @NonNull SandboxNetwork resolve(@NonNull SandboxTier tier, @Nullable Object asked,
                                                  @NonNull SandboxBudget budget) {
        if (asked != null && !(asked instanceof String)) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_network_shape", null);
        }
        SandboxNetwork network = asked == null ? tier.defaultNetwork(budget) : get((String) asked);
        if (network == null || !tier.networks().contains(network) || !tier.grants(budget, network)) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_NETWORK_NOT_ALLOWED, "sandbox_network_not_allowed",
                Map.of("network", asked == null ? "" : asked, "tier", tier.token()));
        }
        return network;
    }
}
