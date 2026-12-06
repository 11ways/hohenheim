package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.GameProxyBackendModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.WorkloadLinkKind;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;

/**
 * A game proxy and each of its backend apps share a link network (GameDomains): egress OPEN, the proxy lane's
 * declaration.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class GameLinkKind implements WorkloadLinkKind {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("game_proxy_link");
    }

    @Override
    public HohenheimRoles.@NonNull Role role() {
        return HohenheimRoles.Role.INSTANCES;
    }

    @Override
    public @NonNull List<WorkloadLinks.Live> live() {
        List<WorkloadLinks.Live> live = new ArrayList<>();
        GameDomains.liveLinkHandles().forEach((serverId, handles) -> {
            for (String handle : handles) {
                live.add(new WorkloadLinks.Live(serverId, handle, Egress.OPEN));
            }
        });
        return live;
    }

    @Override
    public @NonNull List<WorkloadLinks.Membership> membershipsOf(InstanceService.@NonNull Resolved resolved,
                                                                 int instanceId) {
        return GameDomains.memberships(instanceId);
    }

    /** A proxy reaches each of its backend apps; a backend app is reached by its proxy. */
    @Override
    public @NonNull List<WorkloadLinks.Seen> seenFrom(int appId) {
        List<WorkloadLinks.Seen> seen = new ArrayList<>();
        InstanceModel apps = Models.get(InstanceModel.class);
        for (Row backend : Models.get(GameProxyBackendModel.class).findByInstanceId(appId)) {
            int proxyId = backend.get(GameProxyBackendModel.PROXY_INSTANCE_ID);
            int backendId = backend.get(GameProxyBackendModel.BACKEND_INSTANCE_ID);
            boolean proxy = proxyId == appId;
            int other = proxy ? backendId : proxyId;
            Row otherApp = apps.findById(other);
            String name = otherApp == null ? String.valueOf(other) : InstanceModel.nameOf(otherApp);
            seen.add(new WorkloadLinks.Seen(proxy ? WorkloadLinks.Direction.CONNECTED_TO
                    : WorkloadLinks.Direction.REACHES_IT, "game_proxy:" + other,
                HohenheimMicrocopy.APP_NETWORK.of(proxy ? "app_network_proxy_backend" : "app_network_proxy")
                    .withArg("app", name), InstanceModel.MODEL_ID, other));
        }
        return seen;
    }
}
