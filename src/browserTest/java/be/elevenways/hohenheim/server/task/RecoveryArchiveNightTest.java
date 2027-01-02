package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.test.instance.BackupLaneFixture;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.backup.RecoveryArchive;
import be.elevenways.zenit.server.task.TaskRuntime;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * When the recovery archive is made: once a day, and again after the last of a row of backups, never while one is made,
 * but without one that does not end. The clock is moved through a night, never waited for.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class RecoveryArchiveNightTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String STORAGE = "recovery-night";

    @TempDir
    Path tmp;

    @AfterEach
    void backToNow() {
        Now.setOffset(Duration.ZERO);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "");
        BackupLaneFixture.uninstall();
    }

    @Test
    @Timeout(60)
    void theArchiveFollowsTheLastBackupOfTheNightAndWaitsForNoneForever() throws Exception {
        HohenheimEndpoints.init();
        SqlDatasource datasource = APP.database();
        BackupLaneFixture world = BackupLaneFixture.install(datasource);
        DumpTargetFixture.Scripted engine = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        try (DumpTargetFixture storage = DumpTargetFixture.install(STORAGE)) {
            TaskRuntime.registerModels(datasource);
            int shop = DumpTargetFixture.databaseRow("nightshop", DatabaseModel.ENGINE_POSTGRES).get(DatabaseModel.ID);
            int nightly = BackupLaneFixture.schedule(BackupLaneFixture.instanceRecord("night-app", world.hostId),
                "nightly", StepFailurePolicy.ABORT, false);
            Instant three = BackupDatabases.nextRuns().apply(Now.instant());

            // 1. No storage chosen: nothing is asked. One chosen that holds none yet: one is made at the next look, not
            //    only in the night.
            at(three.minus(Duration.ofMinutes(210)));
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 1: nowhere to go").isFalse();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, STORAGE);
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 1: a storage without one").isTrue();
            new BackupControlPlane().executor(null);
            assertThat(archives(storage)).as("step 1: it is there").hasSize(1);
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 1: and no other is asked").isFalse();

            // 2. A backup at 02:05 asks for another, but not while the databases are due at 03:00, nor in the minutes
            //    in which their dumps may only just have begun, nor while an app's own backup is due at 03:40.
            at(three.minus(Duration.ofMinutes(55)));
            DatabaseBackups.backUp(engine, "nightshop");
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 2: the dumps come at 03:00").isFalse();
            at(three.plus(Duration.ofMinutes(5)));
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 2: they may only just have begun").isFalse();
            nextRun(nightly, three.plus(Duration.ofMinutes(40)));
            at(three.plus(Duration.ofMinutes(12)));
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 2: an app comes at 03:40").isFalse();
            nextRun(nightly, three.plus(Duration.ofDays(1)));
            at(three.plus(Duration.ofMinutes(50)));
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 2: THE ASSERTION, after the last one")
                .isTrue();

            // 3. A dump is being made when the archive's turn comes: it waits and says so, and the archive made once
            //    it ended lists that dump as complete.
            CountDownLatch reached = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            engine.parkDumps(reached, release);
            CompletableFuture<Void> dump = beside(datasource, () -> DatabaseBackups.backUp(engine, "nightshop"));
            assertThat(reached.await(20, TimeUnit.SECONDS)).as("step 3 anchor: the dump runs").isTrue();
            BackupControlPlane waiting = new BackupControlPlane();
            CompletableFuture<Void> archive = beside(datasource,
                () -> waiting.executor(new DefaultTaskContext(waiting)));
            Poll.until("the archive waits", Duration.ofSeconds(20),
                () -> said(waiting).equals(List.of("recovery_archive_waits")));
            at(three.plus(Duration.ofMinutes(110)));
            assertThat(archives(storage)).as("step 3: none is made an hour later").hasSize(1);
            release.countDown();
            dump.get(20, TimeUnit.SECONDS);
            Now.setOffset(Now.offset().plusSeconds(20));
            archive.get(20, TimeUnit.SECONDS);
            assertThat(said(waiting)).as("step 3: it waited and nothing more").containsExactly("recovery_archive_waits");
            assertThat(archives(storage)).as("step 3: a second one").hasSize(2);
            assertThat(listedIn(newest(storage))).as("step 3: THE ASSERTION, it knows both dumps of the night")
                .containsExactly("complete", "complete");
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 3: nothing more to ask").isFalse();

            // 4. A dump that does not end holds the archive up for three hours, not for good: it is made without it.
            CountDownLatch hangs = new CountDownLatch(1);
            CountDownLatch letGo = new CountDownLatch(1);
            engine.parkDumps(hangs, letGo);
            CompletableFuture<Void> hanging = beside(datasource, () -> DatabaseBackups.backUp(engine, "nightshop"));
            assertThat(hangs.await(20, TimeUnit.SECONDS)).as("step 4 anchor: the dump hangs").isTrue();
            BackupControlPlane bounded = new BackupControlPlane();
            CompletableFuture<Void> without = beside(datasource,
                () -> bounded.executor(new DefaultTaskContext(bounded)));
            Poll.until("the archive waits", Duration.ofSeconds(20), () -> !said(bounded).isEmpty());
            Now.setOffset(Now.offset().plus(BackupControlPlane.WAITS_AT_MOST));
            without.get(20, TimeUnit.SECONDS);
            assertThat(said(bounded)).as("step 4: it says it went on without it")
                .containsExactly("recovery_archive_waits", "recovery_archive_waited");
            assertThat(listedIn(newest(storage))).as("step 4: THE ASSERTION, made while the dump still hangs")
                .containsExactly("complete", "complete", "uploading");
            letGo.countDown();
            hanging.get(20, TimeUnit.SECONDS);

            // 5. An app backed up every hour is always soon: the dump that ended is unknown for six hours at most.
            Instant ended = Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.DATABASE_ID.eq(shop))
                .orderBy(DatabaseDumpModel.ID, SortOrder.DESC).first().get(DatabaseDumpModel.UPDATED_AT);
            at(ended.plus(KeepRecoveryArchive.UNKNOWN_AT_MOST).minusSeconds(60));
            nextRun(nightly, Now.instant().plus(Duration.ofMinutes(20)));
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 5: an hourly backup is soon").isFalse();
            at(ended.plus(KeepRecoveryArchive.UNKNOWN_AT_MOST));
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 5: THE ASSERTION, six hours").isTrue();
            new BackupControlPlane().executor(null);
            nextRun(nightly, Now.instant().plus(Duration.ofDays(30)));

            // 6. A night whose own archive a restart cut off is made up for, with no new backup to ask for it; one that
            //    failed was told and is not tried every five minutes.
            Instant due = TaskDue.nextRuns(new BackupControlPlane()).apply(Now.instant());
            at(due.plus(Duration.ofMinutes(20)));
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 6: its own run may still come").isFalse();
            run(TaskStatus.ABANDONED, due);
            at(due.plus(Duration.ofMinutes(50)));
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 6: THE ASSERTION, the night was missed")
                .isTrue();
            run(TaskStatus.FAILED, due.plus(Duration.ofMinutes(45)));
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 6: a failed try is not repeated").isFalse();
            DatabaseBackups.backUp(engine, "nightshop");
            assertThat(KeepRecoveryArchive.owed(Now.instant())).as("step 6: but a new backup asks again").isTrue();
            // The archive's own storage is never removed from under it.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "");
        }
    }

    private static void at(@NonNull Instant moment) {
        Now.setOffset(Now.offset().plus(Duration.between(Now.instant(), moment)));
    }

    private static @NonNull CompletableFuture<Void> beside(@NonNull SqlDatasource datasource, @NonNull Work work) {
        return CompletableFuture.runAsync(ExecutionContext.wrap(() -> Db.run(datasource, () -> {
            try {
                work.run();
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        })));
    }

    @FunctionalInterface
    private interface Work {
        void run() throws Exception;
    }

    private static @NonNull List<String> said(@NonNull BackupControlPlane task) {
        return task.getReports().stream().map(report -> ((Microcopy) report).key()).toList();
    }

    private static void nextRun(int schedule, @NonNull Instant at) {
        Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(schedule))
            .assign(RecordScheduleModel.NEXT_FIRE_AT, at).updateAll();
    }

    private static void run(@NonNull TaskStatus status, @NonNull Instant started) {
        SystemTaskHistoryModel runs = Models.get(SystemTaskHistoryModel.class);
        Row run = runs.createEmptyRow();
        run.set(SystemTaskHistoryModel.TASK_TYPE, BackupControlPlane.ID.toString());
        run.set(SystemTaskHistoryModel.STATUS, status.name());
        run.set(SystemTaskHistoryModel.STARTED_AT, started);
        runs.save(run);
    }

    private static @NonNull List<Path> archives(@NonNull DumpTargetFixture storage) throws IOException {
        try (Stream<Path> files = Files.walk(storage.root().resolve("control-plane"))) {
            return files.filter(ControlPlaneBackups::isArchive).sorted().toList();
        }
    }

    /** @return the archive the storage's record names as its newest, which is the newest file there */
    private static @NonNull Path newest(@NonNull DumpTargetFixture storage) throws IOException {
        Path named = storage.root().resolve(String.valueOf((Object) Models.get(BackupTargetModel.class)
            .findById(storage.targetId()).get(BackupTargetModel.RECOVERY_KEY)));
        assertThat(archives(storage).getLast()).as("the record names the newest archive").isEqualTo(named);
        return named;
    }

    /** @return the status of every dump the archive's own database lists, in order */
    private @NonNull List<String> listedIn(@NonNull Path archive) throws IOException {
        Path restored = Files.createTempDirectory(this.tmp, "restored");
        RecoveryArchive.restore(archive, restored.resolve("hohenheim.db"), restored.resolve("keys.dry"));
        SqliteDatasource database = new SqliteDatasource("jdbc:sqlite:" + restored.resolve("hohenheim.db"));
        try {
            List<String> statuses = new ArrayList<>();
            Db.run(database, () -> Models.get(DatabaseDumpModel.class).find()
                .orderBy(DatabaseDumpModel.ID, SortOrder.ASC).all()
                .forEach(dump -> statuses.add(BackupStatus.parse(dump.get(DatabaseDumpModel.STATUS)).key())));
            return statuses;
        } finally {
            database.close();
        }
    }
}
