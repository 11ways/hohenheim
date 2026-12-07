package be.elevenways.hohenheim.server.database;

import be.elevenways.zenit.common.text.Texts;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.Secrets;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstancePlacement;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * THE tenant database-allocation funnel: one derivation for the stored name, the
 * credentials, the engine image, the PLACEMENT, the creator's {@code manage} grant and the
 * quota charge, reached by every surface that may allocate on a tenant's behalf.
 *
 * It is one method for the reason {@code InstanceTemplates.createFromTemplate} is one
 * method: those five answers must agree, and three of them are only correct RELATIVE to
 * the other two. The grant must exist before the engine instance row is written, because
 * {@code InstanceQuota} charges an owned instance to the owner of the record that owns it
 * -- plant it afterwards and the charge lands in the operator's bucket and is never
 * released.
 *
 * What a tenant does NOT get to choose, and what stands in for each: the HOST (
 * {@link InstancePlacement}, which ignores a submitted one for a non-admin), the IMAGE
 * (the engine's own default image -- the managed-database analogue of "approved templates
 * only"; DatabaseContainerKind is {@code tenantAuthored() == false} and has no image
 * policy of its own), the resource CAPS (the kind's declared footprint, which is also the
 * cgroup cap the daemon enforces), and every credential.
 *
 * Loaded at boot ({@code @BlastAutoLoad}): it is the declaring home of permissions the grants editor lists
 * ({@code Permissions.declared()}), so they are declared before anybody reads that table.
 *
 * @author Jelle De Loecker
 */
@BlastAutoLoad
public final class TenantDatabases {

    /**
     * Type-level authority to allocate a managed database. A PERMISSION and not a record
     * capability for the {@link HohenheimAccess#INSTANCES_CREATE} reason: no record exists
     * yet to hold a capability on. It is eligibility only -- the real bounds are the
     * transactional instance quota the engine is charged to and placement.
     */
    public static final Permission DATABASES_CREATE = Permission.declare("hohenheim.databases.create",
        HohenheimMicrocopy.PERMISSION.of("hohenheim_databases_create"), Permission.Delegation.DELEGABLE);

    /** Docker's object-name ceiling, minus room for the owner prefix and the volume suffix. */
    private static final int MAX_LABEL_LENGTH = 32;

    private TenantDatabases() {
    }

    /**
     * Whether the context may allocate databases at all (admins always may; a null context is in-process operator
     * work, the {@code InstancePlacement.forActor} seam), or make one into a project that lets it (at a project's
     * address, that project), as far as the project allows ({@link ProjectAllowances#offersTo}).
     */
    public static boolean canAllocate(@Nullable AccessContext ctx) {
        return allocatesUnbound(ctx)
            || ctx != null && !ProjectAllowances.offersTo(ctx, DATABASES_CREATE).isEmpty();
    }

    /**
     * The answer of the create gate ({@link #canAllocate}) with its reason: at a project's address that lets its people
     * make none, in the project's own words; anywhere else refused, that the caller may create none.
     *
     * @return null when the context may allocate a database
     */
    public static @Nullable DomainRefusal createRefusal(@NonNull AccessContext ctx) {
        if (canAllocate(ctx)) {
            return null;
        }
        Microcopy atDoor = ProjectAllowances.refusedAtDoor(ctx, DATABASES_CREATE);
        return new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "no database may be made by this caller here",
            atDoor != null ? atDoor : HohenheimMicrocopy.VIOLATIONS.of("databases_not_permitted"));
    }

    /** @return whether the context allocates by its own authority, never bound by a project's allowance */
    private static boolean allocatesUnbound(@Nullable AccessContext ctx) {
        return ctx == null || HohenheimAccess.isAdmin(ctx) || ctx.hasPermission(DATABASES_CREATE);
    }

    /**
     * What a person or a tool asks of a new database.
     *
     * @param name      the label
     * @param kind      the engine token
     * @param server    the database server it goes on, null for the default
     * @param ownServer whether it gets a server of its own, false asking it beside others; null asks nothing (a kind no
     *                  shared server holds then gets its own, any other goes beside others)
     * @param memoryMb  the memory of a server of its own, null for its kind's
     * @param project   the project it is made into, null for the address's or none
     * @param host      the host it runs on, null for where it is placed; honoured only for a caller placing by his own
     *                  authority (InstancePlacement.forActor), and refused when a server named lives on another
     */
    public record Request(@Nullable Object name, @Nullable Object kind, @Nullable Integer server,
                          @Nullable Boolean ownServer, @Nullable Integer memoryMb, @Nullable Integer project,
                          @Nullable Integer host) {
    }

    /**
     * THE stored name of a database allocated by {@code ctx}, per-OWNER namespaced.
     *
     * The name is not decoration: it is the container handle
     * ({@code ControllerScope.KIND_DB}), the data volume
     * ({@link DatabaseInstances#dataVolumeOf}) and the backup directory, and it is UNIQUE
     * installation-wide. Left un-namespaced, one tenant taking "wordpress" would deny it
     * to every other tenant forever and turn the create form into a name oracle over
     * other tenants' databases. Namespacing makes the label per-owner private; the
     * INSERT-only refusal ({@code database_name_taken}) then only ever fires within one
     * owner's own names.
     *
     * OPERATOR allocations keep the bare label, so every existing record and the admin
     * panel are unaffected -- an operator is the one owner whose namespace is the
     * installation.
     *
     * AIDEV-NOTE: every other owner, one account or a project, is namespaced by a short stable digest of its packed
     * subject set, because the readable spelling (a UUID) is no legal object name within the Docker and MySQL limits.
     * Names are STORED and never renamed: a database allocated before account ids were UUIDs keeps its
     * {@code u<number>-} prefix, and only a new allocation takes the digest.
     */
    public static @NonNull String storedNameFor(@Nullable AccessContext ctx,
                                                @NonNull String label) {
        return ownerPrefix(HohenheimAccess.creationOwnerSubjects(ctx)) + label;
    }

    /** @return what {@link #storedNameFor} puts before an owner's label: nothing for the operator */
    private static @NonNull String ownerPrefix(@NonNull Set<String> owner) {
        return owner.isEmpty() ? ""
            : "o" + SecureTokens.sha256Hex(HohenheimAccess.packSubjects(owner)).substring(0, 8) + "-";
    }

    /**
     * THE name a database is shown by on every surface (its title, a list's name cell, a read): the label its project
     * gave, without the prefix {@link #storedNameFor} put before it, the project being a fact of its own beside it;
     * every other database's stored name as it is.
     *
     * AIDEV-NOTE: the stored name stays the technical handle (container, volume, backup directory) and the connection
     * facts stay the stored identifiers. A person's own database keeps its prefixed name: no fact beside it says
     * whose it is, so two people's "blog" would read alike to the operator.
     *
     * @param project the project owning it (Projects.projectsOf), null for none
     * @return null for a database without a name
     */
    public static @Nullable String shownName(@NonNull Row database, @Nullable Row project) {
        return withoutPrefix(database.get(DatabaseModel.NAME), project);
    }

    /** @return {@link #shownName} of the database {@code ctx} would store under {@code label} ({@link #storedNameFor}) */
    public static @NonNull String shownNameFor(@Nullable AccessContext ctx, @NonNull String label) {
        return Objects.requireNonNull(withoutPrefix(storedNameFor(ctx, label),
            Projects.projectForSubjects(HohenheimAccess.creationOwnerSubjects(ctx))));
    }

    /** @return the stored name without its project's prefix, as it is when the project put none before it */
    private static @Nullable String withoutPrefix(@Nullable String stored, @Nullable Row project) {
        String prefix = project == null ? "" : ownerPrefix(Projects.ownerSubjectsOf(project));
        return stored != null && !prefix.isEmpty() && stored.startsWith(prefix) && stored.length() > prefix.length()
            ? stored.substring(prefix.length()) : stored;
    }

    /** @return {@link #shownName} of each database, in order: one read of their projects for the page */
    public static @NonNull List<@Nullable String> shownNames(@NonNull List<Row> databases) {
        List<Object> ids = new ArrayList<>(databases.size());
        for (Row database : databases) {
            Object id = database.get(DatabaseModel.ID);
            if (id != null) ids.add(id);
        }
        Map<String, Row> projects = Projects.projectsOf(DatabaseModel.MODEL_ID, ids);
        List<@Nullable String> names = new ArrayList<>(databases.size());
        for (Row database : databases) {
            names.add(shownName(database, projects.get(String.valueOf((Object) database.get(DatabaseModel.ID)))));
        }
        return names;
    }

    /** @return {@link #shownName} of one database, its project read for it alone */
    public static @Nullable String shownName(@NonNull Row database) {
        return shownNames(List.of(database)).getFirst();
    }

    /**
     * @return {@link #shownName} of each of these databases by its id, their projects read once for them all on the
     *         first name asked, never when none is; a row outside them reads its stored name
     */
    public static @NonNull Function<Row, @Nullable String> shownNamesOf(@NonNull List<Row> databases) {
        Map<Object, @Nullable String> byId = new HashMap<>();
        return database -> {
            if (byId.isEmpty() && !databases.isEmpty()) {
                List<@Nullable String> names = shownNames(databases);
                for (int i = 0; i < databases.size(); i++) {
                    Object id = databases.get(i).get(DatabaseModel.ID);
                    if (id != null) byId.put(id, names.get(i));
                }
            }
            Object id = database.get(DatabaseModel.ID);
            return id != null && byId.containsKey(id) ? byId.get(id) : database.get(DatabaseModel.NAME);
        };
    }

    /**
     * THE allocation a person or a tool asks for: into the project it names, or at a project's address that one,
     * through the one create-into gate (the role in the project, and what the project lets its people make), else as
     * the caller's own. In a project a create bound by its allowance goes on an allowed database server (the one it
     * picked, else the project's default of its kind), or on a server of its own where the project allows one, whose
     * memory is the project's ({@link ProjectAllowances#databasePlace}).
     *
     * @throws Violations {@code databases_not_permitted}, {@code database_name_invalid}, {@code unknown_engine},
     *         {@code database_name_taken}, any placement / quota / capacity refusal raised by the engine-row
     *         reservation, {@code project_member_required}, {@code databases_not_allowed},
     *         {@code database_server_unknown}, {@code database_kind_not_allowed}, {@code database_own_server_not_allowed}
     */
    public static @NonNull Row allocate(@NonNull AccessContext ctx, @NonNull Request request) {
        return Projects.createIntoJudged(request.project(), null, ctx,
            project -> ProjectAllowances.requireDatabases(ctx, project, DATABASES_CREATE),
            PROJECT_FIELD, PROJECT_FIELD, () -> {
                Row project = Projects.projectForSubjects(HohenheimAccess.creationOwnerSubjects(ctx));
                // Inside a project the create-into gate judged the role; outside one only the caller's own authority.
                if (project == null && !allocatesUnbound(ctx)) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("databases_not_permitted"));
                }
                ManagedDatabase.Engine engine = engineOf(BlastString.lower(trimmed(request.kind())));
                ProjectAllowances.DatabasePlace place = ProjectAllowances.databasePlace(ctx, project, engine.token(),
                    request.server(), request.ownServer(), DATABASES_CREATE);
                String placement = place.ownServer() ? DatabaseModel.PLACEMENT_DEDICATED
                    : place.server() != null ? DatabaseModel.PLACEMENT_SHARED : null;
                return create(ctx, request.name(), engine, null, request.host(), placement, place.server(),
                    place.ownServer() ? ResourceLimits.of(request.memoryMb(), null) : ResourceLimits.none());
            });
    }

    /** The argument naming the project a database is made into. */
    public static final String PROJECT_FIELD = "project";

    /**
     * {@link #allocate(AccessContext, Request)} for a TEMPLATE-declared database:
     * the image is the template's operator-authored override (null = the engine's
     * default) and the requested host is the instance's, honoured exactly as
     * {@link InstancePlacement#forActor} honours it -- for an admin or in-process
     * caller; a tenant still walks the chooser and the caller compares the answer.
     *
     * @throws Violations as the request's form
     */
    public static @NonNull Row allocate(@Nullable AccessContext ctx, @Nullable Object rawName,
                                        @Nullable Object rawEngine, @Nullable String image,
                                        @Nullable Integer requestedServerId) {
        ManagedDatabase.Engine engine = engineOf(BlastString.lower(trimmed(rawEngine)));
        Row project = Projects.projectForSubjects(HohenheimAccess.creationOwnerSubjects(ctx));
        if (allocatesUnbound(ctx) || project == null) {
            if (!canAllocate(ctx)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("databases_not_permitted"));
            }
            return create(ctx, rawName, engine, image, requestedServerId, null, null, ResourceLimits.none());
        }
        // Made into a project by a role in it (a template's database, inside the create-into gate): only a project
        // letting its people make databases gets one. It stays on the app's host's general server, as the app's
        // link network needs; a project's own servers may sit on another host.
        ProjectAllowances.requireDatabases(ctx, project, DATABASES_CREATE);
        return create(ctx, rawName, engine, image, requestedServerId, null, null, ResourceLimits.none());
    }

    /**
     * The funnel's one body, its authority judged by the caller. The container work is scheduled to run after the
     * caller's transaction commits, so a refusal anywhere in the funnel leaves nothing behind.
     *
     * @param placement a placement token, null for the service's default
     * @param serverId  the database server it goes on, null for the host's general one; its host is then the record's
     * @param limits    the ceilings of a server of its own, none for its kind's
     */
    private static @NonNull Row create(@Nullable AccessContext ctx, @Nullable Object rawName,
                                       ManagedDatabase.@NonNull Engine engine, @Nullable String image,
                                       @Nullable Integer requestedServerId, @Nullable String placement,
                                       @Nullable Integer serverId, @NonNull ResourceLimits limits) {
        String label = BlastString.lower(trimmed(rawName));
        DatabaseModel.requireValidName(DatabaseModel.NAME.getName(), label, MAX_LABEL_LENGTH);

        String storedName = storedNameFor(ctx, label);
        // The engine's own default image, never a SUBMITTED one: the managed-database
        // reading of "tenants run operator-approved images only". A template's declared
        // image is operator-authored (and approval-gated for tenants), which is the one
        // override this funnel takes.
        InstanceKindHandler kind = InstanceKinds.getHandler(DatabaseContainerKind.ID.toString());
        Row server = serverId == null ? null : Models.get(DatabaseEngineModel.class).findById(serverId);
        // A database on a named server lives on that server's host; any other is placed as a workload, a database's
        // own permission creating it unbound and a create without it bound by a project's allowance, priced at what
        // its insert books there.
        int hostId = server != null ? hostOn(server, requestedServerId)
            : InstancePlacement.forActor(ctx, requestedServerId, booking(kind, engine, image, placement, limits),
                DATABASES_CREATE);

        DatabaseService service = new DatabaseService();
        Row[] created = new Row[1];
        TenantWrites.inDatabaseAllocation(() -> created[0] = service.insertRecord(storedName,
            // The logical database NAME and USER are the NAMESPACED stored name, never
            // the bare label and never a fixed "app": on one shared engine two tenants'
            // "blog" used to be ONE logical database (the label is what CREATE DATABASE
            // saw), and MySQL/Postgres users are engine-global, so a second "app"
            // re-credentialed the first tenant and reached both databases (2026-09-02).
            // The stored name is unique per owner and DatabaseService refuses a taken
            // logical name or user on the engine, so both are unique by construction.
            engine, Texts.blankAsNull(image), userNameFor(storedName),
            Secrets.generatePassword(), sqlIdentifier(storedName), false,
            HostModel.nameOf(hostId), limits,
            DatabaseModel.STATUS_PROVISIONING, placement, serverId));
        Row record = created[0];
        int recordId = record.get(DatabaseModel.ID);

        // Ownership BEFORE the engine row: InstanceQuota charges an owned instance to the
        // owner of the record that owns it, and reads exactly these grants to find out who
        // that is. Planting them afterwards charges the operator for a tenant's engine.
        HohenheimAccess.grantCreatorManage(DatabaseModel.MODEL_ID, recordId, ctx);

        // AIDEV-NOTE: the record is compensated EXPLICITLY rather than left to the scoped
        // create transaction. That transaction only exists when the resource's access
        // function returns a predicate, which is true for a tenant and false for an admin
        // (unconstrained) -- so relying on it alone would leave an operator's refused
        // allocation as a "provisioning" record that never provisions. Removing it here is
        // correct with or without one.
        try {
            // A shared record owns no engine row: its engine's reservation was taken (or
            // already stood) when insertRecord resolved the engine, inside this same
            // transaction, so a full host refused there.
            if (!DatabaseModel.isShared(record)) {
                DatabaseInstances.reserveEngineRow(EngineHost.dedicated(record));
            }
        } catch (RuntimeException | Error refused) {
            abandon(recordId, ctx);
            throw refused;
        } catch (Exception e) {
            abandon(recordId, ctx);
            throw new IllegalStateException(e);
        }

        Models.get(DatabaseModel.class).getResolvedDatasource().afterCommit(
            () -> service.provisionInBackground(recordId));
        return record;
    }

    /**
     * The workload a new database's host is picked for, priced at what its insert books there
     * ({@link DatabaseService#insertRecord}): an engine of its own at the ceilings its row stores, or a new shared
     * engine of its kind at that engine's, and nothing more on a host where a shared engine of its kind and image line
     * already runs, the one its insert goes on ({@link DatabaseEngines#findOrCreateShared}).
     *
     * @param placement a placement token, null for the service's default
     */
    private static InstancePlacement.@NonNull Workload booking(@Nullable InstanceKindHandler kind,
                                                               ManagedDatabase.@NonNull Engine engine,
                                                               @Nullable String image, @Nullable String placement,
                                                               @NonNull ResourceLimits limits) {
        boolean shared = DatabaseModel.PLACEMENT_SHARED.equals(placement == null || placement.isBlank()
            ? DatabaseService.defaultPlacement(engine, false) : placement.trim());
        InstancePlacement.Workload workload = InstancePlacement.Workload.of(kind, DatabaseInstances.desiredSettings(
            EngineHost.created(engine, Texts.blankAsNull(image), 0, shared ? ResourceLimits.none() : limits, shared)));
        String created = engine.createdImage(image);
        return shared ? workload.standing(host -> DatabaseEngines.sharedFor(host, engine, created) != null)
            : workload;
    }

    /**
     * Undo a half-finished allocation. No container exists yet -- the provisioning is only
     * scheduled after the whole funnel succeeds -- so this is a record delete and a grant
     * revoke, in THAT order: the delete rides the tenant-write hook that demands
     * {@code destroy} on the row, which the creator's own manage grant implies. Revoking
     * first would make the compensation refuse itself.
     */
    private static void abandon(int databaseId, @Nullable AccessContext ctx) {
        DatabaseModel.SOFT_DELETE.forceDeleteWhere(Models.get(DatabaseModel.class), DatabaseModel.ID.eq(databaseId));
        HohenheimAccess.revokeCreatorManage(DatabaseModel.MODEL_ID, databaseId, ctx);
    }

    /**
     * THE host of a new database on a database server, a project's or an operator's own: that server's.
     *
     * @param requested the host named beside it, null for none
     * @return the server's host
     * @throws Violations {@code database_engine_host_mismatch} for another host named
     */
    public static int hostOn(@NonNull Row server, @Nullable Integer requested) {
        int host = HostModel.canonicalHostId(server.get(DatabaseEngineModel.HOST_ID));
        if (requested != null && HostModel.canonicalHostId(requested) != host) {
            throw hostMismatch(server, host, HostModel.canonicalHostId(requested), DatabaseModel.HOST_ID.getName(),
                requested);
        }
        return host;
    }

    /** @return the refusal of a database asked on {@code requested} beside a server that lives on {@code host} */
    static @NonNull Violations hostMismatch(@NonNull Row server, int host, int requested, @NonNull String field,
                                            @Nullable Object value) {
        return Violations.ofField(field, value, HohenheimMicrocopy.VIOLATIONS.of("database_engine_host_mismatch")
            .withArg("name", String.valueOf((Object) server.get(DatabaseEngineModel.NAME)))
            .withArg("server", HostModel.nameOf(host))
            .withArg("database_server", HostModel.nameOf(requested)));
    }

    private static ManagedDatabase.@NonNull Engine engineOf(@NonNull String token) {
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(token);
        if (engine == null) {
            throw Violations.ofField(DatabaseModel.ENGINE.getName(), token,
                HohenheimMicrocopy.VIOLATIONS.of("unknown_engine").withArg("engine", token));
        }
        return engine;
    }

    /** MySQL's hard limit on a user name; the other engines allow longer ones. */
    public static final int MAX_USER_LENGTH = 32;

    /** How many hex digits of the sha256 a shortened user name keeps. */
    private static final int USER_DIGEST_LENGTH = 8;

    /**
     * THE engine user name of a NEW tenant database: {@link #sqlIdentifier} of the stored
     * name, deterministically shortened to at most {@value #MAX_USER_LENGTH} characters.
     *
     * AIDEV-NOTE: the namespaced stored name reaches 42 characters ("o" + 8 hex + "-" + a
     * 32-character label) while MySQL refuses any user name over 32, so a long tenant label
     * provisioned a record whose CREATE USER failed. A name that fits is used unchanged; a
     * longer one keeps its first characters plus "_" and an 8-hex digest of the WHOLE
     * identifier, so two long names differing only in their tail still differ. Applied to
     * every engine for one rule. Existing records keep the user they were created with: the
     * name is STORED on the record (db_user), never re-derived.
     */
    public static @NonNull String userNameFor(@NonNull String storedName) {
        String identifier = sqlIdentifier(storedName);
        if (identifier.length() <= MAX_USER_LENGTH) {
            return identifier;
        }
        String digest = SecureTokens.sha256Hex(identifier).substring(0, USER_DIGEST_LENGTH);
        return identifier.substring(0, MAX_USER_LENGTH - USER_DIGEST_LENGTH - 1) + "_" + digest;
    }

    /**
     * THE in-engine database name of a new database: its stored name as a portable identifier, as {@link #userNameFor}
     * spells the user from it.
     */
    public static @NonNull String logicalNameFor(@NonNull String storedName) {
        return sqlIdentifier(storedName);
    }

    /** The label as an in-engine database name: hyphens are not portable identifiers. */
    private static @NonNull String sqlIdentifier(@NonNull String label) {
        String identifier = label.replace('-', '_');
        if (!identifier.isEmpty() && identifier.charAt(0) >= '0' && identifier.charAt(0) <= '9') {
            identifier = "db_" + identifier;
        }
        return identifier;
    }
}
