package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.LISTING;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.ROOT;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.XFS;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.fact;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.in;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Borg backup restored as a new app on real kernel code (design BG0 module 3, live), on the live machine
 * ({@link BorgLiveMachine}): first with Hohenheim stopped in the middle of its fetch, then whole, every entry of both
 * kept folders compared in full (type, owner and group by number, mode with its set-id bits, time to the nanosecond,
 * link count, size, link target, content and ACLs) and a sparse file's blocks. In place is
 * {@link BorgRestoreInPlaceLiveTest}: one machine per class. The steps the two share live here.
 *
 * AIDEV-NOTE: "stopped in the middle" is the restoring thread interrupted as a stopping server interrupts it, then the
 * boot's settles in their order ({@link #settledAsABootDoes}); the machine and its folders are what is read.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgRestoreLiveTest extends HohenheimHttpTestBase {

    /** What the kept folder on Btrfs gets beside the machine's own files: a sparse file and a set-user-id file. */
    static final String SPARSE_AND_SET_ID = "dd if=/dev/zero of=sparse.bin bs=1 count=0 seek=67108864 2>/dev/null;"
        + " printf end | dd of=sparse.bin bs=1 seek=1000 conv=notrunc 2>/dev/null; printf '#!/bin/sh\\n' > run-as;"
        + " chown 2345:2346 run-as; chmod 4755 run-as";

    @Test
    void aBackupComesBackAsANewAppWholeAfterAStopInTheMiddle() {
        BorgLiveMachine.inDatabase(APP.database(), () -> {
            BorgLiveMachine.World made = BorgLiveMachine.world(endpoint(), APP.database(), false);
            long began = System.nanoTime();
            InstanceBackups backups = new InstanceBackups();
            List<Integer> restored = new ArrayList<>();
            try {
                // 1. The machine's app, its kept folder on Btrfs with a sparse and a set-user-id file beside its
                //    owners, times, ACLs and links, one on XFS and one not kept; backed up.
                int first = backedUp(made);
                String backedUp = folders(made.data(), made.logs());

                // 2. As a new app, Hohenheim stopped while it fetches, then its boot's settle run: no app made,
                //    nothing left beside, no helper.
                String stoppedName = "bg3-stopped-" + made.app();
                String stopped = stopWhileFetching("as a new app", () -> backups.restoreToNew(first, stoppedName,
                    null).instanceId());
                Row cut = Models.get(InstanceModel.class).find().noCache()
                    .where(InstanceModel.NAME.eq(stoppedName)).first();
                settledAsABootDoes(cut == null ? null : cut.get(InstanceModel.ID));
                Row left = Models.get(InstanceModel.class).find().noCache()
                    .where(InstanceModel.NAME.eq(stoppedName)).first();
                if (left != null) {
                    restored.add(left.get(InstanceModel.ID));
                }
                fact("new app " + stopped);
                assertThat(List.of(String.valueOf(left), leftBeside(), helpers()))
                    .as("step 2: THE ASSERTION, no app made, nothing beside, no helper")
                    .isEqualTo(List.of("null", "", ""));

                // 3. As a new app, whole: every entry of both kept folders as backed up, the folder not kept empty,
                //    the sparse file still sparse.
                long started = System.nanoTime();
                int app = backups.restoreToNew(first, "bg3-new-" + made.app(), null).instanceId();
                restored.add(app);
                fact("new app whole in " + millisSince(started) + " ms");
                assertThat(folders(hostPath(app, "data"), hostPath(app, "logs")))
                    .as("step 3: THE ASSERTION, every entry as backed up").isEqualTo(backedUp);
                assertThat(List.of(in("ls -A " + hostPath(app, "cache"), 30), sparse(hostPath(app, "data"))))
                    .as("step 3: not kept, empty; the sparse file still sparse").isEqualTo(List.of("", true));
                System.out.println("BG3 COST aBackupComesBackAsANewAppWholeAfterAStopInTheMiddle: "
                    + millisSince(began) + " ms");
            } finally {
                for (int each : restored) {
                    new InstanceService().destroy(each);
                }
            }
        });
    }

    /** @return the backup of the machine's app, taken once its kept folder on Btrfs holds a sparse and a set-id file */
    static int backedUp(BorgLiveMachine.@NonNull World made) {
        in("cd " + made.data() + " && " + SPARSE_AND_SET_ID, 60);
        int first = new InstanceBackups().backupNow(made.app());
        fact("backed up: " + BorgLiveMachine.facts(BorgLiveMachine.row(first)));
        return first;
    }

    /**
     * Runs what a booting Hohenheim settles of work a stop cut off, in the boot's own order (ServerMain), the app's
     * record first dated as an earlier process left it: a boot never settles what its own process wrote.
     *
     * @param app the app the cut-off restore was writing, null when it left none
     */
    static void settledAsABootDoes(@Nullable Integer app) {
        if (app != null) {
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
                .assign(InstanceModel.UPDATED_AT, Instant.parse("2026-01-01T00:00:00Z"))
                .assign(InstanceModel.CREATED_AT, Instant.parse("2026-01-01T00:00:00Z")).updateAll();
        }
        InstanceBackups.recoverInterrupted();
        new InstanceSnapshots().recoverInterrupted();
        InstanceService.recoverInterrupted();
    }

    @AfterAll
    static void tearDown() {
        BorgLiveMachine.release(APP.database());
    }

    /** @return this test server's MCP endpoint */
    private @NonNull URI endpoint() {
        return URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
    }

    /** @return both kept folders' {@link BorgLiveMachine#LISTING}s */
    static @NonNull String folders(@NonNull String data, @NonNull String logs) {
        return in("cd " + data + " && " + LISTING, 120) + "\n--\n" + in("cd " + logs + " && " + LISTING, 60);
    }

    /**
     * Runs a restore on a thread of its own and interrupts it, as a stopping server does, once a helper fetches a
     * folder for it.
     *
     * @return how it ended and when
     */
    static @NonNull String stopWhileFetching(@NonNull String what, @NonNull Callable<Integer> restore) {
        long started = System.nanoTime();
        Racers.Running<Integer> running = BorgLiveMachine.background(APP.database(), what, restore);
        Poll.until("a helper fetches " + what, Duration.ofMinutes(3), () -> !helpers().isEmpty());
        running.thread().interrupt();
        Racers.Outcome<Integer> ended = running.await(Duration.ofMinutes(2));
        assertThat(ended.failure()).as(what + ": stopped, it did not finish").isNotNull();
        return "stopped after " + millisSince(started) + " ms: " + ended.failure();
    }

    /** @return the host path of an app's declared folder */
    static @NonNull String hostPath(int app, @NonNull String folder) {
        return Objects.requireNonNull(Models.get(InstanceVolumeModel.class).find().noCache()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(app)).where(InstanceVolumeModel.NAME.eq(folder)).first(),
            folder + " of " + app).get(InstanceVolumeModel.HOST_PATH);
    }

    /**
     * Whether the folder's 64 MiB sparse file holds fewer than 16 MiB of blocks.
     *
     * AIDEV-NOTE: Borg's extract --sparse writes the chunk holding data whole (up to 8 MiB, measured 16384 blocks on
     * 2026-12-17) and seeks over the all-zero chunks after it; a file written whole holds 131072 blocks.
     */
    static boolean sparse(@NonNull String folder) {
        return Long.parseLong(in("stat -c %b " + folder + "/sparse.bin", 30)) < 32768;
    }

    /** @return whether the app's container runs */
    static boolean running(int app) {
        return "true".equals(in("docker inspect -f '{{.State.Running}}' "
            + ControllerScope.handle(ControllerScope.KIND_INSTANCE, app), 30));
    }

    /** @return every folder fetched beside or copy left on the machine's two areas */
    static @NonNull String leftBeside() {
        return in("find " + ROOT + " " + XFS + " -maxdepth 4 \\( -name '*@unpack*' -o -name '*@unpacked*' \\)"
            + " 2>/dev/null || true", 60);
    }

    /** @return the restore helpers running or left on the machine */
    static @NonNull String helpers() {
        return in("docker ps -aq --filter label=" + BorgHelper.RESTORE_LABEL, 30);
    }
}
