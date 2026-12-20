package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.files.LeftSiteFiles;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.instance.KeptOldVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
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
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * What a removal left on a server that no app's page names: the old volumes of containers no stored app's row names
 * (KeptOldVolumes' server list), the directories of removed shared folders not destroyed yet (SharedFolders.leftOn)
 * and, on this installation's own server, the folders of sites deleted for good their storage still holds
 * (LeftSiteFiles). Said on the server's page and in its read; the old volumes and the sites' folders go by the
 * server's own removals.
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

    /** Removes the folders of deleted sites the server keeps from their storages; answers how many went. */
    static final Operation<Row, Void, Integer> DROP_LEFT_SITE_FILES =
        StorageAreaActions.onServer("drop_left_site_files")
        .icon(Icon.of("trash-can"))
        .result(Integer.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.attach(DROP_OLD_VOLUMES)
            .applies(server -> !KeptOldVolumes.onServer(server).isEmpty())
            .handle(call -> KeptOldVolumes.removeOnServer(call.subject()));
        OperationHandlers.attach(DROP_LEFT_SITE_FILES)
            .applies(server -> !LeftSiteFiles.on(server).isEmpty())
            // Called again once nothing is kept, it says so: there is nothing to remove.
            .notApplicable(server -> new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "server "
                + server.get(HostModel.ID) + " keeps no files of deleted sites", HohenheimMicrocopy.VIOLATIONS
                .of("site_files_left_none").withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))))
            .handle(call -> LeftSiteFiles.remove(call.subject()));
    }

    private ServerLeftovers() {
    }

    /** @return its removals' placements on a server's record, each offered while it keeps any, confirmed destructive */
    static @NonNull List<PanelAction<Row>> placed() {
        return List.of(PanelAction.<Row, Integer>places(DROP_OLD_VOLUMES, ActionPlacement.ROW,
                (request, removed) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.SERVER_OVERVIEW.of("server_old_volumes_dropped_toast")
                        .withArg("server", String.valueOf((Object) request.subject().get(HostModel.NAME)))
                        .withArg("count", removed == null ? 0 : removed)))
            .inlineInRow(false)
            .style(ActionStyle.DESTRUCTIVE)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.HOHENHEIM.of("drop_server_old_volumes"),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("drop_server_old_volumes_confirm"), ActionStyle.DESTRUCTIVE))
            .build(),
            PanelAction.<Row, Integer>places(DROP_LEFT_SITE_FILES, ActionPlacement.ROW,
                (request, removed) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.SERVER_OVERVIEW.of("left_site_files_dropped_toast")
                        .withArg("count", removed == null ? 0 : removed)))
            .inlineInRow(false)
            .style(ActionStyle.DESTRUCTIVE)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.HOHENHEIM.of("drop_left_site_files"),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("drop_left_site_files_confirm"), ActionStyle.DESTRUCTIVE))
            .build());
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

    /** @return the folders of deleted sites the server keeps, in words naming the call removing them, null for none */
    static @Nullable Microcopy siteFilesLeft(@NonNull Row server) {
        List<LeftSiteFiles.Left> left = LeftSiteFiles.on(server);
        if (left.isEmpty()) {
            return null;
        }
        List<Microcopy> each = new ArrayList<>();
        for (LeftSiteFiles.Left folder : left) {
            each.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("left_site_files_folder").withArg("folder", folder.folder())
                .withArg("storage", folder.storage()).withArg("site", folder.siteName()).withArg("at", folder.at()));
        }
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("left_site_files_body").withArg("count", left.size())
            .withArg("folders", each).withArg("code", LeftSiteFiles.codeOf(server));
    }

    /**
     * What a server's read says of what removals left there: one line for its old volumes, one for the directories of
     * removed shared folders, one for the folders of deleted sites; nothing for a server that has none of them.
     *
     * @return per server key its lines
     */
    static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                     @NonNull AccessContext access) {
        return ServerMachines.readLines(keys, (server, all, controllerId) -> {
            List<RecordReadLines.Line> said = new ArrayList<>(ServerMachines.line("old_volumes", access,
                oldVolumes(server)));
            said.addAll(ServerMachines.line("shared_folders_left", access, foldersLeft(server)));
            said.addAll(ServerMachines.line("site_files_left", access, siteFilesLeft(server)));
            return said;
        });
    }
}
