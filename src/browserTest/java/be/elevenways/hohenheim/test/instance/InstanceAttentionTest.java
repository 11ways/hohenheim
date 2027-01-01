package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSubject;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.backup.BackupSchedules;
import be.elevenways.hohenheim.server.cluster.ClusterNudge;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.cms.InstanceAttention;
import be.elevenways.hohenheim.server.task.BackupControlPlane;
import be.elevenways.hohenheim.server.task.CheckBackupsDue;
import be.elevenways.hohenheim.server.task.CleanOldInstanceLogs;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.task.ScheduleKind;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import be.elevenways.zenit.common.task.orm.SystemTaskModel;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.server.task.TaskRuntime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.test.instance.BackupLaneFixture.folder;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The three instance attention collectors, each proven BOTH ways: it fires on the real
 * condition and stays silent on the healthy one. A collector that always fires is the same
 * defect as one that never does, so every step below has a negative half.
 */
class InstanceAttentionTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
    }

    @AfterAll
    static void releaseTaskModels() {
        TaskRuntime.stop();
    }

    private static int instance(String name, String status) {
        return instance(name, status, "hohenheim:docker_container");
    }

    private static int instance(String name, String status, String kind) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS,
            new LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest")));
        row.set(InstanceModel.STATUS, status);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static void backup(int instanceId, String status) {
        Row row = Models.get(InstanceBackupModel.class).createEmptyRow();
        row.set(InstanceBackupModel.INSTANCE_ID, instanceId);
        row.set(InstanceBackupModel.STATUS, status);
        row.set(InstanceBackupModel.ERROR,
            InstanceBackupModel.STATUS_FAILED.equals(status) ? "target refused the upload" : null);
        Models.get(InstanceBackupModel.class).save(row);
    }

    private static void observeDisk(int instanceId, long used, long limit) {
        Models.get(InstanceModel.class).find()
            .where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.DISK_USED_BYTES, used)
            .assign(InstanceModel.DISK_LIMIT_BYTES, limit)
            .assign(InstanceModel.DISK_OBSERVED_AT, Now.instant())
            .updateAll();
    }

    /** Each item as "severity url": the two facts a dashboard reader acts on. */
    private static List<String> raised(java.util.function.Consumer<List<AttentionItem>> collector) {
        List<AttentionItem> items = new ArrayList<>();
        collector.accept(items);
        List<String> rendered = new ArrayList<>();
        for (AttentionItem item : items) {
            rendered.add(item.severity().key() + " " + targetUrl(item));
        }
        return rendered;
    }

    @Test
    void eachInstanceCollectorFiresOnItsConditionAndOnlyOnIt() {
        Db.run(datasource, () -> {
            int healthy = instance("attn-healthy", InstanceModel.STATUS_RUNNING);
            int crashed = instance("attn-crashed", InstanceModel.STATUS_ERROR);
            int stopped = instance("attn-stopped", InstanceModel.STATUS_STOPPED);

            // 1. CRASHED: only the errored instance is named. A running one and a
            //    deliberately stopped one are not incidents.
            assertThat(raised(InstanceAttention::crashedInstances))
                .as("step 1: exactly the crashed instance surfaces, as an error linked to"
                    + " its console -- not the running one, not the stopped one")
                .containsExactly("error /admin/instances/" + crashed + "/page/console");
            List<AttentionItem> crashedItems = new ArrayList<>();
            InstanceAttention.crashedInstances(crashedItems);
            assertThat(crashedItems.get(0).detail().key())
                .as("step 1: an error no cause was recorded for says so, never claiming a crash")
                .isEqualTo("error_cause_unknown");

            // 2. Soft-deleting the crashed instance silences it: an item about a record in
            //    the trash is noise nobody can act on.
            Row trashed = StoredRows.byId(Models.get(InstanceModel.class), crashed);
            trashed.set(InstanceModel.DELETED_AT, Now.instant());
            Models.get(InstanceModel.class).save(trashed);
            assertThat(raised(InstanceAttention::crashedInstances))
                .as("step 2: a trashed instance raises nothing").isEmpty();

            // 3. BACKUP FAILED: only the LATEST attempt speaks. An instance whose old
            //    failure was followed by a success is healthy; one whose newest attempt
            //    failed is not.
            backup(healthy, InstanceBackupModel.STATUS_FAILED);
            backup(healthy, InstanceBackupModel.STATUS_COMPLETE);
            backup(stopped, InstanceBackupModel.STATUS_FAILED);
            assertThat(raised(InstanceAttention::failedInstanceBackups))
                .as("step 3: only the instance whose NEWEST backup failed surfaces; the one"
                    + " that recovered does not, because an old failure is not news")
                .containsExactly("error /admin/instances/" + stopped + "/page/backups");

            // 4. DISK: never measured means silence, not zero. This is the Docker tier's
            //    permanent state, so it must not produce a single item.
            assertThat(raised(InstanceAttention::instancesLowOnDisk))
                .as("step 4: an unmeasured disk raises nothing at all").isEmpty();

            // 5. Measured but comfortable: still silence.
            observeDisk(healthy, 1_000_000_000L, 10_000_000_000L);
            assertThat(raised(InstanceAttention::instancesLowOnDisk))
                .as("step 5: 10% of an enforced ceiling is not an alarm").isEmpty();

            // 6. Measured WITHOUT an enforced ceiling (limit 0, the incus shape for a
            //    workload that declares no root size): still silence, because there is no
            //    ceiling to be near. A collector dividing by the pool size would fire here.
            observeDisk(stopped, 9_000_000_000L, 0L);
            assertThat(raised(InstanceAttention::instancesLowOnDisk))
                .as("step 6: a workload with no enforced ceiling has no percentage, so a"
                    + " 9 GB occupancy raises nothing").isEmpty();

            // 7. Measured and nearly full: the item finally fires, and only for that one.
            observeDisk(healthy, 9_600_000_000L, 10_000_000_000L);
            assertThat(raised(InstanceAttention::instancesLowOnDisk))
                .as("step 7: 96% of a real, enforced ceiling raises exactly one ERROR item,"
                    + " and the unbounded workload still stays quiet")
                .containsExactly("error /admin/instances/" + healthy + "/page/overview");

            // 8. Between the two thresholds it is a WARNING, not an error: "worth watching"
            //    and "about to break" are different operator problems.
            observeDisk(healthy, 8_800_000_000L, 10_000_000_000L);
            assertThat(raised(InstanceAttention::instancesLowOnDisk))
                .as("step 8: 88% is a warning, not an error")
                .containsExactly("warning /admin/instances/" + healthy + "/page/overview");
        });
    }

    /**
     * The backup FRESHNESS projection: the latest-FAILED collector answers "is it
     * failing right now", this one answers "when did it last succeed" -- an instance
     * that owes a backup (it keeps data, nobody said it needs none) with a storage and no
     * (recent) COMPLETE backup must not read as green, and one that owes none is never
     * named; one never backed up is named once its first backup is overdue, never while its
     * schedule has not yet come due. What this cannot prove: the real nightly cadence; ages are forged.
     */
    @Test
    void anInstanceWithABackupTargetButNoRecentSuccessStopsReadingAsGreen() {
        Db.run(datasource, () -> {
            int covered = instance("attn-fresh-covered", InstanceModel.STATUS_RUNNING);
            int uncovered = instance("attn-fresh-uncovered", InstanceModel.STATUS_RUNNING);
            int unscheduled = instance("attn-fresh-unscheduled", InstanceModel.STATUS_RUNNING);
            int bare = instance("attn-fresh-bare", InstanceModel.STATUS_RUNNING);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STALE_AFTER_DAYS, 7);
            // A real target row: backup_target_id is an enforced foreign key, and the
            // collector reads only that a target is declared, never the target itself.
            Row target = Models.get(BackupTargetModel.class).createEmptyRow();
            target.set(BackupTargetModel.NAME, "attn-fresh-target");
            target.set(BackupTargetModel.KIND, "hohenheim:filesystem");
            target.set(BackupTargetModel.SETTINGS, Map.of("path", "/nonexistent/attn-fresh"));
            Models.get(BackupTargetModel.class).save(target);
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.in(List.of(covered, unscheduled, bare)))
                .assign(InstanceModel.BACKUP_TARGET_ID, target.get(BackupTargetModel.ID))
                .updateAll();
            for (int keeping : List.of(covered, uncovered, unscheduled)) {
                folder(keeping);
            }
            for (int nightly : List.of(covered, uncovered, bare)) {
                BackupLaneFixture.schedule(nightly, "attn-fresh nightly " + nightly, StepFailurePolicy.ABORT, false);
            }

            // 1. A declared target, a kept folder, a schedule made now and ZERO completed backups: no backup was due
            //    yet, so nothing is said of it.
            assertThat(raisedKeys(InstanceAttention::staleInstanceBackups))
                .as("step 1: a schedule made now tells nothing before its first backup is due").isEmpty();

            // 1b. The backup check two days on: its first backup is overdue (CheckBackupsDue marks it), and the
            //     never-backed-up item fires. Silent: the instance WITHOUT a target (no declared intent); the one
            //     keeping data that no schedule backs up (the one line of such apps tells it, with what to do); the
            //     one keeping nothing of its own (it owes no backup).
            assertThat(CheckBackupsDue.sweep(Now.instant().plus(Duration.ofDays(2))).toldApps())
                .as("step 1b: told overdue").contains(covered);
            assertThat(raisedKeys(InstanceAttention::staleInstanceBackups))
                .as("step 1b: THE ASSERTION, exactly the instance whose backup is overdue raises the"
                    + " never-backed-up item")
                .containsExactly("instance_backup_never warning /admin/instances/"
                    + covered + "/page/backups");

            // 2. A FAILED attempt is not a success: still the never item (the failure
            //    itself is the OTHER collector's error).
            backup(covered, InstanceBackupModel.STATUS_FAILED);
            assertThat(raisedKeys(InstanceAttention::staleInstanceBackups))
                .as("step 2: failed attempts do not count as coverage")
                .containsExactly("instance_backup_never warning /admin/instances/"
                    + covered + "/page/backups");

            // 3. A recent COMPLETE backup: silence.
            backup(covered, InstanceBackupModel.STATUS_COMPLETE);
            assertThat(raisedKeys(InstanceAttention::staleInstanceBackups))
                .as("step 3: a fresh completed backup silences the projection").isEmpty();

            // 3b. (2026-12-30: a backup outgrew its room and said so by failing twice) Three nights' backups to one
            //     storage, each kept what it needed and what was free there. 20 GB left and 1 GB less a night is no
            //     news; 12 GB left and 4 GB less a night is said now, with both figures; the disk that shrinks for
            //     another reason counts the same; room that grows says nothing.
            long gib = 1L << 30;
            for (Object[] row : new Object[][] {
                {"slow", List.of(48L, 49L, 50L), List.of(70L, 70L, 70L), null},
                {"growing", List.of(42L, 46L, 50L), List.of(62L, 62L, 62L), 3L},
                {"the disk fills", List.of(50L, 50L, 50L), List.of(70L, 66L, 62L), 3L},
                {"past it", List.of(42L, 46L, 50L), List.of(50L, 50L, 50L), 1L},
                {"freed", List.of(50L, 50L, 50L), List.of(52L, 54L, 56L), null}}) {
                List<Object> made = new ArrayList<>();
                for (int night = 0; night < 3; night++) {
                    Row backup = Models.get(InstanceBackupModel.class).createEmptyRow();
                    backup.set(InstanceBackupModel.INSTANCE_ID, covered);
                    backup.set(InstanceBackupModel.TARGET_ID, target.get(BackupTargetModel.ID));
                    backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
                    backup.set(InstanceBackupModel.STARTED_AT, Now.instant().minus(Duration.ofDays(2 - night)));
                    backup.set(InstanceBackupModel.SUMMARY, Map.of(InstanceBackupModel.SUMMARY_ROOM, Map.of("storage",
                        Map.of("needed", (Long) ((List<?>) row[1]).get(night) * gib,
                            "free", (Long) ((List<?>) row[2]).get(night) * gib))));
                    Models.get(InstanceBackupModel.class).save(backup);
                    made.add(backup.get(InstanceBackupModel.ID));
                }
                List<AttentionItem> said = new ArrayList<>();
                InstanceAttention.staleInstanceBackups(said);
                assertThat(said).as("step 3b: THE ASSERTION, " + row[0]).hasSize(row[3] == null ? 0 : 1);
                if (row[3] != null) {
                    assertThat(said.getFirst().title().key()).isEqualTo("instance_backup_outgrowing");
                    assertThat(said.getFirst().detail().key()).isEqualTo("instance_backup_outgrowing_storage");
                    assertThat(said.getFirst().detail().args().asMap()).as("step 3b: " + row[0])
                        .containsEntry("days", row[3]).containsEntry("needed", 50 * gib)
                        .containsEntry("free", (Long) ((List<?>) row[2]).get(2) * gib);
                }
                made.forEach(id -> Models.get(InstanceBackupModel.class).delete(id));
            }

            // 4. Age that success beyond the window: the STALE item fires -- last
            //    success six months ago must not look like last night.
            Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.INSTANCE_ID.eq(covered))
                .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE))
                .assign(InstanceBackupModel.CREATED_AT,
                    Now.instant().minus(30, java.time.temporal.ChronoUnit.DAYS))
                .updateAll();
            assertThat(raisedKeys(InstanceAttention::staleInstanceBackups))
                .as("step 4: a success older than the window raises the stale item")
                .containsExactly("instance_backup_stale warning /admin/instances/"
                    + covered + "/page/backups");

            // 5. The check is an operator dial: 0 disables it entirely.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STALE_AFTER_DAYS, 0);
            assertThat(raisedKeys(InstanceAttention::staleInstanceBackups))
                .as("step 5: stale_after_days 0 disables the freshness check").isEmpty();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STALE_AFTER_DAYS, 7);

            // 6. An app with no storage of its own follows the installation's default (brief F26): with the default
            //    named, the uncovered app is judged like the covered one; a generated row of the product's is not, nor
            //    one keeping data with a schedule that a person said needs no backup (Gobelijn 2026-12-20: seven
            //    such apps each read "has never been backed up"); and the collector reads as many statements with
            //    three more apps that owe a backup.
            String defaultBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_TARGET);
            int generated = instance("attn-fresh-generated", InstanceModel.STATUS_RUNNING);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(generated))
                .assign(InstanceModel.GENERATED_BY, "attention-test").updateAll();
            int needless = instance("attn-fresh-needless", InstanceModel.STATUS_RUNNING);
            folder(needless);
            BackupLaneFixture.schedule(needless, "attn-fresh needless nightly", StepFailurePolicy.ABORT, false);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(needless))
                .assign(InstanceModel.BACKUP_NOT_NEEDED, true).updateAll();
            DatasourceProbe probe = DatasourceProbe.on(datasource);
            try {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_TARGET, "attn-fresh-target");
                List<Integer> mine = List.of(covered, uncovered, generated, needless, unscheduled, bare);
                assertThat(raisedKeys(InstanceAttention::staleInstanceBackups).stream()
                        .filter(item -> mine.stream().anyMatch(id -> item.contains("/instances/" + id + "/")))
                        .toList())
                    .as("step 6: THE ASSERTION, the app following the default is judged too, the generated row and"
                        + " the app needing no backup not")
                    .containsExactlyInAnyOrder(
                        "instance_backup_stale warning /admin/instances/" + covered + "/page/backups",
                        "instance_backup_never warning /admin/instances/" + uncovered + "/page/backups");
                List<DatasourceProbe.Statements> reads = new ArrayList<>();
                List<Integer> more = new ArrayList<>();
                for (int round = 0; round < 2; round++) {
                    while (round == 1 && more.size() < 3) {
                        int owing = instance("attn-fresh-more-" + more.size(), InstanceModel.STATUS_RUNNING);
                        folder(owing);
                        BackupLaneFixture.schedule(owing, "attn-fresh more " + owing, StepFailurePolicy.ABORT, false);
                        more.add(owing);
                    }
                    // Counted warm, the nudges the writes asked for settled first (see the destroys' measure below).
                    assertThat(ClusterNudge.awaitIdle(Duration.ofSeconds(20))).as("step 6: nudges settled").isTrue();
                    InstanceAttention.staleInstanceBackups(new ArrayList<>());
                    reads.add(probe.statementsOf(() -> InstanceAttention.staleInstanceBackups(new ArrayList<>())));
                }
                reads.get(0).requireFlat(reads.get(1), "step 6: flat as apps grow");
                more.forEach(InstanceAttentionTest::trash);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_TARGET,
                    defaultBefore == null ? "" : defaultBefore);
            }
            List.of(covered, uncovered, needless, unscheduled, bare).forEach(InstanceAttentionTest::trash);
        });
    }

    /**
     * The task projection judges every DECLARED type by ITS OWN newest history row: a
     * nightly task's failure must survive a flood of newer rows from chattier tasks
     * (the old recent-200 window was a few hours deep and went green by mid-morning),
     * and the control-plane freshness item fires when the newest COMPLETED run of the
     * backup task is too old -- a capability ("a destination is configured") is not an
     * observation ("archives are actually landing").
     */
    @Test
    void aNightlyTaskFailureIsNotBuriedByChattierTasksAndBackupFreshnessIsObserved() {
        Db.run(datasource, () -> {
            // The lite boot never starts the task service, so its datasource-scoped
            // model is registered here (the table exists: core's M001_ZenitBaseline
            // is auto-discovered by the migration runner).
            TaskRuntime.registerModels(datasource);
            String nightly = BackupControlPlane.ID.toString();
            String chatty = new CleanOldInstanceLogs().id().toString();

            // 1. One FAILED nightly run, then 250 newer successful runs of another task.
            taskRun(nightly, TaskStatus.FAILED,
                Now.instant().minus(9, java.time.temporal.ChronoUnit.HOURS));
            for (int i = 0; i < 250; i++) {
                taskRun(chatty, TaskStatus.COMPLETED,
                    Now.instant().minusSeconds(250 - i));
            }
            assertThat(raisedKeys(AttentionCollector::failedTasks))
                .as("step 1: the nightly failure is judged by its OWN newest row, so 250"
                    + " newer rows of a chattier task cannot scroll it out of sight, and links its run")
                .singleElement().asString().startsWith("task_failed warning /admin/task-runs/").endsWith("/open");

            // 2. Freshness: a destination is configured, and no run of it ever completed: the item says no archive was
            //    ever made. Then the newest COMPLETED backup run is 3 days old, past the night its schedule (02:30)
            //    was due after it and the grace: the observation item fires, leading to where its storage is chosen.
            Zenit.SETTINGS_VALUES.setValue(
                HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "attn-target");
            List<AttentionItem> never = new ArrayList<>();
            AttentionCollector.controlPlaneBackupFreshness(never);
            assertThat(never).as("step 2: only a failed run: never made").singleElement()
                .satisfies(item -> assertThat(item.detail().key()).isEqualTo("control_plane_backup_stale_never"));
            // One made by the offline command counts as one.
            BackupControlPlane.madeByHand(Now.instant());
            assertThat(raisedKeys(AttentionCollector::controlPlaneBackupFreshness))
                .as("step 2: an archive made by hand is one").isEmpty();
            Models.get(SystemTaskHistoryModel.class).find().where(SystemTaskHistoryModel.TASK_TYPE.eq(nightly))
                .where(SystemTaskHistoryModel.STATUS.eq(TaskStatus.COMPLETED.name())).delete();
            taskRun(nightly, TaskStatus.COMPLETED,
                Now.instant().minus(3, java.time.temporal.ChronoUnit.DAYS));
            assertThat(raisedKeys(AttentionCollector::controlPlaneBackupFreshness))
                .as("step 2: a stale newest success raises the freshness item")
                .containsExactly("control_plane_backup_stale error"
                    + " /admin/settings?section=setting-backups-database#setting-backups-database");

            // 3. A COMPLETED run within the window silences it.
            taskRun(nightly, TaskStatus.COMPLETED,
                Now.instant().minus(6, java.time.temporal.ChronoUnit.HOURS));
            assertThat(raisedKeys(AttentionCollector::controlPlaneBackupFreshness))
                .as("step 3: a recent success is silence").isEmpty();

            // 4. And that recent success also clears the failed-tasks item for the type.
            assertThat(raisedKeys(AttentionCollector::failedTasks))
                .as("step 4: the newest row of the nightly type is now COMPLETED, so its"
                    + " failure item clears; no other declared type has news")
                .isEmpty();

            // 5. Mixed results and a newer writer's unknown outcome both require attention, with distinct wording.
            taskRun(nightly, TaskStatus.PARTIAL, Now.instant().minusSeconds(10));
            assertThat(raisedKeys(AttentionCollector::failedTasks)).singleElement().asString()
                .startsWith("task_partial warning /admin/task-runs/");
            taskRun(nightly, "FUTURE_OUTCOME", Now.instant());
            assertThat(raisedKeys(AttentionCollector::failedTasks)).singleElement().asString()
                .startsWith("task_unknown warning /admin/task-runs/");

            // 6. A run a restart cut off is news until the task ran again with nothing to do, which leaves no row.
            taskRun(nightly, TaskStatus.FAILED, Now.instant());
            assertThat(raisedKeys(AttentionCollector::failedTasks)).as("step 6: cut off").singleElement().asString()
                .startsWith("task_failed warning /admin/task-runs/");
            SystemTaskModel schedules = Models.get(SystemTaskModel.class);
            Row schedule = schedules.createEmptyRow();
            schedule.set(SystemTaskModel.TYPE, nightly);
            schedule.set(SystemTaskModel.FREQUENCY, "*/5 * * * *");
            schedule.set(SystemTaskModel.SCHEDULE_TYPE, ScheduleKind.FALLBACK.storageKey());
            schedule.set(SystemTaskModel.LAST_IDLE_AT, Now.instant().plusSeconds(1));
            schedules.save(schedule);
            try {
                assertThat(raisedKeys(AttentionCollector::failedTasks)).as("step 6: THE ASSERTION, fine since")
                    .isEmpty();
            } finally {
                schedules.find().where(SystemTaskModel.ID.eq(schedule.get(SystemTaskModel.ID))).delete();
            }

            Zenit.SETTINGS_VALUES.setValue(
                HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "");
        });
    }

    /**
     * Apps that hold data (kept folders of their own, or a guest's own disk) while no switched-on schedule backs them
     * up stand as ONE quiet line leading to exactly those apps (one app's own Backups page), however many there are;
     * an app whose schedule backs it up, an
     * app without a folder or disk and an app a person said needs no backup are not counted, and the line costs the
     * same reads as apps and guests grow.
     */
    @Test
    void appsNoScheduleBacksUpAreOneQuietLineUntilScheduledOrSaidToNeedNone() {
        Db.run(datasource, () -> {
            // 1. An app keeping a folder and no schedule: counted, in one quiet line naming it and opening its Backups
            //    page.
            int kept = instance("unscheduled-kept", InstanceModel.STATUS_RUNNING);
            folder(kept);
            assertThat(BackupSchedules.unscheduled()).as("step 1: counted")
                .extracting(app -> (Integer) app.get(InstanceModel.ID)).contains(kept);
            assertThat(raisedKeys(InstanceAttention::unscheduledApps)).as("step 1: THE ASSERTION, one quiet line")
                .containsExactly("app_unscheduled info /admin/instances/" + kept + "/page/backups");

            // 2. A second such app, and one without a folder: still one line, leading to the apps list narrowed to
            //    exactly the two; the folderless one is not counted.
            int second = instance("unscheduled-second", InstanceModel.STATUS_STOPPED);
            folder(second);
            int bare = instance("unscheduled-bare", InstanceModel.STATUS_RUNNING);
            assertThat(raisedKeys(InstanceAttention::unscheduledApps).stream()
                    .map(line -> URLDecoder.decode(line, StandardCharsets.UTF_8)).toList())
                .as("step 2: THE ASSERTION, one line leading to those two apps")
                .containsExactly("apps_unscheduled info /admin/instances?q=id in [" + kept + ", " + second + "]");
            assertThat(unscheduledIds()).as("step 2").contains(kept, second).doesNotContain(bare);

            // 3. A schedule backing it up takes it out; switched off, it is back.
            int nightly = BackupLaneFixture.schedule(kept, "unscheduled nightly", StepFailurePolicy.ABORT,
                false);
            assertThat(unscheduledIds()).as("step 3: scheduled").doesNotContain(kept).contains(second);
            Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(nightly))
                .assign(RecordScheduleModel.ENABLED, false).updateAll();
            assertThat(unscheduledIds()).as("step 3: switched off, counted again").contains(kept);

            // 4. A person says it needs no backup: not counted.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(second))
                .assign(InstanceModel.BACKUP_NOT_NEEDED, true).updateAll();
            assertThat(unscheduledIds()).as("step 4: needs none").doesNotContain(second).contains(kept);

            // 5. A virtual machine and a system container, no folder and no schedule: counted, by their kind's own
            //    disk whatever its storage; scheduled, or said to need none, they are not; the folderless app still not.
            int vm = instance("unscheduled-vm", InstanceModel.STATUS_STOPPED, "hohenheim:vm");
            int container = instance("unscheduled-container", InstanceModel.STATUS_RUNNING,
                "hohenheim:system_container");
            assertThat(unscheduledIds()).as("step 5: THE ASSERTION, guests counted").contains(vm, container)
                .doesNotContain(bare);
            assertThat(raised(InstanceAttention::unscheduledApps)).as("step 5: still one line").hasSize(1);
            BackupLaneFixture.schedule(vm, "unscheduled vm nightly", StepFailurePolicy.ABORT, false);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(container))
                .assign(InstanceModel.BACKUP_NOT_NEEDED, true).updateAll();
            assertThat(unscheduledIds()).as("step 5: scheduled, or needing none").doesNotContain(vm, container)
                .contains(kept);

            // 6. Flat reads as apps and guests grow.
            DatasourceProbe probe = DatasourceProbe.on(datasource);
            try (DatasourceProbe.Armed only = probe.measuringOnlyThisThread()) {
                DatasourceProbe.Statements few = probe.statementsOf(BackupSchedules::unscheduled);
                for (int i = 0; i < 3; i++) {
                    folder(instance("unscheduled-more-" + i, InstanceModel.STATUS_RUNNING));
                    instance("unscheduled-vm-" + i, InstanceModel.STATUS_STOPPED, "hohenheim:vm");
                }
                few.requireFlat(probe.statementsOf(BackupSchedules::unscheduled), "step 6: flat as apps grow");
            }
        });
    }

    private static List<Integer> unscheduledIds() {
        return BackupSchedules.unscheduled().stream().map(app -> (Integer) app.get(InstanceModel.ID)).toList();
    }

    private static void taskRun(String typePath, TaskStatus status, Instant startedAt) {
        taskRun(typePath, status.name(), startedAt);
    }

    private static void taskRun(String typePath, String status, Instant startedAt) {
        var model = (SystemTaskHistoryModel) Models.get(SystemTaskHistoryModel.MODEL_ID);
        Row row = model.createEmptyRow();
        row.set(SystemTaskHistoryModel.TASK_TYPE, typePath);
        row.set(SystemTaskHistoryModel.STATUS, status);
        row.set(SystemTaskHistoryModel.STARTED_AT, startedAt);
        model.save(row);
    }

    /**
     * The unfinished-destroy collector reads the records whose Delete retries a held generated row in one query per
     * owning model: as many round trips for one application, preview and stack service as for three of each, and
     * every item names its owner's Delete.
     */
    @Test
    void unfinishedDestroysReadTheirOwnersInFlatQueriesAsOwnersGrow() {
        Db.run(datasource, () -> {
            DatasourceProbe probe = DatasourceProbe.on(datasource);
            Map<Integer, String> ownerOf = new LinkedHashMap<>();
            List<DatasourceProbe.Statements> reads = new ArrayList<>();
            int made = 0;
            for (int round : List.of(1, 3)) {
                // 1. Each owner holds one generated row whose destroy was given up on: a release of an application,
                //    a preview's instance of that application, and a stack service's workload.
                while (made < round) {
                    made++;
                    int application = instance("attn-owner-app-" + made, InstanceModel.STATUS_RUNNING);
                    int release = instance("attn-held-release-" + made, InstanceModel.STATUS_DESTROYING);
                    held(release, InstanceModel.MODEL_ID.toString(), application);
                    ownerOf.put(release, "/admin/instances/" + application + "/");

                    Row preview = Models.get(PreviewDeploymentModel.class).createEmptyRow();
                    preview.set(PreviewDeploymentModel.APPLICATION_ID, application);
                    preview.set(PreviewDeploymentModel.GIT_REF, "feature/held-" + made);
                    preview.set(PreviewDeploymentModel.STATUS, PreviewDeploymentModel.STATUS_RUNNING);
                    Models.get(PreviewDeploymentModel.class).save(preview);
                    int previewInstance = instance("attn-held-preview-" + made, InstanceModel.STATUS_DESTROYING);
                    held(previewInstance, PreviewDeploymentModel.MODEL_ID.toString(),
                        preview.get(PreviewDeploymentModel.ID));
                    ownerOf.put(previewInstance, "/admin/instances/" + application + "/");

                    Row stack = Models.get(StackModel.class).createEmptyRow();
                    stack.set(StackModel.NAME, "attn-owner-stack-" + made);
                    Models.get(StackModel.class).save(stack);
                    Row service = Models.get(StackServiceModel.class).createEmptyRow();
                    service.set(StackServiceModel.STACK_ID, stack.get(StackModel.ID));
                    service.set(StackServiceModel.NAME, "attn-owner-service-" + made);
                    service.set(StackServiceModel.IMAGE, "alpine:latest");
                    Models.get(StackServiceModel.class).save(service);
                    int workload = instance("attn-held-workload-" + made, InstanceModel.STATUS_DESTROYING);
                    held(workload, StackServiceModel.MODEL_ID.toString(), service.get(StackServiceModel.ID));
                    ownerOf.put(workload, "/" + service.get(StackServiceModel.ID) + "/");
                }

                // 2. One collection: every held row names its owner's Delete and links that owner.
                List<AttentionItem> items = new ArrayList<>();
                InstanceAttention.unfinishedDestroys(items);
                assertThat(items).as("step 2: one item per held row, round of %s", round).hasSize(ownerOf.size());
                for (AttentionItem item : items) {
                    assertThat(item.action().key()).as("step 2: the owner's Delete retries it")
                        .isEqualTo("act_delete_owner_again");
                    String owner = ownerOf.entrySet().stream()
                        .filter(entry -> AttentionSubject.instance(entry.getKey()).equals(item.about()))
                        .map(Map.Entry::getValue).findFirst().orElseThrow();
                    assertThat(targetUrl(item)).as("step 2: it links the owner").contains(owner);
                }
                // Counted warm, as the framework's flat-count measure takes it: the writes above emptied what a read
                // caches, a cost no row adds. The probe counts every thread's statements, so the master nudge those
                // writes asked for (its read of linked_servers) is settled first instead of landing in one window.
                assertThat(ClusterNudge.awaitIdle(Duration.ofSeconds(20)))
                    .as("step 2: the nudges the writes asked for settled, round of %s", round).isTrue();
                reads.add(probe.statementsOf(() -> InstanceAttention.unfinishedDestroys(new ArrayList<>())));
            }

            // 3. Three times the owners, the same statements; the measure names both sets when they differ.
            reads.get(0).requireFlat(reads.get(1), "step 3: flat as owners grow");
        });
    }

    /** Marks a record a generated row of {@code ownerModel}'s record whose destroy was given up on. */
    private static void held(int instanceId, String ownerModel, int ownerId) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.GENERATED_BY, "attention-test")
            .assign(InstanceModel.GENERATED_FOR_MODEL, ownerModel)
            .assign(InstanceModel.GENERATED_FOR_ID, ownerId)
            .assign(InstanceModel.STOPPAGE_CAUSE, HohenheimActivityAction.DESTROY_UNFINISHED.id().getPath())
            .updateAll();
    }

    private static void trash(int instanceId) {
        Row row = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
        row.set(InstanceModel.DELETED_AT, Now.instant());
        Models.get(InstanceModel.class).save(row);
    }

    /** Each item as "titleKey severity url": key included where two claims share a url. */
    private static List<String> raisedKeys(
            java.util.function.Consumer<List<AttentionItem>> collector) {
        List<AttentionItem> items = new ArrayList<>();
        collector.accept(items);
        List<String> rendered = new ArrayList<>();
        for (AttentionItem item : items) {
            rendered.add(item.title().key() + " " + item.severity().key() + " "
                + targetUrl(item));
        }
        return rendered;
    }

    /**
     * The item's destination as a path, blank when it has none -- the contract the
     * removed {@code AttentionItem.url()} had, kept so this projection still pins URL
     * LITERALS rather than rebuilding them from the same builder the code uses.
     */
    private static String targetUrl(AttentionItem item) {
        return item.target() == null ? "" : item.target().toUrl();
    }
}
