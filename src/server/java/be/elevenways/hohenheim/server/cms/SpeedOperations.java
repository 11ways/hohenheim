package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SpeedWeeklyModel;
import be.elevenways.hohenheim.server.speed.SpeedOutcome;
import be.elevenways.hohenheim.server.speed.SpeedProgram;
import be.elevenways.hohenheim.server.speed.SpeedRuns;
import be.elevenways.hohenheim.server.speed.SpeedWeekly;
import be.elevenways.hohenheim.server.speed.SpeedWords;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.bench.Family;
import be.elevenways.zenit.bench.LeftOutReason;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TimeField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Measuring a server's machine as operations (board FO178 screens 1 and 3): Measure now, with or without the disk
 * part, Stop measuring, and the weekly time set or cleared; the Speed tab's buttons and the assistant's
 * server_speed_set run the same four.
 *
 * AIDEV-NOTE: every one RUNS WHERE ITS SUBJECT LIVES: a managed server's record on its master carries the operation
 * to that server, which measures its own machine and keeps its own runs. Measure now is a background run whose five
 * steps are the program's five families, each done with its number or left undone with the program's reason.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedOperations {

    /**
     * "Measure without the disk part": the disk and safe-write numbers keep their earlier values. The disk part's
     * cost is this choice's own help, so the dialog's body never states a cost the choice may leave out.
     *
     * AIDEV-NOTE: not a conditional Computed notice: this operation runs where its subject lives, and its input
     * travels as posted values, which refuses a Computed entry at boot.
     */
    public static final BooleanField WITHOUT_DISK = BooleanField.builder("without_disk")
        .label(HohenheimMicrocopy.SPEED.of("speed_without_disk"))
        .help(HohenheimMicrocopy.SPEED.of("speed_disk_cost").withArg("bytes", SpeedProgram.SCRATCH_BYTES))
        .defaultValue(false).build();

    /** The weekday of the weekly run, by its ISO number (Monday 1), picked as the Screen tab picks its days. */
    public static final String WEEKDAY = "weekday";

    /** The time of the weekly run by the office clock. */
    public static final String TIME = "time";

    private static final StringField WEEKDAY_FIELD = StringField.builder(WEEKDAY)
        .label(HohenheimMicrocopy.SPEED.of("speed_weekday")).build();

    private static final TimeField TIME_FIELD = TimeField.builder(TIME)
        .label(HohenheimMicrocopy.SPEED.of("speed_time")).help(HohenheimMicrocopy.SPEED.of("speed_time_help")).build();

    /** @param without_disk whether the disk part is left out */
    public record Measure(@Nullable Boolean without_disk) {
    }

    /** Measures the server's machine now: one run of the program, its five families as the run's steps. */
    public static final Operation<Row, Measure, Microcopy> MEASURE = StorageAreaActions
        .onServer("measure_server_speed")
        .icon(Icon.of("gauge-high"))
        .input(OperationInput.of(FormSpec.builder().add(WITHOUT_DISK).build(), Measure.class,
            values -> new Measure(values.get(WITHOUT_DISK))))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        // Its own lock, never the server's: a run of minutes must not hold up any other operation on that server.
        .command(OperationCommand.perVerbAndSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(steps().toArray(new OperationSteps.Step[0])))
        .register();

    /** Stops the machine's running measurement: the program removes its file, and a stopped run keeps nothing. */
    public static final Operation<Row, Void, Microcopy> STOP = StorageAreaActions.onServer("stop_server_speed")
        .icon(Icon.of("stop"))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        // A stop reaches the run while it holds its own lock, and waits on nothing else done to the server.
        .command(OperationCommand.perVerbAndSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .register();

    /**
     * Switches the server's weekly measurement on at a weekday and time, or moves it there; it first runs at that
     * time's next occurrence.
     */
    public static final Operation<Row, OperationInput.Values, Microcopy> SET_WEEKLY = StorageAreaActions
        .onServer("set_server_speed_weekly")
        .icon(Icon.of("calendar"))
        .input(OperationInput.derived(FormSpec.builder()
            .add(Select.of(WEEKDAY_FIELD).options(OptionSource.of(ServerScreenActions.weekdays()))
                .presentation(Select.Presentation.SEGMENTS).clearable(false).build())
            .add(Plain.of(TIME_FIELD)).build()))
        .result(Microcopy.class)
        .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    /** Switches the server's weekly measurement off. */
    public static final Operation<Row, Void, Microcopy> CLEAR_WEEKLY = StorageAreaActions
        .onServer("clear_server_speed_weekly")
        .icon(Icon.of("xmark"))
        .result(Microcopy.class)
        .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    static {
        OperationHandlers.attach(MEASURE)
            .availability((server, access) -> SpeedRuns.running(SpeedRuns.machineOf(server)) == null ? null
                : SpeedRuns.Skip.ALREADY_MEASURING.words())
            .handle(SpeedOperations::measure);
        OperationHandlers.attach(STOP).handle(call -> {
            Row server = call.subject();
            String name = SpeedProgram.nameOf(server);
            return switch (SpeedRuns.stop(SpeedRuns.machineOf(server))) {
                case ASKED -> HohenheimMicrocopy.SPEED.of("speed_stop_asked").withArg("server", name);
                case PENDING -> HohenheimMicrocopy.SPEED.of("speed_stop_pending").withArg("server", name);
                case NOT_DELIVERED -> throw Violations.ofForm(HohenheimMicrocopy.SPEED.of("speed_stop_not_delivered")
                    .withArg("server", name));
                case NOTHING -> throw Violations.ofForm(HohenheimMicrocopy.SPEED.of("speed_nothing_to_stop")
                    .withArg("server", name));
            };
        });
        OperationHandlers.attach(SET_WEEKLY).handle(call -> {
            OperationInput.Values values = Objects.requireNonNull(call.input());
            Integer weekday = RawValues.parsedInt(String.valueOf(values.get(WEEKDAY)));
            if (weekday == null || weekday < 1 || weekday > 7) {
                throw Violations.ofField(WEEKDAY, values.get(WEEKDAY),
                    HohenheimMicrocopy.SPEED.of("speed_weekly_refused"));
            }
            LocalTime time = ServerScreenActions.timeOf(values, TIME);
            Row server = call.subject();
            SpeedWeeklyModel model = Models.get(SpeedWeeklyModel.class);
            Row row = model.find().noCache().where(SpeedWeeklyModel.HOST_ID.eq(server.get(HostModel.ID))).first();
            if (row == null) {
                row = model.createEmptyRow();
                row.set(SpeedWeeklyModel.HOST_ID, server.get(HostModel.ID));
            }
            row.set(SpeedWeeklyModel.WEEKDAY, weekday);
            row.set(SpeedWeeklyModel.HOUR, time.getHour());
            row.set(SpeedWeeklyModel.MINUTE, time.getMinute());
            row.set(SpeedWeeklyModel.SET_AT, Now.instant());
            row.set(SpeedWeeklyModel.SET_BY, askedBy(call.access()));
            model.save(row);
            SpeedRuns.changed(server);
            return HohenheimMicrocopy.SPEED.of("speed_weekly_set").withArg("server", SpeedProgram.nameOf(server))
                .withArg("when", SpeedWeekly.words(row)).withArg("next", SpeedWeekly.nextOf(row));
        });
        OperationHandlers.attach(CLEAR_WEEKLY).handle(call -> {
            Row server = call.subject();
            Models.get(SpeedWeeklyModel.class).find().where(SpeedWeeklyModel.HOST_ID.eq(server.get(HostModel.ID)))
                .delete();
            SpeedRuns.changed(server);
            return HohenheimMicrocopy.SPEED.of("speed_weekly_cleared").withArg("server", SpeedProgram.nameOf(server));
        });
    }

    private SpeedOperations() {
    }

    private static @NonNull List<OperationSteps.Step> steps() {
        List<OperationSteps.Step> steps = new ArrayList<>();
        for (Family family : Family.values()) {
            steps.add(OperationSteps.step(family.key().replace('-', '_'), SpeedWords.family(family)));
        }
        return steps;
    }

    /** One run: opened, measured on this thread, its families told as the run's steps, its end as the outcome. */
    private static @NonNull Microcopy measure(@NonNull OperationCall<Row, Measure> call) {
        Row server = call.subject();
        boolean disk = !Boolean.TRUE.equals(Objects.requireNonNull(call.input()).without_disk());
        int runId;
        try {
            runId = SpeedRuns.open(server, SpeedRuns.Trigger.PERSON, askedBy(call.access()), disk);
        } catch (SpeedProgram.Refused refused) {
            throw Violations.ofForm(refused.words());
        }
        SpeedOutcome outcome = SpeedRuns.measure(server, runId, disk, new SpeedRuns.Listener() {
            @Override
            public void familyEnded(@NonNull Family family, @Nullable Double score, @Nullable LeftOutReason leftOut) {
                if (leftOut != null) {
                    call.reportStepUndone(SpeedWords.leftOut(leftOut));
                } else {
                    call.reportStepDone(score == null ? HohenheimMicrocopy.SPEED.of("speed_no_score")
                        : HohenheimMicrocopy.SPEED.of("speed_score").withArg("score", Math.round(score)));
                }
            }

            @Override
            public void passing(@NonNull Family family, int step, int steps) {
                call.progress().reportProgressMessage(call.subjectAccess().text(HohenheimMicrocopy.SPEED
                    .of("speed_pass").withArg("pass", step).withArg("passes", steps)));
            }

            @Override
            public void onStop(@NonNull Runnable stop) {
                call.onStopRequested(stop);
            }
        });
        if (outcome == SpeedOutcome.SKIPPED) {
            // The machine's own lock refused the launch: another process or install measures it now.
            throw Violations.ofForm(SpeedRuns.Skip.ALREADY_MEASURING.words());
        }
        Microcopy said = HohenheimMicrocopy.SPEED.of("speed_ended").withArg("server", SpeedProgram.nameOf(server))
            .withArg("outcome", outcome.words());
        call.reportOutcome(said);
        return said;
    }

    /** @return the name of the person asking, as their history names them, or null for system work */
    static @Nullable String askedBy(@Nullable AccessContext access) {
        if (access == null || access.principal() == null) {
            return null;
        }
        String name = access.principal().displayName();
        return name == null || name.isBlank() ? null : name;
    }
}
