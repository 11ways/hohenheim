package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.notification.ScheduleAlerts;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import be.elevenways.zenit.server.task.record.ScheduleStops;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.HohenheimSlugs.ADMIN;
import static be.elevenways.hohenheim.server.cms.AttentionItems.item;

/**
 * The dashboard's item of each schedule the system switched off, on what it works on, saying why in its read's words;
 * it is there while the schedule stays off and goes when it is switched on again or deleted.
 *
 * @author Jelle De Loecker
 * @since  0.2.0
 */
final class ScheduleAttention {

    private ScheduleAttention() {
    }

    /**
     * One item per schedule off for a reason the system stores: an error, or a note for one whose timing simply ran
     * out. An app's leads to its Backups tab, where its schedules are listed.
     */
    static void stoppedSchedules(@NonNull List<AttentionItem> items) {
        List<Row> stopped = Models.get(RecordScheduleModel.class).find()
            .where(RecordScheduleModel.ENABLED.eq(false))
            .where(RecordScheduleModel.DISABLED_REASON.isNotNull())
            .all().stream()
            .filter(schedule -> ScheduleStops.bySystem(schedule.get(RecordScheduleModel.DISABLED_REASON)))
            .toList();
        if (stopped.isEmpty()) {
            return;
        }
        Map<Integer, Microcopy> said = ScheduleStops.said(stopped);
        Map<Integer, ScheduleAlerts.Subject> subjects = ScheduleAlerts.subjectsOf(stopped);
        for (Row schedule : stopped) {
            Integer id = schedule.get(RecordScheduleModel.ID);
            ScheduleAlerts.Subject subject = subjects.get(id);
            AttentionSeverity severity = RecordSchedules.SCHEDULE_EXHAUSTED.equals(
                schedule.get(RecordScheduleModel.DISABLED_REASON)) ? AttentionSeverity.INFO : AttentionSeverity.ERROR;
            Microcopy title = HohenheimMicrocopy.ATTENTION_TITLE.of("schedule_switched_off")
                .withArg("schedule", ScheduleAlerts.scheduleWords(schedule)).withArg("subject", subject.words());
            items.add(subject.instance() == null ? item(severity, "calendar", title, said.get(id))
                : item(severity, "calendar", title, said.get(id),
                    InstanceParts.recordRoute(ADMIN, subject.instance(), HohenheimSlugs.Tab.BACKUPS),
                    HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_app_schedules")));
        }
    }
}
