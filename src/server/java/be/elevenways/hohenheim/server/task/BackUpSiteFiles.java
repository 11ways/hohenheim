package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.files.SiteFileBackups;
import be.elevenways.hohenheim.server.host.system.NightWaits;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;

/**
 * Backs up the own files of every static address that keeps some, but those a person said need none.
 *
 * AIDEV-NOTE: nightly for every one and no schedule of its own, as managed databases are: a schedule is what somebody
 * forgets, and 18 GB of client films stood without a copy for that reason (2026-12-31). At 01:00, before the dumps at
 * 03:00: a first night sends everything, later ones only what is new. No clock keeps that first night apart from a large
 * backup of an app: before each file it waits while a backup or dump is made or sent ({@link NightWaits#sending}), so
 * the two overlap by the few files sent at once, whatever the schedules say. A backup that another Hohenheim sends to
 * the same storage is not seen. A night cut off is taken up by the next from the file it had reached (FileSets'
 * journal).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public class BackUpSiteFiles extends ScheduledTask {

    /** The task's id, by which its schedules and runs are stored. */
    public static final Identifier ID = HohenheimIds.id("back_up_site_files");

    /** How often a night that waits for another backup looks whether that ended. */
    private static final Duration LOOKS_AGAIN = Duration.ofSeconds(20);

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    /** @return per instant, the nightly backup's first run after it; null when none is known to come */
    public static @NonNull Function<Instant, @Nullable Instant> nextRuns() {
        return TaskDue.nextRuns(new BackUpSiteFiles());
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull BackUpSiteFiles newTask() {
        return new BackUpSiteFiles();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(List.of(ScheduleDeclaration.fallback("0 1 * * *")),
            HohenheimRoles.Role.PROXY);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        int made = 0;
        int failed = 0;
        for (Row site : SiteFileBackups.covered()) {
            if (ctx.stopAtCheckpoint()) return;
            int siteId = site.get(SiteModel.ID);
            try {
                if (!SiteFileBackups.owes(siteId)) continue;
                SiteFileBackups.backUp(siteId, ProgressSink.SILENT, () -> waitForOthers(ctx));
                made++;
            } catch (RuntimeException thrown) {
                if (ctx.stopAtCheckpoint()) return;
                // One address's failure keeps no other from its backup.
                Microcopy why = SiteFileBackups.wordsOf(thrown);
                // Somebody's own backup or restore of it is no failure to be told of; CheckBackupsDue tells one missed.
                boolean busy = SiteFileBackups.BUSY.equals(why.key());
                if (!busy) failed++;
                ctx.report(HohenheimMicrocopy.SITE.of("backup_night_failed")
                    .withArg("name", String.valueOf((Object) site.get(SiteModel.NAME))).withArg("reason", why));
                if (!busy) SiteFileBackups.alert(site, why);
            }
        }
        if (failed > 0) {
            ctx.reportBatch(made, failed, HohenheimMicrocopy.SITE.of("backup_night").withArg("made", made)
                .withArg("failed", failed));
        }
    }

    /** Waits while a backup of an app or a dump is made or sent. */
    private static void waitForOthers(@NonNull TaskContext ctx) throws IOException {
        while (!ctx.stopAtCheckpoint()) {
            if (NightWaits.sending() == null) return;
            try {
                Pace.sleep(LOOKS_AGAIN, ctx::shouldStop);
            } catch (InterruptedException ended) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new BackupStorages.Failure(HohenheimMicrocopy.VIOLATIONS.of("site_backup_stopped"));
    }
}
