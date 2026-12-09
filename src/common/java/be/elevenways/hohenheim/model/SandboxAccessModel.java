package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * An app's use of sandboxes: the record its sandbox key belongs to, one per app with a sandbox budget.
 *
 * AIDEV-NOTE: it exists because a key's owner is a principal and a principal names its record by a UUID, which an
 * app's own row does not have. Hohenheim alone writes it (SandboxKeys): made when an app first has a budget, removed
 * with its keys when the budget is gone, so no person edits it and it holds no setting.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SandboxAccessModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("sandbox_access");
    /** The sandbox access model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SandboxAccessModel> REF = ModelRef.of(SandboxAccessModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final UuidField ID = SCHEMA.addField(UuidField.builder("id").build());

    /** The app whose key it is; one row per app. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(IntegerField.builder().name("instance_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    static {
        SCHEMA.setDisplayFields(INSTANCE_ID);
    }

    /** SandboxKeys' own bookkeeping, never edited by a person: never recorded, and never a change of the app. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app sandbox access", "app sandbox accesses", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("sandboxtoegang van een app", "sandboxtoegangen van apps",
            Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public UuidField getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "SandboxAccess"; }
    @Override public String getTableName() { return "sandbox_accesses"; }
    @Override public Schema getSchema() { return SCHEMA; }
}
