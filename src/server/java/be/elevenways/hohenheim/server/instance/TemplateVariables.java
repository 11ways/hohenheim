package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceVariableOperations;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.server.cms.AppKindWrites;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A template's variables by tool: its baseline variables written by set_template_variables, and the questions it asks
 * said by a read of it, so an assistant sees what an app made from it will be asked without the export.
 *
 * AIDEV-NOTE: a question's default is said for a plain type only; a secret type's default is said as set or not, as
 * every read says a secret.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class TemplateVariables {

    /** The read line naming one question. */
    static final String QUESTION_LINE = "question";

    static {
        OperationHandlers.attach(InstanceVariableOperations.SET_TEMPLATE_VARIABLES).handle(call -> {
            InstanceVariableOperations.SetTemplateVariablesInput input = Objects.requireNonNull(call.input(),
                "its input");
            Map<String, String> set = new LinkedHashMap<>();
            for (Object entry : input.set() == null ? List.of() : input.set()) {
                if (entry instanceof Map<?, ?> pair) set.put(text(pair.get("key")), text(pair.get("value")));
            }
            List<String> unset = new ArrayList<>();
            for (Object key : input.unset() == null ? List.of() : input.unset()) unset.add(text(key));
            if (set.isEmpty() && unset.isEmpty()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_variables_none_given"));
            }
            // A key becomes an environment name of every app made from the template: a blank one names nothing.
            if (set.containsKey("")) {
                throw Violations.ofField(InstanceVariableOperations.SET.name(), null,
                    HohenheimMicrocopy.VIOLATIONS.of("variable_key_format"));
            }
            return String.join(", ", AppKindWrites.setTemplateVariables(call.subject(), set, unset,
                Objects.requireNonNull(call.access(), "a write has its caller")));
        });
        RecordReadLines.register(InstanceTemplateModel.MODEL_ID, TemplateVariables.class,
            (keys, access) -> questions(keys));
    }

    private TemplateVariables() {
    }

    /** Loads the class, attaching the handler and the read lines; idempotent. */
    public static void init() {
        // The static initializer did the work.
    }

    /** @return per template key, one line per question it asks, in its declared order */
    private static @NonNull Map<String, List<RecordReadLines.Line>> questions(@NonNull Collection<String> keys) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        InstanceTemplateVariableModel model = Models.get(InstanceTemplateVariableModel.class);
        for (String key : keys) {
            Integer templateId = RawValues.parsedInt(key);
            if (templateId == null) continue;
            List<RecordReadLines.Line> said = new ArrayList<>();
            for (Row declared : model.findByTemplateId(templateId)) said.add(questionLine(declared));
            if (!said.isEmpty()) lines.put(key, said);
        }
        return lines;
    }

    /** @return {@code KEY (type, required): label; default: value}, a secret's default said as set alone */
    private static RecordReadLines.@NonNull Line questionLine(@NonNull Row declared) {
        String type = text(declared.get(InstanceTemplateVariableModel.TYPE));
        Identifier typeId = Identifier.tryParse(type);
        StringBuilder line = new StringBuilder(text(declared.get(InstanceTemplateVariableModel.KEY)))
            .append(" (").append(typeId == null ? type : typeId.getPath());
        if (Boolean.TRUE.equals(declared.get(InstanceTemplateVariableModel.REQUIRED))) line.append(", required");
        line.append(')');
        String label = text(declared.get(InstanceTemplateVariableModel.LABEL));
        if (!label.isEmpty()) line.append(": ").append(label);
        String fallback = text(declared.get(InstanceTemplateVariableModel.DEFAULT_VALUE));
        if (!fallback.isEmpty()) {
            line.append("; default: ").append(InstanceVariables.handlerOf(declared).isSecretValue() ? "set"
                : fallback);
        }
        return new RecordReadLines.Line(QUESTION_LINE, line.toString());
    }

    private static @NonNull String text(@Nullable Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
