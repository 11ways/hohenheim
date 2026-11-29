package be.elevenways.hohenheim.model;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.VariableTypeRegistry;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.validation.validator.Regex;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * One TYPED variable of an instance template: key (the env name), type (registry-driven,
 * per-type settings via schemaFrom), required flag and default. The type builds a REAL
 * zenit field at create-from-template time, so a submitted value is refused by typed
 * coercion/validation, never a rule-string.
 */
public class InstanceTemplateVariableModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance_template_variable");
    /** The instance template variable model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceTemplateVariableModel> REF =
        ModelRef.of(InstanceTemplateVariableModel.class, MODEL_ID);

    static {
        AssistantNoun.declare(MODEL_ID, InstanceTemplateVariableModel.class, "template_variable");
    }

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField TEMPLATE_ID = SCHEMA.addField(
        IntegerField.builder().name("template_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("template")).build());

    /** The owning template, declared so its delete takes the variables along (InstanceCatalogGuards). */
    public static final BelongsTo<InstanceTemplateModel> TEMPLATE = SCHEMA.addRelation(
        BelongsTo.to(InstanceTemplateModel.class)
            .name("template")
            .localKey(TEMPLATE_ID)
            .remoteKey(InstanceTemplateModel.ID)
            .build());

    // The environment-variable name AND the substitution token ({{KEY}}) in command and
    // config-file content. Uppercase env spelling enforced by a typed validator.
    public static final StringField KEY = SCHEMA.addField(StringField.builder().name("key")
        .required()
        .validator(Regex.of("^[A-Z][A-Z0-9_]*$", HohenheimMicrocopy.VIOLATIONS.of("variable_key_format")))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_key"))
        .help(HohenheimMicrocopy.HELP.of("variable_key"))
        .build());

    // Catalog data that travels in exports: plain strings, never localized content.
    public static final StringField LABEL = SCHEMA.addField(StringField.builder().name("label")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_label"))
        .help(HohenheimMicrocopy.HELP.of("variable_label"))
        .build());

    public static final StringField DESCRIPTION = SCHEMA.addField(StringField.builder().name("description")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("description"))
        .help(HohenheimMicrocopy.HELP.of("template_variable_description"))
        .build());

    public static final EnumField TYPE = SCHEMA.addField(
        RegistryMemberField.builder("type")
            .registry(VariableTypeRegistry.REGISTRY)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_type"))
            .help(HohenheimMicrocopy.HELP.of("variable_type"))
            .build());

    /** Per-type constraint settings (min/max, options, pattern, generate...). */
    public static final SchemaField SETTINGS = SCHEMA.addField(
        SchemaField.builder("settings")
            .schemaFrom("type")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("settings"))
            .build());

    public static final BooleanField REQUIRED = SCHEMA.addField(BooleanField.builder("required")
        .defaultValue(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_required"))
        .help(HohenheimMicrocopy.HELP.of("template_variable_required"))
        .build());

    /** Default value (string form; coerced through the type's field like any submission). */
    public static final StringField DEFAULT_VALUE = SCHEMA.addField(
        StringField.builder().name("default_value")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_default"))
            .help(HohenheimMicrocopy.HELP.of("variable_default"))
            .build());

    /**
     * Where the question stands among its template's: the Startup tab and the wizard ask them in this order. A
     * question without one (written by a caller that names no place) follows the placed ones, by its key.
     */
    public static final IntegerField POSITION = SCHEMA.addField(IntegerField.builder().name("position")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_position"))
        .help(HohenheimMicrocopy.HELP.of("variable_position"))
        .build());

    /** {@link #ROLE}'s one member: the answer is the new server's memory, in MB. */
    public static final String ROLE_MEMORY = "memory";

    /**
     * What the question's answer means beyond its own variable, null for nothing more. {@link #ROLE_MEMORY}: the
     * answer is the server's memory, which prices it on its host and owner, the owner's one-server ceiling judges at
     * the question, and the project's memory line stands beside. A stored role this build does not declare means
     * nothing (fails closed to the template's own memory).
     */
    public static final EnumField ROLE = SCHEMA.addField(EnumField.builder("role")
        .value(ROLE_MEMORY, HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_role_memory"))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_role"))
        .help(HohenheimMicrocopy.HELP.of("variable_role"))
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    static {
        SCHEMA.setDisplayFields(KEY);
    }

    /**
     * All variables of one template in the order they are asked: by their position, an unplaced one after the placed
     * ones, then by key.
     *
     * AIDEV-NOTE: ordered here, not in SQL: the engines sort a null position differently, and a template asks a
     * handful of questions.
     */
    public List<Row> findByTemplateId(int templateId) {
        List<Row> questions = new ArrayList<>(find().where(TEMPLATE_ID.eq(templateId))
            .orderBy(KEY, SortOrder.ASC).all());
        questions.sort(Comparator.comparing((Row question) -> question.get(POSITION),
            Comparator.nullsLast(Comparator.<Integer>naturalOrder())));
        return questions;
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("template variable", "template variables", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("sjabloonvariabele", "sjabloonvariabelen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "InstanceTemplateVariable"; }

    @Override
    public String getTableName() { return "instance_template_variables"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** A template variable's change is filed on its template. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(InstanceTemplateModel.class, row -> row.get(TEMPLATE_ID)));
}
