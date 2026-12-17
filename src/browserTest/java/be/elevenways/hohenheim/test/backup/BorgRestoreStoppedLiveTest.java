package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.fact;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.backedUp;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.helpers;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.leftBeside;
import static be.elevenways.hohenheim.test.backup.BorgRestoreLiveTest.stopWhileFetching;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Borg backup restored as a new app on real kernel code with Hohenheim stopped in the middle of its fetch (design
 * BG0 module 3, live), on the live machine ({@link BorgLiveMachine}): no app is made and nothing of its folders is
 * left. The whole restore is {@link BorgRestoreLiveTest}'s.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgRestoreStoppedLiveTest extends HohenheimHttpTestBase {

    @Test
    void aNewAppStoppedInTheMiddleLeavesNothing() {
        BorgLiveMachine.inDatabase(APP.database(), () -> {
            BorgLiveMachine.World made = BorgLiveMachine.world(endpoint(), APP.database(), false);
            InstanceBackups backups = new InstanceBackups();

            // 1. The machine's app with a sparse and a set-user-id file beside its own; backed up.
            int first = backedUp(made);

            // 2. As a new app, Hohenheim stopped while it fetches, then its boot's settle run: no app made, nothing
            //    left beside, no helper.
            String stoppedName = "bg3-stopped-" + made.app();
            String stopped = stopWhileFetching("as a new app", () -> backups.restoreToNew(first, stoppedName, null)
                .instanceId());
            InstanceBackups.recoverInterrupted();
            Row left = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(stoppedName))
                .first();
            fact("new app " + stopped);
            try {
                assertThat(List.of(String.valueOf(left), leftBeside(), helpers()))
                    .as("step 2: THE ASSERTION, no app made, nothing beside, no helper")
                    .isEqualTo(List.of("null", "", ""));
            } finally {
                if (left != null) {
                    new InstanceService().destroy(left.get(InstanceModel.ID));
                }
            }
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
