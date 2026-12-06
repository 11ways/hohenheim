package be.elevenways.hohenheim.server.cms;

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
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.shared.SharedFolderPageView;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * A shared folder's one page (board FO153 screen 3): where it lives, what it holds and the room left, the apps using
 * it with each one's Take away, and the group its writers share.
 *
 * AIDEV-NOTE: a Take away is the use resource's own confirmed delete (CmsSupport.deleteOffers), the same delete the
 * tool's removal runs; a running app keeps the mount until its next restart, so its row stays, says so and offers that
 * app's own Restart, as does a row given or changed after the app started (SharedFolders.waits).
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
        return HohenheimAccess.isAdmin(access);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row folder) {
        Integer folderId = folder.get(SharedFolderModel.ID);
        String pageUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.SHARED_FOLDERS, folderId, this.slug())
            .toUrl();
        List<Row> uses = Models.get(SharedFolderUseModel.class).findOf(folderId);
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
            apps, pageUrl, InstanceOperations.RESTART.id());
        Microcopy takeAwayLabel = HohenheimMicrocopy.SHARED_FOLDER.of("sf_take_away");
        List<SharedFolderPageView.Use> rows = new ArrayList<>();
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
                waits ? HohenheimMicrocopy.SHARED_FOLDER.of(takenAway ? "sf_use_leaves" : "sf_use_arrives") : null,
                takeAway == null ? null : CmsSupport.relabelled(takeAway, takeAwayLabel),
                waits && app != null ? restarts.apply(app) : null));
        }
        Long used = SharedFolders.usedBytes(folder);
        Long quota = folder.get(SharedFolderModel.QUOTA_BYTES);
        Microcopy livesOn = SharedFolderParts.livesOn(folder);
        Microcopy holds = used == null ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_holds_unmeasured")
            : HohenheimMicrocopy.SHARED_FOLDER.of("sf_holds_bytes").withArg("used", used);
        Microcopy roomLeft = quota == null || quota <= 0
            ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_room_area").withArg("area", livesOn)
            : HohenheimMicrocopy.SHARED_FOLDER.of("sf_room_limit").withArg("left",
                Math.max(0L, quota - (used == null ? 0L : used))).withArg("size", quota);
        String refused = folder.get(SharedFolderModel.LEDGER_REFUSAL);
        SharedFolderPageView view = new SharedFolderPageView(livesOn, holds, roomLeft, rows,
            HohenheimMicrocopy.SHARED_FOLDER.of(refused == null ? "sf_group_line" : "sf_group_line_refused")
                .withArg("group", String.valueOf((Object) folder.get(SharedFolderModel.GROUP_ID)))
                .withArg("reason", refused == null ? "" : refused));

        Map<String, Object> vars = new HashMap<>();
        vars.put("title", String.valueOf((Object) folder.get(SharedFolderModel.NAME)));
        vars.put("head", recordHead(request.conduit()));
        vars.put("view", view);
        return new RenderTemplateResult(HohenheimTemplateIds.SHARED_FOLDER_PAGE, vars);
    }
}
