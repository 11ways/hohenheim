package be.elevenways.hohenheim.test.database;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration test for {@link DatabaseService}: create persists + provisions, backup resolves
 * the engine/credentials by name, destroy removes both container and record. Uses an isolated
 * SQLite + the live Docker daemon (skipped without either).
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class DatabaseServiceTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static PrivateNetns netns;

    @BeforeAll
    static void enforcePolicy() throws IOException {
        netns = PrivateNetns.installEnforcing();
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: record-backed provisioning refuses without an enforceable policy");
    }

    @AfterAll
    static void restorePolicy() {
        PrivateNetns.uninstall(netns);
        netns = null;
    }

    private static final Path SOCKET = Path.of(DockerClient.DEFAULT_SOCKET);
    private static final String PG_IMAGE = "postgres:17-alpine";
    /** How long an uncommitted create is watched: well past the ~100 ms a pool thread took to look before F4. */
    private static final Duration UNCOMMITTED_WINDOW = Duration.ofSeconds(2);
    /** How long the transaction holder waits for the outside reader's window to end. */
    private static final Duration READER_BOUND = Duration.ofSeconds(30);

    @Test
    @SuppressWarnings("unchecked")
    void createPersistsProvisionsBackupByNameAndDestroyRemovesRecord() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, PG_IMAGE);

        SqlDatasource datasource = APP.renewDatabase();
        DatabaseService service = new DatabaseService(datasource);

        String name = "svc" + System.nanoTime();
        String[] containerName = new String[1];
        try {
            ManagedDatabase.Connection conn = service.create(name, ManagedDatabase.Engine.POSTGRES,
                PG_IMAGE, "appuser", "secret123", "appdb",
                true, HostService.LOCAL_HOST_NAME, ResourceLimits.of(256, 1.0));   // ephemeral: tmpfs, no btrfs I/O
            assertThat(conn.port()).isGreaterThan(0);

            // create() persisted exactly one record with the right config.
            List<Row> all = service.list();
            assertThat(all).hasSize(1);
            assertThat((String) all.get(0).get(DatabaseModel.ENGINE)).isEqualTo("postgres");
            assertThat((Boolean) all.get(0).get(DatabaseModel.EPHEMERAL)).isTrue();
            assertThat((Integer) all.get(0).get(DatabaseModel.HOST_ID))
                .isEqualTo(HostModel.localHostId());   // default host
            assertThat((Integer) all.get(0).get(DatabaseModel.MEMORY_LIMIT_MB)).isEqualTo(256);
            assertThat((Double) all.get(0).get(DatabaseModel.CPU_LIMIT)).isEqualTo(1.0);

            containerName[0] = Db.supply(datasource, () -> EngineHandles.of(name));

            // The caps reach the container's HostConfig.
            Map<String, Object> hostConfig =
                (Map<String, Object>) docker.inspectContainer(containerName[0]).get("HostConfig");
            assertThat(((Number) hostConfig.get("Memory")).longValue()).isEqualTo(256L * 1024 * 1024);
            assertThat(((Number) hostConfig.get("NanoCpus")).longValue()).isEqualTo(1_000_000_000L);

            // backupStream(name) resolves engine + credentials from the record (caller passes no params).
            DockerClient.ExecResult seed = docker.exec(containerName[0],
                List.of("psql", "-U", "appuser", "-d", "appdb", "-c", "CREATE TABLE t (id int);"),
                List.of("PGPASSWORD=secret123"));
            assertThat(seed.exitCode()).withFailMessage("seed failed: %s", seed.stderr()).isZero();
            try (DatabaseService.BackupStream download = service.backupStream(name)) {
                String sql = new String(download.content().readAllBytes(), StandardCharsets.UTF_8);
                assertThat(sql).contains("CREATE TABLE");
                // Dumps carry no owner and no ACL: the restore decides who owns the objects.
                assertThat(sql).doesNotContain("OWNER TO");
            }

            service.destroy(name, true);
            assertThat(service.list()).isEmpty();              // record gone
            try {
                docker.inspectContainer(containerName[0]);
                throw new AssertionError("expected container to be removed");
            } catch (IOException expected) {
                // 404 from the daemon -> container removed, as intended
            }
        } finally {
            // ensure no leftovers if an assertion above failed before destroy ran
            try {
                service.destroy(name, true);
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    @Test
    void createAsyncRecordsProvisioningThenActive() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, PG_IMAGE);

        DatabaseService service = new DatabaseService(APP.renewDatabase());
        String name = "async" + System.nanoTime();
        try {
            service.createAsync(name, ManagedDatabase.Engine.POSTGRES, PG_IMAGE,
                "appuser", "secret123", "appdb", true);

            // The call returned without blocking on the pull: the record is already "provisioning".
            assertThat(service.detail(name).status()).isEqualTo(DatabaseModel.STATUS_PROVISIONING);

            // The background job flips it to "active" once the container is up and ready.
            String status = settledStatus(service, name, 60_000);
            assertThat(status).isEqualTo(DatabaseModel.STATUS_ACTIVE);
            assertThat(service.detail(name).running()).isTrue();
        } finally {
            service.destroy(name, true);
        }
    }

    /**
     * The CMS create shape: {@code createAsync} runs INSIDE the resource's mutation
     * transaction, so the pool thread must not look for the record before the caller
     * commits -- it used to read "No managed database named ..." 100 ms after a
     * successful create and leave the record "provisioning" forever with no container and
     * no error (F4, 2026-08-29). And a provision that genuinely fails is TERMINAL and
     * visible: status failed, the reason on the record, an attention item naming it.
     */
    @Test
    void createAsyncProvisionsAfterTheCallersCommitAndAFailureIsTerminalWithItsReason()
            throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, PG_IMAGE);

        SqlDatasource datasource = APP.renewDatabase();
        DatabaseService service = new DatabaseService(datasource);
        String name = "aftercommit" + System.nanoTime();
        String doomed = "doomed" + System.nanoTime();
        try {
            // 1. Create INSIDE an open transaction and hold it: the record is visible to
            //    this thread only, and the pool must not have started -- no container,
            //    still provisioning -- however long the transaction stays open.
            datasource.withTransaction(transaction -> Db.run(datasource, () -> {
                Row created = service.createAsync(name, ManagedDatabase.Engine.POSTGRES,
                    PG_IMAGE, "appuser", "secret123", "appdb", true);
                assertThat((String) created.get(DatabaseModel.STATUS))
                    .as("step 1: the record is born provisioning")
                    .isEqualTo(DatabaseModel.STATUS_PROVISIONING);
                // No deterministic signal exists for "the pool has not started": the job is
                // an after-commit hook the datasource holds privately. So the window is WATCHED
                // from both sides, never looked at once after a sleep -- a pool thread reached
                // the row within ~100 ms before F4. A reader OUTSIDE the transaction, where the
                // pool reads, samples that the record stays unfindable for the whole window;
                // this thread keeps the transaction open meanwhile and samples its own view
                // between waits on that reader, since a wait paced under the transaction's
                // claim is refused.
                CompletableFuture<Void> outside = new CompletableFuture<>();
                JobRunner.startVirtualThread(() -> {
                    try {
                        Poll.never("step 1: the uncommitted record was findable outside its"
                                + " transaction, where the provisioning pool looks it up",
                            UNCOMMITTED_WINDOW, Duration.ofMillis(200),
                            () -> Db.supply(datasource,
                                () -> Models.get(DatabaseModel.class).findByName(name)) != null);
                        outside.complete(null);
                    } catch (Throwable failure) {
                        outside.completeExceptionally(failure);
                    }
                });
                Poll.latestWhileRunning("step 1: the uncommitted window of the reader outside",
                    outside, READER_BOUND, Duration.ofMillis(200), () -> {
                        DatabaseService.Detail watched = service.detail(name);
                        if (!DatabaseModel.STATUS_PROVISIONING.equals(watched.status())
                                || watched.containerState() != ContainerState.ABSENT) {
                            throw new AssertionError("step 1: the status left provisioning or a"
                                + " container appeared while the create was uncommitted (a pool"
                                + " thread that could not find the row used to leave it here for"
                                + " ever)");
                        }
                        return null;
                    }, nothing -> false);
                awaitReader(outside);
                // No engine instance row and no container: the record owns nothing
                // yet, so the live status is ABSENT (EngineHandles.of would refuse to
                // even name a handle here).
                DatabaseService.Detail pending = service.detail(name);
                assertThat(pending.running())
                    .as("step 1: nothing runs before the commit").isFalse();
                assertThat(pending.containerState())
                    .as("step 1: no container exists before the commit")
                    .isEqualTo(ContainerState.ABSENT);
            }));

            // 2. After the commit the pool provisions: active, running, a real container.
            assertThat(settledStatus(service, name, 120_000))
                .as("step 2: the record turns active once the caller committed")
                .isEqualTo(DatabaseModel.STATUS_ACTIVE);
            DatabaseService.Detail active = service.detail(name);
            assertThat(active.running()).as("step 2: the engine runs").isTrue();
            assertThat(active.failureReason()).as("step 2: a success carries no reason").isNull();
            assertThat(docker.inspectContainer(EngineHandles.of(name)))
                .as("step 2: the engine container exists at the daemon")
                .isNotNull();

            // 3. A provision that CANNOT succeed (an image nobody can pull) ends FAILED, with WHY on the record in
            //    the deploy's own words (DeployFailure's "deploy_failed_image"), never "provisioning" and never the
            //    daemon's text. The image is named by the record's own password, so the daemon's refusal quoted it:
            //    the stored reason never holds it.
            String doomedPassword = "hunter2doomedpw";
            service.createAsync(doomed, ManagedDatabase.Engine.POSTGRES,
                "hohenheim-test/" + doomedPassword + ":19-never", "appuser", doomedPassword, "appdb", true);
            assertThat(settledStatus(service, doomed, 120_000))
                .as("step 3: an unpullable image is a terminal failure")
                .isEqualTo(DatabaseModel.STATUS_FAILED);
            DatabaseService.Detail failed = service.detail(doomed);
            assertThat(failed.failureReason())
                .as("step 3: the record carries WHY")
                .isNotBlank()
                .as("step 3: in the deploy's words for an image that cannot be had")
                .contains("could not be found or pulled")
                .as("step 3: never the daemon's text, so never the password it quoted")
                .doesNotContain("pull access denied")
                .doesNotContain(doomedPassword);

            // 4. And the failure finds the operator: the attention list names the
            //    database with that reason.
            List<AttentionItem> items = Db.supply(datasource, AttentionCollector::collect);
            assertThat(items)
                .as("step 4: an attention item names the failed database with its reason")
                .anySatisfy(item -> {
                    assertThat(String.valueOf(item.title().args().get("name")))
                        .isEqualTo(doomed);
                    assertThat(item.detail()).isNotNull();
                    assertThat(HohenheimViolations.textOf((Microcopy) item.detail().args().get("reason")))
                        .isEqualTo(failed.failureReason());
                });
        } finally {
            for (String each : List.of(name, doomed)) {
                try {
                    service.destroy(each, true);
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
    }

    /** Waits until the provisioning pool settled the record; the status it then reads. */
    private static String settledStatus(DatabaseService service, String name, long timeoutMs) {
        assertThat(DatabaseService.awaitProvisioningIdle(Duration.ofMillis(timeoutMs)))
            .as("the provisioning of database " + name + " ended").isTrue();
        return service.detail(name).status();
    }

    /**
     * The verdict of the reader that watched the uncommitted window from outside the transaction.
     *
     * @throws AssertionError the reader's own failure, or one naming a reader still running at the bound
     */
    private static void awaitReader(CompletableFuture<Void> reader) {
        try {
            Pace.await(reader, READER_BOUND);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof AssertionError violation) {
                throw violation;
            }
            throw new AssertionError("the reader outside the transaction failed", failed.getCause());
        } catch (TimeoutException stalled) {
            throw new AssertionError("the reader outside the transaction never ended its window within "
                + READER_BOUND, stalled);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while awaiting the reader outside the transaction", interrupted);
        }
    }

    /**
     * Record-after against the real daemon: the port the kernel handed the container is
     * in the ledger, attributed to the database record, and released when it is destroyed.
     * The live half of PortLedgerTest.recordAfterLearnsRelearnsReportsAndReleasesWithTheRecord -- that
     * one proves the logic without a daemon, this one proves the wiring reaches it.
     */
    @Test
    void theProvisionedPortIsClaimedInTheLedgerAndFreedOnDestroy() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, PG_IMAGE);

        SqlDatasource datasource = APP.renewDatabase();
        DatabaseService service = new DatabaseService(datasource);
        String name = "ledger" + System.nanoTime();
        try {
            ManagedDatabase.Connection conn = service.create(name, ManagedDatabase.Engine.POSTGRES,
                PG_IMAGE, "appuser", "secret123", "appdb", true, HostService.LOCAL_HOST_NAME);

            Db.run(datasource, () -> {
                Integer recordId = service.list().get(0).get(DatabaseModel.ID);
                Integer instanceId = DatabaseInstances.owned(recordId).get(InstanceModel.ID);
                String key = PortLedger.claimKeyOf(HostModel.localHostId(),
                    conn.host(), conn.port(), "tcp");
                // 1. The published port is a ledger claim owned by the engine INSTANCE
                //    (the record-after write InstanceService.deploy does for every kind).
                Row claim = PortLedger.holderOf(key);
                assertThat(claim).as("step 1: the published port is in the ledger").isNotNull();
                assertThat(PortLedger.isOwnedBy(claim, InstanceModel.MODEL_ID, instanceId))
                    .as("step 1: the claim names the engine instance as owner").isTrue();
                // 2. It is therefore visible to EVERY other authority: a stack declaring
                //    the same host port now collides instead of silently double-booking.
                assertThatThrownBy(() -> PortLedger.claim(HostModel.localHostId(), "0.0.0.0",
                        conn.port(), "tcp", null, null, "a rival stack service"))
                    .as("step 2: another authority is refused the same port")
                    .isInstanceOf(PortLedger.PortConflict.class);
            });

            service.destroy(name, true);
            Db.run(datasource, () -> assertThat(PortLedger.holderOf(PortLedger.claimKeyOf(
                    HostModel.localHostId(), conn.host(), conn.port(), "tcp")))
                .as("step 3: destroying the database released its port").isNull());
        } finally {
            try {
                service.destroy(name, true);
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    /**
     * The C6 destroy contract, end to end on a real daemon: a destroy whose HOST cannot
     * be addressed REFUSES (record + credentials kept, status destroy_failed, container
     * STILL RUNNING on the host, port claim still blocking rivals), a verified destroy
     * then cleans everything, and absent vs unreachable are distinct container states.
     *
     * AIDEV-NOTE: the unreachable daemon is now spelled as an unaddressable HOST RECORD
     * rather than an injected broken client, because the lowering removed the injected
     * client: the engine's runtime is resolved by the KIND through the host inventory, so
     * a second client-resolution path in the test would exercise a lane production does
     * not have. Moving the owned instance to an unpinned SSH host is the honest
     * equivalent -- nothing can build a daemon connection for it.
     */
    @Test
    void destroyRefusesToLieWhenTheHostCannotBeAddressed() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, PG_IMAGE);

        SqlDatasource datasource = APP.renewDatabase();
        DatabaseService service = new DatabaseService(datasource);

        String name = "c6destroy" + System.nanoTime();
        String[] handle = new String[1];
        try {
            // 1. Provision for real; the OWNED INSTANCE holds the ledger claim now.
            ManagedDatabase.Connection conn = service.create(name, ManagedDatabase.Engine.POSTGRES,
                PG_IMAGE, "appuser", "secret123", "appdb", true, HostService.LOCAL_HOST_NAME);
            int[] instanceId = new int[1];
            Db.run(datasource, () -> {
                Integer recordId = service.list().get(0).get(DatabaseModel.ID);
                Row instance = DatabaseInstances.owned(recordId);
                assertThat(instance).as("step 1: the database owns an engine instance").isNotNull();
                instanceId[0] = instance.get(InstanceModel.ID);
                handle[0] = EngineHandles.of(name);
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId[0]))
                    .as("step 1: the provisioned port is claimed by the INSTANCE").hasSize(1);
                assertThat(PortLedger.claimsOf(DatabaseModel.MODEL_ID, recordId))
                    .as("step 1: and no longer by the database record").isEmpty();
            });

            // 2. Move the engine onto a host nothing can build a daemon connection for.
            Db.run(datasource, () -> {
                Row phantom = Models.get(HostModel.class).createEmptyRow();
                phantom.set(HostModel.NAME, "c6-phantom-" + System.nanoTime());
                phantom.set(HostModel.MODE, HostModel.MODE_SSH);
                phantom.set(HostModel.SSH_TARGET, "nobody@phantom.invalid");
                Models.get(HostModel.class).save(phantom);
                // Through the OWNING tier's system scope: the generated-only guard
                // refuses any other write to this kind, fixtures included.
                moveEngineTo(instanceId[0], phantom.get(HostModel.ID));
            });

            // 3. A destroy through it REFUSES instead of lying.
            assertThatThrownBy(() -> service.destroy(name, true))
                .as("step 3: destroy through an unaddressable host must throw")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("could not verify its teardown");

            // 4. Nothing was deleted and nothing was freed optimistically: record kept
            //    with status destroy_failed, password still readable, container STILL
            //    RUNNING on the host, claim still blocking rivals.
            Db.run(datasource, () -> {
                Row kept = service.list().isEmpty() ? null : service.list().get(0);
                assertThat(kept).as("step 4: the record survives the failed destroy").isNotNull();
                assertThat((String) kept.get(DatabaseModel.STATUS))
                    .as("step 4: the failure has its own named status")
                    .isEqualTo(DatabaseModel.STATUS_DESTROY_FAILED);
                assertThat((String) kept.get(DatabaseModel.DB_PASSWORD))
                    .as("step 4: the only copy of the password is kept")
                    .isEqualTo("secret123");
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId[0]))
                    .as("step 4: the port claim survives").hasSize(1);
                assertThatThrownBy(() -> PortLedger.claim(HostModel.localHostId(), "0.0.0.0",
                        conn.port(), "tcp", null, null, "a rival stack service"))
                    .as("step 4: and still refuses a rival the same port")
                    .isInstanceOf(PortLedger.PortConflict.class);
            });
            Object state = docker.inspectContainer(handle[0]).get("State");
            assertThat(state instanceof Map<?, ?> s && Boolean.TRUE.equals(s.get("Running")))
                .as("step 4: HOST state -- the container is genuinely still running").isTrue();

            // 5. Point the engine back at the reachable host: the VERIFIED destroy then
            //    succeeds completely -- record gone, container gone, ledger empty.
            Db.run(datasource, () -> {
                moveEngineTo(instanceId[0], HostModel.localHostId());
            });
            Db.run(datasource, () -> {
                try {
                    service.destroy(name, true);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
                assertThat(service.list()).as("step 5: the record is gone").isEmpty();
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId[0]))
                    .as("step 5: the verified destroy freed the claim entirely").isEmpty();
            });
            try {
                docker.inspectContainer(handle[0]);
                throw new AssertionError("step 5: expected the container to be gone");
            } catch (DockerClient.ApiException e) {
                assertThat(e.isNotFound())
                    .as("step 5: HOST state -- the daemon reports the container absent").isTrue();
            }
        } finally {
            try {
                service.destroy(name, true);
            } catch (IOException ignored) {
                // best effort
            }
            if (handle[0] != null) {
                try {
                    docker.removeContainer(handle[0], true);
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
    }

    /** Re-home an owned engine instance through the database tier's system scope. */
    private static void moveEngineTo(int instanceId, Integer serverId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        Integer databaseId = instance.get(InstanceModel.GENERATED_FOR_ID);
        be.elevenways.hohenheim.server.instance.OwnedInstances.inScopeUnchecked(
            DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, databaseId, () -> {
                Row row = Models.get(InstanceModel.class).findById(instanceId);
                row.set(InstanceModel.HOST_ID, serverId);
                Models.get(InstanceModel.class).save(row);
            });
    }
}
