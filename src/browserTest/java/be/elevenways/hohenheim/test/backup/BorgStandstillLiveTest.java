package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.SnapshotPause;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.fact;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.facts;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.heldCopies;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.in;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.plain;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.row;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * How long an app stands still for its Borg backup on real kernel code (design BG0 module 2, live), on the live
 * machine ({@link BorgLiveMachine}): an app with a kept folder on XFS stands stopped for a copy, Gobelijn's shape (its
 * kept folder on Btrfs, the one on XFS not kept) only for its snapshot's instant; the daemon's own events split each
 * standstill into the stop, the time stopped and the start of the container made again.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgStandstillLiveTest extends HohenheimHttpTestBase {

    @Test
    void anAppIsStoppedForACopyOnlyWhileAKeptFolderTakesNoSnapshot() {
        BorgLiveMachine.inDatabase(APP.database(), () -> {
            BorgLiveMachine.World made = BorgLiveMachine.world(endpoint(), APP.database(), true);
            long began = System.nanoTime();
            InstanceBackups backups = new InstanceBackups();

            // 1. A kept folder on XFS takes no snapshot: the app stands stopped while it is copied. The daemon's own
            //    events split its standstill into the stop, the time stopped (the copy, and Hohenheim's own work)
            //    and the start of the container made again.
            in("head -c 30000000 /dev/urandom > " + made.logs() + "/big.log", 120);
            String since = in("date +%s.%N", 30);
            Row copied = row(backups.backupNow(made.app()));
            String split = standstill(made.app(), since, in("date +%s.%N", 30));
            fact("an app with a kept folder on XFS: " + facts(copied) + "; " + split);
            assertThat(RawValues.map(copied.get(InstanceBackupModel.SUMMARY))).as("step 1: held still by a stop,"
                    + " for a copy").containsEntry(InstanceBackupModel.SUMMARY_SNAPSHOT, SnapshotPause.STOPPED.token())
                .containsEntry(InstanceBackupModel.SUMMARY_COPIED, true);

            // 2. Gobelijn's shape, its kept folder on Btrfs and the one on XFS not kept (with 20 MB in it): the app
            //    is stopped for its snapshot's instant and never for a copy, and the folder not kept is not in the
            //    archive.
            since = in("date +%s.%N", 30);
            Row snapshot = row(backups.backupNow(made.gobelijn()));
            split = standstill(made.gobelijn(), since, in("date +%s.%N", 30));
            fact("Gobelijn's shape: " + facts(snapshot) + "; " + split);
            assertThat((String) snapshot.get(InstanceBackupModel.STATUS)).as("step 2").isEqualTo("complete");
            assertThat(RawValues.map(snapshot.get(InstanceBackupModel.SUMMARY)))
                .as("step 2: THE ASSERTION, held still for the snapshot, not for a copy")
                .containsEntry(InstanceBackupModel.SUMMARY_SNAPSHOT, SnapshotPause.STOPPED.token())
                .doesNotContainKey(InstanceBackupModel.SUMMARY_COPIED);
            String listed = plain(made, "/usr/local/bin/borg list --short \"$2\"", snapshot.get(
                InstanceBackupModel.REMOTE_KEY));
            assertThat(listed).as("step 2: its kept folder only").contains("data/data/g.txt")
                .doesNotContain("data/scratch");
            assertThat(heldCopies()).as("step 2: no copy left").isEmpty();
            System.out.println("BG2C COST anAppIsStoppedForACopyOnlyWhileAKeptFolderTakesNoSnapshot: "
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

    /**
     * @return how the app's container stood still between two of the machine's times, by its daemon's own events:
     *         from the stop asked to its end, then stopped until the container was made again (the snapshot or the
     *         copy, and Hohenheim's own work), then its start
     */
    private static @NonNull String standstill(int app, @NonNull String since, @NonNull String until) {
        String container = ControllerScope.handle(ControllerScope.KIND_INSTANCE, app);
        String events = in("docker events --since " + since + " --until " + until + " --filter container="
            + container + " --format '{{.TimeNano}} {{.Action}}'", 60);
        Map<String, Long> first = new LinkedHashMap<>();
        for (String line : events.split("\n")) {
            String[] parts = line.strip().split(" ", 2);
            if (parts.length == 2 && parts[0].matches("[0-9]+")) {
                first.putIfAbsent(parts[1].split(":")[0].strip(), Long.parseLong(parts[0]));
            }
        }
        Long asked = first.containsKey("kill") ? first.get("kill") : first.get("stop");
        Long ended = first.get("die");
        Long remade = first.containsKey("destroy") ? first.get("destroy") : first.get("create");
        Long started = first.get("start");
        return "stopping " + between(asked, ended) + " ms, stopped " + between(ended, remade) + " ms, made again and"
            + " started " + between(remade, started) + " ms (events " + String.join(", ", first.keySet()) + ")";
    }

    /** @return the milliseconds between two of the daemon's nanosecond times, "?" when either is missing */
    private static @NonNull String between(@Nullable Long from, @Nullable Long to) {
        return from == null || to == null ? "?" : String.valueOf((to - from) / 1_000_000L);
    }
}
