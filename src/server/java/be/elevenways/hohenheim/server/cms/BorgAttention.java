package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.backup.borg.BorgChecks;
import be.elevenways.hohenheim.server.backup.borg.BorgUpstream;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.routing.RouteTarget;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static be.elevenways.hohenheim.server.cms.AttentionItems.item;

/**
 * The dashboard's items of the Borg repositories' care: a repository a check found damaged, one whose check has not
 * run for longer than its rhythm allows, and the pinned Borg grown old or followed by a newer 1.x at its source.
 *
 * AIDEV-NOTE: every item reads the storages' stored facts (BorgChecks) and what the source said last (BorgUpstream):
 * rendering the dashboard never asks a repository or the internet.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class BorgAttention {

    /** How long a structure check may have not run before it is said: three daily turns. */
    static final Duration STRUCTURE_SILENT = Duration.ofDays(3);

    /** How long a read-back may have not run before it is said: a month and a few turns of retrying. */
    static final Duration READ_BACK_SILENT = Duration.ofDays(35);

    private BorgAttention() {
    }

    /**
     * One item per storage whose repository a check found damaged (an error, until a check of the same reach runs
     * sound), and one per storage whose newest check gave no verdict while the last that did is older than its rhythm
     * allows, or never was.
     */
    static void repositories(@NonNull List<AttentionItem> items, @NonNull Instant now) {
        for (Row storage : BorgChecks.saved()) {
            BorgChecks.Facts facts = BorgChecks.factsOf(storage);
            String name = String.valueOf((Object) storage.get(BackupTargetModel.NAME));
            BorgChecks.Ran damage = facts.damage();
            if (damage != null) {
                items.add(item(AttentionSeverity.ERROR, "box-archive", HohenheimMicrocopy.ATTENTION_TITLE
                        .of("borg_repository_damaged").withArg("name", name),
                    HohenheimMicrocopy.ATTENTION_DETAIL.of("borg_repository_damaged").withArg("damage",
                        BorgChecks.damageWords(damage)), storagePage(storage),
                    HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_storage")));
            }
            BorgChecks.Attempt unfinished = facts.unfinished();
            if (unfinished == null) {
                continue;
            }
            BorgChecks.Ran last = facts.lastRan(unfinished.kind());
            Duration silent = unfinished.kind() == BorgChecks.Kind.READ_BACK ? READ_BACK_SILENT : STRUCTURE_SILENT;
            if (last == null || last.at().plus(silent).isBefore(now)) {
                items.add(item(AttentionSeverity.WARNING, "box-archive", HohenheimMicrocopy.ATTENTION_TITLE
                        .of("borg_repository_unchecked").withArg("name", name)
                        .withArg("check", BorgChecks.kindWords(unfinished.kind())),
                    BorgChecks.unfinishedWords(unfinished, last), storagePage(storage),
                    HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_storage")));
            }
        }
    }

    /**
     * The pinned Borg as its source last said it: older than a year, or a newer 1.x there. Never an update, and
     * nothing while the source never answered.
     */
    static void pinnedBorg(@NonNull List<AttentionItem> items, @NonNull Instant now) {
        BorgUpstream.Advice advice = BorgUpstream.advice(now);
        if (advice == null) {
            return;
        }
        Microcopy detail = advice.newer() != null
            ? HohenheimMicrocopy.ATTENTION_DETAIL.of("borg_newer").withArg("pinned", advice.pinned())
                .withArg("newer", advice.newer())
            : HohenheimMicrocopy.ATTENTION_DETAIL.of("borg_pinned_old").withArg("pinned", advice.pinned())
                .withArg("released", advice.released());
        items.add(item(AttentionSeverity.INFO, "box-archive", HohenheimMicrocopy.ATTENTION_TITLE
            .of(advice.newer() != null ? "borg_newer" : "borg_pinned_old").withArg("pinned", advice.pinned()),
            detail));
    }

    private static @NonNull RouteTarget storagePage(@NonNull Row storage) {
        return CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.BACKUP_TARGETS,
            storage.get(BackupTargetModel.ID), RecordOverview.SLUG);
    }
}
