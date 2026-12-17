package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.fact;
import static be.elevenways.hohenheim.test.backup.BorgRestoreInPlaceLiveTest.changed;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.backedUp;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.folders;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.helpers;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.leftBeside;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.running;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.stopWhileFetching;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Borg backup restored in place on real kernel code with Hohenheim stopped in the middle of its fetch (design BG0
 * module 3, live), on the live machine ({@link BorgLiveMachine}): the app is found as it was and running, nothing
 * beside its folders. The whole restore is {@link BorgRestoreInPlaceLiveTest}'s.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgRestoreInPlaceStoppedLiveTest extends HohenheimHttpTestBase {

    @Test
    void anAppStoppedInTheMiddleOfItsRestoreStandsAsItWas() {
        BorgLiveMachine.inDatabase(APP.database(), () -> {
            BorgLiveMachine.World made = BorgLiveMachine.world(endpoint(), APP.database(), false);

            // 1. The machine's app with a sparse and a set-user-id file beside its own; backed up, then changed.
            int first = backedUp(made);
            changed(made);
            String since = folders(made.data(), made.logs());

            // 2. In place, Hohenheim stopped while it fetches, then its boot's settle run: the app as it was and
            //    running, nothing beside, no helper.
            String stopped = stopWhileFetching("in place", () -> new InstanceBackups().restoreInPlace(first, () -> { })
                .before());
            InstanceBackups.recoverInterrupted();
            fact("in place " + stopped);
            assertThat(List.of(folders(made.data(), made.logs()), running(made.app()), leftBeside(), helpers()))
                .as("step 2: THE ASSERTION, as it was, running, nothing beside, no helper")
                .isEqualTo(List.of(since, true, "", ""));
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
}
