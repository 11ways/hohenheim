package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.LinkNetworkSupport;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * THE home of link networks between workloads: which workloads share one and why (every {@link WorkloadLinkKind}),
 * and the one way a member joins one and has its published ports re-observed after.
 *
 * AIDEV-NOTE: the database attachments, the game proxy pairs, the stacks and the app links are four users of this
 * path. Each keeps its own rows and refusals; the network half (ensure the policied network, connect a member, correct
 * the ledger a membership change moved) and the isolation sweep's inventory are here once, so a fifth user is one
 * kind class and never a copy of the mechanics or an edit of the sweep.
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
        support.ensureLinkNetwork(handle, ownerLabels, egress);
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
        Set<Integer> recorded = new LinkedHashSet<>();
        for (Row claim : PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId)) {
            Integer port = claim.get(PortAllocationModel.PORT);
            if (port == null) {
                continue;
            }
            if (PortLedger.isPreallocated(claim)) {
                preallocated.add(port);
            } else if (!PortLedger.isReleasing(claim)) {
                recorded.add(port);
            }
        }
        Set<Integer> published = new LinkedHashSet<>();
        for (InstanceStatus.PublishedPort port : status.publishedPorts()) {
            if (!preallocated.contains(port.hostPort())) {
                published.add(port.hostPort());
            }
        }
        if (published.isEmpty() || published.equals(recorded)) {
            return false;
        }
        PortLedger.recordObservedAll(serverId, "127.0.0.1", new ArrayList<>(published), "tcp",
            InstanceModel.MODEL_ID, instanceId, null);
        return true;
    }
}
