package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.WorkloadLinkKind;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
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

    /** An app attached to a database reaches that database over their link; the database's engine reaches nothing. */
    @Override
    public @NonNull List<WorkloadLinks.Seen> seenFrom(int appId) {
        List<WorkloadLinks.Seen> seen = new ArrayList<>();
        for (Row attachment : Models.get(InstanceDatabaseModel.class).findByInstanceId(appId)) {
            Integer databaseId = attachment.get(InstanceDatabaseModel.DATABASE_ID);
            Row database = databaseId == null ? null : Models.get(DatabaseModel.class).findById(databaseId);
            if (database != null) {
                seen.add(new WorkloadLinks.Seen(WorkloadLinks.Direction.CONNECTED_TO, "database:" + databaseId,
                    HohenheimMicrocopy.APP_NETWORK.of("app_network_database")
                        .withArg("name", String.valueOf((Object) database.get(DatabaseModel.NAME))),
                    DatabaseModel.MODEL_ID, databaseId));
            }
        }
        return seen;
    }
}
