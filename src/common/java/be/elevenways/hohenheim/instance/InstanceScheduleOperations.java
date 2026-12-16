package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.common.ui.Icon;

/**
 * The operations on an instance's schedules and their chain steps: running a schedule off-cron and the two entries'
 * canonical deletes.
 *
 * AIDEV-NOTE: every one demands CONFIG on the schedule's instance, asked by its server authorizer (the offer) and
 * again, freshly, by its handler (the write gate). Run-now's id is the legacy row action's own,
 * {@code hohenheim:run_schedule}; execution itself is authorized against the schedule's stored run_as, never the
 * invoker. The deletes are domain deletes: removing a schedule takes its chain and run history, and removing a step
 * hands the chain to its editor.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class InstanceScheduleOperations {
    private static final OperationCommand COMMAND = OperationCommand.perSubject();

    /** One record schedule. */
    public static final SubjectType<Row> SCHEDULE = SubjectType.record(RecordScheduleModel.REF);

    /** One chain step of a record schedule. */
    public static final SubjectType<Row> STEP = SubjectType.record(RecordScheduleStepModel.REF);

    /** Why a step's own delete is kept from assistants. */
    private static final String IN_CHAIN = "a step has no code of its own: an assistant gives a schedule's whole"
        + " chain of steps with schedule_set";

    /**
     * Fires the chain now; offered on an enabled schedule. A background run whose code answers at once: a chain with a
     * long exec step outlasts any call, so its run is followed (run_read, the run's page) and ends in words naming the
     * schedule run it made and how that ended.
     */
    public static final Operation<Row, Void, Void> RUN_SCHEDULE =
        Operation.declare(HohenheimIds.id("run_schedule"))
            .happened(OperationSentences.of("run_schedule"))
            .label(HohenheimMicrocopy.INSTANCE_SCHEDULE.of("run_now"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("run_schedule_description"))
            .icon(Icon.of("play"))
            .one(SCHEDULE)
            .gate(OperationGate.open())
            .command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION))
            .background(OperationSteps.of(
                OperationSteps.step("run", HohenheimMicrocopy.INSTANCE_SCHEDULE.of("run_chain_step"))))
            .register();

    /** Removes the schedule with its chain and run history. */
    public static final Operation<Row, Void, Integer> DELETE_SCHEDULE =
        Operation.declare(HohenheimIds.id("delete_schedule"))
            .happened(OperationSentences.of("delete_schedule"))
            .label(CmsMicrocopy.of("delete"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("delete_schedule_description"))
            .icon(Icon.TRASH)
            .one(SCHEDULE)
            .gate(OperationGate.open())
            .result(Integer.class)
            .command(COMMAND)
            .register();

    /** Removes one chain step; the chain now runs under the authority of whoever removed it. */
    public static final Operation<Row, Void, Integer> DELETE_STEP =
        Operation.declare(HohenheimIds.id("delete_schedule_step"))
            .happened(OperationSentences.of("delete_schedule_step"))
            .label(CmsMicrocopy.of("delete"))
            .icon(Icon.TRASH)
            .one(STEP)
            .notForAssistants(InstanceScheduleOperations.IN_CHAIN)
            .gate(OperationGate.open())
            .result(Integer.class)
            .command(COMMAND)
            .register();

    private InstanceScheduleOperations() {
    }
}
