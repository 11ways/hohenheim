package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.ports.PortFrom;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.incus.IncusLanParent;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.PortPublications;
import be.elevenways.hohenheim.server.runtime.GuestAddressSupport;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * THE way who may reach an app reaches the kernel of its server: a port that lets in only its server's local network
 * or these addresses ({@link PortFrom}) drops every other source before the port is forwarded to the app, and a
 * workload on the local network whose switch is on ({@link ListedPort#ONLY_LISTED}) takes only what its list lets in.
 *
 * AIDEV-NOTE: ONE writer of these rules, the workload policy applier (WorkloadNetworkPolicy), in two chains per app:
 * a prerouting chain on the server's own ports, which holds for a Docker app and an Incus guest alike because both
 * forward a published port by destination NAT after it, and a bridge-family chain on the frames the server's bridge
 * passes to a guest's card. A rule only OPENS: anything that reaches the app another way (a link, a network of one's
 * own) is untouched, and a port that names no sources stays open to anyone.
 *
 * AIDEV-NOTE: a card on the local network through macvlan never crosses the server's bridge or its inet hooks, so no
 * rule of the server can narrow it: the switch refuses such a card by name. Measured on daystrom 2026-12-06.
 *
 * AIDEV-NOTE: the rules are written before the app starts and before a running container takes new ports, so a
 * filtered port is never forwarded unfiltered; a server restarted forgets them while Incus may start its guests by
 * itself, so the Incus isolation sweep re-reads every app's chains ({@link #sweep}) as it does a network's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PortReach {

    /** The first rule of every chain: the replies and the rest of a connection already let in. */
    static final String ESTABLISHED = "ct state established,related accept";

    /**
     * The second rules of a port chain: the server itself on its loopback address, the way Hohenheim's readiness
     * probe of a published port and the server's own clients reach it.
     *
     * AIDEV-NOTE: a connection to 127.0.0.1 passes prerouting on the loopback with a loopback source, which no port's
     * sources name; without these a port letting in only its local network dropped the readiness probe, and every app
     * made from a template with such a port never started (the Kerberos KDC's, Daystrom 2026-12-06). Only the loopback
     * DESTINATION: a packet to one of the server's other addresses that arrives on the loopback is judged by its
     * source like any other.
     */
    static final List<String> ITSELF = List.of("iifname \"lo\" ip daddr 127.0.0.1 accept",
        "iifname \"lo\" ip6 daddr ::1 accept");

    private PortReach() {
    }

    // -- the rules --------------------------------------------------------------

    /**
     * The prerouting rules of an app's claimed publications: per port that names sources, an accept per source and a
     * drop for every other one; empty when no port names any.
     *
     * @param local the blocks of the server's local network, for a port letting it in
     * @throws IllegalStateException for a port naming sources without a host port claimed (a deploy claims first)
     */
    public static @NonNull List<String> reachRules(@NonNull List<PortPublication> publications,
                                                   @NonNull List<String> local) {
        List<String> rules = new ArrayList<>();
        for (PortPublication publication : publications) {
            if (publication.from() == null) {
                continue;
            }
            Integer host = publication.preallocatedPort() != null ? publication.preallocatedPort()
                : publication.declaredHostPort();
            if (host == null) {
                throw new IllegalStateException("port " + publication.containerPort() + " names who may reach it"
                    + " but holds no host port");
            }
            String ports = host + (publication.lastPort() == null ? "" : "-" + (host + publication.portCount() - 1));
            String match = "fib daddr type local " + publication.protocol() + " dport " + ports;
            for (String source : sources(publication.from(), local)) {
                rules.add(match + " " + family(source) + " saddr " + source + " accept");
            }
            rules.add(match + " drop");
        }
        if (!rules.isEmpty()) {
            rules.addAll(0, ITSELF);
            rules.addFirst(ESTABLISHED);
        }
        return List.copyOf(rules);
    }

    /**
     * The bridge rules of a card whose list is the only way in: the replies to what it opened, its DHCP answers, an
     * accept per listed port and source, and a drop of every other new connection to it.
     *
     * AIDEV-NOTE: the DHCP answer is let in by its ports, because a lease's offer answers a broadcast and the kernel
     * never reads it as a reply (measured on daystrom 2026-12-06: dropped, the guest took no address). Address
     * resolution and neighbour discovery start no tracked connection, so the last rule never drops them.
     *
     * @param mac   the card's hardware address
     * @param local the blocks of the local network the card is on
     */
    public static @NonNull List<String> listedRules(@NonNull String mac, @NonNull List<ListedPort> listed,
                                                    @NonNull List<String> local) {
        String card = "ether daddr " + mac.toLowerCase(Locale.ROOT) + " ";
        List<String> rules = new ArrayList<>();
        rules.add(card + ESTABLISHED);
        rules.add(card + "udp sport 67 udp dport 68 accept");
        for (ListedPort port : listed) {
            String match = port.protocol() + " dport " + port.portText() + " accept";
            if (port.from() == null) {
                rules.add(card + match);
                continue;
            }
            for (String source : sources(port.from(), local)) {
                rules.add(card + family(source) + " saddr " + source + " " + match);
            }
        }
        rules.add(card + "ct state new drop");
        return List.copyOf(rules);
    }

    /** @return the addresses {@code from} lets in, the local network's blocks first */
    private static @NonNull List<String> sources(@NonNull PortFrom from, @NonNull List<String> local) {
        List<String> sources = new ArrayList<>();
        if (from.localNetwork()) {
            sources.addAll(local);
        }
        for (String address : from.addresses()) {
            if (!sources.contains(address)) {
                sources.add(address);
            }
        }
        return sources;
    }

    private static @NonNull String family(@NonNull String source) {
        return source.indexOf(':') >= 0 ? "ip6" : "ip";
    }

    // -- applying ---------------------------------------------------------------

    /** @return the key of an app's chains, the same on every start of it */
    public static @NonNull String keyOf(int instanceId) {
        return WorkloadNetworkPolicy.chainKey(ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId));
    }

    /**
     * Writes who may reach an app into its server's kernel, before it starts or takes new ports: its filtered ports'
     * chain and its listed chain, each removed when it has nothing to filter.
     *
     * @param spec the spec it starts from, its host ports claimed
     * @throws IOException when enforcement is off while it filters something, its server's routes or kernel cannot
     *                     be read, the switch is on for a card no rule of the server reaches, or nft refuses: the
     *                     app must not start with a port open to everyone
     */
    public static void apply(InstanceService.@NonNull Resolved resolved, int instanceId, @NonNull InstanceSpec spec)
            throws IOException {
        Row server = Models.get(HostModel.class).findById(resolved.serverId());
        if (server == null) {
            return;
        }
        String app = InstanceModel.nameOf(resolved.row());
        boolean filters = spec.publications().stream().anyMatch(publication -> publication.from() != null);
        Listed listed = listedOf(resolved);
        OwnNetworkMachine machine = OwnNetworkMachine.of(server);
        if (!filters && listed == null) {
            // Nothing to filter: a chain an earlier start wrote goes. A kernel Hohenheim cannot reach holds none, as
            // writing one needs it.
            if (machine.kernelReachable()) {
                machine.policy().removeReach(keyOf(instanceId));
            }
            return;
        }
        WorkloadNetworkPolicy policy = machine.policy();
        String key = keyOf(instanceId);
        Map<String, List<String>> local = new LinkedHashMap<>();
        if (filters) {
            policy.applyReach(app, key, reachRules(spec.publications(), localFor(machine, null, local,
                localAsked(spec.publications().stream().map(PortPublication::from).toList()))));
        }
        if (listed != null) {
            policy.applyListed(app, key, listedRules(listed.mac(), listed.ports(),
                localFor(machine, listed.parent(), local, localAsked(listed.ports().stream()
                    .map(ListedPort::from).toList()))));
        }
        if (!filters || listed == null) {
            // One of the two has nothing to filter: its chain, if an earlier start wrote it, goes.
            removeOne(policy, key, !filters);
        }
    }

    /** Removes an app's chains from its server's kernel; an unreachable or unenforced kernel holds none. */
    public static void remove(int instanceId, int serverId) throws IOException {
        Row server = Models.get(HostModel.class).findById(serverId);
        OwnNetworkMachine machine = server == null ? null : OwnNetworkMachine.of(server);
        if (machine != null && machine.kernelReachable()) {
            machine.policy().removeReach(keyOf(instanceId));
        }
    }

    private static void removeOne(@NonNull WorkloadNetworkPolicy policy, @NonNull String key, boolean reach)
            throws IOException {
        if (reach) {
            policy.removeReachChain(key);
        } else {
            policy.removeListedChain(key);
        }
    }

    /**
     * A card whose list is the only way in.
     *
     * @param parent the host bridge it is plugged into, whose blocks are its local network
     */
    private record Listed(@NonNull String mac, @Nullable String parent, @NonNull List<ListedPort> ports) {
    }

    /**
     * @return the app's card whose list is the only way in, null when its switch is off or it is not on the local
     *         network
     * @throws IOException when its card cannot be read, or is no bridged card (no rule of the server reaches it)
     */
    private static @Nullable Listed listedOf(InstanceService.@NonNull Resolved resolved) throws IOException {
        Map<String, Object> settings = InstanceModel.settingsOf(resolved.row());
        if (!ListedPort.onlyListed(settings) || GuestNetworkMode.of(settings) != GuestNetworkMode.LOCAL_NETWORK) {
            return null;
        }
        List<ListedPort> ports;
        try {
            ports = ListedPort.of(settings);
        } catch (Violations unspelled) {
            throw new IOException("REFUSED to let only what is listed reach '" + InstanceModel.nameOf(resolved.row())
                + "': " + unspelled.getMessage(), unspelled);
        }
        GuestAddressSupport.MainCard card = resolved.runtime() instanceof GuestAddressSupport support
            ? support.mainCard(resolved.spec().handle()) : null;
        if (card == null || card.hardwareAddress() == null
                || !IncusLanParent.NicType.BRIDGED.token().equals(card.nicType())) {
            throw new IOException("REFUSED to let only what is listed reach '" + InstanceModel.nameOf(resolved.row())
                + "': its card on the local network is not plugged into a bridge of its server (macvlan passes its"
                + " frames beside the server), so no rule of the server can stand between it and that network");
        }
        return new Listed(card.hardwareAddress(), card.parent(), ports);
    }

    /** @return whether any of these sources lets in the local network, whose blocks are then read */
    private static boolean localAsked(@NonNull List<@Nullable PortFrom> sources) {
        return sources.stream().anyMatch(from -> from != null && from.localNetwork());
    }

    /**
     * @return the local network's blocks by one device of the machine (null: the default route's), read once, and
     *         only when a source asks for them
     * @throws IOException when the routes cannot be read, or the device reaches no block, which would let no one in
     */
    private static @NonNull List<String> localFor(@NonNull OwnNetworkMachine machine, @Nullable String device,
                                                  @NonNull Map<String, List<String>> read, boolean asked)
            throws IOException {
        if (!asked) {
            return List.of();
        }
        String key = device == null ? "" : device;
        List<String> known = read.get(key);
        if (known == null) {
            known = NetworkSubnets.localNetworks(machine.shell(), device);
            read.put(key, known);
        }
        if (known.isEmpty()) {
            throw new IOException("the local network " + (device == null ? "of the server's default route"
                : "of " + device) + " holds no block a route reaches directly, so it cannot be let in");
        }
        return known;
    }

    // -- the sweep --------------------------------------------------------------

    /**
     * Sweeps every live app that filters who may reach it, as the network sweep sweeps a network: its chains read from
     * its server's kernel, written again when they diverge, the app stopped when they cannot be.
     *
     * @param stop stops one app that cannot be filtered, by its id
     */
    public static @NonNull List<OwnNetworks.Swept> sweep(@NonNull IntConsumer stop) {
        List<OwnNetworks.Swept> swept = new ArrayList<>();
        InstanceService service = new InstanceService();
        for (Row app : Models.get(InstanceModel.class).find()
                .where(InstanceModel.STATUS.in(InstanceModel.LIVE_GUEST_STATUSES)).all()) {
            int id = app.get(InstanceModel.ID);
            if (!filters(InstanceModel.settingsOf(app))) {
                continue;
            }
            String named = InstanceModel.nameOf(app) + " (" + id + ")";
            InstanceService.Resolved resolved;
            InstanceSpec spec;
            try {
                resolved = service.resolve(id);
                spec = PortPublications.heldSpec(resolved, id);
                if (enforced(resolved, id, spec)) {
                    swept.add(new OwnNetworks.Swept(named, true, List.of(named), List.of(), List.of(), List.of()));
                    continue;
                }
            } catch (IOException | RuntimeException unreadable) {
                // An unreadable kernel or record is "unverifiable", never "open": nothing is stopped for it.
                swept.add(new OwnNetworks.Swept(named, false, List.of(), List.of(), List.of(),
                    List.of(named + ": " + unreadable.getMessage())));
                continue;
            }
            try {
                apply(resolved, id, spec);
                swept.add(new OwnNetworks.Swept(named, true, List.of(), List.of(named), List.of(), List.of()));
            } catch (IOException | RuntimeException unrepairable) {
                List<String> errors = new ArrayList<>(List.of(named + ": " + unrepairable.getMessage()));
                List<String> stopped = new ArrayList<>();
                try {
                    stop.accept(id);
                    stopped.add(named);
                } catch (RuntimeException stopFailed) {
                    errors.add(named + ": could not stop an app whose ports are open to everyone: "
                        + stopFailed.getMessage());
                }
                swept.add(new OwnNetworks.Swept(named, true, List.of(), List.of(), List.copyOf(stopped),
                    List.copyOf(errors)));
            }
        }
        return List.copyOf(swept);
    }

    /** @return whether an app's settings filter who may reach it, read without judging their spelling */
    static boolean filters(@NonNull Map<String, Object> settings) {
        if (ListedPort.onlyListed(settings) && GuestNetworkMode.of(settings) == GuestNetworkMode.LOCAL_NETWORK) {
            return true;
        }
        if (!(settings.get(PublishedPort.FIELD) instanceof Map<?, ?> ports)) {
            return false;
        }
        for (Object spec : ports.values()) {
            if (spec != null && spec.toString().contains(PortFrom.SEPARATOR.trim())) {
                return true;
            }
        }
        return false;
    }

    /** @return whether the kernel carries exactly the chains {@link #apply} would write now */
    private static boolean enforced(InstanceService.@NonNull Resolved resolved, int instanceId,
                                    @NonNull InstanceSpec spec) throws IOException {
        Row server = Models.get(HostModel.class).findById(resolved.serverId());
        if (server == null) {
            return true;
        }
        OwnNetworkMachine machine = OwnNetworkMachine.of(server);
        WorkloadNetworkPolicy policy = machine.policy();
        String app = InstanceModel.nameOf(resolved.row());
        String key = keyOf(instanceId);
        Map<String, List<String>> local = new LinkedHashMap<>();
        boolean filters = spec.publications().stream().anyMatch(publication -> publication.from() != null);
        if (filters && !policy.isEnforcedReach(app, key,
                reachRules(spec.publications(), localFor(machine, null, local,
                    localAsked(spec.publications().stream().map(PortPublication::from).toList()))))) {
            return false;
        }
        Listed listed = listedOf(resolved);
        return listed == null || policy.isEnforcedListed(app, key, listedRules(listed.mac(), listed.ports(),
            localFor(machine, listed.parent(), local, localAsked(listed.ports().stream()
                .map(ListedPort::from).toList()))));
    }

    // -- what the Network tab lists ---------------------------------------------

    /**
     * One port rule as an app's Network tab lists it under "Who may reach it".
     *
     * @param key       unique among the app's rules
     * @param who       who may reach it
     * @param port      which of its ports
     * @param reachedAt what they connect to
     * @param name      the entry's name, which its Remove names
     * @param listed    whether it is an entry of the list of a workload on the local network, not a published port
     * @param run       whether it names a run of ports
     */
    public record Line(@NonNull String key, @NonNull Microcopy who, @NonNull Microcopy port,
                       @NonNull Microcopy reachedAt, @NonNull String name, boolean listed, boolean run) {
    }

    /**
     * @return the app's published ports reached from outside its server (anyone, its local network, these
     *         addresses) and, on the local network, its listed ports; a loopback port only its server reaches is none
     *         of them, and a spelling the deploy would refuse lists nothing
     */
    public static @NonNull List<Line> linesOf(@NonNull Row app, @NonNull String serverName,
                                              @Nullable String address) {
        Map<String, Object> settings = InstanceModel.settingsOf(app);
        List<Line> lines = new ArrayList<>();
        try {
            for (PublishedPort port : PublishedPort.of(settings)) {
                if (port.loopback()) {
                    continue;
                }
                Microcopy who = port.from() == null ? HohenheimMicrocopy.OWN_NETWORK.of("reach_who_anyone")
                    : port.from().who();
                Microcopy at = port.hostPort() == null ? HohenheimMicrocopy.OWN_NETWORK.of("reach_at_unclaimed")
                    : port.isRun() ? HohenheimMicrocopy.OWN_NETWORK.of("reach_at_run").withArg("server", serverName)
                        .withArg("first", String.valueOf(port.hostPort()))
                        .withArg("last", String.valueOf(port.lastPort()))
                    : HohenheimMicrocopy.OWN_NETWORK.of("reach_at").withArg("server", serverName)
                        .withArg("port", String.valueOf(port.hostPort()));
                lines.add(new Line("port:" + port.name(), who, portWords(port.containerText(), port.protocol()),
                    at, port.name(), false, port.isRun()));
            }
        } catch (Violations unspelled) {
            // A spelling the deploy refuses publishes nothing; the deploy says why.
        }
        if (GuestNetworkMode.of(settings) == GuestNetworkMode.LOCAL_NETWORK) {
            try {
                for (ListedPort port : ListedPort.of(settings)) {
                    lines.add(new Line("listed:" + port.name(), port.from() == null
                        ? HohenheimMicrocopy.OWN_NETWORK.of("reach_who_anyone") : port.from().who(),
                        portWords(port.portText(), port.protocol()),
                        address == null ? HohenheimMicrocopy.OWN_NETWORK.of("reach_at_own")
                            : HohenheimMicrocopy.OWN_NETWORK.of("reach_at").withArg("server", address)
                                .withArg("port", String.valueOf(port.port())),
                        port.name(), true, port.lastPort() != null));
                }
            } catch (Violations unspelled) {
                // As above: the start says why.
            }
        }
        return lines;
    }

    /** @return a port or run of an app in the reader's words, its kind said when it is not TCP */
    private static @NonNull Microcopy portWords(@NonNull String ports, @NonNull String protocol) {
        int dash = ports.indexOf('-');
        Microcopy words = dash > 0
            ? HohenheimMicrocopy.OWN_NETWORK.of("reach_port_run").withArg("first", ports.substring(0, dash))
                .withArg("last", ports.substring(dash + 1))
            : HohenheimMicrocopy.OWN_NETWORK.of("reach_port").withArg("port", ports);
        return PublishedPort.UDP.equals(protocol)
            ? HohenheimMicrocopy.OWN_NETWORK.of("reach_port_udp").withArg("ports", words) : words;
    }

    /** @return the names an app's settings use, published and listed, so a new entry takes a free one */
    public static @NonNull Set<String> namesOf(@NonNull Map<String, Object> settings) {
        Set<String> names = new HashSet<>();
        for (String field : List.of(PublishedPort.FIELD, ListedPort.FIELD)) {
            if (settings.get(field) instanceof Map<?, ?> map) {
                map.keySet().forEach(name -> names.add(String.valueOf(name)));
            }
        }
        return names;
    }
}
