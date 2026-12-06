package be.elevenways.hohenheim.server.stack;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.WorkloadLinkKind;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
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

    /** A stack's service reaches the other services of its stack, and they reach it, over the stack's one network. */
    @Override
    public @NonNull List<WorkloadLinks.Seen> seenFrom(int appId) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        if (app == null || !StackServiceModel.MODEL_ID.toString().equals(app.get(InstanceModel.GENERATED_FOR_MODEL))) {
            return List.of();
        }
        Integer serviceId = app.get(InstanceModel.GENERATED_FOR_ID);
        Row service = serviceId == null ? null : Models.get(StackServiceModel.class).findById(serviceId);
        Integer stackId = service == null ? null : service.get(StackServiceModel.STACK_ID);
        Row stack = stackId == null ? null : Models.get(StackModel.class).findById(stackId);
        if (stack == null) {
            return List.of();
        }
        Microcopy text = HohenheimMicrocopy.APP_NETWORK.of("app_network_stack")
            .withArg("name", String.valueOf((Object) stack.get(StackModel.NAME)));
        return List.of(new WorkloadLinks.Seen(WorkloadLinks.Direction.CONNECTED_TO, "stack:" + stackId, text,
                StackModel.MODEL_ID, stackId),
            new WorkloadLinks.Seen(WorkloadLinks.Direction.REACHES_IT, "stack:" + stackId, text,
                StackModel.MODEL_ID, stackId));
    }
}
