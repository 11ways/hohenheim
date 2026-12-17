package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.fact;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.in;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.backedUp;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.folders;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.leftBeside;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.running;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.sparse;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Borg backup restored in place on real kernel code (design BG0 module 3, live), on the live machine
 * ({@link BorgLiveMachine}): every entry of both kept folders compared in full as {@link BorgRestoreLiveTest} compares
 * a new app's, and how long the app stood still by its daemon's own events. Hohenheim stopped in the middle is
 * {@link BorgRestoreInPlaceStoppedLiveTest}'s.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgRestoreInPlaceLiveTest extends HohenheimHttpTestBase {

    @Test
    void aBackupComesBackInPlaceWhole() {
        BorgLiveMachine.inDatabase(APP.database(), () -> {
            BorgLiveMachine.World made = BorgLiveMachine.world(endpoint(), APP.database(), false);
            long began = System.nanoTime();
            int app = made.app();

            // 1. The machine's app with a sparse and a set-user-id file beside its own; backed up, then changed.
            int first = backedUp(made);
            String backedUp = folders(made.data(), made.logs());
            changed(made);

            // 2. In place, whole: every entry as backed up, running again, nothing beside, still sparse; how long
            //    the app stood still, for its fresh backup and for the swap, by its daemon's events.
            String from = in("date +%s.%N", 30);
            long started = System.nanoTime();
            int before = new InstanceBackups().restoreInPlace(first, () -> { }).before();
            fact("in place whole in " + millisSince(started) + " ms; its fresh backup: "
                + BorgLiveMachine.facts(BorgLiveMachine.row(before)) + "; the app stood still "
                + stoodStill(app, from, in("date +%s.%N", 30)));
            assertThat(List.of(folders(made.data(), made.logs()), running(app), leftBeside(), sparse(made.data())))
                .as("step 2: THE ASSERTION, every entry as backed up, running, nothing beside, still sparse")
                .isEqualTo(List.of(backedUp, true, "", true));
            System.out.println("BG3 COST aBackupComesBackInPlaceWhole: " + millisSince(began) + " ms");
        });
    }

    /** Changes both kept folders of the machine's app after its backup: a file rewritten, one added, the log. */
    static void changed(BorgLiveMachine.@NonNull World made) {
        in("set -e; echo two > " + made.data() + "/notes.txt; echo since > " + made.data() + "/since.txt;"
            + " echo since > " + made.logs() + "/app.log", 30);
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
     * @return every time the app's container stood still between two of the machine's times, by its daemon's own
     *         events: from each stop asked to the start after it, in milliseconds, and their sum
     */
    private static @NonNull String stoodStill(int app, @NonNull String since, @NonNull String until) {
        String container = ControllerScope.handle(ControllerScope.KIND_INSTANCE, app);
        String events = in("docker events --since " + since + " --until " + until + " --filter container="
            + container + " --format '{{.TimeNano}} {{.Action}}'", 60);
        List<Long> each = new ArrayList<>();
        Long stopping = null;
        for (String line : events.split("\n")) {
            String[] parts = line.strip().split(" ", 2);
            if (parts.length != 2 || !parts[0].matches("[0-9]+")) {
                continue;
            }
            String action = parts[1].split(":")[0].strip();
            long at = Long.parseLong(parts[0]);
            if (stopping == null && ("kill".equals(action) || "stop".equals(action) || "die".equals(action))) {
                stopping = at;
            } else if (stopping != null && "start".equals(action)) {
                each.add((at - stopping) / 1_000_000L);
                stopping = null;
            }
        }
        return each + " ms, " + each.stream().mapToLong(Long::longValue).sum() + " ms in all"
            + (stopping != null ? ", and stopped at the end" : "");
    }
}
