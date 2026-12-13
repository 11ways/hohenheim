package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.instance.ReadinessKind;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.host.HostLeases;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.test.support.LeaseObservations;
import be.elevenways.protoblast.common.util.BlastLog;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.lang.reflect.Method;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A console's late callbacks belong to its own generation: once a redeploy replaced the console, neither its readiness
 * timer nor its exit policy may stamp, release ports for or otherwise act on the deployment that replaced it; and
 * every console, with the pump reading it, ends with its controller's run.
 *
 * @author Jelle De Loecker
 * @since 0.9.0
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class InstanceConsoleGenerationTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String HOST = "console-generation-host";

    private static SqlDatasource datasource;
    private static int hostId;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        FakeNativeDaemons.register();
        Db.run(datasource, () -> hostId = HostFixtures.admittedIncusHost(HOST));
    }

    @AfterEach
    void restore() {
        InstanceConsoles.overrideTimingsForTest(null, null);
        FakeNativeDaemons.resetStreams();
    }

    @Test
    void aReplacedConsolesReadinessTimerLeavesTheNextDeploymentAlone() {
        Db.run(datasource, () -> {
            int instanceId = instanceRecord("generation-readiness", template("generation-readiness", "ready", null));

            // 1. Deployment A waits for its readiness line with a short deadline.
            InstanceConsoles.overrideTimingsForTest(400L, null);
            new InstanceService().deploy(instanceId);
            assertThat(status(instanceId)).as("step 1: A waits for its line").isEqualTo(InstanceModel.STATUS_STARTING);

            // 2. A redeploy replaces A's console before A's deadline; B waits with a long one.
            InstanceConsoles.overrideTimingsForTest(60_000L, null);
            new InstanceService().deploy(instanceId);
            assertThat(status(instanceId)).as("step 2: B waits for its line").isEqualTo(InstanceModel.STATUS_STARTING);

            // 3. A's deadline passes: its timer belongs to a replaced console and fails nothing.
            Poll.never("step 3: the replaced console's timer failed deployment B", Duration.ofMillis(1500),
                () -> InstanceModel.STATUS_ERROR.equals(status(instanceId)));
            assertThat(status(instanceId)).as("step 3: B still waits for its own line")
                .isEqualTo(InstanceModel.STATUS_STARTING);

            // 4. B's own line still flips B to running: only the replaced generation went quiet.
            FakeNativeDaemons.CONSOLE_STREAMS.get(FakeNativeDaemons.handleOf(instanceId)).push("ready\n");
            Poll.until("step 4: B's readiness line flips B to running", Duration.ofSeconds(10),
                () -> InstanceModel.STATUS_RUNNING.equals(status(instanceId)));
        });
    }

    @Test
    void aReplacedConsolesExitLeavesTheReplacementsStatusAndPortsAlone() {
        Db.run(datasource, () -> {
            int instanceId = instanceRecord("generation-exit", template("generation-exit", null, "stop"));
            InstanceOperationLock claims = InstanceOperationLock.of(HostLeases.production());

            // 1. Deployment A runs with a console watch (its stop command).
            new InstanceService().deploy(instanceId);
            String handle = FakeNativeDaemons.handleOf(instanceId);
            FakeNativeDaemons.FakeWorkload workload = FakeNativeDaemons.daemonOf(hostId).get(handle);
            FakeNativeDaemons.ScriptedStream consoleA = FakeNativeDaemons.CONSOLE_STREAMS.get(handle);
            assertThat(consoleA).as("step 1: A's console is attached").isNotNull();

            claims.exclusive(instanceId, InstanceOperationLock.Contention.REFUSE, () -> {
                // 2. While an operation holds the record, A's workload exits; A's exit policy waits for the claim.
                workload.running = false;
                consoleA.endFromDaemon();
                Poll.until("step 2: A's exit policy waits for the record's claim", Duration.ofSeconds(10),
                    () -> claims.isQueued(instanceId));

                // 3. The operation redeploys (B) and B observes its published port.
                new InstanceService().deploy(instanceId);
                PortLedger.recordObservedAll(hostId, "127.0.0.1", List.of(47011), "tcp", InstanceModel.MODEL_ID,
                    instanceId, null);
            });
            assertThat(status(instanceId)).as("step 3: B runs").isEqualTo(InstanceModel.STATUS_RUNNING);

            // 4. A's exit policy gets the claim after B: it is not this deployment's, so it touches nothing.
            Poll.never("step 4: the replaced console's exit stopped B or released B's port", Duration.ofMillis(2000),
                () -> !InstanceModel.STATUS_RUNNING.equals(status(instanceId))
                    || PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId).isEmpty());
            assertThat(claims.isQueued(instanceId)).as("step 4: and it is no longer waiting").isFalse();

            // 5. The end forgets the key even though A's stream was already dropped before B opened.
            InstanceConsoles.closeAll();
            assertThat(InstanceConsoles.liveSessionCount()).as("step 5: B ended").isZero();
            assertThat(registry(InstanceConsoles.class, null, "GENERATIONS"))
                .as("step 5: no tombstones needed to fence A").isEmpty();
            assertThat(registry(InstanceOperationLock.class, claims, "waiting").containsKey(instanceId))
                .as("step 5: the last waiter leaves no set behind").isFalse();
        });
    }

    private static Map<?, ?> registry(Class<?> owner, Object instance, String name) {
        try {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return (Map<?, ?>) field.get(instance);
        } catch (ReflectiveOperationException failed) {
            throw new AssertionError(failed);
        }
    }

    /**
     * A stop settles its own console exit: the exit policy never queues for the record's claim behind the stop, so a
     * deploy straight after a stop is never refused as an operation in progress (InstanceLogRetentionLiveTest step 5).
     */
    @Test
    void aStopSettlesItsOwnConsoleExitSoADeployRightAfterItRuns() {
        Db.run(datasource, () -> {
            int instanceId = instanceRecord("stop-then-deploy", template("stop-then-deploy", "ready", null));
            InstanceOperationLock claims = InstanceOperationLock.of(HostLeases.production());

            // 1. Deployed with a console watch, and running once its readiness line arrived.
            new InstanceService().deploy(instanceId);
            String handle = FakeNativeDaemons.handleOf(instanceId);
            FakeNativeDaemons.CONSOLE_STREAMS.get(handle).push("ready\n");
            Poll.until("step 1: the workload runs", Duration.ofSeconds(10),
                () -> InstanceModel.STATUS_RUNNING.equals(status(instanceId)));

            // 2. The operator's stop holds the record's claim; the daemon ends the console as the workload exits.
            claims.exclusive(instanceId, InstanceOperationLock.Contention.REFUSE, () -> {
                new InstanceService().stop(instanceId);
                FakeNativeDaemons.CONSOLE_STREAMS.get(handle).endFromDaemon();
                Poll.never("step 2: the console's exit policy queued behind the stop for the record's claim",
                    Duration.ofMillis(1500), () -> claims.isQueued(instanceId));
            });
            assertThat(status(instanceId)).as("step 2: the stop stamped the outcome itself")
                .isEqualTo(InstanceModel.STATUS_STOPPED);

            // 3. A deploy straight after the stop is not refused as an operation in progress.
            new InstanceService().deploy(instanceId);
            assertThat(status(instanceId)).as("step 3: the deploy after the stop ran")
                .isEqualTo(InstanceModel.STATUS_STARTING);
        });
    }

    /**
     * A readiness flip is the record's outcome: it reads running only once the watch that flipped it let go of the
     * record's claim, so a client that waits for running and starts an operation at once is never refused by the
     * watch it just read about (the step 2 refusal of {@link #aStopSettlesItsOwnConsoleExitSoADeployRightAfterItRuns}
     * on a slow host).
     */
    @Test
    void aReadinessFlipReadsRunningOnlyOnceTheWatchLetGoOfTheRecord() {
        Db.run(datasource, () -> {
            int instanceId = instanceRecord("readiness-release", template("readiness-release", "ready", null));
            InstanceOperationLock claims = InstanceOperationLock.of(HostLeases.production());
            new InstanceService().deploy(instanceId);
            assertThat(status(instanceId)).as("step 1: the deploy waits for its line")
                .isEqualTo(InstanceModel.STATUS_STARTING);

            // 2. The line arrives. The watch logs its flip while it still holds the record's claim; what the record
            //    reads at that moment is what a client polling it could act on.
            List<String> readAtFlip = new CopyOnWriteArrayList<>();
            BlastLog.LogSink previous = BlastLog.getLogSink();
            try {
                BlastLog.setLogSink(args -> {
                    String line = Arrays.toString(args);
                    if (line.contains("CONSOLE: instance, " + instanceId + ", ->, running")) {
                        readAtFlip.add(String.valueOf(status(instanceId)));
                    }
                    if (previous != null) {
                        previous.log(args);
                    }
                });
                FakeNativeDaemons.CONSOLE_STREAMS.get(FakeNativeDaemons.handleOf(instanceId)).push("ready\n");

                // 3. A client waits for running and stops the workload at once: the record is free.
                Poll.until("step 3: the readiness line flips the record to running", Duration.ofSeconds(10),
                    () -> InstanceModel.STATUS_RUNNING.equals(status(instanceId)));
                boolean[] admitted = {false};
                claims.exclusive(instanceId, InstanceOperationLock.Contention.REFUSE, () -> {
                    admitted[0] = true;
                });
                assertThat(admitted[0]).as("step 3: the operation right after running is admitted").isTrue();
            } finally {
                BlastLog.setLogSink(previous);
            }
            assertThat(readAtFlip).as("step 2: while the watch held the record it did not read running yet")
                .containsExactly(InstanceModel.STATUS_STARTING);
        });
    }

    /**
     * The console registries are keyed by the controller-scoped workload name: another controller's record of the
     * same id (every test class sharing a JVM is another controller) never reads this one's console. The consoles end
     * with the controller's run as the runtime's stop ends them, and the pumps with them. Runs last: it hands the
     * class's database another controller.
     */
    @Test
    @Order(Integer.MAX_VALUE)
    void anotherControllersRecordOfTheSameIdNeverSharesThisOnesConsole() {
        Db.run(datasource, () -> {
            // 1. Controller A's record runs with a console.
            int id = instanceRecord("scoped-console", template("scoped-console", "ready", null));
            new InstanceService().deploy(id);
            assertThat(InstanceConsoles.peek(id)).as("step 1: A's record has its console").isNotNull();
            FakeNativeDaemons.ScriptedStream consoleA = FakeNativeDaemons.CONSOLE_STREAMS
                .get(FakeNativeDaemons.handleOf(id));

            // 2. Controller B asks for its record of the same id while A's console still lives: there is none of B's.
            HohenheimServedApp.anotherController(datasource);
            assertThat(InstanceConsoles.peek(id))
                .as("step 2: B's record of the same id has no console; it never reads A's").isNull();
            assertThat(consoleA.isClosed()).as("step 2: while A's console still lives").isFalse();

            // 3. The run ends as a class database leaves the runtime, or as the runtime's stop ends it: every console
            //    closes, and the pumps reading them are idle within the stop's budget.
            InstanceConsoles.closeAll();
            assertThat(consoleA.isClosed()).as("step 3: A's console closed").isTrue();
            assertThat(InstanceConsoles.pumps().awaitIdle(Duration.ofMillis(RuntimeJobs.STOP_TIMEOUT_MS)))
                .as("step 3: the pumps ended within the stop's budget").isTrue();
        });
    }

    private static @Nullable String status(int instanceId) {
        return Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS);
    }

    @Test
    void aRefusedExitStampCannotReleaseTheOtherControllersObservedPorts() {
        Db.run(datasource, () -> {
            int instanceId = instanceRecord("refused-exit", template("refused-exit", null, "stop"));
            HostLeases observer = HostLeases.production();
            new InstanceService().deploy(instanceId);
            Object session = InstanceConsoles.ensureSession(instanceId);
            observer.release(hostId);
            Leases independent = Leases.independent(datasource);
            HostLeases winner = new HostLeases(ignored -> independent, Leases.DEFAULT_TTL);
            List<String> logged = new CopyOnWriteArrayList<>();
            BlastLog.LogSink previous = BlastLog.getLogSink();
            try {
                // 1. B owns the stored host lease without touching A's process-local console generation map.
                winner.requireFence(hostId);
                PortLedger.recordObservedAll(hostId, "127.0.0.1", List.of(47012), "tcp",
                    InstanceModel.MODEL_ID, instanceId, null);
                var ports = PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId);
                assertThat(ports).as("step 1: B actually owns an observed port").isNotEmpty();
                BlastLog.setLogSink(args -> logged.add(Arrays.toString(args)));
                // 2. A enters a fresh record claim with its already observed exit code; its host stamp is refused once
                //    its wait for the host's lease, which B holds, passed on the moved clock.
                try {
                    LeaseObservations.outwaited(Leases.of(datasource), HostLeases.keyFor(hostId),
                        Duration.ofSeconds(HostLeases.ACQUIRE_WAIT_SECONDS), () -> {
                            InstanceOperationLock.of(observer).exclusive(instanceId,
                                InstanceOperationLock.Contention.QUEUE, () -> {
                                    try {
                                        Method policy = InstanceConsoles.class.getDeclaredMethod("applyExitPolicy",
                                            session.getClass(), int.class, int.class, String.class,
                                            HostLeases.class, boolean.class, int.class);
                                        policy.setAccessible(true);
                                        policy.invoke(null, session, instanceId, hostId, "refused-exit", observer,
                                            true, 0);
                                    } catch (ReflectiveOperationException failure) {
                                        throw new IllegalStateException(failure);
                                    }
                                });
                            return null;
                        });
                } catch (Exception failed) {
                    throw new IllegalStateException(failed);
                }
                assertThat(status(instanceId)).as("step 3: the refused stamp leaves B's running outcome intact")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);
                assertThat(logged).as("step 3: refusal is observed, not merely an unchanged status")
                    .anyMatch(line -> line.contains("status write refused"));
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId))
                    .as("step 3: refusal does not delete B's newly observed port claims").hasSize(ports.size());
                assertThat(winner.isHeld(hostId)).as("step 3: B still holds the host authority").isTrue();
            } finally {
                BlastLog.setLogSink(previous);
                try {
                    Method close = InstanceConsoles.class.getDeclaredMethod("closeSession", int.class);
                    close.setAccessible(true);
                    close.invoke(null, instanceId);
                } catch (ReflectiveOperationException failure) {
                    throw new IllegalStateException(failure);
                } finally {
                    winner.release(hostId);
                }
            }
        });
    }

    private static int template(String name, @Nullable String readinessLine, @Nullable String stopCommand) {
        Row row = Models.get(InstanceTemplateModel.class).createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.DESCRIPTION, "console generation fixture");
        row.set(InstanceTemplateModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
        row.set(InstanceTemplateModel.VERSION, 1);
        if (readinessLine != null) {
            row.set(InstanceTemplateModel.READINESS_KIND, ReadinessKind.CONSOLE_LINE.token());
            row.set(InstanceTemplateModel.READINESS_LINE, readinessLine);
        }
        row.set(InstanceTemplateModel.STOP_COMMAND, stopCommand);
        Models.get(InstanceTemplateModel.class).save(row);
        return row.get(InstanceTemplateModel.ID);
    }

    private static int instanceRecord(String name, int templateId) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
        row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
        row.set(InstanceModel.HOST_ID, hostId);
        row.set(InstanceModel.TEMPLATE_ID, templateId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }
}
