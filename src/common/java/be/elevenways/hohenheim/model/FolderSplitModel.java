package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * A folder inside an app's volume becoming a volume of its own, from its start until a person says it is good or takes
 * it back (FolderSplits): the folder it came from stays where it is as the way back.
 *
 * AIDEV-NOTE: the state of a split, never its history: the app's history says what was done. The new volume is named,
 * not referenced, as this row is written before anything is made.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class FolderSplitModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("folder_split");
    /** The folder split model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<FolderSplitModel> REF = ModelRef.of(FolderSplitModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app whose folder it is. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id").nullable(false).build());

    /** The new volume's name, and the name of the volume the folder lies in. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name").nullable(false).build());
    public static final StringField FROM_NAME = SCHEMA.addField(
        StringField.builder().name("from_name").nullable(false).build());

    /** Where the folder lies in that volume. */
    public static final StringField BELOW = SCHEMA.addField(StringField.builder().name("below").nullable(false).build());

    /** The mount point of the storage area the new volume lies on, null for the one the folder lies on. */
    public static final StringField AREA_ROOT = SCHEMA.addField(StringField.builder().name("area_root").build());

    /** Whether the new volume may hold files the folder lacks, as a release was started on it: nothing goes from it. */
    public static final BooleanField USED = SCHEMA.addField(BooleanField.builder("used").defaultValue(false).build());

    /** Since when the release that serves writes the new volume, null while it writes the folder. */
    public static final DateTimeField SERVES_SINCE = SCHEMA.addField(
        DateTimeField.builder().name("serves_since").build());

    /** What was compared when the new volume took over. */
    public static final IntegerField FILES = SCHEMA.addField(IntegerField.builder().name("files").build());
    public static final LongField BYTES = SCHEMA.addField(LongField.builder().name("bytes").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** The split is recorded on its app; these rows are its bookkeeping. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("folder split", "folder splits", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("mapafsplitsing", "mapafsplitsingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public IntegerField getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "FolderSplit"; }
    @Override public String getTableName() { return "folder_splits"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // A release decides by it which folder holds the files: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
