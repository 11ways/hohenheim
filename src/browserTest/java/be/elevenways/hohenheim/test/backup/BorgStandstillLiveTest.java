package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.SnapshotPause;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.host.TracedCalls;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
 * standstill into the stop and the time stopped until the start of the container it was stopped in, never one made
 * again (BG2d); for Gobelijn's shape every call Hohenheim made of the machine from the stop to the start (TracedCalls).
 *
 * AIDEV-NOTE: measured on Daystrom 2026-12-17 (run 174): 7671 ms stopped, of which the Btrfs snapshot 327 ms and the
 * start 1524 ms; between them 10 container reads, 7 nft calls, a network read and the console's attach, each about
 * 250 ms through the fixture's ssh and incus exec. In the guest itself 10 such reads took 173 ms and 7 nft lists 19 ms.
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
            //    events split its standstill into the stop and the time stopped (the copy, and Hohenheim's own work)
            //    until the start of the same container.
            in("head -c 30000000 /dev/urandom > " + made.logs() + "/big.log", 120);
            String since = in("date +%s.%N", 30);
            Row copied = row(backups.backupNow(made.app()));
            Standstill split = standstill(made.app(), since, in("date +%s.%N", 30));
            fact("an app with a kept folder on XFS: " + facts(copied) + "; " + split.said());
            assertThat(RawValues.map(copied.get(InstanceBackupModel.SUMMARY))).as("step 1: held still by a stop,"
                    + " for a copy").containsEntry(InstanceBackupModel.SUMMARY_SNAPSHOT, SnapshotPause.STOPPED.token())
                .containsEntry(InstanceBackupModel.SUMMARY_COPIED, true);
            assertThat(split.events()).as("step 1: started again in the container it was stopped in, none made again")
                .doesNotContain("destroy", "create").contains("die", "start");

            // 2. Gobelijn's shape, its kept folder on Btrfs and the one on XFS not kept (with 20 MB in it): the app
            //    is stopped for its snapshot's instant and never for a copy, and the folder not kept is not in the
            //    archive.
            since = in("date +%s.%N", 30);
            TracedCalls.start();
            Row snapshot = row(backups.backupNow(made.gobelijn()));
            List<String> calls = TracedCalls.stop();
            split = standstill(made.gobelijn(), since, in("date +%s.%N", 30));
            fact("Gobelijn's shape: " + facts(snapshot) + "; " + split.said());
            fact("Gobelijn's shape, what Hohenheim asked of the machine from its stop to its start: "
                + String.join("; ", stopToStart(calls, ControllerScope.handle(ControllerScope.KIND_INSTANCE,
                made.gobelijn()))));
            assertThat((String) snapshot.get(InstanceBackupModel.STATUS)).as("step 2").isEqualTo("complete");
            assertThat(RawValues.map(snapshot.get(InstanceBackupModel.SUMMARY)))
                .as("step 2: THE ASSERTION, held still for the snapshot, not for a copy")
                .containsEntry(InstanceBackupModel.SUMMARY_SNAPSHOT, SnapshotPause.STOPPED.token())
                .doesNotContainKey(InstanceBackupModel.SUMMARY_COPIED);
            assertThat(split.events()).as("step 2: THE ASSERTION of BG2d, the container it was stopped in started"
                + " again").doesNotContain("destroy", "create").contains("die", "start");
            assertThat((Long) snapshot.get(InstanceBackupModel.SIZE_BYTES)).as("step 2: a folder Btrfs cannot measure"
                + " without quota groups leaves the size unknown, never zero").isNull();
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
     * How the app's container stood still, by its daemon's own events.
     *
     * @param events the actions the daemon told of it, each once, in the order first told
     * @param said   the stop asked to its end, then stopped until its start (the snapshot or the copy, and Hohenheim's
     *               own work), and the whole standstill
     */
    private record Standstill(@NonNull Set<String> events, @NonNull String said) {
    }

    /** @return how the app's container stood still between two of the machine's times */
    private static @NonNull Standstill standstill(int app, @NonNull String since, @NonNull String until) {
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
        Long started = first.get("start");
        return new Standstill(first.keySet(), "stopping " + between(asked, ended) + " ms, stopped "
            + between(ended, started) + " ms, standing still " + between(asked, started) + " ms (events "
            + String.join(", ", first.keySet()) + ")");
    }

    /** @return the calls from the container's stop to its start, each as TracedCalls says it; none without its stop */
    private static @NonNull List<String> stopToStart(@NonNull List<String> calls, @NonNull String container) {
        int from = -1;
        for (int index = 0; index < calls.size(); index++) {
            String call = calls.get(index);
            if (from < 0 && call.contains("/containers/" + container + "/stop")) {
                from = index;
            } else if (from >= 0 && call.contains("/containers/" + container + "/start")) {
                return calls.subList(from, index + 1);
            }
        }
        return from < 0 ? List.of() : calls.subList(from, calls.size());
    }

    /** @return the milliseconds between two of the daemon's nanosecond times, "?" when either is missing */
    private static @NonNull String between(@Nullable Long from, @Nullable Long to) {
        return from == null || to == null ? "?" : String.valueOf((to - from) / 1_000_000L);
    }
}
