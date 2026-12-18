package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.backup.BackupRun;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationCall;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.SERVER;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.fact;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.facts;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.heldCopies;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.in;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.onTheMachine;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.plainExtract;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.row;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Borg backup's sending on real kernel code (design BG0 module 2, live), on the live machine
 * ({@link BorgLiveMachine}) with its real network policy: Hohenheim stopped in the middle of a run and its run followed
 * again to COMPLETE; the repository's server cut off half way (FAILED in words, no copy left, the next backup whole).
 *
 * AIDEV-NOTE: "Hohenheim stopped" is the sending thread interrupted as a stopping server interrupts it, then the boot
 * settle run on a row a former process wrote: the helper is a container on the machine and goes on meanwhile, which is
 * what is proved. The cut is the repository server's container paused: its connection stands open and silent, as a
 * cable pulled half way leaves it. Its own class beside BorgBackupLiveTest: the machine and both fit no single run.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgSendingLiveTest extends HohenheimHttpTestBase {

    @Test
    void aStoppedHohenheimFollowsItsRunAgainAndACutRepositoryFailsInWords() {
        BorgLiveMachine.inDatabase(APP.database(), () -> {
            BorgLiveMachine.World made = BorgLiveMachine.world(endpoint(), APP.database(), false);
            long began = System.nanoTime();
            InstanceBackups backups = new InstanceBackups();
            int app = made.app();

            // 1. Hohenheim stops in the middle of a run: the sending thread interrupted as a stopping server
            //    interrupts it; the row stays sending, its helper goes on, and the next process's boot settle
            //    follows it to COMPLETE and removes the copies.
            in("head -c 300000000 /dev/urandom > " + made.data() + "/stop.bin", 120);
            Watching stopping = new Watching();
            Racers.Running<Integer> sending = BorgLiveMachine.background(APP.database(), "the run Hohenheim stops",
                () -> backups.backupNow(app, stopping));
            Poll.until("step 1: Borg sends", Duration.ofMinutes(3), () -> stopping.progressed.get() > 0);
            sending.thread().interrupt();
            Racers.Outcome<Integer> let = sending.await(Duration.ofMinutes(2));
            Row left = Objects.requireNonNull(Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(app)).where(InstanceBackupModel.STATUS.eq("uploading"))
                .first(), "step 1: the row stays sending");
            int leftId = left.get(InstanceBackupModel.ID);
            String helper = String.valueOf(RawValues.map(RawValues.map(left.get(InstanceBackupModel.SUMMARY))
                .get(InstanceBackupModel.SUMMARY_RUN)).get("helper"));
            fact("stopped run: " + let.failure() + "; helper there " + BorgHelper.exists(SERVER, helper));
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(leftId))
                .assign(InstanceBackupModel.UPDATED_AT, Instant.parse("2026-01-01T00:00:00Z")).updateAll();
            long following = System.nanoTime();
            InstanceBackups.recoverInterrupted();
            Poll.until("step 1: followed again to its end", Duration.ofMinutes(5), () -> !"uploading".equals(
                Models.get(InstanceBackupModel.class).find().noCache().where(InstanceBackupModel.ID.eq(leftId))
                    .first().get(InstanceBackupModel.STATUS)));
            Row followed = row(leftId);
            fact("followed again in " + millisSince(following) + " ms: " + facts(followed));
            assertThat((String) followed.get(InstanceBackupModel.STATUS)).as("step 1: THE ASSERTION, complete")
                .isEqualTo("complete");
            assertThat(heldCopies()).as("step 1: no copy left").isEmpty();
            assertThat(in("docker ps -aq --filter name=" + helper, 30)).as("step 1: no helper left").isEmpty();

            // 2. The repository's server cut off half way: FAILED in words once ssh's keepalives give up, no copy
            //    left; with the server back the next backup is whole.
            in("head -c 300000000 /dev/urandom > " + made.data() + "/cut.bin", 120);
            String sshd = made.repositories().container();
            Watching cutting = new Watching();
            AtomicInteger cutAt = new AtomicInteger();
            long[] cutNanos = new long[1];
            cutting.onFirstProgress = () -> {
                cutNanos[0] = System.nanoTime();
                in("docker pause " + sshd, 30);
                cutAt.set(1);
            };
            Racers.Outcome<Integer> cut = BorgLiveMachine.background(APP.database(), "the run cut off",
                () -> backups.backupNow(app, cutting)).await(Duration.ofMinutes(4));
            long failedAfter = millisSince(cutNanos[0]);
            in("docker unpause " + sshd, 30);
            Row cutRow = Objects.requireNonNull(Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(app)).orderBy(InstanceBackupModel.ID, SortOrder.DESC)
                .first());
            String told = TenantConduits.operator().text(Objects.requireNonNull(StoredRefusalWords.read(
                cutRow.get(InstanceBackupModel.ERROR))));
            fact("cut after first progress, failed " + failedAfter + " ms later: " + told);
            assertThat(cutAt.get()).as("step 2: cut while it sent").isEqualTo(1);
            assertThat(cut.failure()).as("step 2: failed").isInstanceOf(Violations.class);
            assertThat((String) cutRow.get(InstanceBackupModel.STATUS)).as("step 2: THE ASSERTION, failed")
                .isEqualTo("failed");
            assertThat(told).as("step 2: no secret in its words").doesNotContain(made.passphrase());
            assertThat(heldCopies()).as("step 2: no copy left").isEmpty();
            in("rm -f " + made.data() + "/stop.bin " + made.data() + "/cut.bin", 30);
            Row after = row(backups.backupNow(app));
            fact("after the cut " + facts(after));
            assertThat(plainExtract(made, after.get(InstanceBackupModel.REMOTE_KEY)))
                .as("step 2: THE ASSERTION, the next backup whole").isEqualTo(onTheMachine(made));
            System.out.println("BG2C COST aStoppedHohenheimFollowsItsRunAgainAndACutRepositoryFailsInWords: "
                + millisSince(began) + " ms");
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

    /** A backup's run as this class reads it: how far Borg read, and one hook at its first progress line. */
    private static final class Watching implements BackupRun {

        final AtomicInteger progressed = new AtomicInteger();
        volatile @Nullable Runnable onFirstProgress;

        @Override
        public void stepDone(@NonNull Microcopy detail) {
        }

        @Override
        public void stepSkipped() {
        }

        @Override
        public void stepUndone(@NonNull Microcopy why) {
        }

        @Override
        public void progress(@NonNull Microcopy line) {
            this.progressed.incrementAndGet();
            Runnable hook = this.onFirstProgress;
            this.onFirstProgress = null;
            if (hook != null) {
                hook.run();
            }
        }

        @Override
        public void lead(@NonNull Microcopy lead) {
        }

        @Override
        public void outcome(@NonNull Microcopy outcome) {
        }

        @Override
        public java.time.@Nullable Duration took() {
            return null;
        }

        @Override
        public OperationCall.@NonNull StopListening onStop(@NonNull Runnable listener) {
            return OperationCall.StopListening.NONE;
        }

        @Override
        public boolean stopAsked() {
            return false;
        }

        @Override
        public void following(int backupId) {
        }
    }
}
