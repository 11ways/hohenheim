package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.LinkNetworkSupport;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * THE home of link networks between workloads: which workloads share one and why (every {@link WorkloadLinkKind}),
 * the one way a container joins the link networks its record's rows name before it starts, and the one way a member
 * joins one and has its published ports re-observed after.
 *
 * AIDEV-NOTE: the database attachments, the game proxy pairs, the stacks and the app links are four users of this
 * path. Each keeps its own rows and refusals and says which networks a starting container joins
 * ({@link WorkloadLinkKind#membershipsOf}); the network half (ensure the policied network, connect a member, refuse a
 * driver without link networks, correct the ledger a membership change moved), the one pre-start hook
 * ({@link WorkloadLinkHook}), a release's pre-deploy one-shot and the isolation sweep's inventory are here once, so a
 * fifth user is one kind class and never a copy of the mechanics, a hook of its own or an edit of the sweep.
 *
 * AIDEV-NOTE: the SERVING side of a database link (a database container that was replaced rejoining the networks of
 * every app attached to it, DatabaseServingLinkHook) stays the database tier's: it repairs other records' links and
 * must never fail its own start, where a membership here refuses the start it cannot honour.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WorkloadLinks {

    private static final Registry<WorkloadLinkKind> KINDS = Registry.autoLoaded(HohenheimIds.id("workload_link_kind"));

    private WorkloadLinks() {
    }

    /**
     * Compile-time discovery hook (BlastAutoLoadInit).
     *
     * @throws be.elevenways.protoblast.common.registry.RegistryConflictException on a duplicate id
     */
    public static void register(@NonNull WorkloadLinkKind kind) {
        KINDS.add(kind.id(), kind);
    }

    /** @return every declared kind, by id */
    public static @NonNull List<WorkloadLinkKind> kinds() {
        List<WorkloadLinkKind> kinds = new ArrayList<>();
        KINDS.forEach(kinds::add);
        kinds.sort(Comparator.comparing(kind -> kind.id().toString()));
        return List.copyOf(kinds);
    }

    /**
     * One link network that should exist.
     *
     * @param serverId   the server it lives on
     * @param handle     its handle, which names its network
     * @param egress     its declared egress posture
     * @param countedFor the app whose connections over it are counted as internal, null when none are
     * @param database   the database it links that app to, null for any other kind
     */
    public record Live(int serverId, @NonNull String handle, @NonNull Egress egress, @Nullable Integer countedFor,
                       @Nullable Integer database) {

        /** A link network no app's connections are counted over. */
        public Live(int serverId, @NonNull String handle, @NonNull Egress egress) {
            this(serverId, handle, egress, null, null);
        }
    }

    /** @return every link network the kinds of this node's roles say should exist */
    public static @NonNull List<Live> live() {
        List<Live> live = new ArrayList<>();
        for (WorkloadLinkKind kind : kinds()) {
            if (HohenheimRoles.enabled(kind.role())) {
                live.addAll(kind.live());
            }
        }
        return live;
    }

    /** Which way one connection of an app runs, as its Network tab lists it. */
    public enum Direction {

        /** The app reaches it: its "Connected to" list. */
        CONNECTED_TO,

        /** It may reach the app: its "Who may reach it" list. */
        REACHES_IT
    }

    /**
     * One connection an app has, as its Network tab says it.
     *
     * @param key      unique among the app's connections
     * @param text     what it is, in the reader's words; of one reaching it, who
     * @param model    the record it names, which the line links to; null for none
     * @param recordId that record's id
     * @param port     of one reaching it, which of the app's ports; null where the kind does not say
     * @param reachedAt of one reaching it, what they connect to; null where the kind does not say
     * @param removal  the row whose removal ends the connection, as its resource offers it; null for none
     */
    public record Seen(@NonNull Direction direction, @NonNull String key, @NonNull Microcopy text,
                       @Nullable Identifier model, @Nullable Integer recordId, @Nullable Microcopy port,
                       @Nullable Microcopy reachedAt, @Nullable Removal removal) {

        /** A connection saying no port, no target and no removal. */
        public Seen(@NonNull Direction direction, @NonNull String key, @NonNull Microcopy text,
                    @Nullable Identifier model, @Nullable Integer recordId) {
            this(direction, key, text, model, recordId, null, null, null);
        }
    }

    /**
     * The row a connection is ended by removing, through its own resource's confirmed delete.
     *
     * @param resourceSlug the admin resource holding the row
     * @param label        what the press says: "Leave", "Remove"
     */
    public record Removal(@NonNull String resourceSlug, @NonNull Row row, @NonNull Microcopy label) {
    }

    /**
     * THE one read of what an app is connected to and what may reach it: every kind's rows, both ways; the app's
     * Network tab lists nothing else.
     */
    public static @NonNull List<Seen> seenFrom(int appId) {
        List<Seen> seen = new ArrayList<>();
        for (WorkloadLinkKind kind : kinds()) {
            if (HohenheimRoles.enabled(kind.role())) {
                seen.addAll(kind.seenFrom(appId));
            }
        }
        return List.copyOf(seen);
    }

    /**
     * One link network a starting container joins, as a kind's rows say.
     *
     * @param aliases the names the workload answers to on it; a one-shot beside the workload answers to none
     * @param joined  the kind's own work once the container is a member (the network's other side joined, a published
     *                port re-observed), null when it has none
     */
    public record Membership(@NonNull String handle, @NonNull Map<String, String> ownerLabels, @NonNull Egress egress,
                             @NonNull List<String> aliases, @Nullable Joined joined) {
    }

    /** A kind's own work once a container joined one of its link networks. */
    @FunctionalInterface
    public interface Joined {

        /** @throws IOException when the work cannot be enforced; the start is refused */
        void run(@NonNull LinkNetworkSupport support) throws IOException;
    }

    /**
     * Between container CREATE and START (a deploy drops every non-primary network): join a container of the record to
     * every link network every kind's rows name for it, the workload under its aliases, a one-shot beside it (a
     * pre-deploy command) under none.
     *
     * @param workload whether the container is the record's workload, which alone answers to the aliases
     * @throws IOException a kind's refusal by name (a linked record on another server), a record with links on a
     *     driver without link networks, or a link that cannot be enforced; the container must not start
     */
    public static void joinBeforeStart(InstanceService.@NonNull Resolved resolved, int instanceId,
                                       @NonNull String containerHandle, boolean workload) throws IOException {
        List<Membership> memberships = new ArrayList<>();
        List<String> named = new ArrayList<>();
        for (WorkloadLinkKind kind : kinds()) {
            List<Membership> own = kind.membershipsOf(resolved, instanceId);
            if (!own.isEmpty()) {
                memberships.addAll(own);
                named.add(kind.id().toString());
            }
        }
        if (memberships.isEmpty()) {
            return;
        }
        if (!(resolved.runtime() instanceof LinkNetworkSupport support)) {
            throw new IOException(InstanceModel.nameOf(resolved.row()) + " has " + memberships.size() + " link"
                + " network(s) to join (its database attachments, game proxy pairs, stack or app links) but runs on a"
                + " driver without link networks; remove those links or move it to a Docker server.");
        }
        for (Membership membership : memberships) {
            join(support, membership, containerHandle, workload);
            if (membership.joined() != null) {
                membership.joined().run(support);
            }
        }
    }

    /**
     * Refuse a start whose linked record runs on another server: a link network exists on one daemon alone, and
     * refusing beats starting a workload whose linked name cannot resolve.
     *
     * @param linked how the refusal names the linked record, as "attached database 'shop'"
     * @throws IOException by name when the two servers differ
     */
    public static void requireOneServer(InstanceService.@NonNull Resolved resolved, int linkedServerId,
                                        @NonNull String linked) throws IOException {
        if (linkedServerId != resolved.serverId()) {
            throw new IOException("REFUSED to deploy " + InstanceModel.nameOf(resolved.row()) + ": its " + linked
                + " runs on server '" + HostModel.nameOf(linkedServerId) + "' while it deploys on server '"
                + HostModel.nameOf(resolved.serverId()) + "'. A link network joins workloads of one server: move both"
                + " together, or remove the link.");
        }
    }

    /**
     * Ensure a membership's link network with its kernel policy and join one container to it.
     *
     * @param named whether the container answers to the membership's aliases
     * @return true when the container was connected now, false when it already was a member
     * @throws IOException when the network or its policy cannot be enforced, or the container does not exist
     */
    public static boolean join(@NonNull LinkNetworkSupport support, @NonNull Membership membership,
                               @NonNull String containerHandle, boolean named) throws IOException {
        return join(support, membership.handle(), membership.ownerLabels(), membership.egress(), containerHandle,
            named ? membership.aliases() : List.of());
    }

    /**
     * Ensure a link network with its kernel policy and join one container to it.
     *
     * @param aliases the names the member answers to on this network only
     * @return true when the container was connected now, false when it already was a member
     * @throws IOException when the network or its policy cannot be enforced, or the container does not exist
     */
    public static boolean join(@NonNull LinkNetworkSupport support, @NonNull String handle,
                               @NonNull Map<String, String> ownerLabels, @NonNull Egress egress,
                               @NonNull String containerHandle, @NonNull List<String> aliases) throws IOException {
        ensure(support, handle, ownerLabels, egress);
        return connect(support, handle, containerHandle, aliases);
    }

    /**
     * Create (or verify) a link network with its kernel policy, joining no one: a side not running yet joins later.
     *
     * @throws IOException when the network or its policy cannot be enforced
     */
    public static void ensure(@NonNull LinkNetworkSupport support, @NonNull String handle,
                              @NonNull Map<String, String> ownerLabels, @NonNull Egress egress) throws IOException {
        support.ensureLinkNetwork(handle, ownerLabels, egress);
    }

    /**
     * Join one more container to a link network {@link #ensure} or {@link #join} made: the other side of a pair.
     *
     * @return true when the container was connected now, false when it already was a member
     * @throws IOException when the container does not exist or the daemon refuses
     */
    public static boolean connect(@NonNull LinkNetworkSupport support, @NonNull String handle,
                                  @NonNull String containerHandle, @NonNull List<String> aliases) throws IOException {
        return support.connectToLinkNetwork(handle, containerHandle, aliases);
    }

    /** Reads live container status for one handle. */
    @FunctionalInterface
    public interface StatusOf {
        @NonNull InstanceStatus status(@NonNull String handle);
    }

    /**
     * Re-observe the published loopback ports of one workload's container after its link-network membership changed,
     * and refresh its ledger claims when they moved: connecting or disconnecting a RUNNING container makes Docker
     * re-allocate its ephemeral published host ports (observed live: same PID, new HostPort). A container that is not
     * running, or publishes nothing, has nothing to correct.
     *
     * AIDEV-NOTE: the WHOLE sets are compared, never the first claim row against the first published port. A
     * multi-publication workload used to compare one arbitrary pair, so a moved second port was never corrected, and
     * the correction wrote ONE port through recordObserved, whose supersession then deleted every other observed claim
     * of the owner. Pre-allocated claims are the operator's stable reservations and stay out of both sides, exactly as
     * the deploy's record-after lane leaves them.
     *
     * @return whether the claims were rewritten
     */
    public static boolean refreshPublishedPorts(@NonNull StatusOf statuses, int serverId,
                                                @Nullable Integer instanceId, @NonNull String handle) {
        InstanceStatus status = statuses.status(handle);
        if (!status.running() || status.publishedPorts().isEmpty() || instanceId == null) {
            return false;
        }
        Set<Integer> preallocated = new LinkedHashSet<>();
        Map<Integer, String> recorded = new LinkedHashMap<>();
        for (Row claim : PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId)) {
            Integer port = claim.get(PortAllocationModel.PORT);
            if (port == null) {
                continue;
            }
            if (PortLedger.isPreallocated(claim)) {
                preallocated.add(port);
            } else if (!PortLedger.isReleasing(claim)) {
                recorded.put(port, claim.get(PortAllocationModel.PORT_NAME));
            }
        }
        // A port still published keeps the name of the port its claim was recorded for; a moved one has none.
        Map<Integer, String> published = new LinkedHashMap<>();
        for (InstanceStatus.PublishedPort port : status.publishedPorts()) {
            if (!preallocated.contains(port.hostPort())) {
                published.put(port.hostPort(), recorded.get(port.hostPort()));
            }
        }
        if (published.isEmpty() || published.keySet().equals(recorded.keySet())) {
            return false;
        }
        PortLedger.recordObservedNamed(serverId, "127.0.0.1", published, "tcp", InstanceModel.MODEL_ID, instanceId);
        return true;
    }
}
