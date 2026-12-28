package be.elevenways.hohenheim.server.runtime;

import be.elevenways.protoblast.common.async.ProgressSink;
import java.io.IOException;
import java.util.List;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE driver seam of the instance tier: five single-shot operations, typed outcomes,
 * NO streaming. Streaming (stats, follow-logs, attach, TTY exec) is a SECOND transport
 * contract -- it cannot be patched into the single-shot Docker transport and
 * must never be bolted onto this interface method by method.
 *
 * AIDEV-NOTE: this seam exists so the next driver (Incus: HTTPS + client certs, a
 * different shape entirely) is an implementation, not a rewrite. DockerClient must
 * never BE the seam; DockerInstanceRuntime wraps it.
 */
public interface InstanceRuntime {

    /**
     * Create the workload WITHOUT starting it. The spec's owner labels are stamped here,
     * at create -- onto the workload AND every named volume's creation options -- because
     * a crash between create and the port readback must still leave the resource
     * attributable, and a volume keeps the labels it was born with forever.
     *
     * @return the runtime handle ({@code spec.handle()} confirmed by the daemon)
     * @throws IOException when the daemon refuses, an unowned same-named resource exists,
     *                     or the daemon cannot be reached
     */
    @NonNull String create(@NonNull InstanceSpec spec) throws IOException;

    /**
     * {@link #create(InstanceSpec)} telling {@code progress} how far its long work is (an imported machine's upload);
     * a driver whose create has no such work ignores it.
     */
    default @NonNull String create(@NonNull InstanceSpec spec, @NonNull ProgressSink progress) throws IOException {
        return create(spec);
    }

    /**
     * Makes the spec's image present as {@link #create} would, so that a workload is stopped only once it is; a driver
     * whose create replaces nothing has no such work.
     *
     * @throws IOException when the image could not be fetched
     */
    default void fetchImage(@NonNull InstanceSpec spec) throws IOException {
    }

    /** @throws IOException when the daemon did not confirm the start */
    void start(@NonNull String handle) throws IOException;

    /** @throws IOException when the daemon did not confirm the stop within the grace window */
    void stop(@NonNull String handle, int graceSeconds) throws IOException;

    /**
     * Remove the workload, VERIFIED: the daemon confirmed removal or answered "not found"
     * (observed absent). Named volumes are NOT removed -- a volume is the one
     * unrecoverable resource, and its removal stays an explicit operator decision.
     *
     * @throws IOException when the daemon is UNREACHABLE or refuses -- absent is success,
     *                     unreachable never is; a caller must not treat this as gone
     */
    void destroy(@NonNull String handle) throws IOException;

    /** Typed live status; never throws (see {@link ContainerState}). */
    @NonNull InstanceStatus status(@NonNull String handle);

    /**
     * Asks the daemon whether it answers now, touching no workload.
     *
     * AIDEV-NOTE: the default fails closed: a runtime that cannot be asked never counts as one that answers.
     *
     * @throws IOException naming why it does not answer
     */
    default void requireAnswers() throws IOException {
        throw new IOException("this runtime cannot be asked whether its daemon answers");
    }

    /**
     * The daemon's evidence for reconciliation, with ownership: a name collision is no observation of our guest.
     * @param probe whether to also probe inside a running guest (never needed for a power reading)
     */
    default @NonNull InstanceStatus observedStatus(@NonNull InstanceSpec spec, boolean probe) {
        if (this instanceof WorkloadAttribution attribution) {
            try {
                return switch (attribution.claimOf(spec)) {
                    case OURS -> status(spec.handle());
                    case ABSENT -> new InstanceStatus(ContainerState.ABSENT, null);
                    case FOREIGN -> new InstanceStatus(ContainerState.UNREACHABLE, null);
                };
            } catch (IOException unanswered) {
                return new InstanceStatus(ContainerState.UNREACHABLE, null);
            }
        }
        return new InstanceStatus(ContainerState.UNREACHABLE, null);
    }

    /**
     * Whether new memory and cpu ceilings reach a RUNNING workload in place, through {@link #updateCeilings}; false
     * means the ceilings are stamped at create and only a workload made anew carries them (Docker's).
     *
     * AIDEV-NOTE: the fact the resize lane asks instead of naming a driver: InstanceResize used to recreate every
     * live workload because a Docker cgroup ceiling has no update path, which was never true of an Incus container.
     */
    default boolean updatesCeilingsInPlace() {
        return false;
    }

    /**
     * Apply {@code spec}'s memory and cpu ceilings to its running workload without restarting it.
     *
     * @throws IOException when the daemon refuses or does not keep them, or this driver has no such path
     */
    default void updateCeilings(@NonNull InstanceSpec spec) throws IOException {
        throw new IOException("This driver cannot change the ceilings of '" + spec.handle()
            + "' while it runs; a workload made anew carries them.");
    }

    /**
     * Whether a saved change of published ports reaches a RUNNING workload in place, through
     * {@link #updatePublications}; false means only a workload made anew publishes them (Docker's port bindings are
     * stamped at create).
     */
    default boolean updatesPublicationsInPlace() {
        return false;
    }

    /**
     * Publish exactly {@code spec}'s publications, their host ports claimed, from its running workload without
     * restarting it.
     *
     * @throws IOException when the daemon refuses, or this driver has no such path
     */
    default void updatePublications(@NonNull InstanceSpec spec) throws IOException {
        throw new IOException("This driver cannot change the published ports of '" + spec.handle()
            + "' while it runs; a workload made anew publishes them.");
    }

    /**
     * Whether the stopped workload was stopped by its server going down while it ran, and its daemon leaves its start
     * to Hohenheim ({@link #applyServerStartPolicy}); false when the daemon cannot be asked.
     *
     * AIDEV-NOTE: false for a daemon that starts nothing itself (Docker: Hohenheim creates no container with a restart
     * policy, so its crash policy alone brings one back).
     */
    default boolean stoppedByItsServer(@NonNull String handle) {
        return false;
    }

    /**
     * Make the daemon leave the start of this controller's workloads after its own start to Hohenheim, which starts
     * them in their declared order, or start them itself again; a daemon that starts nothing itself has nothing to do.
     *
     * @throws IOException when the daemon refuses
     */
    default void applyServerStartPolicy(boolean controllerStarts) throws IOException {
    }

    /**
     * Change a card on a network of one's own on the workload at once, running or stopped: {@code was} null gives it
     * a card it joins with, {@code now} null takes one off, so a member reaches the network from the moment it joins
     * and nothing on it from the moment it leaves; otherwise the card is written as {@code now} says (a gateway's card
     * follows its place). A workload never made has nothing to change, a card it holds already is not given again,
     * and a driver whose workloads carry no card (no {@link SpecFeature#OWN_NETWORK}) has none. A card that would
     * become the workload's connection is no change here: it is the workload's next start's (InstanceResize).
     *
     * @param was   the card as the member rows gave it, which names the device; null for a card it joins with
     * @param after every card the workload holds once the change is made, the others of its networks among them: a
     *              driver that sets a guest's own network up from inside (IncusGuestCards) writes these there and
     *              takes every other card of Hohenheim's out of it, and a Docker app's routes are made exactly theirs
     * @return what setting the card up inside the guest did that its operator is told
     * @throws IOException when the daemon refuses, or the guest's card cannot be set up inside it (nothing of the
     *                     change is then left on the workload)
     */
    default @NonNull GuestCardOutcome changeCard(@NonNull String handle, @Nullable NetworkCard was,
                                                 @Nullable NetworkCard now, @NonNull List<NetworkCard> after)
            throws IOException {
        return GuestCardOutcome.NONE;
    }

    /**
     * Sets the workload's managed cards up inside it again as {@code cards} declare them (a member of one of its
     * networks joined, left or was renamed); a driver that sets no card up from inside writes nothing and says so.
     *
     * @throws IOException when the guest cannot be set up, nothing of it changed
     */
    default @NonNull GuestCardOutcome settleCards(@NonNull String handle, @NonNull List<NetworkCard> cards)
            throws IOException {
        return GuestCardOutcome.untouched(cards);
    }

    /**
     * Brings the ranges a running workload sends over its cards ({@link NetworkCard#routes}) level with what
     * {@code cards} say, without a restart: what its network reaches over the VPN changed.
     *
     * @throws IOException when the workload could not be given or relieved of a route
     */
    default @NonNull GuestCardOutcome settleRoutes(@NonNull String handle, @NonNull List<NetworkCard> cards)
            throws IOException {
        return this.settleCards(handle, cards);
    }

    /**
     * Makes the groups of the shared folders a RUNNING guest writes in exactly {@code groups} in its own database, root
     * a member of each, and removes the ones Hohenheim gave it before ({@link GuestGroup#PREFIX}) that it no longer
     * writes in; a driver whose guests keep no group database of Hohenheim's (Docker: its groups ride the create) has
     * nothing to do.
     *
     * @throws IOException a {@code DeployFailure.Named} when the guest lacks the tools or holds a number under a group
     *                     of its own: nothing was changed then
     */
    default void settleGuestGroups(@NonNull String handle, @NonNull List<GuestGroup> groups) throws IOException {
    }
}
