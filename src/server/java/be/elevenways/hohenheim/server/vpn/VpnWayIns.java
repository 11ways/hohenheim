package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.zenit.common.task.TaskBatch;
import be.elevenways.hohenheim.server.network.OwnNetworkMachine;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.hohenheim.server.network.VpnRoutes;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static be.elevenways.hohenheim.server.vpn.NetbirdApi.body;
import static be.elevenways.hohenheim.server.vpn.NetbirdApi.madeId;

/**
 * THE one home of a network's way in to the VPN (design section 3, board FO154 screens 2, 3 and 6): for a network
 * ticked "Reachable over the VPN" while the VPN connection opens networks, a group, a setup key putting the way in
 * there, a VPN network leading to the block with the group as its masquerading router, a nameserver group sending the
 * network's names to its own address, and the way-in app ({@link VpnWayInKind}) at the block's way-in address;
 * unticked, switched off or removed, exactly those are deleted again, by the ids NetBird gave them.
 *
 * AIDEV-NOTE: nothing is ever asked of the VPN for a network that is not ticked and holds no id, nor for any network
 * while the connection does not open networks: a switch that is off sends nothing. Each object is Hohenheim's by the
 * id stored on its network (NetworkModel.vpnMade), never by its name, so an operator's object of the same name is
 * left alone, and one an operator deleted is made again by the next round. A setup key's key is shown by NetBird once:
 * it goes straight to the way in's secret variable, and a way in that is gone takes a new key, the old one deleted.
 * Who reaches the network is the operator's: Hohenheim makes no access policy for that, it reads the policies that lead
 * to the range ({@link #reachOf}).
 *
 * AIDEV-NOTE: the tick and what the network reaches over the VPN ({@link VpnReaches}) are independent and share one
 * group, key and app: those stand while either is asked. The VPN network, its router and the nameserver group are the
 * tick's alone; the policies from the group are the reach's alone. A changed list of ranges makes the app again.
 *
 * AIDEV-NOTE: rounds run one at a time on their own runner, after a tick's write commits, after the connection's
 * save and every minute (KeepVpnWayIns), under the VPN's one write lock (VpnNameserverGroup.WRITES), so a switch
 * turned off in a save never meets a round making what it deletes.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VpnWayIns {

    /** The attribution a way-in app is written under: its network owns it. */
    public static final String SOURCE = "vpn_way_in";

    /** Rounds run here, one at a time and coalesced. */
    private static final JobRunnerGroup.Member ROUNDS =
        RuntimeJobs.GROUP.member("vpn-way-ins", JobRunnerGroup.StopMode.DRAIN, 1);

    /** Whether a round is queued and has not started yet. */
    private static final AtomicBoolean QUEUED = new AtomicBoolean();

    /** What the last round read of who reaches each open network, by network id. */
    private static final Map<Integer, Reach> REACH = new ConcurrentHashMap<>();

    /**
     * Whether the VPN had each way in's device connected when the last round read it, by network id: false from its
     * deploy until a round finds it connected, absent while no round read it.
     */
    private static final Map<Integer, Boolean> CONNECTED = new ConcurrentHashMap<>();

    /**
     * When a running way in the VPN holds no device of is started again, by network id; absent while it holds one.
     *
     * AIDEV-NOTE: the VPN deletes a device away for ten minutes (its key is ephemeral), and a client that runs on
     * through that is refused for good: it asks for a sign-in and never enrols again, where one that starts does
     * (measured on NetBird 0.84.1).
     */
    private static final Map<Integer, Instant> AGAIN_AT = new ConcurrentHashMap<>();

    /** How long a way in that runs has to enrol before a round starts it again. */
    private static final Duration ENROLS_WITHIN = Duration.ofSeconds(45);

    /** How long after that start the next one waits, while the VPN still holds no device of it. */
    private static final Duration STARTED_AGAIN_AFTER = Duration.ofMinutes(5);

    /**
     * The networks whose way in the last round could not keep, by id, each with why in words, empty where the failure
     * has none a person may read; the server's log has it then.
     */
    private static final Map<Integer, Optional<Microcopy>> FAILED = new ConcurrentHashMap<>();

    /** How many device names a page shows before "and N more". */
    public static final int NAMES_SHOWN = 2;

    private static volatile boolean installed;

    private static volatile @Nullable String managementForTest;

    /** What a way in's workload is deployed and destroyed through: its server's, unless a test's journey stands in. */
    public interface Workloads {

        /** Deploys the way in's workload as its row declares it. */
        void deploy(int instanceId);

        /** Destroys the way in: its workload, what it keeps of itself, its variables and its row. */
        void destroy(int instanceId);
    }

    private static final Workloads INSTANCES = new Workloads() {
        @Override
        public void deploy(int instanceId) {
            new InstanceService().deploy(instanceId);
        }

        @Override
        public void destroy(int instanceId) {
            new InstanceService().destroyWithData(instanceId);
        }
    };

    private static volatile @Nullable Workloads workloadsForTest;

    /**
     * Who the VPN lets reach a network: the groups of the access policies leading to its range, their devices
     * (the way in's own left out), and the first of their names.
     */
    public record Reach(@NonNull List<String> groups, int devices, @NonNull List<String> names) {
    }

    private VpnWayIns() {
    }

    /** Installs the network rows' hooks; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        NetworkModel.SCHEMA.addBeforeValidateHook(VpnWayIns::beforeNetworkWrite);
        NetworkModel.SCHEMA.addAfterSaveHook(VpnWayIns::afterNetworkSave);
        NetworkModel.SCHEMA.addBeforeRemoveHook(VpnWayIns::beforeNetworkRemove);
    }

    /** @param management the address a way in signs in at instead of the connection's, null for the connection's */
    public static void overrideManagementForTest(@Nullable String management) {
        managementForTest = management;
    }

    /** @param workloads what way ins are deployed and destroyed through, null for their servers */
    public static void overrideWorkloadsForTest(@Nullable Workloads workloads) {
        workloadsForTest = workloads;
    }

    /** @return the address a NetBird client of Hohenheim's signs in at: the connection's, unless a test's stands in */
    static @NonNull String management(@NonNull Row connection) {
        return Objects.requireNonNullElse(managementForTest,
            String.valueOf((Object) connection.get(VpnConnectionModel.ADDRESS)));
    }

    private static @NonNull Workloads workloads() {
        Workloads standIn = workloadsForTest;
        return standIn != null ? standIn : INSTANCES;
    }

    // -- what the rest of Hohenheim reads ----------------------------------------------------------------------------

    /** @return the network a way-in app is the way in of, null for any other app or none */
    public static @Nullable Integer networkOfWayIn(@Nullable Row instance) {
        if (instance == null || !VpnWayInKind.ID.toString().equals(instance.get(InstanceModel.KIND))
                || !NetworkModel.MODEL_ID.toString().equals(instance.get(InstanceModel.GENERATED_FOR_MODEL))) {
            return null;
        }
        return instance.get(InstanceModel.GENERATED_FOR_ID);
    }

    /** @return the instance id of a network's way in, null while it has none */
    public static @Nullable Integer wayInOf(int networkId) {
        Row instance = wayInRow(networkId);
        return instance == null ? null : instance.get(InstanceModel.ID);
    }

    /** {@link #wayInOf} for many networks, read in one statement; a network without a way in is absent. */
    public static @NonNull Map<Integer, Integer> wayInsOf(@NonNull Collection<Integer> networkIds) {
        Map<Integer, Integer> wayIns = new HashMap<>();
        OwnedInstances.soleOwnedAmong(NetworkModel.MODEL_ID, networkIds).forEach((networkId, owned) -> {
            if (isWayIn(owned)) wayIns.put(networkId, owned.get(InstanceModel.ID));
        });
        return wayIns;
    }

    /** @return who the last round found reaching an open network, null while none read it */
    public static @Nullable Reach reachOf(int networkId) {
        return REACH.get(networkId);
    }

    /** @return whether the stored connection opens ticked networks to the VPN; false while none is stored */
    public static boolean opensNetworks() {
        Row row = VpnConnections.stored();
        return row != null && Boolean.TRUE.equals(row.get(VpnConnectionModel.OPEN_NETWORKS));
    }

    /** @return the ticked networks that are open to the VPN now, oldest first */
    public static @NonNull List<Row> openNetworks() {
        List<Row> open = new ArrayList<>();
        for (Row network : Models.get(NetworkModel.class).find().where(NetworkModel.VPN.eq(true)).all()) {
            if (network.get(NetworkModel.VPN_NETWORK) != null) {
                open.add(network);
            }
        }
        return open;
    }

    // -- rounds --------------------------------------------------------------------------------------------------------

    /** Asks for a round once the write in flight commits, or now when none is in flight. */
    public static void requestAfterCommit() {
        Datasource datasource = Models.get(NetworkModel.class).getResolvedDatasource();
        if (datasource.hasActiveTransaction()) {
            datasource.afterCommit(VpnWayIns::request);
        } else {
            request();
        }
    }

    private static void request() {
        if (!QUEUED.compareAndSet(false, true)) {
            return;
        }
        ROUNDS.get().runAsync(() -> ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.VPN_WAY_IN, () -> {
            QUEUED.set(false);
            keepAll();
        }));
    }

    /**
     * Waits until no round is queued or running; a test's settle before it reads what a round wrote.
     *
     * @return false when a round was still in flight at the timeout
     */
    public static boolean awaitIdle(@NonNull Duration timeout) {
        return ROUNDS.awaitIdle(timeout);
    }

    /**
     * Keeps every network's way in as its tick and the connection say, under the VPN's write lock, then outside it the
     * members' routes to what their network reaches ({@link VpnRoutes#keep}) and the routing server ({@link
     * VpnLanRoute#keep}): that round takes the lock around its exchanges with the VPN alone, never across a server's
     * apt or ssh. A network that fails is logged and left.
     *
     * @return the attempts of this round, excluding deferred retries and disabled work
     */
    public static @NonNull TaskBatch keepAll() {
        TaskBatch batch = new TaskBatch();
        keepWayIns(batch);
        VpnRoutes.keep(batch);
        VpnLanRoute.keep(batch);
        return batch;
    }

    private static void keepWayIns(@NonNull TaskBatch batch) {
        synchronized (VpnNameserverGroup.WRITES) {
            Row connection = VpnConnections.stored();
            List<Row> networks = Models.get(NetworkModel.class).find().all();
            networks.forEach(VpnReaches::dropUnchosen);
            if (connection != null && connection.get(VpnConnectionModel.REFUSED_SINCE) != null) {
                // A refused token changes nothing in the VPN: no network is opened or closed until one is accepted.
                return;
            }
            boolean open = opensNetworks();
            List<Row> asked = new ArrayList<>();
            for (Row network : networks) {
                if ((open && wantsApp(network)) || (connection != null && holdsAny(network))) {
                    asked.add(network);
                } else {
                    REACH.remove((Integer) network.get(NetworkModel.ID));
                    VpnReaches.forgetRanges(network);
                    try {
                        if (destroyWayIn(network)) batch.succeeded();
                    } catch (RuntimeException failed) {
                        failedNetwork(network, batch, failed);
                    }
                }
            }
            if (!asked.isEmpty()) {
                keepNetworks(open, asked, batch);
            }
        }
    }

    /** Keeps the networks asked, in one exchange with the VPN. */
    private static void keepNetworks(boolean open, @NonNull List<Row> asked, @NonNull TaskBatch batch) {
        try {
            VpnConnections.call(api -> {
                Lists lists = Lists.read(api);
                VpnReaches.Held held = new VpnReaches.Held(api, lists.networks());
                for (Row network : asked) {
                    try {
                        if (open && wantsApp(network)) {
                            keepOpen(api, lists, held, network);
                        } else {
                            close(api, network);
                        }
                        batch.succeeded();
                    } catch (NetbirdApi.Refused refused) {
                        if (refused.failure() == NetbirdApi.Failure.TOKEN_REFUSED
                                || refused.failure() == NetbirdApi.Failure.NO_ANSWER) {
                            throw refused;
                        }
                        failedNetwork(network, batch, refused);
                    } catch (RuntimeException failed) {
                        failedNetwork(network, batch, failed);
                    }
                }
                return null;
            });
        } catch (Violations unanswered) {
            Blast.log("VPN: the way ins were not kept -", unanswered.getMessage());
            batch.failed(HohenheimMicrocopy.VPN.of("vpn_way_ins_failed"));
        }
    }

    private static void failedNetwork(@NonNull Row network, @NonNull TaskBatch batch,
                                      @NonNull RuntimeException failed) {
        String name = network.get(NetworkModel.NAME);
        // A refusal of Hohenheim's own is words (no room in the server's memory budget, a deploy that failed).
        FAILED.put(network.get(NetworkModel.ID), AsyncFailures.first(failed, Violations.class) == null
            ? Optional.empty() : Optional.of(HohenheimViolations.wordsOf(failed)));
        // The server log names the cause (the NetBird token never travels in a message); the run reads the safe words.
        Blast.log("VPN: the way in of network", name, "was not kept -",
            ConsoleRedaction.withoutUrlCredentials(HohenheimViolations.reasonOf(failed)));
        batch.failed(HohenheimMicrocopy.VPN.of("vpn_way_in_failed").withArg("network", name));
    }

    /**
     * Deletes what Hohenheim made in the VPN for every network, and their way ins: the connection's switch turned
     * off. Held by the caller under VpnNameserverGroup.WRITES.
     *
     * @return how many networks were closed
     * @throws NetbirdApi.Refused when the VPN refused a delete for any reason but the object being gone
     */
    static int closeAll(@NonNull NetbirdApi api) {
        int closed = 0;
        for (Row network : Models.get(NetworkModel.class).find().all()) {
            if (holdsAny(network) || wayInRow(network.get(NetworkModel.ID)) != null) {
                close(api, network);
                closed++;
            }
        }
        if (closed > 0) {
            // The members' routes to what was reached go in the round after this write, outside the VPN's lock.
            requestAfterCommit();
        }
        return closed;
    }

    /** Forgets what Hohenheim made in a VPN the connection leaves: the objects stay in that VPN, the way ins go. */
    static boolean forgetAll() {
        boolean left = false;
        for (Row network : Models.get(NetworkModel.class).find().all()) {
            if (holdsAny(network)) {
                left = true;
                for (StringField made : NetworkModel.vpnMade()) {
                    keep(network, made, null);
                }
                keep(network, NetworkModel.VPN_REACH_POLICIES, null);
            }
            // What was chosen names resources of the VPN it leaves: the next one is chosen from anew.
            keep(network, NetworkModel.VPN_REACHES, null);
            VpnReaches.forgetRanges(network);
            REACH.remove((Integer) network.get(NetworkModel.ID));
            destroyWayIn(network);
        }
        requestAfterCommit();
        return left;
    }

    // -- one network ---------------------------------------------------------------------------------------------------

    /** What one round read of the VPN, once for all networks and the routing server (VpnLanRoute). */
    record Lists(@NonNull Map<String, Map<?, ?>> groups, @NonNull Map<String, Map<?, ?>> keys,
                         @NonNull Map<String, Map<?, ?>> networks, @NonNull Map<String, Map<?, ?>> nameservers,
                         @NonNull List<?> policies, @NonNull Map<String, Map<?, ?>> peers) {

        static @NonNull Lists read(@NonNull NetbirdApi api) {
            return new Lists(NetbirdApi.byId(api.getList("/groups")), NetbirdApi.byId(api.getList("/setup-keys")),
                NetbirdApi.byId(api.getList("/networks")), NetbirdApi.byId(api.getList("/dns/nameservers")),
                api.getList("/policies"), NetbirdApi.byId(api.getList("/peers")));
        }

        void confirmOmissions(@NonNull NetbirdApi api, @NonNull Row row) {
            VpnPolicies.confirm(api, VpnReaches.policiesOf(row), NetbirdApi.byId(this.policies));
            api.confirmOmission("/groups", row.get(NetworkModel.VPN_GROUP), groups.keySet());
            api.confirmOmission("/setup-keys", row.get(NetworkModel.VPN_SETUP_KEY), keys.keySet());
            api.confirmOmission("/dns/nameservers", row.get(NetworkModel.VPN_NAMESERVER_GROUP), nameservers.keySet());
            String network = row.get(NetworkModel.VPN_NETWORK);
            api.confirmOmission("/networks", network, networks.keySet());
            Map<?, ?> standing = networks.get(network);
            if (standing != null) {
                api.confirmOmission("/networks/" + network + "/resources", row.get(NetworkModel.VPN_RESOURCE),
                    Set.copyOf(NetbirdApi.ids(standing.get("resources"))));
                api.confirmOmission("/networks/" + network + "/routers", row.get(NetworkModel.VPN_ROUTER),
                    Set.copyOf(NetbirdApi.ids(standing.get("routers"))));
            }
        }
    }

    /**
     * Makes what is missing of a network's group, key and way in, and of what its tick and its reach ask each; what
     * the one no longer asked made is deleted while the app stays for the other.
     */
    private static void keepOpen(@NonNull NetbirdApi api, @NonNull Lists lists, VpnReaches.@NonNull Held held,
                                 @NonNull Row network) {
        int networkId = network.get(NetworkModel.ID);
        // Checked before anything is written: a network whose machine holds no way in gets nothing in the VPN.
        Row docker = wayInHost(network);
        lists.confirmOmissions(api, network);
        OwnNetworkState state = OwnNetworks.stateOf(network);
        String named = "Hohenheim " + state.domain();
        String group = network.get(NetworkModel.VPN_GROUP);
        boolean newGroup = false;
        if (!lists.groups().containsKey(group)) {
            // A device is put into its key's groups when it enrols and never after: one standing in no group of ours
            // goes with its identity, before the new group is kept, so a refused destroy is tried again.
            destroyWayIn(network);
            group = madeId(api.post("/groups", body("name", named + " way in")));
            keep(network, NetworkModel.VPN_GROUP, group);
            newGroup = true;
        }
        Row wayIn = wayInRow(networkId);
        String key = network.get(NetworkModel.VPN_SETUP_KEY);
        String secret = null;
        Map<?, ?> storedKey = lists.keys().get(key);
        boolean usable = storedKey != null && Boolean.FALSE.equals(storedKey.get("revoked"));
        if (newGroup || wayIn == null || !usable) {
            if (usable) {
                api.deleteGone("/setup-keys/" + key);
            }
            Map<?, ?> made = api.post("/setup-keys", body("name", named + " way in", "type", "reusable",
                "expires_in", 0, "auto_groups", List.of(group), "usage_limit", 0, "ephemeral", true));
            key = madeId(made);
            keep(network, NetworkModel.VPN_SETUP_KEY, key);
            secret = NetbirdApi.setupSecret(made);
        }
        if (Boolean.TRUE.equals(network.get(NetworkModel.VPN))) {
            String resource = keepReachable(api, lists, network, state, named, group, newGroup);
            REACH.put(networkId, reach(lists, resource, group));
        } else {
            closeReachable(api, network);
        }
        VpnReaches.keep(api, lists, held, network, group, named);
        if (secret != null || wayIn == null || !deployed(wayIn) || !carries(wayIn, network)) {
            CONNECTED.put(networkId, false);
            AGAIN_AT.remove(networkId);
            deployWayIn(network, state, docker, secret);
        } else {
            List<Map<?, ?>> devices = devicesOf(lists, group, wayInHostname(state));
            CONNECTED.put(networkId, devices.stream().anyMatch(each -> Boolean.TRUE.equals(each.get("connected"))));
            if (lost(networkId, !devices.isEmpty())) {
                Blast.log("VPN: the VPN holds no device of the way in of network", state.name() + ", which runs:"
                    + " started again, so it enrols again");
                deployWayIn(network, state, docker, null);
            }
        }
        FAILED.remove(networkId);
    }

    /** @return the devices of that name the VPN holds in the way in's group */
    private static @NonNull List<Map<?, ?>> devicesOf(@NonNull Lists lists, @NonNull String group,
                                                      @NonNull String named) {
        List<Map<?, ?>> devices = new ArrayList<>();
        for (String id : NetbirdApi.ids(lists.groups().getOrDefault(group, Map.of()).get("peers"))) {
            Map<?, ?> device = lists.peers().get(id);
            if (device != null && named.equals(device.get("name"))) {
                devices.add(device);
            }
        }
        return devices;
    }

    /** @return whether a running way in is to be started again now, as the VPN held no device of it for a while */
    private static boolean lost(int networkId, boolean held) {
        if (held) {
            AGAIN_AT.remove(networkId);
            return false;
        }
        Instant now = Now.instant();
        Instant at = AGAIN_AT.putIfAbsent(networkId, now.plus(ENROLS_WITHIN));
        if (at == null || now.isBefore(at)) {
            return false;
        }
        AGAIN_AT.put(networkId, now.plus(STARTED_AGAIN_AFTER));
        return true;
    }

    /**
     * Makes what is missing of what lets the VPN's devices in: the VPN network leading to the block, the way in's
     * group as its router, and the nameserver group.
     *
     * @return the id of the block as a resource of the VPN network
     */
    private static @NonNull String keepReachable(@NonNull NetbirdApi api, @NonNull Lists lists, @NonNull Row network,
                                                 @NonNull OwnNetworkState state, @NonNull String named,
                                                 @NonNull String group, boolean newGroup) {
        String vpnNetwork = network.get(NetworkModel.VPN_NETWORK);
        Map<?, ?> standing = lists.networks().get(vpnNetwork);
        if (standing == null) {
            vpnNetwork = madeId(api.post("/networks", body("name", named, "description",
                "Kept by Hohenheim: the network " + state.name() + " through its way in")));
            keep(network, NetworkModel.VPN_NETWORK, vpnNetwork);
            standing = Map.of();
        }
        String resource = network.get(NetworkModel.VPN_RESOURCE);
        if (!NetbirdApi.ids(standing.get("resources")).contains(resource)) {
            resource = madeId(api.post("/networks/" + vpnNetwork + "/resources", body("name", state.name(),
                "description", "Kept by Hohenheim", "address", state.subnet(), "enabled", true, "groups", List.of())));
            keep(network, NetworkModel.VPN_RESOURCE, resource);
        }
        String router = network.get(NetworkModel.VPN_ROUTER);
        if (newGroup || !NetbirdApi.ids(standing.get("routers")).contains(router)) {
            if (router != null && NetbirdApi.ids(standing.get("routers")).contains(router)) {
                api.deleteGone("/networks/" + vpnNetwork + "/routers/" + router);
            }
            router = madeId(api.post("/networks/" + vpnNetwork + "/routers", body("peer_groups", List.of(group),
                "metric", 9999, "masquerade", true, "enabled", true)));
            keep(network, NetworkModel.VPN_ROUTER, router);
        }
        keepNameservers(api, lists, network, state, named);
        return resource;
    }

    /** Makes or changes the nameserver group sending the network's names to its own address. */
    private static void keepNameservers(@NonNull NetbirdApi api, @NonNull Lists lists, @NonNull Row network,
                                        @NonNull OwnNetworkState state, @NonNull String named) {
        String id = network.get(NetworkModel.VPN_NAMESERVER_GROUP);
        Map<?, ?> ours = lists.nameservers().get(id);
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("ip", state.gateway());
        server.put("ns_type", "udp");
        server.put("port", 53);
        Set<Object> taken = new LinkedHashSet<>();
        lists.nameservers().forEach((each, group) -> {
            if (!each.equals(id)) {
                taken.add(group.get("name"));
            }
        });
        Map<String, Object> wanted = body("name", VpnNameserverGroup.freeName(named, LinkedServers.ownName(), taken),
                "description", "Kept by Hohenheim: the names of network "
                + state.name(), "nameservers", List.of(server), "enabled", true, "primary", false,
            "domains", List.of(state.domain()), "search_domains_enabled", false);
        if (ours == null) {
            VpnNameserverGroup.refuseLostOwn(named, lists.nameservers().values(), List.of(state.domain()));
            wanted.put("groups", List.of(NetbirdApi.groupAll(lists.groups())));
            keep(network, NetworkModel.VPN_NAMESERVER_GROUP, madeId(api.post("/dns/nameservers", wanted)));
        } else if (!Objects.equals(ours.get("domains"), wanted.get("domains"))
                || !(ours.get("nameservers") instanceof List<?> servers) || servers.size() != 1
                || !(servers.getFirst() instanceof Map<?, ?> one) || !state.gateway().equals(one.get("ip"))) {
            wanted.put("groups", NetbirdApi.ids(ours.get("groups")));
            api.put("/dns/nameservers/" + id, wanted);
        }
    }

    /** Deletes what lets the VPN's devices in, by id: the nameserver group, then the VPN network with its router. */
    private static void closeReachable(@NonNull NetbirdApi api, @NonNull Row network) {
        String nameservers = network.get(NetworkModel.VPN_NAMESERVER_GROUP);
        if (NetbirdApi.isId(nameservers)) {
            api.deleteGone("/dns/nameservers/" + nameservers);
        }
        keep(network, NetworkModel.VPN_NAMESERVER_GROUP, null);
        String vpnNetwork = network.get(NetworkModel.VPN_NETWORK);
        if (NetbirdApi.isId(vpnNetwork)) {
            // NetBird deletes a network's resources and routers with it (measured on 0.84.1).
            api.deleteGone("/networks/" + vpnNetwork);
        }
        keep(network, NetworkModel.VPN_NETWORK, null);
        keep(network, NetworkModel.VPN_RESOURCE, null);
        keep(network, NetworkModel.VPN_ROUTER, null);
        REACH.remove((Integer) network.get(NetworkModel.ID));
    }

    /**
     * Deletes what Hohenheim made for one network, by id, the way in last; each id is forgotten once it is gone. The
     * policies go first: NetBird refuses to delete a group a policy names.
     */
    private static void close(@NonNull NetbirdApi api, @NonNull Row network) {
        VpnReaches.close(api, network);
        closeReachable(api, network);
        String key = network.get(NetworkModel.VPN_SETUP_KEY);
        if (NetbirdApi.isId(key)) {
            api.deleteGone("/setup-keys/" + key);
        }
        keep(network, NetworkModel.VPN_SETUP_KEY, null);
        String group = network.get(NetworkModel.VPN_GROUP);
        if (NetbirdApi.isId(group)) {
            Object standing = api.getGone("/groups/" + group);
            if (standing instanceof Map<?, ?> object) {
                // Only the way in's own device goes: the peer of that group carrying the name Hohenheim gave it
                // (NB_HOSTNAME names the peer; its hostname field is the container's own).
                String named = wayInHostname(OwnNetworks.stateOf(network));
                if (object.get("peers") instanceof List<?> peers) {
                    for (Object each : peers) {
                        if (each instanceof Map<?, ?> peer && named.equals(peer.get("name"))
                                && peer.get("id") instanceof String id && NetbirdApi.isId(id)) {
                            api.deleteGone("/peers/" + id);
                        }
                    }
                }
                api.deleteGone("/groups/" + group);
            }
        }
        keep(network, NetworkModel.VPN_GROUP, null);
        destroyWayIn(network);
    }

    /** @return who reaches the range: the enabled rules leading to its resource, their source groups and devices */
    private static @NonNull Reach reach(@NonNull Lists lists, @NonNull String resource, @NonNull String wayInGroup) {
        Set<String> groupIds = new LinkedHashSet<>();
        for (Object each : lists.policies()) {
            if (!(each instanceof Map<?, ?> policy) || !Boolean.TRUE.equals(policy.get("enabled"))
                    || !(policy.get("rules") instanceof List<?> rules)) {
                continue;
            }
            for (Object rule : rules) {
                if (rule instanceof Map<?, ?> one && Boolean.TRUE.equals(one.get("enabled"))
                        && one.get("destinationResource") instanceof Map<?, ?> destination
                        && resource.equals(destination.get("id"))) {
                    groupIds.addAll(NetbirdApi.ids(one.get("sources")));
                }
            }
        }
        List<String> groups = new ArrayList<>();
        Set<String> devices = new LinkedHashSet<>();
        Set<String> wayIns = new LinkedHashSet<>(
            NetbirdApi.ids(lists.groups().getOrDefault(wayInGroup, Map.of()).get("peers")));
        for (String id : groupIds) {
            Map<?, ?> group = lists.groups().get(id);
            if (group == null) {
                continue;
            }
            groups.add(String.valueOf(group.get("name")));
            for (String peer : NetbirdApi.ids(group.get("peers"))) {
                if (!wayIns.contains(peer)) {
                    devices.add(peer);
                }
            }
        }
        TreeSet<String> names = new TreeSet<>();
        for (String peer : devices) {
            Map<?, ?> device = lists.peers().get(peer);
            Object name = device == null ? null : device.get("dns_label") instanceof String label && !label.isBlank()
                ? label : device.get("name");
            if (name != null) {
                names.add(String.valueOf(name));
            }
        }
        return new Reach(List.copyOf(groups), devices.size(), List.copyOf(names));
    }

    // -- the way-in app ------------------------------------------------------------------------------------------------

    private static @Nullable Row wayInRow(@Nullable Integer networkId) {
        if (networkId == null) {
            return null;
        }
        Row owned = OwnedInstances.soleOwnedBy(NetworkModel.MODEL_ID, networkId);
        return owned != null && isWayIn(owned) ? owned : null;
    }

    private static boolean isWayIn(@NonNull Row owned) {
        return VpnWayInKind.ID.toString().equals(owned.get(InstanceModel.KIND));
    }

    /** @return whether the way in's last deploy reached its container */
    private static boolean deployed(@NonNull Row wayIn) {
        Object status = wayIn.get(InstanceModel.STATUS);
        return InstanceModel.STATUS_RUNNING.equals(status) || InstanceModel.STATUS_STARTING.equals(status);
    }

    /** @return whether a network asks for its app: ticked, or its apps reach something over the VPN */
    public static boolean wantsApp(@NonNull Row network) {
        return Boolean.TRUE.equals(network.get(NetworkModel.VPN)) || !NetworkModel.vpnReachesOf(network).isEmpty();
    }

    /** @return why nothing comes of what such a network asks, for its page and read: the connection opens no networks */
    public static @NonNull Microcopy notOpenedWords(@NonNull Row network) {
        return HohenheimMicrocopy.OWN_NETWORK.of(Boolean.TRUE.equals(network.get(NetworkModel.VPN))
            ? "net_vpn_not_opened" : "net_vpn_reaches_not_opened");
    }

    /**
     * @return why what a network's apps reach over the VPN is not carried there now: its app is on its way, or what
     *         keeps it from coming; null once the app runs and the VPN has it connected, and while the connection
     *         opens no networks ({@link #notOpenedWords} says that)
     */
    public static @Nullable Microcopy notCarriedWords(@NonNull Row network) {
        Row connection = VpnConnections.stored();
        if (connection == null || !opensNetworks()) {
            return null;
        }
        Integer networkId = network.get(NetworkModel.ID);
        Row wayIn = wayInRow(networkId);
        boolean runs = wayIn != null && deployed(wayIn);
        Boolean connected = CONNECTED.get(networkId);
        if (runs && Boolean.TRUE.equals(connected)) {
            return null;
        }
        Optional<Microcopy> failed = FAILED.get(networkId);
        String key;
        if (connection.get(VpnConnectionModel.REFUSED_SINCE) != null) {
            key = "net_vpn_reach_refused";
        } else if (connection.get(VpnConnectionModel.UNANSWERED_SINCE) != null) {
            key = "net_vpn_reach_unanswered";
        } else if (failed != null) {
            if (failed.isPresent()) {
                return HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_reach_failed_why").withArg("reason", failed.get());
            }
            key = "net_vpn_reach_failed";
        } else if (wayIn == null || InstanceModel.STATUS_CREATED.equals(wayIn.get(InstanceModel.STATUS))) {
            key = "net_vpn_reach_coming";
        } else if (!runs) {
            key = "net_vpn_reach_down";
        } else {
            key = connected == null ? "net_vpn_reach_unread" : "net_vpn_reach_connecting";
        }
        return HohenheimMicrocopy.OWN_NETWORK.of(key);
    }

    /**
     * @return whether an app is a way in that carries its network's members to a range over the VPN, by the network's
     *         ranges as the last round kept them: what gives it the gateway role (GatewayRole)
     */
    public static boolean carriesMembers(@NonNull Row app) {
        Integer networkId = networkOfWayIn(app);
        Row network = networkId == null ? null : Models.get(NetworkModel.class).findById(networkId);
        return network != null && !NetworkModel.vpnReachRangesOf(network).isEmpty();
    }

    /** @return the ranges a way in is made to carry its members to, as its settings hold them; null for none */
    private static @Nullable String reachesOf(@NonNull Row network) {
        List<String> ranges = NetworkModel.vpnReachRangesOf(network);
        return ranges.isEmpty() ? null : String.join(" ", ranges);
    }

    /** @return whether the way in's settings carry its members to exactly the network's ranges */
    private static boolean carries(@NonNull Row wayIn, @NonNull Row network) {
        Object held = wayIn.get(InstanceModel.SETTINGS) instanceof Map<?, ?> settings
            ? settings.get(VpnWayInKind.REACHES.getName()) : null;
        return Objects.equals(held == null || String.valueOf(held).isBlank() ? null : held, reachesOf(network));
    }

    /** @return the name the way in gives itself in the VPN, which also finds its device there */
    private static @NonNull String wayInHostname(@NonNull OwnNetworkState state) {
        return PrivateNames.WAY_IN + "-" + state.label();
    }

    /**
     * @return the Docker server of the network's machine, which holds its way in
     * @throws IllegalStateException when the machine runs no Docker daemon Hohenheim knows
     */
    private static @NonNull Row wayInHost(@NonNull Row network) {
        Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(network.get(NetworkModel.SERVER_ID)),
            "the network's server");
        Row docker = OwnNetworkMachine.of(server).docker();
        if (docker == null) {
            throw new IllegalStateException("the machine of " + server.get(HostModel.NAME) + " runs no Docker daemon"
                + " Hohenheim knows, so it holds no way in");
        }
        return docker;
    }

    /**
     * Writes the way in's row and its key, deploys it, and puts its name into the inside zone.
     *
     * AIDEV-NOTE: the way in is a Docker app of the network's machine (OwnNetworkMachine.docker), as every app on the
     * network is one of that machine: a machine running no Docker daemon Hohenheim knows gets no way in, said in the
     * round's log line before anything is written to the VPN. A way in whose last deploy did not reach its container
     * is deployed again each round, with the key it holds.
     */
    private static void deployWayIn(@NonNull Row network, @NonNull OwnNetworkState state, @NonNull Row docker,
                                    @Nullable String secret) {
        int networkId = state.networkId();
        Row connection = Objects.requireNonNull(VpnConnections.stored());
        String management = management(connection);
        try {
            OwnedInstances.inScope(SOURCE, NetworkModel.MODEL_ID, networkId, () -> {
                Row instance = wayInRow(networkId);
                if (instance == null) {
                    instance = Models.get(InstanceModel.class).createEmptyRow();
                }
                instance.set(InstanceModel.NAME, "vpn-way-in-" + state.label());
                instance.set(InstanceModel.KIND, VpnWayInKind.ID.toString());
                instance.set(InstanceModel.HOST_ID, docker.get(HostModel.ID));
                instance.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART);
                Map<String, Object> settings = new LinkedHashMap<>();
                settings.put(VpnWayInKind.MANAGEMENT.getName(), management);
                settings.put(VpnWayInKind.HOSTNAME.getName(), wayInHostname(state));
                settings.put(VpnWayInKind.VOLUMES.getName(), VpnWayInKind.STATE);
                String reaches = reachesOf(network);
                if (reaches != null) {
                    settings.put(VpnWayInKind.BLOCK.getName(), state.subnet());
                    settings.put(VpnWayInKind.REACHES.getName(), reaches);
                }
                instance.set(InstanceModel.SETTINGS, settings);
                InstanceModel.saveConfiguration(instance);
                int instanceId = instance.get(InstanceModel.ID);
                if (secret != null) {
                    new InstanceVariables().storeSecretEnvironment(instanceId,
                        Map.of(VpnWayInKind.SETUP_KEY_VARIABLE, secret));
                }
                OwnNetworks.publishNames(network);
                workloads().deploy(instanceId);
                return null;
            });
        } catch (RuntimeException | Error unchecked) {
            throw unchecked;
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** Destroys a network's way in, when it has one, and takes its name out of the inside zone. */
    private static boolean destroyWayIn(@NonNull Row network) {
        int networkId = network.get(NetworkModel.ID);
        CONNECTED.remove(networkId);
        AGAIN_AT.remove(networkId);
        FAILED.remove(networkId);
        Row wayIn = wayInRow(networkId);
        if (wayIn == null) {
            return false;
        }
        int instanceId = wayIn.get(InstanceModel.ID);
        OwnedInstances.inScopeUnchecked(SOURCE, NetworkModel.MODEL_ID, networkId, () -> {
            workloads().destroy(instanceId);
        });
        Row stillThere = Models.get(NetworkModel.class).findById(networkId);
        if (stillThere != null) {
            OwnNetworks.publishNames(stillThere);
        }
        return true;
    }

    // -- the hooks -----------------------------------------------------------------------------------------------------

    /** Marks, per thread, that the network being saved changed its tick or what it reaches; its after hook asks the round. */
    private static final ThreadLocal<Boolean> TICK_CHANGED = new ThreadLocal<>();

    /** Notes a changed tick or choice before the write, the choice judged first; nothing else asks for a round. */
    private static void beforeNetworkWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        Row stored = StoredRows.of(Models.get(NetworkModel.class), row);
        boolean reaches = VpnReaches.judgeChoice(row, stored);
        if (reaches || (stored == null ? Boolean.TRUE.equals(row.get(NetworkModel.VPN))
                : row.changes(NetworkModel.VPN, stored))) {
            TICK_CHANGED.set(true);
        }
    }

    /** Asks for a round once a changed tick's write has landed, after its commit when it is in a transaction. */
    private static void afterNetworkSave(@NonNull SaveToDatasource context) {
        if (Boolean.TRUE.equals(TICK_CHANGED.get())) {
            TICK_CHANGED.remove();
            requestAfterCommit();
        }
    }

    /**
     * Closes a removed network's way in first: what Hohenheim made in the VPN is deleted, and a VPN refusing that
     * refuses the removal, so nothing of Hohenheim's is left in the VPN under an id nobody keeps.
     */
    private static void beforeNetworkRemove(@NonNull RemoveFromDatasource context) {
        List<Row> doomed = new ArrayList<>();
        context.eachDoomedRow(doomed::add);
        for (Row row : doomed) {
            Integer id = row.get(NetworkModel.ID);
            synchronized (VpnNameserverGroup.WRITES) {
                Row network = id == null ? null : Models.get(NetworkModel.class).findById(id);
                if (network == null) {
                    continue;
                }
                if (holdsAny(network) && VpnConnections.stored() != null) {
                    VpnConnections.call(api -> {
                        close(api, network);
                        return null;
                    });
                } else {
                    destroyWayIn(network);
                }
            }
        }
    }

    // -- helpers -------------------------------------------------------------------------------------------------------

    private static boolean holdsAny(@NonNull Row network) {
        for (StringField made : NetworkModel.vpnMade()) {
            if (network.get(made) != null) {
                return true;
            }
        }
        return network.get(NetworkModel.VPN_REACH_POLICIES) != null;
    }

    /** Writes one id of what was made for the network, as a column update: no activity line, no network hooks. */
    static void keep(@NonNull Row network, @NonNull StringField field, @Nullable String id) {
        if (Objects.equals(network.get(field), id)) {
            return;
        }
        Models.get(NetworkModel.class).find().where(NetworkModel.ID.eq(network.get(NetworkModel.ID)))
            .assign(field, id).updateAll();
        network.set(field, id);
    }

    /** @return the VPN page's lines on networks: which are reachable over it, or that none are opened */
    public static @NonNull List<Microcopy> pageLines() {
        List<Microcopy> lines = new ArrayList<>();
        if (!opensNetworks()) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_networks_not_opened"));
            return lines;
        }
        for (Row network : openNetworks()) {
            Row server = Models.get(HostModel.class).findById(network.get(NetworkModel.SERVER_ID));
            lines.add(HohenheimMicrocopy.VPN.of("vpn_network_open_line")
                .withArg("network", String.valueOf((Object) network.get(NetworkModel.NAME)))
                .withArg("server", server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME))));
        }
        return lines;
    }
}
