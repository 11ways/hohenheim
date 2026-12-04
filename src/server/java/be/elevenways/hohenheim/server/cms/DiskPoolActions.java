package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.pool.DiskPoolSteps;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A server's disk pools as operations: the preview of a pool from ticked drives and a name, and its making (DiskPools
 * holds the mechanism; HostParts registers the server read's lines that list the pools).
 *
 * AIDEV-NOTE: no screen yet (board FO146 screens 2 to 8 come after the operations): the server's read lists the
 * pools and the drives allowed for one, and the server_pool_set tool previews and makes. The preview is the making's
 * own judgement asked with nothing touched, so the two never disagree.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolActions {

    /** The pool's name: a lowercase letter, then up to 15 lowercase letters or digits. */
    static final StringField NAME = StringField.builder("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_name"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_name")).required().build();

    /** Its drives, by serial, separated by spaces or commas. */
    static final StringField DRIVES = StringField.builder("drives")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_drives"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_drives")).required().build();

    /** The drives that hold something, by serial, which the caller names to have them erased. */
    static final StringField CONFIRM = StringField.builder("confirm")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_confirm"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_confirm")).build();

    /**
     * @param name    the pool's name
     * @param drives  its drives, by serial
     * @param confirm the drives that hold something, named to be erased
     */
    public record Asked(@Nullable String name, @Nullable String drives, @Nullable String confirm) {

        /** @return the request this asks */
        public DiskPools.@NonNull Request request() {
            return new DiskPools.Request(Objects.toString(this.name, "").trim(), serials(this.drives),
                serials(this.confirm));
        }
    }

    private static final FormSpec FORM = FormSpec.builder().add(NAME).add(DRIVES).add(CONFIRM).build();

    private static final OperationInput<Asked> INPUT = OperationInput.of(FORM, Asked.class,
        values -> new Asked(values.get(NAME), values.get(DRIVES), values.get(CONFIRM)));

    /** Previews a pool of a server's drives: its plan, or every reason it is refused; nothing is touched. */
    public static final Operation<Row, Asked, Microcopy> PREVIEW = StorageAreaActions.onServer("preview_disk_pool")
        .input(INPUT)
        .result(Microcopy.class)
        .facts(OperationFact.READ_ONLY)
        .register();

    /** Makes a pool of a server's drives, erasing them; refused in words before anything is touched. */
    public static final Operation<Row, Asked, Microcopy> MAKE = StorageAreaActions.onServer("make_disk_pool")
        .input(INPUT)
        .result(Microcopy.class)
        .facts(OperationFact.DESTRUCTIVE)
        .command(OperationCommand.perSubject().execution(CommandExecution
            .OUTSIDE_TRANSACTION))
        .background(stages())
        .register();

    static {
        OperationHandlers.attach(PREVIEW).handle(call -> new DiskPools().preview(call.subject(),
            Objects.requireNonNull(call.input()).request(), HostShell.forHost(call.subject())));
        OperationHandlers.attach(MAKE).handle(call -> {
            DiskPools.Made made = new DiskPools().make(call.subject(), Objects.requireNonNull(call.input()).request(),
                HostShell.forHost(call.subject()), progressOf(call));
            call.reportOutcome(made.words());
            return made.words();
        });
    }

    private DiskPoolActions() {
    }

    /** @return a making's progress reported on its operation run, a stop asked there ending it */
    public static DiskPools.@NonNull Progress progressOf(@NonNull OperationCall<Row, Asked> call) {
        return new DiskPools.Progress() {
            @Override
            public void stepDone(DiskPoolSteps.@NonNull Stage stage, @NonNull Microcopy words) {
                call.reportStepDone(words);
            }

            @Override
            public boolean stopRequested() {
                return call.stopRequested();
            }
        };
    }

    /** @return the run's steps: one per stage of a making, in their order */
    private static @NonNull OperationSteps stages() {
        List<OperationSteps.Step> steps = new ArrayList<>();
        for (DiskPoolSteps.Stage stage : DiskPoolSteps.Stage.values()) {
            steps.add(OperationSteps.step(stage.id(), HohenheimMicrocopy.DISK_POOL.of("pool_stage_" + stage.id())));
        }
        return OperationSteps.of(steps.toArray(OperationSteps.Step[]::new));
    }

    /** @return the serials a field lists, separated by spaces or commas */
    static @NonNull List<String> serials(@Nullable String listed) {
        List<String> serials = new ArrayList<>();
        if (listed != null) {
            for (String serial : listed.split("[\\s,]+")) {
                if (!serial.isEmpty()) {
                    serials.add(serial);
                }
            }
        }
        return List.copyOf(serials);
    }
}
