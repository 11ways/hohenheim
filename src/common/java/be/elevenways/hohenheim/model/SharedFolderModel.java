package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * One folder of a server that several of its apps use and that people open from their own computers: its name, the
 * storage area it lives on, its size limit and the one group number its writers share; the apps using it are
 * {@link SharedFolderUseModel} rows.
 *
 * AIDEV-NOTE: it is no storage area (an area is where folders live, this is a folder) and no instance volume: every
 * {@code instance_volumes} row is snapshotted, backed up, filled from an image, moved and deleted WITH its app, and a
 * film library must get none of that through a forgotten condition (DESIGN-shared-folders section 3). Its place is
 * derived, {@code <area root>/shared/<name>}, never an all-digits first segment, so it never reads as an app's folder.
 *
 * AIDEV-NOTE: the server, the area and the group are chosen once, when it is made, and never change: every mount of
 * every app using it and every file's group hang on them (SharedFolders).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class SharedFolderModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("shared_folder");
    /** The shared folder model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SharedFolderModel> REF = ModelRef.of(SharedFolderModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code a shared folder is named by in an assistant's tools: "SF1". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "SF"));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The server it lives on; the apps using it are apps of that server. */
    public static final IntegerField SERVER_ID = SCHEMA.addField(IntegerField.builder().name("server_id").required()
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_server")).build());

    /** What its maker typed: one plain path segment, unique per server and never translated. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name").required()
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_name"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_name_help")).build());

    /** The storage area it lives on ({@code storage_areas}); null for the server's first area. */
    public static final IntegerField AREA_ID = SCHEMA.addField(IntegerField.builder().name("area_id").nullable(true)
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_area")).visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /** Its size limit where its area enforces one; null for none, so it may fill its area. */
    public static final LongField QUOTA_BYTES = SCHEMA.addField(LongField.builder().name("quota_bytes")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_quota"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_quota_help")).byteSize(ByteUnit.BYTE)
        .absent(HohenheimMicrocopy.SHARED_FOLDER.of("sf_quota_none")).build());

    /** The group every directory of it carries, which its writers run in; allocated when it is made. */
    public static final IntegerField GROUP_ID = SCHEMA.addField(IntegerField.builder().name("group_id")
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_group")).visibleIn(EditView.DETAIL).build());

    /**
     * Why the folder's machine refused to enter it in its ledger of group numbers with its own number, the helper's
     * own words; null while the ledger holds it (SharedFolders.settleLedgers).
     */
    public static final TextField LEDGER_REFUSAL = SCHEMA.addField(TextField.builder().name("ledger_refusal")
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_ledger_refusal")).visibleIn(EditView.DETAIL).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());

    static {
        AssistantNoun.declare(MODEL_ID, SharedFolderModel.class, "shared_folder");
        SCHEMA.setDisplayFields(NAME);
        // The row and the folder's making on its server commit together: a folder that could not be made, or given
        // its group, leaves no row, and the number claimed for it is given back (SharedFolders).
        SCHEMA.saveAtomically();
    }

    /** @return the shared folders of one server, by name */
    public @NonNull List<Row> findOnServer(int serverId) {
        return find().noCache().where(SERVER_ID.eq(serverId)).orderBy(NAME, SortOrder.ASC).all();
    }

    /** @return the folder named so on that server, null for none */
    public @Nullable Row findNamed(int serverId, @NonNull String name) {
        return find().noCache().where(SERVER_ID.eq(serverId)).and(NAME.eq(name)).first();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("shared folder", "shared folders", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("gedeelde map", "gedeelde mappen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "SharedFolder"; }
    @Override public String getTableName() { return "shared_folders"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // What a deploy mounts from: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
