package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.database.DatabaseWrites;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.resource.ResourceFieldBinding;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldAccess;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodeOperations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The /manage twin's "New database" (board FO135 New-Database): its name beside the app that uses it, its kind beside
 * where it goes, each offered only as far as what the caller may make allows ({@link ProjectAllowances}): one allowed
 * database server is no question but a line under the kind saying where it goes, two are one pick opened on the
 * default, and a project allowing servers of their own adds where it lives and the memory it takes of the project's.
 *
 * AIDEV-NOTE: what is not allowed is not shown, and what is shown is what the funnel accepts: every option is read
 * from the same offer TenantDatabases.allocate judges with (ProjectAllowances.databasePlace), so a kind the project
 * cannot make and a server another project owns are neither an option nor accepted, by form or by tool. A caller
 * allocating by his own permission is bound by no project and keeps the plain form: a name and a kind, on the host's
 * general server.
 *
 * AIDEV-NOTE: the kind's band describes its choice below it (Select.describesChoiceBelow), which takes the help's
 * place, so every kind's description starts with the help's "Cannot be changed afterwards".
 *
 * AIDEV-NOTE: the operator's create of a database for a project goes through the same funnel
 * ({@link #createAsOperator}), so a database an administrator makes for a project is that project's exactly as one its
 * people make; until 2026-11-29 the operator's form had no project and its tool refused one. What the funnel derives
 * for a project's database is {@link #PROJECT_DERIVED}, which the operator's form asks only while no project is chosen
 * ({@link #askedWithoutProject}), so the form never shows it and a tool naming it beside a project is refused by name
 * (PanelRecordWrites.requireApplies).
 *
 * AIDEV-NOTE: the name, the kind, where it lives and the app using it are ONE declaration each
 * ({@link #nameEntry}, {@link #kindEntry}, {@link #whereEntry}, {@link #usedByEntry}), in a person's words, on both the
 * twin's form and the operator's; the operator's field help speaks of containers and volumes.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class DatabaseCreateChoices {

    private static final String KIND = DatabaseModel.ENGINE.getName();
    private static final String SERVER = DatabaseRecordWrites.DATABASE_SERVER.getName();
    private static final String WHERE = DatabaseModel.PLACEMENT.getName();
    private static final String MEMORY = DatabaseModel.MEMORY_LIMIT_MB.getName();

    private DatabaseCreateChoices() {
    }

    /**
     * What the funnel derives for a project's database (its database name, user, password and image), or gives a
     * project's database no part of (a tmpfs, a CPU ceiling, a storage of its own and a number of dumps kept): the
     * operator's form asks these only while no project is chosen.
     */
    static final List<Field<?, ?>> PROJECT_DERIVED = List.of(DatabaseModel.DB_NAME, DatabaseModel.DB_USER,
        DatabaseModel.DB_PASSWORD, DatabaseModel.IMAGE, DatabaseModel.EPHEMERAL, DatabaseModel.CPU_LIMIT,
        DatabaseModel.BACKUP_TARGET_ID, DatabaseModel.DUMPS_KEPT);

    /** @return the form, each of {@link #PROJECT_DERIVED} shown only while its project entry holds none */
    static FormSpec.@NonNull Builder askedWithoutProject(FormSpec.@NonNull Builder form) {
        for (Field<?, ?> derived : PROJECT_DERIVED) {
            form.showWhenEmpty(derived.getInputName(), DatabaseRecordWrites.PROJECT.getInputName());
        }
        return form;
    }

    /** @return the name, with what it may hold in a person's words */
    static @NonNull Plain nameEntry() {
        // Its help says what a new name may hold; a stored database's name is a fact, its page says no rule of it.
        return Plain.of(DatabaseModel.NAME).withHelp(record -> record == null
            ? HohenheimMicrocopy.DATABASE.of("name_help") : Microcopy.literal(""));
    }

    /** @return the app it is used by, attached as it is made ({@link #made}) */
    static @NonNull Select<Integer> usedByEntry() {
        return Select.of(DatabaseRecordWrites.USED_BY).options(OptionSource.dynamic(DatabaseCreateChoices::apps))
            .clearable(true).build();
    }

    /** @return the kind, as segments whose choice says below it that it cannot be changed afterwards */
    static @NonNull Select<String> kindEntry() {
        return Select.of(DatabaseModel.ENGINE).options(OptionSource.dynamic(DatabaseCreateChoices::kinds))
            .presentation(Select.Presentation.SEGMENTS).describesChoiceBelow().build();
    }

    /** @return where it lives, as cards; no help of its own on screen: its choices say it */
    static @NonNull Select<String> whereEntry() {
        return Select.of(DatabaseModel.PLACEMENT).options(OptionSource.dynamic(DatabaseCreateChoices::wheres))
            .presentation(Select.Presentation.CARDS).help(record -> Microcopy.literal("")).build();
    }

    /**
     * The operator's pick of a shared database's server: every database server, each offered beside its kind and
     * opened on once the project chosen beside it has it as its default of that kind (S1 9), so the pick shows where
     * a blank write puts the database: the same Offer.defaultOf ProjectAllowances.databasePlace places it by.
     *
     * @return the pick
     */
    static @NonNull Select<Integer> operatorServerEntry() {
        return Select.of(DatabaseModel.ENGINE_ID).options(OptionSource.dynamic(DatabaseCreateChoices::everyServer))
            .build();
    }

    /** @return every database server by name, offered beside its kind, opened on beside the projects it is default of */
    private static @NonNull List<FieldOption<Integer>> everyServer(@NonNull EditContext context) {
        List<Row> servers = Models.get(DatabaseEngineModel.class).find()
            .orderBy(DatabaseEngineModel.NAME, SortOrder.ASC).all();
        Map<Integer, List<String>> preferring = new LinkedHashMap<>();
        ProjectAllowances.offersOf(Projects.visibleTo(context.accessContext()), servers).forEach((project, offer) -> {
            for (String kind : offer.kinds()) {
                Row chosen = offer.defaultOf(kind);
                if (chosen == null) continue;
                preferring.computeIfAbsent(chosen.get(DatabaseEngineModel.ID), ignored -> new ArrayList<>())
                    .add(String.valueOf(project));
            }
        });
        List<FieldOption<Integer>> options = new ArrayList<>();
        for (Row server : servers) {
            Integer id = server.get(DatabaseEngineModel.ID);
            FieldOption<Integer> option = FieldOption.of(id,
                    Microcopy.literal(String.valueOf((Object) server.get(DatabaseEngineModel.NAME))))
                .offeredWhen(KIND, String.valueOf((Object) server.get(DatabaseEngineModel.ENGINE)));
            List<String> projects = preferring.get(id);
            options.add(projects == null ? option
                : option.preferredWhen(DatabaseRecordWrites.PROJECT.getName(), projects.toArray(String[]::new)));
        }
        return options;
    }

    /** @return the twin's create form */
    static @NonNull FormSpec form(@NonNull Microcopy title) {
        return FormSpec.builder()
            .createTitle(title)
            .add(nameEntry())
            .add(usedByEntry())
            .add(kindEntry())
            // Opened on the project's default of the kind (defaults), never cleared, so no clear (x): blank would mean
            // that same default. A Select is clearable unless it says otherwise.
            .add(Select.of(DatabaseRecordWrites.DATABASE_SERVER)
                .options(OptionSource.dynamic(DatabaseCreateChoices::servers))
                .judgedBySibling(KIND, (context, kind, server) -> kind.equals(kindOf(context, server)) ? null
                    : HohenheimMicrocopy.DATABASE.of("server_other_kind"))
                .contextHelp(DatabaseCreateChoices::serverHelp)
                .clearable(false)
                .build())
            .add(whereEntry())
            .add(Plain.of(DatabaseModel.MEMORY_LIMIT_MB).withContextHelp(DatabaseCreateChoices::memoryHelp))
            .add(Select.of(DatabaseRecordWrites.PROJECT).options(OptionSource.dynamic(DatabaseCreateChoices::projects))
                .clearable(true).build())
            // The board's two lines: the name beside the app that uses it, the kind beside where it goes.
            .row(DatabaseModel.NAME.getName(), DatabaseRecordWrites.USED_BY.getName())
            .row(KIND, SERVER)
            .showWhen(MEMORY, WHERE, DatabaseModel.PLACEMENT_DEDICATED)
            // A server of its own goes on no shared server: the pick leaves with the shared choice, posting nothing a
            // dedicated database would be refused for (database_own_server_and_server).
            .showWhen(SERVER, WHERE, DatabaseModel.PLACEMENT_SHARED)
            .build();
    }

    /**
     * @return what the form shows to whom: the app and the project only where there is one to pick, the server only
     *         where a kind has two, where it lives and its memory only where a server of its own is allowed
     */
    static @NonNull List<ResourceFieldBinding> bindings() {
        return List.of(
            ResourceFieldBinding.of(DatabaseRecordWrites.USED_BY.getName(),
                FieldAccess.when(ctx -> !offersOf(ctx).isEmpty())),
            ResourceFieldBinding.of(SERVER, FieldAccess.when(ctx -> {
                for (ProjectAllowances.Offer offer : offersOf(ctx)) {
                    for (String kind : offer.kinds()) {
                        if (offer.ofKind(kind).size() > 1) return true;
                    }
                }
                return false;
            })),
            ResourceFieldBinding.of(WHERE,
                FieldAccess.when(ctx -> offersOf(ctx).stream().anyMatch(offer -> offer.databases().ownServers()))),
            ResourceFieldBinding.of(MEMORY,
                FieldAccess.when(ctx -> offersOf(ctx).stream().anyMatch(offer -> offer.databases().ownServers()))),
            ResourceFieldBinding.of(DatabaseRecordWrites.PROJECT.getName(),
                FieldAccess.when(ctx -> Projects.doorProjectId(ctx) == null && !offersOf(ctx).isEmpty())));
    }

    /**
     * @return the create's defaults: a shared database of the first kind offered, at a project's address the first
     *         kind it has several servers of, its pick opened on the project's default of it (board New-Database-Two)
     */
    static @NonNull Map<String, Object> defaults(@NonNull FormSpec form, @NonNull AccessContext access) {
        Map<String, Object> values = new LinkedHashMap<>(form.defaultValues());
        values.put(WHERE, DatabaseModel.PLACEMENT_SHARED);
        List<FieldOption<String>> kinds = kinds(EditContext.of(access));
        if (kinds.isEmpty()) {
            return values;
        }
        values.put(KIND, kinds.getFirst().value());
        List<ProjectAllowances.Offer> offers = offersOf(access);
        for (FieldOption<String> kind : offers.size() == 1 ? kinds : List.<FieldOption<String>>of()) {
            ProjectAllowances.Offer offer = offers.getFirst();
            Row chosen = offer.ofKind(kind.value()).size() > 1 ? offer.defaultOf(kind.value()) : null;
            if (chosen != null) {
                values.put(KIND, kind.value());
                values.put(SERVER, chosen.get(DatabaseEngineModel.ID));
                break;
            }
        }
        return values;
    }

    /**
     * Makes the database the form asks for through the one allocation funnel, then attaches it to the app picked
     * ({@link #made}).
     *
     * AIDEV-NOTE: a server running another kind than the one chosen is never one the caller picked, since a posted
     * pick is judged by the kind (judgedBySibling) as it is coerced: it is the create defaults' pick, opened on the
     * default of THEIR kind, which a create of another kind leaves out. Until 2026-11-29 it refused a project's Redis
     * database by tool as on an unknown server the call never named.
     *
     * @return the new database's id
     */
    static @NonNull Object create(@NonNull AccessContext access, @NonNull Map<String, Object> written) {
        Map<String, Object> values = carried(written);
        Integer server = number(values.get(SERVER));
        String kind = server == null ? null : kindOf(EditContext.of(access), server);
        Integer picked = kind != null && !kind.equals(String.valueOf(values.get(KIND))) ? null : server;
        return made(access, values, () -> allocated(access, values, picked, null));
    }

    /**
     * @return the entries a create's write carries, an absent one reading as none: a create starts from nothing, and
     *         the write itself refuses a read of an entry it does not carry on a debug server (CoercedWrite)
     */
    private static @NonNull Map<String, Object> carried(@NonNull Map<String, Object> written) {
        return new LinkedHashMap<>(written);
    }

    /**
     * The operator's create: made for the project it names as the twin's create is, through the one allocation
     * funnel, on the database server its pick names (the record's engine column) and the host it names, else the host
     * of the server it lands on; without a project, as the operator's own record. Either is attached to the app picked
     * as the twin's is ({@link #made}). Beside a project the form takes none of {@link #PROJECT_DERIVED}
     * ({@link #askedWithoutProject}).
     *
     * @return the new database's id
     * @throws Violations the funnel's refusals
     */
    static @NonNull Object createAsOperator(@NonNull AccessContext access, @NonNull Map<String, Object> written) {
        Map<String, Object> values = carried(written);
        if (number(values.get(DatabaseRecordWrites.PROJECT.getName())) == null) {
            return made(access, values, () -> DatabaseWrites.create(values));
        }
        return made(access, values, () -> allocated(access, values,
            number(values.get(DatabaseModel.ENGINE_ID.getName())), number(values.get(DatabaseModel.HOST_ID.getName()))));
    }

    /**
     * @param server the database server picked, null for the default
     * @param host   the host named, null for the one of the server it lands on, else where it is placed
     * @return the new database's id
     */
    private static @NonNull Object allocated(@NonNull AccessContext access, @NonNull Map<String, Object> values,
                                             @Nullable Integer server, @Nullable Integer host) {
        Object where = values.get(WHERE);
        return TenantDatabases.allocate(access, new TenantDatabases.Request(values.get(DatabaseModel.NAME.getName()),
            values.get(KIND), server, where == null || String.valueOf(where).isBlank() ? null
                : DatabaseModel.PLACEMENT_DEDICATED.equals(where),
            number(values.get(MEMORY)), number(values.get(DatabaseRecordWrites.PROJECT.getName())), host))
            .get(DatabaseModel.ID);
    }

    /**
     * THE create of either panel with the app it is used by: the app is judged before the database is made, then
     * attached to it through the attachment's own write, in the same transaction.
     *
     * @param create makes the database and answers its id
     * @return the new database's id
     * @throws Violations {@code database_used_by_unknown} for an app the caller may not configure
     */
    private static @NonNull Object made(@NonNull AccessContext access, @NonNull Map<String, Object> values,
                                        @NonNull Supplier<Object> create) {
        Integer app = number(values.get(DatabaseRecordWrites.USED_BY.getName()));
        if (app != null && !access.hasCapability(InstanceModel.MODEL_ID, app, HohenheimCapabilities.CONFIG)) {
            throw Violations.ofField(DatabaseRecordWrites.USED_BY.getName(), app,
                HohenheimMicrocopy.VIOLATIONS.of("database_used_by_unknown"));
        }
        Object database = create.get();
        if (app != null) {
            Row link = Models.get(InstanceDatabaseModel.class).createEmptyRow();
            link.set(InstanceDatabaseModel.INSTANCE_ID, app);
            link.set(InstanceDatabaseModel.DATABASE_ID, number(database));
            Models.get(InstanceDatabaseModel.class).save(link);
        }
        return database;
    }

    /** @return what the caller may make databases in when a project binds him (ProjectAllowances.offersTo) */
    private static @NonNull List<ProjectAllowances.Offer> offersOf(@NonNull AccessContext ctx) {
        return ProjectAllowances.offersTo(ctx, TenantDatabases.DATABASES_CREATE);
    }

    /** @return the ids of the database servers the caller may make databases on, as the form offers them */
    static @NonNull Set<Integer> offeredServers(@NonNull AccessContext ctx) {
        Set<Integer> ids = new LinkedHashSet<>();
        for (ProjectAllowances.Offer offer : offersOf(ctx)) {
            for (Row server : offer.servers()) ids.add(server.get(DatabaseEngineModel.ID));
        }
        return ids;
    }

    /** The read line naming the project a database server is the default of. */
    static final String DEFAULT_FOR = "default_for";

    /**
     * What a list or read of database servers tells the caller beside each one's name and kind: the project of his
     * whose new databases of its kind go to it unless another is picked, by code and name ({@link #defaults}' pick).
     *
     * @return per server key it is the default of a project of the caller's, those projects
     */
    static @NonNull Map<String, List<RecordReadLines.Line>> defaultsSaid(@NonNull Collection<String> keys,
                                                                        @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        List<ProjectAllowances.Offer> offers = offersOf(access);
        List<String> projects = new ArrayList<>();
        for (ProjectAllowances.Offer offer : offers) {
            projects.add(String.valueOf((Object) offer.project().get(ProjectModel.ID)));
        }
        Map<String, String> named = projects.isEmpty() ? Map.of()
            : RecordCodeOperations.referencedNames(ProjectModel.MODEL_ID, projects, access);
        for (ProjectAllowances.Offer offer : offers) {
            String project = String.valueOf((Object) offer.project().get(ProjectModel.ID));
            for (String kind : offer.kinds()) {
                Row chosen = offer.defaultOf(kind);
                String key = chosen == null ? null : String.valueOf((Object) chosen.get(DatabaseEngineModel.ID));
                if (key == null || !keys.contains(key)) continue;
                lines.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new RecordReadLines.Line(DEFAULT_FOR,
                    named.getOrDefault(project, String.valueOf((Object) offer.project().get(ProjectModel.NAME)))));
            }
        }
        return lines;
    }

    /**
     * @return the kinds offered, each saying it cannot be changed afterwards and, at a project's address, where a
     *         database of it goes when nothing else on the form asks it; every kind for a caller no project binds
     */
    private static @NonNull List<FieldOption<String>> kinds(@NonNull EditContext context) {
        List<ProjectAllowances.Offer> offers = offersOf(context.accessContext());
        Set<String> kinds = new LinkedHashSet<>();
        if (offers.isEmpty()) {
            kinds.addAll(DatabaseModel.ENGINE.getValues().keySet());
        }
        for (ProjectAllowances.Offer offer : offers) kinds.addAll(offer.kinds());
        Microcopy fixed = HohenheimMicrocopy.DATABASE.of("kind_fixed");
        List<FieldOption<String>> options = new ArrayList<>();
        for (String kind : kinds) {
            Microcopy label = CmsSupport.enumValueLabel(DatabaseModel.ENGINE, kind);
            Microcopy where = offers.size() == 1 ? whereItGoes(offers.getFirst(), kind, label) : null;
            options.add(FieldOption.of(kind, label).withDescription(where == null ? fixed
                : HohenheimMicrocopy.DATABASE.of("kind_fixed_where").withArg("fixed", fixed).withArg("where", where)));
        }
        return options;
    }

    /**
     * @return where a database of the kind goes in the project, said only where no other question on the form says
     *         it: its one server; null where the pick or where it lives asks it, a kind that lives on no shared server
     *         (Redis) included, whose one "On a server of its own" says it (S2.12: it was said twice)
     */
    private static @Nullable Microcopy whereItGoes(ProjectAllowances.@NonNull Offer offer, @NonNull String kind,
                                                   @NonNull Microcopy label) {
        List<Row> servers = offer.ofKind(kind);
        String project = String.valueOf((Object) offer.project().get(ProjectModel.NAME));
        if (servers.isEmpty()) {
            return null;
        }
        if (servers.size() > 1 || offer.databases().ownServers()) {
            return null;
        }
        return HohenheimMicrocopy.DATABASE.of("goes_on").withArg("project", project).withArg("kind", label)
            .withArg("server", String.valueOf((Object) servers.getFirst().get(DatabaseEngineModel.NAME)));
    }

    /** @return the allowed servers of every kind that has several, by name, each in its kind's group */
    private static @NonNull List<FieldOption<Integer>> servers(@NonNull EditContext context) {
        List<FieldOption<Integer>> options = new ArrayList<>();
        Set<Integer> seen = new LinkedHashSet<>();
        for (ProjectAllowances.Offer offer : offersOf(context.accessContext())) {
            for (Row server : offer.servers()) {
                Integer id = server.get(DatabaseEngineModel.ID);
                String kind = String.valueOf((Object) server.get(DatabaseEngineModel.ENGINE));
                if (offer.ofKind(kind).size() < 2 || !seen.add(id)) continue;
                options.add(FieldOption.of(id, Microcopy.literal(String.valueOf((Object) server.get(
                        DatabaseEngineModel.NAME))))
                    .inGroup(CmsSupport.enumValueLabel(DatabaseEngineModel.ENGINE, kind)));
            }
        }
        return options;
    }

    /** @return the kind an offered server runs, null for one not offered */
    private static @Nullable String kindOf(@NonNull EditContext context, @NonNull Integer server) {
        for (ProjectAllowances.Offer offer : offersOf(context.accessContext())) {
            Row row = offer.server(server);
            if (row != null) return row.get(DatabaseEngineModel.ENGINE);
        }
        return null;
    }

    /** @return the pick's line at a project's address: how many it has of the kind, and where new ones go */
    private static @Nullable Microcopy serverHelp(@NonNull EditContext context) {
        List<ProjectAllowances.Offer> offers = offersOf(context.accessContext());
        if (offers.size() != 1) {
            return null;
        }
        ProjectAllowances.Offer offer = offers.getFirst();
        for (String kind : offer.kinds()) {
            List<Row> servers = offer.ofKind(kind);
            Row chosen = offer.defaultOf(kind);
            if (servers.size() > 1 && chosen != null) {
                return HohenheimMicrocopy.DATABASE.of("goes_on_default")
                    .withArg("project", String.valueOf((Object) offer.project().get(ProjectModel.NAME)))
                    .withArg("kind", CmsSupport.enumValueLabel(DatabaseModel.ENGINE, kind))
                    .withArg("count", servers.size())
                    .withArg("server", String.valueOf((Object) chosen.get(DatabaseEngineModel.NAME)));
            }
        }
        return null;
    }

    /**
     * @return where it lives: on the kind's one server by its name ("On mysql-minecraft"), beside the project's other
     *         databases, or on a server of its own taking its memory; each shared choice offered only beside the kinds
     *         it is true for, so a kind no shared server holds (Redis) offers its own server alone; a caller no project
     *         binds (the operator) is offered both by their names alone, no project's memory being taken. On a stored
     *         database it is the one place it lives, as a fact ({@link #livesOn}), never the create's question.
     */
    private static @NonNull List<FieldOption<String>> wheres(@NonNull EditContext context) {
        List<ProjectAllowances.Offer> offers = offersOf(context.accessContext());
        if (context.record() instanceof Row database && database.get(DatabaseModel.ID) != null) {
            return List.of(livesOn(database, offers));
        }
        List<FieldOption<String>> options = new ArrayList<>();
        if (offers.isEmpty()) {
            options.add(FieldOption.of(DatabaseModel.PLACEMENT_SHARED, HohenheimMicrocopy.DATABASE.of("lives_shared")));
            options.add(FieldOption.of(DatabaseModel.PLACEMENT_DEDICATED, HohenheimMicrocopy.DATABASE.of("lives_own")));
            return options;
        }
        String project = offers.size() == 1 ? String.valueOf((Object) offers.getFirst().project().get(
            ProjectModel.NAME)) : "";
        Microcopy beside = HohenheimMicrocopy.DATABASE.of("lives_shared_hint").withArg("project", project);
        // Per kind the servers it may go on, by name; one server is named, several are the pick's to name.
        Map<String, Set<String>> named = new LinkedHashMap<>();
        for (ProjectAllowances.Offer offer : offers) {
            for (String kind : offer.kinds()) {
                for (Row server : offer.ofKind(kind)) {
                    named.computeIfAbsent(kind, ignored -> new LinkedHashSet<>())
                        .add(String.valueOf((Object) server.get(DatabaseEngineModel.NAME)));
                }
            }
        }
        List<String> several = new ArrayList<>();
        named.forEach((kind, servers) -> {
            if (servers.size() == 1) {
                options.add(FieldOption.of(DatabaseModel.PLACEMENT_SHARED, HohenheimMicrocopy.DATABASE.of("lives_on")
                        .withArg("server", servers.iterator().next()))
                    .withDescription(beside).offeredWhen(KIND, kind));
            } else {
                several.add(kind);
            }
        });
        if (!several.isEmpty()) {
            options.add(FieldOption.of(DatabaseModel.PLACEMENT_SHARED, HohenheimMicrocopy.DATABASE.of("lives_shared"))
                .withDescription(beside).offeredWhen(KIND, several.toArray(String[]::new)));
        }
        options.add(FieldOption.of(DatabaseModel.PLACEMENT_DEDICATED, HohenheimMicrocopy.DATABASE.of("lives_own"))
            .withDescription(HohenheimMicrocopy.DATABASE.of("lives_own_hint").withArg("project", project)));
        return options;
    }

    /**
     * @return where a stored database lives: a server of its own, or the shared server it is on, by name where the
     *         reader may make databases on that server, else unnamed (a server's name is no tenant's to learn from his
     *         own database)
     */
    private static @NonNull FieldOption<String> livesOn(@NonNull Row database,
                                                        @NonNull List<ProjectAllowances.Offer> offers) {
        if (!DatabaseModel.isShared(database)) {
            return FieldOption.of(DatabaseModel.PLACEMENT_DEDICATED, HohenheimMicrocopy.DATABASE.of("lives_own"));
        }
        Integer server = database.get(DatabaseModel.ENGINE_ID);
        Row named = null;
        for (ProjectAllowances.Offer offer : offers) {
            named = named != null ? named : offer.server(server);
        }
        return FieldOption.of(DatabaseModel.PLACEMENT_SHARED, named == null
            ? HohenheimMicrocopy.DATABASE.of("lives_shared")
            : HohenheimMicrocopy.DATABASE.of("lives_on")
                .withArg("server", String.valueOf((Object) named.get(DatabaseEngineModel.NAME))));
    }

    /**
     * @return the memory's line at a project's address: how much of the project's is left, or that it has no limit,
     *         and that left blank it gets what its kind needs (board New-Database-Own)
     */
    private static @Nullable Microcopy memoryHelp(@NonNull EditContext context) {
        List<ProjectAllowances.Offer> offers = offersOf(context.accessContext());
        if (offers.size() != 1) {
            return null;
        }
        Row project = offers.getFirst().project();
        Microcopy lead = ProjectAllowanceParts.memoryLead(project);
        return HohenheimMicrocopy.DATABASE.of("memory_help").withArg("lead", lead != null ? lead
            : HohenheimMicrocopy.DATABASE.of("memory_project_unlimited")
                .withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME))));
    }

    /**
     * @return the apps a new database may be attached to, by name: every app for an administrator, else those of the
     *         offers' projects the caller may configure
     */
    static @NonNull List<FieldOption<Integer>> apps(@NonNull EditContext context) {
        AccessContext access = context.accessContext();
        var query = Models.get(InstanceModel.class).find();
        if (!HohenheimAccess.isAdmin(access)) {
            List<UUID> groups = new ArrayList<>();
            for (ProjectAllowances.Offer offer : offersOf(access)) {
                groups.add(offer.project().get(ProjectModel.GROUP_ID));
            }
            List<Object> ids = new ArrayList<>();
            if (!groups.isEmpty()) {
                RecordGrants.liveAllowsHeldBy(GrantSubjectType.GROUP, groups).forEach((group, rows) ->
                    ids.addAll(Projects.managedIds(rows, InstanceModel.MODEL_ID)));
            }
            List<Integer> numbers = new ArrayList<>();
            for (Object id : ids) {
                Integer number = number(id);
                if (number != null) numbers.add(number);
            }
            if (numbers.isEmpty()) {
                return List.of();
            }
            query.where(InstanceModel.ID.in(numbers));
        }
        List<FieldOption<Integer>> options = new ArrayList<>();
        for (Row app : query.orderBy(InstanceModel.NAME, SortOrder.ASC).all()) {
            Integer id = app.get(InstanceModel.ID);
            if (access.hasCapability(InstanceModel.MODEL_ID, id, HohenheimCapabilities.CONFIG)) {
                options.add(FieldOption.of(id, Microcopy.literal(String.valueOf((Object) app.get(InstanceModel.NAME)))));
            }
        }
        return options;
    }

    /** @return the projects a database may be made into away from a project's address */
    private static @NonNull List<FieldOption<Integer>> projects(@NonNull EditContext context) {
        List<Row> projects = new ArrayList<>();
        for (ProjectAllowances.Offer offer : offersOf(context.accessContext())) projects.add(offer.project());
        return Projects.optionsOf(projects, id -> id);
    }

    private static @Nullable Integer number(@Nullable Object value) {
        if (value instanceof Number number) return number.intValue();
        try {
            return value == null || String.valueOf(value).isBlank() ? null : Integer.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }
}
