package be.elevenways.hohenheim.test.instance;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRunModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRuns;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.common.task.record.RunStatus;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.common.task.record.StepStatus;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.delivery.server.DeliveryModel;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import be.elevenways.zenit.test.support.OutboundFixture;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A schedule in trouble tells the operator, whatever its steps do (ScheduleAlerts): a run that starts failing alerts
 * once, in its own words where nobody knows whether it ran, and once when it works again; a schedule the system switched
 * off alerts once and stands on the dashboard while it stays off. A scheduled backup is such a step: a channel taking
 * backup_failed alone still hears it start failing, and an app's move between servers is no failure either way.
 */
class ScheduledBackupAlertTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final List<String> BODIES = new CopyOnWriteArrayList<>();

    private static SqlDatasource datasource;
    private static BackupLaneFixture fixture;

    private HttpServer receiver;
    private OutboundFixture outbound;

    @BeforeAll
    static void boot() throws Exception {
        HohenheimEndpoints.init();
        fixture = BackupLaneFixture.install(APP.database());
        datasource = fixture.datasource;
    }

    @AfterAll
    static void uninstall() {
        BackupLaneFixture.uninstall();
    }

    @BeforeEach
    void setUp() throws Exception {
        BODIES.clear();
        this.receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.receiver.createContext("/", exchange -> {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            exchange.getRequestBody().transferTo(body);
            BODIES.add(exchange.getRequestURI().getPath() + " " + body);
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        this.receiver.start();
        // The notifications guard refuses a loopback destination, so the channel names a public-looking host the
        // fixture routes to the receiver.
        this.outbound = OutboundFixture.route("alerts.example.test", this.receiver.getAddress().getPort());
        Db.run(datasource, () -> {
            Models.get(NotificationChannelModel.class).find().delete();
            Models.get(DeliveryModel.class).find().delete();
            Notifications.install(new NotificationDispatcher(Map.of(
                DeliveryChannel.WEBHOOK, List.of(TransportTypes.create("webhook://default", DsnOrigin.OPERATOR))), 1, true));
            NotificationChannelModel channels = Models.get(NotificationChannelModel.class);
            Row channel = channels.createEmptyRow();
            channel.set(NotificationChannelModel.NAME, "ops");
            channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
            channel.set(NotificationChannelModel.FORMAT, NotificationChannelModel.FORMAT_GENERIC);
            channel.set(NotificationChannelModel.URL, "http://alerts.example.test/alerts");
            channels.save(channel);
        });
    }

    @AfterEach
    void tearDown() {
        RecordSchedules.setBetweenStepHookForTest(null);
        Notifications.install(null);
        this.outbound.close();
        this.receiver.stop(0);
    }

    @Test
    void aScheduleInTroubleTellsTheOperatorOnceEachTimeJourney() {
        Db.run(datasource, () -> {
            RecordSchedules schedules = new RecordSchedules(datasource);

            // 1. A due schedule with a backup_instance step on an instance whose backup cannot run: it has no backup
            //    target, so the BACKUP operation is unavailable for it (InstanceBackups.backupRefusal).
            int noTarget = BackupLaneFixture.instanceRecord("alert-no-target", fixture.hostId);
            int failing = schedule(noTarget, "nightly backup", StepFailurePolicy.ABORT, true);

            // 2. The framework sweep runs it on its own thread and the step ends refused: nothing was attempted.
            schedules.runDue(null);
            assertThat(RecordSchedules.awaitRunningSteps(Duration.ofSeconds(30))).as("step 2: the step ended")
                .isTrue();
            Row run = latestRun(failing);
            assertThat(run).as("step 2: the sweep opened a run").isNotNull();
            assertThat(run.get(RecordScheduleRunModel.STATUS)).as("step 2: the run aborted on the refused backup")
                .isEqualTo(RunStatus.ABORTED.storageKey());
            assertThat(RecordScheduleRuns.steps(run).get(0).status()).as("step 2: the backup step was refused")
                .isEqualTo(StepStatus.REFUSED);

            // 3. The operator's alert channel received that the schedule is failing, with the step's words.
            assertThat(BODIES).as("step 3: one alert reached the channel").hasSize(1);
            assertThat(BODIES.get(0)).as("step 3: THE ASSERTION, the schedule is failing")
                .contains("\"event\":\"schedule_failing\"")
                .contains("schedule_failing_subject").contains("schedule_failing_body");

            // 3b. It fails again: a schedule failing at every run alerts once, when it starts.
            assertThat(schedules.runNow(failing).get(RecordScheduleRunModel.STATUS)).as("step 3b: refused again")
                .isEqualTo(RunStatus.ABORTED.storageKey());
            assertThat(BODIES).as("step 3b: no second alert").hasSize(1);

            // 4. A controller dies after the backup step ran and before it recorded an outcome: under RETRY the
            //    reaper marks it UNKNOWN (a backup is not safe to repeat), and the alert says the outcome is unknown.
            //    The instance HAS a target, so the step is offered and runs; only the outcome goes unrecorded.
            BODIES.clear();
            int crashing = schedule(withTarget("alert-crashing"), "crashing backup", StepFailurePolicy.RETRY, false);
            RecordSchedules.setBetweenStepHookForTest(() -> {
                throw new IllegalStateException("controller died");
            });
            assertThatThrownBy(() -> schedules.runNow(crashing)).as("step 4: the controller died")
                .isInstanceOf(RuntimeException.class);
            RecordSchedules.setBetweenStepHookForTest(null);
            schedules.runDue(null);
            assertThat(RecordSchedules.awaitRunningSteps(Duration.ofSeconds(30))).as("step 4: the sweep ended")
                .isTrue();
            Row crashedRun = latestRun(crashing);
            assertThat(RecordScheduleRuns.steps(crashedRun).get(0).status()).as("step 4: the outcome is unknown")
                .isEqualTo(StepStatus.UNKNOWN);
            assertThat(BODIES).as("step 4: one alert for the unknown outcome").hasSize(1);
            assertThat(BODIES.get(0)).as("step 4: in its own words")
                .contains("\"event\":\"schedule_failing\"")
                .contains("schedule_unknown_body");

            // 4b. Its next run does its work: one alert that it works again.
            BODIES.clear();
            assertThat(schedules.runNow(crashing).get(RecordScheduleRunModel.STATUS)).as("step 4b: it completed")
                .isEqualTo(RunStatus.COMPLETED.storageKey());
            assertThat(BODIES).as("step 4b: one alert").hasSize(1);
            assertThat(BODIES.get(0)).as("step 4b: it works again").contains("\"event\":\"schedule_works_again\"")
                .contains("schedule_works_again_subject");

            // 5. A backup that succeeds alerts nothing.
            BODIES.clear();
            int succeeding = schedule(withTarget("alert-healthy"), "healthy backup", StepFailurePolicy.ABORT, false);
            Row healthyRun = schedules.runNow(succeeding);
            assertThat(healthyRun.get(RecordScheduleRunModel.STATUS)).as("step 5: the backup chain completed")
                .isEqualTo(RunStatus.COMPLETED.storageKey());
            assertThat(BODIES).as("step 5: and alerted nobody").isEmpty();

            // 6. A schedule runs as an account that no longer exists: the system switches it off at its run, one alert
            //    says so in the words its read says why, and the dashboard names it on its app until it is on again.
            int orphaned = schedule(withTarget("alert-orphaned"), "orphaned backup", StepFailurePolicy.ABORT, false);
            Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(orphaned))
                .assign(RecordScheduleModel.RUN_AS, UUID.randomUUID()).updateAll();
            schedules.runNow(orphaned);
            assertThat(Models.get(RecordScheduleModel.class).findById(orphaned).get(RecordScheduleModel.ENABLED))
                .as("step 6: switched off").isEqualTo(false);
            assertThat(BODIES).as("step 6: one alert, the switch-off, no failing besides").hasSize(1);
            assertThat(BODIES.get(0)).as("step 6: THE ASSERTION, the switch-off in its read's words")
                .contains("\"event\":\"schedule_stopped\"").contains("schedule_stopped_subject")
                .contains("run_as_gone");
            AttentionItem said = stoppedItem("orphaned backup");
            assertThat(said).as("step 6: the dashboard names it").isNotNull();
            AccessContext reader = TenantConduits.operator();
            assertThat(reader.text(said.title())).as("step 6: on its app")
                .contains("orphaned backup").contains("alert-orphaned");
            assertThat(reader.text(Objects.requireNonNull(said.detail()))).as("step 6: why, and what brings it back")
                .contains("no longer exists");
            assertThat(said.target()).as("step 6: leading to the app's schedules").isNotNull();
            assertThat(said.severity()).as("step 6: its work does not run").isEqualTo(AttentionSeverity.ERROR);

            // 7. Switched on again, the item goes; switched off again by the system, it is back with a new alert; deleted,
            //    it goes for good.
            Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(orphaned))
                .assign(RecordScheduleModel.ENABLED, true).assign(RecordScheduleModel.DISABLED_REASON, null)
                .updateAll();
            assertThat(stoppedItem("orphaned backup")).as("step 7: on again, no item").isNull();
            schedules.runNow(orphaned);
            assertThat(stoppedItem("orphaned backup")).as("step 7: off again, the item is back").isNotNull();
            assertThat(BODIES).as("step 7: a second switch-off, a second alert").hasSize(2);
            schedules.deleteSchedule(orphaned);
            assertThat(stoppedItem("orphaned backup")).as("step 7: deleted, no item").isNull();

            // 8. A channel taking backup_failed alone (as an installation set one before schedules alerted) hears the
            //    backup schedule that starts failing as it heard every failed scheduled backup until 2026-12-16; that
            //    it works again reaches the channel taking every event alone. Red before 2026-12-17: it heard nothing.
            BODIES.clear();
            NotificationChannelModel channels = Models.get(NotificationChannelModel.class);
            Row backups = channels.createEmptyRow();
            backups.set(NotificationChannelModel.NAME, "backups");
            backups.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
            backups.set(NotificationChannelModel.FORMAT, NotificationChannelModel.FORMAT_GENERIC);
            backups.set(NotificationChannelModel.URL, "http://alerts.example.test/backups");
            backups.set(NotificationChannelModel.EVENTS, List.of(NotificationEvents.BACKUP_FAILED.token()));
            channels.save(backups);
            int lapsing = withTarget("alert-lapsing");
            int lapsed = schedule(lapsing, "lapsing backup", StepFailurePolicy.ABORT, false);
            target(lapsing, null);
            assertThat(schedules.runNow(lapsed).get(RecordScheduleRunModel.STATUS)).as("step 8: refused, no target")
                .isEqualTo(RunStatus.ABORTED.storageKey());
            assertThat(BODIES).as("step 8: THE ASSERTION, the failing reached both channels").hasSize(2)
                .anyMatch(body -> body.startsWith("/backups ") && body.contains("\"event\":\"schedule_failing\""))
                .anyMatch(body -> body.startsWith("/alerts ") && body.contains("\"event\":\"schedule_failing\""));
            BODIES.clear();
            target(lapsing, fixture.targetId);
            assertThat(schedules.runNow(lapsed).get(RecordScheduleRunModel.STATUS)).as("step 8: it works again")
                .isEqualTo(RunStatus.COMPLETED.storageKey());
            assertThat(BODIES).as("step 8: told to the channel taking every event alone").singleElement()
                .satisfies(body -> assertThat(body).startsWith("/alerts ").contains("schedule_works_again"));
            channels.find().where(NotificationChannelModel.ID.eq(backups.get(NotificationChannelModel.ID))).delete();

            // 9. An app moving between servers refuses its schedule's backup in the move's words: that run tells
            //    nothing either way. Its first working run after the move is no "works again", since nobody was told
            //    it failed (red before 2026-12-17), and a run failing after a move is told as failing.
            BODIES.clear();
            int moving = withTarget("alert-moving");
            int carried = schedule(moving, "carried backup", StepFailurePolicy.ABORT, false);
            assertThat(schedules.runNow(carried).get(RecordScheduleRunModel.STATUS)).as("step 9: it works")
                .isEqualTo(RunStatus.COMPLETED.storageKey());
            moves(moving, "alert-elsewhere");
            Row inMove = schedules.runNow(carried);
            RecordScheduleRuns.Step refused = RecordScheduleRuns.steps(inMove).get(0);
            assertThat(List.of(String.valueOf(refused.status()), MoveWork.saysAppMove(refused.reason())))
                .as("step 9: in a move, refused in the move's words").containsExactly("REFUSED", true);
            moves(moving, null);
            assertThat(schedules.runNow(carried).get(RecordScheduleRunModel.STATUS)).as("step 9: it works after it")
                .isEqualTo(RunStatus.COMPLETED.storageKey());
            assertThat(BODIES).as("step 9: THE ASSERTION, the move and the run after it told nothing").isEmpty();
            moves(moving, "alert-elsewhere");
            schedules.runNow(carried);
            moves(moving, null);
            target(moving, null);
            assertThat(schedules.runNow(carried).get(RecordScheduleRunModel.STATUS))
                .as("step 9: after another move, refused without a target").isEqualTo(RunStatus.ABORTED.storageKey());
            assertThat(BODIES).as("step 9: told as failing").singleElement()
                .satisfies(body -> assertThat(body).contains("\"event\":\"schedule_failing\""));
        });
    }

    /** @return the dashboard's item of the stopped schedule of this name, null when it shows none */
    private static @Nullable AttentionItem stoppedItem(String name) {
        AccessContext reader = TenantConduits.operator();
        return AttentionCollector.collect().stream()
            .filter(item -> "schedule_switched_off".equals(item.title().key()))
            .filter(item -> reader.text(item.title()).contains(name))
            .findFirst().orElse(null);
    }

    /** @return a deployed instance of the fixture's kind whose backups go to the fixture's target */
    private static int withTarget(String name) {
        int instance = BackupLaneFixture.instanceRecord(name, fixture.hostId);
        new InstanceService().deploy(instance);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instance))
            .assign(InstanceModel.BACKUP_TARGET_ID, fixture.targetId)
            .updateAll();
        return instance;
    }

    /** Sets the app's backup storage, null for none (and no default here): its backup is then refused. */
    private static void target(int instance, @Nullable Integer targetId) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instance))
            .assign(InstanceModel.BACKUP_TARGET_ID, targetId).updateAll();
    }

    /** Stamps the app moving away to {@code server}, or out of any move for null, as a move between servers does. */
    private static void moves(int instance, @Nullable String server) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instance))
            .assign(InstanceModel.MOVE_TO, server).updateAll();
    }

    /**
     * @param due whether the sweep fires it; one that is not runs only when a step asks for it by id
     * @return an instance schedule of one backup_instance step under {@code policy}, system authority
     */
    private static int schedule(int instanceId, String name, StepFailurePolicy policy, boolean due) {
        RecordScheduleModel schedules = Models.get(RecordScheduleModel.class);
        Row schedule = schedules.createEmptyRow();
        schedule.set(RecordScheduleModel.MODEL, InstanceModel.MODEL_ID.toString());
        schedule.set(RecordScheduleModel.RECORD_ID, String.valueOf(instanceId));
        schedule.set(RecordScheduleModel.NAME, name);
        schedule.set(RecordScheduleModel.CRON, "0 3 * * *");
        schedule.set(RecordScheduleModel.ENABLED, true);
        schedule.set(RecordScheduleModel.NEXT_FIRE_AT,
            due ? Now.instant().minusSeconds(60) : Now.instant().plusSeconds(86_400));
        schedules.save(schedule);
        int scheduleId = schedule.get(RecordScheduleModel.ID);

        RecordScheduleStepModel steps = Models.get(RecordScheduleStepModel.class);
        Row step = steps.createEmptyRow();
        step.set(RecordScheduleStepModel.SCHEDULE_ID, scheduleId);
        step.set(RecordScheduleStepModel.POSITION, 1);
        step.set(RecordScheduleStepModel.ACTION, InstanceOperations.BACKUP.id().toString());
        step.set(RecordScheduleStepModel.FAILURE_POLICY, policy.storageKey());
        step.set(RecordScheduleStepModel.RETRY_LIMIT, 3);
        steps.save(step);
        return scheduleId;
    }

    private static Row latestRun(int scheduleId) {
        return Models.get(RecordScheduleRunModel.class).find().noCache()
            .where(RecordScheduleRunModel.SCHEDULE_ID.eq(scheduleId))
            .orderBy(RecordScheduleRunModel.ID, SortOrder.DESC).first();
    }
}
