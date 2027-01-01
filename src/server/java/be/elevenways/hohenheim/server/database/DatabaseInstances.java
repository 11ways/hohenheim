package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.instance.ContainerVolumeMoves;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.PlaintextEnvironments;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Collection;

/**
 * The wiring between the managed-DATABASE tier and the canonical runtime-resource
 * contract: every engine PROCESS ({@link EngineHost}: a dedicated database record's own
 * container, or a shared {@link DatabaseEngineModel}) IS an owned
 * {@code hohenheim:database_container} instance, deployed and destroyed through
 * {@link InstanceService}. The product records keep their halves -- name, credentials,
 * engine vocabulary, backups, restore, attachments -- and never talk to the daemon
 * about their own container.
 *
 * What the tier GAINED by lowering, none of which it had before: the fenced outcome
 * write (a stale controller's provision cannot stick), the host lease, the port ledger's
 * record-after claim under the INSTANCE owner with its {@code releasing} park, host
 * capacity booking (charge == cap: an engine states no reservation), the reconciler's
 * instance classification, the
 * kernel-verified isolation sweep's instance lane, and the verified-destroy discipline
 * with its named refusals.
 *
 * AIDEV-NOTE: entries here run inside {@code GeneratedRows.as(...)} for the same reason
 * SiteInstances does -- the database tier's own authority gate (the admin resource)
 * already judged the record write, and the runtime convergence that follows is system
 * work. Without the scope the instance-tier tenant gates would judge a system
 * consequence as a tenant write.
 *
 * AIDEV-NOTE: the engine's environment never enters {@code instances.settings}: not the
 * PASSWORDS, and since 2026-09-24 not the root user or init database either. It rides the
 * instance-variable SECRET lane ({@link InstanceVariableModel#SECRET_VALUE}, the
 * statically declared encrypted column) and merge into the container environment at
 * deploy through {@code InstanceVariables.applyToSettings}. The pre-lowering shape put
 * the password straight into the container spec at provision time; putting it into the
 * settings JSON instead would have been a second PLAINTEXT copy of a credential the
 * database record itself stores encrypted.
 *
 * AIDEV-NOTE (2026-09-02): the database-id entry points ({@link #owned(int)},
 * {@link #handleOf(int)}, {@link #liveStatus(int)}) answer for the instance SERVING that
 * database: its own for a dedicated record, the shared engine's for a shared one. That
 * is the one resolution every consumer (injection, link networks, port refresh, the
 * admin list) needs, and none of them branch on the placement themselves.
 */
public final class DatabaseInstances {

    /** The GeneratedRows source token, and the Accountability origin of every write here. */
    public static final String SOURCE = "database";

    private DatabaseInstances() {
    }

    private static boolean installed;

    /** Install the shared owned-instance funnel and the kept engine's trash (MODULES stage); idempotent. */
    public static synchronized void install() {
        OwnedInstances.install();
        if (installed) {
            return;
        }
        installed = true;
        DatabaseModel.SCHEMA.addBeforeWriteHook(DatabaseInstances::engineFollowsItsDatabase);
    }

    /**
     * Takes a dedicated database's engine instance into the trash with the database and back out of it with it, in the
     * database's own write: the framework's trash releases the engine's instance slot and booked memory, its restore
     * claims them again or refuses in words. Trashed, it leaves every network of one's own it was on, and the database
     * keeps their names (DatabaseModel.LEFT_NETWORKS), so its page says it must be added again after a restore.
     *
     * AIDEV-NOTE: only the ROW goes to the trash. Its stopped container and its data folder stay on the host (a kept
     * engine, {@link #keptBy}): the reconciler counts its container no orphan ({@link #isKept}), nothing starts it
     * ({@link #poweredInstance} refuses in words), and a delete for good removes it ({@link #destroyFor}). This writes
     * rows only, never the daemon, because it runs inside the database's (and its app's) transaction: its places on
     * networks go with it (OwnNetworks.leaveForTrash), the card of its stopped container taken off once that commits,
     * and a restore brings it back on none.
     */
    private static void engineFollowsItsDatabase(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || !row.isWritten(DatabaseModel.DELETED_AT)) {
            return;
        }
        Row stored = StoredRows.of(Models.get(DatabaseModel.class), row);
        boolean trashing = row.get(DatabaseModel.DELETED_AT.getName()) != null;
        if (stored == null || DatabaseModel.isShared(stored)
                || trashing == DatabaseModel.SOFT_DELETE.isTrashed(stored)) {
            return;
        }
        EngineHost host = EngineHost.dedicated(stored);
        Row engine = trashing ? ownedBy(host) : keptBy(host);
        if (engine == null) {
            return;
        }
        List<String> left = new ArrayList<>();
        OwnedInstances.inScopeUnchecked(SOURCE, host.ownerModel(), host.ownerId(), () -> {
            Row current = Objects.requireNonNull(StoredRows.byId(Models.get(InstanceModel.class),
                (Integer) engine.get(InstanceModel.ID)), "the engine instance row");
            if (trashing) {
                InstanceModel.SOFT_DELETE.trash(current);
                left.addAll(OwnNetworks.leaveForTrash(current.get(InstanceModel.ID)));
            } else {
                InstanceModel.SOFT_DELETE.restore(current);
            }
        });
        if (!left.isEmpty()) {
            row.set(DatabaseModel.LEFT_NETWORKS, String.join("\n", left));
        }
    }

    /**
     * The engine instance a dedicated database kept in the trash keeps beside it: the newest trashed one it owns on its
     * server, trashed no earlier than the database itself.
     *
     * AIDEV-NOTE: an owner keeps the engine rows destroyed before (a move's old engine, a deleted copy) in the trash
     * too; only the one trashed with the database is kept, which its trash time tells.
     *
     * @return null for a live or a shared database, or one whose engine was not kept
     * @since 0.10.0
     */
    public static @Nullable Row keptBy(@NonNull EngineHost host) {
        if (host.shared() || !DatabaseModel.MODEL_ID.equals(host.ownerModel())) {
            return null;
        }
        Row database = StoredRows.byId(Models.get(DatabaseModel.class), host.ownerId());
        Instant since = database == null ? null : DatabaseModel.SOFT_DELETE.trashedAt(database);
        if (since == null) {
            return null;
        }
        List<Row> trashed = Models.get(InstanceModel.class).find().onlyTrashed().noCache()
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(host.ownerModel().toString()))
            .where(InstanceModel.GENERATED_FOR_ID.eq(host.ownerId()))
            .orderBy(InstanceModel.ID, SortOrder.DESC).all();
        List<Integer> hosts = new ArrayList<>();
        for (Row instance : trashed) {
            hosts.add(instance.get(InstanceModel.HOST_ID));
        }
        return keptOf(trashed, since, host.serverId(), HostModel.canonicalHostIds(hosts));
    }

    /**
     * @return whether a trashed instance is the engine a dedicated database kept in the trash keeps: its container is
     *         no orphan while the database is kept
     * @since 0.10.0
     */
    public static boolean isKept(int instanceId) {
        Row instance = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
        return instance != null && keptAmong(List.of(instance)).contains(instanceId);
    }

    /**
     * {@link #isKept} of many instances at once (the rows of a Trash page): one read of their databases and one of
     * the engines those keep, whatever the count.
     *
     * @return the ids of the instances among these that a dedicated database kept in the trash keeps
     */
    public static @NonNull Set<Integer> keptAmong(@NonNull Collection<? extends Row> instances) {
        Set<Integer> asked = new LinkedHashSet<>();
        Set<Integer> owners = new LinkedHashSet<>();
        for (Row instance : instances) {
            if (InstanceModel.SOFT_DELETE.isTrashed(instance)
                    && DatabaseModel.MODEL_ID.toString().equals(instance.get(InstanceModel.GENERATED_FOR_MODEL))
                    && instance.get(InstanceModel.GENERATED_FOR_ID) instanceof Integer owner) {
                asked.add(instance.get(InstanceModel.ID));
                owners.add(owner);
            }
        }
        if (asked.isEmpty()) {
            return Set.of();
        }
        Map<Integer, Row> databases = new LinkedHashMap<>();
        for (Row database : Models.get(DatabaseModel.class).find().onlyTrashed().noCache()
                .where(DatabaseModel.ID.in(List.copyOf(owners))).all()) {
            if (!DatabaseModel.isShared(database)) {
                databases.put(database.get(DatabaseModel.ID), database);
            }
        }
        if (databases.isEmpty()) {
            return Set.of();
        }
        Map<Integer, List<Row>> trashed = new HashMap<>();
        List<Integer> hosts = new ArrayList<>();
        for (Row instance : Models.get(InstanceModel.class).find().onlyTrashed().noCache()
                .where(InstanceModel.GENERATED_FOR_MODEL.eq(DatabaseModel.MODEL_ID.toString()))
                .where(InstanceModel.GENERATED_FOR_ID.in(List.copyOf(databases.keySet())))
                .orderBy(InstanceModel.ID, SortOrder.DESC).all()) {
            trashed.computeIfAbsent(instance.get(InstanceModel.GENERATED_FOR_ID), owner -> new ArrayList<>())
                .add(instance);
            hosts.add(instance.get(InstanceModel.HOST_ID));
        }
        for (Row database : databases.values()) {
            hosts.add(database.get(DatabaseModel.HOST_ID));
        }
        Map<Integer, Integer> canonical = HostModel.canonicalHostIds(hosts);
        Set<Integer> kept = new LinkedHashSet<>();
        databases.forEach((id, database) -> {
            Row engine = keptOf(trashed.getOrDefault(id, List.of()),
                Objects.requireNonNull(DatabaseModel.SOFT_DELETE.trashedAt(database), "a trashed database"),
                canonical.get((Integer) database.get(DatabaseModel.HOST_ID)), canonical);
            if (engine != null && asked.contains((Integer) engine.get(InstanceModel.ID))) {
                kept.add(engine.get(InstanceModel.ID));
            }
        });
        return kept;
    }

    /**
     * THE pick of a kept engine among the trashed instances its database owns (newest first): the newest on the
     * database's server, trashed no earlier than the database itself.
     *
     * @param canonical each of their stored server ids to its canonical one
     */
    private static @Nullable Row keptOf(@NonNull List<Row> trashedNewestFirst, @NonNull Instant since, int serverId,
                                        @NonNull Map<@Nullable Integer, Integer> canonical) {
        for (Row instance : trashedNewestFirst) {
            Instant trashed = InstanceModel.SOFT_DELETE.trashedAt(instance);
            if (trashed != null && !trashed.isBefore(since)
                    && Objects.equals(canonical.get((Integer) instance.get(InstanceModel.HOST_ID)), serverId)) {
                return instance;
            }
        }
        return null;
    }

    // -- lookups --------------------------------------------------------------

    /**
     * The engine instance owned by one host record: the newest on the host's own server, else its only one anywhere.
     *
     * AIDEV-NOTE: the server comes first since a database moves with its app (DatabaseServerMoves): for the length of
     * the move its record owns its engine on the old server and the one the move made on the new server, and the
     * record's own server is the one that serves until the switch. The fallback to another server fails CLOSED: it
     * answers only an owner with ONE instance, never one of two, and only for a host on its owner's own stored server,
     * never a host a move pointed at another server ({@link EngineHost#onServer}); so no exec, power verb, destroy or
     * environment write meant for one copy of a database in a move can reach the other's engine, even once the copy
     * it named is gone.
     */
    public static @Nullable Row ownedBy(@NonNull EngineHost host) {
        List<Row> owned = OwnedInstances.ownedBy(host.ownerModel(), host.ownerId());
        Row on = onServer(owned, host.serverId());
        if (on != null || owned.size() != 1) {
            return on;
        }
        return host.serverId() == storedServerOf(host.ownerModel(), host.ownerId()) ? owned.get(0) : null;
    }

    /**
     * {@link #ownedBy} for a database record or a database server by its id, judged by its own stored server: what a
     * write to its engine instance (its folder's size limit, its volume move) and a read of it resolve.
     *
     * @param model {@code DatabaseModel} or {@code DatabaseEngineModel}
     * @return null when it owns none, or several and none on its server
     */
    public static @Nullable Row ownedByRecord(@NonNull Identifier model, int ownerId) {
        return chosen(OwnedInstances.ownedBy(model, ownerId), storedServerOf(model, ownerId));
    }

    /** @return the canonical server a database record or database server stores, the local one when it stores none */
    private static int storedServerOf(@NonNull Identifier model, int ownerId) {
        Object server;
        if (DatabaseModel.MODEL_ID.equals(model)) {
            Row database = Models.get(DatabaseModel.class).findById(ownerId);
            server = database == null ? null : database.get(DatabaseModel.HOST_ID);
        } else if (DatabaseEngineModel.MODEL_ID.equals(model)) {
            Row engine = Models.get(DatabaseEngineModel.class).findById(ownerId);
            server = engine == null ? null : engine.get(DatabaseEngineModel.HOST_ID);
        } else {
            throw new IllegalArgumentException("No database tier owner model: " + model);
        }
        return HostModel.canonicalHostId((Integer) server);
    }

    /** @return the newest of these instances (newest first) on the server, else the only one, else null */
    private static @Nullable Row chosen(@NonNull List<Row> owned, int serverId) {
        Row on = onServer(owned, serverId);
        return on != null || owned.size() != 1 ? on : owned.get(0);
    }

    /** The newest engine instance a host record owns on the host's own server, or null when it owns none there. */
    public static @Nullable Row ownedOn(@NonNull EngineHost host) {
        return onServer(OwnedInstances.ownedBy(host.ownerModel(), host.ownerId()), host.serverId());
    }

    /** @return the first of these instances (newest first) running on the server, null when none does */
    private static @Nullable Row onServer(@NonNull List<Row> owned, int serverId) {
        if (owned.isEmpty()) {
            return null;
        }
        List<Integer> stored = new ArrayList<>();
        for (Row instance : owned) {
            stored.add(instance.get(InstanceModel.HOST_ID));
        }
        Map<Integer, Integer> canonical = HostModel.canonicalHostIds(stored);
        for (Row instance : owned) {
            if (canonical.get((Integer) instance.get(InstanceModel.HOST_ID)) == serverId) {
                return instance;
            }
        }
        return null;
    }

    /**
     * Which SHARED databases still own the dedicated engine instance a move left being destroyed and then held
     * (UnfinishedDestroys): the leftover their FINISH_OLD_ENGINE action retries. One grouped read for all.
     *
     * @return per database, in order
     */
    public static @NonNull List<Boolean> holdOldEngines(@NonNull List<? extends Row> databases) {
        List<Integer> shared = new ArrayList<>();
        for (Row database : databases) {
            Integer id = database.get(DatabaseModel.ID);
            if (id != null && DatabaseModel.isShared(database)) {
                shared.add(id);
            }
        }
        Map<Integer, Row> owned = shared.isEmpty() ? Map.of()
            : OwnedInstances.soleOwnedAmong(DatabaseModel.MODEL_ID, shared);
        List<Boolean> held = new ArrayList<>(databases.size());
        for (Row database : databases) {
            Row instance = DatabaseModel.isShared(database) ? owned.get(database.get(DatabaseModel.ID)) : null;
            held.add(instance != null && InstanceModel.isTerminating(instance)
                && InstanceModel.stoppageCauseOf(instance) == HohenheimActivityAction.DESTROY_UNFINISHED);
        }
        return held;
    }

    /**
     * The instance SERVING a managed database (its own, or its shared engine's), or null
     * when there is none yet or its placement does not resolve ({@link EngineHost#placementsOf}).
     *
     * AIDEV-NOTE: this never throws, where {@link EngineHost#serving} does for a binding that
     * cannot resolve (an unknown engine token, or a shared record whose engine row is missing):
     * such a record is answered "no engine", and so are its {@link #handleOf(int)},
     * {@link #liveStatus(int)}, DatabaseLinkNetworks.refreshDatabasePort and
     * DatabaseEnvInjection, which read through here.
     */
    public static @Nullable Row owned(int databaseId) {
        Row database = Models.get(DatabaseModel.class).findById(databaseId);
        return database == null ? null : ownedAmong(List.of(database)).get(databaseId);
    }

    /**
     * {@link #owned(int)} for a page of database records at once: the instance serving each (its own for a dedicated
     * record, its shared engine's for a shared one) -- what a list asking every row's verdict reads, never a lookup
     * per row.
     *
     * @return database id to its serving instance; a database nothing serves yet is absent
     */
    public static @NonNull Map<Integer, Row> ownedAmong(@NonNull List<? extends Row> databases) {
        return servingAmong(EngineHost.placementsOf(databases)).instances();
    }

    /**
     * The instances serving placed host records, with the hosts that judged them.
     *
     * @param instances key to its serving instance; a key whose placement does not resolve, or whose owner owns no
     *                  instance, is absent
     * @param servers   stored host id (null: the local daemon) to its server row, for the placements' hosts and the
     *                  serving instances' own
     */
    public record Serving(@NonNull Map<Integer, Row> instances, @NonNull Map<@Nullable Integer, Row> servers) {

        /** @return the host row an engine instance runs on, null when it names no server */
        public @Nullable Row hostOf(@NonNull Row instance) {
            return this.servers.get(instance.get(InstanceModel.HOST_ID));
        }
    }

    /**
     * THE resolution behind {@link #ownedAmong} and the database verdicts: the newest live instance each placement's
     * owner owns on the placement's own server, else its only one anywhere (one grouped read per owner model, see
     * {@link #ownedBy}), then ONE read of the servers for both the placements' stored hosts and those instances' own;
     * a placement that does not resolve ({@link EngineHost.Placement#resolves}) keeps no instance.
     *
     * @param placements a key (a database or engine id) to its host's placement
     */
    public static @NonNull Serving servingAmong(@NonNull Map<Integer, EngineHost.Placement> placements) {
        Map<Identifier, Set<Integer>> byModel = new LinkedHashMap<>();
        for (EngineHost.Placement placement : placements.values()) {
            byModel.computeIfAbsent(placement.owner().model(), model -> new LinkedHashSet<>())
                .add(placement.owner().id());
        }
        Map<Identifier, Map<Integer, List<Row>>> owned = new HashMap<>();
        byModel.forEach((model, ids) -> owned.put(model, OwnedInstances.allOwnedAmong(model, ids)));
        List<Integer> serverIds = new ArrayList<>();
        placements.forEach((key, placement) -> {
            serverIds.add(placement.serverId());
            for (Row instance : owned.get(placement.owner().model()).getOrDefault(placement.owner().id(), List.of())) {
                serverIds.add(instance.get(InstanceModel.HOST_ID));
            }
        });
        Map<Integer, Row> servers = serverIds.isEmpty() ? new HashMap<>() : HostModel.hostsByStoredId(serverIds);
        Map<Integer, Row> instances = new HashMap<>();
        placements.forEach((key, placement) -> {
            List<Row> candidates = owned.get(placement.owner().model())
                .getOrDefault(placement.owner().id(), List.of());
            if (candidates.isEmpty() || !placement.resolves(servers)) {
                return;
            }
            Row home = servers.get(placement.serverId());
            // The only instance when the home server holds none, never one of several (see ownedBy).
            Row chosen = candidates.size() == 1 ? candidates.get(0) : null;
            for (Row candidate : candidates) {
                Row server = servers.get((Integer) candidate.get(InstanceModel.HOST_ID));
                if (home != null && server != null
                        && Objects.equals(home.get(HostModel.ID), server.get(HostModel.ID))) {
                    chosen = candidate;
                    break;
                }
            }
            if (chosen != null) {
                instances.put(key, chosen);
            }
        });
        return new Serving(instances, servers);
    }

    /**
     * THE container handle serving a managed database, and (via Docker's embedded DNS
     * on any shared user-defined network) the hostname a joined container reaches it
     * under.
     *
     * @return null when nothing serves the database yet, and (unlike {@link EngineHost#serving},
     *         which throws) for a binding that cannot resolve too (an unknown engine token, a missing
     *         engine row; see {@link #owned(int)}) -- callers must treat that as "no engine to reach",
     *         never as a name to guess
     */
    public static @Nullable String handleOf(int databaseId) {
        return handleOf(owned(databaseId));
    }

    /** {@link #handleOf(int)} for a host record. */
    public static @Nullable String handleOf(@NonNull EngineHost host) {
        return handleOf(ownedBy(host));
    }

    private static @Nullable String handleOf(@Nullable Row instance) {
        return instance == null ? null
            : ControllerScope.handle(ControllerScope.KIND_INSTANCE,
                instance.get(InstanceModel.ID));
    }

    /**
     * The inverse of {@link #owned(int)}: the managed databases this instance SERVES, its own dedicated record or
     * every record on its shared engine, kept only where it is the instance {@link #owned(int)} answers.
     *
     * AIDEV-NOTE: the serving filter is load-bearing. An owner keeps a superseded instance (a move's held old engine,
     * a destroy in flight) beside the one that serves, and a deploy of that one must not claim the databases.
     *
     * @return database ids in id order; empty for an instance no database tier owns
     */
    public static @NonNull List<Integer> servedBy(@NonNull Row instance) {
        String ownerModel = instance.get(InstanceModel.GENERATED_FOR_MODEL);
        Integer ownerId = instance.get(InstanceModel.GENERATED_FOR_ID);
        Integer instanceId = instance.get(InstanceModel.ID);
        if (ownerModel == null || ownerId == null || instanceId == null) {
            return List.of();
        }
        List<Row> candidates;
        if (DatabaseModel.MODEL_ID.toString().equals(ownerModel)) {
            Row database = Models.get(DatabaseModel.class).findById(ownerId);
            candidates = database == null ? List.of() : List.of(database);
        } else if (DatabaseEngineModel.MODEL_ID.toString().equals(ownerModel)) {
            candidates = DatabaseEngines.databasesOn(ownerId);
        } else {
            return List.of();
        }
        List<Integer> served = new ArrayList<>();
        ownedAmong(candidates).forEach((databaseId, serving) -> {
            if (instanceId.equals(serving.get(InstanceModel.ID))) {
                served.add(databaseId);
            }
        });
        served.sort(null);
        return served;
    }

    /** Live state of the instance serving a database; never throws (see {@link ContainerState}). */
    public static ManagedDatabase.@NonNull LiveStatus liveStatus(int databaseId) {
        return liveStatusOf(owned(databaseId));
    }

    /** {@link #liveStatus(int)} for a host record. */
    public static ManagedDatabase.@NonNull LiveStatus liveStatus(@NonNull EngineHost host) {
        return liveStatusOf(ownedBy(host));
    }

    /**
     * @param instance the instance serving a database ({@link #owned(int)}), null for none
     * @return whether it is meant to run: its record claims a workload, so one found down went down by itself, as a
     *         server the kernel killed does. False for one somebody stopped (the only thing that writes a server
     *         stopped), one never started and one being removed.
     */
    static boolean meantToRun(@Nullable Row instance) {
        return instance != null && InstanceModel.SERVABLE_STATUSES.contains(instance.get(InstanceModel.STATUS));
    }

    /** {@link #liveStatus(int)} for the instance serving it, null for none. */
    static ManagedDatabase.@NonNull LiveStatus liveStatusOf(@Nullable Row instance) {
        if (instance == null) {
            return new ManagedDatabase.LiveStatus(ContainerState.ABSENT, null);
        }
        try {
            InstanceStatus status = new InstanceService()
                .liveStatus(instance.get(InstanceModel.ID));
            return new ManagedDatabase.LiveStatus(status.state(), status.publishedPort(),
                status.liveness());
        } catch (RuntimeException unresolvable) {
            // An unaskable host (unknown server, untrusted SSH pin) is UNREACHABLE, never
            // "gone": absent and unreachable stay distinct identities.
            return new ManagedDatabase.LiveStatus(ContainerState.UNREACHABLE, null);
        }
    }

    // -- convergence ----------------------------------------------------------

    /**
     * Converge the host's owned engine instance and deploy it, retiring a dedicated
     * record's pre-lowering {@code hohenheim-{token}-db-{name}} container once.
     *
     * @return the published loopback host port the daemon handed the engine
     * @throws IOException when the deploy is refused (quota, capacity, fence, daemon) or
     *         the engine never reports ready; the caller flips the record to failed
     */
    public static int deploy(@NonNull EngineHost host) throws IOException {
        return deploy(host, false);
    }

    /**
     * {@link #deploy(EngineHost)}; {@code carriesNamedVolume} for a pre-lowering database adopted onto a new engine
     * instance, whose data is still the named volume an older Hohenheim made ({@link EngineHost#dataVolume}).
     */
    private static int deploy(@NonNull EngineHost host, boolean carriesNamedVolume) throws IOException {
        String serverName = HostModel.nameOf(host.serverId());
        try {
            int instanceId = reserveEngineRow(host, carriesNamedVolume);

            // Secrets AFTER the row exists (they key on its id) and BEFORE the deploy
            // reads them: applyToSettings merges them into the container environment.
            writeEngineEnvironment(instanceId, host);

            DockerClient docker = new HostService().clientFor(serverName);
            if (!host.shared()) {
                retireLegacyContainer(docker, serverName, host.name(), host.ownerId(),
                    Models.get(InstanceModel.class).findById(instanceId));
            }

            InstanceStatus status = OwnedInstances.inScope(SOURCE, host.ownerModel(),
                host.ownerId(), () -> new InstanceService().deploy(instanceId));
            Integer port = status.publishedPort();
            if (port == null) {
                throw new IOException("Database engine '" + host.name() + "' deployed but the"
                    + " daemon reports no published host port for it");
            }
            // The engine READINESS gate stays a product-tier concern, exactly like the
            // site tier's HTTP health probe stays in SiteReleases: the instance contract
            // answers "is the workload running", never "can this engine serve queries".
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);
            ManagedDatabase.awaitReady(docker, handle, host.engine(), host.rootUser(), host.rootPassword(),
                host.initDatabase(), 60_000);
            if (!host.shared()) {
                // A shared engine's databases get theirs as each is made (Engine#createLogicalCommand).
                makeExtensions(docker, handle, host);
            }
            return port;
        } catch (IOException failed) {
            throw failed;
        } catch (Violations refused) {
            throw new IOException("Database engine '" + host.name() + "' could not be deployed: "
                + refused.getMessage(), refused);
        } catch (RuntimeException | Error unchecked) {
            throw unchecked;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    /**
     * Makes the extensions a dedicated engine's database was made with ({@link ManagedDatabase.Engine#extensionsOf}
     * of its record) where its image offers them and the database lacks them; every deploy asks once, which makes
     * nothing once they are there or where the image offers none. A database that exists is never given one it was
     * not made with.
     *
     * AIDEV-NOTE: an engine that cannot be asked which extensions it offers does not fail its deploy: the database
     * serves without them, as every database made before them did. Only a make that was asked for and failed does.
     *
     * @throws IOException naming the engine when an extension its image offers could not be made
     */
    private static void makeExtensions(@NonNull DockerClient docker, @NonNull String handle, @NonNull EngineHost host)
            throws IOException {
        // A dedicated host's owner is its database record (EngineHost#dedicated); a record gone makes nothing.
        Row database = Models.get(DatabaseModel.class).findById(host.ownerId());
        List<String> command = database == null ? null : host.engine().extensionsCommand(host.rootUser(),
            host.initDatabase(), host.engine().extensionsOf(database.get(DatabaseModel.EXTENSIONS)));
        if (command == null) {
            return;
        }
        DockerClient.ExecResult result = docker.exec(handle, command, host.engine().dumpEnv(host.rootPassword()),
            DockerClient.LONG_OP_TIMEOUT_MS);
        if (result.exitCode() == ManagedDatabase.Engine.EXTENSIONS_UNASKED_EXIT) {
            Blast.log("DB-ENGINE:", host.name(), "could not be asked which extensions it offers; none made -",
                result.stderr().trim());
            return;
        }
        if (result.exitCode() != 0) {
            throw new IOException("Database engine '" + host.name() + "' could not make its extensions (exit "
                + result.exitCode() + "): " + (result.stderr() + " " + result.stdout()).trim());
        }
    }

    /** {@link #deploy(EngineHost)} for a DEDICATED database record with these ceilings. */
    public static int deploy(@NonNull Row database, @NonNull ResourceLimits limits)
            throws IOException {
        return deploy(dedicatedWith(database, limits));
    }

    /**
     * Converge the host's owned engine INSTANCE ROW, and nothing else: no daemon call,
     * no image pull, no readiness wait. This is the half that is TRANSACTIONAL and can be
     * refused -- the owner's instance quota and the host's memory booking both charge on
     * this write -- which is why the allocation funnels run it INLINE while the
     * container work stays in the background.
     *
     * AIDEV-NOTE: splitting it out fixed a silent-success shape on the admin path too.
     * createAsync used to answer "created" and then discover the refusal on a pool thread,
     * so an operator whose host was out of memory got a record that quietly flipped to
     * FAILED instead of a named refusal on the form they were looking at.
     *
     * @return the id of the engine instance row
     * @throws Violations quota, capacity, fence or attribution refusals, unwrapped, so the
     *         funnel can render them on the field they belong to
     */
    public static int reserveEngineRow(@NonNull EngineHost host) throws Exception {
        return reserveEngineRow(host, false);
    }

    /**
     * {@link #reserveEngineRow(EngineHost)}, a persistent engine's data folder declared on its instance: a new
     * engine's at once, while one an older Hohenheim deployed keeps its named volume in its settings until the move
     * carries it ({@link DatabaseContainerKind#namedVolumesToMove}).
     *
     * @param carriesNamedVolume whether a NEW instance takes over the host's named volume (a pre-lowering database)
     */
    private static int reserveEngineRow(@NonNull EngineHost host, boolean carriesNamedVolume) throws Exception {
        return OwnedInstances.inScope(SOURCE, host.ownerModel(), host.ownerId(), () -> {
            Row instance = ownedOn(host);
            Object kept = null;
            Map<String, Object> numbers = new LinkedHashMap<>();
            if (instance == null) {
                instance = Models.get(InstanceModel.class).createEmptyRow();
                kept = carriesNamedVolume && !host.ephemeral() ? host.dataVolume() : null;
            } else {
                Map<String, Object> stored = InstanceModel.settingsOf(instance);
                kept = stored.get(DatabaseContainerKind.LEGACY_DATA_VOLUME);
                for (IntegerField number : DatabaseContainerKind.OWN_NUMBERS) {
                    Object set = stored.get(number.getName());
                    if (set != null) {
                        numbers.put(number.getName(), set);
                    }
                }
            }
            instance.set(InstanceModel.NAME, host.instanceName());
            instance.set(InstanceModel.KIND, DatabaseContainerKind.ID.toString());
            instance.set(InstanceModel.HOST_ID, host.serverId());
            // A managed database that dies unobserved must come back: the workloads
            // attached to it are down until it does, and there is no operator "stop"
            // story where keeping a crashed engine down is the wanted outcome.
            instance.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART);
            Map<String, Object> settings = desiredSettings(host);
            boolean unmoved = kept instanceof String name && !name.isBlank();
            if (unmoved) {
                settings.put(DatabaseContainerKind.LEGACY_DATA_VOLUME, kept);
            }
            // Set on the server alone (storeNumber), so no owner's record brings them back.
            settings.putAll(numbers);
            Integer stored = instance.get(InstanceModel.ID);
            boolean declaresFolder = !host.ephemeral() && !unmoved && (stored == null
                || !InstanceVolumes.declaredPaths(stored).containsKey(DatabaseContainerKind.DATA_FOLDER));
            if (declaresFolder && stored == null) {
                // AIDEV-NOTE: the kind's own placement verdict, asked before a NEW engine is stored: one whose data
                // folder its host cannot hold would only fail on the pool thread and then keep its record, since its
                // verified destroy cannot remove a folder on that host either.
                Objects.requireNonNull(InstanceKinds.getHandler(DatabaseContainerKind.ID.toString()),
                    "the database container kind is registered")
                    .requirePlaceableOn(HostModel.nameOf(host.serverId()), settings, true);
            }
            instance.set(InstanceModel.SETTINGS, settings);
            InstanceModel.saveConfiguration(instance);
            int instanceId = instance.get(InstanceModel.ID);
            if (declaresFolder) {
                InstanceVolumes.declare(instanceId, DatabaseContainerKind.DATA_FOLDER,
                    host.engine().dataPath(host.resolvedImage()), null,
                    false);
            }
            return instanceId;
        });
    }

    /**
     * Stores a number a person sets on a shared server ({@link DatabaseContainerKind#OWN_NUMBERS}): used from its next
     * restart, nothing that runs is touched. Storing what stands already writes nothing.
     *
     * @param limit the number, null for the one worked out from its memory
     * @throws Violations {@code connection_limit_no_server} when the record owns no engine instance to hold it
     */
    static void storeNumber(@NonNull EngineHost host, @NonNull IntegerField number, @Nullable Integer limit) {
        String name = number.getName();
        Row instance = ownedBy(host);
        if (instance == null) {
            throw Violations.ofField(name, limit, HohenheimMicrocopy.VIOLATIONS.of("connection_limit_no_server"));
        }
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(instance));
        if (Objects.equals(RawValues.parsedInt(settings.get(name)), limit)) {
            return;
        }
        if (limit == null) {
            settings.remove(name);
        } else {
            settings.put(name, limit);
        }
        OwnedInstances.inScopeUnchecked(SOURCE, host.ownerModel(), host.ownerId(), () -> {
            instance.set(InstanceModel.SETTINGS, settings);
            InstanceModel.saveConfiguration(instance);
        });
    }

    /**
     * {@link #reserveEngineRow(EngineHost)} for a DEDICATED database record with these
     * ceilings (the resize lane reserves BEFORE it writes the new ceilings to the row).
     *
     * @throws IllegalStateException for a shared record: it owns no engine row, its
     *         engine's ceilings are resized on the engine
     */
    public static int reserveEngineRow(@NonNull Row database, @NonNull ResourceLimits limits)
            throws Exception {
        return reserveEngineRow(dedicatedWith(database, limits));
    }

    private static @NonNull EngineHost dedicatedWith(@NonNull Row database,
                                                     @NonNull ResourceLimits limits) {
        if (DatabaseModel.isShared(database)) {
            throw new IllegalStateException("Managed database '" + database.get(DatabaseModel.NAME)
                + "' is a logical database on a shared engine and owns no engine instance");
        }
        EngineHost own = EngineHost.dedicated(database);
        return new EngineHost(own.ownerModel(), own.ownerId(), own.name(), own.engine(),
            own.image(), own.ephemeral(), own.rootUser(), own.rootPassword(), own.initDatabase(),
            own.serverId(), limits, false);
    }

    /**
     * Verified end of life of a host's engine instance, called explicitly by the owning
     * tier's destroy (the GameDomains.deleteForInstance shape: the instance soft-deletes,
     * so nothing else would ever clean it up). The container is removed or observed
     * absent, the ledger claims are released fully, and the data volume follows when
     * asked -- also verified.
     *
     * @throws IOException when the daemon cannot confirm a teardown; the caller KEEPS the
     *         record (it holds the only copy of the credentials) and retries
     */
    public static void destroyFor(@NonNull EngineHost host, boolean removeData)
            throws IOException {
        destroyFor(host, removeData, UnfinishedDestroys.Policy.AUTOMATIC);
    }

    /**
     * {@link #destroyFor(EngineHost, boolean)}, the engine instance destroyed under {@code policy}: the owner's
     * requested Delete is the one way to retry an engine instance whose destroy was left unfinished.
     */
    public static void destroyFor(@NonNull EngineHost host, boolean removeData,
                                  UnfinishedDestroys.@NonNull Policy policy) throws IOException {
        destroyFor(host, removeData, policy, () -> {});
    }

    /**
     * {@link #destroyFor(EngineHost, boolean, UnfinishedDestroys.Policy)} with a test seam: {@code beforeClaim} runs
     * between reading the owned instance and claiming it, the window another finish of its destroy can end it in.
     */
    public static void destroyFor(@NonNull EngineHost host, boolean removeData,
                                  UnfinishedDestroys.@NonNull Policy policy, @NonNull Runnable beforeClaim)
            throws IOException {
        String serverName = HostModel.nameOf(host.serverId());
        Row instance = ownedBy(host);
        // A database kept in the trash keeps its engine's row there and its stopped container on the host.
        Row kept = instance == null ? keptBy(host) : null;
        if (instance != null) {
            int instanceId = instance.get(InstanceModel.ID);
            beforeClaim.run();
            try {
                OwnedInstances.inScope(SOURCE, host.ownerModel(), host.ownerId(), () -> {
                    new InstanceService().destroy(instanceId, policy);
                    return null;
                });
            } catch (Violations refused) {
                // AIDEV-NOTE: an automatic finish of the same destroy (a move's cleanup) can end the instance between
                // the read above and this claim, which then refuses it as missing though the teardown asked for is
                // done. Only that refusal of an instance a fresh read finds no longer live counts as done.
                if (!InstanceOperationLock.refusedAsEnded(refused, instanceId)) {
                    throw new IOException(refused.getMessage(), refused);
                }
                Blast.log("DB: engine instance", instanceId, "of", host.name(),
                    "was ended by another finish of its destroy first");
            } catch (RuntimeException | Error unchecked) {
                throw unchecked;
            } catch (Exception e) {
                throw new IOException(e);
            }
        } else if (kept != null) {
            removeKeptContainer(kept);
        }
        Row engine = instance != null ? instance : kept;
        if (!host.shared()) {
            // The pre-lowering container, if this database never re-deployed after the
            // lowering: removed only when the daemon still attributes it to this record.
            retireLegacyContainer(new HostService().clientFor(serverName), serverName, host.name(), host.ownerId(),
                engine == null ? null : StoredRows.byId(Models.get(InstanceModel.class), engine.get(InstanceModel.ID)));
        }
        if (removeData && engine != null) {
            // Its data folder, and a named volume no move carried yet, once the engine is verifiably gone.
            Row stored = StoredRows.byId(Models.get(InstanceModel.class), engine.get(InstanceModel.ID));
            if (stored != null) {
                try {
                    OwnedInstances.inScope(SOURCE, host.ownerModel(), host.ownerId(),
                        () -> InstanceService.removeData(stored));
                } catch (Violations refused) {
                    throw new IOException(refused.getMessage(), refused);   // the data is NOT gone, nor the record
                } catch (RuntimeException | Error unchecked) {
                    throw unchecked;
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
        }
        if (removeData && engine == null && !host.ephemeral()) {
            // A pre-lowering database no adoption ever gave an engine instance keeps the named volume an older
            // Hohenheim made (dataVolume): it goes too, or a delete with data would leave the data behind unsaid.
            try {
                new HostService().clientFor(serverName).removeVolume(host.dataVolume(), true);
            } catch (DockerClient.ApiException e) {
                if (!e.isNotFound()) {
                    throw e;   // refused: the data is NOT gone, so neither is the record
                }
            }
        }
    }

    /**
     * Removes the stopped container of a kept engine, which no instance funnel reaches as its row is in the trash: only
     * when the daemon attributes it to that row, keeping every volume it mounts (what its image's volumes held is
     * carried into its kept ones, any other anonymous one noted on its row), then its port claims, as a destroy
     * releases them.
     *
     * @throws IOException when the container is not attributably that engine's or the daemon cannot be asked
     */
    private static void removeKeptContainer(@NonNull Row kept) throws IOException {
        int instanceId = kept.get(InstanceModel.ID);
        String serverName = HostModel.nameOf(HostModel.canonicalHostId((Integer) kept.get(InstanceModel.HOST_ID)));
        DockerClient docker = new HostService().clientFor(serverName);
        DockerInstanceRuntime.retireOwned(docker, ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId),
            InstanceModel.MODEL_ID, instanceId, InstanceService.storedSpec(kept),
            DockerInstanceRuntime.roomOn(serverName, docker), serverName);
        PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, instanceId);
        Blast.log("DB-RUNTIME: removed the kept engine container of instance", instanceId);
    }

    /** {@link #destroyFor(EngineHost, boolean)} for a DEDICATED database record. */
    public static void destroyFor(@NonNull Row database, boolean removeData) throws IOException {
        destroyFor(EngineHost.dedicated(database), removeData);
    }

    /** {@link #destroyFor(EngineHost, boolean, UnfinishedDestroys.Policy)} for a DEDICATED database record. */
    public static void destroyFor(@NonNull Row database, boolean removeData,
                                  UnfinishedDestroys.@NonNull Policy policy) throws IOException {
        destroyFor(EngineHost.dedicated(database), removeData, policy);
    }

    // -- power ----------------------------------------------------------------

    /**
     * Starts the engine instance a host record owns through the instance funnel, as its owner, and answers once the
     * engine serves: a container that merely runs is no started database server. A running one stays as it is and
     * answers success, as an app's start does ({@link InstanceService#unlessAlready}).
     *
     * @return the engine instance's stored status afterwards, and the trigger it started on
     * @throws Exception the funnel's refusal in its words, before anything changed; an engine that never served
     */
    public static InstanceOperations.@NonNull PowerResult start(@NonNull EngineHost host,
                                                                 @NonNull DeployTrigger trigger) throws Exception {
        int instanceId = poweredInstance(host);
        InstanceService service = new InstanceService();
        boolean ran = OwnedInstances.inScope(SOURCE, host.ownerModel(), host.ownerId(),
            () -> service.unlessAlready(instanceId, InstanceModel.STATUS_RUNNING,
                () -> service.start(instanceId, trigger)));
        if (!ran) {
            return InstanceOperations.PowerResult.already(InstanceModel.STATUS_RUNNING);
        }
        awaitServing(host, instanceId);
        return new InstanceOperations.PowerResult(InstanceOperationHandlers.storedStatus(instanceId), trigger.word(),
            false);
    }

    /**
     * Stops the engine instance a host record owns through the instance funnel, as its owner; a stopped one stays as
     * it is and answers success, as an app's stop does ({@link InstanceService#unlessAlready}).
     *
     * @return the engine instance's stored status afterwards
     */
    public static InstanceOperations.@NonNull PowerResult stop(@NonNull EngineHost host) throws Exception {
        int instanceId = poweredInstance(host);
        InstanceService service = new InstanceService();
        boolean ran = OwnedInstances.inScope(SOURCE, host.ownerModel(), host.ownerId(),
            () -> service.unlessAlready(instanceId, InstanceModel.STATUS_STOPPED, () -> service.stop(instanceId)));
        return ran ? new InstanceOperations.PowerResult(InstanceOperationHandlers.storedStatus(instanceId), null, false)
            : InstanceOperations.PowerResult.already(InstanceModel.STATUS_STOPPED);
    }

    /**
     * Restarts the engine instance a host record owns through the instance funnel, as its owner, and answers once the
     * engine serves again.
     *
     * AIDEV-NOTE: an engine still on the named volume an older Hohenheim made is refused its start in the kind's
     * prepare, which a restart reaches only after its stop half: the server would go down and stay down (R14 U3). So
     * that refusal is asked here first, before anything stops.
     *
     * @return the engine instance's stored status afterwards, and the trigger it started on
     * @throws Exception the funnel's refusal in its words, before anything changed; an engine that never served
     */
    public static InstanceOperations.@NonNull PowerResult restart(@NonNull EngineHost host,
                                                                   @NonNull DeployTrigger trigger) throws Exception {
        int instanceId = poweredInstance(host);
        Row instance = Objects.requireNonNull(Models.get(InstanceModel.class).findById(instanceId));
        ContainerVolumeMoves.requireMoved(Objects.requireNonNull(InstanceKinds.handlerOf(instance),
            "the database container kind is registered"), instanceId, InstanceModel.settingsOf(instance));
        OwnedInstances.inScope(SOURCE, host.ownerModel(), host.ownerId(), () -> {
            new InstanceService().restart(instanceId, trigger);
            return null;
        });
        awaitServing(host, instanceId);
        return new InstanceOperations.PowerResult(InstanceOperationHandlers.storedStatus(instanceId), trigger.word(),
            false);
    }

    /**
     * @throws Violations {@code database_kept_not_powered} for a database kept in the trash: its engine is never
     *         started there
     * @throws IllegalStateException for a host record that owns no engine instance (its power is not offered)
     */
    private static int poweredInstance(@NonNull EngineHost host) {
        Row instance = ownedBy(host);
        if (instance == null && keptBy(host) != null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_kept_not_powered")
                .withArg("name", host.name()));
        }
        if (instance == null) {
            throw new IllegalStateException(describe(host) + " owns no engine instance to power");
        }
        return instance.get(InstanceModel.ID);
    }

    /** Waits until the engine answers its readiness probe, as a deploy of it does. */
    private static void awaitServing(@NonNull EngineHost host, int instanceId) throws IOException {
        if (host.shared()) {
            // What it took and held before this start says nothing of it now.
            EngineConnections.forget(host.ownerId());
        }
        ManagedDatabase.awaitReady(new HostService().clientFor(HostModel.nameOf(host.serverId())),
            ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId), host.engine(), host.rootUser(),
            host.rootPassword(), host.initDatabase(), 60_000);
    }

    /**
     * Waits until the engine an instance runs answers its readiness probe, as a deploy of it does: the wait a server's
     * ordered start holds before the app that needs it (DatabaseContainerKind.awaitServing).
     *
     * @throws IOException when it never answers, or when no database record or shared engine owns the instance
     */
    public static void awaitServing(int instanceId) throws IOException {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        EngineHost host = instance == null ? null : engineHostOf(instance);
        if (host == null) {
            throw new IOException("Instance " + instanceId + " runs no engine of a managed database");
        }
        awaitServing(host, instanceId);
    }

    /** @return whether the engine this instance runs answers its readiness probe now: one look, never a wait */
    static boolean answers(@NonNull Row instance) {
        return serving(instance) == InstanceKindHandler.Serving.SERVES;
    }

    /** @return whether the engine an instance runs accepts connections now, by its own readiness probe: one look */
    static InstanceKindHandler.@NonNull Serving serving(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        return instance == null ? InstanceKindHandler.Serving.UNKNOWN : serving(instance);
    }

    private static InstanceKindHandler.@NonNull Serving serving(@NonNull Row instance) {
        EngineHost host = engineHostOf(instance);
        String handle = handleOf(instance);
        if (host == null || handle == null) {
            return InstanceKindHandler.Serving.UNKNOWN;
        }
        try {
            return ManagedDatabase.serving(new HostService().clientFor(HostModel.nameOf(host.serverId())), handle,
                host.engine(), host.rootUser(), host.rootPassword(), host.initDatabase());
        } catch (IOException | RuntimeException unasked) {
            return InstanceKindHandler.Serving.UNKNOWN;
        }
    }

    /** @return the engine host owning this instance (a dedicated database or a shared engine), null for none */
    private static @Nullable EngineHost engineHostOf(@NonNull Row instance) {
        String ownerModel = instance.get(InstanceModel.GENERATED_FOR_MODEL);
        Integer ownerId = instance.get(InstanceModel.GENERATED_FOR_ID);
        if (ownerId == null) {
            return null;
        }
        if (DatabaseModel.MODEL_ID.toString().equals(ownerModel)) {
            Row database = Models.get(DatabaseModel.class).findById(ownerId);
            return database == null ? null : EngineHost.dedicated(database);
        }
        if (DatabaseEngineModel.MODEL_ID.toString().equals(ownerModel)) {
            Row engine = Models.get(DatabaseEngineModel.class).findById(ownerId);
            return engine == null ? null : EngineHost.ofEngine(engine);
        }
        return null;
    }

    /**
     * Abandon the owned engine instance WITHOUT touching the daemon: the operator's
     * force-destroy decision. The row is SOFT-deleted through the model's delete (its
     * SoftDeleteBehaviour stamps deleted_at through save()) so the capacity and quota
     * releases riding the {@code deleted_at} transition fire, and the port claim is
     * PARKED rather than deleted -- a container nobody could confirm may still hold it.
     */
    public static void abandonInstance(@NonNull EngineHost host) {
        Row instance = ownedBy(host);
        if (instance == null) {
            return;
        }
        int instanceId = instance.get(InstanceModel.ID);
        OwnedInstances.inScopeUnchecked(SOURCE, host.ownerModel(), host.ownerId(), () -> {
            PortLedger.releaseOwner(InstanceModel.MODEL_ID, instanceId);
            Models.get(InstanceModel.class).delete(instanceId);
        });
        Blast.log("DB-RUNTIME: abandoned the engine instance of", host.ownerModel(),
            host.ownerId(), "- its container may survive on the host and will surface in"
            + " the reconciler");
    }

    /** {@link #abandonInstance(EngineHost)} for a DEDICATED database record by id. */
    public static void abandonInstance(int databaseId) {
        Row database = Models.get(DatabaseModel.class).findById(databaseId);
        if (database != null && !DatabaseModel.isShared(database)) {
            abandonInstance(EngineHost.dedicated(database));
        }
    }

    // -- the pre-lowering shape ------------------------------------------------

    /**
     * Retire the pre-lowering container exactly once: the name-keyed
     * {@code hohenheim-{token}-db-{name}} container is removed if the daemon still
     * attributes it to this database record, keeping every volume it mounts, and the record's own ledger claims are
     * released -- observed when the removal was verified, parked otherwise.
     *
     * AIDEV-NOTE: the SiteInstances.retireLegacyContainer shape, including its refusal
     * discipline: a same-named container the daemon does NOT attribute to this record is
     * never force-removed, it surfaces through the reconciler as an explicit operator
     * decision. The DATA VOLUME is deliberately untouched -- it is exactly what the
     * lowered instance re-mounts, which is what makes this migration non-destructive. What it held on an anonymous
     * volume where its image declares one is carried into the engine instance's kept volume (retireOwned), any other
     * anonymous one noted on that instance, or on the server's own list when no engine instance follows it. Any other
     * failure fails the deploy (review of 2026-12-07): the old container then runs again as it ran (retire), and an
     * engine deployed beside it would run on the same data volume.
     *
     * @param engine the engine instance that takes its place, live or trashed; null for none
     * @throws IOException when it could not be retired; it and its volumes stay, running again when it ran
     */
    private static void retireLegacyContainer(@NonNull DockerClient docker, @NonNull String serverName,
                                              @NonNull String name, int recordId, @Nullable Row engine)
            throws IOException {
        try {
            boolean removed = DockerInstanceRuntime.retireOwned(docker,
                ControllerScope.handle(ControllerScope.KIND_DB, name), DatabaseModel.MODEL_ID, recordId,
                engine == null ? null : InstanceService.storedSpec(engine),
                DockerInstanceRuntime.roomOn(serverName, docker), serverName);
            if (removed) {
                PortLedger.releaseOwnerObserved(DatabaseModel.MODEL_ID, recordId);
                Blast.log("DB-RUNTIME: retired the pre-lowering container of database", name);
            } else if (!PortLedger.claimsOf(DatabaseModel.MODEL_ID, recordId).isEmpty()) {
                // Claims without a container: unverifiable, park them for the reconciler.
                PortLedger.releaseOwner(DatabaseModel.MODEL_ID, recordId);
            }
        } catch (OwnerLabels.NotOurs foreign) {
            // A foreign same-named container: the deploy that follows fails loudly on its own collision checks.
            Blast.log("DB-RUNTIME: could not retire the legacy container of database", name,
                "-", foreign.getMessage());
        }
    }

    /**
     * The documented migration of pre-lowering databases (binding
     * property "no data migration may lose a running workload"): every DEDICATED
     * database record that owns no instance yet gets one, and any record whose engine
     * container still exists at the daemon is re-deployed under the contract -- onto the
     * SAME data volume, so the engine comes back on the same bytes.
     *
     * Idempotent and safe to run on every boot: a database that already owns an instance
     * is skipped entirely, and a host that cannot answer leaves the record for the next
     * pass rather than abandoning a running container.
     *
     * @return how many databases were adopted in this pass
     */
    public static int adoptExisting() {
        // First the credential backfill: pure database work, and it reaches the engines
        // nobody redeploys (a deploy below writes its own rows sealed anyway).
        sealPlaintextEnvironments();
        int adopted = 0;
        for (Row database : Models.get(DatabaseModel.class).find().all()) {
            Integer recordId = database.get(DatabaseModel.ID);
            String name = database.get(DatabaseModel.NAME);
            // A provisioning record is its provisioning job's (a boot settle hands a stopped controller's one over
            // again): deploying it here as well ran two deploys of one record, the adoption's without its lease.
            if (recordId == null || name == null || DatabaseModel.isShared(database)
                    || DatabaseModel.STATUS_PROVISIONING.equals(database.get(DatabaseModel.STATUS))
                    || ownedBy(EngineHost.dedicated(database)) != null) {
                continue;
            }
            try {
                deploy(dedicatedWith(database, ResourceLimits.of(database.get(DatabaseModel.MEMORY_LIMIT_MB),
                    database.get(DatabaseModel.CPU_LIMIT))), true);
                adopted++;
                Blast.log("DB-RUNTIME: adopted database", name,
                    "onto the instance runtime contract");
            } catch (Exception e) {
                Blast.log("DB-RUNTIME: could not adopt database", name,
                    "- it keeps its pre-lowering container and will be retried:",
                    e.getMessage());
            }
        }
        return adopted;
    }

    // -- settings --------------------------------------------------------------

    /**
     * The Docker named volume a DEDICATED managed database's engine kept its data in before engines kept it in a
     * Hohenheim folder: keyed to the record's NAME. Only a pre-lowering database names it now: adopted onto a new
     * engine instance, so its move carries it, or deleted with its data before any adoption.
     */
    public static @NonNull String dataVolumeOf(@NonNull String databaseName) {
        return ControllerScope.handle(ControllerScope.KIND_DB, databaseName) + "-data";
    }

    /**
     * Map the host onto the database_container kind settings.
     *
     * AIDEV-NOTE: package-visible so {@code DatabaseService.memoryCeilingOf} can price a
     * record through the SAME settings the deploy writes. Asking the kind handler what it
     * would book for these settings is the only answer that cannot drift from the booking.
     */
    static @NonNull Map<String, Object> desiredSettings(@NonNull EngineHost host) {
        ManagedDatabase.Engine engine = host.engine();
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("engine", engine.token());
        settings.put(InstanceKindFields.IMAGE, host.resolvedImage());
        settings.put("ephemeral", host.ephemeral());
        settings.put("shared", host.shared());
        // No environment_variables: the engine's WHOLE environment (the root user and the
        // init database as well as the passwords) rides the secret lane, see
        // writeEngineEnvironment. No command either: the kind takes the engine's own
        // (ManagedDatabase.Engine.containerCommand), which no setting may carry a secret into.
        if (host.limits().memoryMb() != null) {
            settings.put(InstanceKindFields.MEMORY_LIMIT_MB, host.limits().memoryMb());
        }
        if (host.limits().cpus() != null) {
            settings.put(InstanceKindFields.CPU_LIMIT, host.limits().cpus());
        }
        return settings;
    }

    /**
     * Make the engine's WHOLE initialization environment the instance's variable set, every
     * value SECRET, and drop rows the engine no longer declares (an engine change must not
     * leave a stale credential behind).
     *
     * AIDEV-NOTE: the non-secret half ({@link ManagedDatabase.Engine#env}: the root user and
     * the init database) used to sit in {@code instances.settings}, a plain JSON column, so
     * the engine superuser's NAME was stored in the clear beside the encrypted password. It
     * now rides the same encrypted lane; {@link #sealPlaintextEnvironments} moves the rows an
     * older controller wrote.
     */
    private static void writeEngineEnvironment(int instanceId, @NonNull EngineHost host) {
        new InstanceVariables().storeSecretEnvironment(instanceId, engineEnvironment(host));
    }

    /**
     * Rewrite the stored environment of the host's engine instance from {@code host}: what its next container create
     * starts from. A password change of a dedicated engine calls it once the engine took the new password, so a
     * restart (which recreates the container) never brings back the old one; a deploy writes the same environment
     * itself from the record.
     *
     * @return false when the host owns no engine instance, so there is nothing to rewrite
     */
    public static boolean storeEngineEnvironment(@NonNull EngineHost host) {
        Row instance = ownedBy(host);
        if (instance == null) {
            return false;
        }
        writeEngineEnvironment(instance.get(InstanceModel.ID), host);
        return true;
    }

    /**
     * THE environment an engine instance's variables hold: the plain half, then the
     * password-bearing half.
     */
    public static @NonNull Map<String, String> engineEnvironment(@NonNull EngineHost host) {
        Map<String, String> environment = new LinkedHashMap<>(
            host.engine().env(host.rootUser(), host.initDatabase()));
        environment.putAll(host.engine().secretEnv(host.rootUser(), host.rootPassword()));
        return environment;
    }

    /**
     * Boot backfill: move the environment an older controller stored in a database engine
     * instance's settings into that instance's SECRET variables, and strip it.
     *
     * AIDEV-NOTE: the StackServiceSecrets / PreviewDeployments.sealPlaintextEnvironments shape,
     * a boot reconcile rather than a migration for the same reason: {@code instances.settings}
     * is a kind-discriminated field whose sub-schema lives in server code. Unlike those, an
     * engine instance ALREADY holds secret rows (the passwords), and they are the newer truth:
     * they win over the settings copy exactly as they do at deploy (applyToSettings), so the
     * container environment a redeploy produces is unchanged. Idempotent, trashed rows
     * included (their settings are credentials at rest too).
     *
     * @return how many engine instances were sealed in this pass
     */
    public static int sealPlaintextEnvironments() {
        return PlaintextEnvironments.seal("DB-RUNTIME", "database engine instance(s)",
            InstanceModel.KIND.eq(DatabaseContainerKind.ID.toString()), SOURCE, null, true);
    }

    /** The owner identity of a host, for callers that name it in a log or a refusal. */
    static @NonNull String describe(@NonNull EngineHost host) {
        Identifier model = host.ownerModel();
        return (host.shared() ? "engine '" : "database '") + host.name() + "' (" + model + " #"
            + host.ownerId() + ")";
    }
}
