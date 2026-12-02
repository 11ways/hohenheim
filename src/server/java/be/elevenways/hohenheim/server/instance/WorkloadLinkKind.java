package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.protoblast.common.annotation.BlastDiscoverable;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;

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
}
