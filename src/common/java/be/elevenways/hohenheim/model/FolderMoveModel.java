package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * A folder's move between storage areas while it runs: written before its app stops, removed once the move ended
 * either way, so a controller that died in between finds it and undoes or finishes the move (FolderAreaMoves).
 *
 * AIDEV-NOTE: the journal of a move, never its history: the app's history says what the move did or that it did not
 * happen. One row per folder at most (unique volume_id).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class FolderMoveModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("folder_move");
    /** The folder move model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<FolderMoveModel> REF = ModelRef.of(FolderMoveModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app whose folder moves. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id").nullable(false).build());

    /** The folder's row. */
    public static final IntegerField VOLUME_ID = SCHEMA.addField(
        IntegerField.builder().name("volume_id").nullable(false).build());

    /** The area it left, and where it lay there. */
    public static final IntegerField FROM_AREA_ID = SCHEMA.addField(
        IntegerField.builder().name("from_area_id").build());
    public static final StringField FROM_PATH = SCHEMA.addField(StringField.builder().name("from_path").build());

    /** The area it goes to, and the folder the move makes there. */
    public static final IntegerField TO_AREA_ID = SCHEMA.addField(IntegerField.builder().name("to_area_id").build());
    public static final StringField TO_PATH = SCHEMA.addField(StringField.builder().name("to_path").build());

    /** The status the app is handed back in, and whether it is started again: how it ran before the move. */
    public static final StringField SETTLED_STATUS = SCHEMA.addField(
        StringField.builder().name("settled_status").build());
    public static final BooleanField RESTART = SCHEMA.addField(BooleanField.builder("restart").defaultValue(false)
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** The move is recorded on its app; these rows are its bookkeeping. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("folder move", "folder moves", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("mapverplaatsing", "mapverplaatsingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public IntegerField getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "FolderMove"; }
    @Override public String getTableName() { return "folder_moves"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // A journal read after a restart decides what is undone: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
