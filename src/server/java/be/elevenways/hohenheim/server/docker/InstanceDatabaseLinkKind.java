package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.WorkloadLinkKind;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * An app and a database it is attached to share a link network (InstanceDatabaseNetworks): egress NONE, as the
 * database's own network was declared and a second interface must not widen it; the app's connections over it are
 * counted, as internal.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class InstanceDatabaseLinkKind implements WorkloadLinkKind {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("instance_database_link");
    }

    @Override
    public HohenheimRoles.@NonNull Role role() {
        return HohenheimRoles.Role.INSTANCES;
    }

    @Override
    public @NonNull List<WorkloadLinks.Live> live() {
        List<WorkloadLinks.Live> live = new ArrayList<>();
        InstanceDatabaseNetworks.liveLinks().forEach((serverId, links) -> {
            for (InstanceDatabaseNetworks.Link link : links) {
                live.add(new WorkloadLinks.Live(serverId, link.handle(), Egress.NONE, link.ownerId(),
                    link.databaseId()));
            }
        });
        return live;
    }

    @Override
    public @NonNull List<WorkloadLinks.Membership> membershipsOf(InstanceService.@NonNull Resolved resolved,
                                                                 int instanceId) throws IOException {
        return InstanceDatabaseNetworks.memberships(resolved, instanceId);
    }
}
