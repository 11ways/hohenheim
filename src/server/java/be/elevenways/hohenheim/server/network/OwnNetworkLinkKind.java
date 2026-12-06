package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.WorkloadLinkKind;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Apps on one network of one's own reach each other on every port, by name and address (OwnNetworks): this says so
 * on their Network tab beside every other link.
 *
 * AIDEV-NOTE: its apps share no link network; a network's cards are given by the driver from the member rows
 * (OwnNetworks#cardsFor) and its rules are swept with the Incus isolation, so this kind declares none.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class OwnNetworkLinkKind implements WorkloadLinkKind {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("own_network");
    }

    @Override
    public HohenheimRoles.@NonNull Role role() {
        return HohenheimRoles.Role.INSTANCES;
    }

    @Override
    public @NonNull List<WorkloadLinks.Live> live() {
        return List.of();
    }

    @Override
    public @NonNull List<WorkloadLinks.Membership> membershipsOf(InstanceService.@NonNull Resolved resolved,
                                                                 int instanceId) {
        return List.of();
    }

    /** Each network the app is on, as the name and address it has there; every app on it reaches it. */
    @Override
    public @NonNull List<WorkloadLinks.Seen> seenFrom(int appId) {
        return OwnNetworks.seenFrom(appId);
    }
}
