package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.pool.DiskPoolTypes;
import be.elevenways.hohenheim.server.host.pool.DiskPoolWorks;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolType;
import be.elevenways.hohenheim.server.host.pool.SystemMirrorHalf;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A server's disk pools as operations: the preview and the making of a pool from ticked drives and a name, the preview
 * and the replacement of one of its drives, and taking a pool apart on request (DiskPools holds the mechanism;
 * HostParts registers the server read's lines that list the pools with their health and running work).
 *
 * AIDEV-NOTE: a pool of drives as they are is made on its make page (MakePoolPage, board FO184 screens 1 and 2): the
 * page's Read the drives is READ, a background run whose reading is kept, and its Make is MAKE naming that reading.
 * A RAID 6 pool has no screen yet (board FO146 screens 2 to 8): the server_pool_set tool previews, makes, replaces
 * and takes apart. A preview is its operation's own judgement asked with nothing touched, so the two never disagree.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolActions {

    /** The pool's name: a lowercase letter, then up to 15 lowercase letters or digits. */
    static final StringField NAME = name().build();

    /**
     * The name of the pool a making asks, under board FO184's example name as its placeholder: a name and no words,
     * so it reads alike in every language.
     */
    static final StringField MADE_NAME = name().placeholder("tardis").build();

    /** Its drives, by serial, separated by spaces or commas. */
    static final StringField DRIVES = StringField.builder("drives")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_drives"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_drives")).required().build();

    /** The drives that hold something, by serial, which the caller names to have them erased. */
    static final StringField CONFIRM = StringField.builder("confirm")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_confirm"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_confirm")).build();

    /** The drive that leaves a pool, by serial; it may be gone already. */
    static final StringField OLD = StringField.builder("old")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_old"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_old")).required().build();

    /** The drive that takes its place, by serial. */
    static final StringField WITH = StringField.builder("with")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_with"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_with")).required().build();

    /** The pool's name typed again, as every destructive operation of Hohenheim asks it. */
    static final StringField CONFIRM_NAME = StringField.builder("typed")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_confirm_name"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_confirm_name")).required().build();

    /** Whether the pool keeps a spare reserve: free space a failed drive is rebuilt onto by itself. */
    static final BooleanField KEEP = BooleanField.builder("reserve").defaultValue(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_reserve"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_reserve")).build();

    /** The type of pool a making asks for, by its token; none is the default type. */
    static final StringField TYPE = StringField.builder("type")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_type"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_type")).build();

    /** The drive a closed pool opens without, by serial. */
    static final StringField DRIVE = StringField.builder("drive")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_drive"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_drive")).required().build();

    /** That drive's label typed again, or its serial when it has none, as the open without it asks. */
    static final StringField CONFIRM_DRIVE = StringField.builder("label")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_typed_drive"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_typed_drive")).build();

    /** The reading of the drives a making from the make page is confirmed against, as the page names it. */
    static final StringField READING = StringField.builder("reading")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_reading"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_reading")).build();

    /** The drives SMART says are failing, by serial, which the caller names to have them taken all the same. */
    static final StringField FAILING = StringField.builder("failing")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_failing"))
        .help(HohenheimMicrocopy.HELP.of("disk_pool_failing")).build();

    /** @return the pool's name as every input asks it, before what one input adds */
    private static StringField.@NonNull Builder name() {
        return StringField.builder("name").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_name"))
            .help(HohenheimMicrocopy.HELP.of("disk_pool_name")).required();
    }

    /**
     * @param name    the pool's name
     * @param drives  its drives, by serial
     * @param confirm the drives that hold something, named to be erased
     */
    public record Asked(@Nullable String name, @Nullable String drives, @Nullable String confirm) {

        /** @return the request this asks: drives added to a pool, which names no type */
        public DiskPools.@NonNull Request request() {
            return new DiskPools.Request(Objects.toString(this.name, "").trim(), serials(this.drives),
                serials(this.confirm));
        }
    }

    /**
     * @param name    the pool's name
     * @param drives  its drives, by serial
     * @param confirm the drives that hold something, named to be erased
     * @param type    the type it is made of, by its token; null or blank for the default type
     * @param reading the reading of its drives it is confirmed against, null to read them whole
     * @param failing the drives SMART says are failing, named to be taken all the same
     */
    public record MakeAsked(@Nullable String name, @Nullable String drives, @Nullable String confirm,
                            @Nullable String type, @Nullable String reading, @Nullable String failing) {

        /** @return the making this asks */
        public DiskPools.@NonNull Request request() {
            String pool = Objects.toString(this.name, "").trim();
            String asked = Objects.toString(this.type, "").trim();
            String read = this.reading == null || this.reading.isBlank() ? null : this.reading.trim();
            return new DiskPools.Request(pool, serials(this.drives), serials(this.confirm),
                asked.isEmpty() ? DiskPoolTypes.DEFAULT.getPath() : asked, read, serials(this.failing));
        }
    }

    /**
     * @param name    the pool's name
     * @param old     the drive that leaves it
     * @param with    the drive that takes its place
     * @param confirm the drives that hold something, named to be erased
     */
    public record ReplaceAsked(@Nullable String name, @Nullable String old, @Nullable String with,
                               @Nullable String confirm) {

        /** @return the replacement this asks */
        public DiskPools.@NonNull Replacement replacement() {
            return new DiskPools.Replacement(Objects.toString(this.name, "").trim(),
                Objects.toString(this.old, "").trim(), Objects.toString(this.with, "").trim(), serials(this.confirm));
        }
    }

    /**
     * @param name  the pool's name
     * @param typed its name typed again
     */
    public record TakeApartAsked(@Nullable String name, @Nullable String typed) {
    }

    /**
     * @param name    the pool's name
     * @param reserve whether it keeps a spare reserve
     */
    public record ReserveAsked(@Nullable String name, @Nullable Boolean reserve) {
    }

    /**
     * @param name  the pool's name
     * @param drive the drive it opens without, by serial
     * @param label that drive's label typed again, or its serial when it has none
     */
    public record OpenWithoutAsked(@Nullable String name, @Nullable String drive, @Nullable String label) {
    }

    /**
     * @param name  the pool's name
     * @param drive the drive whose check starts or stops, by serial
     */
    public record CheckAsked(@Nullable String name, @Nullable String drive) {
    }

    /**
     * @param with    the drive that becomes the system mirror's second half, by serial
     * @param confirm the drives that hold something, named to be erased
     * @param reading the reading of the drive its preview named
     * @param failing the drives SMART says are failing, named to be taken all the same
     */
    public record MirrorAsked(@Nullable String with, @Nullable String confirm, @Nullable String reading,
                              @Nullable String failing) {

        /** @return the second half this asks */
        public SystemMirrorHalf.@NonNull Request request() {
            return new SystemMirrorHalf.Request(Objects.toString(this.with, "").trim(), serials(this.confirm),
                this.reading == null || this.reading.isBlank() ? null : this.reading.trim(), serials(this.failing));
        }
    }

    private static final OperationInput<Asked> INPUT = OperationInput.of(
        FormSpec.builder().add(NAME).add(DRIVES).add(CONFIRM).build(), Asked.class,
        values -> new Asked(values.get(NAME), values.get(DRIVES), values.get(CONFIRM)));

    private static final OperationInput<MakeAsked> MAKE_INPUT = OperationInput.of(
        FormSpec.builder().add(MADE_NAME).add(DRIVES).add(CONFIRM).add(TYPE).add(READING).add(FAILING).build(),
        MakeAsked.class, values -> new MakeAsked(values.get(MADE_NAME), values.get(DRIVES), values.get(CONFIRM),
            values.get(TYPE), values.get(READING), values.get(FAILING)));

    private static final OperationInput<ReplaceAsked> REPLACE_INPUT = OperationInput.of(
        FormSpec.builder().add(NAME).add(OLD).add(WITH).add(CONFIRM).build(), ReplaceAsked.class,
        values -> new ReplaceAsked(values.get(NAME), values.get(OLD), values.get(WITH), values.get(CONFIRM)));

    private static final OperationInput<TakeApartAsked> TAKE_APART_INPUT = OperationInput.of(
        FormSpec.builder().add(NAME).add(CONFIRM_NAME).build(), TakeApartAsked.class,
        values -> new TakeApartAsked(values.get(NAME), values.get(CONFIRM_NAME)));


    private static final OperationInput<ReserveAsked> RESERVE_INPUT = OperationInput.of(
        FormSpec.builder().add(NAME).add(KEEP).build(), ReserveAsked.class,
        values -> new ReserveAsked(values.get(NAME), values.get(KEEP)));

    private static final OperationInput<OpenWithoutAsked> OPEN_WITHOUT_INPUT = OperationInput.of(
        FormSpec.builder().add(NAME).add(DRIVE).add(CONFIRM_DRIVE).build(), OpenWithoutAsked.class,
        values -> new OpenWithoutAsked(values.get(NAME), values.get(DRIVE), values.get(CONFIRM_DRIVE)));

    private static final OperationInput<CheckAsked> CHECK_INPUT = OperationInput.of(
        FormSpec.builder().add(NAME).add(DRIVE).build(), CheckAsked.class,
        values -> new CheckAsked(values.get(NAME), values.get(DRIVE)));

    private static final OperationInput<MirrorAsked> MIRROR_INPUT = OperationInput.of(
        FormSpec.builder().add(WITH).add(CONFIRM).add(READING).add(FAILING).build(), MirrorAsked.class,
        values -> new MirrorAsked(values.get(WITH), values.get(CONFIRM), values.get(READING), values.get(FAILING)));
    /** Previews a pool of a server's drives: its plan, or every reason it is refused; nothing is touched. */
    public static final Operation<Row, MakeAsked, Microcopy> PREVIEW = StorageAreaActions.onServer("preview_disk_pool")
        .input(MAKE_INPUT)
        .result(Microcopy.class)
        .facts(OperationFact.READ_ONLY)
        .register();

    /**
     * Makes a pool of a server's drives, erasing them unless its type keeps what they hold; refused in words before
     * anything is touched. Its run walks its type's own stages alone: nobody adopting drives full of files reads
     * "Erase".
     */
    public static final Operation<Row, MakeAsked, Microcopy> MAKE = StorageAreaActions.onServer("make_disk_pool")
        .input(MAKE_INPUT)
        .result(Microcopy.class)
        .facts(OperationFact.DESTRUCTIVE)
        .command(OperationCommand.perSubject().execution(CommandExecution
            .OUTSIDE_TRANSACTION))
        .background(steps(DiskPools.makingStages()).chosenBy(input -> input instanceof MakeAsked asked
            ? DiskPools.makingStagesOf(asked.type()) : null))
        .register();

    /**
     * Reads every drive of a server a pool of drives as they are may take, nothing touched: each file once, for the
     * paths on two drives and what each top folder holds; the reading is kept for the make page (JoinedPoolReadings).
     * A run of minutes on full drives, with its own lock, never the server's.
     */
    public static final Operation<Row, Void, Microcopy> READ = StorageAreaActions.onServer("read_disk_pool_drives")
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(OperationCommand.perVerbAndSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(steps(List.of(JoinedPoolType.READ_STAGE)))
        .register();

    /** Previews replacing a drive of a pool: how it runs and what the pool has afterwards; nothing is touched. */
    public static final Operation<Row, ReplaceAsked, Microcopy> PREVIEW_REPLACE =
        StorageAreaActions.onServer("preview_disk_pool_replace")
            .input(REPLACE_INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.READ_ONLY)
            .register();

    /** Replaces a drive of a pool, erasing the new one: each built part rebuilt onto it, the old drive released. */
    public static final Operation<Row, ReplaceAsked, Microcopy> REPLACE =
        StorageAreaActions.onServer("replace_disk_pool_drive")
            .input(REPLACE_INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.DESTRUCTIVE)
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .background(steps(DiskPoolWorks.REPLACE.stages()))
            .register();

    /** Takes a pool apart on request, its name typed again: refused while anything uses it; its drives end empty. */
    public static final Operation<Row, TakeApartAsked, Microcopy> TAKE_APART =
        StorageAreaActions.onServer("take_apart_disk_pool")
            .input(TAKE_APART_INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.DESTRUCTIVE)
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .background(steps(DiskPoolWorks.TAKE_APART.stages()))
            .register();

    /** Previews adding drives to a pool: what it gains now and once grown, and how it grows; nothing is touched. */
    public static final Operation<Row, Asked, Microcopy> PREVIEW_ADD =
        StorageAreaActions.onServer("preview_disk_pool_add")
            .input(INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.READ_ONLY)
            .register();

    /** Adds drives to a pool, erasing them, and grows the pool over them part by part. */
    public static final Operation<Row, Asked, Microcopy> ADD =
        StorageAreaActions.onServer("add_disk_pool_drives")
            .input(INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.DESTRUCTIVE)
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .background(steps(DiskPoolWorks.ADD.stages()))
            .register();

    /** Previews switching a pool's spare reserve: what it keeps aside, what is usable, what is missing; nothing moves. */
    public static final Operation<Row, ReserveAsked, Microcopy> PREVIEW_RESERVE =
        StorageAreaActions.onServer("preview_disk_pool_reserve")
            .input(RESERVE_INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.READ_ONLY)
            .register();

    /** Switches a pool's spare reserve on (its filesystem shrunk to what one failure leaves) or off. */
    public static final Operation<Row, ReserveAsked, Microcopy> SET_RESERVE =
        StorageAreaActions.onServer("set_disk_pool_reserve")
            .input(RESERVE_INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.DESTRUCTIVE)
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .register();

    /** Previews opening a closed pool without a drive that is away: what its apps then find; nothing is touched. */
    public static final Operation<Row, OpenWithoutAsked, Microcopy> PREVIEW_OPEN_WITHOUT =
        StorageAreaActions.onServer("preview_disk_pool_open_without")
            .input(OPEN_WITHOUT_INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.READ_ONLY)
            .register();

    /** Opens a closed pool without a drive that is away, its label typed again; the drive joins again once back. */
    public static final Operation<Row, OpenWithoutAsked, Microcopy> OPEN_WITHOUT =
        StorageAreaActions.onServer("open_disk_pool_without")
            .input(OPEN_WITHOUT_INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.DESTRUCTIVE)
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .register();

    /**
     * Checks one drive of a pool now, beside its schedule: its files read once by the kernel at the lowest priority;
     * nothing is changed on it.
     */
    public static final Operation<Row, CheckAsked, Microcopy> CHECK =
        StorageAreaActions.onServer("check_disk_pool_drive")
            .input(CHECK_INPUT)
            .result(Microcopy.class)
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .register();

    /** Stops the running check of one drive of a pool; its next turn comes a month after it started. */
    public static final Operation<Row, CheckAsked, Microcopy> STOP_CHECK =
        StorageAreaActions.onServer("stop_disk_pool_check")
            .input(CHECK_INPUT)
            .result(Microcopy.class)
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .register();

    /** Previews giving the server's own system mirror its second half on a drive: its plan, or every refusal. */
    public static final Operation<Row, MirrorAsked, Microcopy> PREVIEW_MIRROR =
        StorageAreaActions.onServer("preview_system_mirror")
            .input(MIRROR_INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.READ_ONLY)
            .register();

    /**
     * Gives the server's own system mirror its second half: the drive erased, cut as the healthy half, added to each
     * mirror, its boot entry made, and the rebuild followed until both halves are in step.
     */
    public static final Operation<Row, MirrorAsked, Microcopy> MIRROR =
        StorageAreaActions.onServer("give_system_mirror_half")
            .input(MIRROR_INPUT)
            .result(Microcopy.class)
            .facts(OperationFact.DESTRUCTIVE)
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .background(steps(List.of(SystemMirrorHalf.HALF_STAGE, SystemMirrorHalf.REBUILD_STAGE)))
            .register();

    static {
        OperationHandlers.attach(PREVIEW).handle(call -> new DiskPools().preview(call.subject(),
            Objects.requireNonNull(call.input()).request(), HostShell.forHost(call.subject())));
        OperationHandlers.attach(READ).handle(call -> {
            Microcopy read = JoinedPoolType.readCandidates(call.subject(), HostShell.forHost(call.subject()),
                progressOf(call));
            call.reportOutcome(read);
            return read;
        });
        OperationHandlers.attach(MAKE).handle(call -> {
            DiskPools.Made made = new DiskPools().make(call.subject(), Objects.requireNonNull(call.input()).request(),
                HostShell.forHost(call.subject()), progressOf(call));
            call.reportOutcome(made.words());
            return made.words();
        });
        OperationHandlers.attach(PREVIEW_REPLACE).handle(call -> new DiskPools().preview(call.subject(),
            Objects.requireNonNull(call.input()).replacement(), HostShell.forHost(call.subject())));
        OperationHandlers.attach(REPLACE).handle(call -> {
            Microcopy replaced = new DiskPools().replace(call.subject(),
                Objects.requireNonNull(call.input()).replacement(), HostShell.forHost(call.subject()),
                progressOf(call));
            call.reportOutcome(replaced);
            return replaced;
        });
        OperationHandlers.attach(TAKE_APART).handle(call -> {
            TakeApartAsked asked = Objects.requireNonNull(call.input());
            Microcopy taken = new DiskPools().takeApart(call.subject(), Objects.toString(asked.name(), "").trim(),
                asked.typed() == null ? null : asked.typed().trim(), HostShell.forHost(call.subject()));
            call.reportStepDone(taken);
            call.reportOutcome(taken);
            return taken;
        });
        OperationHandlers.attach(PREVIEW_ADD).handle(call -> new DiskPools().previewAdd(call.subject(),
            Objects.requireNonNull(call.input()).request(), HostShell.forHost(call.subject())));
        OperationHandlers.attach(ADD).handle(call -> {
            Microcopy grown = new DiskPools().add(call.subject(), Objects.requireNonNull(call.input()).request(),
                HostShell.forHost(call.subject()), progressOf(call));
            call.reportOutcome(grown);
            return grown;
        });
        OperationHandlers.attach(PREVIEW_RESERVE).handle(call -> reserve(call, true));
        // AIDEV-NOTE: reserve and open_without run no background run: their handler answers its words and reports no
        // outcome (OperationCall.reportOutcome throws there, after the effect, which the receipt keeps as an outcome
        // unknown: the pool opened while every caller was told "Do not repeat this operation").
        OperationHandlers.attach(SET_RESERVE).handle(call -> reserve(call, false));
        OperationHandlers.attach(PREVIEW_OPEN_WITHOUT).handle(call -> openWithout(call, true));
        // A pool's page places these over the pool's own server, read through this source (DiskPoolPage.OPEN_WITHOUT,
        // DiskPoolPage.CHECK_AGAIN).
        RecordSource<HostModel> servers = RecordSource.of(HostModel.REF).id(HohenheimIds.id("pool_servers"))
            .project(HostModel.ID).build();
        OperationHandlers.attach(OPEN_WITHOUT).source(servers).handle(call -> openWithout(call, false));
        // AIDEV-NOTE: a check, like open_without, answers its words and reports no outcome.
        OperationHandlers.attach(CHECK).source(servers)
            .handle(call -> {
                CheckAsked asked = Objects.requireNonNull(call.input());
                return new DiskPools().check(call.subject(), Objects.toString(asked.name(), "").trim(),
                    Objects.toString(asked.drive(), "").trim(), HostShell.forHost(call.subject()));
            });
        OperationHandlers.attach(STOP_CHECK).handle(call -> {
            CheckAsked asked = Objects.requireNonNull(call.input());
            return new DiskPools().stopCheck(call.subject(), Objects.toString(asked.name(), "").trim(),
                Objects.toString(asked.drive(), "").trim(), HostShell.forHost(call.subject()));
        });
        OperationHandlers.attach(PREVIEW_MIRROR).handle(call -> new SystemMirrorHalf().preview(call.subject(),
            Objects.requireNonNull(call.input()).request(), HostShell.forHost(call.subject())));
        OperationHandlers.attach(MIRROR).handle(call -> {
            Microcopy given = new SystemMirrorHalf().give(call.subject(),
                Objects.requireNonNull(call.input()).request(), HostShell.forHost(call.subject()), progressOf(call));
            call.reportOutcome(given);
            return given;
        });
    }

    private DiskPoolActions() {
    }

    private static @NonNull Microcopy reserve(@NonNull OperationCall<Row, ReserveAsked> call, boolean preview) {
        ReserveAsked asked = Objects.requireNonNull(call.input());
        return new DiskPools().reserve(call.subject(), Objects.toString(asked.name(), "").trim(),
            !Boolean.FALSE.equals(asked.reserve()), preview, HostShell.forHost(call.subject()));
    }

    private static @NonNull Microcopy openWithout(@NonNull OperationCall<Row, OpenWithoutAsked> call,
                                                  boolean preview) {
        OpenWithoutAsked asked = Objects.requireNonNull(call.input());
        return new DiskPools().openWithout(call.subject(), Objects.toString(asked.name(), "").trim(),
            Objects.toString(asked.drive(), "").trim(), asked.label() == null ? null : asked.label().trim(), preview,
            HostShell.forHost(call.subject()));
    }

    /** @return an operation's progress reported on its run, a stop asked there ending it */
    public static DiskPools.@NonNull Progress progressOf(@NonNull OperationCall<Row, ?> call) {
        return new DiskPools.Progress() {
            @Override
            public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
                call.reportStepDone(words);
            }

            @Override
            public void stepSkipped(@NonNull String stage) {
                call.reportStepSkipped();
            }

            @Override
            public boolean stopRequested() {
                return call.stopRequested();
            }
        };
    }

    /** @return the run's steps: one per stage, in their order */
    private static @NonNull OperationSteps steps(@NonNull List<String> stages) {
        List<OperationSteps.Step> steps = new ArrayList<>();
        for (String stage : stages) {
            steps.add(OperationSteps.step(stage, HohenheimMicrocopy.DISK_POOL.of("pool_stage_" + stage)));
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
