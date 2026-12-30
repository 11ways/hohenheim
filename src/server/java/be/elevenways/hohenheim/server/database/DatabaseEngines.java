package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.ContainerVolumeMoves;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.RestoreWaits;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.Secrets;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Lifecycle of SHARED database engines ({@link DatabaseEngineModel}): choosing or creating the engine a new database
 * of a kind and image line goes on, keeping it running, and taking it down once nothing lives on it.
 *
 * AIDEV-NOTE: an engine is never provisioned by a job of its own when a database needs
 * it -- the database's provisioning job calls {@link #ensureRunning} itself, serialized
 * per engine. The provisioning pool has two threads; two databases each waiting on a
 * third job to bring their engine up would hold both threads and starve it. Whoever
 * needs the engine brings it up, and the lock makes the second caller find it running.
 */
public final class DatabaseEngines {

    /** The GeneratedRows source token, and the Accountability origin of every write here. */
    public static final String SOURCE = "database_engine";

    private static final KeyedLocks<Integer> LOCKS = new KeyedLocks<>();

    private DatabaseEngines() {
    }

    private static DatabaseEngineModel model() {
        return Models.get(DatabaseEngineModel.class);
    }

    /** The engine row, or an IOException naming the id. */
    public static @NonNull Row require(int engineId) throws IOException {
        Row row = model().findById(engineId);
        if (row == null) {
            throw new IOException("No shared database engine with id " + engineId);
        }
        return row;
    }

    /** Every managed database record living on one engine, by id. */
    public static @NonNull List<Row> databasesOn(int engineId) {
        return Models.get(DatabaseModel.class).findAll(DatabaseModel.ENGINE_ID, engineId);
    }

    /**
     * @return every managed database record holding a logical database on one engine, trashed ones included: a
     *         database kept in the trash with a moved app keeps its data, its name and its user there
     */
    public static @NonNull List<Row> heldOn(int engineId) {
        return Models.get(DatabaseModel.class).find().withTrashed().noCache()
            .where(DatabaseModel.ENGINE_ID.eq(engineId)).all();
    }

    /**
     * THE shared engine a new database without a named one goes on: the oldest general (for everyone) one of its
     * kind on the host whose image line is the one asked for ({@link ManagedDatabase.Engine#lineOf}), or a fresh one
     * of that image whose engine INSTANCE ROW is reserved inline (so a host without room refuses on the caller's
     * form) and whose container the first {@link #ensureRunning} brings up.
     *
     * AIDEV-NOTE: a host holds any number of shared engines of every kind, several of one kind and version too (Jelle,
     * 2026-12-07); none is "the" engine of its kind. A database named none never lands on another line: a host whose
     * engines of the kind all run another major gets one more, of the asked line.
     *
     * @param requestedImage the image the caller wants, or null/blank for the engine's created image
     *                       ({@link ManagedDatabase.Engine#createdImage}); for an existing database, the image it runs
     * @throws Violations {@code database_placement_unsupported}, {@code database_image_major_unknown} for a new engine
     *                    of an image whose data folder cannot be told, or any quota / capacity refusal of the
     *                    reservation
     */
    public static @NonNull Row findOrCreateShared(int serverId,
                                                  ManagedDatabase.@NonNull Engine engine,
                                                  @Nullable String requestedImage) {
        if (!engine.supportsLogicalDatabases()) {
            throw Violations.ofField(DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_SHARED,
                HohenheimMicrocopy.VIOLATIONS.of("database_placement_unsupported")
                    .withArg("engine", engine.token()));
        }
        // Made new, it stores the image it runs (ManagedDatabase.Engine#createdImage).
        String image = engine.createdImage(requestedImage);
        Row existing = sharedFor(serverId, engine, image);
        if (existing != null) {
            return existing;
        }
        engine.requireDataPathKnown(image);
        // Made new, it stores its engine's created memory limit (ManagedDatabase.Engine#createdLimits).
        ResourceLimits limits = engine.createdLimits(ResourceLimits.none(), false);
        Row row = model().createEmptyRow();
        row.set(DatabaseEngineModel.NAME, nameFor(serverId, engine));
        row.set(DatabaseEngineModel.ENGINE, engine.token());
        row.set(DatabaseEngineModel.IMAGE, image);
        row.set(DatabaseEngineModel.HOST_ID, serverId);
        row.set(DatabaseEngineModel.ROOT_USER, rootUserOf(engine));
        row.set(DatabaseEngineModel.ROOT_PASSWORD, Secrets.generatePassword());
        row.set(DatabaseEngineModel.MEMORY_LIMIT_MB, limits.memoryMb());
        row.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_PROVISIONING);
        model().save(row);
        reserveRow(row, limits);
        Blast.log("DB-ENGINE: created shared", engine.token(), "engine",
            row.get(DatabaseEngineModel.NAME), "running", image, "on server", HostModel.nameOf(serverId));
        return row;
    }

    /**
     * @param image the image whose line the engine must run (an existing database's own, or a new one's created one)
     * @return the oldest general shared engine of the kind on the host running that line, null when none does; one
     *         whose data went with its disk is passed over ({@link #keepingTheirData})
     */
    public static @Nullable Row sharedFor(int serverId, ManagedDatabase.@NonNull Engine engine,
                                          @NonNull String image) {
        return ofLine(keepingTheirData(model().find().where(DatabaseEngineModel.HOST_ID.eq(serverId))
            .where(DatabaseEngineModel.ENGINE.eq(engine.token()))
            .where(DatabaseEngineModel.FOR_EVERYONE.eq(true))
            .orderBy(DatabaseEngineModel.ID, SortOrder.ASC).all()), engine, image);
    }

    /**
     * AIDEV-NOTE: 2026-12-30: a server whose data went with a replaced disk is never started again until that is back
     * (RestoreWaits.lose), yet its record still reads as serving: a dump restored after the disk was replaced landed on
     * it and failed. A database goes on another server, made when there is none.
     *
     * @return the engines among these a database may be put on, in their order
     */
    static @NonNull List<Row> keepingTheirData(@NonNull List<Row> engines) {
        if (engines.isEmpty()) {
            return engines;
        }
        Set<Integer> lost = RestoreWaits.ownersThatLost(DatabaseEngineModel.MODEL_ID);
        return lost.isEmpty() ? engines : engines.stream()
            .filter(engine -> !lost.contains(engine.get(DatabaseEngineModel.ID))).toList();
    }

    /**
     * {@link #sharedFor} among engine rows already read: the first general one of the kind running the image's line.
     *
     * @param engines rows in id order; others than general ones of the kind are passed over
     */
    public static @Nullable Row ofLine(@NonNull List<Row> engines, ManagedDatabase.@NonNull Engine engine,
                                       @NonNull String image) {
        String line = engine.lineOf(image);
        for (Row candidate : engines) {
            if (engine.token().equals(candidate.get(DatabaseEngineModel.ENGINE))
                    && !Boolean.FALSE.equals(candidate.get(DatabaseEngineModel.FOR_EVERYONE))
                    && line.equals(engine.lineOf(runningImage(candidate)))) {
                return candidate;
            }
        }
        return null;
    }

    /** @return the image a shared engine row runs: the one it names, else what one naming none has always run */
    public static @NonNull String runningImage(@NonNull Row engineRow) {
        // Read off the row alone: list reads call it per row, and EngineHost.ofEngine also resolves the host.
        return Objects.requireNonNull(ManagedDatabase.Engine.forToken(engineRow.get(DatabaseEngineModel.ENGINE)),
            "engine token").imageOf(engineRow.get(DatabaseEngineModel.IMAGE));
    }

    /**
     * Reserve (or re-reserve with new ceilings) the engine's instance row inline.
     *
     * @throws Violations quota, capacity, fence or attribution refusals, unwrapped
     */
    public static int reserveRow(@NonNull Row engineRow, @NonNull ResourceLimits limits) {
        EngineHost host = EngineHost.ofEngine(engineRow);
        EngineHost sized = new EngineHost(host.ownerModel(), host.ownerId(), host.name(),
            host.engine(), host.image(), false, host.rootUser(), host.rootPassword(),
            host.initDatabase(), host.serverId(), limits, true);
        try {
            return DatabaseInstances.reserveEngineRow(sized);
        } catch (RuntimeException | Error unchecked) {
            throw unchecked;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @throws Violations {@code database_image_engine_mismatch} when a non-blank requested image is of another line
     *         than the engine runs ({@link ManagedDatabase.Engine#lineOf}): a pin of the same line is the engine's
     */
    public static void requireImageMatch(@NonNull Row engineRow, @Nullable String requestedImage) {
        if (requestedImage == null || requestedImage.isBlank()) {
            return;
        }
        EngineHost host = EngineHost.ofEngine(engineRow);
        String running = host.resolvedImage();
        if (!host.engine().lineOf(running).equals(host.engine().lineOf(requestedImage))) {
            throw Violations.ofField(DatabaseModel.IMAGE.getName(), requestedImage,
                HohenheimMicrocopy.VIOLATIONS.of("database_image_engine_mismatch")
                    .withArg("image", requestedImage.trim())
                    .withArg("engine", String.valueOf((Object) engineRow.get(DatabaseEngineModel.NAME)))
                    .withArg("running", running));
        }
    }

    /**
     * Bring the engine's container up if it is not serving, and stamp the outcome on
     * the row. Serialized per engine, so concurrent databases provisioning onto a fresh
     * engine deploy it once. The fresh container rejoins every attached workload's link
     * network inside the deploy itself (DatabaseServingLinkHook), as on every other lane.
     *
     * @throws IOException when the engine cannot be brought up; the row reads failed
     *         with the reason
     */
    public static void ensureRunning(int engineId) throws IOException {
        try (var ignored = LOCKS.hold(engineId)) {
            Row row = require(engineId);
            EngineHost host = EngineHost.ofEngine(row);
            ManagedDatabase.LiveStatus live = DatabaseInstances.liveStatus(host);
            if (DatabaseModel.STATUS_ACTIVE.equals(row.get(DatabaseEngineModel.STATUS))
                    && live.running() && !live.workloadDead()) {
                return;
            }
            try {
                DatabaseInstances.deploy(host);
                setStatus(engineId, DatabaseModel.STATUS_ACTIVE, null);
            } catch (IOException e) {
                failed(engineId, DeployFailure.storedReason(e));
                throw e;
            }
            reconcileIsolationLogged(engineId);
        }
    }

    /**
     * Re-assert the TENANT ISOLATION of every logical database on one serving shared
     * engine, as root, through {@link ManagedDatabase.Engine#isolationCommand}.
     *
     * AIDEV-NOTE: this is how databases created BEFORE the isolation fixes of 2026-09-23
     * get repaired, since a migration cannot reach an engine: Postgres engines granted
     * CONNECT to PUBLIC on every database, and MySQL grants named the database with its
     * {@code _} unescaped (a wildcard). Every command is idempotent. It runs after each
     * engine (re)deploy and from the boot-and-hourly {@code ReconcileEngineIsolation}
     * task, which is what makes a failure reach an operator. An engine-wide command
     * (Postgres) runs once per call however many records share it.
     *
     * @return one line per database whose repair did not take; empty when all held
     * @throws IOException when the engine is not serving, so nothing could be confirmed
     */
    public static @NonNull List<String> reconcileIsolation(int engineId) throws IOException {
        Row row = require(engineId);
        EngineHost host = EngineHost.ofEngine(row);
        ManagedDatabase.LiveStatus live = DatabaseInstances.liveStatus(host);
        String handle = DatabaseInstances.handleOf(host);
        if (!live.running() || handle == null) {
            throw new IOException("Shared engine '" + host.name() + "' is " + live.state()
                + "; its tenant isolation cannot be confirmed until it serves");
        }
        DockerClient docker = new HostService().clientFor(HostModel.nameOf(host.serverId()));
        List<String> failures = new ArrayList<>();
        Set<List<String>> ran = new HashSet<>();
        for (Row database : heldOn(engineId)) {
            String name = String.valueOf((Object) database.get(DatabaseModel.NAME));
            String logical = database.get(DatabaseModel.DB_NAME);
            String user = database.get(DatabaseModel.DB_USER);
            if (!ManagedDatabase.Engine.isLogicalIdentifier(logical)
                    || !ManagedDatabase.Engine.isLogicalIdentifier(user)) {
                failures.add(name + ": its database or user name cannot be carried by the"
                    + " isolation script");
                continue;
            }
            List<String> command = host.engine().isolationCommand(host.rootUser(), logical, user);
            if (command == null || !ran.add(command)) {
                continue;
            }
            // The long-operation bound: Postgres's isolation script revokes on every database of the engine.
            DockerClient.ExecResult result = docker.exec(handle, command,
                host.engine().logicalEnv(host.rootPassword(), null), DockerClient.LONG_OP_TIMEOUT_MS);
            if (result.exitCode() != 0) {
                failures.add(name + ": exit " + result.exitCode() + ": "
                    + (result.stderr() + " " + result.stdout()).trim());
            }
        }
        return failures;
    }

    /** {@link #reconcileIsolation} after a (re)deploy: the task run is what alerts. */
    private static void reconcileIsolationLogged(int engineId) {
        try {
            List<String> failures = reconcileIsolation(engineId);
            if (!failures.isEmpty()) {
                Blast.log("DB-ENGINE: isolation repair failed on engine", engineId, "-",
                    ConsoleRedaction.redactedReason(DatabaseEngineModel.MODEL_ID, engineId, String.valueOf(failures)));
            }
        } catch (IOException | RuntimeException e) {
            Blast.log("DB-ENGINE: isolation of engine", engineId, "not confirmed -",
                ConsoleRedaction.reasonOf(DatabaseEngineModel.MODEL_ID, engineId, e));
        }
    }

    /**
     * Recreate the engine container with the row's CURRENT ceilings: the resize lane,
     * run after the row and its reservation were written. Same recreate discipline as a
     * dedicated database's resize; open connections drop until the engine is back, and
     * its link networks are rejoined inside the deploy (DatabaseServingLinkHook).
     */
    public static void redeploy(int engineId) throws IOException {
        try (var ignored = LOCKS.hold(engineId)) {
            Row row = require(engineId);
            try {
                DatabaseInstances.deploy(EngineHost.ofEngine(row));
                EngineConnections.forget(engineId);
                setStatus(engineId, DatabaseModel.STATUS_ACTIVE, null);
            } catch (IOException | RuntimeException e) {
                // Whatever ended it, the failed status says why: a refusal in its own words, read on the server's page.
                failed(engineId, DeployFailure.storedReason(e));
                throw e;
            }
            reconcileIsolationLogged(engineId);
        }
    }

    /** A body run under an engine's lock that fails the way engine work fails. */
    @FunctionalInterface
    interface LockedWork<T> {
        T run() throws IOException;
    }

    /**
     * Run {@code work} holding the engine's lock, the one {@link #ensureRunning} and {@link #redeploy} hold; reentrant,
     * so the body may call either.
     *
     * AIDEV-NOTE: this is what serializes every write of a logical user's password into the engine with the store of
     * that password on the record (DatabaseService.changePassword and provisionLogical): a body re-reads the record
     * INSIDE it, so no exec can hand the engine a password the record is about to stop naming.
     */
    static <T> T underLock(int engineId, @NonNull LockedWork<T> work) throws IOException {
        try (var ignored = LOCKS.hold(engineId)) {
            return work.run();
        }
    }

    /** A download must not queue behind another tenant's provisioning or password change. */
    static <T> T underLock(int engineId, int databaseId, InstanceOperationLock.@NonNull Contention contention,
                           @NonNull LockedWork<T> work) throws IOException {
        KeyedLocks.@Nullable Held claim = switch (contention) {
            case QUEUE -> LOCKS.hold(engineId);
            // The engine's lock knows no timed wait: who wants an answer now gets the refusal now.
            case REFUSE, ANSWER -> LOCKS.tryHold(engineId);
        };
        if (claim == null) throw DatabaseContentLock.busy(databaseId);
        try (claim) {
            return work.run();
        }
    }

    /** {@link #ensureRunning} on the provisioning pool, flipping the row's status. */
    public static void provisionInBackground(int engineId) {
        DatabaseService.submit(() -> {
            try {
                ensureRunning(engineId);
            } catch (Exception e) {
                Blast.log("DB-ENGINE: provisioning failed for engine", engineId, "-",
                    ConsoleRedaction.reasonOf(DatabaseEngineModel.MODEL_ID, engineId, e));
            }
        });
    }

    /**
     * {@link #redeploy} on the provisioning pool: the resize lane's background half.
     *
     * AIDEV-NOTE: NOT {@link #provisionInBackground}. That one calls {@code ensureRunning},
     * which returns early for an engine that is already active and running -- exactly the
     * engine a resize has to recreate, so a resize submitted through it would book the new
     * ceiling and change nothing on the host.
     */
    public static void redeployInBackground(int engineId) {
        DatabaseService.submit(() -> {
            try {
                redeploy(engineId);
            } catch (Exception e) {
                Blast.log("DB-ENGINE: resize failed for engine", engineId, "-",
                    ConsoleRedaction.reasonOf(DatabaseEngineModel.MODEL_ID, engineId, e));
            }
        });
    }

    /**
     * Verified end of life: refused by name while any managed database still lives on
     * the engine, else the instance is destroyed through {@link DatabaseInstances}
     * (verified), the data volume follows when asked, and only then the row goes.
     *
     * @throws IOException when the teardown could not be confirmed; the row is kept
     *         as {@code destroy_failed} with the reason
     */
    public static void destroy(int engineId, boolean removeData) throws IOException {
        destroy(engineId, removeData, UnfinishedDestroys.Policy.AUTOMATIC);
    }

    /**
     * {@link #destroy(int, boolean)}, the engine's instance destroyed under {@code policy}: the engine's requested
     * Delete is the one way to retry an engine instance whose destroy was left unfinished.
     */
    public static void destroy(int engineId, boolean removeData, UnfinishedDestroys.@NonNull Policy policy)
            throws IOException {
        Row row = require(engineId);
        List<Row> hosted = heldOn(engineId);
        if (!hosted.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_engine_in_use")
                .withArg("name", String.valueOf((Object) row.get(DatabaseEngineModel.NAME)))
                .withArg("databases", names(hosted)));
        }
        try {
            DatabaseInstances.destroyFor(EngineHost.ofEngine(row), removeData, policy);
        } catch (IOException e) {
            stamp(engineId, DatabaseModel.STATUS_DESTROY_FAILED, ConsoleRedaction.storedLine(
                HohenheimMicrocopy.VIOLATIONS.of("database_destroy_unverified"), e,
                ConsoleRedaction.secretsOfOwner(DatabaseEngineModel.MODEL_ID, engineId)));
            Blast.log("DB-ENGINE: the removal of engine", engineId, "could not be confirmed -",
                ConsoleRedaction.reasonOf(DatabaseEngineModel.MODEL_ID, engineId, e));
            throw new IOException("Destroy of engine '" + row.get(DatabaseEngineModel.NAME)
                + "' could not verify its teardown (record kept): " + e.getMessage(), e);
        }
        model().find().where(DatabaseEngineModel.ID.eq(engineId)).delete();
    }

    /** The force-destroy escape hatch: abandon the instance, delete the row recorded as forced, no daemon. */
    public static void forceDestroy(int engineId) throws IOException {
        Row row = require(engineId);
        List<Row> hosted = heldOn(engineId);
        if (!hosted.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_engine_in_use")
                .withArg("name", String.valueOf((Object) row.get(DatabaseEngineModel.NAME)))
                .withArg("databases", names(hosted)));
        }
        DatabaseInstances.abandonInstance(EngineHost.ofEngine(row));
        model().find().where(DatabaseEngineModel.ID.eq(engineId)).delete(Change.fact(HohenheimActivityAction.FORCED));
    }

    /** The names of managed databases, joined for a sentence. */
    public static @NonNull String names(@NonNull List<Row> databases) {
        StringBuilder names = new StringBuilder();
        for (Row database : databases) {
            if (names.length() > 0) {
                names.append(", ");
            }
            names.append(String.valueOf((Object) database.get(DatabaseModel.NAME)));
        }
        return names.toString();
    }

    /**
     * Stamp an outcome; a reason is stored on failure and cleared otherwise. THE write of an engine's failure reason:
     * daemon or engine text can quote its root password or a hosted database's, so it is stored redacted.
     *
     * AIDEV-NOTE: a two-column atomic update, never a load-mutate-save, as a database's own stamp
     * (DatabaseService.setStatus). A background deploy stamped its failure by saving the whole row it read, so an
     * operator's change landing meanwhile (for_everyone false, making the server one project's) went back unsaid.
     */
    public static void setStatus(int engineId, @NonNull String status, @Nullable String reason) {
        stamp(engineId, status, ConsoleRedaction.redactedReason(DatabaseEngineModel.MODEL_ID, engineId, reason));
    }

    /**
     * {@link #setStatus} to failed with its reason kept as words ({@link ConsoleRedaction#storedLine}, each argument
     * redacted through the engine's secrets), which every reader reads in its own language.
     */
    public static void failed(int engineId, @NonNull Microcopy failure) {
        stamp(engineId, DatabaseModel.STATUS_FAILED, ConsoleRedaction.storedLine(failure,
            ConsoleRedaction.secretsOfOwner(DatabaseEngineModel.MODEL_ID, engineId),
            DeployFailure.UNKNOWN.said(Map.of())));
    }

    private static void stamp(int engineId, @NonNull String status, @Nullable String stored) {
        model().find()
            .where(DatabaseEngineModel.ID.eq(engineId))
            .assign(DatabaseEngineModel.STATUS, status)
            .assign(DatabaseEngineModel.FAILURE_REASON, stored)
            .updateAll();
    }

    /**
     * Settles a database server's status once its engine's data moved onto its folder: a failed one is active again,
     * its reason gone, when the move started the engine on that folder, or when what failed it was that its data had
     * not moved (R10 Q4: DE109 read failed, "still keeps its volumes", after its move).
     *
     * AIDEV-NOTE: active after a move that did not start the engine is right: a record's status is its lifecycle
     * alone, and every reader takes whether it serves from its engine's instance (DatabaseVerdict), which still reads
     * down after an error (GameServerPutOnlineJourneyTest step 9b).
     *
     * @param started whether the move started the engine again
     */
    public static void settleMoved(int engineId, boolean started) {
        Row row = model().findById(engineId);
        if (row != null && DatabaseModel.STATUS_FAILED.equals(row.get(DatabaseEngineModel.STATUS))
                && (started || ContainerVolumeMoves.saysNotMoved(row.get(DatabaseEngineModel.FAILURE_REASON)))) {
            setStatus(engineId, DatabaseModel.STATUS_ACTIVE, null);
        }
    }

    /**
     * The auto-created engine's name: {@code <engine>-<host>}, made unique with a numeric
     * suffix if an operator already took that spelling.
     */
    static @NonNull String nameFor(int serverId, ManagedDatabase.@NonNull Engine engine) {
        String base = engine.token() + "-" + HostModel.nameOf(serverId);
        String candidate = base;
        for (int n = 2; model().findFirst(DatabaseEngineModel.NAME, candidate) != null; n++) {
            candidate = base + "-" + n;
        }
        return candidate;
    }

    /**
     * The superuser name an auto-created engine boots with. MySQL's is fixed by the
     * image; the others take the same word so an operator sees one spelling everywhere.
     */
    static @NonNull String rootUserOf(ManagedDatabase.@NonNull Engine engine) {
        return "root";
    }
}
