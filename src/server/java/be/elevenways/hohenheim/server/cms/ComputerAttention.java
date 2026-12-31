package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.computers.ComputerCare;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.function.IntPredicate;

import static be.elevenways.hohenheim.server.cms.AttentionItems.item;

/**
 * The dashboards' items of the places computers back up into: a computer that fell silent, one that removed much of its
 * backups, a full place and a damaged one (board FO304, "On the dashboard, under Needs attention").
 *
 * AIDEV-NOTE: each comes with the message its people got and goes when what it says is over: it reads what the care of
 * a place stored, and asks no server.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ComputerAttention {

    private ComputerAttention() {
    }

    /**
     * @param panel the panel its links open in
     * @param shown whether its reader is told of the place of this app
     */
    static void places(@NonNull List<AttentionItem> items, @NonNull String panel, @NonNull IntPredicate shown) {
        for (ComputerCare.Trouble trouble : ComputerCare.troubles(Now.instant())) {
            int id = trouble.place().get(InstanceModel.ID);
            if (shown.test(id)) {
                items.add(item(trouble.grave() ? AttentionSeverity.ERROR : AttentionSeverity.WARNING, "box-archive",
                    trouble.title(), trouble.detail(), CmsRoutes.subpage(panel, HohenheimSlugs.INSTANCES, id,
                        RecordOverview.SLUG), HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_app")
                        .withArg("name", InstanceModel.nameOf(trouble.place()))));
            }
        }
    }
}
