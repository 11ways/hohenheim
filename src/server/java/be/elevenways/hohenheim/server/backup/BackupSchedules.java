package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.server.operation.RecordReadLines;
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
        Set<Integer> backingUp = new LinkedHashSet<>();
        for (Row step : Models.get(RecordScheduleStepModel.class).find().noCache()
                .where(RecordScheduleStepModel.SCHEDULE_ID.in(schedules.stream()
                    .map(schedule -> (Integer) schedule.get(RecordScheduleModel.ID)).toList()))
                .where(RecordScheduleStepModel.ACTION.eq(InstanceOperations.BACKUP.id().toString()))
                .all()) {
            backingUp.add(step.get(RecordScheduleStepModel.SCHEDULE_ID));
        }
        for (Row schedule : schedules) {
            if (backingUp.contains((Integer) schedule.get(RecordScheduleModel.ID))) {
                backing.computeIfAbsent(Integer.valueOf(schedule.get(RecordScheduleModel.RECORD_ID)),
                    ignored -> new ArrayList<>()).add(schedule);
            }
        }
        return backing;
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

    /**
     * The apps that keep files in a folder of their own and that no schedule backs up: a person's own (no generated
     * row), not trashed, of which nobody said it needs no backup ({@link InstanceModel#BACKUP_NOT_NEEDED}).
     *
     * @return those apps, in id order; four reads whatever the number of apps
     */
    public static @NonNull List<Row> unscheduled() {
        Set<Integer> keeping = new LinkedHashSet<>();
        for (Row volume : Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.KEPT.eq(true)).all()) {
            keeping.add(volume.get(InstanceVolumeModel.INSTANCE_ID));
        }
        if (keeping.isEmpty()) {
            return List.of();
        }
        List<Row> apps = Models.get(InstanceModel.class).find()
            .where(InstanceModel.ID.in(List.copyOf(keeping)))
            .where(InstanceModel.GENERATED_BY.isNull())
            .where(InstanceModel.BACKUP_NOT_NEEDED.eq(false))
            .orderBy(InstanceModel.ID, SortOrder.ASC)
            .all();
        Map<Integer, List<Row>> backed = of(apps.stream().map(app -> (Integer) app.get(InstanceModel.ID)).toList());
        return apps.stream().filter(app -> !backed.containsKey((Integer) app.get(InstanceModel.ID))).toList();
    }

    /** The name of an app's read line saying whether its backups come in time. */
    public static final String DUE_LINE = "backups due";

    /**
     * What an app's read says of its backups beyond where they go: told overdue since when, said to need none, or
     * keeping folders that no schedule backs up.
     *
     * @return per key of such an app, its line in the reader's words; three reads whatever the number of apps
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
            } else if (app.get(InstanceModel.GENERATED_BY) == null) {
                open.add(id);
            }
        }
        if (open.isEmpty()) {
            return lines;
        }
        Set<Integer> keeping = new LinkedHashSet<>();
        for (Row volume : Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.in(open))
                .where(InstanceVolumeModel.KEPT.eq(true)).all()) {
            keeping.add(volume.get(InstanceVolumeModel.INSTANCE_ID));
        }
        Map<Integer, List<Row>> backed = of(List.copyOf(keeping));
        for (Integer id : keeping) {
            if (!backed.containsKey(id)) {
                lines.put(String.valueOf(id), new RecordReadLines.Line(DUE_LINE, access.text(
                    HohenheimMicrocopy.INSTANCE.of("backup_unscheduled_line"))));
            }
        }
        return lines;
    }
}
