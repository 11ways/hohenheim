package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.docker.InstanceDatabaseNetworks;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstancePlacement;
import be.elevenways.hohenheim.server.instance.InstanceQuota;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The databases of an app that moves to another server, moved with it: each is fingerprinted on its old server, backed
 * up through its Backups tab ({@link DatabaseBackups#backUp}), made on the new one (a dedicated database as its own
 * engine of the same engine and image, a shared one as a logical database on the new server's shared database server
 * of its kind), loaded from that backup, fingerprinted there, and switched to the new copy before the app lands there
 * (its deploy joins only databases of its own server). Name, user and password stay.
 *
 * AIDEV-NOTE: ONE rollback with the app's cold move (InstanceMigrations): the record stamps what the move made on the
 * new server (DatabaseModel.MOVE_SERVER_ID, MOVE_ENGINE_ID), and the switch exchanges record and stamp, so the stamp
 * always names the copy that does not serve. The move's settle -- in process on a failure, at boot after a killed
 * controller -- either switches back and removes the new copy ({@link #rollBackAll}) or retires the old one
 * ({@link #retireAll}), decided by where the app's own container is, never by a second verdict. The engine serving a
 * record is chosen by the record's server ({@link DatabaseInstances#ownedBy}), so the copy that is not switched to
 * serves nothing.
 *
 * AIDEV-NOTE: the move never touches a name it did not make. A shared landing is stamped only once the target
 * engine answered that neither the database nor the user exists, under that engine's lock and right before the create
 * ({@link DatabaseService#landLogical}): the stamp IS the fact that this move made them, and only a stamped landing
 * is ever dropped. A dedicated landing is stamped before its deploy, and what its rollback removes is the engine
 * instance the record owns on the new server, which only that deploy makes (the plan refuses a record already owning
 * one there).
 *
 * AIDEV-NOTE: consecutive writes and what a controller killed between them leaves, each settled by the stamp:
 * stamp, then the create or deploy: the rollback finds nothing made, drops IF EXISTS, clears the stamp.
 * create or deploy, then the load: the rollback removes what was made.
 * switch save (record and stamp exchanged in ONE save), then the old copy's removal: the retire removes it.
 * the old copy's removal, then the stamp cleared: the retire finds it gone (IF EXISTS, no live instance), no alert.
 * the stamp cleared, then the history line: the line is lost, never written twice.
 * The engine change onto a shared server (DatabaseService.moveToSharedEngine) stamps its old dedicated engine in the
 * save that switches the record, so the same retire removes it after a crash instead of leaking it.
 *
 * AIDEV-NOTE: the old copies are retired LAST, after the app's start on the new server was attempted; a stamp that
 * outlived its window (a controller killed after the handoff, a removal that failed) is retired again at boot
 * ({@link #leftBehind}), and a removal that fails keeps the stamp and alerts the operator by name. A dedicated engine
 * is destroyed with its data folder KEPT (its instance in the trash, whose permanent delete removes it), a shared
 * database's logical database is dropped with its data; the backup each move takes stays in the database's Backups
 * tab under its retention.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DatabaseServerMoves {

    /** Work run while the plan's leases are held; what the app's move does inside them. */
    @FunctionalInterface
    public interface Held<T> {
        T run() throws IOException;
    }

    /**
     * One database of a moving app and where it lands.
     *
     * @param databaseId the record
     * @param engineId   the shared database server it lands on, null for a dedicated database
     */
    public record Landing(int databaseId, @Nullable Integer engineId) {
    }

    /**
     * What moves with the app: the databases not yet on the target server, each with its landing.
     *
     * @param serverId the target server
     * @param engineId the shared database server the caller named, null for none
     */
    public record Plan(int serverId, @Nullable Integer engineId, @NonNull List<Landing> landings) {

        /**
         * Runs the move holding the content lease of every database it carries, taken in id order and refused at once
         * ({@code database_busy}) while a dump, restore or provisioning of one runs: before anything stops.
         */
        public <T> T holding(@NonNull Held<T> work) throws IOException {
            List<Integer> ids = new ArrayList<>();
            for (Landing landing : this.landings) {
                ids.add(landing.databaseId());
            }
            return holdingAll(ids, work);
        }
    }

    /**
     * Runs {@code work} holding the content lease of every one of these databases, taken in id order and refused at
     * once ({@code database_busy}) while a dump, restore or provisioning of one runs.
     */
    static <T> T holdingAll(@NonNull List<Integer> databaseIds, @NonNull Held<T> work) throws IOException {
        List<Integer> ids = new ArrayList<>(databaseIds);
        ids.sort(Comparator.naturalOrder());
        return holdingFrom(ids, 0, work);
    }

    private static <T> T holdingFrom(@NonNull List<Integer> ids, int at, @NonNull Held<T> work) throws IOException {
        if (at == ids.size()) {
            return work.run();
        }
        return DatabaseContentLock.exclusive(ids.get(at), InstanceOperationLock.Contention.REFUSE,
            () -> holdingFrom(ids, at + 1, work));
    }

    /** The credential generation each database was copied with, compared before the old copy of the app goes. */
    private final @NonNull Map<Integer, Integer> copiedGenerations = new HashMap<>();

    private final @NonNull DatabaseService service;

    /** @param service the caller's database service, which every dump, load and engine command runs through */
    public DatabaseServerMoves(@NonNull DatabaseService service) {
        this.service = service;
    }

    // -- the plan and its refusals ------------------------------------------------------

    /** The shown names of the app's databases that would move with it to this server, for its confirmation. */
    public static @NonNull List<String> movingNames(@NonNull Row app, int serverId) {
        List<String> names = new ArrayList<>();
        for (Row database : InstanceDatabaseLinks.databasesOf(app)) {
            if (HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID)) != serverId) {
                names.add(shownName(database));
            }
        }
        return names;
    }

    /**
     * The first reason the app's databases cannot move with it to this server, or null.
     *
     * @param engineId     the shared database server the caller named, null for none
     * @param mayStillName whether a server with several shared database servers of a kind is no refusal yet: the
     *                     survey's question, whose form still takes the name
     */
    public @Nullable Microcopy refusal(@NonNull Row app, int serverId, @Nullable Integer engineId,
                                       boolean mayStillName) {
        try {
            landingsOf(app, serverId, engineId, mayStillName);
            return null;
        } catch (Refused refused) {
            return refused.words;
        }
    }

    /**
     * The move of the app's databases to this server, every refusal asked before anything stops.
     *
     * @throws Violations naming the first database that cannot move and why
     */
    public @NonNull Plan plan(@NonNull Row app, int serverId, @Nullable Integer engineId) {
        try {
            return new Plan(serverId, engineId, landingsOf(app, serverId, engineId, false));
        } catch (Refused refused) {
            throw Violations.ofForm(refused.words);
        }
    }

    /**
     * Asks the plan's questions again under its leases, before the app stops: a database attached, detached, changed
     * or made on the target since the plan was taken refuses the move.
     *
     * @throws Violations the refusal the plan now meets, else {@code migrate_database_plan_changed}
     */
    public void requireCurrent(@NonNull Plan plan, @NonNull Row app) {
        List<Landing> now;
        try {
            now = landingsOf(app, plan.serverId(), plan.engineId(), false);
        } catch (Refused refused) {
            throw Violations.ofForm(refused.words);
        }
        if (!now.equals(plan.landings())) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_plan_changed")
                .withArg("name", InstanceModel.nameOf(app)));
        }
    }

    /** A refusal of the plan, carried out of the walk; the move between servers reads its words too. */
    static final class Refused extends Exception {

        final @NonNull Microcopy words;

        Refused(@NonNull Microcopy words) {
            super(null, null, false, false);
            this.words = words;
        }
    }

    private @NonNull List<Landing> landingsOf(@NonNull Row app, int serverId, @Nullable Integer engineId,
                                              boolean mayStillName) throws Refused {
        String appName = InstanceModel.nameOf(app);
        String server = HostModel.nameOf(serverId);
        Row named = engineId == null ? null : Models.get(DatabaseEngineModel.class).findById(engineId);
        if (engineId != null && (named == null
                || HostModel.canonicalHostId(named.get(DatabaseEngineModel.HOST_ID)) != serverId)) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_server_elsewhere")
                .withArg("engine", named == null ? String.valueOf(engineId)
                    : String.valueOf((Object) named.get(DatabaseEngineModel.NAME)))
                .withArg("server", server));
        }
        List<Row> databases = InstanceDatabaseLinks.databasesOf(app);
        if (named != null) {
            List<String> sharedKinds = new ArrayList<>();
            for (Row database : databases) {
                if (DatabaseModel.isShared(database)
                        && HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID)) != serverId) {
                    sharedKinds.add(ManagedDatabase.engineOf(database).token());
                }
            }
            requireNamedFits(named, sharedKinds, appName);
        }
        int owner = ApplicationReleases.linkOwnerOf(app);
        List<Landing> landings = new ArrayList<>();
        for (Row database : databases) {
            int databaseId = database.get(DatabaseModel.ID);
            if (HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID)) == serverId) {
                continue;   // already where the app goes
            }
            String shown = shownName(database);
            requireLeavable(database, owner, appName);
            ManagedDatabase.Engine engine = ManagedDatabase.engineOf(database);
            if (!DatabaseModel.isShared(database)) {
                EngineHost landing = EngineHost.dedicated(database).onServer(serverId);
                if (DatabaseInstances.ownedOn(landing) != null) {
                    // An engine of this record already stands there: one this move did not make, never its rollback's.
                    throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_unsettled")
                        .withArg("database", shown).withArg("server", server));
                }
                requireDedicatedRoom(landing, shown, server);
                requireBackupTarget(database, shown);
                landings.add(new Landing(databaseId, null));
                continue;
            }
            requireOldEngineGone(database, shown);
            Row chosen = sharedServerFor(engine, EngineHost.serving(database).resolvedImage(), serverId, named, shown,
                mayStillName, "migrate_database_server_choice");
            if (chosen == null) {
                continue;   // the survey's "several, none named yet": the form names it
            }
            int chosenId = chosen.get(DatabaseEngineModel.ID);
            requireFreeOn(chosen, database);
            requireUnrecordedAbsent(chosen, database.get(DatabaseModel.DB_NAME), database.get(DatabaseModel.DB_USER),
                shown, server);
            requireBackupTarget(database, shown);
            landings.add(new Landing(databaseId, chosenId));
        }
        return landings;
    }

    /**
     * The refusals of a database that cannot leave its server with its app, asked where it lives: a move of it
     * unsettled, another live app using it, a status other than active, an ephemeral engine whose restore needs a
     * restart it does not survive, an engine on a network of one's own, which lives on that server alone.
     *
     * @param owner the app that owns its links ({@link ApplicationReleases#linkOwnerOf})
     */
    static void requireLeavable(@NonNull Row database, int owner, @NonNull String appName) throws Refused {
        String shown = shownName(database);
        Integer unsettled = database.get(DatabaseModel.MOVE_SERVER_ID);
        if (unsettled != null) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_copy_left")
                .withArg("database", shown).withArg("server", HostModel.nameOf(unsettled))
                .withArg("code", codeOf(database)));
        }
        List<String> others = new ArrayList<>();
        for (Row user : InstanceDatabaseLinks.liveInstances(database.get(DatabaseModel.ID))) {
            if (!Objects.equals(user.get(InstanceModel.ID), owner)) {
                others.add(InstanceModel.nameOf(user));
            }
        }
        if (!others.isEmpty()) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_attached")
                .withArg("name", appName).withArg("database", shown).withArg("others", String.join(", ", others)));
        }
        if (!DatabaseModel.STATUS_ACTIVE.equals(database.get(DatabaseModel.STATUS))) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_not_active")
                .withArg("database", shown)
                .withArg("status", String.valueOf((Object) database.get(DatabaseModel.STATUS))));
        }
        ManagedDatabase.Engine engine = ManagedDatabase.engineOf(database);
        if (engine.restoresByRestart() && Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL))) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_ephemeral")
                .withArg("database", shown).withArg("engine", engine.token()));
        }
        Row serving = DatabaseInstances.owned(database.get(DatabaseModel.ID));
        String network = serving == null ? null : OwnNetworks.networkOf(serving.get(InstanceModel.ID));
        if (network != null) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("database_on_network")
                .withArg("database", shown).withArg("network", network));
        }
    }

    /** Refuses a shared database still holding the dedicated engine a move onto its shared server left. */
    static void requireOldEngineGone(@NonNull Row database, @NonNull String shown) throws Refused {
        if (DatabaseInstances.holdOldEngines(List.of(database)).get(0)) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_old_engine")
                .withArg("database", shown));
        }
    }

    /** Refuses a dedicated engine the landing server has no room for, in the room check's own words. */
    static void requireDedicatedRoom(@NonNull EngineHost landing, @NonNull String shown, @NonNull String server)
            throws Refused {
        Microcopy room = InstancePlacement.createRefusalOn(landing.serverId(), databaseKind(),
            InstanceQuota.creationBucket(), DatabaseInstances.desiredSettings(landing), false);
        if (room != null) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_room")
                .withArg("database", shown).withArg("server", server).withArg("reason", room));
        }
    }

    /**
     * Refuses a named shared database server that none of the app's moving shared databases is of: a name the move
     * would otherwise pass over in silence.
     *
     * @param sharedKinds the engine tokens of the app's shared databases that move
     */
    static void requireNamedFits(@NonNull Row named, @NonNull List<String> sharedKinds, @NonNull String appName)
            throws Refused {
        Object kind = named.get(DatabaseEngineModel.ENGINE);
        if (sharedKinds.contains(String.valueOf(kind))) {
            return;
        }
        throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_server_kind")
            .withArg("engine", String.valueOf((Object) named.get(DatabaseEngineModel.NAME)))
            .withArg("kind", String.valueOf(kind)).withArg("name", appName));
    }

    /** The database container kind every dedicated engine is an instance of. */
    static @NonNull InstanceKindHandler databaseKind() {
        return Objects.requireNonNull(InstanceKinds.getHandler(DatabaseContainerKind.ID.toString()),
            "the database container kind");
    }

    /**
     * The shared database server a database of this kind and image lands on at the target: the named one when it is
     * of that kind, else the only one there of the image's line ({@link ManagedDatabase.Engine#lineOf}).
     *
     * AIDEV-NOTE: a move never makes a shared server, as it never did (migrate_database_no_server), and never lands a
     * database on another line: its dump would load into another major as a side effect. A target whose servers of the
     * kind all run another line refuses the move before anything stops, naming both versions; going up a major is a
     * new database of that line and a restore, asked for by name.
     *
     * @param image    the image the database runs where it is now
     * @param several  the words of the refusal for several there and none named, which say where the caller names one
     * @return null only when several stand there, none is named and {@code mayStillName}
     */
    static @Nullable Row sharedServerFor(ManagedDatabase.@NonNull Engine engine, @NonNull String image,
                                         int serverId, @Nullable Row named, @NonNull String shown,
                                         boolean mayStillName, @NonNull String several) throws Refused {
        String line = engine.lineOf(image);
        String server = HostModel.nameOf(serverId);
        if (named != null && engine.token().equals(named.get(DatabaseEngineModel.ENGINE))) {
            String running = DatabaseEngines.runningImage(named);
            if (!line.equals(engine.lineOf(running))) {
                throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_server_version")
                    .withArg("database", shown).withArg("image", image)
                    .withArg("engine", String.valueOf((Object) named.get(DatabaseEngineModel.NAME)))
                    .withArg("running", running));
            }
            return named;
        }
        List<Row> ofKind = Models.get(DatabaseEngineModel.class).find()
            .where(DatabaseEngineModel.HOST_ID.eq(serverId))
            .where(DatabaseEngineModel.ENGINE.eq(engine.token()))
            .orderBy(DatabaseEngineModel.ID, SortOrder.ASC).all();
        if (ofKind.isEmpty()) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_no_server")
                .withArg("database", shown).withArg("engine", engine.token()).withArg("server", server));
        }
        List<Row> candidates = new ArrayList<>();
        List<String> others = new ArrayList<>();
        for (Row candidate : ofKind) {
            String running = DatabaseEngines.runningImage(candidate);
            if (line.equals(engine.lineOf(running))) {
                candidates.add(candidate);
            } else {
                others.add(candidate.get(DatabaseEngineModel.NAME) + " (" + running + ")");
            }
        }
        if (candidates.isEmpty()) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_no_server_version")
                .withArg("database", shown).withArg("image", image).withArg("engine", engine.token())
                .withArg("server", server).withArg("servers", String.join(", ", others)));
        }
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        if (mayStillName) {
            return null;
        }
        List<String> names = new ArrayList<>();
        for (Row candidate : candidates) {
            names.add(String.valueOf((Object) candidate.get(DatabaseEngineModel.NAME)));
        }
        throw new Refused(HohenheimMicrocopy.VIOLATIONS.of(several)
            .withArg("database", shown).withArg("engine", engine.token()).withArg("server", server)
            .withArg("servers", String.join(", ", names)));
    }

    /** Refuses a logical database name or user another record on the landing server already holds, naming which. */
    private static void requireFreeOn(@NonNull Row engine, @NonNull Row database) throws Refused {
        try {
            DatabaseService.requireLogicalFree(engine.get(DatabaseEngineModel.ID), database.get(DatabaseModel.DB_NAME),
                database.get(DatabaseModel.DB_USER), database.get(DatabaseModel.ID));
        } catch (Violations taken) {
            throw new Refused(taken.all().get(0).message());
        }
    }

    /**
     * Refuses a database or user of the record's names that the landing server's ENGINE holds and no record describes,
     * asked of the engine itself; an engine that cannot answer refuses too.
     */
    void requireUnrecordedAbsent(@NonNull Row engine, @NonNull String name, @NonNull String user,
                                 @NonNull String shown, @NonNull String server) throws Refused {
        EngineHost host = EngineHost.ofEngine(engine);
        DatabaseService.Presence presence;
        try {
            String handle = DatabaseInstances.handleOf(host);
            if (handle == null) {
                throw new IOException("Shared database server '" + host.name() + "' owns no instance");
            }
            presence = this.service.logicalPresence(host, handle, name, user);
        } catch (IOException | RuntimeException unanswered) {
            Blast.log("DB-SERVER-MOVE: could not ask", host.name(), "whether it holds", name, "-",
                ConsoleRedaction.reasonOf(DatabaseEngineModel.MODEL_ID, host.ownerId(), unanswered));
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_name_unchecked")
                .withArg("database", shown).withArg("engine", host.name()).withArg("server", server));
        }
        if (presence.database() || presence.user()) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_name_unrecorded")
                .withArg("engine", host.name()).withArg("server", server)
                .withArg("name", presence.database() ? name : user));
        }
    }

    /** Refuses a database whose backup, the move's first step, has nowhere to go: as a restore over it is refused. */
    private static void requireBackupTarget(@NonNull Row database, @NonNull String shown) throws Refused {
        Microcopy missing = DatabaseBackups.targetRefusal(database);
        if (missing != null) {
            throw new Refused(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_no_backup")
                .withArg("database", shown).withArg("reason", missing));
        }
    }

    static @NonNull String shownName(@NonNull Row database) {
        return Objects.requireNonNullElse(TenantDatabases.shownName(database),
            String.valueOf((Object) database.get(DatabaseModel.NAME)));
    }

    // -- the copy, inside the app's stopped window ------------------------------------------------

    /**
     * Copies every database of the plan onto its landing: fingerprinted on its server, backed up, made on the target,
     * loaded from the backup and fingerprinted there; the caller holds the plan's content leases ({@link Plan#holding})
     * and has stopped the app.
     *
     * @throws IOException naming the database and the step that failed; the stamps say what the rollback removes
     */
    public void copyAll(@NonNull Plan plan) throws IOException {
        for (Landing landing : plan.landings()) {
            copy(landing, plan.serverId());
        }
    }

    private void copy(@NonNull Landing landing, int serverId) throws IOException {
        Row row = Models.get(DatabaseModel.class).findById(landing.databaseId());
        if (row == null) {
            throw new IOException("Managed database " + landing.databaseId() + " vanished before its move");
        }
        String name = row.get(DatabaseModel.NAME);
        // 1. The content of the copy that serves, read before anything is dumped or made.
        String before = this.service.underCredentialClaim(row, InstanceOperationLock.Contention.QUEUE,
            (current, source) -> this.service.fingerprint(source, this.service.handleOf(current, source),
                current.get(DatabaseModel.DB_NAME)));
        // 2. A backup through the database's own Backups tab, encrypted and under its retention: the move loads it.
        Row backup = DatabaseBackups.backUp(this.service, name, InstanceOperationLock.Contention.QUEUE);
        Path work = DatabaseBackups.stagingDirectory("move-");
        try {
            DumpSource plain = DatabaseBackups.openVerified(backup, work);
            this.service.underCredentialClaim(row, InstanceOperationLock.Contention.QUEUE, (current, source) -> {
                this.copiedGenerations.put(landing.databaseId(), DatabaseModel.credentialGenerationOf(current));
                if (landing.engineId() == null) {
                    landDedicated(current, source, landing, serverId, plain, before);
                } else {
                    landShared(current, landing, serverId, plain, before);
                }
                return null;
            });
        } finally {
            FileTrees.deleteQuietly(work);
        }
        Blast.log("DB-SERVER-MOVE: copied", name, "onto", HostModel.nameOf(serverId), "- backup",
            backup.get(DatabaseDumpModel.ID));
    }

    /** A dedicated landing: its own engine deployed on the target, the backup loaded into it, fingerprints compared. */
    private void landDedicated(@NonNull Row current, @NonNull EngineHost source, @NonNull Landing landing, int serverId,
                               @NonNull DumpSource plain, @NonNull String before) throws IOException {
        // Stamped before the deploy: the rollback removes the engine the record owns on the target, which the plan
        // refused to find there before this deploy made it.
        stamp(landing, serverId);
        EngineHost target = source.onServer(serverId);
        DatabaseInstances.deploy(target);
        this.service.loadInto(current, target, plain);
        String database = current.get(DatabaseModel.DB_NAME);
        String after = this.service.fingerprint(target, this.service.handleOf(current, target), database);
        if (!before.equals(after)) {
            throw new IOException("Content fingerprint of database '" + current.get(DatabaseModel.NAME)
                + "' differs after the load on '" + HostModel.nameOf(serverId) + "' (old: " + before + "; new: "
                + after + "); nothing was switched");
        }
    }

    /** A shared landing: THE landing of a logical database, stamped as made only once the engine held neither name. */
    private void landShared(@NonNull Row current, @NonNull Landing landing, int serverId, @NonNull DumpSource plain,
                            @NonNull String before) throws IOException {
        int engineId = Objects.requireNonNull(landing.engineId());
        DatabaseEngines.ensureRunning(engineId);
        EngineHost target = EngineHost.ofEngine(DatabaseEngines.require(engineId));
        this.service.landLogical(current, target, current.get(DatabaseModel.DB_USER), plain, before,
            new DatabaseService.MadeFact() {
                @Override
                public void made() {
                    stamp(landing, serverId);
                }

                @Override
                public void dropped() {
                    clearStamp(landing.databaseId());
                }
            }, () -> null);
    }

    /** Stamps the landing on the record: what the move made, or is about to deploy, on the target. */
    private static void stamp(@NonNull Landing landing, int serverId) {
        Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(landing.databaseId()))
            .assign(DatabaseModel.MOVE_SERVER_ID, serverId)
            .assign(DatabaseModel.MOVE_ENGINE_ID, landing.engineId())
            .updateAll();
    }

    /**
     * Refuses a move whose databases had their password changed since they were copied: the copy carries the old one.
     *
     * @throws Violations {@code migrate_database_password_changed}, before the app's old copy goes
     */
    public void requireUnchanged(@NonNull Plan plan) {
        for (Landing landing : plan.landings()) {
            Row row = Models.get(DatabaseModel.class).findById(landing.databaseId());
            Integer copied = this.copiedGenerations.get(landing.databaseId());
            if (row != null && copied != null && DatabaseModel.credentialGenerationOf(row) != copied) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_password_changed")
                    .withArg("database", shownName(row)));
            }
        }
    }

    // -- the window's end: the switch, the retirement or the rollback ----------------------------------

    /**
     * Points every database the move copied to this server at its copy there, before the app lands there (its deploy
     * joins only databases of its own server); each stamp then names the old copy, which still runs until
     * {@link #retireAll}. A database already switched is passed over, so a settle may finish what a killed controller
     * started.
     *
     * AIDEV-NOTE: the stamp always names the copy that does NOT serve: the new one before the switch, the old one
     * after it. Whether a record was switched is whether its server is the move's target.
     */
    public static void switchAll(@NonNull Row app, int serverId) {
        for (Row database : InstanceDatabaseLinks.databasesOf(app)) {
            Integer stamp = database.get(DatabaseModel.MOVE_SERVER_ID);
            if (stamp != null && stamp == serverId
                    && HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID)) != serverId) {
                swap(database);
            }
        }
    }

    /** Exchanges the record's server (and shared database server) with its stamp's, in one save. */
    private static void swap(@NonNull Row database) {
        Row fresh = Objects.requireNonNull(Models.get(DatabaseModel.class).findById(database.get(DatabaseModel.ID)),
            "the moving database");
        int serving = HostModel.canonicalHostId(fresh.get(DatabaseModel.HOST_ID));
        Integer servingEngine = fresh.get(DatabaseModel.ENGINE_ID);
        boolean shared = DatabaseModel.isShared(fresh);
        fresh.set(DatabaseModel.HOST_ID, fresh.get(DatabaseModel.MOVE_SERVER_ID));
        if (shared) {
            fresh.set(DatabaseModel.ENGINE_ID, fresh.get(DatabaseModel.MOVE_ENGINE_ID));
        }
        fresh.set(DatabaseModel.MOVE_SERVER_ID, serving);
        fresh.set(DatabaseModel.MOVE_ENGINE_ID, shared ? servingEngine : null);
        Models.get(DatabaseModel.class).save(fresh);
    }

    /**
     * Retires the old copy of every database of the app switched onto this server ({@link #retire}), once the app's
     * start there was attempted, and removes the app's link networks on the servers it left.
     */
    public void retireAll(@NonNull Row app, int serverId) {
        Set<Integer> left = new LinkedHashSet<>();
        for (Row database : InstanceDatabaseLinks.databasesOf(app)) {
            Integer stamp = database.get(DatabaseModel.MOVE_SERVER_ID);
            if (stamp == null || HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID)) != serverId) {
                continue;
            }
            left.add(stamp);
            retire(database);
        }
        // What the app held on the servers it left: its link networks, which no member uses any more.
        InstanceDatabaseNetworks.sweepFor(ApplicationReleases.linkOwnerOf(app), true, left);
    }

    /**
     * Removes the old copy a switched record's stamp names, then clears the stamp and records a move to another server
     * in the record's history; a removal that fails keeps the stamp, for the boot's retry and the database's own
     * removal of it ({@link #retireRequested}), and alerts the operator by name.
     */
    public void retire(@NonNull Row database) {
        String kept = removeOldCopy(database, UnfinishedDestroys.Policy.AUTOMATIC);
        if (kept != null) {
            alertKept(database, kept);
        }
    }

    /**
     * {@link #retire}'s removal under {@code policy}, without its alert.
     *
     * AIDEV-NOTE: an old engine instance goes only once it is established that it serves no database
     * ({@link DatabaseInstances#servedBy}): the stamp names the copy that does NOT serve, and a stamp that outlived a
     * change of where the record lives must never cost the copy that serves. Its data folder stays: the instance goes
     * to the trash, whose delete for good removes it (InstancePurges). Only the instance on the old server, never
     * another server's.
     *
     * @return why the old copy stays, null when it is gone or no stamp stood
     */
    private @Nullable String removeOldCopy(@NonNull Row database, UnfinishedDestroys.@NonNull Policy policy) {
        int recordId = database.get(DatabaseModel.ID);
        Integer oldServer = database.get(DatabaseModel.MOVE_SERVER_ID);
        if (oldServer == null) {
            return null;
        }
        int serving = HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID));
        try {
            Integer oldEngine = database.get(DatabaseModel.MOVE_ENGINE_ID);
            if (oldEngine != null) {
                if (DatabaseModel.isShared(database) && oldEngine.equals(database.get(DatabaseModel.ENGINE_ID))
                        && HostModel.canonicalHostId(oldServer) == serving) {
                    throw new IOException("The stamped shared database server " + oldEngine
                        + " is the one that serves it, so its copy there is kept");
                }
                Row engine = Models.get(DatabaseEngineModel.class).findById(oldEngine);
                if (engine != null) {
                    EngineHost old = EngineHost.ofEngine(engine);
                    this.service.dropLogical(old, requireHandle(old), database.get(DatabaseModel.DB_NAME),
                        database.get(DatabaseModel.DB_USER), "the move left");
                }
            } else {
                EngineHost old = EngineHost.dedicated(database).onServer(oldServer);
                Row instance = DatabaseInstances.ownedOn(old);
                if (instance != null) {
                    List<Integer> served = DatabaseInstances.servedBy(instance);
                    if (!served.isEmpty()) {
                        throw new IOException("Its engine instance " + instance.get(InstanceModel.NAME)
                            + " still serves database " + served + ", so it is kept");
                    }
                    DatabaseInstances.destroyFor(old, false, policy);
                }
            }
        } catch (IOException | RuntimeException kept) {
            String reason = ConsoleRedaction.reasonOf(DatabaseModel.MODEL_ID, recordId, kept);
            Blast.log("DB-SERVER-MOVE: the old copy of", database.get(DatabaseModel.NAME), "on",
                HostModel.nameOf(oldServer), "could not be removed -", reason);
            return reason;
        }
        clearStamp(recordId);
        if (HostModel.canonicalHostId(oldServer) != serving) {
            History.event(Models.get(DatabaseModel.class), recordId, Change.fact(HohenheimActivityAction.MIGRATED,
                Map.of(HohenheimActivityAction.FROM_KEY, HostModel.nameOf(oldServer),
                    HohenheimActivityAction.TO_KEY, HostModel.nameOf(serving))));
        }
        return null;
    }

    /** Alerts the operator by name that the old copy of a stamped record stays, and how it is removed. */
    private static void alertKept(@NonNull Row database, @NonNull String reason) {
        String name = database.get(DatabaseModel.NAME);
        int oldServer = HostModel.canonicalHostId(database.get(DatabaseModel.MOVE_SERVER_ID));
        int serving = HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID));
        String code = codeOf(database);
        Alerts.trySend(NotificationEvents.DATABASE_MOVE_LEFTOVER, Alerts.about(DatabaseModel.MODEL_ID, name),
            HohenheimMicrocopy.ALERT.of("database_move_leftover_subject").withArg("name", name),
            oldServer != serving ? HohenheimMicrocopy.ALERT.of("database_server_move_leftover_body")
                    .withArg("name", name).withArg("server", HostModel.nameOf(serving))
                    .withArg("old", HostModel.nameOf(oldServer)).withArg("reason", reason).withArg("code", code)
                : HohenheimMicrocopy.ALERT.of("database_move_leftover_body").withArg("name", name)
                    .withArg("engine", servingEngineName(database)).withArg("reason", reason)
                    .withArg("code", code));
    }

    /** @return the code an operator names the database by in its tools */
    private static @NonNull String codeOf(@NonNull Row database) {
        return String.valueOf(RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID,
            String.valueOf((Object) database.get(DatabaseModel.ID))));
    }

    private static @NonNull String servingEngineName(@NonNull Row database) {
        Integer engineId = database.get(DatabaseModel.ENGINE_ID);
        Row engine = engineId == null ? null : Models.get(DatabaseEngineModel.class).findById(engineId);
        return engine == null ? String.valueOf((Object) database.get(DatabaseModel.NAME))
            : String.valueOf((Object) engine.get(DatabaseEngineModel.NAME));
    }

    /**
     * The records whose stamp outlived the window that wrote it: a controller killed after an app's handoff, an old
     * copy whose removal failed, an engine change killed before its old engine went. A record of an app still in its
     * move window is its settle's, never this.
     */
    public static @NonNull List<Row> leftBehind() {
        List<Row> stamped = Models.get(DatabaseModel.class).find().where(DatabaseModel.MOVE_SERVER_ID.isNotNull())
            .orderBy(DatabaseModel.ID, SortOrder.ASC).all();
        Set<Integer> left = leftBehindAmong(stamped);
        return stamped.stream().filter(database -> left.contains((Integer) database.get(DatabaseModel.ID))).toList();
    }

    /**
     * Which of these records' stamps outlived the window that wrote them ({@link #leftBehind}): no read for records
     * without a stamp, else one of the apps in a move and, while one is, one of the stamped records' links.
     *
     * @return their ids
     */
    public static @NonNull Set<Integer> leftBehindAmong(@NonNull Collection<? extends Row> databases) {
        Set<Integer> stamped = new LinkedHashSet<>();
        for (Row database : databases) {
            if (database.get(DatabaseModel.MOVE_SERVER_ID) != null) {
                stamped.add(database.get(DatabaseModel.ID));
            }
        }
        if (stamped.isEmpty()) {
            return stamped;
        }
        Set<Integer> moving = new HashSet<>();
        for (Row instance : Models.get(InstanceModel.class).find()
                .where(InstanceModel.STATUS.eq(InstanceModel.STATUS_MIGRATING)).all()) {
            moving.add(ApplicationReleases.linkOwnerOf(instance));
        }
        if (!moving.isEmpty()) {
            for (Row link : Models.get(InstanceDatabaseModel.class).find()
                    .where(InstanceDatabaseModel.DATABASE_ID.in(List.copyOf(stamped))).all()) {
                if (moving.contains((Integer) link.get(InstanceDatabaseModel.INSTANCE_ID))) {
                    stamped.remove((Integer) link.get(InstanceDatabaseModel.DATABASE_ID));
                }
            }
        }
        return stamped;
    }

    /**
     * What a read of these databases says of the old copy a move left and could not remove, while its stamp stands
     * past its window: which copy, on which server, why its removal failed when its engine instance recorded why,
     * and the call that removes it. No read for a page without a stamp.
     *
     * @return per database id its words; one without a left copy is absent
     */
    public static @NonNull Map<Integer, Microcopy> leftCopies(@NonNull List<? extends Row> databases) {
        Set<Integer> left = leftBehindAmong(databases);
        if (left.isEmpty()) {
            return Map.of();
        }
        List<Integer> engineIds = new ArrayList<>();
        for (Row database : databases) {
            Integer engine = database.get(DatabaseModel.MOVE_ENGINE_ID);
            if (engine != null && left.contains((Integer) database.get(DatabaseModel.ID))) {
                engineIds.add(engine);
            }
        }
        Map<Integer, Row> engines = new HashMap<>();
        if (!engineIds.isEmpty()) {
            for (Row engine : Models.get(DatabaseEngineModel.class).find()
                    .where(DatabaseEngineModel.ID.in(engineIds)).all()) {
                engines.put(engine.get(DatabaseEngineModel.ID), engine);
            }
        }
        Map<Integer, List<Row>> owned = OwnedInstances.allOwnedAmong(DatabaseModel.MODEL_ID, List.copyOf(left));
        Map<Integer, Microcopy> said = new LinkedHashMap<>();
        for (Row database : databases) {
            int id = database.get(DatabaseModel.ID);
            if (!left.contains(id)) {
                continue;
            }
            int oldServer = HostModel.canonicalHostId(database.get(DatabaseModel.MOVE_SERVER_ID));
            Integer engineId = database.get(DatabaseModel.MOVE_ENGINE_ID);
            if (engineId != null) {
                Row engine = engines.get(engineId);
                said.put(id, HohenheimMicrocopy.DATABASE_OVERVIEW.of("database_move_left_copy")
                    .withArg("database", String.valueOf((Object) database.get(DatabaseModel.DB_NAME)))
                    .withArg("engine", engine == null ? String.valueOf(engineId)
                        : String.valueOf((Object) engine.get(DatabaseEngineModel.NAME)))
                    .withArg("server", HostModel.nameOf(oldServer)).withArg("code", codeOf(database)));
                continue;
            }
            Row instance = null;
            for (Row candidate : owned.getOrDefault(id, List.of())) {
                if (HostModel.canonicalHostId(candidate.get(InstanceModel.HOST_ID)) == oldServer) {
                    instance = candidate;
                    break;
                }
            }
            String why = instance == null ? null : removalFailureOf(instance);
            Microcopy words = HohenheimMicrocopy.DATABASE_OVERVIEW.of(why == null ? "database_move_left_engine"
                    : "database_move_left_engine_why")
                .withArg("engine", instance == null ? EngineHost.dedicated(database).name()
                    : String.valueOf((Object) instance.get(InstanceModel.NAME)))
                .withArg("server", HostModel.nameOf(oldServer)).withArg("code", codeOf(database));
            said.put(id, why == null ? words : words.withArg("reason", why));
        }
        return said;
    }

    /**
     * @return what the engine instance recorded when its removal failed (the destroy's own error, or its end held
     *         after failed attempts), null when it recorded no such failure
     */
    private static @Nullable String removalFailureOf(@NonNull Row instance) {
        HohenheimActivityAction cause = InstanceModel.stoppageCauseOf(instance);
        return cause == HohenheimActivityAction.WORKLOAD_REMOVE_FAILED
                || cause == HohenheimActivityAction.DESTROY_UNFINISHED
            ? instance.get(InstanceModel.STOPPAGE_DETAIL) : null;
    }

    /**
     * {@link #retire} of a record {@link #leftBehind} found, under its content lease and read again inside it, then
     * the link networks of its apps on the server it left; a database a running operation holds is left to it.
     */
    public void retireLeftBehind(@NonNull Row database) {
        try {
            Kept kept = retireUnderLease(database.get(DatabaseModel.ID), UnfinishedDestroys.Policy.AUTOMATIC);
            if (kept != null) {
                alertKept(kept.database(), kept.reason());
            }
        } catch (IOException | DomainRefusal held) {
            Blast.log("DB-SERVER-MOVE: the old copy of", database.get(DatabaseModel.NAME),
                "is left to the operation holding it -", held.getMessage());
        }
    }

    /**
     * The database's own removal of the old copy its read names ({@link #leftCopies}): {@link #retireLeftBehind} as
     * an operator's requested finish, which also ends an engine instance whose automatic retries were held back. A
     * record whose stamp is gone has nothing left, and the call does nothing.
     *
     * @throws Violations {@code database_old_engine_failed} naming why the old copy stays
     * @throws IOException when the database's content lease could not be taken, or an app's move still settles it
     */
    public void retireRequested(int recordId) throws IOException {
        Kept kept = retireUnderLease(recordId, UnfinishedDestroys.Policy.REQUESTED);
        if (kept != null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_old_engine_failed")
                .withArg("name", shownName(kept.database())).withArg("reason", kept.reason()));
        }
    }

    /**
     * An old copy that stays, with why.
     *
     * @param database the record as read under its lease
     * @param reason   why its removal failed
     */
    private record Kept(@NonNull Row database, @NonNull String reason) {
    }

    /** @return the old copy that stays, null when it is gone or no stamp stood */
    private @Nullable Kept retireUnderLease(int recordId, UnfinishedDestroys.@NonNull Policy policy)
            throws IOException {
        return DatabaseContentLock.exclusive(recordId, InstanceOperationLock.Contention.REFUSE, () -> {
            Row fresh = Models.get(DatabaseModel.class).findById(recordId);
            Integer oldServer = fresh == null ? null : fresh.get(DatabaseModel.MOVE_SERVER_ID);
            if (oldServer == null) {
                return null;
            }
            if (!leftBehindAmong(List.of(fresh)).contains(recordId)) {
                // Its app's move window is still open: that move's settle decides this copy, never this call.
                throw new IOException("The move of an app using it is still settling its old copy");
            }
            String reason = removeOldCopy(fresh, policy);
            if (HostModel.canonicalHostId(oldServer) != HostModel.canonicalHostId(fresh.get(DatabaseModel.HOST_ID))) {
                for (Row link : Models.get(InstanceDatabaseModel.class).find()
                        .where(InstanceDatabaseModel.DATABASE_ID.eq(recordId)).all()) {
                    InstanceDatabaseNetworks.sweepFor(link.get(InstanceDatabaseModel.INSTANCE_ID), true,
                        Set.of(HostModel.canonicalHostId(oldServer)));
                }
            }
            return reason == null ? null : new Kept(fresh, reason);
        });
    }

    private static void clearStamp(int recordId) {
        Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(recordId))
            .assign(DatabaseModel.MOVE_SERVER_ID, null)
            .assign(DatabaseModel.MOVE_ENGINE_ID, null)
            .updateAll();
    }

    private static @NonNull String requireHandle(@NonNull EngineHost host) throws IOException {
        String handle = DatabaseInstances.handleOf(host);
        if (handle == null) {
            throw new IOException("Shared database server '" + host.name() + "' owns no instance");
        }
        return handle;
    }

    /**
     * Points every database of the app the move copied to this server back at its old copy (when it was switched),
     * removes the copy made here and clears the stamps.
     *
     * @return false when something could not be removed (its stamp stays, for the next settle)
     */
    public boolean rollBackAll(@NonNull Row app, int serverId) {
        boolean all = true;
        for (Row database : InstanceDatabaseLinks.databasesOf(app)) {
            if (database.get(DatabaseModel.MOVE_SERVER_ID) == null) {
                continue;
            }
            Row current = database;
            if (HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID)) == serverId) {
                swap(database);
                current = Objects.requireNonNull(Models.get(DatabaseModel.class)
                    .findById(database.get(DatabaseModel.ID)), "the moving database");
            }
            Integer stamp = current.get(DatabaseModel.MOVE_SERVER_ID);
            if (stamp == null || stamp != serverId) {
                continue;
            }
            try {
                removeLanded(current, serverId);
                clearStamp(current.get(DatabaseModel.ID));
            } catch (IOException | RuntimeException undeletable) {
                Blast.log("DB-SERVER-MOVE: rollback could not remove the copy of", current.get(DatabaseModel.NAME),
                    "on", HostModel.nameOf(serverId), "-",
                    ConsoleRedaction.reasonOf(DatabaseModel.MODEL_ID, current.get(DatabaseModel.ID), undeletable));
                all = false;
            }
        }
        return all;
    }

    /** Removes what the move made on the target: the record's engine there, or the logical database it stamped made. */
    private void removeLanded(@NonNull Row database, int serverId) throws IOException {
        Integer engineId = database.get(DatabaseModel.MOVE_ENGINE_ID);
        if (engineId == null) {
            EngineHost landed = EngineHost.dedicated(database).onServer(serverId);
            if (DatabaseInstances.ownedOn(landed) != null) {
                DatabaseInstances.destroyFor(landed, true);
            }
            return;
        }
        Row engine = Models.get(DatabaseEngineModel.class).findById(engineId);
        if (engine == null) {
            return;   // the server went, and its databases with it
        }
        EngineHost landed = EngineHost.ofEngine(engine);
        this.service.dropLogical(landed, requireHandle(landed), database.get(DatabaseModel.DB_NAME),
            database.get(DatabaseModel.DB_USER), "a rolled-back move made");
    }
}
