package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The observer of the {@code releasing} port claims on an Incus server: each claim of an app is settled to what the
 * app's instance forwards there now, by the ledger's one settle rule ({@link PortLedger#settleObserved}).
 *
 * AIDEV-NOTE: the Docker reconcile observes releasing claims through its daemon's listings, and an Incus server had
 * no observer at all, so a claim parked outside an in-place port update (a teardown that failed, a deleted record)
 * stayed releasing for good. A NAT proxy binds no socket, so the instance's state and definition are the only
 * witnesses: a stopped or absent instance forwards nothing, a running one what its definition declares. A claim of
 * another owner, and one whose instance the daemon could not answer for, is kept as it is.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class IncusReleasingClaims {

    private IncusReleasingClaims() {
    }

    /**
     * Settles the server's releasing claims of apps to what their instances forward, one daemon read per app.
     *
     * @param serverId the server whose daemon {@code incus} addresses
     * @return how many claims changed
     */
    public static int sweep(int serverId, @NonNull IncusClient incus) {
        Map<Integer, List<InstanceStatus.PublishedPort>> forwarding = new HashMap<>();
        Set<Integer> unanswered = new HashSet<>();
        int settled = 0;
        for (Row claim : PortLedger.releasingClaimsOf(serverId)) {
            Integer owner = claim.get(PortAllocationModel.OWNER_ID);
            if (owner == null || !InstanceModel.MODEL_ID.toString().equals(claim.get(PortAllocationModel.OWNER_MODEL))
                    || unanswered.contains(owner)) {
                continue;
            }
            List<InstanceStatus.PublishedPort> ports = forwarding.get(owner);
            if (ports == null) {
                ports = IncusPublishedPorts.forwarding(incus, ControllerScope.handle(ControllerScope.KIND_INSTANCE,
                    owner));
                if (ports == null) {
                    unanswered.add(owner);
                    continue;
                }
                forwarding.put(owner, ports);
            }
            if (PortLedger.settleObserved(claim, keys(ports))) {
                settled++;
            }
        }
        if (settled > 0 || !unanswered.isEmpty()) {
            Blast.log("INCUS PORTS: server", serverId, "- settled", settled, "releasing claim(s) to what their apps"
                + " forward; kept those of apps", unanswered, "the daemon could not answer for");
        }
        return settled;
    }

    /** @return each binding as {@link PortLedger#publishedPort} spells it */
    private static @NonNull Set<String> keys(@NonNull List<InstanceStatus.PublishedPort> ports) {
        Set<String> keys = new HashSet<>();
        for (InstanceStatus.PublishedPort port : ports) {
            keys.add(PortLedger.publishedPort(port.hostPort(), port.protocol()));
        }
        return keys;
    }
}
