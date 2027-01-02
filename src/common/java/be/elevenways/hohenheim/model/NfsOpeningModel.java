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
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * One opening of a shared folder by NFS: the computers, by address, its server lets reach the folder that way, and
 * whether they may write it.
 *
 * AIDEV-NOTE: NFS asks nobody to sign in, so an opening names addresses and never a person: whoever works at one of
 * them has what it gives. Without a row a folder is opened by NFS to nobody. An opening is made and closed, never
 * changed (NfsOpenings); what is in force of it is ServedState's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class NfsOpeningModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("nfs_opening");
    /** The NFS opening model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<NfsOpeningModel> REF = ModelRef.of(NfsOpeningModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code an opening is named by in an assistant's tools: "NF3". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "NF"));

    public static final UuidField ID = SCHEMA.addField(UuidField.builder("id").build());

    public static final IntegerField FOLDER_ID = SCHEMA.addField(IntegerField.builder().name("folder_id").required()
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_folder")).build());

    /** The computers let in, as PortFrom spells them: {@code local} and addresses or blocks, comma-separated. */
    public static final StringField OPEN_TO = SCHEMA.addField(StringField.builder().name("open_to").required()
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_to"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_to_help")).build());

    /** Whether those computers may add, change and delete files too; false lets them read alone. */
    public static final BooleanField WRITES = SCHEMA.addField(BooleanField.builder("writes").defaultValue(false)
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_writes"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_writes_help")).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    public static final BelongsTo<SharedFolderModel> FOLDER = SCHEMA.addRelation(BelongsTo.to(SharedFolderModel.class)
        .name("folder").localKey(FOLDER_ID).remoteKey(SharedFolderModel.ID).build());

    /** An opening made or closed is filed on its folder. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(SharedFolderModel.class, row -> row.get(FOLDER_ID)));

    static {
        AssistantNoun.declare(MODEL_ID, NfsOpeningModel.class, "nfs_opening");
        SCHEMA.setDisplayFields(OPEN_TO);
    }

    /** @return the openings of these folders, oldest first */
    public @NonNull List<Row> findOf(@NonNull Collection<Integer> folderIds) {
        return folderIds.isEmpty() ? List.of() : find().noCache().where(FOLDER_ID.in(List.copyOf(folderIds)))
            .orderBy(CREATED_AT, SortOrder.ASC).orderBy(ID, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("NFS opening", "NFS openings", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("NFS-opening", "NFS-openingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public UuidField getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "NfsOpening"; }
    @Override public String getTableName() { return "nfs_openings"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // What a server lets in is computed from it: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
