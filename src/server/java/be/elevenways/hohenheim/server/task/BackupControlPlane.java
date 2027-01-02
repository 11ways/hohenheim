package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.host.system.NightWaits;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Scheduled control-plane recovery backup: hohenheim's own database plus the field-encryption
 * keyring as ONE verified archive (see {@link ControlPlaneBackups}). Deliberately role-FREE:
 * the control-plane database exists on every node regardless of which roles it runs, so unlike
 * {@link BackupDatabases} (tenant databases, DATABASES role) this never gates on a role.
 * A failure is alerted, never just logged -- a backup that silently stops happening is the
 * quiet twin of a backup that silently does not restore.
 *
 * @author Jelle De Loecker
 * @since 0.7.0
 */
public class BackupControlPlane extends ScheduledTask {

    /** The task's catalog id, also the {@code system_task_history.task_type} its runs are stored under. */
    public static final Identifier ID = HohenheimIds.id("backup_control_plane");

    /**
     * How long an archive waits for backups under way: one that runs longer, or hangs, is not waited for. Below
     * CheckBackupsDue's grace, so a night that waited is never told as one without an archive.
     */
    static final Duration WAITS_AT_MOST = Duration.ofHours(3);

    /** How often an archive that waits looks whether the backups ended. */
    private static final Duration LOOKS_AGAIN = Duration.ofSeconds(20);

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull BackupControlPlane newTask() {
        return new BackupControlPlane();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        // What makes one a day; the one after the night's last backup is KeepRecoveryArchive's.
        return List.of(ScheduleDeclaration.fallback("30 2 * * *"));
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    /**
     * No destination chosen, or one that refuses every archive for now in its own words (a Borg repository whose
     * passphrase nobody was shown yet). The dashboard says it with the way to that choice, for as long as it lasts
     * (AttentionCollector.controlPlaneBackupDestination, borgPassphrasesNeverShown).
     */
    @Override
    public @Nullable Microcopy notSetUp() {
        return ControlPlaneBackups.configuredDestinationName() == null
            ? HohenheimMicrocopy.VIOLATIONS.of("control_plane_backup_not_set_up")
            : ControlPlaneBackups.destinationRefusal();
    }

    /**
     * AIDEV-NOTE: a backup that is not set up is no failure: its nights pass without a run ({@link #notSetUp}), and a
     * run somebody asks for is refused in those words, without an alert. A real failure
     * is alerted and stored as a sentence naming the target; the exception's own text (setting paths, target lists,
     * transport errors), its credentials redacted, goes to the log and the administrators' alert only, never to the
     * run's stored reason the dashboard reads.
     */
    @Override
    public void executor(TaskContext ctx) {
        Microcopy missing = this.notSetUp();
        if (missing != null) {
            throw Violations.ofForm(missing);
        }
        if (!waitForBackups(ctx)) {
            return;
        }
        String target = ControlPlaneBackups.configuredDestinationName();
        try {
            ControlPlaneBackups.backupNow();
        } catch (Exception error) {
            String cause = ConsoleRedaction.withoutUrlCredentials(HohenheimViolations.reasonOf(error));
            Blast.log("TASK: BackupControlPlane failed:", cause);
            Alerts.trySend(NotificationEvents.BACKUP_FAILED, Alerts.INSTALLATION,
                HohenheimMicrocopy.ALERT.of("control_plane_backup_failed_subject"),
                HohenheimMicrocopy.ALERT.of("control_plane_backup_failed_body")
                    .withArg("reason", cause));
            // Rethrow so the task run is recorded as FAILED, not green-with-a-log-line.
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("control_plane_backup_failed")
                .withArg("target", target));
        }
    }

    /**
     * Waits while backups are made or sent, for {@link #WAITS_AT_MOST}: an archive made meanwhile would not know them.
     *
     * @param ctx the run, null for none
     * @return false when the run was asked to stop meanwhile
     */
    private static boolean waitForBackups(@Nullable TaskContext ctx) {
        Now.Stopwatch waited = Now.stopwatch();
        boolean told = false;
        while (NightWaits.backingUp()) {
            if (ctx != null && ctx.stopAtCheckpoint()) {
                return false;
            }
            if (waited.elapsedNanos() >= WAITS_AT_MOST.toNanos()) {
                Blast.log("TASK: BackupControlPlane waited", WAITS_AT_MOST, "for a backup that did not end: the"
                    + " archive is made without it");
                if (ctx != null) {
                    ctx.report(HohenheimMicrocopy.HOHENHEIM.of("recovery_archive_waited"));
                }
                return true;
            }
            if (!told && ctx != null) {
                ctx.report(HohenheimMicrocopy.HOHENHEIM.of("recovery_archive_waits"));
            }
            told = true;
            try {
                Pace.sleep(LOOKS_AGAIN, () -> ctx != null && ctx.shouldStop());
            } catch (InterruptedException ended) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /**
     * Stores an archive the offline command made as a completed run of this task, so whoever judges when the newest
     * one was made (AttentionCollector.controlPlaneBackupFreshness) knows of it.
     */
    public static void madeByHand(@NonNull Instant started) {
        // An offline command has no task system, whose boot registers this model: it writes on its own one.
        SystemTaskHistoryModel runs = Models.get(SystemTaskHistoryModel.MODEL_ID) == null
            ? new SystemTaskHistoryModel(Datasources.getDefault()) : Models.get(SystemTaskHistoryModel.class);
        Row run = runs.createEmptyRow();
        run.set(SystemTaskHistoryModel.TASK_TYPE, ID.toString());
        run.set(SystemTaskHistoryModel.STATUS, TaskStatus.COMPLETED.name());
        run.set(SystemTaskHistoryModel.STARTED_AT, started);
        run.set(SystemTaskHistoryModel.ENDED_AT, Now.instant());
        run.set(SystemTaskHistoryModel.PROGRESS, 1.0);
        runs.save(run);
    }
}
