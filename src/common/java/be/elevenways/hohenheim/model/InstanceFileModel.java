package be.elevenways.hohenheim.model;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * A managed config file of one INSTANCE, staged into its container before every start
 * via the archive API (the StackFileModel mechanism generalized). Rows are seeded from
 * the instance's template at create-from-template and stay per-instance editable;
 * {@code {{KEY}}} placeholders resolve against the instance's variables at deploy-time
 * upload, so secrets exist inside the container only, never re-persisted plaintext.
 * This is THE instance config-file mechanism other features write through: the game-domains
 * materializer writes a proxy's servers and forced hosts into the operator's proxy file.
 */
public class InstanceFileModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance_file");
    /** The instance file model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceFileModel> REF = ModelRef.of(InstanceFileModel.class, MODEL_ID);

    static {
        // The kind an assistant sets by config_file_set: a file Hohenheim writes, never one in a volume (app_file_*).
        AssistantNoun.declare(MODEL_ID, InstanceFileModel.class, "config_file");
    }

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the file belongs to, which an assistant names by its code ({@code list kind=config_file of=AP12}). */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance"))
            .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
            .build());
    public static final StringField CONTAINER_PATH = SCHEMA.addField(StringField.builder().name("container_path")
        .inputName("path")
        .required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_path"))
        .help(HohenheimMicrocopy.HELP.of("file_container_path"))
        .build());

    public static final TextField CONTENT = SCHEMA.addField(TextField.builder().name("content")
        .encrypted()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("file_content"))
        .help(HohenheimMicrocopy.HELP.of("template_file_content"))
        .build());

    public static final StringField MODE = SCHEMA.addField(StringField.builder().name("mode")
        .defaultValue("0644")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("file_mode"))
        .help(HohenheimMicrocopy.HELP.of("file_mode"))
        .build());

    /**
     * Attribution for files a system authored: DERIVED in the write pipeline by GeneratedInstanceFiles, refused when
     * a caller supplies it -- the same four-column discipline as DnsRecordModel's generated rows. Only rows an earlier
     * version generated carry it, until their boot adoption.
     */
    public static final StringField GENERATED_BY = SCHEMA.addField(
        StringField.builder().name("generated_by").filterable(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("generated_by"))
            .build());

    /** Model id of the record that authorized this row. */
    public static final StringField GENERATED_FOR_MODEL = SCHEMA.addField(
        StringField.builder().name("generated_for_model").filterable(false).build());

    /** Primary key of the declaring record inside {@link #GENERATED_FOR_MODEL}. */
    public static final IntegerField GENERATED_FOR_ID = SCHEMA.addField(
        IntegerField.builder().name("generated_for_id").build());

    public static final DateTimeField GENERATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("generated_at").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    static {
        SCHEMA.setDisplayFields(CONTAINER_PATH);
    }

    /** All files of one instance, stable path order. */
    public List<Row> findByInstanceId(int instanceId) {
        return find().where(INSTANCE_ID.eq(instanceId)).orderBy(CONTAINER_PATH, SortOrder.ASC).all();
    }

    /** @return the instance's file at the container path, null for none */
    public @Nullable Row findAt(int instanceId, @NonNull String containerPath) {
        return find().where(INSTANCE_ID.eq(instanceId)).and(CONTAINER_PATH.eq(containerPath)).first();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app file", "app files", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("app-bestand", "app-bestanden", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "InstanceFile"; }

    @Override
    public String getTableName() { return "instance_files"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** A file's change is filed on its instance. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(InstanceModel.class, row -> row.get(INSTANCE_ID)));
}
