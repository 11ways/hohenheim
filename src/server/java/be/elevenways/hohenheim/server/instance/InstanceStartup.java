package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.instance.InstanceVariableOperations.StartupInput;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.server.instance.variable.VariableTypeHandler;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Nested;
import be.elevenways.zenit.common.edit.submit.SubmittedValueCoercion;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.InputScope;
import be.elevenways.zenit.server.operation.OperationCall;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An app's Startup: the questions its template asks (its declared variables), answered on the app, read and written
 * through the one variable writer ({@link InstanceVariables}) the create from the template wrote them with.
 *
 * AIDEV-NOTE: an answer's current value is what the workload gets at its next start, read through the deploy's own
 * layering ({@link InstanceVariables#applyToSettings}): the app's environment rows under its variables. So an app
 * made before its template asked a question (its value a bare environment row) shows that value, and the answer saved
 * here, a variable, wins over the row at the next start.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class InstanceStartup {

    private InstanceStartup() {
    }

    /** @return the questions of the app's template, in their stable key order; none for an app made from none */
    public static @NonNull List<Row> questionsOf(@NonNull Row instance) {
        Integer templateId = instance.get(InstanceModel.TEMPLATE_ID);
        return templateId == null ? List.of() : new InstanceTemplates().declaredVariables(templateId);
    }

    /** @return whether the app's template asks anything, so the app has a Startup to answer */
    public static boolean asks(@NonNull Row instance) {
        return !questionsOf(instance).isEmpty();
    }

    /**
     * The save's input for one app: its template's variable form, the one its create asked, its questions drawn as
     * the form's own (no "Variables" heading on a tab named for them).
     */
    public static @NonNull InputScope inputScope(@Nullable Row instance, @NonNull FormSpec declared,
                                                 @Nullable AccessContext access) {
        Integer templateId = instance == null ? null : instance.get(InstanceModel.TEMPLATE_ID);
        if (templateId == null) {
            return InputScope.of(declared);
        }
        Map<String, FormEntry> replaced = Map.of(InstanceTemplateOperations.VARIABLES,
            Nested.of(InstanceTemplateOperations.VARIABLES)
                .subSpec(new InstanceTemplates().variableFormSpec(templateId)).unheaded().build());
        return InputScope.of(InstanceTemplateHandlers.replacing(declared, replaced));
    }

    /**
     * The values the Startup form opens with: each question's current answer, else its declared default. A secret has
     * none: it is never shown, and a blank one keeps what it holds.
     *
     * @return the form's values, the answers under {@link InstanceTemplateOperations#VARIABLES}
     */
    public static @NonNull Map<String, Object> answers(@NonNull Row instance) {
        Map<String, Object> answers = new LinkedHashMap<>();
        Map<String, String> current = current(instance);
        for (Row question : questionsOf(instance)) {
            VariableTypeHandler handler = InstanceVariables.handlerOf(question);
            if (handler.isSecretValue()) {
                continue;
            }
            String key = question.get(InstanceTemplateVariableModel.KEY);
            String value = current.getOrDefault(key, question.get(InstanceTemplateVariableModel.DEFAULT_VALUE));
            Object typed = typed(question, handler, value);
            if (typed != null) {
                answers.put(key, typed);
            }
        }
        return Map.of(InstanceTemplateOperations.VARIABLES, answers);
    }

    /**
     * One answer as the app's Startup lists it to a reader who may not change it.
     *
     * @param label the question's label, else its key
     * @param value its current answer; null for a secret, never shown
     */
    public record Answer(@NonNull String label, @Nullable String value) {
    }

    /** @return the answers in the questions' order, each a secret's without its value */
    public static @NonNull List<Answer> readable(@NonNull Row instance) {
        List<Answer> listed = new ArrayList<>();
        Map<String, String> current = current(instance);
        for (Row question : questionsOf(instance)) {
            String key = question.get(InstanceTemplateVariableModel.KEY);
            String label = question.get(InstanceTemplateVariableModel.LABEL);
            listed.add(new Answer(label == null || label.isBlank() ? key : label,
                InstanceVariables.handlerOf(question).isSecretValue() ? null
                    : current.getOrDefault(key, question.get(InstanceTemplateVariableModel.DEFAULT_VALUE))));
        }
        return listed;
    }

    /**
     * Saves the answers, then restarts a running app when asked, so they take effect now.
     *
     * @throws Violations the variable writer's refusals
     */
    public static @Nullable Void save(@NonNull OperationCall<Row, StartupInput> call) {
        Row instance = call.subject();
        StartupInput input = call.input();
        int instanceId = instance.get(InstanceModel.ID);
        // The pipeline sealed every secret as a Secret; the variable writer stores its text, so it is revealed once
        // here, as the create from the template does.
        Map<String, Object> answers = new LinkedHashMap<>();
        if (input != null) {
            input.variables().forEach((key, value) -> answers.put(key, value instanceof Secret secret
                ? secret.reveal() : value));
        }
        new InstanceVariables().answer(instanceId, questionsOf(instance), answers);
        InstanceStatus status = InstanceStatus.forToken(instance.get(InstanceModel.STATUS));
        if (input != null && input.restart() && status != null && status.stoppable()) {
            new InstanceService().restart(instanceId, InstanceOperationHandlers.triggerOf(call.surface()));
        }
        return null;
    }

    /** @return the environment the workload gets at its next start, secrets included: the deploy's own layering */
    private static @NonNull Map<String, String> current(@NonNull Row instance) {
        int instanceId = instance.get(InstanceModel.ID);
        InstanceVariables variables = new InstanceVariables();
        Map<String, Object> applied = variables.applyToSettings(InstanceModel.settingsOf(instance),
            variables.valuesFor(instanceId), Map.of());
        Map<String, String> environment = new LinkedHashMap<>();
        RawValues.map(applied.get(InstanceKindFields.ENVIRONMENT_VARIABLES))
            .forEach((key, value) -> environment.put(key, value == null ? null : String.valueOf(value)));
        return environment;
    }

    /** @return the stored text as the question's field reads it, null when its field refuses it (a stale option) */
    @SuppressWarnings("unchecked")
    private static @Nullable Object typed(@NonNull Row question, @NonNull VariableTypeHandler handler,
                                          @Nullable String value) {
        if (value == null) {
            return null;
        }
        Field<Object, ?> field = (Field<Object, ?>) handler.buildField(
            question.get(InstanceTemplateVariableModel.KEY), "", null, false,
            RawValues.map(question.get(InstanceTemplateVariableModel.SETTINGS)));
        try {
            return SubmittedValueCoercion.coerceFieldOrThrow(field, value);
        } catch (Violations refused) {
            return null;
        }
    }
}
