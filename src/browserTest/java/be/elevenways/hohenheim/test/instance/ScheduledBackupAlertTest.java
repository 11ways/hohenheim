package be.elevenways.hohenheim.test.instance;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.task.CheckBackupsDue;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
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
 * backup_failed alone still hears it start failing, and an app's move between servers is no failure either way. A
 * backup that simply does not come is told once six hours after its schedule was due, and once when one came
 * (CheckBackupsDue), each case of that judgement a row of its own.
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
            int failing = BackupLaneFixture.schedule(noTarget, "nightly backup", StepFailurePolicy.ABORT, true);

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
            int crashing = BackupLaneFixture.schedule(withTarget("alert-crashing"), "crashing backup",
                StepFailurePolicy.RETRY, false);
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
            int succeeding = BackupLaneFixture.schedule(withTarget("alert-healthy"), "healthy backup",
                StepFailurePolicy.ABORT, false);
            Row healthyRun = schedules.runNow(succeeding);
            assertThat(healthyRun.get(RecordScheduleRunModel.STATUS)).as("step 5: the backup chain completed")
                .isEqualTo(RunStatus.COMPLETED.storageKey());
            assertThat(BODIES).as("step 5: and alerted nobody").isEmpty();

            // 6. A schedule runs as an account that no longer exists: the system switches it off at its run, one alert
            //    says so in the words its read says why, and the dashboard names it on its app until it is on again.
            int orphaned = BackupLaneFixture.schedule(withTarget("alert-orphaned"), "orphaned backup",
                StepFailurePolicy.ABORT, false);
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
            int lapsed = BackupLaneFixture.schedule(lapsing, "lapsing backup", StepFailurePolicy.ABORT, false);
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
            int carried = BackupLaneFixture.schedule(moving, "carried backup", StepFailurePolicy.ABORT, false);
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

    /**
     * An app on a storage of files whose scheduled backup does not come: told once, not again at the next sweep, and
     * told once more when a complete backup came after it, the mark kept on the app between.
     */
    @Test
    void aBackupThatDoesNotComeInTimeIsToldOnceAndOnceWhenItCameJourney() {
        Db.run(datasource, () -> {
            RecordSchedules schedules = new RecordSchedules(datasource);
            CheckBackupsDue.sweep(Now.instant());
            BODIES.clear();

            // 1. A nightly schedule made two days ago that never ran: no complete backup six hours after it was due.
            int app = withTarget("overdue-files");
            int nightly = BackupLaneFixture.schedule(app, "late nightly", StepFailurePolicy.ABORT, false);
            made(nightly, Now.instant().minus(Duration.ofDays(2)));
            Instant first = Now.instant();
            CheckBackupsDue.Swept swept = CheckBackupsDue.sweep(first);
            assertThat(swept.toldApps()).as("step 1: THE ASSERTION, told overdue").containsExactly(app);
            assertThat(overdueMark(app)).as("step 1: told once is stored").isEqualTo(Now.storedInstant(first));
            assertThat(BODIES).as("step 1: one alert").singleElement().satisfies(body -> assertThat(body)
                .contains("\"event\":\"backup_overdue\"").contains("backup_overdue_never_body"));

            // 2. The next sweep tells nothing again.
            assertThat(CheckBackupsDue.sweep(Now.instant()).toldApps()).as("step 2: not again").isEmpty();
            assertThat(BODIES).as("step 2: still one alert").hasSize(1);

            // 3. Its schedule runs and its backup completes on the storage of files: told once that one came.
            assertThat(schedules.runNow(nightly).get(RecordScheduleRunModel.STATUS)).as("step 3: the backup ran")
                .isEqualTo(RunStatus.COMPLETED.storageKey());
            BODIES.clear();
            CheckBackupsDue.Swept after = CheckBackupsDue.sweep(Now.instant());
            assertThat(after.onTimeApps()).as("step 3: THE ASSERTION, told it came").containsExactly(app);
            assertThat(overdueMark(app)).as("step 3: the mark is cleared").isNull();
            assertThat(BODIES).as("step 3: one alert").singleElement().satisfies(body -> assertThat(body)
                .contains("\"event\":\"backup_on_time\""));

            // 4. And not again.
            CheckBackupsDue.Swept quiet = CheckBackupsDue.sweep(Now.instant());
            assertThat(List.of(quiet.toldApps().contains(app), quiet.onTimeApps().contains(app)))
                .as("step 4: nothing more").containsExactly(false, false);
        });
    }

    /**
     * Each case the overdue judgement decides, against one schedule of "0 3 * * *" in UTC made at 2026-12-14 00:00 and
     * judged at 10:00 UTC that day: due at 03:00, overdue from 09:00.
     */
    enum Overdue {
        /** Never backed up once it was due: told. */
        DUE_AND_MISSED(Told.OVERDUE, Mark.SET),
        /** A schedule made an hour before: its first night is still to come. */
        MADE_AN_HOUR_AGO(Told.NONE, Mark.NONE),
        /** A person switched it off: no schedule backs it up, which is a quiet line, never an alert. */
        SWITCHED_OFF(Told.NONE, Mark.NONE),
        /** Its runs fail: ScheduleAlerts told that, never this one too. */
        FAILING(Told.NONE, Mark.NONE),
        /** A stopped app still has its files and its schedule: told as any other. */
        STOPPED_APP(Told.OVERDUE, Mark.SET),
        /** An app moving between servers is left as it stands until its move ended. */
        MOVING(Told.NONE, Mark.NONE),
        /** Told before a restart, still no backup: the stored mark keeps it told once. */
        RESTARTED(Told.NONE, Mark.KEPT),
        /** The clock was put back past the mark: a backup made now is not after it, so nothing is claimed. */
        CLOCK_PUT_BACK(Told.NONE, Mark.KEPT),
        /** Its time zone moved its 03:00 to 13:00 UTC the day before: overdue only from 19:00 UTC. */
        ZONE_CHANGED(Told.NONE, Mark.NONE),
        /** Told, then a complete backup came: told once that it came. */
        BACKED_UP_AFTER(Told.ON_TIME, Mark.NONE),
        /** Told, then its schedule switched off: nothing is late any more, cleared without an alert. */
        NOTHING_DUE_ANY_MORE(Told.NONE, Mark.NONE);

        final Told told;
        final Mark mark;

        Overdue(Told told, Mark mark) {
            this.told = told;
            this.mark = mark;
        }
    }

    /** What a sweep tells of the row's app. */
    enum Told { OVERDUE, ON_TIME, NONE }

    /** Its mark after the sweep: set by it, kept as it was, or none. */
    enum Mark { SET, KEPT, NONE }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Overdue.class)
    void eachCaseOfABackupThatDoesNotComeIsDecided(Overdue row) {
        Db.run(datasource, () -> {
            Instant made = Instant.parse("2026-12-14T00:00:00Z");
            Instant now = Instant.parse("2026-12-14T10:00:00Z");
            int app = BackupLaneFixture.instanceRecord("overdue-" + row.name().toLowerCase(Locale.ROOT)
                + "-" + UUID.randomUUID().toString().substring(0, 6), fixture.hostId);
            int nightly = BackupLaneFixture.schedule(app, "nightly " + row.name(), StepFailurePolicy.ABORT, false);
            made(nightly, made);
            Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(nightly))
                .assign(RecordScheduleModel.TIMEZONE, "UTC").updateAll();
            Instant marked = null;
            switch (row) {
                case DUE_AND_MISSED, STOPPED_APP -> {
                    if (row == Overdue.STOPPED_APP) {
                        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
                            .assign(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED).updateAll();
                    }
                }
                case MADE_AN_HOUR_AGO -> made(nightly, now.minus(Duration.ofHours(1)));
                case SWITCHED_OFF -> enabled(nightly, false);
                case FAILING -> assertThat(new RecordSchedules(datasource).runNow(nightly)
                    .get(RecordScheduleRunModel.STATUS)).as("refused: no storage").isEqualTo(
                        RunStatus.ABORTED.storageKey());
                case MOVING -> moves(app, "overdue-elsewhere");
                case RESTARTED -> marked = mark(app, now.minus(Duration.ofHours(1)));
                case CLOCK_PUT_BACK -> {
                    marked = mark(app, Now.instant().plus(Duration.ofDays(1)));
                    completeBackup(app);
                }
                case ZONE_CHANGED -> Models.get(RecordScheduleModel.class).find()
                    .where(RecordScheduleModel.ID.eq(nightly))
                    .assign(RecordScheduleModel.TIMEZONE, "Pacific/Kiritimati").updateAll();
                case BACKED_UP_AFTER -> {
                    mark(app, made);
                    completeBackup(app);
                }
                case NOTHING_DUE_ANY_MORE -> {
                    mark(app, made);
                    enabled(nightly, false);
                }
            }
            CheckBackupsDue.Swept swept = CheckBackupsDue.sweep(now);
            Told told = swept.toldApps().contains(app) ? Told.OVERDUE
                : swept.onTimeApps().contains(app) ? Told.ON_TIME : Told.NONE;
            Instant after = overdueMark(app);
            Mark mark = after == null ? Mark.NONE : marked != null && after.equals(Now.storedInstant(marked))
                ? Mark.KEPT : after.equals(Now.storedInstant(now)) ? Mark.SET : null;
            assertThat(List.of(String.valueOf(told), String.valueOf(mark))).as("THE ASSERTION, " + row)
                .containsExactly(row.told.name(), row.mark.name());
        });
    }

    /** Stamps when the schedule was made. */
    private static void made(int scheduleId, Instant at) {
        Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(scheduleId))
            .assign(RecordScheduleModel.CREATED_AT, at).updateAll();
    }

    private static void enabled(int scheduleId, boolean on) {
        Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(scheduleId))
            .assign(RecordScheduleModel.ENABLED, on).updateAll();
    }

    /** @return the mark stamped on the app, as a sweep that told it overdue then stamps it */
    private static Instant mark(int app, Instant at) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
            .assign(InstanceModel.BACKUP_OVERDUE_AT, at).updateAll();
        return at;
    }

    private static @Nullable Instant overdueMark(int app) {
        return Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(app)).first()
            .get(InstanceModel.BACKUP_OVERDUE_AT);
    }

    /** A complete backup of the app on the fixture's storage, made now. */
    private static void completeBackup(int app) {
        Row backup = Models.get(InstanceBackupModel.class).createEmptyRow();
        backup.set(InstanceBackupModel.INSTANCE_ID, app);
        backup.set(InstanceBackupModel.TARGET_ID, fixture.targetId);
        backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
        backup.set(InstanceBackupModel.FINISHED_AT, Now.instant());
        Models.get(InstanceBackupModel.class).save(backup);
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

    private static Row latestRun(int scheduleId) {
        return Models.get(RecordScheduleRunModel.class).find().noCache()
            .where(RecordScheduleRunModel.SCHEDULE_ID.eq(scheduleId))
            .orderBy(RecordScheduleRunModel.ID, SortOrder.DESC).first();
    }
}
