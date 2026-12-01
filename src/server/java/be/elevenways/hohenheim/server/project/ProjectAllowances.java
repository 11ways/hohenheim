package be.elevenways.hohenheim.server.project;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.GroupDoorPrincipal;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.server.GrantableModel;
import be.elevenways.zenit.auth.server.OwnedGrants;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * What a project may use: the templates its people may make a new server from, the hosts those servers are placed
 * on and the database servers its new databases go to, each stored as a {@code use} grant its group holds on the
 * template's, host's or database server's row; of the database servers also the one its new databases of a kind go
 * to ({@code default}), and whether a database may get a server of its own (the project's own flag). The project's
 * quota is its group's own owner bucket (OwnerQuota), unchanged.
 *
 * AIDEV-NOTE: it binds a create INTO the project whose authority is a role in it ({@link #binds}): not the operator,
 * and not an account holding the global create permission, which keeps its meaning. A bound create names an allowed
 * template (a create from no template is refused), lands on an allowed host and puts a database on an allowed
 * database server; a project allowing nothing lets its Creators create nothing. The grants are written here alone
 * (each model's one OwnedGrants writer), so no sharing surface changes them, and they grant nothing on the record:
 * {@code use} and {@code default} are asked by nothing but this class.
 *
 * AIDEV-NOTE: ONE source of who may use a database server: its grants. A server for everyone
 * (DatabaseEngineModel.FOR_EVERYONE) may be allowed to any project; one that is not belongs to the one project allowed
 * it ({@link #reserve}), which is its default there, and is offered to no other project ({@link #offeredTo}).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ProjectAllowances {

    /** The one writer of {@code use} on templates. */
    private static final OwnedGrants TEMPLATES = OwnedGrants.create();

    /** The one writer of {@code use} on hosts. */
    private static final OwnedGrants HOSTS = OwnedGrants.create();

    /** The one writer of {@code use} and {@code default} on database servers. */
    private static final OwnedGrants SERVERS = OwnedGrants.create();

    /**
     * What one project may use.
     *
     * @param templates the ids of the templates its people may make a server from
     * @param hosts     the ids of the hosts its new servers are placed on
     * @param databases what its people may make databases on
     */
    public record Allowance(@NonNull Set<Integer> templates, @NonNull Set<Integer> hosts,
                            @NonNull Databases databases) {

        public Allowance {
            templates = Set.copyOf(templates);
            hosts = Set.copyOf(hosts);
        }

        /** What a project may use that makes no databases. */
        public Allowance(@NonNull Set<Integer> templates, @NonNull Set<Integer> hosts) {
            this(templates, hosts, Databases.NONE);
        }
    }

    /**
     * What a project's people may make databases on.
     *
     * @param servers    the ids of the database servers its new databases may go to
     * @param defaults   the ids of the servers its new databases of their kind go to unless another is picked
     * @param ownServers whether a database may get a server of its own
     * @param switchedOn the operator's stored "May make databases" (ProjectModel.MAY_MAKE_DATABASES): off, its
     *                   people make none, and the servers, the defaults and the own servers stay for when it is on
     */
    public record Databases(@NonNull Set<Integer> servers, @NonNull Set<Integer> defaults, boolean ownServers,
                            boolean switchedOn) {

        /** Nothing: the project's people make no databases, the switch left on. */
        public static final Databases NONE = new Databases(Set.of(), Set.of(), false);

        public Databases {
            servers = Set.copyOf(servers);
            defaults = Set.copyOf(defaults);
        }

        /** What a project with the switch on may make databases on. */
        public Databases(@NonNull Set<Integer> servers, @NonNull Set<Integer> defaults, boolean ownServers) {
            this(servers, defaults, ownServers, true);
        }

        /** @return whether its people may make a database at all: switched on, and somewhere to make one */
        public boolean mayMake() {
            return this.switchedOn && (!this.servers.isEmpty() || this.ownServers);
        }
    }

    /**
     * What a create into one project may make databases on: the database servers it allows, by name.
     *
     * @param project   the project
     * @param servers   its allowed database servers' rows, in name order
     * @param databases what it allows
     */
    public record Offer(@NonNull Row project, @NonNull List<Row> servers, @NonNull Databases databases) {

        public Offer {
            servers = List.copyOf(servers);
        }

        /** @return the allowed servers of the kind, in name order */
        public @NonNull List<Row> ofKind(@NonNull String kind) {
            List<Row> ofKind = new ArrayList<>();
            for (Row server : this.servers) {
                if (kind.equals(server.get(DatabaseEngineModel.ENGINE))) ofKind.add(server);
            }
            return ofKind;
        }

        /**
         * @return where a new database of the kind goes unless another is picked: the default the operator chose, else
         *         {@link #fallbackOf}; null when none of the kind is allowed
         */
        public @Nullable Row defaultOf(@NonNull String kind) {
            for (Row server : this.ofKind(kind)) {
                if (this.databases.defaults().contains(server.get(DatabaseEngineModel.ID))) return server;
            }
            return this.fallbackOf(kind);
        }

        /**
         * @return where a new database of the kind goes while the operator chose no default: the server that is the
         *         project's own, else the first allowed; null when none of the kind is allowed
         */
        public @Nullable Row fallbackOf(@NonNull String kind) {
            List<Row> ofKind = this.ofKind(kind);
            for (Row server : ofKind) {
                if (reserved(server)) return server;
            }
            return ofKind.isEmpty() ? null : ofKind.getFirst();
        }

        /**
         * @return the kinds of database its people may make: those of an allowed server, and with servers of their own
         *         allowed those that live on no shared server at all (Redis); in the engines' order
         */
        public @NonNull List<String> kinds() {
            List<String> kinds = new ArrayList<>();
            for (ManagedDatabase.Engine engine : ManagedDatabase.Engine.values()) {
                if (!this.ofKind(engine.token()).isEmpty()
                        || (this.databases.ownServers() && !engine.supportsLogicalDatabases())) {
                    kinds.add(engine.token());
                }
            }
            return kinds;
        }

        /** @return the allowed server by its id, null when it is none of them */
        public @Nullable Row server(@Nullable Integer id) {
            for (Row server : this.servers) {
                if (Objects.equals(id, server.get(DatabaseEngineModel.ID))) return server;
            }
            return null;
        }
    }

    /**
     * Where a new database goes.
     *
     * @param server    the database server it is a database on, null for the host's general one or a server of its own
     * @param ownServer whether it gets a server of its own
     */
    public record DatabasePlace(@Nullable Integer server, boolean ownServer) {
    }

    private ProjectAllowances() {
    }

    /** @return the declarations of the template, host and database server models as grantable, each written here alone */
    public static @NonNull List<GrantableModel> grantables() {
        return List.of(GrantableModel.of(InstanceTemplateModel.MODEL_ID).writtenOnlyBy(TEMPLATES),
            GrantableModel.of(HostModel.MODEL_ID).writtenOnlyBy(HOSTS),
            GrantableModel.of(DatabaseEngineModel.MODEL_ID).writtenOnlyBy(SERVERS));
    }

    /** @return the capabilities a project group holds on a row of one of the {@link #grantables} */
    public static @NonNull List<String> capabilitiesOf(@NonNull Identifier model) {
        return DatabaseEngineModel.MODEL_ID.equals(model)
            ? List.of(HohenheimCapabilities.USE, HohenheimCapabilities.DEFAULT)
            : List.of(HohenheimCapabilities.USE);
    }

    /** @return what the project may use, read in two queries */
    public static @NonNull Allowance of(@NonNull Row project) {
        UUID group = project.get(ProjectModel.GROUP_ID);
        return group == null ? new Allowance(Set.of(), Set.of()) : ofGroups(List.of(group)).get(group);
    }

    /** @return what each project group's project may use, in two queries; every group asked is present */
    public static @NonNull Map<UUID, Allowance> ofGroups(@NonNull Collection<UUID> groups) {
        Map<UUID, Set<Integer>> templates = new HashMap<>();
        Map<UUID, Set<Integer>> hosts = new HashMap<>();
        Map<UUID, Set<Integer>> servers = new HashMap<>();
        Map<UUID, Set<Integer>> defaults = new HashMap<>();
        RecordGrants.liveAllowsHeldBy(GrantSubjectType.GROUP, groups).forEach((group, rows) -> {
            for (Row row : rows) {
                Integer record = parsed(row.get(RecordGrantModel.RECORD_ID));
                Map<UUID, Set<Integer>> held = record == null ? null
                    : heldIn(row.get(RecordGrantModel.MODEL), row.get(RecordGrantModel.CAPABILITY), templates, hosts,
                        servers, defaults);
                if (held != null) held.computeIfAbsent(group, ignored -> new LinkedHashSet<>()).add(record);
            }
        });
        Set<UUID> ownServers = new LinkedHashSet<>();
        Set<UUID> switchedOff = new LinkedHashSet<>();
        if (!groups.isEmpty()) {
            for (Row project : Models.get(ProjectModel.class).find()
                    .where(ProjectModel.GROUP_ID.in(new ArrayList<>(groups))).all()) {
                if (Boolean.TRUE.equals(project.get(ProjectModel.OWN_DATABASE_SERVERS))) {
                    ownServers.add(project.get(ProjectModel.GROUP_ID));
                }
                if (Boolean.FALSE.equals(project.get(ProjectModel.MAY_MAKE_DATABASES))) {
                    switchedOff.add(project.get(ProjectModel.GROUP_ID));
                }
            }
        }
        Map<UUID, Allowance> allowances = new HashMap<>();
        for (UUID group : groups) {
            allowances.put(group, new Allowance(templates.getOrDefault(group, Set.of()),
                hosts.getOrDefault(group, Set.of()), new Databases(servers.getOrDefault(group, Set.of()),
                defaults.getOrDefault(group, Set.of()), ownServers.contains(group), !switchedOff.contains(group))));
        }
        return allowances;
    }

    /** @return the map a grant of the capability on the model's row is held in, null for a grant asked by none */
    private static @Nullable Map<UUID, Set<Integer>> heldIn(@Nullable String model, @Nullable String capability,
                                                            @NonNull Map<UUID, Set<Integer>> templates,
                                                            @NonNull Map<UUID, Set<Integer>> hosts,
                                                            @NonNull Map<UUID, Set<Integer>> servers,
                                                            @NonNull Map<UUID, Set<Integer>> defaults) {
        boolean use = HohenheimCapabilities.USE.equals(capability);
        if (InstanceTemplateModel.MODEL_ID.toString().equals(model)) return use ? templates : null;
        if (HostModel.MODEL_ID.toString().equals(model)) return use ? hosts : null;
        if (DatabaseEngineModel.MODEL_ID.toString().equals(model)) {
            return use ? servers : HohenheimCapabilities.DEFAULT.equals(capability) ? defaults : null;
        }
        return null;
    }

    /**
     * Sets what the project may use: each template, host and database server named is allowed, every other one is no
     * longer; the defaults, the own servers and the databases switch as given.
     *
     * @throws Violations when the actor may not write the grants (only the operator may),
     *                    {@code database_server_unknown} for a database server not offered to the project and
     *                    {@code database_default_twice} for two defaults of one kind
     */
    public static void set(@NonNull AccessContext actor, @NonNull Row project, @NonNull Allowance after) {
        UUID group = Objects.requireNonNull(project.get(ProjectModel.GROUP_ID), "a project has its group");
        Allowance before = of(project);
        Databases databases = checked(project, after.databases());
        write(actor, TEMPLATES, InstanceTemplateModel.MODEL_ID, group, HohenheimCapabilities.USE, before.templates(),
            after.templates());
        write(actor, HOSTS, HostModel.MODEL_ID, group, HohenheimCapabilities.USE, before.hosts(), after.hosts());
        write(actor, SERVERS, DatabaseEngineModel.MODEL_ID, group, HohenheimCapabilities.USE,
            before.databases().servers(), databases.servers());
        write(actor, SERVERS, DatabaseEngineModel.MODEL_ID, group, HohenheimCapabilities.DEFAULT,
            before.databases().defaults(), databases.defaults());
        if (before.databases().ownServers() != databases.ownServers()
                || before.databases().switchedOn() != databases.switchedOn()) {
            Row stored = Objects.requireNonNull(Models.get(ProjectModel.class).findById(project.get(ProjectModel.ID)),
                "the project is stored");
            stored.set(ProjectModel.OWN_DATABASE_SERVERS, databases.ownServers());
            stored.set(ProjectModel.MAY_MAKE_DATABASES, databases.switchedOn());
            Models.get(ProjectModel.class).save(stored);
        }
    }

    /**
     * @return the databases a project is set to, a default of a server it is not allowed dropped
     * @throws Violations {@code database_server_unknown} for a server not offered to the project, as for one that
     *                    does not exist (another project's server is invisible to it), {@code database_default_twice}
     */
    private static @NonNull Databases checked(@NonNull Row project, @NonNull Databases databases) {
        Map<Integer, Row> offered = new HashMap<>();
        List<Row> offers = offeredTo(project);
        for (Row server : offers) offered.put(server.get(DatabaseEngineModel.ID), server);
        for (Integer server : databases.servers()) {
            if (!offered.containsKey(server)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_server_unknown")
                    .withArg("server", "#" + server));
            }
        }
        // A server that is the project's own stays allowed to it whatever the call names: it is reserved for the
        // project until the server's own Only for changes (S2.2: unticking it used to wipe its owner).
        Set<Integer> servers = new LinkedHashSet<>(databases.servers());
        servers.addAll(ownAmong(offers));
        Set<Integer> defaults = new LinkedHashSet<>();
        Map<String, Row> defaultOfKind = new HashMap<>();
        for (Integer server : databases.defaults()) {
            Row row = servers.contains(server) ? offered.get(server) : null;
            if (row == null) continue;
            Row twice = defaultOfKind.put(row.get(DatabaseEngineModel.ENGINE), row);
            if (twice != null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_default_twice")
                    .withArg("first", String.valueOf((Object) twice.get(DatabaseEngineModel.NAME)))
                    .withArg("second", String.valueOf((Object) row.get(DatabaseEngineModel.NAME))));
            }
            defaults.add(server);
        }
        return new Databases(servers, defaults, databases.ownServers(), databases.switchedOn());
    }

    /**
     * @param offered the servers offered to one project ({@link #offeredTo})
     * @return the ids of those that are the project's own: offered and not for everyone, so reserved for it
     */
    public static @NonNull Set<Integer> ownAmong(@NonNull List<Row> offered) {
        Set<Integer> own = new LinkedHashSet<>();
        for (Row server : offered) {
            if (reserved(server)) own.add(server.get(DatabaseEngineModel.ID));
        }
        return own;
    }

    /** @return whether a database server is reserved for one project: not for everyone */
    public static boolean reserved(@NonNull Row server) {
        return !Boolean.TRUE.equals(server.get(DatabaseEngineModel.FOR_EVERYONE));
    }

    /**
     * @return the database servers the project may be allowed, in name order: every one for everyone, and the one
     *         project's own it is allowed; never another project's own
     */
    public static @NonNull List<Row> offeredTo(@NonNull Row project) {
        Set<Integer> held = of(project).databases().servers();
        List<Row> offered = new ArrayList<>();
        for (Row server : Models.get(DatabaseEngineModel.class).find()
                .orderBy(DatabaseEngineModel.NAME, SortOrder.ASC).all()) {
            if (Boolean.TRUE.equals(server.get(DatabaseEngineModel.FOR_EVERYONE))
                    || held.contains(server.get(DatabaseEngineModel.ID))) {
                offered.add(server);
            }
        }
        return offered;
    }

    /**
     * @param unbound the global permission that creates a database unbound
     * @return what the context may make databases in when a project binds it: at a project's address that project's,
     *         elsewhere each project it may create into, each only where the project lets its people make one; none
     *         when no project binds it (the operator, the global permission)
     */
    public static @NonNull List<Offer> offersTo(@NonNull AccessContext ctx, @NonNull Permission unbound) {
        if (!binds(ctx, unbound)) {
            return List.of();
        }
        Integer door = Projects.doorProjectId(ctx);
        Row atDoor = door == null ? null : Models.get(ProjectModel.class).findById(door);
        List<Row> projects = door == null ? Projects.visibleTo(ctx) : atDoor == null ? List.of() : List.of(atDoor);
        List<Row> creatable = new ArrayList<>();
        for (Row project : projects) {
            if (Projects.mayCreateInto(ctx, project)) creatable.add(project);
        }
        List<Offer> offers = new ArrayList<>();
        for (Offer offer : offersOf(creatable).values()) {
            if (offer.databases().mayMake()) offers.add(offer);
        }
        return offers;
    }

    /** @return what a create into the project may make databases on: the batch read ({@link #offersOf}) of one */
    public static @NonNull Offer offerOf(@NonNull Row project) {
        return Objects.requireNonNull(offersOf(List.of(project)).get(project.get(ProjectModel.ID)),
            "every project asked has its offer");
    }

    /**
     * @return what a create into each project may make databases on, by project id, in three reads whatever the
     *         projects number: their allowances and every server one of them is allowed
     */
    public static @NonNull Map<Integer, Offer> offersOf(@NonNull Collection<Row> projects) {
        Set<UUID> groups = new LinkedHashSet<>();
        for (Row project : projects) {
            UUID group = project.get(ProjectModel.GROUP_ID);
            if (group != null) groups.add(group);
        }
        return offersOf(projects, ofGroups(groups));
    }

    /**
     * @param allowances what the projects' groups may use ({@link #ofGroups}), every group of the projects present
     * @return each project's offer, by project id, in one read: every server one of them is allowed
     */
    public static @NonNull Map<Integer, Offer> offersOf(@NonNull Collection<Row> projects,
                                                        @NonNull Map<UUID, Allowance> allowances) {
        Set<Integer> allowed = new LinkedHashSet<>();
        for (Allowance allowance : allowances.values()) allowed.addAll(allowance.databases().servers());
        List<Row> servers = allowed.isEmpty() ? List.of()
            : Models.get(DatabaseEngineModel.class).find()
                .where(DatabaseEngineModel.ID.in(new ArrayList<>(allowed)))
                .orderBy(DatabaseEngineModel.NAME, SortOrder.ASC).all();
        Map<Integer, Offer> offers = new LinkedHashMap<>();
        for (Row project : projects) {
            UUID group = project.get(ProjectModel.GROUP_ID);
            Databases databases = group == null ? Databases.NONE : allowances.get(group).databases();
            List<Row> its = new ArrayList<>();
            for (Row server : servers) {
                if (databases.servers().contains(server.get(DatabaseEngineModel.ID))) its.add(server);
            }
            offers.put(project.get(ProjectModel.ID), new Offer(project, its, databases));
        }
        return offers;
    }

    /**
     * Makes a database server for everyone, or the one project's own: no other project keeps it, or its default, and
     * the project named is allowed it (its new databases of its kind then go to it unless the operator picked another).
     *
     * @param onlyFor the project it belongs to, null for none (the operator's alone)
     */
    public static void reserve(@NonNull AccessContext actor, int server, boolean forEveryone, @Nullable Row onlyFor) {
        if (forEveryone) {
            return;
        }
        UUID keep = onlyFor == null ? null : onlyFor.get(ProjectModel.GROUP_ID);
        Set<UUID> others = new LinkedHashSet<>();
        for (Row grant : RecordGrants.listForRecord(DatabaseEngineModel.MODEL_ID, server)) {
            UUID subject = grant.get(RecordGrantModel.SUBJECT_ID);
            if (GrantSubjectType.GROUP.key().equals(grant.get(RecordGrantModel.SUBJECT_TYPE))
                    && capabilitiesOf(DatabaseEngineModel.MODEL_ID).contains(grant.get(RecordGrantModel.CAPABILITY))
                    && subject != null && !subject.equals(keep)) {
                others.add(subject);
            }
        }
        Map<String, Boolean> cleared = new HashMap<>();
        for (String capability : capabilitiesOf(DatabaseEngineModel.MODEL_ID)) cleared.put(capability, null);
        for (UUID other : others) {
            SERVERS.setCells(actor, DatabaseEngineModel.MODEL_ID, server, GrantSubjectType.GROUP, other, cleared);
        }
        if (keep != null) {
            Map<String, Boolean> allowed = new HashMap<>();
            allowed.put(HohenheimCapabilities.USE, Boolean.TRUE);
            SERVERS.setCells(actor, DatabaseEngineModel.MODEL_ID, server, GrantSubjectType.GROUP, keep, allowed);
        }
    }

    /**
     * @return the project each database server that is not for everyone belongs to, by the server's id, in two reads;
     *         a server for everyone, or one no project is allowed, is absent
     */
    public static @NonNull Map<Integer, Row> ownersOf(@NonNull List<Row> servers) {
        List<Integer> reserved = new ArrayList<>();
        for (Row server : servers) {
            if (reserved(server)) {
                reserved.add(server.get(DatabaseEngineModel.ID));
            }
        }
        Map<Integer, UUID> groupOf = new LinkedHashMap<>();
        for (Row grant : reserved.isEmpty() ? List.<Row>of()
                : RecordGrants.listForRecords(DatabaseEngineModel.MODEL_ID, reserved)) {
            Integer server = parsed(grant.get(RecordGrantModel.RECORD_ID));
            if (server != null && HohenheimCapabilities.USE.equals(grant.get(RecordGrantModel.CAPABILITY))
                    && Boolean.TRUE.equals(grant.get(RecordGrantModel.VALUE))
                    && GrantSubjectType.GROUP.key().equals(grant.get(RecordGrantModel.SUBJECT_TYPE))) {
                groupOf.put(server, grant.get(RecordGrantModel.SUBJECT_ID));
            }
        }
        Map<UUID, Row> projects = Projects.byGroup(groupOf.values());
        Map<Integer, Row> owners = new LinkedHashMap<>();
        groupOf.forEach((server, group) -> {
            Row project = projects.get(group);
            if (project != null) owners.put(server, project);
        });
        return owners;
    }

    /**
     * Whether a create by the context into a project is bound by what the project may use: its authority is a role in
     * the project, not the operator's and not the global create permission.
     */
    public static boolean binds(@Nullable AccessContext ctx) {
        return binds(ctx, HohenheimAccess.INSTANCES_CREATE);
    }

    /**
     * {@link #binds(AccessContext)} for a thing whose global create permission is {@code unbound} (a managed
     * database's is its own).
     */
    public static boolean binds(@Nullable AccessContext ctx, @NonNull Permission unbound) {
        return ctx != null && !HohenheimAccess.isAdmin(ctx) && !ctx.hasPermission(unbound);
    }

    /**
     * Refuses a bound create into the project from a template it does not allow, or from none.
     *
     * @throws Violations {@code template_not_allowed}, naming the project
     */
    static void requireTemplate(@Nullable AccessContext ctx, @NonNull Row project, @Nullable Row template) {
        if (!binds(ctx)) {
            return;
        }
        Integer templateId = template == null ? null : template.get(InstanceTemplateModel.ID);
        if (templateId == null || !of(project).templates().contains(templateId)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_not_allowed")
                .withArg("project", nameOf(project)));
        }
    }

    /**
     * Refuses a bound database create into a project that lets its people make none.
     *
     * @param unbound the global permission that creates a database unbound
     * @throws Violations {@code databases_not_allowed}, naming the project
     */
    public static void requireDatabases(@Nullable AccessContext ctx, @NonNull Row project,
                                        @NonNull Permission unbound) {
        if (binds(ctx, unbound) && !of(project).databases().mayMake()) {
            throw Violations.ofForm(notAllowed(project));
        }
    }

    /**
     * Why the context may make no database at the project's address it stands at, in the words the create refuses
     * with ({@link #requireDatabases}): the project lets its people make none.
     *
     * @param unbound the global permission that creates a database unbound
     * @return null for a context no project's address binds, one whose role there may not create, or a project that
     *         lets its people make one
     */
    public static @Nullable Microcopy refusedAtDoor(@NonNull AccessContext ctx, @NonNull Permission unbound) {
        Integer door = Projects.doorProjectId(ctx);
        Row project = door == null || !binds(ctx, unbound) ? null : Models.get(ProjectModel.class).findById(door);
        return project == null || !Projects.mayCreateInto(ctx, project) || of(project).databases().mayMake() ? null
            : notAllowed(project);
    }

    /** @return the words of a project that lets its people make no database */
    private static @NonNull Microcopy notAllowed(@NonNull Row project) {
        return HohenheimMicrocopy.VIOLATIONS.of("databases_not_allowed").withArg("project", nameOf(project));
    }

    /**
     * Where a new database of the kind made by the context goes: for a create bound into a project, on the allowed
     * server it picked or the project's default of the kind, or on a server of its own where the project allows one
     * (asked, or asked nothing for a kind that lives on no shared server); unbound, on the server it picked (one only
     * a project may use only for that project's database), else into a project that project's default of the kind,
     * else the host's general server. A kind on no shared server asked beside others is refused, never moved.
     *
     * @param project   the project the create is made into, null for none (a bound create outside one is placed
     *                  nowhere)
     * @param server    the database server picked, null for the default
     * @param ownServer whether it asks a server of its own, false beside others, null asking nothing
     * @param unbound   the global permission that creates a database unbound
     * @throws Violations {@code databases_not_allowed}, {@code database_own_server_not_allowed},
     *                    {@code database_server_unknown} for a server the project is not allowed, as for one that does
     *                    not exist, {@code database_kind_not_allowed} for a kind the project cannot make
     *                    ({@link Offer#kinds}), {@code database_own_server_and_server} for a server picked beside one
     *                    of its own, {@code database_server_for_project} for another project's server,
     *                    {@code database_kind_lives_alone} for one asked beside others that no shared server holds
     */
    public static @NonNull DatabasePlace databasePlace(@Nullable AccessContext ctx, @Nullable Row project,
                                                       @NonNull String kind, @Nullable Integer server,
                                                       @Nullable Boolean ownServer, @NonNull Permission unbound) {
        boolean own = Boolean.TRUE.equals(ownServer);
        if (!binds(ctx, unbound)) {
            if (own) {
                if (server != null) {
                    throw Violations.ofField(DatabaseModel.ENGINE_ID.getName(), server,
                        HohenheimMicrocopy.VIOLATIONS.of("database_own_server_and_server"));
                }
                return new DatabasePlace(null, true);
            }
            Row picked = server != null ? Models.get(DatabaseEngineModel.class).findById(server)
                : project == null ? null : offerOf(project).defaultOf(kind);
            if (picked != null) requireServerFor(picked, project);
            // A server that does not exist is the service's refusal, by the id picked.
            return new DatabasePlace(server != null ? server : picked == null ? null : picked.get(DatabaseEngineModel.ID),
                false);
        }
        if (project == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("databases_not_permitted"));
        }
        Offer offer = offerOf(project);
        if (own && !offer.databases().ownServers()) {
            throw Violations.ofField(DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_DEDICATED,
                HohenheimMicrocopy.VIOLATIONS.of("database_own_server_not_allowed")
                    .withArg("project", nameOf(project)));
        }
        if (!offer.kinds().contains(kind)) {
            throw Violations.ofField(DatabaseModel.ENGINE.getName(), kind,
                HohenheimMicrocopy.VIOLATIONS.of("database_kind_not_allowed").withArg("project", nameOf(project))
                    .withArg("engine", kind));
        }
        if (Boolean.FALSE.equals(ownServer) && offer.ofKind(kind).isEmpty()) {
            // Asked beside others where none of the kind are: refused in its words, never quietly given its own.
            throw Violations.ofField(DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_SHARED,
                HohenheimMicrocopy.VIOLATIONS.of("database_kind_lives_alone").withArg("project", nameOf(project))
                    .withArg("engine", kind));
        }
        if (own || offer.ofKind(kind).isEmpty()) {
            if (server != null) {
                // A server picked for a kind that lives on none of the project's is one it does not have.
                throw Violations.ofField(DatabaseModel.ENGINE_ID.getName(), server, own
                    ? HohenheimMicrocopy.VIOLATIONS.of("database_own_server_and_server")
                    : HohenheimMicrocopy.VIOLATIONS.of("database_server_unknown").withArg("server", "#" + server));
            }
            return new DatabasePlace(null, true);
        }
        Row picked = server == null ? offer.defaultOf(kind) : offer.server(server);
        if (picked == null || !kind.equals(picked.get(DatabaseEngineModel.ENGINE))) {
            throw Violations.ofField(DatabaseModel.ENGINE_ID.getName(), server,
                HohenheimMicrocopy.VIOLATIONS.of("database_server_unknown").withArg("server", "#" + server));
        }
        return new DatabasePlace(picked.get(DatabaseEngineModel.ID), false);
    }

    /**
     * The hosts a create by the context may be placed on: the allowed hosts of the project it creates into when the
     * create is bound, else every host. A bound create into no project is placed nowhere: its authority is a role in
     * a project, and outside one it has none.
     *
     * @param owner   the creation owner's subjects (the project's, inside Projects.createInto)
     * @param unbound the global permission that creates the thing unbound
     * @return the allowed host ids, null for no restriction
     * @throws Violations {@code project_no_hosts}, naming the project, for a bound create into a project that allows
     *                    no host: the chooser would only say no host accepts it
     */
    public static @Nullable Set<Integer> placeableHosts(@Nullable AccessContext ctx, @NonNull Set<String> owner,
                                                        @NonNull Permission unbound) {
        if (!binds(ctx, unbound)) {
            return null;
        }
        Row project = Projects.projectForSubjects(owner);
        if (project == null) {
            return Set.of();
        }
        Set<Integer> hosts = of(project).hosts();
        if (hosts.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("project_no_hosts")
                .withArg("project", nameOf(project)));
        }
        return hosts;
    }

    /**
     * @return the templates the project whose address the context stands at allows, when its creating there is bound;
     *         null for a context at no project's address or not bound (the catalog is then not narrowed by a project)
     */
    public static @Nullable Set<Integer> templatesAtDoor(@NonNull AccessContext ctx) {
        if (!binds(ctx) || !(ctx.principal() instanceof GroupDoorPrincipal door)) {
            return null;
        }
        Row project = Projects.projectForGroup(door.groupId());
        return project == null ? Set.of() : of(project).templates();
    }

    private static @NonNull String nameOf(@NonNull Row project) {
        return String.valueOf((Object) project.get(ProjectModel.NAME));
    }

    /**
     * Refuses a database on a database server only one project may use, made for no project or for another: such a
     * server holds that project's databases alone ({@link #reserve}). A server for everyone, or one no project is
     * allowed (the administrators' own), takes any.
     *
     * @param project the project the database is made for, null for none
     * @throws Violations {@code database_server_for_project}, naming the server and the project with its code
     */
    public static void requireServerFor(@NonNull Row server, @Nullable Row project) {
        Row owner = ownersOf(List.of(server)).get(server.get(DatabaseEngineModel.ID));
        if (owner == null
                || project != null && Objects.equals(owner.get(ProjectModel.ID), project.get(ProjectModel.ID))) {
            return;
        }
        throw Violations.ofField(DatabaseModel.ENGINE_ID.getName(), server.get(DatabaseEngineModel.ID),
            HohenheimMicrocopy.VIOLATIONS.of("database_server_for_project")
                .withArg("server", String.valueOf((Object) server.get(DatabaseEngineModel.NAME)))
                .withArg("project", nameOf(owner))
                .withArg("code", String.valueOf(RecordCodes.codeUnjudged(ProjectModel.MODEL_ID,
                    String.valueOf((Object) owner.get(ProjectModel.ID))))));
    }

    private static void write(@NonNull AccessContext actor, @NonNull OwnedGrants writer, @NonNull Identifier model,
                              @NonNull UUID group, @NonNull String capability, @NonNull Set<Integer> before,
                              @NonNull Set<Integer> after) {
        Set<Integer> touched = new LinkedHashSet<>(before);
        touched.addAll(after);
        for (Integer record : touched) {
            if (before.contains(record) == after.contains(record)) {
                continue;
            }
            Map<String, Boolean> cells = new HashMap<>();
            cells.put(capability, after.contains(record) ? Boolean.TRUE : null);
            writer.setCells(actor, model, record, GrantSubjectType.GROUP, group, cells);
        }
    }

    private static @Nullable Integer parsed(@Nullable String text) {
        try {
            return text == null ? null : Integer.valueOf(text.trim());
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }
}
