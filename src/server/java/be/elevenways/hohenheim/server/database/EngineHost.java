package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * THE engine PROCESS a managed database lives in, as the runtime tier sees it: which
 * product record owns the container, what runs in it, and the root credentials the
 * controller drives it with. A dedicated database is its own host; a shared database's
 * host is its {@link DatabaseEngineModel} row. Every operation that touches a
 * container (readiness, dump, restore, link networks, destroy) resolves this once
 * through {@link #serving(Row)} and never branches on the placement itself.
 *
 * @param ownerModel   the product record that owns the engine instance
 * @param ownerId      that record's id
 * @param name         the name-keyed identity (data volume, instance name)
 * @param engine       the engine kind
 * @param image        the container image, or null for what a row naming none runs (Engine#imageOf)
 * @param ephemeral    whether the data directory is a tmpfs
 * @param rootUser     the engine superuser
 * @param rootPassword its password
 * @param initDatabase the database the engine's init creates and the probe dials
 * @param serverId     the host
 * @param limits       the declared container ceilings
 * @param shared       whether this process hosts logical databases
 */
public record EngineHost(@NonNull Identifier ownerModel, int ownerId, @NonNull String name,
                         ManagedDatabase.@NonNull Engine engine, @Nullable String image,
                         boolean ephemeral, @NonNull String rootUser, @NonNull String rootPassword,
                         @NonNull String initDatabase, int serverId, @NonNull ResourceLimits limits,
                         boolean shared) {

    /** A DEDICATED database record: the container is its own, the record user is root. */
    public static @NonNull EngineHost dedicated(@NonNull Row database) {
        return new EngineHost(DatabaseModel.MODEL_ID, database.get(DatabaseModel.ID),
            String.valueOf((Object) database.get(DatabaseModel.NAME)),
            ManagedDatabase.engineOf(database), database.get(DatabaseModel.IMAGE),
            Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL)),
            Objects.toString(database.get(DatabaseModel.DB_USER), ""),
            Objects.toString(database.get(DatabaseModel.DB_PASSWORD), ""),
            Objects.toString(database.get(DatabaseModel.DB_NAME), ""),
            HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID)),
            ResourceLimits.of(database.get(DatabaseModel.MEMORY_LIMIT_MB),
                database.get(DatabaseModel.CPU_LIMIT)),
            false);
    }

    /** A SHARED engine row. */
    public static @NonNull EngineHost ofEngine(@NonNull Row engineRow) {
        String token = engineRow.get(DatabaseEngineModel.ENGINE);
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(token);
        if (engine == null) {
            throw new IllegalArgumentException("Unknown database engine token: " + token);
        }
        String rootUser = Objects.toString(engineRow.get(DatabaseEngineModel.ROOT_USER), "");
        return new EngineHost(DatabaseEngineModel.MODEL_ID, engineRow.get(DatabaseEngineModel.ID),
            String.valueOf((Object) engineRow.get(DatabaseEngineModel.NAME)),
            engine, engineRow.get(DatabaseEngineModel.IMAGE), false,
            rootUser, Objects.toString(engineRow.get(DatabaseEngineModel.ROOT_PASSWORD), ""),
            engine.rootDatabase(rootUser),
            HostModel.canonicalHostId(engineRow.get(DatabaseEngineModel.HOST_ID)),
            ResourceLimits.of(engineRow.get(DatabaseEngineModel.MEMORY_LIMIT_MB),
                engineRow.get(DatabaseEngineModel.CPU_LIMIT)),
            true);
    }

    /**
     * A NEW persistent engine a create deploys on {@code serverId}, its image and ceilings as its insert stores them
     * ({@link ManagedDatabase.Engine#createdImage}, {@link ManagedDatabase.Engine#createdLimits}): what the pick of its
     * host prices, so a host without room for what the row books is passed over, never refused at the insert.
     *
     * @param image the image asked for, null for its engine's created one
     * @param given the ceilings asked for, none for its engine's
     */
    public static @NonNull EngineHost created(ManagedDatabase.@NonNull Engine engine, @Nullable String image,
                                              int serverId, @NonNull ResourceLimits given, boolean shared) {
        return new EngineHost(shared ? DatabaseEngineModel.MODEL_ID : DatabaseModel.MODEL_ID, 0, "new", engine,
            engine.createdImage(image), false, "", "", "", serverId, engine.createdLimits(given, false), shared);
    }

    /**
     * The host SERVING a managed database record, whatever its placement.
     *
     * @throws IllegalStateException for a shared record whose engine row is missing -- a
     *         dangling binding is a defect to name, never a dedicated host to guess -- and
     *         IllegalArgumentException for an unknown engine token. The instance READS
     *         (DatabaseInstances.owned, handleOf, liveStatus) do not throw for either: they go
     *         through {@link #placementsOf} and answer "no engine" instead.
     */
    public static @NonNull EngineHost serving(@NonNull Row database) {
        if (!DatabaseModel.isShared(database)) {
            return dedicated(database);
        }
        Integer engineId = database.get(DatabaseModel.ENGINE_ID);
        Row engine = engineId == null ? null
            : Models.get(DatabaseEngineModel.class).findById(engineId);
        if (engine == null) {
            throw new IllegalStateException("Managed database '"
                + database.get(DatabaseModel.NAME) + "' is shared but its engine "
                + engineId + " does not exist");
        }
        return ofEngine(engine);
    }

    /**
     * The image a managed database runs, as a read shows it: a shared one's server's, whatever its own column says.
     *
     * @return its own column's image for a shared record whose server is gone, which runs nothing
     */
    public static @NonNull String runningImage(@NonNull Row database) {
        ManagedDatabase.Engine engine = ManagedDatabase.engineOf(database);
        if (DatabaseModel.isShared(database)) {
            Integer engineId = database.get(DatabaseModel.ENGINE_ID);
            Row server = engineId == null ? null : Models.get(DatabaseEngineModel.class).findById(engineId);
            return server == null ? engine.imageOf(database.get(DatabaseModel.IMAGE)) : DatabaseEngines.runningImage(server);
        }
        return dedicated(database).resolvedImage();
    }

    /**
     * The product record that owns a host's engine instance.
     *
     * @param model the owner's model: a dedicated database record, or a shared engine row
     * @param id    that record's id
     */
    public record Owner(@NonNull Identifier model, int id) {
    }

    /**
     * Where one record's host would be: the owner of its engine instance, the engine token and the stored host id
     * (null: the local daemon).
     *
     * @param owner    the product record owning the engine instance
     * @param token    the engine token {@link #dedicated} or {@link #ofEngine} would parse
     * @param serverId the stored host id
     */
    public record Placement(@NonNull Owner owner, @Nullable String token, @Nullable Integer serverId) {

        /**
         * Whether {@link #dedicated} or {@link #ofEngine} resolves this placement without throwing: in practice, whether
         * its engine token is known. The stored host check only mirrors their canonicalHostId; both server_id columns
         * reference servers.id, so a stored host id always names a server.
         *
         * @param servers the hosts read through {@link HostModel#hostsByStoredId}, this stored host id among them
         */
        public boolean resolves(@NonNull Map<@Nullable Integer, Row> servers) {
            return ManagedDatabase.Engine.forToken(this.token) != null && servers.containsKey(this.serverId);
        }
    }

    /**
     * THE non-throwing owner-key resolution of {@link #serving}, for one record or a page of them: each managed
     * database record's placement, in one read of the named shared engines. The caller reads the hosts (with whatever
     * else it needs from the servers table) and keeps the placements that {@link Placement#resolves}.
     *
     * AIDEV-NOTE: a placement that does not resolve is exactly where {@link #serving} THROWS (an unknown engine
     * token); a shared record naming no engine, or one whose engine row is missing, has no placement at all. Every
     * verdict reads both as "no engine". The single and page reads (DatabaseInstances.owned and ownedAmong) both go
     * through here, so they cannot judge apart.
     *
     * @return database id to its host's placement; a shared record naming no engine or whose engine row is missing is
     *         absent
     */
    public static @NonNull Map<Integer, Placement> placementsOf(@NonNull List<? extends Row> databases) {
        Set<Integer> engineIds = new LinkedHashSet<>();
        for (Row database : databases) {
            if (DatabaseModel.isShared(database) && database.get(DatabaseModel.ENGINE_ID) != null) {
                engineIds.add(database.get(DatabaseModel.ENGINE_ID));
            }
        }
        Map<Integer, List<Row>> engines = engineIds.isEmpty() ? Map.of()
            : KeyedRows.byAsked(Models.get(DatabaseEngineModel.class).find(), DatabaseEngineModel.ID, engineIds);
        Map<Integer, Placement> placements = new HashMap<>();
        for (Row database : databases) {
            Integer id = database.get(DatabaseModel.ID);
            if (id == null) {
                continue;
            }
            if (!DatabaseModel.isShared(database)) {
                placements.put(id, new Placement(new Owner(DatabaseModel.MODEL_ID, id),
                    database.get(DatabaseModel.ENGINE), database.get(DatabaseModel.HOST_ID)));
                continue;
            }
            Integer engineId = database.get(DatabaseModel.ENGINE_ID);
            List<Row> found = engineId == null ? null : engines.get(engineId);
            if (found != null && !found.isEmpty()) {
                placements.put(id, engineHosted(found.get(0)));
            }
        }
        return placements;
    }

    /** The placement of one shared engine row's own instance. */
    private static @NonNull Placement engineHosted(@NonNull Row engine) {
        return new Placement(new Owner(DatabaseEngineModel.MODEL_ID, engine.get(DatabaseEngineModel.ID)),
            engine.get(DatabaseEngineModel.ENGINE), engine.get(DatabaseEngineModel.HOST_ID));
    }

    /**
     * {@link #placementsOf} for shared engine rows: each engine owns its own instance. Reads nothing.
     *
     * @return engine id to its placement
     */
    public static @NonNull Map<Integer, Placement> placementsOfEngines(@NonNull List<? extends Row> engines) {
        Map<Integer, Placement> placements = new HashMap<>();
        for (Row engine : engines) {
            if (engine.get(DatabaseEngineModel.ID) != null) {
                placements.put(engine.get(DatabaseEngineModel.ID), engineHosted(engine));
            }
        }
        return placements;
    }

    /** The named data volume of a persistent host; keyed to the NAME so it outlives runtime rows. */
    public @NonNull String dataVolume() {
        return this.shared
            ? ControllerScope.handle(ControllerScope.KIND_DB_ENGINE, this.name) + "-data"
            : DatabaseInstances.dataVolumeOf(this.name);
    }

    /** The instance record's name: recognisable in the admin list, never an identity. */
    public @NonNull String instanceName() {
        return (this.shared ? "dbengine-" : "db-") + this.name;
    }

    /** The image to run: the declared one, else what a row naming none runs. */
    public @NonNull String resolvedImage() {
        return this.engine.imageOf(this.image);
    }

    /**
     * The login a dump loads into one of this host's databases as.
     *
     * @param ownerRole the role what the load creates must belong to while it runs as {@code user}, null for none
     */
    public record Load(@NonNull String user, @NonNull String password, @Nullable String ownerRole) {
    }

    /**
     * THE login a dump loads into {@code database} as: a dedicated host's root is the record's own user; on a shared
     * engine an engine whose load can log in as the record's own user does ({@link ManagedDatabase.Engine#loadsAsOwner}),
     * so SQL a tenant wrote never runs as the root that reaches every other tenant's database there (a role set for the
     * session is undone by the dump's own RESET ROLE).
     */
    public @NonNull Load loadInto(@NonNull Row database) {
        return loadAs(Objects.toString(database.get(DatabaseModel.DB_USER), ""),
            Objects.toString(database.get(DatabaseModel.DB_PASSWORD), ""));
    }

    /** {@link #loadInto} for a database whose user and password are these: a move landing it under a renamed user. */
    public @NonNull Load loadAs(@NonNull String user, @NonNull String password) {
        if (!this.shared) {
            return new Load(this.rootUser, this.rootPassword, null);
        }
        return this.engine.loadsAsOwner() ? new Load(user, password, null)
            : new Load(this.rootUser, this.rootPassword, user);
    }

    /** This host as it would run on another server: what a move of its database with its app lands there. */
    public @NonNull EngineHost onServer(int targetServerId) {
        return new EngineHost(this.ownerModel, this.ownerId, this.name, this.engine, this.image, this.ephemeral,
            this.rootUser, this.rootPassword, this.initDatabase, targetServerId, this.limits, this.shared);
    }
}
