package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.SERVER;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.fact;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.in;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hohenheim stopped in the middle of a database's dump to a Borg repository, on real kernel code (design BG0 module 5,
 * live), on the live Borg classes' machine, its app unused: the sending thread interrupted as a stopping server interrupts
 * it once Borg reads the dump; no part of it becomes an archive, its row is no restore's candidate, and the next dump
 * to the repository settles it in words and is made whole itself. Its own class beside BorgDumpLiveTest: the machine
 * and both fit no single run.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgDumpStoppedLiveTest extends HohenheimHttpTestBase {

    private static final String PASSWORD = "bg5-stop-secret-8812";
    /** About 100 MB of dump: Borg reads it for some seconds, long enough to be stopped half way. */
    private static final int ROWS = 2_000_000;

    @Test
    void aDumpStoppedHalfWayLeavesNoArchiveAndTheNextDumpSettlesIt() {
        BorgLiveMachine.inDatabase(APP.database(), () -> {
            BorgLiveMachine.World made = BorgLiveMachine.world(endpoint(), APP.database(), false);
            long began = System.nanoTime();
            DockerClient docker = new HostService().clientFor(SERVER);
            DatabaseService service = new DatabaseService();
            String name = "bg5stop" + made.path().substring(made.path().lastIndexOf('-') + 1).toLowerCase();
            int storageId = BorgDumpLiveTest.prepared(made);
            AtomicReference<Racers.Running<Row>> dumping = new AtomicReference<>();
            try {
                Row database = BorgDumpJourneyTest.database(service, docker, name, PASSWORD, storageId, ROWS,
                    false);
                int databaseId = database.get(DatabaseModel.ID);

                // 1. Hohenheim stops while Borg reads the dump: the sending thread interrupted, as a stopping server
                //    interrupts it, once the dump's helper began. Neither made: no archive holds any part of it,
                //    checkpoints included, its row is no restore's candidate, and the helper's Borg ends by itself.
                AtomicReference<String> helper = new AtomicReference<>();
                dumping.set(BorgLiveMachine.background(APP.database(), "the dump Hohenheim stops",
                    () -> DatabaseBackups.backUp(service, name)));
                Poll.until("step 1: Borg reads the dump", Duration.ofMinutes(4), () -> {
                    Row sending = Models.get(DatabaseDumpModel.class).find().noCache()
                        .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId))
                        .where(DatabaseDumpModel.STATUS.eq(BackupStatus.UPLOADING.key())).first();
                    if (sending == null || sending.get(DatabaseDumpModel.REMOTE_KEY) == null) {
                        return false;
                    }
                    helper.set(BorgHelper.dumpHandle(HostModel.localHostId(), sending.get(DatabaseDumpModel.ID)));
                    return "yes".equals(in("docker exec " + helper.get() + " test -e /run/hohenheim-borg/out/started"
                        + " 2>/dev/null && echo yes || echo no", 30));
                });
                long stoppedAt = System.nanoTime();
                dumping.get().thread().interrupt();
                Racers.Outcome<Row> let = dumping.get().await(Duration.ofMinutes(3));
                Row stopped = Objects.requireNonNull(Models.get(DatabaseDumpModel.class).find().noCache()
                    .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).first(), "step 1: its row");
                int stoppedId = stopped.get(DatabaseDumpModel.ID);
                String archive = stopped.get(DatabaseDumpModel.REMOTE_KEY);
                fact("stopped after " + millisSince(stoppedAt) + " ms: " + let.failure() + "; row "
                    + stopped.get(DatabaseDumpModel.STATUS) + "; helper " + helper.get() + " there "
                    + BorgHelper.exists(SERVER, helper.get()));
                Poll.until("step 1: the helper's Borg ended", Duration.ofMinutes(2),
                    () -> !Boolean.TRUE.equals(BorgHelper.running(SERVER, helper.get())));
                String listed = BorgLiveMachine.plain(made, "/usr/local/bin/borg list --short --consider-checkpoints"
                    + " \"${2%::*}\"", archive);
                fact("the repository after the stop: " + listed.replace('\n', ' '));
                assertThat(listed).as("step 1: THE ASSERTION, no part of it").doesNotContain(archive);
                assertThat((String) stopped.get(DatabaseDumpModel.STATUS)).as("step 1: never made")
                    .isIn("failed", "uploading");
                assertThat(DatabaseDumpModel.isRestorable(Objects.requireNonNull(Models.get(DatabaseDumpModel.class)
                    .findById(stoppedId)))).as("step 1: never a restore's candidate").isFalse();

                // 2. The next dump settles what the stop left (a row still sending: not in the repository, FAILED in
                //    words; one the stopping thread failed itself stays so), no helper of it left; then it is made
                //    whole itself.
                long next = System.nanoTime();
                Row whole = DatabaseBackups.backUp(service, name);
                Row settled = Objects.requireNonNull(Models.get(DatabaseDumpModel.class).findById(stoppedId));
                fact("next dump in " + millisSince(next) + " ms; the stopped one " + settled.get(
                    DatabaseDumpModel.STATUS) + ": " + settled.get(DatabaseDumpModel.ERROR));
                assertThat((String) settled.get(DatabaseDumpModel.STATUS)).as("step 2: THE ASSERTION, failed")
                    .isEqualTo("failed");
                assertThat(in("docker ps -aq --filter name=" + helper.get(), 30)).as("step 2: no helper left")
                    .isEmpty();
                assertThat((String) whole.get(DatabaseDumpModel.STATUS)).as("step 2: the next one").isEqualTo(
                    "complete");
                assertThat(BorgLiveMachine.plain(made, "/usr/local/bin/borg list --short \"${2%::*}\"",
                    whole.get(DatabaseDumpModel.REMOTE_KEY))).as("step 2: in the repository")
                    .contains((String) whole.get(DatabaseDumpModel.REMOTE_KEY));
                System.out.println("BG5 COST aDumpStoppedHalfWayLeavesNoArchiveAndTheNextDumpSettlesIt: "
                    + millisSince(began) + " ms");
            } finally {
                Racers.Running<Row> left = dumping.get();
                if (left != null && left.thread().isAlive()) {
                    left.thread().interrupt();
                    left.await(Duration.ofMinutes(3));
                }
                BorgDumpLiveTest.destroy(service, storageId, name);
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
