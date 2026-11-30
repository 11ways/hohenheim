package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceQuotaModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.hohenheim.server.quota.OwnerQuota;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.common.edit.Array;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldGroup;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormRow;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionMeter;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.ListField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.PatchBase;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * A project's "What it may use", the operator's: the templates its people may make a new server from, the hosts those
 * servers are placed on (ProjectAllowances) and its quota, which is its group's own owner limits, written through the
 * quota page's one writer (InstanceQuotaParts.setLimits), "one server may take up to" among them. The project page's
 * tab (ProjectAllowancePage), the tool {@code project_allowance_set}, and the lines a project's {@code read} says.
 *
 * AIDEV-NOTE: a patch: an entry left out stays as it is, so a tool may set the templates alone. The templates and
 * hosts are one closed choice each, every record a checkbox on the tab; their options need a reader to resolve, so a
 * tool's schema lists no values and names the records by their codes, which the pipeline reads into the ids the
 * choice holds (RecordHandles). The quota's caps are the quota tool's own entries by their names.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ProjectAllowanceParts {

    private static final String TEMPLATES = "templates";
    private static final String HOSTS = "hosts";
    private static final String QUOTA = "quota";
    /** The Databases card, and its switch: whether the project's people may make databases at all. */
    private static final String DATABASES = "databases";

    /**
     * The kinds a project's database servers are allowed by, one row each on the card: those a shared server holds,
     * in the engines' order (board FO135 Project-May-Use); a kind living only on a server of its own has no row.
     */
    private static final List<ManagedDatabase.Engine> SHARED_KINDS = Arrays.stream(ManagedDatabase.Engine.values())
        .filter(ManagedDatabase.Engine::supportsLogicalDatabases).toList();

    /** How many servers of a kind make where its new databases go a choice: the pick is drawn, and named, from it. */
    private static final int CHOICE = 2;

    /** The Databases card's switch, on unless switched off: off, the project's people make no database. */
    private static final BooleanField MAY_MAKE_DATABASES = BooleanField.builder(DATABASES).defaultValue(true)
        .label(HohenheimMicrocopy.PROJECT.of("allowance_databases_may"))
        .help(HohenheimMicrocopy.PROJECT.of("allowance_databases_may_help"))
        .build();

    /**
     * The heads over the kinds' rows (board FO135 Project-May-Use): the kind, the servers of it the project on screen
     * may use, and where its new databases go; the form is drawn on a project's own tab alone.
     */
    private static final FormRow.Columns KIND_COLUMNS = new FormRow.Columns(context -> {
        if (!(context.record() instanceof Row project)) {
            throw new IllegalStateException("What a project may use is drawn on a project's tab alone");
        }
        return List.of(HohenheimMicrocopy.PROJECT.of("allowance_kind_column"),
            HohenheimMicrocopy.PROJECT.of("allowance_servers_column")
                .withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME))),
            HohenheimMicrocopy.PROJECT.of("allowance_defaults_choose"));
    });

    /** The quota's caps a project's page sets, by the quota tool's names, in the order the board draws them. */
    private static final List<String> QUOTA_CAPS = List.of("max_memory_mb", "max_disk_gb", "max_apps", "max_sites",
        "max_app_memory_mb");

    /** The budget each cap of the tab bounds, whose use its line says; a cap absent here has no use to say. */
    private static final Map<String, OwnerBudget> BUDGETS = Map.of("max_memory_mb", OwnerBudget.OWNER_MEMORY,
        "max_disk_gb", OwnerBudget.DISK_GB, "max_apps", OwnerBudget.INSTANCES, "max_sites", OwnerBudget.SITES);

    /** Sets what a project may use: its templates, its hosts, its quota; an entry left out stays as it is. */
    public static final Operation<Row, OperationInput.Values, String> SET = Operation.declare(
            HohenheimIds.id("project_allowance_set"))
        .happened(OperationSentences.of("project_allowance_set"))
        .label(HohenheimMicrocopy.PROJECT.of("allowance"))
        .description(HohenheimMicrocopy.PROJECT.of("allowance_description"))
        .icon(Icon.of("list-check"))
        .one(ProjectParts.SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.derived(form()))
        .result(String.class)
        .patchable()
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    static {
        OperationHandlers.attach(SET)
            // A patch is applied over what the project may use now, so a pick shown only beside its kind's servers
            // (showWhenHolding) is judged beside the servers the project keeps, and the stored Databases switch stays
            // as it is unless the patch names it.
            .patchBase(PatchBase.ofValues(SET, (project, access) -> project == null ? Map.of()
                : currentValues(project)))
            .handle(call -> set(call.subject(), Objects.requireNonNull(call.input()), call.patched(),
                Objects.requireNonNull(call.access(), "the operator sets it")));
    }

    private ProjectAllowanceParts() {
    }

    /** The tab's save: the one operation over the tab's own project, its form drawn in the page. */
    static @NonNull PanelAction<Row> pageAction() {
        return PanelAction.<Row, String>places(SET, ActionPlacement.PAGE,
                (request, said) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.PROJECT.of("allowance_saved")))
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.PROJECT.of("allowance"))
                .confirmLabel(HohenheimMicrocopy.PROJECT.of("allowance_save")).build())
            .selectedByRoute(project -> String.valueOf((Object) project.get(ProjectModel.ID)))
            .build();
    }

    /**
     * @return what the project may use now, as the form's entries hold it: its choices and its group's own caps; a cap
     *         it has none of is left out
     */
    static @NonNull Map<String, Object> currentValues(@NonNull Row project) {
        Map<String, Object> values = new LinkedHashMap<>();
        ProjectAllowances.Allowance allowance = ProjectAllowances.of(project);
        values.put(TEMPLATES, texts(allowance.templates()));
        values.put(HOSTS, texts(allowance.hosts()));
        values.put(DATABASES, allowance.databases().switchedOn());
        Map<Integer, String> kinds = kindsOf(project);
        // Where new ones go is the effective default of each kind (Offer.defaultOf): the pick shows where the create
        // and the tools put a database, never "Choose..." while they already put it somewhere.
        ProjectAllowances.Offer offer = ProjectAllowances.offerOf(project);
        // The project's own servers are ticked among them (board FO135 Project-May-Use draws them so, "Only for"
        // under each): they count toward a choice of where new ones go, and stay allowed until the server changes.
        for (ManagedDatabase.Engine kind : SHARED_KINDS) {
            values.put(serversOf(kind), texts(ofKind(allowance.databases().servers(), kinds, kind)));
            Row effective = offer.defaultOf(kind.token());
            if (effective != null) {
                values.put(defaultOf(kind), String.valueOf((Object) effective.get(DatabaseEngineModel.ID)));
            }
        }
        values.put(ProjectModel.OWN_DATABASE_SERVERS.getName(), allowance.databases().ownServers());
        Row limits = OwnerBudget.INSTANCES.overrideIn(OwnerBudget.INSTANCES.bucketOf(
            HohenheimAccess.packSubjects(Projects.ownerSubjectsOf(project))));
        for (String cap : QUOTA_CAPS) {
            Object value = limits == null ? null
                : limits.get(Objects.requireNonNull(InstanceQuotaParts.CAPS.get(cap)).getName());
            if (value != null) {
                values.put(cap, value);
            }
        }
        return values;
    }

    /**
     * The project's memory as its "New server" says it once: what is left of its memory quota and what one server may
     * take, each only when the project has it.
     *
     * @return null for a project with neither
     */
    public static @Nullable Microcopy memoryLead(@NonNull Row project) {
        String pack = HohenheimAccess.packSubjects(Projects.ownerSubjectsOf(project));
        String bucket = OwnerBudget.OWNER_MEMORY.bucketOf(pack);
        Integer limit = OwnerBudget.OWNER_MEMORY.limitIn(bucket);
        Row limits = OwnerBudget.OWNER_MEMORY.overrideIn(bucket);
        Integer ceiling = limits == null ? null : limits.get(InstanceQuotaModel.MAX_APP_MEMORY_MB);
        String name = String.valueOf((Object) project.get(ProjectModel.NAME));
        long left = limit == null ? 0 : Math.max(0, limit - OwnerBudget.OWNER_MEMORY.usedBy(pack));
        String key = limit != null && ceiling != null ? "new_server_memory_both"
            : limit != null ? "new_server_memory_left" : ceiling != null ? "new_server_memory_ceiling" : null;
        return key == null ? null : HohenheimMicrocopy.PROJECT.of(key).withArg("project", name)
            .withArg("left", OwnerBudget.OWNER_MEMORY.worded(left))
            .withArg("limit", OwnerBudget.OWNER_MEMORY.worded(limit == null ? 0 : limit))
            .withArg("ceiling", OwnerBudget.OWNER_MEMORY.worded(ceiling == null ? 0 : ceiling));
    }

    private static @NonNull FormSpec form() {
        FormSpec.Builder form = FormSpec.builder()
            // The board's two cards side by side: the templates, and beside them the servers things are placed on;
            // each card's title is its entry's only heading, its help the one line under it.
            .group(FieldGroup.of(TEMPLATES, HohenheimMicrocopy.PROJECT.of("allowance_templates")))
            .group(FieldGroup.of(HOSTS, HohenheimMicrocopy.PROJECT.of("allowance_hosts")))
            // The Databases card under them: its switch, per kind its database servers and where new ones go, and
            // whether a database may get a server of its own (board FO135 Project-May-Use).
            .group(FieldGroup.of(DATABASES, HohenheimMicrocopy.PROJECT.of("allowance_databases"))
                .describe(HohenheimMicrocopy.PROJECT.of("allowance_databases_lead")))
            // The quota in a card of its own under them, each cap with its "in use" gauge (board FO135 May-Use); the
            // card is this form's fact, so the quota tool's other forms keep the caps' own grouping.
            .group(FieldGroup.of(QUOTA, HohenheimMicrocopy.PROJECT.of("allowance_quota"))
                .describe(HohenheimMicrocopy.PROJECT.of("allowance_quota_help")))
            .cardRow(TEMPLATES, HOSTS)
            .add(choice(TEMPLATES, TEMPLATES, HohenheimMicrocopy.PROJECT.of("allowance_templates_help"),
                naming(HohenheimMicrocopy.PROJECT.of("allowance_templates_choose")), InstanceTemplateModel.MODEL_ID,
                context -> templateOptions()).checklist().build())
            .add(choice(HOSTS, HOSTS, HohenheimMicrocopy.PROJECT.of("allowance_hosts_help"),
                naming(HohenheimMicrocopy.PROJECT.of("allowance_hosts_choose")), HostModel.MODEL_ID,
                context -> options(HostModel.class, HostModel.ID, HostModel.NAME, row -> null)).checklist().build())
            .add(Plain.of(MAY_MAKE_DATABASES).inGroup(DATABASES)
                .withHelp(record -> record instanceof Row project
                    ? HohenheimMicrocopy.PROJECT.of("allowance_databases_may_screen")
                        .withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME))) : null));
        for (ManagedDatabase.Engine kind : SHARED_KINDS) {
            // Per kind a table's line under the card's heads: the kind's name, its servers as a checklist, each saying
            // who may use it (the project's own ticked, "Only for" it), and where new databases go, a pick among the
            // ticked once there is a choice (board FO135 Project-May-Use: one ticked server draws no pick, its own
            // beside another does); a kind no server holds draws no line, and with the switch off the card says
            // nothing more.
            Microcopy named = CmsSupport.enumValueLabel(DatabaseEngineModel.ENGINE, kind.token());
            form.add(choice(serversOf(kind), DATABASES,
                    HohenheimMicrocopy.PROJECT.of("allowance_servers_help").withArg("kind", named),
                    project -> null, DatabaseEngineModel.MODEL_ID,
                    context -> serverOptions(context, kind)).checklist().build())
                .add(defaultPick(kind, named))
                .row(FormRow.of(serversOf(kind), defaultOf(kind)).weights(3, 2).titled(named, 1).under(KIND_COLUMNS))
                .showWhen(serversOf(kind), DATABASES, "true")
                .showWhenHolding(defaultOf(kind), serversOf(kind), CHOICE);
        }
        form.add(Plain.of(ProjectModel.OWN_DATABASE_SERVERS).inGroup(DATABASES)
                .withHelp(record -> record instanceof Row project
                    ? HohenheimMicrocopy.PROJECT.of("allowance_own_servers_screen")
                        .withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME))) : null))
            .showWhen(ProjectModel.OWN_DATABASE_SERVERS.getName(), DATABASES, "true");
        for (String cap : QUOTA_CAPS) {
            // On screen a cap shows how much the project's things use of it now; its tool keeps the field's own words.
            OwnerBudget budget = BUDGETS.get(cap);
            Plain entry = Plain.of(Objects.requireNonNull(InstanceQuotaParts.CAPS.get(cap))).named(cap).inGroup(QUOTA);
            form.add(budget == null ? entry : entry
                .withMeter(context -> context.record() instanceof Row project ? meter(project, budget) : null)
                // A cap without a limit has no whole to fill: its use is said in words alone.
                .withHelp(record -> record instanceof Row project && meter(project, budget) == null
                    ? inUse(project, budget) : null));
        }
        return form.build();
    }

    /** @return the gauge of one budget the project's things use, against the project's limit; null without one */
    private static @Nullable OptionMeter meter(@NonNull Row project, @NonNull OwnerBudget budget) {
        String pack = HohenheimAccess.packSubjects(Projects.ownerSubjectsOf(project));
        Integer limit = budget.limitIn(budget.bucketOf(pack));
        return limit == null || limit <= 0 ? null : new OptionMeter(budget.usedBy(pack), limit, inUse(project, budget));
    }

    /** @return how much of one budget the project's things use now, in its own unit's words */
    private static @NonNull Microcopy inUse(@NonNull Row project, @NonNull OwnerBudget budget) {
        long used = budget.usedBy(HohenheimAccess.packSubjects(Projects.ownerSubjectsOf(project)));
        return budget.isSize()
            ? HohenheimMicrocopy.PROJECT.of("allowance_in_use_size").withArg("used", budget.worded(used))
            : HohenheimMicrocopy.PROJECT.of("allowance_in_use_count").withArg("used", used);
    }

    /**
     * @param group  the card the choice is drawn in
     * @param help   what a tool reads: the records named by their codes
     * @param chosen what a person reads on screen of the project on it, where the records are choices by their names;
     *               null says nothing there
     * @return the records of one model as one closed choice in the card, its presentation the caller's
     */
    private static Array.@NonNull Builder<String> choice(
            @NonNull String name, @NonNull String group, @NonNull Microcopy help,
            @NonNull Function<Row, @Nullable Microcopy> chosen,
            @NonNull Identifier model, @NonNull Function<EditContext, List<FieldOption<String>>> options) {
        StringField item = StringField.builder("text").build();
        return Array.of(ListField.builder(item).name(name).label(Microcopy.literal(""))
                .help(help).attribute(FieldAttributes.GROUP, group)
                .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.of(model)).build(), item)
            .options(OptionSource.dynamic(options))
            .contextHelp(context -> {
                if (!(context.record() instanceof Row project)) return null;
                Microcopy said = chosen.apply(project);
                return said == null ? Microcopy.literal("") : said;
            });
    }

    /** @return what a person choosing among the project's choices reads under them, naming the project */
    private static @NonNull Function<Row, @Nullable Microcopy> naming(@NonNull Microcopy said) {
        return project -> said.withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME)));
    }

    /** @return the list entry holding the project's allowed database servers of the kind */
    private static @NonNull String serversOf(ManagedDatabase.@NonNull Engine kind) {
        return "database_servers_" + kind.token();
    }

    /** @return the entry naming where the project's new databases of the kind go */
    private static @NonNull String defaultOf(ManagedDatabase.@NonNull Engine kind) {
        return "database_default_" + kind.token();
    }

    /**
     * @return where new databases of the kind go, one pick among the kind's servers ticked beside it (FieldOption
     *         offeredWhen), named by its code in a tool; opened on the effective default ({@link #currentValues}), so
     *         it is never cleared: none picked, the project's own server of it goes, else the first
     */
    private static @NonNull Select<String> defaultPick(ManagedDatabase.@NonNull Engine kind, @NonNull Microcopy named) {
        StringField field = StringField.builder(defaultOf(kind))
            .label(HohenheimMicrocopy.PROJECT.of("allowance_defaults_choose"))
            .help(HohenheimMicrocopy.PROJECT.of("allowance_defaults_help").withArg("kind", named))
            .attribute(FieldAttributes.GROUP, DATABASES)
            .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.of(DatabaseEngineModel.MODEL_ID))
            .build();
        return Select.of(field).options(OptionSource.dynamic(context -> {
            List<FieldOption<String>> options = new ArrayList<>();
            for (FieldOption<String> server : serverOptions(context, kind)) {
                String id = Objects.requireNonNull(server.value());
                options.add(FieldOption.of(id, server.label()).offeredWhen(serversOf(kind), id));
            }
            return options;
        }))
            // Its label says it on screen; the field's help is a tool's, naming codes. Opened on the effective
            // default, it is never cleared on screen (no x): blank would mean that same default.
            .help(record -> Microcopy.literal("")).clearable(false).build();
    }

    /**
     * @return the database servers of the kind the project on screen may be allowed, each saying who may use it
     *         ("Everyone may use it", "Only for" the project); without a project (a tool's schema) every one for
     *         everyone
     */
    private static @NonNull List<FieldOption<String>> serverOptions(@NonNull EditContext context,
                                                                    ManagedDatabase.@NonNull Engine kind) {
        List<Row> servers = context.record() instanceof Row project ? ProjectAllowances.offeredTo(project)
            : Models.get(DatabaseEngineModel.class).find().where(DatabaseEngineModel.FOR_EVERYONE.eq(true))
                .orderBy(DatabaseEngineModel.NAME, SortOrder.ASC).all();
        Map<Integer, Row> owners = ProjectAllowances.ownersOf(servers);
        List<FieldOption<String>> options = new ArrayList<>();
        for (Row server : servers) {
            if (!kind.token().equals(server.get(DatabaseEngineModel.ENGINE))) continue;
            options.add(FieldOption.of(String.valueOf((Object) server.get(DatabaseEngineModel.ID)),
                    Microcopy.literal(String.valueOf((Object) server.get(DatabaseEngineModel.NAME))))
                .withDescription(DatabaseParts.audience(server, owners.get(server.get(DatabaseEngineModel.ID)))));
        }
        return options;
    }

    /** @return the kind of each database server the project may be allowed, by its id */
    private static @NonNull Map<Integer, String> kindsOf(@NonNull Row project) {
        Map<Integer, String> kinds = new HashMap<>();
        for (Row server : ProjectAllowances.offeredTo(project)) {
            kinds.put(server.get(DatabaseEngineModel.ID), server.get(DatabaseEngineModel.ENGINE));
        }
        return kinds;
    }

    /** @return the servers among the ids that are of the kind */
    private static @NonNull Set<Integer> ofKind(@NonNull Set<Integer> ids, @NonNull Map<Integer, String> kinds,
                                                ManagedDatabase.@NonNull Engine kind) {
        Set<Integer> ofKind = new LinkedHashSet<>();
        for (Integer id : ids) {
            if (kind.token().equals(kinds.get(id))) ofKind.add(id);
        }
        return ofKind;
    }

    /**
     * @return every template as a choice, one not approved yet said so: allowing it lets nobody make a server from it
     *         until the operator approves it (the catalog lists approved templates alone)
     */
    private static @NonNull List<FieldOption<String>> templateOptions() {
        return options(InstanceTemplateModel.class, InstanceTemplateModel.ID, InstanceTemplateModel.NAME,
            row -> row.get(InstanceTemplateModel.APPROVED_AT) == null
                ? HohenheimMicrocopy.PROJECT.of("allowance_unapproved") : null);
    }

    /**
     * @param note what an option says beside its name, null for nothing
     * @return every record of the model as a choice by its id, named by its name, in name order, in one read
     */
    private static @NonNull List<FieldOption<String>> options(@NonNull Class<? extends Model> model,
                                                              @NonNull Field<Integer, ?> id,
                                                              @NonNull Field<String, ?> name,
                                                              @NonNull Function<Row, @Nullable Microcopy> note) {
        List<FieldOption<String>> options = new ArrayList<>();
        for (Row row : Models.get(model).find().orderBy(name, SortOrder.ASC).all()) {
            String named = String.valueOf((Object) row.get(name));
            Microcopy said = note.apply(row);
            options.add(FieldOption.of(String.valueOf((Object) row.get(id)),
                said == null ? Microcopy.literal(named) : said.withArg("name", named)));
        }
        return options;
    }

    /**
     * Writes the entries the call named: the templates, hosts and databases through ProjectAllowances, the caps as the
     * project group's own limits. The Databases switch is stored on its own: off lets the project make no database and
     * keeps every database entry as it is, for when it is switched on again; each kind's servers and default named
     * replace that kind's alone.
     * @param sent the entries the call named, null for a full input
     * @return the project's name, then what it may use now as its read says it: a caller sees what the call changed
     */
    private static @NonNull String set(@NonNull Row project, OperationInput.@NonNull Values input,
                                       @Nullable Set<String> sent, @NonNull AccessContext caller) {
        Set<String> given = sent != null ? sent : input.coerced().keySet();
        ProjectAllowances.Allowance before = ProjectAllowances.of(project);
        ProjectAllowances.Databases databases = before.databases();
        Map<Integer, String> kinds = kindsOf(project);
        Set<Integer> servers = new LinkedHashSet<>(databases.servers());
        Set<Integer> defaults = new LinkedHashSet<>(databases.defaults());
        List<Row> offered = ProjectAllowances.offeredTo(project);
        Set<Integer> owned = ProjectAllowances.ownAmong(offered);
        for (ManagedDatabase.Engine kind : SHARED_KINDS) {
            if (given.contains(serversOf(kind))) {
                Set<Integer> named = ids(input.get(serversOf(kind)));
                // The project's own server stays allowed until its Only for changes on the server (S2.2): left out,
                // the call is refused in words, never quietly kept.
                for (Row server : offered) {
                    Integer id = server.get(DatabaseEngineModel.ID);
                    if (owned.contains(id) && kind.token().equals(server.get(DatabaseEngineModel.ENGINE))
                            && !named.contains(id)) {
                        throw Violations.ofField(serversOf(kind), null, HohenheimMicrocopy.VIOLATIONS
                            .of("database_server_own_kept")
                            .withArg("server", String.valueOf((Object) server.get(DatabaseEngineModel.NAME)))
                            .withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME))));
                    }
                }
                servers.removeAll(ofKind(databases.servers(), kinds, kind));
                servers.addAll(named);
            }
            if (given.contains(defaultOf(kind))) {
                if (ids(input.get(serversOf(kind))).size() < CHOICE) {
                    // Named where the kind holds one server alone (showWhenHolding): nothing to pick, said so. The
                    // patch lane keeps such an entry's base value unsaid (AIDEV-TODO: core should refuse a patch
                    // naming an entry its other values leave inactive; then this check goes).
                    throw Violations.ofField(defaultOf(kind), null, HohenheimMicrocopy.VIOLATIONS
                        .of("database_default_no_choice")
                        .withArg("kind", CmsSupport.enumValueLabel(DatabaseEngineModel.ENGINE, kind.token()))
                        .withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME))));
                }
                defaults.removeAll(ofKind(databases.defaults(), kinds, kind));
                Object chosen = input.get(defaultOf(kind));
                defaults.addAll(ids(chosen == null ? List.of() : List.of(chosen)));
            }
        }
        // The project's own servers stay allowed whatever the call names (ProjectAllowances.checked): judged with them.
        servers.addAll(owned);
        // A default the pick showed as where new ones go anyway (currentValues' effective default) is no choice made:
        // stored, it would keep a server later made the project's own from taking over unsaid (Offer.defaultOf).
        List<Row> kept = new ArrayList<>();
        for (Row server : offered) {
            if (servers.contains(server.get(DatabaseEngineModel.ID))) kept.add(server);
        }
        ProjectAllowances.Offer unpicked = new ProjectAllowances.Offer(project, kept,
            new ProjectAllowances.Databases(servers, Set.of(), databases.ownServers()));
        for (ManagedDatabase.Engine kind : SHARED_KINDS) {
            Row fallback = unpicked.defaultOf(kind.token());
            if (given.contains(defaultOf(kind)) && fallback != null) {
                defaults.remove((Integer) fallback.get(DatabaseEngineModel.ID));
            }
        }
        String own = ProjectModel.OWN_DATABASE_SERVERS.getName();
        ProjectAllowances.Databases after = new ProjectAllowances.Databases(servers, defaults,
            given.contains(own) ? Boolean.TRUE.equals(input.get(own)) : databases.ownServers(),
            given.contains(DATABASES) ? Boolean.TRUE.equals(input.get(DATABASES)) : databases.switchedOn());
        ProjectAllowances.set(caller, project, new ProjectAllowances.Allowance(
            given.contains(TEMPLATES) ? ids(input.get(TEMPLATES)) : before.templates(),
            given.contains(HOSTS) ? ids(input.get(HOSTS)) : before.hosts(), after));
        Map<String, Object> caps = new LinkedHashMap<>();
        for (String cap : QUOTA_CAPS) {
            if (given.contains(cap)) {
                caps.put(cap, input.get(cap));
            }
        }
        if (!caps.isEmpty()) {
            InstanceQuotaParts.setLimits(Projects.ownerSubjectsOf(project), caps, false, caller);
        }
        String key = String.valueOf((Object) project.get(ProjectModel.ID));
        List<String> said = new ArrayList<>();
        said.add(String.valueOf((Object) project.get(ProjectModel.NAME)));
        for (RecordReadLines.Line line : readLines(List.of(key), caller).getOrDefault(key, List.of())) {
            said.add(line.name() + ": " + line.value());
        }
        return String.join("\n", said);
    }

    /** @return the record ids a list of texts names, each a number; anything else names nothing */
    private static @NonNull Set<Integer> ids(@Nullable Object texts) {
        Set<Integer> ids = new LinkedHashSet<>();
        if (texts instanceof Collection<?> list) {
            for (Object text : list) {
                try {
                    ids.add(Integer.valueOf(String.valueOf(text).trim()));
                } catch (NumberFormatException notAnId) {
                    // The pipeline read every code into its record's id; a text that is none names no record.
                }
            }
        }
        return ids;
    }

    private static @NonNull List<String> texts(@NonNull Set<Integer> ids) {
        List<String> texts = new ArrayList<>(ids.size());
        for (Integer id : ids) texts.add(String.valueOf(id));
        return texts;
    }

    /**
     * What each project may use as its read says it, for the operator alone: its templates, its hosts, its quota and
     * one server's ceiling, one line each, in one read of the grants, the names and the limits for every project
     * asked. A project's read lines have one reader (ProjectMembershipParts), which adds these.
     */
    static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (!HohenheimAccess.isAdmin(access)) {
            return lines;
        }
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            try {
                ids.add(Integer.valueOf(key));
            } catch (NumberFormatException notAProject) {
                // A key naming no project says nothing.
            }
        }
        List<Row> projects = ids.isEmpty() ? List.of()
            : Models.get(ProjectModel.class).find().where(ProjectModel.ID.in(ids)).all();
        List<UUID> groups = new ArrayList<>();
        for (Row project : projects) {
            UUID group = project.get(ProjectModel.GROUP_ID);
            if (group != null) groups.add(group);
        }
        Map<UUID, ProjectAllowances.Allowance> allowances = ProjectAllowances.ofGroups(groups);
        Set<Integer> templateIds = new LinkedHashSet<>();
        Set<Integer> hostIds = new LinkedHashSet<>();
        Set<Integer> serverIds = new LinkedHashSet<>();
        allowances.values().forEach(allowance -> {
            templateIds.addAll(allowance.templates());
            hostIds.addAll(allowance.hosts());
            serverIds.addAll(allowance.databases().servers());
        });
        Map<Integer, String> templateNames = names(InstanceTemplateModel.class, InstanceTemplateModel.ID,
            InstanceTemplateModel.NAME, templateIds);
        Map<Integer, String> hostNames = names(HostModel.class, HostModel.ID, HostModel.NAME, hostIds);
        Map<Integer, Row> serverRows = new LinkedHashMap<>();
        if (!serverIds.isEmpty()) {
            for (Row row : Models.get(DatabaseEngineModel.class).find()
                    .where(DatabaseEngineModel.ID.in(new ArrayList<>(serverIds)))
                    .orderBy(DatabaseEngineModel.NAME, SortOrder.ASC).all()) {
                serverRows.put(row.get(DatabaseEngineModel.ID), row);
            }
        }
        Map<Integer, String> serverNames = new LinkedHashMap<>();
        serverRows.forEach((id, row) -> serverNames.put(id, String.valueOf((Object) row.get(DatabaseEngineModel.NAME))));
        Map<String, String> buckets = new LinkedHashMap<>();
        for (Row project : projects) {
            if (project.get(ProjectModel.GROUP_ID) != null) {
                buckets.put(String.valueOf((Object) project.get(ProjectModel.ID)),
                    OwnerBudget.INSTANCES.bucketOf(HohenheimAccess.packSubjects(Projects.ownerSubjectsOf(project))));
            }
        }
        Map<String, @Nullable Integer> limits = OwnerBudget.INSTANCES.limitsIn(buckets.values());
        Map<String, Row> overrides = OwnerQuota.overrideRowsOf(OwnerBudget.INSTANCES.prefix(), buckets.values());
        for (Row project : projects) {
            UUID group = project.get(ProjectModel.GROUP_ID);
            if (group == null) {
                continue;
            }
            String key = String.valueOf((Object) project.get(ProjectModel.ID));
            ProjectAllowances.Allowance allowance = Objects.requireNonNull(allowances.get(group));
            List<RecordReadLines.Line> said = new ArrayList<>();
            said.add(new RecordReadLines.Line("may use templates", listed(allowance.templates(), templateNames,
                access)));
            said.add(new RecordReadLines.Line("places new apps on", listed(allowance.hosts(), hostNames, access)));
            said.add(new RecordReadLines.Line("may make databases",
                allowance.databases().switchedOn() ? "yes" : "no"));
            said.add(new RecordReadLines.Line("makes databases on",
                listed(allowance.databases().servers(), serverNames, access)));
            said.add(new RecordReadLines.Line("new databases go to",
                goesTo(project, allowance.databases(), serverRows, access)));
            said.add(new RecordReadLines.Line("a database may get a server of its own",
                allowance.databases().ownServers() ? "yes" : "no"));
            Integer apps = limits.get(buckets.get(key));
            said.add(new RecordReadLines.Line("apps at most", apps == null ? "no limit" : String.valueOf(apps)));
            Row override = overrides.get(buckets.get(key));
            Integer ceiling = override == null ? null : override.get(InstanceQuotaModel.MAX_APP_MEMORY_MB);
            said.add(new RecordReadLines.Line("one app's memory at most",
                ceiling == null ? "no limit" : ceiling + " MB"));
            lines.put(key, said);
        }
        return lines;
    }

    /**
     * Where each kind's new databases go, as the panel's pick shows it and the create puts them (Offer.defaultOf): the
     * effective default of every kind the project has a server of, and whether it was chosen or follows by itself.
     *
     * @param servers the allowed servers' rows by id, in name order
     */
    private static @NonNull String goesTo(@NonNull Row project, ProjectAllowances.@NonNull Databases databases,
                                          @NonNull Map<Integer, Row> servers, @NonNull AccessContext access) {
        List<Row> allowed = new ArrayList<>();
        for (Integer id : databases.servers()) {
            Row server = servers.get(id);
            if (server != null) allowed.add(server);
        }
        allowed.sort(Comparator.comparing(row -> String.valueOf((Object) row.get(DatabaseEngineModel.NAME))));
        ProjectAllowances.Offer offer = new ProjectAllowances.Offer(project, allowed, databases);
        List<String> said = new ArrayList<>();
        for (ManagedDatabase.Engine kind : SHARED_KINDS) {
            Row server = offer.defaultOf(kind.token());
            if (server == null) continue;
            String how = databases.defaults().contains(server.get(DatabaseEngineModel.ID)) ? "chosen"
                : ProjectAllowances.reserved(server) ? "the project's own"
                : offer.ofKind(kind.token()).size() == 1 ? "the only one" : "the first";
            said.add(server.get(DatabaseEngineModel.NAME) + " ("
                + access.text(CmsSupport.enumValueLabel(DatabaseEngineModel.ENGINE, kind.token())) + ", " + how + ")");
        }
        return said.isEmpty() ? access.text(HohenheimMicrocopy.PROJECT.of("allowance_none")) : String.join(", ", said);
    }

    private static @NonNull String listed(@NonNull Set<Integer> ids, @NonNull Map<Integer, String> names,
                                          @NonNull AccessContext access) {
        if (ids.isEmpty()) {
            return access.text(HohenheimMicrocopy.PROJECT.of("allowance_none"));
        }
        List<String> said = new ArrayList<>();
        for (Integer id : ids) {
            said.add(names.getOrDefault(id, "#" + id));
        }
        return String.join(", ", said);
    }

    private static @NonNull Map<Integer, String> names(@NonNull Class<? extends Model> model,
                                                       @NonNull Field<Integer, ?> id, @NonNull Field<String, ?> name,
                                                       @NonNull Set<Integer> ids) {
        Map<Integer, String> names = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return names;
        }
        for (Row row : Models.get(model).find().where(id.in(new ArrayList<>(ids))).all()) {
            names.put(row.get(id), String.valueOf((Object) row.get(name)));
        }
        return names;
    }
}
