package be.elevenways.hohenheim.server.stack;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.WorkloadLinkKind;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * A lowered stack's services share its one network (StackInstances); severing it leaves every service running on its
 * own verified network.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class StackLinkKind implements WorkloadLinkKind {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("stack_link");
    }

    @Override
    public HohenheimRoles.@NonNull Role role() {
        return HohenheimRoles.Role.STACKS;
    }

    @Override
    public @NonNull List<WorkloadLinks.Live> live() {
        List<WorkloadLinks.Live> live = new ArrayList<>();
        StackInstances.liveLinkHandles().forEach((serverId, handles) -> {
            for (String handle : handles) {
                live.add(new WorkloadLinks.Live(serverId, handle, StackServiceKind.EGRESS));
            }
        });
        return live;
    }

    @Override
    public @NonNull List<WorkloadLinks.Membership> membershipsOf(InstanceService.@NonNull Resolved resolved,
                                                                 int instanceId) throws IOException {
        return StackInstances.memberships(resolved, instanceId);
    }
}
