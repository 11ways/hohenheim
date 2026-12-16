package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceScheduleOperations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRunModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRuns;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.common.task.record.RunStatus;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * The handlers of the instance schedule operations, attached once per JVM; {@link #init()} only forces the class to
 * load before boot verifies every operation has its handler.
 *
 * AIDEV-NOTE: each authorizer asks CONFIG on the schedule's instance off the request memo (the offer, once per
 * rendered row), and each handler asks it again through the FRESH walk before it acts (the write gate). Run-now's
 * execution is still authorized against the stored run_as, never the invoker.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class InstanceScheduleOperationHandlers {

    static {
        OperationHandlers.attach(InstanceScheduleOperations.RUN_SCHEDULE)
            .applies(schedule -> Boolean.TRUE.equals(schedule.get(RecordScheduleModel.ENABLED)))
            .authorize((schedule, input, access) -> configRefusal(InstanceScheduleParts.writableBy(schedule, access)))
            .handle(InstanceScheduleOperationHandlers::runNow);
        OperationHandlers.attach(InstanceScheduleOperations.DELETE_SCHEDULE)
            .authorize((schedule, input, access) -> configRefusal(InstanceScheduleParts.writableBy(schedule, access)))
            .handle(InstanceScheduleOperationHandlers::deleteSchedule);
        OperationHandlers.attach(InstanceScheduleOperations.DELETE_STEP)
            .authorize((step, input, access) -> configRefusal(InstanceScheduleStepParts.writableBy(step, access)))
            .handle(InstanceScheduleOperationHandlers::deleteStep);
    }

    private InstanceScheduleOperationHandlers() {
    }

    /** Loads the class, attaching the handlers; idempotent. */
    public static void init() {
        // The static initializer did the work.
    }

    private static @Nullable DomainRefusal configRefusal(boolean writable) {
        return writable ? null : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "shaping a schedule demands CONFIG");
    }

    /**
     * Runs the chain in the background run, its steps due now on this run's thread, and ends the run's one step in
     * words naming the schedule run and how it ended: done when the chain completed, undone otherwise (aborted, with
     * failures, or not run because the chain already runs), so the run never reads as a plain success then.
     */
    private static @Nullable Void runNow(@NonNull OperationCall<Row, Void> call) {
        Row schedule = call.subject();
        InstanceScheduleParts.requireManage(access(call),
            InstanceScheduleParts.parseInstanceId(schedule.get(RecordScheduleModel.RECORD_ID)));
        Row run = InstanceScheduleParts.recordSchedules().runNow(schedule.get(RecordScheduleModel.ID));
        if (run == null) {
            Microcopy busy = HohenheimMicrocopy.INSTANCE_SCHEDULE.of("run_busy");
            call.reportStepUndone(busy);
            call.reportOutcome(busy);
            return null;
        }
        Microcopy ended = ranWords(run, access(call));
        if (RunStatus.fromKeyOrNull(run.get(RecordScheduleRunModel.STATUS)) == RunStatus.COMPLETED) {
            call.reportStepDone(ended);
        } else {
            call.reportStepUndone(ended);
        }
        call.reportOutcome(ended);
        return null;
    }

    /** @return how the schedule run ended, by its code and its status's label, with why when a step said so */
    private static @NonNull Microcopy ranWords(@NonNull Row run, @NonNull AccessContext access) {
        String key = String.valueOf((Object) run.get(RecordScheduleRunModel.ID));
        String code = RecordCodes.codes(RecordScheduleRunModel.MODEL_ID, List.of(key), access).get(key);
        Microcopy status = CmsSupport.enumValueLabel(RecordScheduleRunModel.STATUS,
            String.valueOf((Object) run.get(RecordScheduleRunModel.STATUS)));
        Microcopy reason = RecordScheduleRuns.reason(run);
        return (reason == null ? HohenheimMicrocopy.INSTANCE_SCHEDULE.of("run_finished")
            : HohenheimMicrocopy.INSTANCE_SCHEDULE.of("run_finished_because").withArg("reason", reason))
            .withArg("run", code == null ? "#" + key : code).withArg("status", status);
    }

    /** Removes the chain and its run history with the schedule. */
    private static @NonNull Integer deleteSchedule(@NonNull OperationCall<Row, Void> call) {
        Row schedule = call.subject();
        InstanceScheduleParts.requireManage(access(call),
            InstanceScheduleParts.parseInstanceId(schedule.get(RecordScheduleModel.RECORD_ID)));
        Integer id = schedule.get(RecordScheduleModel.ID);
        InstanceScheduleParts.recordSchedules().deleteSchedule(id);
        return 1;
    }

    /** Removing a step shapes the chain too: the same gate, and the chain now runs as its remover. */
    private static @NonNull Integer deleteStep(@NonNull OperationCall<Row, Void> call) {
        Row step = call.subject();
        Integer scheduleId = step.get(RecordScheduleStepModel.SCHEDULE_ID);
        Row schedule = Models.get(RecordScheduleModel.class).findById(scheduleId);
        if (schedule != null) {
            InstanceScheduleParts.requireManage(access(call),
                InstanceScheduleParts.parseInstanceId(schedule.get(RecordScheduleModel.RECORD_ID)));
        }
        boolean deleted = Models.get(RecordScheduleStepModel.class).delete(step);
        if (schedule != null) {
            RecordSchedules.chainEditedBy(scheduleId, access(call));
        }
        return deleted ? 1 : 0;
    }

    private static @NonNull AccessContext access(@NonNull OperationCall<Row, Void> call) {
        return Objects.requireNonNull(call.access(), "a schedule operation has its caller");
    }
}
