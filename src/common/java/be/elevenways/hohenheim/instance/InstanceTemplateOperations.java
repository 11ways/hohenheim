package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.Nested;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The template catalog's operations: creating an instance from one template (the wizard every panel places on its
 * from-template page), and the operator's approval and its withdrawal.
 *
 * AIDEV-NOTE: the subject IS the template, loaded through the template catalog's scope, so a template
 * the caller may not select is concealed before any input is read; no template id travels as input. The variables
 * entry is declared empty and resolved per admitted template on the server (O04): its schema, and the secret defaults
 * that fill a blank secret before validation, never reach a rendered form.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceTemplateOperations {
    private static final OperationCommand COMMAND = OperationCommand.perSubject();

    /** The subject: one template of the catalog. */
    public static final SubjectType<Row> TEMPLATE = SubjectType.record(InstanceTemplateModel.REF);

    public static final StringField NAME = StringField.builder("name").required()
        .label(HohenheimMicrocopy.INSTANCE_FROM_TEMPLATE.of("instance_name"))
        .help(HohenheimMicrocopy.HELP.of("instance_name")).build();

    /** The host; an operator's choice, fixed to null for everyone else (InstancePlacement decides). */
    public static final IntegerField HOST_ID = IntegerField.builder("hostId")
        .label(HohenheimMicrocopy.INSTANCE_FROM_TEMPLATE.of("host"))
        .help(HohenheimMicrocopy.INSTANCE_FROM_TEMPLATE.of("host_help")).build();

    public static final IntegerField PROJECT_ID = IntegerField.builder("projectId")
        .label(HohenheimMicrocopy.INSTANCE_FROM_TEMPLATE.of("project"))
        .help(HohenheimMicrocopy.HELP.of("template_project")).build();

    /** No picker offers an environment here: every placement fixes it to null. */
    public static final IntegerField ENVIRONMENT_ID = IntegerField.builder("environmentId").build();

    /**
     * The new app's reserved memory, over its template's; what its host books for it. Absent, it books its maximum, as
     * the app's own setting reads.
     */
    public static final IntegerField MEMORY_RESERVED = InstanceKindFields.memoryReserved();

    /** The new app's maximum memory, over its template's; refused where the template asks it as a question. */
    public static final IntegerField MEMORY_LIMIT = InstanceKindFields.memoryLimit();

    /** The template's own typed variables, resolved per admitted template on the server. */
    public static final String VARIABLES = "variables";

    /**
     * AIDEV-NOTE: the host and the project are declared as picks of a record, so a surface taking short names (an
     * assistant's tool) names them by code (SR1, PR3) and the pipeline reads the code as the record's id before
     * anything else does. Every admitted template replaces both with its own choices
     * ({@code InstanceTemplateHandlers.inputScope}), which the panel draws and judges as it always did, so the
     * declared picks speak only where a code is resolved and a tool's argument is shaped: in the words every creating
     * tool says its host and project in (the app kinds' create). The environment has no code yet, so no tool takes it.
     */
    private static final FormSpec INPUT = FormSpec.builder()
        .add(NAME)
        .add(RelationPick.of(IntegerField.builder(HOST_ID.getName())
            .help(HohenheimMicrocopy.HELP.of("app_create_host")).build(), HostModel.MODEL_ID).build())
        .add(RelationPick.of(IntegerField.builder(PROJECT_ID.getName())
            .help(HohenheimMicrocopy.HELP.of("app_create_project")).build(), ProjectModel.MODEL_ID).build())
        .add(ENVIRONMENT_ID)
        .add(MEMORY_RESERVED)
        .add(MEMORY_LIMIT)
        .add(Nested.of(VARIABLES).subSpec(FormSpec.builder().build()).answeredAsPairs()
            .help(HohenheimMicrocopy.HELP.of("template_variables_answers")).build())
        .step(FormStep.of("details", HohenheimMicrocopy.INSTANCE_FROM_TEMPLATE.of("step_details"), NAME.getName(),
            HOST_ID.getName(),
            PROJECT_ID.getName(), ENVIRONMENT_ID.getName(), MEMORY_RESERVED.getName(), MEMORY_LIMIT.getName()))
        .step(new FormStep(VARIABLES, HohenheimMicrocopy.TEMPLATE_CONTENTS.of("variables"),
            HohenheimMicrocopy.INSTANCE_FROM_TEMPLATE.of("step_variables_lead"), List.of(VARIABLES)))
        .build();

    public static final Operation<Row, CreateFromTemplate, Integer> CREATE_INSTANCE_FROM_TEMPLATE =
        Operation.declare(HohenheimIds.id("create_instance_from_template"))
            .happened(OperationSentences.of("create_instance_from_template"))
            .label(HohenheimMicrocopy.INSTANCE_TEMPLATE.of("create_instance"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("create_instance_from_template_description"))
            .icon(Icon.of("plus"))
            .one(TEMPLATE)
            .verb(HohenheimVerbs.CREATE_FROM_TEMPLATE)
            // The tool is named after what it makes, an app, not its subject (the template).
            .assistantNoun("app")
            .gate(OperationGate.open())
            .input(OperationInput.of(INPUT, CreateFromTemplate.class, values -> new CreateFromTemplate(
                values.get(NAME), values.get(HOST_ID), values.get(PROJECT_ID), values.get(ENVIRONMENT_ID),
                values.get(MEMORY_RESERVED), values.get(MEMORY_LIMIT), variables(values.get(VARIABLES)))))
            .result(Integer.class)
            // The new app is answered by its code (AP12), whatever surface asked.
            .createdRecord(InstanceModel.MODEL_ID, id -> id)
            .rateLimit(HohenheimEndpoints.INSTANCE_CREATE_LIMIT)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION))
            .register();

    /**
     * THE operator act that makes a template tenant-selectable: an accountable stamp of who approved it and when.
     *
     * AIDEV-NOTE: the id is the former row action's, so an admin surface comparison sees the same action moved to the
     * invoke route; operator-only through its gate, applicable while the template is unapproved.
     */
    public static final Operation<Row, Void, Void> APPROVE_TEMPLATE =
        Operation.declare(HohenheimIds.id("approve_template"))
            .happened(OperationSentences.of("approve_template"))
            .label(HohenheimMicrocopy.INSTANCE_TEMPLATE.of("approve"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("approve_template_description"))
            .icon(Icon.of("circle-check"))
            .one(TEMPLATE)
            .verb(OperationVerb.APPROVE)
            .gate(HohenheimSources.OPERATOR)
            .command(COMMAND)
            .register();

    /** Withdraws an approval, so tenants can no longer select the template; applicable while it is approved. */
    public static final Operation<Row, Void, Void> UNAPPROVE_TEMPLATE =
        Operation.declare(HohenheimIds.id("unapprove_template"))
            .happened(OperationSentences.of("unapprove_template"))
            .label(HohenheimMicrocopy.INSTANCE_TEMPLATE.of("unapprove"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("unapprove_template_description"))
            .icon(Icon.of("circle-xmark"))
            .one(TEMPLATE)
            .verb(OperationVerb.DECLINE)
            .gate(HohenheimSources.OPERATOR)
            .command(COMMAND)
            .register();

    private InstanceTemplateOperations() {}

    /**
     * One coerced create: the template's variables as their typed values, a secret one as the pipeline sealed it.
     *
     * @param memory_reserved_mb the app's reserved memory over its template's, null for the template's
     * @param memory_limit_mb the app's maximum memory over its template's, null for the template's (or its question's)
     * @param variables        by variable key; attribution (project, environment) is never a variable
     */
    public record CreateFromTemplate(@Nullable String name, @Nullable Integer hostId, @Nullable Integer projectId,
                                     @Nullable Integer environmentId, @Nullable Integer memory_reserved_mb,
                                     @Nullable Integer memory_limit_mb, @NonNull Map<String, Object> variables) {

        public CreateFromTemplate {
            variables = Collections.unmodifiableMap(new LinkedHashMap<>(variables));
        }
    }

    /** @return a coerced {@link #VARIABLES} value as its map, empty when absent */
    public static @NonNull Map<String, Object> variables(@Nullable Object value) {
        return RawValues.map(value);
    }
}
