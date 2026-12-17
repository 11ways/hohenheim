package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolves a managed database's ENGINE CONTAINER handle the way production does: from
 * the owned instance, never from the record name.
 *
 * AIDEV-NOTE: this exists so no test can go back to spelling the handle itself. Before
 * stack services became owned instances every test built {@code ControllerScope.handle(KIND_DB, name)} by
 * hand, which is precisely the name-keyed coupling the lowering removed -- a test that
 * kept guessing the name would pass against a container the product no longer manages.
 */
public final class EngineHandles {

    private EngineHandles() {
    }

    /**
     * @return the engine container handle of the database with this name
     * @throws AssertionError when the record or its owned instance does not exist -- a
     *         missing engine must fail loudly, never resolve to a plausible-looking name
     */
    public static String of(String databaseName) {
        Row row = Models.get(DatabaseModel.class).findByName(databaseName);
        if (row == null) {
            throw new AssertionError("no managed database record named '" + databaseName + "'");
        }
        String handle = DatabaseInstances.handleOf(row.get(DatabaseModel.ID));
        if (handle == null) {
            throw new AssertionError("database '" + databaseName
                + "' owns no engine instance; it was never provisioned through the contract");
        }
        return handle;
    }

    /**
     * Plant the OWNED engine instance of a database record without touching any daemon:
     * the fixture for tests that need the ownership relation but no running container.
     *
     * Written through the system scope on purpose -- the generated-only guard refuses a
     * hand-authored {@code database_container} row, and a fixture that could bypass it
     * would be testing a write path production does not have.
     *
     * @param status one of the {@link InstanceModel} status words
     * @return the engine container handle the instance runs under
     */
    public static String plant(int databaseId, String name, String engineToken, String status) {
        return plant(databaseId, name, engineToken, status, HostModel.localHostId());
    }

    /** {@link #plant} on this server: the engine of a database that lives, or is landing, on another host. */
    public static String plant(int databaseId, String name, String engineToken, String status, int hostId) {
        try {
            return OwnedInstances.inScope(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID,
                databaseId, () -> {
                    Row row = Models.get(InstanceModel.class).createEmptyRow();
                    row.set(InstanceModel.NAME, "db-" + name);
                    row.set(InstanceModel.KIND, DatabaseContainerKind.ID.toString());
                    row.set(InstanceModel.HOST_ID, hostId);
                    row.set(InstanceModel.STATUS, status);
                    row.set(InstanceModel.SETTINGS, Map.of("engine", engineToken,
                        "ephemeral", true));
                    Models.get(InstanceModel.class).save(row);
                    return ControllerScope.handle(ControllerScope.KIND_INSTANCE,
                        row.get(InstanceModel.ID));
                });
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Removes an engine instance {@link #plant} planted, through the same owner scope the guard demands. */
    public static void unplant(int databaseId, int instanceId) {
        try {
            OwnedInstances.inScope(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, databaseId,
                () -> Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId)).delete());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * The {@link #plant} sibling for a SHARED engine: the owned instance of a
     * {@link DatabaseEngineModel} row, planted with no daemon, its data in its declared folder as a new engine keeps
     * it.
     *
     * The attribution is the ENGINE's ({@link DatabaseEngines#SOURCE} +
     * {@code DatabaseEngineModel.MODEL_ID}), which is what makes every shared record
     * bound to this engine resolve its serving container through it.
     *
     * @param status one of the {@link InstanceModel} status words
     * @return the engine container handle the instance runs under
     */
    public static String plantEngine(int engineId, String name, String engineToken,
                                     String status) {
        return plantEngine(engineId, name, engineToken, status, HostModel.localHostId());
    }

    /** {@link #plantEngine} on this server: a shared database server of another host. */
    public static String plantEngine(int engineId, String name, String engineToken, String status, int hostId) {
        try {
            return OwnedInstances.inScope(DatabaseEngines.SOURCE, DatabaseEngineModel.MODEL_ID,
                engineId, () -> {
                    Map<String, Object> settings = new LinkedHashMap<>();
                    settings.put("engine", engineToken);
                    settings.put("shared", true);
                    settings.put("ephemeral", false);
                    Row row = Models.get(InstanceModel.class).createEmptyRow();
                    row.set(InstanceModel.NAME, "dbengine-" + name);
                    row.set(InstanceModel.KIND, DatabaseContainerKind.ID.toString());
                    row.set(InstanceModel.HOST_ID, hostId);
                    row.set(InstanceModel.STATUS, status);
                    row.set(InstanceModel.SETTINGS, settings);
                    Models.get(InstanceModel.class).save(row);
                    int id = row.get(InstanceModel.ID);
                    ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(engineToken);
                    InstanceVolumes.declare(id, DatabaseContainerKind.DATA_FOLDER,
                        engine.dataPath(engine.imageOf(null)), null, false);
                    return ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
                });
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Removes an engine instance {@link #plantEngine} planted, its declared data folder first, through the engine's
     * owner scope the guard demands.
     */
    public static void unplantEngine(int engineId, Row planted) {
        OwnedInstances.inScopeUnchecked(DatabaseEngines.SOURCE, DatabaseEngineModel.MODEL_ID, engineId, () -> {
            int instanceId = planted.get(InstanceModel.ID);
            Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(instanceId)).delete();
            HardDeletes.byId(Models.get(InstanceModel.class), instanceId);
        });
    }

    /** The engine container handle serving a shared engine row, or an AssertionError. */
    public static String ofEngine(Row engineRow) {
        String handle = DatabaseInstances.handleOf(EngineHost.ofEngine(engineRow));
        if (handle == null) {
            throw new AssertionError("shared engine '"
                + engineRow.get(DatabaseEngineModel.NAME) + "' owns no engine instance");
        }
        return handle;
    }

    /**
     * @return the trimmed tuples-only output of one statement run in a PostgreSQL database's engine as its own user
     *         ({@code appuser} on {@code appdb}, as the live journeys make it)
     * @throws AssertionError naming psql's words when the statement failed
     */
    public static String psql(DockerClient docker, String database, String password, String sql) throws IOException {
        DockerClient.ExecResult result = docker.exec(of(database),
            List.of("psql", "-U", "appuser", "-d", "appdb", "-v", "ON_ERROR_STOP=1", "-tAc", sql),
            List.of("PGPASSWORD=" + password));
        if (result.exitCode() != 0) {
            throw new AssertionError("psql failed: " + result.stderr());
        }
        return result.stdout().trim();
    }
}
