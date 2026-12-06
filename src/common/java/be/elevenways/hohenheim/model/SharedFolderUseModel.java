package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * One app's use of a shared folder: where inside the app it is, and whether the app may write there.
 *
 * AIDEV-NOTE: the rows are the authority both container drivers ask (InstanceVolumes.requireMountableBy): a shared
 * folder's path is mountable only by an app holding a row, read only unless the row says it writes, and that is the
 * MOUNT, never a file permission, so the kernel refuses the write whatever user the app runs as. A changed row takes
 * effect when the app's workload is next made (its restart); a row taken away from a running app stays, marked
 * {@link #TAKEN_AWAY_AT} and mounting nothing, until then, so its pages can say the app still holds it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class SharedFolderUseModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("shared_folder_use");
    /** The shared folder use model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SharedFolderUseModel> REF = ModelRef.of(SharedFolderUseModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code an app's use of a shared folder is named by in an assistant's tools: "FU3". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "FU"));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField FOLDER_ID = SCHEMA.addField(IntegerField.builder().name("folder_id").required()
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_folder")).build());

    public static final IntegerField INSTANCE_ID = SCHEMA.addField(IntegerField.builder().name("instance_id")
        .required().label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance")).build());

    /** Where the folder is inside the app: an absolute path, never translated. */
    public static final StringField CONTAINER_PATH = SCHEMA.addField(StringField.builder().name("container_path")
        .required().label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_inside"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_inside_help")).build());

    /** Whether the app may add, change and delete files there; false mounts it read only. */
    public static final BooleanField WRITES = SCHEMA.addField(BooleanField.builder("writes").defaultValue(false)
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_writes"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_writes_help")).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** When the folder was taken away from the running app; null while the app uses it. Mounts nothing when set. */
    public static final DateTimeField TAKEN_AWAY_AT = SCHEMA.addField(DateTimeField.builder().name("taken_away_at")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_taken_away_at"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_taken_away_at_help")).build());

    public static final BelongsTo<SharedFolderModel> FOLDER = SCHEMA.addRelation(BelongsTo.to(SharedFolderModel.class)
        .name("folder").localKey(FOLDER_ID).remoteKey(SharedFolderModel.ID).build());

    public static final BelongsTo<InstanceModel> INSTANCE = SCHEMA.addRelation(
        BelongsTo.to(InstanceModel.class).name("instance").localKey(INSTANCE_ID).remoteKey(InstanceModel.ID).build());

    /** A use's change is filed on its app. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(InstanceModel.class, row -> row.get(INSTANCE_ID)));

    static {
        AssistantNoun.declare(MODEL_ID, SharedFolderUseModel.class, "shared_folder_app");
        SCHEMA.setDisplayFields(CONTAINER_PATH);
    }

    /** @return one folder's uses, oldest first */
    public @NonNull List<Row> findOf(int folderId) {
        return find().noCache().where(FOLDER_ID.eq(folderId)).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return one app's uses, oldest first */
    public @NonNull List<Row> findOfApp(int instanceId) {
        return find().noCache().where(INSTANCE_ID.eq(instanceId)).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return the app's use of that folder, taken away or not, null for none */
    public @Nullable Row findPair(int folderId, int instanceId) {
        return find().noCache().where(FOLDER_ID.eq(folderId)).and(INSTANCE_ID.eq(instanceId)).first();
    }

    /** @return the uses of these apps, oldest first, taken away or not */
    public @NonNull List<Row> findOfApps(@NonNull List<Integer> instanceIds) {
        return instanceIds.isEmpty() ? List.of()
            : find().noCache().where(INSTANCE_ID.in(instanceIds)).orderBy(ID, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app using a shared folder", "apps using a shared folder",
            Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("app die een gedeelde map gebruikt", "apps die een gedeelde map gebruiken",
            Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "SharedFolderUse"; }
    @Override public String getTableName() { return "shared_folder_uses"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // What a deploy mounts from: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
