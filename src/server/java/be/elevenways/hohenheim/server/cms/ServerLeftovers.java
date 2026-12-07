package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.instance.KeptOldVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a removal left on a server that no app's page names: the old volumes of containers no stored app's row names
 * (KeptOldVolumes' server list) and the directories of removed shared folders not destroyed yet (SharedFolders.leftOn).
 * Said on the server's page and in its read; the old volumes go by the server's own removal of them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ServerLeftovers {

    /** Removes the old volumes the server's own list keeps; answers how many went. */
    static final Operation<Row, Void, Integer> DROP_OLD_VOLUMES = StorageAreaActions.onServer("drop_server_old_volumes")
        .icon(Icon.of("trash-can"))
        .verb(HohenheimVerbs.DROP_OLD_VOLUMES)
        .result(Integer.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.attach(DROP_OLD_VOLUMES)
            .applies(server -> !KeptOldVolumes.onServer(server).isEmpty())
            .handle(call -> KeptOldVolumes.removeOnServer(call.subject()));
    }

    private ServerLeftovers() {
    }

    /** @return its placement on a server's record, offered while it keeps any, with a destructive confirmation */
    static @NonNull PanelAction<Row> placed() {
        return PanelAction.<Row, Integer>places(DROP_OLD_VOLUMES, ActionPlacement.ROW,
                (request, removed) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.SERVER_OVERVIEW.of("server_old_volumes_dropped_toast")
                        .withArg("server", String.valueOf((Object) request.subject().get(HostModel.NAME)))
                        .withArg("count", removed == null ? 0 : removed)))
            .inlineInRow(false)
            .style(ActionStyle.DESTRUCTIVE)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.HOHENHEIM.of("drop_server_old_volumes"),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("drop_server_old_volumes_confirm"), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /** @return the old volumes the server keeps, in words, null for none */
    static @Nullable Microcopy oldVolumes(@NonNull Row server) {
        List<KeptOldVolumes.OnServer> kept = KeptOldVolumes.onServer(server);
        if (kept.isEmpty()) {
            return null;
        }
        List<Microcopy> each = new ArrayList<>();
        for (KeptOldVolumes.OnServer volume : kept) {
            each.add(volume.owner().isEmpty()
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("server_old_volume").withArg("path", volume.path())
                    .withArg("container", volume.container())
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("server_old_volume_owned").withArg("path", volume.path())
                    .withArg("container", volume.container()).withArg("owner", volume.owner()));
        }
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("server_old_volumes_body").withArg("count", kept.size())
            .withArg("volumes", each);
    }

    /** @return the removed shared folders whose directory is still on the server, in words, null for none */
    static @Nullable Microcopy foldersLeft(@NonNull Row server) {
        List<SharedFolders.Left> left = SharedFolders.leftOn(server);
        if (left.isEmpty()) {
            return null;
        }
        List<Microcopy> each = new ArrayList<>();
        for (SharedFolders.Left folder : left) {
            each.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("shared_folder_left").withArg("path", folder.path())
                .withArg("reason", folder.reason().words()));
        }
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("shared_folders_left_body").withArg("count", left.size())
            .withArg("folders", each);
    }

    /**
     * What a server's read says of what removals left there: one line for its old volumes, one for the directories of
     * removed shared folders; nothing for a server that has neither.
     *
     * @return per server key its lines
     */
    static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                     @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            List<RecordReadLines.Line> said = new ArrayList<>();
            Microcopy volumes = oldVolumes(server);
            if (volumes != null) {
                said.add(new RecordReadLines.Line("old_volumes", access.text(volumes)));
            }
            Microcopy folders = foldersLeft(server);
            if (folders != null) {
                said.add(new RecordReadLines.Line("shared_folders_left", access.text(folders)));
            }
            if (!said.isEmpty()) {
                lines.put(String.valueOf((Object) server.get(HostModel.ID)), said);
            }
        }
        return lines;
    }
}
