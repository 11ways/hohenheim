package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.FolderSplitModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.instance.FolderSplits;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.server.cms.AttentionItems.item;

/**
 * The folders split off a volume that nobody kept or undid: until somebody does, both sides hold the files, the
 * app's backups carry the old folder too, and neither volume can be deleted.
 *
 * AIDEV-NOTE: one read while no split is open, three however many are.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class SplitAttention {

    private SplitAttention() {
    }

    static void open(@NonNull List<AttentionItem> items, @NonNull Instant now) {
        List<Row> splits = FolderSplits.waiting(now);
        if (splits.isEmpty()) return;
        List<Integer> apps = splits.stream().map(split -> (Integer) split.get(FolderSplitModel.INSTANCE_ID)).distinct()
            .toList();
        Map<Integer, String> names = new HashMap<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(apps)).all()) {
            names.put(app.get(InstanceModel.ID), app.get(InstanceModel.NAME));
        }
        List<Row> volumes = Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.in(apps)).all();
        for (Row split : splits) {
            Integer app = split.get(FolderSplitModel.INSTANCE_ID);
            String name = split.get(FolderSplitModel.NAME);
            Instant since = split.get(FolderSplitModel.SERVES_SINCE);
            // The volume it made has its two ways on its page; one never made is asked for again on the folder's.
            Row volume = named(volumes, app, name);
            if (volume == null) volume = named(volumes, app, split.get(FolderSplitModel.FROM_NAME));
            if (volume == null) continue;
            String state = since != null ? "folder_split_open" : "folder_split_waits";
            Microcopy detail = HohenheimMicrocopy.ATTENTION_DETAIL.of(state).withArg("name", name)
                .withArg("folder", split.get(FolderSplitModel.FROM_NAME) + "/" + split.get(FolderSplitModel.BELOW))
                .withArg("since", since != null ? since : FolderSplits.lastWorkedOn(split));
            items.add(item(AttentionSeverity.WARNING, "code-branch",
                HohenheimMicrocopy.ATTENTION_TITLE.of(state).withArg("name", name)
                    .withArg("app", names.getOrDefault(app, "")), detail,
                CmsRoutes.open(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCE_VOLUMES,
                    volume.get(InstanceVolumeModel.ID)),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_volume")));
        }
    }

    private static Row named(@NonNull List<Row> volumes, @NonNull Integer app, @NonNull String name) {
        return volumes.stream().filter(volume -> Objects.equals(app, volume.get(InstanceVolumeModel.INSTANCE_ID))
            && name.equals(volume.get(InstanceVolumeModel.NAME))).findFirst().orElse(null);
    }
}
