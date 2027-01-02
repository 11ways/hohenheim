package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.instance.StarterTemplate;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.model.InstanceTemplateVolumeModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.cms.ProjectAllowanceParts;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.server.instance.variable.SelectVariableType;
import be.elevenways.hohenheim.server.instance.variable.VariableTypeHandler;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.submit.FormValidator;
import be.elevenways.zenit.common.edit.submit.SubmittedValueCoercion;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntFunction;

/**
 * The create-from-template flow and the tenant-selectability gate. A template's
 * variables become ONE ordinary zenit FormSpec (each type builds its real field), so a
 * submitted value is refused by the standard typed coercion/validation pipeline.
 */
public final class InstanceTemplates {

    private final InstanceVariables variables = new InstanceVariables();

    /**
     * Whether this template may be offered to / used by the given actor as an instance
     * source. Admins may use unapproved templates (they are the approvers, testing
     * their own catalog); everyone else requires an operator approval stamp.
     *
     * @throws Violations {@code template_not_approved}
     */
    public static void requireSelectable(@NonNull Row template, @Nullable AccessContext ctx) {
        if (ctx != null && HohenheimAccess.isAdmin(ctx)) {
            return;
        }
        if (template.get(InstanceTemplateModel.APPROVED_AT) == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_not_approved")
                .withArg("name", String.valueOf((Object) template.get(InstanceTemplateModel.NAME))));
        }
    }

    /**
     * The template a raw submit names, or null when the field is absent, malformed or
     * points at nothing. Shared by the HTML page handler and the API create handler so
     * both resolve the same field the same way.
     */
    public static @Nullable Row templateFrom(@NonNull Map<String, Object> form) {
        Integer templateId = HandlerSupport.submittedInteger(form, "template_id");
        return templateId == null ? null
            : Models.get(InstanceTemplateModel.class).findById(templateId);
    }

    /** Whether the template declares an install step. */
    public static boolean hasInstallStep(@NonNull Row template) {
        String script = template.get(InstanceTemplateModel.INSTALL_SCRIPT);
        return script != null && !script.isBlank();
    }

    /**
     * The typed variable form of one template: one real zenit field per declared
     * variable, name = the variable KEY.
     */
    public @NonNull FormSpec variableFormSpec(int templateId) {
        return variableFormSpec(declaredVariables(templateId));
    }

    /** The typed variable form of declared variable rows, in their order (a held template's, kept here). */
    public @NonNull FormSpec variableFormSpec(@NonNull List<Row> variables) {
        FormSpec.Builder builder = FormSpec.builder();
        for (Row declared : variables) {
            VariableTypeHandler handler = InstanceVariables.handlerOf(declared);
            String key = declared.get(InstanceTemplateVariableModel.KEY);
            String label = labelOf(declared);
            boolean required = Boolean.TRUE.equals(
                declared.get(InstanceTemplateVariableModel.REQUIRED));
            String help = declared.get(InstanceTemplateVariableModel.DESCRIPTION);
            Map<String, Object> settings = RawValues.map(declared.get(InstanceTemplateVariableModel.SETTINGS));
            if (!isMemoryQuestion(declared)) {
                builder.add(handler.buildEntry(key, label, help, required, settings));
                continue;
            }
            Field<?, ?> field = handler.buildField(key, label, help, required, settings);
            if (field instanceof EnumField choice) {
                // The server's memory says what the project has left beside it, whatever its type draws.
                builder.add(SelectVariableType.select(choice, settings).contextHelp(InstanceTemplates::memoryLine)
                    .build());
            } else {
                builder.add(Plain.of(field).withContextHelp(InstanceTemplates::memoryLine));
            }
        }
        return builder.build();
    }

    /** @return whether the question's answer is the new server's memory ({@link InstanceTemplateVariableModel#ROLE}) */
    private static boolean isMemoryQuestion(@NonNull Row declared) {
        return InstanceTemplateVariableModel.ROLE_MEMORY.equals(declared.get(InstanceTemplateVariableModel.ROLE));
    }

    /** @return the template's question whose answer is the server's memory, null for a template asking none */
    public @Nullable Row memoryQuestion(int templateId) {
        for (Row declared : declaredVariables(templateId)) {
            if (isMemoryQuestion(declared)) {
                return declared;
            }
        }
        return null;
    }

    /**
     * @param answers the posted answers: a map by key, or the form's key and value pairs
     * @return the memory, in MB, the template's memory question is answered with; null for a template asking none or
     *         an answer that names no memory
     */
    public @Nullable Integer answeredMemory(int templateId, @Nullable Object answers) {
        Row question = memoryQuestion(templateId);
        return question == null ? null : memoryOf(question.get(InstanceTemplateVariableModel.KEY), answers);
    }

    /** @return the positive memory answered under {@code key}, null for none */
    private static @Nullable Integer memoryOf(@Nullable String key, @Nullable Object answers) {
        Object answer = null;
        if (key == null) {
            return null;
        } else if (answers instanceof Map<?, ?> byKey) {
            answer = byKey.get(key);
        } else if (answers instanceof List<?> pairs) {
            for (Object pair : pairs) {
                if (pair instanceof Map<?, ?> posted && key.equals(posted.get("key"))) answer = posted.get("value");
            }
        }
        Integer memoryMb = RawValues.positiveInt(answer);
        return memoryMb == null || memoryMb <= 0 ? null : memoryMb;
    }

    /**
     * The memory line beside the server's memory question at a project's address: what the project has left and what
     * one server may take; null elsewhere, where no one project is the owner a create charges.
     */
    private static @Nullable Microcopy memoryLine(@NonNull EditContext context) {
        Integer projectId = Projects.doorProjectId(context.accessContext());
        Row project = projectId == null ? null : Models.get(ProjectModel.class).findById(projectId);
        return project == null ? null : ProjectAllowanceParts.memoryLead(project);
    }

    /**
     * Render-time prefills: each variable's declared default under its key, SECRET types
     * excepted.
     *
     * AIDEV-NOTE: a secret's default is never a prefill, because a prefill is rendered into
     * the page every viewer of the create form receives. It is not lost: a blank secret
     * falls back to it server-side ({@link #withDefaults}), exactly as
     * {@code InstanceVariables.writeForInstance} always did at write time.
     */
    public @NonNull Map<String, Object> variableDefaults(int templateId) {
        Map<String, Object> defaults = new LinkedHashMap<>();
        for (Row declared : declaredVariables(templateId)) {
            String fallback = declared.get(InstanceTemplateVariableModel.DEFAULT_VALUE);
            if (fallback != null && !fallback.isEmpty()
                    && !InstanceVariables.handlerOf(declared).isSecretValue()) {
                defaults.put(declared.get(InstanceTemplateVariableModel.KEY), fallback);
            }
        }
        return defaults;
    }

    /**
     * The declared defaults of every question of the template, by key: THE server-only value a left-out or blank
     * answer falls back to before validation, on the raw lane here and as the create operation's server default, so a
     * required question with a default is never refused for being left out (a tool caller sends only what it changes).
     *
     * AIDEV-NOTE: a generating secret's default is included too: the declared default beats generation
     * ({@link InstanceVariables#writeForInstance} keeps the same order). Never a prefill: it is never rendered, so a
     * secret's default stays on the server ({@link #variableDefaults} is the rendered half, secrets excepted). Found
     * 2026-11-30: a create leaving out RCON_PORT and SERVER_PORT, both with defaults, was refused as "required".
     */
    public @NonNull Map<String, Object> declaredDefaults(int templateId) {
        Map<String, Object> defaults = new LinkedHashMap<>();
        for (Row declared : declaredVariables(templateId)) {
            String fallback = declared.get(InstanceTemplateVariableModel.DEFAULT_VALUE);
            if (fallback != null && !fallback.isEmpty()) {
                defaults.put(declared.get(InstanceTemplateVariableModel.KEY), fallback);
            }
        }
        return defaults;
    }

    /** The submitted values with every left-out or BLANK answer replaced by its declared default. */
    private @NonNull Map<String, Object> withDefaults(int templateId, @NonNull Map<String, Object> raw) {
        Map<String, Object> values = new LinkedHashMap<>(raw);
        declaredDefaults(templateId).forEach((key, fallback) -> {
            Object submitted = values.get(key);
            if (submitted == null || submitted.toString().isEmpty()) {
                values.put(key, fallback);
            }
        });
        return values;
    }

    public @NonNull List<Row> declaredVariables(int templateId) {
        return Models.get(InstanceTemplateVariableModel.class).findByTemplateId(templateId);
    }

    /** The volume declarations this template hands to every instance created from it. */
    public @NonNull List<Row> declaredVolumes(int templateId) {
        return Models.get(InstanceTemplateVolumeModel.class).findByTemplateId(templateId);
    }

    /** @return each volume the template declares, its name to the container path its apps mount it at */
    public static @NonNull Map<String, String> declaredPaths(int templateId) {
        Map<String, String> paths = new LinkedHashMap<>();
        for (Row volume : Models.get(InstanceTemplateVolumeModel.class).findByTemplateId(templateId)) {
            String name = volume.get(InstanceTemplateVolumeModel.NAME);
            String path = volume.get(InstanceTemplateVolumeModel.CONTAINER_PATH);
            if (name != null && path != null && !path.isBlank()) {
                paths.put(name, path.strip());
            }
        }
        return paths;
    }

    /**
     * Saves a starter template under its family name, unless one of that name exists (an operator's edit or deletion
     * of a starter sticks).
     *
     * @return the new template's id, null when one of its name was already there
     */
    public static @Nullable Integer seedStarter(@NonNull StarterTemplate starter,
                                                @NonNull String description, @NonNull String kind,
                                                @NonNull Map<String, Object> settings) {
        var model = Models.get(InstanceTemplateModel.class);
        String name = starter.familyName();
        if (model.find().where(InstanceTemplateModel.NAME.eq(name)).first() != null) {
            return null;
        }
        Row row = model.createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.DESCRIPTION, description);
        row.set(InstanceTemplateModel.KIND, kind);
        row.set(InstanceTemplateModel.SETTINGS, settings);
        row.set(InstanceTemplateModel.SOURCE, InstanceTemplateModel.SOURCE_STARTER);
        model.save(row);
        return row.get(InstanceTemplateModel.ID);
    }

    /** @return the saved row of one more question on a template */
    public static @NonNull Row declareVariable(int templateId, @NonNull String key, @NonNull String label,
                                               @NonNull String description, @NonNull String type,
                                               @NonNull Map<String, Object> settings, boolean required,
                                               @Nullable Integer position) {
        Row variable = Models.get(InstanceTemplateVariableModel.class).createEmptyRow();
        variable.set(InstanceTemplateVariableModel.TEMPLATE_ID, templateId);
        variable.set(InstanceTemplateVariableModel.KEY, key);
        variable.set(InstanceTemplateVariableModel.LABEL, label);
        variable.set(InstanceTemplateVariableModel.DESCRIPTION, description);
        variable.set(InstanceTemplateVariableModel.TYPE, type);
        variable.set(InstanceTemplateVariableModel.SETTINGS, settings);
        variable.set(InstanceTemplateVariableModel.REQUIRED, required);
        if (position != null) {
            variable.set(InstanceTemplateVariableModel.POSITION, position);
        }
        Models.get(InstanceTemplateVariableModel.class).save(variable);
        return variable;
    }

    /** @return the saved row of one more file a template writes into each app made from it */
    public static @NonNull Row declareFile(int templateId, @NonNull String containerPath, @NonNull String content,
                                           @NonNull String mode) {
        Row file = Models.get(InstanceTemplateFileModel.class).createEmptyRow();
        file.set(InstanceTemplateFileModel.TEMPLATE_ID, templateId);
        file.set(InstanceTemplateFileModel.CONTAINER_PATH, containerPath);
        file.set(InstanceTemplateFileModel.CONTENT, content);
        file.set(InstanceTemplateFileModel.MODE, mode);
        Models.get(InstanceTemplateFileModel.class).save(file);
        return file;
    }

    /**
     * Declares one volume on a template: a folder of its own in each app made from it.
     *
     * @param quotaBytes the size limit each app's folder gets, null for none
     * @return the saved row
     */
    public static @NonNull Row declareVolume(int templateId, @NonNull String name, @NonNull String containerPath,
                                             @Nullable Long quotaBytes, boolean exclusive) {
        return declareVolume(templateId, new VolumeDeclaration(name, containerPath, quotaBytes, exclusive));
    }

    /** @return the saved row of one more volume on a template, as {@code declared} says it */
    public static @NonNull Row declareVolume(int templateId, @NonNull VolumeDeclaration declared) {
        InstanceTemplateVolumeModel model = Models.get(InstanceTemplateVolumeModel.class);
        Row row = model.createEmptyRow();
        row.set(InstanceTemplateVolumeModel.TEMPLATE_ID, templateId);
        row.set(InstanceTemplateVolumeModel.NAME, declared.name());
        row.set(InstanceTemplateVolumeModel.CONTAINER_PATH, declared.containerPath());
        row.set(InstanceTemplateVolumeModel.QUOTA_BYTES, declared.quotaBytes());
        row.set(InstanceTemplateVolumeModel.EXCLUSIVE, declared.exclusive());
        row.set(InstanceTemplateVolumeModel.IN_PLACE, declared.inPlace());
        row.set(InstanceTemplateVolumeModel.MANAGED, declared.managed());
        row.set(InstanceTemplateVolumeModel.WRITE_ONCE, declared.writeOnce());
        row.set(InstanceTemplateVolumeModel.LEFT_OUT, declared.inside().leftOut());
        row.set(InstanceTemplateVolumeModel.CHANGING, declared.inside().changing());
        row.set(InstanceTemplateVolumeModel.APP_DELETES, declared.inside().appDeletes());
        model.save(row);
        return row;
    }

    /**
     * THE instance-creation funnel, for every surface: the admin page, the /manage page
     * and the automation API all land here, so "what the UI refuses" and "what the API
     * refuses" are one set of refusals by construction rather than by review.
     *
     * The order is load-bearing. Authority first (may this actor create at all), then the
     * template approval gate, then PLACEMENT (a non-admin's requested host is ignored --
     * see {@link InstancePlacement}), then the typed variable coercion/validation, and
     * only then the write, where the image policy and the quota reservation fire as
     * beforeValidate/beforeWrite hooks. A tenant create finally plants the creator's
     * {@code manage} grant, because a record its creator cannot see is not a create.
     *
     * @param serverId the caller-supplied host; honoured for admins, ignored for tenants
     * @param rawVariableValues the RAW form submit values (coercion happens here)
     * @return the created instance id
     * @throws Violations typed refusals: create authority, approval, placement, coercion,
     *         image policy, quota
     */
    public int createFromTemplate(@NonNull Row template, @NonNull String name,
                                  @Nullable Integer serverId,
                                  @NonNull Map<String, Object> rawVariableValues,
                                  @Nullable AccessContext ctx) {
        Integer projectId = HandlerSupport.submittedInteger(rawVariableValues, "project_id");
        Integer environmentId = HandlerSupport.submittedInteger(rawVariableValues, "environment_id");
        Memory memory = new Memory(
            HandlerSupport.submittedInteger(rawVariableValues, InstanceTemplateOperations.MEMORY_RESERVED.getName()),
            HandlerSupport.submittedInteger(rawVariableValues, InstanceTemplateOperations.MEMORY_LIMIT.getName()));
        return create(template, name, serverId, projectId, environmentId, memory, RAW_OWNER_FIELDS, templateId -> {
            FormSpec spec = variableFormSpec(templateId);
            Map<String, Object> coerced = SubmittedValueCoercion.coerceFormOrThrow(spec,
                withDefaults(templateId, rawVariableValues));
            FormValidator.validateCoercedFormOrThrow(spec, coerced);
            return coerced;
        }, ctx);
    }

    /**
     * The same funnel over an input the operation pipeline already coerced and validated against this template's
     * variable form, its left-out and blank answers filled from {@link #declaredDefaults}: the typed lane never parses
     * raw text.
     *
     * @throws Violations the funnel's refusals; an owner refusal names {@code projectId} or {@code environmentId}
     */
    public int createFromTemplate(@NonNull Row template,
                                  InstanceTemplateOperations.@NonNull CreateFromTemplate input,
                                  @Nullable AccessContext ctx) {
        Map<String, Object> variables = new LinkedHashMap<>();
        // The pipeline sealed every secret as a Secret; the variable writer stores its text, so it is revealed once
        // here.
        input.variables().forEach((key, value) -> variables.put(key, value instanceof Secret secret
            ? secret.reveal() : value));
        String name = input.name() == null ? "" : input.name();
        return create(template, name, input.hostId(), input.projectId(), input.environmentId(),
            new Memory(input.memory_reserved_mb(), input.memory_limit_mb()), TYPED_OWNER_FIELDS,
            templateId -> variables, ctx);
    }

    /**
     * The memory a create gives the new app over its template's.
     *
     * @param reservedMb what its host books for it, null for the template's
     * @param limitMb    its maximum, null for the template's (or the answer to its memory question)
     */
    private record Memory(@Nullable Integer reservedMb, @Nullable Integer limitMb) {
    }

    /** The field names an owner refusal lands on: the raw submit's, or the typed input's. */
    private record OwnerFields(@NonNull String project, @NonNull String environment) {
    }

    private static final OwnerFields RAW_OWNER_FIELDS = new OwnerFields("project_id", "environment_id");

    private static final OwnerFields TYPED_OWNER_FIELDS = new OwnerFields(
        InstanceTemplateOperations.PROJECT_ID.getName(), InstanceTemplateOperations.ENVIRONMENT_ID.getName());

    private int create(@NonNull Row template, @NonNull String name, @Nullable Integer serverId,
                       @Nullable Integer projectId, @Nullable Integer environmentId, @NonNull Memory memory,
                       @NonNull OwnerFields fields,
                       @NonNull IntFunction<Map<String, Object>> variableValues, @Nullable AccessContext ctx) {
        projectId = Projects.intoDoor(projectId, environmentId, ctx);
        // The global permission, or a role in the named project that may create there (Projects.mayCreate).
        if (ctx != null && !Projects.mayCreate(ctx, projectId, environmentId)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_create_not_permitted"));
        }
        requireSelectable(template, ctx);

        // A create INTO a project rides the one ownership funnel every create-into lane shares.
        return Projects.createInto(projectId, environmentId, ctx, template, fields.project(), fields.environment(),
            () -> createRecord(template, name, serverId, environmentId, memory, variableValues, ctx));
    }

    private int createRecord(@NonNull Row template, @NonNull String name,
                             @Nullable Integer serverId, @Nullable Integer environmentId, @NonNull Memory memory,
                             @NonNull IntFunction<Map<String, Object>> variableValues,
                             @Nullable AccessContext ctx) {
        if (name.isBlank()) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("name_required"));
        }
        // Placement is runtime-aware: the template's kind names the daemon flavour it
        // needs, and only hosts declaring that runtime qualify.
        InstanceKindHandler kindHandler = InstanceKinds.getHandler(
            template.get(InstanceTemplateModel.KIND));
        Map<String, Object> placedSettings = copiedSettings(template);
        int templateId = template.get(InstanceTemplateModel.ID);
        // The answers are coerced BEFORE placement: the server's memory question prices the workload on its host.
        Map<String, Object> coerced = variableValues.apply(templateId);
        // A question under a name Hohenheim hands out makes no new app: its answer would be a new row of that name.
        List<Row> declaredVariables = declaredVariables(templateId);
        InstanceVariables.requireNewAnswers(declaredVariables);
        askedMemory(templateId, coerced);
        givenMemory(templateId, memory);
        placeMemory(placedSettings, memoryOf(memoryKey(templateId), coerced), memory);
        // The settings travel WITH the runtime: they price the workload against each
        // host's memory budget and answer the kind's own host requirements (a prepared
        // image must already be published on the host that gets chosen); its declared volumes ask for a host that can
        // keep them.
        // The template's own volume declarations are judged before any host is: one this kind could never mount is the
        // template's defect, refused by name wherever the app would go.
        List<Row> templateVolumes = declaredVolumes(templateId);
        requireVolumesCopyable(kindHandler, templateVolumes);
        int placement = InstancePlacement.forActor(ctx, serverId,
            InstancePlacement.Workload.of(kindHandler, placedSettings).declaring(!templateVolumes.isEmpty()));

        // The declared databases' cheap refusals (engine, injectability, label taken)
        // come BEFORE the instance row exists, so the common failures never need the
        // compensation below. The declared VOLUMES answer the same way (above), for the same
        // reason -- and because a volume declaration that cannot be honoured must never
        // become an instance whose Volumes tab is empty.
        TemplateDatabases.precheck(template, name.trim(), ctx);

        InstanceModel instances = Models.get(InstanceModel.class);
        Row instance = instances.createEmptyRow();
        instance.set(InstanceModel.NAME, name.trim());
        instance.set(InstanceModel.KIND, template.get(InstanceTemplateModel.KIND));
        instance.set(InstanceModel.SETTINGS, placedSettings);
        instance.set(InstanceModel.TEMPLATE_ID, templateId);
        instance.set(InstanceModel.HOST_ID, placement);
        if (environmentId != null) {
            // Validated against the pinned project owner by the ProjectGuards hook.
            instance.set(InstanceModel.ENVIRONMENT_ID, environmentId);
        }
        instance.set(InstanceModel.INSTALL_STATE, hasInstallStep(template)
            ? InstanceModel.INSTALL_PENDING : InstanceModel.INSTALL_NONE);
        // The default for game templates: clean-exit-as-crash. Template-created
        // instances restart on any unobserved exit; the operator can flip it per record.
        instance.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART);
        instances.save(instance);
        int instanceId = instance.get(InstanceModel.ID);

        // AIDEV-NOTE: ownership is planted BEFORE the variable and file writes, not after.
        // Those writes are per-record authored content and answer to the record's own
        // capabilities (TenantWrites gates instance variables on `config`), so a tenant
        // create that granted itself manage only at the end refused its OWN template
        // variables halfway through. The creator is the owner from the moment the row
        // exists; nothing between the save and here reads the grant.
        //
        // AIDEV-NOTE: the grant MUST name the same subject the quota charged
        // (HohenheimAccess.creationOwnerSubjects) -- InstanceQuota reserves against that set
        // at create, and this is what makes the reservation honest afterwards. The shared
        // funnel reads that one derivation; operator creates plant nothing.
        HohenheimAccess.grantCreatorManage(InstanceModel.MODEL_ID, instanceId, ctx);
        this.variables.writeForInstance(instanceId, declaredVariables, coerced);
        completeOrDestroy(instanceId, () -> {
            // Its volumes first: which of the template's files a game package keeps reads where they are mounted.
            copyVolumes(instanceId, templateVolumes);
            copyFiles(templateId, instance);
            attachDeclaredDatabases(template, instance, placement, ctx);
            // Its published ports get their host ports now, as a put online's do: what its asks and address read.
            Row placed = Objects.requireNonNull(instances.findById(instanceId), "the new app");
            PortPublications.publish(placed, PublishedPort.of(InstanceModel.settingsOf(placed)));
        });
        return instanceId;
    }

    /**
     * Judges the memory the new server's memory question was answered with ({@link #memoryQuestion}) against what one
     * server of its owner may take, so the form refuses it where it was asked.
     *
     * @throws Violations {@code app_memory_ceiling} on the question's own entry
     */
    private void askedMemory(int templateId, @NonNull Map<String, Object> answers) {
        String key = memoryKey(templateId);
        Integer memoryMb = memoryOf(key, answers);
        if (memoryMb == null) {
            return;
        }
        try {
            InstanceQuota.requireWithinAppCeiling(InstanceQuota.creationBucket(), memoryMb);
        } catch (Violations beyond) {
            throw Violations.ofField(key, InstanceTemplateOperations.VARIABLES + "." + key, answers.get(key),
                beyond.all().getFirst().message());
        }
    }

    /** @return the key of the template's memory question, null for a template asking none */
    private @Nullable String memoryKey(int templateId) {
        Row question = memoryQuestion(templateId);
        return question == null ? null : question.get(InstanceTemplateVariableModel.KEY);
    }

    /**
     * Judges the memory the create names: a maximum is refused for a template asking the server's memory as a
     * question, whose answer is then the one place a maximum is given, and held to the app ceiling.
     *
     * @throws Violations {@code template_memory_asked} on the maximum for a template asking it; the app ceiling's
     *         refusal on the maximum
     */
    private void givenMemory(int templateId, @NonNull Memory memory) {
        String limitField = InstanceTemplateOperations.MEMORY_LIMIT.getName();
        if (memory.limitMb() == null) {
            return;
        }
        Row question = memoryQuestion(templateId);
        if (question != null) {
            throw Violations.ofField(limitField, memory.limitMb(), HohenheimMicrocopy.VIOLATIONS
                .of("template_memory_asked").withArg("question",
                    String.valueOf((Object) question.get(InstanceTemplateVariableModel.KEY))));
        }
        try {
            InstanceQuota.requireWithinAppCeiling(InstanceQuota.creationBucket(), memory.limitMb());
        } catch (Violations beyond) {
            throw Violations.ofField(limitField, memory.limitMb(), beyond.all().getFirst().message());
        }
    }

    /**
     * THE memory a create from a template places with, over the template's settings: the answer to its memory
     * question as the maximum, else the maximum the create names, and the reservation the create names; what both the
     * create and its host pick price ({@link #hostRefusal}).
     */
    private static void placeMemory(@NonNull Map<String, Object> settings, @Nullable Integer answeredMb,
                                    @NonNull Memory memory) {
        if (answeredMb != null) {
            settings.put(InstanceKindFields.MEMORY_LIMIT_MB, answeredMb);
        }
        if (memory.limitMb() != null) {
            settings.put(InstanceKindFields.MEMORY_LIMIT_MB, memory.limitMb());
        }
        if (memory.reservedMb() != null) {
            settings.put(InstanceKindFields.MEMORY_RESERVED_MB, memory.reservedMb());
        }
    }

    /**
     * Refuse a template volume declaration this create could not honour, BEFORE the
     * instance row exists -- the {@code TemplateDatabases.precheck} precedent.
     *
     * @throws Violations see {@link #requireVolumesDeclarable}
     */
    private static void requireVolumesCopyable(@Nullable InstanceKindHandler kindHandler,
                                               @NonNull List<Row> declared) {
        requireVolumesDeclarable(kindHandler, VolumeDeclaration.ofRows(declared));
    }

    /**
     * One template volume declaration, in the shape every surface that can author one
     * speaks: a stored row, a submitted admin form, an imported document.
     *
     * @param inPlace whether each app's folder of it is overwritten in place, no copy-on-write
     * @param managed whether Hohenheim alone writes each app's folder of it ({@code InstanceVolumeModel.MANAGED})
     */
    public record VolumeDeclaration(@NonNull String name, @Nullable String containerPath,
                                    @Nullable Long quotaBytes, boolean exclusive, boolean inPlace, boolean managed,
                                    boolean writeOnce, @NonNull InsideFolders inside) {

        /** A declaration whose folders are copied on write. */
        public VolumeDeclaration(@NonNull String name, @Nullable String containerPath, @Nullable Long quotaBytes,
                                 boolean exclusive) {
            this(name, containerPath, quotaBytes, exclusive, false);
        }

        /** A declaration whose folders anyone with the files right writes. */
        public VolumeDeclaration(@NonNull String name, @Nullable String containerPath, @Nullable Long quotaBytes,
                                 boolean exclusive, boolean inPlace) {
            this(name, containerPath, quotaBytes, exclusive, inPlace, false);
        }

        /** A declaration whose files may change after they were written. */
        public VolumeDeclaration(@NonNull String name, @Nullable String containerPath, @Nullable Long quotaBytes,
                                 boolean exclusive, boolean inPlace, boolean managed) {
            this(name, containerPath, quotaBytes, exclusive, inPlace, managed, false, InsideFolders.NONE);
        }

        /** @return the declaration a stored {@code instance_template_volumes} row carries */
        public static @NonNull VolumeDeclaration of(@NonNull Row volume) {
            return new VolumeDeclaration(
                String.valueOf((Object) volume.get(InstanceTemplateVolumeModel.NAME)),
                volume.get(InstanceTemplateVolumeModel.CONTAINER_PATH),
                volume.get(InstanceTemplateVolumeModel.QUOTA_BYTES),
                Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.EXCLUSIVE)),
                Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.IN_PLACE)),
                Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.MANAGED)),
                Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.WRITE_ONCE)),
                InsideFolders.ofTemplate(volume));
        }

        public static @NonNull List<VolumeDeclaration> ofRows(@NonNull List<Row> volumes) {
            List<VolumeDeclaration> declared = new ArrayList<>(volumes.size());
            for (Row volume : volumes) {
                declared.add(of(volume));
            }
            return declared;
        }
    }

    /**
     * THE template-volume rule set, for every surface that can produce one: the admin
     * resource authoring a declaration, an import carrying one, the create copying one.
     *
     * AIDEV-NOTE: every rule here is asked of the DECLARING home rather than re-stated:
     * the name of {@link InstanceVolumes#requirePlainName}, the one-container-path-one-
     * directory rule of {@link InstanceVolumes#addMount}. The mount map is keyed by the
     * volume NAME instead of its host path, because the instance id the host path is
     * derived from does not exist yet -- and that refusal names its map keys, so it names
     * the two volumes either way.
     *
     * @throws Violations naming the volume: a kind that mounts none, a name that is not a
     *         directory name, a missing container path, two volumes at one path, or a
     *         quota no backend could apply
     */
    public static void requireVolumesDeclarable(@Nullable InstanceKindHandler kindHandler,
                                                @NonNull List<VolumeDeclaration> declared) {

        if (declared.isEmpty()) {
            return;
        }

        Map<String, String> paths = new LinkedHashMap<>();

        for (VolumeDeclaration volume : declared) {

            String name = volume.name();

            if (kindHandler == null || !kindHandler.supportsVolumes()) {
                throw Violations.ofField(InstanceTemplateVolumeModel.NAME.getName(), name,
                    HohenheimMicrocopy.VIOLATIONS.of("template_volume_kind_unsupported").withArg("name", name));
            }

            InstanceVolumes.requirePlainName(name);
            String containerPath = volume.containerPath();

            // AIDEV-NOTE: the model's own required-ness closes the authoring path, so this
            // arm is a fail-closed backstop rather than a reachable refusal today. It
            // stays because a declaration with no container path is SKIPPED by the mount
            // derivation -- an instance would carry a volume nothing ever mounts, which is
            // the silent-empty shape this whole precheck exists to prevent.
            if (containerPath == null || containerPath.isBlank()) {
                throw Violations.ofField(
                    InstanceTemplateVolumeModel.CONTAINER_PATH.getName(), containerPath,
                    HohenheimMicrocopy.VIOLATIONS.of("template_volume_container_path_required")
                        .withArg("name", name));
            }

            Long quota = volume.quotaBytes();

            if (quota != null && quota <= 0) {
                throw Violations.ofField(
                    InstanceTemplateVolumeModel.QUOTA_BYTES.getName(), quota,
                    HohenheimMicrocopy.VIOLATIONS.of("volume_quota_invalid"));
            }

            // AIDEV-NOTE: the collision the mount map cannot see. It is keyed by the volume
            // NAME here, so a second declaration of one name overwrites the first instead
            // of conflicting -- and the copy funnels through InstanceVolumes.declare, which
            // re-declares that one name. Two rows would become ONE instance volume and the
            // create would report success, so the duplicate is refused by name.
            if (paths.containsKey(name)) {
                throw Violations.ofField(InstanceTemplateVolumeModel.NAME.getName(), name,
                    HohenheimMicrocopy.VIOLATIONS.of("template_volume_name_taken").withArg("name", name));
            }

            InstanceVolumes.addMount(paths, name, containerPath);
        }
    }

    /**
     * Copy the template's volume declarations onto the instance, each folder made on its host as it is declared.
     *
     * AIDEV-NOTE: a declared folder EXISTS from the moment its row does (R10 N1): files its owner puts in before the
     * first deploy (an import's upload and unpack) need it, and they are the owner's, so that deploy lays nothing of
     * the image under them (InstanceService.prepareHost). The folder is made by the one home that makes folders
     * ({@link InstanceVolumes#declareOnHost}); a host that cannot make one refuses the create in words, and
     * {@link #completeOrDestroy} takes the folders made so far away again.
     */
    private static void copyVolumes(int instanceId, @NonNull List<Row> declared) {
        for (Row volume : declared) {
            Row made = InstanceVolumes.declareOnHost(instanceId,
                volume.get(InstanceTemplateVolumeModel.NAME),
                volume.get(InstanceTemplateVolumeModel.CONTAINER_PATH),
                volume.get(InstanceTemplateVolumeModel.QUOTA_BYTES),
                Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.EXCLUSIVE)),
                Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.IN_PLACE)), null, null, null, null, false,
                Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.WRITE_ONCE)));
            InstanceVolumes.markManaged(made, Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.MANAGED)));
            InsideFolders.ofTemplate(volume).mark(made);
        }
    }

    /**
     * @return whether the template declares the folder at {@code containerPath} one Hohenheim alone writes: what a
     *         folder its app's older deploy kept elsewhere (a named volume) is, once it lands in a folder of its own
     */
    static boolean declaresManaged(@Nullable Integer templateId, @NonNull String containerPath) {
        if (templateId == null) {
            return false;
        }
        for (Row volume : Models.get(InstanceTemplateVolumeModel.class).findByTemplateId(templateId)) {
            if (containerPath.equals(volume.get(InstanceTemplateVolumeModel.CONTAINER_PATH))
                    && Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.MANAGED))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Run the post-write half of a create, destroying the instance when it refuses.
     *
     * AIDEV-NOTE: the residual lane only. Everything cheaply refusable is prechecked
     * above, so what lands here is a write that failed for its own reasons; a create that
     * kept a half-built record would be the silent-success shape this whole funnel exists
     * to avoid. A destroy that itself fails is logged BESIDE the original refusal rather
     * than replacing it -- the operator must read what the create refused. The folders the create made go with
     * it: an ordinary destroy keeps folders as the data of a record that lived, and this record never did.
     */
    public static void completeOrDestroy(int instanceId, @NonNull Runnable work) {
        try {
            work.run();
        } catch (RuntimeException | Error refused) {
            Row made = Models.get(InstanceModel.class).findById(instanceId);
            try {
                new InstanceService().destroy(instanceId);
            } catch (RuntimeException | Error compensation) {
                Blast.log("TEMPLATE: instance", instanceId, "kept after a refused create"
                    + " step; destroy failed:", compensation.getMessage());
            }
            // Apart from the destroy: its folders hold nothing of a record that lived, whether or not the row went.
            try {
                if (made != null) {
                    InstanceVolumes.destroyAll(instanceId, HostModel.canonicalNameOf(made.get(InstanceModel.HOST_ID)));
                }
            } catch (RuntimeException | Error kept) {
                Blast.log("TEMPLATE: the folders of instance", instanceId, "stay after a refused create:",
                    kept.getMessage());
            }
            throw refused;
        }
    }

    /**
     * Allocate and attach the template's declared databases on the instance's host.
     *
     * AIDEV-NOTE: the instance row is written FIRST and the databases after it, because a
     * database allocation schedules daemon work after commit while an instance row does
     * not: compensating a refused allocation is a destroy of a never-deployed record,
     * compensating a refused instance save would race a background provision. Inside the
     * panel's mutation transaction the rollback covers both anyway; the explicit destroy
     * is {@link #completeOrDestroy}'s, for the in-process lane.
     */
    private static void attachDeclaredDatabases(@NonNull Row template, @NonNull Row instance,
                                                int serverId, @Nullable AccessContext ctx) {
        int instanceId = instance.get(InstanceModel.ID);
        TemplateDatabases.allocateAndLink(template, instance.get(InstanceModel.NAME), instanceId, serverId, ctx);
    }

    /**
     * Copy the template's config files onto the instance (placeholders intact), but a file whose owned part is not in
     * force for the instance's environment (a Paper file of a Fabric server): no record of a file its server never
     * reads.
     */
    private static void copyFiles(int templateId, @NonNull Row instance) {
        InstanceFileModel files = Models.get(InstanceFileModel.class);
        for (Row templateFile : Models.get(InstanceTemplateFileModel.class)
                .findByTemplateId(templateId)) {
            Row file = files.createEmptyRow();
            file.set(InstanceFileModel.INSTANCE_ID, instance.get(InstanceModel.ID));
            file.set(InstanceFileModel.CONTAINER_PATH,
                templateFile.get(InstanceTemplateFileModel.CONTAINER_PATH));
            file.set(InstanceFileModel.CONTENT,
                templateFile.get(InstanceTemplateFileModel.CONTENT));
            file.set(InstanceFileModel.MODE,
                templateFile.get(InstanceTemplateFileModel.MODE));
            if (!OwnedFileParts.inForce(instance, List.of(file)).isEmpty()) {
                OwnedFileParts.byHohenheim(() -> files.save(file));
            }
        }
    }

    /**
     * Why this template's workload cannot be created on this host when charged to that bucket: THE create verdict
     * ({@link InstancePlacement#createRefusalOn}) for the template's kind and the settings its create places with
     * ({@link #placeMemory}), so a host without room for the app the create would make (its reservation, else its
     * maximum: the answered memory, the one named, else the template's own) is refused before the run.
     *
     * @param answeredMb the memory its memory question was answered with ({@link #answeredMemory}), null for none
     * @param reservedMb the reservation the create names, null for the template's
     * @param limitMb    the maximum the create names, null for the template's
     */
    public static @Nullable Microcopy hostRefusal(@NonNull Row template, int serverId, @NonNull String bucket,
                                                  @Nullable Integer answeredMb, @Nullable Integer reservedMb,
                                                  @Nullable Integer limitMb) {
        Map<String, Object> settings = copiedSettings(template);
        placeMemory(settings, answeredMb, new Memory(reservedMb, limitMb));
        return InstancePlacement.createRefusalOn(serverId, template.get(InstanceTemplateModel.KIND), bucket, settings,
            !declaredPaths(template.get(InstanceTemplateModel.ID)).isEmpty());
    }

    /**
     * A deep-enough copy of the template's settings map (never the shared instance).
     *
     * AIDEV-NOTE: the game package is not copied: an app made from the template draws from the template's own
     * ({@link GamePackages#of}), so a package the template replaces reaches every app made from it.
     */
    @SuppressWarnings("unchecked")
    private static @NonNull Map<String, Object> copiedSettings(@NonNull Row template) {
        Object settings = template.get(InstanceTemplateModel.SETTINGS);
        if (!(settings instanceof Map<?, ?> map)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((key, value) -> {
            if (GamePackages.SETTING.equals(key)) {
                return;
            }
            if (value instanceof Map<?, ?> nested) {
                copy.put(String.valueOf(key), new LinkedHashMap<>((Map<String, Object>) nested));
            } else {
                copy.put(String.valueOf(key), value);
            }
        });
        return copy;
    }

    private static @NonNull String labelOf(@NonNull Row declared) {
        String label = declared.get(InstanceTemplateVariableModel.LABEL);
        if (label != null && !label.isBlank()) {
            return label;
        }
        return String.valueOf((Object) declared.get(InstanceTemplateVariableModel.KEY));
    }

}
