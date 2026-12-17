package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;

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
 * An app's folders backed up to a Borg repository on real kernel code (design BG0 module 2, live), on the live machine
 * ({@link BorgLiveMachine}): what a plain Borg client given only the address and the passphrase extracts equals the
 * kept folders on Btrfs and on XFS (bytes, owners, modes, times, ACLs, hard and symbolic links), the folder not kept
 * absent; and what the second backup sent, by its run's own summary.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class BorgBackupLiveTest extends HohenheimHttpTestBase {

    @Test
    void aPlainClientReadsTheFoldersBackWholeAndTheSecondBackupSendsOnlyTheChange() {
        BorgLiveMachine.inDatabase(APP.database(), () -> {
            BorgLiveMachine.World made = BorgLiveMachine.world(endpoint(), APP.database(), false);
            long began = System.nanoTime();
            InstanceBackups backups = new InstanceBackups();

            // 1. The first backup: COMPLETE; a plain Borg client with the address and the passphrase alone extracts
            //    both kept folders as they are on the machine (bytes, owners, modes, times, ACLs, hard and symbolic
            //    links), and not the one not kept.
            Row first = row(backups.backupNow(made.app()));
            assertThat((String) first.get(InstanceBackupModel.STATUS)).as("step 1").isEqualTo("complete");
            fact("first backup " + facts(first));
            String extracted = plainExtract(made, first.get(InstanceBackupModel.REMOTE_KEY));
            String machine = onTheMachine(made);
            if (!extracted.equals(machine)) {
                System.out.println("BG2C LIVE 1 EXTRACTED:\n" + extracted + "\nBG2C LIVE 1 ON THE MACHINE:\n"
                    + machine);
            }
            assertThat(extracted).as("step 1: THE ASSERTION, the kept folders as they are on the machine")
                .isEqualTo(machine);
            assertThat(extracted).as("step 1: the listing holds what it compares").contains(" l 1234:1234 ",
                "user:2345:r--", "default:user:2345:r-x", "group:3456:r--", " f 1234:1234 640 ", " 2 4\n",
                "1614834367.1234567890");

            // 2. One file changed: the second backup sends only that, by its own run's summary; the archive holds
            //    the change.
            in("echo two > " + made.data() + "/notes.txt", 30);
            Row second = row(backups.backupNow(made.app()));
            fact("second backup " + facts(second));
            assertThat(plainExtract(made, second.get(InstanceBackupModel.REMOTE_KEY)))
                .as("step 2: THE ASSERTION, as the folders are now").isEqualTo(onTheMachine(made));
            long secondAdded = ((Number) RawValues.map(second.get(InstanceBackupModel.SUMMARY))
                .get(InstanceBackupModel.SUMMARY_ADDED_BYTES)).longValue();
            fact("the second backup sent " + secondAdded + " bytes of " + second.get(InstanceBackupModel.SIZE_BYTES));
            assertThat(secondAdded).as("step 2: far less than the 20 MB the folders hold, never nothing")
                .isPositive().isLessThan(2_000_000L);
            assertThat(heldCopies()).as("step 2: no copy left").isEmpty();
            System.out.println("BG2C COST aPlainClientReadsTheFoldersBackWholeAndTheSecondBackupSendsOnlyTheChange: "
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
}
