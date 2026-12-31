package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.SiteFileBackupModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.files.SiteFileBackups;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.server.cms.AttentionItems.item;

/**
 * The static addresses whose own files have no backup that holds: the newest one failed, in its own words, or none
 * came in time.
 *
 * AIDEV-NOTE: "in time" is the stored mark CheckBackupsDue sets and clears, the one judgement of a backup due and
 * missing; whether an address keeps files is never asked here, as that reads its storage on every dashboard. Two
 * reads whatever the number of addresses.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class SiteFileAttention {

    private SiteFileAttention() {
    }

    static void backups(@NonNull List<AttentionItem> items) {
        List<Row> covered = SiteFileBackups.covered();
        if (covered.isEmpty()) return;
        List<Integer> ids = covered.stream().map(site -> (Integer) site.get(SiteModel.ID)).toList();
        Map<Integer, Row> attempts = SiteFileBackups.latestAttemptOf(ids);
        for (Row site : covered) {
            Integer id = site.get(SiteModel.ID);
            String name = String.valueOf((Object) site.get(SiteModel.NAME));
            Row attempt = attempts.get(id);
            boolean failed = attempt != null
                && BackupStatus.FAILED.key().equals(attempt.get(SiteFileBackupModel.STATUS));
            if (!failed && site.get(SiteModel.FILES_BACKUP_OVERDUE_AT) == null) continue;
            Microcopy refusal = failed ? null : SiteFileBackups.refusal(site);
            items.add(item(failed ? AttentionSeverity.ERROR : AttentionSeverity.WARNING, "box-archive",
                failed ? HohenheimMicrocopy.ALERT.of("site_backup_failed_subject").withArg("name", name)
                    : HohenheimMicrocopy.ALERT.of("backup_overdue_subject").withArg("subject", Microcopy.literal(name)),
                failed ? HohenheimViolations.storedMessage(attempt.get(SiteFileBackupModel.ERROR))
                    : refusal != null ? refusal : HohenheimMicrocopy.ATTENTION_DETAIL.of("site_backup_late"),
                CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES, id, HohenheimSlugs.Tab.BACKUPS),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_backups")));
        }
    }
}
