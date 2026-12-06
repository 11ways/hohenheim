package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.protoblast.common.annotation.BlastDiscoverable;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.List;

/**
 * One reason two workloads share a link network (a database attachment, a game proxy and its backend, a stack's
 * services, an app link), declared by the tier that owns the rows saying so; {@link WorkloadLinks} is where every
 * kind is read.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastDiscoverable(registrar = "be.elevenways.hohenheim.server.instance.WorkloadLinks#register")
public interface WorkloadLinkKind {

    /** Stable identity, for duplicate refusal and reporting. */
    @NonNull Identifier id();

    /** The role whose workloads this kind's link networks join; on a node without it they are not this node's. */
    HohenheimRoles.@NonNull Role role();

    /** @return every link network this kind's rows say should exist, each with its server */
    @NonNull List<WorkloadLinks.Live> live();

    /**
     * The link networks of this kind a container of the record joins before it starts; empty when the record is
     * none of this kind's business.
     *
     * @throws IOException a refusal by name when the rows cannot be honoured, such as a linked record on another
     *     server; the container must not start
     */
    @NonNull List<WorkloadLinks.Membership> membershipsOf(InstanceService.@NonNull Resolved resolved, int instanceId)
        throws IOException;

    /**
     * What this kind's rows connect one app to, and what they let reach it, as its Network tab lists them; empty when
     * the app is none of this kind's business.
     */
    @NonNull List<WorkloadLinks.Seen> seenFrom(int appId);
}
