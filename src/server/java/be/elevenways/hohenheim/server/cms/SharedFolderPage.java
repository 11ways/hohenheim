package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.host.RemoteMounts;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.shared.SharedFolderPageView;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * A shared folder's one page (board FO153 screen 3, FO183 screen 2): where it lives, what it holds and the room left,
 * the apps using it with each one's Take away, the group its writers share, and how the reader opens it from his
 * computers with his Make a file password, which shows the password made once, and for whoever manages its server the
 * computers it is opened to by NFS.
 *
 * AIDEV-NOTE: a Take away is the use resource's own confirmed delete (CmsSupport.deleteOffers), the same delete the
 * tool's removal runs; a running app keeps the mount until its next restart, so its row stays, says so and offers that
 * app's own Restart, as does a row given or changed after the app started (SharedFolders.waits).
 *
 * AIDEV-NOTE: a person the folder is shared with opens this page too (/manage): he reads how he opens it and who may,
 * never where it lives on its server, its apps or its group, which are its server's facts.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SharedFolderPage implements RecordTab.Rendered<Row> {

    @Override public @NonNull Identifier id() { return HohenheimIds.id("shared_folder_page"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SHARED_FOLDER.of("sf_singular"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SUMMARY; }
    @Override public @NonNull Icon icon() { return Icon.of("folder-tree"); }

    @Override
    public boolean visibleFor(@NonNull Row folder, @NonNull AccessContext access) {
        return HohenheimAccess.hasFolderCapability(access, folder.get(SharedFolderModel.ID),
            HohenheimCapabilities.FILES_READ);
    }

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(ServedFolderScreens.MAKE_PASSWORD_PLACED, ServedFolderScreens.SHARE_PLACED,
            NfsOpeningParts.OPEN_PLACED);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row folder) {
        Integer folderId = folder.get(SharedFolderModel.ID);
        String pageUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.SHARED_FOLDERS, folderId, this.slug())
            .toUrl();
        boolean manages = HohenheimAccess.isAdmin(request.access());
        List<Row> uses = manages ? Models.get(SharedFolderUseModel.class).findOf(folderId) : List.of();
        List<Integer> appIds = new ArrayList<>();
        uses.forEach(use -> appIds.add(use.get(SharedFolderUseModel.INSTANCE_ID)));
        Map<Integer, String> names = new HashMap<>();
        List<Row> apps = appIds.isEmpty() ? List.of()
            : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(appIds)).all();
        Map<Integer, Row> appsById = new HashMap<>();
        for (Row app : apps) {
            names.put(app.get(InstanceModel.ID), InstanceModel.nameOf(app));
            appsById.put(app.get(InstanceModel.ID), app);
        }
        Map<Integer, Row> runtimes = ApplicationReleases.runtimeRows(apps);
        Function<Row, @Nullable InvokeActionState> takeAways = CmsSupport.deleteOffers(request,
            HohenheimSlugs.SHARED_FOLDER_USES, uses, pageUrl);
        Function<Row, @Nullable InvokeActionState> restarts = CmsSupport.rowOffers(request, HohenheimSlugs.INSTANCES,
            apps, pageUrl, InstanceOperations.RESTART_NOW.id());
        Microcopy takeAwayLabel = HohenheimMicrocopy.SHARED_FOLDER.of("sf_take_away");
        List<SharedFolderPageView.Use> rows = new ArrayList<>();
        boolean remote = RemoteFolders.isRemote(folder);
        Instant awaySince = folder.get(SharedFolderModel.AWAY_SINCE);
        String machine = String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_ADDRESS));
        for (Row use : uses) {
            int appId = use.get(SharedFolderUseModel.INSTANCE_ID);
            String href = AdminRecordLinks.detailUrl(InstanceModel.MODEL_ID, String.valueOf(appId));
            boolean takenAway = use.get(SharedFolderUseModel.TAKEN_AWAY_AT) != null;
            InvokeActionState takeAway = takenAway ? null : takeAways.apply(use);
            Row app = appsById.get(appId);
            boolean waits = app != null && SharedFolders.waits(use, runtimes.getOrDefault(appId, app));
            rows.add(new SharedFolderPageView.Use(String.valueOf((Object) use.get(SharedFolderUseModel.ID)),
                names.getOrDefault(appId, String.valueOf(appId)), href == null ? "" : href,
                String.valueOf((Object) use.get(SharedFolderUseModel.CONTAINER_PATH)),
                HohenheimMicrocopy.SHARED_FOLDER.of(Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES))
                    ? "sf_read_write" : "sf_read_only"),
                waits ? HohenheimMicrocopy.SHARED_FOLDER.of(takenAway ? "sf_use_leaves" : "sf_use_arrives")
                    : remote && awaySince != null && app != null
                        && InstanceModel.STATUS_ERROR.equals(
                            runtimes.getOrDefault(appId, app).get(InstanceModel.STATUS))
                        ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_use_waits_machine").withArg("machine", machine)
                        : null,
                takeAway == null ? null : takeAway.withLabel(takeAwayLabel),
                waits && app != null ? restarts.apply(app) : null));
        }
        Map<Integer, StorageAreas.Area> areas = SharedFolders.areasOf(List.of(folder));
        Microcopy livesOn = SharedFolderParts.livesOn(folder, areas);
        SharedFolderPageView view;
        if (remote) {
            // What the minute's watch last found, with when: the page never waits on the other machine.
            RemoteMounts.Facts facts = RemoteFolders.seen(folder);
            Instant seenAt = folder.get(SharedFolderModel.REMOTE_SEEN_AT);
            Long held = facts.usedBytes();
            Microcopy holds = held == null ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_holds_unmeasured")
                : HohenheimMicrocopy.SHARED_FOLDER.of("sf_holds_bytes").withArg("used", held);
            Microcopy roomLeft = facts.freeBytes() == null ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_holds_unmeasured")
                : HohenheimMicrocopy.SHARED_FOLDER.of("sf_room_remote").withArg("left", facts.freeBytes())
                    .withArg("size", facts.sizeBytes() == null ? 0L : facts.sizeBytes()).withArg("machine", machine);
            Microcopy owner = RemoteFolders.usesKerberos(folder)
                ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_files_kerberos").withArg("machine", machine)
                    .withArg("principal", String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_PRINCIPAL)))
                    .withArg("uid", String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_UID)))
                : facts.owner() == null ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_files")
                    .withArg("machine", machine)
                : HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_files_owner").withArg("machine", machine)
                    .withArg("owner", facts.owner().split(" ")[0]).withArg("group", facts.owner().split(" ")[1])
                    .withArg("mode", facts.owner().split(" ")[2]);
            Microcopy seen = seenAt == null ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_not_seen")
                : facts.known() ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_seen").withArg("at", seenAt)
                : HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_seen_unknown").withArg("machine", machine)
                    .withArg("at", seenAt);
            String refusal = folder.get(SharedFolderModel.REMOTE_REFUSAL);
            view = new SharedFolderPageView(livesOn, holds, roomLeft, rows, owner,
                awaySince == null ? null : HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_away")
                    .withArg("machine", machine).withArg("since", awaySince),
                awaySince == null ? null : HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_away_detail")
                    .withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME)))
                    .withArg("machine", machine),
                HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_computers").withArg("machine", machine), seen,
                refusal == null ? null : HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_refused")
                    .withArg("reason", refusal), manages, null, ServedFolderScreens.madePassword(request), null, null);
        } else {
            Long used = SharedFolders.usedBytes(folder);
            Long quota = folder.get(SharedFolderModel.QUOTA_BYTES);
            Microcopy holds = used == null ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_holds_unmeasured")
                : HohenheimMicrocopy.SHARED_FOLDER.of("sf_holds_bytes").withArg("used", used);
            // A folder whose server has no area has no area's room to fill: its room is unmeasured, never "it may
            // fill" the no-area words.
            Microcopy roomLeft = SharedFolderParts.NO_AREA.equals(livesOn.key())
                ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_holds_unmeasured")
                : quota == null || quota <= 0
                ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_room_area").withArg("area", livesOn)
                : HohenheimMicrocopy.SHARED_FOLDER.of("sf_room_limit").withArg("left",
                    Math.max(0L, quota - (used == null ? 0L : used))).withArg("size", quota);
            String refused = folder.get(SharedFolderModel.LEDGER_REFUSAL);
            // A folder of this server has its group from its make on; a row written past that make (a hand-seeded dev
            // row) has none, and its line is left out as its read leaves the field out, never "group null".
            Integer group = folder.get(SharedFolderModel.GROUP_ID);
            view = new SharedFolderPageView(livesOn, holds, roomLeft, rows, group == null ? null
                : HohenheimMicrocopy.SHARED_FOLDER.of(refused == null ? "sf_group_line" : "sf_group_line_refused")
                    .withArg("group", String.valueOf(group))
                    .withArg("reason", refused == null ? "" : refused), null, null, null, null, null, manages,
                ServedFolderScreens.fromComputers(request, folder,
                    CmsSupport.tabAction(request, ServedFolderScreens.MAKE_PASSWORD_PLACED,
                        HohenheimSlugs.SHARED_FOLDERS, folder, this.slug(), pageUrl),
                    CmsSupport.tabAction(request, ServedFolderScreens.SHARE_PLACED, HohenheimSlugs.SHARED_FOLDERS,
                        folder, this.slug(), pageUrl),
                    NfsOpeningParts.page(request, folder, CmsSupport.tabAction(request, NfsOpeningParts.OPEN_PLACED,
                        HohenheimSlugs.SHARED_FOLDERS, folder, this.slug(), pageUrl), pageUrl)),
                ServedFolderScreens.madePassword(request), manages ? AccessRepairs.lastWords(folder) : null,
                manages ? AccessRepairs.keptWords(folder, areas.get((Integer) folder.get(SharedFolderModel.ID)))
                    : null);
        }

        Map<String, Object> vars = new HashMap<>();
        vars.put("title", String.valueOf((Object) folder.get(SharedFolderModel.NAME)));
        vars.put("head", recordHead(request.conduit()));
        vars.put("view", view);
        return new RenderTemplateResult(HohenheimTemplateIds.SHARED_FOLDER_PAGE, vars);
    }
}
