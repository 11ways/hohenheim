package be.elevenways.hohenheim.instance;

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
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.validation.Violations;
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
     * The volume's owner is its fixed parent (VolumeParts): named on every view, written from the create's parent,
     * never posted.
     */
    public static final FormSpec FORM = FormSpec.builder()
        .add(RelationPick.of(InstanceVolumeModel.INSTANCE_ID, InstanceModel.MODEL_ID).build())
        .add(InstanceVolumeModel.NAME).add(InstanceVolumeModel.CONTAINER_PATH)
        .add(QUOTA_MB).add(InstanceVolumeModel.EXCLUSIVE).add(InstanceVolumeModel.IN_PLACE).build();

    /** @param in_place whether its files are overwritten in place; fixed once the volume is declared */
    public record Declaration(@Nullable Integer instance_id, @Nullable String name,
                              @Nullable String container_path, @Nullable Integer size_limit_mb,
                              @Nullable Boolean exclusive, @Nullable Boolean in_place) {}

    private static final OperationInput<Declaration> INPUT = OperationInput.of(FORM, Declaration.class,
        values -> new Declaration(values.get(InstanceVolumeModel.INSTANCE_ID), values.get(InstanceVolumeModel.NAME),
            values.get(InstanceVolumeModel.CONTAINER_PATH), values.get(QUOTA_MB),
            values.get(InstanceVolumeModel.EXCLUSIVE), values.get(InstanceVolumeModel.IN_PLACE)));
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
