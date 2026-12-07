package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Where an engine of an image keeps its data and which image line it is of: PostgreSQL's data path follows the major
 * its tag names (measured: 17 at /var/lib/postgresql/data, 18 and on below /var/lib/postgresql), an image whose major
 * cannot be told keeps the old path for an existing row, which still deploys there, and is refused for a new one, and
 * its line is its repository, major and Alpine flavour; the other engines keep one path whatever their image, and their
 * line is the image itself. What a row was made with stays what its deploys make: the extensions it stores.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DatabaseImageDataPathTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @ParameterizedTest(name = "{0} {1} -> {2}, line {4}")
    @CsvSource({
        "postgres, postgres:17-alpine, /var/lib/postgresql/data, true, postgres:17-alpine",
        "postgres, docker.io/library/postgres:17.6-alpine3.22, /var/lib/postgresql/data, true, postgres:17-alpine",
        "postgres, postgres:16, /var/lib/postgresql/data, true, postgres:16",
        "postgres, postgis/postgis:16-3.4, /var/lib/postgresql/data, true, postgis/postgis:16",
        "postgres, pgvector/pgvector:pg17, /var/lib/postgresql/data, true, pgvector/pgvector:17",
        "postgres, postgres:18.1-bookworm, /var/lib/postgresql, true, postgres:18",
        "postgres, postgres:19-alpine, /var/lib/postgresql, true, postgres:19-alpine",
        "postgres, pgvector/pgvector:pg19, /var/lib/postgresql, true, pgvector/pgvector:19",
        "postgres, pgvector/pgvector:0.8.7-pg19, /var/lib/postgresql, true, pgvector/pgvector:19",
        "postgres, pgvector/pgvector:0.8.7-pg19-trixie, /var/lib/postgresql, true, pgvector/pgvector:19",
        "postgres, registry.example:5000/postgres:19@sha256:abc, /var/lib/postgresql, true, registry.example:5000/postgres:19",
        "postgres, postgres, /var/lib/postgresql/data, false, postgres",
        "postgres, postgres:latest, /var/lib/postgresql/data, false, postgres:latest",
        "postgres, registry.example:5000/postgres, /var/lib/postgresql/data, false, registry.example:5000/postgres",
        "mysql, mysql:9.1, /var/lib/mysql, true, mysql:9.1",
        "mongo, mongo:latest, /data/db, true, mongo:latest",
        "redis, redis, /data, true, redis",
    })
    void anImageKeepsItsDataWhereItsVersionDoes(String token, String image, String path, boolean creatable,
                                                String line) {
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(token);
        assertThat(engine.dataPath(image)).as("where an existing row's data mounts").isEqualTo(path);
        assertThat(engine.lineOf(image)).as("its image line").isEqualTo(line);
        Throwable refused = catchThrowable(() -> engine.requireDataPathKnown(image));
        if (creatable) {
            assertThat(refused).as("a create with it goes on").isNull();
        } else {
            assertThat(refused).as("a create with it is refused by name").isInstanceOfSatisfying(Violations.class,
                violations -> assertThat(violations.all().getFirst().message().key())
                    .isEqualTo("database_image_major_unknown"));
        }
    }

    /**
     * An ephemeral PostgreSQL database stored, before images decided the data path, with an image whose major cannot
     * be told deploys through the engine's own deploy on the path it always ran on, while a new one with that image is
     * refused by name. On the fake daemon: the decision is the container the deploy asks for.
     */
    @Test
    void anExistingRowOfAnUnreadableImageDeploysOnItsOldPath() throws Exception {
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        daemon.installDatabaseKind();
        DatabaseService service = new DatabaseService();
        String name = "unreadable-major";
        try {
            Db.run(APP.database(), () -> {
                HostFixtures.admitLocal();
                HostFixtures.makeLocalPlaceable(16L * 1024);
            });

            // 1. A new database of postgres:latest is refused by name, and nothing is stored.
            Throwable refused = catchThrowable(() -> service.insertRecord(name, ManagedDatabase.Engine.POSTGRES,
                "postgres:latest", "app", "secret123", "appdb", true, HostService.LOCAL_HOST_NAME,
                ResourceLimits.none(), DatabaseModel.STATUS_PROVISIONING, DatabaseModel.PLACEMENT_DEDICATED, null));
            assertThat(List.of(refused instanceof Violations violations
                    ? violations.all().getFirst().message().key() : String.valueOf(refused),
                    Models.get(DatabaseModel.class).findByName(name) == null))
                .as("step 1: refused by name, no row").containsExactly("database_image_major_unknown", true);

            // 2. The same image on a row stored as rows were before this check: it deploys, its tmpfs on the path
            //    PostgreSQL ran on before the path followed the image.
            service.insertRecord(name, ManagedDatabase.Engine.POSTGRES, null, "app", "secret123", "appdb", true,
                HostService.LOCAL_HOST_NAME, ResourceLimits.none(), DatabaseModel.STATUS_PROVISIONING,
                DatabaseModel.PLACEMENT_DEDICATED, null);
            Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.eq(name))
                .assign(DatabaseModel.IMAGE, "postgres:latest").bypassBehaviours().updateAll();
            Row row = Models.get(DatabaseModel.class).findByName(name);
            DatabaseInstances.deploy(row, ResourceLimits.none());
            String handle = DatabaseInstances.handleOf(row.get(DatabaseModel.ID));
            assertThat(List.of(String.valueOf(daemon.imageOf(handle)), List.copyOf(daemon.tmpfsOf(handle).keySet())))
                .as("step 2: THE ASSERTION, its own image on the old data path")
                .containsExactly("postgres:latest", List.of("/var/lib/postgresql/data"));
        } finally {
            Row left = Models.get(DatabaseModel.class).findByName(name);
            if (left != null) {
                DatabaseInstances.destroyFor(EngineHost.dedicated(left), true);
                HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq(name));
            }
            FakeDockerDaemon.restore();
            daemon.close();
        }
    }

    /**
     * A dedicated PostgreSQL database's deploys make the extensions its record was made with, never one more: a new
     * record stores today's list, a record stored before the list was stored keeps vector alone, and a stored name
     * Hohenheim does not provide is never made. On the fake daemon: the decision is the command the deploy runs.
     */
    @Test
    void aDatabaseIsGivenOnlyTheExtensionsItWasMadeWith() throws Exception {
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        daemon.installDatabaseKind();
        DatabaseService service = new DatabaseService();
        ManagedDatabase.Engine postgres = ManagedDatabase.Engine.POSTGRES;
        String name = "made-extensions";
        try {
            Db.run(APP.database(), () -> {
                HostFixtures.admitLocal();
                HostFixtures.makeLocalPlaceable(16L * 1024);
            });

            // 1. A new database stores vector and pg_trgm, and its deploy makes both as its engine's root.
            service.insertRecord(name, postgres, null, "app", "secret123", "appdb", true,
                HostService.LOCAL_HOST_NAME, ResourceLimits.none(), DatabaseModel.STATUS_PROVISIONING,
                DatabaseModel.PLACEMENT_DEDICATED, null);
            Row row = Models.get(DatabaseModel.class).findByName(name);
            DatabaseInstances.deploy(row, ResourceLimits.none());
            String handle = DatabaseInstances.handleOf(row.get(DatabaseModel.ID));
            assertThat(List.of(String.valueOf((Object) row.get(DatabaseModel.EXTENSIONS)), lastMake(daemon, handle)))
                .as("step 1: THE ASSERTION, both stored and both made")
                .containsExactly("vector pg_trgm", postgres.extensionsCommand("app", "appdb", List.of("vector",
                    "pg_trgm")));

            // 2. The same database as one stored before the list was: its next deploy makes vector alone, so a
            //    database that exists is never given pg_trgm.
            for (List<Object> each : List.<List<Object>>of(Arrays.asList(null, List.of("vector")),
                    List.of("pg_trgm hstore", List.of("pg_trgm")))) {
                Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.eq(name))
                    .assign(DatabaseModel.EXTENSIONS, each.get(0)).bypassBehaviours().updateAll();
                DatabaseInstances.deploy(Models.get(DatabaseModel.class).findByName(name), ResourceLimits.none());
                @SuppressWarnings("unchecked")
                List<String> made = (List<String>) each.get(1);
                assertThat(lastMake(daemon, handle))
                    .as("step 2: THE ASSERTION, stored %s makes %s", each.get(0), made)
                    .isEqualTo(postgres.extensionsCommand("app", "appdb", made));
            }
        } finally {
            Row left = Models.get(DatabaseModel.class).findByName(name);
            if (left != null) {
                DatabaseInstances.destroyFor(EngineHost.dedicated(left), true);
                HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq(name));
            }
            FakeDockerDaemon.restore();
            daemon.close();
        }
    }

    /** @return the last extensions command run inside the container, null when none ran */
    private static List<String> lastMake(FakeDockerDaemon daemon, String handle) {
        List<String> last = null;
        for (FakeDockerDaemon.Exec exec : daemon.execsOn(handle)) {
            if (exec.command().contains("hohenheim-extensions")) {
                last = exec.command();
            }
        }
        return last;
    }
}
