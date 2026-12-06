package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.ControllerScope;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One card a workload has on a network of one's own: the Linux bridge an Incus guest's card sits on, the Docker
 * network laid over that bridge a container joins, its fixed address there, the network's own address (its gateway
 * and name server) and whether it takes the network's way out.
 *
 * AIDEV-NOTE: built by OwnNetworks from the member rows at every resolve, so a driver never reads a row; the card
 * that takes the way out is the guest's main card, every other one is an extra card that never becomes its default
 * route.
 *
 * @param bridge        the Linux bridge, {@code h<id>-<controller token>}, also the Incus guest's device name
 * @param dockerNetwork the Docker network over the bridge
 * @param address       the member's fixed IPv4 address
 * @param gateway       the network's own address on the bridge, which answers its names
 * @param takesWayOut   whether this card is the guest's connection
 * @param forwards      whether the card is its network's way out (the gateway of Through an app): it passes the
 *                      other members' packets with their addresses, so its own address is the one it is not held to
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record NetworkCard(@NonNull String bridge, @NonNull String dockerNetwork, @NonNull String address,
                          @NonNull String gateway, boolean takesWayOut, boolean forwards) {

    /**
     * The marker a network's bridge starts with: {@code h}, the id in base 36 padded to six, then the controller
     * token; 15 characters for every id, the kernel's interface-name limit.
     */
    public static final String BRIDGE_PREFIX = "h";

    /** How many base-36 digits a bridge gives the network id: enough for every positive int. */
    private static final int BRIDGE_ID_DIGITS = 6;

    /** The marker of the Docker network laid over a network's bridge: {@code <controller scope>-ownnet-<id>}. */
    private static final String DOCKER_NETWORK_MARKER = "ownnet-";

    private static final Pattern BRIDGE = Pattern.compile("^" + BRIDGE_PREFIX + "([0-9a-z]{" + BRIDGE_ID_DIGITS
        + "})([0-9a-z]+)$");

    private static final Pattern OWN_DOCKER_NETWORK = Pattern.compile("^" + DOCKER_NETWORK_MARKER + "[0-9]+$");

    /** @return the card that takes its network's way out, or null when the guest keeps its own */
    public static @Nullable NetworkCard mainOf(@NonNull List<NetworkCard> cards) {
        for (NetworkCard card : cards) {
            if (card.takesWayOut()) {
                return card;
            }
        }
        return null;
    }

    /** @return the bridge of the network with that id on this controller, always 15 characters */
    public static @NonNull String bridgeOf(int networkId) {
        if (networkId <= 0) {
            throw new IllegalArgumentException("a network id is positive, not " + networkId);
        }
        String digits = Integer.toString(networkId, 36);
        return BRIDGE_PREFIX + "0".repeat(BRIDGE_ID_DIGITS - digits.length()) + digits + ControllerIdentity.token();
    }

    /** @return the Docker network laid over the bridge of the network with that id on this controller */
    public static @NonNull String dockerNetworkOf(int networkId) {
        return ControllerScope.scoped(DOCKER_NETWORK_MARKER + networkId);
    }

    /**
     * @return whether a Docker network's name is one laid over a network of one's own, of any controller, as
     *         {@link #isOwnBridge} reads a bridge's: read off its shape, never off this controller's identity
     */
    public static boolean isOwnDockerNetwork(@Nullable Object name) {
        ControllerScope.SharedScoped scoped = name instanceof String text ? ControllerScope.parseShared(text) : null;
        return scoped != null && OWN_DOCKER_NETWORK.matcher(scoped.suffix()).matches();
    }

    /** @return whether a Linux bridge's name is a network of one's own's, of any controller */
    public static boolean isOwnBridge(@Nullable Object name) {
        if (!(name instanceof String text)) {
            return false;
        }
        Matcher match = BRIDGE.matcher(text);
        return match.matches() && ControllerScope.isTokenShaped(match.group(2));
    }

    /**
     * @return whether an Incus device is a card on a network of one's own: a nic on a managed network whose bridge is
     *         one, which the network's host rules isolate instead of an ACL on the card
     */
    public static boolean isOwnCard(@Nullable Object device) {
        return device instanceof Map<?, ?> map && "nic".equals(String.valueOf(map.get("type")))
            && isOwnBridge(map.get("network"));
    }

    /**
     * The Incus device of this card: on the network's managed bridge at its fixed address, held to its own hardware
     * address and, unless it forwards, to its own IPv4 address, so no member sends as another or answers for the
     * network's gateway.
     */
    public @NonNull Map<String, Object> incusDevice() {
        Map<String, Object> device = new LinkedHashMap<>();
        device.put("type", "nic");
        device.put("network", this.bridge);
        device.put("ipv4.address", this.address);
        device.put("security.mac_filtering", "true");
        device.put("security.ipv4_filtering", String.valueOf(!this.forwards));
        return device;
    }
}
