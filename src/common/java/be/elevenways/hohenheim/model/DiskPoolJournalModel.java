package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * The journal of an operation on a disk pool while it runs: written with the whole plan and what was on each drive
 * before the first command, and with the step it reached and what that step is about to change BEFORE the step acts,
 * so a restart or a power cut at any point is picked up by reading it and the machine (DiskPools.settle).
 *
 * AIDEV-NOTE: the journal of an operation, never its history (FolderMoveModel is the same idea): one row per pool at
 * most (unique pool_id), removed once the operation ended either way. Every step it names is re-entrant: it asks the
 * machine whether it is done already before it acts.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class DiskPoolJournalModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("disk_pool_journal");
    /** The disk pool journal model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<DiskPoolJournalModel> REF = ModelRef.of(DiskPoolJournalModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField POOL_ID = SCHEMA.addField(IntegerField.builder().name("pool_id").build());

    /** Which operation runs ({@code DiskPools.Operation}'s token). */
    public static final StringField OPERATION = SCHEMA.addField(StringField.builder().name("operation").build());

    /** Whether it goes forward or takes back what it did ({@code DiskPoolSteps.Phase}'s token). */
    public static final StringField PHASE = SCHEMA.addField(StringField.builder().name("phase").build());

    /** The step it reached ({@code DiskPoolSteps.Step}'s token), written before that step acts. */
    public static final StringField STEP = SCHEMA.addField(StringField.builder().name("step").build());

    /** What that step is about to change, in the helper's names: drives by serial, arrays, volumes. */
    public static final TextField ABOUT = SCHEMA.addField(TextField.builder().name("about").nullable(true).build());

    /** The whole plan as JSON: the drives by serial and size, the drives confirmed, the part and journal sizes. */
    public static final TextField PLAN = SCHEMA.addField(TextField.builder().name("plan").build());

    /** What each drive held before the first command, as {@code pool-read} printed it. */
    public static final TextField BEFORE = SCHEMA.addField(TextField.builder().name("before").nullable(true).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** The operation is recorded on its server; these rows are its bookkeeping. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    /** @return the open journal of a pool, null for none */
    public @Nullable Row findByPoolId(int poolId) {
        return find().noCache().where(POOL_ID.eq(poolId)).first();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("pool journal", "pool journals", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("pooljournaal", "pooljournalen", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "DiskPoolJournal"; }
    @Override public String getTableName() { return "disk_pool_journals"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // A journal read after a restart decides what is finished or undone: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
