package be.elevenways.hohenheim.instance;

import java.util.List;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.KeptFromAssistants;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Volume declaration operations; identifiers and paths are verbatim, labels and refusals localized.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class VolumeOperations {
    private static final OperationCommand COMMAND = OperationCommand.perSubject();
    public static final IntegerField QUOTA_MB = IntegerField.builder().name("quota_mb").inputName("size_limit_mb")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("quota_mb")).help(HohenheimMicrocopy.HELP.of("volume_quota_mb"))
        .byteSize(ByteUnit.MEGABYTE).build();
    /**
     * The storage area a NEW volume's folder is made on, named by its name or mount point (a server's read lists
     * them); left out, it goes where its app's other folders lie, else where its kind's need is offered. A declared
     * volume keeps its area: only its move (volume_move) changes it.
     */
    public static final StringField PLACED_ON = StringField.builder("area")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area"))
        .help(HohenheimMicrocopy.HELP.of("volume_area")).build();
    /**
     * Consent to a kept folder becoming not kept: without it such a change is refused in words saying what the
     * snapshots and backups taken so far keep, before anything changes; a folder made anew reads nothing of it.
     *
     * AIDEV-NOTE: on the create form too, as an operation's record and its create both name its form's fields (boot
     * checks); PanelRecordWrites keeps it off volume_set's create.
     */
    public static final BooleanField NOT_KEPT_CONFIRMED = BooleanField.builder("confirm_not_kept")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("confirm_not_kept"))
        .help(HohenheimMicrocopy.HELP.of("confirm_not_kept")).build();

    /**
     * The volume's owner is its fixed parent (VolumeParts): named on every view, written from the create's parent,
     * never posted.
     */
    public static final FormSpec FORM = FormSpec.builder()
        .add(RelationPick.of(InstanceVolumeModel.INSTANCE_ID, InstanceModel.MODEL_ID).build())
        .add(InstanceVolumeModel.NAME).add(InstanceVolumeModel.CONTAINER_PATH)
        .add(QUOTA_MB).add(InstanceVolumeModel.EXCLUSIVE).add(InstanceVolumeModel.IN_PLACE)
        .add(InstanceVolumeModel.OWNER_UID).add(InstanceVolumeModel.OWNER_GID).add(PLACED_ON)
        .add(InstanceVolumeModel.KEPT).add(NOT_KEPT_CONFIRMED).add(InstanceVolumeModel.WRITE_ONCE)
        .add(InstanceVolumeModel.LEFT_OUT).add(InstanceVolumeModel.CHANGING)
        .add(InstanceVolumeModel.APP_DELETES).build();

    /**
     * @param in_place  whether its files are overwritten in place; fixed once the volume is declared
     * @param owner_uid the user number its folder itself is given to, null to leave it as made
     * @param owner_gid the group number beside it, null for the user's own number
     * @param area      the storage area a new volume's folder is made on, by name or mount point; null for its place
     * @param kept      whether its files are kept; null keeps the stored fact (a new volume: kept)
     * @param confirm_not_kept whether the caller confirmed that a kept folder asked not to be kept becomes so
     * @param write_once whether its files never change once written; null keeps the stored fact (a new volume: not)
     * @param left_out  the folders inside it that its backups leave empty, by their path there
     * @param changing  the folders inside it whose files do change, by their path there
     * @param app_deletes whether its app deletes files of its own there, in a volume whose files never change
     */
    public record Declaration(@Nullable Integer instance_id, @Nullable String name,
                              @Nullable String container_path, @Nullable Integer size_limit_mb,
                              @Nullable Boolean exclusive, @Nullable Boolean in_place,
                              @Nullable Integer owner_uid, @Nullable Integer owner_gid, @Nullable String area,
                              @Nullable Boolean kept, boolean confirm_not_kept, @Nullable Boolean write_once,
                              @Nullable List<String> left_out, @Nullable List<String> changing,
                              @Nullable Boolean app_deletes) {}

    private static final OperationInput<Declaration> INPUT = OperationInput.of(FORM, Declaration.class,
        values -> new Declaration(values.get(InstanceVolumeModel.INSTANCE_ID), values.get(InstanceVolumeModel.NAME),
            values.get(InstanceVolumeModel.CONTAINER_PATH), values.get(QUOTA_MB),
            values.get(InstanceVolumeModel.EXCLUSIVE), values.get(InstanceVolumeModel.IN_PLACE),
            values.get(InstanceVolumeModel.OWNER_UID), values.get(InstanceVolumeModel.OWNER_GID),
            values.get(PLACED_ON), values.get(InstanceVolumeModel.KEPT),
            Boolean.TRUE.equals(values.get(NOT_KEPT_CONFIRMED)), values.get(InstanceVolumeModel.WRITE_ONCE),
            values.get(InstanceVolumeModel.LEFT_OUT), values.get(InstanceVolumeModel.CHANGING),
            values.get(InstanceVolumeModel.APP_DELETES)));
    private static final SubjectType<Row> SUBJECT = SubjectType.record(InstanceVolumeModel.REF);
    public static final Operation<Void, Declaration, Integer> CREATE =
            Operation.declare(HohenheimIds.id("declare_volume"))
        .happened(OperationSentences.of("declare_volume"))
        .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("singular"))
        .noSubject().gate(HohenheimSources.OPERATOR
            .parentCapability("instance_id", InstanceModel.MODEL_ID, HohenheimCapabilities.CONFIG))
        .notForAssistants(KeptFromAssistants.RELATION_PICK).input(INPUT).result(Integer.class)
        .command(COMMAND.onDatasource("default")).register();
    public static final Operation<Row, Declaration, Void> UPDATE =
            Operation.declare(HohenheimIds.id("redeclare_volume"))
        .happened(OperationSentences.of("redeclare_volume"))
        .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("singular"))
        .one(SUBJECT).notForAssistants(KeptFromAssistants.RELATION_PICK)
        .gate(HohenheimSources.OPERATOR)
        .input(INPUT).patchable().command(COMMAND).register();
    public static final Operation<Row, Void, Void> DESTROY = Operation.declare(HohenheimIds.id("destroy_volume"))
        .happened(OperationSentences.of("destroy_volume"))
        .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("destroy"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("destroy_volume_description"))
        .icon(Icon.of("trash-can")).one(SUBJECT).verb(OperationVerb.DELETE)
        .gate(HohenheimSources.OPERATOR)
        .facts(OperationFact.DESTRUCTIVE, OperationFact.REACHES_OUTSIDE)
        .command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION)).register();

    /** The storage area a folder is moved onto, named by its name or mount point (a server's read lists them). */
    public static final StringField AREA = StringField.builder("area")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area"))
        .help(HohenheimMicrocopy.HELP.of("storage_area")).required().build();

    /**
     * Consent to a move that deletes kept snapshots of the folder (they lie inside it, as a ZFS dataset's do): without
     * it such a move is refused in words before anything stops.
     */
    public static final BooleanField DROP_SNAPSHOTS = BooleanField.builder("drop_snapshots")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("drop_snapshots"))
        .help(HohenheimMicrocopy.HELP.of("drop_snapshots")).build();
    public static final FormSpec MOVE_FORM = FormSpec.builder().add(AREA).add(DROP_SNAPSHOTS).build();

    /**
     * @param area          the name or mount point of the storage area the folder goes to
     * @param drop_snapshots whether the caller accepts that kept snapshots the move deletes go
     */
    public record AreaChoice(@Nullable String area, boolean drop_snapshots) {}

    private static final OperationInput<AreaChoice> MOVE_INPUT = OperationInput.of(MOVE_FORM, AreaChoice.class,
        values -> new AreaChoice(values.get(AREA), Boolean.TRUE.equals(values.get(DROP_SNAPSHOTS))));

    /**
     * Moves a folder onto another storage area of its server: its app stopped, its files copied and compared, its
     * row switched, its old folder removed, its app started again.
     */
    public static final Operation<Row, AreaChoice, Microcopy> MOVE_AREA =
            Operation.declare(HohenheimIds.id("move_volume_area"))
        .happened(OperationSentences.of("move_volume_area"))
        .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("move_area"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("move_volume_area_description"))
        .icon(Icon.of("arrow-right-arrow-left")).one(SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .facts(OperationFact.REACHES_OUTSIDE)
        .input(MOVE_INPUT).result(Microcopy.class)
        .command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION)).register();

    /** The folder inside the volume that becomes a volume of its own, by its path there or in the app. */
    public static final StringField SPLIT_FOLDER = StringField.builder("folder")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("split_folder"))
        .help(HohenheimMicrocopy.HELP.of("split_folder")).required().build();
    public static final StringField SPLIT_NAME = StringField.builder("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_name"))
        .help(HohenheimMicrocopy.HELP.of("volume_name")).required().build();
    /** The storage area the new volume goes to; left out, the one the folder lies on, where no file is copied. */
    public static final StringField SPLIT_AREA = StringField.builder("area")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area"))
        .help(HohenheimMicrocopy.HELP.of("split_area")).build();
    public static final FormSpec SPLIT_FORM = FormSpec.builder().add(SPLIT_FOLDER).add(SPLIT_NAME).add(SPLIT_AREA)
        .add(InstanceVolumeModel.LEFT_OUT).add(InstanceVolumeModel.CHANGING)
        .add(InstanceVolumeModel.APP_DELETES).build();

    /**
     * @param area     the name or mount point of the storage area it goes to, null for the one the folder lies on
     * @param left_out the folders inside the new volume that its backups leave empty
     * @param changing the folders inside the new volume whose files do change
     * @param app_deletes whether the app deletes files of its own there
     */
    public record SplitChoice(@Nullable String folder, @Nullable String name, @Nullable String area,
                              @Nullable List<String> left_out, @Nullable List<String> changing,
                              @Nullable Boolean app_deletes) {}

    private static final OperationInput<SplitChoice> SPLIT_INPUT = OperationInput.of(SPLIT_FORM, SplitChoice.class,
        values -> new SplitChoice(values.get(SPLIT_FOLDER), values.get(SPLIT_NAME), values.get(SPLIT_AREA),
            values.get(InstanceVolumeModel.LEFT_OUT), values.get(InstanceVolumeModel.CHANGING),
            values.get(InstanceVolumeModel.APP_DELETES)));

    /**
     * Makes a folder inside a volume a volume of its own, whose files never change, and serves the app from it; the
     * folder stays as the way back until {@link #KEEP_SPLIT} or {@link #UNDO_SPLIT}.
     */
    public static final Operation<Row, SplitChoice, Void> SPLIT = Operation.declare(HohenheimIds.id("split_volume"))
        .happened(OperationSentences.of("split_volume"))
        .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("split"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("split_volume_description"))
        .icon(Icon.of("code-branch")).one(SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .facts(OperationFact.REACHES_OUTSIDE)
        .input(SPLIT_INPUT)
        .command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(OperationSteps.step("split", HohenheimMicrocopy.INSTANCE_VOLUME.of("split_step"))))
        .register();

    /** Consent to files the new volume no longer has going with the old folder. */
    public static final BooleanField DROP_MISSING = BooleanField.builder("drop_missing")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("drop_missing"))
        .help(HohenheimMicrocopy.HELP.of("drop_missing")).build();
    public static final FormSpec KEEP_SPLIT_FORM = FormSpec.builder().add(DROP_MISSING).build();

    public record SplitKept(boolean drop_missing) {}

    private static final OperationInput<SplitKept> KEEP_SPLIT_INPUT = OperationInput.of(KEEP_SPLIT_FORM,
        SplitKept.class, values -> new SplitKept(Boolean.TRUE.equals(values.get(DROP_MISSING))));

    /** The split volume is good: the folder it came from is compared with it and emptied. */
    public static final Operation<Row, SplitKept, Void> KEEP_SPLIT =
            Operation.declare(HohenheimIds.id("keep_split_volume"))
        .happened(OperationSentences.of("keep_split_volume"))
        .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("split_keep"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("keep_split_volume_description"))
        .icon(Icon.of("check")).one(SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .facts(OperationFact.DESTRUCTIVE, OperationFact.REACHES_OUTSIDE)
        .input(KEEP_SPLIT_INPUT)
        .command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(OperationSteps.step("keep",
            HohenheimMicrocopy.INSTANCE_VOLUME.of("split_keep_step"))))
        .register();

    /**
     * The copies from before releases that hold the old folder of a kept split go now, not when their days are over;
     * refused until a backup taken since holds the volume's files.
     */
    public static final Operation<Row, Void, Void> DROP_SPLIT_COPIES =
            Operation.declare(HohenheimIds.id("drop_split_copies"))
        .happened(OperationSentences.of("drop_split_copies"))
        .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("split_copies_drop"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("drop_split_copies_description"))
        .icon(Icon.of("broom")).one(SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .facts(OperationFact.DESTRUCTIVE, OperationFact.REACHES_OUTSIDE)
        .command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(OperationSteps.step("drop",
            HohenheimMicrocopy.INSTANCE_VOLUME.of("split_copies_drop_step"))))
        .register();

    /** Consent to files changed in the new volume going with it. */
    public static final BooleanField DROP_CHANGED = BooleanField.builder("drop_changed")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("drop_changed"))
        .help(HohenheimMicrocopy.HELP.of("drop_changed")).build();
    public static final FormSpec UNDO_SPLIT_FORM = FormSpec.builder().add(DROP_CHANGED).build();

    public record SplitUndone(boolean drop_changed) {}

    private static final OperationInput<SplitUndone> UNDO_SPLIT_INPUT = OperationInput.of(UNDO_SPLIT_FORM,
        SplitUndone.class, values -> new SplitUndone(Boolean.TRUE.equals(values.get(DROP_CHANGED))));

    /** Takes a split back: the app is served from the folder again and the volume goes. */
    public static final Operation<Row, SplitUndone, Void> UNDO_SPLIT =
            Operation.declare(HohenheimIds.id("undo_split_volume"))
        .happened(OperationSentences.of("undo_split_volume"))
        .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("split_undo"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("undo_split_volume_description"))
        .icon(Icon.of("clock-rotate-left")).one(SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .facts(OperationFact.DESTRUCTIVE, OperationFact.REACHES_OUTSIDE)
        .input(UNDO_SPLIT_INPUT).command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(OperationSteps.step("undo",
            HohenheimMicrocopy.INSTANCE_VOLUME.of("split_undo_step"))))
        .register();

    /** Where a put file lands: one relative path below the volume's mount, its parents already there. */
    public static final StringField FILE_PATH = StringField.builder("path")
        .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("file_path")).required().build();
    public static final FormSpec PUT_FORM = FormSpec.builder().add(FILE_PATH).build();

    public record Placement(@Nullable String path) {}

    private static final OperationInput<Placement> PUT_INPUT = OperationInput.of(PUT_FORM, Placement.class,
        values -> new Placement(values.get(FILE_PATH)));

    /**
     * One file put into a declared volume, written over the file there; the file's bytes travel as the call's
     * upload attachment, never as an input entry.
     */
    public static final Operation<Row, Placement, Void> PUT_FILE = Operation.declare(HohenheimIds.id("put_volume_file"))
        .happened(OperationSentences.of("put_volume_file"))
        .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("put_file"))
        .icon(Icon.of("upload")).one(SUBJECT)
        .notForAssistants("the file it puts travels as the API call's raw body, which no tool input carries")
        .gate(HohenheimSources.OPERATOR)
        .facts(OperationFact.REACHES_OUTSIDE)
        .input(PUT_INPUT).command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION)).register();

    private VolumeOperations() {}

    /**
     * THE size limit an operator enters in {@link #QUOTA_MB}, as the bytes a volume (or a template's volume) stores.
     *
     * @return null for no limit
     * @throws Violations naming {@link #QUOTA_MB} for a limit that is not positive
     */
    public static @Nullable Long quotaBytes(@Nullable Integer megabytes) {
        if (megabytes == null) {
            return null;
        }
        if (megabytes <= 0) {
            throw Violations.ofField(QUOTA_MB.getInputName(), megabytes,
                HohenheimMicrocopy.VIOLATIONS.of("volume_quota_invalid"));
        }
        return ByteUnit.MEGABYTE.bytes(megabytes);
    }

    /** @return the stored size limit as the {@link #QUOTA_MB} value its form shows, null for no limit */
    public static @Nullable Integer quotaMegabytes(@Nullable Long bytes) {
        return bytes == null ? null : (int) (bytes / ByteUnit.MEGABYTE.factor());
    }
}
