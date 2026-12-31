package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.api.ApiConduits;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.cms.KindSettingsWrites.Kind;
import be.elevenways.hohenheim.server.instance.AppReach;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceResize;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.RootDisk;
import be.elevenways.hohenheim.server.instance.InstancePlacement;
import be.elevenways.hohenheim.server.instance.StaticSiteKind;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.server.mcp.ToolArgumentWord;
import be.elevenways.hohenheim.server.project.ProjectMoves;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.server.page.ResourceWrites;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationForms;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers.Attachment;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * An app of one kind created or changed by its settings as an assistant names them, a {@link KindSettingsWrites}
 * family run through the instance panel resource's own create and update, so its placement, quota, image policy and
 * resize hooks decide as they do for the panel's form.
 *
 * AIDEV-NOTE: the variables map is the one kind setting left out, as the app's variables are written by
 * set_instance_variables (its rows win over the map at a deploy), and a template's baseline variables by
 * set_template_variables ({@link #setTemplateVariables}): the map is what an app made from it starts with.
 *
 * AIDEV-NOTE: a template of a kind takes the kind's settings by the same entries (KindSettingsWrites.Templates),
 * written through the template catalog's own resource as its form's save writes them.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class AppKindWrites {

    /** The argument naming the server of a new app. */
    public static final String HOST = ToolArgumentWord.SERVER.word();

    /** The argument naming the project of an app: the one a new app is made into, or an existing one is put into. */
    public static final String PROJECT = ProjectMoves.PROJECT;

    /** The argument naming the environment of its project an app is grouped in. */
    public static final String ENVIRONMENT = "environment";

    /** The argument naming the backup target an app's backups go to. */
    public static final String BACKUP_TARGET = "backup_target";

    /** The argument naming the app whose serving image a Docker container runs. */
    public static final String IMAGE_APP = "image_app";

    /** The argument naming the runtime image an application or a workspace runs inside. */
    public static final String RUNTIME_IMAGE = "runtime_image";

    /**
     * The records an app links to, each by the argument naming it and the app's own column it is written into: its
     * server and project on a create, its backup target, and for a Docker container the app whose image it runs. A link
     * a change sets or clears (null) is an administrator's alone.
     */
    private static final KindSettingsWrites.Links LINKS = KindSettingsWrites.links(
        KindSettingsWrites.link(HOST, HohenheimMicrocopy.HELP.of("app_create_host"), HostModel.MODEL_ID,
            InstanceModel.HOST_ID).onCreateOnly(),
        KindSettingsWrites.link(PROJECT, HohenheimMicrocopy.HELP.of("app_create_project"), ProjectModel.MODEL_ID,
            InstanceParts.PROJECT).onCreateOnly(),
        KindSettingsWrites.link(BACKUP_TARGET, HohenheimMicrocopy.HELP.of("app_backup_target"),
            BackupTargetModel.MODEL_ID, InstanceModel.BACKUP_TARGET_ID).onlyFor(kind -> !handler(kind).runsNothing()),
        KindSettingsWrites.link(ENVIRONMENT, HohenheimMicrocopy.HELP.of("app_environment"), EnvironmentModel.MODEL_ID,
            InstanceModel.ENVIRONMENT_ID),
        KindSettingsWrites.link(IMAGE_APP, HohenheimMicrocopy.HELP.of("app_image_app"), InstanceModel.MODEL_ID,
            InstanceModel.IMAGE_APP_ID).onlyFor(DockerContainerKind.ID::equals),
        KindSettingsWrites.link(RUNTIME_IMAGE, HohenheimMicrocopy.HELP.of("app_runtime_image"),
            RuntimeImageModel.MODEL_ID, InstanceModel.RUNTIME_IMAGE_ID)
            .onlyFor(AppKindWrites::usesRuntimeImage));

    /**
     * Creates and changes run as one command of their caller, so the same request id answers the first result.
     *
     * AIDEV-NOTE: outside a transaction, as every instance command: the panel write inside opens its own and joins
     * this command (PartsWrites.asOneCommand), and a placement on a host is never rolled back by a later refusal. A
     * create has no subject to resolve its command's datasource from, so it names the instances' own.
     */
    private static final OperationCommand CREATES = OperationCommand.perVerb(InstanceOperations.KEYS)
        .onDatasource(() -> Models.get(InstanceModel.class).getResolvedDatasource())
        .execution(CommandExecution.OUTSIDE_TRANSACTION);
    private static final OperationCommand CHANGES = OperationCommand.perSubject(InstanceOperations.KEYS)
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    /** The app kinds: an app's name and crash policy besides its kind's settings, a template's settings too. */
    private static final KindSettingsWrites.Family APPS = KindSettingsWrites.family("app", InstanceModel.MODEL_ID,
            InstanceOperations.INSTANCE, InstanceModel.ID, InstanceModel.KIND, InstanceModel.SETTINGS)
        .common(List.of(InstanceModel.NAME, InstanceModel.DESCRIPTION, InstanceModel.CRASH_POLICY,
            InstanceModel.BACKUP_NOT_NEEDED))
        .settings(AppKindWrites::settings)
        .createEntries(kind -> LINKS.entries(kind, true))
        .changeEntries(kind -> {
            // The project an app is put into, or null taken out of (ProjectMoves): no column, so no link.
            List<FormEntry> entries = new ArrayList<>(LINKS.entries(kind, false));
            entries.add(OperationForms.recordId(PROJECT, HohenheimMicrocopy.HELP.of("app_create_project"),
                ProjectModel.MODEL_ID, InstanceParts.PROJECT));
            return entries;
        })
        .changeGate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
        .commands(CREATES, CHANGES)
        .admission(AppKindWrites::admit)
        .writers(AppKindWrites::created, AppKindWrites::changed)
        // The catalog is an administrator's: the same gate as its export and approval.
        .templates(new KindSettingsWrites.Templates(InstanceTemplateModel.MODEL_ID,
            InstanceTemplateOperations.TEMPLATE, InstanceTemplateModel.ID, InstanceTemplateModel.KIND,
            InstanceTemplateModel.SETTINGS, HohenheimSources.OPERATOR, CmsCommands.TRANSACTIONAL,
            AppKindWrites::templated));

    public static final Kind APPLICATION = declare(ApplicationKind.ID, ApplicationKind.SETTINGS_SCHEMA);
    /** A place one computer backs up into: it runs nothing, so making it opens it too. */
    public static final Kind COMPUTER_BACKUPS = declare(ComputerBackupsKind.ID, ComputerBackupsKind.SETTINGS_SCHEMA);
    public static final Kind DOCKER_CONTAINER = declare(DockerContainerKind.ID, DockerContainerKind.SETTINGS_SCHEMA);
    public static final Kind STATIC_SITE = declare(StaticSiteKind.ID, StaticSiteKind.SETTINGS_SCHEMA);
    public static final Kind SYSTEM_CONTAINER = declare(SystemContainerKind.ID, SystemContainerKind.SETTINGS_SCHEMA);
    public static final Kind VM = declare(VmKind.ID, VmKind.SETTINGS_SCHEMA);
    // A workspace runs nothing without its runtime image, so a create names one (InstanceDeclarations refuses).
    public static final Kind WORKSPACE = declare(WorkspaceKind.ID, WorkspaceKind.SETTINGS_SCHEMA, RUNTIME_IMAGE);

    private AppKindWrites() {
    }

    /** @return the kind's settings an assistant gives by name: all but the variables map */
    private static @NonNull List<Field<?, ?>> settings(@NonNull Schema schema) {
        List<Field<?, ?>> settings = new ArrayList<>();
        for (Field<?, ?> field : schema.getFields().values()) {
            if (!InstanceKindFields.ENVIRONMENT_VARIABLES.equals(field.getName())) settings.add(field);
        }
        return settings;
    }

    private static @NonNull Kind declare(@NonNull Identifier kind, @NonNull Schema schema,
                                         @NonNull String @NonNull ... needs) {
        String stem = kind.getPath();
        return APPS.kind(kind, schema, stem + "_app", stem, HohenheimMicrocopy.HOHENHEIM.of("app_thing_" + stem),
            needs);
    }

    /**
     * @return whether the kind's handler runs its apps inside a runtime image
     * @throws IllegalStateException for a kind no handler is registered for yet, never read as "no image"
     */
    private static boolean usesRuntimeImage(@NonNull Identifier kind) {
        return handler(kind).usesRuntimeImage();
    }

    private static @NonNull InstanceKindHandler handler(@NonNull Identifier kind) {
        InstanceKindHandler handler = InstanceKinds.getHandler(kind.toString());
        if (handler == null) throw new IllegalStateException("no handler is registered for the app kind " + kind);
        return handler;
    }

    /** @return every kind's writes, in the order their tools are offered */
    public static @NonNull List<Kind> all() {
        return APPS.kinds();
    }

    private static void admit(@NonNull Kind kind, @NonNull Attachment<Void, OperationInput.Values, Integer> create,
                              @NonNull Attachment<Row, OperationInput.Values, String> change) {
        create.authorize((none, input, caller) -> {
            // A tool offer has no input and can also change an app the caller manages.
            if (input == null || HohenheimAccess.isAdmin(caller)) return null;
            Microcopy words = HohenheimMicrocopy.VIOLATIONS.of("app_create_needs_admin");
            return new DomainRefusal(ZenitRefusalReason.FORBIDDEN, words.describe(), words);
        }).preflightInput((surface, input) -> {
            Integer server = RawValues.positiveInt(input.get(HOST));
            if (server != null) {
                Microcopy refusal = InstancePlacement.roomRefusalOn(server, handler(kind.id()),
                    APPS.createSettings(kind, input));
                if (refusal != null) throw Violations.ofField(HOST, server, refusal);
            }
            checkImage(input);
        });
        change.authorize((app, input, caller) -> {
            if (input == null || input.get(IMAGE_APP) == null || HohenheimAccess.isAdmin(caller)) return null;
            Microcopy words = HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen");
            return new DomainRefusal(ZenitRefusalReason.FORBIDDEN, words.describe(), IMAGE_APP, words);
        }).preflight((app, input) -> checkImage(input));
    }

    /** The record argument is resolved in the operator's scope before preflight. */
    private static void checkImage(OperationInput.@NonNull Values input) {
        Integer picked = RawValues.positiveInt(input.get(IMAGE_APP));
        if (picked == null) return;
        Row app = Models.get(InstanceModel.class).findById(picked);
        if (app == null) {
            throw Violations.ofField(IMAGE_APP, picked, HohenheimMicrocopy.VIOLATIONS.of("image_from_app_unknown"));
        }
        if (!APPLICATION.holds(app)) {
            throw Violations.ofField(IMAGE_APP, picked, InstanceParts.imageAppRefusal(app,
                RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, picked.toString())));
        }
    }

    /** Creates the app through the operator's instance resource; nothing is deployed, but a place for backups opens. */
    private static @NonNull Integer created(@NonNull Kind kind, OperationInput.@NonNull Values input,
                                            @NonNull AccessContext caller) {
        Map<String, Object> raw = APPS.created(kind, input);
        LINKS.columns().forEach((argument, column) -> {
            Object linked = input.get(argument);
            if (linked != null) raw.put(column.getInputName(), Integer.valueOf(String.valueOf(linked)));
        });
        Map<String, Object> settings = RawValues.map(raw.get(InstanceModel.SETTINGS.getName()));
        raw.put(InstanceModel.SETTINGS.getName(), KindSettingsWrites.posted(kind.schema().getFields().values(),
            settings));
        if (COMPUTER_BACKUPS == kind) {
            ComputerBackupsKind.requireFolders(settings);
            ComputerBackupsKind.requireKept(settings);
            ComputerBackups.requireRoom(RawValues.positiveInt(input.get(HOST)), settings);
        }
        Panel panel = ApiConduits.adminPanel();
        Object key = KindSettingsWrites.speaking(LINKS.columns(),
            () -> ResourceWrites.create(panel, instances(panel), raw, caller));
        int made = Integer.parseInt(String.valueOf(key));
        if (COMPUTER_BACKUPS == kind) PutOnlineHandlers.openPlace(made, DeployTrigger.API);
        return made;
    }

    /**
     * Writes what the call sent over the app as it stands, through the caller's instance resource: an administrator's
     * the whole form, anyone else's only the name and crash policy. An app turned into this kind keeps the settings
     * this kind declares, the panel's kind change judging whether its host and state allow it. A project the call names
     * puts the app into it, or null out of its project ({@link ProjectMoves}).
     *
     * AIDEV-NOTE: a kind setting reaches the workload at its next deploy, but for what InstanceResize brings a running
     * one now (its limits, its ports, a restart-bound setting), and the answer says which ({@link #reach}; R6:
     * "changed: published_ports" read as done while the server still published the old port).
     *
     * @return the names of the settings written, and when the app gets them when a kind setting is among them
     * @throws Violations for a setting only an administrator changes
     */
    private static @NonNull String changed(@NonNull Kind kind, @NonNull Row app, OperationInput.@NonNull Values input,
                                           @NonNull Set<String> sent, boolean turned,
                                           @NonNull AccessContext caller) {
        if (turned && handler(kind.id()).runsNothing() != InstanceKinds.runsNothing(app)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("computer_backups_not_turned"));
        }
        Map<String, Object> before = InstanceResize.settingsOf(app);
        Map<String, Object> raw = new LinkedHashMap<>();
        List<String> written = new ArrayList<>();
        for (Field<?, ?> field : APPS.commonFields()) {
            if (sent.contains(field.getInputName())) {
                raw.put(field.getInputName(), input.get(field.getInputName()));
                written.add(field.getInputName());
            }
        }
        boolean admin = HohenheimAccess.isAdmin(caller);
        for (KindSettingsWrites.Link link : LINKS.changeable()) {
            if (!sent.contains(link.argument())) continue;
            if (!admin) throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
            Object linked = input.get(link.argument());
            raw.put(link.column().getName(), linked == null ? null : Integer.valueOf(String.valueOf(linked)));
            written.add(link.argument());
        }
        // The form posts only what this kind declares (its settings sub-form is closed-world); the instance resource
        // puts the stored keys it does not declare back unless the kind changes (InstanceParts.keepUndeclaredSettings).
        Map<String, Object> settings = storedByInputName(kind, app.get(InstanceModel.SETTINGS));
        boolean settingsSent = applySent(kind, settings, input, sent, written) || turned;
        if (turned) {
            raw.put(InstanceModel.KIND.getName(), kind.id().toString());
            written.add(0, InstanceModel.KIND.getName());
        }
        if (settingsSent) {
            if (!admin) throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
            raw.put(InstanceModel.SETTINGS.getName(), KindSettingsWrites.posted(kind.schema().getFields().values(),
                settings));
        }
        // Put into a project before the write, so an environment of it sent beside is judged against its new owner;
        // taken out after it, once an environment it sat in was cleared by the same call (ProjectMoves).
        boolean moving = sent.contains(PROJECT);
        boolean entering = moving && input.get(PROJECT) != null;
        int id = Objects.requireNonNull(app.get(InstanceModel.ID));
        if (raw.isEmpty() && !moving) return "";
        if (moving) ProjectMoves.requireMover(caller, input.get(PROJECT));
        if (entering) ProjectMoves.judged(caller, InstanceModel.MODEL_ID, id, input.get(PROJECT)).run();
        if (!raw.isEmpty()) {
            Panel panel = admin ? ApiConduits.adminPanel() : ApiConduits.managePanel();
            try {
                KindSettingsWrites.speaking(LINKS.columns(), () -> ResourceWrites.update(panel, instances(panel), id,
                    app, raw, caller));
            } catch (RuntimeException refused) {
                // A refused write leaves the app where it was: out of the project it was just put into.
                if (entering) ProjectMoves.judged(caller, InstanceModel.MODEL_ID, id, null).run();
                throw refused;
            }
        }
        if (moving && !entering) ProjectMoves.judged(caller, InstanceModel.MODEL_ID, id, null).run();
        if (moving) written.add(PROJECT);
        String names = String.join(", ", written);
        Row stored = Models.get(InstanceModel.class).findById(id);
        String said = settingsSent || sent.contains(ENVIRONMENT)
            ? names + "\n" + reach(before, app, stored, written, caller) : names;
        if (moving) said += "\n" + caller.text(ProjectMoves.said(InstanceModel.MODEL_ID, id));
        // What the app's kind warns of who may reach it as it now stands (a KDC open beyond the local network).
        Microcopy caution = stored == null ? null : AppReach.caution(stored);
        return caution == null ? said : said + "\n" + caller.text(caution);
    }

    /** What of a kind's settings a runtime brings to a running workload in place. */
    private static final Set<String> IN_PLACE = Set.of(InstanceKindFields.MEMORY_LIMIT_MB,
        InstanceKindFields.CPU_LIMIT, InstanceKindFields.SWAP_LIMIT_MB, InstanceKindFields.PROCESS_LIMIT,
        PublishedPort.FIELD, ListedPort.FIELD, ListedPort.ONLY_LISTED);

    /** What of a made system container its save itself brings (RootDiskChanges), or books on its server. */
    private static final Set<String> BY_SAVE = Set.of(RootDisk.SETTING, InstanceKindFields.MEMORY_RESERVED_MB);

    /** What an app's record holds and its workload does not. */
    private static final Set<String> NOT_CARRIED = Set.of(InstanceModel.NAME.getInputName(),
        InstanceModel.DESCRIPTION.getInputName(), InstanceModel.CRASH_POLICY.getInputName(),
        InstanceModel.BACKUP_NOT_NEEDED.getInputName(), BACKUP_TARGET, PROJECT);

    /**
     * When the app gets what was written: now, without a restart or by one, since the save itself, or at its next
     * deploy, which an environment's variables wait for too; in two sentences where some of it waits.
     */
    private static @NonNull String reach(@NonNull Map<String, Object> before, @NonNull Row app, @Nullable Row stored,
                                         @NonNull List<String> written, @NonNull AccessContext caller) {
        String status = app.get(InstanceModel.STATUS);
        InstanceKindHandler handler = stored == null ? null : InstanceKinds.handlerOf(stored);
        InstanceResize.Apply apply = stored == null ? InstanceResize.Apply.NONE
            : InstanceResize.applyOf(before, InstanceModel.settingsOf(stored), status, handler);
        boolean inPlace;
        try {
            inPlace = new InstanceService().bringsInPlace(app.get(InstanceModel.ID), apply);
        } catch (RuntimeException unresolved) {
            // The save stands. How a server that cannot be addressed takes it is not known; a deploy always brings it.
            return caller.text(HohenheimMicrocopy.INSTANCE_VARIABLE.of("reaches_at_deploy"));
        }
        if (apply != InstanceResize.Apply.NONE && !inPlace) {
            return caller.text(HohenheimMicrocopy.INSTANCE_VARIABLE.of("reaches_by_restart"));
        }
        Set<String> waits = new HashSet<>(written);
        waits.removeAll(NOT_CARRIED);
        // Read by the next backup or snapshot, never by the workload: nothing of it waits for a deploy.
        if (waits.remove(InstanceKindFields.BACKUP_WHILE_RUNNING) && waits.isEmpty()) {
            return caller.text(HohenheimMicrocopy.INSTANCE_VARIABLE.of("reaches_next_backup"));
        }
        if (inPlace) {
            waits.removeAll(IN_PLACE);
        }
        boolean bySave = handler instanceof SystemContainerKind
            && (InstanceResize.isLive(status) || InstanceModel.STATUS_STOPPED.equals(status))
            && waits.removeAll(BY_SAVE);
        if (!inPlace && !bySave) {
            return caller.text(HohenheimMicrocopy.INSTANCE_VARIABLE.of("reaches_at_deploy"));
        }
        String said = caller.text(HohenheimMicrocopy.INSTANCE_VARIABLE.of(inPlace ? "reaches_now" : "reaches_by_save"));
        return waits.isEmpty() ? said
            : said + "\n" + caller.text(HohenheimMicrocopy.INSTANCE_VARIABLE.of("reaches_rest_at_deploy"));
    }

    /** @return the panel's instance resource, the one whose form the panel posts */
    private static @NonNull PanelResource<Row> instances(@NonNull Panel panel) {
        return Objects.requireNonNull(CmsSupport.declaredRowEntry(panel, HohenheimSlugs.INSTANCES),
            "the panel declares its instances");
    }

    /**
     * Writes what the call sent of the kind's settings over the template's as they stand, through the template
     * catalog's own resource; the template's variables map is set_template_variables'.
     *
     * @return the names of the settings written
     */
    private static @NonNull String templated(@NonNull Kind kind, @NonNull Row template,
                                             OperationInput.@NonNull Values input, @NonNull Set<String> sent,
                                             @NonNull AccessContext caller) {
        Map<String, Object> settings = storedByInputName(kind, template.get(InstanceTemplateModel.SETTINGS));
        List<String> written = new ArrayList<>();
        if (!applySent(kind, settings, input, sent, written)) return "";
        writeTemplate(kind, template, settings, caller);
        return String.join(", ", written);
    }

    /**
     * Sets and removes a template's baseline variables, the variables map an app made from it starts with, through
     * the same write as its other settings.
     *
     * @param set   the keys to their plain values
     * @param unset the keys to remove
     * @return the keys changed
     * @throws Violations {@code template_variables_kind} for a template whose kind keeps no variables
     */
    public static @NonNull List<String> setTemplateVariables(@NonNull Row template,
                                                             @NonNull Map<String, String> set,
                                                             @NonNull List<String> unset,
                                                             @NonNull AccessContext caller) {
        Kind kind = all().stream().filter(each -> each.makes(template)).findFirst().orElse(null);
        Field<?, ?> variables = kind == null ? null : kind.schema().getField(InstanceKindFields.ENVIRONMENT_VARIABLES);
        if (kind == null || variables == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_variables_kind"));
        }
        Map<String, Object> settings = storedByInputName(kind, template.get(InstanceTemplateModel.SETTINGS));
        Map<String, Object> map = new LinkedHashMap<>(RawValues.map(settings.get(variables.getInputName())));
        List<String> changed = new ArrayList<>();
        set.forEach((key, value) -> {
            map.put(key, value);
            changed.add(key);
        });
        for (String key : unset) {
            if (map.remove(key) != null) changed.add(key);
        }
        settings.put(variables.getInputName(), map);
        writeTemplate(kind, template, settings, caller);
        return changed;
    }

    /** @return the settings the kind declares as the record stores them, keyed by their input names as a form posts */
    private static @NonNull Map<String, Object> storedByInputName(@NonNull Kind kind, @Nullable Object stored) {
        // The stored map goes by the fields' stored names, the form by their input names.
        Map<String, Object> kept = RawValues.map(stored);
        Map<String, Object> settings = new LinkedHashMap<>();
        for (Field<?, ?> field : kind.schema().getFields().values()) {
            if (kept.containsKey(field.getName())) settings.put(field.getInputName(), kept.get(field.getName()));
        }
        return settings;
    }

    /**
     * Lays the settings the call sent over {@code settings}; null clears a setting by taking its key away, so its
     * kind's default applies again, never a stored null.
     *
     * @param written receives the names of the settings written
     * @return whether the call sent any setting
     */
    private static boolean applySent(@NonNull Kind kind, @NonNull Map<String, Object> settings,
                                     OperationInput.@NonNull Values input, @NonNull Set<String> sent,
                                     @NonNull List<String> written) {
        boolean any = false;
        for (Field<?, ?> field : kind.settings()) {
            if (!sent.contains(field.getInputName())) continue;
            Object value = input.get(field.getInputName());
            if (value == null) settings.remove(field.getInputName());
            else settings.put(field.getInputName(), value);
            written.add(field.getInputName());
            any = true;
        }
        return any;
    }

    /** Saves a template's settings through the template catalog's resource, as its form's save does. */
    private static void writeTemplate(@NonNull Kind kind, @NonNull Row template, @NonNull Map<String, Object> settings,
                                      @NonNull AccessContext caller) {
        Panel panel = ApiConduits.adminPanel();
        PanelResource<Row> templates = Objects.requireNonNull(CmsSupport.declaredRowEntry(panel,
            HohenheimSlugs.INSTANCE_TEMPLATES), "the panel declares its templates");
        Map<String, Object> raw = new LinkedHashMap<>();
        // The settings sub-form is chosen by the kind posted beside it, as the form posts both.
        raw.put(InstanceTemplateModel.KIND.getName(), kind.id().toString());
        raw.put(InstanceTemplateModel.SETTINGS.getName(), KindSettingsWrites.posted(kind.schema().getFields().values(),
            settings));
        ResourceWrites.update(panel, templates, Objects.requireNonNull(template.get(InstanceTemplateModel.ID)),
            template, raw, caller);
    }
}
