package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteFileBackupModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.backup.BackupSchedules;
import be.elevenways.hohenheim.server.backup.computers.ComputerCare;
import be.elevenways.hohenheim.server.cms.DatabaseAttention;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.files.SiteFileBackups;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.notification.ScheduleAlerts;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Tells the operator once when an app or a database has no complete backup six hours after its schedule was due
 * after its last one, whatever storage it goes to, and once more when a complete backup came after that.
 *
 * AIDEV-NOTE: one occurrence is told by one sender. A schedule whose runs fail is told by ScheduleAlerts (failing,
 * works again), one the system switched off by ScheduleAlerts and ScheduleAttention, a database dump that failed by
 * its own BACKUP_FAILED alert: none of them is judged here, so the silence this tells is the one nothing else tells (a
 * schedule that did not fire, a run that never ended, a Hohenheim that was down). A schedule a person switched off
 * backs nothing up: its app is then one no schedule backs up (InstanceAttention.unscheduledApps), never overdue.
 *
 * AIDEV-NOTE: told once is the stored mark ({@code backup_overdue_at}), so a restart tells nothing again, and it is
 * cleared, with its own alert, only by a complete backup made after it: a clock put back or a schedule moved never
 * reads as a backup made. A mark whose app or database has nothing due any more (its schedules gone or switched
 * off, the database no longer dumped) is cleared without an alert: nothing came in time, but nothing is late either.
 * An app moving between servers is left as it stands until its move ended. The dashboard's "never backed up" row reads
 * this same mark (InstanceAttention.staleInstanceBackups): the one judgement of a backup due and missing.
 *
 * Computers that back up into a place here are told of by the same round, by rules of their own (ComputerCare).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public class CheckBackupsDue extends ScheduledTask {

    /** The task's id, by which its schedules and runs are stored. */
    public static final Identifier ID = HohenheimIds.id("check_backups_due");

    /** How long after its due time a backup may still come before it is overdue. */
    public static final Duration GRACE = Duration.ofHours(6);

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull CheckBackupsDue newTask() {
        return new CheckBackupsDue();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        // Role-free as BackupControlPlane: it reads the control database's rows, which every node has.
        return List.of(ScheduleDeclaration.fallback("7 * * * *"));
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        Swept swept = sweep(Now.instant());
        ComputerCare.tellSilence(Now.instant());
        Blast.log("TASK: CheckBackupsDue", swept);
    }

    /**
     * What one sweep told.
     *
     * @param toldApps         apps told overdue now
     * @param onTimeApps       apps told backed up again
     * @param toldDatabases    databases told overdue now
     * @param onTimeDatabases  databases told backed up again
     */
    public record Swept(@NonNull List<Integer> toldApps, @NonNull List<Integer> onTimeApps,
                        @NonNull List<Integer> toldDatabases, @NonNull List<Integer> onTimeDatabases) {
    }

    /**
     * The due time a subject's backup is late from, and the schedule it is due by.
     *
     * @param schedule the schedule, null for the nightly backup of databases
     * @param due      when the backup was due
     */
    public record Late(@Nullable Row schedule, @NonNull Instant due) {

        /** @return when it is overdue: {@link #GRACE} after it was due */
        public @NonNull Instant overdueAt() {
            return this.due.plus(GRACE);
        }
    }

    /**
     * @param last      when the newest complete backup was made, null for none
     * @param schedules the schedules that back the subject up and are not told failing elsewhere
     * @return the earliest due time among them after the newest backup, or after the schedule was made when that is
     *         later; null when none comes
     */
    public static @Nullable Late lateOf(@Nullable Instant last, @NonNull List<Row> schedules) {
        Late earliest = null;
        for (Row schedule : schedules) {
            Instant from = later(last, schedule.get(RecordScheduleModel.CREATED_AT));
            Instant due = from == null ? null : RecordSchedules.nextFireAfter(schedule, from);
            if (due != null && (earliest == null || due.isBefore(earliest.due()))) {
                earliest = new Late(schedule, due);
            }
        }
        return earliest;
    }

    /** Judges every app and database once, telling and clearing as the class says. */
    public static @NonNull Swept sweep(@NonNull Instant now) {
        List<Integer> toldApps = new ArrayList<>();
        List<Integer> onTimeApps = new ArrayList<>();
        sweepApps(now, toldApps, onTimeApps);
        List<Integer> toldDatabases = new ArrayList<>();
        List<Integer> onTimeDatabases = new ArrayList<>();
        sweepDatabases(now, toldDatabases, onTimeDatabases);
        sweepSites(now);
        return new Swept(toldApps, onTimeApps, toldDatabases, onTimeDatabases);
    }

    private static void sweepApps(@NonNull Instant now, @NonNull List<Integer> told, @NonNull List<Integer> onTime) {
        List<Row> apps = Models.get(InstanceModel.class).find().noCache()
            .where(InstanceModel.GENERATED_BY.isNull()).all();
        List<Integer> ids = apps.stream().map(app -> (Integer) app.get(InstanceModel.ID)).toList();
        Map<Integer, List<Row>> backing = BackupSchedules.of(ids);
        Set<Integer> scheduleIds = new LinkedHashSet<>();
        backing.values().forEach(schedules -> schedules.forEach(schedule ->
            scheduleIds.add(schedule.get(RecordScheduleModel.ID))));
        Set<Integer> failing = RecordSchedules.failing(scheduleIds);
        Map<Integer, Row> newest = Models.get(InstanceBackupModel.class).newestCompleteOfEach(
            ids.stream().filter(id -> backing.containsKey(id)).toList());
        for (Row app : apps) {
            Integer id = app.get(InstanceModel.ID);
            Instant mark = app.get(InstanceModel.BACKUP_OVERDUE_AT);
            List<Row> schedules = backing.getOrDefault(id, List.of());
            if ((mark == null && schedules.isEmpty()) || MoveWork.refusal(app) != null) {
                continue;
            }
            if (schedules.isEmpty()) {
                markApp(id, null);
                continue;
            }
            Row backup = newest.get(id);
            Instant last = backup == null ? null : backup.get(InstanceBackupModel.CREATED_AT);
            Late late = lateOf(last, schedules.stream()
                .filter(schedule -> !failing.contains((Integer) schedule.get(RecordScheduleModel.ID))).toList());
            boolean overdue = late != null && !now.isBefore(late.overdueAt());
            if (mark == null && overdue) {
                markApp(id, now);
                told.add(id);
                Microcopy subject = Microcopy.literal(appWords(app));
                Alerts.trySend(NotificationEvents.BACKUP_OVERDUE, Alerts.about(InstanceModel.MODEL_ID, id),
                    HohenheimMicrocopy.ALERT.of("backup_overdue_subject").withArg("subject", subject),
                    overdueBody(ScheduleAlerts.scheduleWords(Objects.requireNonNull(late.schedule())), late.due(),
                        last));
            } else if (mark != null && !overdue) {
                Instant made = backup == null ? null : Objects.requireNonNullElse(
                    backup.get(InstanceBackupModel.FINISHED_AT), last);
                if (made != null && made.isAfter(mark)) {
                    markApp(id, null);
                    onTime.add(id);
                    Alerts.trySend(NotificationEvents.BACKUP_ON_TIME, Alerts.about(InstanceModel.MODEL_ID, id),
                        HohenheimMicrocopy.ALERT.of("backup_on_time_subject")
                            .withArg("subject", Microcopy.literal(appWords(app))),
                        HohenheimMicrocopy.ALERT.of("backup_on_time_body").withArg("at", made).withArg("told", mark));
                }
            }
        }
    }

    private static void sweepDatabases(@NonNull Instant now, @NonNull List<Integer> told,
                                       @NonNull List<Integer> onTime) {
        Map<Integer, Row> judged = new LinkedHashMap<>();
        for (Row database : DatabaseAttention.nightlyCovered()) {
            judged.put(database.get(DatabaseModel.ID), database);
        }
        Map<Integer, Row> marked = new LinkedHashMap<>();
        for (Row database : Models.get(DatabaseModel.class).find().noCache()
                .where(DatabaseModel.BACKUP_OVERDUE_AT.isNotNull()).all()) {
            marked.put(database.get(DatabaseModel.ID), database);
        }
        for (Integer id : marked.keySet()) {
            if (!judged.containsKey(id)) {
                // No longer dumped nightly (stopped, temporary, removed): nothing is due of it any more.
                markDatabase(id, null);
            }
        }
        if (judged.isEmpty()) {
            return;
        }
        List<Integer> ids = List.copyOf(judged.keySet());
        Map<Integer, DatabaseBackups.Stored> newest = DatabaseBackups.newestOf(ids);
        Map<Integer, Row> attempts = DatabaseBackups.latestAttemptOf(ids);
        Function<Instant, @Nullable Instant> nextRuns = BackupDatabases.nextRuns();
        List<Row> rows = List.copyOf(judged.values());
        Function<Row, @Nullable String> names = TenantDatabases.shownNamesOf(rows);
        for (Row database : rows) {
            Integer id = database.get(DatabaseModel.ID);
            Row attempt = attempts.get(id);
            if (attempt != null && BackupStatus.FAILED.key().equals(attempt.get(DatabaseDumpModel.STATUS))) {
                // Its failure was told by its own alert (BACKUP_FAILED); the mark, if any, stands.
                continue;
            }
            Instant mark = database.get(DatabaseModel.BACKUP_OVERDUE_AT);
            DatabaseBackups.Stored good = newest.get(id);
            Instant last = good == null ? null : good.at();
            Instant from = later(last, database.get(DatabaseModel.CREATED_AT));
            Instant due = from == null ? null : nextRuns.apply(from);
            boolean overdue = due != null && !now.isBefore(due.plus(GRACE));
            Microcopy subject = Microcopy.literal(Objects.requireNonNullElse(names.apply(database), "#" + id));
            if (mark == null && overdue) {
                markDatabase(id, now);
                told.add(id);
                Alerts.trySend(NotificationEvents.BACKUP_OVERDUE, Alerts.about(DatabaseModel.MODEL_ID, id),
                    HohenheimMicrocopy.ALERT.of("backup_overdue_subject").withArg("subject", subject),
                    last == null
                        ? HohenheimMicrocopy.ALERT.of("database_overdue_never_body").withArg("due", due)
                        : HohenheimMicrocopy.ALERT.of("database_overdue_body").withArg("due", due)
                            .withArg("last", last));
            } else if (mark != null && !overdue && last != null && last.isAfter(mark)) {
                markDatabase(id, null);
                onTime.add(id);
                Alerts.trySend(NotificationEvents.BACKUP_ON_TIME, Alerts.about(DatabaseModel.MODEL_ID, id),
                    HohenheimMicrocopy.ALERT.of("backup_on_time_subject").withArg("subject", subject),
                    HohenheimMicrocopy.ALERT.of("backup_on_time_body").withArg("at", last).withArg("told", mark));
            }
        }
    }

    /**
     * The own files of static addresses, by the nightly backup's own schedule: never due before that schedule was made
     * here, as the addresses are older than their backups.
     */
    private static void sweepSites(@NonNull Instant now) {
        Map<Integer, Row> judged = new LinkedHashMap<>();
        for (Row site : SiteFileBackups.covered()) {
            judged.put(site.get(SiteModel.ID), site);
        }
        for (Row site : Models.get(SiteModel.class).find().noCache()
                .where(SiteModel.FILES_BACKUP_OVERDUE_AT.isNotNull()).all()) {
            if (!judged.containsKey((Integer) site.get(SiteModel.ID))) {
                markSite(site.get(SiteModel.ID), null);
            }
        }
        List<Integer> ids = List.copyOf(judged.keySet());
        Map<Integer, Row> complete = SiteFileBackups.newestOf(ids);
        Map<Integer, Row> attempts = SiteFileBackups.latestAttemptOf(ids);
        Function<Instant, @Nullable Instant> nextRuns = BackUpSiteFiles.nextRuns();
        Instant began = TaskDue.since(new BackUpSiteFiles());
        for (Row site : judged.values()) {
            int id = site.get(SiteModel.ID);
            Row attempt = attempts.get(id);
            if (attempt != null && BackupStatus.FAILED.key().equals(attempt.get(SiteFileBackupModel.STATUS))) {
                // Its failure was told by its own alert (BACKUP_FAILED); the mark, if any, stands.
                continue;
            }
            Row newest = complete.get(id);
            Instant mark = site.get(SiteModel.FILES_BACKUP_OVERDUE_AT);
            Instant last = newest == null ? null : newest.get(SiteFileBackupModel.CREATED_AT);
            Instant made = site.get(SiteModel.CREATED_AT);
            Instant from = later(last, later(began, made));
            Instant due = from == null ? null : nextRuns.apply(from);
            boolean overdue = due != null && !now.isBefore(due.plus(GRACE)) && SiteFileBackups.owes(id);
            Microcopy subject = Microcopy.literal(String.valueOf((Object) site.get(SiteModel.NAME)));
            if (mark == null && overdue) {
                markSite(id, now);
                Alerts.trySend(NotificationEvents.BACKUP_OVERDUE, Alerts.about(SiteModel.MODEL_ID, id),
                    HohenheimMicrocopy.ALERT.of("backup_overdue_subject").withArg("subject", subject),
                    last == null
                        ? HohenheimMicrocopy.ALERT.of("site_backup_overdue_never_body").withArg("due", due)
                        : HohenheimMicrocopy.ALERT.of("site_backup_overdue_body").withArg("due", due)
                            .withArg("last", last));
            } else if (mark != null && !overdue && last != null && last.isAfter(mark)) {
                markSite(id, null);
                Alerts.trySend(NotificationEvents.BACKUP_ON_TIME, Alerts.about(SiteModel.MODEL_ID, id),
                    HohenheimMicrocopy.ALERT.of("backup_on_time_subject").withArg("subject", subject),
                    HohenheimMicrocopy.ALERT.of("backup_on_time_body").withArg("at", last).withArg("told", mark));
            }
        }
    }

    private static void markSite(int id, @Nullable Instant at) {
        // A mark of ours: no revision of the address, whose settings nobody changed.
        Models.get(SiteModel.class).find().bypassBehaviours().where(SiteModel.ID.eq(id))
            .assign(SiteModel.FILES_BACKUP_OVERDUE_AT, at).updateAll();
    }

    /** @return the words of an app's overdue alert: its schedule, when it was due, and its last complete backup */
    private static @NonNull Microcopy overdueBody(@NonNull String schedule, @NonNull Instant due,
                                                  @Nullable Instant last) {
        return last == null
            ? HohenheimMicrocopy.ALERT.of("backup_overdue_never_body").withArg("schedule", schedule)
                .withArg("due", due)
            : HohenheimMicrocopy.ALERT.of("backup_overdue_body").withArg("schedule", schedule).withArg("due", due)
                .withArg("last", last);
    }

    /** @return an app as an alert names it: its name with its code */
    private static @NonNull String appWords(@NonNull Row app) {
        Integer id = app.get(InstanceModel.ID);
        String code = RecordCodes.nameUnjudged(InstanceModel.MODEL_ID, String.valueOf(id));
        String name = app.get(InstanceModel.NAME);
        return name == null || name.isBlank() ? code : name + " (" + code + ")";
    }

    private static void markApp(int id, @Nullable Instant at) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.BACKUP_OVERDUE_AT, at).updateAll();
    }

    private static void markDatabase(int id, @Nullable Instant at) {
        Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(id))
            .assign(DatabaseModel.BACKUP_OVERDUE_AT, at).updateAll();
    }

    private static @Nullable Instant later(@Nullable Instant a, @Nullable Instant b) {
        return a == null ? b : b == null || a.isAfter(b) ? a : b;
    }
}
