package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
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
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The /manage twin's "New database" (board FO135 New-Database): its name, the app that uses it, its kind, and where it
 * goes, each offered only as far as what the caller may make allows ({@link ProjectAllowances}): one allowed database
 * server is no question but a line under the kind saying where it goes, two are one pick opened on the default, and a
 * project allowing servers of their own adds where it lives and the memory it takes of the project's.
 *
 * AIDEV-NOTE: what is not allowed is not shown, and what is shown is what the funnel accepts: every option is read
 * from the same offer TenantDatabases.allocate judges with (ProjectAllowances.databasePlace), so a server another
 * project owns is neither an option nor accepted, by form or by tool. A caller allocating by his own permission is
 * bound by no project and keeps the plain form: a name and a kind, on the host's general server.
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

    /** @return the twin's create form */
    static @NonNull FormSpec form(@NonNull Microcopy title) {
        return FormSpec.builder()
            .createTitle(title)
            .add(DatabaseModel.NAME)
            .add(Select.of(DatabaseRecordWrites.USED_BY).options(OptionSource.dynamic(DatabaseCreateChoices::apps))
                .clearable(true).build())
            .add(Select.of(DatabaseModel.ENGINE).options(OptionSource.dynamic(DatabaseCreateChoices::kinds))
                .presentation(Select.Presentation.SEGMENTS).describesChoiceBelow().build())
            .add(Select.of(DatabaseRecordWrites.DATABASE_SERVER)
                .options(OptionSource.dynamic(DatabaseCreateChoices::servers))
                .clearable(true)
                .judgedBySibling(KIND, (context, kind, server) -> kind.equals(kindOf(context, server)) ? null
                    : HohenheimMicrocopy.DATABASE.of("server_other_kind"))
                .contextHelp(DatabaseCreateChoices::serverHelp)
                .build())
            .add(Select.of(DatabaseModel.PLACEMENT).options(OptionSource.dynamic(DatabaseCreateChoices::wheres))
                .presentation(Select.Presentation.CARDS).build())
            .add(DatabaseModel.MEMORY_LIMIT_MB)
            .add(Select.of(DatabaseRecordWrites.PROJECT).options(OptionSource.dynamic(DatabaseCreateChoices::projects))
                .clearable(true).build())
            .showWhen(MEMORY, WHERE, DatabaseModel.PLACEMENT_DEDICATED)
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

    /** @return the create's defaults: a shared database, of the first kind offered */
    static @NonNull Map<String, Object> defaults(@NonNull FormSpec form, @NonNull AccessContext access) {
        Map<String, Object> values = new LinkedHashMap<>(form.defaultValues());
        values.put(WHERE, DatabaseModel.PLACEMENT_SHARED);
        List<FieldOption<String>> kinds = kinds(EditContext.of(access));
        if (!kinds.isEmpty()) values.put(KIND, kinds.getFirst().value());
        return values;
    }

    /**
     * Makes the database the form asks for through the one allocation funnel, then attaches it to the app picked
     * through the attachment's own write, in the same transaction.
     *
     * @return the new database's id
     */
    static @NonNull Object create(@NonNull AccessContext access, @NonNull Map<String, Object> values) {
        Row database = TenantDatabases.allocate(access, new TenantDatabases.Request(values.get(DatabaseModel.NAME.getName()),
            values.get(KIND), number(values.get(SERVER)), DatabaseModel.PLACEMENT_DEDICATED.equals(values.get(WHERE)),
            number(values.get(MEMORY)), number(values.get(DatabaseRecordWrites.PROJECT.getName()))));
        Integer app = number(values.get(DatabaseRecordWrites.USED_BY.getName()));
        if (app != null) {
            if (!access.hasCapability(InstanceModel.MODEL_ID, app, HohenheimCapabilities.CONFIG)) {
                throw Violations.ofField(DatabaseRecordWrites.USED_BY.getName(), app,
                    HohenheimMicrocopy.VIOLATIONS.of("database_used_by_unknown"));
            }
            Row link = Models.get(InstanceDatabaseModel.class).createEmptyRow();
            link.set(InstanceDatabaseModel.INSTANCE_ID, app);
            link.set(InstanceDatabaseModel.DATABASE_ID, database.get(DatabaseModel.ID));
            Models.get(InstanceDatabaseModel.class).save(link);
        }
        return database.get(DatabaseModel.ID);
    }

    /** @return what the caller may make databases in when a project binds him (ProjectAllowances.offersTo) */
    private static @NonNull List<ProjectAllowances.Offer> offersOf(@NonNull AccessContext ctx) {
        return ProjectAllowances.offersTo(ctx, TenantDatabases.DATABASES_CREATE);
    }

    /**
     * @return the kinds offered, each saying where a database of it goes at a project's address: on its one server,
     *         or the project's default among several; every kind for a caller no project binds
     */
    private static @NonNull List<FieldOption<String>> kinds(@NonNull EditContext context) {
        List<ProjectAllowances.Offer> offers = offersOf(context.accessContext());
        Set<String> kinds = new LinkedHashSet<>();
        if (offers.isEmpty()) {
            kinds.addAll(DatabaseModel.ENGINE.getValues().keySet());
        }
        for (ProjectAllowances.Offer offer : offers) kinds.addAll(offer.kinds());
        List<FieldOption<String>> options = new ArrayList<>();
        for (String kind : kinds) {
            Microcopy label = CmsSupport.enumValueLabel(DatabaseModel.ENGINE, kind);
            options.add(FieldOption.of(kind, label)
                .withDescription(offers.size() == 1 ? whereItGoes(offers.getFirst(), kind, label) : null));
        }
        return options;
    }

    /** @return where a database of the kind goes in the project: its one server, its default of several, its own */
    private static @Nullable Microcopy whereItGoes(ProjectAllowances.@NonNull Offer offer, @NonNull String kind,
                                                   @NonNull Microcopy label) {
        List<Row> servers = offer.ofKind(kind);
        Row chosen = offer.defaultOf(kind);
        String project = String.valueOf((Object) offer.project().get(ProjectModel.NAME));
        if (chosen == null) {
            return HohenheimMicrocopy.DATABASE.of("goes_own_server").withArg("project", project);
        }
        String name = String.valueOf((Object) chosen.get(DatabaseEngineModel.NAME));
        if (servers.size() == 1) {
            return HohenheimMicrocopy.DATABASE.of("goes_on").withArg("server", name).withArg("project", project)
                .withArg("kind", label);
        }
        return HohenheimMicrocopy.DATABASE.of("goes_on_default").withArg("server", name)
            .withArg("project", project).withArg("kind", label).withArg("count", servers.size());
    }

    /** @return every allowed server of every offer, by name, each in its kind's group */
    private static @NonNull List<FieldOption<Integer>> servers(@NonNull EditContext context) {
        List<FieldOption<Integer>> options = new ArrayList<>();
        Set<Integer> seen = new LinkedHashSet<>();
        for (ProjectAllowances.Offer offer : offersOf(context.accessContext())) {
            for (Row server : offer.servers()) {
                Integer id = server.get(DatabaseEngineModel.ID);
                if (!seen.add(id)) continue;
                options.add(FieldOption.of(id, Microcopy.literal(String.valueOf((Object) server.get(
                        DatabaseEngineModel.NAME))))
                    .inGroup(CmsSupport.enumValueLabel(DatabaseEngineModel.ENGINE,
                        String.valueOf((Object) server.get(DatabaseEngineModel.ENGINE)))));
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

    /** @return the pick's line at a project's address: left empty, the project's default of the kind is used */
    private static @Nullable Microcopy serverHelp(@NonNull EditContext context) {
        List<ProjectAllowances.Offer> offers = offersOf(context.accessContext());
        return offers.size() != 1 ? null : HohenheimMicrocopy.DATABASE.of("server_pick_help").withArg("project",
            String.valueOf((Object) offers.getFirst().project().get(ProjectModel.NAME)));
    }

    /** @return where it lives: beside the project's other databases, or on a server of its own taking its memory */
    private static @NonNull List<FieldOption<String>> wheres(@NonNull EditContext context) {
        List<ProjectAllowances.Offer> offers = offersOf(context.accessContext());
        String project = offers.size() == 1 ? String.valueOf((Object) offers.getFirst().project().get(
            ProjectModel.NAME)) : "";
        Microcopy memory = offers.size() == 1 ? ProjectAllowanceParts.memoryLead(offers.getFirst().project()) : null;
        Microcopy own = HohenheimMicrocopy.DATABASE.of("lives_own_hint").withArg("project", project);
        return List.of(
            FieldOption.of(DatabaseModel.PLACEMENT_SHARED, HohenheimMicrocopy.DATABASE.of("lives_shared"))
                .withDescription(HohenheimMicrocopy.DATABASE.of("lives_shared_hint").withArg("project", project)),
            FieldOption.of(DatabaseModel.PLACEMENT_DEDICATED, HohenheimMicrocopy.DATABASE.of("lives_own"))
                .withDescription(memory == null ? own
                    : HohenheimMicrocopy.DATABASE.of("lives_own_memory").withArg("hint", own).withArg("memory",
                        memory)));
    }

    /** @return the apps a new database may be attached to: those of the offers' projects the caller may configure */
    private static @NonNull List<FieldOption<Integer>> apps(@NonNull EditContext context) {
        AccessContext access = context.accessContext();
        List<UUID> groups = new ArrayList<>();
        for (ProjectAllowances.Offer offer : offersOf(access)) groups.add(offer.project().get(ProjectModel.GROUP_ID));
        if (groups.isEmpty()) {
            return List.of();
        }
        List<Object> ids = new ArrayList<>();
        RecordGrants.liveAllowsHeldBy(GrantSubjectType.GROUP, groups).forEach((group, rows) ->
            ids.addAll(Projects.managedIds(rows, InstanceModel.MODEL_ID)));
        List<FieldOption<Integer>> options = new ArrayList<>();
        if (ids.isEmpty()) {
            return options;
        }
        List<Integer> numbers = new ArrayList<>();
        for (Object id : ids) {
            Integer number = number(id);
            if (number != null) numbers.add(number);
        }
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(numbers))
                .orderBy(InstanceModel.NAME, SortOrder.ASC).all()) {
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
