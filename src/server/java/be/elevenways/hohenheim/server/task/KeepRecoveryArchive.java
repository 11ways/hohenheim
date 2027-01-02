package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.SiteFileBackupModel;
import be.elevenways.hohenheim.server.backup.BackupSchedules;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.recovery.PutBack;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import be.elevenways.zenit.common.task.TaskStart;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Has the recovery archive made again once backups were made that the newest one does not know: a server brought back
 * from it lists only the backups it knew of.
 *
 * AIDEV-NOTE: found on 2027-01-02, when an app was first brought back from its backups alone: the archive was made at
 * 02:30 and the dumps at 03:00, so a restored Hohenheim said the app never had a dump. {@link BackupControlPlane}'s own
 * schedule stays what makes one a day; this follows the schedules people set, so none has to be moved for it.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public class KeepRecoveryArchive extends ScheduledTask {

    /** A backup that a schedule makes this soon is waited for: the archive comes after the last of a row of them. */
    static final Duration SOON = Duration.ofHours(1);

    /** How long a backup stays unknown to the archive at most, when another one is always soon (an hourly schedule). */
    static final Duration UNKNOWN_AT_MOST = Duration.ofHours(6);

    /** How long after its due time a day's own archive counts as missed (a restart ended its run). */
    static final Duration MISSED_AFTER = Duration.ofMinutes(30);

    /** A run that was due this little ago may only just have begun, and is waited for as one still to come. */
    private static final Duration FIRES_LATE = Duration.ofMinutes(10);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("keep_recovery_archive");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull KeepRecoveryArchive newTask() {
        return new KeepRecoveryArchive();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        // Role-free as BackupControlPlane, which it starts.
        return List.of(ScheduleDeclaration.fallback("*/5 * * * *"));
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        if (PutBack.standing() != null) {
            // First what was made since the archive this Hohenheim was put back from, then an archive that knows it.
            PutBack.look(ctx::shouldStop);
        }
        if (!owed(Now.instant()) || OffScheduleRuns.start(BackupControlPlane.ID,
                "after backups the recovery archive does not know") == TaskStart.UNAVAILABLE) {
            ctx.reportIdle();
        }
    }

    /**
     * Whether an archive is to be made now: the newest one misses a backup and no scheduled one comes soon, or misses
     * one for too long, or the day's own was missed. A try that failed is not repeated before something new asks for
     * one: its failure was told, and the next night tries again.
     */
    public static boolean owed(@NonNull Instant now) {
        if (new BackupControlPlane().notSetUp() != null || PutBack.standing() != null) {
            // Put back and still looking for the backups made since: an archive made now would not know those either.
            return false;
        }
        Instant made = ControlPlaneBackups.newestMadeAt();
        Instant known = made == null ? Instant.EPOCH : made;
        Instant last = endOfBackups(known, SortOrder.DESC);
        Instant asks = last != null ? last : known;
        if (made != null && last == null) {
            Instant due = TaskDue.nextRuns(new BackupControlPlane()).apply(made);
            if (due == null || now.isBefore(due.plus(MISSED_AFTER))) {
                return false;
            }
            asks = due;
        }
        if (failedSince(asks)) {
            return false;
        }
        if (!scheduledSoon(now)) {
            return true;
        }
        Instant first = last == null ? null : endOfBackups(known, SortOrder.ASC);
        return first != null && !now.isBefore(first.plus(UNKNOWN_AT_MOST));
    }

    /** @return when the last (ascending: the first) of the backups that ended whole after {@code known} did, or null */
    private static @Nullable Instant endOfBackups(@NonNull Instant known, @NonNull SortOrder order) {
        return Stream.of(
                endOf(Models.get(InstanceBackupModel.class), InstanceBackupModel.STATUS,
                    InstanceBackupModel.FINISHED_AT, known, order),
                endOf(Models.get(DatabaseDumpModel.class), DatabaseDumpModel.STATUS, DatabaseDumpModel.UPDATED_AT,
                    known, order),
                endOf(Models.get(SiteFileBackupModel.class), SiteFileBackupModel.STATUS,
                    SiteFileBackupModel.UPDATED_AT, known, order))
            .filter(Objects::nonNull)
            .reduce((a, b) -> order == SortOrder.ASC == a.isBefore(b) ? a : b).orElse(null);
    }

    private static @Nullable Instant endOf(@NonNull Model ledger, @NonNull EnumField status,
                                           @NonNull DateTimeField ended, @NonNull Instant known,
                                           @NonNull SortOrder order) {
        Row row = ledger.find().noCache().only(ended).where(status.eq(BackupStatus.COMPLETE.key()))
            .where(ended.gt(known)).orderBy(ended, order).first();
        return row == null ? null : row.get(ended);
    }

    /** Whether the newest try was made after what asks for an archive and failed. */
    private static boolean failedSince(@NonNull Instant asks) {
        if (Models.get(SystemTaskHistoryModel.MODEL_ID) == null) {
            return false;
        }
        List<Row> newest = Models.get(SystemTaskHistoryModel.class).findRecentForType(BackupControlPlane.ID.toString(), 1);
        if (newest.isEmpty()) {
            return false;
        }
        TaskStatus status = TaskStatus.fromStored(newest.get(0).get(SystemTaskHistoryModel.STATUS));
        Instant began = newest.get(0).get(SystemTaskHistoryModel.STARTED_AT);
        return status != null && status.hasFailure() && began != null && began.isAfter(asks);
    }

    /** Whether a schedule backs up an app, the databases or the addresses' files within {@link #SOON}. */
    private static boolean scheduledSoon(@NonNull Instant now) {
        Instant from = now.minus(FIRES_LATE);
        Instant until = now.plus(SOON);
        for (Function<Instant, @Nullable Instant> runs : List.of(BackupDatabases.nextRuns(),
                BackUpSiteFiles.nextRuns())) {
            Instant next = runs.apply(from);
            if (next != null && !next.isAfter(until)) {
                return true;
            }
        }
        return BackupSchedules.anyBetween(from, until);
    }
}
