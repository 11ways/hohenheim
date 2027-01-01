package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.server.instance.ContainerVolumeMoves;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.Secrets;
import be.elevenways.hohenheim.server.cms.DeleteImpact;
import be.elevenways.hohenheim.server.cms.ProvisionedRecords;
import be.elevenways.hohenheim.server.cms.WithheldFailure;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The operator's writes of managed databases and shared engines from submitted values: create, resize and the
 * verified (or forced) teardown, each refusing by name.
 *
 * AIDEV-NOTE: the name rule is {@link DatabaseModel#requireValidName}, the one rule the model hooks also enforce; a
 * create checks it before anything is provisioned, so a refused name never reaches a daemon (the admin forms
 * used to refuse uppercase, underscore and dot names the rule accepts).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DatabaseWrites {

    /** Where a dedicated record keeps the ceilings the shared resize lane reads and writes. */
    private static final ProvisionedRecords.Columns DATABASE_CEILINGS = new ProvisionedRecords.Columns(
        DatabaseModel.ID, DatabaseModel.MEMORY_LIMIT_MB, DatabaseModel.CPU_LIMIT,
        DatabaseModel.STATUS, DatabaseModel.FAILURE_REASON);

    /** Where an engine keeps the ceilings the shared resize lane reads and writes. */
    private static final ProvisionedRecords.Columns ENGINE_CEILINGS = new ProvisionedRecords.Columns(
        DatabaseEngineModel.ID, DatabaseEngineModel.MEMORY_LIMIT_MB, DatabaseEngineModel.CPU_LIMIT,
        DatabaseEngineModel.STATUS, DatabaseEngineModel.FAILURE_REASON);

    private DatabaseWrites() {
    }

    /**
     * The service persists the record itself (status provisioning), its own storage and number of dumps kept with it,
     * and provisions the container in the background; it REFUSES a name that is already taken
     * ({@code database_name_taken}) rather than converging onto it. A database
     * name or user left out is derived from its name as the allocation funnel derives a tenant's
     * ({@link TenantDatabases#logicalNameFor}, {@link TenantDatabases#userNameFor}), an operator's name being its own.
     *
     * AIDEV-NOTE: the returned id is the row the service inserted, never the answer to a re-query by name: that is
     * how a colliding create once reported success while it had overwritten someone else's database.
     *
     * AIDEV-NOTE: until 2026-12-07 the create stored neither backup_target nor dumps_kept and answered "created": the
     * Kumulus rehearsal's next restore refused for want of a storage. Both go through {@link #ownDumpSettings}, the
     * change's own writer, on the record's one insert.
     *
     * @return the new record's id
     * @throws Violations a refused name, engine or database name, {@code database_server_for_project} for a server
     *         only one project may use, or the service's own refusals
     */
    public static @NonNull Object create(@NonNull Map<String, Object> values) {
        String name = trimmed(values.get(DatabaseModel.NAME.getName()));
        DatabaseModel.requireValidName(DatabaseModel.NAME.getName(), name);
        String engineToken = trimmed(values.get(DatabaseModel.ENGINE.getName())).toLowerCase(Locale.ROOT);
        ManagedDatabase.Engine engine = engineOf(DatabaseModel.ENGINE.getName(), engineToken);
        // Derived from the name as the funnel derives a tenant's, from the label it lower-cases first.
        String label = name.toLowerCase(Locale.ROOT);
        String database = trimmed(values.get(DatabaseModel.DB_NAME.getName()));
        if (database.isEmpty()) {
            database = TenantDatabases.logicalNameFor(label);
        }
        String user = trimmed(values.get(DatabaseModel.DB_USER.getName()));
        if (user.isEmpty()) {
            user = TenantDatabases.userNameFor(label);
        }
        // The form's entry goes by the field's input name (an HTTP caller's stored name is renamed to it before).
        OperationInput.Values given = new OperationInput.Values(values);
        String password = trimmed(given.get(DatabaseModel.DB_PASSWORD));
        if (password.isEmpty()) {
            password = Secrets.generatePassword();
        }
        String image = trimmed(values.get(DatabaseModel.IMAGE.getName()));
        boolean ephemeral = RawValues.isOn(values, DatabaseModel.EPHEMERAL);
        Integer host = values.get(DatabaseModel.HOST_ID.getName()) instanceof Integer serverId ? serverId : null;
        ResourceLimits limits = ResourceLimits.of(
            values.get(DatabaseModel.MEMORY_LIMIT_MB.getName()) instanceof Integer mb ? mb : null,
            values.get(DatabaseModel.CPU_LIMIT.getName()) instanceof Double cpus ? cpus : null);
        // A blank placement is the service's own default (shared where the engine can host logical databases and the
        // data is persistent), never a third placement here.
        String placement = trimmed(values.get(DatabaseModel.PLACEMENT.getName()));
        Integer engineId = values.get(DatabaseModel.ENGINE_ID.getName()) instanceof Integer id ? id : null;
        Row named = engineId == null ? null : Models.get(DatabaseEngineModel.class).findById(engineId);
        if (named != null) {
            // The operator's own database, made for no project, on the host of the server it names, as a project's.
            ProjectAllowances.requireServerFor(named, null);
            host = TenantDatabases.hostOn(named, host);
        }
        // The FK is canonical; the service API still speaks the (unique) server name: none is this machine.
        String server = HostModel.nameOf(host);
        Row created = new DatabaseService().createAsync(name, engine, image.isEmpty() ? null : image, user, password,
            database, ephemeral, server, limits, placement.isEmpty() ? null : placement, engineId,
            row -> ownDumpSettings(row, given));
        return created.get(DatabaseModel.ID);
    }

    /**
     * THE change of a managed database from its form or database_set: its ceilings ({@link #resize}), then its own
     * storage and number of dumps kept (any placement), so a refused ceiling stores neither.
     *
     * AIDEV-NOTE: until 2026-11-28 the update writer called resize alone, which stores the ceilings and nothing else,
     * so the form and the tool answered "changed" for backup_target and dumps_kept and stored neither.
     *
     * @param values the entries this write carries
     * @param merged the stored record's values with the submission over them; a present null is a deliberate clear
     */
    public static void change(@NonNull Row existing, @NonNull Map<String, Object> values,
                              OperationInput.@NonNull Values merged) {
        resize(existing, values, merged);
        if (ownDumpSettings(existing, merged)) {
            Models.get(DatabaseModel.class).save(existing);
        }
    }

    /**
     * Sets the record's own storage and number of dumps kept as {@code values} hold them, a null being the server's.
     *
     * @return whether either differs from what the record held
     */
    private static boolean ownDumpSettings(@NonNull Row record, OperationInput.@NonNull Values values) {
        Integer target = RawValues.parsedInt(values.get(DatabaseModel.BACKUP_TARGET_ID));
        Integer kept = RawValues.parsedInt(values.get(DatabaseModel.DUMPS_KEPT));
        if (Objects.equals(target, record.get(DatabaseModel.BACKUP_TARGET_ID))
                && Objects.equals(kept, record.get(DatabaseModel.DUMPS_KEPT))) {
            return false;
        }
        record.set(DatabaseModel.BACKUP_TARGET_ID, target);
        record.set(DatabaseModel.DUMPS_KEPT, kept);
        return true;
    }

    /**
     * THE resize: the two resource ceilings and nothing else, through the lane shared with the engines
     * ({@link ProvisionedRecords#resize}). The engine row's reservation runs INLINE, so a host without room refuses on
     * the form ({@code host_capacity_reached}). The ceilings are read off the merged record, so a ceiling the write
     * does not carry keeps its stored value.
     *
     * @param values the entries this write carries
     * @param merged the stored record's values with the submission over them
     * @throws Violations {@code database_shared_limits} for a ceiling submitted on a shared record
     */
    public static void resize(@NonNull Row existing, @NonNull Map<String, Object> values,
                              OperationInput.@NonNull Values merged) {
        if (DatabaseModel.isShared(existing)) {
            // The fields are HIDDEN on a shared record, so a submitted value did not come from the rendered form;
            // refuse it by name instead of booking a ceiling against a container this record does not own.
            if (ProvisionedRecords.carriesCeiling(values, DATABASE_CEILINGS)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_shared_limits"));
            }
            return;
        }
        DatabaseService service = new DatabaseService();
        ProvisionedRecords.resize(Models.get(DatabaseModel.class), existing, merged, DATABASE_CEILINGS,
            (row, limits) -> {
                // A database in a move, a dump or a restore is busy: its engine is recreated by nothing else meanwhile.
                DatabaseContentLock.requireIdleOrHeldHere(row.get(DatabaseModel.ID));
                // A change recreates its engine, which no deploy does while its data sits on a named volume: refused
                // in words, naming the move, before anything of it is written.
                ContainerVolumeMoves.requireOwnedMoved(DatabaseModel.MODEL_ID, row.get(DatabaseModel.ID));
                DatabaseInstances.reserveEngineRow(row, limits);
            }, service::provisionInBackground);
    }

    /**
     * THE password change of a managed database, shared or dedicated: a generated password unless one is typed, set
     * inside the engine and then stored ({@link DatabaseService#changePassword}, which re-reads the record by id and
     * holds the new password to the create rule). Attached workloads keep the password they were deployed with until
     * their next deploy or restart, which injects the stored one.
     *
     * @param typed the password to set, or null to generate one
     * @throws Violations {@code database_logical_identifier}, {@code database_logical_password} or
     *                    {@code database_password_failed}
     */
    public static void changePassword(@NonNull Row database, @Nullable Secret typed) {
        int recordId = database.get(DatabaseModel.ID);
        String password = typed == null ? Secrets.generatePassword() : typed.reveal();
        try {
            new DatabaseService().changePassword(recordId, password);
        } catch (IOException refused) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_password_failed")
                .withArg("name", String.valueOf(TenantDatabases.shownName(database)))
                .withArg("reason", String.valueOf(refused.getMessage())));
        }
    }

    /**
     * The verified teardown: a NAMED refusal, never a 500, when it is unconfirmed; the record is then kept (status
     * {@code destroy_failed}), the port claim parked, and the force delete is the recorded way out.
     *
     * @throws Violations {@code database_in_use} or a destroy failure
     */
    public static void destroy(@NonNull Row database) {
        String name = database.get(DatabaseModel.NAME);
        refuseWhileAttached(database);
        try {
            new DatabaseService().destroy(name, true, UnfinishedDestroys.Policy.REQUESTED);
        } catch (IOException e) {
            String detail = WithheldFailure.operatorDetail(e);
            String shown = TenantDatabases.shownName(database);
            throw Violations.ofForm(detail == null
                ? HohenheimMicrocopy.VIOLATIONS.of("database_destroy_failed_tenant").withArg("name", shown)
                : HohenheimMicrocopy.VIOLATIONS.of("database_destroy_failed")
                    .withArg("name", shown)
                    .withArg("reason", detail));
        }
        // Links to soft-deleted owners are debris once the database is gone: the row delete inside destroy takes them
        // along through the model funnel (InstanceDatabaseLinks).
    }

    /**
     * The operator's requested removal of the old copy a move left: the one its stamp names, through the move's own
     * retire (DatabaseServerMoves.retireRequested), else the dedicated engine a move onto a shared engine left held;
     * the database stays.
     *
     * @throws Violations {@code instance_destroy_unfinished} when the end still fails, else
     *                    {@code database_old_engine_failed} when the teardown is unconfirmed
     */
    public static void finishOldEngine(@NonNull Row database) {
        String name = database.get(DatabaseModel.NAME);
        try {
            if (database.get(DatabaseModel.MOVE_SERVER_ID) != null) {
                new DatabaseServerMoves(new DatabaseService()).retireRequested(database.get(DatabaseModel.ID));
            } else {
                new DatabaseService().finishOldEngine(name, UnfinishedDestroys.Policy.REQUESTED);
            }
        } catch (IOException e) {
            if (e.getCause() instanceof Violations named) {
                throw named;
            }
            String detail = WithheldFailure.operatorDetail(e);
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_old_engine_failed")
                .withArg("name", TenantDatabases.shownName(database))
                .withArg("reason", detail != null ? detail : String.valueOf(e.getMessage())));
        }
    }

    /**
     * The recorded escape hatch once a normal destroy failed: the record goes, the host may keep orphans.
     *
     * @throws Violations {@code database_in_use}
     */
    public static void forceDestroy(@NonNull Row database) {
        String name = database.get(DatabaseModel.NAME);
        // The same in-use refusal the delete makes, asked BEFORE the engine instance is abandoned: the funnel would
        // refuse the row delete anyway, but by then the abandon has already run.
        refuseWhileAttached(database);
        new DatabaseService().forceDestroyRecord(name);
    }

    /**
     * Persist the engine as {@code provisioning}, reserve its instance row INLINE (so a host without room refuses on
     * the form) and bring the container up after commit.
     *
     * AIDEV-NOTE: there is deliberately no refusal of a second engine of the same kind on one host, of the same image
     * too: several of one kind and version may run side by side (Jelle, 2026-12-07), and one may belong to a project.
     * A database naming none goes on the oldest general one of its image line (DatabaseEngines.findOrCreateShared).
     *
     * @return the new engine's id
     * @throws Violations a refused name or engine, or the host budget's refusal
     */
    public static @NonNull Object createEngine(@NonNull Map<String, Object> values) {
        String name = trimmed(values.get(DatabaseEngineModel.NAME.getName()));
        DatabaseModel.requireValidName(DatabaseEngineModel.NAME.getName(), name);
        String engineToken = trimmed(values.get(DatabaseEngineModel.ENGINE.getName())).toLowerCase(Locale.ROOT);
        ManagedDatabase.Engine engine = engineOf(DatabaseEngineModel.ENGINE.getName(), engineToken);
        if (!engine.supportsLogicalDatabases()) {
            // The placement's refusal, on its key: an engine with no per-database namespace can only ever serve one
            // database, which is a DEDICATED record and not this tier.
            throw Violations.ofField(DatabaseEngineModel.ENGINE.getName(), engineToken,
                HohenheimMicrocopy.VIOLATIONS.of("database_placement_unsupported").withArg("engine", engineToken));
        }
        String rootUser = trimmed(values.get(DatabaseEngineModel.ROOT_USER.getName()));
        if (rootUser.isEmpty()) {
            rootUser = "root";
        }
        String rootPassword = trimmed(values.get(DatabaseEngineModel.ROOT_PASSWORD.getName()));
        if (rootPassword.isEmpty()) {
            rootPassword = Secrets.generatePassword();
        }
        String image = trimmed(values.get(DatabaseEngineModel.IMAGE.getName()));
        engine.requireDataPathKnown(engine.createdImage(image));
        Map<IntegerField, Integer> numbers = numbersAmong(values);
        EngineConnections.requireTaken(engine, engine.createdImage(image),
            numbers.get(DatabaseContainerKind.CONNECTION_LIMIT));
        EngineConnections.requireCacheTaken(engine, numbers.get(DatabaseContainerKind.CACHE_MB));
        // A new server stores its engine's created memory limit when none is given (Engine#createdLimits).
        ResourceLimits limits = engine.createdLimits(ResourceLimits.of(
            values.get(DatabaseEngineModel.MEMORY_LIMIT_MB.getName()) instanceof Integer mb ? mb : null,
            values.get(DatabaseEngineModel.CPU_LIMIT.getName()) instanceof Double cpus ? cpus : null), false);

        Model model = Models.get(DatabaseEngineModel.class);
        Row row = model.createEmptyRow();
        row.set(DatabaseEngineModel.NAME, name);
        row.set(DatabaseEngineModel.ENGINE, engine.token());
        row.set(DatabaseEngineModel.IMAGE, engine.createdImage(image));
        row.set(DatabaseEngineModel.HOST_ID,
            values.get(DatabaseEngineModel.HOST_ID.getName()) instanceof Integer serverId
                ? serverId : HostModel.localHostId());
        row.set(DatabaseEngineModel.ROOT_USER, rootUser);
        row.set(DatabaseEngineModel.ROOT_PASSWORD, rootPassword);
        row.set(DatabaseEngineModel.MEMORY_LIMIT_MB, limits.memoryMb());
        row.set(DatabaseEngineModel.CPU_LIMIT, limits.cpus());
        row.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_PROVISIONING);
        // Every project may be allowed it unless the save says it belongs to one (ProjectAllowances.reserve).
        row.set(DatabaseEngineModel.FOR_EVERYONE,
            !Boolean.FALSE.equals(values.getOrDefault(DatabaseEngineModel.FOR_EVERYONE.getName(), Boolean.TRUE)));
        model.save(row);

        // Books the engine against the host budget through the instance write hook, and refuses here (never on a pool
        // thread minutes later) when it does not fit.
        DatabaseEngines.reserveRow(row, limits);
        numbers.forEach((number, set) -> {
            if (set != null) {
                DatabaseInstances.storeNumber(EngineHost.ofEngine(row), number, set);
            }
        });

        Integer engineId = row.get(DatabaseEngineModel.ID);
        if (engineId != null) {
            model.getResolvedDatasource().afterCommit(() -> DatabaseEngines.provisionInBackground(engineId));
        }
        return engineId;
    }

    /**
     * An engine's change: the two ceilings, off the merged record, through the lane shared with the databases (refused
     * in words, naming the move, before anything is written while its engine keeps its data on a named volume), and
     * its own numbers (the connections it takes, the memory it keeps its data in) where the write names them.
     *
     * AIDEV-NOTE: a new ceiling makes the container anew, a new number alone touches nothing that runs
     * (ProvisionedRecords.resize returns early on unchanged ceilings). Sent together, the number is stored between the
     * reservation and that recreate, so the recreate starts with it.
     *
     * @param values the entries this write carries
     * @param merged the stored record's values with the submission over them
     */
    public static void changeEngine(@NonNull Row existing, @NonNull Map<String, Object> values,
                                    OperationInput.@NonNull Values merged) {
        EngineHost host = EngineHost.ofEngine(existing);
        Map<IntegerField, Integer> numbers = numbersAmong(values);
        EngineConnections.requireTaken(host.engine(), host.resolvedImage(),
            numbers.get(DatabaseContainerKind.CONNECTION_LIMIT));
        EngineConnections.requireCacheTaken(host.engine(), numbers.get(DatabaseContainerKind.CACHE_MB));
        // A form sends an entry empty for an engine that takes none: nothing to store there.
        numbers.entrySet().removeIf(each -> Objects.equals(each.getValue(), EngineConnections.setOn(host, each.getKey())));
        Runnable store = () -> numbers.forEach((number, set) -> DatabaseInstances.storeNumber(host, number, set));
        ProvisionedRecords.resize(Models.get(DatabaseEngineModel.class), existing, merged, ENGINE_CEILINGS,
            (row, limits) -> {
                ContainerVolumeMoves.requireOwnedMoved(DatabaseEngineModel.MODEL_ID, row.get(DatabaseEngineModel.ID));
                DatabaseEngines.reserveRow(row, limits);
                store.run();
            }, DatabaseEngines::redeployInBackground);
        store.run();
    }

    /** @return the server's own numbers these values name, null for one sent empty */
    private static @NonNull Map<IntegerField, Integer> numbersAmong(@NonNull Map<String, Object> values) {
        Map<IntegerField, Integer> numbers = new LinkedHashMap<>();
        for (IntegerField number : DatabaseContainerKind.OWN_NUMBERS) {
            if (values.containsKey(number.getName())) {
                numbers.put(number, RawValues.parsedInt(values.get(number.getName())));
            }
        }
        return numbers;
    }

    /**
     * Verified teardown: the container and its data volume go, and the row with them.
     *
     * @throws Violations {@code database_engine_destroy_failed} when the teardown is unconfirmed; the record is kept
     *                    (status destroy_failed) and the force delete is the recorded way out
     */
    public static void destroyEngine(@NonNull Row engine) {
        Integer engineId = engine.get(DatabaseEngineModel.ID);
        if (engineId == null) {
            return;
        }
        try {
            DatabaseEngines.destroy(engineId, true, UnfinishedDestroys.Policy.REQUESTED);
        } catch (IOException e) {
            throw engineDestroyFailed(engine, e);
        }
    }

    /**
     * The engine's recorded escape hatch once a normal destroy failed.
     *
     * @throws Violations {@code database_engine_destroy_failed} when even the forced teardown throws
     */
    public static void forceDestroyEngine(@NonNull Row engine) {
        Integer engineId = engine.get(DatabaseEngineModel.ID);
        try {
            if (engineId != null) {
                DatabaseEngines.forceDestroy(engineId);
            }
        } catch (IOException e) {
            throw engineDestroyFailed(engine, e);
        }
    }

    /** @throws Violations {@code database_in_use} naming the workloads */
    private static void refuseWhileAttached(@NonNull Row database) {
        String workloads = DeleteImpact.workloadsHolding(database.get(DatabaseModel.ID));
        if (!workloads.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_in_use")
                .withArg("name", TenantDatabases.shownName(database))
                .withArg("workloads", workloads));
        }
    }

    /** @throws Violations {@code unknown_engine} on the field for a token no engine declares */
    private static ManagedDatabase.@NonNull Engine engineOf(@NonNull String field, @NonNull String token) {
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(token);
        if (engine == null) {
            throw Violations.ofField(field, token,
                HohenheimMicrocopy.VIOLATIONS.of("unknown_engine").withArg("engine", token));
        }
        return engine;
    }

    private static @NonNull Violations engineDestroyFailed(@NonNull Row engine, @NonNull IOException failure) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_engine_destroy_failed")
            .withArg("name", String.valueOf((Object) engine.get(DatabaseEngineModel.NAME)))
            .withArg("reason", String.valueOf(failure.getMessage())));
    }
}
