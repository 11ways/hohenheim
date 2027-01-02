package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which schedules back an app up: a switched-on schedule of the app holding a back up step. What the overdue alert
 * judges (CheckBackupsDue) and what tells apart the apps no schedule backs up.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BackupSchedules {

    private BackupSchedules() {
    }

    /**
     * @return per app among these, its switched-on schedules that back it up, in id order; an app without one is
     *         absent. Two reads whatever the number of apps.
     */
    public static @NonNull Map<Integer, List<Row>> of(@NonNull Collection<Integer> appIds) {
        Map<Integer, List<Row>> backing = new LinkedHashMap<>();
        if (appIds.isEmpty()) {
            return backing;
        }
        List<String> keys = appIds.stream().map(String::valueOf).toList();
        List<Row> schedules = Models.get(RecordScheduleModel.class).find().noCache()
            .where(RecordScheduleModel.MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(RecordScheduleModel.RECORD_ID.in(keys))
            .where(RecordScheduleModel.ENABLED.eq(true))
            .orderBy(RecordScheduleModel.ID, SortOrder.ASC)
            .all();
        if (schedules.isEmpty()) {
            return backing;
        }
        Set<Integer> backingUp = backingUp(schedules.stream()
            .map(schedule -> (Integer) schedule.get(RecordScheduleModel.ID)).toList());
        for (Row schedule : schedules) {
            if (backingUp.contains((Integer) schedule.get(RecordScheduleModel.ID))) {
                backing.computeIfAbsent(Integer.valueOf(schedule.get(RecordScheduleModel.RECORD_ID)),
                    ignored -> new ArrayList<>()).add(schedule);
            }
        }
        return backing;
    }

    /** @return the ids among these schedules that hold a back up step */
    private static @NonNull Set<Integer> backingUp(@NonNull List<Integer> scheduleIds) {
        Set<Integer> backingUp = new LinkedHashSet<>();
        for (Row step : Models.get(RecordScheduleStepModel.class).find().noCache()
                .where(RecordScheduleStepModel.SCHEDULE_ID.in(scheduleIds))
                .where(RecordScheduleStepModel.ACTION.eq(InstanceOperations.BACKUP.id().toString()))
                .all()) {
            backingUp.add(step.get(RecordScheduleStepModel.SCHEDULE_ID));
        }
        return backingUp;
    }

    /**
     * @param after the moment a next run must come after: a schedule whose next run is past is overdue, which says
     *              nothing of when it runs
     * @return the soonest next run among the app's switched-on schedules that back it up, null when none has one
     *         after {@code after}
     */
    public static @Nullable Instant nextOf(int appId, @NonNull Instant after) {
        Instant soonest = null;
        for (Row schedule : of(List.of(appId)).getOrDefault(appId, List.of())) {
            Instant next = schedule.get(RecordScheduleModel.NEXT_FIRE_AT);
            if (next != null && next.isAfter(after) && (soonest == null || next.isBefore(soonest))) {
                soonest = next;
            }
        }
        return soonest;
    }

    /** @return whether a switched-on schedule that backs an app up has its next run between the two instants */
    public static boolean anyBetween(@NonNull Instant from, @NonNull Instant until) {
        List<Integer> due = Models.get(RecordScheduleModel.class).find().noCache().only(RecordScheduleModel.ID)
            .where(RecordScheduleModel.MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(RecordScheduleModel.ENABLED.eq(true))
            .where(RecordScheduleModel.NEXT_FIRE_AT.gte(from))
            .where(RecordScheduleModel.NEXT_FIRE_AT.lte(until))
            .all().stream().map(schedule -> (Integer) schedule.get(RecordScheduleModel.ID)).toList();
        return !due.isEmpty() && !backingUp(due).isEmpty();
    }

    /**
     * The apps that hold data worth a backup ({@link #holdingData}) and that no schedule backs up: among those that may
     * owe one ({@link #mayOwe}), not trashed.
     *
     * @return those apps, in id order; five reads whatever the number of apps
     */
    public static @NonNull List<Row> unscheduled() {
        Set<Integer> holding = holdingData(null);
        if (holding.isEmpty()) {
            return List.of();
        }
        List<Row> apps = Models.get(InstanceModel.class).find()
            .where(InstanceModel.ID.in(List.copyOf(holding)))
            .orderBy(InstanceModel.ID, SortOrder.ASC)
            .all().stream().filter(BackupSchedules::mayOwe).toList();
        Map<Integer, List<Row>> backed = of(apps.stream().map(app -> (Integer) app.get(InstanceModel.ID)).toList());
        return apps.stream().filter(app -> !backed.containsKey((Integer) app.get(InstanceModel.ID))).toList();
    }

    /**
     * THE judgement of which apps owe a backup: those that may owe one ({@link #mayOwe}) and hold data worth one
     * ({@link #holdingData}), whether a schedule backs them up or not. An app a person said needs none, or that keeps
     * nothing of its own, owes none, so nothing tells of it as never or long not backed up.
     *
     * @return the ids among these apps that owe one, in their order; two reads whatever the number of apps
     */
    public static @NonNull Set<Integer> owing(@NonNull Collection<Row> apps) {
        List<Integer> candidates = new ArrayList<>();
        for (Row app : apps) {
            if (mayOwe(app)) {
                candidates.add(app.get(InstanceModel.ID));
            }
        }
        Set<Integer> owing = new LinkedHashSet<>();
        if (candidates.isEmpty()) {
            return owing;
        }
        Set<Integer> holding = holdingData(candidates);
        for (Integer id : candidates) {
            if (holding.contains(id)) {
                owing.add(id);
            }
        }
        return owing;
    }

    /** @return whether the app may owe a backup: a person's own (no generated row) nobody said needs none */
    private static boolean mayOwe(@NonNull Row app) {
        return app.get(InstanceModel.GENERATED_BY) == null
            && !Boolean.TRUE.equals(app.get(InstanceModel.BACKUP_NOT_NEEDED))
            // What runs nothing holds the backups of something else (a place a computer backs up into).
            && !InstanceKinds.runsNothing(app);
    }

    /**
     * The apps among these (every app for null) that hold data worth a backup: kept folders of their own, or a disk
     * of their own, as a guest's kind says ({@link InstanceKindHandler#keepsOwnDisk}) whatever its storage.
     *
     * @return their ids; two reads whatever the number of apps, one when no kind keeps a disk of its own
     */
    private static @NonNull Set<Integer> holdingData(@Nullable List<Integer> among) {
        Set<Integer> holding = new LinkedHashSet<>();
        var kept = Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.KEPT.eq(true));
        if (among != null) {
            kept.where(InstanceVolumeModel.INSTANCE_ID.in(among));
        }
        for (Row volume : kept.all()) {
            holding.add(volume.get(InstanceVolumeModel.INSTANCE_ID));
        }
        List<String> diskKinds = InstanceKinds.kindsWhere(InstanceKindHandler::keepsOwnDisk);
        if (!diskKinds.isEmpty()) {
            var guests = Models.get(InstanceModel.class).find().where(InstanceModel.KIND.in(diskKinds));
            if (among != null) {
                guests.where(InstanceModel.ID.in(among));
            }
            for (Row guest : guests.all()) {
                holding.add(guest.get(InstanceModel.ID));
            }
        }
        return holding;
    }

    /**
     * Whether a schedule that backs the app up fails: its last run with a verdict did not do its work, a refused backup
     * included, which leaves no backup row of its own. It stands until such a run works again (RecordSchedules.failing).
     */
    public static boolean failing(int appId) {
        List<Row> schedules = of(List.of(appId)).getOrDefault(appId, List.of());
        return !RecordSchedules.failing(schedules.stream()
            .map(schedule -> (Integer) schedule.get(RecordScheduleModel.ID)).toList()).isEmpty();
    }

    /** The name of an app's read line saying whether its backups come in time. */
    public static final String DUE_LINE = "backups due";

    /**
     * What an app's read says of its backups beyond where they go: told overdue since when, said to need none, or
     * holding data that no schedule backs up ({@link #holdingData}).
     *
     * @return per key of such an app, its line in the reader's words; four reads whatever the number of apps
     */
    public static @NonNull Map<String, RecordReadLines.Line> lines(@NonNull List<Row> apps,
                                                                  @NonNull AccessContext access) {
        Map<String, RecordReadLines.Line> lines = new LinkedHashMap<>();
        List<Integer> open = new ArrayList<>();
        for (Row app : apps) {
            Integer id = app.get(InstanceModel.ID);
            Instant told = app.get(InstanceModel.BACKUP_OVERDUE_AT);
            if (told != null) {
                lines.put(String.valueOf(id), new RecordReadLines.Line(DUE_LINE, access.text(
                    HohenheimMicrocopy.INSTANCE.of("backup_overdue_line").withArg("at", told))));
            } else if (Boolean.TRUE.equals(app.get(InstanceModel.BACKUP_NOT_NEEDED))) {
                lines.put(String.valueOf(id), new RecordReadLines.Line(DUE_LINE, access.text(
                    HohenheimMicrocopy.INSTANCE.of("backup_not_needed_line"))));
            } else if (mayOwe(app)) {
                open.add(id);
            }
        }
        if (open.isEmpty()) {
            return lines;
        }
        Set<Integer> holding = holdingData(open);
        Map<Integer, List<Row>> backed = of(List.copyOf(holding));
        for (Integer id : open) {
            if (holding.contains(id) && !backed.containsKey(id)) {
                lines.put(String.valueOf(id), new RecordReadLines.Line(DUE_LINE, access.text(
                    HohenheimMicrocopy.INSTANCE.of("backup_unscheduled_line"))));
            }
        }
        return lines;
    }
}
