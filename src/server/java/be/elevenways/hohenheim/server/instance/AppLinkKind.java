package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;
import java.io.IOException;
import java.util.List;

/**
 * One app may reach another app of its server (AppLinks): egress NONE, the link carries the two apps' traffic to
 * each other and nothing else.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class AppLinkKind implements WorkloadLinkKind {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("app_link");
    }

    @Override
    public HohenheimRoles.@NonNull Role role() {
        return HohenheimRoles.Role.INSTANCES;
    }

    @Override
    public @NonNull List<WorkloadLinks.Live> live() {
        return AppLinks.live();
    }

    @Override
    public @NonNull List<WorkloadLinks.Membership> membershipsOf(InstanceService.@NonNull Resolved resolved,
                                                                 int instanceId) throws IOException {
        return AppLinks.memberships(resolved);
    }

    @Override
    public @NonNull List<WorkloadLinks.Seen> seenFrom(int appId) {
        return AppLinks.seenFrom(appId);
    }
}
