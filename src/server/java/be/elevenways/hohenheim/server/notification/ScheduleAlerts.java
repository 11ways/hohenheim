package be.elevenways.hohenheim.server.notification;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.event.DomainEvents;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRunModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRuns;
import be.elevenways.zenit.common.task.record.StepStatus;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.task.record.ScheduleEvents;
import be.elevenways.zenit.server.task.record.ScheduleStops;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tells the operator when a schedule's work is in trouble, whatever its steps do: one alert when the system switches a
 * schedule off, in the words its read says why, one when its runs start failing and one when they work again (zenit's
 * {@link ScheduleEvents}).
 *
 * AIDEV-NOTE: ONE rule for every step kind. Until 2026-12-16 only a scheduled backup alerted, at every failed run, and
 * nothing at all told anyone that the system had switched a schedule off (Gobelijn's SC1, refused its account at its
 * first run, was found by reading it). A schedule failing every hour alerts once, when it starts.
 *
 * AIDEV-NOTE: an app in a move between servers is an expected state, never a failure to alert: a run whose every failed
 * step was refused in the move's words is passed over by zenit's judgement itself ({@link ScheduleEvents#passOver}), so
 * its first working run after the move is told as working again only when a failing before it was told, and a run
 * failing after the move is told as failing. Until 2026-12-17 this class dropped the failing alert itself, and the
 * working run after the move was then told as working again to nobody told it failed.
 *
 * AIDEV-NOTE: a failing run whose failed step a {@link NotificationEvents} member declares ({@link
 * NotificationEvents#heardAs}) also reaches a channel that takes that event: a channel listing only backup_failed
 * heard every failed scheduled backup until 2026-12-16 and still hears the backup schedule that starts failing.
 *
 * @author Jelle De Loecker
 * @since  0.2.0
 */
public final class ScheduleAlerts {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private ScheduleAlerts() {
    }

    /** Listens to every schedule's turns once their writes committed. Idempotent. */
    public static void install() {
        if (!INSTALLED.compareAndSet(false, true)) {
            return;
        }
        DomainEvents.afterCommit(ScheduleEvents.SwitchedOff.class, (event, context) -> switchedOff(event));
        ScheduleEvents.passOver(ScheduleAlerts::inMove);
        DomainEvents.afterCommit(ScheduleEvents.Failing.class, (event, context) -> turned(event.scheduleId(),
            event.runId(), true));
        DomainEvents.afterCommit(ScheduleEvents.WorksAgain.class, (event, context) -> turned(event.scheduleId(),
            event.runId(), false));
    }

    /**
     * What a schedule works on, as an operator reads it.
     *
     * @param words    its name with its code ("mirror (AP23)"), or its code alone where it has no name here
     * @param instance the app it works on, null for any other record
     */
    public record Subject(@NonNull String words, @Nullable Row instance) {
    }

    /** @return per schedule id, in the order given, what it works on: one read per kind of record and of codes */
    public static @NonNull Map<Integer, Subject> subjectsOf(@NonNull List<Row> schedules) {
        Map<String, List<String>> keysByModel = new LinkedHashMap<>();
        for (Row schedule : schedules) {
            keysByModel.computeIfAbsent(schedule.get(RecordScheduleModel.MODEL), model -> new ArrayList<>())
                .add(schedule.get(RecordScheduleModel.RECORD_ID));
        }
        Map<String, Map<String, String>> codes = new LinkedHashMap<>();
        Map<String, Row> instances = new LinkedHashMap<>();
        keysByModel.forEach((model, keys) -> {
            Identifier id = Identifier.tryParse(model);
            codes.put(model, id == null ? Map.of() : RecordCodes.codesUnjudged(id, keys));
            if (InstanceModel.MODEL_ID.equals(id)) {
                List<Integer> ids = new ArrayList<>();
                for (String key : keys) {
                    try {
                        ids.add(Integer.valueOf(key));
                    } catch (NumberFormatException notAnId) {
                        // Named by its key below.
                    }
                }
                for (Row instance : ids.isEmpty() ? List.<Row>of()
                        : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(ids)).all()) {
                    instances.put(String.valueOf((Object) instance.get(InstanceModel.ID)), instance);
                }
            }
        });
        Map<Integer, Subject> subjects = new LinkedHashMap<>();
        for (Row schedule : schedules) {
            String model = schedule.get(RecordScheduleModel.MODEL);
            String key = schedule.get(RecordScheduleModel.RECORD_ID);
            String code = Objects.requireNonNullElse(codes.getOrDefault(model, Map.of()).get(key), model + "#" + key);
            Row instance = InstanceModel.MODEL_ID.toString().equals(model) ? instances.get(key) : null;
            String name = instance == null ? null : instance.get(InstanceModel.NAME);
            String words = name == null || name.isBlank() ? code : name + " (" + code + ")";
            subjects.put(schedule.get(RecordScheduleModel.ID), new Subject(words, instance));
        }
        return subjects;
    }

    /** @return a schedule's name with its code ("mirror replication (SC1)"), its code alone when it has no name */
    public static @NonNull String scheduleWords(@NonNull Row schedule) {
        Integer id = schedule.get(RecordScheduleModel.ID);
        String code = Objects.requireNonNullElse(
            RecordCodes.codeUnjudged(RecordScheduleModel.MODEL_ID, String.valueOf(id)), "#" + id);
        String name = schedule.get(RecordScheduleModel.NAME);
        return name == null || name.isBlank() ? code : name + " (" + code + ")";
    }

    /** The system switched a schedule off: one alert, in the words its read says why and what brings it back. */
    static void switchedOff(ScheduleEvents.@NonNull SwitchedOff event) {
        Row schedule = schedule(event.scheduleId());
        if (schedule == null || !ScheduleStops.bySystem(event.reason())) {
            return;
        }
        // Switched on again before this was heard: nothing is off to tell.
        Microcopy why = ScheduleStops.said(List.of(schedule)).get(event.scheduleId());
        if (why == null) {
            return;
        }
        Subject subject = subjectsOf(List.of(schedule)).get(event.scheduleId());
        Alerts.trySend(NotificationEvents.SCHEDULE_STOPPED, Alerts.about(RecordScheduleModel.MODEL_ID,
                event.scheduleId()),
            HohenheimMicrocopy.ALERT.of("schedule_stopped_subject").withArg("schedule", scheduleWords(schedule))
                .withArg("subject", subject.words()), why);
    }

    /** @return whether the run is an app's, and every step of it that did not do its work was refused for its move */
    static boolean inMove(@NonNull Row run, @NonNull List<RecordScheduleRuns.Step> failed) {
        return InstanceModel.MODEL_ID.toString().equals(run.get(RecordScheduleRunModel.MODEL))
            && failed.stream().allMatch(step -> MoveWork.saysAppMove(step.reason()));
    }

    /** A schedule's runs started failing ({@code failing}) or work again: one alert for the turn. */
    static void turned(int scheduleId, int runId, boolean failing) {
        Row schedule = schedule(scheduleId);
        Row run = Models.get(RecordScheduleRunModel.class).find().noCache()
            .where(RecordScheduleRunModel.ID.eq(runId)).first();
        if (schedule == null || run == null) {
            return;
        }
        Subject subject = subjectsOf(List.of(schedule)).get(scheduleId);
        List<RecordScheduleRuns.Step> steps = RecordScheduleRuns.steps(run);
        String runCode = Objects.requireNonNullElse(
            RecordCodes.codeUnjudged(RecordScheduleRunModel.MODEL_ID, String.valueOf(runId)), "#" + runId);
        String named = scheduleWords(schedule);
        Alerts.trySend(failing ? NotificationEvents.SCHEDULE_FAILING : NotificationEvents.SCHEDULE_WORKS_AGAIN,
            failing ? heardAs(steps) : Set.of(), Alerts.about(RecordScheduleModel.MODEL_ID, scheduleId),
            HohenheimMicrocopy.ALERT.of(failing ? "schedule_failing_subject" : "schedule_works_again_subject")
                .withArg("schedule", named).withArg("subject", subject.words()),
            failing ? failedWords(run, steps, runCode)
                : HohenheimMicrocopy.ALERT.of("schedule_works_again_body").withArg("run", runCode));
    }

    /**
     * @return the events a channel may take that the failing run is heard as too: those declaring an operation of a
     *         step of it that did not do its work ({@link NotificationEvents#heardAs})
     */
    private static @NonNull Set<NotificationEvents> heardAs(@NonNull List<RecordScheduleRuns.Step> steps) {
        Set<NotificationEvents> events = EnumSet.noneOf(NotificationEvents.class);
        for (RecordScheduleRuns.Step step : steps) {
            if (step.status() != null && step.status().failed()) {
                events.addAll(NotificationEvents.heardAs(step.action()));
            }
        }
        return events;
    }

    /**
     * @return what the run's last step that did not do its work says: its refusal's words, else what it failed with,
     *         else its status; whether its outcome is unknown said apart
     */
    private static @NonNull Microcopy failedWords(@NonNull Row run, @NonNull List<RecordScheduleRuns.Step> steps,
                                                  @NonNull String runCode) {
        RecordScheduleRuns.Step failed = null;
        for (RecordScheduleRuns.Step step : steps) {
            if (step.status() != null && step.status().failed()) {
                failed = step;
            }
        }
        Microcopy reason = RecordScheduleRuns.reason(run);
        if (reason == null && failed != null && failed.error() != null && !failed.error().isBlank()) {
            reason = Microcopy.literal(failed.error());
        }
        StepStatus status = failed == null ? StepStatus.FAILED : Objects.requireNonNull(failed.status());
        if (reason == null) {
            reason = status.labelMicrocopy();
        }
        return HohenheimMicrocopy.ALERT.of(status == StepStatus.UNKNOWN ? "schedule_unknown_body"
                : "schedule_failing_body").withArg("run", runCode).withArg("reason", reason);
    }

    private static @Nullable Row schedule(int scheduleId) {
        return Models.get(RecordScheduleModel.class).find().noCache()
            .where(RecordScheduleModel.ID.eq(scheduleId)).first();
    }
}
