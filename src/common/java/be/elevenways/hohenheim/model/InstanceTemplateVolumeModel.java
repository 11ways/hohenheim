package be.elevenways.hohenheim.model;

import be.elevenways.protoblast.common.i18n.wording.ByteUnit;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * A template's DEFAULT volume declarations, copied onto the instance at create time --
 * the {@code instance_template_variables} to {@code instance_variables} precedent.
 *
 * AIDEV-NOTE: a copy, never a live reference. A template edit must not silently re-mount
 * or re-quota a running workspace, which is the same reason template VARIABLES are copied
 * rather than joined ({@code InstanceTemplates.createFromTemplate}).
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public class InstanceTemplateVolumeModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance_template_volume");
    /** The instance template volume model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceTemplateVolumeModel> REF =
        ModelRef.of(InstanceTemplateVolumeModel.class, MODEL_ID);

    static {
        AssistantNoun.declare(MODEL_ID, InstanceTemplateVolumeModel.class, "template_volume");
    }

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField TEMPLATE_ID = SCHEMA.addField(
        IntegerField.builder().name("template_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("template")).build());

    /** The owning template, declared so its delete takes the volumes along (InstanceCatalogGuards). */
    public static final BelongsTo<InstanceTemplateModel> TEMPLATE = SCHEMA.addRelation(
        BelongsTo.to(InstanceTemplateModel.class)
            .name("template")
            .localKey(TEMPLATE_ID)
            .remoteKey(InstanceTemplateModel.ID)
            .build());

    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_name"))
        .help(HohenheimMicrocopy.HELP.of("volume_name"))
        .build());

    public static final StringField CONTAINER_PATH = SCHEMA.addField(
        StringField.builder().name("container_path")
            .required()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_path"))
            .help(HohenheimMicrocopy.HELP.of("container_path"))
            .build());

    public static final LongField QUOTA_BYTES = SCHEMA.addField(
        LongField.builder().name("quota_bytes")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("quota_bytes"))
            .help(HohenheimMicrocopy.HELP.of("quota_bytes"))
            .byteSize(ByteUnit.BYTE)
            .build());

    public static final BooleanField EXCLUSIVE = SCHEMA.addField(
        BooleanField.builder("exclusive").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("exclusive_volume"))
            .help(HohenheimMicrocopy.HELP.of("exclusive_volume"))
            .build());

    /** Whether each app's folder of it is overwritten in place ({@link InstanceVolumeModel#inPlaceField}). */
    public static final BooleanField IN_PLACE = SCHEMA.addField(InstanceVolumeModel.inPlaceField());

    /** Whether Hohenheim alone writes each app's folder of it ({@link InstanceVolumeModel#MANAGED}). */
    public static final BooleanField MANAGED = SCHEMA.addField(InstanceVolumeModel.managedField());

    /** Whether the files of each app's folder never change once written. */
    public static final BooleanField WRITE_ONCE = SCHEMA.addField(InstanceVolumeModel.writeOnceField());

    /** The folders inside each app's folder of it that its backups leave empty. */
    public static final ListField<String> LEFT_OUT = SCHEMA.addField(InstanceVolumeModel.leftOutField());

    /** The folders inside each app's folder of it whose files do change. */
    public static final ListField<String> CHANGING = SCHEMA.addField(InstanceVolumeModel.changingField());

    /** Whether the app of each folder of it deletes files of its own there. */
    public static final BooleanField APP_DELETES = SCHEMA.addField(InstanceVolumeModel.appDeletesField());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("updated_at").build());

    /** @return this template's declared volumes, name-ordered */
    public List<Row> findByTemplateId(int templateId) {
        return find().where(TEMPLATE_ID.eq(templateId)).orderBy(NAME, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("template volume", "template volumes", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("sjabloonvolume", "sjabloonvolumes", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "InstanceTemplateVolume"; }

    @Override
    public String getTableName() { return "instance_template_volumes"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** A template volume's change is filed on its template. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(InstanceTemplateModel.class, row -> row.get(TEMPLATE_ID)));
}
