package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.HohenheimPrincipalKind;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SandboxAccessModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.security.WorkloadNetwork;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.MicrocopyKey;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.model.KeyedPrincipal;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.setting.SettingsRule;
import be.elevenways.zenit.server.http.Doors;
import be.elevenways.zenit.server.setting.ServerSettings;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * THE sandbox door: a listener of its own that serves the sandbox routes alone, on the local Docker daemon's default
 * bridge gateway at {@link HohenheimSettings.Sandboxes#DOOR_PORT}, to the app networks of this server whose app holds
 * a sandbox access row and a budget, and the one accept each such network's input chain carries towards it.
 *
 * AIDEV-NOTE: one address for every app, not each app network's own gateway: an app's network is its RELEASE's
 * (WorkloadNetworks, one per release), so its gateway moves with every deploy, while HOHENHEIM_URL is written on the
 * app once and baked into its release's fingerprint. The default bridge's gateway is the address Docker itself calls
 * host-gateway; it is an address of the host whether docker0 is up or down, so a container on any network of this
 * daemon reaches it through the host's input hook, where WorkloadNetworkPolicy's per-network chain decides.
 *
 * AIDEV-NOTE: three facts, one source. Which networks reach the door ({@link #reachPass}), which peers it answers
 * ({@link #admitsPeer}) and whether it listens at all ({@link #addresses}) are all read from the access rows of the
 * apps of this server that still have a budget: with no such app nothing listens, no chain carries an accept and no
 * app's address changes. An accept is written only while the door's listener really holds that address
 * ({@code Doors.listening}), so a port another program holds is never opened to the apps; and the door port can never be
 * a port Hohenheim serves itself ({@link #DOOR_PORT_FREE}). An app on a linked server keeps the main URL: its traffic
 * would leave its own host to reach this one, which the door does not serve (docs/paas-api.md).
 *
 * AIDEV-NOTE: what is published never goes back in time. Every reconcile takes a {@link #ticket} BEFORE it reads the
 * access rows, and a state read under an older ticket than the one published is dropped, so a slow reconcile never
 * overwrites a newer one; a network a pass admitted after a reconcile's read began is kept by that reconcile.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SandboxDoor {

    /** The door kind the sandbox routes join. */
    public static final Identifier KIND = HohenheimEndpoints.SANDBOX_DOOR;

    /** The local daemon's default bridge network, whose gateway the door listens on. */
    static final String BRIDGE = "bridge";

    private static final MicrocopyKey DOOR_PORT_TAKEN = HohenheimMicrocopy.VIOLATIONS.copy()
        .declareKey(SandboxDoor.class, "setting_sandbox_door_port_taken");

    /**
     * Refuses a door port Hohenheim serves itself: the panel's own listener, the proxy's HTTP and HTTPS ports, the DNS
     * listener, the inside DNS listener, the SFTP server and the published port window, each read from its own
     * setting, so a change of any of them is judged against the door's too.
     *
     * AIDEV-NOTE: declared here, on the server, because the panel's port is zenit's server setting, which the common
     * HohenheimSettings cannot read; it is registered when the door is installed, before any settings load.
     */
    static final SettingsRule DOOR_PORT_FREE = SettingsRule.named("hohenheim_sandboxes_door_port_free")
        .reads(HohenheimSettings.Sandboxes.DOOR_PORT, ServerSettings.Network.PORT, HohenheimSettings.Proxy.HTTP_PORT,
            HohenheimSettings.Proxy.HTTPS_PORT, HohenheimSettings.Dns.PORT, HohenheimSettings.Networks.INSIDE_DNS_PORT,
            HohenheimSettings.Sftp.PORT, HohenheimSettings.Instances.PUBLIC_PORT_FIRST,
            HohenheimSettings.Instances.PUBLIC_PORT_COUNT)
        .check(proposed -> {
            Integer door = proposed.get(HohenheimSettings.Sandboxes.DOOR_PORT);
            if (door == null) {
                return null;
            }
            for (SettingDefinition<Integer> own : List.of(ServerSettings.Network.PORT,
                    HohenheimSettings.Proxy.HTTP_PORT, HohenheimSettings.Proxy.HTTPS_PORT, HohenheimSettings.Dns.PORT,
                    HohenheimSettings.Networks.INSIDE_DNS_PORT, HohenheimSettings.Sftp.PORT)) {
                if (door.equals(proposed.get(own))) {
                    return "sandboxes.door_port " + door + " is " + own.getPath() + " as well";
                }
            }
            Integer first = proposed.get(HohenheimSettings.Instances.PUBLIC_PORT_FIRST);
            Integer count = proposed.get(HohenheimSettings.Instances.PUBLIC_PORT_COUNT);
            return first != null && count != null && door >= first && (long) door < (long) first + count
                ? "sandboxes.door_port " + door + " lies in the published port window " + first + " + " + count : null;
        })
        .says(DOOR_PORT_TAKEN.copy())
        .addTo(Zenit.SETTINGS_VALUES);

    /**
     * What the door answers now.
     *
     * @param listening   the addresses it listens on: one, or none
     * @param peers       by subnet, the networks it admits
     * @param apps        the apps of this server it serves
     * @param unaddressed whether such apps exist while the local daemon has no default bridge, so nothing listens
     */
    private record State(@NonNull Set<InetSocketAddress> listening, @NonNull Map<String, IpRanges.Range> peers,
                         @NonNull Set<Integer> apps, boolean unaddressed) {

        static final State NONE = new State(Set.of(), Map.of(), Set.of(), false);

        @NonNull State admitting(@NonNull String subnet, IpRanges.@NonNull Range range) {
            if (range.equals(this.peers.get(subnet))) {
                return this;
            }
            Map<String, IpRanges.Range> grown = new HashMap<>(this.peers);
            grown.put(subnet, range);
            return new State(this.listening, Map.copyOf(grown), this.apps, this.unaddressed);
        }
    }

    /** A network a pass admitted, with the last ticket handed out when it did. */
    private record Admission(IpRanges.@NonNull Range range, int appId, long after) {
    }

    private static volatile State state = State.NONE;

    /** The last ticket handed out, and the ticket of the state published; both guarded by the class. */
    private static long issued;
    private static long published;

    /** Networks passes admitted since the published read began, by subnet; guarded by the class. */
    private static final Map<String, Admission> ADMITTED = new HashMap<>();

    private static boolean installed;

    private SandboxDoor() {
    }

    /** Declares the door kind, listening nowhere until the first {@link #reconcile}; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        Doors.kind(KIND)
            .listeningOn(SandboxDoor::addresses)
            .admittingPeers(SandboxDoor::admitsPeer)
            .admitting(SandboxDoor::admitsPrincipal)
            .install();
    }

    /** @return a ticket to take before reading the access rows a {@link #reconcile(long, List)} publishes */
    public static synchronized long ticket() {
        return ++issued;
    }

    /** Reads every access row under a ticket of its own and reconciles the door with them. */
    public static void reconcile() {
        long ticket = ticket();
        List<Row> accesses;
        try {
            accesses = SandboxKeys.allAccesses();
        } catch (RuntimeException unread) {
            Blast.log("SANDBOX DOOR: its access rows could not be read, it stays as it was:", unread.getMessage());
            return;
        }
        reconcile(ticket, accesses);
    }

    /**
     * Reads which apps of this server hold sandboxes and which of their networks the daemon holds, then makes the
     * door listen accordingly, unless a reconcile that read later already published; with no access row it reads
     * nothing more and listens nowhere.
     *
     * @param ticket   the {@link #ticket} taken before {@code accesses} were read
     * @param accesses every access row, as the caller just read them
     */
    public static void reconcile(long ticket, @NonNull List<Row> accesses) {
        State next;
        try {
            next = read(accesses);
        } catch (IOException | RuntimeException unread) {
            // The door's state as it stands stays: an unreadable daemon is no reason to close it on every app.
            Blast.log("SANDBOX DOOR: its apps or networks could not be read, it stays as it was:",
                unread.getMessage());
            return;
        }
        boolean lostAddress;
        synchronized (SandboxDoor.class) {
            if (ticket < published) {
                return;
            }
            for (Iterator<Map.Entry<String, Admission>> it = ADMITTED.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Admission> admitted = it.next();
                if (admitted.getValue().after() < ticket) {
                    it.remove();
                } else if (!next.listening().isEmpty() && next.apps().contains(admitted.getValue().appId())) {
                    next = next.admitting(admitted.getKey(), admitted.getValue().range());
                }
            }
            lostAddress = next.unaddressed() && !state.unaddressed();
            state = next;
            published = ticket;
        }
        if (lostAddress) {
            Blast.log("SANDBOX DOOR: the local Docker daemon has no default bridge, so the door listens nowhere; the"
                + " apps of this server keep the address they hold");
        }
        if (installed) {
            Doors.reconcileListeners(KIND);
        }
    }

    /**
     * One pass's answer of which workload networks reach the door: at its first question about a network of ours it
     * reads the access rows (one statement, and nothing more when there are none), the apps they name and those apps'
     * releases (one statement each) and the bridge, then answers every network from that read.
     *
     * AIDEV-NOTE: a network reaches the door only while the door's listener holds the address now, and its subnet is
     * admitted at once, so a release deployed between two reconciles is answered.
     */
    public static @NonNull Function<WorkloadNetwork, @Nullable InetSocketAddress> reachPass() {
        return new Pass();
    }

    /**
     * The URL of the door on this server.
     *
     * @return null when the local daemon has no default bridge
     * @throws IOException when the local daemon cannot be read, so no answer is given
     */
    static @Nullable String url() throws IOException {
        InetSocketAddress door = doorAddress(new DockerClient());
        return door == null ? null : "http://" + door.getAddress().getHostAddress() + ":" + door.getPort();
    }

    /** @return whether {@code url} has the door's shape: plain HTTP to an IPv4 literal and a port, nothing more */
    static boolean isDoorUrl(@NonNull String url) {
        try {
            URI uri = new URI(url);
            return "http".equals(uri.getScheme()) && uri.getHost() != null && uri.getPort() > 0
                && (uri.getRawPath() == null || uri.getRawPath().isEmpty()) && uri.getRawQuery() == null
                && IpRanges.parseLiteral(uri.getHost()) instanceof byte[] literal && literal.length == 4;
        } catch (URISyntaxException notOne) {
            return false;
        }
    }

    /** @return whether apps of this server hold sandboxes while the local daemon has no default bridge */
    public static boolean unaddressed() {
        return state.unaddressed();
    }

    /** @return the addresses the door listens on now: one, or none while no app of this server holds sandboxes */
    static @NonNull Set<InetSocketAddress> addresses() {
        return state.listening();
    }

    /** @return whether a connection's own source address lies in a network the door admits */
    static boolean admitsPeer(@NonNull InetAddress peer) {
        byte[] address = IpRanges.parseLiteral(peer.getHostAddress());
        for (IpRanges.Range range : state.peers().values()) {
            if (range.matches(address)) {
                return true;
            }
        }
        return false;
    }

    /** @return whether a principal reads through the door: anonymous, for the route to refuse, or an app's key */
    static boolean admitsPrincipal(@Nullable Principal principal) {
        return principal == null || principal instanceof KeyedPrincipal keyed
            && keyed.reference().kind() == HohenheimPrincipalKind.APPLICATION;
    }

    /** @return whether the app runs on this controller's own daemon, the one the door listens beside */
    static boolean isLocal(@NonNull Row app) {
        return HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)) == HostModel.localHostId();
    }

    private static @NonNull State read(@NonNull List<Row> accesses) throws IOException {
        Set<Integer> apps = doorApps(accesses);
        if (apps.isEmpty()) {
            return State.NONE;
        }
        DockerClient docker = new DockerClient();
        InetSocketAddress door = doorAddress(docker);
        if (door == null) {
            return new State(Set.of(), Map.of(), Set.copyOf(apps), true);
        }
        return new State(Set.of(door), peersOf(docker, apps), Set.copyOf(apps), false);
    }

    /** @return the apps of this server the access rows name that may still use sandboxes; no read without a row */
    private static @NonNull Set<Integer> doorApps(@NonNull List<Row> accesses) {
        Set<Integer> apps = new LinkedHashSet<>();
        if (accesses.isEmpty()) {
            return apps;
        }
        Set<Integer> held = new LinkedHashSet<>();
        for (Row access : accesses) {
            held.add(access.get(SandboxAccessModel.INSTANCE_ID));
        }
        for (Row app : Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.in(held)).all()) {
            // An app whose withdrawal is still removing its sandboxes keeps its access row, never the door.
            if (isLocal(app) && SandboxKeys.allowed(app)) {
                apps.add(app.get(InstanceModel.ID));
            }
        }
        return apps;
    }

    /** @return the subnets of every network of this controller on the daemon whose owner belongs to one of the apps */
    private static @NonNull Map<String, IpRanges.Range> peersOf(@NonNull DockerClient docker, @NonNull Set<Integer> apps)
            throws IOException {
        Map<Integer, String> subnets = new HashMap<>();
        for (Object listed : docker.listNetworks()) {
            if (!(listed instanceof Map<?, ?> network)) {
                continue;
            }
            OwnerLabels.Owner owner = OwnerLabels.parse(network.get("Labels") instanceof Map<?, ?> labels
                ? labels : null);
            Integer instanceId = OwnerLabels.isOurs(owner) ? OwnerLabels.instanceIdOf(owner) : null;
            String subnet = instanceId == null ? null : ipv4SubnetOf(network);
            if (subnet != null) {
                subnets.put(instanceId, subnet);
            }
        }
        Map<String, IpRanges.Range> peers = new HashMap<>();
        if (subnets.isEmpty()) {
            return peers;
        }
        for (Row instance : Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.ID.in(new ArrayList<>(subnets.keySet()))).all()) {
            String subnet = subnets.get(instance.get(InstanceModel.ID));
            IpRanges.Range range = AccessRuleModel.parseNetwork(subnet);
            if (range != null && apps.contains(ApplicationReleases.linkOwnerOf(instance))) {
                peers.put(subnet, range);
            }
        }
        return Map.copyOf(peers);
    }

    /** @return the door's address: the daemon's default bridge gateway at the door port, null without one */
    private static @Nullable InetSocketAddress doorAddress(@NonNull DockerClient docker) throws IOException {
        Map<String, Object> bridge;
        try {
            bridge = docker.inspectNetwork(BRIDGE);
        } catch (DockerClient.ApiException absent) {
            if (absent.isNotFound()) {
                return null;
            }
            throw absent;
        }
        String gateway = null;
        if (bridge.get("IPAM") instanceof Map<?, ?> ipam && ipam.get("Config") instanceof List<?> configs) {
            for (Object entry : configs) {
                if (entry instanceof Map<?, ?> config && config.get("Gateway") instanceof String text
                        && IpRanges.parseLiteral(text) instanceof byte[] literal && literal.length == 4) {
                    gateway = text;
                    break;
                }
            }
        }
        if (gateway == null) {
            return null;
        }
        int port = Objects.requireNonNull(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.DOOR_PORT));
        return new InetSocketAddress(InetAddress.getByAddress(IpRanges.parseLiteral(gateway)), port);
    }

    /** @return whether the door's listener holds exactly {@code door} now on this server */
    private static boolean listensAt(@NonNull InetSocketAddress door) {
        for (Doors.Listening listening : Doors.listening(KIND)) {
            if (door.equals(listening.address()) && door.equals(listening.bound())) {
                return true;
            }
        }
        return false;
    }

    /** Admits a network a pass opened the door to, kept by a reconcile whose read began before it. */
    private static synchronized void admit(@NonNull String subnet, IpRanges.@NonNull Range range, int appId) {
        state = state.admitting(subnet, range);
        ADMITTED.put(subnet, new Admission(range, appId, issued));
    }

    private static @Nullable String ipv4SubnetOf(@NonNull Map<?, ?> network) {
        if (network.get("IPAM") instanceof Map<?, ?> ipam && ipam.get("Config") instanceof List<?> configs) {
            for (Object entry : configs) {
                if (entry instanceof Map<?, ?> config && config.get("Subnet") instanceof String subnet
                        && subnet.indexOf(':') < 0) {
                    return subnet;
                }
            }
        }
        return null;
    }

    /** One pass's read: which instances belong to an app the door serves, and the door's address if it listens. */
    private static final class Pass implements Function<WorkloadNetwork, @Nullable InetSocketAddress> {

        private boolean read;
        private @Nullable InetSocketAddress door;

        /** The app each instance of a door app belongs to: the app itself and every release generated for it. */
        private Map<Integer, Integer> appOf = Map.of();

        @Override
        public synchronized @Nullable InetSocketAddress apply(@NonNull WorkloadNetwork network) {
            OwnerLabels.Owner owner = network.owner();
            Integer instanceId = OwnerLabels.isOurs(owner) ? OwnerLabels.instanceIdOf(owner) : null;
            if (instanceId == null) {
                return null;
            }
            if (!this.read) {
                this.read = true;
                this.read();
            }
            Integer appId = this.door == null ? null : this.appOf.get(instanceId);
            IpRanges.Range range = appId == null ? null : AccessRuleModel.parseNetwork(network.ipv4Subnet());
            if (range == null) {
                return null;
            }
            admit(network.ipv4Subnet(), range, appId);
            return this.door;
        }

        private void read() {
            try {
                Set<Integer> apps = doorApps(SandboxKeys.allAccesses());
                if (apps.isEmpty()) {
                    return;
                }
                InetSocketAddress address = doorAddress(new DockerClient());
                if (address == null || !listensAt(address)) {
                    return;
                }
                Map<Integer, Integer> owned = new HashMap<>();
                for (int app : apps) {
                    owned.put(app, app);
                }
                for (Row release : Models.get(InstanceModel.class).find().noCache()
                        .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
                        .where(InstanceModel.GENERATED_FOR_ID.in(apps)).all()) {
                    owned.put(release.get(InstanceModel.ID), ApplicationReleases.linkOwnerOf(release));
                }
                this.appOf = owned;
                this.door = address;
            } catch (IOException | RuntimeException unread) {
                Blast.log("SANDBOX DOOR: which networks reach the door could not be read, so none does this pass:",
                    unread.getMessage());
            }
        }
    }
}
