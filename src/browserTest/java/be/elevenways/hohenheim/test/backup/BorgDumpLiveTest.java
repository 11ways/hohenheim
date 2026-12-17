package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.server.backup.borg.BorgDumps;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.Objects;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.SERVER;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.fact;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A database's dump to a Borg repository on real kernel code (design BG0 module 5, live), on the live Borg classes'
 * machine (BorgLiveMachine), its app unused: a PostgreSQL database on the machine's Docker, one dump, one row changed that
 * PostgreSQL moves to the table's end and a second dump, what each added and in how many chunks, then the older one
 * restored into a new database and compared. Its own class beside BorgDumpStoppedLiveTest: the machine and both fit
 * no single run.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgDumpLiveTest extends HohenheimHttpTestBase {

    static final String PG_IMAGE = "postgres:17-alpine";
    private static final String PASSWORD = "bg5-live-secret-4410";

    /**
     * Readies the live classes' machine for a dump class: the database's image pulled on it.
     *
     * @return the id of the storage the machine attached
     */
    static int prepared(BorgLiveMachine.@NonNull World made) {
        BorgLiveMachine.in("docker pull -q " + PG_IMAGE + " >/dev/null", 600);
        String tag = made.path().substring(made.path().lastIndexOf("live-") + "live-".length());
        return Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
            .where(BackupTargetModel.NAME.eq("bg2c live " + tag)).first(), "the machine's storage")
            .get(BackupTargetModel.ID);
    }

    /** Removes the databases and dump rows a class made, whatever of them is there. */
    static void destroy(@NonNull DatabaseService service, int storageId, @NonNull String... names) {
        for (String each : names) {
            try {
                service.destroy(each, true);
            } catch (IOException | RuntimeException ignored) {
                // gone already, or never made
            }
        }
        Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.TARGET_ID.eq(storageId)).delete();
    }

    @Test
    void aMovedRowAddsAFewSmallChunksAndTheOlderDumpRestores() {
        BorgLiveMachine.inDatabase(APP.database(), () -> {
            BorgLiveMachine.World made = BorgLiveMachine.world(endpoint(), APP.database(), false);
            long began = System.nanoTime();
            DockerClient docker = new HostService().clientFor(SERVER);
            DatabaseService service = new DatabaseService();
            String name = "bg5live" + made.path().substring(made.path().lastIndexOf('-') + 1).toLowerCase();
            String copy = name + "-older";
            int storageId = prepared(made);
            try {
                // 1. A PostgreSQL database on the machine, its dumps going to the repository: one dump, COMPLETE,
                //    in Borg as one file of the dump's size, cut by a dump's own chunker.
                BorgDumpJourneyTest.database(service, docker, name, PASSWORD, storageId, BorgDumpJourneyTest.ROWS,
                    false);
                String before = EngineHandles.psql(docker, name, PASSWORD, "SELECT note FROM things WHERE x = 7");
                long started = System.nanoTime();
                Row first = DatabaseBackups.backUp(service, name);
                long firstMs = millisSince(started);
                assertThat((String) first.get(DatabaseDumpModel.STATUS)).as("step 1").isEqualTo("complete");
                String firstArchive = first.get(DatabaseDumpModel.REMOTE_KEY);
                assertThat(BorgLiveMachine.plain(made, "/usr/local/bin/borg info --json \"$2\" | grep -A6"
                    + " chunker_params | tr -d ' \\n'", firstArchive)).as("step 1: a dump's own chunker")
                    .contains("\"buzhash\"," + BorgDumps.DUMP_CHUNKER.substring("buzhash,".length()));

                // 2. One row changed, moved by PostgreSQL to the table's end; the second dump adds a few small
                //    chunks where the default chunker added megabytes.
                EngineHandles.psql(docker, name, PASSWORD, "UPDATE things SET note = 'changed' WHERE x = 7");
                started = System.nanoTime();
                Row second = DatabaseBackups.backUp(service, name);
                long secondMs = millisSince(started);
                assertThat((String) second.get(DatabaseDumpModel.STATUS)).as("step 2").isEqualTo("complete");
                long firstAdded = BorgDumpJourneyTest.added(first);
                long secondAdded = BorgDumpJourneyTest.added(second);
                String chunks = BorgLiveMachine.plain(made, "/usr/local/bin/borg list --format '{num_chunks}{NL}'"
                    + " \"$2\"", firstArchive);
                fact("dump " + first.get(DatabaseDumpModel.SIZE_BYTES) + " bytes plain in " + chunks + " chunks;"
                    + " first " + firstMs + " ms adding " + firstAdded + ", second " + secondMs + " ms adding "
                    + secondAdded);
                assertThat(secondAdded).as("step 2: THE ASSERTION, a moved row adds a few small chunks")
                    .isLessThan(256 * 1024L).isLessThan(firstAdded / 20);

                // 3. The older dump restored into a new database: read back out of the repository, size and
                //    checksum compared, and it holds the row as it was.
                started = System.nanoTime();
                DatabaseRestores.restoreToNew(service, first.get(DatabaseDumpModel.ID), copy);
                fact("restore into a new database " + millisSince(started) + " ms");
                String copyPassword = Objects.requireNonNull(Models.get(DatabaseModel.class).findByName(copy))
                    .get(DatabaseModel.DB_PASSWORD);
                assertThat(EngineHandles.psql(docker, copy, copyPassword, "SELECT note FROM things WHERE x = 7"))
                    .as("step 3: THE ASSERTION, the older row").isEqualTo(before);
                assertThat(EngineHandles.psql(docker, copy, copyPassword, "SELECT count(*) FROM things"))
                    .as("step 3: every row").isEqualTo(String.valueOf(BorgDumpJourneyTest.ROWS));
                System.out.println("BG5 COST aMovedRowAddsAFewSmallChunksAndTheOlderDumpRestores: "
                    + millisSince(began) + " ms");
            } finally {
                destroy(service, storageId, copy, name);
            }
        });
    }

    @AfterAll
    static void tearDown() {
        BorgLiveMachine.release(APP.database());
    }

    /** @return this test server's MCP endpoint */
    private @NonNull URI endpoint() {
        return URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
    }
}
