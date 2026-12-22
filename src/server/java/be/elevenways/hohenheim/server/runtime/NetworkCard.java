package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.ControllerScope;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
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
 * AIDEV-NOTE: built by OwnNetworks from the member rows at every create and handed over with every change of a card, so
 * a driver never reads a row (a resolved spec carries none); the card
 * that takes the way out is the guest's main card, every other one is an extra card that never becomes its default
 * route. An extra card has a name of its own inside an Incus guest ({@link #guestName}), which the guest's own network
 * configuration names (IncusGuestCards), so it is the same at every start.
 *
 * AIDEV-NOTE: only a MANAGED card ({@link #managed}, the member row's fact) is named inside the guest and set up there.
 * A card made before Hohenheim set cards up keeps its device as the daemon holds it (eth1 and the like, which a hand
 * configuration inside the guest names): renaming it would take the card away from that configuration.
 *
 * @param bridge        the Linux bridge, {@code h<id>-<controller token>}, also the Incus guest's device name
 * @param dockerNetwork the Docker network over the bridge
 * @param address       the member's fixed IPv4 address
 * @param gateway       the network's own address on the bridge, which answers its names
 * @param prefixLength  the length of the network's block, {@code 24} for a /24
 * @param domain        the names the network's own address answers, {@code lab.internal}
 * @param names         the network's whole names with their addresses, which a guest without systemd-resolved is
 *                      told in its hosts file
 * @param managed       whether Hohenheim names and sets the card up inside the guest (its member row says so)
 * @param takesWayOut   whether this card is the guest's connection
 * @param forwards      whether the card is its network's way out (the gateway of Through an app): it passes the
 *                      other members' packets with their addresses, so its own address is the one it is not held to
 * @param routes        the ranges its workload sends over this card beside the network's block: what the network
 *                      reaches over the VPN, through its way in; none for a card that is the workload's connection,
 *                      whose packets the server's own table routes (OwnNetworkState)
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record NetworkCard(@NonNull String bridge, @NonNull String dockerNetwork, @NonNull String address,
                          @NonNull String gateway, int prefixLength, @NonNull String domain,
                          @NonNull Map<String, String> names, boolean managed, boolean takesWayOut, boolean forwards,
                          @NonNull List<Route> routes) {

    public NetworkCard {
        names = Map.copyOf(names);
        routes = List.copyOf(routes);
    }

    /** A card its workload sends nothing over but the network's own block. */
    public NetworkCard(@NonNull String bridge, @NonNull String dockerNetwork, @NonNull String address,
                       @NonNull String gateway, int prefixLength, @NonNull String domain,
                       @NonNull Map<String, String> names, boolean managed, boolean takesWayOut, boolean forwards) {
        this(bridge, dockerNetwork, address, gateway, prefixLength, domain, names, managed, takesWayOut, forwards,
            List.of());
    }

    /**
     * One range a card's workload sends over it.
     *
     * @param range the range, {@code 10.47.0.0/16}
     * @param via   the address on the network it is sent through
     */
    public record Route(@NonNull String range, @NonNull String via) {
    }

    /** What an extra card's name inside a guest starts with, before its network's id in base 36. */
    public static final String GUEST_NAME_PREFIX = "hn";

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
     * @return the name an extra card has inside an Incus guest: {@code hn} and its network's id in base 36, so a
     *         guest on several networks names each apart and the kernel's 15 characters are never reached
     */
    public @NonNull String guestName() {
        return guestNameOf(this.networkId());
    }

    /** @return {@link #guestName} of a card on the network with that id */
    public static @NonNull String guestNameOf(int networkId) {
        return GUEST_NAME_PREFIX + Integer.toString(networkId, 36);
    }

    /** @return the id of the network whose card this is, read off its bridge */
    public int networkId() {
        Matcher match = BRIDGE.matcher(this.bridge);
        if (!match.matches()) {
            throw new IllegalStateException("not the bridge of a network of one's own: " + this.bridge);
        }
        return Integer.parseInt(match.group(1), 36);
    }

    /** @return this card, managed or not as {@code managed} says */
    public @NonNull NetworkCard withManaged(boolean managed) {
        return new NetworkCard(this.bridge, this.dockerNetwork, this.address, this.gateway, this.prefixLength,
            this.domain, this.names, managed, this.takesWayOut, this.forwards, this.routes);
    }

    /** @return the ranges its workload sends over it, in order */
    public @NonNull List<String> ranges() {
        return this.routes.stream().map(Route::range).toList();
    }

    /**
     * @return {@code cards} in their order, a range several of them lead to kept on the card of the oldest network
     *         alone: a workload holds one route to a range
     */
    static @NonNull List<NetworkCard> routedOnce(@NonNull List<NetworkCard> cards) {
        Map<String, NetworkCard> first = new LinkedHashMap<>();
        cards.stream().sorted(Comparator.comparing(NetworkCard::bridge))
            .forEach(card -> card.routes.forEach(route -> first.putIfAbsent(route.range(), card)));
        return cards.stream().map(card -> new NetworkCard(card.bridge, card.dockerNetwork, card.address, card.gateway,
            card.prefixLength, card.domain, card.names, card.managed, card.takesWayOut, card.forwards,
            card.routes.stream().filter(route -> first.get(route.range()) == card).toList())).toList();
    }

    /** @return whether Hohenheim sets this card up inside an Incus guest: a managed card beside its own connection */
    public boolean setUpInside() {
        return setsUpInside(this.managed, this.takesWayOut);
    }

    /** @return {@link #setUpInside} of a card with these two facts of its member row */
    private static boolean setsUpInside(boolean managed, boolean takesWayOut) {
        return managed && !takesWayOut;
    }

    /**
     * @return the name the card has inside its guest or container, {@link #guestName}, for a card Hohenheim sets up
     *         there; null for a guest's connection (its eth0) and an unmanaged card, which the daemon names
     */
    public @Nullable String nameInside() {
        return this.setUpInside() ? this.guestName() : null;
    }

    /** @return {@link #nameInside} of a member row's card on the network with that id, from the row's two facts */
    public static @Nullable String nameInsideOf(int networkId, boolean managed, boolean takesWayOut) {
        return setsUpInside(managed, takesWayOut) ? guestNameOf(networkId) : null;
    }

    /**
     * @return the whole names its own address has on its network ({@code deluge.vpn.internal}), sorted: what a Docker
     *         endpoint of the card carries as its aliases, so every Docker app on the network finds it by its name
     */
    public @NonNull List<String> ownNames() {
        List<String> own = new ArrayList<>();
        this.names.forEach((name, at) -> {
            if (at.equals(this.address)) {
                own.add(name);
            }
        });
        own.sort(null);
        return List.copyOf(own);
    }

    /**
     * The Incus device of this card: on the network's managed bridge at its fixed address, held to its own hardware
     * address and, unless it forwards, to its own IPv4 address, so no member sends as another or answers for the
     * network's gateway; a managed extra card carries its name inside the guest, the main card stays the guest's eth0.
     */
    public @NonNull Map<String, Object> incusDevice() {
        Map<String, Object> device = new LinkedHashMap<>();
        device.put("type", "nic");
        device.put("network", this.bridge);
        device.put("ipv4.address", this.address);
        device.put("security.mac_filtering", "true");
        device.put("security.ipv4_filtering", String.valueOf(!this.forwards));
        if (this.nameInside() != null) {
            device.put("name", this.nameInside());
        }
        return device;
    }
}
