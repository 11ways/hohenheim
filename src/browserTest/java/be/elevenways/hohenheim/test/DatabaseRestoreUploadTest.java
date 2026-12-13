package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.hohenheim.test.instance.TestWorkloads;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.operation.OperationRun;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.BufferedWriter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test for the restore of an outside dump: the admin UI's multipart POST to /databases/:name/restore and an
 * assistant's database_dump_restore naming a file of an app's volumes run ONE operation, in the background, a fresh
 * dump of the database stored on the backup target first, then the dump loaded into the live container; while a dump
 * or a restore holds the database the call is refused at once, in words, and nothing runs.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class DatabaseRestoreUploadTest extends HohenheimTestBase {

    private static final Path SOCKET = Path.of(DockerClient.DEFAULT_SOCKET);
    private static final String POSTGRES_IMAGE = "postgres:17-alpine";
    private static final String BOUNDARY = "HohenheimRestoreTestBoundary";

    private void assertDownloadBusy(String name) throws Exception {
        long asked = Now.millis();
        HttpResponse<String> reply = adminGet("/databases/" + name + "/backup");
        assertThat(Now.millis() - asked).as("download never queues behind the claim").isLessThan(10_000L);
        assertThat(reply.statusCode()).isEqualTo(409);
        assertThat(reply.body()).isEqualTo(
            "The database is busy. Try downloading the backup again when the current operation finishes.");
    }

    @Test
    void restoreWithoutFileRedirectsWithError() throws Exception {
        HttpResponse<String> response = adminPostForm("/databases/whatever/restore", "unused=1");
        assertThat(response.statusCode()).isEqualTo(302);
        // Unknown database: the redirect falls back to the admin list with an error.
        assertThat(response.headers().firstValue("Location").orElse(""))
            .startsWith("/admin/databases");
    }

    @Test
    void anUploadWhileTheDatabaseIsHeldIsRefusedAtOnceInWords() throws Exception {
        String name = "heldrestore";
        Row row = DumpTargetFixture.databaseRow(name, DatabaseModel.ENGINE_POSTGRES);
        int recordId = row.get(DatabaseModel.ID);
        DumpTargetFixture.Scripted dumps = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        String dump = "CREATE TABLE things (x integer);\n";
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Integer instanceId = null;
        try (DumpTargetFixture target = DumpTargetFixture.install("held-restore-target");
             Racers racers = Racers.named("a running dump, then an upload")) {
            // 1. A dump of the database runs (parked inside its content lock): the upload is refused at once, by
            //    name, and stores nothing; it never queues behind the dump on this request thread.
            dumps.parkDumps(reached, release);
            Racers.Running<Object> running = racers.start("the dump", () -> DatabaseBackups.backUp(dumps, name,
                InstanceOperationLock.Contention.QUEUE));
            assertThat(reached.await(30, TimeUnit.SECONDS)).as("step 1 anchor: the dump holds the lock").isTrue();
            long asked = Now.millis();
            HttpResponse<String> busy = postMultipartFile("/databases/" + name + "/restore", "dump", "up.sql", dump);
            assertThat(Now.millis() - asked).as("step 1: refused at once, not after a wait").isLessThan(10_000L);
            assertThat(busy.statusCode()).isEqualTo(302);
            assertThat(popFlash(busy)).as("step 1: the refusal is toasted in words").isNotNull()
                .extracting(flash -> flash.message().key()).isEqualTo("database_busy");
            assertDownloadBusy(name);
            release.countDown();
            assertThat(running.await(Duration.ofSeconds(30)).failure()).as("step 1: the dump itself finished")
                .isNull();
            assertThat(DatabaseBackups.stored(recordId)).as("step 1: only the running dump was stored").hasSize(1);

            // 2. An operation holds the engine instance's claim: the run's pre-restore dump meets the gate (a
            //    Violations), and the run ends failed in its words, having stored nothing.
            String handle = EngineHandles.plant(recordId, name, "postgres", InstanceModel.STATUS_RUNNING);
            assertThat(handle).isNotBlank();
            int engineInstance = DatabaseInstances.owned(recordId).get(InstanceModel.ID);
            instanceId = engineInstance;
            CountDownLatch claimed = new CountDownLatch(1);
            CountDownLatch unclaim = new CountDownLatch(1);
            Racers.Running<Object> operation = racers.start("the operation", () -> InstanceOperationLock.production()
                .exclusive(engineInstance, InstanceOperationLock.Contention.QUEUE, () -> {
                    claimed.countDown();
                    try {
                        unclaim.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                }));
            assertThat(claimed.await(30, TimeUnit.SECONDS)).as("step 2 anchor: the claim is held").isTrue();
            assertDownloadBusy(name);
            HttpResponse<String> gated = postMultipartFile("/databases/" + name + "/restore", "dump", "up.sql", dump);
            assertThat(gated.statusCode()).as("step 2: an ordinary answer, not a failed request").isEqualTo(302);
            OperationRun refusedRun = RunWaits.ended(runOf(gated), TenantConduits.operator(), "step 2");
            unclaim.countDown();
            assertThat(refusedRun.status()).as("step 2: the run failed at the gate").isEqualTo(
                OperationRunStatus.FAILED);
            assertThat(Objects.requireNonNull(refusedRun.outcome()).key()).as("step 2: in the gate's words")
                .isEqualTo("instance_operation_in_progress");
            assertThat(TenantConduits.operator().text(refusedRun.outcome()))
                .as("step 2: the gate survives history without a stored app name")
                .contains("Another operation is running on the database server").doesNotContain(handle);
            assertThat(operation.await(Duration.ofSeconds(30)).failure()).isNull();
            assertThat(DatabaseBackups.stored(recordId)).as("step 2: no dump was stored").hasSize(1);
        } finally {
            release.countDown();
            if (instanceId != null) {
                EngineHandles.unplant(recordId, instanceId);
            }
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.ID.eq(recordId));
        }
    }

    @Test
    void uploadedDumpRestoresIntoTheLiveDatabase() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, POSTGRES_IMAGE);

        String name = "restoreui" + System.nanoTime();
        DatabaseService databases = new DatabaseService();
        DatabaseModel model = Models.get(DatabaseModel.class);
        PrivateNetns netns = PrivateNetns.installEnforcing();
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: a record-backed database refuses without an enforceable policy");
        try (DumpTargetFixture target = DumpTargetFixture.install("restore-upload-target")) {
            // The record AND its owned engine instance in one call; the restore handler
            // resolves the container from the record's owned instance.
            databases.create(name, ManagedDatabase.Engine.POSTGRES, POSTGRES_IMAGE,
                "appuser", "secret123", "appdb", true);
            Row row = model.findByName(name);
            String container = DatabaseInstances.handleOf(row.get(DatabaseModel.ID));
            assertThat(container).as("the database owns an engine instance").isNotNull();

            String dump = "CREATE TABLE things (x integer);\nINSERT INTO things VALUES (7);\n";
            HttpResponse<String> response = postMultipartFile(
                "/databases/" + name + "/restore", "dump", name + ".sql", dump);
            assertThat(response.statusCode()).isEqualTo(302);
            OperationRun restored = RunWaits.ended(runOf(response), TenantConduits.operator(),
                "the upload's run");
            assertThat(restored.status()).as("the upload restored: " + restored.outcome())
                .isEqualTo(OperationRunStatus.SUCCEEDED);
            assertThat(Objects.requireNonNull(restored.outcome()).key()).isEqualTo("dump_restored_in_place");

            DockerClient.ExecResult result = docker.exec(container,
                List.of("psql", "-U", "appuser", "-d", "appdb", "-tAc", "SELECT x FROM things"),
                List.of("PGPASSWORD=secret123"));
            assertThat(result.exitCode()).withFailMessage("psql failed: %s", result.stderr()).isZero();
            assertThat(result.stdout().trim()).isEqualTo("7");   // dump landed in the live database
            assertThat(DatabaseBackups.stored(row.get(DatabaseModel.ID)))
                .as("the upload stored a pre-restore dump first").hasSize(1);
        } finally {
            try {
                databases.destroy(name, true);
            } catch (IOException ignored) {
                // best effort
            }
            HardDeletes.where(model, DatabaseModel.NAME.eq(name));
            PrivateNetns.uninstall(netns);
        }
    }

    /** How many ledger rows the generated dump holds: enough that its gzip is past every in-memory bound. */
    private static final int LEDGER_ROWS = 200_000;

    /**
     * Bringing a server's ledger in by tool alone: the dump, gzip-compressed and larger than an 8 MiB tool argument
     * and the browser lane's file cap, lies in an app's volume (where SFTP or an extract puts it); the assistant names
     * the database, the app and the path, follows the run, and the ledger is in the live database; no answer and no
     * run text carries the database's password.
     */
    @Test
    void anOutsideDumpComesInByToolFromAnAppsFiles() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET), "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, POSTGRES_IMAGE);
        LiveLane.requireImage(docker, "alpine:latest");
        String name = "toolrestore" + System.nanoTime();
        String password = "tool-restore-" + McpCalls.letters();
        DatabaseService databases = new DatabaseService();
        PrivateNetns netns = PrivateNetns.installEnforcing();
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: a record-backed database refuses without an enforceable policy");
        // The dump's holder is an app with a volume, made on this machine's volume root: one that is no btrfs or ZFS
        // refuses every volume, so the lane names the skip instead of failing on it.
        LiveLane.requireLocalVolumeRoot();
        Path work = Files.createTempDirectory("hohenheim-tool-restore");
        Integer appId = null;
        AccessContext operator = TenantConduits.operator();
        try (DumpTargetFixture target = DumpTargetFixture.install("tool-restore-target")) {
            // 1. The database the ledger comes into, and an app whose volume holds the dump file.
            databases.create(name, ManagedDatabase.Engine.POSTGRES, POSTGRES_IMAGE, "appuser", password, "appdb",
                true);
            Row database = Models.get(DatabaseModel.class).findByName(name);
            // The dump's holder runs plain alpine; it is never started (its files are reached while stopped).
            int app = TestWorkloads.fromApprovedTemplate("alpine", "tool-restore");
            appId = app;

            // 2. A gzip dump of the one database, past every in-memory bound, put in the volume by the file lane.
            Path plain = work.resolve("ledger.sql");
            Path gzip = work.resolve("ledger.sql.gz");
            long sum = writeLedgerDump(plain, gzip);
            long gzipBytes = Files.size(gzip);
            assertThat(gzipBytes).as("step 2: past an 8 MiB tool argument and the browser lane's cap")
                .isGreaterThan(8L * 1024 * 1024).isGreaterThan(InstanceFiles.maxFileBytes());
            ExecutionIdentity.run(ExecutionIdentity.caller(operator, CallerChannel.of(operator)), () ->
                new InstanceFiles().writeFrom(FileRoot.app(app), "/data/ledger.sql.gz", gzip, false));

            // 3. By the tool, as an assistant calls it: the database's code, in place, the app and the path; a run.
            URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
            McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String databaseCode = McpCalls.code(DatabaseModel.MODEL_ID, database.get(DatabaseModel.ID),
                operator);
            String appCode = McpCalls.code(InstanceModel.MODEL_ID, app, operator);
            McpHttpSession.Answer started = admin.call("database_dump_restore", Map.of("code", databaseCode,
                "in_place", true, "app", appCode, "path", "/data/ledger.sql.gz"));
            assertThat(started.error()).as("step 3: " + started.text()).isFalse();
            Matcher run = Pattern.compile("RUN\\d+").matcher(started.text());
            assertThat(run.find()).as("step 3: a run: " + started.text()).isTrue();
            McpHttpSession.Answer ended = McpCalls.followed(admin, run.group(), "step 3");
            assertThat(ended.text()).as("step 3: it restored, the fresh dump taken first")
                .contains("Restored " + name + "; the backup taken just before");

            // 4. The ledger is in the live database, every row of it.
            String container = DatabaseInstances.handleOf(database.get(DatabaseModel.ID));
            DockerClient.ExecResult counted = docker.exec(container, List.of("psql", "-U", "appuser", "-d", "appdb",
                "-tAc", "SELECT count(*) || ' ' || sum(id) FROM ledger"), List.of("PGPASSWORD=" + password));
            assertThat(counted.exitCode()).withFailMessage("psql failed: %s", counted.stderr()).isZero();
            assertThat(counted.stdout().trim()).as("step 4: every row").isEqualTo(LEDGER_ROWS + " " + sum);
            assertThat(DatabaseBackups.stored(database.get(DatabaseModel.ID)))
                .as("step 4: a pre-restore dump was stored first").hasSize(1);

            // 4b. A back up by tool names the dump it made by its code and size, and that dump's read states its
            //     size (R3: the run named no dump, and the dump's read had no size). A temporary database is never
            //     backed up, so for this step the database is a kept one.
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(database.get(DatabaseModel.ID)))
                .assign(DatabaseModel.EPHEMERAL, false).updateAll();
            McpHttpSession.Answer backedUp = admin.call("back_up", Map.of("code", databaseCode));
            Matcher backUpRun = Pattern.compile("RUN\\d+").matcher(backedUp.text());
            assertThat(backUpRun.find()).as("step 4b: a run: " + backedUp.text()).isTrue();
            String backUpEnded = McpCalls.followed(admin, backUpRun.group(), "step 4b").text();
            String dumpCode = McpCalls.code(DatabaseDumpModel.MODEL_ID,
                DatabaseBackups.stored(database.get(DatabaseModel.ID)).getFirst().id(), operator);
            assertThat(backUpEnded).as("step 4b: the run names the dump it made, by its code and size")
                .contains("to its backup target as " + dumpCode + " (");
            assertThat(admin.call("read", Map.of("codes", List.of(dumpCode))).text())
                .as("step 4b: the dump's read states its size").containsPattern("(?m)^size: \\S");
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(database.get(DatabaseModel.ID)))
                .assign(DatabaseModel.EPHEMERAL, true).updateAll();

            // 5. The password is in no answer and no run text.
            assertThat(started.text() + ended.text()).as("step 5: no secret in what the assistant read")
                .doesNotContain(password);
        } finally {
            if (appId != null) {
                try {
                    new InstanceService().destroy(appId);
                } catch (RuntimeException ignored) {
                    // best effort
                }
            }
            try {
                databases.destroy(name, true);
            } catch (IOException ignored) {
                // best effort
            }
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq(name));
            PrivateNetns.uninstall(netns);
            FileTrees.deleteQuietly(work);
        }
    }

    /**
     * Writes a pg_dump-shaped dump of one table, {@link #LEDGER_ROWS} rows of random text so its gzip stays large,
     * then its gzip beside it.
     *
     * @return the sum of the ids, the check its restore is read back with
     */
    private static long writeLedgerDump(Path plain, Path gzip) throws IOException {
        SecureRandom random = new SecureRandom();
        byte[] noise = new byte[48];
        long sum = 0;
        try (var out = new BufferedWriter(Files.newBufferedWriter(plain, StandardCharsets.UTF_8))) {
            out.write("DROP TABLE IF EXISTS ledger;\nCREATE TABLE ledger (id integer, note text);\n"
                + "COPY ledger (id, note) FROM stdin;\n");
            for (int id = 1; id <= LEDGER_ROWS; id++) {
                random.nextBytes(noise);
                out.write(id + "\t" + HexFormat.of().formatHex(noise) + "\n");
                sum += id;
            }
            out.write("\\.\n");
        }
        try (var in = Files.newInputStream(plain); var out = new GZIPOutputStream(Files.newOutputStream(gzip))) {
            in.transferTo(out);
        }
        return sum;
    }

    /** @return the run a restore answer's redirect opens */
    private static long runOf(HttpResponse<String> answer) {
        Matcher run = Pattern.compile("/run/(\\d+)").matcher(answer.headers().firstValue("Location").orElse(""));
        assertThat(run.find()).as("the answer opens a run: " + answer.headers().firstValue("Location")).isTrue();
        return Long.parseLong(run.group(1));
    }

    private HttpResponse<String> postMultipartFile(String path, String field, String filename,
                                                   String content) throws Exception {
        String body = "--" + BOUNDARY + "\r\n"
            + "Content-Disposition: form-data; name=\"" + field + "\"; filename=\"" + filename + "\"\r\n"
            + "Content-Type: application/octet-stream\r\n\r\n"
            + content + "\r\n"
            + "--" + BOUNDARY + "--\r\n";
        return httpPost(path, body, sessionToken, csrfToken, "multipart/form-data; boundary=" + BOUNDARY);
    }
}
