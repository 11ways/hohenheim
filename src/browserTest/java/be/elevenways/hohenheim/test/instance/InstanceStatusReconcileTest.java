package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.hohenheim.instance.ReadinessKind;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.cms.InstanceParts;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.instance.ServerStarts;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.cms.server.panel.PartsWrites;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.hohenheim.server.cms.InstanceAttention;
import be.elevenways.hohenheim.server.host.HostLeases;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler.Verdict;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.GuestAddressSupport;
import be.elevenways.hohenheim.server.stack.StackInstances;
import be.elevenways.hohenheim.server.stack.StackServiceKind;
import be.elevenways.hohenheim.server.task.ReconcileInstanceStatus;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.RecordStatus;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduleKind;
import be.elevenways.zenit.common.task.TaskStart;
import be.elevenways.zenit.common.task.orm.SystemTaskModel;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.task.TaskRuntime;
import be.elevenways.zenit.server.task.TaskSchedule;
import be.elevenways.zenit.server.task.TaskService;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.instance.AppTurns;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.test.support.TestAccessContexts;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The status column against daemon truth: a workload that died stops reporting itself
 * alive, a host that cannot be asked never makes one look dead, and a record an operation
 * is driving right now is left alone.
 *
 * AIDEV-NOTE: the defect (workspace-journey audit, defect 2). A default workspace has no
 * template and {@code crash_policy none}, so {@code InstanceConsoles.prepare} opens no
 * watch for it and nothing else reconciled instance status -- the list pill and the
 * Overview badge rendered a column stamped at the last deploy and never touched again.
 * The reproduction below is that exact shape: deploy, then let the workload's process go
 * away with nobody watching.
 *
 * AIDEV-NOTE: {@link BackupLaneFixture} is the fake-native lane's fixture, named for its
 * first consumer -- a migrated private database, a fake daemon and an admitted host. A
 * third hand-rolled copy of that seeding is what reusing it avoids.
 */
class InstanceStatusReconcileTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;
    private static int hostId;

    @BeforeAll
    static void setUp() throws Exception {
        BackupLaneFixture fixture = BackupLaneFixture.install(APP.database());
        datasource = fixture.datasource;
        hostId = fixture.hostId;
    }

    @AfterAll
    static void tearDown() {
        BackupLaneFixture.uninstall();
        FakeNativeDaemons.UNREACHABLE_HANDLES.clear();
        FakeNativeDaemons.UNASKED_SERVERS.clear();
    }

    /**
     * A start whose readiness line an earlier process waited for is settled by the sweep from what its guest answers,
     * never left "not checked yet" (bb-lobby on daystrom, 2026-12-22, for hours), and a crash meanwhile is a crash.
     */
    @Test
    void aStartNobodyWatchesAnyMoreIsSettledFromWhatItsGuestAnswers() {
        Db.run(datasource, () -> {
            InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
            Row template = Models.get(InstanceTemplateModel.class).createEmptyRow();
            template.set(InstanceTemplateModel.NAME, "reconcile-readiness");
            template.set(InstanceTemplateModel.DESCRIPTION, "waits for a console line");
            template.set(InstanceTemplateModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
            template.set(InstanceTemplateModel.VERSION, 1);
            template.set(InstanceTemplateModel.READINESS_KIND, ReadinessKind.CONSOLE_LINE.token());
            template.set(InstanceTemplateModel.READINESS_LINE, "SERVER READY");
            Models.get(InstanceTemplateModel.class).save(template);
            int id = BackupLaneFixture.instanceRecord("reconcile-readiness", hostId);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.TEMPLATE_ID, (Integer) template.get(InstanceTemplateModel.ID))
                .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART).updateAll();
            new InstanceService().deploy(id);
            String handle = FakeNativeDaemons.handleOf(id);
            try {
                // 1. This process waits for the line: the sweep leaves the start to it, and says nothing of it.
                assertThat(reconciler.reconcile(id).verdict()).as("step 1: still watched").isEqualTo(Verdict.SKIPPED);
                assertThat(readOf(id)).as("step 1: it starts").isEqualTo(InstanceModel.STATUS_STARTING);

                // 2. Hohenheim is replaced while the app starts: its console watch ends with it, and the new process
                //    has read nothing yet.
                startedByAnEarlierProcess(id);
                assertThat(readOf(id)).as("step 2: not checked yet").startsWith("coming back");

                // 3. The first sweep finds the guest running and nothing in its console: it says exactly that, never
                //    "not checked yet" again, and restarts nothing. Red before: SKIPPED, "coming back" for good.
                assertThat(reconciler.reconcile(id).verdict()).as("step 3").isEqualTo(Verdict.UNCONFIRMED);
                assertThat(readOf(id)).as("step 3: THE ASSERTION, what is known")
                    .isEqualTo("running, not confirmed ready");
                assertThat(statusOf(id)).as("step 3: neither up nor down").isEqualTo(InstanceModel.STATUS_STARTING);

                // 4. The line stands in what the console printed: the next sweep finds it, and the app runs.
                FakeNativeDaemons.TAILS.put(handle, "booting\nSERVER READY in 0.9s\n");
                assertThat(reconciler.reconcile(id).verdict()).as("step 4").isEqualTo(Verdict.READY);
                assertThat(readOf(id)).as("step 4: THE ASSERTION, settled").isEqualTo(InstanceModel.STATUS_RUNNING);

                // 5. A passing health check says so as well, without the line.
                FakeNativeDaemons.TAILS.remove(handle);
                startedByAnEarlierProcess(id);
                FakeNativeDaemons.HEALTHY_HANDLES.add(handle);
                assertThat(reconciler.reconcile(id).verdict()).as("step 5: healthy").isEqualTo(Verdict.READY);
                assertThat(startsOf(List.of(id))).as("step 5: started once, by its deploy").containsExactly(handle);

                // 6. A guest that died while Hohenheim was replaced is a crash, which its policy answers.
                startedByAnEarlierProcess(id);
                FakeNativeDaemons.daemonOf(hostId).get(handle).running = false;
                assertThat(reconciler.reconcile(id).verdict()).as("step 6: a crash").isEqualTo(Verdict.DUE);
                Poll.until("step 6: its restart policy brought it back", Duration.ofSeconds(10),
                    () -> startsOf(List.of(id)).size() == 2);
            } finally {
                FakeNativeDaemons.HEALTHY_HANDLES.remove(handle);
                FakeNativeDaemons.TAILS.remove(handle);
            }
        });
    }

    /** The record of a running guest as an earlier process of Hohenheim left it while the app was starting. */
    private static void startedByAnEarlierProcess(int id) {
        InstanceConsoles.closeAll();
        Instant before = Instant.parse("2020-01-01T00:00:00Z");
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.STATUS, InstanceModel.STATUS_STARTING)
            .assign(InstanceModel.STATUS_OBSERVED_AT, (Object) null).assign(InstanceModel.UPDATED_AT, before)
            .assign(InstanceModel.STARTED_AT, before).bypassBehaviours().updateAll();
    }

    private static @Nullable String readOf(int id) {
        return McpCalls.readLines(InstanceModel.MODEL_ID, id, TenantConduits.operator())
            .get(InstanceModel.STATUS.getName());
    }

    /**
     * A server Hohenheim cannot ask, because it does not answer or does not let Hohenheim in: its apps are not known
     * since then, on every read, for the reason there is, and nothing is judged stopped, started again or given up
     * because of it.
     */
    @Test
    void aServerThatCannotBeAskedLeavesItsAppsNotKnownSinceThen() {
        Db.run(datasource, () -> {
            InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
            List<Integer> ids = new ArrayList<>();
            for (String name : List.of("silent-one", "silent-two")) {
                int id = BackupLaneFixture.instanceRecord(name, hostId);
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART).updateAll();
                new InstanceService().deploy(id);
                ids.add(id);
            }
            PortLedger.recordObserved(hostId, "127.0.0.1", 45871, "tcp", InstanceModel.MODEL_ID, ids.get(0), null);
            List<String> started = startsOf(ids);
            Row server = Models.get(HostModel.class).findById(hostId);
            String serverName = server.get(HostModel.NAME);
            Duration clock = Now.offset();
            FakeNativeDaemons.UNASKED_SERVERS.put(serverName, "Connection timed out");
            try {
                // 1. The daemon goes away: one app is asked, then the server itself, and the others are left unasked.
                List<InstanceStatusReconciler.Outcome> first = reconciler.sweep().stream()
                    .filter(outcome -> ids.contains(outcome.instanceId())).toList();
                assertThat(first).as("step 1").extracting(InstanceStatusReconciler.Outcome::verdict)
                    .containsOnly(Verdict.COULD_NOT_ASK);
                assertThat(first.stream().filter(outcome -> outcome.observed() != null).count())
                    .as("step 1: a silent server costs one app's wait, not each one's").isLessThanOrEqualTo(1);
                Instant since = Models.get(HostModel.class).findById(hostId).get(HostModel.UNANSWERED_SINCE);
                assertThat(since).as("step 1: the server's record says since when").isNotNull();

                // 2. Every read of its apps says so, and nothing else changed. Red before: "running".
                Now.setOffset(clock.plusMinutes(2));
                reconciler.sweep();
                for (int id : ids) {
                    assertThat(readOf(id)).as("step 2: THE ASSERTION, not known since then").startsWith("not known: ")
                        .contains("does not answer since");
                    assertThat(statusOf(id)).as("step 2: not judged stopped").isEqualTo(InstanceModel.STATUS_RUNNING);
                }
                assertThat((Instant) Models.get(HostModel.class).findById(hostId).get(HostModel.UNANSWERED_SINCE))
                    .as("step 2: one silence, one moment").isEqualTo(since);
                assertThat(startsOf(ids)).as("step 2: nothing was started").isEqualTo(started);
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, ids.get(0)))
                    .as("step 2: its address stays").hasSize(1);

                // 3. It answers, and refuses Hohenheim's sign-in: Hohenheim cannot get in, still since the same moment,
                //    and the read says why. Red before: "does not answer".
                FakeNativeDaemons.UNASKED_SERVERS.put(serverName, "Permission denied (publickey).");
                Now.setOffset(clock.plusMinutes(4));
                reconciler.sweep();
                for (int id : ids) {
                    assertThat(readOf(id)).as("step 3: THE ASSERTION, kept out, and why")
                        .startsWith("not known: Hohenheim cannot get into its server since ")
                        .endsWith(": SSH sign-in refused");
                    assertThat(statusOf(id)).as("step 3: not judged stopped").isEqualTo(InstanceModel.STATUS_RUNNING);
                }
                assertThat((Instant) Models.get(HostModel.class).findById(hostId).get(HostModel.UNANSWERED_SINCE))
                    .as("step 3: nothing was read of it since the same moment").isEqualTo(since);
                assertThat(startsOf(ids)).as("step 3: nothing was started").isEqualTo(started);

                // 4. It answers nothing again: it did answer in between, so it is silent from now and no earlier.
                FakeNativeDaemons.UNASKED_SERVERS.put(serverName, "Connection timed out");
                Now.setOffset(clock.plusMinutes(6));
                reconciler.sweep();
                assertThat(readOf(ids.get(0))).as("step 4: silent").contains("does not answer since");
                assertThat((Instant) Models.get(HostModel.class).findById(hostId).get(HostModel.UNANSWERED_SINCE))
                    .as("step 4: THE ASSERTION, not since before it refused").isAfter(since.plusSeconds(300));
            } finally {
                FakeNativeDaemons.UNASKED_SERVERS.remove(serverName);
            }

            // 5. It answers again: the same sweep that reads its apps ends the silence.
            try {
                reconciler.sweep();
                assertThat((Instant) Models.get(HostModel.class).findById(hostId).get(HostModel.UNANSWERED_SINCE))
                    .as("step 5: it answers").isNull();
                assertThat(readOf(ids.get(1))).as("step 5: read again").isEqualTo(InstanceModel.STATUS_RUNNING);
            } finally {
                Now.setOffset(clock);
            }
        });
    }

    /**
     * The whole point: a dead workload is corrected, and only a daemon that ANSWERED is
     * ever allowed to move the column.
     */
    @Test
    void aDeadWorkloadIsCorrectedWhileAnUnreachableHostMovesNothing() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
            int id = BackupLaneFixture.instanceRecord("reconcile-crash", hostId);
            // A workload that opted out of the restart default: its unobserved death must read as error.
            crashPolicyNone(id);
            service.deploy(id);

            // 1. Deployed: the record says running, and NOTHING has confirmed that
            //    against a daemon -- the badge is a claim about the past, and the column
            //    that dates it is honestly empty.
            assertThat((String) statusOf(id))
                .as("step 1: a fresh deploy stamps running")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            assertThat(observedAtOf(id))
                .as("step 1: and nothing has confirmed it against the runtime yet")
                .isNull();

            // 2. A sweep while the workload really is up CONFIRMS: the status does not
            //    move, and the confirmation is dated.
            InstanceStatusReconciler.Outcome confirmed = reconciler.reconcile(id);
            assertThat(confirmed.verdict())
                .as("step 2: a daemon that agrees confirms rather than corrects")
                .isEqualTo(Verdict.CONFIRMED);
            assertThat((String) statusOf(id))
                .as("step 2: and the status stays running")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            Instant firstConfirmation = observedAtOf(id);
            assertThat(firstConfirmation)
                .as("step 2: the confirmation is stamped, so the badge can date itself")
                .isNotNull();

            // 3. THE DEFECT: the workload's process exits with nobody watching. The
            //    record still claims running; the daemon says otherwise.
            FakeNativeDaemons.daemonOf(hostId)
                .get(FakeNativeDaemons.handleOf(id)).running = false;
            InstanceStatusReconciler.Outcome corrected = reconciler.reconcile(id);
            assertThat(corrected.verdict())
                .as("step 3: a daemon that disagrees corrects the record")
                .isEqualTo(Verdict.CORRECTED);
            assertThat(corrected.observed())
                .as("step 3: on the daemon's own answer, named")
                .isEqualTo(ContainerState.STOPPED);
            assertThat((String) statusOf(id))
                .as("step 3: the stored column now says what is actually true -- error,"
                    + " never plain stopped: an operator stop and an unobserved death"
                    + " must not render as the same pill")
                .isEqualTo(InstanceModel.STATUS_ERROR);

            // 4. The correction is ACCOUNTABLE: the record itself says what stopped it, when, and why nothing
            //    restarted it, so its health never depends on a history that may be pruned.
            Row stopped = Models.get(InstanceModel.class).findById(id);
            assertThat(InstanceModel.stoppageCauseOf(stopped))
                .as("step 4: the unwatched death is stored as the error's cause")
                .isEqualTo(HohenheimActivityAction.WORKLOAD_EXITED);
            assertThat((Instant) stopped.get(InstanceModel.STOPPAGE_AT))
                .as("step 4: with its moment").isNotNull();
            assertThat(InstanceModel.restartWithheldOf(stopped))
                .as("step 4: and its crash policy as why nothing restarted it")
                .isEqualTo(HohenheimActivityAction.RestartWithheld.BY_POLICY);

            // 4b. And the dashboard SEES it: the crashedInstances attention item reads
            //     exactly the status this correction stamped, and links to this record.
            List<AttentionItem> attention = new ArrayList<>();
            InstanceAttention.crashedInstances(attention);
            assertThat(attention)
                .as("step 4b: the crashed workload is a dashboard attention item")
                .anySatisfy(item -> assertThat(item.target().toUrl())
                    .contains("/instances/" + id + "/"));

            // 4c. And it says what happened: the item's detail is that cause's sentence, never a guess from the
            //     status, followed by why nothing restarted it.
            String exited = HohenheimActivityAction.WORKLOAD_EXITED.happened().withArg("subject", "reconcile-crash")
                .resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
            assertThat(attention)
                .as("step 4c: the dashboard item's detail is that cause")
                .anySatisfy(item -> assertThat(item.detail().resolve(LocaleChain.ofTags("en"),
                        Zenit.getMessageResolver()))
                    .contains(exited)
                    .contains("Its crash policy does not restart it"));

            // 5. THE HONESTY RULE, falsified against the very same disagreement: put the
            //    record back to running and make the daemon UNANSWERABLE rather than
            //    negative. The identical sweep must now move nothing at all.
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING)
                .assign(InstanceModel.STATUS_OBSERVED_AT, (Object) null)
                .updateAll();
            FakeNativeDaemons.UNREACHABLE_HANDLES.add(FakeNativeDaemons.handleOf(id));
            InstanceStatusReconciler.Outcome unasked = reconciler.reconcile(id);
            assertThat(unasked.verdict())
                .as("step 5: an unreachable daemon is not evidence of anything")
                .isEqualTo(Verdict.COULD_NOT_ASK);
            assertThat((String) statusOf(id))
                .as("step 5: so the status is NOT downgraded")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            assertThat(observedAtOf(id))
                .as("step 5: and nothing claims the status was confirmed")
                .isNull();

            // 6. FALSIFIED the other way: make the SAME handle answerable again and the
            //    same call corrects it -- so step 5 was about reachability, not about a
            //    sweeper that had simply stopped working.
            FakeNativeDaemons.UNREACHABLE_HANDLES.remove(FakeNativeDaemons.handleOf(id));
            assertThat(reconciler.reconcile(id).verdict())
                .as("step 6: the daemon answers again and the correction lands")
                .isEqualTo(Verdict.CORRECTED);
            assertThat((String) statusOf(id))
                .as("step 6: error again, because the daemon says the workload died")
                .isEqualTo(InstanceModel.STATUS_ERROR);
        });
    }

    /**
     * The OOM kill inside a still-running container is STORED by the sweep, the one fact the
     * status column cannot carry, so the dashboard can name it without asking a daemon.
     */
    @Test
    void anOomKillInsideARunningContainerIsStoredUntilARestartClearsIt() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
            int id = BackupLaneFixture.instanceRecord("reconcile-oom", hostId);
            service.deploy(id);

            // 1. A serving workload: the confirmation stores no kill.
            assertThat(reconciler.reconcile(id).verdict())
                .as("step 1: a serving workload is confirmed")
                .isEqualTo(Verdict.CONFIRMED);
            assertThat(killedAtOf(id))
                .as("step 1: and no kill is stored")
                .isNull();

            // 2. The kernel kills the workload; the container (its entrypoint) lives on,
            //    so the daemon still says RUNNING and the status must not move -- but the
            //    kill is now a stored fact.
            FakeNativeDaemons.daemonOf(hostId)
                .get(FakeNativeDaemons.handleOf(id)).oomKilled = true;
            assertThat(reconciler.reconcile(id).verdict())
                .as("step 2: a running container is still a confirmation")
                .isEqualTo(Verdict.CONFIRMED);
            assertThat((String) statusOf(id))
                .as("step 2: the status keeps saying what the daemon says")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            Instant firstKill = killedAtOf(id);
            assertThat(firstKill)
                .as("step 2: the OOM kill is stored")
                .isNotNull();

            // 3. A later sweep keeps the FIRST moment, so the column says since when.
            assertThat(reconciler.reconcile(id).verdict())
                .as("step 3: confirmed again")
                .isEqualTo(Verdict.CONFIRMED);
            assertThat(killedAtOf(id))
                .as("step 3: the kill keeps its first-observed moment")
                .isEqualTo(firstKill);

            // 4. An unanswering daemon writes nothing: the stored kill neither clears nor moves.
            FakeNativeDaemons.UNREACHABLE_HANDLES.add(FakeNativeDaemons.handleOf(id));
            try {
                assertThat(reconciler.reconcile(id).verdict())
                    .as("step 4: an unreachable daemon is not evidence")
                    .isEqualTo(Verdict.COULD_NOT_ASK);
            } finally {
                FakeNativeDaemons.UNREACHABLE_HANDLES.remove(FakeNativeDaemons.handleOf(id));
            }
            assertThat(killedAtOf(id))
                .as("step 4: so the stored kill stands")
                .isEqualTo(firstKill);

            // 5. A redeploy replaces the workload: the operation's own stamp clears the kill
            //    at once, before any sweep, and the next sweep has nothing to re-observe.
            service.deploy(id);
            assertThat(killedAtOf(id))
                .as("step 5: a deploy clears the stored kill")
                .isNull();
            assertThat(reconciler.reconcile(id).verdict())
                .as("step 5: the restarted workload is confirmed")
                .isEqualTo(Verdict.CONFIRMED);
            assertThat(killedAtOf(id))
                .as("step 5: with no kill stored again")
                .isNull();
        });
    }

    /**
     * The sweep must not fight an operation in flight: a deploy that is between its
     * daemon work and its own outcome write legitimately disagrees with the record.
     */
    @Test
    void aRecordAnOperationIsDrivingRightNowIsLeftAlone() {
        Db.run(datasource, () -> {
            InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
            int id = BackupLaneFixture.instanceRecord("reconcile-inflight", hostId);
            // A workload that opted out of the restart default: its unobserved death must read as error.
            crashPolicyNone(id);
            new InstanceService().deploy(id);

            // 1. The record claims running and the daemon agrees, as after any deploy.
            assertThat((String) statusOf(id))
                .as("step 1: deployed and stamped running")
                .isEqualTo(InstanceModel.STATUS_RUNNING);

            // 2. Deploy again, and sweep from INSIDE the window between the daemon work
            //    and the fenced outcome write -- with the workload made to look dead, so
            //    the sweep has every reason to "correct" it. This is the real shape of
            //    the race: a deploy replacing a container takes as long as an image pull,
            //    and the record carries its PREVIOUS status the whole time.
            InstanceStatusReconciler.Outcome[] midDeploy = new InstanceStatusReconciler.Outcome[1];
            InstanceService driving = new InstanceService(HostLeases.production(), () -> {
                FakeNativeDaemons.daemonOf(hostId)
                    .get(FakeNativeDaemons.handleOf(id)).running = false;
                midDeploy[0] = reconciler.reconcile(id);
            });
            driving.deploy(id);

            assertThat(midDeploy[0].verdict())
                .as("step 2: a record this controller is mid-operation on is skipped")
                .isEqualTo(Verdict.SKIPPED);
            assertThat((String) statusOf(id))
                .as("step 2: and the deploy's own outcome write is what stands")
                .isEqualTo(InstanceModel.STATUS_RUNNING);

            // 3. FALSIFIED: the deploy is over, nothing is in flight, and the SAME
            //    disagreement is now corrected -- so step 2 was the in-flight mark and
            //    not a sweeper that never corrects anything.
            assertThat(reconciler.reconcile(id).verdict())
                .as("step 3: once the operation is done the same state is corrected")
                .isEqualTo(Verdict.CORRECTED);
            assertThat((String) statusOf(id))
                .as("step 3: to the crash shape the daemon's answer implies")
                .isEqualTo(InstanceModel.STATUS_ERROR);

            // 4. A PROTECTED status (a capture or restore holding the record) is never
            //    swept: it is another operation's to settle, and overwriting it would
            //    un-protect the very thing it guards.
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_CAPTURING)
                .updateAll();
            assertThat(reconciler.reconcile(id).verdict())
                .as("step 4: a capturing record is left to the capture")
                .isEqualTo(Verdict.SKIPPED);
            assertThat((String) statusOf(id))
                .as("step 4: with its protected status intact")
                .isEqualTo(InstanceModel.STATUS_CAPTURING);

            // 5. And a record whose template install has not finished: the deploy lane
            //    itself refuses there, so the sweep must not stamp over the lifecycle.
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING)
                .assign(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_INSTALLING)
                .updateAll();
            assertThat(reconciler.reconcile(id).verdict())
                .as("step 5: a mid-install record is skipped")
                .isEqualTo(Verdict.SKIPPED);
            assertThat((String) statusOf(id))
                .as("step 5: and keeps the status the install lane will settle")
                .isEqualTo(InstanceModel.STATUS_RUNNING);

            // 6. FALSIFIED: settle the install and the identical sweep corrects, so step
            //    5 was the install lifecycle and nothing else about this record.
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_INSTALLED)
                .updateAll();
            assertThat(reconciler.reconcile(id).verdict())
                .as("step 6: an installed record is reconciled normally")
                .isEqualTo(Verdict.CORRECTED);
        });
    }

    /**
     * The restart half: an UNWATCHED workload under {@code crash_policy restart} comes
     * back from an unobserved death (which is also what recovers it after a host
     * reboot), and a crash LOOP suspends the restarts with a named error instead of
     * spinning the daemon forever.
     */
    @Test
    void aCrashedWorkloadWithRestartPolicyComesBackUntilItFlaps() {
        Db.run(datasource, () -> {
            InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
            int id = BackupLaneFixture.instanceRecord("reconcile-restart", hostId);
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART)
                .updateAll();
            new InstanceService().deploy(id);

            Duration before = Now.offset();
            try {
                exerciseCrashPolicy(reconciler, id, before);
            } finally {
                Now.setOffset(before);
            }
        });
    }

    private static void exerciseCrashPolicy(InstanceStatusReconciler reconciler, int id, Duration before) {
        // 1-3. AP438 exited after about 70 seconds, first observable at each two-minute sweep.
        String handle = FakeNativeDaemons.handleOf(id);
        assertThat(startsOf(List.of(id))).as("initial deploy alone").containsExactly(handle);
        for (int death = 1; death <= 3; death++) {
            Now.setOffset(before.plusMinutes(2L * death));
            FakeNativeDaemons.daemonOf(hostId).get(handle).running = false;
            assertThat(reconciler.reconcile(id).verdict()).as("step %s: due for a restart decision", death)
                .isEqualTo(Verdict.DUE);
            if (death < 3) {
                awaitRedeployed(id, "step " + death + ": restart policy brings the workload back");
                assertThat(startsOf(List.of(id))).as("step %s: exactly one start per crash", death)
                    .hasSize(1 + death);
            }
        }
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 3: settled").isTrue();
        assertThat(statusOf(id)).as("step 3: automatic restarts suspended").isEqualTo(InstanceModel.STATUS_ERROR);
        Row looped = Models.get(InstanceModel.class).findById(id);
        assertThat(InstanceModel.stoppageCauseOf(looped)).as("step 3: the crash loop is the stored cause")
            .isEqualTo(HohenheimActivityAction.WORKLOAD_CRASH_LOOPED);
        assertThat(InstanceModel.restartWithheldOf(looped)).as("step 3: the suspension is named")
            .isEqualTo(HohenheimActivityAction.RestartWithheld.BY_CRASH_LOOP);
        assertThat(startsOf(List.of(id))).as("step 3: initial deploy plus exactly two automatic starts")
            .containsExactly(handle, handle, handle);
        assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, id, TenantConduits.operator())
            .get(InstanceModel.STATUS.getName())).as("step 3: why restarts stopped and how to resume")
            .contains("Crash-loop protection", "deploy or restart");

        // 4. A later sweep does not rearm the loop. A person's start does.
        Now.setOffset(before.plusMinutes(8));
        assertThat(reconciler.reconcile(id).observed()).as("step 4: still down").isEqualTo(ContainerState.STOPPED);
        assertThat(statusOf(id)).isEqualTo(InstanceModel.STATUS_ERROR);
        assertThat(startsOf(List.of(id))).as("step 4: still suspended before manual start").hasSize(3);
        new InstanceService().start(id, DeployTrigger.MANUAL);
        assertThat(startsOf(List.of(id))).as("step 4: the manual start alone").hasSize(4);

        // 5. Two deaths, then six minutes of sustained operation. The next death is inside the
        //    ten-minute guard but starts a fresh episode, not a third consecutive crash.
        for (int minute : List.of(10, 12, 20)) {
            Now.setOffset(before.plusMinutes(minute));
            FakeNativeDaemons.daemonOf(hostId).get(handle).running = false;
            reconciler.reconcile(id);
            awaitRedeployed(id, "step 5: recovered at minute " + minute);
            if (minute == 12) {
                for (int healthy = 12; healthy <= 18; healthy += 2) {
                    Now.setOffset(before.plusMinutes(healthy));
                    assertThat(reconciler.reconcile(id).verdict()).isEqualTo(Verdict.CONFIRMED);
                }
            }
        }
        assertThat(startsOf(List.of(id))).as("step 5: one restart per death").hasSize(7);

        // 6. The app restored from the trash has both automatic attempts, even on the same record id.
        InstanceService service = new InstanceService();
        service.destroy(id);
        InstanceModel.SOFT_DELETE.restore(StoredRows.byId(Models.get(InstanceModel.class), id));
        service.start(id, DeployTrigger.MANUAL);
        for (int death = 1; death <= 2; death++) {
            FakeNativeDaemons.daemonOf(hostId).get(handle).running = false;
            assertThat(reconciler.reconcile(id).verdict()).isEqualTo(Verdict.DUE);
            awaitRedeployed(id, "step 6: death " + death + " after restore");
        }
        assertThat(startsOf(List.of(id))).hasSize(10);
    }

    /** A running guest and a failed operation are independent facts on the same record. */
    @Test
    void runningAfterFailureIsAnObservationOnlyOfTheOwnedGuest() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceStatusReconciler reconciler = new InstanceStatusReconciler(service);
            int id = BackupLaneFixture.instanceRecord("reconcile-running-error", hostId);
            service.deploy(id);
            String handle = FakeNativeDaemons.handleOf(id);
            FakeNativeDaemons.FakeWorkload guest = FakeNativeDaemons.daemonOf(hostId).get(handle);

            // 1. The host still runs the guest after a failed operation. The periodic sweep sees both facts.
            InstanceModel.withStoppage(Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_ERROR),
                    HohenheimActivityAction.WORKLOAD_START_FAILED, "guest did not answer")
                .bypassBehaviours().updateAll();
            Row failed = Models.get(InstanceModel.class).findById(id);
            int probes = guest.probes;
            assertThat(reconciler.sweep()).as("step 1: the error is observed, not corrected")
                .contains(new InstanceStatusReconciler.Outcome(id, Verdict.OBSERVED,
                    InstanceModel.STATUS_ERROR, ContainerState.RUNNING));
            assertThat(guest.probes).as("step 1: the error sweep never execs inside the guest").isEqualTo(probes);
            assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, id, TenantConduits.operator())
                .get(InstanceModel.STATUS.getName())).as("step 1: the read keeps the failure")
                .contains("host reports it running", "could not be started", "guest did not answer")
                .doesNotContain("never got to run");
            List<AttentionItem> attention = new ArrayList<>();
            InstanceAttention.crashedInstances(attention);
            assertThat(attention).anySatisfy(item -> {
                assertThat(item.target().toUrl()).contains("/instances/" + id + "/");
                assertThat(item.detail().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                    .contains("de app draait", "uitrol");
            });

            // 2. Reading it clears nothing: the failure stays on the record beside the observation.
            Row after = Models.get(InstanceModel.class).findById(id);
            assertThat(InstanceModel.stoppageCauseOf(after)).isEqualTo(HohenheimActivityAction.WORKLOAD_START_FAILED);
            assertThat((Instant) after.get(InstanceModel.STOPPAGE_AT))
                .isEqualTo((Instant) failed.get(InstanceModel.STOPPAGE_AT));

            // 3. A lost answer withdraws the observation. A stranger running under the name cannot restore it.
            FakeNativeDaemons.UNREACHABLE_HANDLES.add(handle);
            try {
                assertThat(reconciler.reconcile(id).verdict()).isEqualTo(Verdict.COULD_NOT_ASK);
                assertThat(InstanceStatusReconciler.runningAfterError(after)).isFalse();
            } finally {
                FakeNativeDaemons.UNREACHABLE_HANDLES.remove(handle);
            }
            String owner = guest.ownerId;
            try {
                guest.ownerId = "someone-else";
                assertThat(reconciler.reconcile(id).verdict()).isEqualTo(Verdict.COULD_NOT_ASK);
                assertThat(InstanceStatusReconciler.runningAfterError(after)).isFalse();
            } finally {
                guest.ownerId = owner;
            }

            // 4. The owned guest now really is down. Its original failure survives, without any automatic start.
            guest.running = false;
            assertThat(reconciler.reconcile(id).observed()).isEqualTo(ContainerState.STOPPED);
            assertThat(statusOf(id)).isEqualTo(InstanceModel.STATUS_ERROR);
            assertThat((String) Models.get(InstanceModel.class).findById(id).get(InstanceModel.STOPPAGE_DETAIL))
                .isEqualTo("guest did not answer");
            assertThat(startsOf(List.of(id))).containsExactly(handle);

            // 5. Even a failed installation can leave a guest running. Seeing it never admits a start.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_FAILED).bypassBehaviours().updateAll();
            guest.running = true;
            assertThat(reconciler.reconcile(id).verdict()).isEqualTo(Verdict.OBSERVED);
            Row installation = Models.get(InstanceModel.class).findById(id);
            assertThat(InstanceStatusReconciler.runningAfterError(installation)).isTrue();
            assertThat((String) installation.get(InstanceModel.INSTALL_STATE)).isEqualTo(InstanceModel.INSTALL_FAILED);
            guest.running = false;
            assertThat(reconciler.reconcile(id).observed()).isEqualTo(ContainerState.STOPPED);
            assertThat(InstanceStatusReconciler.runningAfterError(installation)).isFalse();
            assertThat(catchThrowable(() -> service.start(id, DeployTrigger.MANUAL)))
                .isInstanceOfSatisfying(Violations.class, violations -> assertThat(violations.all())
                    .extracting(violation -> violation.message().key()).containsExactly("install_incomplete"));
            assertThat(startsOf(List.of(id))).containsExactly(handle);

            // 6. A person's Start on a running guest whose record says error is never refused for Hohenheim's doubt:
            //    the start runs and the record reads running again (the owner's rule after the 2026-12-12 audit).
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_INSTALLED).bypassBehaviours().updateAll();
            guest.running = true;
            assertThat(service.unlessAlready(id, InstanceModel.STATUS_RUNNING,
                () -> service.start(id, DeployTrigger.MANUAL))).as("step 6: THE ASSERTION, the start ran").isTrue();
            assertThat(statusOf(id)).as("step 6: the record reads running").isEqualTo(InstanceModel.STATUS_RUNNING);
        });
    }

    /**
     * The host-reboot case for {@code crash_policy restart}: while the host is down the sweep cannot ask and moves
     * nothing, and once it answers again the workload the reboot stopped is corrected and redeployed, never left
     * in {@code error}; after a Hohenheim start it reads coming back only until that start judged it, whose own run no
     * other start's boot run stands in for, and its read names its address. Devbox (2026-09-27) stayed down because its
     * policy was {@code none} at the time.
     *
     * AIDEV-NOTE: steps 7 and 8 run the task service and opt the reconcile task in (a test lane holds every type), so
     * its two-minute tick may run there too; they read through the task service's own runs.
     */
    @Test
    void aRestartPolicyWorkloadComesBackOnceItsRebootedHostAnswersAgain() {
        Db.run(datasource, () -> {
            InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
            int id = BackupLaneFixture.instanceRecord("reconcile-reboot", hostId);
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART)
                .updateAll();
            new InstanceService().deploy(id);
            String handle = FakeNativeDaemons.handleOf(id);

            // 1. The host goes down: the reboot stops the workload, and the daemon cannot be asked meanwhile. The
            //    sweep moves nothing and restarts nothing.
            FakeNativeDaemons.daemonOf(hostId).get(handle).running = false;
            FakeNativeDaemons.UNREACHABLE_HANDLES.add(handle);
            try {
                assertThat(reconciler.reconcile(id).verdict())
                    .as("step 1: a host that is down is not asked")
                    .isEqualTo(Verdict.COULD_NOT_ASK);
                assertThat(statusOf(id))
                    .as("step 1: and the record still claims running")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);
            } finally {
                FakeNativeDaemons.UNREACHABLE_HANDLES.remove(handle);
            }

            // 2. The host is back and its daemon reports the workload stopped: the sweep corrects the record and the
            //    restart policy redeploys it.
            InstanceStatusReconciler.Outcome back = reconciler.reconcile(id);
            assertThat(back.verdict())
                .as("step 2: the answering host's stopped workload is due")
                .isEqualTo(Verdict.DUE);
            assertThat(back.observed())
                .as("step 2: on the daemon's own answer")
                .isEqualTo(ContainerState.STOPPED);
            awaitRedeployed(id, "step 2: crash policy restart brings the workload back after the reboot");
            assertThat(FakeNativeDaemons.daemonOf(hostId).get(handle).running)
                .as("step 2: the daemon runs the workload again")
                .isTrue();

            // 3. The restart is no crash: no stoppage is stored, so nothing reads it as an error.
            assertThat(InstanceModel.stoppageCauseOf(Models.get(InstanceModel.class).findById(id)))
                .as("step 3: a restarted workload stores no exit cause")
                .isNull();

            // 4. (R12/R13 P11) After a controller start every word the record holds is an earlier process's: until
            //    this sweep judged it, its read says it is coming back, never running. Red on fee07841a: the read said
            //    the stored "running" for about 25 s while no container existed.
            Instant before = Instant.parse("2020-01-01T00:00:00Z");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.STATUS_OBSERVED_AT, before).assign(InstanceModel.UPDATED_AT, before)
                .assign(InstanceModel.STARTED_AT, before).updateAll();
            assertThat(InstanceStatusReconciler.comingBack(Models.get(InstanceModel.class).findById(id)))
                .as("step 4: not judged since this controller started").isTrue();
            assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, id, TenantConduits.operator())
                .get(InstanceModel.STATUS.getName()))
                .as("step 4: THE ASSERTION, its read says it is coming back, in words")
                .startsWith("coming back").doesNotContain(InstanceModel.STATUS_RUNNING);

            // 5. The sweep judges it: the daemon answers running, and the read says running again.
            assertThat(reconciler.reconcile(id).verdict()).as("step 5: confirmed").isEqualTo(Verdict.CONFIRMED);
            assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, id, TenantConduits.operator())
                .get(InstanceModel.STATUS.getName())).as("step 5: judged, it reads running")
                .isEqualTo(InstanceModel.STATUS_RUNNING);

            // 6. That sweep is the first thing after a start, not the next two-minute tick. Red on fee07841a: a
            //    fallback cron only.
            assertThat(new ReconcileInstanceStatus().schedules()).extracting(ScheduleDeclaration::kind)
                .as("step 6: THE ASSERTION, it fires at boot").contains(ScheduleKind.BOOT_AND_CRON);

            // 7. A deploy starts Hohenheim twice within seconds (daystrom 2026-12-05: 21:35:37 and 21:35:58), so the
            //    second start's boot run falls in the task service's shared boot window and is left out: the app,
            //    unjudged by this start, stays coming back. Red before W2: until the next two-minute tick. The task
            //    service runs here as a start's does (a test lane holds every type until it is opted in; the opt-in
            //    fires its own boot run, settled first).
            boolean ours = !TaskRuntime.isRunning();
            TaskService tasks = TaskRuntime.start(datasource);
            AutoCloseable optedIn = tasks.isPaused(ReconcileInstanceStatus.ID)
                ? TaskRuntime.optIn(ReconcileInstanceStatus.ID) : () -> { };
            try {
                assertThat(tasks.awaitIdle(Duration.ofSeconds(30))).as("step 7: the opt-in's run settled").isTrue();
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.STATUS_OBSERVED_AT, before).assign(InstanceModel.UPDATED_AT, before)
                    .assign(InstanceModel.STARTED_AT, before).updateAll();
                TaskSchedule schedule = tasks.schedulesForType(ReconcileInstanceStatus.ID.toString()).getFirst();
                tasks.taskModel().find().where(SystemTaskModel.ID.eq(schedule.scheduleRow().get(SystemTaskModel.ID)))
                    .assign(SystemTaskModel.LAST_BOOT_FIRED_AT, Now.instant()).updateAll();
                schedule.fireBootNow();
                assertThat(tasks.awaitIdle(Duration.ofSeconds(30))).as("step 7: the tasks settle").isTrue();
                assertThat(InstanceStatusReconciler.comingBack(Models.get(InstanceModel.class).findById(id)))
                    .as("step 7: the shared boot run was left out").isTrue();

                // 8. This start asks its own judgement (its instance recovery, ServerMain): it runs whatever the boot
                //    window says, and the app that never stopped reads running in seconds. STARTED, or RUNNING when
                //    the two-minute tick happened to start one this joins.
                assertThat(ReconcileInstanceStatus.askAfterStart()).as("step 8: this start's own run")
                    .isIn(TaskStart.STARTED, TaskStart.RUNNING);
                assertThat(tasks.awaitIdle(Duration.ofSeconds(30))).as("step 8: the run ended").isTrue();
                assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, id, TenantConduits.operator())
                    .get(InstanceModel.STATUS.getName())).as("step 8: THE ASSERTION, it reads running")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);

                // 8b. Its run cannot be written at first (daystrom 2026-12-30, right after a reboot): the innermost
                //     reason is said, and the judgement is owed, never left to the two-minute tick.
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.STATUS_OBSERVED_AT, before).assign(InstanceModel.UPDATED_AT, before)
                    .assign(InstanceModel.STARTED_AT, before).updateAll();
                List<String> owed = new CopyOnWriteArrayList<>();
                BlastLog.LogSink sink = BlastLog.getLogSink();
                BlastLog.setLogSink(new BlastLog.LogSink() {
                    @Override
                    public void log(Object[] args) { }

                    @Override
                    public void slog(String event, Map<String, Object> data) {
                        if (event.equals("tasks.start_owed")) {
                            owed.add(data.get("task_type") + " " + data.get("reason"));
                        }
                    }
                });
                datasource.rawUpdate("CREATE TRIGGER refuse_judgement BEFORE INSERT ON system_task_history"
                    + " WHEN NEW.task_type = '" + ReconcileInstanceStatus.ID + "'"
                    + " BEGIN SELECT RAISE(ABORT, 'not a row now'); END");
                try {
                    assertThat(ReconcileInstanceStatus.askAfterStart()).as("step 8b: none runs yet")
                        .isEqualTo(TaskStart.UNAVAILABLE);
                    assertThat(owed).as("step 8b: why").isNotEmpty().first().asString()
                        .startsWith(ReconcileInstanceStatus.ID.toString()).contains("not a row now");
                } finally {
                    datasource.rawUpdate("DROP TRIGGER refuse_judgement");
                    BlastLog.setLogSink(sink);
                }
                Poll.until("step 8b: THE ASSERTION, judged within seconds", Duration.ofSeconds(15),
                    () -> !InstanceStatusReconciler.comingBack(Models.get(InstanceModel.class).findById(id)));
                assertThat(tasks.awaitIdle(Duration.ofSeconds(30))).as("step 8b: the run ended").isTrue();
            } finally {
                try {
                    optedIn.close();
                } catch (Exception unclosed) {
                    throw new IllegalStateException(unclosed);
                }
                if (ours) {
                    TaskRuntime.stop();
                }
            }

            // 9. Its read names its address as its server knows it (a lease of its network: AP438 on lambik had no
            //    guest agent), the read its page's Network card makes (GuestAddresses). Red before W2: no address.
            FakeNativeDaemons.GUEST_INTERFACES.put(handle, List.of(new GuestAddressSupport.GuestInterface("eth0",
                "incusbr0", List.of("10.151.239.212"), true)));
            try {
                assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, id, TenantConduits.operator())
                    .get(InstanceOperationHandlers.ADDRESSES_LINE)).as("step 9: THE ASSERTION, its address")
                    .isEqualTo("eth0 on incusbr0: 10.151.239.212");
            } finally {
                FakeNativeDaemons.GUEST_INTERFACES.remove(handle);
            }

            // 10. A running guest whose own system reports nothing (no guest agent answers: AP18 on Gobelijn, a Windows
            //     guest on the local network, spun a core for hours) and holds no address says exactly that, and where
            //     to look: running, no address, its console's screen. Red before W1: "No address reported yet".
            FakeNativeDaemons.GUEST_INTERFACES.put(handle, List.of(new GuestAddressSupport.GuestInterface("eth0",
                "br-lan", List.of(), true)));
            FakeNativeDaemons.SILENT_GUESTS.add(handle);
            try {
                Map<String, String> read = McpCalls.readLines(InstanceModel.MODEL_ID, id, TenantConduits.operator());
                assertThat(read.get(InstanceModel.STATUS.getName())).as("step 10: it runs")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);
                assertThat(read.get(InstanceOperationHandlers.ADDRESSES_LINE)).as("step 10: THE ASSERTION, its system"
                    + " reports nothing").isEqualTo("Its system reports nothing to its server (no guest agent"
                    + " answers), so no address is reported and whether it started is not known; the screen of its"
                    + " console shows what it does");
            } finally {
                FakeNativeDaemons.GUEST_INTERFACES.remove(handle);
                FakeNativeDaemons.SILENT_GUESTS.remove(handle);
            }
        });
    }

    /**
     * An app that went down by itself comes back in the container it has, whatever became of its image: a sweep never
     * builds or pulls, and a person's Start or Restart keeps its image and says so (Robbedoes 2026-12-21: two sites
     * whose base image had a new version that could not be built stayed down).
     */
    @Test
    void anAppThatWentDownComesBackInTheContainerItHas() throws Exception {
        Duration before = Now.offset();
        try (FakeApps apps = FakeApps.install(datasource)) {
            apps.daemon().installContainerKind();
            Db.run(datasource, () -> comesBackInItsContainer(apps.daemon()));
        } finally {
            Now.setOffset(before);
        }
    }

    private static void comesBackInItsContainer(FakeDockerDaemon daemon) {
        InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
        InstanceService service = new InstanceService();
        String former = "hohenheim/comeback-base:1";
        String unbuildable = "hohenheim/comeback-base:2";
        // The same image as its daemon knows it, which a container made again from the image it has is made of.
        String own = FakeDockerDaemon.digestOf(former);
        try {
            new DockerClient(daemon).ensureImage(former, null);
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        Row base = Models.get(RuntimeImageModel.class).createEmptyRow();
        base.set(RuntimeImageModel.NAME, "comeback-base");
        base.set(RuntimeImageModel.DOCKER_IMAGE, former);
        base.set(RuntimeImageModel.BUILTIN, true);
        base.set(RuntimeImageModel.ENABLED, true);
        Models.get(RuntimeImageModel.class).save(base);
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, "comeback-app");
        app.set(InstanceModel.KIND, DockerContainerKind.ID.toString());
        app.set(InstanceModel.HOST_ID, HostModel.localHostId());
        app.set(InstanceModel.SETTINGS, comebackSettings("1", 512));
        app.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART);
        Models.get(InstanceModel.class).save(app);
        int id = app.get(InstanceModel.ID);
        String handle = FakeDockerDaemon.handleOf(id);
        service.deploy(id);
        // Its first container left its host port to the daemon; made once more, it asks for the port it holds.
        service.restart(id);
        String made = "create:" + handle;
        assertThat(daemon.callCount(made)).as("anchor: made twice").isEqualTo(2);

        // 1. Its base image gets a new version nobody can build, and it dies: the sweep starts the container it has.
        //    Red on 536bfd3b1: the restart built the image first, was refused, and the app stayed down in error.
        Models.get(RuntimeImageModel.class).find().where(RuntimeImageModel.ID.eq(base.get(RuntimeImageModel.ID)))
            .assign(RuntimeImageModel.DOCKER_IMAGE, unbuildable).bypassBehaviours().updateAll();
        storeSettings(id, comebackSettings("2", 512));
        daemon.killWorkload(handle);
        assertThat(reconciler.reconcile(id).verdict()).as("step 1: due").isEqualTo(Verdict.DUE);
        awaitRedeployed(id, "step 1: THE ASSERTION, it runs again");
        assertThat(daemon.isRunning(handle)).as("step 1: its daemon runs it").isTrue();
        assertThat(daemon.callCount(made)).as("step 1: in the container it had, not a new one").isEqualTo(2);
        assertThat(daemon.imageOf(handle)).as("step 1: on the image it had").isEqualTo(former);

        // 2. Its memory limit was lowered while it was down: the container that starts holds the lower one, on the
        //    image it had. A value of its environment changed since (a database's new password) is taken the same way.
        daemon.killWorkload(handle);
        storeSettings(id, comebackSettings("2", 256));
        reconciler.reconcile(id);
        awaitRedeployed(id, "step 2: it runs again");
        assertThat(daemon.memoryLimitOf(handle)).as("step 2: THE ASSERTION, the lowered limit holds")
            .isEqualTo(256L * 1024 * 1024);
        assertThat(daemon.imageOf(handle)).as("step 2: made again from the image it had").isEqualTo(own);
        Now.setOffset(Now.offset().plusMinutes(30));
        new InstanceVariables().setValue(id, null, "DATABASE_PASSWORD", InstanceVariableModel.KIND_SECRET, "renewed");
        daemon.killWorkload(handle);
        reconciler.reconcile(id);
        awaitRedeployed(id, "step 2: it runs again");
        assertThat(daemon.envOf(handle)).as("step 2: with the password as it is now")
            .containsEntry("DATABASE_PASSWORD", "renewed");
        assertThat(daemon.imageOf(handle)).as("step 2: and still on the image it had").isEqualTo(own);

        // 3. An operator's stop is no death: no sweep brings it back.
        service.stop(id);
        int starts = daemon.callCount("start:" + handle);
        assertThat(reconciler.reconcile(id).verdict()).as("step 3: left alone").isEqualTo(Verdict.SKIPPED);
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).isTrue();
        assertThat(daemon.callCount("start:" + handle)).as("step 3: nothing started it").isEqualTo(starts);

        // 4. A person's Start keeps the image it has too, and says that the changed one waits for a deploy; so does a
        //    Restart. Red on 536bfd3b1: refused, the app down.
        List<Microcopy> told = OperationTold.around(() -> {
            service.start(id, DeployTrigger.MANUAL);
            return null;
        }).told();
        assertThat(statusOf(id)).as("step 4: it runs").isEqualTo(InstanceModel.STATUS_RUNNING);
        assertThat(daemon.imageOf(handle)).as("step 4: on the image it had").isEqualTo(own);
        assertThat(told).as("step 4: THE ASSERTION, and the person reads that its image was not taken up")
            .extracting(Microcopy::key).containsExactly("container_kept_its_image");
        service.restart(id, DeployTrigger.MANUAL);
        assertThat(daemon.imageOf(handle)).as("step 4: restarted on it").isEqualTo(own);

        // 5. A deploy asks for the new image itself: refused, and the app goes on running.
        int containers = daemon.callCount(made);
        assertThatThrownBy(() -> service.deploy(id)).as("step 5: refused").isInstanceOf(RuntimeException.class);
        assertThat(daemon.callCount(made)).as("step 5: no container was made for it").isEqualTo(containers);
        assertThat(daemon.imageOf(handle)).as("step 5: it keeps the image it had").isEqualTo(own);
        assertThat(daemon.isRunning(handle)).as("step 5: it still runs").isTrue();
        assertThat(statusOf(id)).as("step 5: and reads so").isEqualTo(InstanceModel.STATUS_RUNNING);
    }

    private static Map<String, Object> comebackSettings(String tag, int memoryMb) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "hohenheim/comeback-base");
        settings.put("tag", tag);
        settings.put("container_port", 8080);
        settings.put(InstanceKindFields.MEMORY_LIMIT_MB, memoryMb);
        return settings;
    }

    /** A change saved while the app is down, reaching no running workload. */
    private static void storeSettings(int id, Map<String, Object> settings) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.SETTINGS, settings).bypassBehaviours().updateAll();
    }

    /**
     * A refused automatic restart is not the end of it: a sweep tries again until the app is back, on one alert, and a
     * restart cut off by Hohenheim's own stop was never refused (Robbedoes 2026-12-21: a site stayed in error all
     * evening after an update of Hohenheim cut its restart off).
     */
    @Test
    void aRefusedRestartIsTriedAgainAndOneCutOffByAStopIsNoRefusal() {
        Db.run(datasource, () -> {
            InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
            UUID admin = ApiSupport.user("comeback-admin-" + UUID.randomUUID() + "@hohenheim.local", "Comeback Admin");
            GrantService.createDirectGrant(GrantSubjectType.USER, admin, HohenheimSources.ADMIN_ACCESS.value(), true);
            int id = BackupLaneFixture.instanceRecord("reconcile-refused", hostId);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART).updateAll();
            new InstanceService().deploy(id);
            String handle = FakeNativeDaemons.handleOf(id);
            Duration before = Now.offset();
            try {
                // 1. It dies and its restart is refused: error, with that cause, and one alert.
                refuseRestart(reconciler, id, handle);
                Row refused = Models.get(InstanceModel.class).findById(id);
                assertThat(InstanceModel.stoppageCauseOf(refused)).as("step 1: the refused restart is its cause")
                    .isEqualTo(HohenheimActivityAction.WORKLOAD_RESTART_REFUSED);
                assertThat(restartAlertsOf(id)).as("step 1: one alert").isEqualTo(1);
                int lines = historyLinesOf(id);

                // 2. The next sweep tries again and is refused again: no news. Red on 536bfd3b1: never tried again.
                Now.setOffset(before.plusMinutes(2));
                refuseRestart(reconciler, id, handle);
                Row again = Models.get(InstanceModel.class).findById(id);
                assertThat(InstanceModel.stoppageCauseOf(again)).as("step 2: still the refused restart")
                    .isEqualTo(HohenheimActivityAction.WORKLOAD_RESTART_REFUSED);
                assertThat((Instant) again.get(InstanceModel.STOPPAGE_AT)).as("step 2: down since the same moment")
                    .isEqualTo(refused.get(InstanceModel.STOPPAGE_AT));
                assertThat(restartAlertsOf(id)).as("step 2: no second alert").isEqualTo(1);
                assertThat(historyLinesOf(id)).as("step 2: no history line").isEqualTo(lines);

                // 3. The tries are spaced: a sweep that comes sooner leaves it. When one is due it starts, and runs.
                assertThat(reconciler.reconcile(id).verdict()).as("step 3: not due yet").isEqualTo(Verdict.OBSERVED);
                Now.setOffset(before.plusMinutes(5));
                assertThat(reconciler.reconcile(id).verdict()).as("step 3: due").isEqualTo(Verdict.DUE);
                awaitRedeployed(id, "step 3: THE ASSERTION, the app is back");
                assertThat(InstanceModel.stoppageCauseOf(Models.get(InstanceModel.class).findById(id)))
                    .as("step 3: nothing is wrong with it").isNull();
                assertThat(restartAlertsOf(id)).as("step 3: one alert in all").isEqualTo(1);

                // 4. Refused again, and its server brought it up itself since: it runs, so it reads running.
                Now.setOffset(before.plusMinutes(30));
                refuseRestart(reconciler, id, handle);
                FakeNativeDaemons.daemonOf(hostId).get(handle).running = true;
                assertThat(reconciler.reconcile(id).verdict()).as("step 4: settled").isEqualTo(Verdict.CORRECTED);
                assertThat(statusOf(id)).as("step 4: THE ASSERTION, it reads running")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);
                int alerts = restartAlertsOf(id);

                // 5. Hohenheim stops in the middle of the next restart, whose start fails for it: no refusal, no
                //    alert, and the record goes on claiming its workload. Red on 536bfd3b1: error, and an alert.
                Now.setOffset(before.plusMinutes(60));
                FakeNativeDaemons.daemonOf(hostId).get(handle).running = false;
                FakeNativeDaemons.FAIL_NEXT_START.set(new IOException("the call was cut off"));
                AppTurns.takeWhileStopping(reconciler, id, FakeNativeDaemons.DURING_START::set,
                    turn -> Db.run(datasource, turn::run));
                assertThat(statusOf(id)).as("step 5: THE ASSERTION, no error").isEqualTo(InstanceModel.STATUS_RUNNING);
                assertThat(restartAlertsOf(id)).as("step 5: no alert").isEqualTo(alerts);

                // 6. The next Hohenheim's first sweep finds it down and brings it back.
                assertThat(new InstanceStatusReconciler().reconcile(id).verdict()).as("step 6: due")
                    .isEqualTo(Verdict.DUE);
                awaitRedeployed(id, "step 6: the app is back");
            } finally {
                Now.setOffset(before);
                FakeNativeDaemons.FAIL_NEXT_START.set(null);
                FakeNativeDaemons.DURING_START.set(null);
            }
        });
    }

    /**
     * An app never starts while the file system its folder was made on is not at its place: it waits in words, no start
     * tried, whatever else lies there, and starts by itself once its data is back (Robbedoes 2026-12-29: its volume
     * root is an image file a boot may mount after Hohenheim starts). A person who put the data
     * on another disk says so.
     */
    @Test
    void anAppWaitsForTheFileSystemItsFolderWasMadeOn() throws Exception {
        FakeHostVolumes.install();
        try {
            Db.run(datasource, InstanceStatusReconcileTest::waitsForItsData);
        } finally {
            FakeNativeDaemons.FAIL_NEXT_START.set(null);
            FakeHostVolumes.UNMOUNTED.clear();
            FakeHostVolumes.FILE_SYSTEMS.clear();
            FakeHostVolumes.CLOSED.clear();
            FakeHostVolumes.AWAY.clear();
            FakeHostVolumes.uninstall();
            Db.run(datasource, () -> forgetIdentity(null));
        }
    }

    private static void waitsForItsData() {
        InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
        Row server = Models.get(HostModel.class).findById(hostId);
        StorageAreas.Area area = StorageAreas.first(server);
        String root = area.root();
        int id = BackupLaneFixture.instanceRecord("reconcile-data", hostId);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART).updateAll();
        InstanceVolumes.declare(id, "data", "/data", null, false);
        InstanceService service = new InstanceService();
        service.deploy(id);
        StorageAreas.operations(server, area).create(InstanceVolumes.pathOn(area, id, "data"));
        Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(id))
            .assign(InstanceVolumeModel.FILLED_AT, Now.instant()).updateAll();
        String handle = FakeNativeDaemons.handleOf(id);

        // 1. An older install kept no identity: the next look records the file system its folder is seen in.
        assertThat(identity(area)).as("step 1: none yet").isNull();
        AreaData.watch();
        String known = "btrfs volumes-of-" + server.get(HostModel.NAME) + " " + root;
        assertThat(identity(area)).as("step 1: THE ASSERTION, recorded as seen").isEqualTo(known);

        // 2. The machine came up without the mount: the app waits, no start tried, and its record says why.
        FakeHostVolumes.UNMOUNTED.add(root);
        FakeNativeDaemons.daemonOf(hostId).get(handle).running = false;
        FakeNativeDaemons.FAIL_NEXT_START.set(new IOException("started without its data"));
        assertThat(reconciler.reconcile(id).verdict()).as("step 2: it is to come back").isEqualTo(Verdict.DUE);
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 2: decided").isTrue();
        assertThat(FakeNativeDaemons.FAIL_NEXT_START.get()).as("step 2: THE ASSERTION, no start was tried").isNotNull();
        assertThat(InstanceModel.stoppageCauseOf(Models.get(InstanceModel.class).findById(id)))
            .as("step 2: refused, no crash").isEqualTo(HohenheimActivityAction.WORKLOAD_RESTART_REFUSED);
        assertThatThrownBy(() -> service.start(id, DeployTrigger.SYSTEM)).as("step 2: in words")
            .isInstanceOf(Violations.class).hasMessageContaining("its data at " + root + " is not there yet");

        assertThatThrownBy(() -> AreaData.accept(server, root)).as("step 2: an empty mount point is never taken")
            .isInstanceOf(Violations.class);
        assertThat(identity(area)).as("step 2: what it is known by stays").isEqualTo(known);

        // 3. Another file system at the same place is not its data either.
        FakeHostVolumes.UNMOUNTED.clear();
        FakeHostVolumes.FILE_SYSTEMS.put(root, "another");
        AreaData.watch();
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 3: looked").isTrue();
        assertThat(FakeNativeDaemons.FAIL_NEXT_START.get()).as("step 3: THE ASSERTION, no start").isNotNull();

        // 4. Its data is back: it starts by itself at the next look, and nothing waits any more.
        FakeHostVolumes.FILE_SYSTEMS.clear();
        FakeNativeDaemons.FAIL_NEXT_START.set(null);
        AreaData.watch();
        awaitRedeployed(id, "step 4: THE ASSERTION, the app is back");
        assertThat((Object) Models.get(StorageAreaModel.class).findById(area.id()).get(StorageAreaModel.AWAY_SINCE))
            .as("step 4: nothing waits").isNull();

        // 5. A person put the data on another disk: refused until they say so, then what is there is its data.
        FakeHostVolumes.FILE_SYSTEMS.put(root, "new-disk");
        assertThatThrownBy(() -> service.deploy(id)).as("step 5: refused").isInstanceOf(Violations.class);
        AreaData.accept(server, root);
        assertThat(identity(area)).as("step 5: taken").isEqualTo("btrfs new-disk " + root);
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 5: settled").isTrue();
        service.deploy(id);
        assertThat(statusOf(id)).as("step 5: THE ASSERTION, it runs").isEqualTo(InstanceModel.STATUS_RUNNING);

        // 6. A person presses Start on it, stopped, while its data is away: refused, and the press is kept, so it
        //    starts once the data is back. One stopped again meanwhile stays stopped.
        service.stop(id);
        FakeHostVolumes.FILE_SYSTEMS.clear();
        assertThatThrownBy(() -> service.start(id, DeployTrigger.MANUAL)).as("step 6: it waits, in words")
            .isInstanceOf(Violations.class).hasMessageContaining("instance_place_away");
        assertThat(statusOf(id)).as("step 6: its record says it waits").isEqualTo(InstanceModel.STATUS_ERROR);
        service.stop(id);
        FakeHostVolumes.FILE_SYSTEMS.put(root, "new-disk");
        AreaData.watch();
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 6: looked").isTrue();
        assertThat(statusOf(id)).as("step 6: THE ASSERTION, a stop ends the wish")
            .isEqualTo(InstanceModel.STATUS_STOPPED);
        FakeHostVolumes.FILE_SYSTEMS.clear();
        assertThatThrownBy(() -> service.start(id, DeployTrigger.MANUAL)).as("step 6: pressed again")
            .isInstanceOf(Violations.class);
        FakeHostVolumes.FILE_SYSTEMS.put(root, "new-disk");
        AreaData.watch();
        awaitRedeployed(id, "step 6: THE ASSERTION, the press is kept");

        // 7. No identity yet and none of the area's folders there: held, and nothing is guessed.
        forgetIdentity(area);
        FakeHostVolumes.UNMOUNTED.add(root);
        assertThatThrownBy(() -> service.deploy(id)).as("step 7: refused").isInstanceOf(Violations.class);
        assertThat(identity(area)).as("step 7: THE ASSERTION, not recorded").isNull();

        // 8. Its folder cannot be looked into (closed to the service, a helper too old to look): no reason to hold it,
        //    and none to say its data is known.
        String folder = InstanceVolumes.pathOn(area, id, "data");
        FakeHostVolumes.UNMOUNTED.clear();
        FakeHostVolumes.CLOSED.add(folder);
        AreaData.watch();
        awaitRedeployed(id, "step 8: THE ASSERTION, it is not held");
        assertThat(identity(area)).as("step 8: nor is its data known by anything").isNull();

        // 9. Still no identity, and the folder of one app gone while another's is there: the first waits alone, and what
        //    the other found is not taken for the data meanwhile. Back, both are known.
        int beside = BackupLaneFixture.instanceRecord("reconcile-beside", hostId);
        InstanceVolumes.declare(beside, "data", "/data", null, false);
        service.deploy(beside);
        StorageAreas.operations(server, area).create(InstanceVolumes.pathOn(area, beside, "data"));
        Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(beside))
            .assign(InstanceVolumeModel.FILLED_AT, Now.instant()).updateAll();
        FakeHostVolumes.CLOSED.clear();
        FakeHostVolumes.AWAY.add(folder);
        service.stop(id);
        assertThatThrownBy(() -> service.start(id, DeployTrigger.MANUAL)).as("step 9: its folder is away")
            .isInstanceOf(Violations.class).hasMessageContaining("instance_place_away");
        service.deploy(beside);
        assertThat(statusOf(beside)).as("step 9: THE ASSERTION, the other runs").isEqualTo(InstanceModel.STATUS_RUNNING);
        AreaData.watch();
        assertThat(identity(area)).as("step 9: THE ASSERTION, not known by what is there now").isNull();
        FakeHostVolumes.AWAY.clear();
        AreaData.watch();
        awaitRedeployed(id, "step 9: it is back");
        assertThat(identity(area)).as("step 9: known").isEqualTo("btrfs new-disk " + root);
    }

    private static @Nullable String identity(StorageAreas.Area area) {
        return Models.get(StorageAreaModel.class).findById(area.id()).get(StorageAreaModel.DATA_IDENTITY);
    }

    private static void forgetIdentity(StorageAreas.@Nullable Area area) {
        int areaId = area != null ? area.id()
            : Models.get(StorageAreaModel.class).firstOf(hostId).get(StorageAreaModel.ID);
        Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(areaId))
            .assign(StorageAreaModel.DATA_IDENTITY, null).assign(StorageAreaModel.AWAY_SINCE, null).updateAll();
    }

    /** The workload is down and its next start fails: a sweep's bring-back of it, refused. */
    private static void refuseRestart(InstanceStatusReconciler reconciler, int id, String handle) {
        FakeNativeDaemons.daemonOf(hostId).get(handle).running = false;
        FakeNativeDaemons.FAIL_NEXT_START.set(new IOException("the daemon could not start " + handle));
        assertThat(reconciler.reconcile(id).verdict()).as("its bring-back is due").isEqualTo(Verdict.DUE);
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("its bring-back ended").isTrue();
        assertThat(FakeNativeDaemons.FAIL_NEXT_START.get()).as("it was tried").isNull();
        assertThat(statusOf(id)).as("it was refused").isEqualTo(InstanceModel.STATUS_ERROR);
    }

    private static int historyLinesOf(int id) {
        return History.ofRecord(Models.get(InstanceModel.class), id, TestAccessContexts.allAllowed(), null, 100).entries()
            .size();
    }

    /** How often the alert of a refused restart was sent about the app, repeats included. */
    private static int restartAlertsOf(int id) {
        return Models.get(NotificationInboxModel.class).find().noCache()
            .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.DEPLOY_FAILED.token() + ":"
                + Alerts.about(InstanceModel.MODEL_ID, id))).all().stream()
            .collect(Collectors.groupingBy(item -> item.get(NotificationInboxModel.RECIPIENT),
                Collectors.summingInt(item -> item.get(NotificationInboxModel.REPEATS))))
            .values().stream().mapToInt(Integer::intValue).max().orElse(0);
    }

    /**
     * A server that started again brings its apps back in their start order, the Proxmox "start order" and "startup
     * delay": the lowest first, each one's wait held before the next, every app without an order after them, an app
     * its operator stopped left stopped, and a guest its daemon left to Hohenheim brought back whatever its crash
     * policy and role. The decision to bring one back outlives the lane that holds it: until its turn the record keeps
     * claiming its workload, so an interrupted lane (a stopping Hohenheim) loses nothing and the next sweep goes on
     * from where it was, starting nothing twice. Saving away the last order gives the daemon its own start back. What
     * an ordered app needs (the engine of its databases, the app it takes its image from) comes back in its turn,
     * before it, and a stack's services in the stack's own dependency order.
     */
    @Test
    void aStartedServerBringsItsAppsBackInTheirStartOrder() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            String server = HostModel.nameOf(hostId);
            FakeNativeDaemons.START_POLICIES.clear();
            int first = startRecord("order-first", 1, 30, InstanceModel.CRASH_RESTART);
            int second = startRecord("order-second", 2, 20, InstanceModel.CRASH_RESTART);
            int left = startRecord("order-left", 3, null, InstanceModel.CRASH_NONE);
            int loose = startRecord("order-loose", null, null, InstanceModel.CRASH_RESTART);
            int candidate = startRecord("order-candidate", null, null, InstanceModel.CRASH_NONE);
            int stopped = startRecord("order-stopped", 0, null, InstanceModel.CRASH_RESTART);
            int crashed = startRecord("order-crashed", null, null, InstanceModel.CRASH_NONE);
            int cancelled = startRecord("order-cancelled", null, null, InstanceModel.CRASH_RESTART);
            List<Integer> mine = List.of(first, second, left, loose, candidate, stopped, crashed, cancelled);
            for (int id : mine) {
                service.deploy(id);
            }
            service.stop(stopped);
            // A release candidate (the role its crash policy never restarts) the daemon left to Hohenheim too.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(candidate))
                .assign(InstanceModel.RUNTIME_ROLE, InstanceModel.ROLE_CANDIDATE).updateAll();

            // 1. Apps with an order run there, so every guest was made telling its daemon, in the create itself, to
            //    leave its start to Hohenheim.
            for (int id : mine) {
                assertThat(FakeNativeDaemons.CONTROLLER_STARTS.get(FakeNativeDaemons.handleOf(id)))
                    .as("step 1: app %s leaves its start to Hohenheim", id).isTrue();
            }

            // 2. The server went down and came back: every app is stopped, the ones with crash policy none among them
            //    (and the candidate) stopped by their server as an Incus guest left to Hohenheim is. The sweep starts
            //    the first in order and then holds its 30 s: nothing else has started, every app it will bring back
            //    is DUE and still claims its workload (nothing of it written), the app ordered 0 stays down as its
            //    operator left it, and the crash of an app with policy none is an error at once, as before.
            FakeNativeDaemons.STARTS.clear();
            for (int id : List.of(first, second, left, loose, candidate, crashed, cancelled)) {
                FakeNativeDaemons.daemonOf(hostId).get(FakeNativeDaemons.handleOf(id)).running = false;
            }
            FakeNativeDaemons.STOPPED_BY_SERVER.add(FakeNativeDaemons.handleOf(left));
            FakeNativeDaemons.STOPPED_BY_SERVER.add(FakeNativeDaemons.handleOf(candidate));
            List<Integer> due = List.of(second, left, loose, candidate);
            try {
                List<InstanceStatusReconciler.Outcome> swept = new InstanceStatusReconciler().sweep();
                Poll.until("the first app in order started", Duration.ofSeconds(15), Poll.DEFAULT_INTERVAL,
                    () -> startsOf(mine).contains(FakeNativeDaemons.handleOf(first)));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(1)))
                    .as("step 2: the start order is still waiting").isFalse();
                assertThat(startsOf(mine)).as("step 2: only the first started, its wait holds the rest")
                    .containsExactly(FakeNativeDaemons.handleOf(first));
                assertThat(verdictsOf(swept, due)).as("step 2: the rest is due in its order")
                    .containsOnly(Verdict.DUE);
                for (int id : due) {
                    assertThat(statusOf(id)).as("step 2: app %s still claims its workload", id)
                        .isEqualTo(InstanceModel.STATUS_RUNNING);
                }
                assertThat(statusOf(crashed)).as("step 2: a crash under policy none is an error")
                    .isEqualTo(InstanceModel.STATUS_ERROR);

                // 3. Another sweep while the lane waits hands nothing to a second lane: the same apps are due and
                //    nothing more starts.
                assertThat(verdictsOf(new InstanceStatusReconciler().sweep(), due))
                    .as("step 3: still due, held by the waiting lane").containsOnly(Verdict.DUE);
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(1)))
                    .as("step 3: one lane, still waiting").isFalse();
                assertThat(startsOf(mine)).as("step 3: nothing started twice or early")
                    .containsExactly(FakeNativeDaemons.handleOf(first));

                // 4. The lane is interrupted while it waits, as a stopping Hohenheim interrupts it: nothing is lost,
                //    every app after it still claims its workload, and this process holds none of them any more, as a
                //    restarted one holds none.
                interruptTheStartOrder();
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15)))
                    .as("step 4: the lane ended").isTrue();
                assertThat(startsOf(mine)).as("step 4: nothing more started")
                    .containsExactly(FakeNativeDaemons.handleOf(first));
                for (int id : due) {
                    assertThat(statusOf(id)).as("step 4: app %s still claims its workload", id)
                        .isEqualTo(InstanceModel.STATUS_RUNNING);
                }

                // 5. The next sweep (a restarted Hohenheim's first) goes on from where it was: the first runs and is
                //    confirmed, never started again; the second starts and holds its 20 s; then the guest its server
                //    stopped (policy none, order 3), then the unordered app and the candidate together.
                assertThat(verdictsOf(new InstanceStatusReconciler().sweep(), List.of(cancelled)))
                    .as("step 5: the unordered app is due too").containsExactly(Verdict.DUE);
                Poll.until("the second app in order started", Duration.ofSeconds(15), Poll.DEFAULT_INTERVAL,
                    () -> startsOf(mine).contains(FakeNativeDaemons.handleOf(second)));
                assertThat(startsOf(mine)).as("step 5: the second holds its wait")
                    .containsExactly(FakeNativeDaemons.handleOf(first), FakeNativeDaemons.handleOf(second));
                awaitTheStartOrderWaiting();
                // A stop while the start is queued must win even if the daemon was already down.
                service.stop(cancelled);
                Now.setOffset(Duration.ofSeconds(21));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15)))
                    .as("step 5: the start order ran to its end").isTrue();
            } finally {
                Now.setOffset(Duration.ZERO);
                FakeNativeDaemons.STOPPED_BY_SERVER.clear();
            }
            List<String> starts = startsOf(mine);
            assertThat(starts.subList(0, 3)).as("step 5: lowest order first, each once")
                .containsExactly(FakeNativeDaemons.handleOf(first), FakeNativeDaemons.handleOf(second),
                    FakeNativeDaemons.handleOf(left));
            assertThat(starts.subList(3, starts.size())).as("step 5: the unordered apps last, each once")
                .containsExactlyInAnyOrder(FakeNativeDaemons.handleOf(loose), FakeNativeDaemons.handleOf(candidate));
            for (int id : List.of(first, second, left, loose, candidate)) {
                assertThat(statusOf(id)).as("step 5: app %s runs again", id).isEqualTo(InstanceModel.STATUS_RUNNING);
            }
            assertThat(statusOf(stopped)).as("step 5: the app its operator stopped stays stopped")
                .isEqualTo(InstanceModel.STATUS_STOPPED);
            assertThat(statusOf(cancelled)).as("step 5: the queued turn respected the later operator stop")
                .isEqualTo(InstanceModel.STATUS_STOPPED);
            assertThat(statusOf(crashed)).as("step 5: the crashed app stays in error")
                .isEqualTo(InstanceModel.STATUS_ERROR);

            // 6. Whether a server orders its starts is read in the same statements whatever its number of apps, a
            //    release-shaped app read through the app above it included.
            DatasourceProbe probe = DatasourceProbe.on(datasource);
            List<DatasourceProbe.Statements> reads = new ArrayList<>();
            releaseOf("order-release-a", first);
            // Each read once the background work of the saves before it ended: the probe counts every statement on
            // the datasource, and a save's after-commit start policy job reads the linked-server role on its own.
            assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 6: settled").isTrue();
            reads.add(probe.statementsOf(() -> ServerStarts.ordersStarts(hostId)));
            startRecord("order-more-a", null, null, InstanceModel.CRASH_NONE);
            int moreOrdered = startRecord("order-more-b", 4, null, InstanceModel.CRASH_NONE);
            releaseOf("order-release-b", second);
            assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 6: settled").isTrue();
            reads.add(probe.statementsOf(() -> ServerStarts.ordersStarts(hostId)));
            reads.get(0).requireFlat(reads.get(1), "step 6: flat as apps grow");

            // 7. Every order saved away, the last one through the admin form: the daemon starts its guests again.
            for (int id : List.of(first, second, left, moreOrdered)) {
                Row row = Models.get(InstanceModel.class).findById(id);
                Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(row));
                settings.remove(StartOrder.ORDER);
                row.set(InstanceModel.SETTINGS, settings);
                Models.get(InstanceModel.class).save(row);
            }
            Row last = Models.get(InstanceModel.class).findById(stopped);
            Map<String, Object> cleared = new LinkedHashMap<>(InstanceModel.settingsOf(last));
            cleared.put(StartOrder.ORDER, null);
            Models.get(InstanceModel.class).getResolvedDatasource().withTransaction(transaction ->
                PartsWrites.updateRow(InstanceParts.admin(), last, Map.of(InstanceModel.SETTINGS.getName(), cleared),
                    AccessContext.anonymous()));
            assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 7: applied").isTrue();
            assertThat(ServerStarts.ordersStarts(hostId)).as("step 7: no app there has an order").isFalse();
            assertThat(FakeNativeDaemons.START_POLICIES).as("step 7: the daemon was given its own start back")
                .last().isEqualTo(server + ": false");

            // 8. What an ordered app needs comes back in its turn, before it, with nobody numbering it. The engine of
            //    the databases of two ordered apps (itself without an order) starts once, before the first, which
            //    starts after the engine answered; an engine that never answers keeps the app needing it down, in
            //    words, and the lane goes on; the app another takes its image from starts before that one; an
            //    engine nothing ordered needs keeps its place among the unordered apps, after every wait. The image
            //    follower's source here is no app of the kind that keeps releases, so the follower's own start is
            //    refused by its image (an ERROR that dates its turn); what counts is that its source ran before it.
            int[] shared = engineServer("order-engine");
            int[] dead = engineServer("order-engine-dead");
            int[] idle = engineServer("order-engine-idle");
            int usesA = startRecord("order-uses-a", 5, null, InstanceModel.CRASH_RESTART);
            int usesB = startRecord("order-uses-b", 6, null, InstanceModel.CRASH_RESTART);
            int usesDead = startRecord("order-uses-dead", 7, null, InstanceModel.CRASH_RESTART);
            int source = startRecord("order-image-source", null, null, InstanceModel.CRASH_RESTART);
            int follower = startRecord("order-image-follower", 8, 600, InstanceModel.CRASH_RESTART);
            // The apps using databases join their link networks, as on Docker: a kind whose runtime has them.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(List.of(usesA, usesB, usesDead)))
                .assign(InstanceModel.KIND, FakeNativeDaemons.FakeVolumeSnapshotKind.ID.toString()).updateAll();
            for (int id : List.of(usesA, usesB, usesDead, source, follower)) {
                service.deploy(id);
            }
            attached(usesA, shared[0], "order-db-a");
            attached(usesB, shared[0], "order-db-b");
            attached(usesDead, dead[0], "order-db-dead");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(follower))
                .assign(InstanceModel.IMAGE_APP_ID, source).updateAll();
            List<Integer> needing = List.of(shared[1], dead[1], idle[1], usesA, usesB, usesDead, source, follower);
            FakeNativeDaemons.STARTS.clear();
            FakeNativeDaemons.NEVER_SERVING.add(FakeNativeDaemons.handleOf(dead[1]));
            for (int id : needing) {
                FakeNativeDaemons.daemonOf(hostId).get(FakeNativeDaemons.handleOf(id)).running = false;
            }
            try {
                new InstanceStatusReconciler().sweep();
                RecordStatus.await("step 8: the turn of the image follower came", InstanceModel.class,
                    InstanceModel.STATUS, follower, InstanceModel.STATUS_ERROR, Duration.ofSeconds(15),
                    Poll.DEFAULT_INTERVAL);
                assertThat(startsOf(needing)).as("step 8: each need once, in the turn of the first app needing it")
                    .containsExactly(FakeNativeDaemons.handleOf(shared[1]), FakeNativeDaemons.handleOf(usesA),
                        FakeNativeDaemons.handleOf(usesB), FakeNativeDaemons.handleOf(dead[1]),
                        FakeNativeDaemons.handleOf(source));
                assertThat(FakeNativeDaemons.SERVED_AFTER.get(FakeNativeDaemons.handleOf(shared[1])))
                    .as("step 8: the engine answered before the first app needing it started")
                    .contains(FakeNativeDaemons.handleOf(shared[1])).doesNotContain(FakeNativeDaemons.handleOf(usesA));
                for (int id : List.of(shared[1], usesA, usesB, source)) {
                    assertThat(statusOf(id)).as("step 8: app %s runs", id).isEqualTo(InstanceModel.STATUS_RUNNING);
                }
                assertThat(readOf(usesDead)).as("step 8: the app of the dead engine waits, naming that engine")
                    .startsWith("waiting: its database server").contains("order-engine-dead");
                assertThat(statusOf(idle[1])).as("step 8: the engine nothing ordered needs waits with the unordered")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);
                awaitTheStartOrderWaiting();
                // The two kept down would be tried again from here, their waits before the stack's turn: their operator
                // stops them.
                for (int refused : List.of(usesDead, follower)) {
                    service.stop(refused);
                }
                Now.setOffset(Duration.ofSeconds(601));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15)))
                    .as("step 8: the start order ran to its end").isTrue();
                assertThat(startsOf(needing)).as("step 8: the idle engine last, after the wait")
                    .last().isEqualTo(FakeNativeDaemons.handleOf(idle[1]));
            } finally {
                // A red step leaves no lane waiting behind it.
                Now.setOffset(Duration.ofSeconds(601));
                HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15));
                Now.setOffset(Duration.ZERO);
                FakeNativeDaemons.NEVER_SERVING.clear();
            }
            // 9. A stack ordered after them comes back in its own dependency order: its api only once the database
            //    it waits for is healthy, its web after the api runs.
            Row stackRow = Models.get(StackModel.class).createEmptyRow();
            stackRow.set(StackModel.NAME, "order-stack");
            stackRow.set(StackModel.ENABLED, true);
            stackRow.set(StackModel.HOST_ID, hostId);
            stackRow.set(StackModel.START_ORDER, 9);
            Models.get(StackModel.class).save(stackRow);
            int stack = stackRow.get(StackModel.ID);
            int db = stackService(stack, "db", null, null);
            int api = stackService(stack, "api", "db", StackServiceModel.CONDITION_HEALTHY);
            int web = stackService(stack, "web", "api", StackServiceModel.CONDITION_STARTED);
            List<Integer> services = List.of(serviceWorkload(db), serviceWorkload(api), serviceWorkload(web));
            String dbHandle = FakeNativeDaemons.handleOf(services.get(0));
            try {
                serverWentDown(services);
                new InstanceStatusReconciler().sweep();
                Poll.until("the stack's database started", Duration.ofSeconds(15), Poll.DEFAULT_INTERVAL,
                    () -> startsOf(services).contains(dbHandle));
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(1)))
                    .as("step 9: the api waits for the database to be healthy").isFalse();
                assertThat(startsOf(services)).as("step 9: only the database so far").containsExactly(dbHandle);
                FakeNativeDaemons.HEALTHY_HANDLES.add(dbHandle);
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 9: the stack is back")
                    .isTrue();
                assertThat(startsOf(services)).as("step 9: in the stack's dependency order")
                    .containsExactly(dbHandle, FakeNativeDaemons.handleOf(services.get(1)),
                        FakeNativeDaemons.handleOf(services.get(2)));

                // 10. Its graph broken (the web waits for a service the stack does not have): it falls back as A3
                //     decided, its services in record order with none waiting for another (the database unhealthy
                //     now, which an ordered start would wait two minutes for), never kept down.
                Row webRow = Models.get(StackServiceModel.class).findById(web);
                Row ghost = new Row();
                ghost.set(StackServiceModel.DEPENDS_SERVICE, "ghost");
                ghost.set(StackServiceModel.DEPENDS_CONDITION, StackServiceModel.CONDITION_STARTED);
                webRow.setRecords(StackServiceModel.DEPENDS_ON, List.of(ghost));
                Models.get(StackServiceModel.class).save(webRow);
                FakeNativeDaemons.HEALTHY_HANDLES.remove(dbHandle);
                serverWentDown(services);
                new InstanceStatusReconciler().sweep();
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15)))
                    .as("step 10: back without waiting").isTrue();
                assertThat(startsOf(services)).as("step 10: in record order")
                    .containsExactly(dbHandle, FakeNativeDaemons.handleOf(services.get(1)),
                        FakeNativeDaemons.handleOf(services.get(2)));
                for (int id : services) {
                    assertThat(statusOf(id)).as("step 10: service %s runs", id).isEqualTo(InstanceModel.STATUS_RUNNING);
                }
            } finally {
                FakeNativeDaemons.HEALTHY_HANDLES.remove(dbHandle);
            }

            // 11. The orders of steps 8 to 10 saved away: no app there has one, so its daemon starts its guests again.
            //     The follower's image source goes first: a save refuses an image beside an app to take it from.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(follower))
                .assign(InstanceModel.IMAGE_APP_ID, (Object) null).updateAll();
            for (int id : List.of(usesA, usesB, usesDead, follower)) {
                Row row = Models.get(InstanceModel.class).findById(id);
                Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(row));
                settings.remove(StartOrder.ORDER);
                row.set(InstanceModel.SETTINGS, settings);
                Models.get(InstanceModel.class).save(row);
            }
            Row unordered = Models.get(StackModel.class).findById(stack);
            unordered.set(StackModel.START_ORDER, null);
            Models.get(StackModel.class).save(unordered);
            assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 11: applied").isTrue();
            assertThat(ServerStarts.ordersStarts(hostId)).as("step 11: no app there has an order").isFalse();
        });
    }

    /**
     * One way an app's status is written, from a stored stoppage, and what it leaves of it.
     *
     * @param from        the status the stoppage was stored beside
     * @param daemonRuns  whether its workload runs on the daemon meanwhile
     * @param path        the write under test, through the service or the sweep
     * @param to          the status the path leaves
     */
    private record StoppageEnding(String from, boolean daemonRuns,
                                  BiConsumer<InstanceService, Integer> path, String to) {
    }

    static Stream<Arguments> stoppageEndings() {
        String error = InstanceModel.STATUS_ERROR;
        String running = InstanceModel.STATUS_RUNNING;
        return Stream.of(
            Arguments.of("a person starts it", new StoppageEnding(error, false,
                (service, id) -> service.start(id, DeployTrigger.MANUAL), running)),
            Arguments.of("a deploy", new StoppageEnding(error, false, (service, id) -> service.deploy(id), running)),
            Arguments.of("its bring-back after a crash or its server's start", new StoppageEnding(error, false,
                (service, id) -> service.bringUp(id), running)),
            Arguments.of("the sweep confirms it runs (bb-lobby on Daystrom)", new StoppageEnding(running, true,
                (service, id) -> new InstanceStatusReconciler().reconcile(id), running)),
            Arguments.of("a person stops it", new StoppageEnding(error, true, (service, id) -> service.stop(id),
                InstanceModel.STATUS_STOPPED)));
    }

    /**
     * A stoppage tells why an app is in error, and ends when the app runs again (or is stopped), whichever way that
     * came: bb-lobby and bb-velocity on Daystrom ran with their crash loop of 2026-11-28 still stored, restart
     * withheld, since no write that brought them back cleared it. Each row is one path that writes the status.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("stoppageEndings")
    void aStoppageEndsWhenItsAppRunsAgain(String path, StoppageEnding ending) {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int id = BackupLaneFixture.instanceRecord("stoppage-" + Integer.toHexString(path.hashCode()), hostId);
            service.deploy(id);

            // 1. A crash loop stored beside its status, as the sweep stamps one, the restart withheld.
            InstanceModel.withStoppage(Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
                    .assign(InstanceModel.STATUS, ending.from()), HohenheimActivityAction.WORKLOAD_CRASH_LOOPED, null)
                .bypassBehaviours().updateAll();
            FakeNativeDaemons.daemonOf(hostId).get(FakeNativeDaemons.handleOf(id)).running = ending.daemonRuns();
            assertThat(InstanceModel.restartWithheldOf(Models.get(InstanceModel.class).findById(id)))
                .as("step 1: its restart withheld by the crash loop")
                .isEqualTo(HohenheimActivityAction.RestartWithheld.BY_CRASH_LOOP);

            // 2. The path writes its status: the stoppage is gone with the error it told of.
            ending.path().accept(service, id);
            Row after = Models.get(InstanceModel.class).findById(id);
            assertThat((String) after.get(InstanceModel.STATUS)).as("step 2: %s", path).isEqualTo(ending.to());
            assertThat(InstanceModel.stoppageCauseOf(after)).as("step 2: no stoppage stays").isNull();
            assertThat((Instant) after.get(InstanceModel.STOPPAGE_AT)).as("step 2: nor its moment").isNull();
            assertThat(InstanceModel.restartWithheldOf(after)).as("step 2: nor a withheld restart")
                .isEqualTo(HohenheimActivityAction.RestartWithheld.NONE);

            // 3. Its read says the status alone.
            assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, id, TenantConduits.operator())
                .get(InstanceModel.STATUS.getName())).as("step 3: its read").isEqualTo(ending.to());
        });
    }

    /** A workload made for {@code ownerId}, as an application's running release is: it comes back by the owner's. */
    private static void releaseOf(String name, int ownerId) {
        int id = BackupLaneFixture.instanceRecord(name, hostId);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.GENERATED_FOR_MODEL, InstanceModel.MODEL_ID.toString())
            .assign(InstanceModel.GENERATED_FOR_ID, ownerId).updateAll();
    }

    /** @return the verdicts a sweep gave these records */
    private static List<Verdict> verdictsOf(List<InstanceStatusReconciler.Outcome> outcomes, List<Integer> ids) {
        List<Verdict> verdicts = new ArrayList<>();
        for (InstanceStatusReconciler.Outcome outcome : outcomes) {
            if (ids.contains(outcome.instanceId())) {
                verdicts.add(outcome.verdict());
            }
        }
        assertThat(verdicts).as("the sweep visited every one of " + ids).hasSize(ids.size());
        return verdicts;
    }

    /** Interrupts the lane holding a server's ordered start, as a stopping runtime interrupts its background work. */
    private static void interruptTheStartOrder() {
        Thread lane = Poll.value("the lane of the ordered start", Duration.ofSeconds(5), Poll.DEFAULT_INTERVAL, () -> {
            for (Map.Entry<Thread, StackTraceElement[]> thread : Thread.getAllStackTraces().entrySet()) {
                for (StackTraceElement frame : thread.getValue()) {
                    if (frame.getClassName().equals(ServerStarts.class.getName() + "$Lane")
                            && frame.getMethodName().equals("run")) {
                        return thread.getKey();
                    }
                }
            }
            return null;
        });
        lane.interrupt();
    }

    /**
     * Waits until the lane of a server's ordered start holds a wait: a clock moved forward before the wait began would
     * not shorten it, since the wait counts from the reading it starts at.
     */
    private static void awaitTheStartOrderWaiting() {
        Poll.until("the ordered start holds its wait", Duration.ofSeconds(15), Poll.DEFAULT_INTERVAL, () -> {
            for (StackTraceElement[] frames : Thread.getAllStackTraces().values()) {
                boolean lane = false;
                boolean sleeping = false;
                for (StackTraceElement frame : frames) {
                    lane |= frame.getClassName().equals(ServerStarts.class.getName() + "$Lane")
                        && frame.getMethodName().equals("run");
                    sleeping |= frame.getClassName().equals(Pace.class.getName())
                        && frame.getMethodName().equals("sleep");
                }
                if (lane && sleeping) {
                    return true;
                }
            }
            return false;
        });
    }

    /** The server went down and came back: these apps' workloads are stopped, the starts counted anew. */
    private static void serverWentDown(List<Integer> ids) {
        FakeNativeDaemons.STARTS.clear();
        for (int id : ids) {
            FakeNativeDaemons.daemonOf(hostId).get(FakeNativeDaemons.handleOf(id)).running = false;
        }
    }

    /**
     * AIDEV-NOTE: found 2026-12-30 on Gobelijn: after a power cut three apps exited three times within 17 seconds
     * while PostgreSQL recovered beside them, and the crash loop protection left them down.
     */
    @Test
    void anAppWaitsForItsDatabaseServerAndNoCrashMeanwhileCounts() {
        Db.run(datasource, () -> {
            // 1. An app beside the database server it is given: both run.
            InstanceService service = new InstanceService();
            int[] engine = engineServer("wait-engine");
            String engineHandle = FakeNativeDaemons.handleOf(engine[1]);
            int app = startRecord("wait-app", null, null, InstanceModel.CRASH_RESTART);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
                .assign(InstanceModel.KIND, FakeNativeDaemons.FakeVolumeSnapshotKind.ID.toString()).updateAll();
            attached(app, engine[0], "wait-db");
            service.deploy(app);
            UUID admin = ApiSupport.user("wait-admin-" + UUID.randomUUID() + "@hohenheim.local", "Wait Admin");
            GrantService.createDirectGrant(GrantSubjectType.USER, admin, HohenheimSources.ADMIN_ACCESS.value(), true);
            try {
                // 2. The machine lost its power: the server's container runs and recovers, the app is found down. It is
                //    not started into certain failure: it waits, in words, which is no error while it lasts seconds
                //    (daystrom 2026-12-30 read "error" until its database server answered), and nobody is told.
                FakeNativeDaemons.NEVER_SERVING.add(engineHandle);
                FakeNativeDaemons.STARTS.clear();
                exits(app);
                awaitWaiting(app, "step 2: it waits");
                assertThat(readOf(app)).as("step 2: in words").contains("wait-engine")
                    .endsWith("does not accept connections yet");
                assertThat(statusOf(app)).as("step 2: THE ASSERTION, no error")
                    .isNotEqualTo(InstanceModel.STATUS_ERROR);
                assertThat(InstanceModel.stoppageCauseOf(Models.get(InstanceModel.class).findById(app)))
                    .as("step 2: nor a cause of one").isNull();
                assertThat(startsOf(List.of(app))).as("step 2: THE ASSERTION, no start").isEmpty();
                assertThat(toldOf(app)).as("step 2: nobody is told yet").isNull();

                // 3. The server accepts connections: the app starts, with no sweep and no person.
                FakeNativeDaemons.NEVER_SERVING.remove(engineHandle);
                awaitRunning(app, "step 3: THE ASSERTION, started by itself");
                assertThat(readOf(app)).as("step 3: it reads running").isEqualTo(InstanceModel.STATUS_RUNNING);

                // 4. The server restarts while the app runs, and the app exits three times over it: each is a wait and
                //    none a crash of the app.
                for (int exit = 1; exit <= 3; exit++) {
                    FakeNativeDaemons.NEVER_SERVING.add(engineHandle);
                    exits(app);
                    awaitWaiting(app, "step 4: THE ASSERTION, exit " + exit + " waits, no crash loop");
                    FakeNativeDaemons.NEVER_SERVING.remove(engineHandle);
                    awaitRunning(app, "step 4: back after exit " + exit);
                }

                // 5. With the server answering an exit is a crash, as ever: two are started again, the third is not.
                for (int crash = 1; crash <= 2; crash++) {
                    exits(app);
                    awaitRunning(app, "step 5: back after crash " + crash);
                }
                exits(app);
                RecordStatus.await("step 5: the third is not", InstanceModel.class, InstanceModel.STATUS, app,
                    InstanceModel.STATUS_ERROR, Duration.ofSeconds(15), Poll.DEFAULT_INTERVAL);
                assertThat(InstanceModel.stoppageCauseOf(Models.get(InstanceModel.class).findById(app)))
                    .as("step 5: a crash loop").isEqualTo(HohenheimActivityAction.WORKLOAD_CRASH_LOOPED);

                // 6. A server that never comes: in error and told as any app that is down once it lasts, and a stop
                //    ends the wish.
                service.start(app, DeployTrigger.MANUAL);
                Models.get(NotificationInboxModel.class).find().delete();
                FakeNativeDaemons.NEVER_SERVING.add(engineHandle);
                exits(app);
                awaitWaiting(app, "step 6: it waits");
                assertThat(toldOf(app)).as("step 6: not told at once").isNull();
                Now.setOffset(Alerts.DOWN_AFTER.plusSeconds(30));
                Row told = Poll.value("step 6: told", Duration.ofSeconds(15), () -> toldOf(app));
                assertThat((String) told.get(NotificationInboxModel.BODY)).as("step 6: THE ASSERTION, why")
                    .contains("waits for its database server");
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 6: decided").isTrue();
                Row lasting = Models.get(InstanceModel.class).findById(app);
                assertThat((String) lasting.get(InstanceModel.STATUS)).as("step 6: an error by now")
                    .isEqualTo(InstanceModel.STATUS_ERROR);
                assertThat(InstanceModel.stoppageCauseOf(lasting)).as("step 6: as one whose folder is away")
                    .isEqualTo(HohenheimActivityAction.WORKLOAD_RESTART_REFUSED);
                assertThat((String) lasting.get(InstanceModel.STOPPAGE_DETAIL)).as("step 6: in words")
                    .contains("wait-app waits for its database server").contains("wait-engine")
                    .endsWith("and starts once it accepts connections.");
                service.stop(app);
                FakeNativeDaemons.NEVER_SERVING.remove(engineHandle);
                new InstanceStatusReconciler().sweep();
                assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 6: settled").isTrue();
                assertThat(statusOf(app)).as("step 6: stopped stays stopped").isEqualTo(InstanceModel.STATUS_STOPPED);
            } finally {
                Now.setOffset(Duration.ZERO);
                FakeNativeDaemons.NEVER_SERVING.remove(engineHandle);
            }
        });
    }

    /** The app's process ends with nobody asking, and the sweep finds it so. */
    private static void exits(int app) {
        FakeNativeDaemons.daemonOf(hostId).get(FakeNativeDaemons.handleOf(app)).running = false;
        new InstanceStatusReconciler().reconcile(app);
    }

    /** Waits until the app's read says it waits for its database server and the turn that refused it ended. */
    private static void awaitWaiting(int app, String step) {
        Poll.until(step, Duration.ofSeconds(15),
            () -> String.valueOf(readOf(app)).startsWith("waiting: its database server"));
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as(step + ": decided").isTrue();
    }

    private static void awaitRunning(int app, String step) {
        Poll.until(step, Duration.ofSeconds(15), () -> InstanceModel.STATUS_RUNNING.equals(statusOf(app))
            && FakeNativeDaemons.daemonOf(hostId).get(FakeNativeDaemons.handleOf(app)).running);
        // A record that is brought back reads running all along: only once its turn ended is the next exit seen.
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as(step + ": its turn ended").isTrue();
    }

    /** @return what the administrators' inbox says of the app being down, null for nothing */
    private static Row toldOf(int app) {
        return Models.get(NotificationInboxModel.class).find().noCache()
            .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.DEPLOY_FAILED.token() + ":"
                + Alerts.about(InstanceModel.MODEL_ID, app))).first();
    }

    /**
     * A shared database server on the fake server whose engine is a deployed workload there, as DatabaseEngines makes
     * one (crash policy restart, as an engine is made).
     *
     * @return the engine row's id and its workload's
     */
    private static int[] engineServer(String name) {
        Row engine = Models.get(DatabaseEngineModel.class).createEmptyRow();
        engine.set(DatabaseEngineModel.NAME, name);
        engine.set(DatabaseEngineModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
        engine.set(DatabaseEngineModel.HOST_ID, hostId);
        engine.set(DatabaseEngineModel.ROOT_USER, "root");
        engine.set(DatabaseEngineModel.ROOT_PASSWORD, "engine-root-pw");
        engine.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseEngineModel.class).save(engine);
        int engineId = engine.get(DatabaseEngineModel.ID);
        int workload = BackupLaneFixture.instanceRecord(name + "-engine", hostId);
        new InstanceService().deploy(workload);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(workload))
            .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART)
            .assign(InstanceModel.GENERATED_BY, DatabaseEngines.SOURCE)
            .assign(InstanceModel.GENERATED_FOR_MODEL, DatabaseEngineModel.MODEL_ID.toString())
            .assign(InstanceModel.GENERATED_FOR_ID, engineId).updateAll();
        return new int[] {engineId, workload};
    }

    /** A logical database on the shared engine, attached to the app as an operator attaches one. */
    private static void attached(int appId, int engineId, String name) {
        String identifier = name.replace('-', '_');
        Row database = Models.get(DatabaseModel.class).createEmptyRow();
        database.set(DatabaseModel.NAME, name);
        database.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
        database.set(DatabaseModel.DB_NAME, identifier);
        database.set(DatabaseModel.DB_USER, identifier);
        database.set(DatabaseModel.DB_PASSWORD, "database-pw");
        database.set(DatabaseModel.HOST_ID, hostId);
        database.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_SHARED);
        database.set(DatabaseModel.ENGINE_ID, engineId);
        database.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseModel.class).save(database);
        Row link = Models.get(InstanceDatabaseModel.class).createEmptyRow();
        link.set(InstanceDatabaseModel.INSTANCE_ID, appId);
        link.set(InstanceDatabaseModel.DATABASE_ID, database.get(DatabaseModel.ID));
        link.set(InstanceDatabaseModel.ENV_PREFIX, "DB");
        Models.get(InstanceDatabaseModel.class).save(link);
    }

    /** A service of the stack, depending on {@code dependsOn} under {@code condition} when given. */
    private static int stackService(int stackId, String name, String dependsOn, String condition) {
        Row service = Models.get(StackServiceModel.class).createEmptyRow();
        service.set(StackServiceModel.STACK_ID, stackId);
        service.set(StackServiceModel.NAME, name);
        service.set(StackServiceModel.ENABLED, true);
        service.set(StackServiceModel.IMAGE, "fake/image");
        service.set(StackServiceModel.RESTART_POLICY, "no");
        // A health check declared, as a service another waits on being healthy must declare one.
        service.set(StackServiceModel.HEALTH_CMD, "true");
        if (dependsOn != null) {
            Row depends = new Row();
            depends.set(StackServiceModel.DEPENDS_SERVICE, dependsOn);
            depends.set(StackServiceModel.DEPENDS_CONDITION, condition);
            service.setRecords(StackServiceModel.DEPENDS_ON, List.of(depends));
        }
        Models.get(StackServiceModel.class).save(service);
        return service.get(StackServiceModel.ID);
    }

    /**
     * The service's workload on the fake server, deployed and owned by the service as the stack tier owns one: its
     * settings name the stack's network, its alias there and its stack, as StackInstances writes them.
     */
    private static int serviceWorkload(int serviceId) {
        Row service = Models.get(StackServiceModel.class).findById(serviceId);
        int stackId = service.get(StackServiceModel.STACK_ID);
        Row stack = Models.get(StackModel.class).findById(stackId);
        int id = BackupLaneFixture.instanceRecord("order-service-" + serviceId, hostId);
        // A service joins its stack's network, as on Docker: a kind whose runtime has link networks.
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.KIND, FakeNativeDaemons.FakeVolumeSnapshotKind.ID.toString()).updateAll();
        new InstanceService().deploy(id);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(
            Models.get(InstanceModel.class).findById(id)));
        settings.put(StackServiceKind.STACK_NETWORK.getName(),
            StackInstances.networkHandle(String.valueOf((Object) stack.get(StackModel.NAME))));
        settings.put(StackServiceKind.SERVICE_NAME.getName(), service.get(StackServiceModel.NAME));
        settings.put(StackServiceKind.STACK_ID.getName(), stackId);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.SETTINGS, settings)
            .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART)
            .assign(InstanceModel.GENERATED_BY, StackInstances.SOURCE)
            .assign(InstanceModel.GENERATED_FOR_MODEL, StackServiceModel.MODEL_ID.toString())
            .assign(InstanceModel.GENERATED_FOR_ID, serviceId).updateAll();
        return id;
    }

    /** An app on the fake server with this start order, wait and crash policy. */
    private static int startRecord(String name, Integer order, Integer waitSeconds, String crashPolicy) {
        int id = BackupLaneFixture.instanceRecord(name, hostId);
        Row row = Models.get(InstanceModel.class).findById(id);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(row));
        settings.put(StartOrder.ORDER, order);
        settings.put(StartOrder.WAIT, waitSeconds);
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.CRASH_POLICY, crashPolicy);
        Models.get(InstanceModel.class).save(row);
        return id;
    }

    /** @return the starts the fake daemon took of these apps, in order */
    private static List<String> startsOf(List<Integer> ids) {
        List<String> handles = new ArrayList<>();
        for (int id : ids) {
            handles.add(FakeNativeDaemons.handleOf(id));
        }
        List<String> starts = new ArrayList<>(FakeNativeDaemons.STARTS);
        starts.retainAll(handles);
        return starts;
    }

    /**
     * Waits until the crash restart's redeploy ended on the background pool, then reads the running it stamped: the
     * job ends after the redeploy let go of the record's operation claim, so a sweep after this is never SKIPPED.
     */
    private static void awaitRedeployed(int instanceId, String what) {
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15)))
            .as(what + ": the redeploy ended").isTrue();
        assertThat(statusOf(instanceId)).as(what).isEqualTo(InstanceModel.STATUS_RUNNING);
    }

    private static String statusOf(int instanceId) {
        return Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS);
    }

    private static Instant observedAtOf(int instanceId) {
        return Models.get(InstanceModel.class).findById(instanceId)
            .get(InstanceModel.STATUS_OBSERVED_AT);
    }

    private static Instant killedAtOf(int instanceId) {
        return Models.get(InstanceModel.class).findById(instanceId)
            .get(InstanceModel.WORKLOAD_KILLED_AT);
    }

    private static void crashPolicyNone(int instanceId) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        row.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_NONE);
        Models.get(InstanceModel.class).save(row);
    }
}
