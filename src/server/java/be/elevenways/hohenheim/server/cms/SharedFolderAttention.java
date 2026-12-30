package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.instance.RefusedApps;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.server.cms.AttentionItems.item;

/**
 * What needs attention of the shared folders: an app that cannot write in a folder it was given, from what the folder's
 * last look stored, asking no server.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class SharedFolderAttention {

    private SharedFolderAttention() {
    }

    /** Each app refused write, in plain words with the one step that puts it right; it goes once a look finds it writes. */
    static void refusedApps(@NonNull List<AttentionItem> items) {
        Map<Row, AccessRepairs.Kept> refusing = new LinkedHashMap<>();
        List<Integer> apps = new ArrayList<>();
        for (Row folder : Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ACCESS_KEPT.isNotNull())
                .all()) {
            AccessRepairs.Kept kept = AccessRepairs.keptOf(folder);
            if (kept != null && !kept.standing().refused().isEmpty()) {
                refusing.put(folder, kept);
                kept.standing().refused().forEach(refusal -> apps.add(refusal.app()));
            }
        }
        Map<Integer, String> names = RefusedApps.namesOf(apps);
        refusing.forEach((folder, kept) -> {
            for (RefusedApps.Refusal refusal : kept.standing().refused()) {
                String app = names.get(refusal.app());
                if (app == null) {
                    continue;
                }
                items.add(item(refusal.why() == RefusedApps.Why.NOW ? AttentionSeverity.INFO
                    : AttentionSeverity.WARNING, "folder-tree", HohenheimMicrocopy.ATTENTION_TITLE
                        .of("shared_folder_refused").withArg("app", app)
                        .withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME))),
                    RefusedApps.words(refusal, app, folder, kept.said()),
                    CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS,
                        folder.get(SharedFolderModel.ID), HohenheimSlugs.Tab.SUMMARY),
                    HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_shared_folder")));
            }
        });
    }
}
