package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.zenit.common.edit.FieldFormEntryDefaults;
import be.elevenways.zenit.common.edit.FormJsonSchema;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.JsonSchemaType;
import be.elevenways.zenit.common.edit.JsonValue;
import be.elevenways.zenit.common.edit.submit.JsonSchemaValidator.Keyword;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.edit.Nested;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.orm.field.BooleanField;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An app's own variables read and written one key at a time: the list, a plain value set, a secret generated, a key
 * removed.
 *
 * AIDEV-NOTE: no operation here takes or answers a secret value (a secret is typed in a web form only, Jelle
 * 2026-11-01): the list names a secret and says only whether it holds a value, the set writes a plain value and
 * refuses a key that holds a secret rather than turning it plain, the generate has the server make a secret for a key
 * that holds nothing (never over a value nobody could get back) and answers its key alone, and the unset removes
 * either kind. The service's own config check (InstanceVariables) still answers for every write.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceVariableOperations {

    private static final OperationCommand COMMAND = OperationCommand.perSubject();

    /**
     * One variable as its list shows it: a secret's value has no representation here.
     *
     * @param key         the variable's name
     * @param kind        what it is; an unknown stored kind reads as a secret
     * @param value       a plain variable's value; null for a secret and for a variable Hohenheim wrote itself
     * @param set         whether a value is stored
     * @param systemOwned whether Hohenheim wrote it itself, so nobody edits or removes it
     */
    public record Variable(@NonNull String key, @NonNull VariableKind kind, @Nullable String value, boolean set,
                           boolean systemOwned) {
    }

    /** @param variables the app's own variables, by key */
    public record Variables(@NonNull List<Variable> variables) {
    }

    /**
     * The set's input, its components named as the form's entries are.
     *
     * @param key          the variable's name
     * @param kind         what it is ({@link VariableKind}); one nobody recognizes, or none, is a secret
     * @param plain_value  a plain variable's value
     * @param secret_value a secret's value, sealed from the moment it was posted
     */
    public record SetInput(@Nullable String key, @NonNull VariableKind kind, @Nullable String plain_value,
                           @Nullable Secret secret_value) {
    }

    /** @param key the variable's name */
    public record UnsetInput(@Nullable String key) {
    }

    /** @param key the variable's name */
    public record GenerateInput(@Nullable String key) {
    }

    /** The app's own variables: a plain one with its value, a secret one only as set or not. */
    public static final Operation<Row, Void, Variables> LIST_VARIABLES =
        Operation.declare(HohenheimIds.id("list_instance_variables"))
            .happened(OperationSentences.of("list_instance_variables"))
            .label(HohenheimMicrocopy.INSTANCE_VARIABLE.of("list"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("list_instance_variables_description"))
            .icon(Icon.of("list"))
            .one(InstanceOperations.INSTANCE)
            .verb(HohenheimVerbs.LIST_VARIABLES)
            .gate(InstanceOperations.gate(HohenheimCapabilities.VIEW))
            .result(Variables.class)
            .facts(OperationFact.READ_ONLY)
            .register();

    /**
     * Sets one variable on the app, plain or secret, which reaches its workload at the next deploy; answers the key.
     * A secret replaces whatever its key held; a plain value is refused for a key that holds a secret.
     */
    public static final Operation<Row, SetInput, String> SET_VARIABLE =
        Operation.declare(HohenheimIds.id("set_instance_variable"))
            .happened(OperationSentences.of("set_instance_variable"))
            .label(HohenheimMicrocopy.INSTANCE_VARIABLE.of("set"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("set_instance_variable_description"))
            .icon(Icon.of("pen"))
            .one(InstanceOperations.INSTANCE)
            .verb(HohenheimVerbs.SET_VARIABLE)
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .input(OperationInput.of(FormSpec.builder().add(InstanceVariableModel.KEY)
                    // Its declared values as fixed options: an operation that runs where its subject lives takes no
                    // supplied ones.
                    .add(FieldFormEntryDefaults.enumSelect(InstanceVariableModel.KIND)
                        .options(OptionSource.of(FieldFormEntryDefaults.enumOptionSource(InstanceVariableModel.KIND)
                            .resolve(null))).build())
                    .add(InstanceVariableModel.PLAIN_VALUE)
                    .add(InstanceVariableModel.SECRET_VALUE)
                    .showWhen(InstanceVariableModel.PLAIN_VALUE.getName(), InstanceVariableModel.KIND.getName(),
                        InstanceVariableModel.KIND_PLAIN)
                    .showWhen(InstanceVariableModel.SECRET_VALUE.getName(), InstanceVariableModel.KIND.getName(),
                        InstanceVariableModel.KIND_SECRET)
                    .build(), SetInput.class,
                values -> new SetInput(values.get(InstanceVariableModel.KEY),
                    VariableKind.of(values.get(InstanceVariableModel.KIND.getName())),
                    values.get(InstanceVariableModel.PLAIN_VALUE),
                    values.get(InstanceVariableModel.SECRET_VALUE.getName()) instanceof Secret typed ? typed : null)))
            .result(String.class)
            .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .command(COMMAND)
            .register();

    /** Removes one variable, plain or secret, from the app; answers the key. */
    public static final Operation<Row, UnsetInput, String> UNSET_VARIABLE =
        Operation.declare(HohenheimIds.id("unset_instance_variable"))
            .happened(OperationSentences.of("unset_instance_variable"))
            .label(HohenheimMicrocopy.INSTANCE_VARIABLE.of("unset"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("unset_instance_variable_description"))
            .icon(Icon.TRASH)
            .one(InstanceOperations.INSTANCE)
            .verb(HohenheimVerbs.UNSET_VARIABLE)
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .input(OperationInput.of(FormSpec.builder().add(InstanceVariableModel.KEY).build(), UnsetInput.class,
                values -> new UnsetInput(values.get(InstanceVariableModel.KEY))))
            .result(String.class)
            .facts(OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .command(COMMAND)
            .register();

    /**
     * Has the server make a secret value for a key the app holds nothing under, which reaches its workload at the next
     * deploy; answers the key, never the value.
     */
    public static final Operation<Row, GenerateInput, String> GENERATE_SECRET =
        Operation.declare(HohenheimIds.id("generate_instance_secret"))
            .happened(OperationSentences.of("generate_instance_secret"))
            .label(HohenheimMicrocopy.INSTANCE_VARIABLE.of("generate_secret"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("generate_instance_secret_description"))
            .icon(Icon.of("key"))
            .one(InstanceOperations.INSTANCE)
            .verb(HohenheimVerbs.GENERATE_SECRET)
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .input(OperationInput.of(FormSpec.builder().add(InstanceVariableModel.KEY).build(), GenerateInput.class,
                values -> new GenerateInput(values.get(InstanceVariableModel.KEY))))
            .result(String.class)
            .command(COMMAND)
            .register();

    /**
     * The batch's input: each list as given, null when left out.
     *
     * @param set      plain values, each {@code {key, value}}
     * @param secret   secret values, each {@code {key, value}}
     * @param generate keys to fill with a generated secret
     * @param unset    keys to remove
     */
    public record SetVariablesInput(@Nullable List<?> set, @Nullable List<?> secret, @Nullable List<?> generate,
                                    @Nullable List<?> unset) {
    }

    /**
     * A template's batch: the app's set and unset lists, as given, null when left out.
     *
     * @param set   plain values, each {@code {key, value}}
     * @param unset keys to remove
     */
    public record SetTemplateVariablesInput(@Nullable List<?> set, @Nullable List<?> unset) {
    }

    /** A list of {@code {key, value}} objects, both texts; a secret one marks the list and its values write-only. */
    private static @NonNull Map<String, Object> keyValues(boolean secret) {
        Map<String, Object> list = textPairs("key", "value", secret);
        return secret ? writeOnly(list) : list;
    }

    /**
     * @param secondWriteOnly whether the second text is written and never shown again
     * @return a list of objects of two required texts by those names
     */
    public static @NonNull Map<String, Object> textPairs(@NonNull String first, @NonNull String second,
                                                         boolean secondWriteOnly) {
        Map<String, Object> text = FormJsonSchema.property(JsonSchemaType.STRING, null, null);
        Map<String, Object> items = FormJsonSchema.object(Map.of(first, text, second,
            secondWriteOnly ? writeOnly(text) : text), List.of(first, second));
        return FormJsonSchema.array(items);
    }

    /** @return the node marked write-only: its value is written, never shown again */
    public static @NonNull Map<String, Object> writeOnly(@NonNull Map<String, Object> node) {
        Map<String, Object> marked = new LinkedHashMap<>(node);
        marked.put(Keyword.WRITE_ONLY.token(), true);
        return Collections.unmodifiableMap(marked);
    }

    /** A list of keys. */
    private static @NonNull Map<String, Object> keys() {
        return FormJsonSchema.array(FormJsonSchema.property(JsonSchemaType.STRING, null, null));
    }

    public static final JsonValue SET = JsonValue.of("set").schema(keyValues(false))
        .help(HohenheimMicrocopy.HOHENHEIM.of("variables_set_help")).build();
    public static final JsonValue SECRET = JsonValue.of("secret").schema(keyValues(true))
        .help(HohenheimMicrocopy.HOHENHEIM.of("variables_secret_help")).build();
    public static final JsonValue GENERATE = JsonValue.of("generate").schema(keys())
        .help(HohenheimMicrocopy.HOHENHEIM.of("variables_generate_help")).build();
    public static final JsonValue UNSET = JsonValue.of("unset").schema(keys())
        .help(HohenheimMicrocopy.HOHENHEIM.of("variables_unset_help")).build();

    /**
     * Sets, replaces, generates and removes several of the app's variables in one write, all or nothing; answers the
     * keys it changed, never a value.
     */
    public static final Operation<Row, SetVariablesInput, String> SET_VARIABLES =
        Operation.declare(HohenheimIds.id("set_instance_variables"))
            .happened(OperationSentences.of("set_instance_variables"))
            .label(HohenheimMicrocopy.INSTANCE_VARIABLE.of("set_many"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("set_instance_variables_description"))
            .icon(Icon.of("pen"))
            .one(InstanceOperations.INSTANCE)
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .input(OperationInput.of(FormSpec.builder().add(SET).add(SECRET).add(GENERATE).add(UNSET).build(),
                SetVariablesInput.class, values -> new SetVariablesInput((List<?>) values.get(SET.name()),
                    (List<?>) values.get(SECRET.name()), (List<?>) values.get(GENERATE.name()),
                    (List<?>) values.get(UNSET.name()))))
            .result(String.class)
            .command(COMMAND)
            .register();

    /**
     * Sets and removes a template's baseline variables, the plain values every app made from it starts with, in one
     * write; answers the keys it changed.
     *
     * AIDEV-NOTE: the app's set and unset entries, the same schema, so variable_set takes either owner by its code; a
     * template holds no secret value of its own (a secret is a question it asks, template_variable_set), so the secret
     * and generate entries are not taken here and a call giving them for a template is refused by name.
     */
    public static final Operation<Row, SetTemplateVariablesInput, String> SET_TEMPLATE_VARIABLES =
        Operation.declare(HohenheimIds.id("set_template_variables"))
            .happened(OperationSentences.of("set_template_variables"))
            .label(HohenheimMicrocopy.INSTANCE_VARIABLE.of("set_template_many"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("set_template_variables_description"))
            .icon(Icon.of("pen"))
            .one(InstanceTemplateOperations.TEMPLATE)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(FormSpec.builder().add(SET).add(UNSET).build(), SetTemplateVariablesInput.class,
                values -> new SetTemplateVariablesInput((List<?>) values.get(SET.name()),
                    (List<?>) values.get(UNSET.name()))))
            .result(String.class)
            .command(COMMAND)
            .register();

    /** Whether the app restarts once its answers are saved, so they take effect now instead of at its next start. */
    public static final BooleanField RESTART = BooleanField.builder("restart")
        .label(HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_restart"))
        .help(HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_restart_help")).build();

    /**
     * The Startup tab's input: the template's questions, answered, and whether to restart.
     *
     * @param variables the answers by the questions' keys; a secret left blank keeps what it holds
     * @param restart whether the app restarts once they are saved
     */
    public record StartupInput(@NonNull Map<String, Object> variables, boolean restart) {

        public StartupInput {
            variables = Collections.unmodifiableMap(new LinkedHashMap<>(variables));
        }
    }

    /**
     * Answers the questions of the app's template again (its Startup tab): the same values its create wrote, the
     * template's variables, each reaching the workload at its next start, or at once with {@code restart}.
     *
     * AIDEV-NOTE: the questions are the template's, so the input is scoped per app (InstanceStartup.inputScope, the
     * create-from-template shape); this declares an empty group the scope fills.
     */
    public static final Operation<Row, StartupInput, Void> SAVE_STARTUP =
        Operation.declare(HohenheimIds.id("save_instance_startup"))
            .happened(OperationSentences.of("save_instance_startup"))
            .label(HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_save"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("save_instance_startup_description"))
            .icon(Icon.of("floppy-disk"))
            .one(InstanceOperations.INSTANCE)
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .notForAssistants("its questions are each app template's own form; set_instance_variables writes the same"
                + " variables by key")
            .input(OperationInput.of(FormSpec.builder()
                    .add(Nested.of(InstanceTemplateOperations.VARIABLES).subSpec(FormSpec.builder().build()).build())
                    .add(RESTART).build(), StartupInput.class,
                values -> new StartupInput(InstanceTemplateOperations.variables(
                    values.get(InstanceTemplateOperations.VARIABLES)), Boolean.TRUE.equals(values.get(RESTART)))))
            .command(COMMAND)
            .register();

    private InstanceVariableOperations() {
    }
}
