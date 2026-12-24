package be.elevenways.hohenheim.model;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/** Durable upload receipt; successful rows also own immutable artifact source history. */
public class ArtifactOperationModel extends Model {
    public static final Identifier MODEL_ID = HohenheimIds.id("artifact_operation");
    public static final Schema SCHEMA = new Schema();
    /** The statuses an upload receipt stores in {@link #STATUS}. */
    public static final OperationLifecycle LIFECYCLE = OperationLifecycle.of(OperationStatus.PENDING,
        OperationStatus.RUNNING, OperationStatus.SUCCEEDED, OperationStatus.FAILED, OperationStatus.INTERRUPTED);
    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final IntegerField APPLICATION_ID = SCHEMA.addField(IntegerField.builder()
            .name("application_id").build());
    public static final IntegerField SITE_ID = SCHEMA.addField(IntegerField.builder().name("site_id").build());
    public static final StringField STATUS = SCHEMA.addField(StringField.builder().name("status").build());
    public static final StringField ARTIFACT_SHA256 = SCHEMA.addField(StringField.builder()
            .name("artifact_sha256").build());
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(IntegerField.builder().name("instance_id").build());
    public static final StringField IMAGE_ID = SCHEMA.addField(StringField.builder().name("image_id").build());
    /** Safe machine error code only: exception messages can contain paths or credentials. */
    public static final StringField ERROR = SCHEMA.addField(StringField.builder().name("error").build());
    /**
     * The release operation that says in words why this upload does not serve: the one it made, or the refusal recorded
     * for it; null while it runs, once it serves, and for a failure Hohenheim has no words for.
     *
     * AIDEV-NOTE: written, never told from the two rows' times: several uploads of an app queue for its claim, so a
     * failure without words would read the refusal of the upload before it.
     */
    public static final IntegerField RELEASE_OPERATION_ID = SCHEMA.addField(
        IntegerField.builder().name("release_operation_id").build());
    public static final DateTimeField FINISHED_AT = SCHEMA.addField(DateTimeField.builder()
            .name("finished_at").build());
    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("artifact operation", "artifact operations", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("artefactbewerking", "artefactbewerkingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "ArtifactOperation"; }
    @Override public String getTableName() { return "artifact_operations"; }
    @Override public Schema getSchema() { return SCHEMA; }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());
}
